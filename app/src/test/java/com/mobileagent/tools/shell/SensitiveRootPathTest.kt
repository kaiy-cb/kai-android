package com.mobileagent.tools.shell

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SEC-01 / 审计 P0-8：文件工具的"敏感 root 读取"判定（供 ToolRegistry 风险门使用）。
 *
 * 目标：默认 AUTO 档下，模型读**其它 App 私有数据/系统目录**要弹一次审批
 * （防"搜索结果注入 → 读 /data/data/com.tencent.mm → http_request 外传"这条链）；
 * 而读自己的目录、工作区、/sdcard 不受影响。
 */
class SensitiveRootPathTest {

    @Test
    fun `other app private data and system dirs are sensitive`() {
        assertTrue(ShellTools.isSensitiveRootPath("/data/data/com.tencent.mm/shared_prefs/a.xml"))
        assertTrue(ShellTools.isSensitiveRootPath("/data/user/0/com.tencent.mm/databases/a.db"))
        assertTrue(ShellTools.isSensitiveRootPath("/data/system/users/0.xml"))
        assertTrue(ShellTools.isSensitiveRootPath("/data/adb/modules/x"))
        assertTrue(ShellTools.isSensitiveRootPath("/data"))
        // R2-P1：/data/local/tmp 是 shell/工具共享暂存区（root 可读但**不是**其它 App 私有数据），
        // 按复审结论加白名单放行；真正的私有数据（/data/data、/data/system、/data/adb）仍敏感。
        assertFalse(ShellTools.isSensitiveRootPath("/data/local/tmp"))
        assertFalse(ShellTools.isSensitiveRootPath("/data/local/tmp/kai_stage/payload"))
        assertFalse(ShellTools.isSensitiveRootPath("/data/local/tmp/kai_x/a"))
        assertTrue(ShellTools.isSensitiveRootPath("/data/data/com.x"))
    }

    @Test
    fun `own app data is not sensitive`() {
        assertFalse(ShellTools.isSensitiveRootPath("/data/data/com.KAI.ai/files/bin/x"))
        assertFalse(ShellTools.isSensitiveRootPath("/data/user/0/com.KAI.ai/files/checkpoints/a.txt"))
        assertFalse(ShellTools.isSensitiveRootPath("/data/user_de/0/com.KAI.ai/files/x"))
        // 前缀边界：com.KAI.ai.evil 不是本 App
        assertTrue(ShellTools.isSensitiveRootPath("/data/data/com.KAI.ai.evil/files/x"))
    }

    @Test
    fun `sdcard and relative paths are not sensitive`() {
        assertFalse(ShellTools.isSensitiveRootPath("/sdcard/Download/a.txt"))
        assertFalse(ShellTools.isSensitiveRootPath("/storage/emulated/0/KAI/sessions/1/x"))
        assertFalse(ShellTools.isSensitiveRootPath("relative/a.txt"))
        assertFalse(ShellTools.isSensitiveRootPath(""))
        assertFalse(ShellTools.isSensitiveRootPath("/system/bin/ls")) // 不是 /data
    }

    @Test
    fun `workspace paths are exempted`() {
        val ws = "/data/local/tmp/kai_ws"
        assertFalse(ShellTools.isSensitiveRootPath("/data/local/tmp/kai_ws/a.txt", workspace = ws))
        assertFalse(ShellTools.isSensitiveRootPath("/data/local/tmp/kai_ws", workspace = ws))
        // /data/local/tmp 是工具链共享暂存区：复审后整体白名单（不再要求审批），
        // 只要路径本身不含 .. / 符号链接穿越即可（见下面的归一化用例）。
        assertFalse(ShellTools.isSensitiveRootPath("/data/local/tmp/kai_ws2/a.txt", workspace = ws))
        assertTrue(ShellTools.isSensitiveRootPath("/data/data/com.tencent.mm/x", workspace = ws))
        // workspace 传 null 时 /data/local/tmp 仍在白名单内
        assertFalse(ShellTools.isSensitiveRootPath("/data/local/tmp/kai_ws/a.txt", workspace = null))
    }

    @Test
    fun `path is normalized before checking`() {
        // 字符串级归一化：//、/./、/../ 都是同一个目录（否则一行路径变体就绕过审批）
        assertTrue(ShellTools.isSensitiveRootPath("//data//data/com.tencent.mm/x"))
        assertTrue(ShellTools.isSensitiveRootPath("/data/./data/com.tencent.mm/x"))
        assertTrue(ShellTools.isSensitiveRootPath("/data/../data/data/com.foo/x"))
        assertTrue(ShellTools.isSensitiveRootPath("/data/other/../data/com.foo"))
        // 归一化后是自己的工作区/自己 App 目录 → 不敏感
        assertFalse(ShellTools.isSensitiveRootPath("/data/data/com.KAI.ai/../com.KAI.ai/files/x"))
        assertFalse(ShellTools.isSensitiveRootPath("/sdcard/../data/data/com.KAI.ai/x"))
    }
}
