package com.mobileagent.tools.git

import java.io.File
import java.nio.file.Files
import java.util.TimeZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ShadowGit / ShadowGitTools 的**纯逻辑**单测：影子仓库路径 hash、命令构造（安全引号）、
 * commit 校验、porcelain/log 解析、HEAD 提交判定、paths 规范化、推送失败归因与凭据脱敏、
 * GitHub PR 的 URL / JSON / 响应解析。
 *
 * 这些规则决定「同一工作区是否命中同一个影子仓库 / 命令会不会被拼坏或注入 / 恢复会不会
 * 覆盖错文件 / token 会不会漏进输出」，所以必须锁住；测试**不依赖** Android、真实 Linux、
 * 真机或网络（网络调用只做纯函数解析）。
 */
class ShadowGitTest {

    // ============================================================ 路径与 hash

    @Test
    fun normalizesWorkspacePaths() {
        assertEquals("/sdcard/proj", ShadowGit.normalizeWorkspace("/sdcard/proj"))
        assertEquals("/sdcard/proj", ShadowGit.normalizeWorkspace("  /sdcard/proj/  "))
        assertEquals("/sdcard/proj", ShadowGit.normalizeWorkspace("/sdcard//proj//"))
        assertEquals("/sdcard/proj", ShadowGit.normalizeWorkspace("""\sdcard\proj\"""))
        assertNull(ShadowGit.normalizeWorkspace(null))
        assertNull(ShadowGit.normalizeWorkspace(""))
        assertNull(ShadowGit.normalizeWorkspace("   "))
        assertNull(ShadowGit.normalizeWorkspace("/"))
    }

    @Test
    fun hashesWorkspacePathsStably() {
        // 已知向量：sha256("") / sha256("abc")
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            ShadowGit.sha256Hex(""),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ShadowGit.sha256Hex("abc"),
        )
        val name = ShadowGit.shadowDirName("/sdcard/proj")!!
        assertEquals(64, name.length)
        assertTrue("必须是十六进制", name.all { it in '0'..'9' || it in 'a'..'f' })
        // 等价写法（尾部斜杠/反斜杠/空白）必须命中同一个影子仓库，否则模型换个写法就"看不到快照"
        assertEquals(name, ShadowGit.shadowDirName("/sdcard/proj/"))
        assertEquals(name, ShadowGit.shadowDirName(" /sdcard/proj "))
        assertEquals(name, ShadowGit.shadowDirName("""\sdcard\proj"""))
        assertNotEquals(name, ShadowGit.shadowDirName("/sdcard/proj2"))
        assertNull(ShadowGit.shadowDirName(""))
    }

    @Test
    fun putsShadowDirUnderFilesDir() {
        val filesDir = tempDir()
        val root = ShadowGit.shadowRoot(filesDir)
        assertEquals(ShadowGit.ROOT_DIR_NAME, root.name)
        assertEquals(filesDir.absolutePath + File.separator + "shadow-git", root.path)

        val dir = ShadowGit.shadowDir(filesDir, "/sdcard/proj")!!
        assertEquals(filesDir.absolutePath + File.separator + "shadow-git", dir.parentFile!!.path)
        assertEquals(ShadowGit.shadowDirName("/sdcard/proj"), dir.name)
        // 同一工作区 → 同一目录；不同工作区 → 不同目录
        assertEquals(dir.path, ShadowGit.shadowDir(filesDir, "/sdcard/proj/")!!.path)
        assertNotEquals(dir.path, ShadowGit.shadowDir(filesDir, "/sdcard/other")!!.path)
        assertNull(ShadowGit.shadowDir(filesDir, "  "))
    }

    @Test
    fun rejectsWorkspaceThatContainsTheShadowRepo() {
        val root = tempDir()
        val workspace = File(root, "proj").apply { mkdirs() }
        val inside = File(File(workspace, "shadow-git"), "abc")
        assertTrue("工作区包含影子仓库目录 → 必须拒绝（否则快照会把影子仓库自己提交进去）",
            ShadowGit.shadowIsInsideWorkspace(workspace.absolutePath, inside))
        assertTrue(
            "影子仓库 == 工作区也要拒绝",
            ShadowGit.shadowIsInsideWorkspace(workspace.absolutePath, workspace),
        )
        assertFalse(
            ShadowGit.shadowIsInsideWorkspace(workspace.absolutePath, File(root, "files/shadow-git/abc")),
        )
    }

    // ============================================================ commit 校验

    @Test
    fun validatesCommitHashes() {
        assertNull(ShadowGit.validateCommit("a1b2c3d"))
        assertNull(ShadowGit.validateCommit(" A1B2C3D "))
        assertNull(ShadowGit.validateCommit("0123456789abcdef0123456789abcdef01234567"))

        assertTrue(ShadowGit.validateCommit(null)!!.contains("缺少 commit"))
        assertTrue(ShadowGit.validateCommit("")!!.contains("缺少 commit"))
        assertTrue(ShadowGit.validateCommit("   ")!!.contains("缺少 commit"))
        // 非十六进制：防命令注入（commit 会拼进 guest shell）
        assertTrue(ShadowGit.validateCommit("HEAD~1")!!.contains("十六进制"))
        assertTrue(ShadowGit.validateCommit("a1b2c3d; rm -rf /")!!.contains("十六进制"))
        assertTrue(ShadowGit.validateCommit("-x")!!.contains("十六进制"))
        // 合法字符但长度不对
        assertTrue(ShadowGit.validateCommit("abc")!!.contains("4~40"))
        assertTrue(
            ShadowGit.validateCommit("a".repeat(41))!!.contains("4~40"),
        )

        assertTrue(ShadowGit.isCommitHash("a1b2c3d"))
        assertTrue(ShadowGit.isCommitHash(" a1b2c3d "))
        assertFalse(ShadowGit.isCommitHash(""))
        assertFalse(ShadowGit.isCommitHash("head"))
        assertFalse(ShadowGit.isCommitHash("not-a-hash"))
    }

    // ============================================================ 解析

    @Test
    fun extractsCommitHashFromCommitOutput() {
        val raw = """
            [master (root-commit) a1b2c3d] KAI checkpoint 2026-10-28 00:00:00
             3 files changed, 10 insertions(+)
            a1b2c3d
        """.trimIndent()
        assertEquals("a1b2c3d", ShadowGit.extractCommitHash(raw))
        assertEquals("deadbee", ShadowGit.extractCommitHash("deadbee\n"))
        assertEquals("deadbee", ShadowGit.extractCommitHash("deadbee"))
        assertNull(ShadowGit.extractCommitHash(""))
        assertNull(ShadowGit.extractCommitHash("\n  \n"))
        assertNull(ShadowGit.extractCommitHash("fatal: something went wrong"))
    }

    @Test
    fun countsPorcelainChanges() {
        assertEquals(0, ShadowGit.countPorcelainChanges(""))
        assertEquals(0, ShadowGit.countPorcelainChanges("\n\n  \r\n"))
        assertEquals(3, ShadowGit.countPorcelainChanges(" M a.txt\r\n?? b.txt\n\nA  c.kt\n"))
    }

    @Test
    fun parsesShadowLog() {
        val raw = """
            a1b2c3d|2026-10-27|KAI checkpoint 2026-10-27 10:00:00
            f00baa1|2026-10-26|fix: a|b

            badline
        """.trimIndent()
        val entries = ShadowGit.parseLog(raw)
        assertEquals(2, entries.size)
        assertEquals("a1b2c3d", entries[0].hash)
        assertEquals("2026-10-27", entries[0].date)
        assertEquals("KAI checkpoint 2026-10-27 10:00:00", entries[0].subject)
        // subject 里的 | 不能被当成字段分隔符
        assertEquals("fix: a|b", entries[1].subject)
        assertEquals("f00baa1", entries[1].hash)
        assertTrue(ShadowGit.parseLog("").isEmpty())
    }

    @Test
    fun clampsListLimit() {
        assertEquals(20, ShadowGit.clampListLimit(0))
        assertEquals(20, ShadowGit.clampListLimit(-5))
        assertEquals(50, ShadowGit.clampListLimit(999))
        assertEquals(7, ShadowGit.clampListLimit(7))
        assertEquals(ShadowGit.DEFAULT_LIST_LIMIT, ShadowGit.clampListLimit(-1))
        assertEquals(ShadowGit.MAX_LIST_LIMIT, ShadowGit.clampListLimit(ShadowGit.MAX_LIST_LIMIT + 1))
    }

    @Test
    fun buildsCheckpointMessageAndTimestamp() {
        assertEquals("KAI checkpoint 2026-10-28 00:00:00", ShadowGit.checkpointMessage("2026-10-28 00:00:00"))
        assertEquals("KAI checkpoint x", ShadowGit.checkpointMessage("  x  "))
        assertEquals(
            "1970-01-01 00:00:00",
            ShadowGit.formatTimestamp(0L, TimeZone.getTimeZone("UTC")),
        )
        assertEquals(
            "2026-10-28 00:00:00",
            ShadowGit.formatTimestamp(1_793_145_600_000L, TimeZone.getTimeZone("UTC")),
        )
    }

    // ============================================================ HEAD（是否已有提交）

    @Test
    fun detectsShadowRepoWithAndWithoutCommits() {
        val root = tempDir()
        // 不存在 → false
        assertFalse(ShadowGit.hasCommits(File(root, "missing")))

        // 只有 HEAD、ref 还没生成（git init --bare 后、首次 commit 前）→ false
        val noCommits = File(root, "no-commits").apply { mkdirs() }
        File(noCommits, "HEAD").writeText("ref: refs/heads/master\n")
        assertFalse(ShadowGit.hasCommits(noCommits))

        // 落盘 ref → true
        val committed = File(root, "committed").apply { mkdirs() }
        File(committed, "HEAD").writeText("ref: refs/heads/master\n")
        File(committed, "refs/heads").mkdirs()
        File(committed, "refs/heads/master").writeText("a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2\n")
        assertTrue(ShadowGit.hasCommits(committed))

        // git gc 之后 ref 进 packed-refs → 仍然算"有提交"
        val packed = File(root, "packed").apply { mkdirs() }
        File(packed, "HEAD").writeText("ref: refs/heads/main\n")
        File(packed, "packed-refs").writeText(
            "# pack-refs with: peeled fully-peeled sorted \n" +
                "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2 refs/heads/main\n",
        )
        assertTrue(ShadowGit.hasCommits(packed))

        // detached HEAD：HEAD 里直接是 hash
        val detached = File(root, "detached").apply { mkdirs() }
        File(detached, "HEAD").writeText("0123456789abcdef0123456789abcdef01234567\n")
        assertTrue(ShadowGit.hasCommits(detached))
    }

    // ============================================================ paths 规范化

    @Test
    fun normalizesRestorePathspecs() {
        val workspace = "/sdcard/proj"
        val clean = ShadowGit.normalizePathspecs(
            workspace,
            listOf("src/a.kt", " src/a.kt ", "docs\\b.md", "", "   "),
        )
        assertTrue(clean.ok)
        assertEquals(listOf("src/a.kt", "docs/b.md"), clean.paths)

        // 宿主绝对路径 / guest 绝对路径都转成相对工作区的 pathspec
        val absolute = ShadowGit.normalizePathspecs(
            workspace,
            listOf("/storage/emulated/0/proj/src/a.kt", "/sdcard/proj/docs/b.md"),
        )
        assertTrue(absolute.ok)
        assertEquals(listOf("src/a.kt", "docs/b.md"), absolute.paths)

        // "." / "./x" 归一化
        assertEquals(listOf("."), ShadowGit.normalizePathspecs(workspace, listOf(".")).paths)
        assertEquals(listOf("x.txt"), ShadowGit.normalizePathspecs(workspace, listOf("./x.txt")).paths)

        // 越界：.. 段、工作区外绝对路径、不可映射的宿主私有路径 → rejected
        val rejected = ShadowGit.normalizePathspecs(
            workspace,
            listOf("../secret.txt", "/sdcard/other/x.txt", "/data/data/com.other/files/x"),
        )
        assertFalse(rejected.ok)
        assertEquals(3, rejected.rejected.size)
        assertTrue(rejected.paths.isEmpty())
    }

    // ============================================================ 影子仓库命令构造

    @Test
    fun buildsPrepareCommand() {
        val command = ShadowGit.prepareCommand("/kai/shadow-git/abc", "/sdcard/proj")
        assertTrue(
            command.startsWith(
                "cd '/sdcard/proj' && git init -q --bare '/kai/shadow-git/abc' && ",
            ),
        )
        assertTrue(command.contains("git --git-dir='/kai/shadow-git/abc' config core.bare true"))
        assertTrue(
            "真机修正：必须用 GIT_DIR/GIT_WORK_TREE 环境变量，不能再写 core.bare=false",
            command.contains("GIT_DIR='/kai/shadow-git/abc' GIT_WORK_TREE='/sdcard/proj' git"),
        )
        assertTrue(command.endsWith("status --porcelain --untracked-files=normal"))
    }

    @Test
    fun buildsCommitCommandWithPinnedIdentityAndSafeMessage() {
        val command = ShadowGit.commitCommand(
            "/kai/shadow-git/abc",
            "/sdcard/proj",
            "KAI checkpoint 2026-10-28 00:00:00",
        )
        assertTrue(command.contains(" add -A && "))
        assertTrue(command.contains("-c user.name=KAI -c user.email=kai@local"))
        assertTrue("必须禁用全局 GPG 签名，否则影子仓库没有 key 会提交失败", command.contains("commit.gpgsign=false"))
        assertTrue(command.contains("commit --allow-empty --no-verify -m 'KAI checkpoint 2026-10-28 00:00:00'"))
        assertTrue(command.endsWith("rev-parse --short HEAD"))

        // 单引号注入：message 里的 ' 必须安全转义
        val quoted = ShadowGit.commitCommand("/kai/s", "/sdcard/p", "it's done")
        assertTrue(quoted.contains("""-m 'it'\''s done'"""))

        // 工作区路径里的单引号同样安全
        val quotedPath = ShadowGit.commitCommand("/kai/s", "/sdcard/it's proj", "m")
        assertTrue(quotedPath.startsWith("""cd '/sdcard/it'\''s proj' && """))
    }

    @Test
    fun buildsListStatusCheckoutAndDiffCommands() {
        val list = ShadowGit.listCommand("/kai/shadow-git/abc", 20)
        assertEquals(
            "git --no-pager --git-dir='/kai/shadow-git/abc' log -n 20 " +
                "--date=short --pretty=format:'%h|%ad|%s'",
            list,
        )
        assertTrue(ShadowGit.listCommand("/kai/s", 0).contains("-n 20"))
        assertTrue(ShadowGit.listCommand("/kai/s", 999).contains("-n 50"))

        assertEquals(
            "GIT_DIR='/kai/shadow-git/abc' GIT_WORK_TREE='/sdcard/proj' git " +
                "status --porcelain --untracked-files=normal",
            ShadowGit.statusCommand("/kai/shadow-git/abc", "/sdcard/proj"),
        )

        val checkoutAll = ShadowGit.checkoutCommand("/kai/s", "/sdcard/proj", "a1b2c3d", emptyList())
        assertTrue(checkoutAll.startsWith("cd '/sdcard/proj' && "))
        assertTrue(checkoutAll.endsWith("checkout 'a1b2c3d' -- ."))

        val checkoutPaths = ShadowGit.checkoutCommand(
            "/kai/s",
            "/sdcard/proj",
            "a1b2c3d",
            listOf("src/a.kt", "b c.txt"),
        )
        assertTrue(checkoutPaths.endsWith("""checkout 'a1b2c3d' -- 'src/a.kt' 'b c.txt'"""))

        val diffAll = ShadowGit.diffCommand("/kai/s", "/sdcard/proj", "HEAD", "a1b2c3d", emptyList())
        assertTrue(diffAll.startsWith("cd '/sdcard/proj' && git --no-pager --git-dir='/kai/s'"))
        assertTrue(diffAll.endsWith("diff --name-only 'HEAD' 'a1b2c3d'"))
        assertFalse(diffAll.contains(" -- "))

        val diffPath = ShadowGit.diffCommand("/kai/s", "/sdcard/proj", "HEAD", "a1b2c3d", listOf("x.txt"))
        assertTrue(diffPath.endsWith("""diff --name-only 'HEAD' 'a1b2c3d' -- 'x.txt'"""))
    }

    // ============================================================ git_push 纯逻辑

    @Test
    fun validatesPushRemote() {
        assertNull(GitPush.validateRemote("origin"))
        assertNull(GitPush.validateRemote(" upstream "))
        assertTrue(GitPush.validateRemote(null)!!.contains("缺少 remote"))
        assertTrue(GitPush.validateRemote("")!!.contains("缺少 remote"))
        assertTrue(GitPush.validateRemote("-x")!!.contains("不能以 - 开头"))
        assertTrue(GitPush.validateRemote("my remote")!!.contains("空白"))
        assertTrue(GitPush.validateRemote("a..b")!!.contains(".."))
    }

    @Test
    fun buildsPushCommandWithNonInteractiveEnv() {
        assertEquals(
            "cd '/sdcard/proj' && GIT_TERMINAL_PROMPT=0 " +
                "GIT_SSH_COMMAND='ssh -o BatchMode=yes' git --no-pager push 'origin'",
            GitPush.pushCommand("/sdcard/proj", "origin", null),
        )
        assertTrue(
            GitPush.pushCommand("/sdcard/proj", "origin", "feature/x")
                .endsWith("""push 'origin' 'feature/x'"""),
        )
        assertEquals(
            "GIT_TERMINAL_PROMPT=0 GIT_SSH_COMMAND='ssh -o BatchMode=yes' git --no-pager push 'origin'",
            GitPush.pushCommand(null, "origin", null),
        )
        // 分支名里的空白由调用方用 GitCommand.validateBranchName 拦掉；这里只验证单引号安全
        assertTrue(GitPush.pushCommand(null, "origin", "it's").contains("""'it'\''s'"""))
    }

    @Test
    fun detectsUpToDateAndMasksCredentials() {
        assertTrue(GitPush.isUpToDate("Everything up-to-date"))
        assertTrue(GitPush.isUpToDate("everything up-to-date"))
        assertFalse(GitPush.isUpToDate("To github.com:o/r.git"))

        assertEquals(
            "To https://***@github.com/o/r.git",
            GitPush.maskCredentials("To https://ghp_secrettoken@github.com/o/r.git"),
        )
        assertEquals(
            "fetch https://***@github.com/o/r",
            GitPush.maskCredentials("fetch https://user:token@github.com/o/r"),
        )
        // 没有凭据的普通 URL 不能被动到
        assertEquals(
            "https://github.com/o/r/pull/1",
            GitPush.maskCredentials("https://github.com/o/r/pull/1"),
        )
    }

    @Test
    fun classifiesPushFailures() {
        assertNull(GitPush.failureHint(0, "To https://github.com/o/r.git"))
        assertTrue(GitPush.failureHint(-1, "内置 Linux 环境未安装：请在「设置 → Linux 终端环境」下载")!!.contains("内置 Linux"))
        assertTrue(GitPush.failureHint(127, "bash: git: command not found")!!.contains("找不到 git"))
        assertTrue(
            GitPush.failureHint(128, "fatal: not a git repository (or any of the parent directories): .git")!!
                .contains("不是 git 仓库"),
        )
        assertTrue(
            GitPush.failureHint(
                128,
                "fatal: could not read Username for 'https://github.com': terminal prompts disabled",
            )!!.contains("凭据"),
        )
        assertTrue(
            GitPush.failureHint(128, "fatal: The current branch main has no upstream branch.")!!.contains("上游"),
        )
        assertTrue(
            GitPush.failureHint(128, "fatal: No configured push destination.")!!.contains("远程仓库"),
        )
        assertTrue(
            GitPush.failureHint(
                128,
                "fatal: unable to access 'https://github.com/o/r.git': Could not resolve host: github.com",
            )!!.contains("网络"),
        )
        assertTrue(GitPush.failureHint(122, "! [rejected] main -> main (fetch first)")!!.contains("被拒绝"))
        assertTrue(
            GitPush.failureHint(1, "remote: Permission to o/r.git denied to user.")!!.contains("凭据"),
        )
        // 未识别的失败不瞎猜
        assertNull(GitPush.failureHint(1, "some unknown git failure"))
    }

    // ============================================================ git_pr 纯逻辑

    @Test
    fun tokenMissingMessageIsActionable() {
        assertEquals("需要 GitHub token；可在参数 token 提供，或先 gh auth login", GitHubPr.TOKEN_MISSING)
        assertTrue(GitHubPr.TOKEN_MISSING.contains("token"))
    }

    @Test
    fun validatesRepoName() {
        assertNull(GitHubPr.validateRepo("octocat/Hello-World"))
        assertNull(GitHubPr.validateRepo(" owner/repo.name_1-2 "))
        assertTrue(GitHubPr.validateRepo(null)!!.contains("缺少 repo"))
        assertTrue(GitHubPr.validateRepo("")!!.contains("缺少 repo"))
        assertTrue(GitHubPr.validateRepo("octocat")!!.contains("owner/name"))
        assertTrue(GitHubPr.validateRepo("a/b/c")!!.contains("owner/name"))
        assertTrue(GitHubPr.validateRepo("a b/c")!!.contains("只能包含"))
        assertTrue(GitHubPr.validateRepo("a/b c")!!.contains("只能包含"))
        assertTrue(GitHubPr.validateRepo("owner/..")!!.contains("不能包含"))
        assertTrue(GitHubPr.validateRepo("owner/")!!.contains("不能为空"))
    }

    @Test
    fun buildsPullRequestApiUrl() {
        assertEquals(
            "https://api.github.com/repos/octocat/Hello-World/pulls",
            GitHubPr.apiUrl("octocat/Hello-World"),
        )
        assertEquals(
            "https://api.github.com/repos/octocat/Hello-World/pulls",
            GitHubPr.apiUrl(" octocat/Hello-World "),
        )
        assertNull(GitHubPr.apiUrl("not-a-repo"))
        assertEquals("https://api.github.com", GitHubPr.API_BASE)
    }

    @Test
    fun buildsPullRequestJsonBody() {
        val body = GitHubPr.buildBody(
            title = "say \"hi\"\nline\\2",
            body = "描述：中文与 emoji 🚀",
            head = "feature/login",
            base = "main",
        )
        val parsed = Json.parseToJsonElement(body).jsonObject
        // 引号/换行/反斜杠/Unicode 都能原样往返（JSON 转义正确）
        assertEquals("say \"hi\"\nline\\2", parsed["title"]!!.jsonPrimitive.content)
        assertEquals("描述：中文与 emoji 🚀", parsed["body"]!!.jsonPrimitive.content)
        assertEquals("feature/login", parsed["head"]!!.jsonPrimitive.content)
        assertEquals("main", parsed["base"]!!.jsonPrimitive.content)

        // body 为空时省略，不塞空字符串
        val noBody = Json.parseToJsonElement(GitHubPr.buildBody("t", "", "h", "main")).jsonObject
        assertFalse(noBody.containsKey("body"))
        assertEquals("t", noBody["title"]!!.jsonPrimitive.content)

        // token 绝不可能是 body 的一部分（签名里根本没有 token 参数）
        assertFalse(body.contains("ghp_"))
    }

    @Test
    fun parsesPullRequestResponse() {
        val created = """
            {"html_url":"https://github.com/octocat/Hello-World/pull/7","number":7,"title":"t"}
        """.trimIndent()
        assertEquals("https://github.com/octocat/Hello-World/pull/7", GitHubPr.parseHtmlUrl(created))
        assertEquals(7, GitHubPr.parseNumber(created))
        assertNull(GitHubPr.parseHtmlUrl("{}"))
        assertNull(GitHubPr.parseHtmlUrl("not json"))
        assertNull(GitHubPr.parseHtmlUrl("""{"html_url":"javascript:alert(1)"}"""))
        assertNull(GitHubPr.parseNumber("{}"))
    }

    @Test
    fun parsesGithubErrorMessages() {
        val validation = """
            {"message":"Validation Failed","errors":[
              {"resource":"PullRequest","field":"head","code":"invalid"}
            ]}
        """.trimIndent()
        val parsed = GitHubPr.parseErrorMessage(validation)!!
        assertTrue(parsed.contains("Validation Failed"))
        assertTrue(parsed.contains("head: invalid"))

        assertEquals("Not Found", GitHubPr.parseErrorMessage("""{"message":"Not Found"}"""))
        assertNull(GitHubPr.parseErrorMessage("not json"))
        assertNull(GitHubPr.parseErrorMessage("{}"))

        val e422 = GitHubPr.errorMessage(422, validation)
        assertTrue(e422.contains("422"))
        assertTrue(e422.contains("head: invalid"))
        assertTrue("base 默认 main 的提示必须给（常见 422 原因）", e422.contains("base"))
        assertTrue(GitHubPr.errorMessage(401, """{"message":"Bad credentials"}""").contains("401"))
        assertTrue(GitHubPr.errorMessage(404, "").contains("404"))
        // 非 JSON（网关 HTML）走原文兜底，仍给状态码
        val html = GitHubPr.errorMessage(500, "<html><body>oops</body></html>")
        assertTrue(html.contains("500"))
        assertTrue(html.contains("oops"))
    }

    // ============================================================ helpers

    private fun tempDir(): File =
        Files.createTempDirectory("shadowgit-test").toFile().also { it.deleteOnExit() }
}
