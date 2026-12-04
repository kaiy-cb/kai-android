package com.mobileagent.util

import android.content.Context
import android.util.Log
import com.mobileagent.data.repo.KaiAccountRepository
import java.io.File

/**
 * native 崩溃上报（P0 原生崩溃专项第一轮，2026-10-30）。
 *
 * 职责边界（刻意做小）：
 * - 只读 [NativeCrashCollector] 已经落盘的 `files/crash-native/` JSON，**不重新采集**；
 * - 登录后（有 token）才上报；未登录/断网/服务端未部署集合 → 静默返回 0，下次启动再试；
 * - 本地去重：`fingerprint + occurred_at` 已上报过的记在 `uploaded-keys.txt`，不重复发；
 * - 上报成功的文件改名 `.sent`（保留证据，不再作为待上报项）；
 * - **一次最多发 [MAX_PER_RUN] 条**：启动路径上不做大流量，失败即停（网络多半是断的）。
 *
 * 为什么不做成后台常驻任务：崩溃上报是"锦上添花"，一不能挡住启动，二不能耗流量电池。
 * 每次进程启动扫一次、最多 3 条，足够覆盖真实使用（用户不可能一天崩几十次）。
 */
object NativeCrashUploader {

    private const val TAG = "KAI_NATIVE_CRASH"
    private const val SEEN_FILE = "uploaded-keys.txt"
    private const val MAX_SEEN_LINES = 200
    const val MAX_PER_RUN = 3

    /**
     * 把还没上报的崩溃补报云端（阻塞，必须在后台线程/IO 协程里调）。
     *
     * @return 本次成功上报的条数（0 = 未登录 / 没待上报 / 网络或服务端不可用）。
     */
    suspend fun uploadPending(
        context: Context,
        account: KaiAccountRepository,
        max: Int = MAX_PER_RUN,
    ): Int {
        if (!account.hasToken()) return 0
        val dir = NativeCrashCollector.dir(context)
        val pending = NativeCrashCollector.files(dir)
        if (pending.isEmpty()) return 0
        val seen = readSeen(dir)
        var uploaded = 0
        var attempted = 0
        for (file in pending.asReversed()) { // 先报最老的：崩溃顺序更接近于时间线
            if (attempted >= max) break
            val local = runCatching { file.readText() }.getOrNull() ?: continue
            val payload = NativeCrashCollector.uploadPayload(local)
            if (payload == null) {
                // 文件坏了/字段缺：别反复重试，直接归档（保留证据）
                archive(file)
                continue
            }
            val key = dedupeKey(payload)
            if (key != null && seen.contains(key)) {
                archive(file)
                continue
            }
            attempted++
            val ok = runCatching { account.reportNativeCrash(payload) }.getOrDefault(false)
            if (!ok) {
                // 401/403/404（服务端还没部署迁移）/网络失败都在这里：保留文件，下次再试。
                if (attempted == 1) Log.i(TAG, "upload skipped: server unreachable or collection missing")
                break
            }
            uploaded++
            if (key != null) {
                seen.add(key)
                writeSeen(dir, seen)
            }
            archive(file)
        }
        return uploaded
    }

    /** 归档已处理的文件：`xxx.json` → `xxx.json.sent`（保留证据，列目录时一眼能区分）。 */
    private fun archive(file: File) {
        runCatching { file.renameTo(File(file.parentFile, file.name + ".sent")) }
    }

    /** 本地去重键：fingerprint@occurred_at（从 payload JSON 里取，与上报内容同源）。 */
    private fun dedupeKey(payload: String): String? = runCatching {
        val obj = kotlinx.serialization.json.Json.parseToJsonElement(payload)
            as? kotlinx.serialization.json.JsonObject ?: return null
        fun str(k: String): String =
            ((obj[k] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "").trim()
        val fp = str("fingerprint")
        val at = str("occurred_at")
        if (fp.isBlank() || at.isBlank()) null else fp + "@" + at
    }.getOrNull()

    private fun readSeen(dir: File): MutableSet<String> = runCatching {
        val f = File(dir, SEEN_FILE)
        if (!f.isFile) LinkedHashSet() else
            f.readLines().map { it.trim() }.filter { it.isNotEmpty() }.toCollection(LinkedHashSet())
    }.getOrDefault(LinkedHashSet())

    private fun writeSeen(dir: File, seen: Set<String>) {
        runCatching {
            val trimmed = if (seen.size > MAX_SEEN_LINES) seen.toList().takeLast(MAX_SEEN_LINES) else seen.toList()
            File(dir, SEEN_FILE).writeText(trimmed.joinToString("\n"))
        }
    }
}
