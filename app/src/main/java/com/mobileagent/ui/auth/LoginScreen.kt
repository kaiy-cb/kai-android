package com.mobileagent.ui.auth

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mobileagent.R
import com.mobileagent.ui.components.KaiBanner
import com.mobileagent.ui.components.KaiBannerLevel
import com.mobileagent.ui.components.KaiButton
import com.mobileagent.ui.theme.Radius
import com.mobileagent.ui.theme.Space

/**
 * 登录 / 注册页（启动登录门的整屏内容）。
 *
 * 登录成功后由 [onDone] 交给启动分流决定去向（第一次 → 开箱向导；老用户 → 会话列表）——
 * 本页不关心"去哪"，只负责"把账号验证过"。
 * 协议同意是提交前置（用户要求）：勾选后可点开全文查看。
 *
 * 视觉：品牌行（图标 + 一句具体口号）+ 56dp 表单字段 + 52dp 全宽主按钮；
 * 错误与协议提示用横幅，不再铺渐变/玻璃背景。
 */
@Composable
fun LoginScreen(
    onDone: () -> Unit,
    viewModel: LoginViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var passwordVisible by rememberSaveable { mutableStateOf(false) }
    var confirmationVisible by rememberSaveable { mutableStateOf(false) }
    var showContact by rememberSaveable { mutableStateOf(false) }

    // 登录/注册成功 → 先消费信号（防重复触发），再交给分流转发去向
    LaunchedEffect(state.done) {
        if (state.done) {
            viewModel.consumeDone()
            onDone()
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.l),
        ) {
            Spacer(Modifier.height(Space.xxl))

            // ---------- 品牌行 ----------
            Row(verticalAlignment = Alignment.CenterVertically) {
                // 品牌块统一用 ic_brand_kai（与桌面图标同观感，见该资产注释）
                Image(
                    painter = painterResource(R.drawable.ic_brand_kai),
                    contentDescription = null,
                    modifier = Modifier.size(44.dp),
                )
                Spacer(Modifier.width(Space.m))
                Column {
                    Text(text = "KAI", style = MaterialTheme.typography.titleLarge)
                    Text(
                        text = "说清目标，它在手机上替你做完并交出结果",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(Space.xl))
            Text(
                text = if (state.registerMode) "创建账号" else "登录",
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(Space.xs))
            Text(
                text = if (state.registerMode) {
                    "注册后先配置模型，就能开始发任务。"
                } else {
                    "登录后继续你上次的任务。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(Space.xl))

            // ---------- 表单 ----------
            OutlinedTextField(
                value = state.email,
                onValueChange = viewModel::updateEmail,
                label = { Text("邮箱") },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                singleLine = true,
                enabled = !state.busy,
                shape = RoundedCornerShape(Radius.m),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
            )
            Spacer(Modifier.height(Space.m))
            OutlinedTextField(
                value = state.password,
                onValueChange = viewModel::updatePassword,
                label = { Text(if (state.registerMode) "密码（至少 8 位）" else "密码") },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                singleLine = true,
                enabled = !state.busy,
                shape = RoundedCornerShape(Radius.m),
                visualTransformation = if (passwordVisible) {
                    androidx.compose.ui.text.input.VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                trailingIcon = {
                    IconButton(
                        onClick = { passwordVisible = !passwordVisible },
                        enabled = !state.busy,
                    ) {
                        Icon(
                            imageVector = if (passwordVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = if (passwordVisible) "隐藏密码" else "显示密码",
                        )
                    }
                },
            )
            if (state.registerMode) {
                Spacer(Modifier.height(Space.m))
                OutlinedTextField(
                    value = state.confirm,
                    onValueChange = viewModel::updateConfirm,
                    label = { Text("确认密码") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    singleLine = true,
                    enabled = !state.busy,
                    shape = RoundedCornerShape(Radius.m),
                    visualTransformation = if (confirmationVisible) {
                        androidx.compose.ui.text.input.VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(
                            onClick = { confirmationVisible = !confirmationVisible },
                            enabled = !state.busy,
                        ) {
                            Icon(
                                imageVector = if (confirmationVisible) {
                                    Icons.Filled.VisibilityOff
                                } else {
                                    Icons.Filled.Visibility
                                },
                                contentDescription = if (confirmationVisible) "隐藏确认密码" else "显示确认密码",
                            )
                        }
                    },
                )
                // 人机校验（服务端开关打开时才出现）：防机器人刷号
                if (state.turnstileRequired) {
                    Spacer(Modifier.height(Space.s))
                    TurnstileWidget(
                        siteKey = com.mobileagent.data.remote.KaiAccountClient.TURNSTILE_SITE_KEY,
                        onToken = viewModel::updateTurnstileToken,
                    )
                }
            }

            // ---------- 协议同意（提交前置） ----------
            Spacer(Modifier.height(Space.m))
            val linkColor = MaterialTheme.colorScheme.primary
            val agreementText = buildAnnotatedString {
                append("我已阅读并同意 ")
                withLink(
                    LinkAnnotation.Clickable(
                        tag = "user_agreement",
                        styles = TextLinkStyles(style = SpanStyle(color = linkColor)),
                        linkInteractionListener = {
                            viewModel.requestLegal(com.mobileagent.data.legal.LegalKind.USER_AGREEMENT)
                        },
                    ),
                ) { append("《用户协议》") }
                append(" 与 ")
                withLink(
                    LinkAnnotation.Clickable(
                        tag = "privacy_policy",
                        styles = TextLinkStyles(style = SpanStyle(color = linkColor)),
                        linkInteractionListener = {
                            viewModel.requestLegal(com.mobileagent.data.legal.LegalKind.PRIVACY)
                        },
                    ),
                ) { append("《隐私政策》") }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Checkbox(
                    checked = state.agreed,
                    onCheckedChange = viewModel::setAgreed,
                    enabled = !state.busy,
                )
                Text(
                    text = agreementText,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
            }
            if (!state.agreed) {
                Spacer(Modifier.height(Space.s))
                KaiBanner(
                    level = KaiBannerLevel.Info,
                    text = "勾选同意后即可登录 / 注册。",
                )
            }

            state.error?.let { message ->
                Spacer(Modifier.height(Space.m))
                KaiBanner(level = KaiBannerLevel.Danger, text = message)
            }
            Spacer(Modifier.height(Space.l))
        }

        // ---------- 底部固定操作 ----------
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.l, vertical = Space.m),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            KaiButton(
                text = if (state.registerMode) "注册并登录" else "登录",
                onClick = viewModel::submit,
                enabled = state.submitEnabled,
                loading = state.busy,
                modifier = Modifier.fillMaxWidth(),
            )
            TextButton(onClick = viewModel::toggleMode, modifier = Modifier.fillMaxWidth()) {
                Text(if (state.registerMode) "已有账号？去登录" else "没有账号？注册新账号")
            }
            // 开源客户端默认不带账号服务：这里给用户一个明确解释，避免误以为是网络故障。
            TextButton(onClick = { showContact = true }, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "为什么登录不可用？",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    // 账号服务说明弹窗
    if (showContact) {
        AlertDialog(
            onDismissRequest = { showContact = false },
            title = { Text("账号服务未配置") },
            text = {
                Column {
                    Text(
                        "这是 KAI 的开源客户端，仓库本身不包含账号/会员后端。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(Space.s))
                    Text(
                        "自行构建时用 -PkaiServerBase=https://你的后端 注入服务地址即可启用登录；" +
                            "只想用模型对话，可以跳过登录，在「设置 → 模型与渠道」里填自己的 API Key。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showContact = false }) { Text("知道了") }
            },
        )
    }

    // 协议全文（弹窗，可滚动）
    state.legalText?.let { text ->
        AlertDialog(
            onDismissRequest = viewModel::dismissLegal,
            title = { Text(if (state.showingPrivacy) "隐私政策" else "用户协议") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(text, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = viewModel::dismissLegal) { Text("我知道了") }
            },
        )
    }
}
