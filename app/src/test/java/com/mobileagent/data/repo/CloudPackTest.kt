package com.mobileagent.data.repo

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 云端内容包（工具说明书/提示词/领域正文）的纯逻辑测试。
 *
 * 重点不是"能解析"，而是三条保命约束：
 * 1. 没包/包坏了 → 调用方拿不到说明 → 必须能回退本地短句（返回 null，不抛异常）；
 * 2. 参数说明合并**只动 description**，结构（type/required）一个字不能变；
 * 3. 坏包不能把好包覆盖掉（宁旧不错）。
 */
class CloudPackTest {

    @Before
    fun setUp() {
        CloudPackStore.clear()
    }

    @After
    fun tearDown() {
        CloudPackStore.clear()
    }

    private val packJson = """
        {
          "version": 7,
          "toolMeta": {
            "run_shell": {"description": "执行 shell 命令（云端）", "params": {"command": "要执行的命令", "timeout_sec": "超时秒数"}},
            "plan": {"description": "计划图", "params": {}, "minPlan": "pro"}
          },
          "prompts": {"planner": "规划用提示词", "requirement": "需求分析用提示词"},
          "texts": {"detection_matrix": "反检测矩阵正文"}
        }
    """.trimIndent()

    private val localSchema = Json.parseToJsonElement(
        """{"type":"object","properties":{"command":{"type":"string"},"timeout_sec":{"type":"integer"}},"required":["command"]}""",
    ).jsonObject

    @Test
    fun installsAndReadsAllSections() {
        assertTrue(CloudPackStore.installJson(packJson))
        assertTrue(CloudPackStore.isLoaded())
        assertEquals(7, CloudPackStore.loadedVersion())
        assertEquals("执行 shell 命令（云端）", CloudPackStore.toolDescription("run_shell"))
        assertEquals("要执行的命令", CloudPackStore.toolParamDescriptions("run_shell")["command"])
        assertEquals("规划用提示词", CloudPackStore.prompt("planner"))
        assertEquals("反检测矩阵正文", CloudPackStore.text("detection_matrix"))
        assertEquals(2, CloudPackStore.stats()["tools"])
        assertEquals(2, CloudPackStore.stats()["prompts"])
        assertEquals(1, CloudPackStore.stats()["texts"])
    }

    @Test
    fun missesReturnNullSoCallersFallBackToLocalText() {
        assertNull("没装包时不能给说明，调用方要回退本地短句", CloudPackStore.toolDescription("run_shell"))
        assertNull(CloudPackStore.prompt("planner"))
        assertNull(CloudPackStore.text("detection_matrix"))
        // 未知工具名同理（工具新增后云端包还没更新，不该崩）
        assertTrue(CloudPackStore.installJson(packJson))
        assertNull(CloudPackStore.toolDescription("brand_new_tool"))
    }

    @Test
    fun mergeOnlyTouchesDescriptionsAndKeepsStructure() {
        assertTrue(CloudPackStore.installJson(packJson))
        val merged = CloudPackStore.mergeParamDescriptions("run_shell", localSchema)
        val props = merged["properties"]!!.jsonObject
        assertEquals("要执行的命令", props["command"]!!.jsonObject["description"]!!.jsonPrimitive.content)
        assertEquals("超时秒数", props["timeout_sec"]!!.jsonObject["description"]!!.jsonPrimitive.content)
        // 结构不动
        assertEquals("string", props["command"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("integer", props["timeout_sec"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("""["command"]""", merged["required"].toString())
        assertEquals("object", merged["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun mergeWithoutCloudParamsReturnsOriginalSchema() {
        assertTrue(CloudPackStore.installJson(packJson))
        // plan 的 params 为空 → 原样返回（引用相同即可）
        assertTrue(CloudPackStore.mergeParamDescriptions("plan", localSchema) === localSchema)
        // 没装包也原样返回
        CloudPackStore.clear()
        assertTrue(CloudPackStore.mergeParamDescriptions("run_shell", localSchema) === localSchema)
    }

    /**
     * 2026-10-29 真机内测抓到的生产 bug 的**客户端护栏**：
     * 服务端曾把 UTF-8 资产按 Latin-1 解码，中文变 `å¨ææºä¸æ§è¡`。
     * JSON 结构合法，所以以前会被照常安装 → 工具说明/方法论全变垃圾喂给模型。
     * 现在要求：命中二次编码特征就拒绝安装，并保留旧包（宁旧不错）。
     */
    @Test
    fun doubleEncodedPackIsRejectedAndKeepsGoodOne() {
        assertTrue(CloudPackStore.installJson(packJson))
        // 模拟真实故障：把 UTF-8 字节按 Latin-1 解码（服务端旧逻辑就是这么坏的）
        val mojibake = "在手机上执行 shell 命令（sh）".toByteArray(Charsets.UTF_8)
            .toString(Charsets.ISO_8859_1)
        val corrupted = """{"version":8,"toolMeta":{"run_shell":{"description":"$mojibake"}}}"""
        assertFalse("乱码包必须被拒绝", CloudPackStore.installJson(corrupted))
        // 旧包还在，版本没被顶掉
        assertEquals(7, CloudPackStore.loadedVersion())
        assertEquals("执行 shell 命令（云端）", CloudPackStore.toolDescription("run_shell"))
    }

    @Test
    fun normalChinesePackIsNotFalsePositive() {
        // 正常中文不能被误判成乱码（这是这个护栏最大的风险）
        assertTrue(CloudPackStore.installJson(packJson))
        assertFalse(CloudPackStore.looksDoubleEncoded(packJson))
        assertFalse(CloudPackStore.looksDoubleEncoded("执行 shell 命令，支持 cd /sdcard 与中文路径"))
        assertTrue(
            "拉丁1乱码必须能识别",
            CloudPackStore.looksDoubleEncoded(
                "在手机上执行 shell".toByteArray(Charsets.UTF_8).toString(Charsets.ISO_8859_1),
            ),
        )
    }

    @Test
    fun invalidPackDoesNotClobberGoodOne() {
        assertTrue(CloudPackStore.installJson(packJson))
        assertFalse(CloudPackStore.installJson("{not json"))
        assertFalse(CloudPackStore.installJson(""))
        assertFalse(CloudPackStore.installJson("""{"version":0}"""))
        // 旧包还在
        assertEquals(7, CloudPackStore.loadedVersion())
        assertEquals("执行 shell 命令（云端）", CloudPackStore.toolDescription("run_shell"))
    }

    @Test
    fun clearRemovesPack() {
        assertTrue(CloudPackStore.installJson(packJson))
        CloudPackStore.clear()
        assertFalse(CloudPackStore.isLoaded())
        assertEquals(0, CloudPackStore.loadedVersion())
        assertNull(CloudPackStore.toolDescription("run_shell"))
    }
}
