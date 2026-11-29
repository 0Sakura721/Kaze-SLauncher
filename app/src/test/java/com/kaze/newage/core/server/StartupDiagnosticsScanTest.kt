package com.kaze.newage.core.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.11.2 诊断模块的两处修正。
 *
 * ## 1. 不再"只看尾部 8000 字符"
 * 旧实现 `output.takeLast(8_000)`：模组服日志能刷几十万字符，真错误常在中段，
 * 尾部只剩 `Stopping server` 之类的收尾信息 → 什么都匹配不到，用户看到
 * 「识别不出原因」。现在按窗口分段扫描。
 *
 * ## 2. 多特征命中不再只取第一个
 * 旧实现按固定顺序 `return`，`OutOfMemoryError` 排在 `Address already in use`
 * 前面，于是"内存不足 + 端口占用"的日志只会建议加内存，而真正卡住的是端口。
 * 现在按**可操作性**排序，并把其余命中放进 `alsoSeen`。
 */
class StartupDiagnosticsScanTest {

    // ══════════ 1. 中段错误能被找到 ══════════

    @Test
    fun `错误藏在超长日志中段也能识别`() {
        // 模拟模组服：前面刷 3 万字符的加载日志，中段抛异常，后面刷 3 万字符收尾
        val before = "Loading mod ".repeat(3_000)      // ~36k 字符
        val error = "[12:00:00] [Server thread/ERROR]: java.lang.OutOfMemoryError: Java heap space\n"
        val after = "Stopping server\n".repeat(3_000)   // ~48k 字符
        val log = before + error + after

        assertTrue("日志总长应远超旧的 8000 字符尾部窗口", log.length > 80_000)

        val v = StartupDiagnostics.diagnose(log, memoryMb = 1024)
        assertNotNull("中段的错误不该被漏掉", v)
        assertEquals("内存上限太低（堆溢出）", v!!.cause)
        assertTrue("证据里要有 OOM 原文", v.evidence.contains("OutOfMemoryError", ignoreCase = true))
    }

    @Test
    fun `特征串横跨窗口边界也能识别`() {
        // 关键串正好被切片边界劈开 —— 靠窗口重叠兜住
        val pad = "x".repeat(StartupDiagnosticsTestHooks.window - 5)
        val log = pad + "java.net.BindException: Address already in use"
        val v = StartupDiagnostics.diagnose(log)
        assertNotNull("跨边界的特征不该漏", v)
        assertEquals("端口被占用", v!!.cause)
    }

    @Test
    fun `短日志仍然正常识别`() {
        val v = StartupDiagnostics.diagnose("You need to agree to the EULA in order to run the server")
        assertNotNull(v)
        assertEquals("还没同意 Minecraft EULA", v!!.cause)
    }

    @Test
    fun `空日志返回 null`() {
        assertNull(StartupDiagnostics.diagnose(""))
        assertNull(StartupDiagnostics.diagnose("   \n  \n "))
    }

    @Test
    fun `认不出原因时返回 null 而不是瞎猜`() {
        val v = StartupDiagnostics.diagnose("Starting server\nDone (3.2s)! For help, type \"help\"")
        assertNull("正常启动日志不该被判成失败", v)
    }

    // ══════════ 2. 优先级按可操作性，不按严重度 ══════════

    @Test
    fun `端口占用优先于内存不足`() {
        // "内存不足 + 端口占用"同时出现：换端口 10 秒搞定，加内存不一定管用
        val log = """
            [12:00:00] [Server thread/ERROR]: java.lang.OutOfMemoryError: Java heap space
            [12:00:01] [Server thread/ERROR]: java.net.BindException: Address already in use
        """.trimIndent()

        val v = StartupDiagnostics.diagnose(log, memoryMb = 1024)!!
        assertEquals("端口被占用", v.cause)
        assertTrue("OOM 应出现在 alsoSeen 里", v.alsoSeen.contains("内存上限太低（堆溢出）"))
    }

    @Test
    fun `环境问题优先于一切`() {
        // 环境没装好时，别的一律不用看
        val log = """
            proot error: execve("/rootfs/usr/bin/java"): No such file or directory
            java.net.BindException: Address already in use
            OutOfMemoryError: Java heap space
        """.trimIndent()
        val v = StartupDiagnostics.diagnose(log)!!
        assertEquals("Linux 环境没装好（proot / Java 缺失）", v.cause)
        assertTrue(v.alsoSeen.size >= 2)
    }

    @Test
    fun `EULA 优先于核心损坏`() {
        val log = """
            could not find or load main class net.minecraft.server.Main
            You need to agree to the EULA in order to run the server
        """.trimIndent()
        val v = StartupDiagnostics.diagnose(log)!!
        assertEquals("还没同意 Minecraft EULA", v.cause)
    }

    @Test
    fun `世界损坏排在最后确认`() {
        // 世界损坏损失最大（只能回备份），别的都是小修小改，所以让别的原因先报
        val log = """
            [Server thread/ERROR]: Failed to load world
            [Server thread/ERROR]: invalid or corrupt jarfile server.jar
        """.trimIndent()
        val v = StartupDiagnostics.diagnose(log)!!
        assertEquals("服务端核心损坏或主类不对", v.cause)
        assertTrue(v.alsoSeen.contains("世界存档损坏"))
    }

    @Test
    fun `alsoSeen 不重复`() {
        val log = """
            Address already in use
            Address already in use
            Failed to bind to port
        """.trimIndent()
        val v = StartupDiagnostics.diagnose(log)!!
        assertEquals("同一原因只记一次", 0, v.alsoSeen.size)
    }

    // ══════════ 3. 内存建议的分支 ══════════

    @Test
    fun `内存不足且当前值较小建议调大`() {
        val v = StartupDiagnostics.diagnose("java.lang.OutOfMemoryError: Java heap space", memoryMb = 1024)!!
        val fix = v.fixes.firstOrNull()
        assertTrue("应该是调大内存，实际 ${fix}", fix is StartupDiagnostics.Fix.RaiseMemory)
        assertEquals(1536, (fix as StartupDiagnostics.Fix.RaiseMemory).suggestMb)
    }

    @Test
    fun `内存不足但当前值已经很大时不再建议调大`() {
        // 已经 4GB 还 OOM：再加只会让 OOM killer 更早把整个应用杀掉
        val v = StartupDiagnostics.diagnose("java.lang.OutOfMemoryError: Java heap space", memoryMb = 4096)!!
        assertTrue(
            "4GB 还 OOM 应该是检查模组，实际 ${v.fixes}",
            v.fixes.first() is StartupDiagnostics.Fix.CheckAddons,
        )
        assertTrue("并提供调小选项", v.fixes.any { it is StartupDiagnostics.Fix.LowerMemory })
    }

    @Test
    fun `设备被系统杀掉时建议调小内存`() {
        val v = StartupDiagnostics.diagnose("lowmemorykiller: Kill 'com.kaze.newage'")!!
        assertEquals("内存上限太高，被系统强制回收", v.cause)
        assertTrue(v.fixes.first() is StartupDiagnostics.Fix.LowerMemory)
    }

    // ══════════ 4. 证据清理 ══════════

    @Test
    fun `证据去掉日志时间戳前缀`() {
        val v = StartupDiagnostics.diagnose(
            "[12:34:56] [Server thread/ERROR]: You need to agree to the EULA in order to run the server",
        )!!
        assertFalse("时间戳应被剥掉", v.evidence.startsWith("[12:34:56]"))
        assertTrue(v.evidence.contains("EULA"))
    }

    @Test
    fun `证据去掉 ANSI 颜色码`() {
        val v = StartupDiagnostics.diagnose(
            "\u001B[31mjava.lang.OutOfMemoryError: Java heap space\u001B[0m",
        )!!
        assertFalse("颜色码应被剥掉", v.evidence.contains("\u001B["))
        assertTrue(v.evidence.contains("OutOfMemoryError"))
    }

    @Test
    fun `证据长度受控`() {
        val longLine = "java.lang.OutOfMemoryError: Java heap space " + "x".repeat(2_000)
        val v = StartupDiagnostics.diagnose(longLine)!!
        assertTrue("证据不该无限长：${v.evidence.length}", v.evidence.length <= 240)
    }

    @Test
    fun `证据带上紧邻的上一行上下文`() {
        val log = """
            [12:00:00] [Server thread/ERROR]: Encountered an unexpected exception
            java.lang.OutOfMemoryError: Java heap space
        """.trimIndent()
        val v = StartupDiagnostics.diagnose(log)!!
        assertTrue(
            "上一行常有 'Encountered an unexpected exception'，应一起带出：${v.evidence}",
            v.evidence.contains("Encountered an unexpected exception"),
        )
        assertTrue(v.evidence.contains("OutOfMemoryError"))
    }

    // ══════════ 5. Fix 文案是具体值 ══════════

    @Test
    fun `内存修复按钮文案带具体数值`() {
        val v = StartupDiagnostics.diagnose("java.lang.OutOfMemoryError", memoryMb = 2048)!!
        val fix = v.fixes.first() as StartupDiagnostics.Fix.RaiseMemory
        assertEquals("调大到 3072 MB", fix.label)
    }

    @Test
    fun `Java 修复文案在未知目标时不写死版本`() {
        val v = StartupDiagnostics.diagnose("UnsupportedClassVersionError: class file version 61.0")!!
        val fix = v.fixes.first()
        assertTrue(fix is StartupDiagnostics.Fix.ChangeJava)
        // 日志里没说要求多少，不该编一个具体数字
        assertEquals("更换 Java 版本", fix.label)
    }

    // ══════════ 6. suggestMemory 边界 ══════════

    @Test
    fun `suggestMemory 的下限与上限`() {
        // 传 0 / 负数按 1024 起算，再乘 1.5 → 1536（不是 1024：
        // 那会让建议值等于当前值，等于没建议）
        assertEquals(1536, StartupDiagnostics.suggestMemory(0))
        assertEquals(1536, StartupDiagnostics.suggestMemory(-5))
        // 512 的 1.5 倍是 768，被下限压到 1024
        assertEquals(1024, StartupDiagnostics.suggestMemory(512))
        assertEquals(1536, StartupDiagnostics.suggestMemory(1024))
        assertEquals(3072, StartupDiagnostics.suggestMemory(2048))
        assertEquals(8192, StartupDiagnostics.suggestMemory(8192))
        assertEquals("超过上限也压回 8192", 8192, StartupDiagnostics.suggestMemory(99_999))
    }
}

/**
 * 反射读私有常量，避免把 [WINDOW] 暴露成 public API。
 *
 * 只用于测试"窗口边界重叠"这一个用例；生产代码不该需要它。
 */
internal object StartupDiagnosticsTestHooks {
    val window: Int by lazy {
        val f = StartupDiagnostics::class.java.getDeclaredField("WINDOW")
        f.isAccessible = true
        f.getInt(StartupDiagnostics)
    }
}
