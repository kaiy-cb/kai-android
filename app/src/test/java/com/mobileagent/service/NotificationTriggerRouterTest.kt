package com.mobileagent.service

import com.mobileagent.agent.NotificationTrigger
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 路由层：文件没规则时什么都不做、命中才投递、缺会话不投、投出去的指令带上通知原文。
 * （服务里真实通知走的就是这段逻辑，这里锁住它的行为。）
 */
class NotificationTriggerRouterTest {

    private fun tempRules(content: String): Pair<File, File> {
        val dir = java.nio.file.Files.createTempDirectory("trig").toFile()
        val file = NotificationTrigger.rulesFile(dir)
        file.parentFile?.mkdirs()
        file.writeText(content)
        return dir to file
    }

    @Test
    fun routesMatchingNotificationToConversation() = runBlocking {
        val (dir, _) = tempRules("on com.a say 到账 every 60 -> 9 记下金额")
        val sent = ArrayList<Pair<Long, String>>()
        val router = NotificationTriggerRouter(
            filesDir = dir,
            send = { id, prompt -> sent.add(id to prompt) },
            conversationExists = { it == 9L },
        )
        val trace = router.route("com.a", "到账通知", "您收到 100 元")
        assertEquals(1, sent.size)
        assertEquals(9L, sent[0].first)
        assertTrue(sent[0].second.contains("记下金额"))
        assertTrue(sent[0].second.contains("您收到 100 元"))
        assertTrue(sent[0].second.contains("[通知触发]"))
        assertTrue(
            "通知正文必须被标记为不可信数据（防其他 App 借通知注入指令）",
            sent[0].second.contains("不可信数据"),
        )
        assertTrue(trace.contains("FIRE"))
    }

    @Test
    fun noRulesFileMeansNoWork() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("trig-empty").toFile()
        val sent = ArrayList<Long>()
        val router = NotificationTriggerRouter(dir, { id, _ -> sent.add(id) }, { true })
        assertFalse(router.hasRules())
        val trace = router.route("com.a", "t", "x")
        assertTrue(sent.isEmpty())
        assertTrue(trace.contains("rules=0"))
    }

    @Test
    fun missingConversationIsNotSent() = runBlocking {
        val (dir, _) = tempRules("on com.a -> 404 做点事")
        val sent = ArrayList<Long>()
        val router = NotificationTriggerRouter(dir, { id, _ -> sent.add(id) }, { false })
        val trace = router.route("com.a", "", "x")
        assertTrue("会话不存在就不投递", sent.isEmpty())
        assertTrue(trace.contains("MISSING_CONV"))
    }

    @Test
    fun cooldownAppliesAcrossRepeatedNotifications() = runBlocking {
        val (dir, _) = tempRules("on com.a say x every 600 -> 1 干活")
        val sent = ArrayList<Long>()
        val router = NotificationTriggerRouter(dir, { id, _ -> sent.add(id) }, { true })
        router.route("com.a", "x", "第一次")
        router.route("com.a", "x", "第二次")
        assertEquals("冷却期内第二次不该投递", 1, sent.size)
    }
}
