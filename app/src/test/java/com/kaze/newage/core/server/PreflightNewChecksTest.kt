package com.kaze.newage.core.server

import com.kaze.newage.data.model.CoreType
import com.kaze.newage.core.server.ServerPreflightCheck.Severity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.11.2 体检新增的三项能力。
 *
 * ## 1. jar 魔数校验（`core_not_zip`）
 * 旧实现只判「字节数 < 64KB」。但镜像返回 HTML 错误页时文件常有几十 KB ——
 * "文件不存在"、"服务维护中"都被包成 200 + HTML，存成 `.jar` 后大小正常，
 * 于是体检放行，服务端起来就报 `invalid or corrupt jarfile`。
 *
 * ## 2. 端口被**本机其它进程**占用（`port_used_by_system`）
 * 旧实现只比对「本应用其它实例的端口」。手机上有别的服务、或上一次崩掉残留的
 * 服务端进程占着 25565 时，体检完全看不见。
 *
 * ## 3. 磁盘分两档
 * 只剩几十 MB 时服务端写世界会失败，把世界写坏是**不可逆**的 —— 该拦下来（BLOCKER），
 * 而不是像旧实现那样一律 WARN。
 */
class PreflightNewChecksTest {

    private fun snap(
        coreJarExists: Boolean = true,
        coreJarBytes: Long = 5_000_000,
        coreJarLooksLikeZip: Boolean? = null,
        port: Int = 25565,
        otherPorts: Set<Int> = emptySet(),
        portUsedBySystem: Boolean = false,
        freeDiskBytes: Long = 10L * 1024 * 1024 * 1024,
        eulaAccepted: Boolean? = true,
        memoryMb: Int = 2048,
        javaMajor: Int = 17,
        mcVersion: String = "1.20.4",
        coreType: CoreType = CoreType.PAPER,
    ) = ServerPreflightCheck.Snapshot(
        coreType = coreType, mcVersion = mcVersion, javaMajor = javaMajor,
        memoryMb = memoryMb, port = port, otherPorts = otherPorts,
        eulaAccepted = eulaAccepted, coreJarExists = coreJarExists,
        coreJarBytes = coreJarBytes, freeDiskBytes = freeDiskBytes,
        coreJarLooksLikeZip = coreJarLooksLikeZip, portUsedBySystem = portUsedBySystem,
    )

    // ══════════ 1. jar 魔数 ══════════

    @Test
    fun `字节数够大但魔数不对时判为无效 jar`() {
        // 200KB 的 HTML 错误页，存成 .jar
        val issues = ServerPreflightCheck.check(
            snap(coreJarBytes = 200_000, coreJarLooksLikeZip = false),
        )
        val i = issues.firstOrNull { it.id == "core_not_zip" }
        assertTrue("应命中 core_not_zip", i != null)
        assertTrue(ServerPreflightCheck.hasBlocker(issues))
        assertTrue("应提供重新下载", i!!.fix == ServerPreflightCheck.Fix.RedownloadCore)
    }

    @Test
    fun `魔数正确时不报错`() {
        val issues = ServerPreflightCheck.check(
            snap(coreJarBytes = 40_000_000, coreJarLooksLikeZip = true),
        )
        assertFalse(issues.any { it.id.startsWith("core_") })
        assertFalse(ServerPreflightCheck.hasBlocker(issues))
    }

    @Test
    fun `魔数未知时不误判`() {
        // 读不到文件头（权限等）时不能凭猜测判成损坏
        val issues = ServerPreflightCheck.check(
            snap(coreJarBytes = 40_000_000, coreJarLooksLikeZip = null),
        )
        assertFalse(issues.any { it.id == "core_not_zip" })
    }

    @Test
    fun `太小优先报不完整而不是魔数错`() {
        // 空文件没有魔数可言，先报更准确的那条
        val issues = ServerPreflightCheck.check(
            snap(coreJarBytes = 100, coreJarLooksLikeZip = false),
        )
        assertTrue(issues.any { it.id == "core_too_small" })
        assertFalse("不该同时报两条", issues.any { it.id == "core_not_zip" })
    }

    @Test
    fun `looksLikeZip 只认两种合法头`() {
        // PK\x03\x04 有内容的 ZIP
        assertTrue(ServerPreflightCheck.looksLikeZip(byteArrayOf(0x50, 0x4B, 0x03, 0x04)))
        // PK\x05\x06 空档案（合法）
        assertTrue(ServerPreflightCheck.looksLikeZip(byteArrayOf(0x50, 0x4B, 0x05, 0x06)))
        // HTML 开头
        assertFalse(ServerPreflightCheck.looksLikeZip("<htm".toByteArray()))
        // PK 但类型不对：分卷 07 08、中央目录 01 02 出现在开头说明文件被截断
        assertFalse(ServerPreflightCheck.looksLikeZip(byteArrayOf(0x50, 0x4B, 0x07, 0x08)))
        assertFalse(ServerPreflightCheck.looksLikeZip(byteArrayOf(0x50, 0x4B, 0x01, 0x02)))
        // 不够 4 字节
        assertFalse(ServerPreflightCheck.looksLikeZip(byteArrayOf(0x50, 0x4B)))
        assertFalse(ServerPreflightCheck.looksLikeZip(ByteArray(0)))
    }

    // ══════════ 2. 端口被本机其它进程占用 ══════════

    @Test
    fun `端口被系统占用时拦下并建议换端口`() {
        val issues = ServerPreflightCheck.check(snap(port = 25565, portUsedBySystem = true))
        val i = issues.firstOrNull { it.id == "port_used_by_system" }
        assertTrue("应命中 port_used_by_system", i != null)
        assertTrue(ServerPreflightCheck.hasBlocker(issues))
        val fix = i!!.fix
        assertTrue("应提供改端口", fix is ServerPreflightCheck.Fix.SetPort)
        assertTrue(
            "建议端口不能还是 25565（还被占着）",
            (fix as ServerPreflightCheck.Fix.SetPort).port != 25565,
        )
    }

    @Test
    fun `端口被其它实例占用优先报实例冲突`() {
        // 两种情况同时成立时，报"和其它实例冲突"更准确（用户能自己去改那个实例）
        val issues = ServerPreflightCheck.check(
            snap(port = 25565, otherPorts = setOf(25565), portUsedBySystem = true),
        )
        assertTrue(issues.any { it.id == "port_taken_by_other" })
        assertFalse("不该同时报两条端口问题", issues.any { it.id == "port_used_by_system" })
    }

    @Test
    fun `端口没被占用时不报`() {
        val issues = ServerPreflightCheck.check(snap(port = 25565, portUsedBySystem = false))
        assertFalse(issues.any { it.id.startsWith("port_") })
    }

    @Test
    fun `非法端口优先于占用检查`() {
        val issues = ServerPreflightCheck.check(
            snap(port = 80, portUsedBySystem = true),
        )
        assertTrue(issues.any { it.id == "port_invalid" })
        assertFalse(issues.any { it.id == "port_used_by_system" })
    }

    // ══════════ 3. 磁盘分两档 ══════════

    @Test
    fun `磁盘只剩几十 MB 是 BLOCKER`() {
        val issues = ServerPreflightCheck.check(snap(freeDiskBytes = 30L * 1024 * 1024))
        val i = issues.firstOrNull { it.id == "disk_critical" }
        assertTrue("应命中 disk_critical", i != null)
        assertTrue("写世界会失败，必须拦下", ServerPreflightCheck.hasBlocker(issues))
    }

    @Test
    fun `磁盘够跑但不够一个世界是 WARN`() {
        val issues = ServerPreflightCheck.check(snap(freeDiskBytes = 200L * 1024 * 1024))
        val i = issues.firstOrNull { it.id == "disk_low" }
        assertTrue("应命中 disk_low", i != null)
        assertTrue(i!!.severity == Severity.WARN)
        assertFalse("能起来，不该拦", ServerPreflightCheck.hasBlocker(issues))
    }

    @Test
    fun `磁盘足足有余时不报`() {
        val issues = ServerPreflightCheck.check(snap(freeDiskBytes = 5L * 1024 * 1024 * 1024))
        assertFalse(issues.any { it.id.startsWith("disk_") })
    }

    @Test
    fun `磁盘未知为 0 时不检查`() {
        val issues = ServerPreflightCheck.check(snap(freeDiskBytes = 0))
        assertFalse(issues.any { it.id.startsWith("disk_") })
    }

    @Test
    fun `磁盘两档不会同时出现`() {
        val issues = ServerPreflightCheck.check(snap(freeDiskBytes = 10L * 1024 * 1024))
        assertTrue(issues.any { it.id == "disk_critical" })
        assertFalse(issues.any { it.id == "disk_low" })
    }

    // ══════════ 新字段默认值不能改变旧行为 ══════════

    @Test
    fun `默认参数下健康实例仍然零问题`() {
        // coreJarLooksLikeZip / portUsedBySystem 默认值必须是"不判/未占用"，
        // 否则所有既有调用点都会突然多出阻塞项
        val issues = ServerPreflightCheck.check(snap())
        assertTrue("健康实例不该有问题：$issues", issues.isEmpty())
    }
}
