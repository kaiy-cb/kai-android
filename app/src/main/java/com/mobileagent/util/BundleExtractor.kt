package com.mobileagent.util

import java.io.File
import java.io.InputStream
import java.nio.charset.Charset
import java.util.zip.ZipInputStream

/**
 * 内容包解压器：按文件魔数自动识别 **zip** 与 **tar.gz**，解到目标目录。
 *
 * 为什么要有它（用户要求）："我把技能文件夹压缩成压缩包直接上传，客户端收到自动解压"——
 * 用户不该被迫用仓库里的打包脚本。zip 是 Windows/macOS/Linux 都会用的压缩格式，
 * tar.gz 保留兼容（服务器上已有旧版包）。
 *
 * zip 的两个真机级细节：
 * - **中文文件名编码**：Windows 资源管理器压缩的 zip 常用系统 ANSI（中文 = GBK/CP936）
 *   且不置 UTF-8 标志位——先按 UTF-8 解，发现文件名出现替换符（乱码痕迹）就整个重来一次
 *   按 GBK 解（数据量 MB 级，重来的成本可忽略）；
 * - **安全边界与 tar 同口径**（路径穿越/绝对路径/符号链接逃逸全部拦截），
 *   跳过 macOS 打包垃圾（__MACOSX/、.DS_Store、隐藏文件）与目录穿越条目。
 */
object BundleExtractor {

    /** 解压结果；null 键字段与 TarGzExtractor.Stats 对齐，附带格式名便于日志。 */
    data class Result(val format: String, val files: Int, val dirs: Int, val skipped: Int)

    /**
     * 解压 [bundle] 到 [destDir]。返回 null = 不认识的格式（既不是 zip 也不是 gzip）。
     * 附带防御：解出的文件数上限（防 zip 炸弹把手机塞爆）。
     */
    fun extract(bundle: File, destDir: File): Result? {
        val magic = ByteArray(4)
        val read = bundle.inputStream().use { it.read(magic) }
        if (read < 2) return null
        return when {
            // PK\x03\x04（也接受 PK\x05\x06 空档目录开头的 zip）
            read >= 4 && magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte() &&
                (magic[2] == 0x03.toByte() || magic[2] == 0x05.toByte()) -> extractZip(bundle, destDir)

            // \x1f\x8b = gzip（tar.gz）
            magic[0] == 0x1f.toByte() && magic[1] == 0x8b.toByte() -> {
                val stats = bundle.inputStream().use { TarGzExtractor.extract(it, destDir) }
                Result("tar.gz", stats.files, stats.dirs, stats.skipped)
            }

            else -> null
        }
    }

    // ---------- zip ----------

    private const val MAX_FILES = 5000

    private fun extractZip(bundle: File, destDir: File): Result {
        // UTF-8 先试。GBK 编码的中文名有两种暴露方式（实现差异）：
        // JVM 上 ZipInputStream 直接抛 IllegalArgumentException（malformed input），
        // Android 上可能回落到替换符——两条路都当"用 GBK 重来"的信号。
        var stats = try {
            extractZipOnce(bundle, destDir, Charsets.UTF_8)
        } catch (t: IllegalArgumentException) {
            ZipStats(0, 0, 0, garbled = true)
        }
        if (stats.garbled) {
            destDir.deleteRecursively()
            destDir.mkdirs()
            stats = runCatching { extractZipOnce(bundle, destDir, Charset.forName("GBK")) }
                .getOrDefault(ZipStats(0, 0, 0, false))
        }
        return Result("zip", stats.files, stats.dirs, stats.skipped)
    }

    private class ZipStats(val files: Int, val dirs: Int, val skipped: Int, val garbled: Boolean)

    private fun extractZipOnce(bundle: File, destDir: File, charset: Charset): ZipStats {
        if (!destDir.exists() && !destDir.mkdirs()) {
            return ZipStats(0, 0, 0, false)
        }
        val destCanon = destDir.canonicalPath
        var files = 0
        var dirs = 0
        var skipped = 0
        bundle.inputStream().use { raw ->
            ZipInputStream(raw.buffered(64 * 1024), charset).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name
                    // 乱码检测：UTF-8 解失败会产生替换符 → 整体作废，改用 GBK 重来
                    if (name.contains('\uFFFD')) {
                        return ZipStats(files, dirs, skipped, garbled = true)
                    }
                    // macOS 打包垃圾与隐藏文件：跳过（兼容用户直接压缩的 zip）
                    val baseName = name.substringAfterLast('/')
                    if (name.startsWith("__MACOSX/") || baseName.startsWith(".")) {
                        zip.closeEntry()
                        skipped++
                        continue
                    }
                    val relative = normalize(name)
                    if (relative == null) {
                        zip.closeEntry()
                        skipped++
                        continue
                    }
                    if (files >= MAX_FILES) {
                        zip.closeEntry()
                        skipped++
                        continue
                    }
                    if (entry.isDirectory || name.endsWith("/")) {
                        val target = File(destDir, relative)
                        if (!contained(target, destCanon)) {
                            skipped++
                        } else {
                            target.mkdirs()
                            dirs++
                        }
                        zip.closeEntry()
                        continue
                    }
                    val target = File(destDir, relative)
                    if (!contained(target, destCanon)) {
                        zip.closeEntry()
                        skipped++
                        continue
                    }
                    target.parentFile?.mkdirs()
                    val ok = runCatching {
                        target.outputStream().use { out -> zip.copyTo(out) }
                        true
                    }.getOrDefault(false)
                    if (ok) files++ else skipped++
                    zip.closeEntry()
                }
            }
        }
        return ZipStats(files, dirs, skipped, garbled = false)
    }

    /**
     * zip 条目路径规范化：剥 ./、拒绝绝对路径与 ..、拒绝反斜杠（Windows 压缩工具可能带）。
     * 与 [TarGzExtractor.normalize] 同一口径。
     */
    internal fun normalize(raw: String): String? {
        var p = raw.trim().replace('\\', '/')
        while (p.startsWith("./")) p = p.substring(2)
        if (p.startsWith('/')) return null
        val parts = p.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." }) return null
        return parts.takeIf { it.isNotEmpty() }?.joinToString("/")
    }

    /** 解析符号链接后的真实路径必须仍在目标目录内（防"符号链接 + 写入"逃逸）。 */
    private fun contained(target: File, destCanon: String): Boolean {
        val canon = runCatching { target.canonicalPath }.getOrElse { return false }
        return canon == destCanon || canon.startsWith(destCanon + File.separator)
    }
}
