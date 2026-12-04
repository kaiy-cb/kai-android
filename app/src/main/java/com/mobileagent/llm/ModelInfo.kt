package com.mobileagent.llm

import kotlinx.serialization.Serializable

/** 官方 /models 返回的单条模型信息（不同供应商字段差异较大，全部可空）。 */
@Serializable
data class ModelInfo(
    val id: String,
    val displayName: String? = null,
    val created: Long? = null,
    /** 上下文窗口（token），DeepSeek 等新接口会返回 */
    val contextWindow: Int? = null,
    /** 最大输出（token） */
    val maxOutputTokens: Int? = null,
    /** 是否非对话模型（embedding/tts 等），由启发式判定 */
    val nonChat: Boolean = false,
    /**
     * 官方声明的可用推理强度档位（如 DeepSeek /models 的 effort.supported_levels = ["low","high","max"]）。
     * 非空时以官方声明为准，不再依赖本地推断。
     */
    val supportedEfforts: List<String> = emptyList(),
    /** 官方声明的默认档位 */
    val defaultEffort: String? = null,
    /**
     * 官方声明的**输入模态**（如 DeepSeek /models 的 `input_modalities: ["text","image"]`）。
     *
     * 为什么重要：决定"要不要把截图发给模型"。以前不读这个字段，于是给纯文本模型附图 →
     * 上游 400；反过来有视觉的模型也永远看不到屏幕。**能看图的模型应该自己看**。
     * 空列表 = 接口没声明（走模型名启发式兜底）。
     */
    val inputModalities: List<String> = emptyList(),
) {
    /** 官方是否声明支持图片输入。 */
    val declaresVision: Boolean get() = inputModalities.any { it.equals("image", ignoreCase = true) }
}

/** 某供应商的模型列表缓存（存 DataStore）。 */
@Serializable
data class ModelCache(
    val providerId: String,
    val models: List<ModelInfo> = emptyList(),
    /** 启发式挑选的"最新/推荐"模型 id */
    val recommended: String? = null,
    val fetchedAt: Long = 0,
)

/**
 * 从 /models 结果里挑选"最新对话模型"的启发式规则。
 *
 * 规则（按优先级）：
 * 1. 过滤非对话模型（embedding / tts / whisper / rerank / moderation / 图像视频生成等）；
 * 2. 版本号大者优先（如 glm-5.3 > glm-4.7 > glm-4.6；deepseek-v4 > V3.2）；
 * 3. 含 "latest" 标记的视为最高版本；
 * 4. 预览版（preview/beta/exp/rc）降权；
 * 5. 版本号相同时，更短的 id 优先（通常旗舰名更短，如 glm-5.3 vs glm-5.3-flash）。
 */
object ModelHeuristics {

    private val NON_CHAT_HINTS = listOf(
        "embedding", "embed", "rerank", "tts", "whisper", "audio", "speech",
        "moderation", "dall-e", "stable-diffusion", "flux", "sora",
        "image", "video", "sd3", "sd-", "ocr", "transcribe", "realtime",
    )

    private val PREVIEW_HINTS = listOf("preview", "beta", "exp", "rc", "alpha", "snapshot")

    fun isChatModel(id: String): Boolean {
        val lower = id.lowercase()
        if (NON_CHAT_HINTS.any { lower.contains(it) }) {
            // "vision" 类模型对 GUI 场景反而有用；"image" 命中但含 "chat" 的例外保留
            if (lower.contains("chat")) return true
            return false
        }
        return true
    }

    /** 提取版本号元组：glm-5.3 → [5,3]；deepseek-v4-pro → [4]；kimi-k2-0905 → [2]（日期段被剥离）。 */
    fun versionScore(id: String): List<Int> {
        var s = id.lowercase()
        // 去掉参数规模（72b / 8b / 32b 等），避免把参数量当版本号
        s = s.replace(Regex("\\d+(\\.\\d+)?b\\b"), " ")
        // 去掉 4-8 位纯数字段（日期/编号，如 0905 / 20260101 / 250414）
        s = s.replace(Regex("\\b\\d{4,8}\\b"), " ")
        val matches = Regex("\\d+(?:\\.\\d+)?").findAll(s)
        val numbers = matches.mapNotNull { m ->
            val text = m.value
            val parts = text.split('.').mapNotNull { it.toIntOrNull() }
            parts
        }.toList()
        // 压平为单调的版本序列，例如 [5,3] 保持 [5,3]，[3,1] 保持 [3,1]
        val flat = ArrayList<Int>()
        numbers.forEach { flat.addAll(it) }
        return flat
    }

    /** 比较两个版本序列，a > b 返回正数。 */
    fun compareVersions(a: List<Int>, b: List<Int>): Int {
        val n = maxOf(a.size, b.size)
        for (i in 0 until n) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x - y
        }
        return 0
    }

    /** 给单个模型打分（越高越"新"）。 */
    fun score(model: ModelInfo): List<Int> {
        val id = model.id.lowercase()
        var score = versionScore(model.id)
        if (id.contains("latest")) score = listOf(9999) + score
        if (PREVIEW_HINTS.any { id.contains(it) }) score = score.map { it - 1 }
        return score
    }

    /** 从一批模型里挑选最新对话模型；无候选时返回 null。 */
    fun pickLatest(models: List<ModelInfo>): ModelInfo? {
        val candidates = models.filter { !it.nonChat && isChatModel(it.id) }
        if (candidates.isEmpty()) return null
        return candidates.minWithOrNull(versionComparator)
    }

    /** 版本降序 → 更短的 id → 字典序。 */
    private val versionComparator = Comparator<ModelInfo> { a, b ->
        val byScore = compareVersions(score(b), score(a))
        if (byScore != 0) {
            byScore
        } else {
            val byLength = a.id.length - b.id.length
            if (byLength != 0) byLength else a.id.compareTo(b.id)
        }
    }

    /** 生成用于 UI 展示的排序列表：推荐的排最前，其余按版本降序。 */
    fun ranked(models: List<ModelInfo>): List<ModelInfo> {
        val (chat, others) = models.partition { !it.nonChat && isChatModel(it.id) }
        // 移动端界面以能对话为前提，把非对话模型放最后
        return chat.sortedWith(versionComparator) + others.sortedBy { it.id }
    }
}
