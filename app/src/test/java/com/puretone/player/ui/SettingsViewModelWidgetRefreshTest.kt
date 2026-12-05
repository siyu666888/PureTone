package com.puretone.player.ui

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.puretone.player.data.settings.SettingsRepository
import com.puretone.player.playback.ApeCachePolicy
import com.puretone.player.playback.ApeTranscoder
import com.puretone.player.playback.FfmpegKitTranscoder
import com.puretone.player.playback.WidgetUpdatePort
import com.puretone.player.widget.WidgetPinner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * R11-2（第十一轮审查）：主题偏好落库后必须主动请求小部件刷新。
 *
 * 小部件配色由 provideGlance 一次性快照生成，updatePeriodMillis=0 无系统轮询；
 * 旧实现三个主题 setter 只落库不推更新，切主题后小部件要等下次播放才变色。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsViewModelWidgetRefreshTest {

    private lateinit var repo: SettingsRepository
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var file: File
    private lateinit var fakeWidget: FakeWidgetUpdater
    private lateinit var vm: SettingsViewModel

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        // viewModelScope 固定用 Dispatchers.Main，必须替换成测试调度器才能推进
        Dispatchers.setMain(testDispatcher)
        val context = ApplicationProvider.getApplicationContext<Context>()
        file = File(context.cacheDir, "r11_widget_theme_test.preferences_pb")
        file.delete()
        dataStore = PreferenceDataStoreFactory.create(
            // 与 viewModelScope 同一个 testDispatcher，保证 advanceUntilIdle 能推进落库
            scope = CoroutineScope(testDispatcher + Job())
        ) { file }
        repo = SettingsRepository(dataStore)
        fakeWidget = FakeWidgetUpdater()
        vm = SettingsViewModel(
            settings = repo,
            apeTranscoder = ApeTranscoder(context, FfmpegKitTranscoder(), ApeCachePolicy()),
            widgetPinner = WidgetPinner(context),
            widgetUpdater = fakeWidget,
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        file.delete()
    }

    @Test
    fun `切换主题模式落库后请求小部件刷新`() = runTest(testDispatcher) {
        vm.setThemeMode("dark")
        advanceUntilIdle()

        assertEquals("dark", repo.settings.first().themeMode)
        assertEquals(1, fakeWidget.updates)
    }

    @Test
    fun `切换 AMOLED 与动态色各请求一次刷新`() = runTest(testDispatcher) {
        vm.setAmoledBlack(true)
        vm.setDynamicColor(false)
        advanceUntilIdle()

        assertEquals(2, fakeWidget.updates)
    }

    @Test
    fun `非主题偏好不触发小部件刷新`() = runTest(testDispatcher) {
        vm.setGapless(true)
        advanceUntilIdle()

        assertEquals(0, fakeWidget.updates)
    }

    private class FakeWidgetUpdater : WidgetUpdatePort {
        var updates = 0
        override fun requestUpdate() {
            updates++
        }
    }
}
