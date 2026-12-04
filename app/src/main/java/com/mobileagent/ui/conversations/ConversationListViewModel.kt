package com.mobileagent.ui.conversations

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.data.db.ConversationEntity
import com.mobileagent.data.repo.ConversationRepository
import com.mobileagent.agent.RunCoordinator
import com.mobileagent.data.settings.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@HiltViewModel
class ConversationListViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    private val runRegistry: com.mobileagent.agent.RunRegistry,
    private val runCoordinator: RunCoordinator,
    /** 新建会话时可以把一句"试试这样说"放进聊天输入框（用户确认后再发）。 */
    private val shareHandoff: com.mobileagent.agent.ShareHandoff,
    /** 下拉刷新 = 手动拉一次云端同步（会员专属；非会员由仓库直接返回可读提示）。 */
    private val cloudSync: com.mobileagent.data.repo.CloudSyncRepository,
) : ViewModel() {
    /** 正在运行任务的会话 id 集合（列表页显示转圈）。 */
    val running: StateFlow<Set<Long>> = runRegistry.running

    /** 任务完成且用户未查看的会话 id 集合（列表页显示蓝点）。 */
    val doneUnseen: StateFlow<Set<Long>> = runRegistry.doneUnseen

    /**
     * 置顶的会话 id。
     *
     * 为什么用 SharedPreferences 而不是 Room 加列：加列要写迁移、动 schema 风险高；
     * 置顶本身是纯界面偏好（换机不需要带走），SharedPreferences 够用且零迁移。
     */
    private val pinPrefs by lazy { context.getSharedPreferences("conv_pins", Context.MODE_PRIVATE) }
    private val _pinned = MutableStateFlow(loadPins())
    val pinned: StateFlow<Set<Long>> = _pinned

    private fun loadPins(): Set<Long> = pinPrefs
        .getStringSet(KEY_PINS, emptySet())
        .orEmpty()
        .mapNotNull { it.toLongOrNull() }
        .toSet()

    private fun savePins(next: Set<Long>) {
        pinPrefs.edit().putStringSet(KEY_PINS, next.map { it.toString() }.toSet()).apply()
    }

    /** 置顶/取消置顶（置顶的排最前，其余按更新时间）。 */
    fun togglePin(id: Long) {
        val next = _pinned.value.toMutableSet().apply { if (!add(id)) remove(id) }
        _pinned.value = next
        savePins(next)
    }

    /** 会话全文搜索命中：conversationId -> 内容片段（用户记得"聊过什么"就能搜到）。 */
    private val _searchHits = MutableStateFlow<Map<Long, String>>(emptyMap())
    val searchHits: StateFlow<Map<Long, String>> = _searchHits

    /** 搜索请求版本 + 当前查询词：用于丢弃"旧查询后到"的结果（审计 P1-5 竞态）。 */
    private var searchVersion = 0
    private var currentQuery = ""
    private var searchJob: kotlinx.coroutines.Job? = null

    fun search(query: String) {
        val q = query.trim()
        searchVersion += 1
        currentQuery = q
        // 取消在途查询（DB 查询是挂起函数，可取消）；版本号再兜底防"取消前已返回"的竞态
        searchJob?.cancel()
        if (q.isBlank()) {
            _searchHits.value = emptyMap()
            searchJob = null
            return
        }
        val version = searchVersion
        searchJob = viewModelScope.launch {
            val hits = conversations.searchMessageSnippets(q)
            // 过期结果（用户已改词/清空）直接丢弃，不能覆盖新查询的状态
            if (shouldApplySearchResult(
                    resultVersion = version,
                    currentVersion = searchVersion,
                    resultQuery = q,
                    currentQuery = currentQuery,
                )
            ) {
                _searchHits.value = hits
            }
        }
    }

    /** 列表预览（每个会话最后一条消息，一条 SQL 取全部）。 */
    val previews: StateFlow<Map<Long, String>> = conversations.lastMessagePreviews()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val list: StateFlow<List<ConversationEntity>> =
        combine(conversations.conversations(), _pinned) { list, pins ->
            list.sortedWith(
                compareByDescending<ConversationEntity> { it.id in pins }
                    .thenByDescending { it.updatedAt }
                    .thenByDescending { it.id },
            )
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val activeId: StateFlow<Long?> = settings.activeConversationId
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // ---------- 下拉刷新（云端同步） ----------

    private val _refreshing = MutableStateFlow(false)

    /** 下拉刷新是否进行中（PullToRefreshBox 的转圈）。 */
    val refreshing: StateFlow<Boolean> = _refreshing

    private val _refreshMessage = MutableStateFlow<String?>(null)

    /** 刷新失败时给用户看的一行话；null = 不显示（成功后静默）。界面可点「知道了」清除。 */
    val refreshMessage: StateFlow<String?> = _refreshMessage

    /**
     * 下拉刷新：手动拉一次云端同步。
     *
     * 同步本身是"静默失败、本地数据不受影响"（见 CloudSyncRepository），这里只负责：
     * 转圈状态复位 + 把失败/不可用原因翻成一句用户能看懂的话。
     */
    fun refreshFromCloud() {
        if (_refreshing.value) return
        viewModelScope.launch {
            _refreshing.value = true
            _refreshMessage.value = null
            val text = runCatching { cloudSync.syncNow() }.getOrNull()
            _refreshMessage.value = when {
                text == null -> "同步失败：请检查网络或会员状态"
                text.startsWith("同步失败") -> "同步失败：请检查网络或会员状态"
                // 非会员 / 上一次还没跑完：仓库给的是可执行的用户文案，原样展示
                text.contains("会员") || text.contains("上一次同步") -> text
                else -> null
            }
            _refreshing.value = false
        }
    }

    fun clearRefreshMessage() {
        _refreshMessage.value = null
    }

    /** 新建会话（可选工作区目录）。 */
    fun createNew(workspacePath: String? = null, onCreated: () -> Unit = {}) {
        viewModelScope.launch {
            val id = conversations.createConversation(workspacePath = workspacePath)
            settings.setActiveConversation(id)
            onCreated()
        }
    }

    /** 新建会话 + 预填一句示例（放进输入框，不自动发送）。 */
    fun createNewWithPrompt(
        prompt: String,
        workspacePath: String? = null,
        onCreated: () -> Unit = {},
    ) {
        val text = prompt.trim()
        if (text.isNotEmpty()) shareHandoff.offer(text)
        createNew(workspacePath, onCreated)
    }

    /**
     * 选中会话。**必须在写盘完成后再导航**：
     * 旧实现 `select()` 直接 launch 写 DataStore、UI 立刻 onOpenChat()，存在竞态 ——
     * 聊天页可能先读到旧的 activeId（常见是一个空会话），于是出现"点 A 会话却打开新对话"。
     * 2026-10-30 用户反馈后加回调，由调用方在写完后导航。
     */
    fun select(id: Long, onSelected: () -> Unit = {}) {
        viewModelScope.launch {
            settings.setActiveConversation(id)
            onSelected()
        }
    }

    fun rename(id: Long, title: String) {
        viewModelScope.launch { conversations.renameConversation(id, title) }
    }

    fun setWorkspace(id: Long, path: String?) {
        viewModelScope.launch { conversations.setWorkspace(id, path) }
    }

    fun delete(id: Long) {
        viewModelScope.launch {
            runCoordinator.stopAndJoin(id)
            runCoordinator.forget(id)
            runRegistry.clearUnseen(id)
            conversations.deleteConversation(id)
            if (id in _pinned.value) {
                val next = _pinned.value - id
                _pinned.value = next
                savePins(next)
            }
            val remaining = conversations.listConversations()
            val next = remaining.firstOrNull()?.id ?: conversations.createConversation()
            settings.setActiveConversation(next)
        }
    }

    /**
     * 一键清除所有历史对话（功能 6）：
     * 先停掉这些会话正在跑的任务再删除，否则收尾会往已删会话里写消息；
     * 删完建一个空白会话并切过去，界面不会停在"空列表"状态。
     */
    fun clearAll() {
        viewModelScope.launch {
            conversations.listConversations().forEach { conv ->
                runCoordinator.stopAndJoin(conv.id)
                runCoordinator.forget(conv.id)
                runRegistry.clearUnseen(conv.id)
            }
            conversations.deleteAllConversations()
            _pinned.value = emptySet()
            savePins(emptySet())
            val fresh = conversations.createConversation()
            settings.setActiveConversation(fresh)
        }
    }

    companion object {
        private const val KEY_PINS = "pinned_ids"
    }
}
