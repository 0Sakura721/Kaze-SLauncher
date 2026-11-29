package com.kaze.newage.core.log

import java.io.File

/**
 * 读日志文件**末尾**一段内容。
 *
 * 为什么单独抽出来：日志可能几百 MB（服务端跑几天的 `latest.log` 能到这个量级），
 * 整份读进内存必然 OOM。日志的价值又集中在末尾（最新的事件），
 * 所以只读尾部 [DEFAULT_MAX_BYTES]。
 *
 * ## 旧实现的坑（这里都修掉了）
 * 1. **`skip()` 只跳一次**。`InputStream.skip()` 允许只跳过一部分就返回
 *    （socket、部分 FUSE/SAF 实现都会这样），旧代码丢掉返回值，
 *    跳不够就把远超上限的内容整段读进内存 —— 而"已截断"的标记还照样打，
 *    看起来一切正常。
 * 2. **截断时可能劈开一个 UTF-8 字符**。从中间开始读，前 1~3 个字节是上一个
 *    字符的续字节，`String(bytes, UTF_8)` 会解成 U+FFFD（�），日志开头出现
 *    一串乱码。这里往前对齐到字符边界。
 */
object LogTailReader {

    /** 默认最多读 300KB：足够放下几千行，又不会撑爆内存 */
    const val DEFAULT_MAX_BYTES: Int = 300 * 1024

    /** 文件不存在时的占位（调用方原样展示，不做特判） */
    const val MISSING = "（文件不存在）"

    /** 截断提示前缀（**不要**本地化后参与断言：测试按这个常量比较） */
    const val TRUNCATED_PREFIX = "…（已截断，仅显示末尾）\n"

    /**
     * 读 [file] 末尾最多 [maxBytes] 字节。
     *
     * @return 文件内容；文件不存在返回 [MISSING]；被截断时前面加 [TRUNCATED_PREFIX]
     */
    fun read(file: File, maxBytes: Int = DEFAULT_MAX_BYTES): String {
        if (!file.exists()) return MISSING
        if (maxBytes <= 0) return ""
        val len = file.length()
        val skip = if (len > maxBytes) len - maxBytes else 0L
        return file.inputStream().use { ins ->
            // 循环补跳：skip() 可能只跳一部分
            var remaining = skip
            while (remaining > 0) {
                val n = ins.skip(remaining)
                if (n <= 0) break
                remaining -= n
            }
            val bytes = ins.readBytes()
            val aligned = alignToCharBoundary(bytes, truncatedFromStart = remaining == 0L && skip > 0)
            val text = String(aligned, Charsets.UTF_8)
            if (skip > 0) TRUNCATED_PREFIX + text else text
        }
    }

    /**
     * 如果是从中间开始读的，跳过开头那些**续字节**（`10xxxxxx`）。
     *
     * UTF-8 的多字节字符由 1 个首字节 + 若干续字节组成。从任意字节位置切开时，
     * 开头可能是几个 `10xxxxxx` —— 它们属于被切掉的那个字符，留着只会解成 �。
     * 最多跳过 3 个（UTF-8 最长 4 字节，首字节至多被切掉 1 个，
     * 所以续字节最多 3 个）。
     *
     * @param fromStart 是否从文件中间开始读（false 时不处理，避免误删正常内容的开头）
     */
    internal fun alignToCharBoundary(bytes: ByteArray, truncatedFromStart: Boolean): ByteArray {
        if (!truncatedFromStart || bytes.isEmpty()) return bytes
        var i = 0
        // 最多跳 3 个续字节，且不能把整个数组跳完
        while (i < 3 && i < bytes.size && (bytes[i].toInt() and 0xC0) == 0x80) i++
        return if (i == 0) bytes else bytes.copyOfRange(i, bytes.size)
    }
}
