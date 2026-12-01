package com.puretone.player.effect

import com.puretone.player.data.settings.PureToneSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 音效主开关语义的回归测试（P1-5）。
 *
 * 背景：旧实现 `applyBass` / `applyVirtualizer` 只看强度（`strength > 0`），
 * 不含主开关。用户关掉主开关（eqEnabled=false）但低音滑块停在 500 时，
 * DataStore 设置流回 `applySettings` → `ensureEffects()` → `applyBass()`
 * 把 BassBoost 重新置 enabled=true —— **主开关关了重低音仍在响**；
 * 而直接 `setEnabled(false)` 走 `disableAllEffects()` 又全关。
 * 同一语义两个入口行为相反，且设置页操作经 DataStore 流回是主路径。
 *
 * 现统一为「从属于主开关」：主开关关闭或强度为 0，一律不启用。
 * 这里把判据固化为纯函数单测，防止回归。
 */
class AudioEffectControllerTest {

    @Test
    fun `主开关开启且强度大于0时启用`() {
        assertTrue(AudioEffectController.shouldEnableEffect(masterEnabled = true, strength = 500))
    }

    @Test
    fun `主开关关闭时即使强度大于0也不启用`() {
        assertFalse(AudioEffectController.shouldEnableEffect(masterEnabled = false, strength = 500))
    }

    @Test
    fun `主开关开启但强度为0时不启用`() {
        assertFalse(AudioEffectController.shouldEnableEffect(masterEnabled = true, strength = 0))
    }

    @Test
    fun `主开关关闭且强度为0时不启用`() {
        assertFalse(AudioEffectController.shouldEnableEffect(masterEnabled = false, strength = 0))
    }

    @Test
    fun `D4 关闭主开关后设备支持性不被误判为不支持`() {
        val c = AudioEffectController()
        c.markEqualizerSupportedForTest()
        assertTrue("探测成功即应报告支持", c.isAvailable)

        c.setEnabled(false) // 旧实现据此清空 effects 并把可用性判成 UNSUPPORTED

        assertTrue("关主开关只关效果，不改变设备支持事实", c.isAvailable)
        assertEquals(
            EffectAvailability.SUPPORTED,
            c.status.value.availability
        )
    }

    @Test
    fun `E4 关主开关后 status 不出现 SUPPORTED+0 的矛盾态`() {
        val c = AudioEffectController()
        c.markEqualizerSupportedForTest(bandCount = 5)
        assertEquals(EffectAvailability.SUPPORTED, c.status.value.availability)
        assertEquals(5, c.status.value.deviceBandCount)

        c.setEnabled(false) // releaseEffects 清空活实例；旧实现 bandCount() 实时读 → SUPPORTED+0

        assertEquals("关开关只关效果，支持性是 latched 事实", EffectAvailability.SUPPORTED, c.status.value.availability)
        assertEquals("段数快照不随活实例清空而归零", 5, c.status.value.deviceBandCount)
    }

    @Test
    fun `E4 detach 后 status 与 isAvailable 口径一致`() {
        val c = AudioEffectController()
        c.markEqualizerSupportedForTest(bandCount = 5)

        c.detach() // 旧实现把 status 覆盖成 UNKNOWN+0，与 isAvailable=true 矛盾

        assertTrue("设备支持事实不被 detach 清除", c.isAvailable)
        assertEquals(EffectAvailability.SUPPORTED, c.status.value.availability)
        assertEquals(5, c.status.value.deviceBandCount)
    }

    @Test
    fun `内置预设均为10段`() {
        AudioEffectController.PRESETS.forEach { (name, bands) ->
            assertEquals("预设 $name 应为 10 段", 10, bands.size)
        }
    }

    @Test
    fun `applyPreset 把预设值放大100倍写入频段`() {
        val c = AudioEffectController()
        c.applyPreset("POP")
        assertEquals(
            AudioEffectController.PRESETS["POP"]!!.map { it * 100 },
            c.currentBandLevels()
        )
    }

    @Test
    fun `未知预设名 applyPreset 不改变频段`() {
        val c = AudioEffectController()
        val before = c.currentBandLevels()
        c.applyPreset("不存在")
        assertEquals(before, c.currentBandLevels())
    }

    @Test
    fun `P3-19 applySettings 对等长越界频段也钳制到量程`() {
        // 旧实现 normalizeBands 在长度相等时直接返回，绕过 setBandLevel 的 coerceIn 兜底，
        // DataStore 存了越界 mB 值时原样进入 bandLevels。
        val c = AudioEffectController()
        val over = List(10) { if (it % 2 == 0) 99999 else -99999 }
        c.applySettings(PureToneSettings(eqEnabled = false, eqBandLevels = over))
        c.currentBandLevels().forEachIndexed { i, v ->
            val expected = if (i % 2 == 0) AudioEffectController.MAX_LEVEL_MB else AudioEffectController.MIN_LEVEL_MB
            assertEquals("第 $i 段应被钳制", expected, v)
        }
    }
}
