package com.ssbmedia.twogether.ui.components

import android.app.Activity
import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import com.ssbmedia.twogether.notif.ReminderSounds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Returns a function that opens Android's sound list for the current [sound]. */
@Composable
fun rememberSoundPicker(title: String, sound: String, forAlarm: Boolean = false, onPick: (String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) onPick(ReminderSounds.fromPicker(data, forAlarm))
    }
    return {
        try {
            picker.launch(ReminderSounds.pickerIntent(title, sound, forAlarm))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, "This phone has no sound picker", Toast.LENGTH_LONG).show()
        }
    }
}

/** Looked up off the main thread, since it reads storage. */
@Composable
fun soundName(sound: String): String {
    val context = LocalContext.current
    val label by produceState("", sound) { value = withContext(Dispatchers.IO) { ReminderSounds.name(context, sound) } }
    return label
}
