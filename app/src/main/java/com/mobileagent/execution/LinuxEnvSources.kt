package com.mobileagent.execution

/**
 * 内置 Linux 环境的**下载源与完整性清单**（全部钉死在代码里）。
 *
 * 安全纪律（对齐项目的供应链要求）：
 * - 根文件系统固定 URL + **SHA256**（下载后强校验，不匹配即丢弃重试）；
 * - 用 Ubuntu 官方 base（Canonical 产出），TUNA 为同一文件的镜像
 *   （已实测两侧 SHA256 与官方 SHA256SUMS 三者完全一致）；apt 之后的软件包由 apt 自带 GPG 校验；
 * - 下载前校验 URL 协议与 host 白名单（防参数被改造成 SSRF / 打非预期地址）；
 * - **proot 本体不在这里**：它随 APK 以 native 库分发（见 [LinuxEnv.prootExecutable]）——
 *   Android 10+ 数据目录禁止执行 App 自己写的文件，nativeLibraryDir 是唯一可执行位。
 */
object LinuxEnvSources {

    /** Ubuntu 24.04 LTS base（官方 cdimage 产出，与 SHA256SUMS 一致）。 */
    const val ROOTFS_ARM64_SHA256 = "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2"
    const val ROOTFS_ARM64_SIZE = 29936675L
    const val ROOTFS_AMD64_SHA256 = "e77b6f10c2590cef872b33ee9f635a0e3fd1f57fb074c0e52b5c7f56147a0c86"
    const val ROOTFS_AMD64_SIZE = 30028293L

    /** 界面展示用的体积文案（下载量，粗略值）。 */
    const val DISPLAY_SIZE = "约 30 MB"

    data class Artifact(
        val id: String,
        val label: String,
        /** 按优先级排列的下载地址（首个失败自动换下一个；镜像与官方内容逐字节一致）。 */
        val urls: List<String>,
        val sha256: String,
        val sizeBytes: Long,
        /** 解压时剥离的前导目录层数（rootfs 直接落盘，不剥）。 */
        val stripComponents: Int,
    )

    val ROOTFS_ARM64 = Artifact(
        id = "rootfs",
        label = "Ubuntu 24.04（arm64）",
        urls = listOf(
            "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz",
            "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz",
        ),
        sha256 = ROOTFS_ARM64_SHA256,
        sizeBytes = ROOTFS_ARM64_SIZE,
        stripComponents = 0,
    )

    val ROOTFS_AMD64 = Artifact(
        id = "rootfs",
        label = "Ubuntu 24.04（amd64）",
        urls = listOf(
            "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-amd64.tar.gz",
            "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-amd64.tar.gz",
        ),
        sha256 = ROOTFS_AMD64_SHA256,
        sizeBytes = ROOTFS_AMD64_SIZE,
        stripComponents = 0,
    )

    /** arm64 作为正式版默认；模拟器安装时由 [rootfsForAbi] 选择 amd64。 */
    val ROOTFS = ROOTFS_ARM64

    val ALL = listOf(ROOTFS_ARM64, ROOTFS_AMD64)

    fun rootfsForAbi(abi: String): Artifact? = when (abi) {
        LinuxEnv.Abi.ARM64.androidName -> ROOTFS_ARM64
        LinuxEnv.Abi.X86_64.androidName -> ROOTFS_AMD64
        else -> null
    }

    /** host 白名单：只有清单里这几个源允许被请求（防注入把下载引到别处）。 */
    private val ALLOWED_HOSTS = setOf(
        "mirrors.tuna.tsinghua.edu.cn",
        "cdimage.ubuntu.com",
    )

    fun urlAllowed(url: String): Boolean = runCatching {
        val u = java.net.URI(url)
        val schemeOk = u.scheme == "https" || u.scheme == "http"
        schemeOk && u.host?.lowercase() in ALLOWED_HOSTS
    }.getOrDefault(false)

    fun hostOf(url: String): String = runCatching { java.net.URI(url).host ?: "?" }.getOrDefault("?")
}
