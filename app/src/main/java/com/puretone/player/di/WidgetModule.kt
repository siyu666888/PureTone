package com.puretone.player.di

import com.puretone.player.playback.WidgetUpdatePort
import com.puretone.player.widget.WidgetUpdater
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * 小部件刷新端口绑定：[WidgetUpdatePort] → [WidgetUpdater]。
 *
 * R11-2：SettingsViewModel 是 public ViewModel、需注入 public 端口类型
 * （Kotlin 不允许 public 签名暴露 internal 类型）；这里提供生产实现的唯一绑定，
 * 测试则直接传 FakeWidget，互不干扰。
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class WidgetModule {

    @Binds
    @Singleton
    abstract fun bindWidgetUpdatePort(impl: WidgetUpdater): WidgetUpdatePort
}
