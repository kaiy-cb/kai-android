package com.mobileagent.tools.apk

import java.io.File
import java.util.zip.ZipFile

/** APK 里一个条目的最小快照（名字/大小/压缩后大小/CRC）。 */
data class ApkEntry(
    val name: String,
    val size: Long,
    val compressedSize: Long,
    val crc: Long,
)

data class ApkChanged(val name: String, val oldSize: Long, val newSize: Long)

/** 两版 APK 的差异（纯数据，可单测）。 */
data class ApkDiff(
    val added: List<ApkEntry>,
    val removed: List<ApkEntry>,
    val changed: List<ApkChanged>,
    val sameCount: Int,
) {
    val totalChanges: Int get() = added.size + removed.size + changed.size

    fun summary(maxEach: Int = 40): String {
        if (totalChanges == 0) return "两版内容完全一致（$sameCount 个条目无差异）"
        val sb = StringBuilder()
        sb.appendLine("条目差异：新增 ${added.size}、删除 ${removed.size}、变化 ${changed.size}（相同 $sameCount）")
        if (added.isNotEmpty()) {
            sb.appendLine("新增：")
            added.take(maxEach).forEach { sb.appendLine("  + ${it.name}（${it.size} B）") }
            if (added.size > maxEach) sb.appendLine("  … 其余 ${added.size - maxEach} 条略")
        }
        if (removed.isNotEmpty()) {
            sb.appendLine("删除：")
            removed.take(maxEach).forEach { sb.appendLine("  - ${it.name}（${it.size} B）") }
            if (removed.size > maxEach) sb.appendLine("  … 其余 ${removed.size - maxEach} 条略")
        }
        if (changed.isNotEmpty()) {
            sb.appendLine("变化：")
            changed.take(maxEach).forEach { sb.appendLine("  ~ ${it.name}（${it.oldSize} B → ${it.newSize} B）") }
            if (changed.size > maxEach) sb.appendLine("  … 其余 ${changed.size - maxEach} 条略")
        }
        return sb.toString().trimEnd()
    }
}

/** APK 版本对比：按 zip 条目名比较（大小/CRC 任一变化算改变）。 */
object ApkZipDiff {

    fun readEntries(file: File): List<ApkEntry> = ZipFile(file).use { zip ->
        zip.entries().asSequence().map { e ->
            ApkEntry(name = e.name, size = e.size.coerceAtLeast(0), compressedSize = e.compressedSize.coerceAtLeast(0), crc = e.crc)
        }.toList()
    }

    fun compare(old: List<ApkEntry>, new: List<ApkEntry>): ApkDiff {
        val oldMap = old.associateBy { it.name }
        val newMap = new.associateBy { it.name }
        val added = new.filter { it.name !in oldMap }
        val removed = old.filter { it.name !in newMap }
        val changed = new.mapNotNull { n ->
            val o = oldMap[n.name] ?: return@mapNotNull null
            if (o.size != n.size || o.crc != n.crc) ApkChanged(n.name, o.size, n.size) else null
        }
        val same = new.count { n -> oldMap[n.name]?.let { it.size == n.size && it.crc == n.crc } == true }
        return ApkDiff(added = added, removed = removed, changed = changed, sameCount = same)
    }
}
