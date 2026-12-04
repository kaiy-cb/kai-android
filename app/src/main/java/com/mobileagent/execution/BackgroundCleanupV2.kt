package com.mobileagent.execution

import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 后台进程收尾清理。
 *
 * 为什么需要（真机事故，2026-10-18）：模型做游戏辅助时用 root 起了 python 内存读写 helper、
 * frida-server、本地 http 服务；KAI 任务结束/App 被杀后这些进程变成 ppid=1 的孤儿一直跑，
 * 其中一个 python 占满 100% CPU，手机发烫、掉电。
 *
 * 做法（两层）：
 * 1) 打 tag：每条 run_shell 命令前注入 export KAI_RUN_TAG=<本轮唯一值>，子进程（含 su -c 起的、
 *    以及内置 Linux/PRoot guest 里的）继承；任务结束时按 tag 精确 kill（真机实测 Magisk su 会保留环境变量）。
 * 2) 清孤儿：App 启动时（此时不可能有正在跑的任务）把带 tag 的进程，以及 cwd/cmdline 落在
 *    **KAI 私有目录**里的残留进程一起清掉；兜住 App 被强杀、来不及收尾的情况。
 *
 * 2026-10-19 用户反馈修正：兜底清理**不再**碰 /sdcard/KAI、/data/local/tmp 这类共享目录——
 * 用户自己保留的 python 服务/工具也常放那里，一启动 KAI 就被误杀。共享目录里的老进程
 * （0.1.24 之前的无 tag 版本）不再自动清，重启手机即消失。
 */
object BackgroundCleanup {

    private const val TAG_ENV = "KAI_RUN_TAG"
    private const val MAX_RUN_MS = 6_000L

    /**
     * 兜底清理只认 **App 私有目录**：proot 本体/rootfs、随包工具、App 写的二进制都在这里，
     * 路径里带包名，不可能是用户从别处起的服务。
     */
    private val KAI_MARKERS = listOf(
        "/data/data/com.KAI.ai/",
        "/data/user/0/com.KAI.ai/",
        "/data/user_de/0/com.KAI.ai/",
    )

    fun newTag(): String = "kr" + UUID.randomUUID().toString().replace("-", "").take(12)

    /** 命令行/cwd 是否落在 KAI 私有目录（只用于 App 启动兜底清理；共享目录一律不算）。 */
    fun isKaiLeftover(cmdline: String, cwd: String): Boolean {
        val blob = cmdline + " " + cwd
        if (blob.contains(TAG_ENV + "=")) return false
        return KAI_MARKERS.any { blob.contains(it) }
    }

    /**
     * 任务结束：按本轮 tag 清理。
     *
     * 复审 P1-2 起，执行器给每条命令注入的是 `<runTag>-<seq>` 叶子 tag；本方法收到的是
     * **base runTag**，脚本里的 `grep -aq "KAI_RUN_TAG=<base>"` 是子串匹配 → 会命中该轮
     * 所有叶子 tag，语义仍然是"整轮收尾全清"。单条命令超时/取消时执行器只用自己的叶子 tag
     * 调用这里，于是只清该命令的子孙进程，不误杀本轮早先启动的后台服务。
     * （tag 是 `kr`+12 位十六进制，实际不存在前缀撞车。）
     */
    fun cleanupForRun(tag: String) = run(tag)

    /** App 启动：清理上一个 KAI 进程留下的孤儿（含老版本没有 tag 的）。 */
    fun cleanupStale() = run(null)

    private fun run(tag: String?) {
        val script = buildScript(tag)
        Thread {
            val viaRoot = runCatching {
                val p = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
                p.waitFor(MAX_RUN_MS, TimeUnit.MILLISECONDS)
            }.isSuccess
            if (!viaRoot) {
                runCatching {
                    val p = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
                    p.waitFor(MAX_RUN_MS, TimeUnit.MILLISECONDS)
                }
            }
        }.apply { isDaemon = true }.start()
    }

    fun buildScript(tag: String?): String {
        val tagValue = tag?.replace("'", "")?.trim().orEmpty()
        val tagFilter = if (tagValue.isBlank()) TAG_ENV + "=" else TAG_ENV + "=" + tagValue
        return SCRIPT_BASE
            .replace("__TAG_FILTER__", tagFilter)
            .replace("__TAG_VALUE__", tagValue)
    }

    /**
     * 2026-10-19 事故修正：旧脚本每个进程都起一个 `tr` 来把 /proc 的 NUL 分隔内容转成空格，
     * 真机上观测到一个 tr 卡在 98.6% CPU 持续很久（热上加热）。改成直接 grep 扫文件，
     * **不再启动 tr**；grep -a 能按字节匹配 NUL 分隔的 cmdline/environ。
     */
    private val SCRIPT_BASE = """
TAG_HEAD='KAI_RUN_TAG='
for d in /proc/[0-9]*; do
  p=${'$'}{d#/proc/}
  [ "${'$'}p" = "${'$'}${'$'}" ] && continue
  # 跳过 su/sh 包装进程（它们的命令行里带 export KAI_RUN_TAG=）；真正的子进程看 environ
  if grep -aq "${'$'}TAG_HEAD" "${'$'}d/cmdline" 2>/dev/null; then continue; fi
  hit=0
  if grep -aq "__TAG_FILTER__" "${'$'}d/environ" 2>/dev/null; then hit=1; fi
  if [ ${'$'}hit -eq 0 ] && [ -z "__TAG_VALUE__" ]; then
    cw=${'$'}(readlink "${'$'}d/cwd" 2>/dev/null)
    case "${'$'}cw" in
      *"/data/data/com.KAI.ai"*|*"/data/user/0/com.KAI.ai"*|*"/data/user_de/0/com.KAI.ai"*) hit=1 ;;
      *)
        if grep -aqE "/data/(data|user/0|user_de/0)/com\.KAI\.ai" "${'$'}d/cmdline" 2>/dev/null; then hit=1; fi
        ;;
    esac
  fi
  [ ${'$'}hit -eq 1 ] && kill -9 "${'$'}p" 2>/dev/null
done
echo cleanup_done
""".trimIndent()
}