package com.mobileagent.ui.settings

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「API Key 可见性」接线守卫（2026-11-16 用户要求）：
 * 进入供应商详情时 Key 要预填并可点眼睛显示/隐藏，而不是保存后变成空白。
 *
 * 这里做源码级接线断言（与 ModeCardUiWiringTest 同套路）：编译通过但接线丢了 = 用户又看不到 Key。
 */
class KeyVisibilityWiringTest {

    private val viewModel: String = File(
        "src/main/java/com/mobileagent/ui/settings/SettingsViewModel.kt",
    ).readText()

    private val screen: String = File(
        "src/main/java/com/mobileagent/ui/settings/SettingsSubpages.kt",
    ).readText()

    @Test
    fun `provider form prefills the saved key`() {
        assertTrue(
            "selectProvider 应把已保存的 Key 预填进表单（否则保存后又变空白）",
            viewModel.contains("apiKeyInput = key.orEmpty()"),
        )
        assertTrue(
            "未保存改动判断应按 Key 内容比较，而不是「非空就算改了」",
            viewModel.contains("f.apiKeyInput != s.apiKey"),
        )
    }

    @Test
    fun `key field has an eye toggle`() {
        assertTrue(screen.contains("Icons.Default.Visibility"))
        assertTrue(screen.contains("Icons.Default.VisibilityOff"))
        assertTrue(
            "眼睛按钮要真的切换 visualTransformation",
            screen.contains("if (keyVisible)") &&
                screen.contains("VisualTransformation.None"),
        )
    }

    @Test
    fun `saving keeps the key text visible in form`() {
        assertTrue(
            "保存后不要把输入框清空（用户要能继续看到已配置的 Key）",
            viewModel.contains("apiKeyInput = f.apiKeyInput"),
        )
    }
}
