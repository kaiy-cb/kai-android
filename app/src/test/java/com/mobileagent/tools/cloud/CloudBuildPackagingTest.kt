package com.mobileagent.tools.cloud

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 云端编译：打包规则纯逻辑（2026-11-09 P0）。
 *
 * 这些规则决定"哪些文件会离开用户手机"。写错会把构建产物、签名文件或本机路径传上去，
 * 所以单独锁定：排除目录、排除文件、zip 内路径分隔符。
 */
class CloudBuildPackagingTest {

    @Test
    fun `build outputs and vcs directories are excluded`() {
        listOf("build", ".gradle", ".git", ".idea", ".cxx", "node_modules", "__pycache__").forEach {
            assertTrue("目录 $it 必须被排除", cloudBuildExcludedDir(it))
        }
        listOf("app", "src", "gradle", "libs").forEach {
            assertFalse("源码目录 $it 不能被排除", cloudBuildExcludedDir(it))
        }
    }

    @Test
    fun `sensitive and binary files are excluded`() {
        listOf("local.properties", ".DS_Store", "app-debug.apk", "release.aab", "x.zip",
            "release.keystore", "debug.jks", "build.log", "heap.hprof").forEach {
            assertTrue("文件 $it 必须被排除", cloudBuildExcludedFile(it))
        }
        listOf("settings.gradle.kts", "build.gradle", "AndroidManifest.xml", "MainActivity.java",
            "gradle-wrapper.jar", "native-lib.c", "strings.xml").forEach {
            assertFalse("源码/配置 $it 不能被排除", cloudBuildExcludedFile(it))
        }
    }

    @Test
    fun `analysis mode allows apk samples but build mode still excludes them`() {
        assertFalse("构建模式必须排除 APK", cloudBuildAccepts("app-debug.apk", includeApk = false))
        assertTrue("APK 分析必须允许上传 APK", cloudBuildAccepts("app-debug.apk", includeApk = true))
        assertTrue("分析模式仍允许普通文件", cloudBuildAccepts("libnative.so", includeApk = true))
        assertTrue("分析模式仍允许普通文件", cloudBuildAccepts("classes.dex", includeApk = true))
        assertFalse("分析模式也不能放行密钥", cloudBuildAccepts("release.keystore", includeApk = true))
        assertFalse("分析模式也不能放行压缩包", cloudBuildAccepts("sample.zip", includeApk = true))
    }

    @Test
    fun `relative path inside zip always uses forward slash`() {
        val root = Files.createTempDirectory("kai-cloud-root").toFile()
        try {
            val nested = File(root, "app/src/main").apply { mkdirs() }
            val file = File(nested, "MainActivity.java").apply { writeText("class A {}") }
            val rel = cloudBuildRelPath(root, file)
            assertTrue("zip 内路径必须用 '/'：$rel", rel == "app/src/main/MainActivity.java")
            assertFalse(rel.contains('\\'))
        } finally {
            root.deleteRecursively()
        }
    }
}
