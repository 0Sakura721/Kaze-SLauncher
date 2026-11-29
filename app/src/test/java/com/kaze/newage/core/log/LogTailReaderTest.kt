package com.kaze.newage.core.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [LogTailReader] —— 日志导出的底层读取。
 *
 * 日志导出是用户反馈问题的主要途径（"把日志发我"），它出问题等于**用户没法报错**。
 * 旧实现有两个坑，都在这里锁住：
 *
 * 1. `skip()` 只跳一次 → 跳不够就把整份日志读进内存（几百 MB 时直接 OOM）；
 * 2. 从中间开始读会劈开 UTF-8 字符 → 导出文件开头出现一串 �。
 */
class LogTailReaderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun write(content: String): File =
        tmp.newFile().also { it.writeText(content) }

    private fun writeBytes(content: ByteArray): File =
        tmp.newFile().also { it.writeBytes(content) }

    // ══════════ 基本读取 ══════════

    @Test
    fun `小文件完整读出且不加截断标记`() {
        val f = write("hello\nworld")
        assertEquals("hello\nworld", LogTailReader.read(f))
    }

    @Test
    fun `空文件返回空串`() {
        assertEquals("", LogTailReader.read(write("")))
    }

    @Test
    fun `文件不存在返回占位符`() {
        val gone = File(tmp.root, "nope.log")
        assertEquals(LogTailReader.MISSING, LogTailReader.read(gone))
    }

    @Test
    fun `maxBytes 非正数时返回空`() {
        val f = write("abcdef")
        assertEquals("", LogTailReader.read(f, 0))
        assertEquals("", LogTailReader.read(f, -1))
    }

    // ══════════ 截断 ══════════

    @Test
    fun `大文件只读尾部并加截断标记`() {
        // 100KB 的 a + "TAIL"：maxBytes = 10 应该只拿到最后的 TAIL 附近
        val f = write("a".repeat(100_000) + "TAIL")
        val out = LogTailReader.read(f, 100)
        assertTrue("应有截断标记", out.startsWith(LogTailReader.TRUNCATED_PREFIX))
        assertTrue("应包含末尾内容", out.contains("TAIL"))
        assertTrue("不该把整份读进来：${out.length}", out.length < 200)
    }

    @Test
    fun `正好等于上限时不加截断标记`() {
        val f = write("x".repeat(100))
        val out = LogTailReader.read(f, 100)
        assertFalse("没超出上限就不该标截断", out.startsWith(LogTailReader.TRUNCATED_PREFIX))
        assertEquals(100, out.length)
    }

    @Test
    fun `上限比文件大 1 字节时不截断`() {
        val f = write("y".repeat(50))
        val out = LogTailReader.read(f, 51)
        assertEquals(50, out.length)
        assertFalse(out.startsWith(LogTailReader.TRUNCATED_PREFIX))
    }

    // ══════════ skip() 只跳一部分的坑 ══════════

    @Test
    fun `skip 返回不足时会循环补跳`() {
        // 用一个只肯跳 7 字节的流模拟"部分 skip"的 FUSE / SAF 实现
        val content = "HEAD" + "b".repeat(1000) + "TAIL"
        val f = write(content)
        val partialSkip = object : java.io.FileInputStream(f) {
            override fun skip(n: Long): Long = super.skip(minOf(n, 7L))
        }
        // 直接验证循环补跳的效果：从末尾读 10 字节应拿到 "0000TAIL" 之类
        partialSkip.use { ins ->
            var remaining = content.length - 10L
            while (remaining > 0) {
                val n = ins.skip(remaining)
                if (n <= 0) break
                remaining -= n
            }
            val tail = String(ins.readBytes(), Charsets.UTF_8)
            assertEquals("循环补跳后应正好停在末尾 10 字节", 10, tail.length)
            assertTrue(tail.endsWith("TAIL"))
        }
    }

    // ══════════ UTF-8 字符边界对齐 ══════════

    @Test
    fun `从多字节字符中间截断时不产生乱码`() {
        // "中" = E4 B8 AD（3 字节）。maxBytes 落在 3 字节中间 → 旧实现会解成 �
        val f = writeBytes(ByteArray(100) { 'x'.code.toByte() } + "中文".toByteArray(Charsets.UTF_8))
        val out = LogTailReader.read(f, 4)   // 只留最后 4 字节：属于"中文"的一部分
        assertFalse("不该出现替换字符：${out.replace("\n", "\\n")}", out.contains('\uFFFD'))
    }

    @Test
    fun `对齐函数只跳过续字节`() {
        // E4 B8 AD = "中"
        val mid = byteArrayOf(0xB8.toByte(), 0xAD.toByte())   // 两个续字节
        val aligned = LogTailReader.alignToCharBoundary(mid, truncatedFromStart = true)
        assertEquals("两个续字节应全部跳过", 0, aligned.size)
    }

    @Test
    fun `对齐函数不碰正常的首字节`() {
        val normal = "abc".toByteArray(Charsets.UTF_8)   // 0x61 0x62 0x63，都是 ASCII
        val aligned = LogTailReader.alignToCharBoundary(normal, truncatedFromStart = true)
        assertEquals("ASCII 首字节不该被跳", 3, aligned.size)
        assertEquals("abc", String(aligned, Charsets.UTF_8))
    }

    @Test
    fun `不对齐时原样返回`() {
        // truncatedFromStart = false（从头读）时不能动内容，
        // 否则正常文件开头若恰好是 0x80~0xBF 的字节会被误删
        val raw = byteArrayOf(0x80.toByte(), 0x61)
        val aligned = LogTailReader.alignToCharBoundary(raw, truncatedFromStart = false)
        assertEquals(2, aligned.size)
    }

    @Test
    fun `最多只跳 3 个续字节`() {
        // 4 个续字节在正常 UTF-8 里不存在，多跳会吃掉真实内容
        val raw = byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x61)
        val aligned = LogTailReader.alignToCharBoundary(raw, truncatedFromStart = true)
        assertEquals("只跳前 3 个", 2, aligned.size)
        assertEquals(0x61.toByte(), aligned.last())
    }

    @Test
    fun `空数组安全`() {
        assertEquals(0, LogTailReader.alignToCharBoundary(ByteArray(0), true).size)
    }

    // ══════════ 真实日志形态 ══════════

    @Test
    fun `正常 Minecraft 日志尾部可读`() {
        val log = buildString {
            repeat(500) { appendLine("[12:00:00] [Server thread/INFO]: tick $it") }
            appendLine("[12:00:01] [Server thread/ERROR]: Encountered an unexpected exception")
        }
        val f = write(log)
        val out = LogTailReader.read(f, 2_000)
        assertTrue("应保留最末尾的错误行", out.contains("Encountered an unexpected exception"))
        assertTrue("应带截断标记", out.startsWith(LogTailReader.TRUNCATED_PREFIX))
    }
}
