
package com.mobileagent.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.mobileagent.ui.chat.MarkdownText

/**
 * 「能做什么？使用帮助」：一份新手能直接看懂的能力清单。
 *
 * 为什么放这里（体检结论）：用户不知道这个 App 到底能干嘛，空会话页只有几条随机示例，
 * 设置里又全是配置项——缺一个"总览 + 例子"的地方。纯展示，点击不会触发任何操作。
 */
@Composable
fun HelpDialog(onDismiss: () -> Unit) {
    val text = """
        # 能做什么
        ## 文件与终端
        - 查看、搜索、读写、下载文件；批量改名、整理目录
        - 跑 shell 命令、装工具；装了内置 Ubuntu 环境后可用完整 Linux 工具链（Python、编译器、apt）
        ## 操作手机界面
        - 读屏、点按、滑动、输入文字：用无障碍或 root（二选一，有 root 就不需要开无障碍）
        - 在微信、浏览器、地图等任意 App 里按你说的步骤操作
        ## 联网
        - 搜索资料、读网页正文、下载文件
        ## 可扩展
        - 技能：用 /技能名 调用可复用的领域步骤（支持导入 SKILL.md）
        - MCP 插件：连接外部工具服务器
        - 定时任务 / 通知触发：到点自动执行，或收到指定通知时执行
        - 子代理：让它自己跑一个只读调研小任务，不占主对话上下文
        ## 怎么开始（直接说目标就行）
        - 看看 /sdcard/Download 里有什么，把截图按日期整理好
        - 打开计算器算 123×456
        - 把这个网页整理成 Markdown 存到手机里
        - 查一下后台哪些应用在偷跑电
        ## 安全说明
        - 删除、装软件、改系统设置等危险操作会先弹确认
        - 在设置里标记为拦截的操作，任何权限档位都会被拦住
        - 不确定的岔路它会先问你，而不是自己猜
    """.trimIndent()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("KAI 能做什么") },
        text = {
            Column(
                modifier = Modifier
                    .height(440.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                MarkdownText(text = text, textStyle = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("知道了") }
        },
    )
}
