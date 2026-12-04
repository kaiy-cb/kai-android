package com.mobileagent.ui.permissions

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * 权限申请的统一入口：每个权限只跳它自己的系统开关页，不混在一起。
 *
 * 只做「发起系统页面」这一件事；权限状态由各页用 OnboardingViewModel 的
 * 真实探测结果（DeviceUi / ShizukuChannel / 系统 API）展示，这里不编造状态。
 */
object PermissionIntents {

    fun accessibility(context: Context) {
        launch(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    fun allFiles(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            launch(
                context,
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                    .setData(Uri.parse("package:${context.packageName}")),
            )
        }
    }

    fun appNotificationSettings(context: Context) {
        launch(
            context,
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
        )
    }

    fun batteryOptimization(context: Context) {
        launch(
            context,
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(Uri.parse("package:${context.packageName}")),
        )
    }

    fun overlay(context: Context) {
        launch(
            context,
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                .setData(Uri.parse("package:${context.packageName}")),
        )
    }

    fun notificationListener(context: Context) {
        launch(context, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    private fun launch(context: Context, intent: Intent) {
        // 某些 ROM 会缺这些系统页：跳不过去时静默失败，由页面的状态展示兜底
        runCatching {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
