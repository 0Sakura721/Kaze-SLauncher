package com.kaze.newage.core.server

import com.kaze.newage.core.server.ServerPreflightCheck.Severity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 体检新增的第一项：**实例目录已丢失**。
 *
 * ## 为什么它必须是第一项
 * `instances.json` 存的是绝对路径。清除应用数据、换过「设置 → 存储」里的
 * 实例目录、或目录被文件管理器删掉之后：
 *
 * - 记录还在，列表里也看得见
 * - 但 `instance.dir` 指向一个不存在的路径
 * - 一启动就失败，而旧版首次启动路径上没有兜底 → 界面毫无反应
 *
 * 用户最后的自救手段是**清除应用数据**（把 JSON 一起抹掉）——
 * 这就是真机上发生的事。一条记录的问题不该需要清空全部数据。
 *
 * 目录都没了，jar / eula / 端口这些检查全是噪音，所以直接返回这一条。
 */
class PreflightDirMissingTest {

    private fun snap(dirMissing: Boolean = true) = ServerPreflightCheck.Snapshot(
        coreType = com.kaze.newage.data.model.CoreType.PAPER,
        mcVersion = "1.20.4",
        javaMajor = 17,
        memoryMb = 2048,
        port = 25565,
        eulaAccepted = true,
        coreJarExists = true,
        coreJarBytes = 40_000_000,
        freeDiskBytes = 10L * 1024 * 1024 * 1024,
        dirMissing = dirMissing,
    )

    @Test
    fun `目录缺失是 BLOCKER`() {
        val issues = ServerPreflightCheck.check(snap())
        val i = issues.firstOrNull { it.id == "dir_missing" }
        assertTrue("应命中 dir_missing", i != null)
        assertEquals(Severity.BLOCKER, i!!.severity)
        assertTrue(ServerPreflightCheck.hasBlocker(issues))
    }

    @Test
    fun `目录缺失时只报这一条，不叠加噪音`() {
        // 即使同时传了"jar 不存在"之类的状态，也只该看到目录那一条 ——
        // 用户在一个已经消失的目录上看到"jar 缺失"只会更困惑
        val issues = ServerPreflightCheck.check(
            ServerPreflightCheck.Snapshot(
                dirMissing = true,
                coreJarExists = false,
                coreJarBytes = 0,
                eulaAccepted = false,
                memoryMb = 256,
                port = 80,
                freeDiskBytes = 1,
            ),
        )
        assertEquals("只报目录这一条", 1, issues.size)
        assertEquals("dir_missing", issues[0].id)
    }

    @Test
    fun `目录缺失没有一键修复动作`() {
        // 目录没了没法"自动修"：要么用户在设置里重选目录，要么重建实例。
        // 给一个假按钮只会让用户点完发现没用。
        val i = ServerPreflightCheck.check(snap()).first { it.id == "dir_missing" }
        assertNull("不该提供 fix", i.fix)
    }

    @Test
    fun `目录正常时完全不出现这一项`() {
        val issues = ServerPreflightCheck.check(snap(dirMissing = false))
        assertFalse(issues.any { it.id == "dir_missing" })
    }

    @Test
    fun `提示文案要说清常见原因`() {
        val i = ServerPreflightCheck.check(snap()).first { it.id == "dir_missing" }
        // 用户需要知道"为什么"才能避免下次再踩
        val detail = i.detail
        assertTrue("应提到清除数据：$detail", detail.contains("清除数据"))
        // 标题要直白
        assertTrue("标题应说明目录丢失：${i.title}", i.title.contains("目录"))
    }

    @Test
    fun `默认参数不影响既有调用点`() {
        // dirMissing 默认 false：所有没传这个字段的既有测试/调用点行为不变
        val issues = ServerPreflightCheck.check(
            ServerPreflightCheck.Snapshot(
                mcVersion = "1.20.4", javaMajor = 17, memoryMb = 2048,
                coreJarExists = true, coreJarBytes = 40_000_000,
                eulaAccepted = true, freeDiskBytes = 10L * 1024 * 1024 * 1024,
            ),
        )
        assertTrue("健康实例不该有问题：$issues", issues.isEmpty())
    }
}
