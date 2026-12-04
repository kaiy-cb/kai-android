package com.mobileagent.ui.chat

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContract

/**
 * 文件选择：走 ACTION_GET_CONTENT，让**第三方文件管理器**（MT 管理器、X-plore 等）也能接。
 *
 * 2026-11-18 用户需求：不要走系统 DocumentsUI，要能跳 MT 管理器选文件。
 * 为什么不用官方 [androidx.activity.result.contract.ActivityResultContracts.GetMultipleContents]：
 * 它给 intent 强加 [Intent.CATEGORY_OPENABLE]，而 MT 管理器等第三方的 GET_CONTENT
 * 过滤器没声明这个 category——加了就匹配不到，chooser 里根本不出现。
 *
 * 为什么不用 OpenMultipleDocuments（旧实现）：ACTION_OPEN_DOCUMENT 只有系统
 * DocumentsUI 响应，第三方文件管理器一律不出现。
 *
 * 多选：带 [Intent.EXTRA_ALLOW_MULTIPLE]（支持的应用会给 ClipData）；
 * 不支持多选的应用只回单个 data——两种都解析。返回的 Uri 可能是 content:// 或
 * file://（MT 常给 file://），读取方用 ContentResolver.openInputStream（两种都支持）。
 */
class ThirdPartyFilePickContract : ActivityResultContract<String, List<Uri>>() {

    override fun createIntent(context: Context, input: String): Intent {
        val base = Intent(Intent.ACTION_GET_CONTENT)
            .setType(input)
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // Android 11+ 会把裸的 GET_CONTENT 自动路由到系统 DocumentsUI（不弹选择框，
        // 第三方根本没机会出现——模拟器实测）。包一层 createChooser 强制弹出
        // 「用哪个应用选文件」列表：系统文件选择器、MT 管理器、X-plore 全都列出来。
        return Intent.createChooser(base, "选择文件")
    }

    override fun parseResult(resultCode: Int, intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val single = intent.data
        val clip = intent.clipData
        if (clip == null) return listOfNotNull(single)
        val uris = ArrayList<Uri>(clip.itemCount + (if (single != null) 1 else 0))
        single?.let { uris.add(it) }
        for (i in 0 until clip.itemCount) {
            clip.getItemAt(i).uri?.let { uris.add(it) }
        }
        return uris.distinct()
    }
}
