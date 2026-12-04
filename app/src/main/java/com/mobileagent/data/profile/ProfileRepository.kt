package com.mobileagent.data.profile

import android.content.Context
import android.net.Uri
import com.mobileagent.data.remote.KaiAccountClient
import com.mobileagent.data.repo.KaiAccountRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * 个人资料媒体（头像 / 背景名片）。
 *
 * - 云端权威：头像存 users.avatar、背景存 users.profile_background，只有本人能读改；
 * - 本地只缓存到 app 私有目录（files/profile/），退出登录时清空；
 * - 上传前压缩 + JPEG 重编码（去 EXIF）；下载必须带本人 token。
 */
@Singleton
class ProfileRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val account: KaiAccountRepository,
    private val client: KaiAccountClient,
) {
    data class State(
        val avatarFile: File? = null,
        val backgroundFile: File? = null,
        val displayName: String = "",
        val bio: String = "",
        val uploading: Boolean = false,
        val savingProfile: Boolean = false,
        val error: String? = null,
        val loaded: Boolean = false,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private val dir: File by lazy { File(context.filesDir, "profile").apply { mkdirs() } }
    private val prefs = context.getSharedPreferences("profile_meta", Context.MODE_PRIVATE)

    init {
        // 用户要求：重启后头像/背景/昵称/简介直接显示缓存，不要等网络重新加载。
        // 这里同步读取本地缓存（文件是否存在 + 昵称/简介），先把 UI 点亮；refresh() 再后台拉云端更新。
        preloadFromCache()
    }

    private fun preloadFromCache() {
        val avatar = avatarFile().takeIf { it.isFile && it.length() > 0 }
        val background = backgroundFile().takeIf { it.isFile && it.length() > 0 }
        val name = prefs.getString(KEY_NAME, "").orEmpty()
        val bio = prefs.getString(KEY_BIO, "").orEmpty()
        if (avatar != null || background != null || name.isNotBlank() || bio.isNotBlank()) {
            _state.value = State(
                avatarFile = avatar,
                backgroundFile = background,
                displayName = name,
                bio = bio,
                loaded = true,
            )
        }
    }

    private fun saveTextMeta(displayName: String, bio: String) {
        prefs.edit().putString(KEY_NAME, displayName).putString(KEY_BIO, bio).apply()
    }

    private fun avatarFile(): File = File(dir, "avatar.jpg")
    private fun backgroundFile(): File = File(dir, "background.jpg")

    /** 拉云端资料并同步到本地缓存；失败静默保留现有缓存（进页面/启动时调用）。 */
    suspend fun refresh(): Unit = withContext(Dispatchers.IO) {
        if (!account.hasToken()) {
            _state.value = State(loaded = true)
            return@withContext
        }
        val token = account.authTokenOrNull() ?: run {
            _state.value = State(loaded = true)
            return@withContext
        }
        val profile = client.myProfile(token).getOrElse {
            _state.update { it.copy(loaded = true) }
            return@withContext
        }
        account.setUserId(profile.userId)
        val avatar = syncMedia(profile.avatarFile, "avatar", profile.updated, token, profile.userId)
        val background = syncMedia(profile.backgroundFile, "background", profile.updated, token, profile.userId)
        saveTextMeta(profile.displayName, profile.bio)
        _state.value = State(
            avatarFile = avatar,
            backgroundFile = background,
            displayName = profile.displayName,
            bio = profile.bio,
            uploading = false,
            savingProfile = false,
            error = null,
            loaded = true,
        )
    }

    suspend fun uploadAvatar(uri: Uri) = upload(uri, avatar = true)

    suspend fun uploadBackground(uri: Uri) = upload(uri, avatar = false)

    /** 退出登录时清空本机头像/背景缓存。 */
    fun clearCache() {
        runCatching {
            dir.listFiles()?.forEach { it.delete() }
            prefs.edit().clear().apply()
        }
        _state.value = State(loaded = true)
    }

    fun clearError() = _state.update { it.copy(error = null) }

    /** 修改昵称/简介（本地先校验长度，再 PATCH 云端）。 */
    suspend fun saveProfileText(displayName: String, bio: String): Result<Unit> {
        val name = displayName.trim()
        val text = bio.trim()
        if (name.length > 20) return Result.failure(IllegalArgumentException("昵称最多 20 个字"))
        if (text.length > 60) return Result.failure(IllegalArgumentException("简介最多 60 个字"))
        val token = account.authTokenOrNull()
            ?: return Result.failure(IllegalStateException("请先登录账号"))
        val userId = resolveUserId(token)
            ?: return Result.failure(IllegalStateException("无法获取账号信息，请重新登录"))
        _state.update { it.copy(savingProfile = true, error = null) }
        return client.updateProfileText(token, userId, name, text)
            .map { profile ->
                saveTextMeta(profile.displayName, profile.bio)
                _state.update {
                    it.copy(
                        displayName = profile.displayName,
                        bio = profile.bio,
                        savingProfile = false,
                        error = null,
                    )
                }
            }
            .onFailure { e ->
                _state.update {
                    it.copy(
                        savingProfile = false,
                        error = e.message ?: "保存失败，请检查网络后重试",
                    )
                }
            }
    }

    private suspend fun upload(uri: Uri, avatar: Boolean) {
        val token = account.authTokenOrNull() ?: run {
            _state.update { it.copy(error = "请先登录账号") }
            return
        }
        val raw = runCatching {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrNull()
        if (raw == null || raw.isEmpty()) {
            _state.update { it.copy(error = "无法读取这张图片，请换一张试试") }
            return
        }
        val compressed = ProfileImageProcessor.compress(raw, avatar) ?: run {
            _state.update { it.copy(error = "图片格式不支持，请用 JPG/PNG/WebP") }
            return
        }
        val target = if (avatar) avatarFile() else backgroundFile()
        runCatching { target.writeBytes(compressed) }
        // 先显示本地预览，再在线上传；失败保留预览并提示。
        _state.update {
            it.copy(
                avatarFile = if (avatar) target else it.avatarFile,
                backgroundFile = if (avatar) it.backgroundFile else target,
                uploading = true,
                error = null,
            )
        }
        val userId = resolveUserId(token)
        if (userId == null) {
            _state.update { it.copy(uploading = false, error = "无法获取账号信息，请重新登录") }
            return
        }
        val field = if (avatar) "avatar" else "profile_background"
        val fileName = if (avatar) "avatar.jpg" else "background.jpg"
        client.uploadProfileImage(
            token = token,
            userId = userId,
            field = field,
            fileName = fileName,
            mimeType = "image/jpeg",
            bytes = compressed,
        ).onSuccess { profile ->
            account.setUserId(profile.userId)
            saveMeta(if (avatar) "avatar" else "background", profile)
            saveTextMeta(profile.displayName, profile.bio)
            _state.update {
                it.copy(
                    uploading = false,
                    error = null,
                    displayName = profile.displayName.ifBlank { it.displayName },
                    bio = profile.bio.ifBlank { it.bio },
                )
            }
        }.onFailure { e ->
            _state.update { it.copy(uploading = false, error = e.message ?: "上传失败，请检查网络后重试") }
        }
    }

    private suspend fun resolveUserId(token: String): String? {
        val cached = account.userId()
        if (cached.isNotBlank()) return cached
        val me = client.me(token).getOrNull() ?: return null
        val id = me.id
        if (id.isNotBlank()) account.setUserId(id)
        return id.takeIf { it.isNotBlank() }
    }

    /** 云端文件名变化/记录 updated 变化才重新下载，避免每次进页面都下大图。 */
    private suspend fun syncMedia(
        remoteFile: String,
        kind: String,
        recordUpdated: String,
        token: String,
        userId: String,
    ): File? {
        val local = if (kind == "avatar") avatarFile() else backgroundFile()
        if (remoteFile.isBlank()) {
            runCatching { local.delete() }
            prefs.edit().remove(kind + "_file").remove(kind + "_updated").apply()
            return null
        }
        val knownFile = prefs.getString(kind + "_file", "").orEmpty()
        val knownUpdated = prefs.getString(kind + "_updated", "").orEmpty()
        if (local.isFile && local.length() > 0 && knownFile == remoteFile && knownUpdated == recordUpdated) {
            return local
        }
        val bytes = client.downloadProfileFile(token, userId, remoteFile).getOrNull()
            ?: return local.takeIf { it.isFile && it.length() > 0 }
        return runCatching {
            local.writeBytes(bytes)
            prefs.edit()
                .putString(kind + "_file", remoteFile)
                .putString(kind + "_updated", recordUpdated)
                .apply()
            local
        }.getOrNull()
    }

    private fun saveMeta(kind: String, profile: KaiAccountClient.ProfileRecord) {
        val file = if (kind == "avatar") profile.avatarFile else profile.backgroundFile
        prefs.edit()
            .putString(kind + "_file", file)
            .putString(kind + "_updated", profile.updated)
            .apply()
    }

    private companion object {
        const val KEY_NAME = "display_name"
        const val KEY_BIO = "bio"
    }
}
