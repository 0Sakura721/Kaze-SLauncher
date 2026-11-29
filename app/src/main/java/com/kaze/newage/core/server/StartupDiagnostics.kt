package com.kaze.newage.core.server

/**
 * 服务端**启动失败**的原因归类与修复建议。
 *
 * ## 为什么要做
 * 启动失败只打一句「进程 30 秒内退出（环境或配置问题）」时，用户完全不知道
 * 是哪出了问题，只能把日志贴出来问。而实际能让服务端 30 秒内退出的原因
 * **就那么几种**，而且每一种都有**特征明确的日志**。
 *
 * ## 与 ForgeInstallDiagnostics 的关系
 * 那个只管 Forge/NeoForge **安装器**的失败（TLS/DNS/超时）；
 * 这里管**服务端启动**本身。两者思路相同，输入和结论完全不同，所以分开。
 *
 * ## 设计约束
 * 纯函数：输入日志文本（+ 实例的已知参数），输出判定结果。
 * 不读文件、不联网、不碰 Android API —— 这样能被单测完整覆盖。
 *
 * ## v0.11.2 的两处修正
 *
 * ### 1. 不再"只看尾部 8000 字符"
 * 旧实现 `output.takeLast(8_000)` 有个实际问题：**模组服的启动日志极长**
 * （加载 200 个模组能刷几十万字符），真错误往往在**中段**（某个模组初始化时抛的
 * 异常），尾部 8000 字符只剩下一堆 `Stopping server` 和收尾信息 —— 于是什么都
 * 匹配不到，用户看到的是「识别不出原因」。
 *
 * 现在改为**分段扫描**：先按 [WINDOW] 大小切片扫特征，命中即在该片段内取证据；
 * 全篇扫不到才退回尾部（兼容"错误只在最后"的常见情况）。
 *
 * ### 2. 多特征同时命中时不再只取第一个
 * 旧实现按固定顺序 `return`，于是"内存不足导致 GC 超时"这种日志里，
 * `OutOfMemoryError` 会盖掉 `Address already in use`（后者更可操作：
 * 换个端口 10 秒搞定，加内存不一定管用）。
 *
 * 现在**收集所有命中**，按 [CAUSE_PRIORITY] 排序取最优，并把其余命中放进
 * [Verdict.alsoSeen] —— 用户能看到"还发现了别的线索"，而不是被藏起来。
 */
object StartupDiagnostics {

    /** 修复动作：界面据此渲染按钮，`label` 只是默认文案，可被 UI 覆盖 */
    sealed interface Fix {
        val label: String

        /** 接受 EULA 并重启：写 eula=true，然后重新启动 */
        data object AcceptEula : Fix {
            override val label = "同意 EULA 并重启"
        }

        /** 换一个空闲端口并重启 */
        data object ChangePort : Fix {
            override val label = "换一个空闲端口"
        }

        /** 换 Java 主版本（[major] 是建议值；null = 让用户自己选） */
        data class ChangeJava(val major: Int?) : Fix {
            override val label = if (major != null) "换成 Java $major" else "更换 Java 版本"
        }

        /** 调大内存上限（[suggestMb] 是建议值） */
        data class RaiseMemory(val suggestMb: Int) : Fix {
            override val label = "调大到 ${suggestMb} MB"
        }

        /** 去「附加」页检查模组/插件（可能是某个模组崩了） */
        data object CheckAddons : Fix {
            override val label = "检查模组 / 插件"
        }

        /** 从备份恢复世界 */
        data object RestoreBackup : Fix {
            override val label = "从备份恢复世界"
        }

        /** 重新下载服务端核心（jar 损坏 / 主类缺失） */
        data object RedownloadCore : Fix {
            override val label = "重新下载核心"
        }

        /** 去详情页把内存调小（设备扛不住这么大的堆，OOM killer 会把整个应用杀掉） */
        data object LowerMemory : Fix {
            override val label = "调小内存上限"
        }

        /** 环境（proot / rootfs / Java）没装好，重新部署 */
        data object RedeployEnv : Fix {
            override val label = "重新部署 Linux 环境"
        }
    }

    /**
     * 判定结果。
     *
     * @param cause 一句话原因（给用户看的，不要出现 Java 类名）
     * @param evidence 命中的日志片段（已截断、已去掉行首时间戳），用于"凭什么这么判断"
     * @param fixes 可执行的修复动作，按推荐顺序排列
     * @param alsoSeen 另外命中的其它原因（按优先级排列）；空 = 没有别的线索
     */
    data class Verdict(
        val cause: String,
        val evidence: String = "",
        val fixes: List<Fix> = emptyList(),
        val alsoSeen: List<String> = emptyList(),
    )

    // ── 特征串（全部按小写比较） ──

    private val EULA = listOf(
        "you need to agree to the eula",
        "you must agree to the eula",
        "agreeto the eula",
    )

    private val PORT_TAKEN = listOf(
        "address already in use",
        "failed to bind to port",
        "perhaps a server is already running",
        "java.net.bindexception",
        "bind failed",
    )

    private val JAVA_TOO_OLD = listOf(
        "unsupportedclassversionerror",
        "has been compiled by a more recent version",
        "unsupported major.minor version",
        "class file version",
    )

    private val JAVA_TOO_NEW = listOf(
        "java.lang.noclassdeffounderror: java/lang/",
        "unsupported class file major version",
    )

    private val OUT_OF_MEMORY = listOf(
        "outofmemoryerror",
        "java heap space",
        "gc overhead limit exceeded",
        "unable to create new native thread",
        "could not reserve enough space",
        "there is insufficient memory",
    )

    private val MISSING_DEPENDENCY = listOf(
        "missing or unsupported mandatory dependencies",
        "missing mod",
        "incompatible mod set",
        "requires version",
        "mod resolution encountered an error",
        "failed to load mod",
    )

    private val CORRUPT_WORLD = listOf(
        "failed to load world",
        "corrupted",
        "region file",
        "chunk at",
        "level.dat",
        "unable to read world",
    )

    private val BAD_CORE = listOf(
        "could not find or load main class",
        "invalid or corrupt jarfile",
        "noclassdeffounderror: net/minecraft",
        "unable to access jarfile",
        "error: could not find or load main class",
    )

    /** 环境层失败：proot / rootfs / Java 没装好 —— 这是启动器自己的锅，不是服务端的 */
    private val ENV_BROKEN = listOf(
        "proot error",
        "proot: ",
        "exec format error",
        "no such file or directory: /rootfs",
        "linux 环境部署失败",
        "isready=false",
        "java: not found",
        "java: command not found",
    )

    /** 设备内存压力：不是服务端的 OOM，是整机把应用杀了 */
    private val DEVICE_KILLED = listOf(
        "lowmemorykiller",
        "lmkd",
        "killed by signal 9",
        "signal 9 (sigkill)",
    )

    /**
     * 判定优先级：数字越小越优先。
     *
     * 排序原则是**可操作性**，不是"哪个更严重"：
     * - `env_broken` / `port_taken` / `eula` —— 点一下或改一行就好，排最前；
     * - `bad_core` / `java_too_old` —— 重新下载 / 换 Java，几步；
     * - `out_of_memory` —— 加内存可能有效也可能不够（模组包很难猜），排后面；
     * - `corrupt_world` —— 只能从备份恢复，损失最大，放最后确认。
     *
     * 旧实现把 `out_of_memory` 排在 `port_taken` 前面，于是"内存不足 + 端口占用"
     * 的日志里只会建议加内存，而真正卡住的是端口 —— 现在按可操作性重排。
     */
    private val CAUSE_PRIORITY = listOf("env_broken", "port_taken", "eula", "bad_core",
        "java_too_old", "java_too_new", "missing_dependency", "out_of_memory",
        "device_killed", "corrupt_world")

    // ── 扫描参数 ──

    /**
     * 分段扫描的窗口大小（字符）。
     *
     * 取 4000：一次典型的异常堆栈（`Caused by:` 链 + 20 行堆栈）约 2000~3000 字符，
     * 窗口比它大才能保证"特征行"和"上下文"落在同一片里。
     */
    private const val WINDOW = 4_000

    /**
     * 证据行最多往回带几行上下文。
     *
     * 只带前面不带后面：Minecraft 的异常格式是
     * ```
     * java.lang.OutOfMemoryError: Java heap space
     *     at net.minecraft.server...
     * ```
     * 关键信息在**特征行本身及其前一行**（前一行常是 `[Server thread/ERROR]: Encountered an unexpected exception`）。
     */
    private const val CONTEXT_BEFORE = 1

    /** 证据最多保留多少字符（太长在 UI 里显示不下） */
    private const val EVIDENCE_MAX = 240

    /** 单行证据最多多少字符 */
    private const val EVIDENCE_LINE_MAX = 160

    /**
     * 从启动阶段的日志里判定失败原因。
     *
     * @param output 启动后到退出前的完整日志
     * @param memoryMb 当前实例的内存上限（用于给「调大内存」的具体建议值）
     * @return 判定结果；识别不出返回 null（调用方保留原来的通用提示，不硬编原因）
     */
    fun diagnose(output: String, memoryMb: Int = 0): Verdict? {
        if (output.isBlank()) return null

        // 分段扫描：每片独立找特征，命中后在**该片内**取证据。
        // 这样即使真错误在十万字符之前的中段，也能定位到。
        val hits = mutableListOf<Hit>()
        var offset = 0
        while (offset < output.length) {
            val end = (offset + WINDOW).coerceAtMost(output.length)
            val chunk = output.substring(offset, end)
            val lower = chunk.lowercase()
            for ((id, keys) in RULES) {
                if (hits.any { it.id == id }) continue   // 同一原因只记第一次命中
                val key = keys.firstOrNull { it in lower } ?: continue
                hits += Hit(id, key, evidence(chunk, key))
            }
            // 窗口之间重叠一点：避免特征串正好被切片边界劈开
            if (end >= output.length) break
            offset = end - BOUNDARY_OVERLAP
        }

        if (hits.isEmpty()) return null

        val ordered = hits.sortedBy { CAUSE_PRIORITY.indexOf(it.id).let { i -> if (i < 0) 999 else i } }
        val best = ordered.first()
        return Verdict(
            cause = CAUSE_TEXT.getValue(best.id),
            evidence = best.evidence,
            fixes = fixesFor(best.id, memoryMb),
            alsoSeen = ordered.drop(1).mapNotNull { CAUSE_TEXT[it.id] },
        )
    }

    /**
     * cause id → 给用户看的一句话原因。
     *
     * ## 文案必须和体检对齐
     * [ServerPreflightCheck] 是**事前**、这里是**事后**，用户会先后看到两处结论。
     * 同一个问题在两处用不同说法（"端口和其它实例冲突" vs "端口被占用"、
     * "内存上限太低" vs "内存不足（堆溢出）"）会让人以为是两回事，
     * 白白多排查一轮。这里统一成同一套术语。
     */
    private val CAUSE_TEXT: Map<String, String> = mapOf(
        "env_broken" to "Linux 环境没装好（proot / Java 缺失）",
        "port_taken" to "端口被占用",
        "eula" to "还没同意 Minecraft EULA",
        "bad_core" to "服务端核心损坏或主类不对",
        "java_too_old" to "Java 版本太低，跑不了这个核心",
        "java_too_new" to "Java 版本太高，这个核心跑不了",
        "missing_dependency" to "模组依赖缺失或版本不兼容",
        "out_of_memory" to "内存上限太低（堆溢出）",
        "device_killed" to "内存上限太高，被系统强制回收",
        "corrupt_world" to "世界存档损坏",
    )

    /** 窗口重叠量：保证跨边界的关键词不会被漏掉 */
    private const val BOUNDARY_OVERLAP = 200

    /** 一次命中：原因 id + 命中的特征串 + 证据片段 */
    private data class Hit(val id: String, val key: String, val evidence: String)

    /**
     * 规则表：(id, 特征串)。顺序不重要（[CAUSE_PRIORITY] 才决定优先级），
     * 集中在一处便于核对；原因文案见 [CAUSE_TEXT]。
     */
    private val RULES: List<Pair<String, List<String>>> = listOf(
        "env_broken" to ENV_BROKEN,
        "port_taken" to PORT_TAKEN,
        "eula" to EULA,
        "bad_core" to BAD_CORE,
        "java_too_old" to JAVA_TOO_OLD,
        "java_too_new" to JAVA_TOO_NEW,
        "missing_dependency" to MISSING_DEPENDENCY,
        "out_of_memory" to OUT_OF_MEMORY,
        "device_killed" to DEVICE_KILLED,
        "corrupt_world" to CORRUPT_WORLD,
    )

    /** 每个原因对应的修复动作（按推荐顺序） */
    private fun fixesFor(id: String, memoryMb: Int): List<Fix> = when (id) {
        "env_broken" -> listOf(Fix.RedeployEnv)
        "port_taken" -> listOf(Fix.ChangePort)
        "eula" -> listOf(Fix.AcceptEula)
        "bad_core" -> listOf(Fix.RedownloadCore)
        // 日志里没说要求多少，给不出精确目标 —— 让用户自己选
        "java_too_old" -> listOf(Fix.ChangeJava(null))
        "java_too_new" -> listOf(Fix.ChangeJava(null))
        "missing_dependency" -> listOf(Fix.CheckAddons)
        // 内存不足：先给"调大"，但如果当前值已经很大（>=4GB），
        // 真正的问题多半是模组包超出手机能力 —— 这时候调大只会让 OOM killer 更早动手
        "out_of_memory" ->
            if (memoryMb >= 4096) listOf(Fix.CheckAddons, Fix.LowerMemory)
            else listOf(Fix.RaiseMemory(suggestMemory(memoryMb)))
        "device_killed" -> listOf(Fix.LowerMemory, Fix.CheckAddons)
        "corrupt_world" -> listOf(Fix.RestoreBackup)
        else -> emptyList()
    }

    /**
     * 内存建议值：当前值的 1.5 倍、按 1GB 对齐，且不超过 [MAX_SUGGEST_MB]。
     *
     * 不直接给 MAX（8GB）：手机内存有限，一步到顶会让 OOM killer 直接杀掉整个应用，
     * 表现为"服没起来，启动器也没了"。
     */
    fun suggestMemory(currentMb: Int): Int {
        val base = if (currentMb <= 0) 1024 else currentMb
        // 1.5 倍用整数运算：`(base * 1.5 / 1024).toInt() * 1024` 会把 1024 算回 1024
        // （1536/1024 = 1.5 → toInt() = 1 → 1024），建议值等于当前值 == 没建议。
        // base * 3 / 2 天然落在 256MB 的倍数上（1024→1536、2048→3072），无需再对齐。
        val next = base * 3 / 2
        return next.coerceIn(MIN_SUGGEST_MB, MAX_SUGGEST_MB)
    }

    /** 内存建议下限：1GB —— 比这更低的服务端基本跑不起来 */
    private const val MIN_SUGGEST_MB = 1024

    /** 内存建议上限：8GB —— 与 MemoryLimits.MAX_MB 一致，再高手机扛不住 */
    private const val MAX_SUGGEST_MB = 8192

    /**
     * 取命中特征所在的那一行（含紧邻的前 [CONTEXT_BEFORE] 行）作为证据。
     *
     * 找不到就返回空串 —— 宁可没有证据，也不要编一行出来。
     */
    private fun evidence(chunk: String, key: String): String {
        val lines = chunk.lines()
        val idx = lines.indexOfFirst { key in it.lowercase() }
        if (idx < 0) return ""
        val from = (idx - CONTEXT_BEFORE).coerceAtLeast(0)
        val picked = lines.subList(from, idx + 1)
            .mapIndexed { i, raw ->
                // 命中行要**围绕特征串**截取，而不是从行首截 ——
                // 否则一行 36k 的日志里 key 在 30000 字符处，从头截 160 字符
                // 拿到的是一堆无关内容，证据等于没有。
                if (i == idx - from) clipAround(raw, key) else cleanLine(raw)
            }
            // 上下文行里可能有一行超长的"非日志"内容（某个核心把整本 JSON
            // 打成一行几万字符）。带进证据会挤掉真正的错误行，所以超长的
            // 非命中行直接丢掉。
            .filterIndexed { i, line ->
                line.isNotEmpty() && (i == idx - from || line.length <= EVIDENCE_LINE_MAX)
            }
        var text = picked.joinToString("\n")
        if (text.length > EVIDENCE_MAX) text = text.take(EVIDENCE_MAX - 1) + "…"
        return text
    }

    /** 去掉常见的日志前缀与 ANSI 颜色码 */
    private fun cleanLine(line: String): String {
        val cleaned = line.trim()
            // ANSI 颜色（有些核心/包装脚本会输出）
            .replace(Regex("""\u001B\[[;\d]*[A-Za-z]"""), "")
            // `[12:00:00] [Server thread/ERROR]: ` / `[12:00:00] `
            .replace(Regex("""^\[\d{2}:\d{2}:\d{2}]\s*"""), "")
            .replace(Regex("""^\[[^\]]*/[A-Z]+]:\s*"""), "")
            .trim()
        return if (cleaned.length <= EVIDENCE_LINE_MAX) cleaned
        else cleaned.take(EVIDENCE_LINE_MAX - 1) + "…"
    }

    /**
     * 围绕特征串截取一行，而不是从行首截。
     *
     * 一行可能有几万字符（有的核心把整个配置/JSON 打成一行），特征串可能在
     * 很远的地方。从行首 `take(n)` 拿到的全是前缀噪声，证据就失去意义了。
     */
    private fun clipAround(raw: String, key: String): String {
        val cleaned = raw.trim()
            .replace(Regex("""\u001B\[[;\d]*[A-Za-z]"""), "")
            .replace(Regex("""^\[\d{2}:\d{2}:\d{2}]\s*"""), "")
            .replace(Regex("""^\[[^\]]*/[A-Z]+]:\s*"""), "")
            .trim()
        if (cleaned.length <= EVIDENCE_LINE_MAX) return cleaned
        val at = cleaned.lowercase().indexOf(key)
        if (at < 0) return cleaned.take(EVIDENCE_LINE_MAX - 1) + "…"
        // 往前留一点上下文，但要保证特征串本身完整落在窗口内
        val lead = 40
        val start = (at - lead).coerceAtLeast(0)
        val end = (start + EVIDENCE_LINE_MAX - 1).coerceAtMost(cleaned.length)
        val body = cleaned.substring(start, end)
        return (if (start > 0) "…" else "") + body.trim() +
            (if (end < cleaned.length) "…" else "")
    }
}
