package com.mobileagent.data.remote

import java.io.File
import java.net.URI
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 「从链接 / 仓库安装」的下载层：把 [RemotePackage] 解析出来的地址抓下来。
 * 支持 http(s)、file:// 与手机上的绝对路径（用户自己下载好的 zip 也能装）。
 */
@Singleton
class RemoteInstaller @Inject constructor(
    private val client: OkHttpClient,
) {

    class InstallException(message: String) : Exception(message)

    /** 下载结果：zip → 多个文本文件；单个文件 → 一条。 */
    data class Loaded(val source: String, val files: Map<String, String>)

    suspend fun load(input: String): Loaded = withContext(Dispatchers.IO) {
        val urls = RemotePackage.candidates(input)
        if (urls.isEmpty()) {
            throw InstallException("看不懂这个地址：可以填 owner/repo、仓库链接、zip 直链，或手机上的文件路径")
        }
        var lastError: String? = null
        for (url in urls) {
            try {
                val bytes = readBytes(url)
                if (RemotePackage.isZip(bytes)) {
                    val files = RemotePackage.unzip(bytes)
                    if (files.isEmpty()) throw InstallException("压缩包里没有可识别的文本文件")
                    return@withContext Loaded(url, files)
                }
                val name = url.substringAfterLast('/').substringBefore('?').ifBlank { "downloaded.md" }
                return@withContext Loaded(url, mapOf(name to bytes.toString(Charsets.UTF_8)))
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
            }
        }
        throw InstallException("下载失败：$lastError")
    }

    private fun readBytes(url: String): ByteArray {
        // 本地文件分支**也要限长**（原来直接 readBytes()，一个 2GB 的文件就进内存了）
        if (url.startsWith("file://") || url.startsWith("/")) {
            val file = if (url.startsWith("file://")) File(URI(url)) else File(url)
            if (!file.isFile) throw InstallException("文件不存在：" + file.absolutePath)
            if (file.length() > MAX_BYTES) {
                throw InstallException("文件太大（" + (file.length() / 1024 / 1024) + "MB，上限 12MB）")
            }
            return file.readBytes()
        }
        val request = Request.Builder().url(url).header("User-Agent", "MobileAgent/1.0").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw InstallException("HTTP " + response.code)
            val body = response.body ?: throw InstallException("空响应")
            // 预检：Content-Length 在 chunked 编码下是 -1，所以**不能只靠它**
            if (body.contentLength() > MAX_BYTES) throw InstallException("文件太大（上限 12MB）")
            // 真正可靠的是边读边计数：原来用 body.bytes() 会把整个响应先读进内存
            // （OkHttp 自己的注释就写着 may trigger an OutOfMemoryError）
            return readCapped(body.byteStream(), MAX_BYTES)
        }
    }

    /** 边读边计数，超限即断——绝不把整个响应读进内存。 */
    private fun readCapped(input: java.io.InputStream, max: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        input.use { stream ->
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                total += n
                if (total > max) throw InstallException("文件太大（读到 " + (total / 1024 / 1024) + "MB 时中断，上限 12MB）")
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    private companion object {
        const val MAX_BYTES = 12 * 1024 * 1024L
    }
}
