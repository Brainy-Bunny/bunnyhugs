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
import com.ssbmedia.twogether.reminders.ReminderState
import com.ssbmedia.twogether.util.Hashing

/**
 * The sound chosen for each shared reminder ([Reminder.sound]). Since Android 8 a sound belongs to the
 * notification CHANNEL and can't change once the channel exists, so every distinct sound gets a channel of
 * its own, shared by the reminders that use it. Reminders left on the default stay on the original channel.
 */
object ReminderSounds {
    private const val TAG = "ReminderSounds"
    private const val CHANNEL_PREFIX = "shared_reminders_sound_"

    /** The channel to post [r] on, created if needed. */
    fun channelFor(context: Context, r: Reminder): String {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager == null || r.sound.isEmpty() || !isAvailable(context, r.sound)) return Notifications.CHANNEL_SHARED_REMINDERS
        val id = channelId(r.sound)
        return try {
            manager.createNotificationChannel(
                // Same behaviour as the default channel (no Do Not Disturb bypass); only the sound differs.
                NotificationChannel(id, "Shared reminders: ${name(context, r.sound)}", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Reminders you gave this sound"
                    enableVibration(true)
                    if (r.sound == Reminder.SOUND_SILENT) setSound(null, null)
                    else setSound(
                        Uri.parse(r.sound),
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                }
            )
            id
        } catch (e: Exception) {
            // A reminder with the wrong sound beats no reminder.
            Log.w(TAG, "Couldn't use the chosen sound", e)
            Notifications.CHANNEL_SHARED_REMINDERS
        }
    }

    /** Removes channels for sounds no reminder uses any more, so they don't pile up in Android's settings. */
    fun prune(context: Context, s: ReminderState) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val used = s.live.filter { it.sound.isNotEmpty() }.map { channelId(it.sound) }.toSet()
        manager.notificationChannels.map { it.id }.filter { it.startsWith(CHANNEL_PREFIX) && it !in used }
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

    /** Android's own sound list, which plays each one as it's tapped. */
    fun pickerIntent(sound: String): Intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Reminder sound")
        .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALL)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_DEFAULT_URI, Settings.System.DEFAULT_NOTIFICATION_URI)
        .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
        .putExtra(
            RingtoneManager.EXTRA_RINGTONE_EXISTING_URI,
            when (sound) {
                "" -> Settings.System.DEFAULT_NOTIFICATION_URI
                Reminder.SOUND_SILENT -> null
                else -> Uri.parse(sound)
            }
        )

    /** The [Reminder.sound] for what the picker returned. The picker reports "Silent" as a missing uri. */
    fun fromPicker(data: Intent): String {
        val uri = IntentCompat.getParcelableExtra(data, RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
        return when (uri) {
            null -> Reminder.SOUND_SILENT
            Settings.System.DEFAULT_NOTIFICATION_URI -> ""
            else -> Reminder.cleanSound(uri.toString())
        }
    }

    private fun channelId(sound: String) = CHANNEL_PREFIX + Hashing.sha256Hex(sound).take(16)
}
