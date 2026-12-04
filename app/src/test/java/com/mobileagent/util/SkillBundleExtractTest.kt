package com.mobileagent.util

import com.mobileagent.data.repo.ContentSyncRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 技能包同步补齐回归（2026-11-18 实测盲区）：
 * 只往技能目录加新文件（SKILL.md 不变）时手机端永远收不到。
 * 根因两层：①UP_TO_DATE 分支不拷目录；②copyRecursively(overwrite=false)
 * 遇已存在文件抛 FileAlreadyExists 整体失败（实测抓到）。锁 backfillMissingFiles 语义。
 */
class SkillBundleExtractTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `backfill copies only missing files and never touches existing`() {
        // incoming（新包解出的技能目录）：SKILL.md 同内容 + 新增 references/packer-signatures.md
        val src = File(tmp.root, "incoming/android-reverse").apply { mkdirs() }
        File(src, "SKILL.md").writeText("--- skill ---")
        File(src, "references").apply { mkdirs() }
        File(src, "references/packer-signatures.md").writeText("packer table")
        File(src, "references/old-ref.md").writeText("old-new-version")
        // 设备上的旧目录：SKILL.md 相同 + references/ 只有旧文件（用户可能改过内容）
        val target = File(tmp.root, "skills/android-reverse").apply { mkdirs() }
        File(target, "SKILL.md").writeText("--- skill ---")
        File(target, "references").apply { mkdirs() }
        File(target, "references/old-ref.md").writeText("user-edited-old")

        ContentSyncRules.backfillMissingFiles(src, target)

        assertTrue("新文件应被补齐", File(target, "references/packer-signatures.md").isFile)
        assertEquals(
            "已存在文件绝不被覆盖（用户修改必须保住）",
            "user-edited-old",
            File(target, "references/old-ref.md").readText(),
        )
        assertEquals("SKILL.md 不动", "--- skill ---", File(target, "SKILL.md").readText())
    }

    @Test
    fun `backfill creates nested dirs when target empty`() {
        // 全新目录（理论上 INSERT 才走这，但 backfill 对空目标也必须工作）
        val src = File(tmp.root, "src2/skill").apply { mkdirs() }
        File(src, "SKILL.md").writeText("s")
        File(src, "a/b/c").apply { mkdirs() }
        File(src, "a/b/c/deep.md").writeText("d")
        val target = File(tmp.root, "dst2/skill")
        ContentSyncRules.backfillMissingFiles(src, target)
        assertTrue(File(target, "a/b/c/deep.md").isFile)
        assertTrue(File(target, "SKILL.md").isFile)
        assertFalse("源目录不受影响", File(src, "SKILL.md").let { it.readText() != "s" })
    }
}
