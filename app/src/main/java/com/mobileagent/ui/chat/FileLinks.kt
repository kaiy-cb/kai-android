package com.mobileagent.ui.chat

import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.core.content.FileProvider
import java.io.File

/**
 * 把回复里出现的文件路径变成「可点开」的文件卡片。
 *
 * 背景（用户反馈）：任务生成文件后模型往往只给一个路径，用户还得自己去文件管理器里翻。
 * 现在直接在消息下方列出文件，点一下弹系统「打开方式」选择器。
 *
 * 真机反馈的第二个问题：**只有 .txt / .png 这类弹得出来，APK、.so、编译产物弹不出来**。
 * 根因不是"只支持文件"，而是这里的**扩展名白名单太窄**——.so / .dex / .elf / .aab 这些
 * 压根没在名单里，正则就抽不出来。现在按「Android 上真实会产出的东西」把名单补全，
 * 并给每类配一个图标，一眼能看出这是什么。
 *
 * [extract] 是纯函数，可单测。
 */
object FileLinks {

    /** 按类别分组，便于维护与解释（正则里会拍平）。 */
    private val EXT_BY_KIND: Map<Kind, List<String>> = mapOf(
        Kind.APP to listOf("apk", "aab", "apks", "xapk", "apkm"),
        Kind.BINARY to listOf("so", "dex", "odex", "vdex", "oat", "elf", "bin", "img", "ko", "jar"),
        Kind.ARCHIVE to listOf("zip", "tar", "gz", "tgz", "xz", "bz2", "7z", "rar", "zst"),
        Kind.IMAGE to listOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "heic", "ico"),
        Kind.VIDEO to listOf("mp4", "mkv", "mov", "avi", "webm", "3gp", "ts"),
        Kind.AUDIO to listOf("mp3", "wav", "m4a", "ogg", "flac", "aac", "opus", "amr"),
        Kind.DOC to listOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "csv", "epub"),
        // 网页产物（生成的 html 报告、抓下来的页面）——老名单里有，重写时漏过一次，别再删
        Kind.TEXT to listOf("txt", "md", "log", "rtf", "html", "htm"),
        Kind.CODE to listOf(
            "kt", "kts", "java", "py", "js", "mjs", "ts", "tsx", "jsx", "c", "h", "hpp", "cpp", "cc",
            "go", "rs", "rb", "php", "swift", "cs", "lua", "sh", "bash", "zsh", "bat", "ps1",
            "sql", "smali", "patch", "diff", "css", "scss", "vue", "svelte",
        ),
        Kind.CONFIG to listOf("json", "xml", "yaml", "yml", "toml", "ini", "conf", "properties", "gradle"),
        Kind.DATA to listOf("db", "sqlite", "sqlite3", "pb", "dat", "proto"),
    )

    /** 文件大类：决定图标与打开方式。 */
    enum class Kind {
        APP, BINARY, ARCHIVE, IMAGE, VIDEO, AUDIO, DOC, TEXT, CODE, CONFIG, DATA, OTHER;

        val label: String
            get() = when (this) {
                APP -> "安装包"
                BINARY -> "二进制/库"
                ARCHIVE -> "压缩包"
                IMAGE -> "图片"
                VIDEO -> "视频"
                AUDIO -> "音频"
                DOC -> "文档"
                TEXT -> "文本"
                CODE -> "代码"
                CONFIG -> "配置"
                DATA -> "数据"
                OTHER -> "文件"
            }
    }

    private val EXT_TO_KIND: Map<String, Kind> =
        EXT_BY_KIND.entries.flatMap { (kind, exts) -> exts.map { it to kind } }.toMap()

    /** 也支持两段后缀（.tar.gz），kindOf 与 knownExtension 都按"最长优先"匹配。 */
    private val EXT_TO_KIND_SEGMENTED: Set<String> = EXT_TO_KIND.keys

    /**
     * 匹配手机上真实存在的绝对路径。
     *
     * 前缀覆盖 /sdcard、/storage/…、/data/…（含 /data/user/0）、/system、/mnt、/vendor、/apex；
     * 结尾要求「扩展名 + 非路径字符」，避免把 /sdcard/a.txt/ 这种中间片段也算进来。
     */
    /**
     * 候选路径：**只认目录前缀 + 一段非空白字符**，扩展名不在这里判。
     *
     * 为什么不把扩展名写进同一个正则（真机踩过）：名单里同时有 .h 和 .html、.ts 和 .tsx 时，
     * 单个正则要靠回溯才能选对后缀，实测会把 "page.html" 截成 "page.h"、甚至整条匹配不上。
     * 拆成「先取候选 → 再按后缀表校验」就没有这个问题，而且**零回溯、不会卡**。
     *
     * 排除集里除了空白和成对符号，还必须带上**中文标点与 markdown 记号**：
     * - 中文标点：否则「/sdcard/a.pdf」，会把 」 和 ，吃进候选，后缀校验失败 → 整条丢掉；
     * - markdown（`` ` `` / `*` / `|` / `~`）：否则 **加粗或代码块里的路径**（**`/sdcard/x.zip`**）
     *   会把尾部的 `` ` `` 和 `**` 吃进候选 —— 真机翻车：打包结果 zip 的路径就是这么消失的
     *   （最终回复里路径明明在，卡片却一个都没有）；
     * - ASCII 逗号/分号/冒号/感叹号/问号：中文写作里也常见 "/sdcard/a.zip, 然后…" 这种夹在句子里的写法。
     */
    private val CANDIDATE_RE = Regex(
        """(?<![\w/\-])/(?:sdcard|storage|data|system|vendor|apex|mnt|product)[^\s"'()\[\]{}<>，。；、！？：」「『』（）“”‘’`*|~^=#,;:!?]*""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * 结尾残渣防御：即使正则漏掉某种记号（或在别处复用候选），也能把句号、引号这类
     * 「不可能是文件名一部分」的尾巴削掉再判扩展名。注意只削尾巴、不动中间字符。
     */
    private const val TRAILING_JUNK = "`*|~^,;:!?.\"'<>）】」』)]}"

    private fun trimTrailingJunk(raw: String): String {
        var s = raw
        while (s.isNotEmpty() && s.last() in TRAILING_JUNK) s = s.dropLast(1)
        return s
    }

    /** 从候选里取"真正的文件名后缀"：最多 3 段（覆盖 a.tar.gz），逐段回退直到命中已知后缀。 */
    private fun knownExtension(candidate: String): String? {
        val fileName = candidate.substringAfterLast('/')
        val parts = fileName.split('.')
        if (parts.size < 2) return null
        // 从最长后缀开始试：a.tar.gz → tar.gz → gz
        for (take in minOf(2, parts.size - 1) downTo 1) {
            val ext = parts.takeLast(take).joinToString(".").lowercase()
            if (ext in EXT_TO_KIND) return ext
        }
        return null
    }

    /**
     * 从一段文本里抽出可点击的文件路径：去重、保持出现顺序、最多 12 个。
     *
     * **不再按"文件必须已存在"过滤**——路径可能指向刚被移动/删除的东西，
     * 卡片照样有用（点开失败会给「已复制路径」的提示）。但调用方可以用 [exists] 标注状态。
     */
    fun extract(text: String): List<String> =
        CANDIDATE_RE.findAll(text)
            .map { trimTrailingJunk(it.value) }
            .filter { it.length > 1 && knownExtension(it) != null }
            .distinct()
            .take(12)
            .toList()

    /**
     * 找文本里的「裸文件名」：带已知扩展名、但不是完整绝对路径的（如「打包完成：WallOfInsanity.zip」）。
     * 用于把回复里提到的文件**对回本轮工具实际产生的路径**（见 [resolveMentions]）。
     *
     * 只看 ASCII 文件名（真机上的产物基本都是）：
     * - 起始字符前不能是单词字符/点/斜杠/短横 —— 排除「绝对路径的尾巴」和「更长的词的一部分」；
     * - 结束要求「已知扩展名」—— `v1.34`、`3.14` 这类版本号自然被过滤。
     */
    private val BARE_NAME_RE = Regex("""(?<![\w/.\-])([A-Za-z0-9_][A-Za-z0-9_.\-]{0,80}\.[A-Za-z0-9]{1,6})""")

    fun extractBareNames(text: String): List<String> =
        BARE_NAME_RE.findAll(text)
            .map { trimTrailingJunk(it.value) }
            .filter { it.isNotBlank() && '/' !in it && knownExtension(it) != null }
            .distinct()
            .take(12)
            .toList()

    /**
     * 把文本里提到的裸文件名解析成真实路径（对 [knownPaths] 按 basename 匹配、忽略大小写；
     * 返回顺序 = 在文本里出现的顺序；重名取**最后出现**的路径——通常是本轮最新产物）。
     * 只回报能对上的：对不上宁可不给卡片，绝不瞎猜一个路径出来。
     */
    fun resolveMentions(text: String, knownPaths: Collection<String>): List<String> {
        if (knownPaths.isEmpty()) return emptyList()
        val index = knownPaths.associateBy { it.substringAfterLast('/').lowercase() }
        val out = LinkedHashSet<String>()
        extractBareNames(text).forEach { name ->
            index[name.lowercase()]?.let { out.add(it) }
        }
        return out.toList()
    }

    fun kindOf(path: String): Kind {
        // 多段后缀优先（a.tar.gz 归"压缩包"）
        val fileName = path.substringAfterLast('/')
        val parts = fileName.split('.')
        for (take in minOf(2, parts.size - 1) downTo 1) {
            val ext = parts.takeLast(take).joinToString(".").lowercase()
            EXT_TO_KIND[ext]?.let { return it }
        }
        return Kind.OTHER
    }

    /** 一眼看出这是什么类型的文件。 */
    fun iconFor(path: String): ImageVector = when (kindOf(path)) {
        Kind.APP -> Icons.Default.Android
        Kind.BINARY -> Icons.Default.Memory
        Kind.ARCHIVE -> Icons.Default.Archive
        Kind.IMAGE -> Icons.Default.Image
        Kind.VIDEO -> Icons.Default.Movie
        Kind.AUDIO -> Icons.Default.MusicNote
        Kind.DOC -> Icons.Default.PictureAsPdf
        Kind.CODE -> Icons.Default.Code
        Kind.CONFIG -> Icons.Default.Code
        Kind.TEXT -> Icons.Default.Description
        Kind.DATA -> Icons.Default.Description
        Kind.OTHER -> Icons.Default.Description
    }

    fun exists(path: String): Boolean = runCatching { File(path).isFile }.getOrDefault(false)

    /** 人类可读的大小；读不到返回 null（卡片上就不显示）。 */
    fun sizeText(path: String): String? {
        val len = runCatching { File(path).length() }.getOrNull() ?: return null
        if (len <= 0) return null
        return when {
            len >= 1024L * 1024 * 1024 -> String.format("%.2f GB", len / 1073741824.0)
            len >= 1024L * 1024 -> String.format("%.1f MB", len / 1048576.0)
            len >= 1024 -> String.format("%.1f KB", len / 1024.0)
            else -> "$len B"
        }
    }

    fun mimeOf(path: String): String {
        val ext = path.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "apk" -> "application/vnd.android.package-archive"
            // .so / .dex / .elf：没有系统处理器，给通用类型让选择器正常弹（或干脆只让用户复制路径）
            "so", "dex", "odex", "vdex", "oat", "elf", "bin", "ko" -> "application/octet-stream"
            "txt", "log", "md", "csv", "json", "xml", "yaml", "yml", "toml", "ini", "conf",
            "properties", "gradle", "kt", "kts", "java", "py", "js", "ts", "sh", "smali",
            "patch", "diff",
            -> "text/plain"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
        }
    }

    /** 用系统「打开方式」选择器打开文件；返回 false 表示该路径打不开（调用方应给提示）。 */
    fun open(context: Context, path: String): Boolean {
        val file = File(path)
        if (!file.exists()) return false
        return runCatching {
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, mimeOf(path))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(Intent.createChooser(intent, "打开方式"))
            true
        }.getOrDefault(false)
    }

    /**
     * 二进制/库这类**没有 App 能打开**的文件：直接弹「复制路径 / 用文本查看器试试」不合适，
     * 交给调用方决定怎么提示。返回 true 表示"系统多半没有处理器"。
     */
    fun likelyUnopenable(path: String): Boolean =
        kindOf(path) == Kind.BINARY || path.substringAfterLast('.', "").lowercase() in setOf("dex", "odex", "vdex", "elf", "bin", "ko")
}
