package com.puretone.player.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R11-1（第十一轮审查）：APE 转码失败后必须「坏一首跳一首」继续播，
 * 不能只 seek 让 ExoPlayer 停在 IDLE 导致整条队列停住。
 *
 * ExoPlayer 是 final、项目无 mock 框架，按项目口径把恢复动作判据抽成
 * [PlaybackErrorHandler.apeFailureAction] 纯函数锁定（生产调用点共用）。
 */
class PlaybackErrorRecoveryTest {

    @Test
    fun `转码失败且有下一首时走 seek+prepare+play 续播`() {
        val action = PlaybackErrorHandler.apeFailureAction(
            consecutiveSkipsAfter = 1,
            hasNext = true,
            mediaItemCount = 3,
            repeatMode = RepeatMode.OFF,
        )
        assertEquals(FailureAction.PLAY_NEXT, action)
        assertTrue("必须 prepare+play 才能从 IDLE 续播", action.needsResume)
    }

    @Test
    fun `队列末尾且列表循环时回绕到首曲续播`() {
        val action = PlaybackErrorHandler.apeFailureAction(
            consecutiveSkipsAfter = 1,
            hasNext = false,
            mediaItemCount = 3,
            repeatMode = RepeatMode.ALL,
        )
        assertEquals(FailureAction.WRAP_AND_PLAY, action)
        assertTrue(action.needsResume)
    }

    @Test
    fun `队列末尾且不循环时暂停`() {
        val action = PlaybackErrorHandler.apeFailureAction(
            consecutiveSkipsAfter = 1,
            hasNext = false,
            mediaItemCount = 3,
            repeatMode = RepeatMode.OFF,
        )
        assertEquals(FailureAction.PAUSE, action)
        assertEquals(false, action.needsResume)
    }

    @Test
    fun `连续失败超过上限时判定队列不可用并暂停`() {
        val action = PlaybackErrorHandler.apeFailureAction(
            consecutiveSkipsAfter = 4,
            hasNext = true,
            mediaItemCount = 3,
            repeatMode = RepeatMode.ALL,
        )
        assertEquals(FailureAction.GIVE_UP, action)
        assertEquals(false, action.needsResume)
    }

    // ---------- R12-3：失败恢复必须尊重实时播放意图 ----------

    @Test
    fun `转码期间用户暂停后失败续播不得自动出声`() {
        assertFalse(
            "PlayNext 恢复动作在 playWhenReady=false 时不得 play",
            PlaybackErrorHandler.resumesAfterFailure(FailureAction.PLAY_NEXT, playWhenReady = false)
        )
        assertFalse(
            "回绕恢复动作在 playWhenReady=false 时不得 play",
            PlaybackErrorHandler.resumesAfterFailure(FailureAction.WRAP_AND_PLAY, playWhenReady = false)
        )
    }

    @Test
    fun `非APE错误路径保持暂停时仍继续播`() {
        assertTrue(
            PlaybackErrorHandler.resumesAfterFailure(FailureAction.PLAY_NEXT, playWhenReady = true)
        )
        assertFalse(
            "GIVE_UP/PAUSE 从不自动出声",
            PlaybackErrorHandler.resumesAfterFailure(FailureAction.GIVE_UP, playWhenReady = true)
        )
    }

    // ---------- R13-5：调用点级锁定（捕获最终 play/pause 决策） ----------

    @Test
    fun `调用点_转码期间暂停时最终落地pause而非play`() {
        val calls = mutableListOf<String>()
        PlaybackErrorHandler.resumeOrPauseAfterFailure(
            action = FailureAction.PLAY_NEXT,
            resume = false, // live.playWhenReady=false（转码期间用户暂停）
            play = { calls += "play" },
            pause = { calls += "pause" }
        )
        assertEquals(listOf("pause"), calls)
    }

    @Test
    fun `调用点_实时意图为播时PLAY_NEXT落地play`() {
        val calls = mutableListOf<String>()
        PlaybackErrorHandler.resumeOrPauseAfterFailure(
            action = FailureAction.PLAY_NEXT,
            resume = true,
            play = { calls += "play" },
            pause = { calls += "pause" }
        )
        assertEquals(listOf("play"), calls)
    }

    @Test
    fun `调用点_回绕动作同样尊重暂停意图`() {
        val calls = mutableListOf<String>()
        PlaybackErrorHandler.resumeOrPauseAfterFailure(
            action = FailureAction.WRAP_AND_PLAY,
            resume = false,
            play = { calls += "play" },
            pause = { calls += "pause" }
        )
        assertEquals(listOf("pause"), calls)
    }

    @Test
    fun `调用点_GIVE_UP从不自动出声`() {
        val calls = mutableListOf<String>()
        PlaybackErrorHandler.resumeOrPauseAfterFailure(
            action = FailureAction.GIVE_UP,
            resume = true,
            play = { calls += "play" },
            pause = { calls += "pause" }
        )
        assertEquals(listOf("pause"), calls)
    }
}
