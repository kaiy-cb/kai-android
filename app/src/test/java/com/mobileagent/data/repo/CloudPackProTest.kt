package com.mobileagent.data.repo

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会员 pro 内容包 overlay（契约 §2.3）：读侧 **pro → base**，clearPro 后回退免费包。
 *
 * 这是"非会员不能白拿专家内容"的最后一环：即使 pro 缓存残留，也必须能被 clearPro 收走。
 */
class CloudPackProTest {

    private val json = Json { ignoreUnknownKeys = true }

    private val base = """
        {"version":1,
         "toolMeta":{"spawn_agents":{"description":"free spawn"},"run_shell":{"description":"free shell",
            "params":{"command":"free cmd","workdir":"free workdir"}}},
         "prompts":{"requirement":"free requirement","shared":"free shared","free.only":"free only"},
         "texts":{"free.text":"only free"}}
    """.trimIndent()

    private val pro = """
        {"version":2,
         "toolMeta":{"spawn_agents":{"description":"pro spawn","params":{"task":"pro task"}},
                     "run_shell":{"description":"pro shell","params":{"command":"pro cmd"}}},
         "prompts":{"requirement":"pro requirement","subagent.verify":"pro verify","shared":"pro shared"},
         "texts":{"pro.text":"only pro"}}
    """.trimIndent()

    private fun installBoth() {
        assertTrue(CloudPackStore.installJson(base))
        assertTrue(CloudPackStore.installProJson(pro))
    }

    @Test
    fun `pro overlay wins over base and falls back for missing keys`() {
        CloudPackStore.clear()
        try {
            installBoth()
            assertTrue(CloudPackStore.isProLoaded())
            assertEquals("pro spawn", CloudPackStore.toolDescription("spawn_agents"))
            assertEquals("pro shell", CloudPackStore.toolDescription("run_shell"))
            assertEquals("pro requirement", CloudPackStore.prompt("requirement"))
            assertEquals("pro verify", CloudPackStore.prompt("subagent.verify"))
            assertEquals("pro shared", CloudPackStore.prompt("shared"))
            // pro 没定义的键回退免费包
            assertEquals("free only", CloudPackStore.prompt("free.only"))
            assertEquals("only free", CloudPackStore.text("free.text"))
            assertEquals("only pro", CloudPackStore.text("pro.text"))
            // 统计里 pro 数量单独可见（探针/自检查用）
            assertEquals(2, CloudPackStore.stats()["proTools"] ?: -1)
        } finally {
            CloudPackStore.clear()
        }
    }

    @Test
    fun `clearPro removes member content but keeps free pack`() {
        CloudPackStore.clear()
        try {
            installBoth()
            CloudPackStore.clearPro()
            assertFalse(CloudPackStore.isProLoaded())
            assertEquals(0, CloudPackStore.loadedProVersion())
            assertTrue("免费包不能被连带清掉", CloudPackStore.isLoaded())
            assertEquals("free spawn", CloudPackStore.toolDescription("spawn_agents"))
            assertEquals("free requirement", CloudPackStore.prompt("requirement"))
            assertNull(CloudPackStore.prompt("subagent.verify"))
            assertNull(CloudPackStore.text("pro.text"))
        } finally {
            CloudPackStore.clear()
        }
    }

    @Test
    fun `invalid pro json is rejected and previous pro is kept`() {
        CloudPackStore.clear()
        try {
            installBoth()
            assertFalse(CloudPackStore.installProJson("{not json"))
            assertFalse("version<=0 也拒绝", CloudPackStore.installProJson("""{"version":0}"""))
            assertTrue("失败不能把已安装的 pro 包清掉", CloudPackStore.isProLoaded())
            assertEquals("pro spawn", CloudPackStore.toolDescription("spawn_agents"))
        } finally {
            CloudPackStore.clear()
        }
    }

    @Test
    fun `param descriptions merge pro over base per key`() {
        CloudPackStore.clear()
        try {
            installBoth()
            val local = """
                {"type":"object","properties":{"command":{"type":"string"},"workdir":{"type":"string"},
                 "other":{"type":"string"}}}
            """.trimIndent().let { json.parseToJsonElement(it).jsonObject }
            val merged = CloudPackStore.mergeParamDescriptions("run_shell", local)
            val props = merged["properties"]!!.jsonObject
            assertEquals("pro cmd", props["command"]!!.jsonObject["description"]!!.jsonPrimitive.content)
            assertEquals(
                "free workdir",
                props["workdir"]!!.jsonObject["description"]!!.jsonPrimitive.content,
            )
            assertFalse("本地没有的参数不凭空加", props.containsKey("task"))
        } finally {
            CloudPackStore.clear()
        }
    }

    @Test
    fun `clear wipes both packs on logout`() {
        CloudPackStore.clear()
        try {
            installBoth()
            CloudPackStore.clear()
            assertFalse(CloudPackStore.isLoaded())
            assertFalse(CloudPackStore.isProLoaded())
            assertNull(CloudPackStore.toolDescription("spawn_agents"))
        } finally {
            CloudPackStore.clear()
        }
    }
}
