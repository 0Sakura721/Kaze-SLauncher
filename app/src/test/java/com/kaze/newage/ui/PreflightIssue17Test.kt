package com.kaze.newage.ui

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.kaze.newage.NewAgeApp
import com.kaze.newage.core.server.ServerPreflightCheck
import com.kaze.newage.core.server.ServerPreflightCheck.Fix
import com.kaze.newage.core.server.ServerPreflightCheck.Issue
import com.kaze.newage.core.server.ServerPreflightCheck.Severity
import com.kaze.newage.data.prefs.SettingsPrefs
import com.kaze.newage.ui.screens.PreflightDialog
import com.kaze.newage.ui.theme.AppThemeMode
import com.kaze.newage.ui.theme.NewAgeTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 回归测试：issue #17「主题样式 Material 3 启动无 jar 服务器会未响应」（需要切到岚主题）。
 *
 * ## 三个用户可见的症状
 *
 * 1. **Material 3 主题下点启动没反应**（岚主题能看到提示）。
 *    根因：`ui/AppRoot.kt` 里渲染 `PreflightDialog` 的那一大段，被错缩进进了
 *    `if (releaseInfo != null && !updateDialogDismissed)`（「发现新版本」弹窗）的
 *    花括号里。没有更新可提示时那段代码根本不会执行 —— 体检把启动拦下后
 *    `PreflightState.Blocked` 确实写了，但界面不渲染，用户看到的就是「点了没反应」。
 *
 * 2. **取消一次后再点启动没有反应，要重进应用才会再弹「仍然启动」**。
 *    根因：体检弹层被点外部/返回键关掉时只 `dismiss()` 了 Sheet，没有复位
 *    `PreflightState`；再点启动，`enqueueBlocked` 生成的 `Blocked` 与原值
 *    `equals` 为真（同一实例、同一组问题），`StateFlow` 判定"值没变"不下发通知。
 *    修法：`Blocked` 带自增序号 `seq`，每次入队一定是一个新值。
 *
 * 3. **每次都弹无 jar 的提示，很需要「不再提示」**。
 *    新增 `preflightEnabled` 偏好（默认开），弹窗里加「不再提示」出口：
 *    点一下同时关闭体检并直接启动当前实例；设置页可重新打开。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w411dp-h891dp-xhdpi")
class PreflightIssue17Test {

    @get:Rule
    val composeRule = createComposeRule()

    private fun vm(): AppViewModel =
        AppViewModel(ApplicationProvider.getApplicationContext<NewAgeApp>())

    private val oneBlocker = listOf(
        Issue(
            id = "core_missing",
            severity = Severity.BLOCKER,
            title = "找不到服务端核心 jar",
            detail = "实例目录里没有可启动的 jar",
            fix = Fix.RedownloadCore,
        ),
    )

    // ══════════ 1. 根因：弹窗被嵌在「发现新版本」的 if 里 ══════════

    @Test
    fun `Material 3 主题下没有更新提示时，体检弹窗仍然必须显示`() {
        val model = vm()
        // 没有更新、没有实例列表变更 —— 仅模拟「体检把启动拦下」这一件事
        model.enqueueBlocked("inst-17", "无jar测试服", oneBlocker)

        composeRule.setContent {
            NewAgeTheme(mode = AppThemeMode.M3, darkTheme = false, colorSource = "custom") {
                AppRoot(viewModel = model)
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("启动前发现 1 个问题", substring = false).assertIsDisplayed()
        composeRule.onNodeWithText("找不到服务端核心 jar", substring = false).assertIsDisplayed()
        composeRule.onNodeWithText("仍然启动", substring = false).assertIsDisplayed()
        composeRule.onNodeWithText("不再提示", substring = false).assertIsDisplayed()
    }

    // ══════════ 2. 「取消后再次点启动」必须重新发出 Blocked ══════════

    @Test
    fun `同一实例同一组问题被再次拦下时，状态值必须不相等`() {
        val model = vm()
        model.enqueueBlocked("inst-17", "无jar测试服", oneBlocker)
        val first = model.preflight.value as PreflightState.Blocked
        model.enqueueBlocked("inst-17", "无jar测试服", oneBlocker)
        val second = model.preflight.value as PreflightState.Blocked

        assertNotEquals("第二次拦截必须换新序号，否则 StateFlow 丢弃通知", first.seq, second.seq)
        assertNotEquals("整体状态必须不相等，界面才会重新弹", first, second)
        // 序号归零后其余字段完全一样 —— 证明单纯 `copy(issues)` 确实发不出通知（旧 bug）
        assertEquals(first.copy(seq = 0), second.copy(seq = 0))
    }

    @Test
    fun `拦截后又来一次同样的拦截，收集方会收到两次通知`() {
        val model = vm()
        val seen = mutableListOf<PreflightState>()
        runBlocking {
            val job = launch(Dispatchers.Unconfined) {
                model.preflight.collect { seen += it }
            }
            model.enqueueBlocked("inst-17", "无jar测试服", oneBlocker)
            model.enqueueBlocked("inst-17", "无jar测试服", oneBlocker)
            job.cancel()
        }
        // 初始 Idle + 两次 Blocked；旧实现第二次会被 StateFlow 的相等性判定吃掉
        assertEquals(1, seen.count { it is PreflightState.Blocked && it.seq == 1L })
        assertEquals(2, seen.count { it is PreflightState.Blocked })
    }

    // ══════════ 3. 「不再提示」：关闭体检并持久化，设置页能重新打开 ══════════

    @Test
    fun `preflightEnabled 默认开启，关闭后写入 SharedPreferences 且能重新打开`() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        // 注入假加密器：Robolectric 没有 AndroidKeyStore（同 SettingsPrefsAiTest）
        fun newPrefs() = SettingsPrefs(ctx, { "enc:$it" }, { it.removePrefix("enc:") })
        val prefs = newPrefs()
        assertTrue("默认必须开启启动前体检", prefs.preflightEnabled.value)

        prefs.setPreflightEnabled(false)
        assertFalse(prefs.preflightEnabled.value)
        val stored = ctx.getSharedPreferences("kaze_ui_settings", Context.MODE_PRIVATE)
        assertFalse("关闭状态必须落盘（下次启动仍生效）", stored.getBoolean("preflight_enabled", true))

        // 重新构造（等价于杀进程后重开）：仍是关闭状态
        val reloaded = newPrefs()
        assertFalse(reloaded.preflightEnabled.value)

        reloaded.setPreflightEnabled(true)
        assertTrue(newPrefs().preflightEnabled.value)
    }

    @Test
    fun `PreflightDialog 的「不再提示」按钮会回调`() {
        var neverAsked = false
        composeRule.setContent {
            NewAgeTheme(mode = AppThemeMode.M3, darkTheme = false, colorSource = "custom") {
                PreflightDialog(
                    instanceName = "无jar测试服",
                    issues = oneBlocker,
                    onFix = {},
                    onStartAnyway = {},
                    onDismiss = {},
                    onNeverAskAgain = { neverAsked = true },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("不再提示", substring = false).performClick()
        composeRule.waitForIdle()
        assertTrue("点「不再提示」必须触发回调", neverAsked)
    }
}
