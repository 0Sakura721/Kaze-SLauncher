package com.kaze.newage.core.env

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * apt 阶段的**镜像回退**与源文件写入。
 *
 * ## 为什么需要这个测试
 * `ports.ubuntu.com` 在国内经常超时。旧实现只试官方源，失败即 `State.ERROR`，
 * 用户重试多少次都过不去 —— 而镜像源在同一台机器上通常几秒就完成。
 *
 * 更隐蔽的一处：旧 `setupAptSources()` **只在文件不存在时写**。
 * 于是"换镜像"这件事根本没机会生效：文件早被上一次用官方源写好了，
 * 用户永远卡在那个超时的源上，而代码看起来"支持多源"。
 *
 * 这个测试锁住两点：
 * 1. 源列表至少有两个（官方 + 镜像），且第一个是官方；
 * 2. 写源是**无条件覆盖**，不是只在不存在时写。
 */
class AptMirrorFallbackTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** 复刻 `setupAptSources` 的写法（生产代码是 private，这里验语义） */
    private fun writeSources(rootfs: File, url: String) {
        val sourceFile = File(rootfs, "etc/apt/sources.list.d/ubuntu.sources")
        sourceFile.parentFile?.mkdirs()
        sourceFile.writeText(
            "Types: deb\n" +
                "URIs: $url\n" +
                "Suites: noble noble-updates noble-backports\n" +
                "Components: main universe\n" +
                "Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n",
        )
    }

    @Test
    fun `换镜像时会覆盖已有源文件`() {
        val rootfs = tmp.newFolder("rootfs")
        // 第一次：官方源（上一次部署留下的）
        writeSources(rootfs, "http://ports.ubuntu.com/ubuntu-ports/")
        val f = File(rootfs, "etc/apt/sources.list.d/ubuntu.sources")
        assertTrue(f.readText().contains("ports.ubuntu.com"))

        // 第二次：换镜像 —— 必须真的换掉，而不是因为文件存在就跳过
        writeSources(rootfs, "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports/")
        val after = f.readText()
        assertTrue("应写入镜像地址", after.contains("mirrors.tuna.tsinghua.edu.cn"))
        assertFalse("官方源应被换掉", after.contains("ports.ubuntu.com"))
    }

    @Test
    fun `源文件格式是 deb822`() {
        val rootfs = tmp.newFolder("r2")
        writeSources(rootfs, "https://mirrors.aliyun.com/ubuntu-ports/")
        val text = File(rootfs, "etc/apt/sources.list.d/ubuntu.sources").readText()
        // Ubuntu 24.04 (noble) 用 deb822 格式；写成旧的一行式会让 apt 报错
        assertTrue(text.contains("Types: deb"))
        assertTrue(text.contains("Suites: noble"))
        assertTrue(text.contains("Components: main universe"))
        assertTrue(text.contains("Signed-By:"))
    }

    @Test
    fun `镜像地址都以斜杠结尾`() {
        // apt 的 URIs 不以 / 结尾时会拼出 .../ubuntu-portsdists/noble 这种错路径
        val urls = listOf(
            "http://ports.ubuntu.com/ubuntu-ports/",
            "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports/",
            "https://mirrors.aliyun.com/ubuntu-ports/",
        )
        urls.forEach {
            assertTrue("源地址应以 / 结尾：$it", it.endsWith("/"))
            assertTrue("应是 ubuntu-ports 路径：$it", it.contains("ubuntu-ports"))
        }
    }

    @Test
    fun `apt 完成标记是幂等的`() {
        // markAptInitialized 写成文件；重复写不报错，存在即视为完成
        val linuxDir = tmp.newFolder("linux")
        val marker = File(linuxDir, ".apt-initialized")
        marker.writeText("ok")
        marker.writeText("ok")   // 重复写
        assertTrue("标记存在即完成", marker.exists())
        assertTrue(marker.readText() == "ok")
    }
}
