package com.mobileagent.tools

import com.mobileagent.agent.team.SharedTask
import com.mobileagent.agent.team.SharedTaskStatus
import com.mobileagent.agent.team.SharedTaskView
import com.mobileagent.agent.team.TeamMail
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1.3 模型可见文案（纯函数）：任务板/信箱渲染必须"短、信息足、可行动"，且不泄露内部实现。
 *
 * 这些文案会直接进模型上下文，写错的代价是弱模型乱猜（R11）——所以用测试钉住关键事实：
 * 状态、revision（CAS 必需）、ready、依赖、写范围警示、空板的下一步动作。
 */
class TeamBoardTextTest {

    private fun task(
        id: Int,
        revision: Int = 1,
        subject: String = "任务 $id",
        description: String = "",
        status: SharedTaskStatus = SharedTaskStatus.PENDING,
        owner: String? = null,
        blockedBy: List<Int> = emptyList(),
        writeScopes: List<String> = emptyList(),
    ) = SharedTask(
        id = id,
        revision = revision,
        subject = subject,
        description = description,
        status = status,
        owner = owner,
        blockedBy = blockedBy,
        writeScopes = writeScopes,
    )

    @Test
    fun emptyBoardGivesActionableNextStep() {
        val text = TeamBoardText.renderList(emptyList())
        assertTrue(text.contains("空"))
        assertTrue(text.contains("team_task action=create"))
    }

    @Test
    fun listShowsStatusRevisionReadyDependenciesAndOwner() {
        val views = listOf(
            SharedTaskView(task(1), ready = true, writeScopeWarnings = emptyList()),
            SharedTaskView(
                task(2, revision = 3, status = SharedTaskStatus.IN_PROGRESS, owner = "researcher", blockedBy = listOf(1)),
                ready = false,
                writeScopeWarnings = listOf("与 #1 的写范围重叠：src/app"),
            ),
        )
        val text = TeamBoardText.renderList(views)
        assertTrue(text.contains("#1"))
        assertTrue(text.contains("[pending]"))
        assertTrue(text.contains("ready"))
        assertTrue(text.contains("#2"))
        assertTrue(text.contains("[in_progress]"))
        assertTrue(text.contains("rev=3"))
        assertTrue(text.contains("owner=researcher"))
        assertTrue(text.contains("依赖 #1"))
        assertTrue(text.contains("与 #1 的写范围重叠"))
        assertTrue("要提示 CAS 用法", text.contains("revision"))
    }

    @Test
    fun singleTaskRendersDescriptionAndActions() {
        val view = SharedTaskView(
            task(5, subject = "重构登录页", description = "先读代码再改", writeScopes = listOf("src/login")),
            ready = true,
            writeScopeWarnings = emptyList(),
        )
        val text = TeamBoardText.renderTask(view)
        assertTrue(text.contains("#5"))
        assertTrue(text.contains("重构登录页"))
        assertTrue(text.contains("说明：先读代码再改"))
        assertTrue(text.contains("写范围：src/login"))
        assertTrue(text.contains("claim"))
        assertTrue(text.contains("complete"))
    }

    @Test
    fun mailListShowsSenderTargetAndText() {
        val mails = listOf(
            TeamMail(id = 1, from = "lead", to = null, text = "大家先读代码", at = 0L),
            TeamMail(id = 2, from = "reviewer", to = "lead", text = "发现一个回归", at = 0L),
        )
        val text = TeamBoardText.renderMailList(mails)
        assertTrue(text.contains("#1"))
        assertTrue(text.contains("lead"))
        assertTrue(text.contains("广播"))
        assertTrue(text.contains("reviewer→lead"))
        assertTrue(text.contains("发现一个回归"))
    }

    @Test
    fun emptyMailBoxIsClear() {
        assertTrue(TeamBoardText.renderMailList(emptyList()).contains("空"))
    }

    @Test
    fun textDoesNotLeakImplementationDetails() {
        val text = TeamBoardText.renderList(listOf(SharedTaskView(task(1), true, emptyList())))
        assertFalse("不应出现 JSONL/文件名/内部类名", text.contains("jsonl"))
        assertFalse(text.contains("TeamBoardLog"))
        assertFalse(text.contains("seq"))
    }
}
