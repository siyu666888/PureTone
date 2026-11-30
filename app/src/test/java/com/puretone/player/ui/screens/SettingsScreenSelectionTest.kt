package com.puretone.player.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Test

/** F6：分段控件对异常/旧值必须显示「无选中」（-1），不能静默高亮第一项。 */
class SettingsScreenSelectionTest {

    @Test
    fun `F6 RG 异常值返回 -1 不高亮成第一项`() {
        val modes = listOf("track", "album")

        assertEquals(0, replayGainModeIndex(modes, "track"))
        assertEquals(1, replayGainModeIndex(modes, "album"))
        assertEquals(-1, replayGainModeIndex(modes, "legacy-from-old-version"))
    }
}
