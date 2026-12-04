package com.mobileagent.execution

import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内置 Linux 环境的布局与启动参数（纯逻辑回归）：
 * 路径、就绪判据、proot 启动参数的关键旗标都在这里锁死——真机上装完才发现参数错代价太大。
 */
class LinuxEnvTest {

    private val tmp = File(System.getProperty("java.io.tmpdir"), "linux-env-" + UUID.randomUUID())
    private val nativeLib = File(tmp, "native-lib")

    @After
    fun cleanup() {
        tmp.deleteRecursively()
    }

    private fun installElf(path: File, machine: Int) {
        path.parentFile?.mkdirs()
        val bytes = ByteArray(20)
        bytes[0] = 0x7f
        bytes[1] = 'E'.code.toByte()
        bytes[2] = 'L'.code.toByte()
        bytes[3] = 'F'.code.toByte()
        bytes[4] = 2 // ELF64
        bytes[5] = 1 // little-endian
        bytes[6] = 1 // EV_CURRENT
        bytes[18] = (machine and 0xff).toByte()
        bytes[19] = ((machine ushr 8) and 0xff).toByte()
        path.writeBytes(bytes)
    }

    @Test
    fun `not ready on empty dir`() {
        assertFalse(LinuxEnv.isReadyAt(tmp, nativeLib))
    }

    @Test
    fun `ready when proot loader and rootfs bash use the same ABI`() {
        installElf(LinuxEnv.prootExecutable(nativeLib), LinuxEnv.Abi.ARM64.elfMachine)
        installElf(LinuxEnv.loaderFile(nativeLib), LinuxEnv.Abi.ARM64.elfMachine)
        installElf(File(LinuxEnv.rootfsDir(tmp), "bin/bash"), LinuxEnv.Abi.ARM64.elfMachine)
        assertTrue(LinuxEnv.isReadyAt(tmp, nativeLib))
    }

    @Test
    fun `partial install is not ready`() {
        // rootfs 在但 native 库不在（或反过来）都不算装好
        installElf(File(LinuxEnv.rootfsDir(tmp), "bin/bash"), LinuxEnv.Abi.X86_64.elfMachine)
        assertFalse(LinuxEnv.isReadyAt(tmp, nativeLib))
        installElf(LinuxEnv.prootExecutable(nativeLib), LinuxEnv.Abi.X86_64.elfMachine)
        assertFalse(LinuxEnv.isReadyAt(tmp, nativeLib))
    }

    @Test
    fun `known ELF machines map to supported ABIs`() {
        val arm64 = File(tmp, "arm64.elf")
        val x86 = File(tmp, "x86_64.elf")
        val unknown = File(tmp, "unknown.elf")
        installElf(arm64, LinuxEnv.Abi.ARM64.elfMachine)
        installElf(x86, LinuxEnv.Abi.X86_64.elfMachine)
        installElf(unknown, 40)

        assertEquals(LinuxEnv.Abi.ARM64, LinuxEnv.abiOfElf(arm64))
        assertEquals(LinuxEnv.Abi.X86_64, LinuxEnv.abiOfElf(x86))
        assertNull(LinuxEnv.abiOfElf(unknown))
    }

    @Test
    fun `rootfs from another ABI is not ready`() {
        installElf(LinuxEnv.prootExecutable(nativeLib), LinuxEnv.Abi.X86_64.elfMachine)
        installElf(LinuxEnv.loaderFile(nativeLib), LinuxEnv.Abi.X86_64.elfMachine)
        installElf(File(LinuxEnv.rootfsDir(tmp), "bin/bash"), LinuxEnv.Abi.ARM64.elfMachine)
        assertFalse("x86_64 PRoot 不能把 arm64 rootfs 当成已安装环境", LinuxEnv.isReadyAt(tmp, nativeLib))
    }

    @Test
    fun `loader from another ABI is not ready`() {
        installElf(LinuxEnv.prootExecutable(nativeLib), LinuxEnv.Abi.X86_64.elfMachine)
        installElf(LinuxEnv.loaderFile(nativeLib), LinuxEnv.Abi.ARM64.elfMachine)
        installElf(File(LinuxEnv.rootfsDir(tmp), "bin/bash"), LinuxEnv.Abi.X86_64.elfMachine)
        assertFalse(LinuxEnv.isReadyAt(tmp, nativeLib))
    }

    @Test
    fun `proot runs from the native library dir not app data`() {
        // 真机教训：Android 10+ 禁止执行 App 数据目录里自己写的文件（error=13）。
        // proot 必须是 nativeLibraryDir 里的 libproot.so（随包分发，系统解压时可执行）。
        installElf(LinuxEnv.prootExecutable(nativeLib), LinuxEnv.Abi.X86_64.elfMachine)
        installElf(LinuxEnv.loaderFile(nativeLib), LinuxEnv.Abi.X86_64.elfMachine)
        installElf(File(LinuxEnv.rootfsDir(tmp), "bin/bash"), LinuxEnv.Abi.X86_64.elfMachine)
        val launch = LinuxEnv.prepareAt(tmp, nativeLib, "true")
        assertTrue(launch.argv[0].startsWith(nativeLib.absolutePath))
        assertTrue(launch.argv[0].endsWith("libproot.so"))
    }

    @Test
    fun `launch argv carries the critical proot flags and binds`() {
        val launch = LinuxEnv.prepareAt(tmp, nativeLib, "apt-get update && apt-get install -y python3")
        val argv = launch.argv
        assertEquals(LinuxEnv.prootExecutable(nativeLib).absolutePath, argv[0])
        assertTrue("必须 -0（guest 内 root 身份，apt 必需）", argv.contains("-0"))
        assertTrue("必须 --link2symlink（dpkg 硬链接兼容）", argv.contains("--link2symlink"))
        assertTrue("--kill-on-exit 防残留进程", argv.contains("--kill-on-exit"))
        assertTrue("-r 指向 rootfs", argv.windowed(2).any { it[0] == "-r" && it[1] == LinuxEnv.rootfsDir(tmp).absolutePath })
        assertTrue("工作目录 /root", argv.windowed(2).any { it[0] == "-w" && it[1] == "/root" })
        listOf("/dev", "/proc", "/sys", "/storage", "/data/local/tmp").forEach { bound ->
            assertTrue("必须桥接 $bound", argv.windowed(2).any { it[0] == "-b" && it[1] == bound })
        }
        assertTrue(
            "MuMu/Android 15 上直接绑定 /sdcard 会被 PRoot 拒绝，必须绑定具体共享存储根",
            argv.windowed(2).any { it[0] == "-b" && it[1] == "/storage/emulated/0:/sdcard" },
        )
        assertFalse(
            "不要保留无法被 PRoot 规范化（sanitize）的 /sdcard 原始绑定",
            argv.windowed(2).any { it[0] == "-b" && it[1] == "/sdcard" },
        )
        assertTrue(
            "App 私有目录映射到 /kai",
            argv.any { it == tmp.absolutePath + ":/kai" },
        )
        assertTrue("命令经 bash -lc 执行", argv.size >= 3 && argv[argv.size - 2] == "-lc")
        assertEquals("apt-get update && apt-get install -y python3", argv.last())
    }

    @Test
    fun `launch env sets proot tmpdir and loader explicitly`() {
        val launch = LinuxEnv.prepareAt(tmp, nativeLib, "true")
        assertTrue(
            "PROOT_TMP_DIR 必须显式设置（Android 没有 /tmp）",
            launch.env["PROOT_TMP_DIR"]?.contains(".proot-tmp") == true,
        )
        assertEquals(LinuxEnv.loaderFile(nativeLib).absolutePath, launch.env["PROOT_LOADER"])
        assertEquals(
            "x86_64 PRoot 的 talloc/shmem 依赖随包放在 nativeLibraryDir，必须显式加入动态库搜索路径",
            nativeLib.absolutePath,
            launch.env["LD_LIBRARY_PATH"],
        )
    }

    @Test
    fun `apt sources follow the guest ABI and resolv is non-trivial`() {
        val arm64 = LinuxEnv.aptSourcesFor(LinuxEnv.Abi.ARM64)
        val x8664 = LinuxEnv.aptSourcesFor(LinuxEnv.Abi.X86_64)
        assertTrue(arm64.contains("mirrors.tuna.tsinghua.edu.cn/ubuntu-ports/"))
        assertTrue(x8664.contains("mirrors.tuna.tsinghua.edu.cn/ubuntu/"))
        assertFalse("amd64 不能访问 ubuntu-ports", x8664.contains("ubuntu-ports"))
        assertTrue(arm64.contains("noble"))
        assertTrue(x8664.contains("noble"))
        assertTrue(x8664.contains("Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg"))
        assertTrue(LinuxEnv.RESOLV_CONF.contains("nameserver"))
    }
}
