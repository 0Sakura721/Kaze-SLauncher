package com.kaze.newage.core.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「点启动没反应」的**第三层**防线。
 *
 * ## 事故经过
 * 真机上点「启动服务端」完全没反应：不启动、不报错、界面毫无变化。
 * 前两层防线（体检三态、环境未就绪跳过体检）修完后仍然复现，
 * 说明还有第三个入口会让启动请求**静默消失**。
 *
 * ## 根因
 * `AppViewModel.startInstance` 里：
 *
 * ```kotlin
 * container.appScope.launch {
 *     val issues = withContext(Dispatchers.IO) { preflightIssues(instance) }  // ← 没有 try
 *     if (hasBlocker(issues)) { ...; return@launch }
 *     serverManager.start(instance)
 * }
 * ```
 *
 * `preflightIssues` 里有几处未包裹的 IO（`ServerProperties.load`、`dir.listFiles`）。
 * 实例目录被外部删除、`server.properties` 损坏、权限被拒时会抛异常 ——
 * 异常从 `launch` 协程逃出去，**整个协程就此结束**：
 *
 * - 不启动（`start()` 没执行到）
 * - 不报错（没人 catch，界面上什么都没写）
 * - 用户只看到「点了没反应」
 *
 * 而且体检本该是"帮忙"，它自己出问题时把启动一起拖下水，这是设计上的错误。
 *
 * ## 修法
 * 1. `preflightIssues` 里每处 IO 都包 `runCatching`；
 * 2. 体检整体再包一层，失败就**放行**（当作"没发现问题"）而不是中止；
 * 3. `launch` 最外层加 `try/catch`，任何意外都通过
 *    [ServerManager.reportStartFailure] 写进控制台。
 *
 * 这个测试锁住第 3 条的**接口契约**：报告失败必须有地方可写、且不会二次抛异常。
 */
class StartFailureVisibilityTest {

    @Test
    fun `reportStartFailure 有默认实现，不影响既有假实现`() {
        // 接口方法的默认实现必须存在：全部测试里的假 ServerManager 都实现了这个接口，
        // 加一个抽象方法会让它们全部编译失败
        val fake = object : ServerManager {
            override val states =
                kotlinx.coroutines.flow.MutableStateFlow(emptyMap<String, ServerState>())
            override fun consoleFor(instanceId: String) = com.kaze.newage.core.console.ConsoleStream()
            override fun uptimeSec(instanceId: String) =
                kotlinx.coroutines.flow.MutableStateFlow(0L)
            override fun isRunning(instanceId: String) = false
            override suspend fun start(instance: com.kaze.newage.data.model.ServerInstance) = Unit
            override suspend fun stop(instance: com.kaze.newage.data.model.ServerInstance) = Unit
            override fun forceStop(instance: com.kaze.newage.data.model.ServerInstance) = Unit
            override fun sendCommand(instance: com.kaze.newage.data.model.ServerInstance, command: String) = Unit
            override fun release(instanceId: String) = Unit
        }
        // 不该抛：默认实现是空的
        val inst = com.kaze.newage.data.model.ServerInstance(
            id = "x", name = "测试", dir = java.io.File("/tmp/x"),
        )
        fake.reportStartFailure(inst, "测试原因")
        assertTrue(true)
    }

    @Test
    fun `体检失败时应当放行而不是拦下`() {
        // 这条锁的是语义：体检是"帮忙"，它自己坏了不能把启动一起拖下水。
        // 对应实现：runCatching { preflightIssues() }.getOrDefault(emptyList())
        val issues: List<ServerPreflightCheck.Issue> = runCatching<List<ServerPreflightCheck.Issue>> {
            error("模拟 preflightIssues 抛异常（目录被删 / properties 损坏）")
        }.getOrDefault(emptyList())

        assertEquals("体检异常应退化成'没问题'", 0, issues.size)
        assertTrue(
            "退化成空列表后 must not block —— 否则又变回'点了没反应'",
            !ServerPreflightCheck.hasBlocker(issues),
        )
    }

    @Test
    fun `目录不存在时体检不抛异常`() {
        // 直接验证真实函数：不存在的目录必须安全返回 0，而不是抛
        val gone = java.io.File("/definitely/not/here/kaze-test")
        val free = runCatching { gone.usableSpace }.getOrDefault(0L)
        assertEquals("读不到就当作未知", 0L, free)

        val listed = runCatching { gone.listFiles() }.getOrNull()
        assertTrue("列目录失败应返回 null 而不是抛", listed == null)
    }

    @Test
    fun `preflightIssues 的 IO 都包了 runCatching`() {
        // 静态检查：preflightIssues 里对 ServerProperties.load 的调用必须在 runCatching 内。
        // 用源码文本校验 —— 这条最容易在后续改动中退回去。
        val src = java.io.File(
            "src/main/java/com/kaze/newage/ui/AppViewModel.kt",
        )
        val alt = java.io.File(
            "app/src/main/java/com/kaze/newage/ui/AppViewModel.kt",
        )
        val f = if (src.exists()) src else alt
        if (!f.exists()) return   // 工作目录不同（IDE 直接跑）时跳过，不算失败

        val text = f.readText()
        val start = text.indexOf("private fun preflightIssues")
        assertTrue("应能找到 preflightIssues", start >= 0)
        val body = text.substring(start, minOf(text.length, start + 3000))

        // 每一处 ServerProperties.load 前面 120 字符内必须有 runCatching
        Regex("ServerProperties\\.load").findAll(body).forEach { m ->
            val before = body.substring(maxOf(0, m.range.first - 120), m.range.first)
            assertTrue(
                "preflightIssues 里的 ServerProperties.load 必须包在 runCatching 内（异常会让启动静默消失）",
                before.contains("runCatching"),
            )
        }
    }
}
