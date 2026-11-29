package com.kaze.newage.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 修复闸门必须**按实例**，不能是全局 Boolean。
 *
 * ## 事故场景
 * 用户先修实例 A 的内存（弹窗点「改成 512 MB」），A 开始写配置并重启（几百毫秒~几秒）。
 * 这时他切到首页去修实例 B 的端口 —— **B 的点击被静默丢弃**：
 * 既不写配置，也不弹任何提示。用户看到的是"点了 B 的修复按钮没反应"。
 *
 * 根因：`_fixing` 是一个全局 `MutableStateFlow<Boolean>`，`compareAndSet(false, true)`
 * 在 A 修复期间必然失败，于是任何实例的修复请求都被 `return` 掉。
 *
 * ## 正确语义
 * - 同一实例连点 → 丢弃（这是闸门存在的本意：避免重复写配置 + 重复启动）
 * - 不同实例 → **互不影响**
 *
 * 这个测试直接用与生产代码相同的 `ConcurrentHashMap.putIfAbsent` 模式验证语义，
 * 并覆盖并发竞态（"先 contains 再 add" 会漏）。
 */
class PreflightFixGateTest {

    /** 与 AppViewModel.beginFix / endFix 同构的最小实现 */
    private class Gate {
        val ids = ConcurrentHashMap<String, Boolean>()
        val count = AtomicInteger(0)

        fun begin(id: String): Boolean =
            if (ids.putIfAbsent(id, true) != null) false
            else {
                count.set(ids.size)
                true
            }

        fun end(id: String) {
            ids.remove(id)
            count.set(ids.size)
        }
    }

    @Test
    fun `同一实例连点只放行第一次`() {
        val g = Gate()
        assertTrue(g.begin("A"))
        assertFalse("连点必须被丢弃", g.begin("A"))
        assertFalse(g.begin("A"))
        assertEquals(1, g.count.get())
    }

    @Test
    fun `不同实例互不阻塞`() {
        val g = Gate()
        assertTrue("A 应放行", g.begin("A"))
        assertTrue(
            "**这是本次修复的核心**：修 A 期间修 B 必须放行，否则 B 的点击被静默吞掉",
            g.begin("B"),
        )
        assertEquals(2, g.count.get())
    }

    @Test
    fun `修完一个后可以再修同一个`() {
        val g = Gate()
        assertTrue(g.begin("A"))
        g.end("A")
        assertTrue("结束后必须能再修", g.begin("A"))
    }

    @Test
    fun `修完一个不影响另一个仍在修的状态`() {
        val g = Gate()
        g.begin("A")
        g.begin("B")
        g.end("A")
        assertEquals("B 还在修", 1, g.count.get())
        assertTrue("B 仍被占位", g.ids.containsKey("B"))
        assertFalse("A 已释放", g.ids.containsKey("A"))
    }

    @Test
    fun `count 反映真实数量`() {
        val g = Gate()
        assertEquals(0, g.count.get())
        g.begin("A")
        assertEquals(1, g.count.get())
        g.begin("B")
        assertEquals(2, g.count.get())
        g.end("A")
        assertEquals(1, g.count.get())
        g.end("B")
        assertEquals(0, g.count.get())
    }

    @Test
    fun `end 一个没占位的 id 不会把计数弄错`() {
        val g = Gate()
        g.begin("A")
        g.end("X")   // X 从未 begin
        assertEquals("不该影响已有占位", 1, g.count.get())
    }

    // ══════════ 并发竞态 ══════════

    @Test
    fun `并发连点同一实例只放行一次`() {
        // "先 contains 再 add" 的实现会在这里漏：多个线程同时看到"没有"然后都 add。
        // putIfAbsent 是原子的，所以恰好只有一个成功。
        val g = Gate()
        val pool = Executors.newFixedThreadPool(16)
        val start = CountDownLatch(1)
        val ok = AtomicInteger(0)
        val done = CountDownLatch(64)
        repeat(64) {
            pool.submit {
                start.await()
                if (g.begin("same")) ok.incrementAndGet()
                done.countDown()
            }
        }
        start.countDown()
        assertTrue("并发测试超时", done.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals("恰好一个线程拿到占位", 1, ok.get())
    }

    @Test
    fun `并发不同实例全部放行`() {
        val g = Gate()
        val pool = Executors.newFixedThreadPool(8)
        val done = CountDownLatch(8)
        val ok = AtomicInteger(0)
        repeat(8) { i ->
            pool.submit {
                if (g.begin("inst-$i")) ok.incrementAndGet()
                done.countDown()
            }
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals("8 个不同实例都该放行", 8, ok.get())
    }

    // ══════════ 对照：全局 Boolean 的错误行为 ══════════

    @Test
    fun `全局 Boolean 会让第二个实例被吞掉 —— 反例留档`() {
        // 复刻旧实现的语义，把"为什么错"固定下来。
        // 如果哪天有人把闸门改回全局 Boolean，这个测试会提醒他那意味着什么。
        val globalFix = java.util.concurrent.atomic.AtomicBoolean(false)

        fun oldBegin(): Boolean = globalFix.compareAndSet(false, true)

        assertTrue("A 放行", oldBegin())
        assertFalse(
            "旧实现下 B 会被丢弃 —— 这就是「点了 B 的修复按钮没反应」的根因",
            oldBegin(),
        )
    }
}
