package com.mobileagent.ui.tools

import com.mobileagent.execution.LinuxEnvInstaller

/**
 * 「工具与终端环境」页的纯展示逻辑（可单测）。
 *
 * 这一页回答用户三个问题：① 我的手机现在走哪条执行通道？② 内置 Linux 环境装没装、多大？
 * ③ KAI 的终端工具放在哪、能不能用？
 */
object ToolEnvFormat {

    fun linuxLabel(state: LinuxEnvInstaller.State): String = when (state) {
        is LinuxEnvInstaller.State.Ready -> "已安装"
        is LinuxEnvInstaller.State.NotInstalled -> "未安装（约 30MB，按需下载）"
        is LinuxEnvInstaller.State.Downloading -> "正在下载 " + state.label
        is LinuxEnvInstaller.State.Extracting -> "正在解压…"
        is LinuxEnvInstaller.State.Preparing -> "正在准备常用工具…"
        is LinuxEnvInstaller.State.Failed -> "失败：" + state.message
    }

    /** 下载进度 0..1；未知总大小时返回 null（界面用不确定进度条）。 */
    fun linuxProgress(state: LinuxEnvInstaller.State): Float? {
        val d = state as? LinuxEnvInstaller.State.Downloading ?: return null
        if (d.total <= 0L) return null
        return (d.received.toDouble() / d.total.toDouble()).toFloat().coerceIn(0f, 1f)
    }

    fun channelLabel(ok: Boolean?): String = when (ok) {
        true -> "可用"
        false -> "不可用"
        null -> "未知"
    }

    fun filesLabel(count: Int): String = count.toString() + " 个文件"

    /** 是否处于「正在装」状态（按钮要禁用/换文案）。 */
    fun linuxBusy(state: LinuxEnvInstaller.State): Boolean =
        state is LinuxEnvInstaller.State.Downloading ||
            state is LinuxEnvInstaller.State.Extracting ||
            state is LinuxEnvInstaller.State.Preparing

    fun linuxSizeText(bytes: Long): String {
        if (bytes <= 0L) return "大小未知"
        val mb = bytes / (1024.0 * 1024.0)
        return String.format(java.util.Locale.US, "%.1f MB", mb)
    }
}
