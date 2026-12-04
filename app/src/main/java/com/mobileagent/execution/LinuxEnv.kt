package com.mobileagent.execution

import android.content.Context
import java.io.File

/**
 * 内置 Linux 环境（Ubuntu + PRoot）的**布局与启动参数**（纯逻辑，可单测）。
 *
 * 布局：
 * - **proot 本体随 APK 分发**（jniLibs 里的 `libproot.so`，约 0.2MB）：
 *   Android 10+ 禁止执行 App 数据目录里 App 自己写的文件（W^X，真机实测
 *   `error=13, Permission denied`），而 nativeLibraryDir 放的可执行文件不受此限 ——
 *   这是业界通行做法（UserLAnd 等同样把 proot 打包成 .so）。这 0.2MB 不是体积问题，
 *   真正占体积的 Ubuntu rootfs（~30MB 下载 / ~109MB 落盘）才是按需下载的那部分。
 * - **rootfs 在设置/引导页下载**到 `files/linux/rootfs/`（不需要任何系统权限）。
 *
 * 运行方式：`libproot.so -0 -r rootfs … /bin/bash -lc "<命令>"` ——
 * `-0` 让 guest 内以 root 身份跑（apt 等需要），宿主侧仍是 App 自己的 uid（无特权）。
 * 文件桥接：/sdcard、/storage、/data/local/tmp 与手机共享；App 私有目录映射到 /kai。
 */
object LinuxEnv {

    /** 随包 native 组件与 guest rootfs 必须使用同一种 CPU 架构。 */
    enum class Abi(val androidName: String, val elfMachine: Int) {
        ARM64("arm64-v8a", 183),
        X86_64("x86_64", 62),
    }

    fun dir(filesDir: File): File = File(filesDir, "linux")

    fun rootfsDir(filesDir: File): File = File(dir(filesDir), "rootfs")

    /** proot 本体：随包的 native 库（系统安装时解压到 nativeLibraryDir，可执行）。 */
    fun prootExecutable(nativeLibDir: File): File = File(nativeLibDir, "libproot.so")

    /** proot 的 trace 注入器（同样随包，避免运行时再下载一个小文件）。 */
    fun loaderFile(nativeLibDir: File): File = File(nativeLibDir, "libproot_loader.so")

    /**
     * 读取 ELF 头中的 e_machine。
     *
     * 不能只看 `.so` 或 `bash` 是否存在：MuMu 是 x86_64，而旧版只随包带 arm64 PRoot，
     * 同时安装器固定下载 arm64 rootfs。只做文件存在检查会把不可执行的组合误判成“已安装”。
     */
    fun abiOfElf(file: File): Abi? = runCatching {
        if (!file.isFile || file.length() < 20) return null
        val header = ByteArray(20)
        file.inputStream().use { input ->
            if (input.read(header) != header.size) return null
        }
        val elf = header[0] == 0x7f.toByte() &&
            header[1] == 'E'.code.toByte() &&
            header[2] == 'L'.code.toByte() &&
            header[3] == 'F'.code.toByte()
        if (!elf || header[4] != 2.toByte() || header[5] != 1.toByte()) return null
        val machine = (header[18].toInt() and 0xff) or
            ((header[19].toInt() and 0xff) shl 8)
        Abi.entries.firstOrNull { it.elfMachine == machine }
    }.getOrNull()

    /** 当前 APK 安装到设备上的 native 组件架构。 */
    fun nativeAbiAt(nativeLibDir: File): Abi? =
        abiOfElf(prootExecutable(nativeLibDir))

    /**
     * 安装完成的判据（纯函数版，供单测）：PRoot、loader、rootfs bash 都存在且架构一致。
     */
    fun isReadyAt(filesDir: File, nativeLibDir: File): Boolean {
        val expected = nativeAbiAt(nativeLibDir) ?: return false
        return abiOfElf(loaderFile(nativeLibDir)) == expected &&
            abiOfElf(File(rootfsDir(filesDir), "bin/bash")) == expected
    }

    fun isReady(context: Context): Boolean =
        isReadyAt(context.filesDir, File(context.applicationInfo.nativeLibraryDir))

    data class Launch(
        val argv: List<String>,
        /** 传给 proot 进程的环境变量（PROOT_TMP_DIR / PROOT_LOADER）。 */
        val env: Map<String, String>,
    )

    /**
     * 组装 proot 启动参数（纯函数版，供单测）。
     *
     * [sandboxed]=true 用于**代码插件宿主**：不绑定 /sdcard、/storage、/data/local/tmp，
     * 插件只能看 rootfs 与 App 私有目录映射（`/kai`）；网络仍可用（插件能力需要）。
     * 这不是内核级沙箱（PRoot 本质是用户态路径重定向），但能挡住"顺手读手机文件"。
     */
    fun prepareAt(
        filesDir: File,
        nativeLibDir: File,
        command: String,
        sandboxed: Boolean = false,
    ): Launch {
        val rootfs = rootfsDir(filesDir).absolutePath
        val tmp = File(dir(filesDir), ".proot-tmp").apply { mkdirs() }.absolutePath
        val argv = mutableListOf(
            prootExecutable(nativeLibDir).absolutePath,
            "-0", // guest 内以 root 身份运行（apt/dpkg 必需）；宿主侧仍是 App uid，无特权
            "--link2symlink", // dpkg 的硬链接操作在部分文件系统上退化为符号链接
            "--kill-on-exit", // 会话结束时一并清理被 trace 的进程，避免残留
            "-r", rootfs,
            "-w", "/root",
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
        )
        if (!sandboxed) {
            // /sdcard 是系统符号链接；部分 Android 15 模拟器会拒绝 PRoot 对它的原始 bind。
            // 绑定具体共享存储根再映射为 guest /sdcard，行为一致且路径可规范化。
            argv += listOf(
                "-b", "/storage/emulated/0:/sdcard",
                "-b", "/storage",
                "-b", "/data/local/tmp",
            )
        }
        argv += listOf(
            "-b", filesDir.absolutePath + ":/kai",
            "/usr/bin/env", "-i",
            "HOME=/root",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "TERM=xterm-256color",
            "LANG=C.UTF-8",
            "DEBIAN_FRONTEND=noninteractive",
            "/bin/bash", "-lc", command,
        )
        val env = mapOf(
            // proot 自身在"进入 rootfs 之前"用的临时目录与 loader 路径（Android 上 /tmp 不存在）
            "PROOT_TMP_DIR" to tmp,
            "PROOT_LOADER" to loaderFile(nativeLibDir).absolutePath,
            // x86_64 Termux PRoot 依赖 libtalloc/libandroid-shmem；两者随包放在 nativeLibraryDir。
            "LD_LIBRARY_PATH" to nativeLibDir.absolutePath,
        )
        return Launch(argv, env)
    }

    fun prepare(context: Context, command: String): Launch =
        prepareAt(
            context.filesDir,
            File(context.applicationInfo.nativeLibraryDir),
            withPythonBootstrap(command),
        )

    /**
     * 首次使用内置 Linux 时自动补装 Python（2026-11-08 发布前验收修复）。
     *
     * Ubuntu 基础镜像不带 python3，用户第一个 Python 任务会因为 `python3: not found`
     * 停下来反问用户（真机实测）。这里在第一次 Linux 命令前做一次"有则跳过、无则 apt 安装"，
     * 成功后写 `/kai/.kai_python_ready` 标记，之后每条命令只多两次 shell 判断（~20ms）。
     */
    fun withPythonBootstrap(command: String): String =
        "if [ ! -f /kai/.kai_python_ready ]; then " +
            "command -v python3 >/dev/null 2>&1 || { " +
            "apt-get update -qq >/dev/null 2>&1; " +
            "DEBIAN_FRONTEND=noninteractive apt-get install -y -qq python3 python3-pip >/dev/null 2>&1; }; " +
            "command -v python3 >/dev/null 2>&1 && touch /kai/.kai_python_ready 2>/dev/null; " +
            "fi; " + command

    /** 代码插件宿主：受限挂载（无 /sdcard 等共享目录）。 */
    fun prepareCodePlugin(context: Context, command: String): Launch =
        prepareAt(
            context.filesDir,
            File(context.applicationInfo.nativeLibraryDir),
            command,
            sandboxed = true,
        )

    /**
     * guest 挂载自检（审计 P0-2）：在真正执行用户命令前确认 `/sdcard` 在 guest 里可见。
     *
     * 为什么需要：rootfs 下载不完整 / `-b` 绑定失败时，guest 里所有共享目录都会消失，
     * 模型看到的是各种 `No such file or directory`，只能盲猜。这里把它前置成一条明确的
     * "内置 Linux 挂载异常，请重装"，比让模型试错便宜得多。
     *
     * 放在**同一次 proot 启动**里（不额外起进程）：`[ -d /sdcard ]` 只花几毫秒。
     * 退出码 86 是本检查专用，方便调用方/日志区分"挂载异常"与用户命令自己的失败。
     *
     * @return 加了前置检查的整段命令（纯字符串拼接，可单测）
     */
    fun withMountCheck(command: String): String =
        "if [ ! -d /sdcard ]; then " +
            "echo '内置 Linux 挂载异常：guest 里看不到 /sdcard（rootfs 下载不完整或 -b 绑定失败）。" +
            "请在「设置 → Linux 终端环境」重新下载后再试。' >&2; exit 86; fi; " +
            command

    /** arm64 rootfs 写入的 apt 源（Ubuntu ports；http + apt GPG 校验）。 */
    const val APT_SOURCES_DEB822 = """Types: deb
URIs: http://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports/
Suites: noble noble-updates noble-backports noble-security
Components: main restricted universe multiverse
Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg
"""

    /** amd64 rootfs 使用普通 Ubuntu 仓库，不能误用 ubuntu-ports。 */
    const val APT_SOURCES_DEB822_X86_64 = """Types: deb
URIs: http://mirrors.tuna.tsinghua.edu.cn/ubuntu/
Suites: noble noble-updates noble-backports noble-security
Components: main restricted universe multiverse
Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg
"""

    fun aptSourcesFor(abi: Abi): String = when (abi) {
        Abi.ARM64 -> APT_SOURCES_DEB822
        Abi.X86_64 -> APT_SOURCES_DEB822_X86_64
    }

    /** rootfs 写入的 DNS（Android 没有 /etc/resolv.conf，给 guest 直接写公共 DNS）。 */
    const val RESOLV_CONF = "nameserver 223.5.5.5\nnameserver 119.29.29.29\nnameserver 8.8.8.8\n"
}
