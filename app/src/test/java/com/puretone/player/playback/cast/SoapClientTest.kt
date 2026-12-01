package com.puretone.player.playback.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

/**
 * [SoapClient.readLimited] 单测（P1-3）。
 *
 * 恶意 LAN 设备可以无限返回响应体，旧 `readText()` 会一直读到 OOM。
 * 这里只用 ByteArrayInputStream 锁定「正常读 / 上限截断 / 边界」行为，不起 HTTP 连接。
 */
class SoapClientTest {

    @Test
    fun `小响应完整读取且保留UTF8中文`() {
        val xml = "<s:Fault><detail>设备不支持</detail></s:Fault>"
        assertEquals(xml, SoapClient.readLimited(xml.toByteArray(Charsets.UTF_8).inputStream()))
    }

    @Test
    fun `超出上限只保留前N字节`() {
        val big = ByteArray(1000) { 'a'.code.toByte() }
        assertEquals("a".repeat(10), SoapClient.readLimited(big.inputStream(), limit = 10))
    }

    @Test
    fun `恰好等于上限时完整返回`() {
        val body = "12345"
        assertEquals(body, SoapClient.readLimited(body.toByteArray().inputStream(), limit = 5))
    }

    @Test
    fun `空流返回空串`() {
        assertEquals("", SoapClient.readLimited(ByteArray(0).inputStream()))
    }

    @Test
    fun `上限为零时直接返回空串`() {
        assertEquals("", SoapClient.readLimited(ByteArray(100).inputStream(), limit = 0))
    }

    @Test
    fun `截断在多字节字符中间不抛异常`() {
        val text = "晴天".repeat(20)
        val bytes = text.toByteArray(Charsets.UTF_8)
        val result = SoapClient.readLimited(bytes.inputStream(), limit = 7)
        // 7 字节 = 两个完整汉字(6) + 第三个汉字的第一个字节，末尾应被替换为 U+FFFD
        assertTrue(result.isNotEmpty())
        assertTrue(result.startsWith("晴天"))
    }

    // --- F5：默认跟随重定向会绕过 SoapTargetPolicy 的首跳校验 ---

    @Test
    fun `连接显式禁止跟随重定向`() {
        // openConnection 只建对象不发包，纯 JVM 可锁定配置
        val connection = URL("http://example.com:80/ctrl").openConnection() as HttpURLConnection

        SoapClient.configureConnection(connection)

        assertFalse("必须关闭重定向，否则 3xx 目标未过策略校验", connection.instanceFollowRedirects)
        assertEquals(3_000, connection.connectTimeout)
        assertEquals(6_000, connection.readTimeout)
    }

    // --- F11：接收侧实体解码，与 escape() 对称 ---

    @Test
    fun `xmlValue解码controlURL中的实体`() {
        val xml = "<root><controlURL>/ctrl?id=1&amp;sid=2</controlURL></root>"
        assertEquals("/ctrl?id=1&sid=2", SoapClient.xmlValue(xml, "controlURL"))
    }

    @Test
    fun `实体解码先命名后amp避免二次解码`() {
        // &amp;lt; 正确结果是字面量 "&lt;"，不是 "<"
        assertEquals("&lt;", SoapClient.unescapeXml("&amp;lt;"))
        assertEquals(
            listOf('\'', '"', '>', '<', '&').joinToString(""),
            SoapClient.unescapeXml("&apos;&quot;&gt;&lt;&amp;")
        )
    }

    @Test
    fun `数字实体解码且非法码点原样保留`() {
        assertEquals("A", SoapClient.unescapeXml("&#65;"))
        assertEquals("B", SoapClient.unescapeXml("&#x42;"))
        assertEquals("&#99999999;", SoapClient.unescapeXml("&#99999999;"))
    }

    @Test
    fun `E7 amp包裹的数字实体不二次解码`() {
        // &amp;#65; 的字面值是 "&#65;"——旧实现串联 replace 把数字实体排在 &amp; 之后，
        // 会先解出 &#65; 再被数字实体正则二次解码成 "A"
        assertEquals("&#65;", SoapClient.unescapeXml("&amp;#65;"))
        assertEquals("&#x41;", SoapClient.unescapeXml("&amp;#x41;"))
        // 同理：&#x26; 恰好解出一个 &，产出字符不得被重新解释
        assertEquals("&lt;", SoapClient.unescapeXml("&#x26;lt;"))
    }

    @Test
    fun `E7 增补平面 emoji 与非法码点`() {
        assertEquals("\uD83D\uDE00", SoapClient.unescapeXml("&#128512;"))
        assertEquals("\uD83D\uDE00", SoapClient.unescapeXml("&#x1F600;"))
        // 码点 0 与代理区不产出 NUL / 孤立代理，原样保留
        assertEquals("&#0;", SoapClient.unescapeXml("&#0;"))
        assertEquals("&#xD800;", SoapClient.unescapeXml("&#xD800;"))
    }

    @Test
    fun `E7 十六进制大写X前缀与无分号长体按字面保留`() {
        assertEquals("B", SoapClient.unescapeXml("&#X42;"))
        // 无分号结尾的 & 不得吞掉后续字符
        assertEquals("&amp", SoapClient.unescapeXml("&amp"))
    }

    // --- P2-3 第三处：目标校验必须发生在 openConnection() 之前 ---

    @Test
    fun `非http目标直接拒绝并落诊断且不发包`() {
        val lines = mutableListOf<String>()
        val r = SoapClient.get("file:///etc/passwd", diagnostic = { lines += it })
        assertEquals(-1, r.status)
        assertTrue(r.body.startsWith("blocked-target reason="))
        assertEquals(1, lines.size)
        assertTrue(lines.single().startsWith("soap-target reject "))
        assertTrue(lines.single().contains("reason=bad-scheme"))
    }

    @Test
    fun `环回目标在纯JVM单测里不注入诊断也能安全拒绝`() {
        // 不传 diagnostic：验证拒绝分支不触碰 CastNetworkLog（首行是 Log.i）
        val r = SoapClient.get("http://127.0.0.1:8080/admin")
        assertEquals(-1, r.status)
        assertTrue(r.body.contains("reason=loopback"))
    }

    @Test
    fun `纯数字主机绕过写法被拒绝`() {
        val r = SoapClient.get("http://2130706433:8080/admin")
        assertEquals(-1, r.status)
        assertTrue(r.body.contains("reason=numeric-host"))
    }

    @Test
    fun `post同样走目标校验`() {
        val r = SoapClient.post("http://[fe80::1:8200/ctrl", "act", "<x/>")
        assertEquals(-1, r.status)
        assertTrue(r.body.contains("reason=bad-ipv6-bracket"))
    }

    @Test
    fun `UNVERIFIED目标只留痕不拒绝且不改Result语义`() {
        // 域名会被放行到 openConnection()；这里只验证判定本身，不发网络请求。
        val d = SoapTargetPolicy.verify("http://tv.local:8200/desc.xml")
        assertEquals(SoapTargetPolicy.Verdict.UNVERIFIED, d.verdict)
        assertEquals("domain-host", d.reason)
    }
}
