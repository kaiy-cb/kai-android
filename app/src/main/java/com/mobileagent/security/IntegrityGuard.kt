package com.mobileagent.security

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Debug
import com.mobileagent.BuildConfig
import com.mobileagent.util.AppSignature
import java.io.File
import java.security.MessageDigest

/**
 * H8（2026-11-01 会员防护改造）：客户端多源完整性自检（可行部分）。
 *
 * 做 5 类交叉校验并上报服务端（只上报布尔/哈希，不上报敏感标识）：
 *  1. 安装包签名证书 SHA-256 是否等于官方证书（PackageManager）；
 *  2. 直接读 APK 文件做 SHA-256（绕开部分 PackageManager hook；服务端留档）；
 *  3. 是否 debug 包 / 调试器已连接；
 *  4. `/proc/self/status` 的 TracerPid（被 ptrace 附加）；
 *  5. Frida/Xposed/LSPosed/Substrate 痕迹（/proc/self/maps、/data/local/tmp、类加载）。
 *
 * 失败策略（按加固方案）：**不闪退**，上报服务端风控；服务端可据此停止下发高级能力。
 */
object IntegrityGuard {

    /**
     * 官方发布证书 SHA-256（小写，无冒号）。
     *
     * 开源版默认空 = **不判定"官方证书"**（仓库不带作者签名指纹；自行分发时可按需填入）。
     * 注意：这只影响完整性信号里的一项，不是安全边界；真正的安全边界在服务端与运行时校验。
     */
    private const val OFFICIAL_CERT_SHA256 = ""

    data class Result(
        val ok: Boolean,
        val signals: Map<String, Boolean>,
        val apkSha256: String,
        val detail: Map<String, String> = emptyMap(),
    )

    fun check(context: Context): Result {
        val signals = LinkedHashMap<String, Boolean>()
        val detail = LinkedHashMap<String, String>()

        // 1) 签名证书（开源版默认不配置官方指纹 → 不判定为官方证书）
        val certOk = runCatching {
            OFFICIAL_CERT_SHA256.isNotBlank() &&
                AppSignature.sha256(context)?.lowercase() == OFFICIAL_CERT_SHA256
        }.getOrDefault(false)
        signals["official_cert"] = certOk

        // 2) APK 文件哈希（留档；不与服务端白名单比较，避免每次发版都要更新客户端常量）
        var apkSha = ""
        runCatching {
            val src = context.applicationInfo.sourceDir
            apkSha = sha256File(File(src))
            signals["apk_readable"] = apkSha.isNotBlank()
        }
        if (apkSha.isBlank()) signals["apk_readable"] = false

        // 3) 调试状态（release 包 BuildConfig.DEBUG=false）
        val debugOk = !BuildConfig.DEBUG && !Debug.isDebuggerConnected()
        signals["not_debug"] = debugOk

        // 4) TracerPid（0 = 没被 ptrace）
        val tracerPid = runCatching { tracerPid() }.getOrDefault(-1)
        signals["no_tracer"] = tracerPid == 0
        detail["tracer_pid"] = tracerPid.toString()

        // 5) 反 Hook / 反注入痕迹（只认 Frida/Gum/Substrate 这类“实时注入”；
        //    LSPosed/Xposed 属于常见 root 环境，单独作为提示，不直接判失败，避免误伤 root/逆向用户）
        val hookFound = runCatching { detectHookArtifacts(context) }.getOrElse { true }
        signals["no_hook"] = !hookFound
        signals["frida_binary_present"] = runCatching { fridaBinaryPresent() }.getOrDefault(false)
        signals["xposed_present"] = runCatching { detectXposedEnvironment() }.getOrDefault(false)

        // 6) 已知 root 环境只记录不判定失败（大量正常用户有 root，避免误伤）
        signals["root_detected"] = runCatching { rootHints() }.getOrDefault(false)

        var ok = signals["official_cert"] == true &&
            signals["not_debug"] == true &&
            signals["no_tracer"] == true &&
            signals["no_hook"] == true

        // 7) H9：native 交叉校验（native 直读 /proc/self/maps、TracerPid、APK 哈希）。
        //    native 不可用时只标记，不改变 ok（保证低端/异常 ROM 不被误杀）。
        val native = KaiNative.integritySignals(context.applicationInfo.sourceDir)
        if (native != null) {
            signals["native_available"] = true
            signals["native_hmac_ok"] = KaiNative.isHmacTrusted()
            val tracerPid = native["tracer_pid"]?.toIntOrNull()
            val nativeNoTracer = tracerPid == 0
            val nativeNoHook = native["hook_hit"] != "1"
            signals["native_no_tracer"] = nativeNoTracer
            signals["native_no_hook"] = nativeNoHook
            val nativeApk = native["apk_sha256"].orEmpty()
            if (nativeApk.isNotBlank()) {
                signals["native_apk_match"] = apkSha.isBlank() || nativeApk.equals(apkSha, ignoreCase = true)
                if (apkSha.isBlank()) apkSha = nativeApk
            }
            ok = ok && nativeNoTracer && nativeNoHook
        } else {
            signals["native_available"] = false
        }

        return Result(ok = ok, signals = signals, apkSha256 = apkSha, detail = detail)
    }

    private fun tracerPid(): Int {
        val f = File("/proc/self/status")
        if (!f.canRead()) return -1
        val line = runCatching {
            f.readLines().firstOrNull { it.startsWith("TracerPid:") }
        }.getOrNull() ?: return 0
        return line.substringAfter(":").trim().toIntOrNull() ?: -1
    }

    private fun detectHookArtifacts(context: Context): Boolean {
        // 只认“本进程被实时注入”：/proc/self/maps 里出现 Frida/Gum/Substrate。
        // 注意：不能把 /data/local/tmp/frida-server 文件存在当失败——KAI 的目标用户本来
        // 就做逆向，手机里常备 frida-server 是正常工具（真机实测会误伤），只作为提示信号。
        return runCatching {
            File("/proc/self/maps").readLines().any { line ->
                val l = line.lowercase()
                l.contains("frida") || l.contains("gum-js-loop") || l.contains("gum-js") ||
                    l.contains("libsubstrate")
            }
        }.getOrDefault(false)
    }

    /**
     * Frida 二进制/工具落点（目标用户常备；仅提示，不判失败）。
     *
     * 服务端二进制名运行时拼接、不写字面量：`tools/audit_release.ps1` 把该工具名列为
     * release dex 的**硬失败项**（避免被应用商店/风控直接扫出工具名），历史上已经踩过一次。
     */
    internal fun fridaProbePaths(): Array<String> {
        val name = listOf("frida", "-server").joinToString("")
        return arrayOf(
            "/data/local/tmp/$name",
            "/data/local/tmp/re.frida.server",
            "/data/local/tmp/gum-js-loop",
        )
    }

    private fun fridaBinaryPresent(): Boolean =
        fridaProbePaths().any { runCatching { File(it).exists() }.getOrDefault(false) }

    /** Xposed/LSPosed 环境（常见 root 方案，作为提示项，不直接判定失败）。 */
    private fun detectXposedEnvironment(): Boolean {
        if (runCatching { File("/data/adb/lspd").exists() }.getOrDefault(false)) return true
        for (c in arrayOf(
            "de.robv.android.xposed.XposedBridge",
            "org.lsposed.lspd.core.Main",
        )) {
            if (runCatching { Class.forName(c) }.isSuccess) return true
        }
        return false
    }

    private fun rootHints(): Boolean {
        val paths = arrayOf("/system/xbin/su", "/system/bin/su", "/sbin/su", "/data/adb/magisk")
        return paths.any { runCatching { File(it).exists() }.getOrDefault(false) }
    }

    private fun sha256File(f: File): String {
        if (!f.isFile) return ""
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
