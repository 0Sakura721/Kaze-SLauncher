package com.kaze.newage.core.server

import com.kaze.newage.data.model.CoreType
import com.kaze.newage.core.server.ServerPreflightCheck.Severity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **回归测试**：真机上"点启动没反应"的那两个原因。
 *
 * 现场日志：
 * ```
 * W KazeEnv : isReady=false，缺失: rootfs
 * ```
 * 然后就没有然后了 —— env.setup 没跑、服务端没起、界面无反应。
 *
 * 根因两条：
 *
 * 1. **`eula.txt` 不存在被判成"未接受 EULA"BLOCKER**
 *    `EulaHandler.isAccepted` 对不存在的文件返回 `false`（对"能否启动"是对的），
 *    但体检把它当三态用 → **每个新实例**都命中 `eula_not_accepted` BLOCKER
 *    → `startInstance` 直接 return → 部署和启动全都没跑。
 *
 *    不存在的 `eula.txt` 语义是"未知"（服务端首启才生成），应该是 WARN 不是 BLOCKER。
 *
 * 2. **环境未部署时不该做常规体检**
 *    核心 jar / eula / 端口这些检查都假定环境已就绪，而首次启动本来就要先跑
 *    `env.setup`。这时拦下来等于拦掉首次启动。
 */
class PreflightFirstRunRegressionTest {

    private fun snap(
        coreType: CoreType = CoreType.PAPER,
        mcVersion: String = "1.20.4",
        javaMajor: Int = 17,
        memoryMb: Int = 2048,
        port: Int = 25565,
        otherPorts: Set<Int> = emptySet(),
        eulaAccepted: Boolean? = true,
        coreJarExists: Boolean = true,
        coreJarBytes: Long = 5_000_000,
        freeDiskBytes: Long = 10L * 1024 * 1024 * 1024,
    ) = ServerPreflightCheck.Snapshot(
        coreType, mcVersion, javaMajor, memoryMb, port, otherPorts,
        eulaAccepted, coreJarExists, coreJarBytes, freeDiskBytes,
    )

    // ══════════ 回归 1：eula.txt 不存在不是 BLOCKER ══════════

    @Test
    fun `eula 文件不存在只是警告，不拦启动`() {
        // 这就是真机上每个新实例的状态：eula.txt 还没被服务端生成
        val issues = ServerPreflightCheck.check(snap(eulaAccepted = null))
        val eula = issues.firstOrNull { it.id == "eula_unknown" }
        assertTrue("应有 eula_unknown 提示", eula != null)
        assertEquals(Severity.WARN, eula!!.severity)
        assertFalse(
            "**这是那次真机事故的核心**：不存在的 eula.txt 不能拦住启动",
            ServerPreflightCheck.hasBlocker(issues),
        )
    }

    @Test
    fun `eula 文件存在且为 false 才是 BLOCKER`() {
        val issues = ServerPreflightCheck.check(snap(eulaAccepted = false))
        val eula = issues.firstOrNull { it.id == "eula_not_accepted" }
        assertTrue(eula != null)
        assertEquals(Severity.BLOCKER, eula!!.severity)
        assertTrue(ServerPreflightCheck.hasBlocker(issues))
    }

    @Test
    fun `新实例的完整快照不该有任何 BLOCKER`() {
        // 模拟刚建好的实例：jar 已下好、eula.txt 还没生成、环境未部署但这里不传
        val issues = ServerPreflightCheck.check(
            snap(
                coreType = CoreType.PAPER,
                mcVersion = "1.20.4",
                javaMajor = 17,
                memoryMb = 2048,
                port = 25565,
                eulaAccepted = null,      // ← 关键：文件还没生成
                coreJarExists = true,
                coreJarBytes = 40_000_000,
            ),
        )
        assertFalse(
            "新实例必须能直接启动，否则用户看到的就是「点启动没反应」",
            ServerPreflightCheck.hasBlocker(issues),
        )
    }

    // ══════════ 回归 2：三态语义 ══════════

    @Test
    fun `eula 三态区分清楚`() {
        // null = 未知（服务端首启才生成）→ WARN，有 fix（可以提前替他写）
        val unknown = ServerPreflightCheck.check(snap(eulaAccepted = null))
        assertEquals(Severity.WARN, unknown.first { it.id == "eula_unknown" }.severity)

        // false = 明确拒绝过 → BLOCKER
        val rejected = ServerPreflightCheck.check(snap(eulaAccepted = false))
        assertEquals(Severity.BLOCKER, rejected.first { it.id == "eula_not_accepted" }.severity)

        // true = 已接受 → 不出现任何 EULA 相关项
        val accepted = ServerPreflightCheck.check(snap(eulaAccepted = true))
        assertTrue(accepted.none { it.id.startsWith("eula") })
    }

    // ══════════ 其他阻塞项仍然有效（别为了修回归把功能改没了）══════════

    @Test
    fun `核心 jar 缺失仍然是 BLOCKER`() {
        val issues = ServerPreflightCheck.check(snap(coreJarExists = false))
        assertTrue(ServerPreflightCheck.hasBlocker(issues))
        assertTrue(issues.any { it.id == "core_missing" })
    }

    @Test
    fun `Java 太低仍然是 BLOCKER`() {
        val issues = ServerPreflightCheck.check(snap(mcVersion = "1.20.4", javaMajor = 8))
        assertTrue(ServerPreflightCheck.hasBlocker(issues))
    }

    @Test
    fun `内存过低仍然是 BLOCKER`() {
        val issues = ServerPreflightCheck.check(snap(memoryMb = 256))
        assertTrue(ServerPreflightCheck.hasBlocker(issues))
    }

    @Test
    fun `端口冲突仍然是 BLOCKER`() {
        val issues = ServerPreflightCheck.check(snap(port = 25565, otherPorts = setOf(25565)))
        assertTrue(ServerPreflightCheck.hasBlocker(issues))
    }

    // ══════════ 新实例只有 WARN 时也不该拦 ══════════

    @Test
    fun `只有 WARN 时 hasBlocker 为 false`() {
        // 新实例：eula 未知（WARN）+ 内存偏紧（WARN）→ 仍应放行
        val issues = ServerPreflightCheck.check(
            snap(eulaAccepted = null, memoryMb = 1024, coreType = CoreType.FORGE),
        )
        assertTrue("应有多条 WARN", issues.isNotEmpty())
        assertTrue("应全是 WARN", issues.all { it.severity == Severity.WARN })
        assertFalse("不能拦启动", ServerPreflightCheck.hasBlocker(issues))
    }
}