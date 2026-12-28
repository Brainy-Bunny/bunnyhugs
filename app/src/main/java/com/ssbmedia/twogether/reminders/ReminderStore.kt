package com.ssbmedia.twogether.reminders

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.ssbmedia.twogether.util.Hashing
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.UUID

private val Context.remindersDs by preferencesDataStore(
    name = "reminders",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

/** Persists [ReminderState] as one JSON value, so every update is a single atomic read-modify-write. */
class ReminderStore(private val context: Context) {
    private val key = stringPreferencesKey("state")

    val state: Flow<ReminderState> = context.remindersDs.data.map { decode(it[key]) }.distinctUntilChanged()

    suspend fun current(): ReminderState = state.first()

    suspend fun update(transform: (ReminderState) -> ReminderState): ReminderState {
        var result = ReminderState()
        context.remindersDs.edit { p ->
            result = transform(decode(p[key]))
            p[key] = encode(result)
        }
        return result
    }

    /** Ties partner data and link keys to the CURRENT pairing. Pairing with someone new wipes everything
     * shared with the previous partner, makes a new key, and turns internet delivery back off, so an old
     * partner can neither read nor control anything. Re-pairing with the same code keeps it all. */
    suspend fun ensurePairing(pairSecretHash: String?): ReminderState {
        if (pairSecretHash.isNullOrBlank()) return current()
        val tag = Hashing.sha256Hex("twogether-reminders:$pairSecretHash")
        val now = current()
        if (now.pairTag == tag && now.myLinkKey.isNotBlank()) return now
        return update { if (it.pairTag == tag && it.myLinkKey.isNotBlank()) it else resetForPairing(it, tag, newLinkKey()) }
    }

    /** Adds [r], or replaces the reminder with the same id. Saving without changing anything does nothing. */
    suspend fun save(r: Reminder) = update { s ->
        val now = System.currentTimeMillis()
        val old = s.items.find { it.id == r.id }
        when {
            old == null -> if (s.live.size >= Reminder.MAX_LIVE) s else ReminderSync.purge(s, now).let { it.copy(items = it.items + ReminderSync.edited(null, r, now)) }
            // The sound is this phone's own business: changing only that is not an edit the partner should see.
            old.sameContent(r) -> if (old.sound == r.sound) s else s.edit(r.id) { it.copy(sound = r.sound) }
            // Progress comes from the stored copy: it may have moved on while the editor was open.
            else -> s.edit(r.id) {
                ReminderSync.edited(it, r, now).copy(
                    doneAt = it.doneAt, partnerDoneAt = it.partnerDoneAt, outNudgeId = it.outNudgeId, outNudgeAt = it.outNudgeAt,
                    inNudgeId = it.inNudgeId, inNudgeAt = it.inNudgeAt, lastRemindedAt = it.lastRemindedAt
                )
            }
        }
    }

    suspend fun setEnabled(id: String, on: Boolean) = editContent(id) { it.copy(enabled = on) }

    suspend fun delete(id: String) = editContent(id) { it.copy(deleted = true) }

    private suspend fun editContent(id: String, change: (Reminder) -> Reminder) = update { s ->
        s.edit(id) { old -> change(old).let { if (it.sameContent(old)) old else ReminderSync.edited(old, it, System.currentTimeMillis()) } }
    }

    suspend fun recordDone(id: String) = update { s -> s.edit(id) { it.copy(doneAt = System.currentTimeMillis(), snoozeUntil = 0L) } }

    suspend fun snooze(id: String) = update { s ->
        s.edit(id) { it.copy(snoozeUntil = System.currentTimeMillis() + Reminder.SNOOZE_MINUTES * 60_000L) }
    }

    suspend fun nudgePartner(id: String) = update { s ->
        s.edit(id) { it.copy(outNudgeId = UUID.randomUUID().toString(), outNudgeAt = maxOf(System.currentTimeMillis(), it.outNudgeAt + 1)) }
    }

    suspend fun setInternetEnabled(enabled: Boolean) = update { it.copy(internetEnabled = enabled) }

    /** From a backup. A newer copy already on this phone (including a deletion) wins. */
    suspend fun restore(rows: JSONArray) {
        val saved = (0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.let(::fromLocalJson) }
        update { s ->
            val restored = saved.filter { b -> s.items.none { it.id == b.id && it.updatedAt >= b.updatedAt } }
            s.copy(items = s.items.filter { i -> restored.none { it.id == i.id } } + restored)
        }
    }

    companion object {
        private fun newLinkKey(): String =
            ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

        /** Content plus the sound, for this phone's own storage. Never for the partner: see [ReminderSync.toWire]. */
        internal fun toLocalJson(r: Reminder): JSONObject = ReminderSync.contentToJson(r).put("sound", r.sound)

        internal fun fromLocalJson(o: JSONObject): Reminder? =
            ReminderSync.contentFromJson(o)?.copy(sound = Reminder.cleanSound(o.optString("sound")))

        /** For backups: only reminders that ring on this phone. The partner's own come back with the next
         * sync, and the internet route's keys must never land in a public folder. */
        fun toBackup(s: ReminderState): JSONArray =
            JSONArray().apply { s.items.filter { it.ringsHere }.forEach { put(toLocalJson(it)) } }

        internal fun resetForPairing(s: ReminderState, tag: String, linkKey: String) = ReminderState(
            items = if (s.pairTag.isBlank()) s.items // First pairing, or just restored from a backup.
            else s.items.filter { it.ringsHere }.map {
                // New ids: the old partner's phone must not be able to match these.
                it.copy(
                    id = UUID.randomUUID().toString(), who = RemindWho.ME, editedByMe = true, partnerDoneAt = 0L,
                    outNudgeId = "", outNudgeAt = 0L, inNudgeId = "", inNudgeAt = 0L
                )
            },
            pairTag = tag, myLinkKey = linkKey
        )

        internal fun encode(s: ReminderState): String = JSONObject().apply {
            put("items", JSONArray().apply {
                s.items.forEach { r ->
                    put(toLocalJson(r).apply {
                        put("doneAt", r.doneAt)
                        put("partnerDoneAt", r.partnerDoneAt)
                        put("outNudgeId", r.outNudgeId)
                        put("outNudgeAt", r.outNudgeAt)
                        put("inNudgeId", r.inNudgeId)
                        put("inNudgeAt", r.inNudgeAt)
                        put("lastRemindedAt", r.lastRemindedAt)
                        put("snoozeUntil", r.snoozeUntil)
                    })
                }
            })
            put("internetEnabled", s.internetEnabled)
            put("partnerInternetEnabled", s.partnerInternetEnabled)
            put("pairTag", s.pairTag)
            put("myLinkKey", s.myLinkKey)
            put("partnerLinkKey", s.partnerLinkKey)
            put("publishedDigest", s.publishedDigest)
            put("publishedAt", s.publishedAt)
            put("lastMessageId", s.lastMessageId)
        }.toString()

        internal fun decode(json: String?): ReminderState {
            if (json.isNullOrBlank()) return ReminderState()
            return try {
                val o = JSONObject(json)
                val rows = o.optJSONArray("items") ?: JSONArray()
                ReminderState(
                    items = (0 until rows.length()).mapNotNull { i ->
                        val row = rows.optJSONObject(i) ?: return@mapNotNull null
                        fromLocalJson(row)?.copy(
                            doneAt = row.optLong("doneAt"),
                            partnerDoneAt = row.optLong("partnerDoneAt"),
                            outNudgeId = row.optString("outNudgeId"),
                            outNudgeAt = row.optLong("outNudgeAt"),
                            inNudgeId = row.optString("inNudgeId"),
                            inNudgeAt = row.optLong("inNudgeAt"),
                            lastRemindedAt = row.optLong("lastRemindedAt"),
                            snoozeUntil = row.optLong("snoozeUntil")
                        )
                    },
                    internetEnabled = o.optBoolean("internetEnabled"),
                    partnerInternetEnabled = o.optBoolean("partnerInternetEnabled"),
                    pairTag = o.optString("pairTag"),
                    myLinkKey = o.optString("myLinkKey"),
                    partnerLinkKey = o.optString("partnerLinkKey"),
                    publishedDigest = o.optString("publishedDigest"),
                    publishedAt = o.optLong("publishedAt"),
                    lastMessageId = o.optString("lastMessageId")
                )
            } catch (e: Exception) {
                ReminderState()
            }
        }
    }
}
