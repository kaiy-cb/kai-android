package com.mobileagent.ui.onboarding

import android.content.Context
import android.os.Build
import android.os.PowerManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.execution.DeviceUi
import com.mobileagent.execution.ShellExecutor
import com.mobileagent.service.AgentAccessibilityService
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shell: ShellExecutor,
    private val device: DeviceUi,
) : ViewModel() {

    data class State(
        val a11yEnabled: Boolean = false,
        val a11yConnected: Boolean = false,
        val rootStatus: String? = null,
        val rootChecking: Boolean = false,
        val batteryIgnored: Boolean? = null,
        val allFilesAccess: Boolean = false,
        /** 「显示在其他应用上层」（执行浮层用）：可选权限，没给时浮层静默、不影响其他功能。 */
        val overlayAllowed: Boolean = false,
        /** Shizuku（免 root 特权通道）：安装状态与服务状态（服务活着且已授权 = running）。 */
        val shizukuInstalled: Boolean = false,
        val shizukuRunning: Boolean = false,
        val busy: Boolean = false,
        val log: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    init {
        // Shizuku 授权结果回调（用户在 Shizuku 确认框里点允许/拒绝后，状态立即刷新）
        runCatching {
            rikka.shizuku.Shizuku.addRequestPermissionResultListener { _, _ -> refresh() }
        }
    }

    fun refresh() {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        _state.update {
            it.copy(
                a11yEnabled = AgentAccessibilityService.isEnabledInSettings(context),
                a11yConnected = AgentAccessibilityService.isConnected(),
                batteryIgnored = powerManager?.isIgnoringBatteryOptimizations(context.packageName),
                allFilesAccess = hasAllFilesAccess(),
                overlayAllowed = android.provider.Settings.canDrawOverlays(context),
                shizukuInstalled = com.mobileagent.execution.ShizukuChannel.installed(context),
                shizukuRunning = com.mobileagent.execution.ShizukuChannel.permissionGranted(),
            )
        }
        autoProbeRoot()
    }

    /** 请求 Shizuku 授权（Shizuku 会弹它自己的确认框；结果经监听器回来触发 refresh）。 */
    fun requestShizuku() {
        com.mobileagent.execution.ShizukuChannel.requestPermission()
    }

    // ---------- root 自动检测（真机反馈：明明授权过了，进来还是"未检测"） ----------
    // 根因：root 结果只存在内存缓存里，页面每次重建都不去读。现在进页面自动探一次并把
    // 结果持久化：已授权的手机直接显示"已获得 root"；只有从没探过才真正执行 su，
    // 避免每次进页面都弹 Magisk 授权框（真机验证过的行为差异）。
    private val probePrefs by lazy { context.getSharedPreferences("setup_probe", Context.MODE_PRIVATE) }

    private fun autoProbeRoot() {
        val s = _state.value
        if (s.rootStatus != null || s.rootChecking || s.busy) return
        if (probePrefs.getBoolean(KEY_ROOT_PROBED, false)) {
            // 之前探过：直接显示上次结果（想重测可点「检测 root」）
            val granted = probePrefs.getBoolean(KEY_ROOT_GRANTED, false)
            _state.update { it.copy(rootStatus = if (granted) "已获得 root" else "未获得 root") }
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(rootChecking = true) }
            val ok = shell.hasRoot()
            rememberRootResult(ok)
            _state.update {
                it.copy(rootChecking = false, rootStatus = if (ok) "已获得 root" else "未获得 root")
            }
        }
    }

    private fun rememberRootResult(granted: Boolean) {
        probePrefs.edit().putBoolean(KEY_ROOT_PROBED, true).putBoolean(KEY_ROOT_GRANTED, granted).apply()
    }

    /** 「所有文件访问」（MANAGE_EXTERNAL_STORAGE）：无 root 时读取 /sdcard 任意位置的前提。 */
    fun hasAllFilesAccess(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        android.os.Environment.isExternalStorageManager()
    } else {
        context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    fun testRoot() {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, log = "正在请求 root 授权（若手机弹出 Magisk 提示请允许）…") }
            shell.resetRootCache()
            val ok = shell.hasRoot()
            rememberRootResult(ok)
            _state.update {
                it.copy(
                    busy = false,
                    rootStatus = if (ok) "已获得 root" else "未获得 root",
                    log = if (ok) {
                        "root 可用：需要时 KAI 会用它执行系统命令与文件操作。"
                    } else {
                        "未获得 root：请确认 Magisk 已授权本应用，或稍后重试。"
                    },
                )
            }
        }
    }

    /**
     * 一键优化：关闭 Phantom Process Killer（Android 12+ 会杀掉 App 派生的后台子进程）
     * 并放宽后台进程上限，避免 Agent 长任务被系统中断。
     */
    fun oneKeyOptimize() {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, log = null) }
            val command = buildString {
                append("settings put global settings_enable_monitor_phantom_procs false; ")
                append("device_config put activity_manager max_phantom_processes 2147483647; ")
                append("echo done")
            }
            val result = shell.exec(command, asRoot = true, timeoutMs = 20_000)
            _state.update {
                it.copy(
                    busy = false,
                    log = if (result.ok) {
                        "已关闭后台进程限制（Phantom Process Killer），长任务不易被杀。"
                    } else {
                        "优化失败：${result.summary(600)}"
                    },
                )
            }
        }
    }

    fun testPerception() {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, log = "正在读取屏幕…") }
            val dump = runCatching { device.dumpScreen() }
            val dumpResult = dump.fold(
                onSuccess = { "读取到元素 ${it.elements.size} 个（节点 ${it.totalNodes} 个${if (it.truncated) "，已裁剪" else ""}）" },
                onFailure = { "读取失败：${it.message}" },
            )
            val shotResult = try {
                val bitmap = device.screenshot()
                if (bitmap != null) "截图 ${bitmap.width}x${bitmap.height} 成功" else "截图失败（无障碍与 root 都不可用）"
            } catch (t: Throwable) {
                "截图异常：${t.message}"
            }
            _state.update { it.copy(busy = false, log = "感知自测：$dumpResult；$shotResult") }
        }
    }

    /** 终端能力自测：确认 shell、文件访问与 root 的实际可用性。 */
    fun testTerminal() {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, log = "正在测试终端与文件访问…") }
            val lines = ArrayList<String>()

            val whoami = shell.exec("whoami", asRoot = false, timeoutMs = 10_000)
            lines.add("普通 shell：exit=${whoami.exitCode} ${whoami.stdout.trim().ifBlank { whoami.stderr.trim() }}")

            val root = shell.hasRoot()
            lines.add("root：${if (root) "可用" else "不可用（可通过 Magisk 授权）"}")

            val storage = shell.exec("ls /sdcard | head -5", asRoot = true, timeoutMs = 10_000)
            lines.add(
                if (storage.ok) {
                    "读取 /sdcard 成功（前几项：${storage.stdout.trim().replace("\n", "、")}）"
                } else {
                    "读取 /sdcard 失败：${storage.stderr.trim().take(120)}"
                },
            )

            val download = shell.exec("ls /sdcard/Download 2>/dev/null | head -3", asRoot = true, timeoutMs = 10_000)
            lines.add(
                if (download.ok) "读取 /sdcard/Download 成功" else "读取 /sdcard/Download 失败或目录不存在",
            )

            _state.update { it.copy(busy = false, log = lines.joinToString("\n")) }
        }
    }

    fun notificationsGranted(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    } else {
        true
    }

    private companion object {
        const val KEY_ROOT_PROBED = "root_probed"
        const val KEY_ROOT_GRANTED = "root_granted"
    }
}
