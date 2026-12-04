package com.mobileagent.experience

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 记忆层的边界行为（纯 JVM，不需要 Android、不需要 mock 框架）。
 *
 * 这层的价值全在"满了怎么办、重复怎么办、读不出来怎么办"这些边界上——
 * 一旦出错，要么每次请求被撑爆，要么记忆悄悄丢失，所以都锁成用例。
 */
class ExperienceStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun store(): ExperienceStore = ExperienceStore.inDirectory(temp.newFolder())

    // ---------- 解析 ----------

    @Test
    fun parsesBulletItemsAndSkipsHeadingsAndBlanks() {
        val raw = listOf(
            "# 用户偏好",
            "",
            "- 要独立可执行的东西，不要注入",
            "- 整理文件保留原件",
            "",
            "- 第三行",
        ).joinToString("\n")
        assertEquals(
            listOf("要独立可执行的东西，不要注入", "整理文件保留原件", "第三行"),
            ExperienceFiles.parseItems(raw),
        )
    }

    @Test
    fun parseToleratesNullAndEmpty() {
        assertTrue(ExperienceFiles.parseItems(null).isEmpty())
        assertTrue(ExperienceFiles.parseItems("").isEmpty())
        assertTrue(ExperienceFiles.parseItems("   \n\n  ").isEmpty())
    }

    @Test
    fun rendersOneItemPerLineWithBullet() {
        assertEquals("- a\n- b\n", ExperienceFiles.renderItems(listOf("a", "b")))
        assertEquals("", ExperienceFiles.renderItems(emptyList()))
    }

    @Test
    fun roundTripsThroughRenderAndParse() {
        val items = listOf("第一条", "second one", "第三条 with spaces")
        assertEquals(items, ExperienceFiles.parseItems(ExperienceFiles.renderItems(items)))
    }

    // ---------- 归一化与判重 ----------

    @Test
    fun normalizeRejectsBlankAndPunctuationOnly() {
        assertNull(ExperienceFiles.normalize("   "))
        assertNull(ExperienceFiles.normalize("。"))
        assertNull(ExperienceFiles.normalize(" - "))
        assertNull(ExperienceFiles.normalize("，。："))
    }

    @Test
    fun normalizeCollapsesWhitespaceAndTrimsPunctuation() {
        assertEquals("用户要独立可执行", ExperienceFiles.normalize("  用户要独立可执行。  "))
        assertEquals("a b", ExperienceFiles.normalize("a\t\t b"))
    }

    @Test
    fun normalizeCapsLength() {
        val long = "字".repeat(500)
        assertEquals(ExperienceFiles.MAX_ENTRY_CHARS, ExperienceFiles.normalize(long)!!.length)
    }

    @Test
    fun normalizeStripsModelPrefixesAndCompactsLongText() {
        assertEquals(
            "每次动手前先看清当前状态",
            ExperienceFiles.normalize("用户要求：每次动手前先看清当前状态。"),
        )
        val long = "回答一律中英双语，每条回答都附上对应英文版本，英文不能省略，格式要求先中文后英文。"
        val compacted = ExperienceFiles.normalize(long)!!
        assertTrue("长记忆必须压到上限内", compacted.length <= ExperienceFiles.MAX_ENTRY_CHARS)
        assertTrue("不能把整段原样存进来", compacted.length < long.length)
    }

    @Test
    fun sameThingIgnoresCaseWhitespaceAndPunctuation() {
        // 归一化会去掉首尾标点，所以右边那个句号不影响判重
        val dup = "要独立可执行的东西"
        val variant = " " + dup + "。"
        assertTrue("同一件事（差一个句号）应判为相同", ExperienceFiles.sameThing(dup, " " + dup + "。"))
        assertTrue("大小写不同应判为相同", ExperienceFiles.sameThing("Keep Original File", "keep original file"))
        assertFalse("不同的事不该判为相同", ExperienceFiles.sameThing(dup, "要注入式方案"))
        assertFalse("纯标点不该判为相同", ExperienceFiles.sameThing("。", "，"))
        assertTrue(ExperienceFiles.sameThing("Keep Original File", "keep original file"))
        assertFalse(ExperienceFiles.sameThing("要独立可执行", "要注入式方案"))
        // 空内容之间不算"同一件事"（否则两条垃圾会互相判重）
        assertFalse(ExperienceFiles.sameThing("。", "，"))
    }

    // ---------- 存储行为 ----------

    @Test
    fun addPreferencePersistsAndDeduplicates() {
        val store = store()
        assertTrue(store.addPreference("用户要独立可执行的东西"))
        assertFalse("重复写入必须被拒", store.addPreference("  用户要独立可执行的东西。  "))
        assertEquals(listOf("用户要独立可执行的东西"), store.recall().preferences)
    }

    @Test
    fun addPreferenceRejectsBlank() {
        val store = store()
        assertFalse(store.addPreference("   "))
        assertFalse(store.addPreference("。"))
        assertTrue(store.recall().preferences.isEmpty())
    }

    @Test
    fun preferencesKeepNewestWhenOverLimit() {
        val store = store()
        repeat(45) { i -> store.addPreference("偏好第 " + i + " 条") }
        val prefs = store.recall().preferences
        assertEquals("超出上限时保留最新的一批", ExperienceStore.MAX_PREFERENCES, prefs.size)
        assertTrue("最新的那条必须在", prefs.contains("偏好第 44 条"))
        assertFalse("最旧的必须被丢掉", prefs.contains("偏好第 0 条"))
    }

    @Test
    fun correctionKeepsNewestFirst() {
        val store = store()
        assertTrue(store.addCorrection("第一次纠正"))
        assertTrue(store.addCorrection("第二次纠正"))
        assertEquals(listOf("第二次纠正", "第一次纠正"), store.recall().corrections)
    }

    @Test
    fun correctionAndPreferenceAreSeparate() {
        val store = store()
        store.addPreference("偏好甲")
        store.addCorrection("纠正乙")
        val memory = store.recall()
        assertEquals(listOf("偏好甲"), memory.preferences)
        assertEquals(listOf("纠正乙"), memory.corrections)
    }

    @Test
    fun correctionsAlsoHaveAnUpperBound() {
        val store = store()
        repeat(35) { i -> store.addCorrection("纠正第 " + i + " 条") }
        val corrections = store.recall().corrections
        assertEquals(ExperienceStore.MAX_CORRECTIONS, corrections.size)
        assertEquals("最新的排最前", "纠正第 34 条", corrections.first())
    }

    @Test
    fun canDeleteOnePreferenceWithoutTouchingTheRest() {
        // 用户实测需求：只能全清太粗暴——某一条记错了，不该连对的记忆一起删掉
        val store = store()
        store.addPreference("要独立可执行的东西")
        store.addPreference("整理文件保留原件")
        assertTrue(store.removePreference("要独立可执行的东西"))
        assertEquals(listOf("整理文件保留原件"), store.recall().preferences)
    }

    @Test
    fun deleteOneUsesTheSameDedupeRules() {
        // 点名删除也要走判重规则：大小写/标点差异不该导致"删不掉"
        val store = store()
        store.addPreference("Keep Original File")
        assertTrue(store.removePreference("  keep original file。 "))
        assertTrue(store.recall().preferences.isEmpty())
    }

    @Test
    fun deletingSomethingThatIsNotThereIsANoOp() {
        val store = store()
        store.addPreference("甲")
        assertFalse("不存在的条目不该假装删掉了", store.removePreference("乙"))
        assertEquals(listOf("甲"), store.recall().preferences)
    }

    @Test
    fun canDeleteOneCorrection() {
        val store = store()
        store.addCorrection("第一次纠正")
        store.addCorrection("第二次纠正")
        assertTrue(store.removeCorrection("第一次纠正"))
        assertEquals(listOf("第二次纠正"), store.recall().corrections)
    }

    @Test
    fun clearingPreferencesKeepsCorrections() {
        // 界面上「清空偏好」只该动偏好，纠正记录更值钱，不能被顺手清掉
        val store = store()
        store.addPreference("偏好甲")
        store.addCorrection("纠正乙")
        // 对应界面上的「清空偏好」：删偏好文件
        java.io.File(store.folderPath(), "preferences.md").delete()
        val after = store.recall()
        assertTrue("偏好应被清空", after.preferences.isEmpty())
        assertEquals("纠正必须保留", listOf("纠正乙"), after.corrections)
    }

    @Test
    fun clearRemovesEverything() {
        val store = store()
        store.addPreference("偏好甲")
        store.addCorrection("纠正乙")
        assertTrue(store.clear())
        assertTrue(store.recall().isEmpty)
    }

    @Test
    fun recallSurvivesMissingFiles() {
        // 从没写过记忆的机器：不能抛异常，就是"没有记忆"
        assertTrue(store().recall().isEmpty)
    }

    // ---------- 注入文本 ----------

    @Test
    fun emptyMemoryRendersNothing() {
        // 关键：没有记忆时绝不能注入空标题——那是每次请求白烧的 token
        assertNull(Experience().render())
        assertTrue(Experience().isEmpty)
    }

    @Test
    fun rendersBothSectionsWhenPresent() {
        val text = Experience(listOf("偏好甲"), listOf("纠正乙")).render()!!
        assertTrue(text.contains("用户偏好"))
        assertTrue(text.contains("偏好甲"))
        assertTrue(text.contains("被纠正过的"))
        assertTrue(text.contains("纠正乙"))
    }

    @Test
    fun rendersOnlyTheSectionThatHasContent() {
        val onlyPrefs = Experience(preferences = listOf("偏好甲")).render()!!
        assertTrue(onlyPrefs.contains("用户偏好"))
        assertFalse("没有纠正就不该出现纠正小节", onlyPrefs.contains("被纠正过的"))

        val onlyCorrections = Experience(corrections = listOf("纠正乙")).render()!!
        assertTrue(onlyCorrections.contains("被纠正过的"))
        assertFalse(onlyCorrections.contains("用户偏好"))
    }

    @Test
    fun recallStaysWithinCharBudget() {
        val store = store()
        // 每条约 200 字（normalize 的上限），塞满后必须仍在预算内
        repeat(40) { i -> store.addPreference("第" + i + "条：" + "字".repeat(180)) }
        repeat(30) { i -> store.addCorrection("纠正" + i + "：" + "字".repeat(180)) }
        val rendered = store.recall().render()
        assertNotNull(rendered)
        assertTrue(
            "注入提示词的记忆必须受长度约束，实际 " + rendered!!.length,
            rendered.length <= ExperienceStore.MAX_RECALL_CHARS,
        )
    }

    @Test
    fun folderPathPointsAtTheMemoryDirectory() {
        val dir: File = temp.newFolder()
        assertEquals(dir.absolutePath, ExperienceStore.inDirectory(dir).folderPath())
    }

    @Test
    fun redundantPreferenceSupersedesOlderShorterOne() {
        // 记忆整理（2026-11-02）：新条目包含旧条目时，旧的那条应被吞掉，避免越记越乱。
        val store = ExperienceStore.inDirectory(temp.newFolder())
        store.addPreference("回答用中文")
        store.addPreference("回答用中文，先给结论")
        val items = store.recall().preferences
        assertEquals(listOf("回答用中文，先给结论"), items)

        // 不相关的短条目不能误删
        store.addPreference("代码缩进用 2 空格")
        assertTrue(store.recall().preferences.contains("代码缩进用 2 空格"))
    }

    @Test
    fun mergeRedundantCollapsesContainedItemsAndKeepsOrder() {
        // 自动整理的规则层（纯函数）：互相包含的合并成信息更全的那条，不相关的保留且顺序稳定。
        val merged = ExperienceFiles.mergeRedundant(
            listOf(
                "回答要简洁",
                "回答用中文",
                "代码缩进用 2 空格",
                "回答用中文，先给结论",
                "回答要简洁",
            ),
        )
        assertEquals(listOf("回答要简洁", "回答用中文，先给结论", "代码缩进用 2 空格"), merged)
    }

    @Test
    fun replaceAllRewritesBothFiles() {
        // 自动整理写回：整组替换后 recall 拿到的是整理后的结果（且受上限约束）。
        val store = ExperienceStore.inDirectory(temp.newFolder())
        assertTrue(store.replaceAll(listOf("回答先给结论"), listOf("别再用 npm，改用 pnpm")))
        val recalled = store.recall()
        assertEquals(listOf("回答先给结论"), recalled.preferences)
        assertEquals(listOf("别再用 npm，改用 pnpm"), recalled.corrections)
    }
}
