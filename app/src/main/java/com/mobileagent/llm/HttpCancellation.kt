package com.mobileagent.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 让阻塞式 OkHttp 调用可以被协程取消。
 *
 * 背景：SSE 流式读取是阻塞 IO（readUtf8Line），协程取消只能打断「挂起点」，
 * 打不断已经阻塞在 socket 读上的线程——推理模型深度思考期间长时间不吐数据，
 * 用户点「停止」会毫无反应（表现为卡死）。
 *
 * 方案：起一个看门狗子协程挂在 awaitCancellation 上。父协程被取消的瞬间，
 * 子协程同步收到取消 → catch 里立即 cancel() 底层连接 → OkHttp 主动断开 socket，
 * 让阻塞中的 read 抛 IOException 立刻返回。
 */
suspend fun <T> Call.executeCancellable(block: suspend (Response) -> T): T = coroutineScope {
    val call = this@executeCancellable
    val watchdog = launch {
        try {
            awaitCancellation()
        } catch (ce: CancellationException) {
            call.cancel()
        }
    }
    try {
        val response = suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            try {
                cont.resume(execute())
            } catch (t: Throwable) {
                cont.resumeWithException(t)
            }
        }
        response.use { block(it) }
    } catch (t: Throwable) {
        // 若因任务取消导致连接被切断，转成正常的 CancellationException 而不是 IOException
        currentCoroutineContext().ensureActive()
        throw t
    } finally {
        watchdog.cancel()
    }
}
