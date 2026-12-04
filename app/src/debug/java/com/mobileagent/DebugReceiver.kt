package com.mobileagent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 调试用广播接收器（仅在 debug 源集，release 包不包含）。
 *
 * 触发方式（广播必须显式指定组件）：
 *   adb shell am broadcast -n com.mobileagent/com.mobileagent.DebugReceiver --es op models
 *   adb shell am broadcast -n com.mobileagent/com.mobileagent.DebugReceiver --es op mcp_add \
 *       --es name mock --es url http://127.0.0.1:8080/mcp --ez allow_private true
 */
class DebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val op = intent.getStringExtra("op") ?: return
        val extras = HashMap<String, String>()
        listOf(
            "name", "url", "headers", "server", "tool", "args",
            "provider", "base_url", "model", "api_key", "desc", "content",
            "prompt", "path", "id", "keep", "mode", "email", "password", "args_path", "enabled",
            "pkg", "title", "at", "in_minutes", "message", "cmd", "tag", "mcp", "skills",
            "theme", "amoled",
            // 2026-10-30：档位 A/B 测试用（漏在这里会让 set_level 静默退回 standard——
            // 四档实测全部跑成标准档，数据无效。新增 extra 必须同步加进白名单）。
            "level",
            // 2026-10-30：虚拟屏故障注入/状态查询用（vdisp_mode --es force 1 / reset 1 / shot 1）。
            "force", "reset", "shot",
            // 2026-10-30 官方跨应用嵌入 POC：embedded_test --es action start|stop|stats --es pkg ...
            "action", "component",
            // 2026-10-31 测试时发现这些 op 参数被白名单漏掉 → 静默丢弃，导致"参数明明传了却不生效"：
            // vdisp w/h/dpi/x/y、native_crash_probe upload、audit approval、root_mirror wait。
            "w", "h", "dpi", "x", "y", "upload", "approval", "wait",
            // 2026-10-31 极简提示词 A/B：prompt_mode --es on 1|0。
            "on",
            // 2026-11-01 虚拟屏游戏黑屏排查：vdisp_reopen --es pkg ... --es landscape 1 --es flags 72。
            // （又踩了一次"新增 extra 忘加白名单 → 参数静默丢弃"：这次是 game 相关排查，结果 flags 恒 0。）
            "landscape", "flags",
            // 2026-11-01 帧率排查：vdisp_rate --es ms 3000（特权屏产出帧率探针）。
            "ms",
            // 2026-11-28 推理强度开关（set_effort --es effort max）。同样踩过白名单坑。
            "effort",
        )
            .forEach { key -> intent.getStringExtra(key)?.let { extras[key] = it } }
        val allowPrivate = intent.getBooleanExtra("allow_private", false)
        val delayMs = intent.getIntExtra("delay", 0).toLong()
        Log.i("MADEBUG", "broadcast op=$op allowPrivate=$allowPrivate")
        DebugRunner.run(context.applicationContext, op, extras, allowPrivate, delayMs)
    }
}
