package com.mobileagent.tools

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ThreadContextElement

/**
 * 当前任务的工作区目录（会话级）。
 *
 * 由 AgentLoop 在每次运行开始时设置，供文件/终端工具作为默认工作目录使用；
 * 通过 coroutine context 传递，多个会话并行时各自看到自己的工作区。
 */
object WorkspaceHolder {

    private val current = ThreadLocal<String?>()

    private class Element(private val value: String?) :
        ThreadContextElement<String?>,
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Element>

        override fun updateThreadContext(context: CoroutineContext): String? {
            val previous = current.get()
            current.set(value)
            return previous
        }

        override fun restoreThreadContext(context: CoroutineContext, oldState: String?) {
            current.set(oldState)
        }
    }

    fun coroutineContext(path: String?): CoroutineContext =
        Element(path?.trim()?.takeIf { it.isNotBlank() })

    val workspace: String? get() = current.get()

    fun set(path: String?) {
        current.set(path?.trim()?.takeIf { it.isNotBlank() })
    }

    fun clear() {
        current.remove()
    }
}
