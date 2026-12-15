package com.puretone.player.playback

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [PlaybackOrderState] 纯映射单测。
 *
 * 锁死 UI 三态与 Media3 repeatMode 的对应关系：换主重放若把 ALL 误写成 OFF，
 * 队列末尾就会 STATE_ENDED 停成暂停态（2026-11-07 07:38 现场）。
 */
class PlaybackOrderStateTest {

    @Test
    fun `OFF 映射为不循环`() {
        assertEquals(Player.REPEAT_MODE_OFF, PlaybackOrderState.playerRepeatModeOf(RepeatMode.OFF))
    }

    @Test
    fun `ALL 映射为列表循环`() {
        assertEquals(Player.REPEAT_MODE_ALL, PlaybackOrderState.playerRepeatModeOf(RepeatMode.ALL))
    }

    @Test
    fun `ONE 映射为单曲循环`() {
        assertEquals(Player.REPEAT_MODE_ONE, PlaybackOrderState.playerRepeatModeOf(RepeatMode.ONE))
    }

    @Test
    fun `系统媒体控件下发的repeatMode能映射回UI三态`() {
        // R13-2：系统 OFF 按三态语义归为 ALL（顺序播放），与设置流 OFF→ALL 规整同源，
        // 避免「不循环」在设置发射/重启后静默变回列表循环。
        assertEquals(RepeatMode.ALL, PlaybackOrderState.uiRepeatModeOf(Player.REPEAT_MODE_OFF))
        assertEquals(RepeatMode.ALL, PlaybackOrderState.uiRepeatModeOf(Player.REPEAT_MODE_ALL))
        assertEquals(RepeatMode.ONE, PlaybackOrderState.uiRepeatModeOf(Player.REPEAT_MODE_ONE))
        assertEquals(RepeatMode.ALL, PlaybackOrderState.uiRepeatModeOf(-1))
    }

    @Test
    fun `循环模式映射往返一致_OFF单向归入ALL`() {
        // ALL/ONE 双向往返一致；OFF 是单向归并（系统无独立不循环态）。
        assertEquals(
            RepeatMode.ALL,
            PlaybackOrderState.uiRepeatModeOf(PlaybackOrderState.playerRepeatModeOf(RepeatMode.OFF))
        )
        assertEquals(
            RepeatMode.ALL,
            PlaybackOrderState.uiRepeatModeOf(PlaybackOrderState.playerRepeatModeOf(RepeatMode.ALL))
        )
        assertEquals(
            RepeatMode.ONE,
            PlaybackOrderState.uiRepeatModeOf(PlaybackOrderState.playerRepeatModeOf(RepeatMode.ONE))
        )
    }

    @Test
    fun `倍速上下界钳制与设置入口一致`() {
        assertEquals(0.25f, PlaybackOrderState.normalizedSpeed(0.01f))
        assertEquals(3.0f, PlaybackOrderState.normalizedSpeed(9.0f))
    }

    @Test
    fun `合法倍速原样保留`() {
        assertEquals(1.5f, PlaybackOrderState.normalizedSpeed(1.5f))
    }
}
