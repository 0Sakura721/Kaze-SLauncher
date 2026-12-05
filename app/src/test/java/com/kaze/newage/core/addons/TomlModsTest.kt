package com.kaze.newage.core.addons

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `mods.toml` / `neoforge.mods.toml` 的最小 TOML 读取器。
 *
 * ## 为什么这个类值得测
 * 它决定「模组能不能装、缺什么依赖、要求哪个 MC 版本」。读错了有两种后果：
 *
 * - **漏读**：`minecraftRange` 为空 → 界面显示"未知"，用户装了不兼容的模组，
 *   启动时才崩；
 * - **误读**：把 optional 依赖当成必装 → 界面一直提示"缺少依赖"，
 *   而那个依赖本来就可选。
 *
 * 这个类刻意不引入完整 TOML 库（APK 体积是硬约束），所以**自己写的词法必须自己测**。
 */
class TomlModsTest {

    // ══════════ 基本字段 ══════════

    @Test
    fun `读取最基本的 mods 块`() {
        val toml = """
            modLoader="javafml"
            loaderVersion="[47,)"

            [[mods]]
            modId="examplemod"
            version="1.2.3"
            displayName="Example Mod"
            description="A test mod"
            authors="Alice"
            logoFile="logo.png"
        """.trimIndent()

        val m = TomlMods.parse(toml)!!
        assertEquals("examplemod", m.modId)
        assertEquals("1.2.3", m.version)
        assertEquals("Example Mod", m.displayName)
        assertEquals("A test mod", m.description)
        assertEquals("logo.png", m.logoFile)
        assertEquals(listOf("Alice"), m.authors)
    }

    @Test
    fun `没有 mods 块返回 null`() {
        assertNull(TomlMods.parse("modLoader=\"javafml\"\nloaderVersion=\"[47,)\""))
    }

    @Test
    fun `没有 modId 返回 null`() {
        // modId 是唯一必需的键 —— 没有它无法在依赖图里定位这个模组
        assertNull(TomlMods.parse("[[mods]]\nversion=\"1.0\"\ndisplayName=\"X\""))
    }

    @Test
    fun `只取第一个 mods 块`() {
        val toml = """
            [[mods]]
            modId="first"
            version="1.0"

            [[mods]]
            modId="second"
            version="2.0"
        """.trimIndent()
        assertEquals("first", TomlMods.parse(toml)!!.modId)
    }

    // ══════════ 引号与注释 ══════════

    @Test
    fun `双引号与单引号都支持`() {
        val a = TomlMods.parse("[[mods]]\nmodId=\"a\"\ndisplayName=\"双引号\"")
        val b = TomlMods.parse("[[mods]]\nmodId='b'\ndisplayName='单引号'")
        assertEquals("双引号", a!!.displayName)
        assertEquals("单引号", b!!.displayName)
    }

    @Test
    fun `行内注释被去掉`() {
        val m = TomlMods.parse("[[mods]]\nmodId=\"x\" # 这是注释\nversion=\"1.0\" # 也是")
        assertEquals("x", m!!.modId)
        assertEquals("1.0", m.version)
    }

    @Test
    fun `引号里的井号不算注释`() {
        val m = TomlMods.parse("[[mods]]\nmodId=\"x\"\ndisplayName=\"Color #FFAA00 主题\"")
        assertEquals("Color #FFAA00 主题", m!!.displayName)
    }

    @Test
    fun `三引号多行描述`() {
        val toml = """
            [[mods]]
            modId="multi"
            description='''
            First line
            Second line
            '''
        """.trimIndent()
        val d = TomlMods.parse(toml)!!.description
        assertTrue("应包含第一行：$d", d!!.contains("First line"))
        assertTrue("应包含第二行：$d", d.contains("Second line"))
    }

    @Test
    fun `三引号未闭合时按已读内容使用而不是丢弃整个模组`() {
        // 真实场景：某个模组的 toml 少了一个结尾三引号。
        // 整份判定"元数据损坏"会让用户完全看不到这个模组，比读到半截更糟。
        val toml = """
            [[mods]]
            modId="broken"
            description='''
            unterminated text
        """.trimIndent()
        val m = TomlMods.parse(toml)
        assertEquals("broken", m!!.modId)
        assertTrue(m.description!!.contains("unterminated"))
    }

    // ══════════ 作者字段的两种写法 ══════════

    @Test
    fun `authors 用逗号或分号分隔`() {
        val a = TomlMods.parse("[[mods]]\nmodId=\"x\"\nauthors=\"Alice, Bob\"")!!
        assertEquals(listOf("Alice", "Bob"), a.authors)

        val b = TomlMods.parse("[[mods]]\nmodId=\"x\"\nauthors=\"Alice;Bob\"")!!
        assertEquals(listOf("Alice", "Bob"), b.authors)
    }

    @Test
    fun `authorList 作为 authors 的替代`() {
        // 1.20+ 的 Forge 用 authorList
        val m = TomlMods.parse("[[mods]]\nmodId=\"x\"\nauthorList=\"Carol\"")!!
        assertEquals(listOf("Carol"), m.authors)
    }

    @Test
    fun `authors 优先于 authorList`() {
        // 两个都有时以 authors 为准（先读到的那个）
        val m = TomlMods.parse("[[mods]]\nmodId=\"x\"\nauthors=\"Main\"\nauthorList=\"Alt\"")!!
        assertEquals(listOf("Main"), m.authors)
    }

    // ══════════ minecraft 版本范围 ══════════

    @Test
    fun `读取指向 minecraft 的 versionRange`() {
        val toml = """
            [[mods]]
            modId="mymod"

            [[dependencies.mymod]]
            modId="minecraft"
            mandatory=true
            versionRange="[1.20.1,1.21)"
        """.trimIndent()
        assertEquals("[1.20.1,1.21)", TomlMods.parse(toml)!!.minecraftRange)
    }

    @Test
    fun `minecraftRange 不出现在 depends 里`() {
        // minecraft 是"平台"，不是"依赖模组" —— 混进 depends 会让界面提示
        // "缺少依赖 minecraft"，而它本来就不是模组
        val toml = """
            [[mods]]
            modId="m"

            [[dependencies.m]]
            modId="minecraft"
            versionRange="[1.20,)"
        """.trimIndent()
        val m = TomlMods.parse(toml)!!
        assertTrue("depends 不该含 minecraft：${m.depends}", "minecraft" !in m.depends)
    }

    @Test
    fun `自己不出现在 depends 里`() {
        // 有些 toml 会把自己也列进 dependencies（表示"自己存在"），必须过滤
        val toml = """
            [[mods]]
            modId="self"

            [[dependencies.self]]
            modId="self"
            versionRange="[1.0,)"
        """.trimIndent()
        assertTrue(TomlMods.parse(toml)!!.depends.isEmpty())
    }

    // ══════════ 依赖的 required / optional ══════════

    @Test
    fun `NeoForge 的 type 区分 required 与 optional`() {
        val required = """
            [[mods]]
            modId="m"

            [[dependencies.m]]
            modId="needed"
            type="required"
        """.trimIndent()
        assertTrue("required 应进 depends", "needed" in TomlMods.parse(required)!!.depends)

        val optional = """
            [[mods]]
            modId="m"

            [[dependencies.m]]
            modId="maybe"
            type="optional"
        """.trimIndent()
        assertTrue(
            "optional 不该进 depends —— 否则界面一直提示缺依赖，而它本来就可选",
            "maybe" !in TomlMods.parse(optional)!!.depends,
        )
    }

    @Test
    fun `Forge 老格式的 mandatory=false 是可选依赖`() {
        // **1.20 的 Forge 没有 type 字段，用 mandatory=true/false**。
        // 这是真实存在、且最容易漏的兼容点：只认 type 的实现会把
        // mandatory=false（可选）也当成"必装依赖"。
        val toml = """
            [[mods]]
            modId="m"

            [[dependencies.m]]
            modId="optionaldep"
            mandatory=false
            versionRange="[1.0,)"
        """.trimIndent()
        assertTrue(
            "mandatory=false 是可选依赖，不该进 depends",
            "optionaldep" !in TomlMods.parse(toml)!!.depends,
        )
    }

    @Test
    fun `Forge 老格式的 mandatory=true 是必装依赖`() {
        val toml = """
            [[mods]]
            modId="m"

            [[dependencies.m]]
            modId="neededdep"
            mandatory=true
            versionRange="[1.0,)"
        """.trimIndent()
        assertTrue("mandatory=true 应进 depends", "neededdep" in TomlMods.parse(toml)!!.depends)
    }

    @Test
    fun `缺省判定为必装`() {
        // 两个字段都没有时按必装处理：宁可多提示一个依赖，
        // 也不要漏掉真正缺的（漏了就是启动崩溃）
        val toml = """
            [[mods]]
            modId="m"

            [[dependencies.m]]
            modId="assumeRequired"
            versionRange="[1.0,)"
        """.trimIndent()
        assertTrue("缺省应算必装", "assumeRequired" in TomlMods.parse(toml)!!.depends)
    }

    @Test
    fun `type 为 both 也算必装`() {
        val toml = """
            [[mods]]
            modId="m"

            [[dependencies.m]]
            modId="bothdep"
            type="both"
        """.trimIndent()
        assertTrue("both 应算必装", "bothdep" in TomlMods.parse(toml)!!.depends)
    }

    @Test
    fun `多个依赖都被收集`() {
        val toml = """
            [[mods]]
            modId="m"

            [[dependencies.m]]
            modId="dep1"
            type="required"

            [[dependencies.m]]
            modId="dep2"
            type="required"
        """.trimIndent()
        val depends = TomlMods.parse(toml)!!.depends
        assertTrue("dep1", "dep1" in depends)
        assertTrue("dep2", "dep2" in depends)
    }

    // ══════════ 容错：读不懂的行跳过而不是报错 ══════════

    @Test
    fun `不认识的键被忽略`() {
        val toml = """
            [[mods]]
            modId="m"
            someUnknownField="whatever"
            anotherOne=42
            displayName="Still Read"
        """.trimIndent()
        val m = TomlMods.parse(toml)!!
        assertEquals("m", m.modId)
        assertEquals("Still Read", m.displayName)
    }

    @Test
    fun `没有等号的行被跳过`() {
        val toml = """
            [[mods]]
            modId="m"
            this line has no equals sign
            version="1.0"
        """.trimIndent()
        assertEquals("1.0", TomlMods.parse(toml)!!.version)
    }

    @Test
    fun `键名大小写不敏感`() {
        val toml = "[[mods]]\nModId=\"x\"\nDisplayName=\"Big\""
        val m = TomlMods.parse(toml)!!
        assertEquals("x", m.modId)
        assertEquals("Big", m.displayName)
    }

    @Test
    fun `空文本返回 null`() {
        assertNull(TomlMods.parse(""))
        assertNull(TomlMods.parse("   \n\n  "))
    }

    // ══════════ 裸值（数字 / 布尔） ══════════

    @Test
    fun `裸数值按原文保留`() {
        val m = TomlMods.parse("[[mods]]\nmodId=\"x\"\nversion=1.0")!!
        assertEquals("1.0", m.version)
    }

    @Test
    fun `description 为空时归一化为 null`() {
        // 空串和"没有这个字段"对界面是同一个意思，统一成 null 少一次判断
        val m = TomlMods.parse("[[mods]]\nmodId=\"x\"\ndescription=\"\"")!!
        assertNull(m.description)
    }
}
