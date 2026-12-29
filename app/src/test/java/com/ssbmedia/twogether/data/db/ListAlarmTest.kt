package com.ssbmedia.twogether.data.db

import com.ssbmedia.twogether.data.backup.BackupManager
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class ListAlarmTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val oct28 = LocalDate.of(2027, 10, 28).toEpochDay()
    private fun at(month: Int, day: Int, hour: Int, minute: Int = 0) =
        LocalDateTime.of(2027, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()
    private fun ListAlarm.due(since: Long, now: Long) = isDue(since, now, zone, dayStartHour = 4)

    private val from = ListAlarm(100, oct28)
    private val only = from.copy(onlyThatDay = true)

    @Test fun `without a day it rings on any day`() {
        assertFalse(ListAlarm(100).due(at(3, 1, 10), at(3, 1, 11, 39)))
        assertTrue(ListAlarm(100).due(at(3, 1, 10), at(3, 1, 11, 40)))
        assertFalse(ListAlarm().due(at(3, 1, 10), at(3, 2, 10)))
    }

    @Test fun `from a date on, it stays quiet before that date and rings on it and every later day`() {
        assertFalse(from.due(at(10, 27, 10), at(10, 27, 20)))
        assertFalse(from.due(at(10, 28, 18), at(10, 28, 19, 39)))
        assertTrue(from.due(at(10, 28, 18), at(10, 28, 19, 40)))
        assertTrue(from.due(at(12, 5, 18), at(12, 5, 19, 40)))
    }

    @Test fun `only on a date, it rings on that date and never after`() {
        assertFalse(only.due(at(10, 27, 10), at(10, 27, 20)))
        assertTrue(only.due(at(10, 28, 18), at(10, 28, 19, 40)))
        assertFalse(only.due(at(10, 29, 18), at(10, 29, 21)))
    }

    @Test fun `a date night past midnight is still that date`() {
        assertTrue(only.due(at(10, 28, 23), at(10, 29, 0, 40)))
        assertFalse(only.due(at(10, 28, 23), at(10, 29, 4)))
        assertFalse(from.due(at(10, 27, 20), at(10, 28, 1)))
    }

    @Test fun `already together when the date starts, the minutes count from its start`() {
        assertFalse(from.due(at(10, 27, 18), at(10, 28, 4)))
        assertFalse(from.due(at(10, 27, 18), at(10, 28, 5, 39)))
        assertTrue(from.due(at(10, 27, 18), at(10, 28, 5, 40)))
    }

    @Test fun `only a single-date alarm can be over`() {
        assertTrue(only.isOver(LocalDate.of(2027, 10, 29)))
        assertFalse(only.isOver(LocalDate.of(2027, 10, 28)))
        assertFalse(from.isOver(LocalDate.of(2027, 10, 29)))
    }

    @Test fun `it round-trips through lists and ideas`() {
        val a = only.copy(sound = "silent")
        assertEquals(a, DateIdea(id = "i", text = "t", updatedAt = 1).withAlarm(a).alarm)
        assertEquals(a, ListCategory("l", "n", 1, 1).withAlarm(a).alarm)
        assertEquals(ListAlarm(), DateIdea(id = "i", text = "t", updatedAt = 1).alarm)
    }

    @Test fun `a bad value from a backup drops the alarm, never just its day`() {
        assertEquals(only, ListAlarm.cleaned(100, oct28, true, null))
        assertEquals(ListAlarm(), ListAlarm.cleaned(100, -5, true, null))
        assertEquals(ListAlarm(), ListAlarm.cleaned(0, oct28, true, null))
        assertEquals("", ListAlarm.cleaned(100, null, false, "file:///x").sound)
    }

    // The real parser, on rows as buildManifest writes them.
    private fun parse(fn: String, row: JSONObject): Any? {
        val m = BackupManager::class.java.declaredMethods.first { it.name == fn && it.parameterTypes.firstOrNull() == JSONArray::class.java }
        m.isAccessible = true
        return (m.invoke(BackupManager, JSONArray().put(row), 10_000L) as List<*>).single()
    }

    @Test fun `backups restore the day and sound, and older backups still work`() {
        fun row(minutesKey: String) = JSONObject().put("id", "x").put("text", "t").put("name", "n").put("createdAt", 5_000L)
            .put("updatedAt", 5_000L).put(minutesKey, 100)
        fun JSONObject.full() = put("remindDay", oct28).put("remindOnlyThatDay", true).put("remindSound", "silent")
        val full = only.copy(sound = "silent")
        assertEquals(full, (parse("parseDateIdeas", row("remindAfterTogetherMinutes").full()) as DateIdea).alarm)
        assertEquals(ListAlarm(100), (parse("parseDateIdeas", row("remindAfterTogetherMinutes")) as DateIdea).alarm)
        assertEquals(full, (parse("parseListCategories", row("defaultRemindAfterTogetherMinutes").full()) as ListCategory).alarm)
        assertEquals(ListAlarm(100), (parse("parseListCategories", row("defaultRemindAfterTogetherMinutes")) as ListCategory).alarm)
    }
}
