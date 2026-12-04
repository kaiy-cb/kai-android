package com.mobileagent.execution

/**
 * 把"逃回主屏"的目标 App 任务拉回虚拟屏（2026-11-01 真机定位，纯逻辑可单测）。
 *
 * 真机现象（com.zc.warfare / com.shenlan.m.reverse1999）：
 * App 被 `am start --display <VD>` 拉到虚拟屏后，它自己再启动的 Activity
 * （SDK 协议页/登录页/子任务）会**落到主屏** —— 用户看到游戏突然全屏弹到自己面前
 * （KAI 被压到后台），虚拟屏里只剩黑屏。真机 dumpsys 实证：
 * `com.shenlan.m.reverse1999/...SlAgreementActivity` 出现在 Display #0；
 * root 执行 `am display move-stack <taskId> <VD>` 可把整个任务搬回虚拟屏，游戏随后正常渲染。
 *
 * 这里负责**解析** `dumpsys activity activities`；会话层负责执行搬运命令。
 */
internal object VirtualDisplayTaskMover {

    /** 某块显示器上的一个任务（只取"有包名"的任务行）。 */
    data class TaskOnDisplay(
        val taskId: Int,
        val displayId: Int,
        val packageName: String,
    )

    /** dumpsys 的显示器分节头：`  Display #43 (activities from top to bottom):` */
    private val DISPLAY_HEADER = Regex("""^\s*Display #(\d+) \(activities from top to bottom\):""")

    /**
     * 任务行：`* Task{d680e96 #147 type=standard A=10704:com.zc.warfare U=0 visible=true ...}`。
     * 只认带 `A=<uid>:<pkg>` 的任务（root task / Home task 用的是 `I=`，不是目标 App 的 Activity 任务）。
     */
    private val TASK_LINE = Regex("""Task\{[^}]*#(\d+)[^}]*A=\d+:([A-Za-z0-9_.]+)""")

    /** 解析 dumpsys activity activities：显示器 → 任务列表。 */
    fun parseTasks(dumpsys: String): List<TaskOnDisplay> {
        var displayId = -1
        val out = ArrayList<TaskOnDisplay>()
        dumpsys.lineSequence().forEach { line ->
            val header = DISPLAY_HEADER.find(line)
            if (header != null) {
                displayId = header.groupValues[1].toIntOrNull() ?: -1
                return@forEach
            }
            // 2026-11-01 真机踩坑：`dumpsys activity activities` 后面还有 `ActivityTaskSupervisor state:`
            // 之类的顶层全局段，里面的 `topDisplayFocusedRootTask=Task{...#id ... A=uid:pkg}` 长得像
            // 任务行 → 会被算进"最后一个 Display 分节"，导致 activityOnDisplay 误报 true。
            // 规则：任何**顶格**（无缩进）的非空行 = 离开 Display 分节 → 后面不再解析任务。
            if (line.isNotEmpty() && !line[0].isWhitespace()) {
                displayId = -1
                return@forEach
            }
            if (displayId < 0) return@forEach
            val m = TASK_LINE.find(line) ?: return@forEach
            val taskId = m.groupValues[1].toIntOrNull() ?: return@forEach
            val pkg = m.groupValues[2]
            if (out.none { it.taskId == taskId }) {
                out.add(TaskOnDisplay(taskId, displayId, pkg))
            }
        }
        return out
    }

    /** 目标包是否已经在本虚拟屏上。 */
    fun isOnDisplay(tasks: List<TaskOnDisplay>, pkg: String, targetDisplayId: Int): Boolean =
        tasks.any { matches(it.packageName, pkg) && it.displayId == targetDisplayId }

    /** 目标包落在**别的显示器**上的任务 id（需要搬回虚拟屏的）。 */
    fun escapedTaskIds(tasks: List<TaskOnDisplay>, pkg: String, targetDisplayId: Int): List<Int> =
        tasks.filter { matches(it.packageName, pkg) && it.displayId != targetDisplayId }.map { it.taskId }

    /**
     * 任务行里的 `A=<uid>:<processName>` 是**进程名**，可能不是包名。
     * 例：com.android.settings 的任务会显示成 `com.android.settings.root`（系统进程），
     * 只按字符串全等会漏掉 → 判成"不在虚拟屏"。这里按"同包或其子进程"匹配。
     */
    fun matches(taskProcessName: String, targetPackage: String): Boolean =
        taskProcessName == targetPackage ||
            taskProcessName.startsWith("$targetPackage.") ||
            targetPackage.startsWith("$taskProcessName.")
}
