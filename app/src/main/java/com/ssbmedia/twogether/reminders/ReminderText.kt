package com.ssbmedia.twogether.reminders

import com.ssbmedia.twogether.util.DateFormats
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

/** Wording shared by the Reminders screen and its notifications. */
object ReminderText {
    fun interval(minutes: Int): String = when {
        minutes == 60 -> "hour"
        minutes % 60 == 0 -> "${minutes / 60} hours"
        minutes > 60 && minutes % 30 == 0 -> "${minutes / 60}.5 hours"
        else -> "$minutes min"
    }

    fun time(minuteOfDay: Int): String = DateFormats.formatTime(LocalTime.of(minuteOfDay / 60, minuteOfDay % 60))

    fun day(d: DayOfWeek): String = d.getDisplayName(TextStyle.SHORT, Locale.US)

    fun label(r: Reminder): String = "${r.emoji} ${r.title}".trim()

    /** "Every hour, 9:00 AM to 9:00 PM", "Mon, Wed at 8:00 PM", "Once, tomorrow at 1:00 PM". */
    fun schedule(r: Reminder, today: LocalDate): String = when (r.kind) {
        RemindWhen.REPEAT -> {
            val hours = if (r.startMinute == r.endMinute) "all day" else "${time(r.startMinute)} to ${time(r.endMinute)}"
            "Every ${interval(r.intervalMinutes)}, $hours" + if (r.days == Reminder.ALL_DAYS) "" else ", ${days(r)}"
        }
        RemindWhen.DAILY -> "${days(r)} at ${time(r.atMinute)}"
        RemindWhen.ONCE -> "Once, ${relativeDay(LocalDate.ofEpochDay(r.onEpochDay), today)} at ${time(r.atMinute)}"
    }

    /** "today at 8:00 PM" for a moment in time. */
    fun moment(at: Long, now: Long, zone: ZoneId): String {
        val t = Instant.ofEpochMilli(at).atZone(zone)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return "${relativeDay(t.toLocalDate(), today)} at ${DateFormats.formatTime(t.toLocalTime())}"
    }

    private fun days(r: Reminder): String = when (r.days) {
        Reminder.ALL_DAYS -> "Every day"
        0b0011111 -> "Weekdays"
        0b1100000 -> "Weekends"
        else -> DayOfWeek.entries.filter(r::onDay).joinToString(", ", transform = ::day)
    }

    private fun relativeDay(d: LocalDate, today: LocalDate): String = when (d) {
        today -> "today"
        today.plusDays(1) -> "tomorrow"
        else -> DateFormats.formatDateLong(d)
    }

    /** One line telling this phone's owner what their partner did to one of their reminders. */
    fun change(before: Reminder?, after: Reminder, partnerName: String, today: LocalDate): String {
        val had = before?.ringsHere == true
        return when {
            !after.ringsHere -> "$partnerName removed ${label(before ?: after)}"
            !had -> "$partnerName added ${label(after)}. ${schedule(after, today)}" + if (after.enabled) "" else " (off)"
            before!!.enabled && !after.enabled -> "$partnerName turned off ${label(after)}"
            !before.enabled && after.enabled -> "$partnerName turned on ${label(after)}. ${schedule(after, today)}"
            else -> "$partnerName changed ${label(after)}. ${schedule(after, today)}"
        }
    }
}
