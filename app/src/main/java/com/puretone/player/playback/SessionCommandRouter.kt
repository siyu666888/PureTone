package com.puretone.player.playback

import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player

/**
 * R12-4 / R13-1：系统媒体控件（通知栏 / 锁屏 / 车机 / Wear）命令的统一路由门面。
 *
 * MediaSession 的 player 若直接是 ExoPlayer，标准控制命令会绕过 [PlaybackManager]
 * 直达引擎，造成 uiState / DataStore 与真实状态撕裂，且投屏态下系统键会误动本地播放器。
 * 本门面只覆写「会改变播放状态」的入口，把它们导回 [SessionCommandControl]（由
 * [PlaybackManager] 实现）；状态查询 / 监听器仍委托 delegate，Media3 通知与会话照常工作。
 *
 * R13-1：门面必须是**单一工厂**产物。历史上它只在 MediaSession.Builder 构造时装一次，
 * 而交叉淡化换主（[PlaybackManager] onFinalize）与投屏切回本地（CastSessionController）
 * 两处运行期 setPlayer 传的是裸 player，一旦执行就把本门面永久顶掉、R12-4 修复失效。
 * 三处统一经 [wrapSessionPlayer]，杜绝裸 player 被装回会话。
 *
 * R13-4：补齐 DEFAULT_PLAYER_COMMANDS 内其余会改状态的命令（seekBack / seekForward /
 * setPlaybackSpeed / seekTo(index,pos)）。倍速必须走 control.setSpeed（更新 uiState 与
 * DataStore），否则系统倍速改了引擎却不落设置。
 */
@Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
internal class SessionCommandRouter(
    private val live: Player,
    private val control: SessionCommandControl,
) : ForwardingPlayer(live) {

    override fun play() {
        control.play()
    }

    override fun pause() {
        control.pause()
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady) control.play() else control.pause()
    }

    override fun next() {
        control.next()
    }

    override fun seekToNextWindow() {
        control.next()
    }

    override fun seekToNextMediaItem() {
        control.next()
    }

    override fun seekToNext() {
        control.next()
    }

    override fun seekToPreviousWindow() {
        control.previous()
    }

    override fun seekToPreviousMediaItem() {
        control.previous()
    }

    override fun seekToPrevious() {
        control.previous()
    }

    override fun seekTo(positionMs: Long) {
        control.seekTo(positionMs)
    }

    override fun seekToDefaultPosition() {
        control.seekTo(0L)
    }

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        // 同曲拖进度走单一入口（投屏态据此 seek 渲染器）；跨曲交给 delegate——
        // 投屏态 delegate 是 CastPlaybackPlayer，其覆写会 skipToIndex 重新投送新曲。
        if (mediaItemIndex == live.currentMediaItemIndex) {
            control.seekTo(positionMs)
        } else {
            super.seekTo(mediaItemIndex, positionMs)
        }
    }

    // R13-4：相对 seek 只影响进度、不污染设置，但仍需走单一入口统一投屏/本地口径。
    // 用工程默认增量（Media3 默认 seekBack=5s / seekForward=30s，项目未定制）。
    override fun seekBack() {
        control.seekTo((live.currentPosition - DEFAULT_SEEK_BACK_MS).coerceAtLeast(0L))
    }

    override fun seekForward() {
        control.seekTo(live.currentPosition + DEFAULT_SEEK_FORWARD_MS)
    }

    // 倍速必须走 control：control.setSpeed 内部钳制边界并写 uiState / DataStore。
    override fun setPlaybackSpeed(speed: Float) {
        control.setSpeed(speed)
    }

    override fun setRepeatMode(repeatMode: Int) {
        control.setRepeatMode(PlaybackOrderState.uiRepeatModeOf(repeatMode))
    }

    override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
        control.setShuffle(shuffleModeEnabled)
    }

    companion object {
        const val DEFAULT_SEEK_BACK_MS = 5_000L
        const val DEFAULT_SEEK_FORWARD_MS = 30_000L
    }
}

/**
 * [SessionCommandRouter] 的控制出口。由 [PlaybackManager] 实现——它已公开全部对应命令，
 * 无需新增状态；窄接口仅为让门面可被纯替身单测（R13-5 重定向捕获）。
 */
internal interface SessionCommandControl {
    fun play()
    fun pause()
    fun next()
    fun previous()
    fun seekTo(positionMs: Long)
    fun setRepeatMode(mode: RepeatMode)
    fun setShuffle(enabled: Boolean)
    fun setSpeed(speed: Float)
}

/**
 * R13-1 单一工厂：MediaSession 构造、交叉淡化换主、投屏切回三处**唯一**入口。
 * 任何要装进 MediaSession 的 player 都必须经此包装，否则裸 player 会顶掉路由。
 */
internal fun wrapSessionPlayer(live: Player, control: SessionCommandControl): Player =
    SessionCommandRouter(live, control)
