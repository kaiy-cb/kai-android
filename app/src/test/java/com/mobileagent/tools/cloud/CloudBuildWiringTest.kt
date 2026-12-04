package com.mobileagent.tools.cloud

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 云端编译接线守卫（2026-11-09 P0）。
 *
 * 本仓库已有"单测全绿但生产没接线"的先例：工具类写好了、没进 ToolRegistry/工具目录/模式策略，
 * 生产里模型永远看不到。这里读源码钉死四处接线（删任何一处测试变红）。
 */
class CloudBuildWiringTest {

    @Test
    fun `tool is registered exposed and classified`() {
        val registry = source("tools/ToolRegistry.kt")
        assertTrue(
            "ToolRegistry 必须持有云端任务实现（并把提问闸门传进去：等待超时可问用户继续/取消）",
            registry.contains("CloudBuildTool(appContext, account, questionGate, okHttp)"),
        )
        assertTrue("cloud_run 必须进 builtins", registry.contains("put(cloudRunTool.name, cloudRunTool)"))
        assertTrue("云端开关关闭必须 fail-closed 隐藏", registry.contains("cloudBuildEnabled == true"))
        assertTrue("执行级必须硬拒绝关闭状态的云端工具", registry.contains("云端环境已在设置中关闭"))
        assertTrue("ToolRegistry 必须持有 CloudEnvTool", registry.contains("CloudEnvTool(appContext, account, okHttp)"))
        assertTrue("cloud_env 必须进 builtins", registry.contains("put(cloudEnvTool.name, cloudEnvTool)"))
        assertTrue("通用工具必须使用 CloudRunTool", registry.contains("CloudRunTool(cloudBuildTool)"))

        val catalog = source("tools/ToolCatalog.kt")
        assertTrue(
            "cloud_run/cloud_env/cloud_ide 必须进 build 组（开发/逆向档自动开放，日常档可 use_tools build）",
            catalog.contains(
                "\"build\" to setOf(\"android_build\", \"apply_draft\", \"cloud_run\", \"cloud_env\", \"cloud_ide\")",
            ),
        )

        // 2026-11-12 会话式工作台：与 cloud_run 同一套接线要求，少一处生产里就不可用
        assertTrue(
            "ToolRegistry 必须持有 CloudIdeTool（并把提问闸门传进去）",
            registry.contains("CloudIdeTool(appContext, account, questionGate, okHttp)"),
        )
        assertTrue("cloud_ide 必须进 builtins", registry.contains("put(cloudIdeTool.name, cloudIdeTool)"))
        assertTrue(
            "cloud_ide 也必须被云端开关 fail-closed 隐藏",
            registry.contains("CLOUD_TOOL_NAMES = setOf(\"cloud_run\", \"cloud_env\", \"cloud_ide\")"),
        )

        // 2026-11-13 用户要求：云端任务长时间没结果时要能问「继续等待 / 取消任务」并真的终止云端任务
        val buildSrc = source("tools/cloud/CloudBuildTool.kt")
        assertTrue("cloud_run 等待较久必须弹提问卡片", buildSrc.contains("askForAnswer("))
        assertTrue("cloud_run 取消必须真的终止云端任务", buildSrc.contains("CloudWaitPolicy.OPTION_CANCEL"))
        assertTrue("cloud_run 必须透出分析细节", buildSrc.contains("detail = o[\"detail\"]"))
        // 2026-11-20：分析进度（第几步/共几步/计划）+ 大样本上传前拦截必须真的接进主链
        assertTrue("cloud_run 必须透出步骤进度", buildSrc.contains("step = o[\"step\"]"))
        assertTrue("cloud_run 必须把步骤计划发给 UI", buildSrc.contains("status.stepsPlan"))
        assertTrue(
            "打包后必须做容量预判（不能把几百 MB 样本白传上去）",
            buildSrc.contains("cloudInputRejectReason(capability, desc.name, desc.maxInputMb"),
        )
        assertTrue(
            "客户端等待上限必须按能力超时算（不能固定 25 分钟假超时）",
            buildSrc.contains("capabilityWaitMs(desc)"),
        )
        assertTrue(
            "客户端超时必须终止云端任务（不能继续烧算力）",
            buildSrc.contains("已终止云端任务"),
        )
        val ideSrc = source("tools/cloud/CloudIdeTool.kt")
        assertTrue("工作台必须走异步 start", ideSrc.contains("/api/kai/cloud/ws/start"))
        assertTrue("工作台必须轮询 status", ideSrc.contains("/api/kai/cloud/ws/status"))
        assertTrue("工作台取消必须真的终止云端任务", ideSrc.contains("/api/kai/cloud/ws/cancel"))

        val modePolicy = source("agent/ModePolicy.kt")
        assertTrue(
            "cloud_run 必须在 ModePolicy 副作用清单里（计划模式会被拒）",
            Regex("SIDE_EFFECT_TOOLS[\\s\\S]{0,1500}?\"cloud_run\"").containsMatchIn(modePolicy),
        )
        assertTrue(
            "cloud_env 是只读查询，必须在计划模式只读白名单里",
            Regex("PLAN_READ_ONLY_TOOLS[\\s\\S]{0,3000}?\"cloud_env\"").containsMatchIn(modePolicy),
        )
    }

    @Test
    fun `client talks to the authenticated cloud gateway only`() {
        val src = source("tools/cloud/CloudBuildTool.kt")
        assertTrue("必须走官方账号后端地址", src.contains("KaiAccountClient.BASE_URL"))
        assertTrue("必须走 PB 网关：权限查询", src.contains("/api/kai/cloud/config"))
        assertTrue("必须走 PB 网关：任务/分片/状态", src.contains("/api/kai/cloud/jobs"))
        assertTrue("必须带账号 token", src.contains("Authorization"))
        assertTrue("必须服务端校验会员，不靠客户端", src.contains("feature_required"))
    }

    @Test
    fun `apk install lets user choose installer app`() {
        val src = source("tools/cloud/CloudBuildTool.kt")
        assertTrue("APK 必须通过 FileProvider 交给系统", src.contains("FileProvider.getUriForFile"))
        assertTrue("必须用 ACTION_VIEW 拉起系统安装方式选择（不强制系统安装器）", src.contains("Intent.ACTION_VIEW"))
        assertTrue("必须处理未知来源设置", src.contains("canRequestPackageInstalls"))
        assertTrue(
            "文案要说明由用户自己选择安装方式",
            src.contains("系统安装方式选择") || src.contains("选择你常用的安装工具"),
        )
        assertTrue("用户明确要求不做强制安装器会话", !src.contains("PackageInstaller.SessionParams"))
    }

    private fun source(relative: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$relative"),
            File("app/src/main/java/com/mobileagent/$relative"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 $relative（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }
}
