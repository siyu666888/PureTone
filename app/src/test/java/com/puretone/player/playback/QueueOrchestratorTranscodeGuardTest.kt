package com.puretone.player.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E2（第十轮代码审查）：playAtIndex 的 APE 转码产物写入判据测试。
 *
 * 旧实现在转码（可挂起数十秒）恢复后**先** `replaceMediaItemUri` **后**查代次，
 * 转码期间换队列/换主时旧歌的 WAV 会写进新队列同 index 位置——播那首会听到
 * 错的歌。修复后写 URI 前必须同时满足 [QueueOrchestrator.canApplyTranscodedUri]
 * 的两道判据（代次未变 + 同位置仍是同一首歌）。
 *
 * 队列编排本身不强行构造播放器替身（ExoPlayer 为 final、项目无 mock 框架，
 * 见 [QueueOrchestrator] 类注释），故按项目口径把判据抽成纯函数锁定。
 */
class QueueOrchestratorTranscodeGuardTest {

    @Test
    fun `代次过期不得写入_即使同位置仍是同一首歌`() {
        // 转码期间用户换队列/换主（代次已变）→ 产物必须丢弃，否则污染新队列
        assertFalse(
            QueueOrchestrator.canApplyTranscodedUri(
                isCurrentGeneration = false,
                liveSongId = 42L,
                transcodedSongId = 42L
            )
        )
    }

    @Test
    fun `代次当前但同位置已换成别的歌不得写入`() {
        // 转码期间队列被替换/重排，同 index 已不是原歌 → 按 songId 拦下
        assertFalse(
            QueueOrchestrator.canApplyTranscodedUri(
                isCurrentGeneration = true,
                liveSongId = 99L,
                transcodedSongId = 42L
            )
        )
    }

    @Test
    fun `同位置条目不存在不得写入`() {
        // 转码期间队列被清空/缩短 → live 为 null，null 永不等于 songId
        assertFalse(
            QueueOrchestrator.canApplyTranscodedUri(
                isCurrentGeneration = true,
                liveSongId = null,
                transcodedSongId = 42L
            )
        )
    }

    @Test
    fun `代次当前且同位置仍是同一首歌才允许写入`() {
        assertTrue(
            QueueOrchestrator.canApplyTranscodedUri(
                isCurrentGeneration = true,
                liveSongId = 42L,
                transcodedSongId = 42L
            )
        )
    }
}
