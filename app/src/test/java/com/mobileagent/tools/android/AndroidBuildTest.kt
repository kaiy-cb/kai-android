package com.mobileagent.tools.android

import com.mobileagent.data.repo.AgentPack
import com.mobileagent.data.repo.CloudPackStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 手机端 Android 构建链命令（顺序/引用错了会白跑几分钟）。
 *
 * 审计 P0-3 的回归重点：
 * - 官方 build-tools 是 x86_64，arm64 真机必须在 setup 后校验 ELF 架构并复用已有的 aarch64 aapt2；
 * - 依赖（unzip/wget/javac）分条检查安装，不能把 JDK 藏在 unzip 的短路分支里；
 * - check 不用 set -e，让末行决定退出码；
 * - install 先 cp 到 /data/local/tmp 再 pm install -r（从 /sdcard 装会被 SELinux 拒）；
 * - verify 用 monkey 启动 + 进程存活 + crash buffer；
 * - projectDir/outApk 走 guest 路径映射（宿主 /storage/emulated/0 → guest /sdcard）。
 * - 2026-10-28：排错正文（报错→原因→处理）已上云，离线只留极短中性兜底；分类逻辑仍在本机。
 */
class AndroidBuildTest {

    @After
    fun tearDown() {
        CloudPackStore.clear()
    }

    @Test
    fun `setup downloads cmdline tools and build tools`() {
        val script = AndroidBuild.setupScript().joinToString("\n")
        assertTrue(script.contains("dl.google.com/android/repository/commandlinetools"))
        assertTrue(script.contains("sdkmanager"))
        assertTrue(script.contains("build-tools;34.0.0"))
        assertTrue(script.contains("platforms;android-34"))
    }

    @Test
    fun `setup checks each dependency separately`() {
        val script = AndroidBuild.setupScript().joinToString("\n")
        // 每条依赖各自判断（真机 bug：JDK 装不装以前取决于 unzip 在不在）
        listOf("unzip", "wget", "javac", "zip", "readelf").forEach {
            assertTrue("缺少独立依赖检查：$it", script.contains("command -v $it >/dev/null || "))
        }
        assertTrue("JDK 必须是含 javac 的包", script.contains("openjdk-17-jdk-headless"))
    }

    @Test
    fun `setup verifies aapt2 arch and reuses aarch64 alternatives`() {
        val script = AndroidBuild.setupScript().joinToString("\n")
        assertTrue("必须用 readelf 校验 ELF 架构", script.contains("readelf -h"))
        assertTrue(script.contains("AAPT2_ARCH_MISMATCH"))
        assertTrue(script.contains("kai-aapt2"))
        // 真机已有的 aarch64 替代品
        assertTrue(script.contains("/usr/lib/android-sdk/build-tools/debian/aapt2"))
        assertTrue(script.contains("/data/data/com.termux/files/usr/bin/aapt2"))
        assertTrue("找不到时要给明确诊断（含替代方案）", script.contains("AAPT2_UNAVAILABLE"))
        // zipalign 也是 x86_64 原生二进制：没有 aarch64 版本时明确跳过对齐
        assertTrue(script.contains("kai-zipalign-skip"))
        assertTrue(script.contains("ZIPALIGN_UNAVAILABLE"))
        // 架构不可用时 setup 必须报不完整（不再假装 OK）
        assertTrue(script.contains("SETUP_INCOMPLETE"))
    }

    @Test
    fun `check reports every required binary`() {
        val script = AndroidBuild.checkScript().joinToString("\n")
        listOf("aapt2", "d8", "apksigner", "zipalign", "android.jar", "javac").forEach {
            assertTrue("missing check for $it", script.contains(it))
        }
    }

    @Test
    fun `check does not use set -e so the last line decides the exit code`() {
        val script = AndroidBuild.checkScript()
        assertFalse("check 不能有 set -e（审计 P0-3）", script.any { it.trim() == "set -e" })
        val last = script.last().trim()
        assertTrue("末行必须是 javac 检查：$last", last.contains("javac"))
        // 架构信息也要打出来（"check 过了但 build 秒失败"的根因）
        assertTrue(script.joinToString("\n").contains("aapt2 ELF"))
    }

    @Test
    fun `build chain order is aapt2 link then javac then d8 then align then sign`() {
        val script = AndroidBuild.buildScript("/tmp/proj", "/tmp/out.apk").joinToString("\n")
        val link = script.indexOf("aapt2 link")
        val javac = script.indexOf("javac ")
        val d8 = script.indexOf("d8 --lib")
        val align = script.indexOf("zipalign")
        val sign = script.indexOf("apksigner sign")
        val verify = script.indexOf("apksigner verify")
        assertTrue("aapt2 link 必须存在", link >= 0)
        assertTrue(link in 0 until javac)
        assertTrue(javac < d8)
        assertTrue(d8 < align)
        assertTrue(align < sign)
        assertTrue(sign < verify)
        assertTrue(script.contains("--min-api 26"))
        // aapt2 编译失败必须原样暴露（不能 `2>/dev/null || echo NO_RES` 吞掉架构错误）
        assertTrue(script.contains("AAPT2_COMPILE_FAILED"))
        assertFalse("不能再吞 aapt2 的 stderr", script.contains("2>/dev/null || echo 'NO_RES'"))
        // 架构不可用时 build 直接给出明确诊断
        assertTrue(script.contains("AAPT2_UNAVAILABLE"))
    }

    @Test
    fun `paths are quoted`() {
        val script = AndroidBuild.buildScript("/sdcard/my proj", "/sdcard/out dir/a.apk").joinToString("\n")
        assertTrue(script.contains("'/sdcard/my proj'"))
        assertTrue(script.contains("'/sdcard/out dir/a.apk'"))
    }

    @Test
    fun `host storage paths are translated into the guest`() {
        val script = AndroidBuild.buildScript(
            "/storage/emulated/0/KAI/proj",
            "/storage/emulated/0/KAI/out/app.apk",
        ).joinToString("\n")
        assertTrue("projectDir 必须翻译成 guest 路径", script.contains("cd '/sdcard/KAI/proj'"))
        assertTrue(script.contains("'/sdcard/KAI/out/app.apk'"))
        assertFalse(script.contains("cd '/storage/emulated"))
    }

    @Test
    fun `guest path rules`() {
        assertEquals("/sdcard/KAI/proj", AndroidBuild.guestPath("/storage/emulated/0/KAI/proj"))
        assertEquals("/sdcard/KAI/proj", AndroidBuild.guestPath("/sdcard/KAI/proj"))
        assertEquals("/kai/proj", AndroidBuild.guestPath("/kai/proj"))
        assertEquals("/data/local/tmp/proj", AndroidBuild.guestPath("/data/local/tmp/proj"))
        // 外置 SD 卡 / 私有数据目录 guest 里不可见：给 null 让工具报明确错误
        assertNull(AndroidBuild.guestPath("/storage/1234-ABCD/proj"))
        // 复审 P2：App 私有目录映射到 guest /kai
        assertEquals("/kai/proj", AndroidBuild.guestPath("/data/data/com.KAI.ai/files/proj"))
    }

    @Test
    fun `install copies to data local tmp before pm install`() {
        val script = AndroidBuild.installScript("/sdcard/KAI/app signed.apk")
        assertTrue("路径要加引号（可能含空格）", script.contains("SRC='/sdcard/KAI/app signed.apk'"))
        assertTrue(script.contains("TMP=/data/local/tmp/kai-install-"))
        val cp = script.indexOf("cp -f")
        val pm = script.indexOf("pm install -r")
        assertTrue("必须先复制到 /data/local/tmp 再安装", cp in 0 until pm)
        assertTrue("安装完要清理临时文件", script.contains("rm -f"))
        assertTrue("copy 失败要报明确原因（root/Shizuku）", script.contains("COPY_FAILED"))
        assertTrue(script.contains("PM_INSTALL_EXIT"))
    }

    @Test
    fun `verify uses monkey then process and crash buffer`() {
        val script = AndroidBuild.verifyScript("com.example.demo", settleSeconds = 5)
        assertTrue(script.contains("PKG=com.example.demo"))
        assertTrue(script.contains("monkey -p"))
        assertTrue(script.contains("sleep 5"))
        assertTrue(script.contains("pidof -s"))
        assertTrue(script.contains("PROCESS_ALIVE"))
        assertTrue(script.contains("PROCESS_DEAD"))
        assertTrue(script.contains("logcat -b crash"))
        assertTrue(script.contains("CRASH_FOUND"))
        assertTrue(script.contains("VERIFY_NOT_INSTALLED"))
    }

    @Test
    fun `verify verdict and pass rule`() {
        assertTrue(AndroidBuild.verifyPassed("PROCESS_ALIVE pid=123\n...\nVERIFY_DONE"))
        assertFalse(AndroidBuild.verifyPassed("PROCESS_ALIVE pid=123\nCRASH_FOUND\nVERIFY_DONE"))
        assertFalse(AndroidBuild.verifyPassed("PROCESS_DEAD\nVERIFY_DONE"))
        assertEquals("未安装（先 build + install 再 verify）", AndroidBuild.verifyVerdict("VERIFY_NOT_INSTALLED com.x"))
        assertTrue(AndroidBuild.verifyVerdict("PROCESS_DEAD\nVERIFY_DONE").contains("闪退"))
        assertTrue(
            AndroidBuild.verifyVerdict("PROCESS_ALIVE pid=1\nCRASH_FOUND\nVERIFY_DONE").contains("崩溃"),
        )
    }

    @Test
    fun `package name is validated before being put into a shell command`() {
        assertTrue(AndroidBuild.isValidPackageName("com.example.demo"))
        assertTrue(AndroidBuild.isValidPackageName("com.KAI.ai"))
        assertFalse(AndroidBuild.isValidPackageName(""))
        assertFalse(AndroidBuild.isValidPackageName("com.example; rm -rf /"))
        assertFalse(AndroidBuild.isValidPackageName("nodots"))
    }

    @Test
    fun `failure classification keeps diagnostics when cloud text is missing`() {
        val arch = AndroidBuild.classifyFailure(126, "aapt2: Exec format error")
        assertTrue(arch?.contains("架构不匹配") == true)
        assertTrue("离线兜底要给出下一步", arch?.contains("setup") == true)
        assertTrue(AndroidBuild.classifyFailure(127, "javac: command not found")?.contains("JDK") == true)
        assertTrue(AndroidBuild.classifyFailure(127, "zip: not found")?.contains("依赖") == true)
        assertTrue(AndroidBuild.classifyFailure(1, "CANNOT LINK EXECUTABLE aapt2")?.contains("CANNOT LINK") == true)
        assertTrue(
            AndroidBuild.classifyFailure(1, "Permission Denial: Injecting to another application requires INJECT_EVENTS")
                ?.contains("Shizuku") == true,
        )
        assertNull(AndroidBuild.classifyFailure(0, ""))
        assertNull(AndroidBuild.classifyFailure(2, "some ordinary failure"))
    }

    @Test
    fun `failure classification prefers cloud troubleshooting text`() {
        CloudPackStore.install(
            AgentPack(
                version = 1,
                texts = mapOf(
                    "android.build.arch_mismatch" to "云端排错：官方 build-tools 只有 x86_64，请复用 aarch64 替代品。",
                ),
            ),
        )
        val arch = AndroidBuild.classifyFailure(1, "AAPT2_ARCH_MISMATCH")
        assertTrue("云端正文优先", arch?.contains("x86_64") == true)
        assertTrue(arch?.contains("aarch64") == true)
    }
}
