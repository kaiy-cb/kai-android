package com.mobileagent.tools.android

import android.content.Context
import com.mobileagent.cases.CaseEvidence
import com.mobileagent.cases.CaseStore
import com.mobileagent.data.repo.CloudPackStore
import com.mobileagent.data.repo.KaiHome
import com.mobileagent.execution.LinuxEnv
import com.mobileagent.execution.ShellExecutor
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.RunContextHolder
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.WorkspaceHolder
import com.mobileagent.tools.int
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.shell.ShellTools
import com.mobileagent.tools.str
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject

/** 云端构建排错正文（报错→原因→处理）：断网/未登录时用极短中性兜底，诊断分类本身仍留在本机。 */
private fun buildTroubleshootText(key: String, fallback: String): String =
    CloudPackStore.text(key) ?: fallback

/**
 * 手机端 Android 构建链（绕开 Gradle）：aapt2 编译/链接 → javac → d8 → zipalign → apksigner。
 *
 * 为什么不用 Gradle：aarch64 Linux 上 Gradle 会去拉 x86_64 的 aapt2，直接踩架构硬坑；
 * 手机端唯一稳定的路是**直接调用 build-tools 里的独立可执行文件**。
 *
 * 真机现实（审计 P0-3）：Google 官方 build-tools 的 linux 包只有 **x86_64** 的 aapt2/zipalign，
 * arm64 手机无法执行（`Exec format error`）。所以：
 * - setup 装完后用 `readelf` 校验 ELF 架构；
 * - 架构不匹配时自动复用设备上已有的 aarch64 aapt2（Termux / Debian 打包版 / /data/local/tmp 里
 *   自备的副本），写成 `$SDK_DIR/kai-aapt2` 包装脚本；
 * - zipalign 也同理（没有 aarch64 版本就明确跳过对齐，而不是 129ms 后莫名失败）；
 * - d8/apksigner 是 Java 启动脚本，可跨架构。
 * 依赖：内置 Linux + Android SDK build-tools/platform（mode=setup 可自动装）。
 */
object AndroidBuild {

    val SDK_DIR = "/root/android-sdk"

    /** build-tools 版本（sdkmanager 官方包只提供 x86_64 二进制）。 */
    const val BUILD_TOOLS_VERSION = "34.0.0"

    val BUILD_TOOLS_DIR: String = "$SDK_DIR/build-tools/$BUILD_TOOLS_VERSION"

    val ANDROID_JAR: String = "$SDK_DIR/platforms/android-34/android.jar"

    /** guest 里能直接访问的目录前缀（LinuxEnv 的 -b 绑定目录 + rootfs 自带目录）。 */
    private val GUEST_OK_PREFIXES = listOf("/sdcard", "/kai", "/data/local/tmp", "/tmp", "/root", "/home")

    /**
     * 宿主路径 → guest 可访问路径（审计 P0-2/P0-3）。
     *
     * `/storage/emulated/0/...` 在 guest 里不存在（真机 `ls /storage` → Permission denied），
     * 必须翻译成 `/sdcard/...`；翻译不出来返回 null，调用方应给出明确诊断而不是硬拼进脚本。
     */
    fun guestPath(path: String): String? {
        val p = path.trim()
        if (p.isEmpty()) return null
        ShellTools.toGuestPath(p)?.let { return it }
        val trimmed = p.trimEnd('/').ifEmpty { return null }
        return trimmed.takeIf { candidate ->
            GUEST_OK_PREFIXES.any { prefix -> candidate == prefix || candidate.startsWith("$prefix/") }
        }
    }

    /**
     * setup：先分条装依赖（unzip/wget/javac/zip/readelf 各自判断，审计 P0-3 的"JDK 写在 unzip
     * 短路分支里"bug），再装 cmdline-tools + build-tools + platform，最后做 ELF 架构校验。
     */
    fun setupScript(): List<String> = listOf(
        "export DEBIAN_FRONTEND=noninteractive",
        // ① 依赖分三条（实际五条）各自检查安装：以前 `command -v unzip || (... JDK)` 写法
        // 导致 unzip 已存在时 JDK 被跳过 —— 真机 setup 报 OK、build 时才 javac: not found。
        "command -v unzip >/dev/null || { apt-get update -qq && apt-get install -y -qq unzip; }",
        "command -v wget >/dev/null || { apt-get update -qq && apt-get install -y -qq wget; }",
        "command -v javac >/dev/null || { apt-get update -qq && apt-get install -y -qq openjdk-17-jdk-headless; }",
        "command -v zip >/dev/null || { apt-get update -qq && apt-get install -y -qq zip; }",
        "command -v readelf >/dev/null || { apt-get update -qq && apt-get install -y -qq binutils; }",
        "mkdir -p $SDK_DIR/cmdline-tools",
        "cd /tmp && rm -rf cmdline-tools.zip clt && " +
            "wget -q -O cmdline-tools.zip https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip && " +
            "unzip -q cmdline-tools.zip -d clt && " +
            "rm -rf $SDK_DIR/cmdline-tools/latest && mv clt/cmdline-tools $SDK_DIR/cmdline-tools/latest",
        "yes | $SDK_DIR/cmdline-tools/latest/bin/sdkmanager --sdk_root=$SDK_DIR --licenses >/dev/null 2>&1 || true",
        "$SDK_DIR/cmdline-tools/latest/bin/sdkmanager --sdk_root=$SDK_DIR " +
            "'build-tools;$BUILD_TOOLS_VERSION' 'platforms;android-34'",
        "ls $BUILD_TOOLS_DIR/aapt2 $BUILD_TOOLS_DIR/d8 $BUILD_TOOLS_DIR/apksigner $ANDROID_JAR",
    ) + archCheckScript().lines().filter { it.isNotBlank() }

    /**
     * 架构校验 + aarch64 替代（setup 的第二段，审计 P0-3）。
     *
     * 输出约定（人类/模型可读，也会被 check 复用）：
     * - `AAPT2_ARCH=ok` / `AAPT2_FALLBACK：...` / `AAPT2_UNAVAILABLE：...`（后者 exit 3）；
     * - `ZIPALIGN_ARCH=ok` / `ZIPALIGN_FALLBACK：...` / `ZIPALIGN_UNAVAILABLE：...`（build 时跳过对齐）。
     */
    internal fun archCheckScript(): String = """
        arch_ok() {
          m=${'$'}(readelf -h "${'$'}1" 2>/dev/null | awk -F: '/Machine:/ {print ${'$'}2}')
          case "${'$'}m" in
            *AArch64*|*ARM*) return 0 ;;
            *) echo "  架构不匹配: ${'$'}1 -> ${'$'}m" >&2; return 1 ;;
          esac
        }
        AAPT2=__BTDIR__/aapt2
        ZIPALIGN=__BTDIR__/zipalign
        rm -f __SDK__/kai-aapt2 __SDK__/kai-aapt2-missing __SDK__/kai-zipalign __SDK__/kai-zipalign-skip
        if arch_ok "${'$'}AAPT2"; then
          echo "AAPT2_ARCH=ok"
        else
          echo "AAPT2_ARCH_MISMATCH：官方 build-tools 的 aapt2 是 x86_64，本机 arm64 无法执行它。" >&2
          ALT=""
          for c in /usr/lib/android-sdk/build-tools/debian/aapt2 /usr/bin/aapt2 /data/local/tmp/aapt2 /data/data/com.termux/files/usr/bin/aapt2; do
            if [ -x "${'$'}c" ] && arch_ok "${'$'}c"; then ALT="${'$'}c"; break; fi
          done
          if [ -z "${'$'}ALT" ]; then
            for c in /usr/lib/android-sdk/build-tools/*/aapt2; do
              if [ -x "${'$'}c" ] && arch_ok "${'$'}c"; then ALT="${'$'}c"; break; fi
            done
          fi
          if [ -n "${'$'}ALT" ]; then
            echo "AAPT2_FALLBACK：复用设备已有的 aarch64 aapt2 -> ${'$'}ALT"
            printf '#!/bin/sh\nexec "%s" "$@"\n' "${'$'}ALT" > __SDK__/kai-aapt2
            chmod +x __SDK__/kai-aapt2
          else
            echo "AAPT2_UNAVAILABLE：没有找到可执行的 aarch64 aapt2。" >&2
            echo "  解决：① apt-get install -y aapt（Ubuntu/Debian 打包的 aapt2 是 aarch64）；" >&2
            echo "        ② Termux: pkg install aapt，再把 /data/data/com.termux/files/usr/bin/aapt2 复制到 /data/local/tmp/aapt2；" >&2
            echo "        ③ 复杂工程请在 PC 上构建。" >&2
            touch __SDK__/kai-aapt2-missing
          fi
        fi
        if arch_ok "${'$'}ZIPALIGN"; then
          echo "ZIPALIGN_ARCH=ok"
        else
          ZALT=""
          for c in /usr/lib/android-sdk/build-tools/debian/zipalign /usr/bin/zipalign /data/local/tmp/zipalign; do
            if [ -x "${'$'}c" ] && arch_ok "${'$'}c"; then ZALT="${'$'}c"; break; fi
          done
          if [ -n "${'$'}ZALT" ]; then
            echo "ZIPALIGN_FALLBACK：复用 ${'$'}ZALT"
            printf '#!/bin/sh\nexec "%s" "$@"\n' "${'$'}ZALT" > __SDK__/kai-zipalign
            chmod +x __SDK__/kai-zipalign
          else
            echo "ZIPALIGN_UNAVAILABLE：没有 aarch64 zipalign，build 会跳过 4 字节对齐（仍可签名/安装）。"
            touch __SDK__/kai-zipalign-skip
          fi
        fi
        if [ -f __SDK__/kai-aapt2-missing ]; then
          echo "SETUP_INCOMPLETE：构建链缺少可用 aapt2，按上面的诊断处理后重新执行 mode=setup。" >&2
          exit 3
        fi
        echo "构建链安装完成（aapt2/zipalign 架构已校验）"
    """.trimIndent()
        .replace("__SDK__", SDK_DIR)
        .replace("__BTDIR__", BUILD_TOOLS_DIR)

    /**
     * check：**不注入 set -e**，让最后一行（javac）决定整体退出码（审计 P0-3）。
     * 同时把 aapt2 的真实 ELF 架构与依赖安装情况打出来，避免"check 过了但 build 秒失败"。
     */
    fun checkScript(): List<String> = listOf(
        "echo SDK=$SDK_DIR",
        "for f in build-tools/$BUILD_TOOLS_VERSION/aapt2 build-tools/$BUILD_TOOLS_VERSION/d8 " +
            "build-tools/$BUILD_TOOLS_VERSION/apksigner build-tools/$BUILD_TOOLS_VERSION/zipalign " +
            "platforms/android-34/android.jar; do " +
            "if [ -f $SDK_DIR/\$f ]; then echo \"OK  \$f\"; else echo \"MISS \$f\"; fi; done",
        "if [ -f $SDK_DIR/kai-aapt2 ]; then echo \"AAPT2_FALLBACK=\$(head -1 $SDK_DIR/kai-aapt2)\"; fi",
        "if [ -f $SDK_DIR/kai-aapt2-missing ]; then echo \"AAPT2_UNAVAILABLE\"; fi",
        "if [ -f $SDK_DIR/kai-zipalign-skip ]; then echo \"ZIPALIGN_UNAVAILABLE（build 会跳过对齐）\"; fi",
        "if command -v readelf >/dev/null 2>&1; then " +
            "readelf -h $BUILD_TOOLS_DIR/aapt2 2>/dev/null | grep -E 'Machine|Class' | sed 's/^/  aapt2 ELF:/' || true; " +
            "else echo '  aapt2 ELF: readelf 未安装（mode=setup 会装上）'; fi",
        "echo \"依赖: unzip=\$(command -v unzip >/dev/null 2>&1 && echo OK || echo MISS) " +
            "wget=\$(command -v wget >/dev/null 2>&1 && echo OK || echo MISS) " +
            "zip=\$(command -v zip >/dev/null 2>&1 && echo OK || echo MISS)\"",
        // 最后一行决定退出码：javac 必须是 JDK 自带（openjdk-17-jdk-headless 才含 javac）
        "command -v javac >/dev/null && javac -version",
    )

    /**
     * 生成构建脚本；projectDir 需包含 AndroidManifest.xml、src 下的 .java、res 目录。
     *
     * projectDir / outApk 一律走 guest 路径翻译（审计 P0-3 ⑤）：调用方给的是宿主的
     * `/storage/emulated/0/...`，脚本里必须用 guest 的 `/sdcard/...`，否则首行 cd 就 129ms 失败。
     */
    fun buildScript(projectDir: String, outApk: String): List<String> {
        val guestDir = guestPath(projectDir) ?: projectDir
        val guestOut = guestPath(outApk) ?: outApk
        val q = { s: String -> "'" + s.replace("'", "'\\''") + "'" }
        return listOf(
            "cd ${q(guestDir)}",
            "SDK=$SDK_DIR; BT=$BUILD_TOOLS_DIR; AJ=$ANDROID_JAR",
            "AAPT2=\$BT/aapt2; [ -x \$SDK/kai-aapt2 ] && AAPT2=\$SDK/kai-aapt2",
            "aapt2() { \"\$AAPT2\" \"\$@\"; }",
            "if [ -f \$SDK/kai-aapt2-missing ]; then " +
                "echo 'AAPT2_UNAVAILABLE：没有可执行的 aarch64 aapt2（先按 android_build mode=setup 的诊断处理）。' >&2; " +
                "exit 3; fi",
            "test -f AndroidManifest.xml",
            "rm -rf build && mkdir -p build/gen build/obj build/dex build/res",
            // res 为空也允许（无资源工程）；但 aapt2 编译失败必须原样暴露 ——
            // 旧写法 `2>/dev/null || echo 'NO_RES'` 把"架构不匹配"伪装成"无资源"（审计 P0-3）。
            "if [ -d res ] && [ -n \"\$(ls -A res 2>/dev/null)\" ]; then " +
                "aapt2 compile --dir res -o build/res.zip 2> build/aapt2-compile.log || { rc=\$?; " +
                "echo \"AAPT2_COMPILE_FAILED exit=\$rc\"; cat build/aapt2-compile.log; exit 1; }; " +
                "RESARG=build/res.zip; " +
                "else echo 'NO_RES：res 为空，按无资源工程链接'; RESARG=; fi",
            "aapt2 link -o build/base.apk -I \$AJ --manifest AndroidManifest.xml --java build/gen " +
                "--min-sdk-version 26 --target-sdk-version 35 \$RESARG",
            "find src build/gen -name '*.java' > build/sources.txt",
            "javac -source 17 -target 17 -classpath \$AJ -d build/obj @build/sources.txt",
            "find build/obj -name '*.class' > build/classes.txt",
            "\$BT/d8 --lib \$AJ --min-api 26 --output build/dex @build/classes.txt",
            "cd build/dex && zip -q -j ../base.apk classes.dex && cd - >/dev/null",
            // zipalign 同样是 x86_64 原生二进制：没有 aarch64 版本时明确跳过（否则 Exec format error）
            "ZIPALIGN=\$BT/zipalign; [ -x \$SDK/kai-zipalign ] && ZIPALIGN=\$SDK/kai-zipalign",
            "if [ -f \$SDK/kai-zipalign-skip ]; then " +
                "echo 'ZIPALIGN_SKIPPED：设备没有可执行的 aarch64 zipalign，跳过 4 字节对齐（仍会签名）'; " +
                "cp build/base.apk build/aligned.apk; " +
                "else \$ZIPALIGN -f 4 build/base.apk build/aligned.apk; fi",
            "test -f kai.keystore || keytool -genkeypair -keystore kai.keystore -alias kai -keyalg RSA -keysize 2048 " +
                "-validity 3650 -storepass kai123456 -keypass kai123456 -dname CN=KAI",
            "\$BT/apksigner sign --ks kai.keystore --ks-pass pass:kai123456 --key-pass pass:kai123456 " +
                "--out build/signed.apk build/aligned.apk",
            // 不用 `| head -4`：管道会让 apksigner 的失败被 head 的成功掩盖（set -e 也不生效），
            // 先落文件再读前几行，签名失败能在 exit code 上暴露。
            "\$BT/apksigner verify --print-certs build/signed.apk > build/verify.txt",
            "head -4 build/verify.txt",
            "cp build/signed.apk ${q(guestOut)}",
            "ls -l ${q(guestOut)}",
        )
    }

    /**
     * install（宿主侧命令，不进 guest）：先把 APK 复制到 `/data/local/tmp` 再 `pm install -r`。
     *
     * 为什么不能直接从 /sdcard 装：Android 15 上 system_server 读 fuse 挂载的文件会被 SELinux
     * 拒绝（真机 `System server has no access to read file context u:object_r:fuse:s0`）。
     * 需要 root 或 Shizuku（cp 到 /data/local/tmp 与 pm install 都不是普通 App 权限）。
     */
    fun installScript(apkPath: String): String {
        val q = { s: String -> "'" + s.replace("'", "'\\''") + "'" }
        return "SRC=" + q(apkPath) + "\n" +
            "TMP=/data/local/tmp/kai-install-\$\$.apk\n" +
            "cp -f \"\$SRC\" \"\$TMP\" || { echo 'COPY_FAILED：无法把 APK 复制到 /data/local/tmp（install 需要 root 或 Shizuku）。' >&2; exit 4; }\n" +
            "chmod 644 \"\$TMP\"\n" +
            "pm install -r \"\$TMP\"; rc=\$?\n" +
            "rm -f \"\$TMP\"\n" +
            "echo \"PM_INSTALL_EXIT=\$rc\"\n" +
            "exit \$rc\n"
    }

    /** verify：monkey 启动 + 进程存活 + crash buffer（对齐 apk_repack_lab 的验收思路）。 */
    fun verifyScript(packageName: String, settleSeconds: Int = 3): String {
        val pkg = packageName.trim()
        return listOf(
            "PKG=$pkg",
            "if ! pm list packages 2>/dev/null | grep -qx \"package:\$PKG\"; then echo \"VERIFY_NOT_INSTALLED \$PKG\"; exit 2; fi",
            "am force-stop \"\$PKG\" >/dev/null 2>&1 || true",
            "monkey -p \$PKG -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1",
            "sleep $settleSeconds",
            "PID=\$(pidof -s \$PKG 2>/dev/null)",
            "if [ -n \"\$PID\" ]; then echo \"PROCESS_ALIVE pid=\$PID\"; else echo \"PROCESS_DEAD\"; fi",
            "echo '--- crash buffer（最近 80 行；含该包名即视为崩溃）---'",
            "logcat -b crash -d 2>/dev/null | tail -n 80",
            "if logcat -b crash -d 2>/dev/null | grep -q \"\$PKG\"; then echo \"CRASH_FOUND\"; fi",
            "echo VERIFY_DONE",
        ).joinToString("\n")
    }

    /** verify 输出 → 人类可读结论（纯逻辑，可单测）。 */
    fun verifyVerdict(output: String): String = when {
        output.contains("VERIFY_NOT_INSTALLED") -> "未安装（先 build + install 再 verify）"
        output.contains("CRASH_FOUND") -> "启动后 crash buffer 里出现该包的崩溃记录（验收不通过）"
        output.contains("PROCESS_DEAD") -> "monkey 启动后进程已不在（可能闪退/被系统杀）"
        output.contains("PROCESS_ALIVE") && output.contains("VERIFY_DONE") ->
            "进程存活，crash buffer 无该包记录（验收通过）"
        output.contains("PROCESS_ALIVE") -> "进程存活（crash buffer 未读完，结论仅供参考）"
        else -> "无法判定（输出里既没有 PROCESS_ALIVE 也没有 PROCESS_DEAD）"
    }

    /** verify 是否算通过（纯逻辑，可单测）。 */
    fun verifyPassed(output: String): Boolean =
        output.contains("PROCESS_ALIVE") && output.contains("VERIFY_DONE") && !output.contains("CRASH_FOUND")

    /** 应用包名合法性（verify 的输入会拼进 shell，先做白名单校验）。 */
    fun isValidPackageName(raw: String): Boolean =
        raw.isNotBlank() && raw.length <= 200 && Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$""").matches(raw)

    /**
     * 失败分类（纯逻辑，可单测；审计 P0-3 ③）：把 exit=126/127 与 Exec format error 从
     * "普通失败"里摘出来，直接给"架构/缺 JDK"的明确诊断，而不是让模型猜。
     *
     * @return null = 没有可补充的诊断
     */
    fun classifyFailure(exitCode: Int, output: String): String? {
        val text = output.lowercase()
        return when {
            text.contains("inject_events") || text.contains("injecting to another application") ->
                buildTroubleshootText("android.build.inject_events", "需要 root 或 Shizuku（pm/monkey 需 shell 身份）。")

            text.contains("aapt2_arch_mismatch") || text.contains("aapt2_unavailable") ||
                text.contains("exec format error") || text.contains("cannot execute binary file") ->
                buildTroubleshootText(
                    "android.build.arch_mismatch",
                    "架构不匹配（官方包仅 x86_64）；跑 mode=setup。",
                )

            text.contains("cannot link executable") || text.contains("error while loading shared libraries") ->
                buildTroubleshootText(
                    "android.build.linker",
                    "动态库缺失或架构不匹配（CANNOT LINK）；跑 mode=setup。",
                )

            text.contains("javac: not found") || text.contains("javac: command not found") ||
                (exitCode == 127 && text.contains("javac")) ->
                buildTroubleshootText("android.build.missing_jdk", "缺少 JDK/javac；跑 mode=setup 安装。")

            exitCode == 127 ->
                buildTroubleshootText("android.build.exit127", "命令不存在（exit=127）：构建依赖缺失。")

            exitCode == 126 ->
                buildTroubleshootText("android.build.exit126", "文件不可执行（exit=126）：架构或权限问题。")

            else -> null
        }
    }
}

/**
 * 手机端 Android 构建链工具。
 *
 * 模式：check（装了什么 + 架构）→ setup（装工具链）→ build（出 APK）→ install（真机安装）
 * → verify（启动验收）。审计 P0-3 的核心是"能力宣称与实际一致"：架构不匹配时 setup 会直接
 * 报不可用，不再假装成功；install/verify 把"真机验收"这条路收进工具体内。
 */
@Singleton
class AndroidBuildTool @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shell: ShellExecutor,
    private val cases: CaseStore,
    private val settings: com.mobileagent.data.settings.SettingsRepository,
) : AgentTool {

    override val name = "android_build"
    override val description =
        "手机内置 Linux 里构建/安装/验收 Android APK。verify 默认在**后台虚拟屏**启动验收" +
            "（不切换用户前台；需要 root 或 Shizuku），只有虚拟屏不可用时才退回前台启动。" +
            "构建/编译类任务应先看云端环境：云端环境开启时优先 cloud_env/cloud_run；" +
            "本机 check/setup 仅作兜底，setup 需联网下载整套 SDK，耗时且占空间。"
    override val parameters = schemaObject(
        properties = mapOf(
            "mode" to prop("string", "", listOf("check", "setup", "build", "install", "verify")),
            "projectDir" to prop("string", ""),
            "outApk" to prop("string", ""),
            "apkPath" to prop("string", ""),
            "packageName" to prop("string", ""),
            "settleSeconds" to prop("integer", ""),
        ),
        required = listOf("mode"),
    )

    override val risk = ToolRisk.HIGH

    override suspend fun execute(args: JsonObject): ToolResult {
        val mode = args.str("mode")?.trim()?.lowercase() ?: "check"

        /** 统一回报：脚本、输出、失败分类诊断（审计 P0-3 ③：不再让模型猜失败原因）。 */
        fun report(label: String, script: String, r: ShellExecutor.ShellResult, output: String): ToolResult {
            val sb = StringBuilder("== $label ==\n")
            sb.appendLine("\$ <script>")
            sb.appendLine(script.take(2_000))
            sb.appendLine("--- output ---")
            sb.appendLine(output.takeLast(2_000))
            if (!r.ok) {
                sb.appendLine("失败：exit=${r.exitCode}")
                AndroidBuild.classifyFailure(r.exitCode, output)?.let { sb.appendLine("诊断：$it") }
            }
            return if (r.ok) ToolResult.ok(sb.toString()) else ToolResult.error(sb.toString())
        }

        /** 跑一段 guest 脚本并回报（setE=false 时不用 set -e，让末行决定退出码）。 */
        suspend fun runGuest(label: String, script: List<String>, timeoutMs: Long, setE: Boolean = true): ToolResult {
            val full = (if (setE) "set -e\n" else "") + script.joinToString("\n")
            val r = shell.execLinux(full, timeoutMs = timeoutMs)
            return report(label, full, r, (r.stdout + "\n" + r.stderr).trim())
        }

        return when (mode) {
            "check" -> {
                if (!LinuxEnv.isReady(context)) return linuxMissing()
                // 不用 set -e：末行 javac 决定整体退出码（审计 P0-3）
                runGuest("构建链检查", AndroidBuild.checkScript(), 60_000, setE = false)
            }

            "setup" -> {
                if (!LinuxEnv.isReady(context)) return linuxMissing()
                val result = runGuest("构建链安装（首次约几分钟）", AndroidBuild.setupScript(), 900_000)
                if (result.ok) {
                    cases.append(
                        CaseEvidence(
                            System.currentTimeMillis(), "tool", "Android 构建链安装",
                            "build-tools ${AndroidBuild.BUILD_TOOLS_VERSION} + platform 34" +
                                "（aapt2/zipalign 架构已校验）",
                        ),
                    )
                }
                result
            }

            "build" -> {
                if (!LinuxEnv.isReady(context)) return linuxMissing()
                val dir = args.str("projectDir")?.trim() ?: return ToolResult.error("build 需要 projectDir")
                val guestDir = AndroidBuild.guestPath(dir)
                    ?: return ToolResult.error(
                        "projectDir 在 guest 里不可见：$dir。请把项目放在 /sdcard、/kai 或 /data/local/tmp 下" +
                            "（宿主 /storage/emulated/0/... 会自动映射成 /sdcard/...）。",
                    )
                // 默认输出到会话工作区（guest 可见）；不再落到 App 缓存目录（guest 里不可见）
                val out = args.str("outApk")?.trim()
                    ?: (WorkspaceHolder.workspace
                        ?: KaiHome.sessionPath(context, RunContextHolder.conversationId)) + "/app-signed.apk"
                if (!File(dir).isDirectory) return ToolResult.error("projectDir 不存在：$dir")
                if (!File(dir, "AndroidManifest.xml").isFile) return ToolResult.error("缺少 AndroidManifest.xml：$dir")
                val guestOut = AndroidBuild.guestPath(out)
                    ?: return ToolResult.error(
                        "outApk 在 guest 里不可写：$out。请用 /sdcard、/kai 或 /data/local/tmp 下的路径。",
                    )
                val result = runGuest(
                    "APK 构建",
                    AndroidBuild.buildScript(guestDir, guestOut),
                    600_000,
                )
                if (result.ok) {
                    cases.append(CaseEvidence(System.currentTimeMillis(), "tool", "Android APK 构建成功", out, out))
                }
                result
            }

            "install" -> {
                val apk = args.str("apkPath")?.trim() ?: args.str("outApk")?.trim()
                    ?: return ToolResult.error("install 需要 apkPath")
                if (!File(apk).isFile) return ToolResult.error("APK 不存在：$apk")
                val script = AndroidBuild.installScript(apk)
                // install 走宿主 shell（不在 guest 里）：/data/local/tmp + pm 都是 Android 侧的能力
                val r = shell.exec(script, asRoot = true, timeoutMs = 180_000)
                val output = (r.stdout + "\n" + r.stderr).trim()
                if (r.ok) {
                    cases.append(CaseEvidence(System.currentTimeMillis(), "tool", "APK 真机安装成功", apk, apk))
                }
                val base = report("APK 安装", script, r, output)
                if (!base.ok) return base
                // 2026-10-30 用户反馈：安装完后模型用 open_app 把 App 拉到前台验收，打断聊天。
                // 这里直接给后台验收指引（提示词运行时事实也禁止了前台验收）。
                val pkgHint = args.str("packageName")?.trim()
                val hint = buildString {
                    appendLine()
                    appendLine("== 下一步：验收（后台虚拟屏，不要切前台）==")
                    appendLine("→ android_build(mode=\"verify\", packageName=\"<包名>\")  # 默认走后台虚拟屏")
                    appendLine("→ 或 backdisplay_open / backdisplay_screenshot / backdisplay_tap")
                    if (!pkgHint.isNullOrBlank()) appendLine("本次安装的包名：$pkgHint")
                }
                ToolResult.ok(base.output + hint)
            }

            "verify" -> {
                val pkg = args.str("packageName")?.trim()
                    ?: return ToolResult.error("verify 需要 packageName")
                if (!AndroidBuild.isValidPackageName(pkg)) {
                    return ToolResult.error("packageName 不合法：$pkg（应为 com.example.app 形式）")
                }
                val settle = (args.int("settleSeconds") ?: 3).coerceIn(1, 15)

                // 2026-10-30 用户要求：验收默认在**后台虚拟屏**里做，不要把 App 弹到用户前台
                //（真机反馈：做记账 App 时 verification 直接把 App 拉到全屏，打断了 KAI 聊天）。
                val displaySession = com.mobileagent.execution.VirtualDisplaySession.instance
                // 2026-10-30：验收位置由设置决定（设置 → 工具与终端环境 → 预览与验收位置）。
                val useBackground = runCatching { settings.settings.first().backgroundAppVerify }
                    .getOrDefault(true)
                if (displaySession != null && useBackground) {
                    // 2026-10-30 自适应验证通道：能力探测 + root/shell 路由 + 失败自动降级；
                    // 全部通道不可用时只返回明确提示 —— **不静默切前台**（切前台必须先让用户确认）。
                    val outcome = com.mobileagent.execution.VerificationBackend.openWithFallback(
                        session = displaySession,
                        packageName = pkg,
                    )
                    if (!outcome.ok) return ToolResult.error(outcome.message)
                    kotlinx.coroutines.delay(settle * 1_000L)
                    // 2026-10-30 官方跨应用嵌入 POC：嵌入窗口不是虚拟屏（displayId=-1），
                    // 没有 activityOnDisplay / 截图能力 —— 只报进程与崩溃，并明确标注限制。
                    val embedded =
                        outcome.backend == com.mobileagent.execution.VerificationBackend.EMBEDDED_ACTIVITY
                    val onDisplay = if (embedded) null else displaySession.activityOnDisplay()
                    val pid = shell.exec("pidof $pkg", asRoot = true, timeoutMs = 8_000)
                    val crash = shell.exec(
                        "logcat -d -b crash -t 300 2>/dev/null | grep -c '$pkg' || true",
                        asRoot = true,
                        timeoutMs = 8_000,
                    )
                    val shot = if (embedded) null else displaySession.screenshot()
                    val pidText = (pid.stdout + pid.stderr).trim().lineSequence().firstOrNull().orEmpty()
                    val crashCount = (crash.stdout + crash.stderr).trim().toIntOrNull() ?: 0
                    val sb = StringBuilder(
                        if (embedded) "== APK 后台验收（官方嵌入 POC，未切前台）==\n"
                        else "== APK 后台验收（虚拟屏，未切前台）==\n",
                    )
                    sb.appendLine("包名：$pkg")
                    sb.appendLine("验证通道：${outcome.backend.label}（${outcome.backend.name}）")
                    outcome.orientationNote?.let { sb.appendLine(it) }
                    if (embedded) {
                        sb.appendLine("嵌入窗口：KAI 进程内浮层（POC；KAI 前台未切换）")
                        sb.appendLine(
                            "注意：官方嵌入 POC 暂不支持自动截图/活动窗口校验（虚拟屏专属），" +
                                "以下只报告进程与 crash buffer；画面是否真的出来需肉眼确认。",
                        )
                    } else {
                        sb.appendLine("虚拟屏：display=${displaySession.displayId}（KAI 前台未切换）")
                        sb.appendLine("活动窗口在虚拟屏上：$onDisplay")
                    }
                    sb.appendLine("进程 pid：${pidText.ifBlank { "未取到" }}")
                    sb.appendLine("crash buffer 命中：$crashCount 条")
                    shot?.let { sb.appendLine("首屏截图：${it.first}（${it.second}x${it.third}）") }
                    val passed = onDisplay != false && pidText.isNotBlank() && crashCount == 0
                    sb.appendLine(if (passed) "结论：✅ 后台启动成功（无崩溃）" else "结论：❌ 后台验收未通过")
                    runCatching { displaySession.close() }
                    if (embedded) {
                        runCatching {
                            com.mobileagent.execution.EmbeddedActivityHost.stop("android_build verify 收尾")
                        }
                    }
                    if (passed) {
                        cases.append(CaseEvidence(System.currentTimeMillis(), "tool", "APK 后台验收通过", pkg, shot?.first))
                        return ToolResult.ok(sb.toString())
                    }
                    // 后台失败不直接判死，但也不静默切前台：前台复核必须先征得用户同意。
                    sb.appendLine("如需前台复核，请先征得用户同意后再改用前台验证（不要自动把 App 切到前台）。")
                    return ToolResult.error(sb.toString())
                }

                val script = AndroidBuild.verifyScript(pkg, settle)
                val r = shell.exec(script, asRoot = true, timeoutMs = 90_000)
                val output = (r.stdout + "\n" + r.stderr).trim()
                val verdict = AndroidBuild.verifyVerdict(output)
                val sb = StringBuilder("== APK 启动验收 ==\n")
                sb.appendLine("\$ <script>")
                sb.appendLine(script.take(1_500))
                sb.appendLine("--- output ---")
                sb.appendLine(output.takeLast(1_500))
                sb.appendLine("结论：$verdict")
                val passed = AndroidBuild.verifyPassed(output)
                if (passed) cases.append(CaseEvidence(System.currentTimeMillis(), "tool", "APK 启动验收通过", pkg, null))
                return if (passed) ToolResult.ok(sb.toString()) else ToolResult.error(sb.toString())
            }

            else -> return ToolResult.error("mode 只能是 check/setup/build/install/verify")
        }
    }

    /**
     * 前台验收脚本（2026-10-30：只在用户明确选择"前台验收"时走这条；后台通道失败不再自动切前台）。
     * 保留为独立方法，便于将来在用户确认后复用同一份脚本。
     */
    @Suppress("unused")
    private suspend fun runForegroundVerify(pkg: String, settle: Int): Pair<Boolean, String> {
        val script = AndroidBuild.verifyScript(pkg, settle)
        val r = shell.exec(script, asRoot = true, timeoutMs = 90_000)
        val output = (r.stdout + "\n" + r.stderr).trim()
        return AndroidBuild.verifyPassed(output) to output
    }

    private fun linuxMissing(): ToolResult =
        ToolResult.error("内置 Linux 未安装：设置 → Linux 终端环境下载一次（构建链在里面跑）。")
}
