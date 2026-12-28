package com.ssbmedia.twogether.reminders

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Shared reminders, for anything: drink water, send a pic, take medicine. EITHER partner can create, change
 * or delete any of them, and each says whose phone it rings on. Both phones hold the full list, written from
 * their own point of view; [ReminderSync.merge] swaps "me" and "partner" on arrival, so no device ids are
 * needed. Conflicts resolve last-write-wins per reminder, like every other synced entity.
 *
 * Everything in this file is pure (no Android types) so it can be unit-tested directly.
 */
enum class RemindWho {
    ME, PARTNER, BOTH;

    val includesMe get() = this != PARTNER
    val includesPartner get() = this != ME
    fun swapped() = when (this) { ME -> PARTNER; PARTNER -> ME; BOTH -> BOTH }
}

enum class RemindWhen {
    /** Every [Reminder.intervalMinutes] between startMinute and endMinute, on the chosen days. */
    REPEAT,
    /** At [Reminder.atMinute] on the chosen days. */
    DAILY,
    /** Once, at [Reminder.atMinute] on [Reminder.onEpochDay]. */
    ONCE
}

data class Reminder(
    val id: String,
    val title: String,
    val emoji: String = "⏰",
    val who: RemindWho = RemindWho.ME,
    val kind: RemindWhen = RemindWhen.REPEAT,
    // All times are minutes since local midnight, read in the time zone of the phone that rings.
    val intervalMinutes: Int = 60,
    /** Both ends inclusive. start > end wraps past midnight; start == end means all day. */
    val startMinute: Int = 9 * 60,
    val endMinute: Int = 21 * 60,
    val atMinute: Int = 20 * 60,
    val onEpochDay: Long = 0L,
    /** Bit 0 is Monday, bit 6 is Sunday. An overnight window belongs to the day it starts on. */
    val days: Int = ALL_DAYS,
    val enabled: Boolean = true,
    /** Deleted reminders are kept for a while as tombstones so the partner's copy can't bring them back. */
    val deleted: Boolean = false,
    val updatedAt: Long = 0L,
    val editedByMe: Boolean = true,

    // ---- Progress. Not part of the content above, so it never conflicts with an edit. ----
    val doneAt: Long = 0L,
    val partnerDoneAt: Long = 0L,
    /** The latest "Remind now" this phone SENT for this reminder. */
    val outNudgeId: String = "",
    val outNudgeAt: Long = 0L,
    /** The latest one RECEIVED, so one arriving by both routes rings once. */
    val inNudgeId: String = "",
    val inNudgeAt: Long = 0L,
    /** This phone only, never sent. */
    val lastRemindedAt: Long = 0L,
    val snoozeUntil: Long = 0L,
    /** This phone only, never sent: a sound uri means nothing on another phone, so each partner picks their
     * own. "" is the phone's default notification sound, [SOUND_SILENT] is none. See ReminderSounds. */
    val sound: String = ""
) {
    val ringsHere get() = !deleted && who.includesMe

    fun sameContent(o: Reminder) = title == o.title && emoji == o.emoji && who == o.who && kind == o.kind &&
        intervalMinutes == o.intervalMinutes && startMinute == o.startMinute && endMinute == o.endMinute &&
        atMinute == o.atMinute && onEpochDay == o.onEpochDay && days == o.days && enabled == o.enabled && deleted == o.deleted

    fun onDay(day: DayOfWeek) = days and (1 shl (day.value - 1)) != 0

    companion object {
        const val ALL_DAYS = 0b1111111
        const val MIN_INTERVAL = 15
        const val MAX_INTERVAL = 12 * 60
        const val MAX_TITLE = 60
        const val MAX_EMOJI = 16
        /** How many live reminders the app lets a couple create. */
        const val MAX_LIVE = 40
        const val SNOOZE_MINUTES = 10
        const val SOUND_SILENT = "silent"

        /** Anything that isn't a usable sound becomes the default one. */
        fun cleanSound(raw: String): String =
            raw.takeIf { it == SOUND_SILENT || (it.startsWith("content://") && it.length <= 1_000) } ?: ""

        val INTERVAL_CHOICES = listOf(30, 45, 60, 90, 120, 180, 240)
    }
}

data class ReminderState(
    val items: List<Reminder> = emptyList(),
    /** Internet delivery (see ReminderLink). Per phone, off until this phone's owner turns it on. */
    val internetEnabled: Boolean = false,
    val partnerInternetEnabled: Boolean = false,
    /** Which pairing the partner data and link keys below belong to. */
    val pairTag: String = "",
    val myLinkKey: String = "",
    val partnerLinkKey: String = "",
    val publishedDigest: String = "",
    val publishedAt: Long = 0L,
    val lastMessageId: String = ""
) {
    val live get() = items.filter { !it.deleted }

    fun edit(id: String, change: (Reminder) -> Reminder) = copy(items = items.map { if (it.id == id) change(it) else it })
}

object ReminderSchedule {
    /** A set-time reminder missed because the phone was off (or the reminder arrived late) still rings within
     * this long. After that it would only confuse. */
    private const val LATE_DAILY_MILLIS = 6 * 60 * 60_000L
    private const val LATE_ONCE_MILLIS = 24 * 60 * 60_000L

    /** When this phone should next ring [r], or null for never. Never in the past: an overdue one returns [now]. */
    fun nextAt(r: Reminder, now: Long, zone: ZoneId): Long? {
        if (!r.ringsHere) return null
        // A snooze was asked for explicitly, so it rings even outside the hours or if the reminder is off
        // (a "Remind now" can be snoozed too). Any edit clears it.
        if (r.snoozeUntil in 1..(now + Reminder.SNOOZE_MINUTES * 60_000L)) return maxOf(r.snoozeUntil, now)
        if (!r.enabled) return null
        return when (r.kind) {
            RemindWhen.REPEAT -> clampToActiveHours(
                maxOf(latest(now, r.doneAt, r.lastRemindedAt, r.updatedAt) + r.intervalMinutes * 60_000L, now), r, zone
            )
            RemindWhen.DAILY -> {
                val today = dateOf(now, zone)
                (-1L..8L).map(today::plusDays).filter { r.onDay(it.dayOfWeek) }
                    .firstNotNullOfOrNull { occurrence(r, it, now, zone, LATE_DAILY_MILLIS) }
            }
            RemindWhen.ONCE -> occurrence(r, LocalDate.ofEpochDay(r.onEpochDay), now, zone, LATE_ONCE_MILLIS)
        }
    }

    /** True if [r] should ring right now. Guards against stale or duplicate alarms. */
    fun isDue(r: Reminder, now: Long, zone: ZoneId): Boolean = nextAt(r, now, zone)?.let { it <= now } == true

    /** The moment the single alarm should be armed for. */
    fun nextAlarmAt(s: ReminderState, now: Long, zone: ZoneId): Long? = s.items.mapNotNull { nextAt(it, now, zone) }.minOrNull()

    fun onceAt(r: Reminder, zone: ZoneId): Long = at(LocalDate.ofEpochDay(r.onEpochDay), r.atMinute, zone)

    /** Counts only times after the last ring or edit, so creating "1 PM" at 3 PM doesn't ring at once. */
    private fun occurrence(r: Reminder, date: LocalDate, now: Long, zone: ZoneId, lateMillis: Long): Long? {
        val t = at(date, r.atMinute, zone)
        return if (t > latest(now, r.lastRemindedAt, r.updatedAt) && t >= now - lateMillis) maxOf(t, now) else null
    }

    /** Timestamps well into the future mean this phone's clock was wrong and has since been corrected.
     * They're ignored, or reminders would stay silent until the clock caught up with them. */
    private fun latest(now: Long, vararg times: Long): Long =
        times.filter { it <= now + ReminderSync.MAX_FUTURE_SKEW_MILLIS }.maxOrNull() ?: 0L

    fun isActive(at: Long, r: Reminder, zone: ZoneId): Boolean {
        val t = Instant.ofEpochMilli(at).atZone(zone)
        val m = t.hour * 60 + t.minute
        val today = t.dayOfWeek
        return when {
            r.startMinute == r.endMinute -> r.onDay(today)
            r.startMinute < r.endMinute -> m in r.startMinute..r.endMinute && r.onDay(today)
            else -> (m >= r.startMinute && r.onDay(today)) || (m <= r.endMinute && r.onDay(today.minus(1)))
        }
    }

    private fun clampToActiveHours(at: Long, r: Reminder, zone: ZoneId): Long? {
        if (isActive(at, r, zone)) return at
        val opens = if (r.startMinute == r.endMinute) 0 else r.startMinute
        val date = dateOf(at, zone)
        return (0L..7L).map(date::plusDays).filter { r.onDay(it.dayOfWeek) }.map { at(it, opens, zone) }.firstOrNull { it > at }
    }

    private fun dateOf(at: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()

    private fun at(date: LocalDate, minute: Int, zone: ZoneId): Long =
        date.atTime(minute / 60, minute % 60).atZone(zone).toInstant().toEpochMilli()
}

object ReminderSync {
    const val NUDGE_FRESH_MILLIS = 30 * 60_000L
    internal const val MAX_FUTURE_SKEW_MILLIS = 5 * 60_000L
    private const val MIN_PLAUSIBLE_MILLIS = 1_577_836_800_000L // 2020-01-01, same floor as GattSyncManager
    private const val TOMBSTONE_MILLIS = 60L * 24 * 60 * 60_000L
    /** Tombstones included. Only a runaway partner app could get here; it stops the list growing forever. */
    private const val MAX_ITEMS = 300

    data class Result(
        val state: ReminderState,
        /** Reminders the partner just asked to ring here, not yet rung. */
        val nudges: List<Reminder> = emptyList(),
        /** (before, after) of reminders for this phone's owner that the PARTNER added, changed or removed. */
        val changes: List<Pair<Reminder?, Reminder>> = emptyList()
    )

    /** An edit must always beat what it replaces, even if this phone's clock runs behind. */
    fun edited(old: Reminder?, new: Reminder, now: Long): Reminder =
        new.copy(updatedAt = maxOf(now, (old?.updatedAt ?: 0L) + 1), editedByMe = true, snoozeUntil = 0L)

    fun purge(s: ReminderState, now: Long): ReminderState =
        if (s.items.none { it.deleted && it.updatedAt < now - TOMBSTONE_MILLIS }) s
        else s.copy(items = s.items.filterNot { it.deleted && it.updatedAt < now - TOMBSTONE_MILLIS })

    /** What this phone tells the partner. [includeLinkKey] is true ONLY for the Bluetooth route: the key that
     * protects the internet route must never travel over the internet. */
    fun toWire(s: ReminderState, includeLinkKey: Boolean, items: List<Reminder> = s.items): JSONObject = JSONObject().apply {
        put("items", JSONArray().apply {
            items.forEach { r ->
                put(contentToJson(r).apply {
                    if (r.doneAt > 0L) put("doneAt", r.doneAt)
                    if (r.outNudgeId.isNotBlank()) { put("nudgeId", r.outNudgeId); put("nudgeAt", r.outNudgeAt) }
                })
            }
        })
        put("internet", s.internetEnabled)
        if (includeLinkKey) put("linkKey", s.myLinkKey)
    }

    /** Merges the partner's wire state, which may hold only some of their reminders. [clockOffset] is peer
     * clock minus ours (0 when unknown). */
    fun merge(s: ReminderState, wire: JSONObject, clockOffset: Long, now: Long): Result {
        fun plausible(t: Long) = t in MIN_PLAUSIBLE_MILLIS..(now + MAX_FUTURE_SKEW_MILLIS)
        val items = LinkedHashMap<String, Reminder>().apply { s.items.forEach { put(it.id, it) } }
        val nudges = mutableListOf<Reminder>()
        val changes = mutableListOf<Pair<Reminder?, Reminder>>()
        val rows = wire.optJSONArray("items") ?: JSONArray()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val parsed = contentFromJson(row) ?: continue
            val remote = parsed.copy(
                who = parsed.who.swapped(), editedByMe = !parsed.editedByMe, updatedAt = parsed.updatedAt - clockOffset
            )
            val local = items[remote.id]
            // Unchanged content is never re-stamped, or Bluetooth's transfer delay (which reads as clock
            // skew) would make the two phones echo ever-newer copies at each other.
            val adopt = plausible(remote.updatedAt) &&
                if (local == null) !remote.deleted && items.size < MAX_ITEMS
                else remote.updatedAt > local.updatedAt && !remote.sameContent(local)
            var r = when {
                !adopt -> local ?: continue
                local == null -> remote
                else -> remote.copy(
                    doneAt = local.doneAt, partnerDoneAt = local.partnerDoneAt,
                    outNudgeId = local.outNudgeId, outNudgeAt = local.outNudgeAt,
                    inNudgeId = local.inNudgeId, inNudgeAt = local.inNudgeAt,
                    lastRemindedAt = local.lastRemindedAt, sound = local.sound
                    // A changed reminder starts over, so an old snooze no longer applies.
                )
            }
            if (adopt && !remote.editedByMe && (local?.ringsHere == true || r.ringsHere)) changes += local to r

            val doneAt = row.optLong("doneAt", 0L) - clockOffset
            if (plausible(doneAt) && doneAt > r.partnerDoneAt) r = r.copy(partnerDoneAt = doneAt)

            val nudgeId = row.optString("nudgeId", "")
            val nudgeAt = row.optLong("nudgeAt", 0L) - clockOffset
            if (nudgeId.isNotBlank() && nudgeId.length <= 64 && nudgeId != r.inNudgeId && plausible(nudgeAt) && nudgeAt > r.inNudgeAt) {
                r = r.copy(inNudgeId = nudgeId, inNudgeAt = nudgeAt)
                if (r.ringsHere && now - nudgeAt <= NUDGE_FRESH_MILLIS) {
                    // Counts as a ring, so a timer doesn't repeat it moments later.
                    r = r.copy(lastRemindedAt = now)
                    nudges += r
                }
            }
            items[r.id] = r
        }
        val linkKey = wire.optString("linkKey", "").takeIf { it.matches(LINK_KEY_REGEX) }
        return Result(
            state = s.copy(
                items = items.values.toList(),
                partnerInternetEnabled = wire.optBoolean("internet", s.partnerInternetEnabled),
                partnerLinkKey = linkKey ?: s.partnerLinkKey
            ),
            nudges = nudges,
            changes = changes
        )
    }

    private val LINK_KEY_REGEX = Regex("[0-9a-f]{64}")
    private val ID_REGEX = Regex("[A-Za-z0-9-]{1,40}")

    fun contentToJson(r: Reminder): JSONObject = JSONObject().apply {
        put("id", r.id)
        put("title", r.title)
        put("emoji", r.emoji)
        put("who", r.who.name)
        put("kind", r.kind.name)
        put("interval", r.intervalMinutes)
        put("start", r.startMinute)
        put("end", r.endMinute)
        put("at", r.atMinute)
        put("on", r.onEpochDay)
        put("days", r.days)
        put("enabled", r.enabled)
        put("deleted", r.deleted)
        put("updatedAt", r.updatedAt)
        put("byMe", r.editedByMe)
    }

    /** One line, no control characters, no half emoji at the cut. */
    fun cleanText(raw: String, max: Int): String {
        val t = raw.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
        if (t.length <= max) return t
        return t.take(if (t[max - 1].isHighSurrogate()) max - 1 else max).trim()
    }

    /** Null (ignored) for anything out of range, so a bad row can never produce a runaway alarm. */
    fun contentFromJson(o: JSONObject): Reminder? {
        val r = Reminder(
            id = o.optString("id"),
            title = cleanText(o.optString("title"), Reminder.MAX_TITLE),
            emoji = cleanText(o.optString("emoji"), Reminder.MAX_EMOJI),
            who = RemindWho.entries.find { it.name == o.optString("who") } ?: return null,
            kind = RemindWhen.entries.find { it.name == o.optString("kind") } ?: return null,
            intervalMinutes = o.optInt("interval", -1),
            startMinute = o.optInt("start", -1),
            endMinute = o.optInt("end", -1),
            atMinute = o.optInt("at", -1),
            onEpochDay = o.optLong("on", -1L),
            days = o.optInt("days", 0),
            enabled = o.optBoolean("enabled", false),
            deleted = o.optBoolean("deleted", false),
            updatedAt = o.optLong("updatedAt", 0L),
            editedByMe = o.optBoolean("byMe", true)
        )
        return r.takeIf {
            it.id.matches(ID_REGEX) && (it.title.isNotBlank() || it.deleted) &&
                it.intervalMinutes in Reminder.MIN_INTERVAL..Reminder.MAX_INTERVAL &&
                it.startMinute in 0..1439 && it.endMinute in 0..1439 && it.atMinute in 0..1439 &&
                it.onEpochDay in 0L..100_000L && it.days in 1..Reminder.ALL_DAYS
        }
    }
}
