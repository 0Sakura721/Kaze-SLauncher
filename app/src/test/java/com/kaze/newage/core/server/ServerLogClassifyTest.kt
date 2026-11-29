package com.kaze.newage.core.server

import com.kaze.newage.core.console.LineType
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 控制台日志行着色（`DefaultServerManager.classify`）。
 *
 * 它决定用户看到的每一行是什么颜色。分错的后果不是崩溃，而是**误导**：
 *  - 玩家聊天里说一句 "there is an error"，整行变红 → 用户以为服服坏了；
 *  - 正常 INFO 行里含 WARN 字样（常见于插件名的 `Warning`）→ 满屏黄；
 *  - 真错误被当成普通输出 → 用户错过。
 *
 * 这里用真实服务端日志的形态逐条验证优先级顺序。
 */
class ServerLogClassifyTest {

    // ══════════ 本应用命令回显优先 ══════════

    @Test
    fun `本应用命令回显永远算系统消息`() {
        // 优先级最高：否则 `> say error` 会被下面的 ERROR 子串判成错误
        assertEquals(LineType.System, DefaultServerManager.classify("> say error"))
        assertEquals(LineType.System, DefaultServerManager.classify("> whitelist add Steve"))
        assertEquals(LineType.System, DefaultServerManager.classify("> WARN test"))
    }

    // ══════════ 玩家聊天不误判 ══════════

    @Test
    fun `玩家聊天里出现 error 字样不算错误`() {
        // 真实形态：[Server thread/INFO]: <Steve> there is an error
        assertEquals(
            LineType.Info,
            DefaultServerManager.classify("[12:00:00] [Server thread/INFO]: <Steve> there is an error"),
        )
    }

    @Test
    fun `玩家聊天里出现 WARN 也不算警告`() {
        assertEquals(
            LineType.Info,
            DefaultServerManager.classify("[12:00:00] [Server thread/INFO]: <Alex> WARN me please"),
        )
    }

    @Test
    fun `玩家名带下划线或数字也能识别为聊天`() {
        assertEquals(
            LineType.Info,
            DefaultServerManager.classify("[Server thread/INFO]: <player_1> error"),
        )
    }

    @Test
    fun `没有尖括号的聊天不会被误判（已知局限）`() {
        // [Server thread/INFO]: Steve joined the game —— 不含 <name>，
        // 走通用规则。这条记录当前行为，避免以后改动时误以为已覆盖。
        val line = "[12:00:00] [Server thread/INFO]: Steve joined the game"
        assertEquals(LineType.Info, DefaultServerManager.classify(line))
    }

    // ══════════ ERROR / WARN 识别 ══════════

    @Test
    fun `典型错误行`() {
        assertEquals(
            LineType.Error,
            DefaultServerManager.classify("[12:00:00] [Server thread/ERROR]: Failed to load world"),
        )
    }

    @Test
    fun `小写 error 也识别（忽略大小写）`() {
        assertEquals(LineType.Error, DefaultServerManager.classify("java.lang.error: boom"))
    }

    @Test
    fun `典型警告行`() {
        assertEquals(
            LineType.Warn,
            DefaultServerManager.classify("[12:00:00] [Server thread/WARN]: Can't keep up!"),
        )
    }

    @Test
    fun `WARNING 全称也算警告`() {
        assertEquals(LineType.Warn, DefaultServerManager.classify("[WARNING] deprecated api"))
    }

    @Test
    fun `ERROR 优先于 WARN（同一行两者都有）`() {
        assertEquals(
            LineType.Error,
            DefaultServerManager.classify("WARN then ERROR happened"),
        )
    }

    // ══════════ 普通输出 ══════════

    @Test
    fun `普通 INFO 行`() {
        assertEquals(
            LineType.Info,
            DefaultServerManager.classify("[12:00:00] [Server thread/INFO]: Done (3.2s)!"),
        )
    }

    @Test
    fun `空行算普通输出`() {
        assertEquals(LineType.Info, DefaultServerManager.classify(""))
    }

    @Test
    fun `中文日志不误判`() {
        assertEquals(LineType.Info, DefaultServerManager.classify("玩家 小明 加入了游戏"))
    }

    // ══════════ 大小写与变形 ══════════

    @Test
    fun `混合大小写`() {
        assertEquals(LineType.Error, DefaultServerManager.classify("ErrOr"))
        assertEquals(LineType.Warn, DefaultServerManager.classify("WaRnInG"))
    }

    @Test
    fun `嵌在词中的 error 也会命中（记录当前行为）`() {
        // 例如插件类名 ErrorHandler —— 当前实现是子串匹配，会判成错误。
        // 这是已知的"过于宽松"，但改成词边界会漏掉 `[ERROR]` 这类真实形态，
        // 所以保持现状并在此记录，避免以后误以为已处理。
        assertEquals(
            LineType.Error,
            DefaultServerManager.classify("[INFO] loading ErrorHandler plugin"),
        )
    }
}