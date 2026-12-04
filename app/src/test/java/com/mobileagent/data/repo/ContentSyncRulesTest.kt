package com.mobileagent.data.repo

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/** 内容同步的纯逻辑：sha256（字节 / 流 / 文件三种入口口径一致）。 */
class ContentSyncRulesTest {

    @Test
    fun sha256MatchesKnownVector() {
        // "abc" 的 SHA-256 标准向量
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ContentSyncRules.sha256Hex("abc".toByteArray(Charsets.UTF_8)),
        )
    }

    @Test
    fun streamAndFileHashMatchByteHash() {
        val data = ByteArray(300_000) { (it % 251).toByte() } // 跨 64KB 缓冲区边界
        val expected = ContentSyncRules.sha256Hex(data)

        val tmp = File.createTempFile("kai_sync_test", ".bin")
        try {
            tmp.writeBytes(data)
            assertEquals(expected, ContentSyncRules.sha256HexOfFile(tmp))
            tmp.inputStream().use { assertEquals(expected, ContentSyncRules.sha256Hex(it)) }
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun emptyInputHashIsStable() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            ContentSyncRules.sha256Hex(ByteArray(0)),
        )
    }
}
