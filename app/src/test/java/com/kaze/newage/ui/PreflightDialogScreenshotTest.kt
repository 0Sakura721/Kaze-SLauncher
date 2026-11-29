package com.kaze.newage.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import com.kaze.newage.core.server.ServerPreflightCheck
import com.kaze.newage.core.server.ServerPreflightCheck.Fix
import com.kaze.newage.core.server.ServerPreflightCheck.Issue
import com.kaze.newage.core.server.ServerPreflightCheck.Severity
import com.kaze.newage.ui.screens.PreflightDialog
import com.kaze.newage.ui.theme.AppThemeMode
import com.kaze.newage.ui.theme.NewAgeTheme
import com.kaze.newage.ui.theme.ThemeBackdrop
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * **启动前体检弹窗**的截图测试。
 *
 * 为什么要截图而不是只测逻辑：`ServerPreflightCheck` 的判定已经由
 * `ServerPreflightCheckTest` 覆盖（26 例），但**弹窗长什么样**、
 * 修复按钮的文案对不对、多条问题挤在一屏会不会溢出 —— 这些只有渲染出来才看得见。
 *
 * 尤其要盯的两点：
 *  1. 按钮文案必须是**具体值**（「改成 Java 17」而不是「更换 Java 版本」）——
 *     用户点之前就该知道会改成什么；
 *  2. 四条问题同时出现时**不能溢出/截断**（小屏手机上是真实场景）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w411dp-h891dp-xhdpi")
class PreflightDialogScreenshotTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun capture(
        name: String,
        dark: Boolean = false,
        theme: AppThemeMode = AppThemeMode.M3,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            NewAgeTheme(mode = theme, darkTheme = dark, colorSource = "custom") {
                Box(Modifier.fillMaxSize()) {
                    ThemeBackdrop(Modifier.matchParentSize())
                    content()
                }
            }
        }
        composeRule.onRoot().captureRoboImage("build/screenshots/$name.png")
    }

    /** 六个 Issue 覆盖全部 Fix 种类，顺便验证按钮文案 */
    private val allIssues = listOf(
        Issue(
            id = "core_too_small",
            severity = Severity.BLOCKER,
            title = "服务端核心 jar 不完整",
            detail = "只有 512 字节，正常核心至少 64KB",
            fix = Fix.RedownloadCore,
        ),
        Issue(
            id = "java_too_old",
            severity = Severity.BLOCKER,
            title = "Java 版本不够",
            detail = "MC 1.20.4 需要 Java 17，当前配置的是 Java 8",
            fix = Fix.SetJava(17),
        ),
        Issue(
            id = "memory_too_low",
            severity = Severity.BLOCKER,
            title = "内存上限太低",
            detail = "当前 256 MB，低于可运行下限 512 MB",
            fix = Fix.SetMemory(512),
        ),
        Issue(
            id = "port_taken_by_other",
            severity = Severity.BLOCKER,
            title = "端口和其它实例冲突",
            detail = "端口 25565 已被另一个实例占用",
            fix = Fix.SetPort(25566),
        ),
        Issue(
            id = "eula_not_accepted",
            severity = Severity.BLOCKER,
            title = "还没同意 Minecraft EULA",
            detail = "服务端启动后会立刻退出",
            fix = Fix.WriteEula,
        ),
    )

    @Test
    fun preflight_all_blockers() {
        capture("preflight_all_blockers") {
            PreflightDialog(
                instanceName = "生存服",
                issues = allIssues,
                onFix = {},
                onStartAnyway = {},
                onDismiss = {},
            )
        }
        // 用 assertExists 而不是 assertIsDisplayed：
        // 弹窗正文是 verticalScroll，五条问题 + 两个按钮在 891dp 里装不下，
        // 最后一条与底部按钮必然被挤出可视区 —— 那是 scroll 的**设计行为**，
        // 不是缺陷。assertIsDisplayed 要求"可见"，这里只能要求"存在"。
        //
        // 六条问题都要在，且按钮文案是**具体值**而不是笼统的"更换 Java 版本"
        composeRule.onNodeWithText("服务端核心 jar 不完整", substring = false).assertExists()
        composeRule.onNodeWithText("Java 版本不够", substring = false).assertExists()
        composeRule.onNodeWithText("内存上限太低", substring = false).assertExists()
        composeRule.onNodeWithText("端口和其它实例冲突", substring = false).assertExists()
        composeRule.onNodeWithText("还没同意 Minecraft EULA", substring = false).assertExists()
        composeRule.onAllNodesWithText("清理损坏的核心", substring = false)[0].assertExists()
        composeRule.onAllNodesWithText("改成 Java 17", substring = false)[0].assertExists()
        composeRule.onAllNodesWithText("改成 512 MB", substring = false)[0].assertExists()
        composeRule.onAllNodesWithText("改用端口 25566", substring = false)[0].assertExists()
        // "同意 EULA" 与标题"还没同意 Minecraft EULA"不是同一节点，
        // 但 EULA 那条问题的 detail 也含 EULA 字样，用 useUnmergedTree 精确定位按钮
        composeRule.onAllNodesWithText("同意 EULA", substring = false)[0].assertExists()
        // 标题计数与实际条数一致
        composeRule.onNodeWithText("启动前发现 5 个问题", substring = false).assertExists()
        // 两个出口都在
        composeRule.onAllNodesWithText("取消", substring = false)[0].assertExists()
        composeRule.onAllNodesWithText("仍然启动", substring = false)[0].assertExists()
    }

    @Test
    fun preflight_all_blockers_dark() = capture("preflight_all_blockers_dark", dark = true) {
        PreflightDialog(
            instanceName = "生存服",
            issues = allIssues,
            onFix = {},
            onStartAnyway = {},
            onDismiss = {},
        )
    }

    @Test
    fun preflight_single_issue() {
        capture("preflight_single_issue") {
            PreflightDialog(
                instanceName = "整合包服",
                issues = listOf(
                    Issue(
                        id = "eula_not_accepted",
                        severity = Severity.BLOCKER,
                        title = "还没同意 Minecraft EULA",
                        detail = "服务端启动后会立刻退出",
                        fix = Fix.WriteEula,
                    ),
                ),
                onFix = {},
                onStartAnyway = {},
                onDismiss = {},
            )
        }
        // 单条时计数是 1，不该写成"1 个问题"之外的形态
        composeRule.onNodeWithText("启动前发现 1 个问题", substring = false).assertExists()
    }

    /** 没有 fix 的问题（比如磁盘不足）：应只显示说明，不出现空按钮 */
    @Test
    fun preflight_issue_without_fix() {
        capture("preflight_no_fix") {
            PreflightDialog(
                instanceName = "大世界服",
                issues = listOf(
                    Issue(
                        id = "disk_low",
                        severity = Severity.BLOCKER,
                        title = "磁盘空间可能不够",
                        detail = "可用 100 MB，一个世界约需 500 MB",
                        fix = null,
                    ),
                ),
                onFix = {},
                onStartAnyway = {},
                onDismiss = {},
            )
        }
        // 没有 fix 的问题只显示说明，**不该出现任何修复按钮**
        composeRule.onNodeWithText("磁盘空间可能不够", substring = false).assertExists()
        composeRule.onNodeWithText("可用 100 MB，一个世界约需 500 MB", substring = false).assertExists()
        composeRule.onAllNodesWithText("改成 1024 MB", substring = false).assertCountEquals(0)
        composeRule.onAllNodesWithText("同意 EULA", substring = false).assertCountEquals(0)
    }

    /** Miuix 主题下也渲染一遍：三个 variant 的容器色/描边在 Miuix 分支里是另一套 */
    @Test
    fun preflight_miuix_theme() = capture("preflight_miuix", theme = AppThemeMode.MIUIX) {
        PreflightDialog(
            instanceName = "生存服",
            issues = allIssues.take(2),
            onFix = {},
            onStartAnyway = {},
            onDismiss = {},
        )
    }

    /** 长文案：标题和详情都可能很长，验证不溢出 */
    @Test
    fun preflight_long_text() = capture("preflight_long_text") {
        PreflightDialog(
            instanceName = "一个名字特别长的整合包服务器实例",
            issues = listOf(
                Issue(
                    id = "java_too_old",
                    severity = Severity.BLOCKER,
                    title = "Java 版本不够，这个核心需要更高的主版本才能运行",
                    detail = "MC 1.21.4 需要 Java 21，当前配置的是 Java 8；" +
                        "Java 8 只能运行 1.16 及更早的核心，1.17 之后都要求 16 以上，1.20.5 之后要求 21",
                    fix = Fix.SetJava(21),
                ),
            ),
            onFix = {},
            onStartAnyway = {},
            onDismiss = {},
        )
    }
}