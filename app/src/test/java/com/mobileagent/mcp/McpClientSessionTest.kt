package com.mobileagent.mcp

import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MCP 会话常驻回归测试（用户要求：MCP 开着就一直开着，不要每次调用重新握手）。
 *
 * 用一个本地假服务器记录每个 JSON-RPC 方法被调用的次数：
 * - 多次 callTool / connect 只应该 initialize **一次**；
 * - ping 保活不该重建会话；
 * - 会话被服务器回收（404）时应该自动重建一次并重试成功，调用方无感。
 */
class McpClientSessionTest {

    private fun client() = McpClient(
        json = Json { ignoreUnknownKeys = true },
        http = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build(),
    )

    private fun url(server: FakeMcpServer) = "http://127.0.0.1:" + server.port + "/mcp"

    @Test
    fun reusesOneSessionAcrossCalls() {
        val server = FakeMcpServer()
        val c = client()
        runBlocking {
            repeat(3) {
                val result = c.callTool(url(server), emptyMap(), allowPrivate = true, toolName = "echo", argumentsJson = "{}")
                assertTrue("第 $it 次调用应该成功：${result.exceptionOrNull()?.message}", result.isSuccess)
            }
            val connect = c.connect(url(server), emptyMap(), allowPrivate = true)
            assertTrue(connect.isSuccess)
            assertEquals(1, connect.getOrThrow().tools.size)
        }
        assertEquals("只应该握手一次", 1, server.count("initialize"))
        assertEquals("三次工具调用", 3, server.count("tools/call"))
        assertEquals("一次工具列表", 1, server.count("tools/list"))
        assertEquals(1, c.sessionCount())
        server.close()
    }

    @Test
    fun keepAlivePingsWithoutRebuildingTheSession() {
        val server = FakeMcpServer()
        val c = client()
        runBlocking {
            assertTrue(c.callTool(url(server), emptyMap(), true, "echo", "{}").isSuccess)
            assertEquals(1, c.pingAll())
            assertEquals("保活不能把会话丢掉", 1, c.sessionCount())
            assertTrue(c.callTool(url(server), emptyMap(), true, "echo", "{}").isSuccess)
        }
        assertEquals(1, server.count("ping"))
        assertEquals("ping 之后仍是同一个会话", 1, server.count("initialize"))
        server.close()
    }

    @Test
    fun expiredSessionIsRebuiltOnceAndRetried() {
        val server = FakeMcpServer()
        val c = client()
        runBlocking {
            assertTrue(c.callTool(url(server), emptyMap(), true, "echo", "{}").isSuccess)
            // 服务器重启：下一次带旧会话 id 的请求被拒（404），之后恢复正常
            server.rejectSessionRequests = 1
            val retried = c.callTool(url(server), emptyMap(), true, "echo", "{}")
            assertTrue("应自动重建会话并重试成功：${retried.exceptionOrNull()?.message}", retried.isSuccess)
        }
        assertEquals("重建一次", 2, server.count("initialize"))
        // 第一次调用 1 次 + 被会话失效拒掉 1 次 + 重建后重试 1 次
        assertEquals("一次成功 + 一次被拒 + 一次重试", 3, server.count("tools/call"))
        server.close()
    }

    @Test
    fun forgetDropsTheSession() {
        val server = FakeMcpServer()
        val c = client()
        runBlocking {
            assertTrue(c.callTool(url(server), emptyMap(), true, "echo", "{}").isSuccess)
            c.forget(url(server), emptyMap())
            assertEquals(0, c.sessionCount())
            assertTrue(c.callTool(url(server), emptyMap(), true, "echo", "{}").isSuccess)
        }
        assertEquals(2, server.count("initialize"))
        server.close()
    }

    /** 极简 Streamable-HTTP MCP 服务器（每个请求一个新连接，响应后关闭）。 */
    private class FakeMcpServer {
        private val server = ServerSocket(0)
        val port: Int = server.localPort
        private val methods: MutableList<String> = Collections.synchronizedList(ArrayList())

        /** 大于 0 时：带 Mcp-Session-Id 的请求被拒（模拟会话被回收），每拒一次减一。 */
        @Volatile
        var rejectSessionRequests = 0

        private val thread = Thread { acceptLoop() }

        init {
            thread.isDaemon = true
            thread.start()
        }

        fun count(method: String): Int = methods.count { it == method }

        fun close() {
            runCatching { server.close() }
        }

        private fun acceptLoop() {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (t: Throwable) {
                    return
                }
                try {
                    handle(socket)
                } catch (t: Throwable) {
                    // 单个请求出错不影响后续
                } finally {
                    runCatching { socket.close() }
                }
            }
        }

        private fun handle(socket: Socket) {
            val input = socket.getInputStream().bufferedReader(Charsets.UTF_8)
            input.readLine() ?: return
            var contentLength = 0
            var sessionId: String? = null
            while (true) {
                val line = input.readLine() ?: break
                if (line.isEmpty()) break
                val lower = line.lowercase()
                if (lower.startsWith("content-length:")) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
                if (lower.startsWith("mcp-session-id:")) {
                    sessionId = line.substringAfter(":").trim()
                }
            }
            val body = CharArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = input.read(body, read, contentLength - read)
                if (n < 0) break
                read += n
            }
            val text = String(body, 0, read)
            val method = methodOf(text)
            methods.add(method)

            when {
                method == "initialize" -> write(socket, "200 OK", INIT_RESULT, "sess-1")
                method == "notifications/initialized" -> write(socket, "202 Accepted", "", null)
                method == "ping" -> write(socket, "200 OK", PING_RESULT, null)
                rejectSessionRequests > 0 && sessionId != null -> {
                    rejectSessionRequests -= 1
                    write(socket, "404 Not Found", SESSION_GONE, null)
                }
                method == "tools/list" -> write(socket, "200 OK", TOOLS_RESULT, null)
                method == "tools/call" -> write(socket, "200 OK", CALL_RESULT, null)
                else -> write(socket, "200 OK", EMPTY_RESULT, null)
            }
        }

        private fun methodOf(body: String): String {
            val key = "\"method\":\""
            val start = body.indexOf(key)
            if (start < 0) return ""
            val from = start + key.length
            val end = body.indexOf('"', from)
            return if (end < 0) "" else body.substring(from, end)
        }

        private fun write(socket: Socket, status: String, body: String, sessionHeader: String?) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            val headers = StringBuilder()
            headers.append("HTTP/1.1 ").append(status).append("\r\n")
            if (body.isNotEmpty()) headers.append("Content-Type: application/json\r\n")
            if (sessionHeader != null) headers.append("Mcp-Session-Id: ").append(sessionHeader).append("\r\n")
            headers.append("Content-Length: ").append(bytes.size).append("\r\n")
            headers.append("Connection: close\r\n\r\n")
            val out = socket.getOutputStream()
            out.write(headers.toString().toByteArray(Charsets.UTF_8))
            if (bytes.isNotEmpty()) out.write(bytes)
            out.flush()
        }
    }

    private companion object {
        const val INIT_RESULT =
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"serverInfo\":{\"name\":\"fake\"}}}"
        const val TOOLS_RESULT =
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":[{\"name\":\"echo\",\"description\":\"e\",\"inputSchema\":{\"type\":\"object\"}}]}}"
        const val CALL_RESULT =
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}}"
        const val PING_RESULT = "{\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{}}"
        const val EMPTY_RESULT = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}"
        const val SESSION_GONE =
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"error\":{\"code\":-32001,\"message\":\"Session not found\"}}"
    }
}
