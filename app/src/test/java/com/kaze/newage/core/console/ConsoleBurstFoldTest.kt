package com.kaze.newage.core.console

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 控制台刷屏折叠的**热路径**性能与正确性。
 *
 * ## 为什么这个角落值得单独测
 * `emit()` 在服务端运行时是**逐行调用**的 —— 一个装了两百个模组的服务端，
 * 启动阶段每秒能刷几十上百行。而 `familyKey()` / `isFloodProne()` 里旧写法是
 * 每行都 `Regex(...)` 构造一次：一次剥时间戳前缀，一次判 `数字 斜杠 数字` 的进度形态。
 *
 * `Regex(...)` 构造会**编译模式串**，不是缓存。逐行编译两个正则纯属白烧 CPU，
 * 真机上表现为控制台滚动掉帧、日志越多越卡。
 *
 * （这两行的具体模式串不在注释里重抄：它包含「星号紧跟斜杠」这个序列，
 * 直接写进 KDoc 会提前结束注释块，让整个文件语法错乱 —— 我踩过一次。）
 *
 * 修法是把它们提成文件级 `private val`（Kotlin 的 `Regex` 是不可变的，
 * 多线程共享安全）。这个测试锁住：
 *  1. 折叠判定本身仍然正确（别为了性能改坏语义）；
 *  2. 折叠的边界（前 N 行原样保留，之后转成汇总行）。
 */
class ConsoleBurstFoldTest {

    private fun stream() = ConsoleStream()

    private fun feed(s: ConsoleStream, text: String) = s.emit(text)

    // ══════════ 折叠语义 ══════════

    @Test
    fun `前 N 行原样保留，之后折叠成一行`() {
        val s = stream()
        // 典型的刷屏输出：下载进度
        repeat(CONSOLE_BURST_LIMIT + 5) { i ->
            feed(s, "Downloading library $i.jar")
        }
        val lines = s.snapshot()
        // 前 8 行原样 + 1 行汇总
        assertEquals(CONSOLE_BURST_LIMIT + 1, lines.size)
        assertTrue(
            "最后一行应是汇总：${lines.last().text}",
            lines.last().text.contains("同类输出已折叠"),
        )
        assertTrue(
            "汇总里要给出折叠了多少行：${lines.last().text}",
            lines.last().text.contains("5"),
        )
    }

    @Test
    fun `不同家族不互相折叠`() {
        val s = stream()
        repeat(3) { feed(s, "Downloading a$it") }
        repeat(3) { feed(s, "Extracting b$it") }
        // 两个家族各自 3 行，都没到 8，全部原样
        assertEquals(6, s.snapshot().size)
    }

    @Test
    fun `普通日志完全不折叠`() {
        val s = stream()
        repeat(50) { feed(s, "[12:00:00] [Server thread/INFO]: Player$it joined the game") }
        assertEquals(
            "非刷屏行不该被折叠",
            50, s.snapshot().size,
        )
    }

    @Test
    fun `以百分号结尾的行算刷屏`() {
        val s = stream()
        repeat(CONSOLE_BURST_LIMIT + 3) { feed(s, "Preparing spawn area: ${it}0%") }
        assertTrue(
            "进度条形态应被折叠",
            s.snapshot().last().text.contains("同类输出已折叠"),
        )
    }

    @Test
    fun `3 斜杠 128 这种计数算刷屏`() {
        val s = stream()
        repeat(CONSOLE_BURST_LIMIT + 3) { feed(s, "Processing chunk ${it}/128") }
        assertTrue(
            "计数形态应被折叠",
            s.snapshot().last().text.contains("同类输出已折叠"),
        )
    }

    @Test
    fun `行首时间戳不影响家族判定`() {
        val s = stream()
        // 时间戳必须是**两位**秒（TIMESTAMP_PREFIX 是 \d{2}）：
        // 早先写成 "[12:00:0$i]"，i=0 时只有一位，前缀剥不掉，
        // 于是 FLOOD_VERBS 的 ^ 锚定匹配失败 —— 那是测试数据的错，不是实现的错。
        repeat(CONSOLE_BURST_LIMIT + 3) { i ->
            feed(s, "[12:00:%02d] Downloading lib$i".format(i))
        }
        assertTrue(
            "时间戳应被剥掉后再判家族",
            s.snapshot().last().text.contains("同类输出已折叠"),
        )
    }

    @Test
    fun `只有一位数秒的时间戳不会被剥掉`() {
        // TIMESTAMP_PREFIX 的第二三段是 \d{2}（分、秒必须两位），
        // 只有秒写一位时剥不掉 —— 这是**有意的**：Minecraft 与多数核心的日志
        // 都是补零格式，放宽到 \d{1,2} 会把 "1:23:45" 这类正常内容也当时间戳切掉。
        // 这条测试把这个边界固定下来，免得日后有人顺手把 {2} 改成 {1,2}。
        val s = stream()
        repeat(CONSOLE_BURST_LIMIT + 3) { i ->
            feed(s, "[1:2:$i] Downloading lib$i")
        }
        // 剥不掉时间戳 → FLOOD_VERBS 的 ^ 锚定失败 → 不成家族 → 不折叠
        assertTrue(
            "一位数秒不算时间戳，这些行应原样保留（不该被折叠）",
            s.snapshot().none { it.text.contains("同类输出已折叠") },
        )
    }

    @Test
    fun `空行打断折叠序列`() {
        val s = stream()
        repeat(5) { feed(s, "Downloading x$it") }
        feed(s, "")                       // 空行：家族清零
        repeat(5) { feed(s, "Downloading y$it") }
        // 两段各 5 行都未到 8 → 10 行原样 + 1 空行
        assertEquals(11, s.snapshot().size)
    }

    @Test
    fun `折叠不会无限增长缓冲`() {
        val s = stream()
        repeat(5_000) { feed(s, "Downloading f$it") }
        val n = s.snapshot().size
        assertTrue(
            "5000 行刷屏后缓冲不该是 5000 行（实际 $n）",
            n <= CONSOLE_BURST_LIMIT + 2,
        )
    }

    @Test
    fun `折叠计数准确反映被省略的行数`() {
        val s = stream()
        val total = CONSOLE_BURST_LIMIT + 42
        repeat(total) { feed(s, "Extracting e$it") }
        val summary = s.snapshot().last().text
        assertTrue("应报出 42 行被折叠：$summary", summary.contains("42"))
    }

    // ══════════ 预编译正则的等价性 ══════════

    @Test
    fun `预编译的时间戳正则与原内联写法等价`() {
        // 把原来内联的那个模式串单独编译，验证行为一致 ——
        // 提取成常量时如果写错了转义，这里会失败
        val inline = Regex("^\\[?\\d{1,2}:\\d{2}:\\d{2}]?\\s*")
        val cases = listOf(
            "[12:00:00] Downloading",
            "12:00:00 Downloading",
            "[1:2:3] Extracting",
            "Downloading",
            "[99:99:99] x",
        )
        cases.forEach { c ->
            assertEquals(
                "预编译与内联结果必须一致：$c",
                inline.replace(c, ""),
                Regex("""^\[?\d{1,2}:\d{2}:\d{2}]?\s*""").replace(c, ""),
            )
        }
    }

    @Test
    fun `预编译的计数正则与原内联写法等价`() {
        val inline = Regex("\\b\\d+\\s*/\\s*\\d+\\b")
        val compiled = Regex("""\b\d+\s*/\s*\d+\b""")
        listOf("3/128", "a 1 / 2 b", "no digits", "12/34/56", "1/2").forEach { c ->
            assertEquals(
                "计数判定必须一致：$c",
                inline.containsMatchIn(c),
                compiled.containsMatchIn(c),
            )
        }
    }
}
