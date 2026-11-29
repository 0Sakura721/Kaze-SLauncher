package com.kaze.newage.core.env

import java.io.File

/**
 * Linux 运行环境抽象。
 *
 * 目标：在非 root Android 设备上营造可执行 `java -jar server.jar` 的 Linux 环境。
 * 当前实现：ProotEnvironment（proot + Ubuntu rootfs，自包含，不使用 Termux）。
 */
interface LinuxEnvironment {
    /** 环境是否已就绪（rootfs 已解压、proot 可执行） */
    val isReady: Boolean

    /** 环境根目录（rootfs 挂载根） */
    val rootfsDir: File

    /**
     * 最后一次部署失败的**一句话原因**；成功后为 null。
     *
     * 必须在抽象层暴露：`DefaultServerManager` 只拿得到 [LinuxEnvironment]，
     * 拿不到 `ProotEnvironment` 的私有字段。之前没有这个入口，启动失败时只能
     * 报一句「请查看部署日志」—— 用户不知道那是什么，等于没有信息。
     */
    val lastError: kotlinx.coroutines.flow.StateFlow<String?>

    /** 部署日志（排障用）。启动失败时把它尾部贴进控制台，用户在同一处就能看到线索。 */
    val log: kotlinx.coroutines.flow.StateFlow<List<String>>

    /** 安装/初始化环境（解压 rootfs、设置权限）。耗时操作，应在后台协程中调用。 */
    suspend fun setup(onProgress: (Float, String) -> Unit = { _, _ -> })

    /**
     * 启动一个进程（不阻塞），返回进程句柄；失败返回 null。
     * 进程 stdin 为 PIPE（可通过 process.outputStream 注入命令），stdout/stderr 合并为一行行输出。
     * @param command 环境内命令，例如 ["/usr/lib/jvm/java-17-openjdk-arm64/bin/java", "-Xmx1024M", "-jar", "server.jar"]
     * @param workDir 工作目录（host 路径，自动绑定进 proot）
     */
    fun launch(
        command: List<String>,
        workDir: File? = null,
        env: Map<String, String> = emptyMap(),
    ): Process?

    /**
     * rootfs 内 `java` 可执行文件的环境内路径（如 `/usr/lib/jvm/java-17-openjdk-arm64/bin/java`）。
     *
     * 必须走这个方法，**不要在调用方拼目录名**：JDK 的目录名并不统一 ——
     * apt 装出来是 `java-1.17.0-openjdk-arm64`，Adoptium 解压出来是 `java-17-openjdk-arm64`。
     * 拼错路径的后果是启动时找不到 java（表现为一启动就退出，而不是一句明确的错误）。
     *
     * @param version 期望的 Java 大版本（8/17/21/25）
     * @return 环境内绝对路径；没检测到时返回按传统命名的兜底路径
     */
    fun getJavaPath(version: Int): String

    /**
     * 在环境内执行命令并实时回调 stdout/stderr 行（便捷方法）。
     * @return 进程退出码；null 表示未能启动
     */
    suspend fun execute(
        command: List<String>,
        workDir: File? = null,
        env: Map<String, String> = emptyMap(),
        onLine: (String) -> Unit,
    ): Int?
}
