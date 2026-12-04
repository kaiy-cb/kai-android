package com.mobileagent.tools.verify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验收契约的纯逻辑。
 *
 * 这是"它做完没做完"的判定层 —— 一旦这里判错，就会出现
 * ① 明明坏了却判通过（假验收，比不验更糟）；② 全跳过也判通过。
 * 所以下面的用例重点锁这两条底线。
 */
class AcceptanceContractTest {

    @Test
    fun kindParsingIsCaseInsensitiveAndFallsBackToAuto() {
        assertEquals(TaskKind.WEB, TaskKind.of("web"))
        assertEquals(TaskKind.WEB, TaskKind.of(" WEB "))
        assertEquals(TaskKind.GAME, TaskKind.of("game"))
        assertEquals(TaskKind.AUTO, TaskKind.of("whatever"))
        assertEquals(TaskKind.AUTO, TaskKind.of(null))
    }

    @Test
    fun verdictPassesOnlyWhenSomethingWasActuallyChecked() {
        val ok = Verdict(TaskKind.WEB, listOf(CheckResult.pass("控制台无 error")))
        assertTrue(ok.passed)

        // 全跳过 ≠ 通过（"没验"不能冒充"验过了"）
        val allSkipped = Verdict(TaskKind.APP, listOf(CheckResult.skip("没有崩溃", "无 root")))
        assertFalse(allSkipped.passed)
        assertTrue(allSkipped.render().contains("等于没有验收"))

        // 有一条失败就不通过
        val bad = Verdict(
            TaskKind.WEB,
            listOf(CheckResult.pass("页面能打开"), CheckResult.fail("没有横向溢出", "文档 1200 / 视口 390")),
        )
        assertFalse(bad.passed)
        assertTrue(bad.render().contains("必须整改"))
        assertTrue(bad.render().contains("没有横向溢出"))
    }

    @Test
    fun gfxinfoParsingHandlesRealDumpsysShape() {
        val dumpsys = """
            ** Graphics info for pid 1234 [com.kai.game] **
            Total frames rendered: 412
            Janky frames: 37 (8.98%)
            ......
        """.trimIndent()
        assertEquals(412, AcceptanceContract.parseTotalFrames(dumpsys))
        assertEquals(8.98, AcceptanceContract.parseJankyPercent(dumpsys)!!, 0.001)
        // 没有统计时不能瞎给 0
        assertEquals(null, AcceptanceContract.parseJankyPercent("no frames here"))
    }

    @Test
    fun crashLinesOnlyPickFatalSignalsOfTheTargetPackage() {
        val logcat = """
            E/SomeTag( 100): com.kai.game: normal error log, not a crash
            E/AndroidRuntime( 200): FATAL EXCEPTION: main
            E/AndroidRuntime( 200): Process: com.kai.game, PID: 200
            E/AndroidRuntime( 900): FATAL EXCEPTION: main
            E/AndroidRuntime( 900): Process: com.other.app, PID: 900
            F/libc( 300): Fatal signal 11 (SIGSEGV) in com.kai.game
        """.trimIndent()
        val lines = AcceptanceContract.crashLines(logcat, "com.kai.game")
        assertTrue("要抓到 target 包的 FATAL", lines.isNotEmpty())
        assertTrue("普通 E/ 日志不能被当崩溃", lines.none { it.contains("normal error log") })
        assertTrue("别的包的崩溃不能算到 target 头上", lines.none { it.contains("com.other.app") })
    }

    @Test
    fun anrAndAudioParsingAreLenientButNotFakePositive() {
        assertTrue(AcceptanceContract.anrMentions("ANR in com.kai.game (pid 1)", "com.kai.game"))
        assertFalse(AcceptanceContract.anrMentions("ANR in com.other.app", "com.kai.game"))
        assertFalse("空输入不能判有 ANR", AcceptanceContract.anrMentions("", "com.kai.game"))

        assertTrue(AcceptanceContract.hasActiveAudio("AudioPlaybackConfiguration ... state:started"))
        assertFalse(AcceptanceContract.hasActiveAudio("AudioPlaybackConfiguration ... state:stopped"))
        assertFalse("读不到就返回 false，由调用方标 SKIP", AcceptanceContract.hasActiveAudio(""))
    }

    @Test
    fun inferKindPrefersEvidenceOverGuessing() {
        // 浏览器打开着 → web，哪怕传了 package
        assertEquals(
            TaskKind.WEB,
            AcceptanceContract.inferKind("auto", browserOpen = true, packageName = "com.x", exitCode = null, artifactPath = null, userTextHint = null),
        )
        // package + 文案里有"游戏" → game
        assertEquals(
            TaskKind.GAME,
            AcceptanceContract.inferKind(null, false, "com.x", null, null, "帮我做个游戏"),
        )
        // 只给退出码 → script
        assertEquals(
            TaskKind.SCRIPT,
            AcceptanceContract.inferKind(null, false, null, 0, null, null),
        )
        // 什么都没有 → AUTO（工具层会明确要求补参数，不猜）
        assertEquals(
            TaskKind.AUTO,
            AcceptanceContract.inferKind(null, false, null, null, null, null),
        )
    }

    /**
     * 2026-10-29 真机内测修复的回归：旧版 hasActiveAudio 只看全局 "state:started"，
     * 后台音乐在放时会把"游戏有声音"判成通过（假通过）。
     * 新逻辑必须按 uid 判定：目标 App 没出声 → false；别的 App 出声不能算。
     */
    @Test
    fun audioIsJudgedByUidNotGlobally() {
        val dump = """
            players:
              AudioPlaybackConfiguration piid:1 deviceId:0 type:android.media.AudioTrack u/pid:10489/29221 state:paused attr:AudioAttributes: usage=USAGE_MEDIA
              AudioPlaybackConfiguration piid:2 deviceId:0 type:android.media.AudioTrack u/pid:10489/29221 state:started attr:AudioAttributes: usage=USAGE_MEDIA
              AudioPlaybackConfiguration piid:3 deviceId:0 type:android.media.SoundPool u/pid:10216/6486 state:idle attr:AudioAttributes: usage=USAGE_ASSISTANCE_SONIFICATION
        """.trimIndent()
        val players = AcceptanceContract.parseAudioPlayers(dump)
        assertEquals(3, players.size)
        // 10489 是别的 App（在放音乐）
        assertEquals(true, AcceptanceContract.activeAudioForUid(dump, 10489))
        // 10216 是目标 App（只有 idle，没出声）→ 不能因为别人在放就算它过
        assertEquals(false, AcceptanceContract.activeAudioForUid(dump, 10216))
        // 旧版全局判定会误判为"有声"
        assertTrue(AcceptanceContract.hasActiveAudio(dump))
    }

    @Test
    fun audioUidHelpersHandleUnknownFormats() {
        // 解析不到 players 段 → null（调用方 SKIP，不冒充通过）
        assertNull(AcceptanceContract.activeAudioForUid("AudioService: players:\n  (none)", 10216))
        assertNull(AcceptanceContract.activeAudioForUid("", 10216))
        assertEquals(10216, AcceptanceContract.packageUid("Packages:\n  Package [com.a] (abc):\n    userId=10216\n    pkg=Package{...}"))
        assertNull(AcceptanceContract.packageUid("nothing here"))
        // 2026-10-29 真机补充：pm list packages -U 的 uid 解析（dumpsys package 不一定有 userId 行）
        assertEquals(10576, AcceptanceContract.packageUidFromPm("package:com.KAI.ai uid:10576,1010576"))
        assertNull(AcceptanceContract.packageUidFromPm(""))
    }

    @Test
    fun checklistCoversTheThingsUsersComplainAbout() {
        val game = AcceptanceContract.checklist(TaskKind.GAME).joinToString(" ")
        // 用户原话点名过：音效、胜负、重开、帧率
        listOf("声音", "胜负", "重开", "帧率").forEach {
            assertTrue("游戏验收清单要覆盖「$it」：$game", game.contains(it))
        }
        val web = AcceptanceContract.checklist(TaskKind.WEB).joinToString(" ")
        listOf("控制台", "横向溢出", "可见").forEach {
            assertTrue("网页验收清单要覆盖「$it」：$web", web.contains(it))
        }
    }

    /**
     * 2026-11-01 审计 P0：accept_check 的 package 参数会以 root 身份拼进 shell，
     * 而工具 risk=LOW 不弹审批 —— 包名必须是合法标识符，带空格/分号/引号的一律拒绝。
     */
    @Test
    fun packageNameValidationBlocksShellInjection() {
        listOf("com.kai.game", "com.KAI.ai", "a.b", "com.example.my_app2").forEach {
            assertTrue("合法包名被误拒：$it", AcceptanceContract.isValidPackageName(it))
        }
        listOf(
            "",
            "   ",
            "com",
            ".com",
            "com.",
            "com..x",
            "1com.x",
            "com.x; rm -rf /sdcard/Download",
            "com.x && echo hacked",
            "com.x`id`",
            "com.x\"$(id)\"",
            "com.x/y",
            "com.x y",
            "com.x\nid",
        ).forEach {
            assertFalse("非法包名必须拒绝：${it.replace("\n", "\\n")}", AcceptanceContract.isValidPackageName(it))
        }
    }
}
