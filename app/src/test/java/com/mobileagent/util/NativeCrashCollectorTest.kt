package com.mobileagent.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NativeCrashCollector 纯解析单测（P0 原生崩溃专项，2026-10-30）。
 *
 * 样本直接取自真机 native crash 证据（kai-native-crash 与
 * dropbox-native-crash.txt），所以这些用例证明的是"真实 dropbox 文本能被正确解析"，
 * 不是造了一坨理想格式喂给自己。
 */
class NativeCrashCollectorTest {

    /** 0.1.136 的 SIGSEGV（ART 解释器 + JIT/OSR），真机原文节选（保留字段行与前 6 帧）。 */
    private val segvEntry = """
2026-10-30 01:48:38 data_app_native_crash (text, 10368 bytes)
SystemUptimeMs: 955459808
Process: com.KAI.ai
PID: 613
UID: 10576
Frozen: false
Flags: 0x38c83e46
Package: com.KAI.ai v137 (0.1.136)
PID: 613
Foreground: Yes
Process-Runtime: 525454
Build: TestVendor/TestDevice/TestBuild:15/AP3A.240617.008/V.1ba6c86_1_2:user/release-keys
Loading-Progress: 1.0
Dropped-Count: 0

Process name is com.KAI.ai, uid is 10576, not key_process
keyProcess: 0
*** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***
Build fingerprint: 'TestVendor/TestDevice/TestBuild:15/AP3A.240617.008/V.1ba6c86_1_2:user/release-keys'
Revision: '0'
ABI: 'arm64'
Timestamp: 2026-10-30 01:48:38.115132882+0800
Process uptime: 526s
Cmdline: com.KAI.ai
pid: 613, tid: 701, name: DefaultDispatch  >>> com.KAI.ai <<<
uid: 10576
tagged_addr_ctrl: 0000000000000001 (PR_TAGGED_ADDR_ENABLE)
pac_enabled_keys: 000000000000000f (PR_PAC_APIAKEY, PR_PAC_APIBKEY, PR_PAC_APDAKEY, PR_PAC_APDBKEY)
signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x0000000000000068
Cause: null pointer dereference
    x0  000000001467c720  x1  00000000708931a0  x2  00000075002002b0  x3  000000000000a4f6
    lr  0000007607565450  sp  00000075bb5f69e0  pc  0000007607564974  pst 0000000020001000
45 total frames
backtrace:
      #00 pc 000000000066c974  /apex/com.android.art/lib64/libart.so (void art::interpreter::ExecuteSwitchImplCpp<false>(art::interpreter::SwitchImplContext*)+4952) (BuildId: 85a5cc7a09a9e2bed41c1fe681d9bb82)
      #01 pc 000000000052ebd8  /apex/com.android.art/lib64/libart.so (ExecuteSwitchImplAsm+8) (BuildId: 85a5cc7a09a9e2bed41c1fe681d9bb82)
      #02 pc 00000000000268ec  <anonymous:75cf2b5000> (com.mobileagent.agent.AgentLoop${'$'}run${'$'}1.invokeSuspend+0)
      #03 pc 000000000050af6c  /apex/com.android.art/lib64/libart.so (art::interpreter::ExecuteSwitch(art::Thread*, art::CodeItemDataAccessor const&, art::ShadowFrame&, art::JValue, bool) (.__uniq.11243541)+68) (BuildId: 85a5cc7a09a9e2bed41c1fe681d9bb82)
      #04 pc 00000000006c2bcc  [anon_shmem:dalvik-jit-code-cache] (offset 0x2000000) (kotlin.coroutines.jvm.internal.BaseContinuationImpl.resumeWith+252)
      #05 pc 00000000005160d0  /apex/com.android.art/lib64/libart.so (art_quick_osr_stub+64) (BuildId: 85a5cc7a09a9e2bed41c1fe681d9bb82)

========================================
""".trimIndent()

    /** 0.1.118 的 SIGABRT（Abort message 跨两行，真机原文节选）。 */
    private val abortEntry = """
2026-10-27 22:19:34 data_app_native_crash (text, 12230 bytes)
SystemUptimeMs: 770115601
Process: com.KAI.ai
PID: 25585
Package: com.KAI.ai v119 (0.1.118)
Process-Runtime: 410243
*** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***
ABI: 'arm64'
Timestamp: 2026-10-27 22:19:33.985801554+0800
Process uptime: 411s
Cmdline: com.KAI.ai
pid: 25585, tid: 25651, name: DefaultDispatch  >>> com.KAI.ai <<<
uid: 10576
signal 6 (SIGABRT), code -1 (SI_QUEUE), fault addr --------
Abort message: 'No pending exception expected: kotlinx.coroutines.JobCancellationException: LazyStandaloneCoroutine was cancelled
(Throwable with no stack trace)'
    x0  0000000000000000  x1  0000000000006433
54 total frames
backtrace:
      #00 pc 0000000000090518  /apex/com.android.runtime/lib64/bionic/libc.so (abort+172) (BuildId: 4545a63f7d7b92b0c45c26fe530b66de)
      #01 pc 00000000004ffedc  /apex/com.android.art/lib64/libart.so (art::Thread::AssertNoPendingException() const+552) (BuildId: 85a5cc7a09a9e2bed41c1fe681d9bb82)
      #02 pc 00000000004b7804  <anonymous:75d0422000> (com.mobileagent.agent.AgentLoop${'$'}run${'$'}1.invokeSuspend+0)

========================================
""".trimIndent()

    /** 同一个 dropbox 里混着的**别的 App** 的崩溃（真机里就有 com.got.china）：必须忽略。 */
    private val otherAppEntry = """
2026-10-29 14:57:51 data_app_native_crash (text, 1811 bytes)
Process: com.got.china
PID: 13736
Package: com.got.china v77 (1.8.5)
Process-Runtime: 1150861
Timestamp: 2026-10-29 14:57:50.758528663+0800
Process uptime: 1152s
pid: 13736, tid: 14067, name: UnityMain  >>> com.got.china <<<
signal 11 (SIGSEGV), code -6 (SI_TKILL), fault addr --------
backtrace:
      #00 pc 0000000000b20088  /dev/zero (deleted)

========================================
""".trimIndent()

    private fun parse(text: String) = NativeCrashCollector.parseDropbox(
        text = text,
        selfPackage = "com.KAI.ai",
        buildType = "debug",
        platform = "android 15 arm64",
    )

    @Test
    fun `解析真机 SIGSEGV 原文的全部关键字段`() {
        val list = parse(segvEntry)
        assertEquals(1, list.size)
        val c = list[0]
        assertEquals("com.KAI.ai", c.packageName)
        assertEquals("0.1.136", c.versionName)
        assertEquals(137L, c.versionCode)
        assertEquals("debug", c.buildType)
        assertEquals("android 15 arm64", c.platform)
        assertEquals("DefaultDispatch", c.threadName)
        assertEquals("SIGSEGV", c.signal)
        assertEquals(11, c.signalNumber)
        assertEquals("1 (SEGV_MAPERR)", c.code)
        assertEquals("0x0000000000000068", c.faultAddr)
        assertEquals("null pointer dereference", c.cause)
        assertEquals(526L, c.processUptimeSec)
        assertEquals(525454L, c.processRuntimeMs)
        assertEquals("2026-10-30T01:48:38.115+08:00", c.occurredAt)
        assertEquals(6, c.frames.size)
        // 关键帧必须在（线上崩溃签名就是它）
        assertTrue(c.frames.any { it.contains("AgentLoop${'$'}run${'$'}1.invokeSuspend") })
        // 落盘帧已去掉 BuildId（避免 40 帧里全是构建哈希）
        assertTrue(c.frames.none { it.contains("BuildId") })
        assertEquals(16, c.fingerprint.length)
    }

    @Test
    fun `解析 SIGABRT 跨行 Abort message`() {
        val list = parse(abortEntry)
        assertEquals(1, list.size)
        val c = list[0]
        assertEquals("SIGABRT", c.signal)
        assertEquals(6, c.signalNumber)
        assertEquals("-1 (SI_QUEUE)", c.code)
        assertEquals("-", c.faultAddr)
        assertEquals(411L, c.processUptimeSec)
        assertTrue(c.abortMessage.contains("JobCancellationException"))
        assertTrue(c.abortMessage.contains("(Throwable with no stack trace)"))
        assertEquals(3, c.frames.size)
    }

    @Test
    fun `同一份 dropbox 里别的 App 崩溃不能算到 KAI 头上`() {
        val mixed = otherAppEntry + "\n" + segvEntry + "\n" + abortEntry
        val list = parse(mixed)
        assertEquals(2, list.size)
        assertTrue(list.all { it.packageName == "com.KAI.ai" })
        // 顺序 = 在 dropbox 里的顺序
        assertEquals("SIGSEGV", list[0].signal)
        assertEquals("SIGABRT", list[1].signal)
    }

    @Test
    fun `同 timestamp 重复条目只保留一条`() {
        val list = parse(segvEntry + "\n" + segvEntry)
        assertEquals(1, list.size)
    }

    @Test
    fun `故障地址随机但同签名指纹一致`() {
        val a = parse(segvEntry)[0]
        // 只改 fault addr / 寄存器 / pc（真机每次崩溃都不同），签名不变
        val mutated = segvEntry
            .replace("fault addr 0x0000000000000068", "fault addr 0x00000075c8671910")
            .replace("x0  000000001467c720", "x0  000000007097ed80")
            .replace("pc 000000000066c974", "pc 000000000066fdcc")
        val b = parse(mutated)[0]
        assertEquals(a.fingerprint, b.fingerprint)
        // 不同 timestamp 才是不同的两条
        assertEquals("2026-10-30T01:48:38.115+08:00", b.occurredAt)
    }

    @Test
    fun `不同崩溃签名指纹不同`() {
        val segv = parse(segvEntry)[0]
        val abort = parse(abortEntry)[0]
        assertTrue(segv.fingerprint != abort.fingerprint)
    }

    @Test
    fun `帧数上限 40`() {
        val frames = (0 until 60).joinToString("\n") { i ->
            "      #%02d pc 0000000000%06x  /apex/com.android.art/lib64/libart.so (frame$i+$i)".format(i, i)
        }
        val text = segvEntry
            .substringBefore("backtrace:") +
            "60 total frames\nbacktrace:\n" + frames + "\n\n========================================\n"
        val c = parse(text)[0]
        assertEquals(NativeCrashCollector.MAX_FRAMES, c.frames.size)
    }

    @Test
    fun `无法识别的文本返回空列表而不是抛异常`() {
        assertTrue(parse("").isEmpty())
        assertTrue(parse("不是 dropbox 内容\n随便几行").isEmpty())
        // 只有头部、没有 Process/信号：不猜，直接跳过
        assertTrue(parse("2026-10-30 01:48:38 data_app_native_crash (text, 1 bytes)\n").isEmpty())
    }

    @Test
    fun `时间戳归一`() {
        assertEquals(
            "2026-10-30T01:48:38.115+08:00",
            NativeCrashCollector.normalizeTimestamp("2026-10-30 01:48:38.115132882+0800"),
        )
        assertEquals(
            "2026-10-30T01:48:38+08:00",
            NativeCrashCollector.normalizeTimestamp("2026-10-30 01:48:38+08:00"),
        )
        assertEquals(
            "2026-10-30T01:48:38",
            NativeCrashCollector.normalizeTimestamp("2026-10-30 01:48:38"),
        )
        // 认不出来就原样返回，不猜
        assertEquals("怪格式", NativeCrashCollector.normalizeTimestamp("怪格式"))
        assertEquals("", NativeCrashCollector.normalizeTimestamp("  "))
    }

    @Test
    fun `文件名时间片可排序且去重`() {
        assertEquals("20261030-014838-115", NativeCrashCollector.compactStamp("2026-10-30T01:48:38.115+08:00"))
        assertEquals("20261030-014838", NativeCrashCollector.compactStamp("2026-10-30T01:48:38+08:00"))
        assertEquals("", NativeCrashCollector.compactStamp(""))
    }

    @Test
    fun `文件名时间片抽取用于去重`() {
        assertEquals(
            "20261030-014838-115",
            NativeCrashCollector.stampOf("native-20261030-014838-115-abcdef12.json"),
        )
        assertEquals(
            "20261030-014838",
            NativeCrashCollector.stampOf("native-20261030-014838-abcdef12.json"),
        )
        assertNull(NativeCrashCollector.stampOf("native-bad.json"))
        assertNull(NativeCrashCollector.stampOf("other.json"))
    }

    @Test
    fun `本地 JSON 只上报服务端认识的字段且裁掉长度`() {
        val crash = parse(segvEntry)[0]
        val local = crash.toLocalJson()
        val localKeys = (Json.parseToJsonElement(local) as JsonObject).keys
        // 本地诊断字段在，但不应出现在上报 payload 里
        assertTrue(localKeys.contains("abort_message"))
        assertTrue(localKeys.contains("captured_at"))

        val payload = NativeCrashCollector.uploadPayload(local)
        assertNotNull(payload)
        val obj = Json.parseToJsonElement(payload!!) as JsonObject
        // 服务端 schema 字段齐全
        listOf(
            "artifact", "version", "build_type", "platform", "thread", "signal",
            "fault_addr", "code", "cause", "uptime_sec", "frames", "fingerprint", "occurred_at",
        ).forEach { assertTrue("缺字段 $it", obj.containsKey(it)) }
        // 本地字段不许漏出去（PB 会因未知字段 400）
        listOf("abort_message", "captured_at", "raw_bytes", "version_name", "signal_number", "process_runtime_ms")
            .forEach { assertTrue("不该上报 $it", !obj.containsKey(it)) }
        assertEquals("com.KAI.ai", (obj["artifact"] as JsonPrimitive).content)
        assertEquals(526, (obj["uptime_sec"] as JsonPrimitive).content.toInt())
        val frames = obj["frames"] as JsonArray
        assertTrue(frames.isNotEmpty())
        // 帧已裁掉 BuildId（服务端 frames 有 24KB 上限）
        assertTrue(frames.none { it.toString().contains("BuildId") })
    }

    @Test
    fun `坏 JSON 或缺必需字段不产生上报 payload`() {
        assertNull(NativeCrashCollector.uploadPayload("not json"))
        assertNull(NativeCrashCollector.uploadPayload("{}"))
        // 缺 fingerprint/occurred_at：宁可不上报也不送半条
        val partial = """{"artifact":"com.KAI.ai","version":"0.1.136(137)","signal":"SIGSEGV"}"""
        assertNull(NativeCrashCollector.uploadPayload(partial))
    }
}
