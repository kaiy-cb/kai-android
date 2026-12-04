package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 云端编译进度解析（2026-11-09 用户要求：聊天里要看到上传/服务端编译进度）。
 *
 * 标记行是 UI 协议（`[cloud-progress] ...`），解析错会让进度条乱跳/把内部标记显示给用户。
 */
class CloudProgressTest {

    @Test
    fun `parses upload progress`() {
        val ui = parseCloudProgress("打包项目\n[cloud-progress] upload=42\n上传项目 42%")
        assertEquals(42, ui?.uploadPercent)
        assertTrue(ui!!.upload)
        assertFalse(ui.done)
    }

    @Test
    fun `parses compiling stage with elapsed tasks and last task`() {
        val ui = parseCloudProgress(
            "[cloud-progress] stage=compiling elapsed=12 tasks=27 task=:app:compileDebugKotlin",
        )
        assertEquals("compiling", ui?.stage)
        assertEquals(12L, ui?.elapsedSec)
        assertEquals(27, ui?.tasksDone)
        assertEquals(":app:compileDebugKotlin", ui?.lastTask)
        assertTrue(!ui!!.upload)
    }

    @Test
    fun `queued and done stages`() {
        assertEquals("queued", parseCloudProgress("[cloud-progress] stage=queued")?.stage)
        val done = parseCloudProgress("[cloud-progress] stage=done")
        assertEquals(true, done?.done)
    }

    @Test
    fun `parses queue position and eta`() {
        val ui = parseCloudProgress("[cloud-progress] stage=queued ahead=12 eta=420")
        assertEquals("queued", ui?.stage)
        assertEquals(12, ui?.queueAhead)
        assertEquals(420L, ui?.etaSec)
    }

    @Test
    fun `last marker wins`() {
        val ui = parseCloudProgress(
            "[cloud-progress] stage=queued\n" +
                "[cloud-progress] stage=compiling elapsed=3 tasks=5 task=:app:mergeDebugResources\n" +
                "编译日志：...",
        )
        assertEquals("compiling", ui?.stage)
        assertEquals(5, ui?.tasksDone)
    }

    @Test
    fun `parses marker even when preceding chunks are concatenated without newline`() {
        val ui = parseCloudProgress(
            "检查云端编译权限…打包项目：/x\n[cloud-progress] stage=compiling elapsed=8 tasks=12 task=:app:compileDebugKotlin\n" +
                "编译日志：> Task :app:compileDebugKotlin",
        )
        assertEquals("compiling", ui?.stage)
        assertEquals(12, ui?.tasksDone)
        assertEquals(":app:compileDebugKotlin", ui?.lastTask)
    }

    @Test
    fun `no marker returns null`() {
        assertNull(parseCloudProgress(null))
        assertNull(parseCloudProgress(""))
        assertNull(parseCloudProgress("普通输出\n没有标记"))
    }

    @Test
    fun `strip removes protocol lines for display`() {
        val text = "[cloud-progress] upload=10\n上传项目 10%\n[cloud-progress] stage=compiling\n编译中"
        assertEquals("上传项目 10%\n编译中", stripCloudProgressLines(text))
    }

    @Test
    fun `tail is last non blank plain line`() {
        val text = "第一行\n[cloud-progress] stage=compiling\n最后一行\n\n"
        assertEquals("最后一行", cloudProgressTail(text))
    }

    @Test
    fun `analysis stages are distinct from build stages`() {
        val analyzing = parseCloudProgress("[cloud-progress] stage=analyzing elapsed=7")
        assertEquals("analyzing", analyzing?.stage)
        assertEquals(7L, analyzing?.elapsedSec)
        assertFalse(analyzing!!.done)

        val done = parseCloudProgress("[cloud-progress] stage=done_analysis")
        assertEquals("done_analysis", done?.stage)
        assertFalse(done!!.done)
    }

    @Test
    fun `parses analysis detail with chinese and spaces`() {
        val ui = parseCloudProgress(
            "[cloud-progress] stage=decompile elapsed=9 detail=正在反编译 0x12E079C（main）",
        )
        assertEquals("decompile", ui?.stage)
        assertEquals(9L, ui?.elapsedSec)
        assertEquals("正在反编译 0x12E079C（main）", ui?.detail)
    }

    @Test
    fun `detail does not swallow following tokens`() {
        val ui = parseCloudProgress(
            "[cloud-progress] stage=scan elapsed=3 tasks=2 detail=正在扫描 libil2cpp.so\n下一行普通输出",
        )
        assertEquals("scan", ui?.stage)
        assertEquals(3L, ui?.elapsedSec)
        assertEquals(2, ui?.tasksDone)
        assertEquals("正在扫描 libil2cpp.so", ui?.detail)
    }

    @Test
    fun `plain marker has no detail`() {
        assertNull(parseCloudProgress("[cloud-progress] stage=compiling")?.detail)
    }

    @Test
    fun `analysis and workspace stages have readable labels`() {
        assertEquals("正在解包…", cloudStageLabel("unzip"))
        assertEquals("正在反编译…", cloudStageLabel("decompile"))
        assertEquals("正在建立函数索引…", cloudStageLabel("index"))
        assertEquals("云端分析中", cloudStageLabel("ws_analyzing"))
        assertNull(cloudStageLabel("something_new"))
    }

    /**
     * 2026-11-20 用户要求：分析任务要能看到"第几步/共几步/还剩哪些"。
     * 只在标记里给 stage 已经不够（旧 UI 只显示一句话），这里锁定步骤清单的解析。
     */
    @Test
    fun `parses analysis step plan`() {
        val ui = parseCloudProgress(
            "[cloud-progress] stage=targeted elapsed=95 step=3 total=4 " +
                "plan=scan,index,targeted,report detail=Ghidra 正在分析 libil2cpp.so（52 MB）",
        )
        assertEquals("targeted", ui?.stage)
        assertEquals(3, ui?.step)
        assertEquals(4, ui?.stepsTotal)
        assertEquals(listOf("scan", "index", "targeted", "report"), ui?.stepsPlan)
        assertEquals("Ghidra 正在分析 libil2cpp.so（52 MB）", ui?.detail)
        assertEquals(95L, ui?.elapsedSec)
    }

    @Test
    fun `analysis step plan ignores broken tokens`() {
        val ui = parseCloudProgress("[cloud-progress] stage=scan step=1 total=3 plan=scan,,bad-token,report")
        assertEquals(1, ui?.step)
        assertEquals(3, ui?.stepsTotal)
        // 非法阶段 id 不能进清单（否则会渲染出乱码/半截文案）
        assertEquals(listOf("scan", "report"), ui?.stepsPlan)
    }

    @Test
    fun `step tokens never break detail extraction`() {
        val ui = parseCloudProgress(
            "[cloud-progress] stage=decompile step=2 total=5 pct=40 plan=unzip,decompile,scan,report,pack " +
                "detail=apktool 解包 / jadx 反编译中（已 15s）",
        )
        assertEquals(40, ui?.stepPct)
        assertEquals("apktool 解包 / jadx 反编译中（已 15s）", ui?.detail)
    }

    @Test
    fun `step trail uses noun phrases without zhengzai prefix`() {
        // "已完成 正在扫描文件与依赖" 读起来是病句：清单里必须去掉"正在…"
        assertEquals("扫描文件与依赖", cloudStepNoun("scan"))
        assertEquals("生成报告", cloudStepNoun("report"))
        assertEquals("解包", cloudStepNoun("unzip"))
        assertNull(cloudStepNoun("unknown_stage"))
    }

    private fun assertFalse(value: Boolean) {
        org.junit.Assert.assertFalse(value)
    }
}
