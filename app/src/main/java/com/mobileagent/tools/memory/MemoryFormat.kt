package com.mobileagent.tools.memory

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 内存读写的纯逻辑（可单测，不碰 Android）：解析 /proc/pid/maps、十六进制编解码、按类型打包/解码、
 * 子串搜索。真机上由 [MemOpsTool] 用 root 的 `dd`（iflag=skip_bytes,count_bytes）访问 /proc/pid/mem。
 */
object MemoryFormat {

    /** /proc/<pid>/maps 一行：起始-结束 权限 偏移 设备 inode 路径。 */
    data class Region(
        val start: Long,
        val end: Long,
        val perms: String,
        val path: String,
    ) {
        val size: Long get() = (end - start).coerceAtLeast(0)
        val readable: Boolean get() = perms.startsWith("r")
        val writable: Boolean get() = perms.length > 1 && perms[1] == 'w'
        /** 匿名段：改数值/扫描时优先看这些，跳过文件映射（改文件映射没有意义）。 */
        /** 匿名段：没有文件路径（含 [stack]/[anon:...] 等内核命名）；文件映射（以 / 开头）不算。 */
        val anonymous: Boolean get() = !path.startsWith("/")
    }

    fun parseMaps(text: String): List<Region> = text.lineSequence().mapNotNull { line ->
        val t = line.trim()
        if (t.isEmpty()) return@mapNotNull null
        val parts = t.split(Regex("\\s+"), limit = 6)
        val range = parts.getOrNull(0) ?: return@mapNotNull null
        val dash = range.indexOf('-')
        if (dash <= 0) return@mapNotNull null
        val start = range.substring(0, dash).toLongOrNull(16) ?: return@mapNotNull null
        val end = range.substring(dash + 1).toLongOrNull(16) ?: return@mapNotNull null
        Region(start, end, parts.getOrNull(1) ?: "", parts.getOrNull(5) ?: "")
    }.toList()

    fun parseHex(hex: String): ByteArray {
        val clean = hex.filter { it.isLetterOrDigit() }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }

    /** 按类型把用户给的值打包成小端字节；解析失败返回 null。 */
    fun encode(type: String, value: String): ByteArray? {
        val t = type.lowercase()
        fun i32(s: String): Int? = s.trim().let { if (it.startsWith("0x") || it.startsWith("0X")) it.substring(2).toIntOrNull(16) else it.toIntOrNull() }
        fun i64(s: String): Long? = s.trim().let { if (it.startsWith("0x") || it.startsWith("0X")) it.substring(2).toLongOrNull(16) else it.toLongOrNull() }
        fun le(size: Int, put: (ByteBuffer) -> Unit): ByteArray {
            val buf = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
            put(buf)
            return buf.array()
        }
        return when (t) {
            "u8", "i8", "byte" -> i32(value)?.let { byteArrayOf(it.toByte()) }
            "u16", "i16", "short" -> i32(value)?.let { v -> le(2) { it.putShort(v.toShort()) } }
            "u32", "i32", "int" -> i32(value)?.let { v -> le(4) { it.putInt(v) } }
            "u64", "i64", "long" -> i64(value)?.let { v -> le(8) { it.putLong(v) } }
            "f32", "float" -> value.toFloatOrNull()?.let { v -> le(4) { it.putFloat(v) } }
            "f64", "double" -> value.toDoubleOrNull()?.let { v -> le(8) { it.putDouble(v) } }
            "bytes", "hex" -> parseHex(value).takeIf { it.isNotEmpty() }
            "utf8", "string" -> value.toByteArray(Charsets.UTF_8)
            else -> null
        }
    }

    /** 解码：按类型给数值/文本，读不出返回 null。 */
    fun decode(type: String, bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return when (type.lowercase()) {
            "u8", "i8", "byte" -> (bytes[0].toInt() and 0xFF).toString()
            "u16", "i16", "short" -> if (bytes.size >= 2) buf.short.toInt().toString() else null
            "u32", "i32", "int" -> if (bytes.size >= 4) buf.int.toString() else null
            "u64", "i64", "long" -> if (bytes.size >= 8) buf.long.toString() else null
            "f32", "float" -> if (bytes.size >= 4) buf.float.toString() else null
            "f64", "double" -> if (bytes.size >= 8) buf.double.toString() else null
            "utf8", "string" -> bytes.toString(Charsets.UTF_8).trimEnd('\u0000')
            else -> null
        }
    }

    /** 在 haystack 里找 needle 的所有出现位置（字节偏移），最多 limit 个。 */
    fun findAll(haystack: ByteArray, needle: ByteArray, limit: Int): List<Int> {
        if (needle.isEmpty() || haystack.size < needle.size) return emptyList()
        val hits = ArrayList<Int>(minOf(limit, 8))
        val last = haystack.size - needle.size
        var i = 0
        while (i <= last && hits.size < limit) {
            if (haystack[i] == needle[0]) {
                var j = 1
                while (j < needle.size && haystack[i + j] == needle[j]) j++
                if (j == needle.size) hits.add(i)
            }
            i++
        }
        return hits
    }

    /**
     * 数值型扫描时同时要匹配的「文本表示」（十进制 ASCII）。
     *
     * 为什么（2026-11-16 真机取证）：环境变量/配置/部分游戏把数字按文本存（"112233" = 31 31 32 32 33 33），
     * 按 u32 打包（39 b6 01 00）去扫会 0 命中——这是 mem_ops scan「栈上值扫不到」老 bug 的根因。
     * 文本/字节型本来就在搜原文，不需要额外形式；解析不出的值不给形式（避免搜垃圾）。
     */
    fun asciiNeedles(type: String, value: String): List<ByteArray> {
        val t = type.lowercase()
        if (t in setOf("utf8", "string", "bytes", "hex")) return emptyList()
        val forms = LinkedHashSet<String>()
        when (t) {
            "f32", "float" -> {
                value.toFloatOrNull()?.let { forms.add(it.toString()) }
                value.trim().takeIf { it.isNotEmpty() }?.let { forms.add(it) }
            }
            "f64", "double" -> {
                value.toDoubleOrNull()?.let { forms.add(it.toString()) }
                value.trim().takeIf { it.isNotEmpty() }?.let { forms.add(it) }
            }
            else -> {
                val raw = value.trim()
                val num = if (raw.startsWith("0x") || raw.startsWith("0X")) {
                    raw.substring(2).toLongOrNull(16)
                } else {
                    raw.toLongOrNull()
                }
                if (num != null) forms.add(num.toString())
            }
        }
        return forms.map { it.toByteArray(Charsets.US_ASCII) }.filter { it.isNotEmpty() }
    }

    /** 分块扫描一步的结果：命中（相对本块开头的偏移，负数=起于上一块尾部）、留给下一块的尾部、拼接视图。 */
    data class ChunkScan(val hits: List<Int>, val carry: ByteArray, val merged: ByteArray)

    /**
     * 分块扫描：把上一块留下的尾部（needle.size-1 字节）与本块拼接后搜索，
     * 解决"值正好跨在两块边界上"的漏报。hits 偏移相对 buf 开头（可为负）。
     */
    fun scanChunk(carry: ByteArray, buf: ByteArray, needle: ByteArray, limit: Int): ChunkScan {
        if (needle.isEmpty()) return ChunkScan(emptyList(), ByteArray(0), buf)
        val merged = if (carry.isEmpty()) buf else carry + buf
        val hits = findAll(merged, needle, limit).map { it - carry.size }
        val keep = needle.size - 1
        val next = if (keep <= 0 || merged.size <= keep) {
            ByteArray(0)
        } else {
            merged.copyOfRange(merged.size - keep, merged.size)
        }
        return ChunkScan(hits, next, merged)
    }

    /** 小端读 int（供工具内部做数值比较）。 */
    fun leInt(bytes: ByteArray, off: Int): Int =
        (bytes[off].toInt() and 0xFF) or
            ((bytes[off + 1].toInt() and 0xFF) shl 8) or
            ((bytes[off + 2].toInt() and 0xFF) shl 16) or
            ((bytes[off + 3].toInt() and 0xFF) shl 24)

    /** 小端读 long。 */
    fun leLong(bytes: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = v or ((bytes[off + i].toLong() and 0xFF) shl (8 * i))
        return v
    }
}


