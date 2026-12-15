package com.puretone.player.playback

import android.content.Context
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R13-1 / R13-4 / R13-5：系统媒体控件路由门面的**调用点级**回归测试。
 *
 * R12-4 的旧测试只锁 [PlaybackOrderState.uiRepeatModeOf] 纯函数，生产把路由改回裸
 * player（R13-1 的真实缺陷）仍会全绿。这里直接构造 [wrapSessionPlayer] 产物并调用其
 * 覆写方法，用记录型 [SessionCommandControl] 替身捕获重定向——任何一处命令没导回
 * 编排层都会变红。状态查询仍委托 delegate（真 ExoPlayer），故通知栏/会话照常工作。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SessionCommandRouterTest {

    private lateinit var delegate: ExoPlayer
    private lateinit var control: RecordingControl
    private lateinit var router: SessionCommandRouter

    @Before
    fun setUp() {
        delegate = ExoPlayer.Builder(ApplicationProvider.getApplicationContext<Context>()).build()
        control = RecordingControl()
        router = wrapSessionPlayer(delegate, control) as SessionCommandRouter
    }

    @After
    fun tearDown() {
        delegate.release()
    }

    @Test
    fun `工厂产物是路由门面且状态查询委托delegate`() {
        assertTrue("必须经门面包装，禁止裸 player", router is SessionCommandRouter)
        // 状态查询委托底层：当前索引一致（播放器默认无媒体项）
        assertEquals(delegate.currentMediaItemIndex, router.currentMediaItemIndex)
    }

    @Test
    fun `播放暂停与setPlayWhenReady全部导回编排层`() {
        router.play()
        router.pause()
        router.setPlayWhenReady(true)
        router.setPlayWhenReady(false)
        assertEquals(listOf("play", "pause", "play", "pause"), control.calls)
    }

    @Test
    fun `切歌命令全部导回编排层`() {
        router.seekToNextMediaItem()
        router.seekToNext()
        router.seekToPreviousMediaItem()
        router.seekToPrevious()
        assertEquals(
            listOf("next", "next", "previous", "previous"),
            control.calls
        )
    }

    @Test
    fun `进度命令导回编排层_默认位置归零`() {
        router.seekTo(1234L)
        router.seekToDefaultPosition()
        assertEquals(listOf("seek:1234", "seek:0"), control.calls)
    }

    @Test
    fun `R13_4_相对seek走单一入口且按默认增量计算`() {
        // delegate 无媒体项，currentPosition=0：seekBack 钳到 0，seekForward 为 30s
        router.seekBack()
        router.seekForward()
        assertEquals(
            listOf("seek:0", "seek:${SessionCommandRouter.DEFAULT_SEEK_FORWARD_MS}"),
            control.calls
        )
    }

    @Test
    fun `R13_4_倍速导回编排层_setSpeed而非直改引擎`() {
        router.setPlaybackSpeed(1.75f)
        assertEquals(listOf("speed:1.75"), control.calls)
        // 引擎 playbackParameters 未被直接改写（由 control 侧统一处理并落设置）
        assertEquals(1.0f, delegate.playbackParameters.speed, 0.001f)
    }

    @Test
    fun `R13_1_系统repeat与shuffle命令导回编排层`() {
        router.setRepeatMode(Player.REPEAT_MODE_ALL)
        router.setRepeatMode(Player.REPEAT_MODE_ONE)
        router.setShuffleModeEnabled(true)
        assertEquals(
            listOf("repeat:ALL", "repeat:ONE", "shuffle:true"),
            control.calls
        )
    }

    @Test
    fun `R13_1_系统OFF按三态语义映射为ALL后导回`() {
        router.setRepeatMode(Player.REPEAT_MODE_OFF)
        assertEquals(listOf("repeat:ALL"), control.calls)
    }

    @Test
    fun `同曲带索引seek走单一入口_跨曲交给delegate`() {
        // 无媒体项时 currentMediaItemIndex = -1，用一个不相等的索引触发跨曲分支（委托 delegate）
        router.seekTo(3, 500L)
        // 跨曲分支不落 control
        assertTrue(control.calls.isEmpty())
    }

    /** 记录型替身：只记录命令，不触碰 Android 运行时 */
    private class RecordingControl : SessionCommandControl {
        val calls = mutableListOf<String>()
        override fun play() { calls += "play" }
        override fun pause() { calls += "pause" }
        override fun next() { calls += "next" }
        override fun previous() { calls += "previous" }
        override fun seekTo(positionMs: Long) { calls += "seek:$positionMs" }
        override fun setRepeatMode(mode: RepeatMode) { calls += "repeat:$mode" }
        override fun setShuffle(enabled: Boolean) { calls += "shuffle:$enabled" }
        override fun setSpeed(speed: Float) { calls += "speed:$speed" }
    }
}
