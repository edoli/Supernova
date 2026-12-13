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
    fun fontReferencesAndManualCornersSurviveSystemMode() {
        val old = Json.decodeFromString<ClockSpec>("""{"radius":42}""")
        assertFalse(old.systemRadius)
        val key = "a".repeat(64) + "_시계 Font-Bold"
        val edited = old.copy(customFont = key, systemRadius = true)
        val restored = Json.decodeFromString<ClockSpec>(Json.encodeToString(edited))
        assertEquals(edited, restored)
        assertEquals(42, restored.copy(systemRadius = false).radius)
        assertTrue(ClockFonts.validKey(key))
        assertEquals("시계 Font-Bold", ClockFonts.label(key))
        assertFalse(ClockFonts.validKey("../$key"))
        assertFalse(ClockFonts.validKey(key + "/../../file"))
        assertFalse(ClockFonts.validKey("content://other/path"))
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
