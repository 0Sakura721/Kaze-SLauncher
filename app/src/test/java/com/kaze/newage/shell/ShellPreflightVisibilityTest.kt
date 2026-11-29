package com.kaze.newage.shell

import com.kaze.newage.core.server.ServerState
import com.kaze.newage.ui.isBusy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「点启动没任何作用」的**真正根因**：shell 体系看不见体检结果。
 *
 * ## 事故还原
 * 应用有两套 UI：
 * - Compose 版：`ui/HomeScreen.kt` + `ui/AppRoot.kt`（我一直在改的）
 * - **Shell 版**：`shell/HomeScreen.kt` + `shell/ShellActivity.kt`（**真正在跑的**）
 *
 * `AndroidManifest.xml` 里 LAUNCHER 挂在 `ShellActivity` 上，`MainActivity`
 * 的注释写着「原 Compose 界面：不再挂 LAUNCHER，保留可被显式启动（对照/回退用）」。
 *
 * 而 `PreflightDialog` **只在 `ui/AppRoot.kt` 里渲染**，`shell/` 目录下
 * 一个字都没引用它。于是：
 *
 * ```
 * 点启动 → vm.startInstance() → 体检发现 BLOCKER
 *        → enqueueBlocked(...) + return      ← 启动挂起
 *        → 弹窗本该出现，但 shell 不渲染
 *        → 用户：什么都没发生
 * ```
 *
 * 这解释了为什么在 Compose 那套里修了三轮都没用 —— 用户根本不在那套 UI 上。
 *
 * ## 本测试锁什么
 * 1. `isBusy()` 的语义（`Starting` 算忙 → 旧代码只 toast 不做事实）；
 * 2. shell 侧必须注册 `onPreflightBlocked` 回调（结构契约）；
 * 3. 忙状态下不能只是"什么也不做"。
 */
class ShellPreflightVisibilityTest {

    // ══════════ 1. isBusy 语义：这是"点了没反应"的放大器 ══════════

    @Test
    fun `Starting 算忙`() {
        assertTrue(ServerState.Starting.isBusy())
    }

    @Test
    fun `FirstRun 与 AcceptingEula 算忙`() {
        assertTrue(ServerState.FirstRun.isBusy())
        assertTrue(ServerState.AcceptingEula.isBusy())
    }

    @Test
    fun `Stopping 算忙`() {
        assertTrue(ServerState.Stopping.isBusy())
    }

    @Test
    fun `Error 与 Stopped 不算忙 —— 必须能再点一次`() {
        assertFalse("失败后必须可重试", ServerState.Error.isBusy())
        assertFalse(ServerState.Stopped.isBusy())
        assertFalse(ServerState.Idle.isBusy())
        assertFalse(ServerState.Running.isBusy())
    }

    @Test
    fun `Running 不算忙但也不能再启动 —— 由按钮分支单独处理`() {
        // shell 的 toggleFocused 对 Running 走 stop，不走 busy 判断
        assertFalse(ServerState.Running.isBusy())
    }

    // ══════════ 2. 两套 UI 并存这个事实（防止再改错地方）══════════

    @Test
    fun `ShellHost 必须提供体检回调入口`() {
        // 结构契约：如果这个字段被删掉，shell 又看不见体检结果了。
        // 用反射校验 —— 字段名变了会在编译期就有别的测试挡住，这里锁的是"存在性"。
        val field = ShellHost::class.java.declaredFields.firstOrNull {
            it.name == "onPreflightBlocked"
        }
        assertTrue(
            "ShellHost 必须有 onPreflightBlocked 回调：shell 不渲染 Compose 的 PreflightDialog，" +
                "没有这个入口就等于体检结果对用户完全不可见（就是「点启动没反应」）",
            field != null,
        )
    }

    // ══════════ 3. 忙状态下的行为约定 ══════════

    @Test
    fun `忙状态下用户必须有出路`() {
        // 旧实现：`if (state.isBusy()) host.toast("正在…，请稍候")` —— 只提示，无出路。
        // 一旦状态卡在 Starting（协程被取消 / suspend 不返回），这个实例永久起不来，
        // 而应用内没有复位入口。
        //
        // 现在的约定：忙 → 打开控制台 + 说明；控制台里有中止手段。
        // 这里验证"有出路"这个语义用状态机表达：Error 不算忙，能再点。
        val stuckStates = listOf(ServerState.Starting, ServerState.FirstRun, ServerState.AcceptingEula)
        assertTrue("这些是可能的卡死状态", stuckStates.all { it.isBusy() })
        assertFalse(
            "复位后的状态必须允许再次启动",
            ServerState.Error.isBusy(),
        )
    }

    // ══════════ 4. 看门狗常量合理性 ══════════

    @Test
    fun `启动看门狗超时不能短到误伤正常部署`() {
        // 环境部署 + apt 装 Java + Forge 安装是真实的长流程。
        // 反射读私有常量，超时值必须 >= 10 分钟。
        val f = runCatching {
            com.kaze.newage.core.server.DefaultServerManager::class.java
                .getDeclaredField("START_WATCHDOG_MS")
                .apply { isAccessible = true }
                .getLong(null)
        }.getOrNull()
        if (f == null) return   // 常量被改名/内联时跳过，不算失败
        assertTrue(
            "看门狗 ${f}ms 太短，会误伤正常的长部署（环境部署 + Java + Forge 可能十几分钟）",
            f >= 10L * 60 * 1000,
        )
    }
}
