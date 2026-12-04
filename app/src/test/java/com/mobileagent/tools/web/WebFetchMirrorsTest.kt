package com.mobileagent.tools.web

import com.mobileagent.data.repo.AgentPack
import com.mobileagent.data.repo.CloudPackStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * web_fetch 的换源规则（用户要求：别在一个链接上死磕；官方优先，失败换国内镜像/等价域名）。
 * 纯函数测试，不碰网络。镜像前缀列表 2026-10-28 起由云端内容包下发（断网用极短兜底）。
 */
class WebFetchMirrorsTest {

    @After
    fun tearDown() {
        CloudPackStore.clear()
    }

    @Test
    fun `cloud mirror list replaces the local fallback`() {
        CloudPackStore.install(
            AgentPack(
                version = 1,
                texts = mapOf("web.mirrors" to "https://mirror-a.example/\nhttps://mirror-b.example/"),
            ),
        )
        val mirrors = fetchMirrorCandidates("https://github.com/user/repo/releases/tag/v1")
        assertTrue("云端镜像前缀要生效", mirrors.any { it.startsWith("https://mirror-a.example/") })
        assertTrue(mirrors.any { it.startsWith("https://mirror-b.example/") })
        assertFalse("云端给了列表就不该再用本地兜底", mirrors.any { it.contains("ghproxy.net") })
    }

    @Test
    fun `empty cloud text falls back to one mirror`() {
        CloudPackStore.clear()
        val mirrors = fetchMirrorCandidates("https://github.com/user/repo")
        assertTrue("离线至少保留一条兜底镜像", mirrors.any { it.startsWith("https://ghproxy.net/") })
    }

    @Test
    fun androidDocsMapToGoogleCn() {
        val mirrors = fetchMirrorCandidates(
            "https://developer.android.com/google/play/requirements/target-sdk?hl=en",
        )
        assertEquals(
            "https://developer.android.google.cn/google/play/requirements/target-sdk?hl=en",
            mirrors.first(),
        )
    }

    @Test
    fun supportAndSourceMirrors() {
        assertTrue(
            fetchMirrorCandidates("https://support.google.com/googleplay/android-developer/answer/11926878")
                .first().startsWith("https://support.google.cn/"),
        )
        assertTrue(
            fetchMirrorCandidates("https://source.android.com/docs/setup")
                .first().startsWith("https://source.android.google.cn/docs/setup"),
        )
    }

    @Test
    fun rawGithubUsesJsdelivrAndProxy() {
        val mirrors = fetchMirrorCandidates("https://raw.githubusercontent.com/user/repo/main/a.txt")
        assertTrue(mirrors.any { it.startsWith("https://cdn.jsdelivr.net/gh/user/repo@main/a.txt") })
        assertTrue(mirrors.any { it.contains("ghproxy.net") })
    }

    @Test
    fun normalSiteGetsJinaFallbackOnly() {
        assertEquals(
            listOf("https://r.jina.ai/https://example.com/a?b=1"),
            fetchMirrorCandidates("https://example.com/a?b=1"),
        )
    }

    @Test
    fun jinaItselfIsNotNested() {
        val mirrors = fetchMirrorCandidates("https://r.jina.ai/https://example.com")
        assertTrue(mirrors.none { it.startsWith("https://r.jina.ai/https://r.jina.ai") })
    }

    @Test
    fun invalidUrlYieldsNoMirrors() {
        assertTrue(fetchMirrorCandidates("not a url").isEmpty())
    }
}
