package com.kaze.newage.core.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 正文流里的 think 标签状态机。
 *
 * ## 为什么必须测
 * 它处理的是**流式增量的边界**，而边界恰恰是最容易错的地方：
 *
 * - 标签被切成半截（SSE 按 chunk 到达，切在哪完全随机）；
 * - 正文里有数学比较 `a 小于 b`，不能被当成标签开头吃掉；
 * - 开标签一直不闭合；
 * - 服务商同时给 reasoning_content 和正文里的内联推理段。
 *
 * 任何一处错了，用户看到的就是气泡里冒出半截标签，或者整段思考漏进正文。
 */
class AiThinkParserTest {

    /** 收集所有语义块 */
    private class Collector {
        val blocks = mutableListOf<Pair<Boolean, String>>()
        val parser = AiThinkParser { thinking, text -> blocks += thinking to text }

        /** 正文（thinking=false 的部分拼接） */
        fun body(): String = blocks.filter { !it.first }.joinToString("") { it.second }

        /** 思考（thinking=true 的部分拼接） */
        fun reasoning(): String = blocks.filter { it.first }.joinToString("") { it.second }
    }

    private companion object {
        // 用常量拼标签，避免任何一层转义把尖括号吃掉
        const val T_OPEN = "\u003cthink\u003e"
        const val T_CLOSE = "\u003c/think\u003e"
        const val TH_OPEN = "\u003cthinking\u003e"
        const val TH_CLOSE = "\u003c/thinking\u003e"

        /** 为了可读性，把常量插进模板 */
        fun s(vararg parts: String) = parts.joinToString("")
    }

    // ══════════ 没有标签：原样输出 ══════════

    @Test
    fun `没有标签的正文原样输出`() {
        val c = Collector()
        c.parser.accept("Hello world")
        assertEquals("Hello world", c.body())
        assertEquals("", c.reasoning())
    }

    @Test
    fun `分段喂入的普通文本拼接完整`() {
        val c = Collector()
        listOf("Hel", "lo ", "wor", "ld").forEach { c.parser.accept(it) }
        assertEquals("Hello world", c.body())
    }

    @Test
    fun `空 chunk 被忽略`() {
        val c = Collector()
        c.parser.accept("")
        assertTrue(c.blocks.isEmpty())
    }

    // ══════════ 基本切分 ══════════

    @Test
    fun `单个 chunk 里的 think 段被切走`() {
        val c = Collector()
        c.parser.accept(s("Before ", T_OPEN, "my reasoning", T_CLOSE, " After"))
        assertEquals("Before  After", c.body())
        assertTrue("思考应含 my reasoning：${c.reasoning()}", c.reasoning().contains("my reasoning"))
    }

    @Test
    fun `thinking 长标签同样被识别`() {
        val c = Collector()
        c.parser.accept(s("A ", TH_OPEN, "inner", TH_CLOSE, " B"))
        assertEquals("A  B", c.body())
        assertEquals("inner", c.reasoning())
    }

    @Test
    fun `只有思考没有正文`() {
        val c = Collector()
        c.parser.accept(s(T_OPEN, "only thinking", T_CLOSE))
        assertEquals("", c.body())
        assertEquals("only thinking", c.reasoning())
    }

    // ══════════ 跨 chunk 的半截标签（核心难点）══════════

    @Test
    fun `开标签被切成两半时仍能识别`() {
        val c = Collector()
        c.parser.accept(s("Hello ", T_OPEN.substring(0, 4)))   // "Hello <thi"
        c.parser.accept(s(T_OPEN.substring(4), "reason"))      // "nk>reason"
        assertEquals("Hello ", c.body())
        assertEquals("reason", c.reasoning())
    }

    @Test
    fun `闭标签被切成两半时仍能识别`() {
        val c = Collector()
        c.parser.accept(s(T_OPEN, "思考"))
        c.parser.accept(T_CLOSE.substring(0, 4))               // "</th"
        c.parser.accept(s(T_CLOSE.substring(4), "正文"))        // "ink>正文"
        assertEquals("正文", c.body())
        assertTrue(c.reasoning().contains("思考"))
    }

    @Test
    fun `逐字符喂入也能正确切分`() {
        // 最极端的切分：每个字符一个 chunk
        val c = Collector()
        s("A ", T_OPEN, "R", T_CLOSE, " B").forEach { c.parser.accept(it.toString()) }
        assertEquals("A  B", c.body())
        assertEquals("R", c.reasoning())
    }

    @Test
    fun `标签残片不会出现在正文里`() {
        val c = Collector()
        c.parser.accept(s("x ", T_OPEN.substring(0, 4)))
        c.parser.accept(s(T_OPEN.substring(4), "y"))
        assertFalse("正文不该含半截标签：${c.body()}", c.body().contains(T_OPEN.substring(0, 4)))
    }

    // ══════════ 非标签的尖括号 ══════════

    @Test
    fun `数学比较 a 小于 b 不被当成标签`() {
        val c = Collector()
        c.parser.accept("if a " + chr(60) + " b then")
        assertEquals("if a " + chr(60) + " b then", c.body())
        assertEquals("", c.reasoning())
    }

    @Test
    fun `未知尖括号标签原样保留`() {
        val c = Collector()
        c.parser.accept(s(chr(60), "div", chr(62), "html", chr(60), "/div", chr(62)))
        assertTrue("html 内容应保留：${c.body()}", c.body().contains("html"))
    }

    @Test
    fun `孤立的左尖括号在结尾被丢弃`() {
        // 流结束时半截标签直接丢 —— 它不是用户该看到的回答
        val c = Collector()
        c.parser.accept("text " + chr(60))
        c.parser.finish()
        assertFalse("正文不该以半截标签结尾：${c.body()}", c.body().endsWith(chr(60)))
    }

    // ══════════ 孤立的闭标签（真实上游会这样）══════════

    @Test
    fun `正文里的孤立闭标签被丢弃而不是显示出来`() {
        // 真实场景：服务商只回了半段推理（或上游把 think 段截断），
        // 正文里只剩一个 `</think>` 闭标签。
        // 旧实现只按当前状态查 OPEN_TAGS，闭标签不在其中 → 被原样并入正文 →
        // 用户气泡里直接看到这串标签字。
        val c = Collector()
        c.parser.accept(s("正文", T_CLOSE))
        assertEquals("正文", c.body())
    }

    @Test
    fun `思考段里的孤立开标签按继续思考处理`() {
        // 上游重复发开标签（分段推理）时不该把内容漏回正文
        val c = Collector()
        c.parser.accept(s(T_OPEN, "第一段", T_OPEN, "第二段", T_CLOSE, "正文"))
        assertEquals("正文", c.body())
        val r = c.reasoning()
        assertTrue("应含第一段：$r", r.contains("第一段"))
        assertTrue("应含第二段：$r", r.contains("第二段"))
    }

    @Test
    fun `孤立闭标签不产生空的思考块`() {
        val c = Collector()
        c.parser.accept(s(T_CLOSE, "纯正文"))
        assertEquals("纯正文", c.body())
        assertEquals("不该有思考内容", "", c.reasoning())
    }

    // ══════════ 未闭合 ══════════

    @Test
    fun `开标签一直不闭合时已收到的都算思考`() {
        // 与 AiSuggestion.splitThinking 语义一致：不漏回正文
        val c = Collector()
        c.parser.accept(s("正文", T_CLOSE))
        c.parser.accept(s(T_OPEN, "永远不闭合"))
        c.parser.finish()
        assertEquals("正文", c.body())
        assertEquals("永远不闭合", c.reasoning())
    }

    @Test
    fun `finish 后 inThinking 反映真实状态`() {
        val c = Collector()
        c.parser.accept("indefinite")
        assertFalse("未开标签时不在思考", c.parser.inThinking)
        c.parser.accept(s(T_OPEN, " 思考"))
        assertTrue("开了标签后应在思考", c.parser.inThinking)
    }

    @Test
    fun `未闭合的思考内容在 accept 阶段已经流出`() {
        // finish() 不该补发任何东西 —— 内容早就走 reasoning 了
        val c = Collector()
        c.parser.accept(s(T_OPEN, "思考内容"))
        val before = c.blocks.size
        c.parser.finish()
        assertEquals("finish 不该产生新块", before, c.blocks.size)
    }

    @Test
    fun `重复 finish 安全`() {
        val c = Collector()
        c.parser.accept("abc")
        c.parser.finish()
        c.parser.finish()
        assertEquals("abc", c.body())
    }

    // ══════════ 多个思考段 ══════════

    @Test
    fun `两段思考被分别收集`() {
        val c = Collector()
        c.parser.accept(
            s("正文1 ", T_OPEN, "思考A", T_CLOSE, "正文2 ", T_OPEN, "思考B", T_CLOSE, "正文3"),
        )
        assertEquals("正文1 正文2 正文3", c.body())
        val r = c.reasoning()
        assertTrue("应含 思考A：$r", r.contains("思考A"))
        assertTrue("应含 思考B：$r", r.contains("思考B"))
    }

    // ══════════ mergeReasoning ══════════

    @Test
    fun `mergeReasoning 全空返回 null`() {
        assertNull(mergeReasoning())
        assertNull(mergeReasoning(null, null))
        assertNull(mergeReasoning("", "   ", null))
    }

    @Test
    fun `mergeReasoning 单值原样返回`() {
        assertEquals("abc", mergeReasoning("abc"))
        assertEquals("abc", mergeReasoning(null, "abc", ""))
    }

    @Test
    fun `mergeReasoning 两段不同内容按顺序拼接`() {
        assertEquals("A\n\nB", mergeReasoning("A", "B"))
    }

    @Test
    fun `mergeReasoning 完全相同的内容只留一份`() {
        // 有的网关把同一段推理同时塞进 reasoning_content 和正文的内联段
        assertEquals("same", mergeReasoning("same", "same"))
    }

    @Test
    fun `mergeReasoning 后者是前者的子串时只留长的`() {
        assertEquals("longer text", mergeReasoning("longer text", "text"))
    }

    @Test
    fun `mergeReasoning 前者是后者的子串时替换成长的`() {
        // 这是 removeAll 那条分支：短的在列表里，长的进来要把短的挤掉
        assertEquals("longer text", mergeReasoning("text", "longer text"))
    }

    @Test
    fun `mergeReasoning 三段去重`() {
        assertEquals("A\n\nB", mergeReasoning("A", "B", "A"))
    }

    @Test
    fun `mergeReasoning 空白被 trim 掉`() {
        assertEquals("A\n\nB", mergeReasoning("  A  ", "  B  "))
    }

    // Kotlin 里没有全局 chr()，用这个私有帮助函数
    private fun chr(code: Int): String = code.toChar().toString()
}
