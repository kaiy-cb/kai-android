package com.mobileagent.tools.shell

/**
 * 本机开发环境盘点脚本（2026-10-19 事故后新增）。
 *
 * 事故：手机里明明装了 AIDE Pro 的 NDK
 * （/data/data/aidepro.top/no_backup/ndksupport-xxxx/android-ndk-aide），模型只用
 * `which clang` 看了一眼就断言"没有 NDK"，然后下载 Termux/Ubuntu 工具链重新编译，
 * 既慢又把设备烤热。这里把"先盘点"变成 probe_env 工具的输出。
 */
object EnvProbeScript {

    fun probeScript(): String = TEMPLATE.replace("§", "\u0024")

    private val TEMPLATE = """
echo '=== NDK 候选（AIDE/AIDE Pro 只是候选之一；不是每台设备都有） ==='
for d in \
  /proc/1/root/data/data/aidepro.top/no_backup/ndksupport-*/android-ndk-aide \
  /proc/1/root/data/user/0/aidepro.top/no_backup/ndksupport-*/android-ndk-aide \
  /proc/1/root/data/data/com.aide.ui/no_backup/ndksupport-*/android-ndk-aide \
  /proc/1/root/data/user/0/com.aide.ui/no_backup/ndksupport-*/android-ndk-aide \
  /data/data/aidepro.top/no_backup/ndksupport-*/android-ndk-aide \
  /data/user/0/aidepro.top/no_backup/ndksupport-*/android-ndk-aide; do
  [ -x "§d/ndk-build" ] || continue
  echo "FOUND_NDK §d"
  ls "§d/toolchains" 2>/dev/null | sed 's/^/  toolchain: /'
  TC=""
  for t in "§d/toolchains/llvm/prebuilt/linux-aarch64/bin" "§d/toolchains/llvm/prebuilt/linux-arm64/bin" "§d/toolchains/llvm/prebuilt/linux-arm/bin"; do
    [ -x "§t/clang" ] && { TC="§t"; break; }
  done
  [ -n "§TC" ] && echo "  clang: §("§TC/clang" --version 2>/dev/null | head -1)"
  real="§{d#/proc/1/root}"
  echo "  usage: nsenter -t 1 -m -- sh -c 'cd <project-with-jni> && §real/ndk-build NDK_PROJECT_PATH=. APP_ABI=arm64-v8a APP_PLATFORM=android-21'"
  echo "  note: /proc/1/root prefix breaks ndk-build pwd -P; use nsenter (real path §real)."
  echo "  note: clang wrappers are bash scripts without /usr/bin/env — use ndk-build; set SHELL=/system/bin/sh if inherited SHELL points to Termux."
  break
done
[ -d /proc/1/root/data/data/aidepro.top/no_backup ] && {
  echo '  aidepro no_backup (global namespace):'
  ls -d /proc/1/root/data/data/aidepro.top/no_backup/* 2>/dev/null | sed 's/^/    /'
}
[ -d /data/data/aidepro.top/no_backup ] && {
  echo '  aidepro no_backup (current namespace):'
  ls -d /data/data/aidepro.top/no_backup/* 2>/dev/null | sed 's/^/    /'
}
echo '=== PACKAGES / GENERIC NDK SCAN ==='
pm list packages 2>/dev/null | grep -iE 'aide|ndk|compiler|termux|clang|gcc|llvm|toolchain' | head -20
for base in /proc/1/root/data/data /data/data /data/user/0; do
  find "§base" -maxdepth 3 -type d \( -iname '*ndk*' -o -iname '*ndksupport*' \) 2>/dev/null | head -15
done
echo '=== TERMUX ==='
for p in /data/data/com.termux/files/usr /proc/1/root/data/data/com.termux/files/usr; do
  [ -d "§p" ] || continue
  echo "FOUND_TERMUX §p"
  for t in clang python3 git make; do [ -x "§p/bin/§t" ] && echo "  §t: yes"; done
  break
done
echo '=== SDK / GRADLE / KAI PRIVATE ==='
for d in /sdcard/Android/Sdk /storage/emulated/0/Android/Sdk /sdcard/AIDE /storage/emulated/0/AIDE \
         /data/user/0/com.KAI.ai/files/toolchain /data/user/0/com.KAI.ai/files/linux/rootfs /data/local/tmp; do
  [ -e "§d" ] && echo "FOUND_PATH §d"
done
echo '=== COMMANDS ==='
for c in clang clang++ gcc g++ make cmake ninja python3 git java javac gradle aapt2 d8 apksigner zip unzip curl wget; do
  command -v §c >/dev/null 2>&1 && echo "FOUND_CMD §c -> §(command -v §c)"
done
echo '=== KAI bin ==='
ls /data/user/0/com.KAI.ai/files/bin 2>/dev/null | head -20
echo '=== DONE ==='
""".trimIndent()
}
