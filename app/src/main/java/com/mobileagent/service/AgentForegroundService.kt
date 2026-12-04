package com.mobileagent.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.mobileagent.MainActivity
import com.mobileagent.R
import com.mobileagent.agent.FgsStop
import com.mobileagent.agent.RunCoordinator
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 任务执行期间的前台服务，避免 Agent 长循环被系统在后台杀掉。
 * Android 14+ 要求声明 foregroundServiceType，这里使用 specialUse。
 *
 * Wave2-B：通知栏「停止」以前只 `stopSelf()`——服务没了但 AgentLoop 继续在后台烧 token，
 * 用户以为停了（R2 审计 C-12）。现在直接调 [RunCoordinator.stopAll] 真正取消任务，
 * 服务保留到任务收尾由 RunCoordinator 自己停（见 [FgsStop]）。
 */
@AndroidEntryPoint
class AgentForegroundService : Service() {

    /** 通知栏「停止」→ 取消所有正在跑的任务。 */
    @Inject
    lateinit var runCoordinator: RunCoordinator

    /**
     * 部分唤醒锁：长任务（构建/下载/逆向）在锁屏/后台时不被 CPU 休眠拖停。
     * RunCoordinator 在任务开始时拉起本服务、任务收尾时停服务；onDestroy 必定释放。
     */
    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * F1-6（2026-11-04）：通知栏「停止」的处理放到后台线程。
     *
     * onStartCommand 跑在主线程，而 [RunCoordinator.stopAll] 内部会同步取
     * SessionTaskController 的锁；任务收尾/队列写入可能正持有该锁（长任务输出多时更容易），
     * 主线程同步调用会把通知栏/系统卡住甚至 ANR。这里只做"投递"，返回值立刻交给系统。
     */
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KAI:agent-run").apply {
                setReferenceCounted(false)
                // 最长 2 小时，避免异常情况下永久耗电；任务续跑会重新申请。
                acquire(2 * 60 * 60 * 1000L)
            }
        }.onFailure { Log.w(TAG, "acquire wakeLock failed: ${it.message}") }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    companion object {
        private const val TAG = "AgentFgs"
        private const val CHANNEL_ID = "agent_task"
        private const val NOTIF_ID = 1001
        const val ACTION_STOP = "com.mobileagent.action.STOP_TASK"

        fun start(context: Context) {
            try {
                val intent = Intent(context, AgentForegroundService::class.java)
                ContextCompat.startForegroundService(context, intent)
            } catch (t: Throwable) {
                Log.w(TAG, "start FGS failed: ${t.message}")
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, AgentForegroundService::class.java))
            } catch (t: Throwable) {
                Log.w(TAG, "stop FGS failed: ${t.message}")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // 用户点通知栏「停止」：真正取消任务（不再只停服务）。
            // 多会话并行时一次全停；服务是否退出由 FgsStop 判定，任务收尾时 RunCoordinator 会调 stop()。
            // F1-6：取消动作丢到 IO 线程（见 [ioScope]），主线程只负责立刻返回 START_NOT_STICKY。
            ioScope.launch {
                val stopped = runCatching { runCoordinator.stopAll() }.getOrElse { error ->
                    Log.w(TAG, "stopAll failed: ${error.message}")
                    0
                }
                Log.i(TAG, "notification stop: tasks=$stopped")
                runCatching {
                    // 这是"全部任务"的停止（stopAll），文案说清楚范围，避免用户以为只停了当前会话
                    val text = if (stopped > 0) "正在停止全部任务（等待当前步骤返回）…" else "任务已全部停止"
                    getSystemService(NotificationManager::class.java)
                        ?.notify(NOTIF_ID, buildNotification(contentText = text))
                }
                if (FgsStop.shouldStopService(runCoordinator.runningIds())) {
                    stopSelf()
                }
            }
            return Service.START_NOT_STICKY
        }
        return try {
            acquireWakeLock()
            startForeground(NOTIF_ID, buildNotification())
            Service.START_NOT_STICKY
        } catch (t: Throwable) {
            Log.w(TAG, "startForeground failed: ${t.message}")
            releaseWakeLock()
            stopSelf()
            Service.START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        runCatching { ioScope.cancel() }
        releaseWakeLock()
        try {
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(
        contentText: String? = null,
    ): Notification {
        val text = contentText ?: getString(R.string.notif_channel_desc)
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            // F1-7：内部构造的 Intent 打上本机签名 token（外部 App 伪造的 Intent 拿不到该值）
            MainActivity.signInternal(this, Intent(this, MainActivity::class.java)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AgentForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.notif_stop), stopIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
