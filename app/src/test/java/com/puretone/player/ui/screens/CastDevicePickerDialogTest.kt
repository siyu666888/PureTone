package com.puretone.player.ui.screens

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F8：连点「重新搜索」时，只有最后一轮 finally 有权清 loading。 */
class CastDevicePickerDialogTest {

    @Test
    fun `F8 旧轮 finally 迟到不得清除新轮转圈`() {
        assertTrue("当前轮可以清 loading", shouldClearSearchLoading(1, 1))
        assertFalse("旧轮迟到不得清 loading", shouldClearSearchLoading(1, 2))
        assertTrue("新一轮自己结束时可以清 loading", shouldClearSearchLoading(2, 2))
    }
}
