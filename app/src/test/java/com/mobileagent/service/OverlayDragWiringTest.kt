package com.mobileagent.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayDragWiringTest {

    private fun source(): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/service/OverlayController.kt"),
            File("app/src/main/java/com/mobileagent/service/OverlayController.kt"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到 OverlayController.kt")
    }

    @Test
    fun `collapsed pill and expanded card have drag wiring`() {
        val src = source()
        assertTrue(src.contains("installDragGesture(pillView)"))
        assertTrue(src.contains("installDragGesture(dragBar)"))
        assertTrue(src.contains("MotionEvent.ACTION_MOVE"))
        assertTrue(src.contains("updateViewLayout(root, params)"))
        assertTrue(src.contains("persistPosition()"))
    }

    @Test
    fun `drag does not restore outside touch window flag`() {
        val src = source()
        assertFalse(src.contains("WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH"))
    }
}
