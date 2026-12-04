package com.mobileagent.execution

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 接线守卫（2026-11-01）：后台虚拟屏"通用方案"必须真的接进 [VirtualDisplaySession]。
 *
 * 背景：普通 App 建虚拟屏没有 ADD_TRUSTED_DISPLAY，部分游戏（Unity6+Vulkan）会崩、子 Activity
 * 会跳回主屏。通用做法 = 用 root/Shizuku 以 shell 身份启动特权守护进程 [PrivilegedDisplayClient]，
 * 由它建 TRUSTED 虚拟屏、抓帧、注入输入、退出前 force-stop。
 *
 * 本仓库出过"单测全绿但生产没接线"的事故（见 AGENTS.md R5），所以这里除了纯函数测试，
 * 还用源码守卫钉死：open() 先尝试特权通道、失败必须回退旧通道并记录可读原因；
 * close()/screenshot()/tap() 必须按是否特权分流；守护进程源码必须带 TRUSTED flags 与清理逻辑。
 */
class PrivilegedDisplayWiringTest {

    private fun repoFile(vararg paths: String): File? {
        val candidates = paths.flatMap { p ->
            listOf(File(p), File("app/$p"), File("../$p"))
        }
        return candidates.firstOrNull { it.isFile }
    }

    private fun read(vararg paths: String): String {
        val f = repoFile(*paths)
        assertTrue("找不到文件：${paths.joinToString()}（工作目录=${File(".").absolutePath}）", f != null)
        return f!!.readText()
    }

    @Test
    fun openTriesPrivilegedChannelFirstThenFallsBackWithReadableReason() {
        val src = read("src/main/java/com/mobileagent/execution/VirtualDisplaySession.kt")
        assertTrue(
            "open() 必须先尝试特权通道：openPrivileged(...) == null 时直接成功返回",
            src.contains("val privErr = openPrivileged("),
        )
        assertTrue(
            "特权通道失败必须回退旧通道，并把原因写进 lastOpenWarning（不能静默）",
            src.contains("特权显示通道失败：") && src.contains("已回退普通虚拟屏"),
        )
        assertTrue(
            "旧通道（普通 App 建屏）必须保留：ImageReader.newInstance + createVirtualDisplay 仍在",
            src.contains("dm.createVirtualDisplay(") && src.contains("ImageReader.newInstance("),
        )
    }

    @Test
    fun privilegedBranchesAreWiredIntoScreenshotTapCloseAndPreview() {
        val src = read("src/main/java/com/mobileagent/execution/VirtualDisplaySession.kt")
        assertTrue("isOpen() 必须把特权通道算作打开", src.contains("display != null || privilegedActive"))
        assertTrue("screenshot() 特权分支", src.contains("if (privilegedActive) return screenshotPrivileged()"))
        assertTrue("tap() 特权分支", src.contains("if (privilegedActive) privilegedClient.tap(x, y)"))
        assertTrue("swipe() 特权分支", src.contains("privilegedClient.swipe(fromX, fromY, toX, toY"))
        assertTrue("previewBitmap() 特权分支", src.contains("privilegedClient.captureJpeg(1080, 90)"))
        assertTrue(
            "close() 必须先让守护进程 force-stop + 释放，再走旧 cleanup",
            src.contains("privilegedClient.shutdown()") && src.contains("closeDisplay()"),
        )
        assertTrue(
            "重开/收尾必须能拆掉特权通道（防虚拟屏/App 残留）",
            src.contains("private suspend fun teardownPrivileged()"),
        )
    }

    @Test
    fun legacyFallbackCanBeForcedForDeviceVerification() {
        val src = read("src/main/java/com/mobileagent/execution/VirtualDisplaySession.kt")
        assertTrue("必须有 debugForceLegacy 调试开关（真机验证降级链）", src.contains("var debugForceLegacy"))
        assertTrue("open() 里要尊重 debugForceLegacy", src.contains("if (!debugForceLegacy)"))
        val runner = read("src/debug/java/com/mobileagent/DebugRunner.kt")
        assertTrue("debug op vdisp_backend 必须真的设置开关", runner.contains("debugForceLegacy ="))
    }

    @Test
    fun privilegedClientStartsDaemonViaRootAndSpeaksProtocol() {
        val src = read("src/main/java/com/mobileagent/execution/PrivilegedDisplayClient.kt")
        assertTrue("必须用 root 复制 daemon 到 /data/local/tmp", src.contains("/data/local/tmp/kai-displayd.jar"))
        assertTrue("必须用 nohup + app_process 后台启动", src.contains("nohup env CLASSPATH="))
        assertTrue("必须有 HELLO token 握手（回环端口防串扰）", src.contains("HELLO \$token"))
        assertTrue("必须检查 root/Shizuku 通道（asRoot）", src.contains("asRoot = true"))
        assertTrue("必须有可读失败原因（无 root/守护进程起不来）", src.contains("特权显示通道") || src.contains("特权通道"))
    }

    @Test
    fun daemonSourceCreatesTrustedDisplayAndCleansUpOnExit() {
        val src = read("tools/displayd/DisplaydMain.java")
        assertTrue(
            "守护进程必须优先用 TRUSTED flag（1089 = PUBLIC|SUPPORTS_TOUCH|TRUSTED）",
            src.contains("1089") && src.contains("3137"),
        )
        assertTrue(
            "必须用 com.android.shell 的 package context 绕过 packageName 校验",
            src.contains("createPackageContext(\"com.android.shell\""),
        )
        assertTrue("OPEN 后必须校验进程存活 + 首帧，崩溃要如实 ERR", src.contains("启动后在虚拟屏上崩溃"))
        assertTrue("关闭/断开时必须先 force-stop 目标 App 再释放（防迁回主屏）", src.contains("am force-stop "))
        assertTrue("必须有 CLOSE/QUIT 命令处理", src.contains("case \"CLOSE\"") && src.contains("QUIT"))
    }

    @Test
    fun daemonAssetIsBundledAndBuildScriptExists() {
        val asset = repoFile(
            "src/main/assets/kai-displayd.jar",
            "app/src/main/assets/kai-displayd.jar",
        )
        assertTrue("特权守护进程 jar 必须随 APK 打包（app/src/main/assets/kai-displayd.jar）", asset != null)
        assertTrue("守护进程 jar 不能为空（至少 1KB）", asset!!.length() > 1024)
        val script = repoFile("tools/displayd/build-displayd.ps1")
        assertTrue("必须有可复现构建脚本 tools/displayd/build-displayd.ps1", script != null)
        assertTrue("构建脚本必须生成 app/src/main/assets/kai-displayd.jar", script!!.readText().contains("app\\src\\main\\assets"))
    }
}
