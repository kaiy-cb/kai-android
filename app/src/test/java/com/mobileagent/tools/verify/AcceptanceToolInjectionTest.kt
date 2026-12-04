package com.mobileagent.tools.verify

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 安全接线守卫（2026-11-01 审计 P0）：accept_check 的模型参数不允许原样拼进 shell。
 *
 * 背景：`accept_check` 的 `package`/`artifact_path` 来自模型（可被网页/文件提示注入污染），
 * 其中 `dumpsys gfxinfo/package` 以 **root** 执行，而该工具 risk=LOW → 任何审批档位都不弹卡，
 * 等于把 root 命令注入面暴露给内容。纯函数单测只证明 [AcceptanceContract.isValidPackageName]
 * 正确，证明不了工具真的接了它 → 这里读源码钉死接线，并禁止再出现裸参数拼接。
 */
class AcceptanceToolInjectionTest {

    private fun source(): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/tools/verify/AcceptanceTool.kt"),
            File("app/src/main/java/com/mobileagent/tools/verify/AcceptanceTool.kt"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue(
            "找不到 AcceptanceTool.kt（工作目录=${File(".").absolutePath}）",
            found != null,
        )
        return found!!.readText()
    }

    @Test
    fun packageArgIsValidatedBeforeUse() {
        val src = source()
        assertTrue(
            "checkApp 必须先校验包名（AcceptanceContract.isValidPackageName）",
            src.contains("AcceptanceContract.isValidPackageName(pkg)"),
        )
    }

    @Test
    fun modelArgsAreNeverInterpolatedRawIntoShell() {
        val src = source()
        // 裸 `$pkg` 拼 shell（旧实现 dumpsys gfxinfo $pkg 等）必须消失
        assertFalse(
            "不允许再出现裸包名拼 shell：dumpsys (gfxinfo|package) \$pkg",
            Regex("""dumpsys (gfxinfo|package) ${'$'}pkg""").containsMatchIn(src),
        )
        // 裸 artifact_path 拼 shell（旧实现 [ -s $p ]）必须消失
        assertFalse(
            "不允许再出现裸路径拼 shell：[ -s \$p ]",
            src.contains("[ -s \$p ]"),
        )
        // 必须经过单引号安全引用
        assertTrue("package 拼 shell 必须经过 ShellTools.shQuote", src.contains("ShellTools.shQuote(pkg)"))
        assertTrue("artifact_path 拼 shell 必须经过 ShellTools.shQuote", src.contains("ShellTools.shQuote(p)"))
    }
}
