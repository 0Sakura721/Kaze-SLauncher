package com.kaze.newage.shell

import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModelProvider
import com.kaze.newage.data.model.ServerInstance
import com.kaze.newage.ui.AppViewModel
import com.kaze.newage.core.i18n.t

/**
 * 壳的根 Activity。
 *
 * 一个 Activity + 三个页签的自绘界面，不用 Fragment、不用 Navigation：
 *  - 页签切换只是把三个 View 的 visibility 换一下，没有事务、没有返回栈歧义；
 *  - Android 的返回键在这里有确定的语义：弹层 → 关弹层；二级页 → 回首页；
 *    首页 → 交给系统（退出）。
 *
 * 主题切换走"整体重建"而不是热更新：自绘 View 持有色值副本，热更新就得给
 * 每个 View 写一遍 refresh()，漏一个就会出现"半深半浅"的界面。重建一次
 * 只要几十毫秒，代价远小于维护成本。
 */
class ShellActivity : ComponentActivity() {

    private val vm: AppViewModel by lazy {
        ViewModelProvider(this)[AppViewModel::class.java]
    }

    private lateinit var prefs: ShellPrefs
    private lateinit var host: ShellHost

    private lateinit var root: FrameLayout
    private lateinit var contentHost: FrameLayout
    private lateinit var navBar: ShellNavBar
    private lateinit var toastLayer: FrameLayout

    private var home: HomeScreen? = null
    private var serverList: ServerListScreen? = null
    private var console: ConsoleScreen? = null
    private var settings: SettingsScreen? = null

    private var tab = 0
    private var toastView: TextView? = null

    /**
     * 导入 jar 的文件选择器。
     *
     * 必须注册在 Activity 上（registerForActivityResult 要求生命周期所有者），
     * 而"导入"按钮在 ServerListScreen 里 —— 所以走 ShellHost 的回调注入，
     * 屏不直接持有 Activity。
     */
    private val pickJarLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        // 读权限只在本次会话内有效：实例 jar 是复制进来的（importJar 会拷贝到
        // 实例目录），所以不需要 takePersistableUriPermission。但复制是在
        // ViewModel 的协程里做的，那时本 Activity 可能已销毁 —— 这也正是
        // importJar 自己负责拷贝、而不是让实例直接引用 uri 的原因。
        vm.importJar(
            uri = uri,
            name = t("导入-") + java.text.SimpleDateFormat("MMdd-HHmmss", java.util.Locale.US)
                .format(java.util.Date()),
            memoryMb = 1024,
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 入口一致性的另一半（见 MainActivity.onCreate）：主题样式在 Compose 侧
        // （M3）时，桌面图标 / 通知仍可能直接拉起本 Activity，那时应当把界面
        // 交给 Compose 版本，而不是"点 A 看到 B"。判断依据与设置页同一个：
        // uiPrefs.themeMode（AppThemeMode），不是另设的开关。
        val mode = com.kaze.newage.ui.theme.AppThemeMode.fromId(
            (applicationContext as com.kaze.newage.NewAgeApp).container.uiPrefs.themeMode.value,
        )
        if (!mode.isViewShell) {
            ShellSwitch.restart(this, ShellSwitch.M3)
            return
        }

        prefs = ShellPrefs(this)
        ShellTheme.current = ShellTheme.resolve(prefs.mode, isSystemDark())
        host = ShellHost(this, vm, prefs)

        // 先铺界面再改系统栏：`window.insetsController` 内部直接读 mDecor，
        // 在 setContentView 之前调用会拿到 null 并抛 NPE（真机同样会崩，
        // 不是测试环境的问题 —— 本仓的冒烟测试正是这么抓到的）。
        buildLayout()
        applyEdgeToEdge()
        host.onInstances = { list ->
            home?.renderInstances(list)
            serverList?.renderInstances(list)
            // 设置页的「当前实例」卡片也要跟着刷新：它显示内存/Java/状态，
            // 用户在设置页里改内存、或在别处改名，回来时必须看到新值。
            // 漏了这一句的表现是"停在设置页时改完没反应"，只有切页才更新。
            settings?.renderInstances(list)
        }
        host.onStates = { map ->
            home?.renderStates(map)
            serverList?.renderStates(map)
            console?.renderStates(map)
            settings?.renderStates(map)
        }
        host.onToast = { msg, error -> showToast(msg, error) }
        // **体检拦下启动时必须在 shell 上说清楚**。
        // 之前没有任何回调：AppViewModel 发现 BLOCKER 就挂起，而 shell 不渲染
        // Compose 那个 PreflightDialog —— 用户点启动，界面完全没反应。
        host.onPreflightBlocked = { blocked -> showPreflightSheet(blocked) }
        host.onThemeChanged = { recreate() }
        host.openConsoleHook = { instance -> openConsole(instance) }
        host.onPickJar = { pickJarLauncher.launch(arrayOf("application/java-archive", "application/zip", "*/*")) }
        host.onCreateRequested = { showCreateSheet() }
        host.start()

        selectTab(if (savedInstanceState != null) savedInstanceState.getInt(KEY_TAB, 0) else 0)
    }

    /**
     * 体检拦下启动时的弹层：把阻塞项和**一键修复**摆出来。
     *
     * shell 体系没有 Compose 的 `PreflightDialog`，所以这里有独立实现。
     * 之前完全没有这个入口 —— AppViewModel 挂起启动后界面一片空白，
     * 用户看到的就是「点启动没任何作用」。
     */
    private fun showPreflightSheet(blocked: com.kaze.newage.ui.PreflightState.Blocked) {
        val blockers = blocked.issues.filter {
            it.severity == com.kaze.newage.core.server.ServerPreflightCheck.Severity.BLOCKER
        }
        if (blockers.isEmpty()) return

        val sheet = Sheet(
            this,
            t("启动前发现 %s 个问题", blockers.size),
            t("实例「%s」现在启动一定会失败", blocked.instanceName),
        )
        blockers.forEach { issue ->
            sheet.add(
                txt(issue.title, Type.body, ShellTheme.current.ink).apply {
                    setLineSpacing(dp(2f).toFloat(), 1f)
                },
            )
            if (issue.detail.isNotBlank()) {
                sheet.add(
                    txt(issue.detail, Type.micro, ShellTheme.current.ink3).apply {
                        setLineSpacing(dp(2f).toFloat(), 1f)
                    },
                )
            }
        }
        sheet.add(txt(t("修好后再启动，比等它自己退出来快得多。"), Type.micro, ShellTheme.current.ink3))

        // 「不再提示」：关掉启动前体检并直接启动（issue #17 用户要求）。
        // 放在底部按钮行之外的一行文字按钮 —— Sheet 的主/次按钮位已经被
        // 「修复 / 仍然启动」占满（没有修复项时是「仍然启动 / 取消」）。
        sheet.footerText(t("不再提示")) {
            val target = host.vm.instances.value.firstOrNull { it.id == blocked.instanceId }
            sheet.dismiss()
            if (target != null) host.vm.startInstanceAndDisablePreflight(target) else host.vm.disablePreflight()
        }

        // Sheet 只提供一对底部按钮：把**排序后第一条**可修复项接到主按钮，
        // 其余条目以文字列出。修好一条会自动重跑体检，下一条成为新的第一条。
        val firstFix = blockers.firstOrNull { it.fix != null }?.fix
        if (firstFix != null) {
            sheet.buttons(
                preflightFixLabel(firstFix),
                {
                    val target = host.vm.instances.value.firstOrNull { it.id == blocked.instanceId }
                    sheet.dismiss()
                    host.vm.dismissPreflight()
                    if (target != null) host.vm.applyPreflightFix(target, firstFix)
                },
                secondaryLabel = t("仍然启动"),
                onSecondary = {
                    val target = host.vm.instances.value.firstOrNull { it.id == blocked.instanceId }
                    sheet.dismiss()
                    if (target != null) host.vm.startInstanceAnyway(target) else host.vm.dismissPreflight()
                },
            )
        } else {
            // 没有可自动修复的项：只能自己处理，或强行启动
            sheet.buttons(
                t("仍然启动"),
                {
                    val target = host.vm.instances.value.firstOrNull { it.id == blocked.instanceId }
                    sheet.dismiss()
                    if (target != null) host.vm.startInstanceAnyway(target) else host.vm.dismissPreflight()
                },
                secondaryLabel = t("取消"),
                onSecondary = {
                    sheet.dismiss()
                    host.vm.dismissPreflight()
                },
            )
        }
        sheet.show()
    }

    /** 修复按钮文案：带具体目标值，用户点之前就知道会改成什么 */
    private fun preflightFixLabel(fix: com.kaze.newage.core.server.ServerPreflightCheck.Fix): String =
        when (fix) {
            is com.kaze.newage.core.server.ServerPreflightCheck.Fix.SetJava -> t("改成 Java %s", fix.major)
            is com.kaze.newage.core.server.ServerPreflightCheck.Fix.SetMemory -> t("改成 %s MB", fix.mb)
            is com.kaze.newage.core.server.ServerPreflightCheck.Fix.SetPort -> t("改用端口 %s", fix.port)
            com.kaze.newage.core.server.ServerPreflightCheck.Fix.WriteEula -> t("同意 EULA")
            com.kaze.newage.core.server.ServerPreflightCheck.Fix.RedownloadCore -> t("清理损坏的核心")
        }

    /**
     * 新建实例向导。
     *
     * 首页与服务端页都要能打开它，但向导是 private 的弹层实现 —— 所以由
     * Activity 提供一个统一入口，两边都走这里，避免两处各建一份导致行为分叉。
     */
    private fun showCreateSheet() {
        if (!vm.env.isReady) {
            // 部署前先处理后台限制：解压 rootfs + apt 装 JDK 动辄十几分钟，
            // 息屏后被厂商 ROM 冻结的表现是「卡在 47% 不动」，而 logcat 里什么都没有。
            // 这一步放在"开始部署"之前，用户才有机会先放开限制。
            showKeepAliveThenDeploy()
            return
        }
        CreateWizard(this, host).show()
    }

    /**
     * 部署前的保活检查。
     *
     * 只列**没满足**的项；全部满足时直接进部署，不打扰用户。
     * AOSP 的电池优化可以自动判断，厂商的自启动/后台运行没有 API 可查 ——
     * 那些项只能给出跳转入口和手动路径，让用户自己去开。
     */
    private fun showKeepAliveThenDeploy() {
        val checks = com.kaze.newage.core.env.BackgroundKeepAlive.checks(this)
        val pending = com.kaze.newage.core.env.BackgroundKeepAlive.pending(
            checks,
            confirmed = vm.uiPrefs.keepAliveConfirmed.value,
        )

        // 都处理过了：直接部署
        if (pending.isEmpty()) {
            showDeployConfirm()
            return
        }

        val sheet = Sheet(
            this,
            t("先放开后台限制"),
            t("否则部署会卡在半路不动"),
            scrollable = true,
        )
        sheet.add(
            txt(
                t("部署 Linux 环境要解压几百 MB、再联网装 JDK，通常十几分钟。") +
                    t("这段时间如果息屏，系统可能把应用冻结 —— 表现是进度条停住不动，日志里也没有报错。"),
                Type.body, ShellTheme.current.ink2,
            ).apply { setLineSpacing(dp(3f).toFloat(), 1f) },
        )

        pending.forEach { c ->
            sheet.add(
                txt("· ${c.title}", Type.body, ShellTheme.current.ink).apply {
                    setLineSpacing(dp(2f).toFloat(), 1f)
                },
            )
            sheet.add(
                txt("  ${c.detail}", Type.micro, ShellTheme.current.ink3).apply {
                    setLineSpacing(dp(2f).toFloat(), 1f)
                },
            )
            if (!c.canJump && c.manualPath.isNotBlank()) {
                sheet.add(txt("  路径：${c.manualPath}", Type.micro, ShellTheme.current.ink3))
            }
        }

        sheet.buttons(
            t("去设置"),
            {
                // 优先跳厂商自启动页（那是国产 ROM 的关键开关），
                // 跳不过去就退回 AOSP 电池优化页
                val jumped = runCatching {
                    val i = com.kaze.newage.core.env.BackgroundKeepAlive.autostartIntent()
                    if (i != null) {
                        startActivity(i)
                        true
                    } else false
                }.getOrDefault(false)
                if (!jumped) {
                    runCatching {
                        startActivity(
                            com.kaze.newage.core.env.BackgroundKeepAlive
                                .batteryOptimizationIntent(this),
                        )
                    }
                }
                sheet.dismiss()
                host.toast(t("设置回来后可以再点一次「新建服务端」"))
            },
            secondaryLabel = t("我已知晓，继续部署"),
            onSecondary = {
                // 记下"用户已确认"：厂商项无法自动判断，不记就会每次都弹
                vm.uiPrefs.markKeepAliveConfirmed(checks.map { it.id }.toSet())
                sheet.dismiss()
                showDeployConfirm()
            },
        )
        sheet.show()
    }

    /** 部署确认 + 开始 */
    private fun showDeployConfirm() {
        val sheet = Sheet(
            this,
            t("先部署环境"),
            t("服务端跑在 proot 提供的 Linux 里"),
            scrollable = false,
        )
        sheet.add(
            txt(
                t("第一次使用需要下载 Linux 运行时（约 60–200 MB，视架构与网络）。") +
                    t("中途退出会保留断点，下次接着下。"),
                Type.body, ShellTheme.current.ink2,
            ).apply { setLineSpacing(dp(3f).toFloat(), 1f) },
        )
        sheet.buttons(t("开始部署"), {
            sheet.dismiss()
            host.toast(t("开始部署环境…"))
            host.setupEnvironment { host.toast(t("环境就绪，可以新建实例了")) }
        }, secondaryLabel = t("稍后"), onSecondary = { sheet.dismiss() })
        sheet.show()
    }

    private fun isSystemDark(): Boolean =
        (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

    /**
     * 边到边 + 系统栏图标明暗跟随**应用内**主题。
     *
     * 系统栏图标的默认行为是跟随 `isSystemInDarkTheme`：应用内手动切浅色而系统是深色时，
     * 状态栏图标会画成白色、压在浅色背景上，整条状态栏看起来"消失"了。
     */
    private fun applyEdgeToEdge() {
        // WindowCompat 会把 API 30+ 映射到 setDecorFitsSystemWindows，29 及以下
        // 改写成 SYSTEM_UI_FLAG_LAYOUT_* —— 直接调 window.setDecorFitsSystemWindows
        // 会在 Android 10 及更早的机器上抛 NoSuchMethodError。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // 系统栏透明 + 取消强制对比度。API 35 起这些 setter 被标记 deprecated
        //（改由 enableEdgeToEdge 统一处理），但本壳的 minSdk 27 还得靠它们，
        // 因此显式压制警告而不是删掉。
        @Suppress("DEPRECATION")
        run {
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                window.isStatusBarContrastEnforced = false
                window.isNavigationBarContrastEnforced = false
            }
        }
        val light = !ShellTheme.current.dark
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.apply {
                setSystemBarsAppearance(
                    if (light) WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS else 0,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                )
                setSystemBarsAppearance(
                    if (light) WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS else 0,
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                )
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                (if (light) View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR else 0) or
                (if (light) View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0) or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun buildLayout() {
        val t = ShellTheme.current
        root = FrameLayout(this)
        root.setBackgroundColor(t.bg)

        // 背板：铺满整屏（含状态栏后面），保证系统栏透明时露出的也是纸面
        root.addView(PaperBackdrop(this), FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        ))

        contentHost = FrameLayout(this)
        root.addView(contentHost, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        ))

        navBar = ShellNavBar(this).apply {
            tabs = listOf(
                ShellNavBar.Tab("home", t("实例")),
                ShellNavBar.Tab("server", t("服务端")),
                ShellNavBar.Tab("console", t("控制台")),
                ShellNavBar.Tab("settings", t("设置")),
            )
            onSelect = { index -> selectTab(index) }
            background = rounded(t.surface, 0f, t.stroke, Dim.line)
        }
        root.addView(navBar, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            dp(58f),
            Gravity.BOTTOM,
        ))

        toastLayer = FrameLayout(this).apply { isClickable = false }
        root.addView(toastLayer, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        ))

        setContentView(root)
        applyInsets()
    }

    /** 状态栏 / 导航栏 / 键盘三段避让：内容区让状态栏，底部条让导航栏，键盘让正文 */
    private fun applyInsets() {
        root.setOnApplyWindowInsetsListener { _, insets ->
            val (top, navBottom, ime) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                Triple(bars.top, bars.bottom, insets.getInsets(WindowInsets.Type.ime()).bottom)
            } else {
                @Suppress("DEPRECATION")
                Triple(insets.systemWindowInsetTop, insets.systemWindowInsetBottom, 0)
            }

            // 底部条自己让开导航栏
            val navBarHeight = dp(58f) + navBottom
            navBar.setPadding(dp(8f), dp(5f), dp(8f), dp(5f) + navBottom)
            navBar.layoutParams = (navBar.layoutParams as FrameLayout.LayoutParams).apply {
                height = navBarHeight
            }

            // 内容区的**整个矩形**都要停在底部条之上，而不是只让内容底部留白：
            // 留白只能救可滚内容，救不了贴着屏底的固定控件（例如控制台的命令输入行），
            // 那类控件会被底部条直接盖住。
            contentHost.layoutParams = (contentHost.layoutParams as FrameLayout.LayoutParams).apply {
                bottomMargin = navBarHeight
            }

            // 屏内只需让状态栏；键盘弹出时再让出键盘高度，让输入行浮在键盘上方
            (contentHost.getChildAt(0) as? ScreenRoot)?.setSystemInsets(top, ime, navBarHeight)
            insets
        }
        root.requestApplyInsets()
    }

    private fun selectTab(index: Int) {
        tab = index
        navBar.selected = index

        // 切页前先让**当前**那屏停掉订阅。
        // 原来只有 openConsole() 里手动 detach 控制台，从设置/服务端页切走时
        // 旧屏的 collect 全都还活着：它的回调继续往已经不在窗口里的视图写，
        // 而且每切一次就多留一组 job（屏是缓存的、不重建，所以永不释放）。
        (contentHost.getChildAt(0) as? ScreenRoot)?.detach()
        contentHost.removeAllViews()

        val screen: ScreenRoot = when (index) {
            TAB_SERVER -> (serverList ?: ServerListScreen(host).also { serverList = it }).also { it.attach() }
            TAB_CONSOLE -> (console ?: ConsoleScreen(host).also { console = it }).also { it.attach() }
            TAB_SETTINGS -> (settings ?: SettingsScreen(host).also { settings = it }).also { it.attach() }
            else -> (home ?: HomeScreen(host).also { home = it }).also { it.attach() }
        }
        contentHost.addView(screen, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        ))
        // 切页时把已缓存的状态立即回填：新构造的屏没有历史回调可等
        home?.renderInstances(vm.instances.value)
        home?.renderStates(vm.serverStates.value)
        serverList?.renderInstances(vm.instances.value)
        serverList?.renderStates(vm.serverStates.value)
        console?.renderStates(vm.serverStates.value)
        settings?.renderInstances(vm.instances.value)
        settings?.renderStates(vm.serverStates.value)
        root.requestApplyInsets()
    }

    fun openConsole(instance: ServerInstance) {
        host.select(instance)
        // 丢弃缓存的控制台实例，让它以新实例重建（并重新 attach 到当前实例）。
        // 不用手动 detach：selectTab 会在移除旧视图前统一 detach 当前那屏，
        // 这里只要把引用置空、迫使下次重建即可。
        console = null
        // 控制台现在是第 3 个页签（实例 / 服务端 / 控制台 / 设置）。
        // 用常量而不是字面量：加页签时这类下标最容易漏改，漏了的表现是
        // "点开控制台却跳到服务端页"，而且不会报错。
        selectTab(TAB_CONSOLE)
    }

    /**
     * 切页的测试入口。
     *
     * 不把它做成 public API 的"正式功能"，但也不藏起来：自绘界面没有 Compose
     * 的测试规则可用，能直接驱动 Activity 走一遍三屏装配，是最省事也最真实的冒烟。
     */
    fun openTabForTest(index: Int) = selectTab(index)

    @Deprecated("Override of a deprecated platform API; behaviour is intentional here")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        // 转交分支下界面树根本没建（见 onCreate），此时任何切页都会碰未初始化的
        // navBar/contentHost。直接交给系统，让这次返回正常结束 Activity。
        if (!::navBar.isInitialized) {
            @Suppress("DEPRECATION")
            super.onBackPressed()
            return
        }
        // 二级页（弹层由 Dialog 自己消费返回键）→ 回首页；已在首页 → 交给系统
        if (tab != 0) {
            selectTab(0)
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TAB, tab)
    }

    override fun onDestroy() {
        // onCreate 里"转交 Compose"的那条分支会提前 return，界面树与 host 都没建；
        // 系统仍会走 onDestroy。这里所有 lateinit 都必须先判初始化，否则崩溃
        //（真机实测两次：先是 host，补了 host 判断后又轮到 contentHost）。
        // 用 ::x.isInitialized 而不是另加布尔标志 —— 标志会和真实初始化状态脱节。
        //
        // 先让当前屏停订阅，再停 host。
        // selectTab 里的 detach 只在**切页**时执行；停在某一页直接退出（按返回、
        // 主题 recreate、系统回收）时它不会跑，于是那屏的 collect 全部存活 ——
        // 控制台有 6 个（日志/状态/时长/占用/玩家/实例），它们跑在屏自建的 scope 上，
        // 不受 host.stop 影响，会持续往已销毁的视图写 text，并把整棵视图树连同
        // Activity context 永久钉在内存里。
        if (::contentHost.isInitialized) {
            (contentHost.getChildAt(0) as? ScreenRoot)?.detach()
        }
        // 屏缓存的引用也一并断开，避免 Activity 回收后仍被 Screen 反向持有。
        home = null
        serverList = null
        console = null
        settings = null
        // 清掉所有待执行的延时 UI 动作（toast 淡出等），它们捕获了 toastLayer
        uiHandler.removeCallbacksAndMessages(null)

        if (::host.isInitialized) host.stop()
        super.onDestroy()
    }

    private fun showToast(message: String, error: Boolean) {
        // 转交分支下界面树没建（toastLayer 未初始化），而 host 的回调仍可能被
        // 触发（例如 scope 取消过程中的收尾回调）。这里直接吞掉 ——
        // 界面都要交出去了，弹一个提示既无处显示也没意义。
        if (!::toastLayer.isInitialized) return
        val c = this
        toastView?.let { toastLayer.removeView(it) }
        val tone = if (error) ShellTheme.current.danger else ShellTheme.current.ink
        val view = c.txt(message, Type.micro, tone, medium = true).apply {
            setLineSpacing(c.dp(2f).toFloat(), 1f)
            setPadding(c.dp(14f), c.dp(10f), c.dp(14f), c.dp(10f))
            background = c.rounded(
                ShellTheme.current.surface,
                10f,
                if (error) ShellTheme.current.danger.alpha(0.45f) else ShellTheme.current.strokeStrong,
                Dim.line,
            )
            maxLines = 3
        }
        toastLayer.addView(view, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply {
            bottomMargin = dp(78f)
            marginStart = dp(20f)
            marginEnd = dp(20f)
        })
        toastView = view
        view.alpha = 0f
        view.translationY = dp(10f).toFloat()
        view.animate().alpha(1f).translationY(0f).setDuration(150L).withEndAction {
            // 用本 Activity 的 handler 而不是 view.postDelayed：view 挂在 toastLayer 上，
            // 它的 post 会随视图树一起持有 Activity；Activity 在 2.2 秒内被销毁时，
            // 回调仍会触发并操作已销毁的视图。handler 在 onDestroy 里统一清空。
            uiHandler.postDelayed({
                if (isFinishing || isDestroyed) return@postDelayed
                view.animate().alpha(0f).setDuration(180L).withEndAction {
                    toastLayer.removeView(view)
                    if (toastView === view) toastView = null
                }.start()
            }, 2200L)
        }.start()
    }

    /** 主线程 handler：只用于可取消的延时 UI 动作（toast 淡出等） */
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun dp(v: Float): Int = (resources.displayMetrics.density * v + 0.5f).toInt()

    companion object {
        private const val KEY_TAB = "shell_tab"

        /** 页签下标。与 navBar.tabs 的顺序必须一致，改动时两处一起改。 */
        private const val TAB_HOME = 0
        private const val TAB_SERVER = 1
        private const val TAB_CONSOLE = 2
        private const val TAB_SETTINGS = 3
    }
}

/**
 * 屏的公共骨架。
 *
 * 每个屏都是「固定头 + 可滚正文」，因此把这段结构收进基类：
 *  - [header] 不吃滚动，滚动时标题一直在（长列表里最需要它）；
 *  - [body] 是 LinearLayout，屏自己往里塞内容；
 *  - 系统栏内边距由 Activity 统一下发，屏不关心自己是不是被键盘顶起来了。
 */
abstract class ScreenRoot(
    context: android.content.Context,
    /** 是否把内容放进滚动区。控制台必须为 false：它的日志区要按剩余高度撑满，不能靠滚动。 */
    scrollable: Boolean = true,
) : LinearLayout(context) {

    protected val head: LinearLayout = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(dp(Dim.gutter), dp(10f), dp(Dim.gutter), dp(8f))
    }

    /** 不滚动时的内容容器（与 [body] 二选一由 [scrollable] 决定） */
    protected val frameBody: LinearLayout = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(0, 0, 0, dp(6f))
    }

    protected val scroller = android.widget.ScrollView(context).apply {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
    }

    protected val body: LinearLayout = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(0, 0, 0, dp(20f))
    }

    /** 贴在屏幕底部的固定区（控制台的命令输入）。为 null 时本屏没有底栏。 */
    private var dock: LinearLayout? = null

    init {
        orientation = VERTICAL
        addView(head, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        if (scrollable) {
            scroller.addView(body, android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            ))
            addView(scroller, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        } else {
            // 占满剩余高度：内部靠 weight 分配，任何一块超出都有明确的责任方，
            // 不会像滚动区那样"多出来的部分被静默裁掉"。
            addView(frameBody, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    /**
     * 安装底栏。
     *
     * 底栏必须活在滚动区之外 —— 键盘弹出、日志滚到底时它都得留在原位。
     * 导航栏留白只加在这里：加到正文尾部会让所有列表凭空多出一段空白。
     */
    protected fun installDock(view: LinearLayout) {
        dock = view
        addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    /** 由 Activity 在 insets 回调里调：top = 状态栏；keyboard = 键盘；navBar = 已被内容宿主让开的底部条高度 */
    fun setSystemInsets(top: Int, keyboard: Int, navBar: Int) {
        head.setPadding(dp(Dim.gutter), dp(10f) + top, dp(Dim.gutter), dp(8f))

        // 底栏：静止时不再额外加导航栏（宿主矩形已经让开了），键盘弹出时让出键盘
        dock?.setPadding(
            dp(Dim.gutter), dp(8f), dp(Dim.gutter), dp(9f) + keyboard.coerceAtLeast(0),
        )
        // 键盘遮住的是整个窗口底部，底部条也在后面 —— 此时内容区还得自己再让一次，
        // 否则输入行会浮到键盘下面看不见。
        if (keyboard > navBar) {
            dock?.setPadding(
                dp(Dim.gutter), dp(8f), dp(Dim.gutter), dp(9f) + (keyboard - navBar),
            )
        }
        scroller.setPadding(0, 0, 0, 0)
    }

    /** 每次切入本页时调用（用于刷新依赖"当前实例"的内容） */
    open fun attach() {}
    open fun detach() {}

    protected fun dp(v: Float): Int = (resources.displayMetrics.density * v + 0.5f).toInt()
}

/** 标题区：大标题 + 副标题 + 可选右侧动作 */
fun android.content.Context.screenTitle(
    title: String,
    subtitle: String? = null,
    action: View? = null,
): LinearLayout {
    val c = this
    return c.row().apply {
        val texts = c.col().apply {
            addView(c.txt(title, Type.display, ShellTheme.current.ink, medium = true))
            if (subtitle != null) {
                addView(
                    c.txt(subtitle, Type.micro, ShellTheme.current.ink3).apply {
                        setPadding(0, c.dp(4f), 0, 0)
                    },
                )
            }
        }
        addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (action != null) addView(action)
    }
}
