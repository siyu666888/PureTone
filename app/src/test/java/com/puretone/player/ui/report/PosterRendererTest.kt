package com.puretone.player.ui.report

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import com.puretone.player.data.local.dao.DailyTrendRow
import com.puretone.player.data.local.dao.HourCountRow
import com.puretone.player.data.local.dao.NamedCountRow
import com.puretone.player.data.local.dao.TopSongRow
import com.puretone.player.domain.report.PeriodType
import com.puretone.player.domain.report.ReportData
import com.puretone.player.domain.report.ReportInsights
import com.puretone.player.ui.ReportFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 海报渲染纯函数测试（需求4 阶段2）。
 *
 * [PosterRenderer.render] 不依赖 Compose / Context，只吃 [PosterContent] + [PosterTheme]，
 * 故可在 Robolectric 下直接断言：尺寸固定 1080×1920、返回非空、三种主题均不抛异常。
 * [PosterContent] 经由 [ReportFormat.toPosterContent] 由真实资源组装，顺带覆盖文案拼接路径。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PosterRendererTest {

    private fun buildData(): ReportData {
        val trend = listOf(
            DailyTrendRow("2026-11-02", 120_000L, 2L),
            DailyTrendRow("2026-11-03", 30_000L, 1L),
            DailyTrendRow("2026-11-08", 0L, 0L)
        )
        return ReportData(
            type = PeriodType.WEEK,
            rangeStart = 0L,
            rangeEnd = 1L,
            listenMs = 150_000L,
            hasEstimate = true,
            plays = 3L,
            completed = 2L,
            distinctSongs = 2,
            activeDays = 2,
            dailyTrend = trend,
            topSongs = listOf(
                TopSongRow(1L, "SongA", "ArtistX", "Al", 2, null),
                TopSongRow(2L, "SongB", "ArtistY", "Al", 1, null)
            ),
            topArtists = listOf(
                NamedCountRow("ArtistX", 2L),
                NamedCountRow("ArtistY", 1L)
            ),
            hourDistribution = listOf(HourCountRow(12, 3L), HourCountRow(22, 1L)),
            prevListenMs = 10_000L,
            deltaPct = 1400.0
        )
    }

    @Test
    fun `render produces 1080x2016 bitmap for all themes without throwing`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val data = buildData()
        val content = ReportFormat.toPosterContent(context, data)

        for (theme in PosterTheme.values()) {
            val bitmap = PosterRenderer.render(content, theme)
            assertNotNull("theme=$theme 应返回非空 Bitmap", bitmap)
            assertEquals(1080, bitmap.width)
            assertEquals(2016, bitmap.height)
            assertEquals(Bitmap.Config.ARGB_8888, bitmap.config)
        }
    }

    @Test
    fun `F3 压缩触底时趋势卡与时段卡标签仍在卡片内`() {
        // trendH=160 / timeH=150 是 A1 极端月报的压缩下限；旧实现标签基线
        // baseY+28 分别画到 y+164 / y+158，越出卡片底被画在背景上。
        val trendLabelY = PosterRenderer.cardLabelBaseline(100, 160)
        assertTrue("趋势卡标签不得越出卡片底", trendLabelY <= 100f + 160f)
        val barTop = 100 + 36 + 60f
        val plotH = PosterRenderer.safeTrendPlotHeight(160, 36, barTop, trendLabelY)
        assertTrue("趋势卡柱底与标签上沿须留间隙", barTop + plotH + 18f <= trendLabelY)

        val timeLabelY = PosterRenderer.cardLabelBaseline(200, 150)
        assertTrue("时段卡标签不得越出卡片底", timeLabelY <= 200f + 150f)
        val barY = 200 + 88f
        val barH = PosterRenderer.safeTimeBarHeight(150, barY, timeLabelY)
        assertTrue("时段卡柱底与标签上沿须留间隙", barY + barH + 18f <= timeLabelY)
    }

    @Test
    fun `F3 未压缩档位柱高保持原值不漂移`() {
        val labelY = PosterRenderer.cardLabelBaseline(100, 200)
        val barTop = 100 + 36 + 60f
        assertEquals(64f, PosterRenderer.safeTrendPlotHeight(200, 36, barTop, labelY), 0.01f)
        assertEquals(40f, PosterRenderer.safeTimeBarHeight(200, 100 + 88f, labelY), 0.01f)
    }

    @Test
    fun `F4 长艺术家名被省略号截断而非溢出画幅`() {
        val longLine = "我最喜欢的艺术家名字特别长".repeat(20)
        val safe = PosterRenderer.ellipsizeByWidth(longLine, 800f, charMeasure)
        assertTrue("超宽文本必须省略号截断", safe.endsWith("…"))
        assertTrue("截断后宽度必须落在画幅内", charMeasure(safe) <= 800f)
    }

    @Test
    fun `E11 截断边界落在 emoji 代理对上时不产出孤立代理`() {
        // 😀 是增补平面字符（2 个 Char）。maxW=45 时截断恰好停在代理对中间：
        // 旧实现 dropLast 逐 Char 删，会留下 "ab"+高代理+"…" 的孤立代理（海报豆腐块）
        val text = "ab\uD83D\uDE00cd"
        val safe = PosterRenderer.ellipsizeByWidth(text, 45f, charMeasure)
        assertEquals("ab…", safe)
        assertFalse(
            "结果不得含孤立高代理",
            Character.isHighSurrogate(safe[safe.length - 2])
        )
    }

    @Test
    fun `V2 周报内容含时段条与金句但无日历热力`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val content = ReportFormat.toPosterContent(context, buildData())
        assertEquals(4, content.timeSegments.size)
        assertTrue("周报应有行为金句", content.goldenText.isNotBlank())
        assertTrue("周报不铺日历热力", content.calendarCells.isEmpty())
        assertTrue("周报绝对差文案存在", content.deltaAbsoluteText.isNotBlank())
        // 三主题均能渲染（含 V2 新模块）
        PosterTheme.values().forEach { PosterRenderer.render(content, it) }
    }

    @Test
    fun `V2 月报内容含日历热力与日均连续`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val zone = java.time.ZoneId.systemDefault()
        val monthData = buildData().copy(
            type = PeriodType.MONTH,
            rangeStart = java.time.LocalDate.of(2026, 11, 1).atStartOfDay(zone).toInstant().toEpochMilli()
        )
        val content = ReportFormat.toPosterContent(context, monthData)
        assertEquals(30, content.calendarCells.size)
        assertTrue("月报应有日均", content.dailyAverageText.isNotBlank())
        assertTrue("月报应有最长连续", content.longestStreakText.isNotBlank())
        PosterTheme.values().forEach { PosterRenderer.render(content, it) }
    }

    @Test
    fun `年报维持V1骨架不渲染V2新模块`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val yearData = buildData().copy(type = PeriodType.YEAR)
        val content = ReportFormat.toPosterContent(context, yearData)
        assertTrue("年报无时段条", content.timeSegments.isEmpty())
        assertTrue("年报无日历热力", content.calendarCells.isEmpty())
        assertTrue("年报无行为金句（保留趣味标签）", content.goldenText.isEmpty())
        assertTrue("年报保留趣味标签", content.funTag.isNotBlank())
        PosterTheme.values().forEach { PosterRenderer.render(content, it) }
    }

    @Test
    fun `A1 月报布局测量所有块不越界不重叠且顺序正确`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val zone = java.time.ZoneId.systemDefault()
        val monthData = buildData().copy(
            type = PeriodType.MONTH,
            rangeStart = java.time.LocalDate.of(2026, 11, 1).atStartOfDay(zone).toInstant().toEpochMilli(),
            // A1 极端情形：满配 3 首 Top
            topSongs = buildData().topSongs + TopSongRow(3L, "SongC", "ArtistZ", "Al", 1, null)
        )
        val content = ReportFormat.toPosterContent(context, monthData)
        // A1 极端情形：3 行金句 + 30 格热力 + 3 首 Top（全压缩到底仍须装进安全区）
        val goldenLines = listOf("第一行足够长的行为画像金句用于测量", "第二行足够长的行为画像金句", "第三行画像金句")
        val layout = PosterRenderer.measureLayout(content, goldenLines)

        assertEquals("极端情形 Top 必须保留 3 首，不得砍首数", 3, layout.topSongCount)
        assertTrue("月报总高须装进安全区(${PosterRenderer.SAFE_BOTTOM})，实测=${layout.totalHeight}", layout.fits)
        // 块按声明顺序自上而下，且前一块底边 <= 后一块顶边（不重叠）
        for (i in 1 until layout.blocks.size) {
            val prev = layout.blocks[i - 1]
            val cur = layout.blocks[i]
            assertTrue("块重叠: ${prev.name}->${cur.name}", prev.bottom <= cur.top)
        }
        assertEquals("月报必须含热力块", "heat", layout.blocks.first { it.name == "heat" }.name)
        assertTrue("热力格经压缩后仍为正尺寸", layout.heatCell > 0f)
        val topBlock = layout.blocks.first { it.name == "topSongs" }
        assertTrue("Top 卡底边不得越过安全区", topBlock.bottom <= PosterRenderer.SAFE_BOTTOM)
    }

    @Test
    fun `A1 周报年报布局同样不越界`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (type in listOf(PeriodType.WEEK, PeriodType.YEAR)) {
            val content = ReportFormat.toPosterContent(context, buildData().copy(type = type))
            val layout = PosterRenderer.measureLayout(content, emptyList())
            assertTrue("$type 总高须装进安全区，实测=${layout.totalHeight}", layout.fits)
        }
    }

    /** 确定性测量：每个字符（含省略号）宽 10px，便于纯 JVM 精确断言折行 */
    private val charMeasure: (String) -> Float = { it.length * 10f }

    @Test
    fun `B1 超长金句折行保留三行且末行省略号无静默丢字`() {
        val maxW = 50f // 每行 5 字
        val text = "听歌画像行为金句真的非常非常长超过三行".repeat(3)
        val lines = PosterRenderer.wrapTextByWidth(text, maxW, charMeasure)

        assertEquals("长文本须恰好 3 行", 3, lines.size)
        assertTrue("前两行拼接须是原串前缀", text.startsWith(lines[0] + lines[1]))
        assertTrue("第 3 行须以省略号结尾（提示截断，非静默丢字）", lines[2].endsWith("…"))
        for (line in lines) assertTrue("每行宽度不得超 maxW", charMeasure(line) <= maxW + 1f)
    }

    @Test
    fun `B1 短金句不折行且不加省略号`() {
        val lines = PosterRenderer.wrapTextByWidth("今天Loop得比昨天久", 800f, charMeasure)
        assertEquals("短文本单行", 1, lines.size)
        assertEquals("短文本原样返回", "今天Loop得比昨天久", lines[0])
        assertFalse("不应加省略号", lines[0].endsWith("…"))
    }

    @Test
    fun `A4 时段条空数据判据仅在全零时为真`() {
        val seg = { label: String, share: Float, level: Int ->
            ReportInsights.TimeSegment(label, share, level)
        }
        assertTrue(isTimeBarEmpty(listOf(
            seg("清晨", 0f, 1), seg("午后", 0f, 2), seg("晚间", 0f, 3), seg("深夜", 0f, 4)
        )))
        assertFalse(isTimeBarEmpty(listOf(
            seg("清晨", 0.25f, 1), seg("午后", 0.75f, 2)
        )))
        assertFalse(isTimeBarEmpty(emptyList()))
    }

    @Test
    fun `R11-16 折行末行截断不得拆开 emoji 代理对`() {
        // 每个 Char 宽 10px；emoji 🎤 是代理对（2 Char=20px）。
        // 第三行剩余 "ABC🎤XYZ" 在 maxW=50 下需截断，旧实现 dropLast(1)
        // 会把代理对拆半产出孤立高代理。
        val text = "第一行内容第二行内容ABC🎤XYZ"
        val lines = PosterRenderer.wrapTextByWidth(text, 50f, charMeasure)
        val last = lines.last()
        assertTrue("末行须以省略号结尾", last.endsWith("…"))
        for (c in last) {
            assertFalse("末行不得含孤立代理对字符", Character.isSurrogate(c))
        }
    }
}
