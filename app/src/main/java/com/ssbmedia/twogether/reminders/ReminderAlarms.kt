package com.ssbmedia.twogether.reminders

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.ssbmedia.twogether.ServiceLocator
import com.ssbmedia.twogether.notif.Notifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

/** Keeps exactly one alarm armed, for whichever reminder is next on this phone. Uses EXACT alarms: an inexact
 * one may be deferred by up to 75% of its delay, which would turn "every hour" into "whenever". */
object ReminderAlarms {
    fun schedule(context: Context, state: ReminderState) {
        val alarms = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = PendingIntent.getBroadcast(
            context, 0, Intent(context, ReminderReceiver::class.java).setAction(ReminderReceiver.ACTION_REMIND),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val now = System.currentTimeMillis()
        val next = ReminderSchedule.nextAlarmAt(state, now, ZoneId.systemDefault())
        if (next == null) {
            alarms.cancel(intent)
            return
        }
        val at = maxOf(next, now + 1_000L)
        try {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
        } catch (e: SecurityException) {
            // Exact alarms were revoked in system settings. A late reminder beats none.
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
        }
    }
}

/** The reminder alarm, the notification buttons, and the system events that invalidate an armed alarm. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val action = intent.action
        val id = intent.data?.lastPathSegment.orEmpty()
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                ServiceLocator.init(app)
                val store = ServiceLocator.reminderStore
                when (action) {
                    ACTION_REMIND -> {
                        val now = System.currentTimeMillis()
                        val zone = ZoneId.systemDefault()
                        var due = emptyList<Reminder>()
                        // Recorded first: a failure to show one must not make the alarm re-fire in a loop.
                        store.update { s ->
                            due = s.items.filter { ReminderSchedule.isDue(it, now, zone) }
                            val ids = due.map { it.id }.toSet()
                            s.copy(items = s.items.map { if (it.id in ids) it.copy(lastRemindedAt = now, snoozeUntil = 0L) else it })
                        }
                        if (due.isNotEmpty()) Notifications.ensureChannels(app)
                        due.forEach { Notifications.showReminder(app, it, fromPartner = null) }
                    }
                    ACTION_DONE -> {
                        Notifications.cancelReminder(app, id)
                        store.recordDone(id)
                    }
                    ACTION_SNOOZE -> {
                        Notifications.cancelReminder(app, id)
                        store.snooze(id)
                    }
                    // Clock or time zone changed, or the app was updated: just re-arm below.
                }
                ReminderAlarms.schedule(app, store.current())
            } catch (e: Exception) {
                Log.e("ReminderReceiver", "Failed to handle $action", e)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_REMIND = "com.ssbmedia.twogether.reminders.REMIND"
        const val ACTION_DONE = "com.ssbmedia.twogether.reminders.DONE"
        const val ACTION_SNOOZE = "com.ssbmedia.twogether.reminders.SNOOZE"
    }
}

/** The one entry point for reminders from the partner, whichever route (Bluetooth or internet) they came by. */
object ReminderInbox {
    suspend fun apply(context: Context, wire: JSONObject, clockOffset: Long) {
        var result = ReminderSync.Result(ReminderState())
        val state = ServiceLocator.reminderStore.update {
            result = ReminderSync.merge(it, wire, clockOffset, System.currentTimeMillis())
            result.state
        }
        if (result.nudges.isEmpty() && result.changes.isEmpty()) return
        ReminderAlarms.schedule(context, state)
        val partnerName = ServiceLocator.pairingStore.current().partnerName
        result.changes.filter { (_, after) -> !after.ringsHere || !after.enabled }
            .forEach { (_, after) -> Notifications.cancelReminder(context, after.id) }
        if (result.changes.isNotEmpty()) {
            val today = LocalDate.now()
            Notifications.showRemindersChanged(context, result.changes.map { (b, a) -> ReminderText.change(b, a, partnerName, today) })
        }
        result.nudges.forEach { Notifications.showReminder(context, it, fromPartner = partnerName) }
    }
}
