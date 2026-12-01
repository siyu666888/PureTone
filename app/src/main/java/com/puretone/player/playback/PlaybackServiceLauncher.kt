package com.puretone.player.playback

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 播放服务的拉起 / 停止（P1-1 拆分第二刀）。
 *
 * 从 [PlaybackManager] 抽出这一簇的理由：这里装的不是播放逻辑，而是**平台限制的绕行
 * 知识**——Android 8+ 的后台 `startService` 禁令与 MediaSessionService 的绑定通道。
 * 这类知识一旦和播放编排混在 1400 行里，改动时极易被误伤（历史上「播放约 30s 后闪退」
 * 就是前台服务时限被误触，见 [ensureStarted] 注释），而且 Glance 小部件、未来的
 * 通知快捷入口都要复用同一套逻辑，独立成类才谈得上复用。
 *
 * 唯一持有的状态是「后台 bind 兜底」临时 controller：绑定成功、服务真正注入播放器后
 * 由 [onServiceBound] 延迟释放（此时若服务已有播放内容，MediaSessionService 语义会
 * 让它自己活下去）。
 */
@Singleton
class PlaybackServiceLauncher @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 兜底 controller 的交接槽：bind 与异步回调谁先到都能正确释放（F10） */
    private val bootstrapSlot = BootstrapControllerSlot<MediaController>()

    /**
     * 确保播放服务已启动（冷启动兜底）。
     *
     * 刻意使用 startService() 而非 startForegroundService()：
     * 后者自 Android 8 起带有「5 秒内必须调用 Service.startForeground()」的硬性时限，
     * 否则系统抛 ForegroundServiceDidNotStartInTimeException 直接杀进程。
     * 前台化时机由 Media3 的 MediaSessionService 自行判断（内部通知控制器 +
     * shouldRunInForeground），本 App 无从保证时限，故绝不主动 arm 这颗炸弹。
     * 前台服务类型 mediaPlayback 已在清单声明，Media3 转前台时会自带该类型。
     */
    fun ensureStarted() {
        runCatching {
            context.startService(Intent(context, PlaybackService::class.java))
        }.onFailure { e ->
            Log.w(TAG, "startService failed, fallback to session bind", e)
            startByBinding()
        }
    }

    /**
     * 服务已完成 bind（播放器已注入）：释放兜底 controller。
     *
     * 延迟 3s 再释放，给服务留出「真正开始播放」的窗口——若立刻释放，服务在
     * 尚未持有播放内容时可能被系统回收，用户会看到「点一下就没了」。
     */
    fun onServiceBound() {
        bootstrapSlot.onBound()?.let { scheduleRelease(it) }
    }

    /** 延时 3s 释放兜底 controller（窗口理由见 [onServiceBound] KDoc） */
    private fun scheduleRelease(controller: MediaController) {
        scope.launch {
            delay(3_000L)
            runCatching { controller.release() }
                .onFailure { Log.w(TAG, "release bootstrap controller failed", it) }
        }
    }

    /** 停止播放服务（空闲判定由调用方负责，这里只兜住 stopService 的异常） */
    fun stopService() {
        runCatching {
            context.stopService(Intent(context, PlaybackService::class.java))
        }.onFailure { Log.w(TAG, "stopService failed", it) }
    }

    /**
     * 后台启动兜底：通过 MediaSession 的绑定通道拉起服务。
     *
     * Android 8+ 禁止后台应用 [Context.startService]，而「桌面小部件点击」正是后台场景
     * （App 在后台、进程可能连播放器都没创建）。[MediaController] 走的是 bindService，
     * 不受该限制——MediaSessionService 被绑定后会自动创建并自行前台化。
     */
    private fun startByBinding() {
        runCatching {
            val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
            val future = MediaController.Builder(context, token).buildAsync()
            future.addListener(
                {
                    runCatching { future.get() }
                        .onSuccess { controller ->
                            when (val outcome = bootstrapSlot.onReady(controller)) {
                                // F10：若服务已先 bind 完成（onServiceBound 读过空槽返回），
                                // 此刻才拿到的 controller 已无人会来取，必须自行延时释放。
                                is BootstrapControllerSlot.ReadyOutcome.SelfRelease ->
                                    scheduleRelease(controller)
                                // E5：连续两次 startByBinding（连点桌面小部件）时，第二个
                                // onReady 会顶替槽内尚未交接的旧 controller——旧值已无人
                                // 再取，必须立即安排释放，否则 binder 连接泄漏。
                                is BootstrapControllerSlot.ReadyOutcome.Displaced ->
                                    scheduleRelease(outcome.displaced)
                                is BootstrapControllerSlot.ReadyOutcome.Stored -> Unit
                            }
                        }
                        .onFailure { Log.w(TAG, "bind MediaSessionService failed", it) }
                },
                MoreExecutors.directExecutor()
            )
        }.onFailure { Log.w(TAG, "build MediaController failed", it) }
    }

    private companion object {
        const val TAG = "PlaybackServiceLauncher"
    }
}

/**
 * 兜底 controller 的交接槽（F10；E5 增补顶替语义）。
 *
 * 两个事件可能以任意顺序到达：[onBound]（服务 bind 完成，主线程）与 [onReady]
 * （`buildAsync` 回调，任意线程）。旧实现用一个可空字段：回调晚于 bind 时字段被赋上
 * controller，但 `onServiceBound` 早已读过 null 返回，这个 controller 永久泄漏。
 *
 * 这里把「服务是否已 bind」与「controller 是否已就绪」合成一把锁下的复合状态，
 * 由晚到的一方负责释放。[onReady] 的返回值把释放责任完整交回调用方：
 * 服务已 bind → 调用方自行释放本次对象；槽内已有未交接的旧对象 → 本次存入顶替，
 * 旧对象经 [ReadyOutcome.Displaced] 交回调用方释放（E5：连续两次 startByBinding
 * 的第二个 onReady 若直接覆盖 pending，首个 controller 的 binder 连接即泄漏）。
 * 泛型化是为了纯 JVM 单测能直接锁各种交错顺序，无需构造 [MediaController]。
 */
internal class BootstrapControllerSlot<T> {
    private val lock = Any()
    private var bound = false
    private var pending: T? = null

    /** [onReady] 的结果：由调用方按语义释放对应对象 */
    sealed interface ReadyOutcome<out T> {
        /** 服务已 bind：调用方必须自行释放本次传入的对象 */
        data object SelfRelease : ReadyOutcome<Nothing>

        /** 未 bind：对象已存槽，等待 [onBound] 释放 */
        data object Stored : ReadyOutcome<Nothing>

        /** 未 bind，但槽内更早的对象被本次顶替：调用方必须释放 [displaced] */
        data class Displaced<out T>(val displaced: T) : ReadyOutcome<T>
    }

    /** 服务已 bind：返回此刻已就绪、应由本方释放的对象（null = 回调还没到） */
    fun onBound(): T? = synchronized(lock) {
        bound = true
        val ready = pending
        pending = null
        ready
    }

    /** 异步回调拿到对象：按 [ReadyOutcome] 语义由调用方释放对应对象 */
    fun onReady(value: T): ReadyOutcome<T> = synchronized(lock) {
        if (bound) {
            ReadyOutcome.SelfRelease
        } else {
            val old = pending
            pending = value
            if (old != null) ReadyOutcome.Displaced(old) else ReadyOutcome.Stored
        }
    }
}
