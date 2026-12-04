package com.kaze.newage.core.env

import android.os.Build
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 后台保活清单：`BackgroundKeepAlive`。
 *
 * ## 为什么需要这个模块
 * 服务端启动流程里最容易被系统打断的是**部署阶段**：解压 rootfs（几百 MB）、
 * `apt-get install` 装 JDK、Forge 安装器联网拉依赖 —— 动辄十几分钟。
 * 国产 ROM 的后台管控会在息屏几分钟后把进程**冻结**，表现是：
 *
 * - 进度条停在某个百分比不动
 * - 进程没死、通知还在
 * - **logcat 里什么都没有**（冻结不是崩溃，不会留下异常）
 *
 * 用户很难自查，只会觉得"应用卡死了"。
 *
 * ## 为什么只弹 AOSP 的电池优化白名单不够
 * `isIgnoringBatteryOptimizations` 只覆盖 AOSP 的 Doze。vivo 的「后台高耗电」、
 * OPPO 的「智能省电」、小米的「省电策略」是在它**之上**的另一套管控，
 * 必须用户到厂商设置里手动放行 —— 每家路径都不一样，且**没有 API 能查状态**。
 *
 * 这也是本模块最关键的取舍：能自动判断的只有电池优化和通知权限，
 * 厂商项只能给跳转入口 + 手动路径 + 让用户自己确认。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackgroundKeepAliveTest {

    private var origManufacturer: String? = null

    @After
    fun restore() {
        // Build.MANUFACTURER 是静态字段，测试里改过就要还原，
        // 否则会影响同一个 JVM 里后续的测试
        if (origManufacturer != null) {
            val f = Build::class.java.getDeclaredField("MANUFACTURER")
            f.isAccessible = true
            f.set(null, origManufacturer)
        }
    }

    private fun setManufacturer(name: String) {
        val f = Build::class.java.getDeclaredField("MANUFACTURER")
        f.isAccessible = true
        if (origManufacturer == null) origManufacturer = f.get(null) as? String
        f.set(null, name)
    }

    // ══════════ 厂商识别 ══════════

    @Test
    fun `识别 vivo 与 iQOO`() {
        setManufacturer("vivo")
        assertEquals(BackgroundKeepAlive.Vendor.VIVO, BackgroundKeepAlive.vendor())
        setManufacturer("iQOO")
        assertEquals(BackgroundKeepAlive.Vendor.VIVO, BackgroundKeepAlive.vendor())
    }

    @Test
    fun `识别 OPPO 系（含一加 realme）`() {
        setManufacturer("OPPO")
        assertEquals(BackgroundKeepAlive.Vendor.OPPO, BackgroundKeepAlive.vendor())
        setManufacturer("OnePlus")
        assertEquals(BackgroundKeepAlive.Vendor.OPPO, BackgroundKeepAlive.vendor())
        setManufacturer("realme")
        assertEquals(BackgroundKeepAlive.Vendor.OPPO, BackgroundKeepAlive.vendor())
    }

    @Test
    fun `识别小米系`() {
        setManufacturer("Xiaomi")
        assertEquals(BackgroundKeepAlive.Vendor.XIAOMI, BackgroundKeepAlive.vendor())
        setManufacturer("Redmi")
        assertEquals(BackgroundKeepAlive.Vendor.XIAOMI, BackgroundKeepAlive.vendor())
        setManufacturer("POCO")
        assertEquals(BackgroundKeepAlive.Vendor.XIAOMI, BackgroundKeepAlive.vendor())
    }

    @Test
    fun `识别华为荣耀与三星`() {
        setManufacturer("HUAWEI")
        assertEquals(BackgroundKeepAlive.Vendor.HUAWEI, BackgroundKeepAlive.vendor())
        setManufacturer("HONOR")
        assertEquals(BackgroundKeepAlive.Vendor.HUAWEI, BackgroundKeepAlive.vendor())
        setManufacturer("samsung")
        assertEquals(BackgroundKeepAlive.Vendor.SAMSUNG, BackgroundKeepAlive.vendor())
    }

    @Test
    fun `未知厂商归到 OTHER`() {
        setManufacturer("Google")
        assertEquals(BackgroundKeepAlive.Vendor.OTHER, BackgroundKeepAlive.vendor())
    }

    @Test
    fun `大小写不影响判断`() {
        setManufacturer("VIVO")
        assertEquals(BackgroundKeepAlive.Vendor.VIVO, BackgroundKeepAlive.vendor())
        setManufacturer("XiAoMi")
        assertEquals(BackgroundKeepAlive.Vendor.XIAOMI, BackgroundKeepAlive.vendor())
    }

    // ══════════ 跳转 Intent ══════════

    @Test
    fun `每家都有自启动跳转入口`() {
        listOf(
            BackgroundKeepAlive.Vendor.VIVO,
            BackgroundKeepAlive.Vendor.OPPO,
            BackgroundKeepAlive.Vendor.XIAOMI,
            BackgroundKeepAlive.Vendor.HUAWEI,
            BackgroundKeepAlive.Vendor.SAMSUNG,
        ).forEach { v ->
            val i = BackgroundKeepAlive.autostartIntent(v)
            assertNotNull("$v 应有跳转入口", i)
            assertNotNull("$v 的 Intent 必须带 component", i!!.component)
            assertTrue(
                "$v 的 Intent 需要 FLAG_ACTIVITY_NEW_TASK（从非 Activity 上下文启动）",
                i.flags and android.content.Intent.FLAG_ACTIVITY_NEW_TASK != 0,
            )
        }
    }

    @Test
    fun `OTHER 没有跳转入口，只能显示手动路径`() {
        assertNull(BackgroundKeepAlive.autostartIntent(BackgroundKeepAlive.Vendor.OTHER))
    }

    @Test
    fun `每家的手动路径都不为空`() {
        // 跳转失败时用户只能照着路径自己找，所以文案不能是空的
        listOf(
            BackgroundKeepAlive.Vendor.VIVO,
            BackgroundKeepAlive.Vendor.OPPO,
            BackgroundKeepAlive.Vendor.XIAOMI,
            BackgroundKeepAlive.Vendor.HUAWEI,
            BackgroundKeepAlive.Vendor.SAMSUNG,
        ).forEach { v ->
            assertTrue("$v 缺少手动路径", v.manualPath.isNotBlank())
        }
    }

    // ══════════ 清单构成 ══════════

    @Test
    fun `清单里一定有电池优化项，且可自动判断`() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val checks = BackgroundKeepAlive.checks(ctx)
        val b = checks.firstOrNull { it.id == "battery_optimization" }
        assertNotNull("必须有电池优化项", b)
        assertTrue("必须项", b!!.required)
        assertNotNull("这项可以自动判断", b.satisfied)
        assertTrue("可跳转", b.canJump)
    }

    @Test
    fun `清单里一定有通知权限项`() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val checks = BackgroundKeepAlive.checks(ctx)
        assertNotNull(
            "通知被隐藏时前台服务会被降级 —— 必须有这一项",
            checks.firstOrNull { it.id == "notification" },
        )
    }

    @Test
    fun `国产 ROM 上额外出现自启动与任务锁定`() {
        setManufacturer("vivo")
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val checks = BackgroundKeepAlive.checks(ctx)
        assertNotNull("vivo 必须有自启动项", checks.firstOrNull { it.id == "autostart" })
        assertNotNull("vivo 应有最近任务锁定提示", checks.firstOrNull { it.id == "recent_lock" })
        // 任务锁定是建议项，不该算进"必须完成"
        assertFalse(checks.first { it.id == "recent_lock" }.required)
    }

    @Test
    fun `原生 Android 不出现厂商项`() {
        setManufacturer("Google")
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val checks = BackgroundKeepAlive.checks(ctx)
        assertNull("没有厂商项", checks.firstOrNull { it.id == "autostart" })
        assertNull(checks.firstOrNull { it.id == "recent_lock" })
    }

    // ══════════ pending / allRequiredSatisfied 语义 ══════════

    private fun chk(id: String, sat: Boolean?, required: Boolean = true) =
        BackgroundKeepAlive.Check(
            id = id, title = id, detail = "", satisfied = sat, canJump = false, required = required,
        )

    @Test
    fun `已满足的项不出现在待办里`() {
        val pending = BackgroundKeepAlive.pending(listOf(chk("a", true), chk("b", false)))
        assertEquals(listOf("b"), pending.map { it.id })
    }

    @Test
    fun `无法判断的项：用户没确认就算待办`() {
        val pending = BackgroundKeepAlive.pending(listOf(chk("vendor", null)))
        assertEquals(1, pending.size)
    }

    @Test
    fun `无法判断的项：用户确认过就不再提示`() {
        // 反复提示一个用户明明已经开过的开关，会让人干脆忽略整个提示
        val pending = BackgroundKeepAlive.pending(
            listOf(chk("vendor", null)),
            confirmed = setOf("vendor"),
        )
        assertTrue(pending.isEmpty())
    }

    @Test
    fun `allRequiredSatisfied 不看无法判断的项`() {
        // 厂商项 satisfied 恒为 null；如果把它算进去，用户永远看不到"已完成"，
        // 于是每次都弹提示
        val checks = listOf(chk("battery", true), chk("vendor", null))
        assertTrue(
            "厂商项无法判断，不该阻止'全部完成'的结论",
            BackgroundKeepAlive.allRequiredSatisfied(checks),
        )
    }

    @Test
    fun `有必须项未满足时不算全部完成`() {
        assertFalse(
            BackgroundKeepAlive.allRequiredSatisfied(listOf(chk("battery", false))),
        )
    }

    @Test
    fun `建议项不影响全部完成`() {
        val checks = listOf(chk("battery", true), chk("lock", false, required = false))
        assertTrue(BackgroundKeepAlive.allRequiredSatisfied(checks))
    }


    // ── confirmed 语义（v0.11.7）──

    @Test
    fun `未满足但用户已确认的项不再打扰`() {
        val pending = BackgroundKeepAlive.pending(
            listOf(chk("battery", false)),
            confirmed = setOf("battery"),
        )
        assertTrue("确认过就不该再弹", pending.isEmpty())
    }

    @Test
    fun `未满足且未确认的项仍然要提示`() {
        val pending = BackgroundKeepAlive.pending(listOf(chk("battery", false)))
        assertEquals(1, pending.size)
    }

    @Test
    fun `已满足的项即使没确认也不提示`() {
        val pending = BackgroundKeepAlive.pending(listOf(chk("battery", true)))
        assertTrue(pending.isEmpty())
    }

    @Test
    fun `allRequiredSatisfied 不受 confirmed 影响`() {
        val checks = listOf(chk("battery", false))
        assertFalse(
            "没满足就是没满足，不能因为用户点了「我知道了」就变成满足",
            BackgroundKeepAlive.allRequiredSatisfied(checks),
        )
    }

    @Test
    fun `空清单视为全部完成`() {
        assertTrue(BackgroundKeepAlive.allRequiredSatisfied(emptyList()))
    }
}
