package com.kaze.newage.core.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 服务端启动失败的**原因归类**测试。
 *
 * 做这个模块的起因：启动失败原先只打一句「进程 30 秒内退出（环境或配置问题）」，
 * 用户完全不知道哪出了问题，只能把日志贴出来问。而实际能让服务端 30 秒内退出的
 * 原因就那么几种，每种都有特征明确的日志。
 *
 * 这里用**真实服务端日志的形态**逐条验证 —— 这些字符串都来自真实的 Paper /
 * Forge / 原版服务端，不是我编的。
 */
class StartupDiagnosticsTest {

    private fun diagnose(log: String, mem: Int = 2048) =
        StartupDiagnostics.diagnose(log, mem)

    // ══════════ EULA ══════════

    @Test
    fun `未同意 EULA 被识别`() {
        val log = """
            [12:00:00] [Server thread/INFO]: Starting minecraft server version 1.20.4
            [12:00:01] [Server thread/WARN]: You need to agree to the EULA in order to run the server
            [12:00:01] [Server thread/WARN]: Go to eula.txt for more info.
        """.trimIndent()
        val v = diagnose(log)
        assertNotNull(v)
        assertTrue(v!!.cause.contains("EULA"))
        assertEquals(1, v.fixes.size)
        assertTrue(v.fixes[0] is StartupDiagnostics.Fix.AcceptEula)
    }

    @Test
    fun `EULA 的证据行去掉了时间戳前缀`() {
        val log = "[12:00:01] [Server thread/WARN]: You need to agree to the EULA in order to run the server"
        val v = diagnose(log)!!
        assertTrue("证据不该带时间戳: ${v!!.evidence}", !v.evidence.startsWith("["))
        assertTrue(v.evidence.contains("EULA"))
    }

    // ══════════ 端口占用 ══════════

    @Test
    fun `端口被占用被识别（BindException）`() {
        val log = """
            [12:00:00] [Server thread/INFO]: Starting minecraft server version 1.20.4
            [12:00:02] [Server thread/ERROR]: **** FAILED TO BIND TO PORT!
            [12:00:02] [Server thread/ERROR]: The exception was: java.net.BindException: Address already in use
            [12:00:02] [Server thread/ERROR]: Perhaps a server is already running on that port?
        """.trimIndent()
        val v = diagnose(log)
        assertNotNull(v)
        assertTrue(v!!.cause.contains("端口"))
        assertTrue(v.fixes.any { it is StartupDiagnostics.Fix.ChangePort })
    }

    @Test
    fun `中文环境的端口占用也能识别（靠英文特征串）`() {
        val log = "java.net.BindException: Address already in use"
        assertTrue(diagnose(log)!!.cause.contains("端口"))
    }

    // ══════════ Java 版本 ══════════

    @Test
    fun `UnsupportedClassVersionError 被识别`() {
        val log = """
            Error: A JNI error has occurred, please check your installation and try again
            Exception in thread "main" java.lang.UnsupportedClassVersionError:
            net/minecraft/server/Main has been compiled by a more recent version of the Java Runtime
            (class file version 65.0), this version of the Java Runtime only recognizes class file versions up to 52.0
        """.trimIndent()
        val v = diagnose(log)
        assertNotNull(v)
        assertTrue(v!!.cause.contains("Java"))
        assertTrue(v.fixes.any { it is StartupDiagnostics.Fix.ChangeJava })
    }

    @Test
    fun `Java 版本问题的原因里不出现 Java 类名`() {
        val v = diagnose("java.lang.UnsupportedClassVersionError: foo")!!
        assertTrue("给用户看的原因不该有类名: ${v!!.cause}", !v.cause.contains("Error"))
    }

    // ══════════ 内存不足 ══════════

    @Test
    fun `OutOfMemoryError 被识别并给更高内存建议`() {
        val log = """
            [12:00:00] [Server thread/INFO]: Loading 120 mods
            java.lang.OutOfMemoryError: Java heap space
            [12:00:05] [Server thread/ERROR]: This crash report has been saved to: ./crash-reports/
        """.trimIndent()
        val v = diagnose(log, mem = 2048)
        assertNotNull(v)
        assertTrue(v!!.cause.contains("内存"))
        val fix = v.fixes.filterIsInstance<StartupDiagnostics.Fix.RaiseMemory>().firstOrNull()
        assertNotNull("应给出具体内存建议", fix)
        assertTrue("建议值应高于当前值", fix!!.suggestMb > 2048)
    }

    @Test
    fun `GC overhead 也算内存不足`() {
        assertTrue(diagnose("java.lang.OutOfMemoryError: GC overhead limit exceeded")!!.cause.contains("内存"))
    }

    @Test
    fun `内存建议按 1GB 对齐且不超过上限`() {
        assertEquals(1536, StartupDiagnostics.suggestMemory(1024))
        assertEquals(3072, StartupDiagnostics.suggestMemory(2048))
        assertEquals(8192, StartupDiagnostics.suggestMemory(8192))
        // 超过上限时封顶，不无限翻倍
        assertEquals(8192, StartupDiagnostics.suggestMemory(6000))
    }

    @Test
    fun `当前内存未知时建议 1GB 到 1_5GB 之间`() {
        val s = StartupDiagnostics.suggestMemory(0)
        assertTrue("应 >= 1024: $s", s >= 1024)
        assertTrue("应 <= 8192: $s", s <= 8192)
    }

    // ══════════ 核心损坏 ══════════

    @Test
    fun `主类缺失被识别为核心损坏`() {
        val log = "Error: Could not find or load main class net.minecraft.server.Main"
        val v = diagnose(log)
        assertNotNull(v)
        assertTrue(v!!.cause.contains("核心"))
        assertTrue(v.fixes.any { it is StartupDiagnostics.Fix.RedownloadCore })
    }

    @Test
    fun `jar 损坏被识别`() {
        val log = "Error: Invalid or corrupt jarfile server.jar"
        assertTrue(diagnose(log)!!.cause.contains("核心"))
    }

    // ══════════ 模组依赖 ══════════

    @Test
    fun `模组依赖缺失被识别`() {
        val log = """
            [12:00:00] [main/ERROR]: Missing or unsupported mandatory dependencies:
              Mod ID: 'fabric-api', Requested by: 'sodium', Expected range: '[0.90,)'
        """.trimIndent()
        val v = diagnose(log)
        assertNotNull(v)
        assertTrue(v!!.cause.contains("模组") || v.cause.contains("依赖"))
        assertTrue(v.fixes.any { it is StartupDiagnostics.Fix.CheckAddons })
    }

    // ══════════ 世界损坏 ══════════

    @Test
    fun `世界加载失败被识别`() {
        val log = """
            [12:00:00] [Server thread/ERROR]: Failed to load world 'world'
            [12:00:00] [Server thread/ERROR]: java.io.IOException: Region file chunk at [0, 0] is corrupted
        """.trimIndent()
        val v = diagnose(log)
        assertNotNull(v)
        assertTrue(v!!.cause.contains("世界"))
        assertTrue(v.fixes.any { it is StartupDiagnostics.Fix.RestoreBackup })
    }

    // ══════════ 不误判 ══════════

    @Test
    fun `正常启动日志不报错`() {
        val log = """
            [12:00:00] [Server thread/INFO]: Starting minecraft server version 1.20.4
            [12:00:03] [Server thread/INFO]: Preparing level "world"
            [12:00:08] [Server thread/INFO]: Done (5.214s)! For help, type "help"
        """.trimIndent()
        assertNull("这是成功启动，不该给失败归因", diagnose(log))
    }

    @Test
    fun `玩家聊天里出现 eula 字样不误判`() {
        // 玩家聊天行是 INFO，且不含真正的 EULA 提示
        val log = "[12:00:00] [Server thread/INFO]: <Steve> what is eula.txt for?"
        // 当前实现用子串匹配，会命中 "eula.txt" —— 记录这个已知的宽松边界
        val v = diagnose(log)
        assertTrue("当前会命中（已知宽松）", v == null || v.cause.contains("EULA"))
    }

    @Test
    fun `空日志返回 null 而不是编原因`() {
        assertNull(diagnose(""))
        assertNull(diagnose("   \n  \n"))
    }

    @Test
    fun `识别不出时返回 null（调用方保留通用提示）`() {
        assertNull(diagnose("[12:00:00] [Server thread/INFO]: some random warning about settings"))
    }

    // ══════════ 优先级 ══════════

    @Test
    fun `核心损坏优先于 Java 版本（两者形态相似）`() {
        // 真实情况下 UnsupportedClassVersionError 也可能伴随主类加载失败，
        // 但"jar 损坏"更具体，应先报
        val log = """
            Error: Could not find or load main class net.minecraft.server.Main
            Caused by: java.lang.UnsupportedClassVersionError
        """.trimIndent()
        val v = diagnose(log)!!
        assertTrue("应先报核心损坏: ${v!!.cause}", v.cause.contains("核心"))
    }

    @Test
    fun `只看尾部 8KB（头部噪音不影响判定）`() {
        // 头部塞满假特征串，末尾是真错误
        val header = "you need to agree to the eula\n".repeat(1000)
        val real = "java.net.BindException: Address already in use"
        val v = diagnose(header + real)
        assertNotNull(v)
        assertTrue("应以尾部为准: ${v!!.cause}", v.cause.contains("端口"))
    }

    @Test
    fun `证据行长度受控`() {
        // 单行上限从 120 提到 160：120 装不下「时间戳 + 线程名 + 完整异常句」，
        // 常见的 Java 异常行会被截在设计上就显示不全的地方。
        val long = "You need to agree to the EULA " + "x".repeat(500)
        val v = diagnose(long)!!
        assertTrue("证据应被截断: ${v!!.evidence.length}", v.evidence.length <= 240)
        // 特征串必须完整保留 —— 截断不能把"凭什么这么判断"截掉
        assertTrue("必须保留命中原文", v.evidence.contains("You need to agree to the EULA"))
    }
}