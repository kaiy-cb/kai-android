package com.mobileagent.util

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

/**
 * 任务完成提示：短促提示音 + 轻震动（都不依赖音频资源文件）。
 * 由设置里的开关控制；静音模式下自动只震动。
 */
object CompletionSignal {

    private const val TAG = "CompletionSignal"

    fun play(context: Context, withSound: Boolean, withVibration: Boolean = true) {
        if (withSound) playTone()
        if (withVibration) vibrate(context)
    }

    private fun playTone() {
        var tone: ToneGenerator? = null
        try {
            tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 180)
            // 让提示音播完再释放（后台线程轮询）
            val finalTone = tone
            Thread {
                try {
                    Thread.sleep(400)
                } catch (_: InterruptedException) {
                }
                runCatching { finalTone.release() }
            }.start()
        } catch (t: Throwable) {
            Log.w(TAG, "tone failed: ${t.message}")
            runCatching { tone?.release() }
        }
    }

    private fun vibrate(context: Context) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            if (!vibrator.hasVibrator()) return
            vibrator.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (t: Throwable) {
            Log.w(TAG, "vibrate failed: ${t.message}")
        }
    }
}
