package com.kaze.newage.data.model

import java.io.File

/**
 * 游戏版本类型（照搬 FCL/HMCL 体系，来源：Mojang version_manifest_v2.json 的 type 字段）。
 */
enum class VersionType(val displayName: String) {
    RELEASE("正式版"),
    SNAPSHOT("快照版"),
    OLD_BETA("远古测试版"),
    OLD_ALPHA("远古预览版"),
}

/** 游戏版本条目（带类型分类）。
 *  实现 Serializable 以便进 Bundle：向导里"选中的版本"用 rememberSaveable 持有，
 *  转屏/进程回收后不再退回阶段②重新选版本（字段全是 String/enum/Boolean，序列化安全）。 */
data class GameVersion(
    val id: String,
    val type: VersionType = VersionType.RELEASE,
    val stable: Boolean = true,
) : java.io.Serializable {
    val isRelease: Boolean get() = type == VersionType.RELEASE
}

/**
 * 核心类型分类（FCL 式分组：官方 / 性能优化 / 模组加载）。
 */
enum class CoreCategory(val displayName: String) {
    OFFICIAL("官方核心"),
    OPTIMIZED("性能优化"),
    MODDED("模组加载"),
    IMPORT("导入"),
}

/** 服务端核心类型 */
enum class CoreType(val displayName: String, val category: CoreCategory) {
    VANILLA("原版 Vanilla", CoreCategory.OFFICIAL),
    PAPER("Paper", CoreCategory.OPTIMIZED),
    PURPUR("Purpur", CoreCategory.OPTIMIZED),
    SPIGOT("Spigot", CoreCategory.OPTIMIZED),
    FABRIC("Fabric", CoreCategory.MODDED),
    FORGE("Forge", CoreCategory.MODDED),
    NEOFORGE("NeoForge", CoreCategory.MODDED),
    CUSTOM("导入 jar", CoreCategory.IMPORT),
}

/** 服务端实例 */
data class ServerInstance(
    val id: String = java.util.UUID.randomUUID().toString(),
    val name: String,
    val coreType: CoreType = CoreType.CUSTOM,
    val mcVersion: String = "",
    val javaMajor: Int = 17,
    val memoryMb: Int = 1024,
    val nogui: Boolean = true,
    val autoRestart: Boolean = false,
    val maxRestarts: Int = 3,
    val dir: File,          // 实例目录（server.jar 所在）
    val extraJvmArgs: String = "",  // 用户自定义 JVM 附加参数（空格分隔；启动时拼进 java 命令行）
    val pinned: Boolean = false,    // 置顶：服务端列表排在最前
    val autoBackup: Boolean = false, // 停服时自动备份世界（auto_ 前缀，保留最近 5 份）
    /**
     * 当前核心的构建 id（Paper 的 build 号 / Fabric 的 loader 版本）；空 = 未知（旧实例）。
     * 「检查核心更新」靠它判断是否落后（见 com.kaze.newage.core.server.CoreUpdate）。
     */
    val coreBuild: String = "",
    /**
     * 建实例时用的下载地址。用于**没有构建列表**的核心（Purpur/Spigot/Vanilla/Forge/NeoForge）
     * 的更新判定 —— 这些核心的地址里带版本号，地址变了就说明上游发了新包。
     */
    val coreDownloadUrl: String = "",
    /**
     * 是否是**基岩版**服务端（PowerNukkitX）。
     *
     * 刻意不做成 [CoreType] 的一员：基岩版与 Java 版在端口、协议、插件形态上全都不同，
     * 硬塞进同一个枚举会让"Java 版核心更新/Java 版本推断/模组加载器"这些逻辑到处长分支。
     * 它本质上就是一个"用 Java 跑的第三方 jar"，所以复用 CUSTOM 的启动路径，
     * 只用一个标记位让界面/内容中心知道"该显示基岩版的东西"。
     */
    val bedrock: Boolean = false,
) {
    /**
     * 实例目录是否已经不存在。
     *
     * 为什么需要单独的标记：`instances.json` 里存的是**绝对路径**。应用被
     * 「清除数据」、用户换过存储位置、或目录被文件管理器删掉之后，记录还在、
     * 列表里也看得见，但一启动就失败 —— 而旧版这条路径没有兜底，异常逃出
     * 协程后界面毫无反应，用户只能靠"清除数据"自救。
     *
     * 有了这个属性，界面可以在列表上直接标出「目录已丢失」，
     * 启动时也能给出可操作的提示，而不是等一个看不懂的堆栈。
     */
    val dirMissing: Boolean get() = !dir.exists()

    /** 实例目录下的 jar 文件 */
    val jarFile: File
        get() = dir.listFiles()
            ?.firstOrNull { it.isFile && it.name.endsWith(".jar") && !it.name.contains("installer", true) }
            ?: File(dir, "server.jar")

    val eulaFile: File get() = File(dir, "eula.txt")

    /**
     * Forge / NeoForge 下载到的是 `*-installer.jar`——它**不是**可直接运行的服务端，
     * 必须先执行 `java -jar <installer> --installServer` 生成 libraries/ 与启动入口。
     */
    val installerJar: File?
        get() = dir.listFiles()?.firstOrNull {
            it.isFile && it.name.endsWith(".jar", ignoreCase = true) &&
                it.name.contains("installer", ignoreCase = true)
        }

    /** 安装成功标记（只有 installer 退出码为 0 时才写） */
    val forgeMarker: File get() = File(dir, ".forge-installed")

    /**
     * 现代 Forge(1.17+) / NeoForge 安装后生成 `libraries/.../unix_args.txt`：
     * 里面是 main class 与 classpath，用 Java 的 `@argfile` 语法启动。
     */
    fun forgeArgsFile(): File? {
        val libs = File(dir, "libraries")
        if (!libs.isDirectory) return null
        return libs.walkTopDown().maxDepth(8)
            .firstOrNull { it.isFile && it.name == "unix_args.txt" }
    }

    /** 旧版 Forge（≤1.16.5）安装后生成的可直接 `-jar` 的启动器 */
    fun legacyForgeJar(): File? =
        dir.listFiles()?.firstOrNull {
            it.isFile && it.name.startsWith("forge-") &&
                it.name.endsWith(".jar", ignoreCase = true) &&
                !it.name.contains("installer", ignoreCase = true)
        }

    /**
     * Forge/NeoForge 是否**安装完成**。
     *
     * 不能只看"有没有 unix_args.txt"：安装器是**先**解压主 jar、写出 `unix_args.txt`
     * 与启动入口，**后**才下载那 60 多个依赖库的。中途失败（断网、DNS 不通、用户取消）
     * 会留下一个"看着装好了、库却不全"的目录；此时启动会看到 Forge bootstrap 列出一长串
     * `Missing required library`，然后 `IllegalStateException: Missing required libraries!`（exit=1）。
     * 更糟的是它会被判定成"已安装"，之后每次启动都跳过安装，**永远修不回来**（真机实锤）。
     *
     * 所以以**安装成功标记**为准（只有 installer 退出码为 0 时才写）。
     * installer 本身是幂等的：已有的文件复用、缺的补下，重跑不会重复下载几十 MB。
     */
    fun forgeInstalled(): Boolean =
        forgeMarker.isFile && (forgeArgsFile() != null || legacyForgeJar() != null)

    /** 有启动入口、但没有安装成功标记 = 上次安装中断过 */
    fun forgeInstallIncomplete(): Boolean =
        !forgeInstalled() && (forgeArgsFile() != null || legacyForgeJar() != null)
}

/**
 * 按 MC 版本推断所需 Java 主版本（来源：itzg/docker-minecraft-server 官方文档）。
 * 旧命名：1.8–1.16.5 → 8；1.17–1.20.4 → 17；≥1.20.5 → 21
 * 新命名（2025 起，如 24.1 / 26.1.1）：24.x–25.x → 21；≥26.x → 25（实测 vanilla-26.1.1
 * 的 bundler 为 class file 69.0 = Java 25，Java 21 报 UnsupportedClassVersionError）
 */
object JavaVersionInference {

    fun infer(mcVersion: String): Int {
        // 快照版命名（25w03a = 2025 年第 3 周）里没有点号，旧实现直接落到最后的 `return 17`，
        // 于是 2024 年之后的快照（需要 Java 21/25）会被配上一个跑不起来的 Java：
        // 实例能建出来、一启动就 UnsupportedClassVersionError。按年份映射。
        Regex("""(\d{2})w\d{2}[a-z]""").find(mcVersion.trim())?.let { m ->
            // 完整年份（20xx）。比较基准必须是 2026/2024/2021 ——
            // 原来写成 `year >= 26`，而 year 是 2020 这样的四位数，恒为真，
            // 于是**所有快照都被判成 Java 25**（连 20w45a 这种 Java 8 的都算）。
            val year = 2000 + m.groupValues[1].toInt()
            return when {
                year >= 2026 -> 25   // 与正式版 26.x 对齐
                year >= 2024 -> 21   // 1.20.5 起需要 21
                year >= 2021 -> 17   // 1.17–1.20.4
                else -> 8            // 1.16 及更早
            }
        }
        val m = Regex("""(\d+)\.(\d+)(?:\.(\d+))?""").find(mcVersion) ?: return 17
        val major = m.groupValues[1].toInt()
        val minor = m.groupValues[2].toInt()
        return when {
            major >= 26 -> 25
            major >= 24 -> 21
            major == 1 && minor <= 16 -> 8
            // 1.17 ~ 1.20.4 → Java 17。
            // 这里曾写成 `-> 1`（漏了一个 7），于是这段版本区间会返回"Java 1"——
            // 界面上显示"自动适配 Java 1"，真正拿去选运行时时会找不到。
            // 之所以一直没被发现：autoJava 只用于展示，实际创建时 downloadAndCreate 走的是
            // 自己的推断；现在配置页允许用户手选、详情页会用它算"推荐值"，必须是对的。
            major == 1 && minor <= 20 &&
                (minor < 20 || (minor == 20 && (m.groupValues[3].toIntOrNull() ?: 0) < 5)) -> 17
            else -> 21
        }
    }
}
