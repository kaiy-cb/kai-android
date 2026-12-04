package com.mobileagent.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * 切到「完全同意」之前的风险确认。
 *
 * 用户明确要求：选这个档位时必须把**好处和坏处都摆出来再让他决定**——
 * 完全同意 = 之后所有操作不再逐条询问，删除、改系统、动 root 环境都直接执行，
 * 切错档位的代价不可撤销，所以这**一步本身**必须先确认一次。
 *
 * 两个入口（对话页权限面板、设置页权限 chip）共用这一份文案，避免两处说法漂移。
 */
@Composable
fun YoloConfirmDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("切到「完全同意」？") },
        text = {
            Column {
                Text("好处", style = MaterialTheme.typography.labelLarge)
                Text(
                    "· 每个操作不再逐条询问，KAI 连续执行，长任务更快，少点很多次「允许」",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                Text("坏处", style = MaterialTheme.typography.labelLarge)
                Text(
                    "· 所有操作直接执行：删除文件、改系统设置、卸载/停用应用、发送消息给他人、动 root 环境……\n" +
                        "· 执行后大多不能撤销；KAI 判断错时，你没有机会拦住它",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                Text("兜底", style = MaterialTheme.typography.labelLarge)
                Text(
                    "· 你在设置里标记为拦截的操作仍然会被拦（这个档位也拦）\n" +
                        "· 随时可以切回「逐次询问」或「自动审核」",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "拿不准就先留在「自动审核」：界面操作、下载、写文件不打扰你，危险命令照常问。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("我了解风险，切换", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
