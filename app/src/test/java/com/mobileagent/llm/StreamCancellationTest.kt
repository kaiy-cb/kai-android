package com.mobileagent.llm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket

/**
 * 停止失效回归测试：
 * 服务端持续发 SSE 数据后保持连接打开（不关闭），
 * 客户端 collect 到一半被 cancel —— 必须立刻退出，不能被阻塞的 socket 读卡住。
 */
class StreamCancellationTest {

    @Test
    fun `cancelling a stalled stream returns immediately`() {
        val server = ServerSocket(0)
        val port = server.localPort
        val serverThread = Thread {
            runCatching {
                val socket: Socket = server.accept()
                socket.getOutputStream().write(
                    (
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/event-stream\r\n" +
                            "Connection: keep-alive\r\n\r\n" +
                            "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\n"
                        ).toByteArray(),
                )
                socket.getOutputStream().flush()
                // 之后什么都不发，也不关连接 —— 模拟模型思考 / mock keep-alive
                Thread.sleep(30_000)
                socket.close()
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val client = com.mobileagent.llm.openai.OpenAiClient(
            json = kotlinx.serialization.json.Json,
            http = OkHttpClient.Builder()
                .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
                .build(),
        )
        val config = LlmConfig(
            baseUrl = "http://127.0.0.1:$port/v1",
            apiKey = "",
            model = "mock",
            protocol = ProviderProtocol.OPENAI,
        )

        val started = System.currentTimeMillis()
        runBlocking {
            val job = launch(Dispatchers.IO) {
                client.streamChat(
                    config,
                    emptyList<LlmMessage>(),
                    emptyList<LlmToolDef>(),
                ).collect { }
            }
            delay(1500) // 等连接建立并读完第一段数据，进入阻塞读
            val cancelStart = System.currentTimeMillis()
            withTimeout(3_000) {
                job.cancelAndJoin() // 超过 3 秒还退不出来就是失败
            }
            val cancelCost = System.currentTimeMillis() - cancelStart
            println("cancel cost = ${cancelCost}ms")
            assertTrue("取消后 ${cancelCost}ms 才退出（阻塞读未被切断）", cancelCost < 2500)
        }
        val total = System.currentTimeMillis() - started
        println("total = ${total}ms")
        server.close()
    }
}
