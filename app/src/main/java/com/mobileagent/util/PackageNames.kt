package com.mobileagent.util

/**
 * Android 包名安全校验。
 *
 * 为什么需要（真机审计发现的 root 命令注入）：崩溃监控会把"目标包名"拼进
 * `su -c "pidof $pkg"`。包名来自模型生成的工具参数——如果不校验，
 * `com.x; rm -rf /data/adb` 这类字符串会被 root shell 执行。
 *
 * 规则：至少两段、每段只允许字母/数字/下划线，长度合理；不允许空白、引号、`;`、`|`、`$`、
 * 反引号等任何 shell 元字符。
 */
object PackageNames {

    private val RE = Regex("^[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+$")

    fun isSafe(name: String?): Boolean {
        val n = name?.trim().orEmpty()
        return n.length in 3..255 && RE.matches(n)
    }
}
