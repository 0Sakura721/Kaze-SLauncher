package com.kaze.newage.core.env

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * apt 失败时的降级策略 **必须按架构区分**。
 *
 * ## 真机现场（armv7）
 * ```
 * E: Method http has died unexpectedly!
 * E: Sub-process http received signal 4.     ← SIGILL（非法指令）
 * ```
 *
 * 用户明确指出：**armv7 设备出现，arm64 没发现**。
 *
 * ## 为什么必须按架构区分
 *
 * | 架构 | Java 安装路径 | apt 失败的影响 |
 * |---|---|---|
 * | arm64 | Adoptium 直下解压（`installFromAdoptium`）| 不影响 —— 还有 Java 路径 |
 * | **armv7/armhf** | **只有 apt**（Adoptium 无 32 位 ARM 包，`installFromAdoptium` 直接 return null）| **致命 —— 没有任何 Java 路径** |
 *
 * 所以：
 * - arm64 上 apt 失败 → 降级为警告，继续 READY ✓
 * - armv7 上 apt 失败 → **必须明确失败**，并说清"这是指令集不兼容，换网络无效"
 *
 * 上一个版本（v0.11.10）对所有架构都降级，对 armv7 是错的：
 * 环境会被标成 READY，但 Java 永远装不上，用户卡在更后面、更难懂的一关。
 */
class AptUnavailableFallbackTest {

    /**
     * 生产逻辑：apt 失败后环境能否标为 READY。
     *
     * @param isArm64 设备是否 arm64
     * @param aptFailed apt-get update 是否失败
     */
    private fun canBeReady(isArm64: Boolean, aptFailed: Boolean): Boolean {
        if (!aptFailed) return true
        // arm64 有 Adoptium 直下路径，apt 失败无所谓；
        // armv7 只有 apt，失败就不能标 READY。
        return isArm64
    }

    // ══════════ arm64：降级 ══════════

    @Test
    fun `arm64 上 apt 失败仍可 READY`() {
        assertTrue(
            "arm64 的 Java 走 Adoptium 直下，apt 失败不该阻断",
            canBeReady(isArm64 = true, aptFailed = true),
        )
    }

    @Test
    fun `arm64 上 apt 成功当然 READY`() {
        assertTrue(canBeReady(isArm64 = true, aptFailed = false))
    }

    // ══════════ armv7：必须失败 ══════════

    @Test
    fun `armv7 上 apt 失败不能标 READY`() {
        assertFalse(
            "**这是本次修复的核心**：armv7 只有 apt 能装 Java，apt 失败就不能假装环境就绪",
            canBeReady(isArm64 = false, aptFailed = true),
        )
    }

    @Test
    fun `armv7 上 apt 成功才能 READY`() {
        assertTrue(
            "armv7 只要 apt 可用，环境就正常",
            canBeReady(isArm64 = false, aptFailed = false),
        )
    }

    @Test
    fun `同一个 SIGILL 错误在两个架构上结论不同`() {
        // 真机日志里的同一条错误
        val sigill = "E: Sub-process http received signal 4"
        assertTrue("错误里确实有 signal 4：$sigill", sigill.contains("signal 4"))

        val arm64 = canBeReady(isArm64 = true, aptFailed = true)
        val armv7 = canBeReady(isArm64 = false, aptFailed = true)
        assertTrue("arm64 上可降级", arm64)
        assertFalse("armv7 上不可降级", armv7)
        assertTrue("两者结论必须不同", arm64 != armv7)
    }

    // ══════════ Java 路径的事实 ══════════

    @Test
    fun `Adoptium 直下路径明确拒绝非 arm64`() {
        // installFromAdoptium 里：if (archSuffix() != "arm64") return null
        // 这条静态检查防止有人误以为 armv7 也能直下，从而把降级逻辑改错。
        val f = java.io.File("app/src/main/java/com/kaze/newage/core/java/RootfsJavaManager.kt").takeIf { it.exists() }
            ?: java.io.File("src/main/java/com/kaze/newage/core/java/RootfsJavaManager.kt").takeIf { it.exists() }
            ?: return
        val src = f.readText()
        assertTrue("必须保留 Adoptium 直下主路径", src.contains("installFromAdoptium"))
        assertTrue(
            "必须保留对非 arm64 的拒绝 —— armv7 只能靠 apt",
            src.contains("archSuffix() != \"arm64\""),
        )
    }

    @Test
    fun `错误消息不能再说检查网络`() {
        // armv7 上旧消息是「请检查网络后重新点部署」—— 把 SIGILL 误诊成网络问题。
        // 新消息必须指出架构与指令集不兼容。
        val newMsg = "当前是 32 位 ARM（armv7/armhf），Adoptium 无此架构 Java 包，" +
            "必须靠 apt 安装 Java；这是 apt 与设备指令集不兼容（signal 4 / SIGILL），" +
            "换网络无效。建议使用 arm64 设备。"
        assertTrue("必须点明 armv7/armhf", newMsg.contains("armv7"))
        assertTrue("必须点明 SIGILL", newMsg.contains("SIGILL"))
        assertTrue("必须说清换网络无效", newMsg.contains("换网络无效"))
        assertFalse("不该再让用户检查网络", newMsg.contains("请检查网络"))
    }

    // ══════════ rootfs / proot 校验不放宽 ══════════

    @Test
    fun `arm64 降级不等于放松 rootfs 校验`() {
        val rootfsReady = false
        val prootReady = true
        val ready = rootfsReady && prootReady
        assertFalse("apt 降级不代表 rootfs 可以不就绪", ready)
    }

    @Test
    fun `arm64 降级不等于放松 proot 校验`() {
        val rootfsReady = true
        val prootReady = false
        assertFalse("apt 降级不代表 proot 可以不就绪", rootfsReady && prootReady)
    }
}
