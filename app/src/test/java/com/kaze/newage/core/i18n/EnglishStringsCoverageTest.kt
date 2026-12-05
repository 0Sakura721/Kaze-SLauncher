package com.kaze.newage.core.i18n

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 英文文案表的**完整性**。
 *
 * ## 为什么这个测试值得写
 * `Strings.t(zh)` 的降级策略是「查不到就显示中文原文」。这个策略本身是对的
 * （界面不会空白、不会崩），但它**掩盖了漏翻**：英文用户在中文界面里
 * 遇到英文、在英文界面里遇到中文，都能用，只是"混着来"。
 *
 * 而这种混排很难在人工验收时发现 —— 除非恰好点到那一页。
 * 之前就有 71 条漏翻，包含整块新功能（启动前体检、后台保活引导）。
 *
 * 这个测试用**源码扫描**而不是硬编码列表：新增 `t("中文")` 却忘了补英文时，
 * CI 直接失败。
 */
class EnglishStringsCoverageTest {

    /** 工程根：Gradle 的测试工作目录是 app/，源码在 src/main/java */
    private fun mainSrcDir(): java.io.File? {
        val candidates = listOf(
            java.io.File("src/main/java"),
            java.io.File("app/src/main/java"),
            java.io.File("../app/src/main/java"),
        )
        return candidates.firstOrNull { it.isDirectory }
    }

    /** 收集主代码里所有 `t("中文…")` 的 key（与运行时 key 同形） */
    private fun collectChineseKeys(): Set<String> {
        val dir = mainSrcDir() ?: return emptySet()
        val re = Regex("""\bt\(\s*"((?:[^"\\]|\\.)*)"""")
        val out = mutableSetOf<String>()
        dir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            // i18n 目录自己不算调用点
            .filterNot { it.path.replace('\\', '/').contains("/core/i18n/") }
            .forEach { f ->
                val text = f.readText()
                re.findAll(text).forEach { m ->
                    val k = m.groupValues[1]
                    if (k.any { it in '\u4e00'..'\u9fff' }) {
                        out += unescape(k)
                    }
                }
            }
        return out
    }

    /**
     * 把源码里的转义形式还原成**运行时字符串**。
     *
     * `t("a\\nb")` 在 Kotlin 里是 `a` + 换行 + `b`；而 `t("a\nb")` 写法里
     * `\n` 也是换行。两种在源文本里分别是 `\\n` 与 `\n`，都要还原成换行。
     */
    private fun unescape(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                when (raw[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2; continue }
                    't' -> { sb.append('\t'); i += 2; continue }
                    'r' -> { sb.append('\r'); i += 2; continue }
                    '"' -> { sb.append('"'); i += 2; continue }
                    '\\' -> { sb.append('\\'); i += 2; continue }
                    else -> { sb.append(c); i++; continue }
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    /** 英文表的 key 集合（同样要还原转义后比较） */
    private fun englishKeys(): Set<String> {
        val dir = mainSrcDir() ?: return emptySet()
        val f = java.io.File(dir, "com/kaze/newage/core/i18n/EnglishStrings.kt")
        if (!f.exists()) return emptySet()
        val re = Regex("""^\s*"((?:[^"\\]|\\.)*)"\s+to\s+"""", RegexOption.MULTILINE)
        return re.findAll(f.readText()).map { unescape(it.groupValues[1]) }.toSet()
    }

    // ══════════ 核心断言 ══════════

    @Test
    fun `主代码里每个中文文案都有英文译文`() {
        val zh = collectChineseKeys()
        if (zh.isEmpty()) return   // 工作目录不同跳过，不假失败
        val en = englishKeys()

        val missing = (zh - en).sorted()
        assertTrue(
            "以下 ${missing.size} 条中文文案缺英文译文（英文界面会直接显示中文）：\n" +
                missing.take(30).joinToString("\n") { "  · $it" } +
                if (missing.size > 30) "\n  … 还有 ${missing.size - 30} 条" else "",
            missing.isEmpty(),
        )
    }

    @Test
    fun `英文表没有重复 key`() {
        // Kotlin 的 mapOf 里重复 key 会编译报错，但拼接/生成时很容易造出来
        val dir = mainSrcDir() ?: return
        val f = java.io.File(dir, "com/kaze/newage/core/i18n/EnglishStrings.kt")
        if (!f.exists()) return
        val re = Regex("""^\s*"((?:[^"\\]|\\.)*)"\s+to\s+"""", RegexOption.MULTILINE)
        val all = re.findAll(f.readText()).map { it.groupValues[1] }.toList()
        val dups = all.groupingBy { it }.eachCount().filter { it.value > 1 }
        assertTrue("重复 key：$dups", dups.isEmpty())
    }

    @Test
    fun `英文表没有空译文`() {
        // 空串会被当成"未翻译"回退成中文 —— 那和漏翻没区别，不该留在表里
        val dir = mainSrcDir() ?: return
        val f = java.io.File(dir, "com/kaze/newage/core/i18n/EnglishStrings.kt")
        if (!f.exists()) return
        val re = Regex("""^\s*"((?:[^"\\]|\\.)*)"\s+to\s+"((?:[^"\\]|\\.)*)"""", RegexOption.MULTILINE)
        val empties = re.findAll(f.readText())
            .filter { it.groupValues[2].isBlank() }
            .map { it.groupValues[1] }
            .toList()
        assertTrue("空译文：$empties", empties.isEmpty())
    }

    @Test
    fun `带占位符的文案占位符数量一致`() {
        // t("已导入 %s 个文件", n) 的译文必须同样含 %s，否则参数被丢掉
        val dir = mainSrcDir() ?: return
        val f = java.io.File(dir, "com/kaze/newage/core/i18n/EnglishStrings.kt")
        if (!f.exists()) return
        val re = Regex("""^\s*"((?:[^"\\]|\\.)*)"\s+to\s+"((?:[^"\\]|\\.)*)"""", RegexOption.MULTILINE)
        val bad = mutableListOf<String>()
        re.findAll(f.readText()).forEach { m ->
            val zh = m.groupValues[1]
            val en = m.groupValues[2]
            val zhN = Regex("%[sd]").findAll(zh).count()
            val enN = Regex("%[sd]").findAll(en).count()
            if (zhN != enN) bad += "$zh (%d 个占位) -> $en (%d 个)".format(zhN, enN)
        }
        assertTrue(
            "占位符数量不匹配会让参数丢失或残留 %s：\n" + bad.take(20).joinToString("\n"),
            bad.isEmpty(),
        )
    }

    // ══════════ 降级策略本身 ══════════

    @Test
    fun `查不到的 key 回退成中文原文而不是空白`() {
        // 这是"漏翻不影响可用性"的基础：界面不会空白、不会显示占位符
        val before = LanguageState.isChinese
        try {
            LanguageState.apply(AppLanguage.EN, java.util.Locale.ENGLISH)
            val unknown = "这条文案没有英文译文-测试专用"
            assertEquals("查不到应回退原文", unknown, t(unknown))
        } finally {
            LanguageState.apply(
                if (before) AppLanguage.ZH else AppLanguage.EN,
                if (before) java.util.Locale.SIMPLIFIED_CHINESE else java.util.Locale.ENGLISH,
            )
        }
    }

    @Test
    fun `已翻译的 key 在英文下返回英文`() {
        val before = LanguageState.isChinese
        try {
            LanguageState.apply(AppLanguage.EN, java.util.Locale.ENGLISH)
            // "仍然启动" 是这次补的译文之一
            assertEquals("Start anyway", t("仍然启动"))
        } finally {
            LanguageState.apply(
                if (before) AppLanguage.ZH else AppLanguage.EN,
                if (before) java.util.Locale.SIMPLIFIED_CHINESE else java.util.Locale.ENGLISH,
            )
        }
    }

    @Test
    fun `参数数量不足时保留占位符而不是崩`() {
        // Strings.t 的约定：少给参数时保留 %s 原样，多给忽略 —— 文案出错不该让界面崩
        val got = t("已导入 %s 个技能：%s", "A")
        assertTrue("应保留未填充的占位符：$got", got.contains("%s"))
    }
}
