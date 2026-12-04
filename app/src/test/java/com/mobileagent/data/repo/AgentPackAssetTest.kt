package com.mobileagent.data.repo

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 云端内容包出厂校验（2026-10-28 迁移配套）。
 *
 * 搬完之后最怕两件事：
 *  1. 内容包里缺了某个工具（客户端删了长文，云端却没有补上 → 模型看到空说明）；
 *  2. 包体积膨胀/版本没涨（客户端不替换缓存 → 用户永远拿旧包）。
 * 这里直接读仓库里的 `server/kai-backend/assets/agent_pack.json` 做静态断言；
 * 文件不存在时跳过（例如只跑客户端模块的精简环境）。
 */
class AgentPackAssetTest {

    private fun packFile(name: String): File? {
        val candidates = listOf(
            File("../server/kai-backend/assets/$name"),
            File("../../server/kai-backend/assets/$name"),
            File("server/kai-backend/assets/$name"),
        )
        return candidates.firstOrNull { it.isFile }
    }

    @Test
    fun packCoversEveryMigratedToolWithRealText() {
        val file = packFile("agent_pack.json")
        assumeTrue("仓库里还没有 agent_pack.json（迁移片段未合并），跳过", file != null)
        val root = Json.parseToJsonElement(file!!.readText()).jsonObject

        val version = (root["version"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
        assertTrue("内容包 version 必须 > 0（否则客户端不会替换缓存）", version > 0)

        val tools = root["toolMeta"] as? JsonObject ?: JsonObject(emptyMap())
        assertTrue("工具说明条目太少（${tools.size}），迁移不完整", tools.size >= 60)
        var descChars = 0
        var paramChars = 0
        for ((name, value) in tools) {
            val entry = value.jsonObject
            val desc = (entry["description"] as? JsonPrimitive)?.content.orEmpty()
            assertTrue("工具 $name 的说明为空（空说明 = 没搬成功）", desc.isNotBlank())
            descChars += desc.length
            val params = entry["params"] as? JsonObject ?: JsonObject(emptyMap())
            for ((_, p) in params) paramChars += (p as? JsonPrimitive)?.content.orEmpty().length
            val minPlan = (entry["minPlan"] as? JsonPrimitive)?.content.orEmpty()
            assertTrue("minPlan 只能是空/free/pro/team/enterprise：$name=$minPlan",
                minPlan.isEmpty() || minPlan in setOf("free", "pro", "team", "enterprise"))
        }
        // 说明书 = 工具描述 + 参数说明一起算（2026-10-28 盘点：工具 schema 文本约 5.5 万字符，
        // 其中 description ≈3.1 万、参数说明 ≈1.1 万；门槛留在 3.5 万，防止只搬了零星几条）
        val moved = descChars + paramChars
        assertTrue("工具说明总量异常少：desc=$descChars params=$paramChars 合计 $moved 字符（目标 ≥ 3.5 万）",
            moved >= 35_000)

        val prompts = root["prompts"] as? JsonObject
        val texts = root["texts"] as? JsonObject
        assertTrue("方法论提示词没搬（prompts 缺失）", (prompts?.size ?: 0) >= 5)
        assertTrue("领域正文没搬（texts 缺失）", (texts?.size ?: 0) >= 3)

        // 包本身能装进客户端（解密缓存 + 内存常驻，不能无限大）
        assertTrue("内容包过大：${file.length()} 字节", file.length() < 512 * 1024)
    }

    /**
     * 会员内容隔离（2026-10-28 会员体系）：
     * 专家/自动模式所需内容必须在 `agent_pack_pro.json` 里，**绝不能混进免费包**——
     * 免费包是登录即下发，混进去等于白送。
     */
    @Test
    fun premiumContentLivesOnlyInProPack() {
        val free = packFile("agent_pack.json") ?: return
        val pro = packFile("agent_pack_pro.json")
        assumeTrue("仓库里还没有 agent_pack_pro.json，跳过", pro != null)

        val freeRoot = Json.parseToJsonElement(free.readText()).jsonObject
        val proRoot = Json.parseToJsonElement(pro!!.readText()).jsonObject
        val freeTools = freeRoot["toolMeta"] as? JsonObject ?: JsonObject(emptyMap())
        val freePrompts = freeRoot["prompts"] as? JsonObject ?: JsonObject(emptyMap())
        val proTools = proRoot["toolMeta"] as? JsonObject ?: JsonObject(emptyMap())
        val proPrompts = proRoot["prompts"] as? JsonObject ?: JsonObject(emptyMap())

        assertTrue("会员包版本必须 > 0", ((proRoot["version"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0) > 0)
        // 子代理工具说明是付费内容
        assertTrue("会员包缺少 spawn_agents 说明", proTools.containsKey("spawn_agents"))
        assertFalse("免费包不能含 spawn_agents（付费内容泄漏）", freeTools.containsKey("spawn_agents"))
        assertFalse("免费包不能含 spawn_agent（付费内容泄漏）", freeTools.containsKey("spawn_agent"))
        // 会员提示词不得泄漏
        for (key in listOf("subagent.verify", "subagent.research", "system.agent_level.expert", "agent.auto_escalate")) {
            assertTrue("会员包缺少提示词 $key", proPrompts.containsKey(key))
            assertFalse("免费包泄漏了会员提示词 $key", freePrompts.containsKey(key))
        }
        assertTrue("会员包提示词太少（${proPrompts.size}）", proPrompts.size >= 10)
    }
}
