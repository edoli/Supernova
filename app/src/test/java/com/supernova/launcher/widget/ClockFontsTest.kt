package com.supernova.launcher.widget

import com.supernova.launcher.data.ClockSpec
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ClockFontsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun fontReferencesAndManualCornersSurviveFollowingHomeSettings() {
        val old = Json.decodeFromString<ClockSpec>("""{"radius":42}""")
        assertTrue(old.followWidgetRadius)
        assertEquals(42, WidgetCorners.clockDp(old, null))
        val key = "a".repeat(64) + "_시계 Font-Bold"
        val edited = old.copy(customFont = key, followWidgetRadius = false)
        val restored = Json.decodeFromString<ClockSpec>(Json.encodeToString(edited))
        assertEquals(edited, restored)
        assertEquals(42, WidgetCorners.clockDp(restored, 8))
        assertEquals(8, WidgetCorners.clockDp(restored.copy(followWidgetRadius = true), 8))
        assertTrue(ClockFonts.validKey(key))
        assertEquals("시계 Font-Bold", ClockFonts.label(key))
        assertFalse(ClockFonts.validKey("../$key"))
        assertFalse(ClockFonts.validKey(key + "/../../file"))
        assertFalse(ClockFonts.validKey("content://other/path"))
    }

    @Test
    fun existingClocksAndAllPresetsFollowTheHomeSliderIncludingZero() {
        val json = Json { ignoreUnknownKeys = true }
        val existing = listOf(false, true).map {
            json.decodeFromString<ClockSpec>("""{"systemRadius":$it,"radius":70}""")
        }
        for (spec in existing + ClockPreset.entries.map { it.spec } + ClockSpec(showTime = false)) {
            for (radius in listOf(0, 16, 32)) {
                assertEquals(radius, WidgetCorners.clockDp(spec, radius))
            }
        }
    }

    @Test
    fun importsAreBoundedAndNonFontHeadersAreRejected() {
        val target = folder.newFile()
        assertThrows(IllegalArgumentException::class.java) {
            ClockFonts.copyAndHash("not a font".byteInputStream(), target)
        }
        val tooLarge = ByteArray(16 * 1024 * 1024 + 1)
        assertThrows(IllegalArgumentException::class.java) {
            ClockFonts.copyAndHash(tooLarge.inputStream(), target)
        }
        assertTrue(target.length() < tooLarge.size)
    }

    @Test
    fun fontKeyIsStableAcrossImports() {
        val bytes = "OTTOtest".toByteArray()
        val key = ClockFonts.copyAndHash(bytes.inputStream(), folder.newFile())
        assertEquals(key, ClockFonts.copyAndHash(bytes.inputStream(), folder.newFile()))
        assertTrue(ClockFonts.validKey("${key}_Sample"))
    }
}
