package com.kaze.newage.core.server

import com.kaze.newage.data.model.CoreType
import com.kaze.newage.data.model.JavaVersionInference

/**
 * 启动**前**体检：在真正拉起进程之前，把能提前发现的问题都说出来。
 *
 * ## 与 StartupDiagnostics 的分工
 * - 这里是**预防**：启动前就告诉用户"这样起不来"，并给一键修复；
 * - [StartupDiagnostics] 是**事后**：已经起不来，从日志倒推原因。
 *
 * 两者覆盖的是不同阶段，所以不合并 —— 但两者的 `Fix` 种类是对齐的
 * （换 Java / 调内存 / 换端口 / 同意 EULA / 重新下载核心）。
 *
 * ## 为什么值得做
 * 用户点了「启动」才失败，要等 30 秒、翻日志、再来一遍。而下面这些问题
 * **在启动前就完全确定**：
 * - Java 主版本和核心要求不匹配（`UnsupportedClassVersionError` 是必然的）；
 * - 内存低于最小可用值（`OutOfMemoryError` 是必然的）；
 * - 端口和其它实例撞了（`Address already in use` 是必然的）；
 * - `eula.txt` 没接受（服务端必退）；
 * - 核心 jar 缺失或明显不完整；
 * - 磁盘空间不够放下一个世界。
 *
 * ## 设计
 * [Snapshot] 是一次体检的全部输入（都是普通值，不含 File/Context），
 * 所以 [check] 是纯函数，能被单测完整覆盖；读文件、查端口由调用方做。
 */
object ServerPreflightCheck {

    /** 体检输入快照 —— 刻意只用普通值，便于单测构造 */
    data class Snapshot(
        val coreType: CoreType = CoreType.VANILLA,
        val mcVersion: String = "",
        /** 实例当前配置的 Java 主版本 */
        val javaMajor: Int = 17,
        /** 实例当前配置的内存上限（MB） */
        val memoryMb: Int = 1024,
        /** 实例当前配置的端口 */
        val port: Int = 25565,
        /** **其它**实例正在用的端口（不含本实例） */
        val otherPorts: Set<Int> = emptySet(),
        /** `eula.txt` 是否已写 `eula=true`；null = 文件不存在或读不到 */
        val eulaAccepted: Boolean? = null,
        /** 核心 jar 是否存在 */
        val coreJarExists: Boolean = true,
        /** 核心 jar 字节数（0 = 空文件） */
        val coreJarBytes: Long = 0,
        /** 实例目录可用空间（字节）；0 = 未知，不检查 */
        val freeDiskBytes: Long = 0,
        /**
         * 核心 jar 的头 4 字节（大端）是否像 ZIP。
         *
         * jar 就是 ZIP，头部必须是 `50 4B 03 04`（`PK\x03\x04`）或空档案的
         * `50 4B 05 06`。镜像返回 HTML 错误页时，文件常有几十 KB —— 用字节数
         * 判断不出来，只能看魔数。null = 未知（读不到），不判。
         */
        val coreJarLooksLikeZip: Boolean? = null,
        /**
         * 端口是否已被**本机其它进程**占用（不是本应用的实例）。
         *
         * 旧实现只比对「本应用其它实例的端口」，于是手机上有别的服务
         * （或上一次启动残留的服务端进程）占着 25565 时，体检完全看不出来，
         * 用户点了启动、等 30 秒、看日志才发现 `Address already in use`。
         */
        val portUsedBySystem: Boolean = false,
        /**
         * 实例目录是否已经不存在。
         *
         * `instances.json` 存的是绝对路径。清除数据、换存储位置、目录被删之后，
         * 记录还在、列表里也看得见，但一启动就失败 —— 用户只能靠"清除数据"自救。
         * 这是**最先该报**的一项：后面所有检查（jar / eula / 端口）在这个目录里
         * 都无从谈起。
         */
        val dirMissing: Boolean = false,
    )

    /** 问题严重度：BLOCKER 一定起不来；WARN 能起来但很可能出问题 */
    enum class Severity { BLOCKER, WARN }

    /**
     * 一条体检结果。
     *
     * @param id 稳定标识（UI 做 dismissed 记录用，不要本地化）
     * @param title 一句话问题
     * @param detail 为什么 / 具体数值
     * @param fix 一键修复动作（可空：有些只能人工处理）
     */
    data class Issue(
        val id: String,
        val severity: Severity,
        val title: String,
        val detail: String = "",
        val fix: Fix? = null,
    )

    /** 修复动作。与 [StartupDiagnostics.Fix] 对齐，但这里的值是**已确定**的（不是建议） */
    sealed interface Fix {
        /** 把 Java 主版本改成 [major] */
        data class SetJava(val major: Int) : Fix

        /** 把内存改成 [mb] */
        data class SetMemory(val mb: Int) : Fix

        /** 把端口改成 [port] */
        data class SetPort(val port: Int) : Fix

        /** 写 `eula=true` */
        data object WriteEula : Fix

        /** 重新下载核心 */
        data object RedownloadCore : Fix
    }

    /** 服务端能跑起来的最小内存（MB）：低于这个值原版 1.20 也起不来 */
    const val MIN_RUNNABLE_MEMORY_MB = 512

    /**
     * 合法端口区间。
     *
     * 1024 以下需要特权（非 root 应用绑不上），65535 以上不存在。
     * 抽成常量而不是在各处写字面量：体检、端口探测、修复建议都要用同一套边界，
     * 否则会出现"体检说端口合法、探测却跳过"这类不一致。
     */
    const val MIN_PORT = 1024
    const val MAX_PORT = 65535

    /**
     * 世界的保守体积估计（字节），用于磁盘空间检查。
     *
     * 取 500MB：小型生存服跑一周后的常见体积。宁可提前警告，
     * 也不要让用户在世界写到一半时遇到 `No space left on device`
     * —— 那种失败会把世界写坏，而不只是启动失败。
     */
    private const val WORLD_ESTIMATE_BYTES = 500L * 1024 * 1024

    /**
     * 执行体检。
     *
     * @return 问题列表，按严重度排序（BLOCKER 在前）；空列表 = 没发现问题
     */
    fun check(s: Snapshot): List<Issue> {
        val out = mutableListOf<Issue>()

        // ── 0. 实例目录 ──
        // 必须是第一项：目录都没了，后面 jar / eula / 端口全都无从谈起。
        // 而且这是**唯一一种"用户以为只是点不动"的故障** —— 记录还在列表里，
        // 看起来一切正常，一点启动就失败（旧版连失败都看不见）。
        if (s.dirMissing) {
            out += Issue(
                id = "dir_missing",
                severity = Severity.BLOCKER,
                title = "实例目录已丢失",
                detail = "记录还在，但它指向的文件夹已经不在了（清除数据 / 换过存储位置 / 被删除）",
                fix = null,   // 没有能一键修的动作：要么重建，要么在设置里重新选目录
            )
            // 目录都没有，后续检查全是噪音 —— 直接返回这一条
            return out
        }

        // ── 1. 核心 jar ──
        if (!s.coreJarExists) {
            out += Issue(
                id = "core_missing",
                severity = Severity.BLOCKER,
                title = "找不到服务端核心 jar",
                detail = "实例目录里没有可启动的 jar",
                fix = Fix.RedownloadCore,
            )
        } else if (s.coreJarBytes in 1 until MIN_CORE_JAR_BYTES) {
            // until（不含上界）：正好 64KB 是合法的"最小核心"，不该被判为不完整
            // 空文件/几百字节的"jar"几乎都是下载失败留下的错误页
            out += Issue(
                id = "core_too_small",
                severity = Severity.BLOCKER,
                title = "服务端核心 jar 不完整",
                detail = "只有 ${s.coreJarBytes} 字节，正常核心至少 64KB",
                fix = Fix.RedownloadCore,
            )
        } else if (s.coreJarLooksLikeZip == false) {
            // 字节数够大但魔数不对：镜像返回的 HTML 错误页常有几十 KB
            // （"文件不存在"、"服务维护中"都被包成 200），光看大小漏判
            out += Issue(
                id = "core_not_zip",
                severity = Severity.BLOCKER,
                title = "核心文件不是有效的 jar",
                detail = "${s.coreJarBytes / 1024} KB，但文件头不像 ZIP —— 多半下到了网页而不是核心",
                fix = Fix.RedownloadCore,
            )
        }

        // ── 2. Java 主版本 ──
        // 自定义 jar 无法推断要求，跳过这一项（不能假定它要 17）
        if (s.coreType != CoreType.CUSTOM && s.mcVersion.isNotBlank()) {
            val required = JavaVersionInference.infer(s.mcVersion)
            if (required > 0 && s.javaMajor < required) {
                out += Issue(
                    id = "java_too_old",
                    severity = Severity.BLOCKER,
                    title = "Java 版本不够",
                    detail = "${mcVersionText(s.mcVersion)} 需要 Java $required，当前配置的是 Java ${s.javaMajor}",
                    fix = Fix.SetJava(required),
                )
            }
        }

        // ── 3. 内存 ──
        if (s.memoryMb < MIN_RUNNABLE_MEMORY_MB) {
            out += Issue(
                id = "memory_too_low",
                severity = Severity.BLOCKER,
                title = "内存上限太低",
                detail = "当前 ${s.memoryMb} MB，低于可运行下限 $MIN_RUNNABLE_MEMORY_MB MB",
                fix = Fix.SetMemory(MIN_RUNNABLE_MEMORY_MB),
            )
        } else if (s.memoryMb < recommendMemory(s.mcVersion, s.coreType)) {
            out += Issue(
                id = "memory_below_recommend",
                severity = Severity.WARN,
                title = "内存偏紧，可能频繁卡顿",
                detail = "当前 ${s.memoryMb} MB，同类配置建议 ${recommendMemory(s.mcVersion, s.coreType)} MB 起",
                fix = Fix.SetMemory(recommendMemory(s.mcVersion, s.coreType)),
            )
        }

        // ── 4. 端口 ──
        if (s.port !in 1024..65535) {
            out += Issue(
                id = "port_invalid",
                severity = Severity.BLOCKER,
                title = "端口号不合法",
                detail = "当前 ${s.port}；应取 1024~65535（1024 以下需要 root）",
                fix = null,
            )
        } else if (s.port in s.otherPorts) {
            out += Issue(
                id = "port_taken_by_other",
                severity = Severity.BLOCKER,
                title = "端口和其它实例冲突",
                detail = "端口 ${s.port} 已被另一个实例占用",
                fix = Fix.SetPort(firstFreePort(s.otherPorts)),
            )
        } else if (s.portUsedBySystem) {
            // 和本应用无关的占用：上次崩掉残留的服务端进程、别的 App、
            // 系统服务。旧实现完全看不到这一类，用户只能等 30 秒后从日志里发现。
            out += Issue(
                id = "port_used_by_system",
                severity = Severity.BLOCKER,
                title = "端口已被本机其它程序占用",
                detail = "端口 ${s.port} 正被占用（可能是上次没退干净的服务端）",
                fix = Fix.SetPort(firstFreePort(s.otherPorts + s.port)),
            )
        }

        // ── 5. EULA ──
        if (s.eulaAccepted == false) {
            out += Issue(
                id = "eula_not_accepted",
                severity = Severity.BLOCKER,
                title = "还没同意 Minecraft EULA",
                detail = "服务端启动后会立刻退出",
                fix = Fix.WriteEula,
            )
        } else if (s.eulaAccepted == null) {
            out += Issue(
                id = "eula_unknown",
                severity = Severity.WARN,
                title = "读不到 eula.txt",
                detail = "首次启动会自动生成，届时需要同意",
                fix = Fix.WriteEula,
            )
        }

        // ── 6. 磁盘 ──
        // 分两档：连世界的最小增量（50MB）都不够是 BLOCKER —— 一定会写坏世界；
        // 不够放下一个完整世界（500MB）只是 WARN —— 能起来，但跑一阵会满。
        if (s.freeDiskBytes in 1 until MIN_DISK_BYTES) {
            out += Issue(
                id = "disk_critical",
                severity = Severity.BLOCKER,
                title = "磁盘空间严重不足",
                detail = "只剩 ${s.freeDiskBytes / 1024 / 1024} MB，服务端一写世界就会失败",
                fix = null,
            )
        } else if (s.freeDiskBytes in MIN_DISK_BYTES until WORLD_ESTIMATE_BYTES) {
            out += Issue(
                id = "disk_low",
                severity = Severity.WARN,
                title = "磁盘空间可能不够",
                detail = "可用 ${s.freeDiskBytes / 1024 / 1024} MB，一个世界约需 ${WORLD_ESTIMATE_BYTES / 1024 / 1024} MB",
                fix = null,
            )
        }

        return out.sortedBy { it.severity.ordinal }
    }

    /** 是否有阻塞级问题（调用方据此决定要不要拦下启动） */
    fun hasBlocker(issues: List<Issue>): Boolean = issues.any { it.severity == Severity.BLOCKER }

    /**
     * 同类配置的建议内存。
     *
     * 模组服（Forge/NeoForge/Fabric）比插件服吃内存得多：原版 1.20 裸服 1GB 够，
     * 而 100 个模组的包经常要 4GB 起。这里给的是**起步值**，不是最优值。
     */
    fun recommendMemory(mcVersion: String, coreType: CoreType): Int {
        val base = when {
            coreType == CoreType.FABRIC || coreType == CoreType.FORGE ||
                coreType == CoreType.NEOFORGE -> 2048
            coreType == CoreType.CUSTOM -> 2048
            else -> 1024
        }
        // 1.20.5+ 的原版服务端内存占用明显高于 1.12 时代
        val modern = Regex("""(?:^|\.)(\d+)""").find(mcVersion)?.groupValues?.get(1)?.toIntOrNull()
        return when {
            modern != null && modern >= 20 -> base + 1024
            modern != null && modern >= 17 -> base
            else -> base
        }
    }

    private fun mcVersionText(v: String) = if (v.isBlank()) "该核心" else "MC $v"

    /** 512MB 这个下限：低于它连原版 1.20 的堆都建不起来 */
    private const val MIN_CORE_JAR_BYTES = 64L * 1024L

    /**
     * 磁盘"严重不足"的界限：50MB。
     *
     * 到这个程度服务端连 `world/level.dat` 都写不下去，写一半失败会把世界写坏 ——
     * 那是不可逆的损坏，所以判 BLOCKER 而不是 WARN。
     */
    private const val MIN_DISK_BYTES = 50L * 1024 * 1024

    /**
     * 判断一个 `BindException` 的文案是否真的是"地址已被使用"。
     *
     * 不靠完整匹配：不同 Android 版本的文案不同
     * （`Address already in use` / `bind failed: EADDRINUSE`），只认关键片段。
     * 拿不到文案时按**是**处理 —— `BindException` 在 Android 上绝大多数就是地址冲突。
     *
     * 为什么需要区分：`bind()` 失败也可能是权限（端口 <1024、SELinux 策略）
     * 或句柄耗尽。那些情况判成"端口被占用"会让用户照着改端口，
     * 改完还是同样的错 —— 比不报还糟。
     */
    fun isAddressInUse(message: String?): Boolean {
        if (message == null) return true
        val lower = message.lowercase()
        return "already in use" in lower || "eaddrinuse" in lower
    }

    /**
     * 判断文件头是否是 ZIP（jar 的本质）。
     *
     * 只接受两种合法头：
     * - `50 4B 03 04` —— 有内容的 ZIP
     * - `50 4B 05 06` —— 空档案（合法但没意义，仍算 ZIP）
     *
     * 不认 `50 4B 07 08`（分卷）与 `50 4B 01 02`（中央目录），那些出现在
     * 文件开头说明文件被截断或拼接错误。
     *
     * @param head 文件开头的几个字节（至少 4 个）
     */
    fun looksLikeZip(head: ByteArray): Boolean {
        if (head.size < 4) return false
        if (head[0] != 0x50.toByte() || head[1] != 0x4B.toByte()) return false
        return (head[2] == 0x03.toByte() && head[3] == 0x04.toByte()) ||
            (head[2] == 0x05.toByte() && head[3] == 0x06.toByte())
    }

    /** 找第一个没被占用的端口（25565 起，跳过 [used]） */
    fun firstFreePort(used: Set<Int>, start: Int = 25565): Int {
        var p = start.coerceIn(1024, 65535)
        while (p in used && p < 65535) p++
        return p
    }
}