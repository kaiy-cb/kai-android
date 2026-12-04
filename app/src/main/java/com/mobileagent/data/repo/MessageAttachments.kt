package com.mobileagent.data.repo

import com.mobileagent.data.db.MessageRow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/** 用户消息上附加的文件（区别于图片）：小文本内联内容，其余保存路径供 Agent 读取。 */
@Serializable
data class FileAttachment(
    val name: String,
    /** 本机可读路径（应用外部附件目录的拷贝），Agent 可用 read_file / run_shell 读取 */
    val path: String? = null,
    /** 文件原始大小（字节） */
    val size: Long = 0,
    /** 内联进模型上下文的文本内容（仅小文本文件；二进制/超大文件为 null） */
    val content: String? = null,
    /** 内容因超过内联上限被截断 */
    val truncated: Boolean = false,
) {
    fun humanSize(): String = when {
        size < 1024 -> "${size}B"
        size < 1024 * 1024 -> "${size / 1024}KB"
        else -> String.format(java.util.Locale.US, "%.1fMB", size / 1024.0 / 1024.0)
    }
}

/** 只把图片 base64 编码进 attachmentsJson（截图消息用）。 */
fun encodeImages(images: List<String>): String? = MessageAttachments.encode(images, emptyList())

/**
 * 消息附件（attachmentsJson 列）的编解码。
 *
 * 存储格式是混合 JSON 数组，向后兼容：
 * - 字符串元素 = 图片 base64（历史数据格式，保持不变）；
 * - 对象元素 = FileAttachment。
 */
object MessageAttachments {

    private val json = Json { ignoreUnknownKeys = true }
    private val stringListSerializer = ListSerializer(String.serializer())

    /** 编码图片 + 文件为 attachmentsJson；两者都为空时返回 null。 */
    fun encode(imagesBase64: List<String>, files: List<FileAttachment>): String? {
        if (imagesBase64.isEmpty() && files.isEmpty()) return null
        val array = JsonArray(
            buildList {
                imagesBase64.forEach { add(JsonPrimitive(it)) }
                files.forEach { add(json.encodeToJsonElement(FileAttachment.serializer(), it)) }
            },
        )
        return array.toString()
    }

    /** 解析全部字符串元素（图片 base64 **和** 图片文件路径都在这一个槽位里）。 */
    private fun rawStrings(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = json.parseToJsonElement(raw) as? JsonArray ?: return@runCatching emptyList()
            array.mapNotNull { (it as? JsonPrimitive)?.content }
        }.getOrDefault(emptyList())
    }

    /**
     * 解析**可发给模型的图片 base64**。
     *
     * ⚠️ 必须做形态校验（真机埋过的雷）：这个槽位里同时存着两种东西——
     * 用户的图片 base64，以及**工具截图的文件路径**（ConversationRepository.addImageMessage）。
     * 以前这里原样返回所有字符串，一旦有人让截图进上下文，就会发出
     * `data:image/jpeg;base64,/data/user/0/.../kai-x.png` 这种垃圾给上游。
     * 现在只返回**确实像 base64 图片**的，路径一律排除。
     */
    fun parseImages(raw: String?): List<String> = rawStrings(raw).filter { looksLikeBase64Image(it) }

    /** 解析其中的**图片文件路径**（工具截图；不进模型上下文，只给界面展示）。 */
    fun imagePaths(raw: String?): List<String> = rawStrings(raw).filterNot { looksLikeBase64Image(it) }

    /**
     * 像不像一段 base64 图片数据（纯函数，可单测）。
     *
     * 判据：非空、不含路径分隔符与换行、长度像张图、字符集只含 base64 字母表与 padding。
     * 宁严勿松：**把它误判成路径**只会少发一张图（看得见的降级），
     * **把路径误判成图片**则会把垃圾 base64 发给上游（静默失败）。
     */
    fun looksLikeBase64Image(s: String): Boolean {
        if (s.length < 64) return false                       // 真图片的 base64 远长于此
        // 注意：base64 字母表里**本来就有 '/'**，而且 JPEG 的 base64 恰好以 "/9j/" 开头
        // （真机埋过的雷：旧逻辑见 "/" 就否，导致用户上传的 JPEG 被当成文件路径丢掉——
        // 气泡不显示、模型也收不到）。先按图片魔数的 base64 前缀认领，再排路径形态。
        if (IMAGE_BASE64_PREFIXES.any { s.startsWith(it) }) return BASE64_RE.matches(s)
        // 剩余按"路径形态"排除：以 / 开头、含反斜杠、含盘符冒号、或带图片扩展名
        if (s.startsWith("/") || s.contains('\\') || s.contains(':')) return false
        if (s.endsWith(".png") || s.endsWith(".jpg") || s.endsWith(".jpeg") || s.endsWith(".webp")) return false
        if (s.contains('\n') || s.contains('\r') || s.contains(' ')) return false
        return BASE64_RE.matches(s)
    }

    /** JPEG / PNG / GIF / WebP 的 base64 前缀（解码后的魔数决定，不是猜的）。 */
    private val IMAGE_BASE64_PREFIXES = listOf("/9j/", "iVBORw0KGgo", "R0lGOD", "UklGR")

    private val BASE64_RE = Regex("^[A-Za-z0-9+/]+={0,2}$")

    /** 解析文件附件（对象元素）。 */
    fun parseFiles(raw: String?): List<FileAttachment> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = json.parseToJsonElement(raw) as? JsonArray ?: return@runCatching emptyList()
            array.mapNotNull { el ->
                (el as? JsonObject)?.let { json.decodeFromJsonElement(FileAttachment.serializer(), it) }
            }
        }.getOrDefault(emptyList())
    }

    // ---------- 轻量投影 MessageRow 的重载（P0-8：聊天页只读 attachmentsJson，不读整行实体） ----------

    fun parseImages(row: MessageRow): List<String> = parseImages(row.attachmentsJson)

    fun imagePaths(row: MessageRow): List<String> = imagePaths(row.attachmentsJson)

    fun parseFiles(row: MessageRow): List<FileAttachment> = parseFiles(row.attachmentsJson)

    /**
     * 把文件附件转成拼在用户消息正文后面的文本块（进入模型上下文）。
     * 小文本：整段内联；二进制/超大：只给路径，提示 Agent 可用 read_file 读取。
     */
    fun inlineForModel(files: List<FileAttachment>): String {
        if (files.isEmpty()) return ""
        return buildString {
            files.forEach { f ->
                appendLine()
                append("【附件：${f.name}（${f.humanSize()}）】")
                when {
                    f.content != null -> {
                        appendLine()
                        append("```")
                        appendLine()
                        append(f.content)
                        if (f.truncated) {
                            appendLine()
                            append("…（内容过长已截断，完整文件在 ${f.path}）")
                        }
                        appendLine()
                        append("```")
                    }

                    else -> {
                        appendLine()
                        append("（二进制或超大文件，未内联内容）已保存到：${f.path}；需要内容时用 read_file 或 run_shell 读取。")
                    }
                }
                appendLine()
            }
        }
    }
}
