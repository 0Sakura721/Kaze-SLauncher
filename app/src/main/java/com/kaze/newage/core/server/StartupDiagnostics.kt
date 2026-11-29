package com.kaze.newage.core.server

/**
 * 服务端**启动失败**的原因归类与修复建议。
 *
 * ## 为什么要做
 * 现在启动失败只打一句「进程 30 秒内退出（环境或配置问题）」——
 * 用户完全不知道是哪出了问题，只能把日志贴出来问。
 * 而实际能让服务端 30 秒内退出的原因**就那么几种**，而且每一种都有**特征明确的日志**。
 *
 * 这个模块把日志归类成具体原因，并给出**可执行的修复动作**（见 [Fix]），
 * 界面据此直接给按钮，不用用户自己翻日志找。
 *
 * ## 与 ForgeInstallDiagnostics 的关系
 * 那个只管 Forge/NeoForge **安装器**的失败（TLS/DNS/超时）；
 * 这里管**服务端启动**本身。两者共用同一套"识别 → 归因 → 给建议"的思路，
 * 但输入和结论完全不同，所以分开。
 *
 * ## 设计约束
 * 纯函数：输入日志文本（+ 实例的已知参数），输出判定结果。
 * 不读文件、不联网、不碰 Android API —— 这样能被单测完整覆盖。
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
            override val label = "更换 Java 版本"
        }

        /** 调大内存上限（[suggestMb] 是建议值） */
        data class RaiseMemory(val suggestMb: Int) : Fix {
            override val label = "调大内存上限"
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
    }

    /**
     * 判定结果。
     *
     * @param cause 一句话原因（给用户看的，不要出现 Java 类名）
     * @param evidence 命中的日志片段（已截断、已去掉行首时间戳），用于"凭什么这么判断"
     * @param fixes 可执行的修复动作，按推荐顺序排列
     */
    data class Verdict(
        val cause: String,
        val evidence: String = "",
        val fixes: List<Fix> = emptyList(),
    )

    // ── 特征串（全部按小写比较） ──

    private val EULA = listOf(
        "you need to agree to the eula",
        "eula.txt",
    )

    private val PORT_TAKEN = listOf(
        "address already in use",
        "failed to bind to port",
        "perhaps a server is already running",
        "java.net.bindexception",
    )

    private val JAVA_TOO_OLD = listOf(
        "unsupportedclassversionerror",
        "has been compiled by a more recent version",
        "unsupported major.minor version",
    )

    private val OUT_OF_MEMORY = listOf(
        "outofmemoryerror",
        "java heap space",
        "gc overhead limit exceeded",
        "unable to create new native thread",
    )

    private val MISSING_DEPENDENCY = listOf(
        "missing or unsupported mandatory dependencies",
        "missing mod",
        "mod file",
        "incompatible mod set",
        "requires version",
    )

    private val CORRUPT_WORLD = listOf(
        "failed to load world",
        "corrupted",
        "region file",
        "chunk at",
        "level.dat",
    )

    private val BAD_CORE = listOf(
        "could not find or load main class",
        "invalid or corrupt jarfile",
        "error: could not find or load main class",
        "noclassdeffounderror: net/minecraft",
        "unable to access jarfile",
    )

    /**
     * 从启动阶段的日志里判定失败原因。
     *
     * @param output 启动后到退出前的日志（**尾部**更重要：真错误通常在最后）
     * @param memoryMb 当前实例的内存上限（用于给「调大内存」的具体建议值）
     * @return 判定结果；识别不出返回 null（调用方保留原来的通用提示，不硬编原因）
     */
    fun diagnose(output: String, memoryMb: Int = 0): Verdict? {
        if (output.isBlank()) return null
        // 只看尾部：启动失败的真错误一定在最后；头部是 JVM 横幅与 mod 加载列表
        val tail = if (output.length <= 8_000) output else output.takeLast(8_000)
        val lower = tail.lowercase()

        fun hit(keys: List<String>): String? =
            keys.firstOrNull { it in lower }?.let { key -> evidenceLine(tail, key) }

        // 顺序有讲究：越具体的越先匹配
        hit(BAD_CORE)?.let {
            return Verdict(
                cause = "服务端核心损坏或主类不对",
                evidence = it,
                fixes = listOf(Fix.RedownloadCore),
            )
        }
        hit(JAVA_TOO_OLD)?.let {
            return Verdict(
                cause = "Java 版本太低，跑不了这个核心",
                evidence = it,
                fixes = listOf(Fix.ChangeJava(null)),
            )
        }
        hit(OUT_OF_MEMORY)?.let {
            return Verdict(
                cause = "内存不足（堆溢出）",
                evidence = it,
                fixes = listOf(Fix.RaiseMemory(suggestMemory(memoryMb))),
            )
        }
        hit(PORT_TAKEN)?.let {
            return Verdict(
                cause = "端口被占用",
                evidence = it,
                fixes = listOf(Fix.ChangePort),
            )
        }
        hit(EULA)?.let {
            return Verdict(
                cause = "还没同意 Minecraft EULA",
                evidence = it,
                fixes = listOf(Fix.AcceptEula),
            )
        }
        hit(MISSING_DEPENDENCY)?.let {
            return Verdict(
                cause = "模组依赖缺失或版本不兼容",
                evidence = it,
                fixes = listOf(Fix.CheckAddons),
            )
        }
        hit(CORRUPT_WORLD)?.let {
            return Verdict(
                cause = "世界存档损坏",
                evidence = it,
                fixes = listOf(Fix.RestoreBackup),
            )
        }
        return null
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
     * 取命中特征所在的那一行作为证据（去掉行首时间戳，截断到 120 字符）。
     * 找不到就返回空串 —— 宁可没有证据，也不要编一行出来。
     */
    private fun evidenceLine(text: String, key: String): String {
        val line = text.lineSequence()
            .firstOrNull { key in it.lowercase() }
            ?: return ""
        // 去掉常见的日志前缀：`[12:00:00] [Server thread/ERROR]: ` / `[12:00:00] `
        val cleaned = line.trim()
            .replace(Regex("""^\[\d{2}:\d{2}:\d{2}]\s*"""), "")
            .replace(Regex("""^\[[^\]]*/[A-Z]+]:\s*"""), "")
            .trim()
        return if (cleaned.length <= 120) cleaned else cleaned.take(117) + "…"
    }
}