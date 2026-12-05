package com.kaze.newage.core.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MCP 服务端的**端口候选集**。
 *
 * [McpPorts.bind] 里有真实 socket 操作，单测跑不了；但"该试哪些端口、顺序如何"
 * 是最容易写错的部分，且错了的表现很难查：
 *
 * - `preferred` 落在范围里被**试两次** → 白等一次超时；
 * - `rangeStart > rangeEnd` 时展开出一个**倒序/空**范围；
 * - 上界超过 65535 时整段被丢弃 → 明明配了范围却一个端口都不试，
 *   抛出的还是"端口配置无效"这种看不出真正原因的话。
 */
class McpPortsTest {

    // ══════════ 基本顺序 ══════════

    @Test
    fun `preferred 排第一`() {
        val c = McpPorts.candidates(8080, 9000, 9002)
        assertEquals(8080, c.first())
    }

    @Test
    fun `范围按升序接在 preferred 之后`() {
        val c = McpPorts.candidates(8080, 9000, 9002)
        assertEquals(listOf(8080, 9000, 9001, 9002), c)
    }

    @Test
    fun `preferred 落在范围里不重复`() {
        val c = McpPorts.candidates(9001, 9000, 9002)
        assertEquals(
            "preferred 在范围内时应只出现一次",
            listOf(9001, 9000, 9002), c,
        )
        assertEquals("不能有重复", c.size, c.toSet().size)
    }

    // ══════════ 非法输入 ══════════

    @Test
    fun `preferred 越界时被跳过`() {
        // 低于 1024 需要特权，不该尝试
        assertTrue("80 不该出现", 80 !in McpPorts.candidates(80, 9000, 9001))
        // 高于 65535 不是合法端口
        assertTrue("70000 不该出现", 70_000 !in McpPorts.candidates(70_000, 9000, 9001))
        assertEquals(listOf(9000, 9001), McpPorts.candidates(80, 9000, 9001))
    }

    @Test
    fun `范围起点非法时整段跳过`() {
        // rangeStart < 1024 → 不展开（否则会去试特权端口，必然失败）
        assertEquals(listOf(8080), McpPorts.candidates(8080, 80, 90))
    }

    @Test
    fun `范围倒序时跳过`() {
        assertEquals(listOf(8080), McpPorts.candidates(8080, 9005, 9000))
    }

    @Test
    fun `范围起止相等时只含一个端口`() {
        assertEquals(listOf(8080, 9000), McpPorts.candidates(8080, 9000, 9000))
    }

    @Test
    fun `范围上界超 65535 时截断而不是整段丢弃`() {
        // 用户手填 "9000..99999"：应把 9000..65535 都算进来，
        // 而不是因为上界非法就一个都不试（那样报"端口配置无效"会让人摸不着头脑）
        val c = McpPorts.candidates(0, 65_534, 99_999)
        assertEquals(listOf(65_534, 65_535), c)
    }

    @Test
    fun `全部非法时返回空列表`() {
        assertTrue(McpPorts.candidates(0, 0, 0).isEmpty())
        assertTrue(McpPorts.candidates(70_000, 10, 20).isEmpty())
        assertTrue(McpPorts.candidates(-1, 70_000, 70_001).isEmpty())
    }

    // ══════════ 常量约定 ══════════

    @Test
    fun `端口区间常量与服务端端口约定一致`() {
        assertEquals(1024, McpPorts.PORT_MIN)
        assertEquals(65535, McpPorts.PORT_MAX)
    }

    @Test
    fun `默认绑定所有网卡`() {
        // 外部 AI 靠局域网进来，默认必须是 0.0.0.0；
        // 改成 127.0.0.1 会让"手机上的 MCP 服务"在外部客户端看来完全不可达
        assertEquals("0.0.0.0", McpPorts.DEFAULT_BIND_ADDRESS)
    }
}
