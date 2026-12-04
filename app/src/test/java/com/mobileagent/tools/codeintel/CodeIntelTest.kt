package com.mobileagent.tools.codeintel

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
 * CodeIntel 纯逻辑单测（JVM 临时目录，不涉及 Android Context）。
 *
 * 覆盖：repo 扫描/项目类型/忽略目录/上限/符号提取/渲染预算；search 的 literal/regex/glob/
 * 忽略目录/结果上限/二进制与超大文件跳过/上下文行；glob 语法。
 */
class CodeIntelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ------------------------------------------------------------------ helpers

    private fun file(rel: String, text: String): File = fileIn(tmp.root, rel, text)

    private fun fileIn(dir: File, rel: String, text: String): File {
        val f = File(dir, rel)
        f.parentFile?.mkdirs()
        f.writeText(text)
        return f
    }

    private fun projectType(dirName: String, vararg files: String): String {
        val dir = tmp.newFolder(dirName)
        files.forEach { path ->
            val f = File(dir, path)
            f.parentFile?.mkdirs()
            f.writeText("")
        }
        return CodeIntel.scan(dir, maxFiles = 50, depth = 4).projectType
    }

    // ------------------------------------------------------------------ repo map

    @Test
    fun `scan detects android project manifests and symbols`() {
        file("settings.gradle.kts", "rootProject.name = \"demo\"\n")
        file("build.gradle.kts", "plugins { }\n")
        file(
            "app/src/main/java/com/demo/MainActivity.kt",
            """
            package com.demo

            class MainActivity {
                fun onCreate() {}
            }

            object Singleton
            """.trimIndent(),
        )
        file("README.md", "# demo\n")

        val model = CodeIntel.scan(tmp.root, maxFiles = 100, depth = 8)
        assertEquals("Android Gradle", model.projectType)
        assertTrue(model.manifests.contains("settings.gradle.kts"))
        assertTrue(model.manifests.contains("build.gradle.kts"))
        assertEquals(4, model.scannedFiles)
        assertFalse(model.truncated)

        val activity = model.symbols.first { it.path == "app/src/main/java/com/demo/MainActivity.kt" }
        assertTrue(activity.symbols.contains("class MainActivity"))
        assertTrue(activity.symbols.contains("fun onCreate"))
        assertTrue(activity.symbols.contains("object Singleton"))
        assertTrue(model.hints.any { it.startsWith("入口文件") && it.contains("MainActivity.kt") })

        val rendered = CodeIntel.render(model)
        assertTrue(rendered.contains("Android Gradle"))
        assertTrue(rendered.contains("MainActivity.kt"))
        assertTrue(rendered.length <= CodeIntel.DEFAULT_MAP_BUDGET)
    }

    @Test
    fun `scan stops at max files and marks truncation`() {
        val root = tmp.newFolder("many")
        repeat(6) { i -> fileIn(root, "src/C$i.kt", "class C$i\n") }

        val model = CodeIntel.scan(root, maxFiles = 2, depth = 3)
        assertEquals(2, model.scannedFiles)
        assertEquals(2, model.maxFiles)
        assertTrue(model.truncated)
    }

    @Test
    fun `scan ignores build output and hidden dirs`() {
        val root = tmp.newFolder("ignore")
        fileIn(root, "src/A.kt", "class A\n")
        fileIn(root, "build/Generated.kt", "class Forbidden\n")
        fileIn(root, "node_modules/lib/index.js", "class Nope\n")
        fileIn(root, ".git/hooks/x.kt", "class Hidden\n")
        fileIn(root, ".idea/workspace.kt", "class Ide\n")

        val model = CodeIntel.scan(root, maxFiles = 100, depth = 8)
        assertEquals(1, model.scannedFiles)
        assertEquals(listOf("src/A.kt"), model.symbols.map { it.path })
    }

    @Test
    fun `project type detection covers common layouts`() {
        assertEquals("Android Gradle", projectType("android", "settings.gradle.kts"))
        assertEquals("Flutter", projectType("flutter", "pubspec.yaml", "android/build.gradle.kts"))
        assertEquals("Node", projectType("node", "package.json"))
        assertEquals("Python", projectType("python", "requirements.txt"))
        assertEquals("Rust", projectType("rust", "Cargo.toml"))
        assertEquals("Go", projectType("go", "go.mod"))
        assertEquals("Web", projectType("web", "index.html"))
        assertEquals("通用", projectType("plain", "notes.txt"))
    }

    @Test
    fun `render respects char budget`() {
        val root = tmp.newFolder("big")
        repeat(40) { i ->
            val body = (0 until 12).joinToString("\n") { j -> "class C$i$j { fun f$i$j() {} }" }
            fileIn(root, "src/pkg$i/Class$i.kt", body + "\n")
        }

        val model = CodeIntel.scan(root, maxFiles = 500, depth = 4)
        val rendered = CodeIntel.render(model, budgetChars = 1200)
        assertTrue(rendered.length <= 1200)
        assertTrue(rendered.contains("已截断"))
    }

    @Test
    fun `symbols are extracted for js python go rust`() {
        val root = tmp.newFolder("langs")
        fileIn(root, "a.js", "export function boot() {}\nclass Client {}\nconst handler = () => {}\n")
        fileIn(root, "b.py", "class Engine:\n    def run(self):\n        pass\n")
        fileIn(root, "c.go", "func main() {}\ntype Server struct {}\n")
        fileIn(root, "d.rs", "pub fn run() {}\npub struct Config;\nimpl Config {}\n")

        val symbols = CodeIntel.scan(root, maxFiles = 100, depth = 4)
            .symbols
            .flatMap { it.symbols }

        assertTrue(symbols.contains("function boot"))
        assertTrue(symbols.contains("class Client"))
        assertTrue(symbols.contains("const handler = () =>"))
        assertTrue(symbols.contains("class Engine"))
        assertTrue(symbols.contains("def run"))
        assertTrue(symbols.contains("func main"))
        assertTrue(symbols.contains("type Server"))
        assertTrue(symbols.contains("fn run"))
        assertTrue(symbols.contains("struct Config"))
        assertTrue(symbols.contains("impl Config"))
    }

    // ------------------------------------------------------------------ search

    @Test
    fun `search literal finds path line and text`() {
        val root = tmp.newFolder("search-literal")
        fileIn(root, "src/A.kt", "val foo = 1\nval bar = 2\n")
        fileIn(root, "src/B.kt", "// nothing\n")

        val result = CodeIntel.search(root, "foo")
        assertNull(result.error)
        assertEquals(1, result.hits.size)
        assertEquals("src/A.kt", result.hits[0].path)
        assertEquals(1, result.hits[0].line)
        assertTrue(result.hits[0].text.contains("foo"))
        assertEquals(2, result.scannedFiles)
        assertFalse(result.truncated)
    }

    @Test
    fun `search regex matches and invalid regex is reported`() {
        val root = tmp.newFolder("search-regex")
        fileIn(root, "src/C.kt", "fun onCreate() {}\nfun onStart() {}\n")

        val hit = CodeIntel.search(root, """fun\s+onCreate""", regex = true)
        assertNull(hit.error)
        assertEquals(1, hit.hits.size)
        assertEquals("fun onCreate() {}", hit.hits[0].text)

        val bad = CodeIntel.search(root, "([", regex = true)
        assertNotNull(bad.error)
        assertTrue(bad.hits.isEmpty())
    }

    @Test
    fun `search glob filters files by name and path`() {
        val root = tmp.newFolder("search-glob")
        fileIn(root, "src/A.kt", "needle\n")
        fileIn(root, "src/deep/B.py", "needle\n")

        assertEquals(2, CodeIntel.search(root, "needle").hits.size)
        assertEquals(1, CodeIntel.search(root, "needle", glob = "*.kt").hits.size)
        assertEquals(1, CodeIntel.search(root, "needle", glob = "**/*.py").hits.size)
        assertEquals(0, CodeIntel.search(root, "needle", glob = "*.rs").hits.size)
    }

    @Test
    fun `search skips ignored directories`() {
        val root = tmp.newFolder("search-ignore")
        fileIn(root, "src/hit.kt", "needle\n")
        fileIn(root, "build/gen.kt", "needle\n")
        fileIn(root, "node_modules/x.js", "needle\n")

        val result = CodeIntel.search(root, "needle")
        assertEquals(1, result.hits.size)
        assertEquals("src/hit.kt", result.hits[0].path)
    }

    @Test
    fun `search caps results and marks truncation`() {
        val root = tmp.newFolder("search-cap")
        fileIn(root, "a.kt", (1..10).joinToString("\n") { "hit $it" } + "\n")

        val result = CodeIntel.search(root, "hit", maxResults = 3)
        assertEquals(3, result.hits.size)
        assertTrue(result.truncated)
    }

    @Test
    fun `search skips binary and oversized files`() {
        val root = tmp.newFolder("search-binary")
        File(root, "blob.bin").writeBytes(byteArrayOf(0, 1, 2) + "needle".toByteArray())
        fileIn(root, "text.kt", "needle\n")
        File(root, "big.txt").writeText("x".repeat(1_100_000) + "\nneedle\n")

        val result = CodeIntel.search(root, "needle")
        assertEquals(1, result.hits.size)
        assertEquals("text.kt", result.hits[0].path)
    }

    @Test
    fun `search returns empty on no hit and includes context lines`() {
        val root = tmp.newFolder("search-context")
        fileIn(root, "a.kt", "line1\nline2 match\nline3\nline4\n")

        val none = CodeIntel.search(root, "not-there")
        assertTrue(none.hits.isEmpty())
        assertFalse(none.truncated)
        assertNull(none.error)

        val hit = CodeIntel.search(root, "match", contextLines = 1)
        assertEquals(1, hit.hits.size)
        assertEquals(listOf(1, 3), hit.hits[0].context.map { it.line })
    }

    @Test
    fun `glob matching supports star double star and question mark`() {
        assertTrue(CodeIntel.globMatches("app/src/A.kt", "A.kt", "*.kt"))
        assertFalse(CodeIntel.globMatches("app/A.py", "A.py", "*.kt"))
        assertTrue(CodeIntel.globMatches("src/deep/A.kt", "A.kt", "src/**/*.kt"))
        assertTrue(CodeIntel.globMatches("app/src/A.kt", "A.kt", "app/**/A.kt"))
        assertTrue(CodeIntel.globMatches("app/src/A.kt", "A.kt", "**/*.kt"))
        assertTrue(CodeIntel.globMatches("app/src/A1.kt", "A1.kt", "A?.kt"))
        assertFalse(CodeIntel.globMatches("app/src/A12.kt", "A12.kt", "A?.kt"))
    }
}
