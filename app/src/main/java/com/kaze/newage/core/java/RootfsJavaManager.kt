package com.kaze.newage.core.java

import com.kaze.newage.core.env.ProotEnvironment
import com.kaze.newage.util.Downloader
import com.kaze.newage.util.TarExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import com.kaze.newage.core.update.UpdateChecker

/**
 * rootfs 内 Java 运行时管理（主方案 = 直接下载 OpenJDK 官方包解压，绕过 apt）。
 *
 * 2026-08-15 改为直连 Adoptium 下载 + TarExtractor 解压：
 * - 真机上 proot+apt 安装 Java 不稳定（apt 在 proot 内可能长时间阻塞/超时，无进度可见）；
 * - 应用自身的 Downloader/TarExtractor 在外部存储上已验证可靠（rootfs 134MB、jar 60MB 均成功）。
 * 失败时回退到 apt 安装。
 */
class RootfsJavaManager(private val env: ProotEnvironment) : JavaManager {

    /** 任务互斥：install/uninstall 共用（原互斥只在 DefaultServerManager 启动链上，
     *  设置的 installJava/uninstallJava 可绕过——与自动安装并发写同一目录/tar 包会损坏） */
    private val taskMutex = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 已安装的运行时。
     *
     * `home` 必须取**实际目录名**：`installedJdks()` 扫的就是 `usr/lib/jvm` 下的真实子目录，
     * 并已按 release 文件/目录名认出主版本。按主版本写死 `java-N-openjdk-<arch>` 是错的
     * —— apt 装出来的是 `java-1.17.0-openjdk-arm64`，调用方拿这个 home 拼 `bin/java`
     * 会指向一个不存在的目录。
     */
    override fun installed(): List<JavaRuntime> =
        env.installedJdks().entries.sortedBy { it.key }.map { (version, dirName) ->
            JavaRuntime(
                version = version.toString(),
                home = File(env.javaHomeDir, dirName),
                architecture = archSuffix(),
            )
        }

    override suspend fun install(
        majorVersion: Int,
        onProgress: (Float, String) -> Unit,
        shouldCancel: () -> Boolean,
    ): JavaRuntime {
        acquireMutex(shouldCancel)
        try {
            return doInstall(majorVersion, onProgress, shouldCancel)
        } finally {
            taskMutex.set(false)
        }
    }

    private suspend fun doInstall(
        majorVersion: Int,
        onProgress: (Float, String) -> Unit,
        shouldCancel: () -> Boolean,
    ): JavaRuntime {
        if (env.isJdkInstalled(majorVersion)) {
            onProgress(1f, "Java $majorVersion 已安装")
            return installed().first { it.version == majorVersion.toString() }
        }
        if (!env.isReady) {
            env.setup { progress, message ->
                onProgress(progress * 0.3f, "准备环境：$message")
            }
            if (!env.isReady) throw RuntimeException("Linux 环境部署失败")
        }

        // 主方案：Adoptium 官方 OpenJDK 直接下载解压
        val directResult = installFromAdoptium(majorVersion, shouldCancel) { progress, message ->
            onProgress(0.3f + progress * 0.65f, message)
        }
        if (directResult != null) {
            onProgress(1f, "Java $majorVersion 安装完成")
            return directResult
        }
        if (shouldCancel()) throw InterruptedException("安装已取消")

        // 回退：apt 安装。若 apt 在设备上已确认不可用（如 http 方法 SIGILL），
        // 直接跳过 —— 否则会白等 `apt-get update` 的 10 分钟超时。
        if (env is com.kaze.newage.core.env.ProotEnvironment && env.aptUnavailable) {
            throw RuntimeException(
                "Java $majorVersion 直下安装失败，且本机 apt 不可用（设备指令集不兼容）。" +
                    "请换一个 JDK 版本重试，或检查直下安装失败的网络原因。"
            )
        }
        onProgress(0.35f, "直接下载失败，回退 apt 安装 Java $majorVersion（约 100MB）…")
        if (shouldCancel()) throw InterruptedException("安装已取消")
        val probe = env.runCommand("command -v apt-get", timeoutMs = 30_000)
        if (probe.isFailure) {
            android.util.Log.e("KazeSLauncher", "apt probe failed", probe.exceptionOrNull())
            throw RuntimeException("环境内 apt 探测失败：${probe.exceptionOrNull()?.message}")
        }
        env.runCommand("DEBIAN_FRONTEND=noninteractive apt-get update -qq", timeoutMs = 600_000)
            .onFailure { /* 忽略 update 失败，直接尝试安装 */ }
        if (shouldCancel()) throw InterruptedException("安装已取消")
        val result = env.runCommand(
            "DEBIAN_FRONTEND=noninteractive apt-get install -y -qq openjdk-$majorVersion-jdk-headless",
            timeoutMs = 900_000,
        )
        if (result.isFailure) {
            throw RuntimeException("apt 安装失败：${result.exceptionOrNull()?.message}")
        }
        if (!env.isJdkInstalled(majorVersion)) {
            throw RuntimeException("Java $majorVersion 安装完成但未找到可执行文件")
        }
        onProgress(1f, "Java $majorVersion 安装完成（apt）")
        return installed().first { it.version == majorVersion.toString() }
    }

    override suspend fun uninstall(majorVersion: Int) {
        acquireMutex(shouldCancel = { false })
        try {
            doUninstall(majorVersion)
        } finally {
            taskMutex.set(false)
        }
    }

    private suspend fun doUninstall(majorVersion: Int) {
        // 按**实际目录名**删。写死 `java-$majorVersion-openjdk-${archSuffix()}` 的旧实现删不掉
        // apt 装出来的 `java-1.17.0-openjdk-arm64` —— 界面上"卸载"成功了，目录与磁盘占用
        // 都还在，下次进设置页它仍被判为已安装（用户以为没生效，反复点也没用）。
        val actual = env.installedJdks()[majorVersion]
        buildList {
            if (actual != null) add(File(env.javaHomeDir, actual))
            // 兜底：Adoptium 直装路径的固定名（installedJdks 扫不到半成品时仍然清掉它）
            add(File(env.javaHomeDir, "java-$majorVersion-openjdk-${archSuffix()}"))
        }.distinct().forEach { runCatching { it.deleteRecursively() } }
        // 清理下载残留（tar 包与临时解压目录）
        runCatching { File(env.javaHomeDir, "openjdk-$majorVersion.tar.gz").delete() }
        runCatching { File(env.javaHomeDir, "openjdk-$majorVersion-tmp").deleteRecursively() }
        // 卸载通过 apt 兜底；失败时静默
        if (env.isReady) {
            env.runCommand("DEBIAN_FRONTEND=noninteractive apt-get purge -y -qq openjdk-$majorVersion-jdk-headless", timeoutMs = 300_000)
        }
    }

    /**
     * Adoptium 的架构名。
     *
     * - arm64 → `aarch64`
     * - armv7/armhf → `arm`（**Adoptium 确实出 32 位 ARM 包**）
     *
     * ## 为什么这条很重要
     * 旧实现在 [installFromAdoptium] 开头写死 `if (archSuffix() != "arm64") return null`，
     * 注释说"Adoptium 官方只出 aarch64/amd64，32 位 ARM 无官方包"。
     * **这个说法是错的** —— 实测 Adoptium v3 API：
     *
     * ```
     * JDK 8  : OpenJDK8U-jdk_arm_linux_hotspot_8u514b01.tar.gz      94.3 MB
     * JDK 11 : OpenJDK11U-jdk_arm_linux_hotspot_11.0.33.1_1.tar.gz  174.8 MB
     * JDK 17 : OpenJDK17U-jdk_arm_linux_hotspot_17.0.21.1_2.tar.gz  181.6 MB
     * JDK 21 : 无
     * ```
     *
     * 后果：armv7 被迫依赖 apt 装 Java，而该设备上 apt 的 http 方法会 SIGILL
     * （`Sub-process http received signal 4`）—— 于是 armv7 **完全没有 Java 路径**，
     * 部署必然失败。这就是用户反馈「armv7 有问题、arm64 没有」的根因。
     *
     * 现在让 armv7 也走直下：apt 坏掉不再是死路。
     */
    private fun adoptiumArch(): String = if (archSuffix() == "arm64") "aarch64" else "arm"

    /**
     * Adoptium 直连下载 OpenJDK 并解压到 /usr/lib/jvm/java-N-openjdk-<arch>。
     * 多源探测（GitHub 官方 + TUNA/华为镜像，自动选最快）+ 断点续传 + 断网自动重试。
     * 成功返回 JavaRuntime；失败（含用户取消）返回 null（交给调用方回退 apt）。
     */
    private suspend fun installFromAdoptium(
        majorVersion: Int,
        shouldCancel: () -> Boolean,
        onProgress: (Float, String) -> Unit,
    ): JavaRuntime? = withContext(Dispatchers.IO) {
        // **不再按架构拦截**：aarch64 与 arm 都有官方包。
        // 唯一的例外是 JDK 21+ —— Adoptium 没有 32 位 ARM 的 21，
        // 让它照常去下载，失败后由调用方回退 apt（并给出明确错误）。
        val arch = adoptiumArch()
        if (arch == "arm" && majorVersion >= 21) {
            onProgress(0.05f, "32 位 ARM 没有 JDK $majorVersion 官方包，改用 apt 安装…")
            return@withContext null
        }
        val targetDir = File(env.javaHomeDir, "java-$majorVersion-openjdk-${archSuffix()}")
        val tmpDir = File(env.javaHomeDir, "openjdk-$majorVersion-tmp")
        try {
            if (targetDir.exists() && File(targetDir, "bin/java").exists()) {
                return@withContext JavaRuntime(majorVersion.toString(), targetDir, archSuffix())
            }
            if (targetDir.exists()) targetDir.deleteRecursively()
            targetDir.mkdirs()

            // 迁移：外部存储旧环境的 JDK → 内部（避免重新下载 196MB）
            val legacyExt = File(
                "/storage/emulated/0/Android/data/com.kaze.newage/files/linux/rootfs/usr/lib/jvm/java-$majorVersion-openjdk-${archSuffix()}"
            )
            if (File(legacyExt, "bin/java").exists() && !File(targetDir, "bin/java").exists()) {
                onProgress(0f, "迁移已有 JDK 到内部存储（约 2 分钟）…")
                try {
                    copyDirChecked(legacyExt, targetDir, shouldCancel)
                } catch (e: InterruptedException) {
                    runCatching { targetDir.deleteRecursively() }
                    return@withContext null
                } catch (e: Exception) { android.util.Log.w("KazeJava", "迁移已有 JDK 失败（将退回重新安装）", e) }
                if (File(targetDir, "bin/java").exists()) {
                    File(targetDir, "bin/java").setExecutable(true)
                    return@withContext JavaRuntime(majorVersion.toString(), targetDir, archSuffix())
                }
            }

            // 1. 解析元数据：拿到官方包文件名（供镜像构造 URL）。
            // 优先 TUNA 目录页（国内直连稳定、列出镜像上实际存在的版本）；
            // 官方 Adoptium API 在国内可能被墙/超时，仅作补充（拿 GitHub 直链）。
            val api = "https://api.adoptium.net/v3/assets/latest/$majorVersion/hotspot" +
                "?architecture=$arch&image_type=jdk&os=linux&vendor=eclipse"
            var fileName: String? = null
            var githubLink: String? = null
            fileName = runCatching {
                val html = Downloader.downloadText(
                    "https://mirrors.tuna.tsinghua.edu.cn/Adoptium/$majorVersion/jdk/$arch/linux/",
                    timeoutMs = 20_000,
                )
                Regex("""OpenJDK\d+U-jdk_${arch}_linux_hotspot_[^"<>]+\.tar\.gz""")
                    .find(html)?.value
            }.getOrNull()
            try {
                val json = org.json.JSONArray(Downloader.downloadText(api))
                val bin = json.getJSONObject(0).optJSONObject("binary") ?: org.json.JSONObject()
                val pkg = bin.optJSONObject("package") ?: org.json.JSONObject()
                fileName = pkg.optString("name").takeIf { it.isNotBlank() } ?: fileName
                githubLink = pkg.optString("link").takeIf { it.isNotBlank() }
            } catch (e: Exception) { android.util.Log.w("KazeJava", "解析 JDK 下载信息失败，改用兜底来源", e) }
            if (fileName.isNullOrBlank()) {
                // 兜底：华为目录页（格式与 TUNA 不同，仅解析文件名）
                fileName = runCatching {
                    val html = Downloader.downloadText(
                        "https://mirrors.huaweicloud.com/adoptium/$majorVersion/jdk/$arch/linux/",
                        timeoutMs = 15_000,
                    )
                    Regex("""OpenJDK\d+U-jdk_${arch}_linux_hotspot_[^"<>]+\.tar\.gz""")
                        .find(html)?.value
                }.getOrNull()
            }

            // 2. 候选源。实测（同一台机器、同一个 JDK17 aarch64 包，取前 4MB）：
            //      mirrors.tuna.tsinghua.edu.cn   5120 KB/s  ✓ 最快
            //      api.adoptium.net（官方直链）     999 KB/s  ✓ 稳定可用
            //      mirrors.huaweicloud.com            0 KB/s  ✗ 只回一个 12KB 错误页
            //      github.com 直连（Adoptium API 给的 githubLink）~40 KB/s ✗ 最慢
            //
            // 所以：清华排第一；githubLink **过一遍 GitHub 加速镜像**（复用手动更新那套，
            // 它本身就是 github.com/releases/download 链接）；华为留最后当兜底。
            // 注意 Downloader.downloadFromSources 会先并发探测**吞吐**再选源，
            // 所以顺序只是提示，真正决定的是实测速度 —— 但把已知坏的放最后能少一次无效探测。
            val urls = buildList {
                if (!fileName.isNullOrBlank()) {
                    add("https://mirrors.tuna.tsinghua.edu.cn/Adoptium/$majorVersion/jdk/$arch/linux/$fileName")
                }
                // 官方 API 直链：不依赖文件名猜得对不对，最稳
                add("https://api.adoptium.net/v3/binary/latest/$majorVersion/ga/linux/$arch/jdk/hotspot/normal/eclipse")
                if (!githubLink.isNullOrBlank()) {
                    addAll(UpdateChecker.sources(githubLink))   // 镜像在前、直连兜底
                }
                if (!fileName.isNullOrBlank()) {
                    add("https://mirrors.huaweicloud.com/adoptium/$majorVersion/jdk/$arch/linux/$fileName")
                }
            }.distinct()

            val tarFile = File(targetDir.parentFile, "openjdk-$majorVersion.tar.gz")
            if (tarFile.exists() && File(targetDir, "bin/java").exists()) {
                // 已下载解压过：跳过
                return@withContext JavaRuntime(majorVersion.toString(), targetDir, archSuffix())
            }
            onProgress(0f, "探测最快下载源（${urls.size} 个候选：清华 / Adoptium 官方 / GitHub 镜像）…")
            val used = Downloader.downloadFromSources(
                urls,
                tarFile,
                onProgress = { done, total ->
                    onProgress(if (total > 0) done.toFloat() / total else 0f, "下载 OpenJDK $majorVersion：${done / 1024 / 1024}MB${if (total > 0) " / ${total / 1024 / 1024}MB" else ""}")
                },
                onSourceError = { src, err ->
                    onProgress(0f, "源失败 ${src.take(70)}：$err")
                },
                shouldCancel = shouldCancel,
                // 内容校验：部分镜像对不存在的大文件返回 200+HTML 错误页，仅凭 HTTP 码无法识别
                validate = { f -> f.length() > 1_000_000 && isGzipTar(f) },
            )
            if (used == null) return@withContext null
            onProgress(1f, "下载完成（源：$used），解压中…")

            // 解压到临时目录，再移到目标（Adoptium tar 内有一层 jdk-xx.y+z/ 目录）
            if (tmpDir.exists()) tmpDir.deleteRecursively()
            tmpDir.mkdirs()
            onProgress(1f, "解压 OpenJDK $majorVersion…")
            // 主方案：系统 tar（久经验证，Termux/pkg 同款路径）；失败回退内置 TarExtractor（带进度）
            val systemTarOk = runCatching {
                // redirectErrorStream(true) 是**必须**的：JDK tar 包里必然有大量
                // `Cannot create symlink` / `Cannot hard link` / `Permission denied`
                // （Android 沙箱下无法创建某些链接），stderr 的 64KB 管道写满后
                // tar 会阻塞在 write() 永不退出 —— 而下面的 waitFor(500ms) 轮询
                // 永远拿不到退出码，表现为"解压 OpenJDK 17…"一直不动（v7a 真机实测
                // 同一条命令不消费 stderr 会卡 6 分钟以上）。
                // ProotEnvironment.runCommand 对同类 tar 命令也是这么处理的。
                val pb = ProcessBuilder(
                    "/system/bin/sh", "-c",
                    "tar xf '${tarFile.absolutePath}' -C '${tmpDir.absolutePath}'",
                ).redirectErrorStream(true)
                val proc = pb.start()
                // 即便合并了流，也必须**持续读**：只合并不读，管道同样会满。
                val sink = object : java.io.OutputStream() {
                    override fun write(b: Int) {}
                    override fun write(b: ByteArray, off: Int, len: Int) {}
                }
                val reader = kotlin.concurrent.thread(isDaemon = true, name = "jdk-tar-sink") {
                    runCatching { proc.inputStream.use { it.copyTo(sink) } }
                }
                // 轮询等待 + 可取消：裸 waitFor() 无超时不可中断——FUSE 卡死会永久
                // 占住 Java 互斥锁，后续所有实例全排队超时
                try {
                    var done = false
                    while (!done) {
                        if (proc.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                            done = true
                        } else if (shouldCancel()) {
                            proc.destroyForcibly()
                            throw InterruptedException("解压已取消")
                        }
                    }
                    proc.exitValue() == 0
                } finally {
                    reader.interrupt()
                }
            }.getOrDefault(false)
            if (!systemTarOk) {
                if (shouldCancel()) return@withContext null
                onProgress(1f, "系统 tar 不可用，回退内置解压…")
                try {
                    // shouldCancel 透传：取消要能打断几百 MB 的解压循环，
                    // 而不是等全部写完才停（上面的系统 tar 路径就有逐拍取消）
                    TarExtractor.extract(tarFile, tmpDir, shouldCancel = shouldCancel) { done, total, speed ->
                        onProgress(if (total > 0) done.toFloat() / total else 0f, "解压 OpenJDK：${done / 1024 / 1024}MB${if (total > 0) " / ${total / 1024 / 1024}MB" else ""}（${speed / 1024}KB/s）")
                    }
                } catch (e: Exception) {
                    onProgress(0f, "解压失败：${e.message}")
                    tmpDir.deleteRecursively()
                    return@withContext null
                }
            }
            tarFile.delete()

            // 找到解压出的 JDK 根目录并重命名为目标
            val extracted = tmpDir.listFiles()?.firstOrNull { it.isDirectory && File(it, "bin/java").exists() }
                ?: tmpDir.listFiles()?.firstOrNull()
                ?: tmpDir
            if (extracted.absolutePath != targetDir.absolutePath) {
                if (targetDir.exists()) targetDir.deleteRecursively()
                val moved = extracted.renameTo(targetDir)
                if (!moved) {
                    extracted.copyRecursively(targetDir, overwrite = true)
                    extracted.deleteRecursively()
                }
            }
            tmpDir.deleteRecursively()

            val javaBin = File(targetDir, "bin/java")
            if (!javaBin.exists()) return@withContext null
            javaBin.setExecutable(true)
            installed().firstOrNull { it.version == majorVersion.toString() }
                ?: JavaRuntime(majorVersion.toString(), targetDir, archSuffix())
        } catch (e: InterruptedException) {
            // 取消清理半成品（tar 包保留用于断点续传）
            runCatching { tmpDir.deleteRecursively() }
            runCatching { targetDir.deleteRecursively() }
            null
        } catch (e: Exception) {
            // 失败/取消清理：半成品解压目录与目标目录删除（tar 包保留用于断点续传）
            runCatching { tmpDir.deleteRecursively() }
            if (shouldCancel() || File(targetDir, "bin/java").exists().not()) {
                runCatching { targetDir.deleteRecursively() }
            }
            null
        }
    }

    private fun archSuffix(): String =
        if (android.os.Build.SUPPORTED_ABIS.any { it.contains("arm64-v8a", true) || it.contains("aarch64", true) }) "arm64" else "armhf"

    /** 任务互斥等锁：期间检查取消（取消不等锁，直接抛出由调用方退出） */
    private suspend fun acquireMutex(shouldCancel: () -> Boolean) {
        while (!taskMutex.compareAndSet(false, true)) {
            if (shouldCancel()) throw InterruptedException("操作已取消")
            kotlinx.coroutines.delay(300)
        }
    }

    /** 可取消目录复制：每 ~8MB 检一次取消标志（copyRecursively 全量拷贝无法中断） */
    private fun copyDirChecked(src: File, dst: File, shouldCancel: () -> Boolean) {
        val buf = ByteArray(256 * 1024)
        var sinceCheck = 0L
        src.walkTopDown().forEach { f ->
            val out = File(dst, f.relativeTo(src).path)
            if (f.isDirectory) out.mkdirs()
            else {
                out.parentFile?.mkdirs()
                java.io.FileInputStream(f).use { ins ->
                    java.io.FileOutputStream(out).use { o ->
                        while (true) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            o.write(buf, 0, n)
                            sinceCheck += n
                            if (sinceCheck > 8_000_000) {
                                sinceCheck = 0
                                if (shouldCancel()) throw InterruptedException("迁移已取消")
                            }
                        }
                    }
                }
            }
        }
    }

    /** gzip 魔数（0x1f 0x8b）检查：拦截 HTML 错误页等无效下载内容 */
    internal fun isGzipTar(f: File): Boolean = try {
        java.io.RandomAccessFile(f, "r").use { raf ->
            raf.readUnsignedByte() == 0x1f && raf.readUnsignedByte() == 0x8b
        }
    } catch (_: Exception) {
        false
    }
}
