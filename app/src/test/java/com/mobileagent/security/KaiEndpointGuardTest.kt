package com.mobileagent.security

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 开源版地址校验回归：
 * - 默认构建（未注入 -PkaiServerBase）时，任何 KAI 接口地址都不合法、pinner 为空；
 * - 纯规则覆盖 host 一致 / https / 端口 / userinfo；
 * - 只拦后端接口，BYOK 的模型供应商与网页地址原样放行；
 * - 接线（AppModule / Manifest / native）在位，且仓库源码不内置私有域名。
 */
class KaiEndpointGuardTest {

    @Test
    fun `未配置后端时任何 KAI 地址都不合法`() {
        assertTrue(KaiEndpointGuard.OFFICIAL_HOST.isBlank())
        assertFalse(KaiEndpointGuard.isValidKaiUrl("https://api.example.com/api/kai/me".toHttpUrl()))
        assertFalse(KaiEndpointGuard.isValidKaiUrl("http://127.0.0.1:8090/api/kai/me".toHttpUrl()))
        assertTrue("默认不做证书固定", KaiEndpointGuard.pinner().pins.isEmpty())
    }

    @Test
    fun `地址规则：host 一致 + https + 允许端口 + 无 userinfo`() {
        val allowed = setOf(443)
        fun check(url: String) = KaiEndpointRules.isValidKaiUrl(
            isConfigured = true,
            configuredHost = "api.example.com",
            url = url.toHttpUrl(),
            allowedPorts = allowed,
        )

        assertTrue(check("https://api.example.com/api/kai/me"))
        assertFalse("明文拒绝", check("http://api.example.com/api/kai/me"))
        assertFalse("非白名单端口拒绝", check("https://api.example.com:8443/api/kai/me"))
        assertFalse("其他 host 拒绝", check("https://other.example.com/api/kai/me"))
        assertFalse("userinfo 拒绝", check("https://user:pass@api.example.com/api/kai/me"))
        // 本机调试地址允许 http（不影响真实后端）
        assertTrue(
            KaiEndpointRules.isValidKaiUrl(
                isConfigured = true,
                configuredHost = "127.0.0.1",
                url = "http://127.0.0.1:8090/api/kai/me".toHttpUrl(),
                allowedPorts = allowed,
            ),
        )
    }

    @Test
    fun `只拦后端接口，BYOK 主机原样放行`() {
        fun kai(url: String) = KaiEndpointRules.isKaiRequest("api.example.com", url.toHttpUrl())
        assertTrue(kai("https://api.example.com/anything"))
        assertTrue(kai("http://127.0.0.1:8081/api/kai/sync/pull"))
        assertTrue(kai("https://proxy.example/api/collections/users/auth-with-password"))
        assertFalse(kai("https://api.openai.com/v1/chat/completions"))
        assertFalse(kai("http://192.168.1.2:11434/v1/chat/completions"))
    }

    @Test
    fun `接线在位且源码不含私有域名`() {
        val appModule = read("app/src/main/java/com/mobileagent/di/AppModule.kt")
        assertTrue("AppModule 缺 pinner", appModule.contains("KaiEndpointGuard.pinner()"))
        assertTrue("AppModule 缺 interceptor", appModule.contains("KaiEndpointGuard.interceptor"))

        val manifest = read("app/src/main/AndroidManifest.xml")
        assertTrue(
            "Manifest 缺 networkSecurityConfig",
            manifest.contains("android:networkSecurityConfig=\"@xml/network_security_config\""),
        )

        val kotlinNative = read("app/src/main/java/com/mobileagent/security/KaiNative.kt")
        assertTrue("KaiNative 缺 nativeValidateKaiEndpoint", kotlinNative.contains("nativeValidateKaiEndpoint"))

        val cpp = read("app/src/main/cpp/kai_guard.cpp")
        assertTrue("cpp 缺 nativeValidateKaiEndpoint", cpp.contains("nativeValidateKaiEndpoint"))
        // 仓库源码不得写死后端 URL/域名：native 层只做通用校验（https + host 非空 + 端口合法）
        assertFalse("cpp 不应写死 URL/域名", cpp.contains("https://") || cpp.contains(".top"))
    }

    private fun read(path: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile || File(dir, "settings.gradle").isFile) {
                val f = File(dir, path)
                if (f.isFile) return f.readText()
            }
            dir = dir.parentFile
        }
        error("找不到项目文件: " + path + " (cwd=" + System.getProperty("user.dir") + ")")
    }
}
