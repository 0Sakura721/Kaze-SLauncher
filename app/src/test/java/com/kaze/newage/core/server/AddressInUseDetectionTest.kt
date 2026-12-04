package com.kaze.newage.core.server

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `ServerPreflightCheck.isAddressInUse` —— 端口占用判定的**收窄**。
 *
 * ## 旧实现的错
 * ```kotlin
 * catch (e: java.io.IOException) { true }   // 一律当成"端口被占用"
 * ```
 *
 * `bind()` 失败的原因不止一种：
 *
 * | 异常文案 | 真实原因 | 判成"被占用"的后果 |
 * |---|---|---|
 * | `Address already in use` | 端口被占 | 正确 |
 * | `Permission denied` | 端口 <1024 / SELinux | 用户改端口也修不好，白折腾 |
 * | `Too many open files` | 句柄耗尽 | 同上 |
 *
 * 体检宁可**漏报**（服务端自己会报真错误，控制台现在会说出来），
 * 也不能**误报**把用户引到错方向 —— 改完端口还是同样的错，比不提示更让人困惑。
 */
class AddressInUseDetectionTest {

    // ══════════ 应该判为"被占用" ══════════

    @Test
    fun `标准的地址冲突文案`() {
        assertTrue(ServerPreflightCheck.isAddressInUse("Address already in use"))
    }

    @Test
    fun `小写也能识别`() {
        assertTrue(ServerPreflightCheck.isAddressInUse("address already in use"))
    }

    @Test
    fun `Android 的 EADDRINUSE 形式`() {
        assertTrue(
            ServerPreflightCheck.isAddressInUse("bind failed: EADDRINUSE (Address already in use)"),
        )
    }

    @Test
    fun `纯 EADDRINUSE 也认`() {
        assertTrue(ServerPreflightCheck.isAddressInUse("EADDRINUSE"))
    }

    @Test
    fun `夹在长文案里也能找到`() {
        assertTrue(
            ServerPreflightCheck.isAddressInUse(
                "java.net.BindException: Address already in use: bind",
            ),
        )
    }

    @Test
    fun `拿不到文案时按被占用处理`() {
        // BindException 在 Android 上绝大多数就是地址冲突。
        // 这种情况下宁可报出来（用户能验证），也不要因为读不到文案就沉默。
        assertTrue(ServerPreflightCheck.isAddressInUse(null))
    }

    // ══════════ 不该判为"被占用" ══════════

    @Test
    fun `权限不足不是端口占用`() {
        assertFalse(
            "改端口修不好权限问题 —— 误报会把用户引到错方向",
            ServerPreflightCheck.isAddressInUse("Permission denied"),
        )
    }

    @Test
    fun `句柄耗尽不是端口占用`() {
        assertFalse(ServerPreflightCheck.isAddressInUse("Too many open files"))
    }

    @Test
    fun `网络不可达不是端口占用`() {
        assertFalse(ServerPreflightCheck.isAddressInUse("Network is unreachable"))
    }

    @Test
    fun `空文案不算`() {
        assertFalse(ServerPreflightCheck.isAddressInUse(""))
    }

    @Test
    fun `无关文案不算`() {
        assertFalse(ServerPreflightCheck.isAddressInUse("Socket closed"))
    }

    // ══════════ 关键区分：不能只看 "bind" ══════════

    @Test
    fun `只含 bind 但说的是权限，仍然不算占用`() {
        // 这正是旧实现最糟的误判：看到 BindException 就当占用
        assertFalse(
            ServerPreflightCheck.isAddressInUse(
                "java.net.BindException: bind failed: EACCES (Permission denied)",
            ),
        )
    }

    @Test
    fun `同时含 bind 与 already in use 才算`() {
        assertTrue(
            ServerPreflightCheck.isAddressInUse(
                "java.net.BindException: bind failed: Address already in use",
            ),
        )
    }
}
