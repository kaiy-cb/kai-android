package com.mobileagent.tools.shell

import java.io.File

/**
 * edit_file 的纯逻辑（与 Android 无关，单测直接覆盖）：
 * 精确匹配的唯一性判定、替换 / 报错的决策、检查点文件名去重。
 *
 * 为什么要独立出来：判定规则（不唯一要拒绝、replace_all 全替换、找不到要指导重试）
 * 是 edit_file 全部的"聪明"所在，必须能被测试锁住——不能只靠真机点按检查。
 */
object EditSupport {

    /** 一次编辑的判定结果。 */
    sealed interface Plan {
        /** 可以替换：[newContent] 是替换后的全文，[occurrences] 是替换处数。 */
        data class Replace(val newContent: String, val occurrences: Int) : Plan

        /** old_string 根本不在文件里（多半是没读最新内容 / 缩进不对）。 */
        data class NotFound(val occurrences: Int) : Plan

        /** old_string 出现多次且没开 replace_all——拒绝，让调用方补上下文。 */
        data class NotUnique(val occurrences: Int) : Plan
    }

    fun plan(content: String, oldString: String, newString: String, replaceAll: Boolean): Plan {
        val occurrences = countOccurrences(content, oldString)
        return when {
            occurrences == 0 -> Plan.NotFound(occurrences)
            occurrences > 1 && !replaceAll -> Plan.NotUnique(occurrences)
            replaceAll -> Plan.Replace(content.replace(oldString, newString), occurrences)
            else -> Plan.Replace(content.replaceFirst(oldString, newString), occurrences)
        }
    }

    /** 统计 [needle] 在 [text] 中的出现次数（不重叠，与 String.replace 的语义一致）。 */
    fun countOccurrences(text: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var idx = text.indexOf(needle)
        while (idx >= 0) {
            count++
            idx = text.indexOf(needle, idx + needle.length)
        }
        return count
    }

    /** 同一个消息里多次写同一文件时，检查点不互相覆盖（config.txt → config.txt.1 → …）。 */
    fun uniqueCheckpointFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        var n = 1
        while (candidate.exists()) {
            candidate = File(dir, "$name.$n")
            n++
        }
        return candidate
    }
}
