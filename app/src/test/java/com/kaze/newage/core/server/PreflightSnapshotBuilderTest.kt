package com.kaze.newage.core.server

import com.kaze.newage.data.model.CoreType
import com.kaze.newage.data.model.ServerInstance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 快照构造器：把实例 + 环境状态翻译成体检的输入。
 *
 * 它原来是 `AppViewModel.preflightIssues`（一个 3500 行的大类里的私有方法），
 * 抽出来的价值就是**能测** —— 这里锁的是三条硬约束，每一条都对应过一次真事故：
 *
 * 1. **目录缺失时立刻短路**，不碰任何文件；
 * 2. **每处 IO 都容错**，任何一处失败都不该让体检崩掉（体检是"帮忙"，
 *    它坏了必须放行，否则启动请求静默消失）；
 * 3. **EULA 是三态**，文件不存在 ≠ 用户拒绝。
 */
class PreflightSnapshotBuilderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun inst(dir: File, mc: String = "1.20.4") = ServerInstance(
        id = "i1", name = "test", coreType = CoreType.PAPER,
        mcVersion = mc, javaMajor = 17, memoryMb = 2048, dir = dir,
    )

    private val noPorts = PreflightSnapshotBuilder.OtherPortsSource { emptySet() }
    private val noProbe = PreflightSnapshotBuilder.PortProbe { false }

    // ══════════ 约束 1：目录缺失短路 ══════════

    @Test
    fun `目录缺失时只返回 dirMissing，不读任何文件`() {
        val gone = File(tmp.root, "nope")
        var probed = false
        var portsRead = false

        val snap = PreflightSnapshotBuilder.build(
            instance = inst(gone),
            otherPorts = { portsRead = true; emptySet() },
            probe = { probed = true; true },
            coreJarHead = { error("不该读文件") },
        )

        assertTrue("应标记 dirMissing", snap.dirMissing)
        assertFalse("不该探测端口", probed)
        assertFalse("不该读其它实例端口", portsRead)
    }

    @Test
    fun `目录缺失时 jar 与 eula 都是空值`() {
        val snap = PreflightSnapshotBuilder.build(
            inst(File(tmp.root, "gone")), noPorts, noProbe,
        )
        // Snapshot 的 coreJarExists 默认值是 `true`（"没传就当 jar 是好的"），
        // 但目录都不存在了 jar 必然不在 —— 必须显式给 false，否则快照自相矛盾。
        assertFalse("jar 视为不存在", snap.coreJarExists)
        assertEquals(0L, snap.coreJarBytes)
        assertNull("eula 未知", snap.eulaAccepted)
    }

    @Test
    fun `目录缺失时快照里没有自相矛盾的字段`() {
        val snap = PreflightSnapshotBuilder.build(
            inst(File(tmp.root, "gone2")), noPorts, noProbe,
        )
        assertTrue(snap.dirMissing)
        assertFalse("目录没了却说 jar 存在是自相矛盾", snap.coreJarExists)
        assertEquals("jar 不存在时大小必须是 0", 0L, snap.coreJarBytes)
        assertNull("读不到 eula 就是未知", snap.eulaAccepted)
        assertFalse("目录都没了，不该有端口占用结论", snap.portUsedBySystem)
    }

    // ══════════ 约束 2：IO 容错 ══════════

    @Test
    fun `读其它实例端口抛异常时退化成空集`() {
        val snap = PreflightSnapshotBuilder.build(
            inst(tmp.newFolder("a")),
            { error("properties 损坏") },
            noProbe,
        )
        assertTrue("应退化成空集而不是崩", snap.otherPorts.isEmpty())
    }

    @Test
    fun `端口探测抛异常时按未占用处理`() {
        val snap = PreflightSnapshotBuilder.build(
            inst(tmp.newFolder("b")),
            noPorts,
            { error("bind 失败") },
        )
        assertFalse("探测失败不该误报占用", snap.portUsedBySystem)
    }

    @Test
    fun `jar 头读取抛异常时魔数判定为未知`() {
        val dir = tmp.newFolder("c")
        File(dir, "server.jar").writeBytes(ByteArray(100) { 1 })

        val snap = PreflightSnapshotBuilder.build(
            inst(dir), noPorts, noProbe,
            coreJarHead = { error("读文件失败") },
        )
        assertNull("读不到头就不判魔数", snap.coreJarLooksLikeZip)
        assertTrue("但 jar 本身存在", snap.coreJarExists)
    }

    // ══════════ 约束 3：EULA 三态 ══════════

    @Test
    fun `eula 文件不存在时是未知而不是未接受`() {
        // 这是"每个新实例都被拦掉首次启动"那个事故的根因
        val dir = tmp.newFolder("d")
        val snap = PreflightSnapshotBuilder.build(inst(dir), noPorts, noProbe)
        assertNull(
            "不存在的 eula.txt 是「未知」，不是「用户拒绝过」—— 否则所有首次启动都被拦",
            snap.eulaAccepted,
        )
    }

    @Test
    fun `eula 为 true 时读到 true`() {
        val dir = tmp.newFolder("e")
        File(dir, "eula.txt").writeText("eula=true\n")
        val snap = PreflightSnapshotBuilder.build(inst(dir), noPorts, noProbe)
        assertEquals(true, snap.eulaAccepted)
    }

    @Test
    fun `eula 为 false 时读到 false`() {
        val dir = tmp.newFolder("f")
        File(dir, "eula.txt").writeText("eula=false\n")
        val snap = PreflightSnapshotBuilder.build(inst(dir), noPorts, noProbe)
        assertEquals(false, snap.eulaAccepted)
    }

    // ══════════ 端口 ══════════

    @Test
    fun `端口从 server-properties 读取`() {
        val dir = tmp.newFolder("g")
        File(dir, "server.properties").writeText("server-port=30000\n")
        val snap = PreflightSnapshotBuilder.build(inst(dir), noPorts, noProbe)
        assertEquals(30000, snap.port)
    }

    @Test
    fun `没有 properties 时用默认端口`() {
        val snap = PreflightSnapshotBuilder.build(inst(tmp.newFolder("h")), noPorts, noProbe)
        assertEquals(25565, snap.port)
    }

    @Test
    fun `非法端口不探测`() {
        // 端口 80 交给 port_invalid 那一项处理，探测它只会得到必然失败的 bind
        val dir = tmp.newFolder("i")
        File(dir, "server.properties").writeText("server-port=80\n")
        var probed = false
        val snap = PreflightSnapshotBuilder.build(
            inst(dir), noPorts,
            { probed = true; true },
        )
        assertEquals(80, snap.port)
        assertFalse("非法端口不该探测", probed)
        assertFalse(snap.portUsedBySystem)
    }

    @Test
    fun `合法端口会被探测`() {
        val dir = tmp.newFolder("j")
        File(dir, "server.properties").writeText("server-port=25565\n")
        var probed = false
        val snap = PreflightSnapshotBuilder.build(
            inst(dir), noPorts,
            { probed = true; true },
        )
        assertTrue("合法端口应探测", probed)
        assertTrue(snap.portUsedBySystem)
    }

    @Test
    fun `其它实例端口被传入`() {
        val snap = PreflightSnapshotBuilder.build(
            inst(tmp.newFolder("k")),
            { setOf(25565, 25566) },
            noProbe,
        )
        assertEquals(setOf(25565, 25566), snap.otherPorts)
    }

    // ══════════ jar 与磁盘 ══════════

    @Test
    fun `installer jar 不算服务端核心`() {
        // Forge 下载的是 installer，它不能直接跑 —— 当成核心会让"core_missing"
        // 永远不报，用户拿一个 installer 点启动
        val dir = tmp.newFolder("l")
        File(dir, "forge-1.20.1-installer.jar").writeBytes(ByteArray(10) { 1 })
        val snap = PreflightSnapshotBuilder.build(inst(dir), noPorts, noProbe)
        assertFalse("installer 不该被当成核心", snap.coreJarExists)
    }

    @Test
    fun `普通 jar 被当作核心并读取大小`() {
        val dir = tmp.newFolder("m")
        File(dir, "paper.jar").writeBytes(ByteArray(1000) { 1 })
        val snap = PreflightSnapshotBuilder.build(
            inst(dir), noPorts, noProbe,
            coreJarHead = { byteArrayOf(0x50, 0x4B, 0x03, 0x04) },
        )
        assertTrue(snap.coreJarExists)
        assertEquals(1000L, snap.coreJarBytes)
        assertEquals(true, snap.coreJarLooksLikeZip)
    }

    @Test
    fun `魔数不对时判为非 ZIP`() {
        val dir = tmp.newFolder("n")
        File(dir, "bad.jar").writeBytes(ByteArray(1000) { 1 })
        val snap = PreflightSnapshotBuilder.build(
            inst(dir), noPorts, noProbe,
            coreJarHead = { "<htm".toByteArray() },
        )
        assertEquals(false, snap.coreJarLooksLikeZip)
    }

    @Test
    fun `磁盘空间被读取`() {
        val snap = PreflightSnapshotBuilder.build(inst(tmp.newFolder("o")), noPorts, noProbe)
        assertTrue("可用空间应大于 0", snap.freeDiskBytes > 0)
    }

    @Test
    fun `实例元数据原样透传`() {
        val dir = tmp.newFolder("p")
        val snap = PreflightSnapshotBuilder.build(inst(dir, mc = "1.21.1"), noPorts, noProbe)
        assertEquals(CoreType.PAPER, snap.coreType)
        assertEquals("1.21.1", snap.mcVersion)
        assertEquals(17, snap.javaMajor)
        assertEquals(2048, snap.memoryMb)
    }
}
