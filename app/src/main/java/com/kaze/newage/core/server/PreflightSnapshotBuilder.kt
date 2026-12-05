package com.kaze.newage.core.server

import com.kaze.newage.data.model.ServerInstance
import java.io.File

/**
 * 把 [ServerInstance] + 同机其它实例的端口，构造成为 [ServerPreflightCheck.Snapshot]。
 *
 * ## 为什么从 AppViewModel 抽出来
 * 这段逻辑原来在 `AppViewModel.preflightIssues` 里（3500 行的大类）。
 * 它其实是**纯 IO + 纯数据组装**，和 UI 状态、协程作用域都没有关系 ——
 * 抽出来后：
 *
 *  1. 能单测（AppViewModel 依赖 Android Context / 协程，测不动）；
 *  2. 把「目录缺失就不碰任何文件」这类关键约束写在唯一的地方，
 *     而不是埋在 UI 层的一个私有方法里。
 *
 * ## 三条硬约束（都是真事故换来的）
 *
 * ### 1. 目录缺失时立刻短路
 * 目录都不存在了，后面所有 IO（`listFiles` / `usableSpace` / eula / properties）
 * 都无从谈起。而且那时**不能碰文件** —— 一次多余的 IO 就可能抛异常，
 * 异常逃出协程后启动请求静默消失（用户看到的是"点了没反应"）。
 *
 * ### 2. 每处 IO 都必须容错
 * 实例目录被外部删除、`server.properties` 损坏、权限被拒 —— 这些都不该让
 * 体检失败。旧实现有几处裸 IO，一旦抛异常就把整个启动流程带走。
 * **体检是"帮忙"，它自己坏了必须放行。**
 *
 * ### 3. EULA 是三态
 * `EulaHandler.isAccepted` 对**不存在的**文件返回 `false`（对"能否启动"是对的），
 * 但直接当三态用会把每个新实例都判成"未接受 EULA"，从而拦掉所有首次启动。
 * 这里显式区分：文件不存在 → `null`（未知）。
 */
object PreflightSnapshotBuilder {

    /** 其它实例的端口读取器（抽象出来便于测试） */
    fun interface OtherPortsSource {
        fun ports(excludeInstanceId: String): Set<Int>
    }

    /** 端口占用探测器（生产实现是真的 bind 一次；测试里可替换） */
    fun interface PortProbe {
        fun isBusy(port: Int): Boolean
    }

    /** 默认端口：与 `server.properties` 缺省一致 */
    private const val DEFAULT_PORT = 25565

    /**
     * 构造快照。
     *
     * @param coreJarHead 读核心 jar 头 4 字节的实现（默认读文件；
     *        抽成参数是为了能在不建真文件的情况下测魔数分支）
     */
    fun build(
        instance: ServerInstance,
        otherPorts: OtherPortsSource,
        probe: PortProbe,
        coreJarHead: (File) -> ByteArray? = ::readHead,
    ): ServerPreflightCheck.Snapshot {
        // ── 约束 1：目录缺失立刻短路，不碰任何文件 ──
        if (instance.dirMissing) {
            // 显式给出 coreJarExists = false：Snapshot 的默认值是 `true`
            // （"没传这个字段就当 jar 是好的"），但目录都不存在了，jar 必然不在。
            // 留着默认 true 会让任何消费这个快照的代码看到自相矛盾的状态。
            return ServerPreflightCheck.Snapshot(
                dirMissing = true,
                coreJarExists = false,
                coreJarBytes = 0L,
                eulaAccepted = null,
            )
        }

        val dir = instance.dir

        // 核心 jar：取目录里第一个非 installer 的 jar
        val coreJar = runCatching {
            dir.listFiles()?.firstOrNull {
                it.isFile && it.name.endsWith(".jar") && !it.name.contains("installer", true)
            }
        }.getOrNull()

        // ── 约束 2：所有 IO 都容错 ──
        val others = runCatching { otherPorts.ports(instance.id) }.getOrDefault(emptySet())
        val diskFree = runCatching { dir.usableSpace }.getOrDefault(0L)
        val port = runCatching {
            ServerProperties.load(dir)["server-port"]?.toIntOrNull() ?: DEFAULT_PORT
        }.getOrDefault(DEFAULT_PORT)

        // jar 魔数：镜像返回 HTML 错误页时常有几十 KB，只看字节数判不出来
        val head = coreJar?.let { jar -> runCatching { coreJarHead(jar) }.getOrNull() }

        // 端口探测：非法端口交给 port_invalid 那一项处理，不必探测
        val systemPortBusy = runCatching {
            port in ServerPreflightCheck.MIN_PORT..ServerPreflightCheck.MAX_PORT && probe.isBusy(port)
        }.getOrDefault(false)

        // ── 约束 3：EULA 三态 ──
        val eulaFile = File(dir, "eula.txt")
        val eula = when {
            !eulaFile.exists() -> null                       // 未知：服务端首启才生成
            else -> runCatching { EulaHandler.isAccepted(dir) }.getOrNull()
        }

        return ServerPreflightCheck.Snapshot(
            coreType = instance.coreType,
            mcVersion = instance.mcVersion,
            javaMajor = instance.javaMajor,
            memoryMb = instance.memoryMb,
            port = port,
            otherPorts = others,
            eulaAccepted = eula,
            coreJarExists = coreJar != null,
            coreJarBytes = coreJar?.length() ?: 0L,
            freeDiskBytes = diskFree,
            coreJarLooksLikeZip = head?.let { ServerPreflightCheck.looksLikeZip(it) },
            portUsedBySystem = systemPortBusy,
            dirMissing = false,
        )
    }

    /** 读文件头 4 字节；不足 4 字节返回 null（无法判定魔数） */
    private fun readHead(f: File): ByteArray? = f.inputStream().use { ins ->
        val buf = ByteArray(4)
        val n = ins.read(buf)
        if (n == 4) buf else null
    }
}
