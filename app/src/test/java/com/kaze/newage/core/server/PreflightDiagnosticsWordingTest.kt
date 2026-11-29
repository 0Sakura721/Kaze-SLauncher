package com.kaze.newage.core.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.11.2：体检（事前）与诊断（事后）的**文案必须一致**。
 *
 * 用户会先后看到两处结论：启动前弹窗说「内存上限太低」，启动失败后控制台说
 * 「内存不足（堆溢出）」—— 同一个问题两种说法，会被当成两回事，白白多排查一轮。
 *
 * 这个测试锁住"同一问题用同一套术语"，改文案时会立刻发现有没有漏改对面。
 */
class PreflightDiagnosticsWordingTest {

    @Test
    fun `内存问题的说法两端一致`() {
        val preflight = ServerPreflightCheck.check(
            ServerPreflightCheck.Snapshot(
                memoryMb = 256,        // 低于 512 下限
                coreJarBytes = 5_000_000,
                eulaAccepted = true,
            ),
        ).first { it.id == "memory_too_low" }

        val diag = StartupDiagnostics.diagnose(
            "java.lang.OutOfMemoryError: Java heap space", memoryMb = 256,
        )!!

        // 两端都要出现"内存上限"这个词，不能一边叫"内存上限"一边叫"内存不足"
        assertTrue("体检文案应含「内存上限」：${preflight.title}", preflight.title.contains("内存上限"))
        assertTrue("诊断文案应含「内存上限」：${diag.cause}", diag.cause.contains("内存上限"))
    }

    @Test
    fun `EULA 的说法两端完全一致`() {
        val preflight = ServerPreflightCheck.check(
            ServerPreflightCheck.Snapshot(eulaAccepted = false, coreJarBytes = 5_000_000),
        ).first { it.id == "eula_not_accepted" }

        val diag = StartupDiagnostics.diagnose(
            "You need to agree to the EULA in order to run the server",
        )!!

        assertEquals("同一件事必须叫同一个名字", preflight.title, diag.cause)
    }

    @Test
    fun `端口问题两端都含「端口」「占」`() {
        val preflight = ServerPreflightCheck.check(
            ServerPreflightCheck.Snapshot(
                port = 25565, portUsedBySystem = true,
                coreJarBytes = 5_000_000, eulaAccepted = true,
            ),
        ).first { it.id == "port_used_by_system" }

        val diag = StartupDiagnostics.diagnose(
            "java.net.BindException: Address already in use",
        )!!

        assertTrue("体检文案应含「端口」：${preflight.title}", preflight.title.contains("端口"))
        assertTrue("体检文案应含「占」：${preflight.title}", preflight.title.contains("占"))
        assertTrue("诊断文案应含「端口」：${diag.cause}", diag.cause.contains("端口"))
        assertTrue("诊断文案应含「占」：${diag.cause}", diag.cause.contains("占"))
    }

    @Test
    fun `核心问题的说法两端都指向核心`() {
        val preflight = ServerPreflightCheck.check(
            ServerPreflightCheck.Snapshot(coreJarExists = false, eulaAccepted = true),
        ).first { it.id == "core_missing" }

        val diag = StartupDiagnostics.diagnose(
            "Error: Invalid or corrupt jarfile server.jar",
        )!!

        assertTrue("体检文案应含「核心」：${preflight.title}", preflight.title.contains("核心"))
        assertTrue("诊断文案应含「核心」：${diag.cause}", diag.cause.contains("核心"))
    }

    // ══════════ 修复动作的文案也要具体 ══════════

    @Test
    fun `体检的修复按钮给具体值`() {
        val issues = ServerPreflightCheck.check(
            ServerPreflightCheck.Snapshot(
                memoryMb = 256, javaMajor = 8, mcVersion = "1.20.4",
                coreJarBytes = 5_000_000, eulaAccepted = true, coreType = com.kaze.newage.data.model.CoreType.PAPER,
            ),
        )
        val mem = issues.first { it.id == "memory_too_low" }.fix
        assertTrue("内存修复应带具体 MB", mem is ServerPreflightCheck.Fix.SetMemory)
        assertEquals(512, (mem as ServerPreflightCheck.Fix.SetMemory).mb)

        val java = issues.first { it.id == "java_too_old" }.fix
        assertTrue("Java 修复应带具体版本", java is ServerPreflightCheck.Fix.SetJava)
        assertEquals(17, (java as ServerPreflightCheck.Fix.SetJava).major)
    }

    @Test
    fun `诊断的修复按钮给具体值`() {
        val v = StartupDiagnostics.diagnose(
            "java.lang.OutOfMemoryError: Java heap space", memoryMb = 2048,
        )!!
        val fix = v.fixes.first()
        assertTrue(fix is StartupDiagnostics.Fix.RaiseMemory)
        // 文案里要有数字，不能是笼统的"调大内存"
        assertTrue("修复文案应含具体数值：${fix.label}", fix.label.contains("3072"))
    }

    // ══════════ 环境失败的两种来源要能区分 ══════════

    @Test
    fun `环境失败被单独归类，不混进核心损坏`() {
        // proot 报错时不该建议"重新下载核心" —— 那完全解决不了问题
        val v = StartupDiagnostics.diagnose(
            "proot error: execve(\"/rootfs/usr/bin/java\"): No such file or directory",
        )!!
        assertNotNull(v)
        assertEquals("Linux 环境没装好（proot / Java 缺失）", v.cause)
        assertTrue(
            "应建议重新部署环境：${v.fixes}",
            v.fixes.any { it is StartupDiagnostics.Fix.RedeployEnv },
        )
        assertTrue(
            "不该建议重下核心",
            v.fixes.none { it is StartupDiagnostics.Fix.RedownloadCore },
        )
    }

    @Test
    fun `设备杀进程与服务端 OOM 分开归类`() {
        // 服务端堆溢出 → 加/减内存；整机 OOM killer → 只能调小
        val heap = StartupDiagnostics.diagnose("java.lang.OutOfMemoryError: Java heap space", 1024)!!
        val killed = StartupDiagnostics.diagnose("lowmemorykiller: Kill 'com.kaze.newage'")!!

        assertTrue("两者不能混为一谈", heap.cause != killed.cause)
        assertTrue("整机被杀时只能调小", killed.fixes.first() is StartupDiagnostics.Fix.LowerMemory)
    }
}
