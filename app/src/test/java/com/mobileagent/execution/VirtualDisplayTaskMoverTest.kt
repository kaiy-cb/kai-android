package com.mobileagent.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 目标 App 任务归位解析（2026-11-01 真机定位回归）。
 *
 * 真实故障：App 在虚拟屏上再启动子 Activity（SDK 协议页/登录页）会落到主屏，用户看到
 * 游戏突然全屏弹到面前、虚拟屏黑屏。这里用真机 dumpsys 片段锁住解析规则：
 * 只有"带 A=<uid>:<pkg> 的任务行"才算目标 App 的任务；Home task 用 I= 不能误算。
 */
class VirtualDisplayTaskMoverTest {

    /** 真机 dumpsys activity activities 片段（2026-11-01，RK110/Android 15）。 */
    private val dumpsys = """
        Display #0 (activities from top to bottom):

          * Task{814849f #138 type=standard A=10576:com.KAI.ai U=0 visible=true visibleRequested=true}
          * Task{89ae8e4 #1 type=home U=0 visible=false visibleRequested=false}
            * Task{f7acb10 #2 type=home I=com.android.launcher/.Launcher U=0 rootTaskId=1}
          * Task{bd40a0f #146 type=standard A=10489:com.shenlan.m.reverse1999 U=0 visible=true}

        Display #49 (activities from top to bottom):

          * Task{d680e96 #147 type=standard A=10704:com.zc.warfare U=0 visible=true}
    """.trimIndent()

    @Test
    fun parseTasksReadsDisplaySectionAndPackage() {
        val tasks = VirtualDisplayTaskMover.parseTasks(dumpsys)
        // 任务行解析：KAI / 游戏任务；Home task 用 I= 不算
        assertTrue(tasks.any { it.taskId == 138 && it.displayId == 0 && it.packageName == "com.KAI.ai" })
        assertTrue(tasks.any { it.taskId == 146 && it.displayId == 0 && it.packageName == "com.shenlan.m.reverse1999" })
        assertTrue(tasks.any { it.taskId == 147 && it.displayId == 49 && it.packageName == "com.zc.warfare" })
        assertFalse("Home task(I=) 不能算目标包任务", tasks.any { it.taskId == 2 })
    }

    @Test
    fun escapedTaskIdsOnlyReturnsOtherDisplays() {
        val tasks = VirtualDisplayTaskMover.parseTasks(dumpsys)
        // reverse1999 在 Display #0，但我们预期在 49 → 需要搬回
        assertEquals(
            listOf(146),
            VirtualDisplayTaskMover.escapedTaskIds(tasks, "com.shenlan.m.reverse1999", 49),
        )
        // zc.warfare 已经在 49 上 → 不需要搬
        assertTrue(VirtualDisplayTaskMover.escapedTaskIds(tasks, "com.zc.warfare", 49).isEmpty())
        // 函数只对"传入的包"生效；生产调用方只传虚拟屏目标包（targetPackage），所以不会误搬 KAI。
        assertEquals(listOf(138), VirtualDisplayTaskMover.escapedTaskIds(tasks, "com.KAI.ai", 49))
        // 与目标显示器一致时当然不需要搬
        assertTrue(VirtualDisplayTaskMover.escapedTaskIds(tasks, "com.KAI.ai", 0).isEmpty())
    }

    @Test
    fun isOnDisplayChecksTargetPackageAndDisplay() {
        val tasks = VirtualDisplayTaskMover.parseTasks(dumpsys)
        assertTrue(VirtualDisplayTaskMover.isOnDisplay(tasks, "com.zc.warfare", 49))
        assertFalse(VirtualDisplayTaskMover.isOnDisplay(tasks, "com.shenlan.m.reverse1999", 49))
        assertFalse(VirtualDisplayTaskMover.isOnDisplay(tasks, "com.zc.warfare", 0))
        assertFalse(VirtualDisplayTaskMover.isOnDisplay(emptyList(), "com.zc.warfare", 49))
    }

    @Test
    fun processNameMayDifferFromPackage() {
        // 真机：settings 的任务行是 A=1000:com.android.settings.root（系统进程名 ≠ 包名），
        // 只按全等匹配会判成"不在虚拟屏"。按"同包或其子进程"匹配。
        val tasks = listOf(VirtualDisplayTaskMover.TaskOnDisplay(171, 0, "com.android.settings.root"))
        assertTrue(VirtualDisplayTaskMover.isOnDisplay(tasks, "com.android.settings", 0))
        assertEquals(
            listOf(171),
            VirtualDisplayTaskMover.escapedTaskIds(tasks, "com.android.settings", 62),
        )
        // 不能误匹配前缀相似的其它包
        assertFalse(VirtualDisplayTaskMover.isOnDisplay(tasks, "com.android.settingsx", 0))
        val other = listOf(VirtualDisplayTaskMover.TaskOnDisplay(1, 0, "com.foobar"))
        assertFalse(VirtualDisplayTaskMover.isOnDisplay(other, "com.foo", 0))
    }

    @Test
    fun garbageInputDoesNotCrash() {
        assertTrue(VirtualDisplayTaskMover.parseTasks("").isEmpty())
        assertTrue(VirtualDisplayTaskMover.parseTasks("no display section here").isEmpty())
        assertTrue(
            VirtualDisplayTaskMover.parseTasks("Display #x (activities from top to bottom):\n* Task{a #1 A=1:x.y}")
                .isEmpty(),
        )
    }

    @Test
    fun globalSupervisorStateTasksAreNotAttributedToLastDisplay() {
        // 真机 dumpsys 片段：Display 分节之后有 `ActivityTaskSupervisor state:` 全局段，任务行形如
        // `topDisplayFocusedRootTask=Task{... A=uid:pkg}`；旧解析会把它算进"最后一个 Display 分节"
        // → activityOnDisplay 误报 true（真机上表现"明明在主屏/已崩溃，却报在虚拟屏上"）。
        val text = """
            Display #52 (activities from top to bottom):

            ActivityTaskSupervisor state:
              topDisplayFocusedRootTask=Task{39d698c #150 type=standard A=10576:com.KAI.ai U=0 visible=true}
              mLastFocusedRootTask=Task{a831798 #151 type=standard A=10704:com.zc.warfare}
        """.trimIndent()
        val tasks = VirtualDisplayTaskMover.parseTasks(text)
        assertTrue("顶格全局段的 Task 不能被算进 Display #52", tasks.isEmpty())
        assertFalse(VirtualDisplayTaskMover.isOnDisplay(tasks, "com.zc.warfare", 52))
    }
}
