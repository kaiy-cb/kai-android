package com.mobileagent.ui.nav

/**
 * 公告展示策略（2026-11-08 用户实测）：
 *
 * 首次登录会收到服务端公告；如果公告是**旧版本的更新说明**（例如本机 0.1.150 却弹
 * "KAI 0.1.147 版本更新"），用户会以为要更新到旧版，属于明确的体验 bug。
 *
 * 这里只做保守过滤：标题/正文里带 "KAI x.y.z" 且明确是"更新"说明、版本低于当前版本时跳过；
 * 普通公告、比当前新的更新说明照常展示。
 */
object AnnouncementPolicy {

    private val versionPattern = Regex("""KAI\s*(\d+)\.(\d+)\.(\d+)""")

    fun isStaleVersionNotice(title: String, body: String, currentVersionName: String): Boolean {
        val text = title + "\n" + body
        if (!text.contains("更新")) return false
        val found = versionPattern.find(text) ?: return false
        val current = parseVersion(currentVersionName) ?: return false
        val announced = Triple(
            found.groupValues[1].toIntOrNull() ?: return false,
            found.groupValues[2].toIntOrNull() ?: return false,
            found.groupValues[3].toIntOrNull() ?: return false,
        )
        return compare(announced, current) < 0
    }

    private fun parseVersion(name: String): Triple<Int, Int, Int>? {
        val m = Regex("""(\d+)\.(\d+)\.(\d+)""").find(name) ?: return null
        return Triple(
            m.groupValues[1].toIntOrNull() ?: return null,
            m.groupValues[2].toIntOrNull() ?: return null,
            m.groupValues[3].toIntOrNull() ?: return null,
        )
    }

    private fun compare(a: Triple<Int, Int, Int>, b: Triple<Int, Int, Int>): Int {
        if (a.first != b.first) return a.first.compareTo(b.first)
        if (a.second != b.second) return a.second.compareTo(b.second)
        return a.third.compareTo(b.third)
    }
}
