package com.mobileagent.ui.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemePresetsTest {

    @Test
    fun idsAreUniqueAndStable() {
        val ids = ThemePresets.all.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(listOf("kai", "forest", "violet", "graphite"), ids)
    }

    @Test
    fun unknownThemeFallsBackToBrandDefault() {
        assertSame(ThemePresets.kai, ThemePresets.byId(null))
        assertSame(ThemePresets.kai, ThemePresets.byId(""))
        assertSame(ThemePresets.kai, ThemePresets.byId("not-a-theme"))
        assertSame(ThemePresets.forest, ThemePresets.byId("forest"))
    }

    @Test
    fun amoledUsesPureBlackBackgroundAndSurface() {
        val scheme = ThemePresets.violet.dark.amoledBlack()
        assertEquals(Color.Black, scheme.background)
        assertEquals(Color.Black, scheme.surface)
        assertTrue(scheme.surfaceVariant != Color.Black) // 卡片层次还在
    }
}
