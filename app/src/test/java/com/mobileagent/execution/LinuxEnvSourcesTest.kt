package com.mobileagent.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 下载源清单的纪律回归：
 * 每个构件必须有 64 位十六进制 SHA256、体积合理、地址在 host 白名单内 ——
 * 这些是供应链防线（下载后强校验），改动这里必须同时更新哈希，不允许悄悄放行。
 */
class LinuxEnvSourcesTest {

    @Test
    fun `every artifact pins a sha256 and sane size`() {
        LinuxEnvSources.ALL.forEach { art ->
            assertEquals("${art.id} 的 sha256 必须是 64 位十六进制", 64, art.sha256.length)
            assertTrue("${art.id} 的 sha256 必须是十六进制", art.sha256.all { it in "0123456789abcdef" })
            assertTrue("${art.id} 体积应 > 0", art.sizeBytes > 0)
            assertTrue("${art.id} 至少有一个下载源", art.urls.isNotEmpty())
        }
    }

    @Test
    fun `all urls pass the host allowlist`() {
        LinuxEnvSources.ALL.flatMap { it.urls }.forEach { url ->
            assertTrue("URL 必须在白名单内：$url", LinuxEnvSources.urlAllowed(url))
        }
    }

    @Test
    fun `host allowlist rejects unknown and private hosts`() {
        assertFalse(LinuxEnvSources.urlAllowed("https://evil.example.com/x.tar.gz"))
        assertFalse(LinuxEnvSources.urlAllowed("http://127.0.0.1/x"))
        assertFalse(LinuxEnvSources.urlAllowed("http://192.168.1.2/x"))
        assertFalse(LinuxEnvSources.urlAllowed("ftp://mirrors.tuna.tsinghua.edu.cn/x"))
    }

    @Test
    fun `rootfs lands as-is without stripping`() {
        assertEquals(2, LinuxEnvSources.ALL.size) // proot 已改为随包 native 库，下载清单只剩 ABI rootfs
        LinuxEnvSources.ALL.forEach { assertEquals(0, it.stripComponents) }
    }

    @Test
    fun `rootfs URLs match pinned mirror pairs for both ABIs`() {
        val expected = mapOf(
            LinuxEnv.Abi.ARM64.androidName to "ubuntu-base-24.04.5-base-arm64.tar.gz",
            LinuxEnv.Abi.X86_64.androidName to "ubuntu-base-24.04.5-base-amd64.tar.gz",
        )
        expected.forEach { (abi, filename) ->
            val artifact = LinuxEnvSources.rootfsForAbi(abi)
            requireNotNull(artifact)
            assertEquals(2, artifact.urls.size)
            assertTrue(artifact.urls[0].contains("mirrors.tuna.tsinghua.edu.cn"))
            assertTrue(artifact.urls[1].contains("cdimage.ubuntu.com"))
            assertTrue("两个源必须指向同一个 $abi 文件", artifact.urls.all { it.endsWith(filename) })
        }
    }

    @Test
    fun `unsupported ABI has no Linux rootfs`() {
        assertEquals(null, LinuxEnvSources.rootfsForAbi("armeabi-v7a"))
        assertEquals(null, LinuxEnvSources.rootfsForAbi("x86"))
    }
}
