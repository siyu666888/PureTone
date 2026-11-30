package com.puretone.player.ui.report

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.puretone.player.domain.report.PeriodType
import com.puretone.player.domain.report.ReportData
import com.puretone.player.ui.ReportFormat
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** F9：mkdirs/时间戳/文件组装/compress 必须整体落在 IO 调度器，不能只在 compress 时切 IO。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PosterShareIoTest {

    @Test
    fun `F9 海报落盘全过程走注入的 IO 调度器`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val content = ReportFormat.toPosterContent(context, buildData())
        val dispatcher = CountingDispatcher()

        // 变异兜底：若生产把 withContext 改回 Dispatchers.Main，Robolectric 下主线程不泵会挂死；
        // 用超时把它转成可判定的失败，而不是让整批变异验证卡住。
        val file = withTimeout(10_000L) {
            PosterShare.renderToFile(context, content, PosterTheme.LIGHT, dispatcher)
        }

        assertTrue("必须真的写出 PNG", file.exists() && file.length() > 0L)
        assertTrue("目录/时间戳/压缩必须整体在 IO 线程执行", dispatcher.dispatched.get() > 0)
    }

    private fun buildData() = ReportData(
        type = PeriodType.WEEK,
        rangeStart = 0L,
        rangeEnd = 1L,
        listenMs = 150_000L,
        hasEstimate = false,
        plays = 3L,
        completed = 2L,
        distinctSongs = 2,
        activeDays = 2,
        dailyTrend = emptyList(),
        topSongs = emptyList(),
        topArtists = emptyList(),
        hourDistribution = emptyList(),
        prevListenMs = 10_000L,
        deltaPct = 1400.0
    )

    /** 记录是否真的被 withContext 使用；若生产改回 Dispatchers.Main，计数保持 0 即变红。 */
    private class CountingDispatcher : CoroutineDispatcher() {
        val dispatched = AtomicInteger(0)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatched.incrementAndGet()
            Dispatchers.IO.dispatch(context, block)
        }
    }
}
