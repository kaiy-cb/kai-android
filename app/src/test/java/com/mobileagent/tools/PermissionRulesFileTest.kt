package com.mobileagent.tools

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** rememberedLines/removeLine（2026-11-16 体验审计 P0-2：记住的规则必须能看到、能撤销）。 */
@RunWith(RobolectricTestRunner::class)
class PermissionRulesFileTest {

    private val ctx: Context = RuntimeEnvironment.getApplication()

    private fun clean() {
        PermissionRules.file(ctx).delete()
    }

    @Test
    fun rememberedLinesSkipCommentsAndKeepOrder() {
        clean()
        PermissionRules.append(ctx, "allow run_shell pm list *")
        PermissionRules.append(ctx, "allow download_file domain:github.com")
        val lines = PermissionRules.rememberedLines(ctx)
        assertEquals(listOf("allow run_shell pm list *", "allow download_file domain:github.com"), lines)
        // 幂等：同一条不重复
        PermissionRules.append(ctx, "allow run_shell pm list *")
        assertEquals(2, PermissionRules.rememberedLines(ctx).size)
    }

    @Test
    fun removeLineDeletesOnlyThatRuleAndKeepsComments() {
        clean()
        PermissionRules.append(ctx, "allow run_shell pm list *")
        PermissionRules.append(ctx, "allow download_file domain:github.com")
        assertTrue(PermissionRules.removeLine(ctx, "allow run_shell pm list *"))
        assertEquals(listOf("allow download_file domain:github.com"), PermissionRules.rememberedLines(ctx))
        // 注释头保留（用户手写文件的说明不该被删）
        assertTrue(PermissionRules.file(ctx).readText().contains("#"))
        assertFalse("重复删除同一条要返回 false", PermissionRules.removeLine(ctx, "allow run_shell pm list *"))
        // 全部撤销后规则判定回到风险表
        assertTrue(PermissionRules.removeLine(ctx, "allow download_file domain:github.com"))
        assertEquals(0, PermissionRules.load(ctx).rules.size)
    }

    @Test
    fun emptyStateIsSafe() {
        clean()
        assertEquals(emptyList<String>(), PermissionRules.rememberedLines(ctx))
        assertFalse(PermissionRules.removeLine(ctx, "allow run_shell x"))
    }
}
