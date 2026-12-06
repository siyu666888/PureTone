package com.puretone.player.widget

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.xmlpull.v1.XmlPullParser

/**
 * R12-6：小部件最小宽度的资源回归。
 *
 * 48dp 命中区下固定内容宽 = 封面 56 + 间隔 12 + 3×48 = 212dp；旧的 180dp
 * 会把文字列挤到 0 宽并裁掉「下一首」。这里直接读 appwidget-provider 的真实资源，
 * 防止后续调整命中区时忘记同步最小尺寸声明。
 */
@RunWith(RobolectricTestRunner::class)
class WidgetInfoResourceTest {

    @Test
    fun `最小宽度必须容纳48dp控制键的固定内容宽`() {
        val res = RuntimeEnvironment.getApplication().resources
        val parser = res.getXml(com.puretone.player.R.xml.puretone_widget_info)
        val androidNs = "http://schemas.android.com/apk/res/android"
        var minWidth: String? = null
        var minResizeWidth: String? = null
        try {
            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG && parser.name == "appwidget-provider") {
                    minWidth = parser.getAttributeValue(androidNs, "minWidth")
                    minResizeWidth = parser.getAttributeValue(androidNs, "minResizeWidth")
                    break
                }
                parser.next()
            }
        } finally {
            parser.close()
        }
        // Robolectric 编译资源后会把 260dp 规整成 260.0dip，按数值断言而非原始字符串。
        assertEquals(260f, dpValue(minWidth), 0.01f)
        assertEquals(260f, dpValue(minResizeWidth), 0.01f)
    }

    private fun dpValue(raw: String?): Float =
        Regex("""(\d+(?:\.\d+)?)(?:dp|dip)?""")
            .matchEntire(raw ?: "")
            ?.groupValues
            ?.getOrNull(1)
            ?.toFloatOrNull()
            ?: -1f
}
