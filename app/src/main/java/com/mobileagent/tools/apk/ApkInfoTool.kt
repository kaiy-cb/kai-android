package com.mobileagent.tools.apk

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import com.mobileagent.data.repo.CloudPackStore
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.bool
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.zip.ZipFile
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** 云端术语正文（APK 判定/证书解释）：断网/未登录时用极短中性兜底。 */
private fun apkTermText(key: String, fallback: String): String =
    CloudPackStore.text(key) ?: fallback

/**
 * 自己拆包：给一个包名或 APK 路径，把「这个包是什么」一次性说清楚。
 *
 * 为什么需要它（真机教训）：用户问「你的作者是谁」，Agent 答不出来，
 * 于是跑去 dump 屏幕、翻 MT 管理器的配置文件、还顺手开了一个内存修改器（agg）——
 * 花了十几步、几十秒，什么也没查到。其实它自己就能：pm path → 读签名证书（作者就在证书里）。
 */
@Singleton
class ApkInfoTool @Inject constructor(
    @ApplicationContext private val context: Context,
) : AgentTool {

    override val name = "apk_info"

    override val description = "读取 APK/已安装应用的基础信息（签名/DEX/条目）。"
    override val parameters = schemaObject(
        properties = mapOf(
            "target" to prop("string", ""),
            "entries" to prop("boolean", ""),
        ),
        required = listOf("target"),
    )

    override suspend fun execute(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val target = args.str("target")?.trim().orEmpty()
        if (target.isEmpty()) return@withContext ToolResult.error("缺少 target 参数")
        val file = runCatching { resolve(target) }.getOrElse { return@withContext ToolResult.error(it.message ?: "找不到 APK") }
        runCatching { describe(file, args.bool("entries") == true) }
            .fold({ ToolResult.ok(it) }, { ToolResult.error("解析失败：${it.message}") })
    }

    /** 包名 → 已安装 APK 路径；路径 → 原样；self → 自己。 */
    private fun resolve(target: String): File {
        if (target.equals("self", ignoreCase = true) || target == context.packageName) {
            val path = context.applicationInfo?.sourceDir ?: error("拿不到自己的 APK 路径")
            return File(path)
        }
        if (target.endsWith(".apk", ignoreCase = true)) {
            val f = File(target)
            if (!f.isFile) error("文件不存在：$target")
            if (!f.canRead()) error("读不了 $target —— 用 run_shell 先「su -c cp <路径> /data/local/tmp/x.apk」再传这里")
            return f
        }
        val info = runCatching { context.packageManager.getPackageInfo(target, 0) }
            .getOrElse { error("没有这个包，也不是可读的 APK 路径：$target") }
        val src = info.applicationInfo?.sourceDir ?: error("$target 没有 sourceDir")
        val f = File(src)
        if (!f.canRead()) error("读不了 $src —— 用 run_shell 先「su -c cp $src /data/local/tmp/x.apk」再传这里")
        return f
    }

    private fun describe(file: File, withEntries: Boolean): String {
        val pm = context.packageManager
        val flags = PackageManager.GET_PERMISSIONS or PackageManager.GET_ACTIVITIES or
            PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS or PackageManager.GET_PROVIDERS or
            PackageManager.GET_META_DATA or
            (if (android.os.Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES)
        val info = pm.getPackageArchiveInfo(file.absolutePath, flags)
            ?: error("系统解析不了这个 APK（可能不是有效 APK）")
        info.applicationInfo?.let {
            it.sourceDir = file.absolutePath
            it.publicSourceDir = file.absolutePath
        }
        val app = info.applicationInfo
        val sb = StringBuilder()
        sb.appendLine("APK: ${file.absolutePath}")
        sb.appendLine("大小: ${ApkInspect.human(file.length())}")
        sb.appendLine()
        sb.appendLine("应用名: ${app?.let { runCatching { pm.getApplicationLabel(it).toString() }.getOrNull() } ?: "(未知)"}")
        sb.appendLine("包名: ${info.packageName}")
        sb.appendLine("版本: ${info.versionName ?: "?"}（versionCode=${if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()}）")
        sb.appendLine("最低/目标 SDK: ${app?.minSdkVersion ?: "?"} / ${app?.targetSdkVersion ?: "?"}")
        // archive 解析拿不到 android:debuggable（AGP 的标记不在 archive 的 ApplicationInfo 里），
        // 所以：目标是已安装的包时用系统里的 PackageInfo 判断；是裸 APK 文件时说明这是未知。
        val installedFlags = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(info.packageName, 0).applicationInfo?.flags
        }.getOrNull()
        val dbg = when {
            installedFlags != null -> (installedFlags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
            else -> null
        }
        sb.appendLine(
            "debuggable: " + when (dbg) {
                true -> apkTermText("apk.terms.debug_true", "true（调试签名/可调试包）")
                false -> apkTermText("apk.terms.debug_false", "false（发布包）")
                null -> apkTermText("apk.terms.debug_unknown", "未知（裸 APK 读不到该标记）")
            },
        )
        app?.let {
            sb.appendLine("加固/完整性线索: allowBackup=${(it.flags and ApplicationInfo.FLAG_ALLOW_BACKUP) != 0}；" +
                "多 dex 分片=${it.splitSourceDirs?.size ?: 0} 个 split")
        }
        val perms = info.requestedPermissions ?: emptyArray()
        sb.appendLine("权限（${perms.size}）: " + perms.take(20).joinToString("、") + if (perms.size > 20) " …" else "")
        sb.appendLine(
            "组件: Activity ${info.activities?.size ?: 0} / Service ${info.services?.size ?: 0} / " +
                "Receiver ${info.receivers?.size ?: 0} / Provider ${info.providers?.size ?: 0}",
        )
        sb.appendLine()
        sb.appendLine("签名证书：")
        sb.append(signingLines(info))
        sb.appendLine()
        zipSummary(file, withEntries, sb)
        return sb.toString().trimEnd()
    }

    private fun signingLines(info: android.content.pm.PackageInfo): String {
        // API 28+ 用 signingInfo；之前的版本只有 signatures。两者都是 Signature，要转成 X509 证书才看得到主题。
        val raw: Array<out android.content.pm.Signature> = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                val si = info.signingInfo ?: return "  （没有签名信息）\n"
                (si.apkContentsSigners ?: si.signingCertificateHistory) ?: return "  （没有签名信息）\n"
            } else {
                @Suppress("DEPRECATION")
                info.signatures ?: return "  （没有签名信息）\n"
            }
        }.getOrElse { return "  （读取签名失败：${it.message}）\n" }
        val certs = raw.mapNotNull { sig ->
            runCatching {
                java.security.cert.CertificateFactory.getInstance("X.509")
                    .generateCertificate(java.io.ByteArrayInputStream(sig.toByteArray())) as X509Certificate
            }.getOrNull()
        }
        if (certs.isEmpty()) return "  （没有签名信息）\n"
        val sb = StringBuilder()
        certs.forEach { c ->
            val sha = MessageDigest.getInstance("SHA-256").digest(c.encoded)
            sb.appendLine("  - 主题: ${c.subjectX500Principal.name}")
            sb.appendLine("    签发者: ${c.issuerX500Principal.name}")
            sb.appendLine("    SHA-256: ${ApkInspect.hex(sha)}")
            sb.appendLine("    有效期: ${c.notBefore} → ${c.notAfter}")
        }
        sb.appendLine("  " + apkTermText("apk.terms.cert_hint", "（证书主体即开发者/发行方）"))
        return sb.toString()
    }

    private fun zipSummary(file: File, withEntries: Boolean, sb: StringBuilder) {
        ZipFile(file).use { zip ->
            val entries = zip.entries().toList()
            var total = 0L
            val byTop = LinkedHashMap<String, Long>()
            var dexTotal = 0L
            val dexLines = ArrayList<String>()
            for (e in entries) {
                val size = e.size.coerceAtLeast(0)
                total += size
                val top = ApkInspect.topLevel(e.name)
                byTop[top] = (byTop[top] ?: 0L) + size
                if (e.name.matches(Regex("classes\\d*\\.dex"))) {
                    dexTotal += size
                    val header = ByteArray(112)
                    val read = zip.getInputStream(e).use { it.read(header) }
                    val dex = if (read >= 112) ApkInspect.parseDexHeader(header) else null
                    dexLines += if (dex != null) {
                        "  - ${e.name}：${ApkInspect.human(size)}，类 ${dex.classDefs}、方法 ${dex.methodIds}、字段 ${dex.fieldIds}、字符串 ${dex.stringIds}（dex ${dex.version}）"
                    } else {
                        "  - ${e.name}：${ApkInspect.human(size)}（头部读不出来）"
                    }
                }
            }
            sb.appendLine("压缩包: ${entries.size} 个条目，解压后 ${ApkInspect.human(total)}")
            sb.appendLine("DEX（${dexLines.size} 个，合计 ${ApkInspect.human(dexTotal)}）：")
            dexLines.take(12).forEach { sb.appendLine(it) }
            if (dexLines.size > 12) sb.appendLine("  …还有 ${dexLines.size - 12} 个")
            sb.appendLine("占比最大的目录: " + byTop.entries.sortedByDescending { it.value }.take(6)
                .joinToString("、") { "${it.key} ${ApkInspect.human(it.value)}" })
            if (withEntries) {
                sb.appendLine("条目（前 60）:")
                entries.take(60).forEach { sb.appendLine("  ${ApkInspect.human(it.size.coerceAtLeast(0))}\t${it.name}") }
                if (entries.size > 60) sb.appendLine("  …共 ${entries.size} 条")
            }
        }
    }
}
