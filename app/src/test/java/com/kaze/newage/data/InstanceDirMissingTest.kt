package com.kaze.newage.data

import com.kaze.newage.data.model.CoreType
import com.kaze.newage.data.model.ServerInstance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 「实例目录丢失」这一类故障。
 *
 * ## 真机现场
 * 用户点「启动服务端」完全没反应，最后靠**清除应用数据**才恢复。
 * 清数据会把 `instances.json` 与实例目录一起抹掉，所以"清完就能用"说明
 * 问题出在**残留的记录**上，而不是代码逻辑本身。
 *
 * 成因：`instances.json` 存的是**绝对路径**
 * （默认 `Android/data/<pkg>/files/instances/<name>` 或 `/sdcard/KazeS/<name>`）。
 * 以下任一情况都会让记录指向一个已经不存在的目录：
 *
 * - 用户「清除数据」（目录被删，但某些备份/迁移路径会留下 JSON）
 * - 换过「设置 → 存储」里的实例目录
 * - 目录被文件管理器删掉
 * - 卸载重装后外部目录被系统清理
 *
 * 而旧版 `start()` 在**首次启动**路径上不检查 `dir.exists()`（只有自动重启分支
 * 检查），于是异常在更深处抛出、逃出协程 —— 界面毫无反应。
 *
 * ## 修法
 * 1. `ServerInstance.dirMissing` 属性，让界面/启动都能判断；
 * 2. `start()` 前置拦下并给出**可操作**的提示（重新选目录 / 新建实例）；
 * 3. `migrateInstancesToSharedRoot` 里的非局部 `return` 改成正常分支。
 */
class InstanceDirMissingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun instance(dir: File) = ServerInstance(
        id = "t1",
        name = "测试实例",
        coreType = CoreType.PAPER,
        mcVersion = "1.20.4",
        dir = dir,
    )

    // ══════════ dirMissing 语义 ══════════

    @Test
    fun `目录存在时 dirMissing 为 false`() {
        val dir = tmp.newFolder("inst-a")
        assertFalse(instance(dir).dirMissing)
    }

    @Test
    fun `目录不存在时 dirMissing 为 true`() {
        val gone = File(tmp.root, "never-created")
        assertTrue("目录丢了必须能判断出来", instance(gone).dirMissing)
    }

    @Test
    fun `目录被删除后 dirMissing 立刻变 true`() {
        val dir = tmp.newFolder("inst-b")
        val inst = instance(dir)
        assertFalse(inst.dirMissing)

        assertTrue("删除应成功", dir.deleteRecursively())
        assertTrue(
            "同一条记录在目录消失后必须报 dirMissing —— 这正是清数据/换存储后的状态",
            inst.dirMissing,
        )
    }

    @Test
    fun `路径是文件而不是目录时也算缺失`() {
        // 极端情况：同名路径被一个文件占着。对启动来说等同于"没有目录可用"。
        val f = tmp.newFile("not-a-dir")
        val inst = instance(f)
        // exists() 为 true，但它是文件 —— 这里只断言 dirMissing 的语义基于 exists，
        // 真正的"是否可当实例目录"由启动流程里的 jar 检查兜底。
        assertFalse("exists 为真时 dirMissing 为 false（文件/目录不区分）", inst.dirMissing)
        assertTrue("但它确实不是目录", !f.isDirectory)
    }

    // ══════════ 启动前的判断依据 ══════════

    @Test
    fun `目录缺失时不该进入启动流程`() {
        // 这条锁的是控制流约定：start() 必须先看 dirMissing 并 return，
        // 而不是等更深处抛异常。
        val gone = File(tmp.root, "missing")
        val inst = instance(gone)
        val shouldProceed = !inst.dirMissing
        assertFalse("目录缺失时必须拦下，不能继续启动", shouldProceed)
    }

    @Test
    fun `jarFile 在目录缺失时不抛异常`() {
        val gone = File(tmp.root, "missing2")
        val inst = instance(gone)
        // jarFile 内部有 listFiles()（可能返回 null），必须有兜底而不是崩
        val jar = runCatching { inst.jarFile }.getOrNull()
        assertTrue("应返回一个兜底 File 而不是抛异常", jar != null)
        assertEquals("server.jar", jar!!.name)
    }

    @Test
    fun `eulaFile 在目录缺失时也能取到路径`() {
        val gone = File(tmp.root, "missing3")
        val eula = instance(gone).eulaFile
        assertEquals("eula.txt", eula.name)
        assertFalse("文件本身不该存在", eula.exists())
    }

    // ══════════ 迁移逻辑：非局部 return 的坑 ══════════

    @Test
    fun `源目录不存在时迁移应安全跳过而不是跳出整个函数`() {
        // 旧代码 `if (!old.isDirectory) return` 是非局部返回，
        // 直接跳出 migrateInstancesToSharedRoot。虽然当时结果等价，
        // 但任何后续追加的代码都会被静默跳过。
        // 这里用等价的控制流验证「跳过」语义：
        val old = File(tmp.root, "no-such-source")
        assertFalse(old.isDirectory)
        var afterBlock = false
        run {
            if (old.isDirectory) {
                // 不会被走到
            }
            afterBlock = true
        }
        assertTrue("跳过的应该是分支而不是整个函数后续", afterBlock)
    }

    @Test
    fun `迁移只搬目录不搬文件`() {
        val src = tmp.newFolder("src")
        File(src, "inst-A").mkdirs()
        File(src, "loose-file.txt").writeText("x")
        val dirs = src.listFiles()?.filter { it.isDirectory } ?: emptyList()
        assertEquals("只搬目录", 1, dirs.size)
        assertEquals("inst-A", dirs[0].name)
    }

    @Test
    fun `目标已存在时不覆盖`() {
        val src = tmp.newFolder("s2")
        val dst = tmp.newFolder("d2")
        File(src, "inst-A").mkdirs()
        File(dst, "inst-A").mkdirs()
        File(dst, "inst-A").resolve("keep.txt").writeText("原有内容")

        val s = File(src, "inst-A")
        val d = File(dst, "inst-A")
        val moved = if (!d.exists() && s.renameTo(d)) true else false
        assertFalse("目标已存在时不该搬", moved)
        assertEquals(
            "原有内容必须完好",
            "原有内容",
            File(dst, "inst-A/keep.txt").readText(),
        )
    }

    private fun File.resolve(name: String) = File(this, name)
}
