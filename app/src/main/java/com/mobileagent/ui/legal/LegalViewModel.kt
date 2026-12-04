package com.mobileagent.ui.legal

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.data.legal.LegalDoc
import com.mobileagent.data.legal.LegalKind
import com.mobileagent.data.legal.LegalRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * 协议页 ViewModel：优先云端，失败回退缓存/内置短版；界面负责 loading 与重试。
 */
@HiltViewModel
class LegalViewModel @Inject constructor(
    private val legal: LegalRepository,
) : ViewModel() {

    data class UiState(
        val loading: Boolean = true,
        val doc: LegalDoc? = null,
        val error: String? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    fun load(kindKey: String) {
        val kind = if (kindKey == "privacy") LegalKind.PRIVACY else LegalKind.USER_AGREEMENT
        viewModelScope.launch {
            _state.value = UiState(loading = true)
            val doc = runCatching { legal.load(kind, forceRefresh = true) }.getOrNull()
            _state.value = if (doc != null) {
                UiState(loading = false, doc = doc)
            } else {
                UiState(loading = false, error = "协议加载失败，请检查网络后重试")
            }
        }
    }
}
