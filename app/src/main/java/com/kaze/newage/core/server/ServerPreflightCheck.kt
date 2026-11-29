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
        if (s.freeDiskBytes in 1 until WORLD_ESTIMATE_BYTES) {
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

    /** 找第一个没被占用的端口（25565 起，跳过 [used]） */
    fun firstFreePort(used: Set<Int>, start: Int = 25565): Int {
        var p = start.coerceIn(1024, 65535)
        while (p in used && p < 65535) p++
        return p
    }
}