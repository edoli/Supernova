package com.supernova.launcher.data

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

class ClockSpecTest {
    private val midnight = ZonedDateTime.parse("2026-12-13T00:03:05+09:00[Asia/Seoul]")

    @Test
    fun overridesAndSystemFormat() {
        val spec = ClockSpec()
        assertEquals("00:03", spec.timeText(midnight, true, Locale.US))
        assertEquals("12:03 AM", spec.timeText(midnight, false, Locale.US))
        val twelve = spec.copy(format = ClockSpec.Format.H12, seconds = true)
        assertEquals("12:03:05 PM", twelve.timeText(midnight.plusHours(12), true, Locale.US))
        val london = spec.copy(zone = "Europe/London", format = ClockSpec.Format.H24)
        assertEquals("15:03", london.timeText(midnight.withZoneSameInstant(london.zoneId()), false, Locale.US))
        assertEquals(ZoneId.systemDefault(), spec.copy(zone = "missing").zoneId())
    }

    @Test
    fun dateOnlyWorksWithEveryFaceAndPreservesTheOldSettings() {
        assertTrue(Json.decodeFromString<ClockSpec>("{}").showTime)
        for (face in ClockSpec.Face.entries) {
            val original = ClockSpec(face = face, seconds = true, date = false)
            val dateOnly = original.copy(showTime = false)
            val restored = Json.decodeFromString<ClockSpec>(Json.encodeToString(dateOnly))
            assertTrue(restored.showDate)
            assertEquals("", restored.timeText(midnight, true, Locale.KOREA))
            assertEquals(original, restored.copy(showTime = true))
        }
    }

    @Test
    fun dateOnlyWaitsForMidnightInTheSelectedZone() {
        val spec = ClockSpec(showTime = false, seconds = true, zone = "Asia/Seoul")
        val lastMillisecond = ZonedDateTime.parse("2026-12-13T14:59:59.999Z").toInstant().toEpochMilli()
        assertEquals(1L, spec.delayMillis(lastMillisecond))
        val spring = ZonedDateTime.parse("2026-03-08T00:00-05:00[America/New_York]")
        assertEquals(23 * 3600000L, spec.copy(zone = spring.zone.id).delayMillis(spring.toInstant().toEpochMilli()))
    }

    @Test
    fun schedulesOnExactBoundaries() {
        assertEquals(60000L, ClockSpec().delayMillis(120000))
        assertEquals(1L, ClockSpec().delayMillis(59999))
        assertEquals(430L, ClockSpec(seconds = true).delayMillis(12570))
    }

    @Test
    fun restorePreservesEachClockAndOnlyRebindsExternalWidgets() {
        val clock = LauncherItem("one", ItemType.WIDGET, clock = ClockSpec())
        val second = clock.copy(id = "two", clock = ClockSpec(
            face = ClockSpec.Face.STACKED, zone = "Asia/Seoul", background = 0, date = false, weight = 750
        ))
        val old = Json.decodeFromString<LauncherItem>(
            """{"id":"legacy","itemType":"WIDGET","widgetProvider":"test/widget","appWidgetId":5}"""
        )
        assertNull(old.clock)
        val model = LauncherModel(items = listOf(clock, second, old))
        val restored = Json.decodeFromString<LauncherModel>(Json.encodeToString(model))
        val cleared = RestoredWidgets.withStaleCleared(restored) { _, _ -> false }
        assertEquals(listOf(clock, second, old.copy(appWidgetId = null)), cleared.items)
        assertEquals(1, RestoredWidgets.needingRebind(cleared))
    }
}
