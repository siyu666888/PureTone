package com.puretone.player.playback

import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 播放错误自愈处理器（P1-1 收尾抽取）。
 *
 * 把「坏文件怎么办」这一簇逻辑从 [PlaybackManager] 下沉到本类：
 * - APE 失败：同一索引只允许自动转码重试一次（[PlaybackCommandGate.tryAcquireApeRetry]），
 *   转码成功则替换媒体项 URI 续播，失败则跳过；
 * - 非 APE 错误（文件被删 / MediaStore URI 失效 / 编码不支持 / 读盘瞬时 IO 失败…）：与主流
 *   播放器一致，「坏一首跳一首」继续往下放，而不是让整条队列停住——这正是「播着播着自动停、
 *   且只在恰好轮到那一首时出现、听起来像一定概率」的根因。
 *
 * 防死循环：连续跳过超过 [MAX_CONSECUTIVE_ERROR_SKIPS] 首判定「队列不可用」，暂停但保留队列。
 * 连续失败计数由 [onPlaying] 在真正播起来时归零——只有「一直在失败」才判定为坏队列。
 */
internal class PlaybackErrorHandler(
    private val playerProvider: () -> ExoPlayer?,
    private val uiState: MutableStateFlow<PlaybackUiState>,
    private val gate: PlaybackCommandGate,
    private val apeResolver: ApePlaybackResolver,
    private val queueOrchestrator: QueueOrchestrator,
    private val scope: CoroutineScope,
) : PlaybackErrorPort {
    /** 连续「播放失败自动跳过」的计数（防止整条队列都是坏文件时无限空转） */
    private var consecutiveErrorSkips: Int = 0

    companion object {
        /** 连续失败跳过上限：超过就判定队列不可用，暂停但保留队列 */
        const val MAX_CONSECUTIVE_ERROR_SKIPS = 3

        /**
         * R11-1：APE 转码失败后的恢复动作判据。
         *
         * 旧实现只 seek 不 prepare/play，ExoPlayer 出错后落 IDLE 导致队列停住；
         * 正确动作与 [skipAfterPlaybackError] 完全一致——有下一首就 seek+prepare+play
         * 继续播，末尾按 repeat 回绕，超过连续失败上限则暂停。抽成纯函数便于
         * 纯 JVM 单测锁定判据（ExoPlayer 为 final、项目无 mock 框架）。
         */
        internal fun apeFailureAction(
            consecutiveSkipsAfter: Int,
            hasNext: Boolean,
            mediaItemCount: Int,
            repeatMode: RepeatMode,
        ): FailureAction = when {
            consecutiveSkipsAfter > MAX_CONSECUTIVE_ERROR_SKIPS -> FailureAction.GIVE_UP
            hasNext -> FailureAction.PLAY_NEXT
            mediaItemCount > 0 && repeatMode != RepeatMode.OFF -> FailureAction.WRAP_AND_PLAY
            else -> FailureAction.PAUSE
        }

        /**
         * R12-3：失败恢复是否需要真正出声。APE 转码可挂起数十秒，期间用户按暂停后
         * `playWhenReady=false`，失败续播到下一首也必须保持暂停（与成功分支 R11-7 同口径）。
         * 非 APE 错误路径传 `resume=true` 保持既有「坏一首跳一首继续播」语义。
         */
        internal fun resumesAfterFailure(
            action: FailureAction,
            playWhenReady: Boolean,
        ): Boolean = action.needsResume && playWhenReady

        /**
         * R13-5：把「是否续播」的决策与 play/pause 落地合并为可注入窄接口，供调用点级
         * 单测锁定。R12-3 旧测试只调 [resumesAfterFailure] 纯函数，生产若把调用点改回
         * 无条件 `play()` 仍全绿；本函数让替身直接捕获「最终到底 play 还是 pause」。
         */
        internal fun resumeOrPauseAfterFailure(
            action: FailureAction,
            resume: Boolean,
            play: () -> Unit,
            pause: () -> Unit
        ) {
            if (resumesAfterFailure(action, resume)) play() else pause()
        }
    }

    /** 处理一次播放错误（由 [PlaybackManager.onError] 转发） */
    override fun handle(error: PlaybackException) {
        val p = playerProvider() ?: return
        val index = p.currentMediaItemIndex
        val entry = uiState.value.queue.getOrNull(index)
        PlaybackEventLog.record(
            "player-error",
            "code=${error.errorCodeName} idx=$index song=${entry?.songId ?: -1} isApe=${entry?.isApe} " +
                "msg=${error.message}"
        )
        // 按队列内索引记忆重试资格：同一索引只自动转码重试一次，防止
        // 「出错 → 转码 → 再出错 → 再转码」死循环。写法保持「判断 + 占位」原子完成。
        if (entry != null && entry.isApe && gate.tryAcquireApeRetry(index)) {
            // R8-1：取代次快照（不取代次，避免作废其他在途命令）；转码恢复后须确认队列未变。
            val generation = gate.currentGeneration()
            // R11-7：不在挂起前快照播放意图。转码可挂起数十秒至 5 分钟，期间用户按暂停
            // 后旧快照仍为 true，恢复时会擅自出声。恢复后读实时 playWhenReady。
            scope.launch {
                // 转码失败/取消的语义统一由 apeResolver 处理（finally 复位标记，
                // 异常收敛为 null，取消原样抛出），此处只负责结果分支。
                val wav = apeResolver.transcodeToFile(entry.songId, entry.filePath)
                // R8-1/R8-2：代次已变（换队列/淡化换主）则放弃，并对当前活跃 player 操作
                if (!gate.isCurrent(generation)) return@launch
                val live = playerProvider() ?: return@launch
                if (wav != null) {
                    queueOrchestrator.replaceMediaItemUri(index, wav)
                    live.prepare()
                    if (live.playWhenReady) live.play() else live.pause()
                } else {
                    // R11-1：转码失败同样走「坏一首跳一首」自愈。旧实现只 seek 不
                    // prepare/play，ExoPlayer 出错后已落 IDLE，仅 seek 不会起播，
                    // 整条队列就此停住（退化成 v1.8.6 修复前的症状）。复用统一
                    // 自愈入口还能拿到连续失败计数与末尾按 repeatMode 回绕。
                    uiState.update { it.copy(error = "「${entry.title}」APE 转码失败，已跳过") }
                    // R12-3：失败分支同样要尊重转码期间的实时暂停意图
                    skipAfterPlaybackError(live, entry, resume = live.playWhenReady)
                }
            }
            return
        }
        uiState.update { it.copy(error = error.errorCodeName + ": " + (error.message ?: "播放失败")) }
        // 关键修复：非 APE 错误原实现只写一条错误文案就结束，ExoPlayer 已落 IDLE，
        // 整条队列就此停住。正确做法与主流播放器一致：坏一首跳一首，继续往下放。
        skipAfterPlaybackError(p, entry)
    }

    /**
     * 单曲播放失败后的自愈：跳过这一首继续放，而不是让整条队列停在这里。
     *
     * 防死循环：连续跳过超过 [MAX_CONSECUTIVE_ERROR_SKIPS] 首就判定「队列不可用」，
     * 暂停但**保留队列**（用户还能手动挑别的歌），并在 UI 上留下错误文案。
     * 计数由 [onPlaying] 在真正播起来时归零。
     */
    private fun skipAfterPlaybackError(
        p: ExoPlayer,
        failed: QueueEntry?,
        resume: Boolean = true,
    ) {
        consecutiveErrorSkips++
        PlaybackEventLog.record(
            "error-skip",
            "consecutive=$consecutiveErrorSkips failedSong=${failed?.songId ?: -1} " +
                "hasNext=${p.hasNextMediaItem()}"
        )
        // R11-1：动作判据抽纯函数，APE 转码失败分支复用本方法后同样走
        // seek+prepare+play（而非旧实现的裸 seek → IDLE 队列停住）。
        val action = apeFailureAction(
            consecutiveSkipsAfter = consecutiveErrorSkips,
            hasNext = p.hasNextMediaItem(),
            mediaItemCount = p.mediaItemCount,
            repeatMode = uiState.value.repeatMode,
        )
        if (action == FailureAction.GIVE_UP) {
            consecutiveErrorSkips = 0
            PlaybackEventLog.record("error-give-up", "连续失败超过上限，暂停并保留队列")
        }
        when (action) {
            FailureAction.PLAY_NEXT -> {
                p.seekToNextMediaItem()
                // prepare 仍要执行：ExoPlayer 出错后落 IDLE，必须先回到可播放态；
                // 但播放/暂停按实时意图决定（R11-7 + R12-3 同口径，R13-5 下沉到
                // resumeOrPauseAfterFailure 以锁调用点）。
                p.prepare()
                resumeOrPauseAfterFailure(action, resume, play = { p.play() }, pause = { p.pause() })
            }
            // 已到队列末尾：列表循环（ALL / ONE，ONE 时 hasNext 恒 true 走不到这里）
            // 情况下回绕到第一首再试，否则正常结束。
            FailureAction.WRAP_AND_PLAY -> {
                val first = p.currentTimeline.getFirstWindowIndex(p.shuffleModeEnabled)
                p.seekTo(if (first >= 0) first else 0, 0L)
                p.prepare()
                resumeOrPauseAfterFailure(action, resume, play = { p.play() }, pause = { p.pause() })
            }
            FailureAction.GIVE_UP, FailureAction.PAUSE -> p.pause()
        }
    }

    /** 真正播起来时归零连续失败计数（由 [PlaybackManager.onIsPlayingChanged] 转发） */
    override fun onPlaying() {
        consecutiveErrorSkips = 0
    }
}

/** R11-1：播放失败后的恢复动作（须 prepare+play 才能从 IDLE 真正续播） */
internal enum class FailureAction {
    PLAY_NEXT, WRAP_AND_PLAY, GIVE_UP, PAUSE;

    /** 是否需要 prepare+play（GIVE_UP/PAUSE 只暂停保留队列） */
    val needsResume: Boolean get() = this == PLAY_NEXT || this == WRAP_AND_PLAY
}
