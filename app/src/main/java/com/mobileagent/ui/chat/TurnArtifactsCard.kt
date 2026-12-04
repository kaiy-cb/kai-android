package com.mobileagent.ui.chat

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.agent.artifacts.TurnArtifactFile
import com.mobileagent.agent.artifacts.TurnArtifacts
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 与 FileChanges.kt 同一套绿色语义（新增/交付）。 */
private val ArtifactGreen = Color(0xFF2E7D32)

/**
 * 一轮任务的「交付 / 改动」卡片（P0.3）—— 聊天消息流末尾的结论条。
 *
 * 为什么需要：本轮交付了什么、改了哪些文件，现在**已经算出来了**（present 工具 + 工作区追踪），
 * 但过去只写进会话事件日志，用户只能从一堆工具卡里猜。这里把结论端到用户面前：
 * 默认收起一行（标题 = 交付数 / 改动数 / 累计增删行），想看细节再点开。
 *
 * 视觉语言与 [FileChangesStrip] 完全一致（surfaceVariant 0.35f + 10dp 圆角 + labelSmall +
 * 等宽短路径；绿=新增/交付，error=删除），不引入渐变/发光/大圆角这类模板味（R12）。
 * 文案只用用户能看懂的信息，不暴露内部字段名/事件名/日志细节（R12）。
 */
@Composable
internal fun TurnArtifactsCard(artifacts: TurnArtifacts) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 换了一轮数据就重新收起：卡片默认只露一行标题，用户要的是"结论"，不是又一张大卡。
    var expanded by remember(artifacts) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                RoundedCornerShape(10.dp),
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Filled.Description,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                titleOf(artifacts),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                if (expanded) "收起" else "展开",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (expanded) {
            if (artifacts.presented.isNotEmpty()) {
                SectionLabel("交付文件")
                artifacts.presented.forEach { file ->
                    PresentedFileRow(
                        path = file.path,
                        description = file.description,
                        onOpen = {
                            openArtifact(context, scope, absolutePathOf(file.path, artifacts.cwd))
                        },
                    )
                }
            }
            if (artifacts.files.isNotEmpty()) {
                SectionLabel("改动文件")
                artifacts.files.forEach { file ->
                    ChangedFileRow(
                        file = file,
                        onOpen = {
                            openArtifact(context, scope, absolutePathOf(file.path, artifacts.cwd))
                        },
                    )
                }
                // 改动文件超过带上限时如实说明（不假装全都在这里）。
                if (artifacts.total > artifacts.files.size) {
                    Text(
                        "另有 ${artifacts.total - artifacts.files.size} 个改动文件未显示",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** 一条交付文件：等宽短路径 + 模型给的说明（说明是给用户看的，不加任何前缀）。 */
@Composable
private fun PresentedFileRow(
    path: String,
    description: String?,
    onOpen: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(vertical = 4.dp),
    ) {
        Text(
            FileChangeDigest.shortName(path),
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!description.isNullOrBlank()) {
            Text(
                description,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 一条改动文件：动作（新增/修改/删除）+ 等宽短路径 + 增删行数；二进制/超大额外标记。 */
@Composable
private fun ChangedFileRow(
    file: TurnArtifactFile,
    onOpen: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val action = actionOf(file)
        Text(
            action.label,
            style = MaterialTheme.typography.labelSmall,
            color = when (action) {
                ArtifactAction.CREATE -> ArtifactGreen
                ArtifactAction.DELETE -> MaterialTheme.colorScheme.error
                ArtifactAction.MODIFY -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Spacer(Modifier.width(6.dp))
        Text(
            FileChangeDigest.shortName(file.path),
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (file.binary || file.oversized) {
            Spacer(Modifier.width(6.dp))
            Text(
                if (file.binary) "二进制" else "超大",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (file.added > 0) {
            Spacer(Modifier.width(6.dp))
            Text(
                "+${file.added}",
                style = MaterialTheme.typography.labelSmall,
                color = ArtifactGreen,
                fontFamily = FontFamily.Monospace,
            )
        }
        if (file.deleted > 0) {
            Spacer(Modifier.width(4.dp))
            Text(
                "−${file.deleted}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 2.dp),
    )
}

/** 标题行：`交付 N 个文件 · 改动 M 个文件 · +A −D`（没有的段不出现）。 */
private fun titleOf(artifacts: TurnArtifacts): String {
    val parts = ArrayList<String>(3)
    if (artifacts.presented.isNotEmpty()) parts += "交付 ${artifacts.presented.size} 个文件"
    val changedCount = if (artifacts.total > 0) artifacts.total else artifacts.files.size
    if (changedCount > 0) parts += "改动 $changedCount 个文件"
    if (artifacts.added > 0 || artifacts.deleted > 0) {
        parts += "+${artifacts.added} −${artifacts.deleted}"
    }
    // 正常不会为空（空产物整卡不渲染）；留个兜底，绝不画出一行空白。
    return parts.joinToString(" · ").ifBlank { "本轮改动" }
}

private enum class ArtifactAction(val label: String) {
    CREATE("新增"),
    MODIFY("修改"),
    DELETE("删除"),
}

/**
 * 动作按增删行数归一。
 *
 * 为什么是近似：`git diff --numstat` 只给每个文件增/删多少行，**没有"新增文件/修改/删除文件"动作位**
 * （纯追加的修改与新建文件同形；纯删行的修改与删除文件同形）。这里按最可读的形状呈现，
 * 不编造数据里没有的第三种事实；二进制/超大文件额外标记。
 */
private fun actionOf(file: TurnArtifactFile): ArtifactAction = when {
    file.added > 0 && file.deleted == 0L -> ArtifactAction.CREATE
    file.deleted > 0 && file.added == 0L -> ArtifactAction.DELETE
    else -> ArtifactAction.MODIFY
}

/** 改动文件是相对工作区路径：用本轮 cwd 拼绝对路径；拼不出就返回 null（点开时提示，不崩）。 */
private fun absolutePathOf(path: String, cwd: String?): String? {
    if (path.isBlank()) return null
    if (File(path).isAbsolute) return path
    val root = cwd?.takeIf { it.isNotBlank() } ?: return null
    return File(root, path).absolutePath
}

/**
 * 点开一个文件：交给 [FileOpen]（失败会给出可操作提示）。
 * 文件可能已被删除/无权限（例如删除类改动），失败只 Toast，绝不崩。
 */
private fun openArtifact(context: Context, scope: CoroutineScope, path: String?) {
    if (path == null) {
        Toast.makeText(context, "找不到这个文件的位置", Toast.LENGTH_SHORT).show()
        return
    }
    scope.launch {
        val opened = runCatching { FileOpen.open(context, path) }.getOrDefault(false)
        if (!opened) {
            Toast.makeText(context, "打不开这个文件（可能已删除或没有访问权限）", Toast.LENGTH_SHORT).show()
        }
    }
}
