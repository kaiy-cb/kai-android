package com.mobileagent.ui.tools

import com.mobileagent.execution.LinuxEnvInstaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolEnvFormatTest {

    @Test
    fun linuxLabelsCoverEveryState() {
        assertEquals("已安装", ToolEnvFormat.linuxLabel(LinuxEnvInstaller.State.Ready))
        assertTrue(ToolEnvFormat.linuxLabel(LinuxEnvInstaller.State.NotInstalled).contains("未安装"))
        assertTrue(ToolEnvFormat.linuxLabel(LinuxEnvInstaller.State.Extracting).contains("解压"))
        assertTrue(
            ToolEnvFormat.linuxLabel(LinuxEnvInstaller.State.Failed("boom")).contains("boom"),
        )
        val downloading = LinuxEnvInstaller.State.Downloading(
            label = "rootfs",
            received = 10,
            total = 100,
            source = "官方源",
        )
        assertTrue(ToolEnvFormat.linuxLabel(downloading).contains("下载"))
    }

    @Test
    fun linuxProgressHandlesKnownAndUnknownTotals() {
        assertEquals(
            0.25f,
            ToolEnvFormat.linuxProgress(
                LinuxEnvInstaller.State.Downloading("rootfs", 25, 100, "源"),
            )!!,
            0.001f,
        )
        assertNull(ToolEnvFormat.linuxProgress(LinuxEnvInstaller.State.Downloading("x", 1, 0, "源")))
        assertNull(ToolEnvFormat.linuxProgress(LinuxEnvInstaller.State.Ready))
        // 进度不会超过 1（服务端 total 给少了也不显示 >100%）
        assertEquals(
            1f,
            ToolEnvFormat.linuxProgress(
                LinuxEnvInstaller.State.Downloading("x", 200, 100, "源"),
            )!!,
            0.001f,
        )
    }

    @Test
    fun busyOnlyWhileDownloadingOrExtracting() {
        assertTrue(
            ToolEnvFormat.linuxBusy(LinuxEnvInstaller.State.Downloading("x", 0, 0, "源")),
        )
        assertTrue(ToolEnvFormat.linuxBusy(LinuxEnvInstaller.State.Extracting))
        assertFalse(ToolEnvFormat.linuxBusy(LinuxEnvInstaller.State.Ready))
        assertFalse(ToolEnvFormat.linuxBusy(LinuxEnvInstaller.State.NotInstalled))
    }

    @Test
    fun channelAndFilesLabels() {
        assertEquals("可用", ToolEnvFormat.channelLabel(true))
        assertEquals("不可用", ToolEnvFormat.channelLabel(false))
        assertEquals("未知", ToolEnvFormat.channelLabel(null))
        assertEquals("3 个文件", ToolEnvFormat.filesLabel(3))
        assertEquals("1.0 MB", ToolEnvFormat.linuxSizeText(1024L * 1024L))
        assertEquals("大小未知", ToolEnvFormat.linuxSizeText(0))
    }
}
