package com.puretone.player.data.metadata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

/**
 * ID3v2 内嵌歌词解析测试。
 *
 * 用手工构造的 ID3 字节样本覆盖 [EmbeddedLyricsReader] 的解析路径：
 * v2.3 的 USLT、v2.4 的 SYLT、以及各种边界（无 ID3 头 / 空帧 / 非 mp3）。
 */
class EmbeddedLyricsReaderTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val reader = EmbeddedLyricsReader()

    @Test
    fun `E1 解析窗口 clamp 到读取上限以内`() {
        // ID3 头 6-9 字节是整个标签体长度，可被损坏文件声明到 syncsafe 上限。
        // 窗口 clamp 到 MAX_HEADER_BYTES-10：声明值再大也只分配这么多内存（D2 防护）。
        assertEquals(0, EmbeddedLyricsReader.tagParseWindow(0))
        assertEquals(-1.coerceAtMost(0), EmbeddedLyricsReader.tagParseWindow(-1))
        assertEquals(8 * 1024, EmbeddedLyricsReader.tagParseWindow(8 * 1024))
        assertEquals(512 * 1024 - 10, EmbeddedLyricsReader.tagParseWindow(512 * 1024))
        assertEquals(512 * 1024 - 10, EmbeddedLyricsReader.tagParseWindow(0x0FFF_FFFF))
    }

    @Test
    fun `D2 声明接近syncsafe上限的标签只分配窗口大小的内存`() {
        // 损坏 MP3 头可声明 0x0FFFFFFF（约 256MB）而实际只有几十字节；
        // 修复后按 clamp 后的窗口读取（不按声明值分配），且截断文件解析不出歌词。
        val file = temp.newFile("oversize.mp3")
        val header = ByteArray(10)
        header[0] = 'I'.code.toByte()
        header[1] = 'D'.code.toByte()
        header[2] = '3'.code.toByte()
        header[3] = 4 // v2.4：帧长按 syncsafe 解析
        for (i in 6..9) header[i] = 0x7F.toByte() // syncsafe 上限
        file.writeBytes(header + ByteArray(16))

        assertNull(reader.read(file.absolutePath))
    }

    @Test
    fun `E1 大封面标签体超读取上限不再整标签拒绝_前部USLT仍可读`() {
        // 现代 MP3 内嵌 1000×1000 封面时标签体常达 300-600KB：
        // 头部声明 600KB 标签体、实际文件在 USLT 之后即截断（模拟封面占位被略去）。
        // 旧实现 frameSizeAllowed(600KB)=false 整体 return null；修复后 clamp 继续
        // 解析前部 USLT。同时覆盖 E10：补读流首次即 EOF，head 前缀不丢弃。
        val lyrics = "大封面里的歌词"
        val uslt = usltFrame(text = lyrics, encoding = 3)
        val declaredTag = 600 * 1024
        val header = ByteArray(10)
        header[0] = 'I'.code.toByte()
        header[1] = 'D'.code.toByte()
        header[2] = '3'.code.toByte()
        header[3] = 3 // v2.3：标签体大小按普通大端解析
        header[6] = ((declaredTag shr 24) and 0xFF).toByte()
        header[7] = ((declaredTag shr 16) and 0xFF).toByte()
        header[8] = ((declaredTag shr 8) and 0xFF).toByte()
        header[9] = (declaredTag and 0xFF).toByte()
        val file = temp.newFile("bigcover.mp3")
        file.writeBytes(header + uslt)

        assertEquals(lyrics, reader.read(file.absolutePath))
    }

    @Test
    fun `解析 v2_3 的 USLT 帧`() {
        val file = temp.newFile("a.mp3")
        file.writeBytes(id3v23(usltFrame(text = "这是一句歌词", encoding = 3)))

        assertEquals("这是一句歌词", reader.read(file.absolutePath))
    }

    @Test
    fun `USLT 帧带内容描述时正确跳过`() {
        val file = temp.newFile("b.mp3")
        file.writeBytes(id3v23(usltFrame(text = "hello", encoding = 3, description = "desc")))

        assertEquals("hello", reader.read(file.absolutePath))
    }

    @Test
    fun `解析 v2_4 的 SYLT 逐词帧`() {
        val file = temp.newFile("c.mp3")
        file.writeBytes(id3v24(syltFrame(entries = listOf("第一行" to 1000L, "第二行" to 5000L))))

        val result = reader.read(file.absolutePath)

        assertTrue(result != null)
        assertTrue(result!!.contains("[00:01.00]第一行"))
        assertTrue(result.contains("[00:05.00]第二行"))
    }

    @Test
    fun `非 ID3 文件返回 null`() {
        val file = temp.newFile("d.mp3")
        file.writeBytes(ByteArray(64) { 0x41 })

        assertNull(reader.read(file.absolutePath))
    }

    @Test
    fun `只有 ID3 头但没有歌词帧返回 null`() {
        val file = temp.newFile("e.mp3")
        file.writeBytes(id3v23(ByteArray(0)))

        assertNull(reader.read(file.absolutePath))
    }

    @Test
    fun `不存在的文件返回 null`() {
        assertNull(reader.read("/no/such/file.mp3"))
        assertNull(reader.read(""))
    }

    /** 构造一个 ID3v2.3 文件：header + 帧数据 */
    private fun id3v23(frames: ByteArray): ByteArray = id3(frames, version = 3)

    /** 构造一个 ID3v2.4 文件：header（syncsafe 大小）+ 帧数据 */
    private fun id3v24(frames: ByteArray): ByteArray = id3(frames, version = 4)

    /**
     * 构造 ID3 文件头 + 帧区。
 *
     * 帧区是**原始字节**（不是字符串）：ID3 的时间戳等字段是二进制，
     * 若整段走字符编码会被破坏（如 0x88 被 UTF-8 编成 0xC2 0x88）。
     * 故帧区统一用 ByteArray 拼接，只有文本部分才编码。
     */
    private fun id3(frames: ByteArray, version: Int): ByteArray {
        val body = frames
        val header = ByteArray(10)
        header[0] = 'I'.code.toByte()
        header[1] = 'D'.code.toByte()
        header[2] = '3'.code.toByte()
        header[3] = version.toByte()
        header[4] = 0
        header[5] = 0
        if (version >= 4) {
            // v2.4：总大小用 syncsafe（每字节只用低 7 位）
            header[6] = ((body.size shr 21) and 0x7F).toByte()
            header[7] = ((body.size shr 14) and 0x7F).toByte()
            header[8] = ((body.size shr 7) and 0x7F).toByte()
            header[9] = (body.size and 0x7F).toByte()
        } else {
            // v2.3：总大小是普通大端
            header[6] = ((body.size shr 24) and 0xFF).toByte()
            header[7] = ((body.size shr 16) and 0xFF).toByte()
            header[8] = ((body.size shr 8) and 0xFF).toByte()
            header[9] = (body.size and 0xFF).toByte()
        }
        return header + body
    }

    /**
     * USLT 帧：编码(1) + 语言(3) + 内容描述(0 结尾) + 文本。
     *
     * 帧头为：4 字节 ID + 4 字节 size（普通大端，v2.3）+ 2 字节 flags。
     */
    private fun usltFrame(text: String, encoding: Int, description: String = ""): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            write(encoding)
            write("chi".toByteArray(Charsets.ISO_8859_1))
            write(description.toByteArray(Charsets.UTF_8))
            write(0)
            write(text.toByteArray(Charsets.UTF_8))
        }.toByteArray()
        return "USLT".toByteArray(Charsets.ISO_8859_1) + frameHeader(payload) + payload
    }

    /**
     * SYLT 帧：编码(1) + 语言(3) + 时间戳格式(1) + 内容类型(1) + 描述(0) + 文本/时间戳序列。
     *
     * 注意：文本按 UTF-8 编码，但 4 字节时间戳是**原始字节**，不经编码。
     */
    private fun syltFrame(entries: List<Pair<String, Long>>): ByteArray {
        val payload = ByteArrayOutputStream().apply {
            write(3) // 编码：UTF-8
            write("chi".toByteArray(Charsets.ISO_8859_1))
            write(2) // 时间戳格式：毫秒
            write(1) // 内容类型：歌词
            write(0) // 空的内容描述
            entries.forEach { (text, ms) ->
                write(text.toByteArray(Charsets.UTF_8))
                write(0)
                write(
                    byteArrayOf(
                        ((ms shr 24) and 0xFF).toByte(),
                        ((ms shr 16) and 0xFF).toByte(),
                        ((ms shr 8) and 0xFF).toByte(),
                        (ms and 0xFF).toByte()
                    )
                )
            }
        }.toByteArray()
        return "SYLT".toByteArray(Charsets.ISO_8859_1) + frameHeader(payload) + payload
    }

    @Test
    fun `R11-13 超大文件读取头大小不得溢出为负`() {
        // ≥2GiB 文件旧实现 file.length().toInt() 溢出为负 → ByteArray(负) 抛异常
        // 被吞成 null，超大音频永远读不到内嵌歌词。
        assertEquals(
            512 * 1024,
            EmbeddedLyricsReader.readHeadSize(3L * 1024 * 1024 * 1024)
        )
        assertEquals(64, EmbeddedLyricsReader.readHeadSize(64L))
        assertEquals(0, EmbeddedLyricsReader.readHeadSize(0L))
    }

    /** 帧头：4 字节 size（普通大端）+ 2 字节 flags */
    private fun frameHeader(payload: ByteArray): ByteArray {
        val size = payload.size
        return byteArrayOf(
            ((size shr 24) and 0xFF).toByte(),
            ((size shr 16) and 0xFF).toByte(),
            ((size shr 8) and 0xFF).toByte(),
            (size and 0xFF).toByte(),
            0,
            0
        )
    }
}
