package com.kaze.newage.core.server

import com.kaze.newage.core.console.ConsoleStream
import com.kaze.newage.core.console.LineType
import com.kaze.newage.core.download.CoreSources
import com.kaze.newage.core.env.LinuxEnvironment
import com.kaze.newage.core.java.JavaManager
import com.kaze.newage.data.model.CoreType
import com.kaze.newage.data.model.ServerInstance
import com.kaze.newage.util.Downloader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.update
import com.kaze.newage.core.i18n.t

/**
 * 服务端管理器实现：完整生命周期编排，支持**多开**。
 * 每个实例一个 RuntimeSlot（独立进程 / 状态 / 控制台 / 运行时长 / 退出监控），互不干扰。
 * 全局共享的只有 Linux 环境与 Java 安装（一次安装，多实例复用）。
 *
 * 启动链路（用户需求核心）：
 *  1. 检查/部署 Linux 环境（proot + rootfs）
 *  2. 检查/安装 Java（按 MC 版本推断或实例指定）
 *  3. eula 处理三段式：
 *     a. eula.txt 已接受（true）→ 直接启动
 *     b. eula.txt 存在且 false → 改写 true 后启动
 *     c. eula.txt 不存在 → 首启（服务端生成 eula.txt 后自动退出）→ 改写 true → 重启
 *  4. 正常运行，实时控制台输出 + 命令注入（进程 stdin）
 *  5. 退出监控：early-exit 判启动失败；稳定后异常退出可自动重启（限次）
 */
class DefaultServerManager(
    private val env: LinuxEnvironment,
    private val javaManager: JavaManager,
    private val systemConsole: ConsoleStream,
    private val appContext: android.content.Context,
) : ServerManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 运行中的会话槽：instanceId -> slot */
    private val slots = ConcurrentHashMap<String, RuntimeSlot>()

    /** 每实例控制台（保留历史，即使实例停止） */
    private val consoles = ConcurrentHashMap<String, ConsoleStream>()

    private val _states = MutableStateFlow<Map<String, ServerState>>(emptyMap())

    /**
     * 原子地更新某个实例的状态。
     *
     * 原来写的是 `_states.value = _states.value + (id to s)`：多个实例的协程都在
     * Dispatchers.IO 上跑，读-改-写交错就会丢更新 —— 表现为"已经停了的实例仍显示运行中"
     * （槽位已移除但状态留着），而 [states] 是界面判断运行状态的唯一依据，
     * 于是一段时间内既停不掉、也删不掉。CAS 更新不会丢。
     */
    private fun putState(id: String, s: ServerState) {
        _states.update { it + (id to s) }
    }
    override val states: StateFlow<Map<String, ServerState>> = _states.asStateFlow()

    /** 环境/Java 初始化互斥（多实例同时启动时只部署一次） */
    private val envInitializing = AtomicBoolean(false)
    private val javaInitializing = AtomicBoolean(false)

    /** 需要保活前台服务的生命周期状态（Starting 等阶段 process 尚未创建，不能只看 isAlive） */
    private val guardActiveStates = setOf(
        ServerState.Starting,
        ServerState.FirstRun,
        ServerState.AcceptingEula,
        ServerState.Running,
        ServerState.Stopping,
    )

    /**
     * `start()` 协程正在推进、进程可能尚未创建的状态。
     * 处于这些状态时收到停止请求，必须置取消标志让 start() 自己收尾，
     * 不能直接 finalizeStop（否则 start() 收不到信号，稍后仍会拉起一个停不掉的进程）。
     */
    private val startingStates = setOf(
        ServerState.Starting,
        ServerState.FirstRun,
        ServerState.AcceptingEula,
    )

    /** start() 被用户中止——属于正常收尾，不应记为 Error */
    private class StartCancelled : Exception("用户已请求停止")

    // ── 每实例运行会话 ──
    /**
     * 状态自愈：进程已经没了，但状态还停在"运行中"。
     *
     * 退出检测原本**完全依赖** start() 里那条 `proc.waitFor()` 协程（见 slot.waitJob）：
     * 只要它有任何一条路径没跑到 handleExit —— 被取消、卡死、proot 被系统回收后
     * 父子进程关系错乱 —— 界面就会永远显示"运行中"。真机反馈的
     * "服务端强制结束仍显示运行"就是这个。
     *
     * 这里每秒核对一次，判定条件刻意收得很紧：
     *   state == Running **且** process 句柄存在 **且** 已死。
     * process == null 的部署/装 Java/首启探测阶段不会被误伤（那时根本不可能是 Running）。
     */
    init {
        scope.launch {
            while (isActive) {
                delay(1000)
                // 快路径：没有任何槽位时什么都不用查。
                // 应用大部分时间处于"没有实例在跑"的状态（甚至一个实例都没有），
                // 而这里每秒都要 `values.toList()` —— 每次都会分配一个新 List 并遍历。
                // 单看不贵，但它是**常驻**的秒级唤醒：配合下面的 forEach 会让 CPU 每秒
                // 醒一次做无用功，累积到后台驻留时的耗电上。isEmpty 是一次无锁读，
                // 比 toList 便宜得多，且不改变任何判定语义。
                if (slots.isEmpty()) continue
                // toList()：handleExit → finalizeStop 会改 slots，边遍历边改会抛并发异常
                slots.values.toList().forEach { slot ->
                    val p = slot.process
                    if (slot.state.value == ServerState.Running && p != null && !p.isAlive) {
                        slot.log(t("> 检测到服务端进程已结束，状态回落为已停止"), LineType.Warn)
                        handleExit(slot)
                    }
                }
            }
        }
    }

    private inner class RuntimeSlot(val instance: ServerInstance) {
        val console: ConsoleStream = consoles.getOrPut(instance.id) { ConsoleStream() }
        val state = MutableStateFlow(ServerState.Idle)
        /** 与 [uptimeFlows] 共用同一个流：slot 会在停止时被移除，流不能跟着消失（否则重启后时长恒 0） */
        val uptimeSec: MutableStateFlow<Long> get() = uptimeFlows.getOrPut(instance.id) { MutableStateFlow(0L) }
        var process: Process? = null
        var manualStop = false
        var launchedAtMs = 0L
        var restartCount = 0
        var waitJob: Job? = null
        var uptimeJob: Job? = null

        /**
         * 这一轮进程退出是否已经处理过（见 [handleExit] 的幂等闸门）。
         * 每次 [launchServer] 拉起新进程时复位。
         */
        /**
         * 退出是否已被处理。
         *
         * **必须是原子的 CAS**：`if (x) return; x = true` 是 check-then-act，
         * 而盯同一个进程的有两条线程（`launchServer` 的 waitJob 与 init 的每秒
         * 巡检），`proc.waitFor()` 返回与巡检判定 `!isAlive` 几乎同时发生，
         * 两线程都可能读到 false 而一起通过闸门。那会把一次崩溃处理两遍：
         * restartCount 多算一次、日志重复、autoBackupAfterStop 打包两次大世界，
         * 严重时并发起两个 java 进程共写同一个 world 目录。
         */
        val exitHandled = java.util.concurrent.atomic.AtomicBoolean(false)

        /**
         * 排定中的自动重启（崩溃后 `delay(3000)` 再拉起）。
         *
         * 停止时必须取消：否则用户在崩溃后的 3 秒窗口里点「停止」只会走 finalizeStop
         * 把槽位移除，定时器到点照样 `start()` 出一个**新槽位**（manualStop 又是 false）
         * 把服务端拉起来 —— 界面显示"已停止"，进程却在跑。
         */
        var restartJob: Job? = null

        /** 优雅停止期间的**提示**任务（只写日志，绝不动进程）。重启前必须取消，否则提示会串到下一轮。
         *  见 stop() 的说明。 */
        var stopTimeoutJob: Job? = null

        /** start() 各阶段的取消检查点：用户点停止后尽快中止后续重活（部署/装 Java/首启探测） */
        fun checkCancelled() {
            if (manualStop) throw StartCancelled()
        }

        /** 日志落盘锁：系统消息（slot.log）与服务器 stdout 可能并发写同一文件 */
        private val logLock = Any()

        fun setState(s: ServerState) {
            state.value = s
            putState(instance.id, s)
        }

        /** 系统消息（部署/Java/启动/报错，带 "> " 前缀）也持久化：
         *  进程退出/重启后仍可在「日志」页查看完整过程与报错 */
        fun log(text: String, type: LineType = LineType.System) {
            console.emit(text, type)
            persistLine(text)
        }

        /** \r 覆盖式进度行：控制台替换上一行（文件仍逐行落盘，与服务器原始日志一致） */
        fun logReplace(text: String, type: LineType) {
            console.emitReplace(text, type)
            persistLine(text)
        }

        private fun persistLine(text: String) {
            try {
                synchronized(logLock) {
                    val f = java.io.File(instance.dir, "console-output.log")
                    f.parentFile?.mkdirs()
                    // 日志轮转：超过 8MB 时把旧日志改名保留，避免无限膨胀。
                    // renameTo 的返回值必须检查：失败时（文件被占用/权限）旧写法会继续往超限文件里
                    // append，8MB 上限形同虚设 → 退化为直接截断，保证上限一定生效。
                    if (f.length() > 8L * 1024 * 1024) {
                        val old = java.io.File(instance.dir, "console-output.old.log")
                        old.delete()
                        if (!f.renameTo(old)) {
                            runCatching { f.writeText("") }
                        }
                    }
                    f.appendText(text + "\n")
                }
            } catch (e: Exception) {
                // 不再完全静默：实例目录不可写（SD 卡拔出/空间满）时日志会停止落盘，
                // 至少留下一条线索
                android.util.Log.w("KazeSLauncher", "日志落盘失败: ${e.message}")
            }
        }
    }

    override fun consoleFor(instanceId: String): ConsoleStream =
        consoles.getOrPut(instanceId) { ConsoleStream() }

    /**
     * 运行时长流。
     *
     * 必须**长期持有**每个实例的流：旧实现是 `slots[id]?.uptimeSec ?: MutableStateFlow(0L)`，
     * 而 finalizeStop 会把 slot 从表里移除，同一实例再启动时会换成一个新的 slot 对象；
     * 上层（AppViewModel）用 `flatMapLatest { currentInstanceId }` 订阅，实例 id 没变就不会重订阅，
     * 于是"停止→再启动"之后运行时长永远显示 0 秒。
     */
    private val uptimeFlows = java.util.concurrent.ConcurrentHashMap<String, MutableStateFlow<Long>>()

    override fun uptimeSec(instanceId: String): StateFlow<Long> =
        uptimeFlows.getOrPut(instanceId) { MutableStateFlow(0L) }

    override fun isRunning(instanceId: String): Boolean =
        slots[instanceId]?.process?.isAlive == true

    /**
     * 实例被删除后的资源回收（见接口说明）。
     *
     * 只会被 AppViewModel 在"实例确实已停止且记录已删除"之后调用，
     * 所以这里不再判在跑没在跑 —— 但保险起见仍然保留槽位：真要还有槽位（不该发生），
     * 宁可少清一个控制台，也不能把正在跑的进程的管理句柄丢掉。
     */
    override fun release(instanceId: String) {
        if (slots.containsKey(instanceId)) return
        consoles.remove(instanceId)
        uptimeFlows.remove(instanceId)
        _states.update { it - instanceId }
    }

    // ── 启动 ──
    override suspend fun start(instance: ServerInstance) {
        // 用 putIfAbsent 一次完成"查 + 占位"。
        // 旧写法是 check-then-act（先读 slots[id] 判空、再赋值）：两个协程同时启动同一实例
        // （连点两次启动、首页与详情页各触发一次）都会读到 null，各建一个 RuntimeSlot
        // 并各自拉起进程 —— 两个 java 共写同一世界目录。先原子占位，拿到别人的槽位再按状态决定。
        val fresh = RuntimeSlot(instance)
        val slot = slots.putIfAbsent(instance.id, fresh) ?: fresh
        if (slot !== fresh && slot.state.value in guardActiveStates) {
            // 按生命周期状态防重入：Starting/FirstRun 等部署阶段 process 尚为 null，
            // 只看 isAlive 会漏——重复触发会双进程共写同一世界目录
            slot.log(t("> 已处于启动/运行中，忽略重复启动"), LineType.Warn)
            return
        }
        slot.manualStop = false
        slot.setState(ServerState.Starting)

        // **实例目录不存在是最常见的"点了没反应"之一**。
        // 典型成因：instances.json 里记的还是上一次安装的路径
        // （`Android/data/<pkg>/files/instances/xxx`），而更新/清缓存后那个目录没了。
        // 记录还在、列表里也看得见，但一启动就抛异常 —— 而旧版这条路径没有兜底，
        // 异常逃出协程后界面毫无反应。
        //
        // 这里前置拦下并说清楚"记录指向的目录已不存在"，让用户能重建或改目录，
        // 而不是等一个看不懂的堆栈。
        if (!slot.instance.dir.exists()) {
            slot.log(
                "> 启动失败：实例目录不存在",
                LineType.Error,
            )
            slot.log(
                ">   记录里的路径：${slot.instance.dir.absolutePath}",
                LineType.Error,
            )
            slot.log(
                ">   常见原因：应用被清除数据 / 换过存储位置 / 目录被文件管理器删掉",
                LineType.Warn,
            )
            slot.log(
                ">   可以试试：在「设置 → 存储」里重新选实例目录，或重新新建一个实例",
                LineType.Warn,
            )
            slot.setState(ServerState.Error)
            return
        }

        // **启动看门狗**：状态卡在 Starting 是一种"死状态" ——
        // UI 侧 busy=true → 点启动只弹「正在启动，请稍候」什么都不做，
        // 而这个状态没有任何自动退出的路径（协程被取消 / 某个 suspend 永不返回）。
        // 看门狗到点后如果**进程仍不存在**、状态仍是 Starting，就落到 Error
        // 并在控制台说明，让用户能再点一次。
        //
        // 15 分钟：环境部署 + apt 装 Java + Forge 安装器是真实的长流程，
        // 取得太短会误伤正常启动。
        startWatchdog(slot)
        // 一启动就保活：环境部署/Java 安装可能耗时数分钟，期间应用退后台也不能被杀
        startGuard(instance)

        try {
            // 1. 环境（多实例互斥，只部署一次）
            slot.log(t("> 检查 Linux 环境…"), LineType.System)
            if (!env.isReady) {
                if (envInitializing.compareAndSet(false, true)) {
                    try {
                        slot.log(t("> 环境未就绪，开始部署…"), LineType.System)
                        env.setup { progress, message ->
                            slot.log("> 部署 ${(progress * 100).toInt()}%：$message", LineType.System)
                        }
                    } finally {
                        envInitializing.set(false)
                    }
                } else {
                    // 另一个实例正在部署，等待其完成
                    val waited = waitFor { env.isReady }
                    if (!waited) throw RuntimeException("等待环境部署超时")
                }
                if (!env.isReady) {
                    // 把**真实原因**带出来，别只说"请查看部署日志"——
                    // 用户根本不知道那是什么（真机上就卡在这一句上）
                    val why = env.lastError.value?.takeIf { it.isNotBlank() }
                        ?: "未完成（无更多信息）"
                    // 部署日志的尾部也贴出来：真正的线索（tar 报错、apt 失败、proot 缺 lib）
                    // 都在那里，让用户在同一个控制台里就能看到，不用再去找"部署日志"
                    env.log.value.takeLast(15).forEach { line ->
                        if (line.isNotBlank()) slot.log(">   $line", LineType.System)
                    }
                    throw RuntimeException("Linux 环境部署失败：$why")
                }
            }
            slot.log(t("> Linux 环境就绪"), LineType.System)
            slot.checkCancelled()

            // 2. Java（多实例互斥）
            val javaMajor = instance.javaMajor
            slot.log(t("> 检查 Java %s（实例指定）…", javaMajor), LineType.System)
            val runtime = try {
                val already = javaManager.installed().firstOrNull { it.version == javaMajor.toString() }
                when {
                    already != null -> already
                    javaInitializing.compareAndSet(false, true) -> {
                        try {
                            javaManager.install(javaMajor, onProgress = { _, message ->
                                slot.log("> $message", LineType.System)
                            })
                        } finally {
                            javaInitializing.set(false)
                        }
                    }
                    else -> {
                        // 别的实例在装 Java——可能是不同版本！旧实现只轮询"自己要的版本出现"，
                        // 获胜者装完的是它自己的版本 → 第二实例必然 300s 超时。
                        // 改为：轮询期间只要互斥空闲就自己动手装目标版本
                        var runtime: com.kaze.newage.core.java.JavaRuntime? = null
                        val deadline = System.currentTimeMillis() + 300_000
                        while (System.currentTimeMillis() < deadline) {
                            runtime = javaManager.installed().firstOrNull { it.version == javaMajor.toString() }
                            if (runtime != null) break
                            if (javaInitializing.compareAndSet(false, true)) {
                                try {
                                    javaManager.install(javaMajor, onProgress = { _, message ->
                                        slot.log("> $message", LineType.System)
                                    })
                                } finally {
                                    javaInitializing.set(false)
                                }
                                continue // 再查一遍已装列表
                            }
                            kotlinx.coroutines.delay(1000)
                        }
                        runtime ?: throw RuntimeException("等待 Java 安装超时")
                    }
                }
            } catch (e: Exception) {
                throw RuntimeException("Java $javaMajor 安装失败：${e.message}")
            }
            slot.log(t("> Java %s 就绪", runtime.version), LineType.System)
            slot.checkCancelled()

            // 3. 服务端核心
            // Forge/NeoForge 下载到的是 installer：必须先 `--installServer` 生成启动入口，
            // 之后才能像其它核心一样启动（安装过程本身会联网下载依赖，可能几分钟）
            val isForgeLike = instance.coreType == CoreType.FORGE || instance.coreType == CoreType.NEOFORGE
            if (isForgeLike) {
                ensureForgeInstalled(slot, instance, runtime.version)
            } else {
                val jar = instance.jarFile
                if (!jar.exists()) throw RuntimeException("实例目录中没有服务端核心 jar：${jar.path}")
            }

            // 3.5 patched 核心（Paper/Purpur）预置原版 jar + 修补 rootfs 结构
            ensureVanillaJar(slot, instance)
            patchRootfs(slot)
            // 取消检查点：ensureVanillaJar 可能要下几十 MB 的原版 jar，这是启动流程里最长的一段。
            // 没有这个检查点的话，用户在下载中原版 jar 时点「停止」只会置上标志，
            // start() 却一路走到 launchServer —— 界面显示"已停止"，服务端照样被拉起来。
            slot.checkCancelled()

            // 4. eula 三段式
            when {
                EulaHandler.isAccepted(instance.dir) -> {
                    slot.log(t("> eula 已接受"), LineType.System)
                    launchServer(slot, runtime.version)
                }
                instance.eulaFile.exists() -> {
                    slot.log(t("> eula.txt 为 false，正在改写为 true…"), LineType.System)
                    acceptEula(slot, instance)
                    launchServer(slot, runtime.version)
                }
                // 导入的自定义核心不一定是 Minecraft 服务端（Velocity / BungeeCord / 自研代理…）：
                // 它们既不读 eula.txt、也不会"生成后自动退出"。走首启探测会永久卡在 FirstRun——
                // 服务其实正常在跑，但控制台不能发命令、也没有任何停止入口。直接常驻启动。
                instance.coreType == CoreType.CUSTOM -> {
                    slot.log(t("> 自定义核心：跳过 eula 首启探测，直接启动"), LineType.System)
                    launchServer(slot, runtime.version)
                }
                else -> {
                    // 首启：生成 eula.txt 后服务端自动退出
                    slot.setState(ServerState.FirstRun)
                    slot.log(t("> 首次启动：服务端将生成 eula.txt 并自动退出"), LineType.System)
                    slot.log(t("> （等待自动退出后自动改写 eula=true 并重启）"), LineType.System)
                    val exitCode = runEulaProbe(slot, runtime.version)
                    slot.log(t("> 首启进程已退出（exit=%s）", exitCode), LineType.System)
                    // 首启探测期间用户可能点了停止：此时不应再改写 eula / 重新拉起服务端
                    slot.checkCancelled()
                    if (!EulaHandler.isAccepted(instance.dir)) {
                        slot.log(t("> 正在改写 eula.txt → true…"), LineType.System)
                        acceptEula(slot, instance)
                    }
                    slot.log(t("> 重新启动服务器…"), LineType.System)
                    launchServer(slot, runtime.version)
                }
            }
        } catch (e: StartCancelled) {
            // 用户主动中止：走正常收尾，不置 Error
            slot.log(t("> 已取消启动"), LineType.System)
            finalizeStop(slot)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 协程被取消（进程退出/作用域结束）不是"启动失败"，必须原样抛出：
            // 旧实现让它落到下面的 catch(Exception)，于是界面留下一条永久的
            // "启动失败：Job was cancelled"，还把状态置成 Error、撤下保活前台服务。
            slot.log(t("> 启动已中断"), LineType.Warn)
            finalizeStop(slot)
            throw e
        } catch (e: Exception) {
            slot.log(t("> 启动失败：%s", e.message), LineType.Error)
            slot.setState(ServerState.Error)
            // 启动失败且没有其他实例在跑：撤下保活前台服务
            // （按生命周期状态判断——其他实例处于启动部署阶段时 process 为 null，
            //   用 process.isAlive 会误判"无实例在跑"而提前撤下它的保活）
            if (slots.values.none { it.state.value in guardActiveStates }) {
                com.kaze.newage.core.service.ServerGuardService.stop(appContext)
            }
        }
    }

    /**
     * patched 核心（Paper/Purpur）预置原版 server jar：
     * 旧版 paperclip 启动时读 jar 内 META-INF/download-context（`<sha256>\t<url>\t<fileName>`），
     * 若 `CWD/cache/<fileName>` 不存在或 SHA256 不匹配，则从 url（launcher.mojang.com，国内 DNS
     * 常不可达 → "Failed to download mojang_x.jar / UnknownHostException"）重新下载。
     * 预置正确哈希的原版 jar 到 `实例目录/cache/<fileName>` 即跳过联网。
     * 下载源：官方 piston-meta → piston-data，失败换 BMCLAPI 国内镜像。
     */
    private suspend fun ensureVanillaJar(slot: RuntimeSlot, instance: ServerInstance) {
        if (instance.coreType != CoreType.PAPER && instance.coreType != CoreType.PURPUR) return
        val jar = instance.jarFile
        if (!jar.exists()) return
        val dc: Triple<String, String, String> = try {
            java.util.zip.ZipFile(jar).use { zip ->
                val entry = zip.getEntry("META-INF/download-context") ?: return
                val parts = zip.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }.trim()
                    .split(Regex("\\s+"))
                if (parts.size < 3) return
                Triple(parts[0].lowercase(), parts[1], parts[2])
            }
        } catch (_: Exception) { return }
        val (hash, _, fileName) = dc
        val mc = paperclipVanillaVersion(instance)
        if (mc.isBlank()) return
        val dest = File(instance.dir, "cache/$fileName")
        if (dest.exists() && sha256Hex(dest) == hash) return

        slot.log(t("> 预置原版服务端 jar（%s → cache/%s，Paper 启动需要）…", mc, fileName), LineType.System)
        val tmp = File(instance.dir, "cache/$fileName.part")
        val sources = buildList {
            CoreSources.getVanillaDownload(mc).getOrNull()?.let { add(it.url) }
            add("https://bmclapi2.bangbang93.com/download/$mc/server")
            add("https://bmclapi2.bangbang93.com/version/$mc/server")
        }.distinct()

        var lastErr: Exception? = null
        for (url in sources) {
            try {
                var lastMb = 0L
                Downloader.download(
                    url,
                    tmp,
                    // 让下载本身也能被「停止」打断，而不是下完这几十 MB 才发现被取消
                    shouldCancel = { slot.manualStop },
                    onProgress = { d, t ->
                        val mb = d / 1024 / 1024
                        if (mb - lastMb >= 10) { // 10MB 一条，避免刷屏
                            lastMb = mb
                            val total = if (t > 0) "/ ${t / 1024 / 1024}MB" else ""
                            slot.log(t("> 下载原版 %s：%sMB%s", mb, mc, total), LineType.System)
                        }
                    },
                    validate = { f -> f.length() > 1_000_000 },
                )
                if (sha256Hex(tmp) == hash) {
                    if (!tmp.renameTo(dest)) {
                        tmp.copyTo(dest, overwrite = true)
                        tmp.delete()
                    }
                    slot.log(t("> 原版服务端预置完成（%s）", mc), LineType.System)
                    return
                }
                tmp.delete() // 哈希不匹配（镜像内容不一致），换源
                lastErr = RuntimeException("SHA256 不匹配")
            } catch (e: Exception) {
                lastErr = e
            }
        }
        slot.log("> 原版服务端预置失败（$mc）：${lastErr?.message ?: "全部源失败"}，Paper 启动可能受影响", LineType.Warn)
    }

    /** SHA-256 hex（小写） */
    private fun sha256Hex(f: File): String = try {
        java.security.MessageDigest.getInstance("SHA-256").let { md ->
            f.inputStream().use { ins ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }
    } catch (_: Exception) { "" }

    /**
     * paperclip 要找的 vanilla 版本：读核心 jar 根目录 version.json 的 id 字段。
     * Paper 的构建版本号与内部 MC 版本可能不一致（如 paper-1.18.2-217.jar 的
     * version.json id=1.18.1 → paperclip 找 versions/1.18.1/1.18.1.jar）。
     */
    private fun paperclipVanillaVersion(instance: ServerInstance): String {
        val jar = instance.jarFile
        if (jar.exists()) {
            try {
                java.util.zip.ZipFile(jar).use { zip ->
                    val entry = zip.getEntry("version.json") ?: return@use
                    val text = zip.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
                    val id = VERSION_JSON_ID.find(text)?.groupValues?.get(1)
                    if (!id.isNullOrBlank()) return id
                }
            } catch (e: Exception) { android.util.Log.w("KazeServer", "读取 jar 内 version.json 失败，回退到实例记录的版本", e) }
        }
        return instance.mcVersion
    }

    /** 修补 rootfs 结构缺失：sys/.empty 丢失会产生 proot sanitize 警告（无害，顺带补齐） */
    private fun patchRootfs(slot: RuntimeSlot) {
        runCatching {
            val se = File(env.rootfsDir, "sys/.empty")
            if (!se.exists()) {
                se.parentFile?.mkdirs()
                se.writeText("")
            }
        }
    }

    /**
     * 首启探测：直接跑一次服务端，输出逐行转发，等它自动退出。
     *
     * 这里用 launch() 而不是 execute()，是为了把探测进程登记到 `slot.process`：
     * 旧实现走 execute()，该进程游离在 slot 之外，用户点停止时它既不进 10 秒强杀路径，
     * 也没有任何代码持有它的引用，只能干等它自己退出（首启探测会跑完整个服务端启动过程）。
     */
    /**
     * 把 eula.txt 改成已接受；改不动就明确报错。
     *
     * `flipToTrue` 是**按正则替换** `eula=false` 这类写法的：用户手改过的 eula.txt
     * （`eula = False`、行尾带注释、混杂 CRLF…）可能匹配不到而原样返回。旧实现不看返回值
     * 就直接拉起服务端 → 服务端立即退出，界面只报「环境或配置问题」，用户重试多少次都一样，
     * 也完全不知道问题出在 eula.txt。
     */
    private fun acceptEula(slot: RuntimeSlot, instance: ServerInstance) {
        if (EulaHandler.flipToTrue(instance.dir).accepted) return
        slot.log(t("> 未能按常规改写 eula.txt，改为直接覆盖写入"), LineType.Warn)
        if (!EulaHandler.accept(instance.dir).accepted) {
            throw RuntimeException(
                "eula.txt 存在但无法自动改写为 eula=true（可能被占用或目录只读），请手动改成 eula=true 后重试"
            )
        }
    }

    private suspend fun runEulaProbe(slot: RuntimeSlot, javaVersion: String): Int? {
        val args = serverArgs(slot.instance, javaVersion) ?: return null
        val proc = env.launch(args, slot.instance.dir) ?: return null
        slot.process = proc
        return try {
            proc.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line -> slot.log(line, classify(line)) }
            }
            proc.waitFor()
            proc.exitValue()
        } catch (e: Exception) {
            proc.destroyForcibly()
            null
        } finally {
            if (slot.process === proc) slot.process = null
        }
    }

    /** 正常启动：进程常驻 + 后台消费输出 + 退出监控 */
    private fun launchServer(slot: RuntimeSlot, javaVersion: String) {
        val args = serverArgs(slot.instance, javaVersion)
            ?: throw RuntimeException("找不到可启动的服务端入口（核心未安装完成？）")
        val proc = env.launch(args, slot.instance.dir)
            ?: throw RuntimeException("无法启动 proot 进程（环境异常）")
        slot.process = proc
        // 新进程 = 新的一轮生命周期：幂等闸门必须复位，否则第二次退出会被当成"已处理"而漏掉
        slot.exitHandled.set(false)
        // 上一轮的「10s 强杀」若还挂着，必须取消：它捕获的是旧进程，留着只会误杀本次新进程
        slot.stopTimeoutJob?.cancel()
        slot.stopTimeoutJob = null
        slot.launchedAtMs = System.currentTimeMillis()
        // 自动重启计数器在这里归零，**不能只在 finalizeStop 里归零**。
        //
        // 场景：服务崩溃 → handleExit 自动重启（restartCount=1）→ 新进程起来了、
        // 稳定跑了很久 → 又崩溃。此时 start() 用 putIfAbsent 复用了同一个槽位
        // （自动重启路径槽位一直存在，不会走 finalizeStop），restartCount 仍是 1，
        // 于是 maxRestarts=3 只剩 2 次 —— 本该能恢复的崩溃提前变成彻底停服。
        //
        // 语义上"成功启动"就是新一轮生命周期，计数理应从头开始；
        // 只有**连续**启动失败才该累计到上限。
        slot.restartCount = 0
        slot.setState(ServerState.Running)
        slot.log(t("> 服务器启动中"), LineType.System)
        // 开服即把连接地址送到控制台：这是用户接下来最需要的信息，
        // 不用再翻实例详情页去找；端口读不到（还没生成 server.properties）就不打扰
        runCatching {
            val port = ServerProperties.load(slot.instance.dir)["server-port"]
            if (!port.isNullOrBlank()) {
                val lan = com.kaze.newage.util.LanIp.lanIpv4()
                slot.log(
                    "> 连接地址：本机 127.0.0.1:$port" + (lan?.let { " · 局域网 $it:$port" } ?: ""),
                    LineType.System,
                )
            }
        }
        startGuard(slot.instance)

        // 消费输出（slot.log 已同步写入运行日志 console-output.log）
        scope.launch {
            try {
                // 逐字符流式读取：\r = 覆盖式进度行（控制台替换上一行，避免几百行刷屏），
                // \n = 普通行。readLine 会把 \r 也当分隔符，无法区分，故手写分割。
                //
                // 必须 `.use{}`：reader 包着进程的 stdout 管道，读完不关就是**每启动一次泄一个
                // fd**（服务端被反复自动重启时很快堆到进程上限，之后所有 open/socket 全失败）。
                proc.inputStream.bufferedReader().use { reader ->
                    val sb = StringBuilder()
                    // 块读取：syscall 从"每字符一次"降到每 8KB 一次，其余行为不变
                    val buf = CharArray(8 * 1024)
                    fun flushLine(replace: Boolean) {
                        val text = sb.toString().trim()
                        sb.setLength(0)
                        if (text.isNotEmpty()) {
                            if (replace) slot.logReplace(text, classify(text))
                            else slot.log(text, classify(text))
                        }
                    }
                    while (true) {
                        val n = reader.read(buf)
                        if (n < 0) break
                        for (i in 0 until n) {
                            when (buf[i]) {
                                '\r' -> flushLine(replace = true)
                                '\n' -> if (sb.isNotEmpty()) flushLine(replace = false)
                                else -> sb.append(buf[i])
                            }
                        }
                    }
                    if (sb.isNotEmpty()) flushLine(replace = false)
                }
            } catch (e: Exception) { android.util.Log.w("KazeServer", "控制台输出读取异常，该行已跳过", e) }
        }

        // 退出监控
        slot.waitJob?.cancel()
        slot.waitJob = scope.launch {
            val code = proc.waitFor()
            slot.log(t("> 服务器进程退出（exit=%s）", code), LineType.System)
            handleExit(slot)
        }
        startUptime(slot)
    }

    // ── 停止 ──
    override suspend fun stop(instance: ServerInstance) {
        val slot = slots[instance.id] ?: run {
            putState(instance.id, ServerState.Stopped)
            return
        }
        val proc = slot.process
        if (proc == null || !proc.isAlive) {
            // 进程还没创建，但 start() 的协程仍在推进（部署 / 装 Java / 首启探测）：
            // 必须置取消标志让 start() 自己收尾。旧实现在这里直接 finalizeStop ——
            // 它跳过了下一行的 manualStop = true，于是 start() 收不到任何信号、
            // 稍后照常拉起进程，而 slot 已被移除 → UI 显示"已停止"、实际有 java 在跑，
            // 且再点停止只会走 slots[id] == null 分支，进程永远停不掉。
            if (slot.state.value in startingStates) {
                slot.manualStop = true
                slot.setState(ServerState.Stopping)
                slot.log(t("> 已请求停止：等待当前启动流程收尾…"), LineType.System)
                return
            }
            finalizeStop(slot)
            return
        }
        slot.manualStop = true
        slot.setState(ServerState.Stopping)
        slot.log(t("> 正在停止服务器…"), LineType.System)
        sendCommand(instance, "stop")
        // 优雅停止：**一直等**，绝不自动强杀。
        //
        // 真机反馈："停止服务器，还没 saving world 完就强制停了。" —— 旧实现在这里挂了
        // 一个 10 秒定时器，到点就 SIGTERM→SIGKILL。forge 存一个世界可以远超 10 秒，
        // 于是世界被砍在半路。要不要强杀是**用户的决定**：停止中再点一次按钮会走
        // [forceStop]。这里只定期提示进度，绝不动进程。
        //
        // 只捕获当前的 proc（不在延时里读 slot.process），并把它存进 slot：
        // 重启前要取消，否则这些提示会串到下一轮启动的日志里。
        slot.stopTimeoutJob?.cancel()
        slot.stopTimeoutJob = scope.launch {
            delay(15_000)
            if (!proc.isAlive) return@launch
            slot.log(
                "> 仍在等服务器收尾（保存世界可能要几十秒）…要立即终止请再点一次「强制停止」",
                LineType.System,
            )
            delay(60_000)
            if (!proc.isAlive) return@launch
            slot.log(
                "> 仍未退出。若确认是卡死，再点一次「强制停止」；否则继续等它写完更稳妥" +
                    "（中途强杀有可能让世界不完整，所以只有确实卡住了才建议强杀）",
                LineType.Warn,
            )
        }
    }

    /**
     * 强制停止：**只由用户第二次点击触发**（停止中再点一次）。
     *
     * 顺序沿用旧版（先 SIGTERM 让 proot 执行 `--kill-on-exit` 把 guest 的 java 一起带走，
     * 5 秒不退再 SIGKILL）—— 因为 proot 被 SIGKILL 时它 trace 的 java 会脱离继续跑，
     * 界面显示"已停止"但端口和世界文件仍被占着，所以必须先给它 SIGTERM 的机会。
     * 与旧版的唯一区别：它不再自动发生。
     */
    override fun forceStop(instance: ServerInstance) {
        val slot = slots[instance.id] ?: run {
            putState(instance.id, ServerState.Stopped)
            return
        }
        val proc = slot.process
        if (proc == null || !proc.isAlive) {
            // 进程还没创建，但 start() 的协程仍在推进（部署 / 装 Java / 首启探测）：
            // 置取消标志让 start() 自己收尾（与 stop() 同一套处理）。
            if (slot.state.value in startingStates) {
                slot.manualStop = true
                slot.setState(ServerState.Stopping)
                slot.log(t("> 已请求强制停止：先等当前启动流程收尾…"), LineType.System)
                return
            }
            finalizeStop(slot)
            return
        }
        slot.manualStop = true
        slot.stopTimeoutJob?.cancel()
        slot.stopTimeoutJob = null
        slot.setState(ServerState.Stopping)
        slot.log(t("> 强制停止：先给 proot 发 SIGTERM（让它把 guest 里的 java 一起带走）…"), LineType.Warn)
        scope.launch {
            proc.destroy()
            delay(5_000)
            if (proc.isAlive) {
                slot.log(
                    "> 进程仍未退出，强制结束。若随后端口仍被占用，说明 guest 里的 java 未被回收",
                    LineType.Warn,
                )
                proc.destroyForcibly()
            }
        }
    }

    /** 命令注入：写入进程 stdin */
    override fun reportStartFailure(instance: ServerInstance, reason: String) {
        // 没有 slot 时也要能写：启动请求可能在建槽之前就失败了。
        // 用 systemConsole 兜底，保证这条消息一定能被用户看到。
        val console = slots[instance.id]?.console ?: systemConsole
        runCatching { console.emit("> 启动失败：$reason", LineType.Error) }
        // **同时把状态从 Starting 复位**。
        // 卡在 Starting 是最糟的状态：UI 侧 `isBusy()` 为真 → 点启动只弹
        // 「正在启动，请稍候」什么也不做，而应用内没有任何复位入口，
        // 这个实例从此再也起不来（除非重启应用，因为状态是内存态）。
        // 失败必须落到 Error，让用户能再点一次。
        slots[instance.id]?.let { slot ->
            if (slot.state.value == ServerState.Starting ||
                slot.state.value == ServerState.FirstRun ||
                slot.state.value == ServerState.AcceptingEula
            ) {
                runCatching { slot.setState(ServerState.Error) }
            }
        }
    }

    override fun sendCommand(instance: ServerInstance, command: String) {
        if (command.isBlank()) return
        val slot = slots[instance.id] ?: return
        slot.log("> $command", LineType.Command)
        val proc = slot.process ?: return
        try {
            proc.outputStream.write((command + "\n").toByteArray(Charsets.UTF_8))
            proc.outputStream.flush()
        } catch (e: Exception) {
            slot.log(t("> 命令发送失败：%s", e.message), LineType.Error)
        }
    }

    // ── 退出处理 ──
    /**
     * 进程退出收尾。**幂等**：同一个槽位只处理一次。
     *
     * 同一个 process 有两条路径会判定"退出了" —— [launchServer] 里那条 `proc.waitFor()` 的
     * waitJob，和 init 里每秒自愈的状态巡检。两者都盯同一个 process，几乎同时触发时
     * 旧实现会把一次崩溃处理两遍：restartCount 多算一次（实际只重启一半的次数就"用完"了）、
     * "服务器进程退出"这类日志重复、甚至并发起两个 [start]。
     */
    private fun handleExit(slot: RuntimeSlot) {
        // compareAndSet：只有真正把 false 翻成 true 的那一次调用才继续，
        // 另一条线程立刻返回（详见 RuntimeSlot.exitHandled 的说明）
        if (!slot.exitHandled.compareAndSet(false, true)) return
        if (slot.manualStop) {
            autoBackupAfterStop(slot)
            finalizeStop(slot)
            return
        }
        val earlyExit = System.currentTimeMillis() - slot.launchedAtMs < 30_000
        if (shouldAutoRestart(
                earlyExit = earlyExit,
                autoRestart = slot.instance.autoRestart,
                restartCount = slot.restartCount,
                maxRestarts = slot.instance.maxRestarts,
            )
        ) {
            slot.restartCount++
            slot.log(t("> 服务器异常退出，第 %s 次自动重启", slot.restartCount), LineType.Warn)
            // 必须先把状态退回 Stopped 再重启：start() 的防重入判定把 Starting 也算作"已在运行"
            // 而直接 return，于是自动重启永远不会真的发生，状态永久卡在 Starting——
            // 四个页面全是禁用态、没有任何停止入口，只能杀掉应用。
            slot.setState(ServerState.Stopped)
            slot.restartJob?.cancel()
            slot.restartJob = scope.launch {
                delay(3000)
                // 这 3 秒里用户可能已经点了「停止」（finalizeStop 会取消本任务并移除槽位，
                // 但 cancel 与 delay 到点可能擦肩而过），也可能删了实例。
                // 槽位不再是"自己"就说明这一轮生命周期已经结束，绝不能再拉起进程。
                if (slots[slot.instance.id] !== slot) {
                    slot.log(t("> 已取消排定中的自动重启（实例已停止）"), LineType.System)
                    return@launch
                }
                // 重启窗口内用户可能已删除实例：目录没了就不再拉起（否则重建半成品实例）
                if (!slot.instance.dir.exists()) {
                    slot.log(t("> 实例目录已删除，取消自动重启"), LineType.System)
                    finalizeStop(slot)
                    return@launch
                }
                start(slot.instance)
            }
        } else {
            if (earlyExit) {
                // 先归类再看是不是已知原因：知道为什么退出，用户才有办法修。
                // 取控制台尾部 200 行——启动失败的真错误一定在最后，
                // 头部是 JVM 横幅与 mod 加载列表，掺进去只会稀释特征串。
                val verdict = runCatching {
                    // **不能只取尾部 200 行**：模组服能刷几十万行，真错误常在中段
                    // （某个模组初始化时抛的异常），尾部只剩收尾信息 → 什么都匹配不到。
                    // diagnose 内部按窗口分段扫描，这里把完整日志交给它。
                    val text = slot.console.snapshot().joinToString("\n") { it.text }
                    StartupDiagnostics.diagnose(text, slot.instance.memoryMb)
                }.getOrNull()
                if (verdict != null) {
                    slot.log(t("> 启动失败：%s", verdict.cause), LineType.Error)
                    if (verdict.evidence.isNotBlank()) {
                        slot.log(t(">   现场：%s", verdict.evidence), LineType.Error)
                    }
                    verdict.fixes.forEach { slot.log(t(">   可以试试：%s", it.label), LineType.Warn) }
                    if (verdict.alsoSeen.isNotEmpty()) {
                        slot.log(">   另外还发现：${verdict.alsoSeen.joinToString("、")}", LineType.Warn)
                    }
                } else {
                    // 识别不出具体原因时保留原来的通用提示，不硬编一个
                    slot.log(t("> 启动失败：进程 30 秒内退出（环境或配置问题）"), LineType.Error)
                }
            } else {
                slot.log(t("> 服务器已退出"), LineType.System)
            }
            autoBackupAfterStop(slot)
            finalizeStop(slot)
        }
    }

    /**
     * 停服自动备份（[ServerInstance.autoBackup] 开启时）。
     *
     * 挂在 [handleExit] 而不是 [finalizeStop]，两个刻意的排除：
     *  - finalizeStop 也会被「进程本来就没在跑」的停止请求走到 —— 那轮生命周期没有任何
     *    世界写入，备份只是把上一份原样重复一遍；
     *  - 崩溃自动重启路径不备份：服务还要接着跑，每次重启都存档会把备份目录塞满重复副本。
     *
     * 进程已退出 = 优雅停止时世界已由服务端自己保存完，此时打包拿到的就是完整存档。
     * 打包在 IO 协程异步做（几百 MB 的世界要几十秒，不能挡收尾），完成后往控制台写结果 ——
     * slot 那时已被 finalizeStop 移除也无妨：log 走的是实例自己的 ConsoleStream。
     */
    private fun autoBackupAfterStop(slot: RuntimeSlot) {
        if (!slot.instance.autoBackup) return
        val instance = slot.instance
        scope.launch {
            // 协程真正开跑前，用户可能已经又点了启动（finalizeStop 移除旧槽位后
            // start() 建了新槽位，新进程马上要写实例目录）。让位跳过：宁可少一份
            // 自动备份，也不打包正在被新进程写动的世界。null = 槽位正常移除（常规路径）。
            val current = slots[instance.id]
            if (current != null && current !== slot) {
                slot.log(t("> 实例已重新启动，跳过本次停服自动备份"), LineType.System)
                return@launch
            }
            val f = BackupManager.autoBackup(instance)
            if (f != null) {
                slot.log(
                    "> 已自动备份世界：${f.name}（自动备份保留最近 ${BackupManager.AUTO_KEEP} 份）",
                    LineType.System,
                )
            } else {
                slot.log(t("> 自动备份失败（磁盘空间或权限问题），可在实例详情里手动备份"), LineType.Warn)
            }
        }
    }

    private fun finalizeStop(slot: RuntimeSlot) {
        slot.process = null
        slot.waitJob?.cancel()
        slot.uptimeJob?.cancel()
        // 排定中的自动重启也要停：见 RuntimeSlot.restartJob
        slot.restartJob?.cancel()
        slot.restartJob = null
        slot.uptimeSec.value = 0L
        slot.restartCount = 0
        slot.setState(ServerState.Stopped)
        // remove(k, v)：只移除**自己这个槽位**。
        // 旧写法按 key 无条件移除：若这一轮收尾与用户的下一次启动擦肩（新槽位已经放进表里），
        // 旧槽位会把新槽位一并删掉 —— 界面显示"已停止"，进程却还在跑，
        // 而且此后 slots[id] 查不到，再点停止只会走"进程不存在"分支，永远停不下来。
        slots.remove(slot.instance.id, slot)
        // 全部实例停止后撤下守护前台服务；仍有活跃实例则刷新聚合通知
        // （同上按状态判断：其他实例 Starting 部署中 process 为 null，不能只看 isAlive）
        val remaining = slots.values.filter { it.state.value in guardActiveStates }
        if (remaining.isEmpty()) {
            com.kaze.newage.core.service.ServerGuardService.stop(appContext)
        } else {
            updateGuard(remaining)
        }
    }

    /** 守护通知内容：单实例显示详情，多开聚合成一行 */
    private fun updateGuard(active: List<RuntimeSlot>) {
        if (active.isEmpty()) return
        if (active.size == 1) {
            val s = active.first()
            val port = runCatching {
                ServerProperties.load(s.instance.dir)["server-port"] ?: "25565"
            }.getOrDefault("25565")
            com.kaze.newage.core.service.ServerGuardService.start(
                appContext,
                "Kaze SLauncher · ${s.instance.name}",
                "MC ${s.instance.mcVersion} 服务端运行中 · 端口 $port",
            )
        } else {
            com.kaze.newage.core.service.ServerGuardService.start(
                appContext,
                "Kaze SLauncher · ${active.size} 个实例运行中",
                active.joinToString("、") { it.instance.name },
            )
        }
    }

    /** 启动/更新守护前台服务（防止应用退后台后服务端进程被系统回收） */
    private fun startGuard(instance: ServerInstance) {
        // 以"当前全部活跃实例"为准聚合（本实例已 setState 过，slots 里能查到）
        updateGuard(slots.values.filter { it.state.value in guardActiveStates })
    }

    /**
     * 启动看门狗：防止状态永久卡在 `Starting`。
     *
     * `Starting` 是 UI 眼里的"忙"状态：`isBusy()` 为真 → 点启动只弹一句
     * 「正在启动，请稍候」什么也不做，而应用内**没有任何复位入口**。
     * 只要有一次启动流程被取消或某个 suspend 永不返回，这个实例就永久起不来了
     * （状态是内存态，重启应用才能恢复）—— 用户看到的就是"点了没任何作用"。
     *
     * 到点判定条件：**进程仍不存在且状态仍是 Starting**。真有进程在跑就不动它。
     */
    private fun startWatchdog(slot: RuntimeSlot) {
        val instanceId = slot.instance.id
        scope.launch {
            delay(START_WATCHDOG_MS)
            val st = slots[instanceId] ?: return@launch
            if (st !== slot) return@launch          // 槽位已被替换，别动新的
            val s = slot.state.value
            if (s != ServerState.Starting && s != ServerState.FirstRun) return@launch
            if (slot.process?.isAlive == true) return@launch   // 真在跑，不打扰
            slot.log(
                "> 启动超时（${START_WATCHDOG_MS / 60_000} 分钟仍停在「${s.name}」且没有进程），已复位为失败",
                LineType.Error,
            )
            slot.log(t(">   可以再点一次「启动服务端」重试；若反复超时请把上面的日志发出来"), LineType.Warn)
            slot.setState(ServerState.Error)
            runCatching {
                if (slots.values.none { it.state.value in guardActiveStates }) {
                    com.kaze.newage.core.service.ServerGuardService.stop(appContext)
                }
            }
        }
    }

    /** 启动看门狗超时：15 分钟（部署 + 装 Java + Forge 安装是真实的长流程） */
    private val START_WATCHDOG_MS = 15L * 60 * 1000

    // ── 内部工具 ──
    private suspend fun waitFor(timeoutMs: Long = 300_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            delay(1000)
        }
        return condition()
    }

    /**
     * JVM 启动参数（移动端 proot 环境实测优化）：
     *  - Xms=Xmx：消除堆扩容停顿（启动阶段反复扩容是拖慢主因之一）
     *  - PerfDisableSharedMem：禁止写 /tmp/hsperfdata_*（proot 映射 /tmp 有 IO 开销且无意义）
     *  - MaxGCPauseMillis：G1 目标停顿，避免长时间 STW
     *  - java.security.egd=urandom：Java 8/17 上 SecureRandom 阻塞读 /dev/random 的规避
     */
    private fun javaArgs(instance: ServerInstance, javaBin: String, jarName: String): List<String> =
        buildList {
            add(javaBin)
            add("-Xmx${instance.memoryMb}M")
            add("-Xms${instance.memoryMb}M")
            add("-XX:+PerfDisableSharedMem")
            add("-XX:MaxGCPauseMillis=200")
            add("-Djava.security.egd=file:/dev/urandom")
            addAll(extraJvmArgList(instance.extraJvmArgs))
            add("-jar")
            add(jarName)
            if (instance.nogui) add("nogui")
        }

    companion object {
        /**
         * 用户自定义 JVM 附加参数的切分：按空白拆成独立参数。
         * 带引号的含空格参数（如 `-Dlog.file="my logs.txt"`）目前不支持 —— 空格分隔是
         * 最不容易出错的约定；需要含空格参数时写进 Forge 的 user_jvm_args.txt。
         */
        /**
         * 从 jar 内的 `version.json` 里取 `"id"` 字段。
         *
         * Paper 的构建版本号与内部 MC 版本可能不一致（如 paper-1.18.2-217.jar 的
         * version.json id=1.18.1 → paperclip 要找 versions/1.18.1/1.18.1.jar）。
         * 单独提成常量是为了能被单测直接验证（见 PaperclipVersionTest）。
         */
        /** 玩家聊天行：`... [Server thread/INFO]: <Steve> 内容` */
        internal val CHAT_LINE = Regex(""":\s*<[^>]{1,32}>\s""")

        /**
         * 日志行归类（决定控制台每行的颜色）。
         *
         * 放在 companion 里是为了能被单测直接验证 —— 它不依赖任何实例状态，
         * 而 DefaultServerManager 的构造需要 env / javaManager 等重依赖。
         *
         * 优先级顺序是有讲究的：
         *  1. 命令回显（`> ` 开头）优先，否则 `> say error` 会被 ERROR 子串判成错误；
         *  2. 玩家聊天行永远是普通输出 —— 玩家说一句 "there is an error"
         *     不该让整行变红；
         *  3. 然后才看 ERROR / WARN 关键字。
         */
        internal fun classify(line: String): LineType = when {
            line.startsWith("> ") -> LineType.System
            CHAT_LINE.containsMatchIn(line) -> LineType.Info
            line.contains("ERROR", ignoreCase = true) -> LineType.Error
            line.contains("WARN", ignoreCase = true) || line.contains("WARNING", ignoreCase = true) -> LineType.Warn
            else -> LineType.Info
        }

        internal val VERSION_JSON_ID = Regex(""""id"\s*:\s*"([^"]+)"""")

        internal fun extraJvmArgList(extra: String): List<String> =
            extra.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

        /**
         * 这一轮异常退出是否该自动重启。
         *
         * 抽成纯函数是为了能被单测覆盖 —— 它背后有一个很容易复发的缺陷：
         * `restartCount` 必须在**每次成功启动**后归零（见 launchServer），否则自动重启
         * 成功、服务稳定跑一段、再崩溃时，计数会从上次的值继续累加，maxRestarts 提前用完，
         * 本该能自动恢复的崩溃直接变成彻底停服。
         *
         * @param earlyExit 进程是否在启动后 30 秒内就退出（那说明是配置/环境问题，
         *   重启只会无限循环，所以不自动重启）
         * @param autoRestart 用户是否开启自动重启
         * @param restartCount 本轮**连续**已重启次数（成功启动即清零）
         * @param maxRestarts 用户设定的上限
         */
        internal fun shouldAutoRestart(
            earlyExit: Boolean,
            autoRestart: Boolean,
            restartCount: Int,
            maxRestarts: Int,
        ): Boolean = !earlyExit && autoRestart && restartCount < maxRestarts
    }

    /**
     * 该实例的启动参数。
     *  - 普通核心：`java <jvm 参数> -jar <核心 jar> nogui`
     *  - Forge/NeoForge：走 [forgeArgs]（现代版是 `@unix_args.txt`，旧版是 `-jar forge-*.jar`）
     * 返回 null 表示找不到可启动入口（核心缺失或未安装完成）。
     */
    private fun serverArgs(instance: ServerInstance, javaVersion: String): List<String>? {
        // 走 env.getJavaPath：**不能在这里拼目录名**。apt 装出来是
        // `java-1.17.0-openjdk-arm64`、Adoptium 解压出来是 `java-17-openjdk-arm64`，
        // 硬编码拼错时表现为「一启动就退出」，很难定位。
        // （32 位设备上 Adoptium 没有官方包、必然走 apt，所以这条路径是真会踩到的。）
        val javaBin = env.getJavaPath(javaVersion.toIntOrNull() ?: 17)
        val isForgeLike = instance.coreType == CoreType.FORGE || instance.coreType == CoreType.NEOFORGE
        return if (isForgeLike) {
            forgeArgs(instance, javaBin)
        } else {
            val jar = instance.jarFile
            if (jar.exists()) javaArgs(instance, javaBin, jar.name) else null
        }
    }

    /**
     * Forge / NeoForge 的启动参数。
     *  - 现代版（Forge 1.17+ / NeoForge）：安装生成 `libraries/.../unix_args.txt`，
     *    用 Java 的 @argfile 语法传入；`nogui` 必须由命令行追加（args 文件里没有）
     *  - 旧版（≤1.16.5）：安装生成可直接 `-jar` 的 forge-*.jar
     */
    private fun forgeArgs(instance: ServerInstance, javaBin: String): List<String>? {
        val argsFile = instance.forgeArgsFile()
        val legacyJar = instance.legacyForgeJar()
        if (argsFile == null && legacyJar == null) return null
        return buildList {
            add(javaBin)
            add("-Xmx${instance.memoryMb}M")
            add("-Xms${instance.memoryMb}M")
            add("-XX:+PerfDisableSharedMem")
            add("-XX:MaxGCPauseMillis=200")
            add("-Djava.security.egd=file:/dev/urandom")
            addAll(extraJvmArgList(instance.extraJvmArgs))
            if (argsFile != null) {
                // user_jvm_args.txt 是 Forge 留给用户覆盖 JVM 参数的位置，存在就一并传入
                if (File(instance.dir, "user_jvm_args.txt").isFile) add("@user_jvm_args.txt")
                val rel = argsFile.relativeTo(File(instance.dir, "libraries")).path.replace('\\', '/')
                add("@libraries/$rel")
            } else if (legacyJar != null) {
                add("-jar")
                add(legacyJar.name)
            }
            if (instance.nogui) add("nogui")
        }
    }

    /**
     * Forge / NeoForge 首启安装。
     *
     * 下载到的是 `*-installer.jar`，**不能直接当服务端跑**：必须先执行
     * `java -jar <installer> --installServer` 生成 `libraries/` 与启动入口。
     * 安装过程本身要联网下载 Minecraft 与 Forge 依赖，可能数分钟；
     * 用 [ServerInstance.forgeInstalled] 判断是否已完成，避免每次启动重装。
     */
    private suspend fun ensureForgeInstalled(
        slot: RuntimeSlot,
        instance: ServerInstance,
        javaVersion: String,
    ) {
        if (instance.forgeInstalled()) {
            slot.log(t("> %s 已安装", instance.coreType.displayName), LineType.System)
            return
        }
        val installer = instance.installerJar ?: throw RuntimeException(
            "实例目录里没有找到 ${instance.coreType.displayName} 安装器（*-installer.jar）"
        )
        slot.log(
            // 有 unix_args.txt 却没有成功标记 = 上次安装中断过（断网/DNS 不通/取消）。
            // installer 幂等，重跑会把缺的依赖库补齐——这也是这类实例唯一的自救路径。
            if (instance.forgeInstallIncomplete()) {
                "> 检测到上次 ${instance.coreType.displayName} 安装未完成（依赖库不全），正在补齐…"
            } else {
                "> 首次启动：正在安装 ${instance.coreType.displayName}（需联网下载依赖，可能数分钟）"
            },
            LineType.System,
        )
        // 同上：必须走 env.getJavaPath（安装器也要用这个 java 才能跑起来）
        val javaBin = env.getJavaPath(javaVersion.toIntOrNull() ?: 17)
        // ── 安装期间的实时进度行 ──
        // Forge 安装最后一步是 binarypatcher 对 ~50MB 的 srg.jar 做 LZMA 解压 + 二进制差分，
        // **全程一行输出都没有**，手机上要跑好几分钟 —— 真机反馈的"卡在这"就是这个阶段。
        // 这里每 0.5 秒刷新一行：已用时长 + **已经写出多少 MB**（输出 jar 在持续长大，
        // 那就是解压/打补丁的真实进度）。
        //
        // 两个细节：
        //  · 用 logReplace 原地替换一行，不会把控制台刷爆；
        //  · 只在安装器**静默超过 2 秒**时才占那一行 —— replace 是替换上一行，
        //    否则会把安装器正在输出的正常日志顶掉。
        val startedAt = System.currentTimeMillis()
        var lastLineAt = System.currentTimeMillis()
        // 安装器的完整输出，供失败时归因用（TLS / DNS / 超时的处理方式完全不同，
        // 而安装器给的原话是 Java 异常，手机用户看不懂也照着做不了 —— 见 ForgeInstallDiagnostics）
        val transcript = StringBuilder()
        val code = coroutineScope {
            val ticker = launch {
                while (isActive) {
                    delay(500)
                    if (System.currentTimeMillis() - lastLineAt < 2000) continue
                    val used = (System.currentTimeMillis() - startedAt) / 1000
                    slot.logReplace(
                        "> 安装中 ${used / 60} 分 ${used % 60} 秒 · ${forgePatchProgress(instance)}",
                        LineType.System,
                    )
                }
            }
            try {
                // 必须把安装器进程**登记到 slot.process**，并在这里轮询取消标志：
                // 旧实现走 env.execute()，那个进程游离在 slot 之外 —— 安装要联网跑好几分钟，
                // 期间用户点「停止」只会置上 manualStop，然后干等到安装器自己跑完
                //（`slot.checkCancelled()` 在 execute 返回之后才执行），
                // 而槽位里 process 一直是 null，连"强制停止"都没有可杀的句柄。
                val proc = env.launch(
                    listOf(javaBin, "-jar", installer.name, "--installServer"),
                    instance.dir,
                ) ?: throw RuntimeException("无法启动 ${instance.coreType.displayName} 安装器（环境异常）")
                slot.process = proc
                try {
                    proc.inputStream.bufferedReader().use { reader ->
                        val buf = CharArray(8 * 1024)
                        val sb = StringBuilder()
                        fun flush() {
                            val text = sb.toString().trim()
                            sb.setLength(0)
                            if (text.isNotEmpty()) {
                                lastLineAt = System.currentTimeMillis()
                                // 只留尾部 32KB：安装器刷屏时不撑爆内存，归因只需末尾的报错段
                                if (transcript.length < 32_768) transcript.append(text).append('\n')
                                slot.log(text, classify(text))
                            }
                        }
                        while (true) {
                            // 取消检查点：读管道是阻塞的，用 available() 让出机会轮询取消标志
                            if (slot.manualStop) {
                                proc.destroy()
                                throw StartCancelled()
                            }
                            if (reader.ready()) {
                                val n = reader.read(buf)
                                if (n < 0) break
                                for (i in 0 until n) {
                                    when (buf[i]) {
                                        '\r' -> flush()
                                        '\n' -> flush()
                                        else -> sb.append(buf[i])
                                    }
                                }
                            } else {
                                if (!proc.isAlive) break
                                delay(200)
                            }
                        }
                        flush()
                    }
                    proc.waitFor()
                    proc.exitValue()
                } finally {
                    // 槽位里的句柄只在安装期间有效：留着会让"停止"去杀一个已经结束的进程
                    if (slot.process === proc) slot.process = null
                }
            } finally {
                ticker.cancel()
            }
        }
        val elapsedMin = (System.currentTimeMillis() - startedAt) / 60_000
        // 安装期间用户可能点了停止
        slot.checkCancelled()
        // ── 失败归因 ──
        // 退出码非 0，或退出码是 0 却没生成入口（安装器遇到网络错误时可能"正常退出"），
        // 都当作失败；先归类，把可执行的建议写进控制台，再抛出带归因的异常。
        val entryMissing = instance.forgeArgsFile() == null && instance.legacyForgeJar() == null
        if (code != 0 || entryMissing) {
            val verdict = ForgeInstallDiagnostics.diagnose(transcript.toString())
            if (verdict != null) {
                slot.log(t("> 诊断：%s", verdict.cause), LineType.Error)
                verdict.advice.lineSequence().filter { it.isNotBlank() }.forEach {
                    slot.log(">   $it", LineType.Warn)
                }
            }
            throw RuntimeException(
                if (verdict != null) {
                    "${instance.coreType.displayName} 安装失败：${verdict.cause}（详见上方建议）"
                } else if (entryMissing) {
                    "${instance.coreType.displayName} 安装器已退出，但没有生成启动入口" +
                        "（unix_args.txt / forge-*.jar），请查看上方安装日志"
                } else {
                    "${instance.coreType.displayName} 安装失败（退出码 $code），请看上方日志"
                },
            )
        }
        // 成功标记必须**在这里**写：forgeInstalled() 认的就是它。
        // 若在安装成功前就写，会在失败时留下"已安装"的假象，之后永远跳过安装、再也修不回来。
        runCatching { instance.forgeMarker.writeText(javaVersion.toString()) }
        slot.log(t("> %s 安装完成（耗时 %s 分钟）", instance.coreType.displayName, elapsedMin), LineType.System)
    }

    /**
     * 打补丁阶段的"进度"：看输出 jar 长到多大了。
     *
     * 只扫 `libraries/net/minecraftforge/forge/` 这个小目录（几层、少量文件），
     * 不做全目录遍历 —— 每 0.5 秒跑一次，在 FUSE 挂载的外部存储上全量 walk 会把主线程拖垮。
     * 找不到就返回"解析补丁中…"，宁可不报也不猜。
     */
    private fun forgePatchProgress(instance: ServerInstance): String {
        val dir = File(instance.dir, "libraries/net/minecraftforge/forge")
        val jar = runCatching {
            dir.walkTopDown().maxDepth(3)
                .filter { it.isFile && it.name.endsWith("-server.jar") }
                .maxByOrNull { it.length() }
        }.getOrNull()
        return if (jar != null && jar.length() > 0) {
            val mb = jar.length() / 1024.0 / 1024.0
            "已写出 " + String.format(java.util.Locale.US, "%.1f", mb) + " MB（打补丁中，无输出属正常）"
        } else {
            "解析补丁中…（无输出属正常，请勿退出）"
        }
    }


    private fun archSuffix(): String =
        if (android.os.Build.SUPPORTED_ABIS.any { it.contains("arm64-v8a", true) || it.contains("aarch64", true) }) "arm64" else "armhf"

    private fun startUptime(slot: RuntimeSlot) {
        slot.uptimeJob?.cancel()
        slot.uptimeJob = scope.launch {
            while (isActive) {
                delay(1000)
                if (slot.process?.isAlive == true) slot.uptimeSec.value += 1
            }
        }
    }
}
