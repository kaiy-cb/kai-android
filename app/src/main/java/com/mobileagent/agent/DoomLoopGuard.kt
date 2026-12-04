package com.mobileagent.agent

import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * 死循环刹车（对标 OpenCode 的 `doom_loop` 权限键）。
 *
 * 背景（血泪）：弱模型在同一个错误上会反复调用**完全相同的工具和参数**，
 * 每一步都烧钱、烧电、浪费时间；KAI 原来只有「失败连击升级」处理失败，
 * 对「成功但无意义地重复同一动作」没有机制（例如反复 read_file 同一文件、
 * 反复 dump_screen、反复执行同一条命令）。
 *
 * 设计（纯逻辑、无 Android 依赖，便于单测）：
 * - 参数类工具：只记最近 [window] 次调用签名（工具名 + **归一化后的参数**）；
 *   同一签名在窗口内已出现 [priorRepeatLimit] 次时，第 N+1 次直接拦截；
 * - **零参状态类工具**（dump_screen / self_test / list_apps）：参数永远是 `{}`，
 *   按调用次数拦会误杀"来回切页面反复读屏"这种正常操作（真机 2026-10 #47 实测：
 *   第 4 次 dump_screen 被拦，且模型没有参数可改，等于死路）。
 *   这类工具改按**结果 hash 是否变化**判断：连续 [priorRepeatLimit] 次读到完全相同的
 *   结果才算"状态没变、在空转"，再拦截并给出可执行出口；
 * - 状态/轮询类工具（wait/todo_write/ask_user…）默认豁免；
 * - 拦截后不记录本次调用，后续同样调用会持续被拦，直到模型换方案；
 * - 结果 hash 由 AgentLoop 在工具真正执行后回传（[recordResult]）。
 */
class DoomLoopTracker(
    private val window: Int = DEFAULT_WINDOW,
    private val priorRepeatLimit: Int = DEFAULT_PRIOR_REPEAT_LIMIT,
    private val excluded: Set<String> = EXCLUDED_TOOLS,
    private val resultTracked: Set<String> = RESULT_TRACKED_TOOLS,
) {
    private val recent = ArrayDeque<String>()

    /** 零参状态工具：最近一次结果 hash + 连续相同次数。 */
    private val lastResultHash = HashMap<String, String>()
    private val sameResultStreak = HashMap<String, Int>()

    /**
     * 在执行前调用：返回 null = 放行；返回非 null = 拦截并用这段文本作为工具结果。
     * 参数归一化后相同才算同一调用（JSON 键顺序、空白不影响）。
     */
    @Synchronized
    fun blockedReason(name: String, argumentsJson: String): String? {
        if (name in excluded) return null
        // 零参状态工具：不看"调了几次"，看"结果有没有变"
        if (name in resultTracked) {
            val streak = sameResultStreak[name] ?: 0
            if (streak < priorRepeatLimit) return null
            // 2026-10-28：刹车话术正文搬云端（gate.doom_loop_state），本地只留短兜底。
            return CloudText.text(
                "gate.doom_loop_state",
                "❌ 死循环刹车：连续 <streak> 次「<tool>」结果完全相同；" +
                    "请先 tap / wait 改变状态或换验证方式。",
                "streak" to streak,
                "tool" to name,
            )
        }
        val key = signature(name, argumentsJson)
        val repeated = recent.count { it == key }
        // 2026-11-05 真机：验收测试会连续点同一个按钮（Roll D6 ×5、下一步 ×N），
        // 这不是死循环。UI 交互类工具给更高重复上限；仍保留刹车，防止真无限点。
        val limit = if (name in UI_INTERACTION_TOOLS) UI_INTERACTION_REPEAT_LIMIT else priorRepeatLimit
        if (repeated < limit) return null
        val next = repeated + 1
        // 2026-10-28：刹车话术正文搬云端（gate.doom_loop_args），本地只留短兜底。
        return CloudText.text(
            "gate.doom_loop_args",
            "❌ 死循环刹车：「<tool>」相同参数已调用 <repeated> 次，这将是第 <next> 次，已拦截；请换方案。",
            "tool" to name,
            "repeated" to repeated,
            "next" to next,
        )
    }

    /** 在工具**真正执行后**调用（被拦截的调用不要记录）。零参状态工具不进参数窗口。 */
    @Synchronized
    fun record(name: String, argumentsJson: String) {
        if (name in excluded || name in resultTracked) return
        val key = signature(name, argumentsJson)
        recent.addLast(key)
        while (recent.size > window) recent.removeFirst()
    }

    /**
     * 工具执行后回传结果 hash（零参状态工具用）：结果没变 → 连续计数 +1；变了 → 重置为 1。
     * 非零参工具忽略，仍走 [record] 的参数窗口。
     */
    @Synchronized
    fun recordResult(name: String, resultHash: String) {
        if (name in excluded || name !in resultTracked) return
        val previous = lastResultHash[name]
        sameResultStreak[name] = if (previous == resultHash) {
            (sameResultStreak[name] ?: 0) + 1
        } else {
            1
        }
        lastResultHash[name] = resultHash
    }

    @Synchronized
    fun reset() {
        recent.clear()
        lastResultHash.clear()
        sameResultStreak.clear()
    }

    /** 当前窗口内调用数（调试/单测用）。 */
    @Synchronized
    fun size(): Int = recent.size

    companion object {
        const val DEFAULT_WINDOW = 8
        const val DEFAULT_PRIOR_REPEAT_LIMIT = 3

        /**
         * 豁免名单：这些工具天然会被重复调用，或只影响 UI/状态，不应触发刹车。
         * 注意 `read_file` 不豁免——反复读同一个文件正是要拦的。
         */
        val EXCLUDED_TOOLS: Set<String> = setOf(
            "wait",
            "todo_write",
            "ask_user",
            "confirm_route",
            "use_skill",
            "screenshot",
            "mcp_list_tools",
            "spawn_agent",
        )

        /**
         * 零参/参数无意义的状态读取工具：按"结果有没有变化"刹车。
         * - dump_screen：无参数，正常用法就是反复读不同屏幕（真机误杀实锤）；
         * - self_test：无参数，跑同一套自检结果不变就是空转；
         * - list_apps：参数多为空/同一 query，结果不变说明没装/没卸载东西。
         */
        val RESULT_TRACKED_TOOLS: Set<String> = setOf(
            "dump_screen",
            "self_test",
            "list_apps",
        )

        /** UI 交互工具：重复点同一个按钮可能是正常验收，不按 3 次就刹车。 */
        val UI_INTERACTION_TOOLS: Set<String> = setOf(
            "browser_click",
            "browser_input",
            "browser_scroll",
            "tap",
            "swipe",
            "input_text",
            "press_key",
        )
        const val UI_INTERACTION_REPEAT_LIMIT = 10

        private val json = Json { ignoreUnknownKeys = true }

        /** 归一化参数：JSON 按键名递归排序 + 紧凑输出；非 JSON 则压缩空白。 */
        fun normalizeArgs(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return "{}"
            val element = runCatching { json.parseToJsonElement(trimmed) }.getOrNull()
                ?: return trimmed.replace(Regex("\\s+"), " ")
            return canonical(element).toString()
        }

        fun signature(name: String, argumentsJson: String): String =
            name + "|" + normalizeArgs(argumentsJson).take(600)

        /**
         * 结果指纹（纯函数，便于单测）：成败 + 输出内容 hash + 长度。
         * 只用于"结果有没有变"的判断，不做安全用途，hash 碰撞不影响正确性。
         */
        fun resultHash(ok: Boolean, output: String): String {
            val body = output.take(50_000)
            return (if (ok) "ok:" else "err:") + body.hashCode().toString(16) + ":" + body.length
        }

        private fun canonical(element: JsonElement): JsonElement = when (element) {
            is JsonObject -> JsonObject(
                element.entries.sortedBy { it.key }
                    .associate { it.key to canonical(it.value) },
            )
            is JsonArray -> JsonArray(element.map { canonical(it) })
            else -> element
        }
    }
}

/**
 * 按会话保存死循环刹车状态。
 *
 * 为什么按会话：并行/多会话各自独立，不能互相污染；同一会话一轮任务内共享，
 * 这样并行执行的只读调用也能被同一份窗口覆盖。
 */
object DoomLoopState {
    private val trackers = ConcurrentHashMap<Long, DoomLoopTracker>()
    private const val KEYLESS: Long = -1L

    private fun tracker(conversationId: Long?): DoomLoopTracker =
        trackers.getOrPut(conversationId ?: KEYLESS) { DoomLoopTracker() }

    fun blockedReason(conversationId: Long?, name: String, argumentsJson: String): String? =
        tracker(conversationId).blockedReason(name, argumentsJson)

    fun record(conversationId: Long?, name: String, argumentsJson: String) =
        tracker(conversationId).record(name, argumentsJson)

    /** AgentLoop 在工具真正执行后回传结果 hash（零参状态工具按"结果是否变化"刹车）。 */
    fun recordResult(conversationId: Long?, name: String, resultHash: String) =
        tracker(conversationId).recordResult(name, resultHash)

    /** 每轮任务开始时清零：跨轮不算重复（用户可能就是要再跑一次同样的命令）。 */
    fun reset(conversationId: Long?) {
        trackers[conversationId ?: KEYLESS]?.reset()
    }

    /** 调试/单测用：清掉全部状态。 */
    fun clearAll() {
        trackers.clear()
    }
}
