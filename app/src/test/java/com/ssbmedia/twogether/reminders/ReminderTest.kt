package com.ssbmedia.twogether.reminders

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** 23 December 2026 is a Wednesday. */
class ReminderTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private fun at(day: Int, h: Int, m: Int = 0) = LocalDateTime.of(2026, 12, day, h, m).atZone(zone).toInstant().toEpochMilli()
    private val min = 60_000L
    private val water = Reminder("w", "Drink water", "💧", updatedAt = at(23, 8))
    private val pic = Reminder("p", "Send a pic", "📸", kind = RemindWhen.DAILY, atMinute = 13 * 60, updatedAt = at(22, 8))
    private val once = Reminder("o", "Buy milk", kind = RemindWhen.ONCE, atMinute = 18 * 60,
        onEpochDay = LocalDate.of(2026, 12, 23).toEpochDay(), updatedAt = at(23, 8))
    private fun next(r: Reminder, now: Long) = ReminderSchedule.nextAt(r, now, zone)
    private fun due(r: Reminder, now: Long) = ReminderSchedule.isDue(r, now, zone)

    // ---- every few hours ----

    @Test fun `off, deleted or for the partner only means it never rings here`() {
        assertNull(next(water.copy(enabled = false), at(23, 12)))
        assertNull(next(water.copy(deleted = true), at(23, 12)))
        assertNull(next(water.copy(who = RemindWho.PARTNER), at(23, 12)))
        assertTrue(next(water.copy(who = RemindWho.BOTH), at(23, 12)) != null)
    }

    @Test fun `timer counts from the last time it was done`() =
        assertEquals(at(23, 12, 20), next(water.copy(doneAt = at(23, 11, 20)), at(23, 12)))

    @Test fun `an ignored reminder repeats after another interval`() =
        assertEquals(at(23, 13), next(water.copy(doneAt = at(23, 11), lastRemindedAt = at(23, 12)), at(23, 12)))

    @Test fun `past closing time waits for tomorrow, before opening waits for this morning`() {
        assertEquals(at(24, 9), next(water.copy(lastRemindedAt = at(23, 20, 30)), at(23, 20, 31)))
        assertEquals(at(23, 9), next(water.copy(updatedAt = 0, lastRemindedAt = at(22, 20)), at(23, 3)))
    }

    @Test fun `overnight window belongs to the day it starts on`() {
        val night = water.copy(startMinute = 22 * 60, endMinute = 6 * 60, days = 0b0000100, updatedAt = at(20, 8)) // Wednesday
        assertTrue(ReminderSchedule.isActive(at(23, 23), night, zone))
        assertTrue(ReminderSchedule.isActive(at(24, 5), night, zone))
        assertFalse(ReminderSchedule.isActive(at(23, 5), night, zone))
        assertFalse(ReminderSchedule.isActive(at(24, 23), night, zone))
        assertEquals(at(23, 22), next(night, at(23, 7)))
        assertEquals(at(30, 22), next(night, at(24, 7)))
    }

    @Test fun `equal start and end means all day, from midnight of the next chosen day`() {
        val allDay = water.copy(startMinute = 600, endMinute = 600, updatedAt = at(20, 8))
        assertTrue(due(allDay, at(23, 3)))
        assertEquals(at(25, 0), next(allDay.copy(days = 0b0010000), at(23, 3))) // Friday
    }

    @Test fun `weekday timer skips the weekend`() =
        assertEquals(at(28, 9), next(water.copy(days = 0b0011111, lastRemindedAt = at(25, 20, 30)), at(25, 20, 31)))

    @Test fun `overdue rings now, and a duplicate alarm right after does not`() {
        assertEquals(at(23, 15), next(water.copy(lastRemindedAt = at(23, 10)), at(23, 15)))
        assertFalse(due(water.copy(lastRemindedAt = at(23, 12)), at(23, 12) + 1_000))
    }

    // ---- at a set time ----

    @Test fun `set time rings today, then tomorrow`() {
        assertEquals(at(23, 13), next(pic, at(23, 12)))
        assertTrue(due(pic, at(23, 13)))
        assertEquals(at(24, 13), next(pic.copy(lastRemindedAt = at(23, 13)), at(23, 13)))
    }

    @Test fun `set time only on chosen days`() =
        assertEquals(at(26, 13), next(pic.copy(days = 0b0100000), at(23, 12)))

    @Test fun `creating a time that already passed today starts tomorrow`() =
        assertEquals(at(24, 13), next(pic.copy(updatedAt = at(23, 15)), at(23, 15)))

    @Test fun `a set time missed while the phone was off still rings, but not half a day late`() {
        assertTrue(due(pic, at(23, 16)))
        assertEquals(at(24, 13), next(pic, at(23, 20)))
        assertTrue(due(pic.copy(atMinute = 23 * 60), at(23, 2))) // Yesterday's 11 PM, at 2 AM.
    }

    @Test fun `marking it done early does not cancel the set time`() =
        assertEquals(at(23, 13), next(pic.copy(doneAt = at(23, 0, 10)), at(23, 12)))

    // ---- once ----

    @Test fun `once rings once`() {
        assertEquals(at(23, 18), next(once, at(23, 12)))
        assertTrue(due(once, at(23, 18)))
        assertNull(next(once.copy(lastRemindedAt = at(23, 18)), at(23, 18, 1)))
    }

    @Test fun `once arriving late still rings within a day, then never`() {
        assertTrue(due(once, at(24, 9)))
        assertNull(next(once, at(24, 19)))
    }

    // ---- snooze, clock problems, the shared alarm ----

    @Test fun `snooze overrides everything, even a one-time or switched-off reminder`() {
        val snooze = at(23, 12, 10)
        for (r in listOf(water, pic, once.copy(lastRemindedAt = at(23, 12)), water.copy(enabled = false))) {
            assertEquals(snooze, next(r.copy(snoozeUntil = snooze), at(23, 12)))
            assertTrue(due(r.copy(snoozeUntil = snooze), snooze))
        }
        assertEquals(at(23, 23, 5), next(water.copy(snoozeUntil = at(23, 23, 5)), at(23, 23)))
    }

    @Test fun `reminders keep ringing after a wrong clock is corrected`() {
        val wrong = at(30, 12) // Everything was stamped while the clock was a week ahead.
        for (r in listOf(water, pic)) {
            var s = r.copy(updatedAt = wrong, doneAt = wrong, lastRemindedAt = wrong, snoozeUntil = wrong)
            assertTrue(due(s, at(23, 13)))
            s = s.copy(lastRemindedAt = at(23, 13), snoozeUntil = 0L)
            assertFalse(due(s, at(23, 13, 1)))
            assertTrue(next(s, at(23, 13, 1))!! <= at(24, 13))
        }
    }

    @Test fun `the alarm is armed for whichever reminder is first`() {
        val s = ReminderState(listOf(once, pic, water.copy(lastRemindedAt = at(23, 12, 30))))
        assertEquals(at(23, 13), ReminderSchedule.nextAlarmAt(s, at(23, 12, 30), zone))
        assertNull(ReminderSchedule.nextAlarmAt(ReminderState(), at(23, 12), zone))
    }

    // ---- sync ----

    private val now = at(23, 12)
    private fun st(vararg r: Reminder) = ReminderState(r.toList())
    private fun send(from: ReminderState, to: ReminderState, offset: Long = 0L, t: Long = now, ble: Boolean = true) =
        ReminderSync.merge(to, JSONObject(ReminderSync.toWire(from, ble).toString()), offset, t)
    private fun ReminderState.only() = items.single()
    private fun new(r: Reminder, t: Long = now) = ReminderSync.edited(null, r, t)

    @Test fun `a reminder I make for my partner rings on their phone and tells them`() {
        val r = send(st(new(pic.copy(who = RemindWho.PARTNER))), ReminderState())
        assertEquals(RemindWho.ME, r.state.only().who)
        assertFalse(r.state.only().editedByMe)
        assertEquals(null to r.state.only(), r.changes.single())
        assertEquals("Sam added 📸 Send a pic. Every day at 1:00 PM", ReminderText.change(null, r.state.only(), "Sam", LocalDate.of(2026, 12, 23)))
    }

    @Test fun `one for both rings on both, and one for myself shows up without a notification`() {
        assertEquals(RemindWho.BOTH, send(st(new(pic.copy(who = RemindWho.BOTH))), ReminderState()).state.only().who)
        val mine = send(st(new(pic)), ReminderState())
        assertEquals(RemindWho.PARTNER, mine.state.only().who)
        assertTrue(mine.changes.isEmpty())
    }

    @Test fun `my own edits coming back from the partner are not announced`() {
        val a = st(new(pic))
        val b = send(a, ReminderState()).state
        assertTrue(send(b, ReminderState()).changes.isEmpty()) // This phone was wiped and re-synced.
    }

    @Test fun `the owner can switch it back off and that wins on both phones`() {
        var a = st(new(water.copy(who = RemindWho.PARTNER)))
        var b = send(a, ReminderState()).state
        b = b.edit("w") { ReminderSync.edited(it, it.copy(enabled = false), now + min) }
        b = send(a, b, t = now + min).state // A's stale "on" arrives again.
        assertFalse(b.only().enabled)
        a = send(b, a, t = now + min).state
        assertFalse(a.only().enabled)
        assertFalse(a.only().editedByMe)
    }

    @Test fun `different reminders edited on both phones at once are both kept`() {
        val a = st(new(water))
        val b = st(new(pic))
        assertEquals(setOf("w", "p"), send(b, a).state.items.map { it.id }.toSet())
        assertEquals(setOf("w", "p"), send(a, b).state.items.map { it.id }.toSet())
    }

    @Test fun `a deletion reaches the partner and an old copy cannot undo it`() {
        val a = st(new(water.copy(who = RemindWho.PARTNER)))
        val b = send(a, ReminderState()).state
        val gone = a.edit("w") { ReminderSync.edited(it, it.copy(deleted = true), now + min) }
        val r = send(gone, b, t = now + min)
        assertTrue(r.state.live.isEmpty())
        assertEquals("Sam removed 💧 Drink water", r.changes.single().let { ReminderText.change(it.first, it.second, "Sam", LocalDate.of(2026, 12, 23)) })
        assertTrue(send(b, gone, t = now + min).state.live.isEmpty())
        assertTrue(send(gone, ReminderState(), t = now + min).state.items.isEmpty())
        assertTrue(ReminderSync.purge(gone, now + 61L * 24 * 60 * min).items.isEmpty())
        assertEquals(1, ReminderSync.purge(gone, now + min).items.size)
    }

    @Test fun `an edit wins even if this phone's clock is behind, and clears a snooze`() {
        val old = water.copy(updatedAt = now + 3 * min, snoozeUntil = now)
        val e = ReminderSync.edited(old, old.copy(enabled = false), now)
        assertTrue(e.updatedAt > old.updatedAt)
        assertEquals(0L, e.snoozeUntil)
    }

    @Test fun `repeated syncs settle and never ratchet timestamps`() {
        var a = st(new(water.copy(who = RemindWho.PARTNER)))
        var b = send(a, ReminderState(), offset = -300).state
        val settled = b.only().updatedAt
        repeat(5) { a = send(b, a, offset = -300).state; b = send(a, b, offset = -300).state }
        assertEquals(settled, b.only().updatedAt)
    }

    @Test fun `clock skew is corrected`() {
        val peerNow = now + 60 * min
        assertEquals(now, send(st(new(water, peerNow)), ReminderState(), offset = 60 * min).state.only().updatedAt)
    }

    @Test fun `bad rows are ignored without losing the good ones`() {
        val good = new(pic)
        val bad = listOf(
            new(water).copy(intervalMinutes = 1), new(water).copy(startMinute = 5000), new(water).copy(days = 0),
            new(water).copy(title = " "), new(water).copy(id = "../x"), new(water).copy(updatedAt = now + 60 * min)
        )
        for (b in bad) assertEquals(listOf("p"), send(st(b, good), ReminderState()).state.items.map { it.id })
    }

    @Test fun `done reaches the partner without touching the reminder itself`() {
        val a = st(new(water)).edit("w") { it.copy(doneAt = now) }
        val b = send(a, send(st(new(water)), ReminderState()).state).state
        assertEquals(now, b.only().partnerDoneAt)
        assertEquals(0L, b.only().doneAt)
    }

    @Test fun `remind now rings once even when it arrives by both routes, on an off reminder too`() {
        val a = st(new(water.copy(who = RemindWho.PARTNER, enabled = false)).copy(outNudgeId = "n1", outNudgeAt = now))
        val first = send(a, ReminderState(), ble = false)
        assertEquals(listOf("w"), first.nudges.map { it.id })
        assertTrue(send(a, first.state, offset = -300).nudges.isEmpty())
    }

    @Test fun `an old, replayed or misdirected remind now never rings`() {
        fun nudge(id: String, t: Long, who: RemindWho = RemindWho.PARTNER) = st(new(water.copy(who = who), at(23, 9)).copy(outNudgeId = id, outNudgeAt = t))
        assertTrue(send(nudge("n1", now - 31 * min), ReminderState()).nudges.isEmpty())
        val latest = send(nudge("n2", now), ReminderState()).state
        assertTrue(send(nudge("n1", now - min), latest).nudges.isEmpty())
        assertTrue(send(nudge("n3", now, RemindWho.ME), ReminderState()).nudges.isEmpty())
    }

    @Test fun `the link key only ever goes over bluetooth`() {
        val s = ReminderState(myLinkKey = "ab".repeat(32))
        assertFalse(ReminderSync.toWire(s, includeLinkKey = false).toString().contains(s.myLinkKey))
        assertEquals(s.myLinkKey, send(s, ReminderState()).state.partnerLinkKey)
        assertEquals("keep", send(s, ReminderState(partnerLinkKey = "keep"), ble = false).state.partnerLinkKey)
    }

    // ---- text ----

    @Test fun `schedules read naturally`() {
        val today = LocalDate.of(2026, 12, 23)
        assertEquals("Every hour, 9:00 AM to 9:00 PM", ReminderText.schedule(water, today))
        assertEquals("Every 1.5 hours, all day, Weekdays", ReminderText.schedule(water.copy(intervalMinutes = 90, startMinute = 0, endMinute = 0, days = 0b0011111), today))
        assertEquals("Mon, Wed at 1:00 PM", ReminderText.schedule(pic.copy(days = 0b0000101), today))
        assertEquals("Once, today at 6:00 PM", ReminderText.schedule(once, today))
        assertEquals("Once, tomorrow at 6:00 PM", ReminderText.schedule(once, today.minusDays(1)))
    }

    @Test fun `titles are cut without splitting an emoji`() {
        assertEquals("a b", ReminderSync.cleanText(" a\nb ", 10))
        assertEquals("abc", ReminderSync.cleanText("abc💧", 4))
    }

    // ---- storage, backup and pairing ----

    private val full = water.copy(
        editedByMe = false, doneAt = 1, partnerDoneAt = 2, outNudgeId = "o", outNudgeAt = 3, inNudgeId = "i", inNudgeAt = 4,
        lastRemindedAt = 5, snoozeUntil = 6
    )

    @Test fun `state survives a round trip and garbage falls back to defaults`() {
        val s = ReminderState(listOf(full, pic, once.copy(deleted = true)), true, true, "tag", "k1", "k2", "d", 7, "m")
        assertEquals(s, ReminderStore.decode(ReminderStore.encode(s)))
        assertEquals(ReminderState(), ReminderStore.decode("{nope"))
    }

    @Test fun `a backup holds my reminders and no keys`() {
        val s = ReminderState(listOf(water, pic.copy(who = RemindWho.PARTNER), once.copy(deleted = true)), myLinkKey = "SECRET", partnerLinkKey = "SECRET")
        val b = ReminderStore.toBackup(s)
        assertEquals(1, b.length())
        assertEquals("w", b.getJSONObject(0).getString("id"))
        assertFalse(b.toString().contains("SECRET"))
    }

    @Test fun `a new partner inherits nothing shared with the old one`() {
        val old = ReminderState(listOf(full.copy(who = RemindWho.BOTH), pic.copy(who = RemindWho.PARTNER)), true, true, "old", "mine", "theirs")
        val fresh = ReminderStore.resetForPairing(old, "new", "newkey")
        assertEquals(ReminderState(fresh.items, pairTag = "new", myLinkKey = "newkey"), fresh)
        assertNotEquals("w", fresh.only().id)
        assertEquals(RemindWho.ME, fresh.only().who)
        assertEquals(0L, fresh.only().partnerDoneAt)
        assertEquals(listOf(water), ReminderStore.resetForPairing(st(water), "new", "k").items) // First pairing keeps all.
    }

    // ---- sound ----

    private val chime = "content://media/internal/audio/media/12?title=Chime&canonical=1"

    @Test fun `the sound is saved and backed up here but never sent`() {
        val s = ReminderState(listOf(water.copy(sound = chime), pic.copy(sound = Reminder.SOUND_SILENT)))
        assertEquals(s, ReminderStore.decode(ReminderStore.encode(s)))
        assertEquals(chime, ReminderStore.fromLocalJson(ReminderStore.toBackup(s).getJSONObject(0))!!.sound)
        assertFalse(ReminderSync.toWire(s, includeLinkKey = true).toString().contains("sound"))
    }

    @Test fun `the partner's edit keeps my sound and can't set one`() {
        val mine = ReminderState(listOf(water.copy(sound = chime)))
        val edit = ReminderState(listOf(water.copy(title = "Tea", who = RemindWho.PARTNER, updatedAt = at(23, 9))))
        val wire = ReminderSync.toWire(edit, includeLinkKey = false)
        wire.getJSONArray("items").getJSONObject(0).put("sound", "silent")
        assertEquals("Tea" to chime, ReminderSync.merge(mine, wire, 0L, at(23, 10)).state.items.single().let { it.title to it.sound })
        assertEquals("", ReminderSync.merge(ReminderState(), wire, 0L, at(23, 10)).state.items.single().sound)
    }

    @Test fun `reminders saved by older versions, and junk, use the default sound`() {
        assertEquals("", ReminderStore.fromLocalJson(ReminderSync.contentToJson(water))!!.sound)
        assertEquals("", Reminder.cleanSound("file:///sdcard/x.mp3"))
        assertEquals("", Reminder.cleanSound("content://" + "x".repeat(1_000)))
    }

    // ---- encryption and packing ----

    private val k1 = "11".repeat(32)
    private val k2 = "22".repeat(32)

    @Test fun `both phones derive the same channel and can read each other`() {
        val a = ReminderCrypto.from(k1, k2)!!
        val b = ReminderCrypto.from(k2, k1)!!
        assertEquals(a.topic, b.topic)
        assertTrue(a.topic.matches(Regex("[A-Za-z0-9]{1,64}")))
        assertEquals("hello 💧", b.open(a.seal("hello 💧".toByteArray()))!!.toString(Charsets.UTF_8))
        assertNotEquals(a.seal(byteArrayOf(1)), a.seal(byteArrayOf(1)))
    }

    @Test fun `strangers and tampering are rejected`() {
        val a = ReminderCrypto.from(k1, k2)!!
        val sealed = a.seal("hello".toByteArray())
        assertNull(ReminderCrypto.from(k1, "33".repeat(32))!!.open(sealed))
        assertNull(a.open((if (sealed[20] == 'A') 'B' else 'A').let { sealed.replaceRange(20, 21, it.toString()) }))
        assertNull(a.open("not base64 !!"))
        assertNull(a.open(""))
        assertNull(ReminderCrypto.from(k1, ""))
        assertNull(ReminderPacking.unpack(sealed, a)) // Ours, but not a packed list.
    }

    @Test fun `any list is split to fit the relay and arrives whole`() {
        val a = ReminderCrypto.from(k1, k2)!!
        val rnd = java.util.Random(1)
        val many = ReminderState((1..Reminder.MAX_LIVE).map { i ->
            val title = (1..Reminder.MAX_TITLE).map { (0x0905 + rnd.nextInt(50)).toChar() }.joinToString("") // Hindi, barely compressible
            new(water.copy(id = java.util.UUID.randomUUID().toString(), title = title, who = RemindWho.PARTNER, startMinute = i))
                .copy(outNudgeId = java.util.UUID.randomUUID().toString(), outNudgeAt = now)
        })
        val messages = ReminderPacking.pack(many, "me", a)
        assertTrue(messages.size > 1)
        assertTrue(messages.all { it.length <= ReminderPacking.MAX_MESSAGE })
        var b = ReminderState()
        for (m in messages) b = ReminderSync.merge(b, ReminderPacking.unpack(m, a)!!.getJSONObject("reminders"), 0L, now).state
        assertEquals(many.items.map { it.id to it.title }, b.items.map { it.id to it.title })
        assertEquals(1, ReminderPacking.pack(ReminderState(many.items.take(4)), "me", a).size)
        assertEquals(1, ReminderPacking.pack(ReminderState(), "me", a).size)
    }
}
