package com.mobileagent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 性能 P0-1：只读工具并行白名单（不能误把有副作用的工具放进并行批次）。 */
class ToolParallelTest {

    @Test fun `read-only tools are recognized`() {
        listOf("read_file", "list_dir", "search_files", "apk_info", "web_search", "web_fetch", "dump_screen").forEach {
            assertTrue(it, ToolParallel.isReadOnly(it))
        }
    }

    @Test fun `mutating and streaming tools stay sequential`() {
        listOf("run_shell", "write_file", "edit_file", "tap", "screenshot", "open_app", "todo_write").forEach {
            assertFalse(it, ToolParallel.isReadOnly(it))
        }
    }

    @Test fun `needs at least two read-only calls`() {
        assertFalse(ToolParallel.allReadOnly(listOf("read_file")))
        assertTrue(ToolParallel.allReadOnly(listOf("read_file", "list_dir")))
        assertFalse(ToolParallel.allReadOnly(listOf("read_file", "run_shell")))
    }
}
