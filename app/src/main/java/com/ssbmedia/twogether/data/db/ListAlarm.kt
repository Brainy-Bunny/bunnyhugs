package com.ssbmedia.twogether.data.db

import com.ssbmedia.twogether.data.repo.DateIdeaRepository
import com.ssbmedia.twogether.data.repo.DayNoteRepository
import com.ssbmedia.twogether.reminders.Reminder
import com.ssbmedia.twogether.stats.StatsCalculator
import java.time.LocalDate
import java.time.ZoneId

/** The "ring after we've been together a while" alarm of one list or one idea. Stays on this phone. */
data class ListAlarm(
    /** Null means no alarm. */
    val minutes: Int? = null,
    /** Epoch day to wait for; null rings on any day. */
    val day: Long? = null,
    /** True rings only on [day], false from [day] on. */
    val onlyThatDay: Boolean = false,
    /** Same values as [Reminder.sound]. */
    val sound: String = ""
) {
    /**
     * Whether it should ring now, given when this time together began. Days start at [dayStartHour] like
     * everywhere else in the app, so a date night running past midnight still counts as the evening's day.
     * Time together before [day] begins doesn't count: otherwise a couple already together for hours would be
     * rung at the exact moment the day starts.
     */
    fun isDue(togetherSince: Long, now: Long, zone: ZoneId, dayStartHour: Int): Boolean {
        if (minutes == null || minutes <= 0) return false
        var countFrom = togetherSince
        if (day != null) {
            val date = LocalDate.ofEpochDay(day)
            val start = StatsCalculator.logicalDayStartMillis(date, zone, dayStartHour)
            if (now < start) return false
            if (onlyThatDay && now >= StatsCalculator.logicalDayStartMillis(date.plusDays(1), zone, dayStartHour)) return false
            countFrom = maxOf(togetherSince, start)
        }
        return now - countFrom >= minutes * 60_000L
    }

    /** An "only that day" alarm whose day is over: it will never ring again. */
    fun isOver(today: LocalDate): Boolean = minutes != null && day != null && onlyThatDay && day < today.toEpochDay()

    companion object {
        /** For values from a backup file: anything out of range is dropped rather than trusted. */
        fun cleaned(minutes: Int?, day: Long?, onlyThatDay: Boolean, sound: String?): ListAlarm {
            val okMinutes = minutes?.takeIf { DateIdeaRepository.isPlausibleReminderMinutes(it) }
            val okDay = day?.takeIf { DayNoteRepository.isPlausibleEpochDay(it) }
            // Losing just the day would turn "on 28 October" into "every time", so the whole alarm goes.
            if (okMinutes == null || okDay != day) return ListAlarm()
            return ListAlarm(okMinutes, okDay, onlyThatDay && okDay != null, Reminder.cleanSound(sound.orEmpty()))
        }
    }
}

val DateIdea.alarm get() = ListAlarm(remindAfterTogetherMinutes, remindDay, remindOnlyThatDay, remindSound.orEmpty())
val ListCategory.alarm get() = ListAlarm(defaultRemindAfterTogetherMinutes, remindDay, remindOnlyThatDay, remindSound.orEmpty())

fun DateIdea.withAlarm(a: ListAlarm) = copy(
    remindAfterTogetherMinutes = a.minutes, remindDay = a.day, remindOnlyThatDay = a.onlyThatDay, remindSound = a.sound.ifEmpty { null }
)
fun ListCategory.withAlarm(a: ListAlarm) = copy(
    defaultRemindAfterTogetherMinutes = a.minutes, remindDay = a.day, remindOnlyThatDay = a.onlyThatDay, remindSound = a.sound.ifEmpty { null }
)
