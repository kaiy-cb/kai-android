package com.mobileagent.execution

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/**
 * 启动 / 列举已安装应用：只用到 PackageManager，
 * **既不需要无障碍、也不需要 root**（原本混在 AccessibilityExecutor 里，容易让人误以为要开无障碍）。
 */
object AppLauncher {

    fun listApps(context: Context, query: String?): String {
        val apps = queryLauncherApps(context)
        val filtered = if (query.isNullOrBlank()) {
            apps
        } else {
            apps.filter { it.first.contains(query, ignoreCase = true) || it.second.contains(query, ignoreCase = true) }
        }
        if (filtered.isEmpty()) return "未找到匹配「$query」的应用"
        val shown = filtered.take(80)
        return buildString {
            append("共 ${filtered.size} 个可启动应用：\n")
            shown.forEach { append("- ").append(it.first).append("（").append(it.second).append("）\n") }
            if (filtered.size > shown.size) append("……仅显示前 ${shown.size} 个")
        }.trimEnd()
    }

    fun openApp(context: Context, query: String): String {
        if (query.isBlank()) return "请提供应用名称或包名"
        val apps = queryLauncherApps(context)
        val q = query.trim()
        val target = apps.firstOrNull { it.second.equals(q, ignoreCase = true) }
            ?: apps.firstOrNull { it.first.equals(q, ignoreCase = true) }
            ?: apps.filter { it.first.contains(q, ignoreCase = true) }.singleOrNull()
            ?: apps.filter { it.second.contains(q, ignoreCase = true) }.singleOrNull()
        if (target == null) {
            val candidates = apps.filter {
                it.first.contains(q, ignoreCase = true) || it.second.contains(q, ignoreCase = true)
            }.take(8)
            return if (candidates.isEmpty()) {
                "未找到名为「$query」的应用。可用 list_apps 查看已安装应用。"
            } else {
                "「$query」匹配到多个应用，请改用其中一个准确名称：\n" +
                    candidates.joinToString("\n") { "- ${it.first}（${it.second}）" }
            }
        }
        val launchIntent = context.packageManager.getLaunchIntentForPackage(target.second)
            ?: return "应用「${target.first}」没有可启动的入口"
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(launchIntent)
            "已启动「${target.first}」（${target.second}）"
        } catch (t: Throwable) {
            "启动失败：${t.message}"
        }
    }

    /**
     * 深度链接直达（P0-4）：用 URI scheme 一步跳到目标页（如 taobao://、weixin://、tmall://）。
     * 比 GUI 导航（启动 App→搜索→点击→等待）快数倍，点击序列少也更不易触发风控。
     */
    fun openDeepLink(context: Context, uri: String): String {
        if (uri.isBlank()) return "请提供 deep link URI"
        val intent = runCatching { Intent(Intent.ACTION_VIEW, android.net.Uri.parse(uri.trim())) }
            .getOrNull() ?: return "URI 无法解析：$uri"
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            "已通过深度链接打开：$uri"
        } catch (t: Throwable) {
            val cannot = t is android.content.ActivityNotFoundException
            if (cannot) {
                "没有 App 声明能打开 $uri（scheme 可能不对或目标 App 没装）。"
            } else {
                "深度链接启动失败：${t.message}"
            }
        }
    }

    private fun queryLauncherApps(context: Context): List<Pair<String, String>> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        return resolved.asSequence()
            .mapNotNull { it.activityInfo?.applicationInfo }
            .distinctBy { it.packageName }
            .map { pm.getApplicationLabel(it).toString() to it.packageName }
            .sortedBy { it.first }
            .toList()
    }
}
