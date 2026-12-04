package com.mobileagent.agent.prompt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PromptSection] / [PromptAssembler] 的装配契约（P1.2 段落化基础设施）。
 *
 * 这里只锁**装配行为**（空段/排序/去重/稳定前缀连续性/确定性），不涉及具体文案——
 * 真实 system prompt 的逐字节等价由 `SystemPromptParityTest` 的黄金基线负责。
 */
class PromptSectionsTest {

    private fun section(
        name: String,
        order: Int,
        stability: PromptStability,
        text: String,
    ): PromptSection = PromptSection(name = name, order = order, stability = stability, text = text)

    // ------------------------------------------------------------------ 空段 / 渲染节奏

    @Test
    fun `blank sections are dropped and never contribute a blank line`() {
        val assembled = PromptAssembler.assemble(
            listOf(
                section("a", 100, PromptStability.STABLE, "A"),
                section("empty", 200, PromptStability.RUN, ""),
                section("spaces", 300, PromptStability.RUN, "  \n\t "),
                section("b", 400, PromptStability.RUN, "B"),
            ),
        )
        assertEquals(listOf("a", "b"), assembled.sections.map { it.name })
        assertEquals("A\n\nB\n", assembled.rendered)
        assertEquals(1, assembled.stablePrefixChars)
    }

    @Test
    fun `rendered joins blocks with one blank line and ends with a single newline`() {
        val assembled = PromptAssembler.assemble(
            listOf(
                section("x", 1, PromptStability.RUN, "line1\nline2"),
                section("y", 2, PromptStability.RUN, "line3"),
            ),
        )
        assertEquals("line1\nline2\n\nline3\n", assembled.rendered)
    }

    @Test
    fun `section text keeps its intentional trailing newline (byte fidelity)`() {
        // 云端规则段的段尾换行是旧 buildString 空两行节奏的一部分——装配必须原样保留，
        // 不能替调用方 trim（黄金基线会红）。
        val assembled = PromptAssembler.assemble(
            listOf(
                section("cloud.rules", 100, PromptStability.STABLE, "CLOUD\n"),
                section("current.task", 200, PromptStability.STABLE, "TASK"),
            ),
        )
        assertEquals("CLOUD\n\n\nTASK\n", assembled.rendered)
    }

    @Test
    fun `empty input renders an empty string without a terminator`() {
        val assembled = PromptAssembler.assemble(emptyList())
        assertEquals("", assembled.rendered)
        assertEquals(0, assembled.stablePrefixChars)
        assertTrue(assembled.sections.isEmpty())
    }

    // ------------------------------------------------------------------ 排序

    @Test
    fun `sections are sorted by order ascending`() {
        val assembled = PromptAssembler.assemble(
            listOf(
                section("third", 300, PromptStability.RUN, "3"),
                section("first", 100, PromptStability.RUN, "1"),
                section("second", 200, PromptStability.RUN, "2"),
            ),
        )
        assertEquals(listOf("first", "second", "third"), assembled.sections.map { it.name })
        assertEquals("1\n\n2\n\n3\n", assembled.rendered)
    }

    @Test
    fun `equal order falls back to name code-unit order`() {
        val assembled = PromptAssembler.assemble(
            listOf(
                section("b", 100, PromptStability.RUN, "B"),
                section("c", 100, PromptStability.RUN, "C"),
                section("a", 100, PromptStability.RUN, "A"),
            ),
        )
        assertEquals(listOf("a", "b", "c"), assembled.sections.map { it.name })
        assertEquals("A\n\nB\n\nC\n", assembled.rendered)
    }

    // ------------------------------------------------------------------ 错误契约

    @Test
    fun `duplicate section name throws IllegalArgumentException`() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            PromptAssembler.assemble(
                listOf(
                    section("dup", 100, PromptStability.STABLE, "A"),
                    section("dup", 200, PromptStability.RUN, "B"),
                ),
            )
        }
        assertTrue("错误信息要指出重复的名字：${error.message}", error.message!!.contains("dup"))
    }

    @Test
    fun `duplicate name is rejected even when one copy is blank`() {
        // 先校验注册错误、再丢空段：空段不是"绕过重名检查"的后门。
        assertThrows(IllegalArgumentException::class.java) {
            PromptAssembler.assemble(
                listOf(
                    section("dup", 100, PromptStability.STABLE, "A"),
                    section("dup", 200, PromptStability.RUN, "   "),
                ),
            )
        }
    }

    @Test
    fun `stable section after a run section throws`() {
        assertThrows(IllegalArgumentException::class.java) {
            PromptAssembler.assemble(
                listOf(
                    section("run", 100, PromptStability.RUN, "R"),
                    section("stable", 200, PromptStability.STABLE, "S"),
                ),
            )
        }
    }

    @Test
    fun `stable section after a step section throws`() {
        assertThrows(IllegalArgumentException::class.java) {
            PromptAssembler.assemble(
                listOf(
                    section("step", 100, PromptStability.STEP, "T"),
                    section("stable", 200, PromptStability.STABLE, "S"),
                ),
            )
        }
    }

    @Test
    fun `blank unstable section between stable ones does not break contiguity`() {
        // 空段先被丢弃，再判稳定性连续性——否则一个空 RUN 占位会让本来连续的 STABLE 误报错。
        val assembled = PromptAssembler.assemble(
            listOf(
                section("s1", 100, PromptStability.STABLE, "A"),
                section("empty.run", 200, PromptStability.RUN, ""),
                section("s2", 300, PromptStability.STABLE, "B"),
            ),
        )
        assertEquals(listOf("s1", "s2"), assembled.sections.map { it.name })
        assertEquals("A\n\nB\n", assembled.rendered)
    }

    // ------------------------------------------------------------------ stablePrefixChars

    @Test
    fun `stablePrefixChars counts leading stable blocks and their separators only`() {
        val assembled = PromptAssembler.assemble(
            listOf(
                section("s1", 100, PromptStability.STABLE, "AA"),   // 2
                section("s2", 200, PromptStability.STABLE, "BBB"),  // + 2(分隔符) + 3 = 7
                section("r1", 300, PromptStability.RUN, "CCCC"),
                section("t1", 400, PromptStability.STEP, "DD"),
            ),
        )
        assertEquals("AA\n\nBBB\n\nCCCC\n\nDD\n", assembled.rendered)
        assertEquals(7, assembled.stablePrefixChars)
        assertEquals("AA\n\nBBB", assembled.stablePrefix)
    }

    @Test
    fun `stablePrefixChars is zero when the first section is not stable`() {
        val assembled = PromptAssembler.assemble(
            listOf(
                section("run", 100, PromptStability.RUN, "R"),
                section("step", 200, PromptStability.STEP, "S"),
            ),
        )
        assertEquals(0, assembled.stablePrefixChars)
        assertEquals("", assembled.stablePrefix)
    }

    @Test
    fun `all stable sections make the whole body the prefix but not the document terminator`() {
        val assembled = PromptAssembler.assemble(
            listOf(
                section("s1", 100, PromptStability.STABLE, "A"),
                section("s2", 200, PromptStability.STABLE, "B"),
            ),
        )
        assertEquals("A\n\nB\n", assembled.rendered)
        assertEquals("A\n\nB".length, assembled.stablePrefixChars)
        assertEquals(assembled.rendered.length - 1, assembled.stablePrefixChars)
    }

    // ------------------------------------------------------------------ 确定性

    @Test
    fun `assembly is deterministic and independent of input order`() {
        val x = section("x", 100, PromptStability.STABLE, "X")
        val y = section("y", 200, PromptStability.RUN, "Y")
        val z = section("z", 300, PromptStability.STEP, "Z")
        val forward = PromptAssembler.assemble(listOf(x, y, z))
        val reversed = PromptAssembler.assemble(listOf(z, y, x))
        val again = PromptAssembler.assemble(listOf(x, y, z))
        assertEquals(forward, again)
        assertEquals(forward.rendered, reversed.rendered)
        assertEquals(forward.stablePrefixChars, reversed.stablePrefixChars)
        assertEquals(forward.sections.map { it.name }, reversed.sections.map { it.name })
        assertNotEquals(0, forward.rendered.length)
    }
}
