package com.mobileagent.security

import com.mobileagent.tools.SensitiveReadGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SEC-01（审计 P0-8）：read_file / list_dir / search_files 落在其它 App 的 /data 私有目录上时
 * 必须被识别为"需要 root 读其它应用数据"→ 由 riskGate 强制 HIGH 审批。
 *
 * 这里锁的是**纯路径判定**：命中/不命中分别是什么，以及相对路径 `..` 逃逸不能漏
 * （ShellTools.resolvePath 只做字符串拼接，`/sdcard/KAI/sessions/1/../../../../data/...`
 * 在 sed 眼里就是 `/data/...`）。
 */
class SensitiveReadGateTest {

    private val workspace = "/sdcard/KAI/sessions/7"

    @Test
    fun otherAppPrivateDataIsSensitive() {
        assertEquals(
            "/data/data/com.tencent.mm/shared_prefs/auth.xml",
            SensitiveReadGate.sensitivePath(
                "read_file",
                "/data/data/com.tencent.mm/shared_prefs/auth.xml",
                workspace,
            ),
        )
        assertNotNull("目录枚举同样是跨应用读取", SensitiveReadGate.sensitivePath("list_dir", "/data/data", workspace))
        assertNotNull("按内容搜索会把私有数据整段带出来", SensitiveReadGate.sensitivePath("search_files", "/data/app/com.foo", workspace))
        // R2-P1：/data/local/tmp 是 shell/工具共享暂存区，不是其它 App 私有数据 → 白名单放行
        assertNull(
            "/data/local/tmp 不按敏感处理（白名单）",
            SensitiveReadGate.sensitivePath("read_file", "/data/local/tmp/frida-server", workspace),
        )
    }

    @Test
    fun ownAppSharedStorageAndWorkspaceAreNotSensitive() {
        assertNull(
            "本 App 私有目录（检查点/工具箱/会话文件）不算其它应用数据",
            SensitiveReadGate.sensitivePath("read_file", "/data/user/0/com.KAI.ai/files/permissions.txt", workspace),
        )
        assertNull(
            SensitiveReadGate.sensitivePath("read_file", "/data/data/com.KAI.ai/files/x", workspace),
        )
        assertNull(SensitiveReadGate.sensitivePath("list_dir", "/sdcard/Download", workspace))
        assertNull(SensitiveReadGate.sensitivePath("read_file", "$workspace/index.html", workspace))
        assertNull(SensitiveReadGate.sensitivePath("read_file", "/storage/emulated/0/KAI/a.md", workspace))
    }

    @Test
    fun relativePathWithoutTraversalResolvesInsideWorkspace() {
        assertNull(SensitiveReadGate.sensitivePath("read_file", "notes/a.md", workspace))
        assertNull(SensitiveReadGate.sensitivePath("read_file", ".", workspace))
        assertNull(SensitiveReadGate.sensitivePath("read_file", "", workspace))
        assertNull(SensitiveReadGate.sensitivePath("read_file", "~/notes/a.md", workspace))
    }

    @Test
    fun relativeTraversalCannotEscapeToOtherAppData() {
        // /sdcard/KAI/sessions/7 + 4×.. → /data/data/com.tencent.mm/x
        val escaped = "../../../../data/data/com.tencent.mm/x"
        assertEquals(
            "/data/data/com.tencent.mm/x",
            SensitiveReadGate.sensitivePath("read_file", escaped, workspace),
        )
        // 工作区未知时不能确定落点：含 .. 就保守按敏感处理（宁可多问一次）
        assertEquals(escaped, SensitiveReadGate.sensitivePath("read_file", escaped, null))
        assertNull("不含 .. 的相对路径在工作区未知时按普通路径处理", SensitiveReadGate.sensitivePath("read_file", "notes/a.md", null))
    }

    @Test
    fun redundantSlashesAndDotSegmentsAreNormalizedFirst() {
        assertEquals(
            "/data/data/com.x/a",
            SensitiveReadGate.sensitivePath("read_file", "//data//./data//com.x/a", workspace),
        )
        assertEquals(
            "/data/data/com.x/a",
            SensitiveReadGate.sensitivePath("read_file", "/data/data/tmp/../com.x/a", workspace),
        )
    }

    @Test
    fun symlinkedPathIsResolvedBeforeJudging() {
        // 设备上 `/sdcard/KAI/link` 可能是指向 /data/data/com.x 的符号链接：
        // 纯字符串判断会把 /sdcard 放行，canonicalize 之后才看得见真实落点。
        val canonicalize: (String) -> String? = { p ->
            if (p == "/sdcard/KAI/link/token") "/data/data/com.x/token" else p
        }
        assertEquals(
            "/data/data/com.x/token",
            SensitiveReadGate.sensitivePath("read_file", "/sdcard/KAI/link/token", workspace, canonicalize),
        )
        // canonicalize 失败（无权限/路径不存在）时退回原路径判断，不能因此放行绝对 /data 路径
        val failing: (String) -> String? = { null }
        assertEquals(
            "/data/data/com.y/token",
            SensitiveReadGate.sensitivePath("read_file", "/data/data/com.y/token", workspace, failing),
        )
    }

    @Test
    fun nonReadFileToolsAreOutOfScope() {
        assertNull(
            "只读文件工具才会静默回退 root 读；写工具由 ProtectedPaths/CommandRisk 另行把关",
            SensitiveReadGate.sensitivePath("write_file", "/data/data/com.x/a", workspace),
        )
        assertNull(SensitiveReadGate.sensitivePath("run_shell", "/data/data/com.x", workspace))
    }

    @Test
    fun traversalDetectorIsStrict() {
        assertTrue(SensitiveReadGate.hasParentTraversal("a/../b"))
        assertTrue(SensitiveReadGate.hasParentTraversal("..\\data\\x"))
        assertTrue(!SensitiveReadGate.hasParentTraversal("../a".replace("..", "...")))
        assertTrue(!SensitiveReadGate.hasParentTraversal("a/..b/c"))
    }

    // ---------- R2-P0-01 回归：`~` 穿透 / /proc 别名 / 符号链接 ----------

    @Test
    fun tildeTraversalCannotEscapeToOtherAppData() {
        val home = "/sdcard/KAI"
        // `~` 展开后必须继续 `..` 折叠再判定（旧实现见到 ~ 直接 return null = 穿透）
        assertEquals(
            "/data/data/com.tencent.mm/shared_prefs/auth.xml",
            SensitiveReadGate.sensitivePath(
                "read_file",
                "~/../../../../data/data/com.tencent.mm/shared_prefs/auth.xml",
                workspace,
                canonicalize = null,
                homeBase = home,
            ),
        )
        assertNotNull(
            "list_dir/search_files 同样要被拦住",
            SensitiveReadGate.sensitivePath("list_dir", "~/../../../../data/data", workspace, canonicalize = null, homeBase = home),
        )
        // 正常的 ~ 路径（家目录/工作区）不敏感
        assertNull(
            SensitiveReadGate.sensitivePath("read_file", "~/notes/a.md", workspace, canonicalize = null, homeBase = home),
        )
        // 拿不到家目录时：无 `..` 维持旧行为（不敏感）；有 `..` 保守按敏感
        assertNull(SensitiveReadGate.sensitivePath("read_file", "~/notes/a.md", workspace))
        assertNotNull(SensitiveReadGate.sensitivePath("read_file", "~/../../data/data/com.x/a", workspace))
    }

    @Test
    fun procRootAliasIsNotAnEscapeHatch() {
        // /proc/<pid>/root 是 `/` 的等价别名（root 下可读），必须先剥别名再判
        assertEquals(
            "/data/data/com.x/token",
            SensitiveReadGate.sensitivePath("read_file", "/proc/self/root/data/data/com.x/token", workspace),
        )
        assertEquals(
            "/data/data/com.x/token",
            SensitiveReadGate.sensitivePath("read_file", "/proc/1/root/data/data/com.x/token", workspace),
        )
        // ~ 展开与穿越组合：不能因为组合写法放行
        assertNotNull(
            SensitiveReadGate.sensitivePath(
                "read_file",
                "~/link/../data/data/com.x/token",
                workspace,
                canonicalize = null,
                homeBase = "/sdcard/KAI",
            ),
        )
    }

    @Test
    fun symlinkUnderSdcardToPrivateDataIsSensitive() {
        // 设备上 /sdcard/KAI/link → /data/data/com.x；canonicalPath 解开后必须判定为敏感
        val canonicalize: (String) -> String? = { p ->
            if (p == "/sdcard/KAI/link/token") "/data/data/com.x/token" else p
        }
        assertEquals(
            "/data/data/com.x/token",
            SensitiveReadGate.sensitivePath("read_file", "~/link/token", workspace, canonicalize, homeBase = "/sdcard/KAI"),
        )
    }

    @Test
    fun approvalTicketIsPathScoped() {
        SensitiveReadGate.clearApprovalsForTest()
        try {
            assertTrue(!SensitiveReadGate.isApproved("/data/data/com.x/token"))
            SensitiveReadGate.noteApproved("/data/data/com.x/token")
            assertTrue(SensitiveReadGate.isApproved("/data/data/com.x/token"))
            assertTrue(
                "别的路径不能用同一张票子",
                !SensitiveReadGate.isApproved("/data/data/com.y/token"),
            )
        } finally {
            SensitiveReadGate.clearApprovalsForTest()
        }
    }
}
