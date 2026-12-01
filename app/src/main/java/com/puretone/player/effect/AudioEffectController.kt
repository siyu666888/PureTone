package com.puretone.player.effect

import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.Virtualizer
import android.util.Log
import com.puretone.player.data.settings.PureToneSettings
import com.puretone.player.playback.AudioEffectPort
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** 音效可用性（审查报告 P2-1：设备不支持时 UI 必须给反馈，而不是无声滑动） */
enum class EffectAvailability {
    /** 无音频会话或效果器尚未创建，无法判定 */
    UNKNOWN,

    /** 效果器创建成功，调节会生效 */
    SUPPORTED,

    /** 设备/系统不支持音效（Equalizer 构造失败） */
    UNSUPPORTED
}

/** 音效状态快照（可用性 + 设备实际段数） */
data class EffectStatus(
    val availability: EffectAvailability = EffectAvailability.UNKNOWN,
    /** 设备 Equalizer 实际频段数（0 表示未知） */
    val deviceBandCount: Int = 0
)

/**
 * 音效控制器：10 段均衡器 + 重低音 + 环绕声。
 *
 * 设计要点：
 * - 全部效果挂在 ExoPlayer 的 audioSessionId 上（非全局 0），避免影响其他应用；
 * - 多会话支持：交叉淡化（双实例真重叠）时主/备两个播放器各自有独立音频会话，
 *   本控制器以 `audioSessionId` 为键维护一组效果实例，两个会话都受同一套音效影响；
 * - 播放器 session 变化（重建/切换）时通过 [attachToSession] 重绑定并恢复设置；
 * - 单例同进程唯一，由播放服务挂接、UI 层经此调参；
 * - **持久化接线**：[applySettings] 是 DataStore 设置 → 音效的唯一入口，
 *   PlaybackManager 订阅设置流后调用它，冷启动/设置变更都能真正生效；
 * - **段数自适应**：UI 固定 10 段，设备 [Equalizer.getNumberOfBands] 常见为 5。
 *   直接对 band 0..9 调 setBandLevel 会在第一个越界 band 抛异常，
 *   且 runCatching 包住整个循环导致后续频段全部静默丢失（历史 bug）。
 *   这里改为「每个设备段取中心频率最接近的 UI 段增益」再下发，天然防越界；
 * - **主开关语义统一**（P1-5）：重低音/环绕声从属于均衡器主开关——
 *   主开关关闭时三者一律不启用（旧实现 `applyBass` 只看强度不看主开关，
 *   关开关后重低音仍按厂商默认响，与 `setEnabled(false)` 路径行为相反）；
 * - 所有 setter 在调用线程执行，均为本地快操作。
 */
@Singleton
class AudioEffectController @Inject constructor() : AudioEffectPort {

    companion object {
        private const val TAG = "AudioEffectController"

        /** 10 段中心频率（Hz），与预设矩阵一一对应 */
        val CENTER_FREQS = intArrayOf(31, 62, 125, 250, 500, 1_000, 2_000, 4_000, 8_000, 16_000)

        /** 单段增益范围 dB */
        const val MIN_LEVEL_MB = -1500
        const val MAX_LEVEL_MB = 1500

        /** 强度效果范围 */
        const val MIN_STRENGTH = 0
        const val MAX_STRENGTH = 1000

        /**
         * 强度类效果（重低音/环绕声）的启停判定（P1-5，纯函数便于单测锁死）：
         * 从属于主开关——主开关关闭或强度为 0 一律不启用。
         */
        internal fun shouldEnableEffect(masterEnabled: Boolean, strength: Int): Boolean =
            masterEnabled && strength > 0

        /** 内置预设：10 段增益（dB） */
        val PRESETS: Map<String, List<Int>> = mapOf(
            "FLAT" to List(10) { 0 },
            "POP" to listOf(-1, -1, 0, 2, 4, 4, 2, 0, -1, -1),
            "ROCK" to listOf(4, 3, 2, 0, -1, 0, 2, 3, 4, 5),
            "JAZZ" to listOf(3, 2, 1, 2, -1, -1, 0, 1, 2, 3),
            "CLASSICAL" to listOf(4, 3, 2, 1, 0, 0, 0, 1, 2, 3),
            "VOCAL" to listOf(-2, -1, 0, 2, 4, 4, 3, 1, 0, -1),
            "BASS" to listOf(6, 5, 4, 2, 0, 0, 0, 0, 0, 0)
        )
    }

    /** 单个音频会话的效果实例集合 */
    private data class EffectsHolder(
        var equalizer: Equalizer? = null,
        var bassBoost: BassBoost? = null,
        var virtualizer: Virtualizer? = null
    )

    /** 按 audioSessionId 维护的效果实例（多会话：交叉淡化主/备播放器各一个） */
    private val effects: MutableMap<Int, EffectsHolder> = mutableMapOf()
    /** 已挂接的会话集合（即使当前未创效果，也记录以便开关变化时重建） */
    private val attachedSessions: MutableSet<Int> = mutableSetOf()

    private var enabled: Boolean = false
    private var bandLevels: List<Int> = List(10) { 0 }
    private var bassStrength: Int = 0
    private var virtualizerStrength: Int = 0

    private val _status = MutableStateFlow(EffectStatus())
    val status: StateFlow<EffectStatus> = _status.asStateFlow()

    /**
     * 设备是否支持 Equalizer（D4）。
     *
     * 与「主开关是否开启」解耦：关闭开关会 releaseEffects 清空 effects，若仍用
     * `effects.values.any { it.equalizer != null }` 判定，支持音效的手机关掉开关后
     * 会被误报成「设备不支持」。这里只记录探测到的事实，不随开关翻转。
     */
    private var deviceSupportsEqualizer: Boolean = false

    /**
     * E4：探测成功时一并 latch 的设备频段数快照。
     * 旧实现 refreshStatus 实时读 `bandCount()`（活实例），关主开关 releaseEffects
     * 清空后发出 `SUPPORTED + deviceBandCount=0`，UI 因 `0 !in 1 until 10` 落入
     * 「音效已生效」提示，与关闭状态自相矛盾。快照与支持位同生命周期，语义一致。
     */
    private var deviceBandCountSnapshot: Int = 0

    /** 当前是否可用（曾成功创建出 Equalizer 即视为设备支持，与开关状态无关） */
    val isAvailable: Boolean
        get() = deviceSupportsEqualizer

    /** 仅供单测注入探测结果：生产路径只在 ensureEffects 成功创建 Equalizer 时置位 */
    internal fun markEqualizerSupportedForTest(bandCount: Int = CENTER_FREQS.size) {
        deviceSupportsEqualizer = true
        deviceBandCountSnapshot = bandCount
        refreshStatus()
    }

    /**
     * 挂接到某个播放器音频会话。
     * 同一会话重复调用幂等；新会话仅追加一组效果，不影响其它会话。
     * session 变化（重建/切换）时先释放旧效果再按当前设置重建。
     */
    @Synchronized
    override fun attachToSession(newSessionId: Int) {
        if (newSessionId == 0) return
        attachedSessions.add(newSessionId)
        if (needsEffects()) ensureEffects(newSessionId) else releaseEffects(newSessionId)
    }

    /** 是否确实需要原生音效实例（主开关语义统一：关闭时无需创建，降低 native 崩溃风险） */
    private fun needsEffects(): Boolean = enabled

    /**
     * 按需创建指定会话的效果实例（幂等）。创建后立即回放当前设置。
     * 构造函数本身也 runCatching，设备不支持时静默降级。
     */
    @Synchronized
    private fun ensureEffects(sessionId: Int) {
        if (sessionId == 0) return
        val holder = effects.getOrPut(sessionId) { EffectsHolder() }
        if (holder.equalizer == null) {
            holder.equalizer = runCatching { Equalizer(0, sessionId) }.getOrNull().also {
                // D4：一旦创建成功就记下「设备支持」这一事实，关开关释放实例后仍保留。
                if (it != null) {
                    deviceSupportsEqualizer = true
                    // E4：频段数与支持位同步 latch——关开关（effects 清空）后
                    // status 仍是 SUPPORTED+真实段数，不再出现 SUPPORTED+0 的矛盾态。
                    runCatching { it.numberOfBands.toInt() }.getOrNull()
                        ?.takeIf { bands -> bands > 0 }
                        ?.let { bands -> deviceBandCountSnapshot = bands }
                } else {
                    Log.w(TAG, "Equalizer($sessionId) unsupported on this device")
                }
            }
        }
        if (holder.bassBoost == null) {
            holder.bassBoost = runCatching { BassBoost(0, sessionId) }.getOrNull()
        }
        if (holder.virtualizer == null) {
            holder.virtualizer = runCatching { Virtualizer(0, sessionId) }.getOrNull()
        }
        applyEnabled(holder)
        applyBands(holder)
        applyBass(holder)
        applyVirtualizer(holder)
        refreshStatus()
    }

    @Synchronized
    private fun releaseEffects(sessionId: Int) {
        val holder = effects.remove(sessionId) ?: return
        runCatching { holder.equalizer?.release() }
        runCatching { holder.bassBoost?.release() }
        runCatching { holder.virtualizer?.release() }
        refreshStatus()
    }

    @Synchronized
    fun detach() {
        effects.keys.toList().forEach { releaseEffects(it) }
        attachedSessions.clear()
        // E4：口径统一——设备支持性与频段数是 latched 事实，detach 只摘会话不清事实。
        // releaseEffects 内的 refreshStatus 已写入 SUPPORTED+快照（与 isAvailable 一致），
        // 旧实现再覆盖成 UNKNOWN+0 会与 isAvailable=true 两口径矛盾，故不再覆盖。
        // 从未挂接过会话时保持初始 UNKNOWN（「未探测」语义），与旧实现一致。
    }

    @Synchronized
    fun setEnabled(value: Boolean) {
        enabled = value
        if (value) attachedSessions.forEach { ensureEffects(it) }
        else attachedSessions.forEach { releaseEffects(it) }
    }

    @Synchronized
    fun setBandLevel(band: Int, levelMb: Int) {
        if (band !in bandLevels.indices) return
        bandLevels = bandLevels.toMutableList().also { it[band] = levelMb.coerceIn(MIN_LEVEL_MB, MAX_LEVEL_MB) }
        applyBands()
    }

    @Synchronized
    fun setBandLevels(levels: List<Int>) {
        if (levels.size != CENTER_FREQS.size) return
        bandLevels = levels.map { it.coerceIn(MIN_LEVEL_MB, MAX_LEVEL_MB) }
        applyBands()
    }

    @Synchronized
    fun applyPreset(presetName: String) {
        val preset = PRESETS[presetName] ?: return
        setBandLevels(preset.map { it * 100 })
    }

    @Synchronized
    fun setBassBoostStrength(strength: Int) {
        bassStrength = strength.coerceIn(MIN_STRENGTH, MAX_STRENGTH)
        applyBass()
    }

    @Synchronized
    fun setVirtualizerStrength(strength: Int) {
        virtualizerStrength = strength.coerceIn(MIN_STRENGTH, MAX_STRENGTH)
        applyVirtualizer()
    }

    /** 当前 10 段增益（dB 的 100 倍，mB） */
    fun currentBandLevels(): List<Int> = bandLevels.toList()

    /**
     * 把持久化设置一次性灌入控制器（DataStore → 音效的唯一入口）。
     * 由 PlaybackManager 订阅设置流后调用，覆盖冷启动恢复与用户改动两条路径；
     * 对所有已挂接会话统一生效。
     */
    @Synchronized
    override fun applySettings(s: PureToneSettings) {
        enabled = s.eqEnabled
        bandLevels = normalizeBands(s.eqBandLevels)
        bassStrength = s.bassBoostStrength.coerceIn(MIN_STRENGTH, MAX_STRENGTH)
        virtualizerStrength = s.virtualizerStrength.coerceIn(MIN_STRENGTH, MAX_STRENGTH)
        attachedSessions.forEach { id ->
            if (needsEffects()) ensureEffects(id) else releaseEffects(id)
        }
        if (attachedSessions.isEmpty()) _status.value = EffectStatus()
    }

    /** 把任意长度的频段列表归一为 10 段（长度不符时按比例取值/补零） */
    private fun normalizeBands(levels: List<Int>): List<Int> {
        if (levels.size == CENTER_FREQS.size) return levels.map { it.coerceIn(MIN_LEVEL_MB, MAX_LEVEL_MB) }
        return List(CENTER_FREQS.size) { i ->
            levels.getOrNull(i) ?: 0
        }.map { it.coerceIn(MIN_LEVEL_MB, MAX_LEVEL_MB) }
    }

    /**
     * 计算「设备段 → 增益」映射：每个设备段取中心频率最接近的 UI 段增益。
     * 返回 null 表示设备不可用（无 equalizer 或读不到段数/中心频率）。
     */
    private fun deviceBandLevels(eq: Equalizer): List<Int>? {
        val count = runCatching { eq.numberOfBands.toInt() }.getOrDefault(0)
        if (count <= 0) return null
        val deviceFreqHz = (0 until count).mapNotNull { b ->
            runCatching { eq.getCenterFreq(b.toShort()) / 1000 }.getOrNull()
        }
        if (deviceFreqHz.size != count) return null
        return deviceFreqHz.map { df ->
            CENTER_FREQS.indices.minBy { kotlin.math.abs(CENTER_FREQS[it] - df) }
                .let { bandLevels[it] }
        }
    }

    @Synchronized
    private fun applyEnabled(holder: EffectsHolder) {
        runCatching { holder.equalizer?.enabled = enabled }.onFailure { Log.w(TAG, "set eq enabled failed", it) }
    }

    @Synchronized
    private fun applyBands(holder: EffectsHolder) {
        val eq = holder.equalizer ?: return
        val levels = deviceBandLevels(eq) ?: return
        val range = runCatching { eq.bandLevelRange }.getOrNull()
        levels.forEachIndexed { band, level ->
            runCatching {
                val clamped = if (range != null) {
                    level.coerceIn(range.first().toInt(), range.last().toInt())
                } else {
                    level
                }
                eq.setBandLevel(band.toShort(), clamped.toShort())
            }.onFailure { Log.w(TAG, "set band $band level failed", it) }
        }
    }

    @Synchronized
    private fun applyBands() {
        effects.values.forEach { applyBands(it) }
    }

    @Synchronized
    private fun applyBass(holder: EffectsHolder) {
        val bb = holder.bassBoost ?: return
        runCatching {
            val on = shouldEnableEffect(enabled, bassStrength)
            bb.enabled = on
            if (on) bb.setStrength(bassStrength.toShort())
        }.onFailure { Log.w(TAG, "bass failed", it) }
    }

    @Synchronized
    private fun applyBass() {
        effects.values.forEach { applyBass(it) }
    }

    @Synchronized
    private fun applyVirtualizer(holder: EffectsHolder) {
        val v = holder.virtualizer ?: return
        runCatching {
            val on = shouldEnableEffect(enabled, virtualizerStrength)
            v.enabled = on
            if (on) v.setStrength(virtualizerStrength.toShort())
        }.onFailure { Log.w(TAG, "virtualizer failed", it) }
    }

    @Synchronized
    private fun applyVirtualizer() {
        effects.values.forEach { applyVirtualizer(it) }
    }

    /** 重新计算并向 UI 推送设备支持结论（取任意已建 equalizer 的段数） */
    private fun refreshStatus() {
        _status.value = EffectStatus(
            availability = if (isAvailable) EffectAvailability.SUPPORTED else EffectAvailability.UNSUPPORTED,
            // E4：读 latched 快照而非活实例——关开关后段数不归零（见字段注释）
            deviceBandCount = deviceBandCountSnapshot
        )
    }
}
