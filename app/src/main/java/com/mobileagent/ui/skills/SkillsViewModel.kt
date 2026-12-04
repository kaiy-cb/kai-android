package com.mobileagent.ui.skills

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.data.db.SkillEntity
import com.mobileagent.data.repo.SkillRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@HiltViewModel
class SkillsViewModel @Inject constructor(
    private val repository: SkillRepository,
    private val installer: com.mobileagent.data.remote.RemoteInstaller,
) : ViewModel() {

    val skills: StateFlow<List<SkillEntity>> = repository.skills()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _message = MutableSharedFlow<String>()
    val message: SharedFlow<String> = _message

    /** 技能文件夹的绝对路径（显示给用户：往里放文件夹就等于安装技能）。 */
    private val _folder = MutableStateFlow("")
    val folder: StateFlow<String> = _folder

    init {
        viewModelScope.launch {
            _folder.value = repository.folderPath()
            val changed = repository.syncFromDisk()
            if (changed > 0) _message.emit("已从技能文件夹同步 " + changed + " 项")
        }
    }

    /** 手动重新扫描技能文件夹（往目录里丢了个技能后点一下即可，不用重启 App）。 */
    fun refreshFromDisk() {
        viewModelScope.launch {
            val changed = repository.syncFromDisk()
            _folder.value = repository.folderPath()
            _message.emit(if (changed > 0) "已同步 " + changed + " 项" else "技能文件夹没有变化")
        }
    }

    fun toggle(id: Long, enabled: Boolean) {
        viewModelScope.launch { repository.setEnabled(id, enabled) }
    }

    fun save(skill: SkillEntity) {
        viewModelScope.launch {
            repository.upsert(skill)
            _message.emit(if (skill.id == 0L) "已创建技能" else "已保存")
        }
    }

    fun delete(id: Long) {
        viewModelScope.launch {
            repository.delete(id)
            _message.emit("已删除")
        }
    }

    /**
     * 从仓库 / 链接一键安装技能：
     * 支持 `owner/repo`、GitHub/Gitee 仓库链接、zip 直链，以及手机上的 zip 路径。
     * 压缩包内的 SKILL.md 会被逐个解析导入（同名更新）。
     */
    fun installFromRemote(input: String) {
        viewModelScope.launch {
            _message.emit("正在下载…")
            try {
                val loaded = installer.load(input)
                val contents = com.mobileagent.data.remote.RemotePackage.skillContents(loaded.files)
                if (contents.isEmpty()) {
                    _message.emit("下载成功（${loaded.files.size} 个文件），但没找到 SKILL.md，无法识别技能")
                    return@launch
                }
                val result = repository.importMarkdown(contents.joinToString("\n===\n"))
                val summary = buildString {
                    append("已安装 ${result.imported} 个技能")
                    if (result.names.isNotEmpty()) append("：").append(result.names.joinToString("、"))
                    if (result.errors.isNotEmpty()) append("；").append(result.errors.joinToString("；"))
                }
                _message.emit(summary)
            } catch (t: Throwable) {
                _message.emit("安装失败：" + (t.message ?: t.javaClass.simpleName))
            }
        }
    }

    /** 导入 SKILL.md（Codex / Claude Code 格式）。 */
    fun importMarkdown(text: String) {
        viewModelScope.launch {
            val result = repository.importMarkdown(text)
            val summary = buildString {
                if (result.imported > 0) append("已导入 ${result.imported} 个技能：${result.names.joinToString("、")}")
                if (result.errors.isNotEmpty()) {
                    if (isNotEmpty()) append("；")
                    append(result.errors.joinToString("；"))
                }
                if (isEmpty()) append("未识别出任何技能")
            }
            _message.emit(summary)
        }
    }
}
