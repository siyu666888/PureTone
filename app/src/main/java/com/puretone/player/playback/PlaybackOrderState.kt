package com.puretone.player.playback

import androidx.media3.common.Player

/**
 * 播放顺序设置的纯映射（可单测），供 [PlaybackSettingsApplier] 与换主重放共用。
 *
 * 单独抽出来的原因：交叉淡化的两个 ExoPlayer 实例各自持有自己的 `repeatMode` /
 * `shuffleModeEnabled` / `playbackParameters`，而设置流只在 bind 后发射一次、
 * 只作用于当时的主播放器。**角色交换不是「设置」，不会触发设置流**——若不显式重放，
 * 两个实例会逐首交替保持 ALL / OFF，队列走到末尾且主恰好为 OFF 时 Media3 直接
 * 进入 STATE_ENDED，界面停成暂停态（2026-11-07 07:38 现场）。
 *
 * 映射必须与 [PlaybackController.setRepeatMode] 保持一致；倍速边界与
 * [PlaybackController.setSpeed] 一致。
 */
internal object PlaybackOrderState {

    /** UI 三态 → Media3 repeatMode */
    fun playerRepeatModeOf(mode: RepeatMode): Int = when (mode) {
        RepeatMode.OFF -> Player.REPEAT_MODE_OFF
        RepeatMode.ALL -> Player.REPEAT_MODE_ALL
        RepeatMode.ONE -> Player.REPEAT_MODE_ONE
    }

    /**
     * R12-4 / R13-2：Media3 repeatMode → UI 三态。系统媒体控件（通知栏/锁屏/车机）
     * 下发 `setRepeatMode` 时经 [SessionCommandRouter] 回到编排层，必须映射回 UI 值
     * 才能更新 uiState 并写 DataStore。
     *
     * R13-2：项目是「顺序→随机→单曲」三态，无独立「不循环」态；设置流
     * [PlaybackSettingsApplier.applyPlayOrder] 把任何非 ALL/ONE 的持久化值规整为 ALL。
     * 系统 OFF 必须同样映射为 ALL（顺序播放=单一真值），否则用户经系统循环键表达的
     * 「不循环」会在下次设置发射或重启后静默变回列表循环，UI 图标也短暂失真。
     */
    fun uiRepeatModeOf(playerRepeatMode: Int): RepeatMode = when (playerRepeatMode) {
        Player.REPEAT_MODE_ONE -> RepeatMode.ONE
        else -> RepeatMode.ALL
    }

    /** 倍速钳制：与设置入口同一边界，防止异常持久化值灌给引擎 */
    fun normalizedSpeed(speed: Float): Float = speed.coerceIn(0.25f, 3.0f)
}
