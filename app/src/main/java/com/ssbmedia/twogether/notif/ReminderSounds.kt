package com.ssbmedia.twogether.notif

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.core.content.IntentCompat
import com.ssbmedia.twogether.reminders.Reminder
import com.ssbmedia.twogether.util.Hashing

/**
 * The sounds chosen for shared reminders ([Reminder.sound]), list alarms (ListAlarm.sound) and the photo alarm
 * (AppSettings.photoAlarmSound). Since Android 8 a sound belongs to the notification CHANNEL and can't change
 * once the channel exists, so every distinct sound gets a channel of its own, shared by whatever uses it.
 * Anything left on the default stays on the original channel. The photo alarm needs no channel: see AlarmRinger.
 */
object ReminderSounds {
    private const val TAG = "ReminderSounds"

    /** Kinds of notification with their own sounds. A chosen sound changes nothing else about [defaultChannel]. */
    enum class Kind(
        internal val defaultChannel: String, internal val prefix: String, internal val label: String,
        internal val description: String, internal val usage: Int
    ) {
        SHARED(
            Notifications.CHANNEL_SHARED_REMINDERS, "shared_reminders_sound_", "Shared reminders",
            "Reminders you gave this sound", AudioAttributes.USAGE_NOTIFICATION
        ),
        LIST(
            Notifications.CHANNEL_REMINDERS, "list_alarms_sound_", "List alarms",
            "List alarms you gave this sound", AudioAttributes.USAGE_NOTIFICATION_EVENT
        )
    }

    /** The channel for a notification of [kind] with [sound], created if needed. */
    fun channelFor(context: Context, kind: Kind, sound: String): String {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager == null || sound.isEmpty() || !isAvailable(context, sound)) return kind.defaultChannel
        val id = channelId(kind, sound)
        return try {
            manager.createNotificationChannel(
                NotificationChannel(id, "${kind.label}: ${name(context, sound)}", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = kind.description
                    enableVibration(true)
                    if (kind == Kind.LIST) {
                        // Like their default channel, these may ring through Do Not Disturb if the user allowed it.
                        vibrationPattern = Notifications.REMINDER_VIBRATION
                        setBypassDnd(true)
                    }
                    if (sound == Reminder.SOUND_SILENT) setSound(null, null)
                    else setSound(
                        Uri.parse(sound),
                        AudioAttributes.Builder()
                            .setUsage(kind.usage)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                }
            )
            id
        } catch (e: Exception) {
            // A reminder with the wrong sound beats no reminder.
            Log.w(TAG, "Couldn't use the chosen sound", e)
            kind.defaultChannel
        }
    }

    /** Removes [kind]'s channels for sounds not [inUse] any more, so they don't pile up in Android's settings. */
    fun prune(context: Context, kind: Kind, inUse: Collection<String>) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val used = inUse.filter { it.isNotEmpty() }.map { channelId(kind, it) }.toSet()
        manager.notificationChannels.map { it.id }.filter { it.startsWith(kind.prefix) && it !in used }
            .forEach(manager::deleteNotificationChannel)
    }

    /** False when the sound was deleted, or came with a backup from another phone. Reads storage. */
    fun isAvailable(context: Context, sound: String): Boolean = sound.isEmpty() || sound == Reminder.SOUND_SILENT || try {
        context.contentResolver.openAssetFileDescriptor(Uri.parse(sound), "r")?.use { true } ?: false
    } catch (e: Exception) {
        false
    }

    /** What to call [sound] on screen. Reads storage. */
    fun name(context: Context, sound: String): String = when {
        sound.isEmpty() -> "Default"
        sound == Reminder.SOUND_SILENT -> "Silent (vibrates only)"
        !isAvailable(context, sound) -> "Default (the chosen sound isn't on this phone any more)"
        else -> try {
            RingtoneManager.getRingtone(context, Uri.parse(sound))?.getTitle(context)?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        } ?: "Custom sound"
    }

    /** Android's own sound list, which plays each one as it's tapped. [forAlarm] makes the alarm sound the default. */
    fun pickerIntent(title: String, sound: String, forAlarm: Boolean): Intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, title)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALL)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_DEFAULT_URI, defaultUri(forAlarm))
        .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
        .putExtra(
            RingtoneManager.EXTRA_RINGTONE_EXISTING_URI,
            when (sound) {
                "" -> defaultUri(forAlarm)
                Reminder.SOUND_SILENT -> null
                else -> Uri.parse(sound)
            }
        )

    /** The sound to store for what the picker returned. The picker reports "Silent" as a missing uri. */
    fun fromPicker(data: Intent, forAlarm: Boolean): String {
        val uri = IntentCompat.getParcelableExtra(data, RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
        return when (uri) {
            null -> Reminder.SOUND_SILENT
            defaultUri(forAlarm) -> ""
            else -> Reminder.cleanSound(uri.toString())
        }
    }

    private fun defaultUri(forAlarm: Boolean): Uri =
        if (forAlarm) Settings.System.DEFAULT_ALARM_ALERT_URI else Settings.System.DEFAULT_NOTIFICATION_URI

    private fun channelId(kind: Kind, sound: String) = kind.prefix + Hashing.sha256Hex(sound).take(16)
}
