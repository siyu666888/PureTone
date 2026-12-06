package com.puretone.player.playback.cast

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R12-9：换曲后「同位置中断」计数必须归零。
 *
 * 从主时序测试类拆出，避免把已经接近 detekt LargeClass 阈值的类继续推高。
 * 这里只保留本条判据所需的最小状态与假接收器。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CastQueueCoordinatorR12Test {

    private class FakeSink : CastQueueSink {
        var endedCount: Int = 0
        var interruptedCount: Int = 0

        override fun onCastTrackEnded() {
            endedCount++
        }

        override fun onCastQueueFinished() {
        }

        override fun onCastInterrupted(progressMs: Long) {
            interruptedCount++
        }

        override fun onCastInterruptedSeekRecover(progressMs: Long) {
            interruptedCount++
        }

        override fun onCastConnectionLost(reason: String) {
        }
    }

    private fun state(
        isPlaying: Boolean = false,
        playbackState: String = CastQueuePolicy.STATE_STOPPED,
        progressMs: Long = 300_000L,
        durationMs: Long = 300_000L,
        pushGeneration: Long = 1L,
        castStartMs: Long = 0L
    ) = CastState(
        isCasting = true,
        isPlaying = isPlaying,
        playbackState = playbackState,
        progressMs = progressMs,
        durationMs = durationMs,
        hasProgressInfo = true,
        pushGeneration = pushGeneration,
        castStartMs = castStartMs
    )

    private fun coordinator(
        sink: FakeSink,
        scope: TestScope,
        currentSongIdProvider: () -> Long?,
        nowProvider: () -> Long
    ) = CastQueueCoordinator(
        scope = scope,
        castState = MutableStateFlow(state()),
        queueInfo = { CastQueueInfo(hasNext = true, currentDurationMs = 344_000L) },
        sink = sink,
        currentSongIdProvider = currentSongIdProvider,
        nowProvider = nowProvider,
        confirmMs = 2_500L
    )

    private fun CastQueueCoordinator.feedMidTrackStop() {
        onState(state(pushGeneration = 1L, isPlaying = false))
        onState(state(pushGeneration = 1L, isPlaying = true, progressMs = 0L))
        onState(
            state(
                pushGeneration = 1L,
                playbackState = CastQueuePolicy.STATE_STOPPED,
                progressMs = 28_000L,
                durationMs = 344_000L,
                castStartMs = 1_000L
            )
        )
    }

    @Test
    fun `换曲后同位置中断不继承上一首的计数`() = runTest {
        val sink = FakeSink()
        var now = 189_000L
        var songId = 1L
        val c = coordinator(sink, this, { songId }, { now })

        // 曲 A：28s 位置中断一次，同位置计数记为 1
        c.feedMidTrackStop()
        now += 3_000L
        c.onState(
            state(
                playbackState = CastQueuePolicy.STATE_STOPPED,
                progressMs = 28_000L,
                durationMs = 344_000L,
                castStartMs = 1_000L
            )
        )
        assertEquals(1, sink.interruptedCount)
        assertEquals(0, sink.endedCount)

        // 自然推进到曲 B：曲目标识变化。B 又在同一个 28s 位置中断，
        // R12-9 要求按曲目复位计数，不能继承 A 的那一次而直接跳歌。
        songId = 2L
        val recastAt = now
        val trackBStopped = state(
            pushGeneration = 2L,
            playbackState = CastQueuePolicy.STATE_STOPPED,
            progressMs = 28_000L,
            durationMs = 344_000L,
            castStartMs = recastAt
        )
        c.onState(state(pushGeneration = 2L, isPlaying = false))
        c.onState(state(pushGeneration = 2L, isPlaying = true, progressMs = 0L))
        now += 2_000L
        c.onState(trackBStopped)
        now += 3_000L
        c.onState(trackBStopped)

        assertEquals("新曲首次中断仍应重投", 2, sink.interruptedCount)
        assertEquals("不得被误判为同位置死循环而跳歌", 0, sink.endedCount)
    }
}
