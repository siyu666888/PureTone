package com.puretone.player.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BootstrapControllerSlot] 的两种交错顺序（F10）。
 *
 * 旧实现用单个可空字段：「回调晚于 bind」时字段被赋上 controller，但 onServiceBound
 * 早已读过 null 返回，这个 MediaController 永久泄漏（连接不释放）。这里用泛型替身
 * 锁死两条顺序下的释放责任归属，纯 JVM 即可运行。
 */
class BootstrapControllerSlotTest {

    @Test
    fun `回调先于 bind：controller 交给 bind 方释放，回调方不自行释放`() {
        val slot = BootstrapControllerSlot<String>()

        assertFalse("服务尚未 bind，回调方不得自行释放", slot.onReady("controller"))
        assertEquals("bind 方应取到已就绪的 controller", "controller", slot.onBound())
        assertNull("取走后不可重复释放", slot.onBound())
    }

    @Test
    fun `bind 先于回调：回调方自行释放，bind 方不重复取`() {
        val slot = BootstrapControllerSlot<String>()

        assertNull("bind 时回调未到，无可释放对象", slot.onBound())
        assertTrue("回调晚于 bind，必须自行释放", slot.onReady("controller"))
        assertNull("bind 方不得二次取同一个 controller", slot.onBound())
    }

    @Test
    fun `服务已 bind 后重复回调都自行释放，不再写入槽`() {
        val slot = BootstrapControllerSlot<String>()
        slot.onBound()

        assertTrue(slot.onReady("first"))
        assertTrue(slot.onReady("second"))
        assertNull("已 bind 后的回调不写槽，避免留下无人来取的残留", slot.onBound())
    }
}
