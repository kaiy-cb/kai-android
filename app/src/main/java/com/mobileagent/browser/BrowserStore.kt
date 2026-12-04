package com.mobileagent.browser

import android.content.Context
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * 内置浏览器的书签 / 标签页 / 下载记录（2026-11-12）。
 *
 * 为什么单独一层：这三样都是**用户资产**（收藏的地址、正在开的页面、下过的东西），
 * 不能只活在 Activity 内存里——用户退出去回来就没了，等于没做。
 *
 * 存储：`files/browser/{bookmarks,tabs,downloads}.json`（App 私有目录，随备份走）。
 * 纯逻辑（增删改、去重、上限）与 IO 分离，便于单测。
 */
object BrowserStore {

    private const val DIR = "browser"
    private const val BOOKMARKS = "bookmarks.json"
    private const val TABS = "tabs.json"
    private const val DOWNLOADS = "downloads.json"

    /** 书签上限（再多列表就没法用了；满了丢最旧的）。 */
    const val MAX_BOOKMARKS = 200

    /** 恢复标签页的上限（手机内存有限，别一口气恢复 50 个）。 */
    const val MAX_TABS = 12

    /** 下载记录上限。 */
    const val MAX_DOWNLOADS = 100

    @Serializable
    data class Bookmark(
        val url: String,
        val title: String = "",
        val createdAt: Long = 0,
    )

    @Serializable
    data class Tab(
        val id: String,
        val url: String = "",
        val title: String = "",
        val createdAt: Long = 0,
    )

    @Serializable
    data class DownloadRecord(
        val url: String,
        val fileName: String,
        /** 本地路径（拿不到时为空）。 */
        val path: String = "",
        val bytes: Long = 0,
        val ok: Boolean = true,
        val error: String = "",
        val createdAt: Long = 0,
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun dir(context: Context): File = File(context.filesDir, DIR).also { runCatching { it.mkdirs() } }

    // ---------------------------------------------------------------- 纯逻辑

    /** 加书签：同 URL 视为已收藏（返回 false，不重复添加）；满了丢最旧的。 */
    fun addBookmark(existing: List<Bookmark>, url: String, title: String, now: Long): Pair<List<Bookmark>, Boolean> {
        val clean = url.trim()
        if (clean.isEmpty()) return existing to false
        if (existing.any { it.url == clean }) return existing to false
        val next = (existing + Bookmark(clean, title.trim(), now)).takeLast(MAX_BOOKMARKS)
        return next to true
    }

    fun removeBookmark(existing: List<Bookmark>, url: String): List<Bookmark> =
        existing.filterNot { it.url == url }

    fun isBookmarked(existing: List<Bookmark>, url: String?): Boolean =
        !url.isNullOrBlank() && existing.any { it.url == url }

    /**
     * 更新/新增标签页。url 为空且 title 为空时保留原记录（页面上还没加载出东西）。
     */
    fun upsertTab(existing: List<Tab>, tab: Tab): List<Tab> {
        val idx = existing.indexOfFirst { it.id == tab.id }
        val merged = if (idx >= 0) {
            val old = existing[idx]
            existing.toMutableList().also { list ->
                list[idx] = old.copy(
                    url = tab.url.ifBlank { old.url },
                    title = tab.title.ifBlank { old.title },
                )
            }
        } else {
            (existing + tab).takeLast(MAX_TABS)
        }
        return merged
    }

    fun closeTab(existing: List<Tab>, id: String): List<Tab> = existing.filterNot { it.id == id }

    /** 关闭后应该切到哪个标签（同下标，越界回到最后一个）。 */
    fun tabAfterClose(existing: List<Tab>, closedId: String): Tab? {
        if (existing.isEmpty()) return null
        val idx = existing.indexOfFirst { it.id == closedId }
        val rest = existing.filterNot { it.id == closedId }
        if (rest.isEmpty()) return null
        if (idx < 0) return rest.last()
        return rest[minOf(idx, rest.lastIndex)]
    }

    fun addDownload(existing: List<DownloadRecord>, record: DownloadRecord): List<DownloadRecord> =
        (existing + record).takeLast(MAX_DOWNLOADS)

    /** 从 URL 猜一个安全的文件名（去掉查询串与非法字符）。 */
    fun fileNameFromUrl(url: String, fallback: String = "download"): String {
        val path = url.substringBefore('?').substringBefore('#')
        var name = path.substringAfterLast('/').ifBlank { fallback }
        name = name.replace(Regex("[/\\\\:*?\"<>|\\u0000]"), "_").take(120)
        if (name.isBlank() || name == "." || name == "..") return fallback
        return name
    }

    // ---------------------------------------------------------------- IO

    fun bookmarks(context: Context): List<Bookmark> = read(
        File(dir(context), BOOKMARKS), ListSerializer(Bookmark.serializer()),
    )

    fun saveBookmarks(context: Context, items: List<Bookmark>) {
        write(File(dir(context), BOOKMARKS), ListSerializer(Bookmark.serializer()), items)
    }

    fun tabs(context: Context): List<Tab> = read(
        File(dir(context), TABS), ListSerializer(Tab.serializer()),
    )

    fun saveTabs(context: Context, items: List<Tab>) {
        write(File(dir(context), TABS), ListSerializer(Tab.serializer()), items)
    }

    fun downloads(context: Context): List<DownloadRecord> = read(
        File(dir(context), DOWNLOADS), ListSerializer(DownloadRecord.serializer()),
    )

    fun saveDownloads(context: Context, items: List<DownloadRecord>) {
        write(File(dir(context), DOWNLOADS), ListSerializer(DownloadRecord.serializer()), items)
    }

    /**
     * 下载目录：**公共 Download 目录**（`/sdcard/Download`）。
     *
     * 2026-11-12 真机踩到：最初写 App 自己的 external-files 目录，DownloadManager 报
     * `Failed to create parent for .../Android/data/com.KAI.ai/files/Download` ——
     * DownloadProvider 是另一个进程，受 scoped storage 限制，**无权在别的 App 的
     * external-files 目录下建目录**。改存公共 Download：DownloadManager 有权限，
     * 用户用文件管理器也能直接看到。
     */
    fun downloadDir(context: Context): File =
        (android.os.Environment.getExternalStoragePublicDirectory(
            android.os.Environment.DIRECTORY_DOWNLOADS,
        ) ?: File(context.filesDir, "downloads")).also { runCatching { it.mkdirs() } }

    // ---------------------------------------------------------------- 内部

    private fun <T> read(file: File, serializer: kotlinx.serialization.KSerializer<List<T>>): List<T> =
        runCatching {
            if (!file.isFile) emptyList()
            else json.decodeFromString(serializer, file.readText())
        }.getOrDefault(emptyList())

    private fun <T> write(file: File, serializer: kotlinx.serialization.KSerializer<List<T>>, items: List<T>) {
        runCatching {
            file.parentFile?.mkdirs()
            // 先写临时文件再 rename：写一半被杀不会把书签文件弄坏
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json.encodeToString(serializer, items))
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }
    }
}
