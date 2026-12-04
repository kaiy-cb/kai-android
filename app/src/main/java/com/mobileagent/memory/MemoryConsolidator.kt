package com.mobileagent.memory

import android.content.Context
import com.mobileagent.agent.MemoryDistiller
import com.mobileagent.data.settings.SettingsRepository
import com.mobileagent.experience.ExperienceFiles
import com.mobileagent.experience.ExperienceStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** 一次自动整理的结果（UI 用来告诉用户"整理了什么"）。 */
data class ConsolidateResult(
    val ran: Boolean,
    val beforePreferences: Int = 0,
    val afterPreferences: Int = 0,
    val beforeCorrections: Int = 0,
    val afterCorrections: Int = 0,
    val longTermDeduped: Int = 0,
    val distilled: Boolean = false,
    val message: String = "",
)

/**
 * 记忆自动整理（2026-11-02 用户要求，参考 ChatGPT memory "dreaming" 的整理机制）。
 *
 * 两层策略：
 * 1. **规则层（永远跑，零成本）**：合并"互相包含"的偏好/纠正、去完全重复、长期记忆去重；
 * 2. **智能层（到量才跑，一次便宜调用）**：条目 > 20 条或字符 > 1200 时，让模型合并同类/删过时/保留最有用的，
 *    失败则保持规则层结果（绝不因为整理丢记忆）。
 *
 * 触发：App 打开时每天最多一次（[maybeRunDaily]）；记忆页也有「立即整理」按钮。
 * 记忆总开关关闭时**完全不跑**（不读不写，尊重用户关掉记忆的选择）。
 */
@Singleton
class MemoryConsolidator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val experience: ExperienceStore,
    private val distiller: MemoryDistiller,
    private val settings: SettingsRepository,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun stampFile(): File =
        File(context.filesDir, "memory/.last_consolidate").also { it.parentFile?.runCatching { mkdirs() } }

    /** 上次整理时间（毫秒；0 = 从没整理过）。 */
    fun lastRunAt(): Long =
        runCatching { stampFile().readText().trim().toLong() }.getOrDefault(0L)

    private fun isDue(now: Long = System.currentTimeMillis()): Boolean =
        now - lastRunAt() >= DAILY_INTERVAL_MS

    /** App 打开时调用：到期就在后台整理一次，不阻塞、不弹窗（失败静默）。 */
    fun maybeRunDaily() {
        scope.launch {
            runCatching { if (isDue()) consolidate() }
        }
    }

    /**
     * 执行一次整理（也可由用户手动触发）。记忆开关关闭时直接跳过。
     *
     * @param forceDistill 手动「整理」时传 true：哪怕只有两三条也走一次模型，让模型处理矛盾/同类条目
     *   （例如"始终用中文回答"和"回答中英双语"这种互相打架的）。每日自动整理仍按量阈值，避免常态花钱。
     * @return 结果（含前后条数与一句中文说明）；任何异常都不外抛，最多返回 ran=false。
     */
    suspend fun consolidate(forceDistill: Boolean = false): ConsolidateResult = runCatching {
        if (!settings.settings.first().memoryEnabled) {
            return ConsolidateResult(ran = false, message = "记忆已关闭，未整理")
        }
        val before = experience.recall()
        // 1) 规则层
        val mergedPrefs = ExperienceFiles.mergeRedundant(before.preferences)
        val mergedCorrs = ExperienceFiles.mergeRedundant(before.corrections)
        // 2) 智能层：只有量足够大才花钱
        val totalItems = mergedPrefs.size + mergedCorrs.size
        val totalChars = mergedPrefs.sumOf { it.length } + mergedCorrs.sumOf { it.length }
        var finalPrefs = mergedPrefs
        var finalCorrs = mergedCorrs
        var distilled = false
        if ((forceDistill && totalItems >= 2) || totalItems > 20 || totalChars > 1200) {
            distiller.distill(mergedPrefs, mergedCorrs)?.let { d ->
                // 模型只整理、不清空：某一类为空时保留规则层结果，避免"整理完偏好没了"
                finalPrefs = d.preferences.ifEmpty { mergedPrefs }
                finalCorrs = d.corrections.ifEmpty { mergedCorrs }
                distilled = true
            }
        }
        // 3) 长期记忆：去完全重复的条目（用户手写内容不动）
        val longTermBefore = LongTermMemory.read(context)
        val longTermAfter = MemoryFormat.dedupeBullets(longTermBefore)
        val longTermDeduped = MemoryFormat.countEntries(longTermBefore) - MemoryFormat.countEntries(longTermAfter)
        if (longTermAfter != longTermBefore) LongTermMemory.write(context, longTermAfter)
        // 4) 有变化才写回（避免无意义落盘）
        val changed = finalPrefs != before.preferences || finalCorrs != before.corrections
        if (changed) experience.replaceAll(finalPrefs, finalCorrs)
        runCatching { stampFile().writeText(System.currentTimeMillis().toString()) }

        val removedPrefs = before.preferences.size - finalPrefs.size
        val removedCorrs = before.corrections.size - finalCorrs.size
        val summary = buildString {
            append("记忆整理完成：")
            if (removedPrefs > 0 || removedCorrs > 0) {
                append("合并/删除 ")
                if (removedPrefs > 0) append("偏好 $removedPrefs 条")
                if (removedPrefs > 0 && removedCorrs > 0) append("、")
                if (removedCorrs > 0) append("纠正 $removedCorrs 条")
            } else {
                append("没有需要合并的重复条目")
            }
            if (longTermDeduped > 0) append("；长期记忆去重 $longTermDeduped 条")
            if (distilled) append("；已用模型合并同类")
        }
        ConsolidateResult(
            ran = true,
            beforePreferences = before.preferences.size,
            afterPreferences = finalPrefs.size,
            beforeCorrections = before.corrections.size,
            afterCorrections = finalCorrs.size,
            longTermDeduped = longTermDeduped,
            distilled = distilled,
            message = summary,
        )
    }.getOrElse {
        ConsolidateResult(ran = false, message = "记忆整理没成功（不影响现有记忆）")
    }

    companion object {
        /** 自动整理最小间隔：一天最多一次（手动整理不受限）。 */
        const val DAILY_INTERVAL_MS = 24L * 60 * 60 * 1000
    }
}
