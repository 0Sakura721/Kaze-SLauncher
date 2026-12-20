package com.kaze.newage.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.kaze.newage.NewAgeApp
import com.kaze.newage.core.i18n.AppLanguage
import com.kaze.newage.core.i18n.LanguageState
import com.kaze.newage.ui.screens.DiagnosticsScreen
import com.kaze.newage.ui.screens.buildDiagnosticsCopyText
import com.kaze.newage.ui.theme.AppThemeMode
import com.kaze.newage.ui.theme.NewAgeTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast

/**
 * 诊断日志页的「复制」按钮。
 *
 * 页面上有两段：应用日志（最近 1200 行）与环境自检（diagnostics.txt 尾部）。
 * 复制必须把**两段都**带上并带标题 —— 只复制文件或只复制应用日志，用户贴进反馈时
 * 就少了另一半现场（而环境自检恰恰是真机上定位「部署/启动失败」的关键）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "zh-rCN-w411dp-h891dp-xhdpi")
class DiagnosticsCopyTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun vm(): AppViewModel =
        AppViewModel(ApplicationProvider.getApplicationContext<NewAgeApp>())

    private fun clipboardText(): String? {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0).text?.toString()
    }

    /**
     * 用「抽一帧 + sleep」轮询而不是 composeRule.waitUntil：和 ConsoleFollowTest 同样的理由
     * —— 等的是 Dispatchers.IO 上的真实读盘，Compose 的 idle 判定与虚拟时钟靠不住。
     */
    private fun awaitText(text: String, timeoutMs: Long = 15_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            composeRule.waitForIdle()
            val found = composeRule.onAllNodesWithText(text, substring = true)
                .fetchSemanticsNodes().isNotEmpty()
            if (found) return
            Thread.sleep(20)
        }
        composeRule.waitForIdle()
        error("界面在 ${timeoutMs}ms 内没有出现文本：$text")
    }

    @Test
    fun `复制文本包含应用日志与环境自检两段以及各自标题`() {
        val out = buildDiagnosticsCopyText("app-line-1\napp-line-2", "env-line-1")
        assertTrue("应带应用日志标题", out.contains("应用日志"))
        assertTrue("应带环境自检标题", out.contains("环境自检"))
        assertTrue(out.contains("app-line-1"))
        assertTrue(out.contains("app-line-2"))
        assertTrue(out.contains("env-line-1"))
        assertTrue("应用日志段应排在环境自检段之前", out.indexOf("应用日志") < out.indexOf("环境自检"))
    }

    @Test
    fun `点复制把两段写进剪贴板并提示已复制`() {
        val model = vm()
        // 先把应用日志落到磁盘上（真实的 AppLogStore 写入路径）
        val logFile = model.appLog.currentFile()
        logFile.parentFile?.mkdirs()
        logFile.appendText("app-line-from-file\n")
        // AppViewModel init 会在 appScope 里跑一次环境自检并覆写 diagnostics.txt；
        // 等它落盘完成再写测试内容，避免被后到的真实自检覆盖（否则用例会偶发失败）。
        val diagnostics = model.prootEnv.diagnosticsFile()
        val dumpDeadline = System.currentTimeMillis() + 15_000
        while (!diagnostics.exists() && System.currentTimeMillis() < dumpDeadline) {
            Thread.sleep(20)
        }
        diagnostics.parentFile?.mkdirs()
        diagnostics.writeText("env-line-from-diagnostics\n")

        composeRule.setContent {
            NewAgeTheme(mode = AppThemeMode.M3, darkTheme = false, colorSource = "custom") {
                DiagnosticsScreen(viewModel = model, onBack = {})
            }
        }
        composeRule.waitForIdle()

        // 两段内容都读出来之后，「复制」才可点
        awaitText("app-line-from-file")
        awaitText("env-line-from-diagnostics")
        composeRule.waitForIdle()

        val copy = composeRule.onNodeWithText("  复制")
        copy.assertIsDisplayed()
        copy.assertIsEnabled()
        composeRule.onNodeWithText("  刷新").assertIsDisplayed()
        composeRule.onNodeWithText("  分享").assertIsDisplayed()
        composeRule.onNodeWithText("  清空").assertIsDisplayed()

        copy.performClick()
        composeRule.waitForIdle()

        val copied = clipboardText()
        assertNotNull("点复制后剪贴板必须有内容", copied)
        assertTrue("应包含应用日志内容，实际：$copied", copied!!.contains("app-line-from-file"))
        assertTrue("应包含环境自检内容，实际：$copied", copied.contains("env-line-from-diagnostics"))
        assertTrue("应包含两段标题，实际：$copied", copied.contains("应用日志") && copied.contains("环境自检"))
        assertEquals("已复制诊断日志", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `英文界面下复制文本的标题译文生效`() {
        val before = LanguageState.isChinese
        try {
            LanguageState.apply(AppLanguage.EN, java.util.Locale.ENGLISH)
            val out = buildDiagnosticsCopyText("a", "b")
            assertTrue("英文界面应显示英文标题，实际：$out", out.contains("App logs"))
            assertTrue(out.contains("Environment self-check"))
        } finally {
            LanguageState.apply(
                if (before) AppLanguage.ZH else AppLanguage.EN,
                if (before) java.util.Locale.SIMPLIFIED_CHINESE else java.util.Locale.ENGLISH,
            )
        }
    }
}
