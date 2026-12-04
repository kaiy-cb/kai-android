package com.mobileagent.ui.auth

import android.annotation.SuppressLint
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * Cloudflare Turnstile 人机校验组件（自建后端开启注册防刷时使用）。
 *
 * 实现方式：内嵌 WebView 加载官方 JS 挑战页（不引第三方 SDK）。
 * - 页面基础 URL 使用构建期注入的后端地址（Turnstile 站点白名单必须包含该域，
 *   WebView 的 origin 才能匹配通过校验）；未配置后端时组件不会出现；
 * - 令牌通过 JS 桥回传（[onToken]）；加载失败/超时回调空串（调用方决定是否放行——
 *   服务端开关没开时令牌可为空，开了则注册接口会明确报 turnstile_required）。
 *
 * 安全注记：WebView 只加载我们构造的静态 HTML 与 challenges.cloudflare.com 的官方脚本，
 * 不加载任何用户输入内容；JS 桥只暴露一个只写方法。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun TurnstileWidget(
    siteKey: String,
    onToken: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestOnToken = rememberUpdatedState(onToken)

    val html = remember(siteKey) { turnstileHtml(siteKey) }

    AndroidView(
        modifier = modifier
            .fillMaxWidth()
            .height(80.dp),
        factory = { context ->
            WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        // 页面加载完成即渲染挑战（页面脚本自带）
                    }
                }
                addJavascriptInterface(
                    object {
                        @JavascriptInterface
                        fun onToken(token: String?) {
                            latestOnToken.value(token.orEmpty())
                        }
                    },
                    "KaiTurnstile",
                )
                // origin 必须是组件后台配置的站点域（与构建期注入的后端地址一致）
                val origin = com.mobileagent.data.remote.KaiServerConfig.configuredBaseUrl
                    .ifBlank { "https://example.invalid" }
                loadDataWithBaseURL(origin.trimEnd('/') + "/", html, "text/html", "utf-8", null)
            }
        },
        update = { /* siteKey 变化不重建（登录页生命周期内固定） */ },
    )
}

/** 挑战页 HTML：managed 模式（多数情况无感通过，风险高时显示勾选框）。 */
private fun turnstileHtml(siteKey: String): String = """
<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1" />
<script src="https://challenges.cloudflare.com/turnstile/v0/api.js?onload=onTurnstileLoad" async defer></script>
<style>
  body { margin: 0; display: flex; justify-content: center; align-items: center; background: transparent; }
</style>
</head>
<body>
<div id="widget"></div>
<script>
  function onTurnstileLoad() {
    try {
      turnstile.render('#widget', {
        sitekey: '$siteKey',
        callback: function (token) { KaiTurnstile.onToken(token); },
        'error-callback': function () { KaiTurnstile.onToken(''); },
        'expired-callback': function () { KaiTurnstile.onToken(''); },
        'timeout-callback': function () { KaiTurnstile.onToken(''); },
        theme: 'light',
        language: 'zh-cn',
      });
    } catch (e) {
      KaiTurnstile.onToken('');
    }
  }
</script>
</body>
</html>
""".trimIndent()
