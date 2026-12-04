package com.mobileagent.tools

import java.io.File

/**
 * Agent 工具箱的目录规范（用户要求：一个工具一个文件夹，不要全平铺在 bin/ 下）。
 *
 *   files/bin/frida/frida-server      二进制本体
 *   files/bin/frida/frida-env.sh      同一个工具的配套脚本 / 配置
 *   files/bin/frida/tool.json         来源与安装时间（可追溯）
 *
 * 每个含可执行文件的子目录都会自动进 PATH，所以装完照样能直接按名字调用。
 */
object Toolbox {

    /** 工具箱根目录（不存在就建）。 */
    fun root(context: android.content.Context): File =
        File(context.filesDir, "bin").also { runCatching { it.mkdirs() } }

    /** 目录名安全化：只留字母数字与连字符。 */
    fun slug(raw: String): String = raw.lowercase()
        .map { if (it.isLetterOrDigit()) it else '-' }
        .joinToString("")
        .trim('-')
        .replace(Regex("-+"), "-")
        .ifBlank { "tool" }
        .take(40)

    /** 从文件名猜"这属于哪个工具"：取第一个像样的词（frida-server-17.2 → frida）。 */
    fun toolKey(fileName: String): String {
        val stem = fileName.substringBeforeLast('.').ifBlank { fileName }
        val head = stem.split('-', '_', ' ', '.').firstOrNull { it.isNotBlank() && it.length >= 3 } ?: stem
        return slug(head)
    }

    fun toolDir(root: File, key: String): File = File(root, slug(key)).also { runCatching { it.mkdirs() } }

    /**
     * PATH 条目（历史接口，**包含工具箱根目录**）：工具箱根 + 每个含可执行文件的子目录。
     *
     * ⚠️ 组装真实执行环境的 PATH 请用 [safePathEntries]（审计 P0-9）：根目录里散落的同名文件
     * 会劫持 ls/dumpsys/pm 这类系统命令，所以执行路径不再把根目录放进去。
     */
    fun pathEntries(root: File): List<String> {
        val out = ArrayList<String>()
        out.add(root.absolutePath)
        out.addAll(safePathEntries(root))
        return out
    }

    /**
     * **安全** PATH 条目（审计 P0-9 / P0-4）：只放"含可执行文件的工具子目录"（含其 bin/ 子目录），
     * **不包含工具箱根**。
     *
     * 为什么：`files/bin` 根目录进 PATH 后，`cp payload files/bin/` 落一个叫 `ls`/`pm` 的文件，
     * 之后所有同名命令都会先命中攻击者二进制（审计 P0-9 的 PATH 劫持链）。
     * 一个工具一个文件夹的规范（[migrateFlatFiles] 会在启动时把散落文件收进子目录）让
     * "根目录不放可执行文件"成为常态，因此根目录不再需要进 PATH。
     */
    fun safePathEntries(root: File): List<String> {
        val out = ArrayList<String>()
        com.mobileagent.util.SafeFiles.listFiles(root)?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach { d ->
            if (hasExecutable(d)) out.add(d.absolutePath)
            val nested = File(d, "bin")
            if (nested.isDirectory && hasExecutable(nested)) out.add(nested.absolutePath)
        }
        return out
    }

    private fun hasExecutable(dir: File): Boolean =
        com.mobileagent.util.SafeFiles.listFiles(dir)?.any { it.isFile && it.canExecute() } == true

    /** 像文本（脚本）而不是二进制：迁移时需要在里面改绝对路径。 */
    private fun looksText(f: File): Boolean {
        if (!f.isFile || f.length() > 512 * 1024) return false
        val head = ByteArray(64)
        val n = runCatching { f.inputStream().use { it.read(head) } }.getOrDefault(0)
        if (n <= 0) return false
        return (0 until n).none { head[it] == 0.toByte() }
    }

    /**
     * 把工具箱根目录下散落的文件收进各自的文件夹：bin/frida-server → bin/frida/frida-server。
     * 脚本里写死的旧绝对路径会同步改写成新路径（否则 frida-env.sh 这类包装脚本会失效）。
     * 返回 旧绝对路径 to 新文件。
     */
    fun migrateFlatFiles(root: File): List<Pair<String, File>> {
        val loose = com.mobileagent.util.SafeFiles.listFiles(root)?.filter { it.isFile } ?: return emptyList()
        if (loose.isEmpty()) return emptyList()
        val folderOf = mergedKeys(loose)
        val moved = ArrayList<Pair<String, File>>()
        // 关键一步：先把散落文件改成临时名。
        // 否则遇到"文件名和工具文件夹同名"的情况（busybox → busybox/）根本建不出目录：
        // 那个路径已经被文件本身占着了。
        val staged = loose.sortedBy { it.name }.mapNotNull { f ->
            val tmp = File(root, ".migrating-" + f.name)
            if (runCatching { f.renameTo(tmp) }.getOrDefault(false)) Triple(tmp, f.name, f.absolutePath) else null
        }
        staged.forEach { (tmp, originalName, oldPath) ->
            val dest = File(toolDir(root, folderOf[originalName] ?: toolKey(originalName)), originalName)
            if (dest.exists()) {
                runCatching { tmp.renameTo(File(root, originalName)) }
                return@forEach
            }
            val ok = runCatching { tmp.renameTo(dest) }.getOrDefault(false) ||
                runCatching { tmp.copyTo(dest, overwrite = true); tmp.delete() }.getOrDefault(false)
            if (ok) moved.add(oldPath to dest) else runCatching { tmp.renameTo(File(root, originalName)) }
        }
        // 全部搬完之后再统一改写：脚本里可能引用的是**别的**文件（frida-env.sh 里写的是 frida-server 的绝对路径）
        val pathMap = moved.toMap()
        moved.forEach { (_, dest) ->
            if (!looksText(dest)) return@forEach
            runCatching {
                var text = dest.readText()
                var changed = false
                pathMap.forEach { (old, new) ->
                    if (text.contains(old)) { text = text.replace(old, new.absolutePath); changed = true }
                }
                if (changed) {
                    dest.writeText(text)
                    dest.setExecutable(true, false)
                }
            }
        }
        return moved
    }

    /**
     * 同一工具的文件名可能长短不一（frida-env.sh / frida-server / fridactl）：
     * 若某个 key 是另一个 key 的前缀（且不短于 4 个字符），归到短的那个，保证"一个工具一个文件夹"。
     */
    private fun mergedKeys(files: List<File>): Map<String, String> {
        val perFile = files.associate { it.name to toolKey(it.name) }
        val distinct = perFile.values.distinct().sortedBy { it.length }
        val resolved = HashMap<String, String>()
        distinct.forEach { k ->
            resolved[k] = distinct.firstOrNull { p -> p != k && k.startsWith(p) && p.length >= 4 } ?: k
        }
        return perFile.mapValues { (_, k) -> resolved[k] ?: k }
    }

    /** 在工具目录里记一份来源（哪来的、什么时候装的）。 */
    fun writeMeta(dir: File, name: String, sourceUrl: String?, note: String? = null) {
        runCatching {
            dir.mkdirs()
            val ts = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA)
                .format(java.util.Date())
            val sb = StringBuilder()
            sb.append("{\n")
            sb.append("  \"name\": \"").append(name.replace("\"", "'")).append("\",\n")
            if (sourceUrl != null) {
                sb.append("  \"source\": \"").append(sourceUrl.replace("\"", "'")).append("\",\n")
            }
            sb.append("  \"addedAt\": \"").append(ts).append("\"")
            if (note != null) {
                sb.append(",\n  \"note\": \"").append(note.replace("\"", "'")).append("\"")
            }
            sb.append("\n}\n")
            File(dir, "tool.json").writeText(sb.toString())
        }
    }
}
