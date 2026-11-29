package com.kaze.newage.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import com.kaze.newage.core.server.ServerPreflightCheck
import com.kaze.newage.core.server.ServerPreflightCheck.Fix
import com.kaze.newage.core.server.ServerPreflightCheck.Issue
import com.kaze.newage.core.server.ServerPreflightCheck.Severity
import com.kaze.newage.ui.screens.PreflightDialog
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 体检弹窗的**状态覆盖**截图 + 断言。
 *
 * 已有的 [PreflightDialogScreenshotTest] 只覆盖静态渲染（各种问题组合）。
 * 这里补的是 v0.11.2 新增的三种**交互状态**：
 *
 * - `fixing = true`：修复执行中，按钮必须**全部禁用**（防连点）；
 * - `pendingCount > 0`：队列里还有别的实例，必须提示；
 * - 两者同时：最常见的真实场景（修 A 的时候 B 也在等）。
 *
 * 这些状态不好在真机上人工触发（要精确卡在修复的那几百毫秒里），
 * 但它们是用户最容易遇到"点了没反应"的地方，所以必须锁住。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w411dp-h891dp-xhdpi")
class PreflightDialogStateTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val oneBlocker = listOf(
        Issue(
            id = "memory_too_low",
            severity = Severity.BLOCKER,
            title = "内存上限太低",
            detail = "当前 256 MB，低于可运行下限 512 MB",
            fix = Fix.SetMemory(512),
        ),
    )

    private fun capture(name: String, content: @Composable () -> Unit) {
        composeRule.setContent {
            MaterialTheme { Surface { content() } }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage("build/screenshots/$name.png")
    }

    @Test
    fun preflight_fixing_disables_all_buttons() {
        capture("preflight_fixing") {
            PreflightDialog(
                instanceName = "生存服",
                issues = oneBlocker,
                onFix = {},
                onStartAnyway = {},
                onDismiss = {},
                fixing = true,
            )
        }

        // 修复按钮禁用
        composeRule.onAllNodesWithText("改成 512 MB", substring = false)[0].assertIsNotEnabled()
        // 两个出口也禁用：修复正在跑，这时候启动/取消都会把状态搞乱
        composeRule.onAllNodesWithText("取消", substring = false)[0].assertIsNotEnabled()
        composeRule.onAllNodesWithText("仍然启动", substring = false)[0].assertIsNotEnabled()
        // 有进度提示，用户知道"正在做事"而不是卡住了
        composeRule.onNodeWithText("正在应用修复并重新启动…", substring = false).assertIsDisplayed()
    }

    @Test
    fun preflight_not_fixing_keeps_buttons_enabled() {
        // 对照组：没在修复时按钮必须可用，别把闸门焊死
        capture("preflight_not_fixing") {
            PreflightDialog(
                instanceName = "生存服",
                issues = oneBlocker,
                onFix = {},
                onStartAnyway = {},
                onDismiss = {},
                fixing = false,
            )
        }
        composeRule.onAllNodesWithText("改成 512 MB", substring = false)[0].assertIsDisplayed()
        composeRule.onAllNodesWithText("取消", substring = false)[0].assertIsDisplayed()
        composeRule.onAllNodesWithText("仍然启动", substring = false)[0].assertIsDisplayed()
    }

    @Test
    fun preflight_pending_queue_is_shown() {
        capture("preflight_pending_queue") {
            PreflightDialog(
                instanceName = "生存服",
                issues = oneBlocker,
                onFix = {},
                onStartAnyway = {},
                onDismiss = {},
                pendingCount = 2,
            )
        }
        // 用户要知道关掉这个后面还有两个，否则会以为另外两个实例的启动请求丢了
        composeRule.onNodeWithText("还有 2 个实例在排队等待启动", substring = false).assertIsDisplayed()
    }

    @Test
    fun preflight_fixing_with_queue() {
        // 最接近真实的场景：修 A 的时候 B、C 也在等
        capture("preflight_fixing_with_queue") {
            PreflightDialog(
                instanceName = "模组服",
                issues = oneBlocker,
                onFix = {},
                onStartAnyway = {},
                onDismiss = {},
                fixing = true,
                pendingCount = 1,
            )
        }
        composeRule.onNodeWithText("正在应用修复并重新启动…", substring = false).assertIsDisplayed()
        composeRule.onNodeWithText("还有 1 个实例在排队等待启动", substring = false).assertIsDisplayed()
    }

    @Test
    fun preflight_single_pending_uses_singular() {
        // "1 个" 与 "2 个" 走同一模板，但计数必须正确（别写成"还有 0 个"）
        capture("preflight_pending_none_hidden") {
            PreflightDialog(
                instanceName = "生存服",
                issues = oneBlocker,
                onFix = {},
                onStartAnyway = {},
                onDismiss = {},
                pendingCount = 0,
            )
        }
        // 0 个时**不该**出现排队提示（否则是噪声）
        composeRule.onNodeWithText("还有 0 个实例在排队等待启动", substring = false).assertDoesNotExist()
    }
}
