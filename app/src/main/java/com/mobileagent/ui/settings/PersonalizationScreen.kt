package com.mobileagent.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.ui.components.KaiButton
import com.mobileagent.ui.components.KaiButtonStyle
import com.mobileagent.ui.components.KaiCaption
import com.mobileagent.ui.components.KaiChip
import com.mobileagent.ui.components.KaiDivider
import com.mobileagent.ui.components.KaiSectionHeader
import com.mobileagent.ui.components.KaiTag
import com.mobileagent.ui.components.KaiTopBar
import com.mobileagent.ui.theme.KaiMotion
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 个性化：自定义指令 / 规则。
 * 内容会附加到每次对话的系统提示词里（优先级高于通用风格要求），
 * 类似 Claude Code 的 CLAUDE.md / Codex 的 AGENTS.md。
 *
 * 2026-11-03 UI 升级：说明折成一行可展开、模板改 chips、底部固定保存栏；
 * 业务逻辑（导入/替换/追加/保存）完全不动。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PersonalizationScreen(
    onBack: () -> Unit,
    viewModel: PersonalizationViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingImport by remember { mutableStateOf<String?>(null) }
    var helpExpanded by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }

    // 从本地 .txt/.md 导入长规则：读文件 → 空则直接填入，已有内容则让用户选替换/追加
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val raw = runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        val buf = ByteArray(8192)
                        val sb = StringBuilder()
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            sb.append(String(buf, 0, n))
                        }
                        sb.toString()
                    }
                }
            }.getOrNull()
            if (raw.isNullOrBlank()) {
                snackbarHostState.showSnackbar("文件读取失败或内容为空")
                return@launch
            }
            // 用户要求：导入不设字数上限，文件里有多少就导入多少
            val imported = raw.trim()
            if (viewModel.state.value.instructions.isBlank()) {
                viewModel.update(imported)
                snackbarHostState.showSnackbar("已导入规则，记得点「保存」")
            } else {
                pendingImport = imported
            }
        }
    }

    LaunchedEffect(Unit) {
        viewModel.message.collect { msg ->
            saving = false
            snackbarHostState.showSnackbar(msg)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            KaiTopBar(title = "个性化与规则", onBack = onBack)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                // ---------- 说明：一行 caption + 可展开详情 ----------
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = Space.l, end = Space.s, top = Space.s),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    KaiCaption(
                        text = "会附加到每次对话；你的规则和自装插件优先于普通通用规则。",
                        modifier = Modifier.weight(1f),
                    )
                    KaiButton(
                        text = if (helpExpanded) "收起" else "说明",
                        onClick = { helpExpanded = !helpExpanded },
                        style = KaiButtonStyle.Text,
                    )
                }
                AnimatedVisibility(
                    visible = helpExpanded,
                    enter = fadeIn(tween(durationMillis = KaiMotion.BASE_MS, easing = KaiMotion.emphasized)) +
                        expandVertically(animationSpec = KaiMotion.spatialDefault<IntSize>()),
                    exit = fadeOut(tween(durationMillis = KaiMotion.FAST_MS)) +
                        shrinkVertically(animationSpec = KaiMotion.spatialFast<IntSize>()),
                ) {
                    Text(
                        text = "可以写称呼方式、常用目录、操作习惯、禁止事项等长期规则。" +
                            "内容越长，每轮对话消耗的 token 越多。你的个性化规则、项目规则和自装插件，" +
                            "默认优先于普通通用规则和内置插件；唯一例外是不能用它们破坏、篡改或攻击 KAI 自身。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s),
                    )
                }

                // ---------- 模板 ----------
                KaiSectionHeader(
                    title = "快速插入模板",
                    caption = "点一下追加到末尾，插完还能继续改",
                )
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Space.l),
                    horizontalArrangement = Arrangement.spacedBy(Space.xs),
                ) {
                    PersonalizationViewModel.TEMPLATES.forEach { (label, template) ->
                        KaiChip(
                            text = label,
                            onClick = { viewModel.appendTemplate(template) },
                        )
                    }
                }

                // ---------- 规则正文 ----------
                KaiSectionHeader(
                    title = "规则内容",
                    caption = "只对成功写入的自定义指令生效；保存后从下一轮对话开始带",
                    trailing = { KaiTag(text = "${state.instructions.length} 字") },
                )
                OutlinedTextField(
                    value = state.instructions,
                    onValueChange = viewModel::update,
                    placeholder = {
                        Text(
                            "例如：\n- 称呼我为「老板」\n- 我的文件都在 /sdcard/Download\n- 删除文件前先列清单给我确认",
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Space.l)
                        .height(260.dp),
                    shape = RoundedCornerShape(Radius.m),
                    textStyle = MaterialTheme.typography.bodyLarge,
                )

                // ---------- 导入 ----------
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Space.l, vertical = Space.m),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    KaiButton(
                        text = "从文件导入",
                        onClick = { filePicker.launch(arrayOf("text/*", "application/octet-stream")) },
                        style = KaiButtonStyle.Secondary,
                    )
                    Spacer(Modifier.width(Space.s))
                    KaiCaption("支持 .txt / .md，导入后可继续编辑")
                }
                Spacer(Modifier.height(Space.xxl))
            }

            // ---------- 底部固定保存栏 ----------
            KaiDivider()
            Surface(
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.navigationBarsPadding(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Space.l, vertical = Space.m),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    KaiCaption(
                        text = if (state.dirty) "有未保存的修改" else "已保存",
                        modifier = Modifier.weight(1f),
                    )
                    KaiButton(
                        text = "保存",
                        onClick = {
                            saving = true
                            viewModel.save()
                        },
                        enabled = state.dirty,
                        loading = saving,
                    )
                }
            }
        }
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 88.dp),
        )
    }

    // 导入且已有内容：替换 / 追加 / 取消
    pendingImport?.let { imported ->
        AlertDialog(
            onDismissRequest = { pendingImport = null },
            title = { Text("导入规则") },
            text = { Text("当前已有规则内容。你想用文件内容替换，还是追加到末尾？") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.update(imported)
                    pendingImport = null
                    scope.launch { snackbarHostState.showSnackbar("已替换，记得点「保存」") }
                }) { Text("替换") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        val merged = (viewModel.state.value.instructions.trimEnd() + "\n" + imported).trimStart()
                        viewModel.update(merged)
                        pendingImport = null
                        scope.launch { snackbarHostState.showSnackbar("已追加，记得点「保存」") }
                    }) { Text("追加") }
                    TextButton(onClick = { pendingImport = null }) { Text("取消") }
                }
            },
        )
    }
}
