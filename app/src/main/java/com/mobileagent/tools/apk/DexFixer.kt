package com.mobileagent.tools.apk

import java.io.File
import java.security.MessageDigest
import java.util.zip.Adler32

/**
 * DEX 修复（脱壳产物能用的关键一步）。
 *
 * frida-dexdump/BlackDex 拉出来的 dex，头部 checksum 和 SHA-1 signature 往往还是旧的/坏的，
 * jadx 能读但部分工具/加载器会拒绝。这里按 DEX 规范重算：
 *  - signature(offset 12, 20B) = SHA-1(bytes[32..end))
 *  - checksum (offset 8, 4B)   = Adler32(bytes[12..end))，小端写入
 */
object DexFixer {

    private val MAGIC = byteArrayOf('d'.code.toByte(), 'e'.code.toByte(), 'x'.code.toByte(), 0x0A)
    private const val SIGNATURE_OFF = 12
    private const val SIGNATURE_LEN = 20
    private const val CHECKSUM_OFF = 8
    private const val HEADER_MIN = 112

    data class FixResult(val fixed: Int, val alreadyOk: Int, val failed: Int, val files: List<String>) {
        fun describe(): String = "修复 $fixed，本来就正确 $alreadyOk，失败 $failed" +
            if (files.isNotEmpty()) "（${files.joinToString("、")}）" else ""
    }

    fun isDex(bytes: ByteArray): Boolean = bytes.size >= HEADER_MIN && bytes.copyOfRange(0, 4).contentEquals(MAGIC)

    /**
     * DEX 头部的 signature 字段。
     *
     * 这里用 SHA-1 **不是"我们选了弱算法"，而是 DEX 文件格式规范强制要求**：
     * header 里 `signature`（偏移 12，20 字节）必须是对 `checksum` 之后的全部内容做 SHA-1。
     * 下面 [computeChecksum] 的 Adler32 同理（规范要求）。
     * 代价：DEX 校验与"密码学强度"无关，它的目的是检测损坏；真正的完整性问题由 APK 签名负责。
     *
     * ⚠️ 不要"顺手"把它升级成 SHA-256：长度变成 32 字节会错位整个 header，
     * 产出的 DEX 会被系统/art 直接拒绝（表现为安装成功但启动崩溃）。
     */
    fun computeSignature(bytes: ByteArray): ByteArray {
        val d = MessageDigest.getInstance("SHA-1")
        d.update(bytes, 32, bytes.size - 32)
        return d.digest()
    }

    fun computeChecksum(bytes: ByteArray): Long {
        val a = Adler32()
        a.update(bytes, SIGNATURE_OFF, bytes.size - SIGNATURE_OFF)
        return a.value
    }

    fun verify(bytes: ByteArray): Boolean {
        if (!isDex(bytes)) return false
        val sig = computeSignature(bytes)
        val sigOk = bytes.copyOfRange(SIGNATURE_OFF, SIGNATURE_OFF + SIGNATURE_LEN).contentEquals(sig)
        val stored = readIntLE(bytes, CHECKSUM_OFF).toLong() and 0xffffffffL
        return sigOk && stored == computeChecksum(bytes)
    }

    /** 返回修好头部的副本（不修改入参）。 */
    fun patched(bytes: ByteArray): ByteArray {
        require(isDex(bytes)) { "不是合法 dex（magic/大小不符）" }
        val out = bytes.copyOf()
        // 先写 signature，再基于新内容算 checksum
        computeSignature(out).copyInto(out, SIGNATURE_OFF, 0, SIGNATURE_LEN)
        writeIntLE(out, CHECKSUM_OFF, computeChecksum(out))
        return out
    }

    fun fixFile(file: File): Boolean {
        val bytes = file.readBytes()
        if (!isDex(bytes)) return false
        if (verify(bytes)) return true
        file.writeBytes(patched(bytes))
        return verify(file.readBytes())
    }

    /** 修复目录下所有 .dex；返回统计。 */
    fun fixDirectory(dir: File): FixResult {
        val dexes = dir.listFiles { f -> f.isFile && f.name.endsWith(".dex", ignoreCase = true) }.orEmpty()
        var fixed = 0; var ok = 0; var fail = 0
        val names = mutableListOf<String>()
        dexes.forEach { f ->
            val before = runCatching { f.readBytes() }.getOrNull()
            if (before == null || !isDex(before)) { fail++; return@forEach }
            if (verify(before)) { ok++; return@forEach }
            val success = runCatching { f.writeBytes(patched(before)); verify(f.readBytes()) }.getOrDefault(false)
            if (success) { fixed++; names.add(f.name) } else fail++
        }
        return FixResult(fixed, ok, fail, names)
    }

    private fun readIntLE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8) or
            ((b[off + 2].toInt() and 0xff) shl 16) or ((b[off + 3].toInt() and 0xff) shl 24)

    private fun writeIntLE(b: ByteArray, off: Int, v: Long) {
        val x = v.toInt()
        b[off] = x.toByte(); b[off + 1] = (x ushr 8).toByte()
        b[off + 2] = (x ushr 16).toByte(); b[off + 3] = (x ushr 24).toByte()
    }
}
