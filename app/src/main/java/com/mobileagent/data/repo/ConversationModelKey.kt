package com.mobileagent.data.repo

/**
 * 话题级模型选择的序列化：`providerId::modelId`。
 *
 * 2026-10-18 用户反馈的 bug：模型选择是全局的——在设置页配一个中转站、或在别的
 * 话题里换模型，会把所有话题的模型一起改掉。现在每个话题存自己的选择，
 * 只影响该话题；新话题继承创建时的全局默认。
 */
object ConversationModelKey {

    private const val SEP = "::"

    fun format(providerId: String, modelId: String): String =
        providerId.trim() + SEP + modelId.trim()

    /** 解析失败/空 → null（跟随全局）。 */
    fun parse(raw: String?): Pair<String, String>? {
        val text = raw?.trim().orEmpty()
        if (text.isBlank()) return null
        val idx = text.indexOf(SEP)
        if (idx <= 0 || idx >= text.length - SEP.length) return null
        val provider = text.substring(0, idx).trim()
        val model = text.substring(idx + SEP.length).trim()
        if (provider.isBlank() || model.isBlank()) return null
        return provider to model
    }
}
