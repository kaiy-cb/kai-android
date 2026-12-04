package com.mobileagent.util

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.util.zip.GZIPInputStream

/**
 * 内置 Linux 环境用的 **tar.gz 解压器**（纯 Kotlin，不依赖设备上的 tar 命令）。
 *
 * 为什么不直接调设备里的 tar（真机教训换来的决定）：
 * - toybox / busybox 的 tar 旗标支持随 ROM 而变（有的没有 -z、有的不认 --exclude），
 *   真机上"解压一半失败"会留下半死的 rootfs —— 这是安装器最难排查的状态；
 * - 在**进程内**解压可以精确控制安全边界（见下），并能用 JVM 单测覆盖每个分支。
 *
 * 安全边界（对齐项目的路径穿越纪律）：
 * - 每条路径先规范化：去掉 "./" 前缀，拒绝绝对路径与 "..";
 * - 写入前对"解析过符号链接后的真实路径"做包含校验 —— 恶意 tar 想用
 *   "先放一个指向外部的符号链接、再往里写文件"逃逸目录，会被拦下（跳过并计数）。
 *
 * 支持：ustar 头、GNU 长名（'L'/'K'）、pax 扩展头（'x' 的 path/size/linkpath）、
 * 普通文件 / 目录 / 符号链接 / 硬链接（硬链接失败退化为复制）；设备节点等一律跳过
 * （Ubuntu base 的 tar 实测 0 个设备节点）。
 */
object TarGzExtractor {

    data class Stats(
        val files: Int = 0,
        val dirs: Int = 0,
        val symlinks: Int = 0,
        val hardlinks: Int = 0,
        val skipped: Int = 0,
        val bytes: Long = 0,
    )

    /** 链接创建策略：真机走 java.nio；单测注入假实现（Windows 建符号链接要特权，不能测真建）。 */
    interface Linker {
        fun symlink(target: String, link: File)

        fun hardlink(target: File, link: File)
    }

    /** 默认实现：Android / Linux 上直接建符号链接与硬链接。 */
    object NioLinker : Linker {
        override fun symlink(target: String, link: File) {
            Files.createSymbolicLink(link.toPath(), Paths.get(target))
        }

        override fun hardlink(target: File, link: File) {
            Files.createLink(link.toPath(), target.toPath())
        }
    }

    fun extract(
        gzipStream: InputStream,
        destDir: File,
        stripComponents: Int = 0,
        linker: Linker = NioLinker,
    ): Stats {
        if (!destDir.exists() && !destDir.mkdirs()) throw java.io.IOException("无法创建目录：$destDir")
        val gz = GZIPInputStream(gzipStream, 64 * 1024)
        var stats = Stats()
        val destCanon = destDir.canonicalPath

        // GNU 长名 / pax 扩展头会出现在"目标条目"的前一条，这里暂存
        var pendingName: String? = null
        var pendingLinkName: String? = null
        var pendingSize: Long? = null

        val header = ByteArray(512)
        while (true) {
            if (!readFully(gz, header)) break
            if (header.all { it == 0.toByte() }) break // 两个全零块 = 结束

            var name = readString(header, 0, 100)
            val mode = readOctal(header, 100, 8)
            var size = readOctal(header, 124, 12)
            val type = header[156].toInt().toChar()
            var linkName = readString(header, 157, 100)
            val magic = readString(header, 257, 6)
            if (magic.startsWith("ustar")) {
                val prefix = readString(header, 345, 155)
                if (prefix.isNotEmpty()) name = "$prefix/$name"
            }

            // ---- 元数据条目（不落盘，只影响下一条） ----
            when (type) {
                'L' -> { // GNU longname
                    pendingName = readDataAsString(gz, size)
                    continue
                }
                'K' -> { // GNU longlink
                    pendingLinkName = readDataAsString(gz, size)
                    continue
                }
                'x', 'g' -> { // pax 扩展头
                    val records = readDataAsString(gz, size)
                    for (line in records.split('\n')) {
                        val kv = line.substringAfter(' ', "").takeIf { it.contains('=') } ?: continue
                        when (kv.substringBefore('=')) {
                            "path" -> pendingName = kv.substringAfter('=')
                            "linkpath" -> pendingLinkName = kv.substringAfter('=')
                            "size" -> kv.substringAfter('=').toLongOrNull()?.let { pendingSize = it }
                        }
                    }
                    continue
                }
            }

            // 应用暂存的元数据
            pendingName?.let { name = it; pendingName = null }
            pendingLinkName?.let { linkName = it; pendingLinkName = null }
            pendingSize?.let { size = it; pendingSize = null }

            // 跳过数据体的辅助函数（文件类型已处理过内容的不再调用）
            var dataConsumed = false
            fun skipData() {
                if (!dataConsumed) { skipFully(gz, paddedSize(size)); dataConsumed = true }
            }

            // ---- 路径规范化 + 组件剥离 ----
            val relative = normalize(name, stripComponents)
            if (relative == null) {
                skipData(); stats = stats.copy(skipped = stats.skipped + 1); continue
            }

            val fileType = when {
                type == '5' || name.endsWith('/') -> '5'
                type == '2' -> '2'
                type == '1' -> '1'
                type == '0' || type == '\u0000' -> '0'
                else -> type // 其余（设备节点/稀疏等）一律跳过
            }

            // ---- 目录 ----
            if (fileType == '5') {
                val target = File(destDir, relative)
                if (!contained(target, destCanon)) { stats = stats.copy(skipped = stats.skipped + 1); continue }
                target.mkdirs()
                applyExecBits(target, mode)
                stats = stats.copy(dirs = stats.dirs + 1)
                continue
            }

            // 仅这四种类型有数据体需要处理
            if (fileType !in charArrayOf('0', '2', '1')) {
                skipData(); stats = stats.copy(skipped = stats.skipped + 1); continue
            }

            val target = File(destDir, relative)
            // 关键防线：解析符号链接后的真实路径必须仍在目标目录内
            if (!contained(target, destCanon)) {
                skipData(); stats = stats.copy(skipped = stats.skipped + 1); continue
            }
            target.parentFile?.mkdirs()

            when (fileType) {
                '0' -> {
                    try {
                        java.io.FileOutputStream(target).use { out ->
                            copyN(gz, out, size)
                        }
                        applyExecBits(target, mode)
                        stats = stats.copy(files = stats.files + 1, bytes = stats.bytes + size)
                    } catch (t: Throwable) {
                        stats = stats.copy(skipped = stats.skipped + 1)
                    }
                    dataConsumed = true
                    skipFully(gz, padOf(size))
                }

                '2' -> {
                    // 符号链接的目标按原样保存（绝对路径的语义在 guest 内成立，宿主上悬空无害）
                    val ok = runCatching { linker.symlink(linkName, target); true }.getOrDefault(false)
                    if (ok) stats = stats.copy(symlinks = stats.symlinks + 1)
                    else stats = stats.copy(skipped = stats.skipped + 1)
                }

                '1' -> {
                    val source = normalize(linkName, stripComponents)
                    val sourceFile = source?.let { File(destDir, it) }
                    val ok = sourceFile != null && contained(sourceFile, destCanon) && sourceFile.isFile &&
                        runCatching { linker.hardlink(sourceFile, target); true }.getOrDefault(false)
                    if (ok) {
                        stats = stats.copy(hardlinks = stats.hardlinks + 1)
                    } else {
                        // 退化：直接复制内容（Android 上 Files.createLink 偶有受限）
                        val copied = sourceFile?.takeIf { it.isFile }?.let { src ->
                            runCatching {
                                src.copyTo(target, overwrite = true)
                                applyExecBits(target, mode)
                                true
                            }.getOrDefault(false)
                        } ?: false
                        if (copied) stats = stats.copy(files = stats.files + 1, bytes = stats.bytes + sourceFile.length())
                        else stats = stats.copy(skipped = stats.skipped + 1)
                    }
                }
            }
        }
        return stats
    }

    // ---------- 路径与字节工具 ----------

    /** 去掉 "./"、剥离前 N 个组件；拒绝绝对路径与 ".."；空结果返回 null（跳过）。 */
    internal fun normalize(raw: String, stripComponents: Int): String? {
        var p = raw.trim()
        while (p.startsWith("./")) p = p.substring(2)
        if (p.startsWith('/')) return null
        val parts = p.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." }) return null
        val kept = if (stripComponents > 0) parts.drop(stripComponents) else parts
        return kept.takeIf { it.isNotEmpty() }?.joinToString("/")
    }

    /** 目标路径（解析符号链接后）必须仍在 dest 目录内 —— 防"符号链接 + 写入"逃逸。 */
    private fun contained(target: File, destCanon: String): Boolean {
        val canon = runCatching { target.canonicalPath }.getOrElse { return false }
        return canon == destCanon || canon.startsWith(destCanon + File.separator)
    }

    private fun applyExecBits(file: File, mode: Long) {
        val ownerExec = (mode and 0b001_000_000) != 0L || (mode and 0b000_001_000) != 0L
        if (ownerExec) runCatching { file.setExecutable(true, false) }
        // 目录没有可执行位就进不去：目录一律补上
        if (file.isDirectory) runCatching { file.setExecutable(true, false) }
    }

    private fun readFully(ins: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = ins.read(buf, off, buf.size - off)
            if (n < 0) return false // 流结束（含尾部不完整块，按结束容错处理）
            off += n
        }
        return true
    }

    private fun readString(buf: ByteArray, off: Int, len: Int): String {
        var end = off
        val max = off + len
        while (end < max && buf[end] != 0.toByte()) end++
        return String(buf, off, end - off, Charsets.UTF_8)
    }

    /** 八进制字段（可能带 NUL / 空格）。GNU base-256（首字节高位）本仓库的 tar 不用，遇也当 0。 */
    private fun readOctal(buf: ByteArray, off: Int, len: Int): Long {
        if (buf[off].toInt() and 0x80 != 0) return 0
        val s = readString(buf, off, len).trim()
        return s.toLongOrNull(8) ?: 0L
    }

    private fun paddedSize(size: Long): Long = if (size % 512 == 0L) size else size + (512 - size % 512)

    private fun padOf(size: Long): Long = paddedSize(size) - size

    private fun skipFully(ins: InputStream, n: Long) {
        var left = n
        val buf = ByteArray(8192)
        while (left > 0) {
            val r = ins.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (r < 0) return
            left -= r
        }
    }

    private fun copyN(ins: InputStream, out: OutputStream, n: Long) {
        var left = n
        val buf = ByteArray(64 * 1024)
        while (left > 0) {
            val r = ins.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (r < 0) throw java.io.EOFException("tar 数据提前结束（缺 $left 字节）")
            out.write(buf, 0, r)
            left -= r
        }
    }

    private fun readDataAsString(ins: InputStream, size: Long): String {
        if (size <= 0 || size > 1024 * 1024) {
            skipFully(ins, paddedSize(size.coerceAtLeast(0)))
            return ""
        }
        val buf = ByteArray(size.toInt())
        readFully(ins, buf)
        skipFully(ins, padOf(size))
        return String(buf, Charsets.UTF_8).trim('\u0000')
    }
}
