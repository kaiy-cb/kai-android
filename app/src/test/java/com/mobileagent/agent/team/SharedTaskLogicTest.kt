package com.mobileagent.agent.team

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 共享任务板纯逻辑测试（钉住 P1.3 API 规格里最容易写错的语义）：
 * CAS 版本冲突文案、DAG（依赖/无环/墓碑）、ready 派生、写范围前缀重叠、邮箱 id/文本规范化。
 *
 * 说明：这些测试**不碰文件/Android**，只验证 [SharedTaskLogic] 的纯函数行为；
 * 持久化回放在 [TeamBoardLogTest]。
 */
class SharedTaskLogicTest {

    // ---------- 测试辅助 ----------

    private fun task(
        id: Int,
        subject: String = "任务$id",
        status: SharedTaskStatus = SharedTaskStatus.PENDING,
        owner: String? = null,
        blockedBy: List<Int> = emptyList(),
        writeScopes: List<String> = emptyList(),
        revision: Int = 1,
    ): SharedTask = SharedTask(
        id = id,
        revision = revision,
        subject = subject,
        status = status,
        owner = owner,
        blockedBy = blockedBy,
        writeScopes = writeScopes,
    )

    private fun board(vararg tasks: SharedTask): Map<Int, SharedTask> = tasks.associateBy { it.id }

    private fun createOk(result: SharedTaskLogic.CreateResult): SharedTask =
        (result as? SharedTaskLogic.CreateResult.Ok)?.task
            ?: throw AssertionError("期望 CreateResult.Ok，实际是 $result")

    private fun createRejected(result: SharedTaskLogic.CreateResult): String =
        (result as? SharedTaskLogic.CreateResult.Rejected)?.message
            ?: throw AssertionError("期望 CreateResult.Rejected，实际是 $result")

    private fun updateOk(result: SharedTaskLogic.UpdateResult): SharedTask =
        (result as? SharedTaskLogic.UpdateResult.Ok)?.task
            ?: throw AssertionError("期望 UpdateResult.Ok，实际是 $result")

    private fun updateRejected(result: SharedTaskLogic.UpdateResult): String =
        (result as? SharedTaskLogic.UpdateResult.Rejected)?.message
            ?: throw AssertionError("期望 UpdateResult.Rejected，实际是 $result")

    private fun newTask(subject: String = "写测试", blockedBy: List<Int> = emptyList()): SharedTaskLogic.CreateRequest =
        SharedTaskLogic.CreateRequest(subject = subject, blockedBy = blockedBy)

    private fun request(
        id: Int,
        expectedRevision: Int,
        action: SharedTaskLogic.UpdateAction,
        subject: String? = null,
        description: String? = null,
        owner: String? = null,
        blockedBy: List<Int>? = null,
        writeScopes: List<String>? = null,
    ): SharedTaskLogic.UpdateRequest = SharedTaskLogic.UpdateRequest(
        id = id,
        expectedRevision = expectedRevision,
        action = action,
        subject = subject,
        description = description,
        owner = owner,
        blockedBy = blockedBy,
        writeScopes = writeScopes,
    )

    // ---------- create ----------

    @Test
    fun `create starts id at 1 and continues after max`() {
        val first = createOk(SharedTaskLogic.create(emptyMap(), newTask()))
        assertEquals(1, first.id)
        assertEquals(1, first.revision)
        assertEquals(SharedTaskStatus.PENDING, first.status)
        assertNull(first.owner)

        val next = createOk(SharedTaskLogic.create(board(task(3)), newTask()))
        assertEquals(4, next.id)

        // 墓碑仍占 id：id 单调递增、绝不复用（回放/审计要稳定身份）
        val afterTombstone = createOk(SharedTaskLogic.create(board(task(7, status = SharedTaskStatus.DELETED)), newTask()))
        assertEquals(8, afterTombstone.id)
    }

    @Test
    fun `create trims subject and rejects blank or oversized subject`() {
        val cleaned = createOk(SharedTaskLogic.create(emptyMap(), newTask("  写测试  ")))
        assertEquals("写测试", cleaned.subject)

        assertTrue(createRejected(SharedTaskLogic.create(emptyMap(), newTask("   "))).contains("subject 不能为空"))
        val tooLong = "x".repeat(SharedTaskLogic.MAX_SUBJECT + 1)
        assertTrue(createRejected(SharedTaskLogic.create(emptyMap(), newTask(tooLong))).contains("subject 过长"))

        // 边界：正好 200 字符合法
        val exact = "x".repeat(SharedTaskLogic.MAX_SUBJECT)
        assertEquals(SharedTaskLogic.MAX_SUBJECT, createOk(SharedTaskLogic.create(emptyMap(), newTask(exact))).subject.length)
    }

    @Test
    fun `create rejects oversized description`() {
        val tooLong = SharedTaskLogic.CreateRequest(subject = "ok", description = "d".repeat(SharedTaskLogic.MAX_DESCRIPTION + 1))
        assertTrue(createRejected(SharedTaskLogic.create(emptyMap(), tooLong)).contains("description 过长"))
        val exact = SharedTaskLogic.CreateRequest(subject = "ok", description = "d".repeat(SharedTaskLogic.MAX_DESCRIPTION))
        assertEquals(SharedTaskLogic.MAX_DESCRIPTION, createOk(SharedTaskLogic.create(emptyMap(), exact)).description.length)
    }

    @Test
    fun `create validates blockedBy exists and is not deleted`() {
        val missing = createRejected(SharedTaskLogic.create(emptyMap(), newTask(blockedBy = listOf(99))))
        assertTrue(missing.contains("不存在"))
        assertTrue(missing.contains("#99"))

        val deletedBoard = board(task(2, status = SharedTaskStatus.DELETED))
        val deleted = createRejected(SharedTaskLogic.create(deletedBoard, newTask(blockedBy = listOf(2))))
        assertTrue(deleted.contains("已删除"))
        assertTrue(deleted.contains("#2"))
    }

    @Test
    fun `create normalizes write scopes`() {
        val created = createOk(
            SharedTaskLogic.create(
                emptyMap(),
                SharedTaskLogic.CreateRequest(
                    subject = "ok",
                    writeScopes = listOf(" src/app ", "", "./docs/", "src//app", "src/app/", " docs "),
                ),
            ),
        )
        assertEquals(listOf("src/app", "docs"), created.writeScopes)
    }

    @Test
    fun `create rejects absolute parent or oversized write scopes`() {
        fun rejectedScopes(scopes: List<String>): String = createRejected(
            SharedTaskLogic.create(emptyMap(), SharedTaskLogic.CreateRequest(subject = "ok", writeScopes = scopes)),
        )

        assertTrue(rejectedScopes(listOf("/etc/passwd")).contains("绝对路径"))
        assertTrue(rejectedScopes(listOf("~/private")).contains("绝对路径"))
        assertTrue(rejectedScopes(listOf("C:/Users/x")).contains("绝对路径"))
        assertTrue(rejectedScopes(listOf("../outside")).contains(".."))
        assertTrue(rejectedScopes(listOf("src/../x")).contains(".."))
        assertTrue(rejectedScopes((1..SharedTaskLogic.MAX_SCOPES + 1).map { "p$it" }).contains("最多"))
        assertTrue(
            rejectedScopes(listOf("a".repeat(SharedTaskLogic.MAX_SCOPE_LEN + 1))).contains("过长"),
        )
    }

    @Test
    fun `create enforces task capacity but ignores tombstones`() {
        val full = (1..SharedTaskLogic.MAX_TASKS).associate { it to task(it) }
        val rejected = createRejected(SharedTaskLogic.create(full, newTask()))
        assertTrue(rejected.contains("上限 ${SharedTaskLogic.MAX_TASKS}"))

        // 墓碑不占容量：64 个墓碑时仍能建新任务（id 继续 +1）
        val tombstones = (1..SharedTaskLogic.MAX_TASKS).associate {
            it to task(it, status = SharedTaskStatus.DELETED)
        }
        assertEquals(SharedTaskLogic.MAX_TASKS + 1, createOk(SharedTaskLogic.create(tombstones, newTask())).id)
    }

    // ---------- update：CAS 与通用拒绝 ----------

    @Test
    fun `update rejects unknown task`() {
        val message = updateRejected(
            SharedTaskLogic.update(emptyMap(), request(3, 1, SharedTaskLogic.UpdateAction.CLAIM, owner = "w")),
        )
        assertTrue(message.contains("不存在"))
        assertTrue(message.contains("#3"))
    }

    @Test
    fun `update CAS conflict has exact actionable message and leaves snapshot untouched`() {
        val tasks = board(task(1, revision = 3))
        val result = SharedTaskLogic.update(
            tasks,
            request(1, expectedRevision = 2, action = SharedTaskLogic.UpdateAction.CLAIM, owner = "w"),
        )
        val message = updateRejected(result)
        // 文案被 Lead 的 store/工具依赖，逐字钉住（任务描述里给了固定文案）
        assertEquals("版本冲突：任务 #1 当前 revision=3（请先 list/get 重新读取后再改）", message)
        // 失败不得改快照
        assertEquals(3, tasks.getValue(1).revision)
        assertEquals(SharedTaskStatus.PENDING, tasks.getValue(1).status)
    }

    @Test
    fun `successful updates increment revision each time`() {
        val tasks = board(task(1))
        val claimed = updateOk(
            SharedTaskLogic.update(tasks, request(1, 1, SharedTaskLogic.UpdateAction.CLAIM, owner = "worker-a")),
        )
        assertEquals(2, claimed.revision)
        assertEquals(SharedTaskStatus.IN_PROGRESS, claimed.status)
        assertEquals("worker-a", claimed.owner)

        val completed = updateOk(
            SharedTaskLogic.update(board(claimed), request(1, 2, SharedTaskLogic.UpdateAction.COMPLETE)),
        )
        assertEquals(3, completed.revision)
        assertEquals(SharedTaskStatus.COMPLETED, completed.status)

        val reopened = updateOk(
            SharedTaskLogic.update(board(completed), request(1, 3, SharedTaskLogic.UpdateAction.REOPEN)),
        )
        assertEquals(4, reopened.revision)
        assertEquals(SharedTaskStatus.PENDING, reopened.status)
        assertNull(reopened.owner)
    }

    // ---------- update：CLAIM ----------

    @Test
    fun `claim moves a ready pending task to in progress`() {
        val tasks = board(task(1))
        val claimed = updateOk(
            SharedTaskLogic.update(tasks, request(1, 1, SharedTaskLogic.UpdateAction.CLAIM, owner = "  worker-a  ")),
        )
        assertEquals(SharedTaskStatus.IN_PROGRESS, claimed.status)
        assertEquals("worker-a", claimed.owner) // owner 也 trim
        assertEquals(2, claimed.revision)
        // 纯函数：输入 Map 不被修改
        assertEquals(SharedTaskStatus.PENDING, tasks.getValue(1).status)
        assertNull(tasks.getValue(1).owner)
    }

    @Test
    fun `claim blocked by incomplete dependency and allowed once dependency completes`() {
        val tasks = board(task(1, blockedBy = listOf(2)), task(2))
        val blocked = updateRejected(
            SharedTaskLogic.update(tasks, request(1, 1, SharedTaskLogic.UpdateAction.CLAIM, owner = "w")),
        )
        assertTrue(blocked.contains("依赖未完成"))
        assertTrue(blocked.contains("#2"))

        val withDone = tasks + (2 to task(2, status = SharedTaskStatus.COMPLETED, revision = 2))
        val claimed = updateOk(
            SharedTaskLogic.update(withDone, request(1, 1, SharedTaskLogic.UpdateAction.CLAIM, owner = "w")),
        )
        assertEquals(SharedTaskStatus.IN_PROGRESS, claimed.status)
    }

    @Test
    fun `claim requires pending status and owner`() {
        val running = board(task(1, status = SharedTaskStatus.IN_PROGRESS, owner = "w", revision = 2))
        assertTrue(
            updateRejected(SharedTaskLogic.update(running, request(1, 2, SharedTaskLogic.UpdateAction.CLAIM, owner = "w")))
                .contains("只有待开始"),
        )

        val tasks = board(task(1))
        assertTrue(
            updateRejected(SharedTaskLogic.update(tasks, request(1, 1, SharedTaskLogic.UpdateAction.CLAIM)))
                .contains("CLAIM 需要 owner"),
        )
        assertTrue(
            updateRejected(
                SharedTaskLogic.update(tasks, request(1, 1, SharedTaskLogic.UpdateAction.CLAIM, owner = "   ")),
            ).contains("CLAIM 需要 owner"),
        )
    }

    // ---------- update：RELEASE / COMPLETE / REOPEN / DELETE ----------

    @Test
    fun `release returns task to pending and clears owner`() {
        val tasks = board(task(1, status = SharedTaskStatus.IN_PROGRESS, owner = "w", revision = 2))
        val released = updateOk(
            SharedTaskLogic.update(tasks, request(1, 2, SharedTaskLogic.UpdateAction.RELEASE)),
        )
        assertEquals(SharedTaskStatus.PENDING, released.status)
        assertNull(released.owner)
        assertEquals(3, released.revision)

        assertTrue(
            updateRejected(SharedTaskLogic.update(board(task(1)), request(1, 1, SharedTaskLogic.UpdateAction.RELEASE)))
                .contains("只有进行中"),
        )
    }

    @Test
    fun `complete accepts pending and in progress but not completed`() {
        val fromPending = updateOk(
            SharedTaskLogic.update(board(task(1)), request(1, 1, SharedTaskLogic.UpdateAction.COMPLETE)),
        )
        assertEquals(SharedTaskStatus.COMPLETED, fromPending.status)
        assertEquals(2, fromPending.revision)

        val running = board(task(1, status = SharedTaskStatus.IN_PROGRESS, owner = "w", revision = 2))
        val fromRunning = updateOk(
            SharedTaskLogic.update(running, request(1, 2, SharedTaskLogic.UpdateAction.COMPLETE)),
        )
        assertEquals(SharedTaskStatus.COMPLETED, fromRunning.status)
        assertEquals("w", fromRunning.owner) // 完成记录保留负责人

        val done = board(task(1, status = SharedTaskStatus.COMPLETED, revision = 3))
        assertTrue(
            updateRejected(SharedTaskLogic.update(done, request(1, 3, SharedTaskLogic.UpdateAction.COMPLETE)))
                .contains("只有待开始/进行中"),
        )
    }

    @Test
    fun `reopen completed task clears owner`() {
        val done = board(task(1, status = SharedTaskStatus.COMPLETED, owner = "w", revision = 3))
        val reopened = updateOk(
            SharedTaskLogic.update(done, request(1, 3, SharedTaskLogic.UpdateAction.REOPEN)),
        )
        assertEquals(SharedTaskStatus.PENDING, reopened.status)
        assertNull(reopened.owner)
        assertEquals(4, reopened.revision)

        assertTrue(
            updateRejected(SharedTaskLogic.update(board(task(1)), request(1, 1, SharedTaskLogic.UpdateAction.REOPEN)))
                .contains("只有已完成"),
        )
    }

    @Test
    fun `delete refuses while another live task depends on it`() {
        val tasks = board(task(1), task(2, blockedBy = listOf(1)), task(3, blockedBy = listOf(1)))
        val rejected = updateRejected(
            SharedTaskLogic.update(tasks, request(1, 1, SharedTaskLogic.UpdateAction.DELETE)),
        )
        assertTrue(rejected.contains("仍被其它任务依赖"))
        assertTrue(rejected.contains("#2"))
        assertTrue(rejected.contains("#3"))
        assertEquals(SharedTaskStatus.PENDING, tasks.getValue(1).status)

        // 依赖方都删掉后（墓碑不挡）就能删
        val cleared = board(
            task(1),
            task(2, status = SharedTaskStatus.DELETED, revision = 2),
            task(3, status = SharedTaskStatus.DELETED, revision = 2),
        )
        val deleted = updateOk(SharedTaskLogic.update(cleared, request(1, 1, SharedTaskLogic.UpdateAction.DELETE)))
        assertEquals(SharedTaskStatus.DELETED, deleted.status)
        assertEquals(2, deleted.revision)

        // 墓碑不能重复删除
        assertTrue(
            updateRejected(
                SharedTaskLogic.update(board(deleted), request(1, 2, SharedTaskLogic.UpdateAction.DELETE)),
            ).contains("已删除"),
        )
    }

    // ---------- update：EDIT ----------

    @Test
    fun `edit updates given fields atomically and bumps revision`() {
        val tasks = board(task(1, blockedBy = emptyList(), writeScopes = listOf("old")))
        val edited = updateOk(
            SharedTaskLogic.update(
                tasks,
                request(
                    1,
                    1,
                    SharedTaskLogic.UpdateAction.EDIT,
                    subject = "  新标题  ",
                    description = "新说明",
                    writeScopes = listOf(" src/app ", "./src//app", "docs"),
                ),
            ),
        )
        assertEquals("新标题", edited.subject)
        assertEquals("新说明", edited.description)
        assertEquals(listOf("src/app", "docs"), edited.writeScopes)
        assertEquals(2, edited.revision)
        // 没给的字段保持原值（这里 blockedBy 未传 → 仍为空）
        assertEquals(emptyList<Int>(), edited.blockedBy)
    }

    @Test
    fun `edit without any field is rejected`() {
        val message = updateRejected(
            SharedTaskLogic.update(board(task(1)), request(1, 1, SharedTaskLogic.UpdateAction.EDIT)),
        )
        assertTrue(message.contains("没有提供"))
    }

    @Test
    fun `edit validates blockedBy existence and deleted targets`() {
        val tasks = board(task(1), task(2, status = SharedTaskStatus.DELETED))
        assertTrue(
            updateRejected(
                SharedTaskLogic.update(tasks, request(1, 1, SharedTaskLogic.UpdateAction.EDIT, blockedBy = listOf(99))),
            ).contains("不存在"),
        )
        assertTrue(
            updateRejected(
                SharedTaskLogic.update(tasks, request(1, 1, SharedTaskLogic.UpdateAction.EDIT, blockedBy = listOf(2))),
            ).contains("已删除"),
        )
    }

    @Test
    fun `edit rejects direct and indirect dependency cycles`() {
        // 直接成环：#1 新依赖 #2，而 #2 已依赖 #1
        val twoCycle = board(task(1), task(2, blockedBy = listOf(1)))
        val direct = updateRejected(
            SharedTaskLogic.update(twoCycle, request(1, 1, SharedTaskLogic.UpdateAction.EDIT, blockedBy = listOf(2))),
        )
        assertTrue(direct.contains("依赖环"))
        assertEquals(1, twoCycle.getValue(1).revision)

        // 间接成环：#3 依赖 #2，改 #1 依赖 #3 会形成 #1 → #3 → #2 → #1
        val threeCycle = board(task(1), task(2, blockedBy = listOf(1)), task(3, blockedBy = listOf(2)))
        val indirect = updateRejected(
            SharedTaskLogic.update(threeCycle, request(1, 1, SharedTaskLogic.UpdateAction.EDIT, blockedBy = listOf(3))),
        )
        assertTrue(indirect.contains("依赖环"))
    }

    @Test
    fun `edit rejects self dependency and deleted task`() {
        assertTrue(
            updateRejected(
                SharedTaskLogic.update(board(task(1)), request(1, 1, SharedTaskLogic.UpdateAction.EDIT, blockedBy = listOf(1))),
            ).contains("依赖环"),
        )
        assertTrue(
            updateRejected(
                SharedTaskLogic.update(
                    board(task(1, status = SharedTaskStatus.DELETED)),
                    request(1, 1, SharedTaskLogic.UpdateAction.EDIT, subject = "x"),
                ),
            ).contains("已删除"),
        )
    }

    // ---------- views / get ----------

    @Test
    fun `views excludes deleted and derives ready`() {
        val tasks = board(
            task(1, blockedBy = listOf(2)), // 依赖已完成 → ready
            task(2, status = SharedTaskStatus.COMPLETED),
            task(3), // 无依赖 → ready
            task(4, status = SharedTaskStatus.IN_PROGRESS, owner = "w"),
            task(5, status = SharedTaskStatus.DELETED),
            task(6, blockedBy = listOf(4)), // 依赖进行中 → 未就绪
        )
        val views = SharedTaskLogic.views(tasks)
        assertEquals(listOf(1, 2, 3, 4, 6), views.map { it.task.id })
        val readyById = views.associate { it.task.id to it.ready }
        assertEquals(true, readyById[1])
        assertEquals(false, readyById[2])
        assertEquals(true, readyById[3])
        assertEquals(false, readyById[4])
        assertEquals(false, readyById[6])
        // 无写范围 → 没有重叠提示
        assertTrue(views.all { it.writeScopeWarnings.isEmpty() })
    }

    @Test
    fun `views reports write scope overlaps with peer id and respects prefix boundary`() {
        val tasks = board(
            task(1, writeScopes = listOf("src/app")),
            task(2, writeScopes = listOf("src/app/core")),
            task(3, writeScopes = listOf("ab")),
            task(4, writeScopes = listOf("a")),
            task(5, writeScopes = listOf("docs")),
            task(6, writeScopes = listOf("docs")),
            task(7, status = SharedTaskStatus.DELETED, writeScopes = listOf("src/app")),
        )
        val views = SharedTaskLogic.views(tasks).associateBy { it.task.id }

        // 祖先/后代按 '/' 分段前缀算重叠，提示带对方 id
        assertEquals(listOf("与 #2 的写范围重叠：src/app/core"), views.getValue(1).writeScopeWarnings)
        assertEquals(listOf("与 #1 的写范围重叠：src/app"), views.getValue(2).writeScopeWarnings)
        // `ab` 与 `a` 不是前缀关系（分段后首段就不同）→ 不重叠
        assertTrue(views.getValue(3).writeScopeWarnings.isEmpty())
        assertTrue(views.getValue(4).writeScopeWarnings.isEmpty())
        // 相等也算重叠，双向提示
        assertEquals(listOf("与 #6 的写范围重叠：docs"), views.getValue(5).writeScopeWarnings)
        assertEquals(listOf("与 #5 的写范围重叠：docs"), views.getValue(6).writeScopeWarnings)
        // DELETED 不在 views（也不会出现在别人的提示里）
        assertNull(views[7])
    }

    @Test
    fun `get hides deleted tombstone and returns null for missing id`() {
        val tasks = board(
            task(1),
            task(2, status = SharedTaskStatus.DELETED),
        )
        val live = SharedTaskLogic.get(tasks, 1)
        assertNotNull(live)
        assertTrue(live!!.ready)
        assertEquals(emptyList<String>(), live.writeScopeWarnings)

        // 墓碑不进入工具/模型可见层（store/tools 依赖"删除后 get 返回 null"）
        assertNull(SharedTaskLogic.get(tasks, 2))
        assertNull(SharedTaskLogic.get(tasks, 99))
    }

    // ---------- 邮箱 ----------

    @Test
    fun `normalize mail text trims and bounds`() {
        assertEquals("你好", SharedTaskLogic.normalizeMailText("  你好  "))
        assertNull(SharedTaskLogic.normalizeMailText("   "))
        assertEquals(
            SharedTaskLogic.MAX_MAIL_TEXT,
            SharedTaskLogic.normalizeMailText("x".repeat(SharedTaskLogic.MAX_MAIL_TEXT))?.length,
        )
        assertNull(SharedTaskLogic.normalizeMailText("x".repeat(SharedTaskLogic.MAX_MAIL_TEXT + 1)))
    }

    @Test
    fun `next mail id starts at one and follows max`() {
        assertEquals(1, SharedTaskLogic.nextMailId(emptyList()))
        val mails = listOf(
            TeamMail(id = 1, from = "a", text = "hi", at = 0L),
            TeamMail(id = 3, from = "b", to = "c", text = "yo", at = 0L),
        )
        assertEquals(4, SharedTaskLogic.nextMailId(mails))
    }
}
