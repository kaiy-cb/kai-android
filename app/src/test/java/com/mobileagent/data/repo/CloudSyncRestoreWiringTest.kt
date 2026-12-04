package com.mobileagent.data.repo

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 接线守卫（2026-11-19）：云端话题恢复必须真的能补回来。
 *
 * 背景（真机实测）：服务端 sync_blobs 的 content 在自定义 hook 路由里回传为字节数组，
 * 旧客户端 `toString()` 解出来是 `[123,34,…]` → `convCount` 解析失败 = 0 → 恢复阶段
 * 把云端话题当"空会话"跳过（该账号云端 41 条存活话题只恢复了 31 条）。
 *
 * 两处修复必须同时存在，缺任何一个都会让"云端有话题但恢复 0 条"复发：
 * 1. pull/409 两条路径都要走 [com.mobileagent.data.remote.KaiAccountClient.decodeSyncContent]；
 * 2. 对话同步必须有**自己的**首轮全量标记 —— 四类数据与对话共用 `sync_state_version` 时，
 *    对话开关长期关着会让数据类目先消费掉标记，之后永远走增量，旧话题补不回来。
 */
class CloudSyncRestoreWiringTest {

    @Test
    fun conversationSyncHasOwnFullResyncMarker() {
        val src = source("data/repo/CloudSync.kt")
        assertTrue(
            "必须存在对话专用的首轮全量标记（不能与数据类目共用 sync_state_version）",
            src.contains("KEY_CONV_FULL_VERSION") && src.contains("CONV_FULL_VERSION"),
        )
        assertTrue(
            "syncConversations 决定 since 时必须同时看对话标记",
            Regex(
                "val upgradeFullResync = prefs\\.getInt\\(KEY_SYNC_STATE_VERSION, 0\\) < SYNC_STATE_VERSION \\|\\|\\s*\\n\\s*prefs\\.getInt\\(KEY_CONV_FULL_VERSION, 0\\) < CONV_FULL_VERSION",
            ).containsMatchIn(src),
        )
        assertTrue(
            "全量成功后必须把对话标记一起落盘（否则下一轮又会全量）",
            src.contains(".putInt(KEY_CONV_FULL_VERSION, CONV_FULL_VERSION)"),
        )
    }

    @Test
    fun pullAndConflictBothDecodeContent() {
        val src = source("data/remote/KaiAccountClient.kt")
        assertTrue(
            "syncPull 必须走 decodeSyncContent",
            src.contains("contentJson = decodeSyncContent(o[\"content\"])"),
        )
        assertTrue(
            "409 冲突里的云端内容也必须走 decodeSyncContent（否则冲突合并会写坏本地）",
            src.contains("conflicts[k] = rev to decodeSyncContent(o[\"content\"])"),
        )
        assertFalse(
            "不允许再有裸 toString() 解析 content 的旧写法",
            src.contains("o[\"content\"]?.toString()"),
        )
    }

    private fun source(rel: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$rel"),
            File("app/src/main/java/com/mobileagent/$rel"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到源码文件：$rel（cwd=${File(".").absolutePath}）")
    }
}
