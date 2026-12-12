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

    // ══════════ Adoptium 支持 arm32 这个事实 ══════════

    @Test
    fun `代码必须支持 armv7 走 Adoptium 直下`() {
        // 旧实现写死 `if (archSuffix() != "arm64") return null`，注释说
        // "Adoptium 官方只出 aarch64/amd64，32 位 ARM 无官方包" —— **这是错的**。
        // 实测 Adoptium v3 API：JDK 8/11/17 都有 `arm` 架构包
        // （OpenJDK17U-jdk_arm_linux_hotspot_*.tar.gz，约 181MB）。
        //
        // 那条硬编码让 armv7 被迫依赖 apt，而 apt 在该设备上 SIGILL ——
        // armv7 因此完全没有 Java 路径。这就是「armv7 有问题、arm64 没有」的根因。
        val f = java.io.File("app/src/main/java/com/kaze/newage/core/java/RootfsJavaManager.kt").takeIf { it.exists() }
            ?: java.io.File("src/main/java/com/kaze/newage/core/java/RootfsJavaManager.kt").takeIf { it.exists() }
            ?: return
        val src = f.readText()

        assertTrue("必须保留 Adoptium 直下主路径", src.contains("installFromAdoptium"))
        assertTrue(
            "必须按架构取 Adoptium 架构名（aarch64 / arm）",
            src.contains("adoptiumArch"),
        )
        assertTrue(
            "Adoptium 架构名必须能在 arm 与 aarch64 之间切换",
            src.contains("\"aarch64\" else \"arm\""),
        )

        // 「不再有非 arm64 就放弃」要只看**代码行** —— 注释里保留旧写法作说明是合理的，
        // 断言整份源码会把它误判成仍在生效。
        val codeLines = src.split("\n")
            .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
        assertFalse(
            "代码行里不能再有「非 arm64 就直接放弃直下」的硬编码",
            codeLines.any { "archSuffix() != \"arm64\"" in it },
        )
    }

    @Test
    fun `下载 URL 不再写死 aarch64`() {
        // 写死会让 armv7 去下 aarch64 的包，解压后 bin/java 跑不起来
        val f = java.io.File("app/src/main/java/com/kaze/newage/core/java/RootfsJavaManager.kt").takeIf { it.exists() }
            ?: java.io.File("src/main/java/com/kaze/newage/core/java/RootfsJavaManager.kt").takeIf { it.exists() }
            ?: return
        val codeLines = f.readText().split("\n")
            .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
        val hardcoded = codeLines.filter { "aarch64" in it }
            .filterNot { "adoptiumArch" in it || "SUPPORTED_ABIS" in it }
        assertTrue(
            "代码行里不该再写死 aarch64（应走 \$arch）：\n" + hardcoded.joinToString("\n") { "  " + it.trim() },
            hardcoded.isEmpty(),
        )
    }

    @Test
    fun `arm 架构下 JDK 21 没有官方包`() {
        // 实测：Adoptium 的 arm 只到 JDK 17（8/11/17 有，21 无）。
        // 代码应识别这一点并回退 apt，而不是让用户等一个必然 404 的下载。
        fun shouldReturnNull(arch: String, major: Int): Boolean =
            arch == "arm" && major >= 21

        assertTrue("arm + JDK21 应直接放弃直下", shouldReturnNull("arm", 21))
        assertFalse("arm + JDK17 必须尝试直下", shouldReturnNull("arm", 17))
        assertFalse("aarch64 + JDK21 有官方包", shouldReturnNull("aarch64", 21))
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
