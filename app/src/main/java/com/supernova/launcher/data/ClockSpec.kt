package com.supernova.launcher.data

import kotlinx.serialization.Serializable
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

@Serializable
data class ClockSpec(
    val face: Face = Face.DIGITAL,
    val format: Format = Format.SYSTEM,
    val zone: String = "",
    val seconds: Boolean = false,
    val date: Boolean = true,
    val font: Font = Font.SANS,
    val weight: Int = 500,
    val scale: Int = 100,
    val alignment: Alignment = Alignment.CENTER,
    val foreground: Int = -1,
    val accent: Int = 0xFFACDFFF.toInt(),
    val background: Int = 0xD51A202D.toInt(),
    val radius: Int = 24,
    val showTime: Boolean = true,
    // Existing and new clocks follow Home screen > Widget corner radius.
    // Keep radius as the remembered manual value when switching modes.
    val followWidgetRadius: Boolean = true,
    // Private font library key. No document URI or font data in layout backups.
    val customFont: String? = null
) {
    enum class Face { DIGITAL, STACKED, ANALOG }
    enum class Format { SYSTEM, H12, H24 }
    enum class Font { SANS, CONDENSED, SERIF, MONO }
    enum class Alignment { LEFT, CENTER, RIGHT }

    // Keep the previous date preference for when the time is shown again.
    val showDate: Boolean get() = !showTime || date

    fun zoneId(): ZoneId = if (zone.isEmpty()) ZoneId.systemDefault()
        else runCatching { ZoneId.of(zone) }.getOrDefault(ZoneId.systemDefault())

    fun use24(system24: Boolean) = format == Format.H24 || (format == Format.SYSTEM && system24)

    fun timeText(time: ZonedDateTime, system24: Boolean, locale: Locale): String {
        if (!showTime) return ""
        val h24 = use24(system24)
        val pattern = (if (h24) "HH:mm" else "hh:mm") +
            (if (seconds) ":ss" else "") + (if (h24) "" else " a")
        return DateTimeFormatter.ofPattern(pattern, locale).format(time)
    }

    fun delayMillis(now: Long): Long {
        if (!showTime) {
            val local = Instant.ofEpochMilli(now).atZone(zoneId())
            val tomorrow = local.toLocalDate().plusDays(1).atStartOfDay(local.zone)
            return tomorrow.toInstant().toEpochMilli() - now
        }
        val unit = if (seconds) Duration.ofSeconds(1).toMillis() else Duration.ofMinutes(1).toMillis()
        return unit - now % unit
    }
}
