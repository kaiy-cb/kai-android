package com.mobileagent.util

import java.io.File
import java.nio.file.Files

/**
 * 避开 `File.list/listFiles` 的目录枚举。
 *
 * Android 的 `File.list` 曾在非法 UTF-8 文件名上触发 JNI `NewStringUTF` abort；
 * 这是进程级崩溃，不能靠 try/catch 后再回退。API 26 起可用的 NIO DirectoryStream
 * 在 Unix 上以原始字节构造 Path，不经过这条 JNI 字符串转换路径。
 *
 * 调用方仍使用 File，因此跳过无法无损转换为 File 的条目，避免替换字符指向另一个文件。
 * 不启动子进程，也不按换行拆文件名；目录流在成功或失败时都会关闭。
 */
object SafeFiles {

    /** 列出目录下可用 File 表示的条目；目录读取失败返回空数组。 */
    fun listFiles(dir: File?): Array<File> {
        if (dir == null) return emptyArray()
        return try {
            Files.newDirectoryStream(dir.toPath()).use { entries ->
                entries.mapNotNull { path ->
                    val file = path.toFile()
                    // Unix Path 保留原始字节；经过 File 字符串后必须仍是同一个路径。
                    file.takeIf { it.toPath() == path }
                }.toTypedArray()
            }
        } catch (_: Exception) {
            emptyArray()
        }
    }

    /** 只要名字（不需要 File 对象时用）。 */
    fun listNames(dir: File?): List<String> = listFiles(dir).map { it.name }

}


/**
 * 每层都通过 [SafeFiles.listFiles] 读取，避免 `walkTopDown()` 使用 File.listFiles。
 * 无法无损转换为 File 的名字会被跳过，读取失败的目录不会继续深入。
 *
 * @param maxDepth 最大深度（限制软链接环或超深目录的递归）
 */
fun walkSafe(root: File?, maxDepth: Int = 8): Sequence<File> = sequence {
    if (root == null || maxDepth < 0) return@sequence
    for (child in SafeFiles.listFiles(root)) {
        yield(child)
        if (child.isDirectory) yieldAll(walkSafe(child, maxDepth - 1))
    }
}
