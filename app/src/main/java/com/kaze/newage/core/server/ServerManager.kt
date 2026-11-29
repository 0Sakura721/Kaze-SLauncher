package com.kaze.newage.core.server

import com.kaze.newage.core.console.ConsoleStream
import com.kaze.newage.data.model.ServerInstance
import kotlinx.coroutines.flow.StateFlow

/** 服务端生命周期状态 */
enum class ServerState {
    Idle,        // 未配置/未启动
    Starting,    // 正在启动
    FirstRun,    // 首次启动（正在生成 eula / 等待自动退出）
    AcceptingEula, // 正在改写 eula.txt
    Running,     // 正常运行中
    Stopping,    // 正在停止
    Stopped,     // 已停止
    Error,       // 启动失败
}

/**
 * 服务端管理器：启动流程编排（支持多开：每实例独立进程、独立状态、独立控制台）。
 *
 * 启动流程（用户需求的核心链路）：
 *  1. 检查/安装 Java
 *  2. 首次启动服务端 → 自动生成 eula.txt 后自动退出
 *  3. 改写 eula.txt 中 eula=false → eula=true
 *  4. 再次启动 → 正常运行，实时输出日志
 */
interface ServerManager {

    /** 各实例状态：instanceId -> ServerState */
    val states: StateFlow<Map<String, ServerState>>

    /** 实例控制台（每实例独立日志流；未运行时也保留历史） */
    fun consoleFor(instanceId: String): ConsoleStream

    /** 实例运行时长（秒） */
    fun uptimeSec(instanceId: String): StateFlow<Long>

    /** 该实例是否正在运行 */
    fun isRunning(instanceId: String): Boolean

    suspend fun start(instance: ServerInstance)

    suspend fun stop(instance: ServerInstance)

    /**
     * **强制停止**：只由用户「停止中再点一次」触发。
     *
     * 正常停止只发 `stop` 命令，然后就**一直等**服务器把世界存完 —— 不再自动强杀
     * （旧实现在 10 秒后自动 SIGTERM→SIGKILL，真机上"还没 saving world 完就停了"）。
     * 要不要砍掉、什么时候砍，交给用户决定。
     */
    fun forceStop(instance: ServerInstance)

    /** 发送控制台命令（写入进程 stdin，同步操作） */
    fun sendCommand(instance: ServerInstance, command: String)

    /**
     * 把一条**启动请求失败**写进该实例的控制台。
     *
     * 为什么需要：`start()` 由 UI 层在协程里调用，UI 那层的异常此前是**静默吞掉**的
     * （launch 里没有 try）—— 用户点「启动服务端」，既不启动也不报错，界面毫无反应。
     * 现在 UI 层把所有意外都兜住并调这个方法，失败原因出现在用户会去看的地方
     * （控制台），而不是只留在 logcat 里。
     *
     * 默认实现为空：测试里的假 ServerManager 不需要它。
     */
    fun reportStartFailure(instance: ServerInstance, reason: String) {}

    /**
     * 实例已被删除：释放只属于它的常驻状态（控制台缓冲、运行时长流、状态表条目）。
     *
     * 这三张表都是按 instanceId 长期持有的（控制台与时长流必须跨"停止→再启动"存活，
     * 否则重启后控制台空白、时长恒 0）。但**实例被删除**时它们没有任何入口再能到达，
     * 不清理就是纯内存泄漏：控制台缓冲是按实例上限存行的，删几个实例就能攒住几十 MB。
     */
    fun release(instanceId: String)
}
