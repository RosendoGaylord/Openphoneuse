package com.phoneuse.ui.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SpectralThemeTest {
    @Test
    fun darkPresetsMatchAetherCoreColors() {
        val amber = puPalette(dark = true, spectralPreset = 0)
        val cyan = puPalette(dark = true, spectralPreset = 1)
        val crimson = puPalette(dark = true, spectralPreset = 2)

        assertEquals(Color(0xFFFFBF2C), amber.accent)
        assertEquals(Color(0xFF0F0904), amber.bg)
        assertEquals(Color(0xFF19D9ED), cyan.accent)
        assertEquals(Color(0xFF050C18), cyan.bg)
        assertEquals(Color(0xFFFA3359), crimson.accent)
        assertEquals(Color(0xFF14060C), crimson.bg)

        assertNotEquals(amber.primary, cyan.primary)
        assertNotEquals(cyan.primary, crimson.primary)
        assertNotEquals(amber.surface, crimson.surface)
    }

    @Test
    fun lightPresetsRemainDistinctAndHighContrast() {
        val amber = puPalette(dark = false, spectralPreset = 0)
        val cyan = puPalette(dark = false, spectralPreset = 1)
        val crimson = puPalette(dark = false, spectralPreset = 2)

        assertNotEquals(amber.accent, cyan.accent)
        assertNotEquals(cyan.accent, crimson.accent)
        assertNotEquals(amber.bg, cyan.bg)
        assertEquals(false, amber.dark)
        assertEquals(false, cyan.dark)
        assertEquals(false, crimson.dark)
    }

    @Test
    fun unknownPresetFallsBackToCyan() {
        assertEquals(DarkPu, puPalette(dark = true, spectralPreset = 99))
        assertEquals(LightPu, puPalette(dark = false, spectralPreset = -1))
    }
}
