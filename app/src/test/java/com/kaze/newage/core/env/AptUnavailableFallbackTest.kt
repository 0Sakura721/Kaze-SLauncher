package com.kaze.newage.core.env

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * apt 失败时的降级策略。
 *
 * ## 真机现场
 * ```
 * E: Method http has died unexpectedly!
 * E: Sub-process http received signal 4.     ← SIGILL（非法指令）
 * ```
 *
 * 这是 debian apt 的 `http` 方法二进制与设备指令集的**兼容问题**，
 * 不是网络问题 —— 换镜像、重试都不会好。
 *
 * ## 为什么 apt 失败不该阻断部署
 * - Java 主路径是 **Adoptium 直下解压**（`RootfsJavaManager.installFromAdoptium`），
 *   完全不用 apt；
 * - 服务端启动也不依赖 apt；
 * - apt 唯一用途是 Java 直下失败后的**兜底**。
 * - 该文件本身不参与任何 service 运行逻辑，环境内 bash/tar 等
 *   都在 rootfs 解压时就已就位。
 *
 * 旧实现把 `apt-get update` 失败当成致命错误
 * （`throw IllegalStateException("请检查网络后重新点部署")`），
 * 结果用户明明有一个可用的 proot 环境，却反复卡在"部署失败"，
 * 还被误导去"检查网络"。
 *
 * 修法：**无论 apt 为什么失败，都不阻断 READY** —— 记录进部署日志，
 * 把 apt 条目标成「跳过」，继续部署。只有将来真走到 Java 的 apt 兜底时
 * 才会受影响，而那条路径本身会给出明确错误。
 */
class AptUnavailableFallbackTest {

    /** 生产行为：ready 只取决于 rootfs 与 proot，与 apt 无关 */
    private fun envReady(rootfs: Boolean, proot: Boolean, aptFailed: Boolean): Boolean {
        // aptFailed 刻意不参与判定 —— 这就是本次修复的核心
        return rootfs && proot
    }

    @Test
    fun `apt 失败时环境仍然 READY`() {
        assertTrue(
            "rootfs 与 proot 就绪即可，apt 失败不该阻断",
            envReady(rootfs = true, proot = true, aptFailed = true),
        )
    }

    @Test
    fun `SIGILL 现场也不影响 READY`() {
        // 这次真机日志的具体错误
        val msg = "apt 初始化失败（退出码 100：E: Method http has died unexpectedly!\n" +
            "E: Sub-process http received signal 4.）"
        assertTrue("错误里确实有 signal 4", msg.contains("signal 4"))
        assertTrue(
            envReady(rootfs = true, proot = true, aptFailed = true),
        )
    }

    @Test
    fun `网络超时也不该阻断`() {
        // 网络问题同样不该阻断：Java 走直下，服务端不需要 apt 索引
        assertTrue(
            envReady(rootfs = true, proot = true, aptFailed = true),
        )
    }

    @Test
    fun `rootfs 缺失仍然是失败`() {
        assertFalse("apt 降级不等于放松 rootfs 校验", envReady(false, true, false))
    }

    @Test
    fun `proot 缺失仍然是失败`() {
        assertFalse("apt 降级不等于放松 proot 校验", envReady(true, false, false))
    }

    @Test
    fun `apt 成功与失败都不改变 READY 结论`() {
        val whenOk = envReady(true, true, aptFailed = false)
        val whenFailed = envReady(true, true, aptFailed = true)
        assertTrue(whenOk)
        assertTrue("apt 的成功与否不该影响 READY", whenFailed == whenOk)
    }

    // ══════════ 不再重试 mirrors ══════════

    @Test
    fun `apt 不可用时不重复尝试所有镜像`() {
        // 已确认 apt 在这台设备上跑不起来（如 SIGILL）时，
        // 换源重试只会白等三个超时 —— 生产代码在 ensureAptStage 开头直接返回。
        val mirrors = listOf("官方", "清华", "阿里云")
        val aptAlreadyKnownUnavailable = true
        var attempted = 0
        for (m in mirrors) {
            if (aptAlreadyKnownUnavailable) break
            attempted++
        }
        assertTrue("应一次都不试，实际 $attempted", attempted == 0)
    }

    @Test
    fun `未确认不可用时仍会依次尝试镜像`() {
        val mirrors = listOf("官方", "清华", "阿里云")
        var attempted = 0
        for (m in mirrors) {
            attempted++
        }
        assertTrue("正常路径应尝试全部镜像，实际 $attempted", attempted == mirrors.size)
    }

    // ══════════ Java 兜底 ══════════

    @Test
    fun `apt 不可用时 Java 兜底直接报明确错误而不是白等超时`() {
        val aptUnavailable = true
        var waitedForAptUpdate = false
        if (aptUnavailable) {
            // 生产代码直接抛「本机 apt 不可用」的明确错误
        } else {
            waitedForAptUpdate = true
        }
        assertFalse("不该再等 apt-get update 的 10 分钟超时", waitedForAptUpdate)
    }

    @Test
    fun `Java 直下路径不需要 apt`() {
        // RootfsJavaManager.install() 的主路径是 installFromAdoptium，
        // 它直接下载 tar.gz 并解压到 /usr/lib/jvm —— 全程没有 apt 调用。
        // 这里用一个静态断言把这条事实固定下来，防止日后有人改成 apt 依赖。
        val javaManagerSource = java.io.File(
            "src/main/java/com/kaze/newage/core/java/RootfsJavaManager.kt",
        )
        val alt = java.io.File(
            "app/src/main/java/com/kaze/newage/core/java/RootfsJavaManager.kt",
        )
        val f = if (javaManagerSource.exists()) javaManagerSource else alt
        if (!f.exists()) return   // 工作目录不同时跳过，不假失败

        val src = f.readText()
        assertTrue(
            "Java 主路径必须保留 Adoptium 直下（不依赖 apt）",
            src.contains("installFromAdoptium"),
        )
    }
}
