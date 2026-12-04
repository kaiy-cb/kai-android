package com.mobileagent.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.data.settings.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@HiltViewModel
class PersonalizationViewModel @Inject constructor(
    private val settings: SettingsRepository,
) : ViewModel() {

    data class State(
        val instructions: String = "",
        val saved: String = "",
        val loaded: Boolean = false,
    ) {
        val dirty: Boolean get() = instructions != saved
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private val _message = MutableSharedFlow<String>()
    val message: SharedFlow<String> = _message

    init {
        viewModelScope.launch {
            val current = settings.settings.first().customInstructions
            _state.value = State(instructions = current, saved = current, loaded = true)
        }
    }

    fun update(value: String) = _state.update { it.copy(instructions = value) }

    fun save() {
        val text = _state.value.instructions
        viewModelScope.launch {
            settings.setCustomInstructions(text)
            _state.update { it.copy(saved = text) }
            _message.emit(if (text.isBlank()) "已清空自定义指令" else "已保存，将在下次对话生效")
        }
    }

    fun appendTemplate(template: String) {
        val current = _state.value.instructions.trimEnd()
        val next = if (current.isEmpty()) template else "$current\n$template"
        _state.update { it.copy(instructions = next) }
    }

    companion object {
        val TEMPLATES: List<Pair<String, String>> = listOf(
            "称呼与语言" to "- 称呼我为「老板」；默认用中文回复。",
            "常用目录" to "- 我的文件通常在 /sdcard/Download 和我自己的项目目录 /sdcard/Projects。",
            "操作习惯" to "- 做任何删除操作前必须逐一列出将被删除的文件让我确认。\n- 回复尽量简短，先给结论。",
            "禁止事项" to "- 不要在我没有明确要求时发送任何消息或安装任何应用。",
        )
    }
}
