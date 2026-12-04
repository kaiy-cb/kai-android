package com.mobileagent.util

/**
 * 行级 unified diff（LCS 回溯），供 write_file 工具卡展示增删行。
 * 文件过大（超过 maxLines）返回 null，调用方降级为统计摘要。
 */
object SimpleDiff {

    data class Op(val type: Char, val oldNo: Int, val newNo: Int, val line: String)

    data class Stat(val added: Int, val removed: Int)

    fun stat(oldLines: List<String>, newLines: List<String>): Stat {
        var added = 0
        var removed = 0
        for (op in operations(oldLines, newLines)) {
            when (op.type) {
                '+' -> added++
                '-' -> removed++
            }
        }
        return Stat(added, removed)
    }

    /** 操作序列：' '=相同 '-'=删除 '+'=新增 */
    private fun operations(oldLines: List<String>, newLines: List<String>): List<Op> {
        val n = oldLines.size
        val m = newLines.size
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                dp[i][j] = if (oldLines[i] == newLines[j]) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
            }
        }
        val out = ArrayList<Op>(n + m)
        var i = 0
        var j = 0
        while (i < n && j < m) {
            when {
                oldLines[i] == newLines[j] -> {
                    out.add(Op(' ', i + 1, j + 1, oldLines[i]))
                    i++; j++
                }

                dp[i + 1][j] >= dp[i][j + 1] -> {
                    out.add(Op('-', i + 1, 0, oldLines[i]))
                    i++
                }

                else -> {
                    out.add(Op('+', 0, j + 1, newLines[j]))
                    j++
                }
            }
        }
        while (i < n) {
            out.add(Op('-', i + 1, 0, oldLines[i]))
            i++
        }
        while (j < m) {
            out.add(Op('+', 0, j + 1, newLines[j]))
            j++
        }
        return out
    }

    /**
     * unified diff 行（含 @@ 头与 context 上下文）。返回 null 表示文件过大不生成。
     * 输出超过 maxOutput 行时截断并标注。
     */
    fun unifiedDiff(
        oldLines: List<String>,
        newLines: List<String>,
        maxLines: Int = 1500,
        context: Int = 3,
        maxOutput: Int = 160,
    ): List<String>? {
        if (oldLines.size > maxLines || newLines.size > maxLines) return null
        val ops = operations(oldLines, newLines)
        val n = ops.size
        // 变更点 ± context 内的操作需要展示
        val show = BooleanArray(n)
        for (i in 0 until n) {
            if (ops[i].type != ' ') {
                for (k in maxOf(0, i - context)..minOf(n - 1, i + context)) show[k] = true
            }
        }
        val out = ArrayList<String>()
        var i = 0
        while (i < n) {
            if (!show[i]) {
                i++
                continue
            }
            // 收集一个连续 hunk 的内容与计数
            val body = ArrayList<String>()
            var oldStart = -1
            var newStart = -1
            var oldCount = 0
            var newCount = 0
            while (i < n && show[i]) {
                val op = ops[i]
                if (op.oldNo > 0 && oldStart < 0) oldStart = op.oldNo
                if (op.newNo > 0 && newStart < 0) newStart = op.newNo
                body.add(
                    when (op.type) {
                        ' ' -> " ${op.line}"
                        '-' -> "-${op.line}"
                        else -> "+${op.line}"
                    },
                )
                when (op.type) {
                    ' ' -> { oldCount++; newCount++ }
                    '-' -> oldCount++
                    else -> newCount++
                }
                i++
            }
            // hunk 头在内容前；超限则截断
            val header = when {
                newCount == 0 -> "@@ -${oldStart.takeIf { it > 0 } ?: 1},${oldCount} @@"
                oldCount == 0 -> "@@ +${newStart.takeIf { it > 0 } ?: 1},${newCount} @@"
                else -> "@@ -${oldStart.takeIf { it > 0 } ?: 1},${oldCount} +${newStart.takeIf { it > 0 } ?: 1},${newCount} @@"
            }
            if (out.size + body.size + 1 > maxOutput) {
                val remain = maxOutput - out.size - 1
                if (remain > 0) out.addAll(body.take(remain))
                out.add("…（diff 已截断，完整内容见文件）")
                return out
            }
            out.add(header)
            out.addAll(body)
        }
        return out
    }
}
