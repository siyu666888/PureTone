package com.puretone.player.data.metadata

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R12-2：内嵌歌词规范化判据。
 *
 * ID3v2.4 SYLT 产出的是「时间戳 + 正文」的行（`[00:01.00]第一行`），
 * 旧实现用 `Regex.matches()` 要求整行完全匹配，把它误判成纯文本再套一层时间戳，
 * 时间轴整体错乱；且本地渠道优先，错误结果会挡住在线正确歌词。
 */
class LocalLyricsProviderNormalizeTest {

    @Test
    fun `SYLT已带时间戳的行必须原样返回`() {
        // normalize 开头会 trim() 掉首尾空白；只断言「时间戳 + 正文」未被二次套壳。
        val sylt = "[00:01.00]第一行\n[00:05.00]第二行"
        assertEquals(sylt, normalizeEmbeddedLyrics(sylt, 60_000L))
    }

    @Test
    fun `时间戳后带正文不得被二次均排`() {
        val out = normalizeEmbeddedLyrics("[01:02.34]副歌", 60_000L)
        assertEquals("[01:02.34]副歌", out)
    }

    @Test
    fun `纯文本仍按歌曲时长均排为伪LRC`() {
        val out = normalizeEmbeddedLyrics("甲\n乙", 7_000L)
        assertEquals("[00:00.00]甲\n[00:03.50]乙\n", out)
    }

    @Test
    fun `空文本返回空串`() {
        assertEquals("", normalizeEmbeddedLyrics("  \n ", 10_000L))
    }
}
