package com.mobileagent.tools.apk

/** DEX 头解析结果（只要头部那几个计数，用于分诊：类/方法规模）。 */
data class DexInfo(
    val version: Int,
    val fileSize: Long,
    val stringIds: Int,
    val typeIds: Int,
    val protoIds: Int,
    val fieldIds: Int,
    val methodIds: Int,
    val classDefs: Int,
)

/** APK/DEX 的纯解析逻辑（不碰 Android API，方便单测）。 */
object ApkInspect {

    /** DEX magic = "dex\n" + 3 位版本 + "\0"，头部小端 u4 计数。 */
    fun parseDexHeader(bytes: ByteArray): DexInfo? {
        if (bytes.size < 112) return null
        if (bytes[0] != 'd'.code.toByte() || bytes[1] != 'e'.code.toByte() ||
            bytes[2] != 'x'.code.toByte() || bytes[3] != '\n'.code.toByte()
        ) {
            return null
        }
        val version = String(bytes, 4, 3).trim().toIntOrNull() ?: return null
        fun u4(off: Int): Int =
            (bytes[off].toInt() and 0xFF) or
                ((bytes[off + 1].toInt() and 0xFF) shl 8) or
                ((bytes[off + 2].toInt() and 0xFF) shl 16) or
                ((bytes[off + 3].toInt() and 0xFF) shl 24)
        return DexInfo(
            version = version,
            fileSize = u4(32).toLong() and 0xFFFFFFFFL,
            stringIds = u4(56),
            typeIds = u4(64),
            protoIds = u4(72),
            fieldIds = u4(80),
            methodIds = u4(88),
            classDefs = u4(96),
        )
    }

    /** 条目名的第一层目录：classes.dex → "classes"、"assets/x" → "assets"、根文件 → "(根目录)"。 */
    fun topLevel(name: String): String {
        val i = name.indexOf('/')
        return if (i <= 0) "(根目录)" else name.substring(0, i)
    }

    fun human(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format("%.2f GB", bytes / 1073741824.0)
        bytes >= 1024L * 1024 -> String.format("%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format("%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
