package com.kaze.newage.core.server

import com.kaze.newage.data.model.CoreType
import com.kaze.newage.core.server.ServerPreflightCheck.Fix
import com.kaze.newage.core.server.ServerPreflightCheck.Severity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 启动**前**体检。
 *
 * 与 [StartupDiagnostics]（事后看日志）互补：这里在拉起进程之前就把
 * **必然失败**的配置拦下来 —— 用户不用等 30 秒、翻日志、再来一遍。
 *
 * 每个用例都对应一种"用户点了启动才发现"的真实配置错误。
 */
class ServerPreflightCheckTest {

    private fun snap(
        coreType: CoreType = CoreType.VANILLA,
        mcVersion: String = "1.20.4",
        javaMajor: Int = 17,
        memoryMb: Int = 2048,
        port: Int = 25565,
        otherPorts: Set<Int> = emptySet(),
        eulaAccepted: Boolean? = true,
        coreJarExists: Boolean = true,
        coreJarBytes: Long = 5_000_000,
        freeDiskBytes: Long = 10L * 1024 * 1024 * 1024,
    ) = ServerPreflightCheck.Snapshot(
        coreType, mcVersion, javaMajor, memoryMb, port, otherPorts,
        eulaAccepted, coreJarExists, coreJarBytes, freeDiskBytes,
    )

    private fun ids(s: ServerPreflightCheck.Snapshot) =
        ServerPreflightCheck.check(s).map { it.id }

    // ══════════ 全部正常 ══════════

    @Test
    fun `配置正常时没有问题`() {
        assertTrue(ServerPreflightCheck.check(snap()).isEmpty())
    }

    @Test
    fun `hasBlocker 对空列表返回 false`() {
        assertFalse(ServerPreflightCheck.hasBlocker(emptyList()))
    }

    // ══════════ 核心 jar ══════════

    @Test
    fun `核心 jar 缺失是阻塞问题`() {
        val issues = ServerPreflightCheck.check(snap(coreJarExists = false))
        assertEquals(1, issues.size)
        assertEquals("core_missing", issues[0].id)
        assertEquals(Severity.BLOCKER, issues[0].severity)
        assertTrue(issues[0].fix is Fix.RedownloadCore)
    }

    @Test
    fun `核心 jar 只有几百字节是阻塞问题`() {
        // 下载失败留下的 HTML 错误页就是这个量级
        val issues = ServerPreflightCheck.check(snap(coreJarBytes = 500))
        assertTrue(issues.map { it.id }.contains("core_too_small"))
        assertEquals(Severity.BLOCKER, issues.first { it.id == "core_too_small" }.severity)
    }

    @Test
    fun `64KB 边界值不判为不完整`() {
        val s = snap(coreJarBytes = 64L * 1024L)
        assertFalse(ids(s).contains("core_too_small"))
    }

    // ══════════ Java 版本 ══════════

    @Test
    fun `Java 太低是阻塞问题并给正确目标版本`() {
        // MC 1.20.4 需要 Java 17
        val issues = ServerPreflightCheck.check(snap(mcVersion = "1.20.4", javaMajor = 8))
        val java = issues.firstOrNull { it.id == "java_too_old" }
        assertNotNull("应报 Java 版本问题", java)
        assertEquals(Severity.BLOCKER, java!!.severity)
        assertEquals(Fix.SetJava(17), java.fix)
        assertTrue("详情应说明需要什么版本: ${java.detail}", java.detail.contains("17"))
    }

    @Test
    fun `Java 正好够用时不报`() {
        assertFalse(ids(snap(mcVersion = "1.20.4", javaMajor = 17)).contains("java_too_old"))
    }

    @Test
    fun `Java 高于要求时不报`() {
        assertFalse(ids(snap(mcVersion = "1.20.4", javaMajor = 21)).contains("java_too_old"))
    }

    @Test
    fun `自定义 jar 跳过 Java 检查（无法推断要求）`() {
        val s = snap(coreType = CoreType.CUSTOM, mcVersion = "", javaMajor = 8)
        assertFalse("自定义 jar 不能假定要 17", ids(s).contains("java_too_old"))
    }

    @Test
    fun `mcVersion 为空时跳过 Java 检查`() {
        assertFalse(ids(snap(mcVersion = "", javaMajor = 8)).contains("java_too_old"))
    }

    // ══════════ 内存 ══════════

    @Test
    fun `内存低于下限是阻塞问题`() {
        val issues = ServerPreflightCheck.check(snap(memoryMb = 256))
        val mem = issues.firstOrNull { it.id == "memory_too_low" }
        assertNotNull(mem)
        assertEquals(Severity.BLOCKER, mem!!.severity)
        assertEquals(Fix.SetMemory(512), mem.fix)
    }

    @Test
    fun `内存低于推荐值是警告而不是阻塞`() {
        // 模组服推荐 2048+，配 1024 能跑但会卡
        val issues = ServerPreflightCheck.check(
            snap(coreType = CoreType.FORGE, memoryMb = 1024),
        )
        val warn = issues.firstOrNull { it.id == "memory_below_recommend" }
        assertNotNull("应给警告", warn)
        assertEquals(Severity.WARN, warn!!.severity)
        assertFalse("不该阻塞启动", ServerPreflightCheck.hasBlocker(issues))
    }

    @Test
    fun `内存充足时不报`() {
        assertFalse(ids(snap(memoryMb = 4096)).contains("memory_below_recommend"))
    }

    // ══════════ 端口 ══════════

    @Test
    fun `端口与其它实例冲突是阻塞问题`() {
        val issues = ServerPreflightCheck.check(snap(port = 25565, otherPorts = setOf(25565)))
        val p = issues.firstOrNull { it.id == "port_taken_by_other" }
        assertNotNull(p)
        assertEquals(Severity.BLOCKER, p!!.severity)
        assertTrue("应给一个空闲端口的修复", p.fix is Fix.SetPort)
    }

    @Test
    fun `换端口给的端口确实不在占用集合里`() {
        val issues = ServerPreflightCheck.check(snap(port = 25565, otherPorts = setOf(25565, 25566)))
        val fix = issues.first { it.id == "port_taken_by_other" }.fix as Fix.SetPort
        assertFalse("25566 也被占，不能建议它", fix.port in setOf(25565, 25566))
    }

    @Test
    fun `端口太小是阻塞问题且没有一键修复`() {
        val issues = ServerPreflightCheck.check(snap(port = 80))
        val p = issues.firstOrNull { it.id == "port_invalid" }
        assertNotNull(p)
        assertEquals(Severity.BLOCKER, p!!.severity)
        assertNull("1024 以下要 root，不给一键修复", p.fix)
    }

    @Test
    fun `端口 65536 越界也是阻塞问题`() {
        assertTrue(ids(snap(port = 65536)).contains("port_invalid"))
    }

    // ══════════ EULA ══════════

    @Test
    fun `未接受 EULA 是阻塞问题`() {
        val issues = ServerPreflightCheck.check(snap(eulaAccepted = false))
        val e = issues.firstOrNull { it.id == "eula_not_accepted" }
        assertNotNull(e)
        assertEquals(Severity.BLOCKER, e!!.severity)
        assertEquals(Fix.WriteEula, e.fix)
    }

    @Test
    fun `读不到 eula-txt 只是警告（首次启动会自动生成）`() {
        val issues = ServerPreflightCheck.check(snap(eulaAccepted = null))
        val e = issues.firstOrNull { it.id == "eula_unknown" }
        assertNotNull(e)
        assertEquals(Severity.WARN, e!!.severity)
    }

    // ══════════ 磁盘 ══════════

    @Test
    fun `磁盘空间不足是警告`() {
        val issues = ServerPreflightCheck.check(snap(freeDiskBytes = 100L * 1024 * 1024))
        val d = issues.firstOrNull { it.id == "disk_low" }
        assertNotNull(d)
        assertEquals(Severity.WARN, d!!.severity)
        assertNull("磁盘没法一键清，不给修复", d.fix)
    }

    @Test
    fun `磁盘空间未知（0）时不报`() {
        assertFalse(ids(snap(freeDiskBytes = 0)).contains("disk_low"))
    }

    // ══════════ 排序与聚合 ══════════

    @Test
    fun `多个阻塞问题同时存在时全部报出`() {
        val issues = ServerPreflightCheck.check(
            snap(
                mcVersion = "1.20.4", javaMajor = 8, memoryMb = 256,
                port = 80, eulaAccepted = false, coreJarExists = false,
            ),
        )
        val ids = issues.map { it.id }
        assertTrue(ids.contains("core_missing"))
        assertTrue(ids.contains("java_too_old"))
        assertTrue(ids.contains("memory_too_low"))
        assertTrue(ids.contains("port_invalid"))
        assertTrue(ids.contains("eula_not_accepted"))
        assertTrue("应全是阻塞问题", issues.all { it.severity == Severity.BLOCKER })
        assertTrue(ServerPreflightCheck.hasBlocker(issues))
    }

    @Test
    fun `BLOCKER 排在 WARN 前面`() {
        val issues = ServerPreflightCheck.check(
            snap(
                coreType = CoreType.FORGE, memoryMb = 1024,   // WARN
                eulaAccepted = false,                          // BLOCKER
            ),
        )
        assertEquals("阻塞项必须在前", Severity.BLOCKER, issues[0].severity)
    }

    @Test
    fun `每条问题都有可读标题`() {
        val issues = ServerPreflightCheck.check(
            snap(memoryMb = 256, port = 80, eulaAccepted = false, coreJarExists = false),
        )
        for (i in issues) {
            assertTrue("id=${i.id} 的标题不能为空", i.title.isNotBlank())
            assertFalse("id=${i.id} 的标题不该只是 id", i.title == i.id)
        }
    }

    // ══════════ 推荐内存与空闲端口 ══════════

    @Test
    fun `模组服推荐内存高于插件服`() {
        val modded = ServerPreflightCheck.recommendMemory("1.20.4", CoreType.FORGE)
        val plugin = ServerPreflightCheck.recommendMemory("1.20.4", CoreType.PAPER)
        assertTrue("模组服更吃内存: $modded vs $plugin", modded > plugin)
    }

    @Test
    fun `新版本 MC 推荐更多内存`() {
        val modern = ServerPreflightCheck.recommendMemory("1.21", CoreType.VANILLA)
        val legacy = ServerPreflightCheck.recommendMemory("1.12.2", CoreType.VANILLA)
        assertTrue("$modern 应 >= $legacy", modern >= legacy)
    }

    @Test
    fun `firstFreePort 跳过被占用的`() {
        assertEquals(25565, ServerPreflightCheck.firstFreePort(emptySet()))
        assertEquals(25566, ServerPreflightCheck.firstFreePort(setOf(25565)))
        assertEquals(25567, ServerPreflightCheck.firstFreePort(setOf(25565, 25566)))
    }

    @Test
    fun `firstFreePort 的起点被夹到合法范围`() {
        assertTrue(ServerPreflightCheck.firstFreePort(emptySet(), start = 80) >= 1024)
    }
}