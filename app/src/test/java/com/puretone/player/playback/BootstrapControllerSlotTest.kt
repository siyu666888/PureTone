package com.puretone.player.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [BootstrapControllerSlot] 的交错顺序（F10）与顶替释放（E5）。
 *
 * 旧实现用单个可空字段：「回调晚于 bind」时字段被赋上 controller，但 onServiceBound
 * 早已读过 null 返回，这个 MediaController 永久泄漏（连接不释放）。这里用泛型替身
 * 锁死各种交错顺序下的释放责任归属，纯 JVM 即可运行。
 *
 * E5 增补：连续两次 startByBinding（连点桌面小部件）时，第二个 onReady 会覆盖
 * pending——首个 controller 无人 release，binder 连接泄漏。修复后 onReady 返回
 * [BootstrapControllerSlot.ReadyOutcome.Displaced]，把被顶替的旧值交回调用方释放。
 */
class BootstrapControllerSlotTest {

    @Test
    fun `回调先于 bind：controller 交给 bind 方释放，回调方不自行释放`() {
        val slot = BootstrapControllerSlot<String>()

        val outcome = slot.onReady("controller")
        assertEquals(
            "服务尚未 bind，回调方不得自行释放",
            BootstrapControllerSlot.ReadyOutcome.Stored,
            outcome
        )
        assertEquals("bind 方应取到已就绪的 controller", "controller", slot.onBound())
        assertNull("取走后不可重复释放", slot.onBound())
    }

    @Test
    fun `bind 先于回调：回调方自行释放，bind 方不重复取`() {
        val slot = BootstrapControllerSlot<String>()

        assertNull("bind 时回调未到，无可释放对象", slot.onBound())
        assertEquals(
            "回调晚于 bind，必须自行释放",
            BootstrapControllerSlot.ReadyOutcome.SelfRelease,
            slot.onReady("controller")
        )
        assertNull("bind 方不得二次取同一个 controller", slot.onBound())
    }

    @Test
    fun `服务已 bind 后重复回调都自行释放，不再写入槽`() {
        val slot = BootstrapControllerSlot<String>()
        slot.onBound()

        assertEquals(
            BootstrapControllerSlot.ReadyOutcome.SelfRelease,
            slot.onReady("first")
        )
        assertEquals(
            BootstrapControllerSlot.ReadyOutcome.SelfRelease,
            slot.onReady("second")
        )
        assertNull("已 bind 后的回调不写槽，避免留下无人来取的残留", slot.onBound())
    }

    @Test
    fun `E5 未 bind 时连续两次回调：旧值经 Displaced 交回释放，槽内只剩新值`() {
        val slot = BootstrapControllerSlot<String>()

        assertEquals(BootstrapControllerSlot.ReadyOutcome.Stored, slot.onReady("first"))
        val outcome = slot.onReady("second")
        assertEquals(
            "被顶替的旧值必须交回调用方释放，否则 binder 连接泄漏",
            BootstrapControllerSlot.ReadyOutcome.Displaced("first"),
            outcome
        )
        assertEquals("槽内应只剩最新值", "second", slot.onBound())
        assertNull(slot.onBound())
    }

    @Test
    fun `E5 bind 后再回调不产生顶替`() {
        val slot = BootstrapControllerSlot<String>()
        slot.onReady("first")
        slot.onBound()

        assertEquals(
            BootstrapControllerSlot.ReadyOutcome.SelfRelease,
            slot.onReady("second")
        )
        assertNull("已取走后槽为空", slot.onBound())
    }
}
