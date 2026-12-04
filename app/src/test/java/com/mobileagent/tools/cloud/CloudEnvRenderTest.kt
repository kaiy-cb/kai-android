package com.mobileagent.tools.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * cloud_env 展示文案（2026-11-20 用户要求）：
 * "一行一个能力 + 关键限制 + 说明，让大模型更好用云端环境"。
 *
 * 两个目标同时守：① 模型能选对能力（用法/分组/上限/options 都在）；
 * ② 够短（旧版把长描述全塞进上下文，每次调用都费 token）。
 */
class CloudEnvRenderTest {

    private fun render(json: String): String =
        renderCloudEnv(Json.parseToJsonElement(json).jsonObject)

    private val payload = """
        {
          "allowed": true, "plan": "pro", "max_zip_mb": 800, "chunk_kb": 384,
          "capabilities": [
            {"id":"reverse_pipeline","name":"一键逆向流水线","group":"逆向分析","short":"一键流水线",
             "brief":"APK 整体摸底：加固判定 + il2cpp dump + 反编译 + so 特征 + 总报告",
             "detail":"旧版长描述：扔个 APK 上来摸清底细：manifest/权限/签名 → 引擎与加固判定（360/乐固/易盾…）→ Unity il2cpp 自动 dump → apktool/jadx 反编译 → native so 特征扫描 → 汇总总报告 + 建议下一步",
             "input_kind":"apk_input","output_kind":"zip","member_only":true,
             "limits":{"max_zip_mb":800,"timeout_sec":3600,"max_input_mb":300}},
            {"id":"binary_analysis","name":"二进制深度逆向分析","group":"逆向分析","short":"Ghidra 深度逆向",
             "brief":"函数索引 + 伪 C；>80MB 默认只索引，要伪 C 用 options 指定 targeted",
             "detail":"很长很长的 Ghidra 说明，不应该默认进上下文，否则每次调用都费 token……",
             "input_kind":"native_input","output_kind":"zip","member_only":true,
             "options":["ghidra_mode","ghidra_targets"],
             "options_hint":"ghidra_mode=targeted、ghidra_targets=函数名/0x地址（逗号分隔，支持 *）",
             "limits":{"max_input_mb":120,"timeout_sec":3600}},
            {"id":"android_build","name":"Android 应用编译","group":"构建","short":"Android 编译",
             "brief":"Gradle + SDK/NDK 编译出 debug 签名 APK（install=true 可拉起安装）",
             "detail":"JDK 21 + Android SDK 34/35 + NDK 27 + CMake 3.22 + Gradle 8.13；输出 debug 签名 APK",
             "input_kind":"android_project","output_kind":"apk","member_only":true,
             "limits":{"max_zip_mb":800,"build_timeout_sec":900}}
          ]
        }
    """.trimIndent()

    @Test
    fun `renders one compact line per capability`() {
        val text = render(payload)
        val reverseLine = text.lineSequence().first { it.startsWith("- reverse_pipeline") }
        assertTrue("要有短名", reverseLine.contains("一键流水线"))
        assertTrue("要有上限", reverseLine.contains("≤300MB") && reverseLine.contains("≤60min"))
        assertTrue("要有一句话用途", reverseLine.contains("｜APK 整体摸底"))
        // 一行 = 一个能力，不能把长描述也贴上来
        assertFalse("长描述不应进上下文", text.contains("旧版长描述"))
        assertFalse(text.contains("很长很长的 Ghidra 说明"))
    }

    @Test
    fun `groups capabilities with input hint`() {
        val text = render(payload)
        assertTrue(text.contains("【逆向分析】（输入：样本文件或含样本的目录）"))
        assertTrue(text.contains("【构建】（输入：工程目录）"))
        // 逆向组必须排在构建组前面（服务端顺序即优先级）
        assertTrue(text.indexOf("【逆向分析】") < text.indexOf("【构建】"))
    }

    @Test
    fun `shows usage and option hints so model can act`() {
        val text = render(payload)
        assertTrue("要写清 cloud_run 怎么调", text.contains("cloud_run(capability, path)"))
        assertTrue("要说明不用先装工具链", text.contains("别先在手机装工具链"))
        // options 只占一行（不是每个能力一行），否则又变成长篇
        assertTrue("options 要压缩成一行", text.contains("options（仅部分能力）：binary_analysis→ghidra_mode=targeted"))
        assertTrue("要提醒大样本耗时", text.contains("接近上限时耗时"))
        assertTrue("要说明产物与清理", text.contains("report/") && text.contains("删除"))
    }

    @Test
    fun `falls back to truncated detail on old server payload`() {
        val old = """
            {"allowed":true,"plan":"pro","max_zip_mb":800,"capabilities":[
              {"id":"native_analysis","name":"Native/SO 分析","input_kind":"native_input",
               "detail":"file/readelf/objdump/rizin/strings：架构、加固特征、依赖库、符号、可疑字符串；输出报告 zip",
               "limits":{"max_input_mb":400,"timeout_sec":900}}
            ]}
        """.trimIndent()
        val text = render(old)
        assertTrue("缺 brief 时要用短名兜底", text.contains("- native_analysis Native/SO 分析"))
        assertTrue("缺 brief 时截断 detail 兜底", text.contains("file/readelf/objdump"))
        assertTrue("兜底也要带上限", text.contains("≤400MB"))
        assertTrue("旧服务端没有分组时也要有段落标题", text.contains("【能力】"))
    }

    @Test
    fun `unavailable account gets a short actionable message`() {
        val text = render("""{"allowed":false,"plan":"free","max_zip_mb":800}""")
        assertTrue(text.contains("不可用"))
        assertTrue(text.contains("开通会员"))
        assertFalse(text.contains("cloud_run("))
    }

    @Test
    fun `output stays small for full capability list`() {
        // 16 个能力、每个 400 字长描述的老体积约 2000+ 字；新格式要明显更小，
        // 否则每次 cloud_env 都白烧 token（用户明确要求省 token）。
        val caps = (1..16).joinToString(",") { i ->
            """{"id":"cap_$i","name":"能力$i 全名很长很长很长很长","group":"逆向分析","short":"短名$i",
               "brief":"一句话说明这个能力做什么以及什么时候用它，控制在四十五字以内比较合适",
               "detail":"${"长描述".repeat(100)}","input_kind":"native_input","member_only":true,
               "options_hint":"opt_a=x、opt_b=y",
               "limits":{"max_input_mb":120,"timeout_sec":3600}}"""
        }
        val text = render("""{"allowed":true,"plan":"pro","max_zip_mb":800,"capabilities":[$caps]}""")
        assertTrue("16 个能力的说明要控制在 2000 字内（实际 ${text.length}）", text.length < 2000)
    }
}
