package com.mobileagent.ui.my

import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.data.profile.ProfileRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「我的 / 账号」页个人资料 ViewModel：云端头像/背景 + 上传状态。
 */
@HiltViewModel
class ProfileViewModel @Inject constructor(
    private val repository: ProfileRepository,
) : ViewModel() {

    data class UiState(
        val avatar: ImageBitmap? = null,
        val background: ImageBitmap? = null,
        val displayName: String = "",
        val bio: String = "",
        val uploading: Boolean = false,
        val savingProfile: Boolean = false,
        val error: String? = null,
        val loaded: Boolean = false,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    init {
        viewModelScope.launch {
            repository.state.collect { publish(it) }
        }
    }

    fun load() {
        viewModelScope.launch { repository.refresh() }
    }

    fun uploadAvatar(uri: android.net.Uri) {
        viewModelScope.launch { repository.uploadAvatar(uri) }
    }

    fun uploadBackground(uri: android.net.Uri) {
        viewModelScope.launch { repository.uploadBackground(uri) }
    }

    fun saveProfile(displayName: String, bio: String) {
        viewModelScope.launch { repository.saveProfileText(displayName, bio) }
    }

    fun clearCache() {
        repository.clearCache()
    }

    fun dismissError() {
        repository.clearError()
    }

    private suspend fun publish(source: ProfileRepository.State) {
        val avatar = decode(source.avatarFile)
        val background = decode(source.backgroundFile)
        _state.update {
            it.copy(
                avatar = avatar,
                background = background,
                displayName = source.displayName,
                bio = source.bio,
                uploading = source.uploading,
                savingProfile = source.savingProfile,
                error = source.error,
                loaded = source.loaded,
            )
        }
    }

    private suspend fun decode(file: File?): ImageBitmap? = withContext(Dispatchers.IO) {
        if (file == null || !file.isFile) return@withContext null
        runCatching {
            BitmapFactory.decodeFile(file.absolutePath)?.asImageBitmap()
        }.getOrNull()
    }
}
