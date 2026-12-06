package com.puretone.player.playback.cast

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R11-4 / R11-5（第十一轮审查）纯判据测试。
 *
 * DlnaCastManager 依赖真实 DLNA 传输层与 HTTP 服务，无法在纯 JVM 单测里
 * 构造完整轮询循环；按项目口径把两处「状态写入判据」抽成 companion 纯函数，
 * 测试锁定判据本身，生产调用点共用同一函数（非死代码）。
 */
class DlnaCastR11GuardTest {

    // ---------------------------------------------------------------- R11-4 isPreparing

    @Test
    fun `需要转码且代次未变才清理准备中`() {
        assertTrue(
            DlnaCastManager.shouldClearPreparing(
                needsTranscode = true,
                epoch = 7L,
                currentEpoch = 7L
            )
        )
    }

    @Test
    fun `代次已过期不得清理准备中新会话的标记`() {
        // A 转码期间停投 → 改投 B（B 置 isPreparing=true）；A 的 finally 醒来时
        // epoch 已过期，写 false 会把 B 的转码态误清。
        assertFalse(
            DlnaCastManager.shouldClearPreparing(
                needsTranscode = true,
                epoch = 7L,
                currentEpoch = 8L
            )
        )
    }

    @Test
    fun `直投路径本就没有准备中标记无需清理`() {
        assertFalse(
            DlnaCastManager.shouldClearPreparing(
                needsTranscode = false,
                epoch = 7L,
                currentEpoch = 7L
            )
        )
    }

    // ---------------------------------------------------------------- R12-1 新投送清理旧准备态

    @Test
    fun `A转码中改投B直投时旧准备标记必须清掉`() {
        // 反向场景：B 的 else 分支不清、A 的 finally 因 epoch 过期也不清 →
        // B 失败后 isPreparing 永久 true，UI 锁在遥控页且不恢复本地播放。
        assertTrue(
            DlnaCastManager.shouldResetStalePreparing(
                wasPreparing = true,
                needsTranscode = false
            )
        )
    }

    @Test
    fun `新一轮仍需转码时保留准备标记避免闪烁`() {
        assertFalse(
            DlnaCastManager.shouldResetStalePreparing(
                wasPreparing = true,
                needsTranscode = true
            )
        )
    }

    @Test
    fun `旧标记本就是false时直投无需重复写状态`() {
        assertFalse(
            DlnaCastManager.shouldResetStalePreparing(
                wasPreparing = false,
                needsTranscode = false
            )
        )
    }

    @Test
    fun `旧标记false且本轮需转码由转码分支置起`() {
        assertFalse(
            DlnaCastManager.shouldResetStalePreparing(
                wasPreparing = false,
                needsTranscode = true
            )
        )
    }

    // ---------------------------------------------------------------- R11-5 lastFetchMs

    @Test
    fun `取流时刻变化必须镜像`() {
        assertTrue(DlnaCastManager.shouldMirrorFetch(lastMs = 100L, fetchMs = 200L))
    }

    @Test
    fun `取流时刻未变不重复写避免一秒一次无谓重组`() {
        assertFalse(DlnaCastManager.shouldMirrorFetch(lastMs = 200L, fetchMs = 200L))
    }

    @Test
    fun `取流时刻回退也要镜像`() {
        // 服务重启/时钟校正可能让统计回退，仍需写回最新值
        assertTrue(DlnaCastManager.shouldMirrorFetch(lastMs = 200L, fetchMs = 50L))
    }

    // ---------------------------------------------------------------- R12-8 库通道取消守卫

    @Test
    fun `库投送回调抛出的取消必须原样上抛`() = runTest {
        val thrown = runCatching {
            DlnaCastManager.runLibraryCast { throw CancellationException("库通道被取消") }
        }.exceptionOrNull()
        assertTrue("取消不得被收敛成 cast-fail 字符串", thrown is CancellationException)
    }

    @Test
    fun `普通异常仍收敛为失败结果供既有回退流程使用`() = runTest {
        val result = DlnaCastManager.runLibraryCast { throw IllegalStateException("boom") }
        assertTrue(result.isFailure)
    }

    @Test
    fun `正常回调返回成功结果`() = runTest {
        assertEquals("ok", DlnaCastManager.runLibraryCast { "ok" }.getOrNull())
    }
}
