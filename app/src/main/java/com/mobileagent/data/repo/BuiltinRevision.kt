package com.mobileagent.data.repo

import java.security.MessageDigest

/**
 * 内置技能正文的版本决策（纯逻辑，便于单测）。
 *
 * 背景（真 bug）：老实现只补「新增」的内置技能（`if (!existing.add(name)) return`），
 * 所以**改进已存在内置技能的正文，老用户升级后永远拿不到**。
 * 同时它还违背了自己的文档承诺：用户删掉的内置技能，因为库里没这条记录，会被当成「新增」**复活**。
 *
 * 修法：App 每次写入内置技能时记下正文哈希；下次升级据此判断三件事
 * —— 用户改过没有（改过就别动）、用户删过没有（删过就别复活）、正文是不是同一版。
 */
object BuiltinRevision {

    enum class Action {
        /** 设备上没有、也从没装过 → 首次安装。 */
        INSERT,

        /** 存在、未被用户改过、正文有更新 → 覆盖（同时写库与文件夹）。 */
        REFRESH,

        /** 存在但用户改过，或没有安装记录（机制上线前装的）→ 保守不动。 */
        SKIP_EDITED,

        /** 我们装过、用户后来删了 → 不复活（文档承诺的行为）。 */
        SKIP_DELETED,

        /** 正文已经是这一版。 */
        UP_TO_DATE,
    }

    /** 归一化（去首尾空白、统一换行）后取 SHA-256：避免格式化差异被误判成「用户改过」。 */
    fun hash(content: String): String {
        val normalized = content.trim().replace("\r\n", "\n")
        val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun decide(
        hasRow: Boolean,
        rowIsBuiltin: Boolean,
        /** 上次由 App 写入时的正文哈希；null = 本次机制上线前装的。 */
        lastInstalledHash: String?,
        /** 当前库里的正文哈希。 */
        currentHash: String?,
        /** 这一版内置包的正文哈希。 */
        newHash: String,
    ): Action = when {
        !hasRow && lastInstalledHash != null -> Action.SKIP_DELETED
        !hasRow -> Action.INSERT
        !rowIsBuiltin -> Action.SKIP_EDITED
        currentHash == newHash -> Action.UP_TO_DATE
        lastInstalledHash != null && currentHash == lastInstalledHash -> Action.REFRESH
        else -> Action.SKIP_EDITED
    }

    // ---------- 哈希表的持久化（自己写个极简格式，不引额外依赖，方便单测） ----------

    fun encodeHashes(hashes: Map<String, String>): String =
        hashes.entries.sortedBy { it.key }.joinToString("\n") { it.key + "\t" + it.value }

    fun decodeHashes(raw: String?): MutableMap<String, String> {
        val out = mutableMapOf<String, String>()
        raw?.lineSequence()?.forEach { line ->
            val i = line.indexOf('\t')
            if (i > 0) out[line.substring(0, i)] = line.substring(i + 1)
        }
        return out
    }
}
