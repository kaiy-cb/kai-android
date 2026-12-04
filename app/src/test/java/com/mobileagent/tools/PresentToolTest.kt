package com.mobileagent.tools

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PresentToolTest {

    private val tool = PresentTool()
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("kai-present").toFile()
        DeliverablesStore.clearAll()
        RunContextHolder.enter(42, null)
    }

    @After
    fun tearDown() {
        RunContextHolder.clear()
        WorkspaceHolder.clear()
        DeliverablesStore.clearAll()
        dir.deleteRecursively()
    }

    private fun args(vararg files: Pair<String, String?>): kotlinx.serialization.json.JsonObject =
        buildJsonObject {
            putJsonArray("files") {
                files.forEach { (path, description) ->
                    add(
                        buildJsonObject {
                            put("path", path)
                            description?.let { put("description", it) }
                        },
                    )
                }
            }
        }

    @Test
    fun `registers existing absolute file`() = runBlocking {
        val file = File(dir, "report.md").apply { writeText("# hi") }
        val result = tool.execute(args(file.absolutePath to "报告"))
        assertTrue(result.output, result.ok)
        assertTrue(result.output.contains("已登记 1"))

        val listed = DeliverablesStore.list(42)
        assertEquals(1, listed.size)
        assertEquals(file.canonicalPath, listed[0].path)
        assertEquals("报告", listed[0].description)
    }

    @Test
    fun `relative path resolves against workspace`() = runBlocking {
        File(dir, "out.txt").writeText("x")
        WorkspaceHolder.set(dir.absolutePath)
        val result = tool.execute(args("out.txt" to null))
        assertTrue(result.output, result.ok)
        assertEquals(
            File(dir, "out.txt").canonicalPath,
            DeliverablesStore.list(42)[0].path,
        )
    }

    @Test
    fun `missing file is reported not silently dropped`() = runBlocking {
        val missing = File(dir, "nope.md").absolutePath
        val result = tool.execute(args(missing to null))
        assertFalse(result.ok)
        assertTrue(result.output.contains("不存在"))
        assertTrue(DeliverablesStore.list(42).isEmpty())
    }

    @Test
    fun `empty files is an error`() = runBlocking {
        val result = tool.execute(buildJsonObject { putJsonArray("files") {} })
        assertFalse(result.ok)
    }

    @Test
    fun `mixed valid and invalid keeps valid ones`() = runBlocking {
        val good = File(dir, "ok.md").apply { writeText("ok") }
        val bad = File(dir, "bad.md").absolutePath
        val result = tool.execute(args(good.absolutePath to null, bad to null))
        assertTrue(result.ok)
        assertEquals(1, DeliverablesStore.list(42).size)
    }

    @Test
    fun `outside conversation is refused`() = runBlocking {
        RunContextHolder.clear()
        val file = File(dir, "x.md").apply { writeText("x") }
        val result = tool.execute(args(file.absolutePath to null))
        assertFalse(result.ok)
    }
}
