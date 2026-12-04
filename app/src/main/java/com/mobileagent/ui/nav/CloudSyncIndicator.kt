
package com.mobileagent.ui.nav

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.mobileagent.data.repo.CloudSyncRepository
import com.mobileagent.data.repo.ContentSyncRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * 云同步状态（只读）：给顶部那行"正在同步云端数据…"用。
 * 合并两件事：① 账号数据同步（对话/技能/MCP/记忆）；② 云端内容下载（系统提示词/技能包/MCP 预设）。
 */
@HiltViewModel
class CloudSyncStatusViewModel @Inject constructor(
    cloudSync: CloudSyncRepository,
    contentSync: ContentSyncRepository,
) : ViewModel() {

    val syncing: StateFlow<Boolean> = combine(
        cloudSync.status.map { it.busy },
        contentSync.syncing,
    ) { accountBusy, contentBusy -> accountBusy || contentBusy }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
}

/**
 * 顶部同步提示：启动/登录后把账号云端数据拉下来时显示一行，
 * 同步完自动消失；**不阻塞任何操作**（用户只看得到"正在同步"，不需要知道同步了什么）。
 */
@Composable
fun CloudSyncIndicator(
    modifier: Modifier = Modifier,
    viewModel: CloudSyncStatusViewModel = hiltViewModel(),
) {
    val syncing by viewModel.syncing.collectAsStateWithLifecycle()
    if (!syncing) return

    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.secondaryContainer,
        tonalElevation = 2.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(12.dp),
                strokeWidth = 1.5.dp,
            )
            Text(
                "正在同步数据…",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}
