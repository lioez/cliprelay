package com.loez.cliprelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeTest {
    @Test
    fun themeModeParsingDefaultsToSystem() {
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromKey(null))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromKey("unknown"))
        assertEquals(ThemeMode.LIGHT, ThemeMode.fromKey("light"))
        assertEquals(ThemeMode.DARK, ThemeMode.fromKey("dark"))
    }

    @Test
    fun paletteParsingDefaultsToSkyBlue() {
        assertEquals(AppPalette.SKY_BLUE, AppPalette.fromKey(null))
        assertEquals(AppPalette.SKY_BLUE, AppPalette.fromKey("invalid"))
        assertEquals(AppPalette.CLASSIC_TEAL, AppPalette.fromKey("classic_teal"))
        assertEquals(AppPalette.MUTED_PLUM, AppPalette.fromKey("muted_plum"))
    }

    @Test
    fun allNinePalettesHaveUniqueKeysAndValidSchemes() {
        val keys = AppPalette.entries.map { it.key }.toSet()
        assertEquals(9, AppPalette.entries.size)
        assertEquals(9, keys.size)
        AppPalette.entries.forEach { palette ->
            val light = palette.lightScheme()
            val dark = palette.darkScheme()
            assertTrue(light.primary != light.background)
            assertTrue(dark.primary != dark.background)
        }
    }

    @Test
    fun defaultThemePrefsUseSystemAndDynamicColor() {
        val prefs = ThemePrefs()
        assertEquals(ThemeMode.SYSTEM, prefs.mode)
        assertTrue(prefs.dynamicColor)
        assertEquals(AppPalette.SKY_BLUE, prefs.palette)
    }
}
