package com.kaze.newage.core.env

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * 后台保活：把「系统会把应用冻结」这件事变成用户能处理的清单。
 *
 * ## 为什么需要单独的模块
 * 服务端跑起来后要做的事很长：部署 rootfs（几百 MB 解压）、`apt-get install` 装 JDK、
 * Forge 安装器联网拉依赖、世界生成。这些动辄**十几分钟**，而国产 ROM 的后台管控
 * 默认会在息屏几分钟后把进程**冻结**（vivo 的「后台高耗电」、OPPO 的「智能省电」、
 * 小米的「省电策略」）。
 *
 * 被冻结的表现特别难自查：进程没死、通知还在，但协程不再推进 ——
 * 用户看到的是「部署卡在 47% 不动了」，而 logcat 里什么都没有。
 *
 * ## 为什么 AOSP 的电池优化白名单不够
 * `isIgnoringBatteryOptimizations` 只覆盖 AOSP 层（Doze）。国产 ROM 在它**之上**
 * 还有一套厂商自己的管控，需要用户到厂商设置里手动加白，而且**每家路径都不同**。
 * 光弹一个 `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 就以为做完了，
 * 是这类应用最常见的错误 —— vivo 上那个开关点了也照样冻结。
 *
 * ## 设计
 * [checks] 返回一份**可勾选的清单**，每项带厂商直达入口（能跳就跳，跳不了给路径）。
 * 全部是纯函数 + Intent 构造，不读写文件，便于单测（见 `BackgroundKeepAliveTest`）。
 */
object BackgroundKeepAlive {

    /** 一项保活要求 */
    data class Check(
        /** 稳定标识（UI 记住"用户已确认过"用，不要本地化） */
        val id: String,
        /** 一句话标题 */
        val title: String,
        /** 为什么需要它 */
        val detail: String,
        /** 是否已满足；null = 无法自动判断，只能让用户自己确认 */
        val satisfied: Boolean?,
        /** 能否直接跳到设置页（false 时只能显示 [manualPath]） */
        val canJump: Boolean,
        /** 手动路径（厂商设置里怎么找） */
        val manualPath: String = "",
        /** 是否为**必须**项（false = 建议项） */
        val required: Boolean = true,
    )

    /**
     * 生成当前设备的保活清单。
     *
     * @param context 用于查询系统状态（电池白名单、通知权限）
     */
    fun checks(context: Context): List<Check> {
        val out = mutableListOf<Check>()
        val pkg = context.packageName
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager

        // ① AOSP 电池优化白名单 —— 唯一能自动判断的一项
        val ignoring = runCatching {
            pm?.isIgnoringBatteryOptimizations(pkg) ?: false
        }.getOrDefault(false)
        out += Check(
            id = "battery_optimization",
            title = "关闭系统的电池优化",
            detail = "否则息屏后系统会限制后台网络与 CPU，部署会卡住不动",
            satisfied = ignoring,
            canJump = true,
        )

        // ② 通知权限 —— 前台服务的通知不可见时，保活等级会被系统降级
        val notif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        } else true
        out += Check(
            id = "notification",
            title = "允许显示通知",
            detail = "服务端的「运行中」通知被隐藏时，系统会把它当成普通后台应用更容易冻结",
            satisfied = notif,
            canJump = true,
        )

        // ③ 厂商自启动 —— 国产 ROM 独有，无法自动判断
        val vendor = vendor()
        if (vendor != Vendor.OTHER) {
            out += Check(
                id = "autostart",
                title = "允许自启动 / 后台运行",
                detail = "这是 ${vendor.label} 自己的管控，和上面的电池优化是两个开关，两个都要放开",
                satisfied = null,          // 没有可靠的 API 能查
                canJump = autostartIntent(vendor) != null,
                manualPath = vendor.manualPath,
            )
        }

        // ④ 最近任务里锁定 —— 国产 ROM 的清后台会连进程一起杀
        if (vendor != Vendor.OTHER) {
            out += Check(
                id = "recent_lock",
                title = "在最近任务里锁定本应用",
                detail = "打开多任务界面，长按或下拉本应用的卡片选择「锁定」，避免一键清理时被带走",
                satisfied = null,
                canJump = false,
                manualPath = "多任务界面 → 长按本应用卡片 → 锁定",
                required = false,
            )
        }

        return out
    }

    /** 厂商分类：决定跳哪个设置页、给什么手动路径 */
    enum class Vendor(val label: String, val manualPath: String) {
        VIVO("vivo / iQOO", "设置 → 电池 → 后台高耗电 → 允许；设置 → 应用管理 → 权限 → 自启动"),
        OPPO("OPPO / 一加 / realme", "设置 → 电池 → 应用耗电管理 → 允许后台运行；设置 → 应用 → 自启动管理"),
        XIAOMI("小米 / 红米", "设置 → 应用设置 → 应用管理 → 本应用 → 省电策略 → 无限制；自启动 → 允许"),
        HUAWEI("华为 / 荣耀", "设置 → 电池 → 启动管理 → 手动管理（三项全开）"),
        SAMSUNG("三星", "设置 → 电池 → 后台使用限制 → 从「休眠应用」里移除"),
        OTHER("其它", ""),
    }

    /**
     * 判断厂商。
     *
     * 用 `Build.MANUFACTURER` 而不是 `Build.BRAND`：一加的 MANUFACTURER 是 OnePlus
     * 但 BRAND 可能是 OnePlus，realme 的 BRAND 会被 OPPO 覆盖 —— MANUFACTURER 更稳。
     */
    fun vendor(): Vendor {
        val m = (Build.MANUFACTURER ?: "").lowercase()
        return when {
            m.contains("vivo") || m.contains("iqoo") -> Vendor.VIVO
            m.contains("oppo") || m.contains("oneplus") || m.contains("realme") -> Vendor.OPPO
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") -> Vendor.XIAOMI
            m.contains("huawei") || m.contains("honor") -> Vendor.HUAWEI
            m.contains("samsung") -> Vendor.SAMSUNG
            else -> Vendor.OTHER
        }
    }

    /**
     * 厂商自启动设置页的 Intent；没有可靠入口时返回 null。
     *
     * 这些 Activity 都是**厂商私有**的，不同 ROM 版本名还可能变，所以：
     *  - 每次只试一个候选，失败就返回 null（由调用方退回显示手动路径）；
     *  - 不抛异常（`startActivity` 失败会 ActivityNotFoundException）。
     */
    fun autostartIntent(vendor: Vendor = vendor()): Intent? {
        val (pkg, cls) = when (vendor) {
            Vendor.VIVO -> "com.vivo.permissionmanager" to
                "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
            Vendor.OPPO -> "com.coloros.safecenter" to
                "com.coloros.safecenter.permission.startup.StartupAppListActivity"
            Vendor.XIAOMI -> "com.miui.securitycenter" to
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            Vendor.HUAWEI -> "com.huawei.systemmanager" to
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
            Vendor.SAMSUNG -> "com.samsung.android.lool" to
                "com.samsung.android.sm.ui.battery.BatteryActivity"
            Vendor.OTHER -> return null
        }
        val intent = Intent().apply {
            component = ComponentName(pkg, cls)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return intent
    }

    /** AOSP 电池优化请求 Intent（`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`） */
    fun batteryOptimizationIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /** 应用通知设置页（用户关掉通知后的补救入口） */
    fun notificationSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /**
     * 是否全部**必须**项都已满足。
     *
     * 注意：厂商项（自启动 / 最近任务锁定）的 `satisfied` 恒为 null ——
     * 系统没有 API 可查，所以它们**不参与**这个判断。理由是宁可少提示，
     * 也不要在用户已经加白之后还一直说"未完成"（那会让人干脆忽略整个提示）。
     */
    fun allRequiredSatisfied(checks: List<Check>): Boolean =
        checks.filter { it.required && it.satisfied != null }.all { it.satisfied == true }

    /**
     * 还没搞定的项。
     *
     * @param confirmed 用户手动确认过的 id 集合
     *
     * ## 为什么 `satisfied == false` 也要看 [confirmed]
     * 旧实现只对 `null` 项看确认记录，`false` 项**永远算待办**。于是：
     *
     * - 用户看到提示，点「我已知晓，继续部署」；
     * - 下次再新建实例，**同一个提示又弹出来**（因为电池优化还是没开）；
     * - 点了几次之后，用户会直接忽略整个提示 —— 包括真正该看的新项。
     *
     * 电池优化这类项确实"没满足"，但用户可能是故意不处理（比如担心耗电）。
     * 提示的职责是**告知一次**，不是强迫用户改设置。所以确认过就不再打扰。
     *
     * 注意：`allRequiredSatisfied` **不**受 confirmed 影响 —— 那个函数回答的是
     * "客观上是否已满足"，与"用户是否已知晓"是两件事。
     */
    fun pending(checks: List<Check>, confirmed: Set<String> = emptySet()): List<Check> =
        checks.filter { c ->
            when (c.satisfied) {
                true -> false                    // 已满足，不用提
                false -> c.id !in confirmed      // 未满足但用户已确认 → 不再打扰
                null -> c.id !in confirmed       // 无法判断，只能靠确认
            }
        }
}
