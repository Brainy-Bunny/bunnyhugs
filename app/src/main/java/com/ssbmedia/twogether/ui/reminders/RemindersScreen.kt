package com.ssbmedia.twogether.ui.reminders

import android.app.Activity
import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.ssbmedia.twogether.ServiceLocator
import com.ssbmedia.twogether.ble.BlePermissions
import com.ssbmedia.twogether.data.datastore.PairingInfo
import com.ssbmedia.twogether.data.datastore.ProximityPersistedState
import com.ssbmedia.twogether.events.AppEvents
import com.ssbmedia.twogether.notif.Notifications
import com.ssbmedia.twogether.notif.ReminderSounds
import com.ssbmedia.twogether.reminders.RemindWhen
import com.ssbmedia.twogether.reminders.RemindWho
import com.ssbmedia.twogether.reminders.Reminder
import com.ssbmedia.twogether.reminders.ReminderSchedule
import com.ssbmedia.twogether.reminders.ReminderState
import com.ssbmedia.twogether.reminders.ReminderStore
import com.ssbmedia.twogether.reminders.ReminderSync
import com.ssbmedia.twogether.reminders.ReminderText
import com.ssbmedia.twogether.ui.components.DatePickerField
import com.ssbmedia.twogether.ui.components.SimpleViewModelFactory
import com.ssbmedia.twogether.ui.components.TimePickerField
import com.ssbmedia.twogether.util.RelativeTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

class RemindersViewModel : ViewModel() {
    private val store = ServiceLocator.reminderStore

    /** Null until loaded, so the screen never flashes a wrong "nothing here". */
    val state = store.state.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val pairing = ServiceLocator.pairingStore.info.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PairingInfo())
    val proximity = ServiceLocator.proximityStateStore.state
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ProximityPersistedState())

    fun save(r: Reminder) = act {
        store.save(r)
        if (!r.ringsHere) Notifications.cancelReminder(ServiceLocator.appContext, r.id)
    }
    fun setEnabled(id: String, on: Boolean) = act { store.setEnabled(id, on) }
    fun delete(id: String) = act {
        store.delete(id)
        Notifications.cancelReminder(ServiceLocator.appContext, id)
    }
    fun nudge(id: String) = act { store.nudgePartner(id) }
    fun done(id: String) = act {
        store.recordDone(id)
        Notifications.cancelReminder(ServiceLocator.appContext, id)
    }
    fun setInternet(on: Boolean) = act { store.setInternetEnabled(on) }

    /** App-scoped so leaving the screen right after a tap can't cancel the save. If the couple is together,
     * Bluetooth carries the change right away; the internet route (if on) reacts to the store by itself. */
    private fun act(block: suspend () -> Unit) {
        ServiceLocator.applicationScope.launch {
            store.ensurePairing(ServiceLocator.pairingStore.current().pairSecretHash)
            block()
            if (ServiceLocator.proximityStateStore.current().isTogether) AppEvents.requestManualSync()
        }
    }
}

/** Starting points. Everything about them can be changed before saving. */
private fun suggestions() = listOf(
    blank("Drink water", "💧"),
    blank("Send a pic", "📸").copy(kind = RemindWhen.DAILY, atMinute = 13 * 60),
    blank("Take medicine", "💊").copy(kind = RemindWhen.DAILY, atMinute = 9 * 60),
    blank("Call me", "📞").copy(kind = RemindWhen.DAILY, atMinute = 21 * 60),
    blank("Eat something", "🍽️").copy(kind = RemindWhen.DAILY, atMinute = 13 * 60 + 30),
    blank("Go to sleep", "😴").copy(kind = RemindWhen.DAILY, atMinute = 23 * 60)
)

private fun blank(title: String = "", emoji: String = "⏰"): Reminder {
    // "Just once" starts an hour from now, so it's valid without touching it.
    val soon = java.time.LocalDateTime.now().plusHours(1)
    return Reminder(
        id = UUID.randomUUID().toString(), title = title, emoji = emoji,
        onEpochDay = soon.toLocalDate().toEpochDay(), atMinute = soon.toLocalTime().toMinute()
    )
}

private val EMOJI_CHOICES = listOf("⏰", "💧", "📸", "💊", "📞", "🍽️", "😴", "🏃", "📚", "💛")

/** Keeps a half-written reminder through rotation. The title may still be empty, which contentFromJson
 * rejects, so it travels separately. */
private val DraftSaver = Saver<Reminder?, List<String>>(
    save = { r -> r?.let { listOf(it.title, ReminderStore.toLocalJson(it.copy(title = "x")).toString()) } ?: emptyList() },
    restore = { l -> l.getOrNull(1)?.let { ReminderStore.fromLocalJson(JSONObject(it))?.copy(title = l[0]) } }
)

@Composable
fun RemindersScreen(onBack: () -> Unit) {
    val vm: RemindersViewModel = viewModel(factory = SimpleViewModelFactory { RemindersViewModel() })
    val loaded by vm.state.collectAsState()
    val pairing by vm.pairing.collectAsState()
    val proximity by vm.proximity.collectAsState()
    var draft by rememberSaveable(stateSaver = DraftSaver) { mutableStateOf<Reminder?>(null) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(5_000); now = System.currentTimeMillis() } }
    val name = pairing.partnerName
    val s = loaded
    val editing = draft
    val isNew = editing != null && s?.live?.none { it.id == editing.id } == true
    val close = { draft = null }
    BackHandler(enabled = editing != null, onBack = close)

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text(if (editing == null) "Reminders" else if (isNew) "New reminder" else "Edit reminder") },
                navigationIcon = {
                    IconButton(onClick = if (editing == null) onBack else close) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        if (s == null) return@Scaffold
        val modifier = Modifier.fillMaxSize().padding(padding)
        if (editing == null) {
            ReminderList(s, name, now, proximity.isTogether, vm, onEdit = { draft = it }, modifier)
        } else {
            ReminderEditor(
                r = editing, isNew = isNew, name = name, now = now, onChange = { draft = it },
                onSave = { vm.save(it); close() }, onDelete = { vm.delete(editing.id); close() }, modifier = modifier
            )
        }
    }
}

@Composable
private fun ReminderList(
    s: ReminderState, name: String, tick: Long, together: Boolean, vm: RemindersViewModel, onEdit: (Reminder) -> Unit, modifier: Modifier
) {
    val internetReady = s.internetEnabled && s.partnerInternetEnabled && s.partnerLinkKey.isNotBlank()
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        val full = s.live.size >= Reminder.MAX_LIVE
        Button(onClick = { onEdit(blank()) }, enabled = !full, modifier = Modifier.fillMaxWidth()) { Text("New reminder") }
        if (full) Hint("You have ${Reminder.MAX_LIVE} reminders. Delete one to add another.")
        if (s.live.isEmpty()) {
            Hint("Remind yourself, $name or both of you about anything. You can both see and change every reminder. Start with one of these:")
        }
        if (s.live.size < 3) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                suggestions().filter { p -> s.live.none { it.title == p.title } }.forEach { p ->
                    SuggestionChip(onClick = { onEdit(p) }, label = { Text(ReminderText.label(p)) })
                }
            }
        }
        if (s.live.any { it.ringsHere } && !BlePermissions.hasNotificationPermission(LocalContext.current)) {
            Hint("Notifications are off for Twogether, so reminders can't show on this phone. Turn them on in Android settings.")
        }
        listOf(RemindWho.ME to "For me", RemindWho.PARTNER to "For $name", RemindWho.BOTH to "For both of us").forEach { (who, title) ->
            val items = s.live.filter { it.who == who }
            if (items.isNotEmpty()) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                items.forEach { r ->
                    ReminderCard(r, s, name, maxOf(tick, r.doneAt, r.partnerDoneAt, r.outNudgeAt, r.updatedAt), internetReady, together, vm, onEdit)
                }
            }
        }
        if (s.live.any { it.who.includesPartner } || s.internetEnabled) {
            Hint(
                when {
                    internetReady -> "Changes reach $name's phone over the internet, usually within seconds."
                    together -> "You're together, so changes go over Bluetooth."
                    else -> "Changes will reach $name's phone next time you're together. For instant changes, turn on the switch below on both phones."
                }
            )
        }
        InternetCard(s, name, vm)
    }
}

@Composable
private fun ReminderCard(
    r: Reminder, s: ReminderState, name: String, now: Long, internetReady: Boolean, together: Boolean,
    vm: RemindersViewModel, onEdit: (Reminder) -> Unit
) {
    val zone = ZoneId.systemDefault()
    val finished = r.kind == RemindWhen.ONCE && ReminderSchedule.onceAt(r, zone) <= now
    ReminderSurface(onClick = { onEdit(r) }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(ReminderText.label(r), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Hint(ReminderText.schedule(r, LocalDate.now()))
            }
            if (!finished) Switch(checked = r.enabled, onCheckedChange = { vm.setEnabled(r.id, it) })
        }
        val next = ReminderSchedule.nextAt(r, now, zone)
        when {
            next != null -> if (r.kind != RemindWhen.ONCE || r.snoozeUntil > 0L) Hint("Next: ${ReminderText.moment(next, now, zone)}")
            finished -> Hint("This time has passed. Tap to pick a new one.")
        }
        if (r.ringsHere && r.sound.isNotEmpty()) Hint("Sound: ${soundName(r.sound)}")
        if (r.ringsHere && r.doneAt > 0L) Hint("You did this ${RelativeTime.relativeAgo(now - r.doneAt)}.")
        if (r.who.includesPartner && r.partnerDoneAt > 0L) Hint("$name did this ${RelativeTime.relativeAgo(now - r.partnerDoneAt)}.")
        if (!r.editedByMe) Hint("Last changed by $name.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (r.who.includesMe) Button(onClick = { vm.done(r.id) }) { Text("Done") }
            if (r.who.includesPartner) {
                OutlinedButton(
                    onClick = { vm.nudge(r.id) },
                    enabled = (internetReady || together) && now - r.outNudgeAt >= NUDGE_COOLDOWN_MILLIS
                ) { Text("Remind $name now") }
            }
        }
        if (now - r.outNudgeAt < NUDGE_COOLDOWN_MILLIS) {
            Hint(
                when {
                    !internetReady -> "Sent over Bluetooth."
                    r.outNudgeAt > s.publishedAt -> "Sending..."
                    else -> "Sent. It arrives as soon as $name's phone is online."
                }
            )
        }
    }
}

@Composable
private fun ReminderEditor(
    r: Reminder, isNew: Boolean, name: String, now: Long, onChange: (Reminder) -> Unit,
    onSave: (Reminder) -> Unit, onDelete: () -> Unit, modifier: Modifier
) {
    var confirmDelete by remember { mutableStateOf(false) }
    Column(
        modifier = modifier.imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        OutlinedTextField(
            value = r.title,
            onValueChange = { onChange(r.copy(title = it.take(Reminder.MAX_TITLE))) },
            label = { Text("Remind about") },
            placeholder = { Text("Anything, like \"Send me a pic\"") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            modifier = Modifier.fillMaxWidth()
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            (EMOJI_CHOICES + r.emoji).distinct().forEach { e -> Choice(e, r.emoji == e) { onChange(r.copy(emoji = e)) } }
        }
        Label("Who gets it")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(RemindWho.ME to "Me", RemindWho.PARTNER to name, RemindWho.BOTH to "Both of us").forEach { (who, text) ->
                Choice(text, r.who == who) { onChange(r.copy(who = who)) }
            }
        }
        Label("When")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(RemindWhen.REPEAT to "Every few hours", RemindWhen.DAILY to "At a set time", RemindWhen.ONCE to "Just once").forEach { (kind, text) ->
                Choice(text, r.kind == kind) { onChange(r.copy(kind = kind)) }
            }
        }
        when (r.kind) {
            RemindWhen.REPEAT -> {
                Label("Every")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Reminder.INTERVAL_CHOICES.forEach { m ->
                        Choice(ReminderText.interval(m), r.intervalMinutes == m) { onChange(r.copy(intervalMinutes = m)) }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TimePickerField("From", r.startMinute.toLocalTime(), { onChange(r.copy(startMinute = it.toMinute())) }, Modifier.weight(1f))
                    TimePickerField("Until", r.endMinute.toLocalTime(), { onChange(r.copy(endMinute = it.toMinute())) }, Modifier.weight(1f))
                }
            }
            RemindWhen.DAILY ->
                TimePickerField("Time", r.atMinute.toLocalTime(), { onChange(r.copy(atMinute = it.toMinute())) }, Modifier.fillMaxWidth())
            RemindWhen.ONCE -> {
                DatePickerField(
                    "Date", LocalDate.ofEpochDay(r.onEpochDay), { onChange(r.copy(onEpochDay = it.toEpochDay())) },
                    Modifier.fillMaxWidth(), minDate = LocalDate.now()
                )
                TimePickerField("Time", r.atMinute.toLocalTime(), { onChange(r.copy(atMinute = it.toMinute())) }, Modifier.fillMaxWidth())
            }
        }
        if (r.kind != RemindWhen.ONCE) {
            Label("Days")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DayOfWeek.entries.forEach { d ->
                    Choice(ReminderText.day(d), r.onDay(d)) {
                        val days = r.days xor (1 shl (d.value - 1))
                        if (days != 0) onChange(r.copy(days = days)) // At least one day stays on.
                    }
                }
            }
        }
        if (r.who.includesMe) SoundPicker(r, name, onChange)
        else Hint("$name can pick the sound for this one on their own phone.")
        if (r.who.includesPartner) Hint("Times follow the clock on $name's phone.")
        val past = r.kind == RemindWhen.ONCE && ReminderSchedule.onceAt(r, ZoneId.systemDefault()) <= now
        if (past) Hint("That time has already passed. Pick a later one.")
        val title = ReminderSync.cleanText(r.title, Reminder.MAX_TITLE)
        Button(
            // A one-time reminder being given a new time should ring, even if it was off.
            onClick = { onSave(r.copy(title = title, enabled = r.enabled || r.kind == RemindWhen.ONCE)) },
            enabled = title.isNotBlank() && !past,
            modifier = Modifier.fillMaxWidth()
        ) { Text("Save") }
        if (!isNew) TextButton(onClick = { confirmDelete = true }, modifier = Modifier.fillMaxWidth()) { Text("Delete reminder") }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete this reminder?") },
            text = { Text("It will be removed from both phones.") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; onDelete() }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun SoundPicker(r: Reminder, name: String, onChange: (Reminder) -> Unit) {
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) onChange(r.copy(sound = ReminderSounds.fromPicker(data)))
    }
    Label("Sound")
    OutlinedButton(
        onClick = {
            try {
                picker.launch(ReminderSounds.pickerIntent(r.sound))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(context, "This phone has no sound picker", Toast.LENGTH_LONG).show()
            }
        },
        modifier = Modifier.fillMaxWidth()
    ) { Text(soundName(r.sound)) }
    if (r.who == RemindWho.BOTH) Hint("This is the sound on your phone. $name picks their own.")
}

/** Looked up off the main thread, since it reads storage. */
@Composable
private fun soundName(sound: String): String {
    val context = LocalContext.current
    val label by produceState("", sound) { value = withContext(Dispatchers.IO) { ReminderSounds.name(context, sound) } }
    return label
}

@Composable
private fun InternetCard(s: ReminderState, name: String, vm: RemindersViewModel) {
    ReminderSurface {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Send over the internet", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            Switch(checked = s.internetEnabled, onCheckedChange = vm::setInternet)
        }
        Hint(
            when {
                !s.internetEnabled ->
                    "Off: reminder changes only travel over Bluetooth when you're together. On: they also arrive while you're apart. " +
                        "Only reminders, when they were done and \"Remind now\" taps are sent, through the free ntfy.sh service. They're encrypted so only your two phones can read them."
                s.partnerLinkKey.isBlank() ->
                    "Almost ready. Both phones need this version of Twogether, then one sync while you're together."
                !s.partnerInternetEnabled -> "On here. Waiting for $name to turn this on too."
                else -> "On for both of you. If changes arrive late, allow Twogether to ignore battery optimization."
            }
        )
    }
}

@Composable
private fun Choice(text: String, selected: Boolean, onClick: () -> Unit) =
    FilterChip(selected = selected, onClick = onClick, label = { Text(text) })

@Composable
private fun Label(text: String) = Text(text, style = MaterialTheme.typography.labelLarge)

@Composable
private fun Hint(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun ReminderSurface(onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    // Same colors as Settings' section cards: the explicit contentColor keeps titles from looking faded.
    val colors = CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurface
    )
    val body: @Composable ColumnScope.() -> Unit = {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
    if (onClick != null) Card(onClick = onClick, shape = MaterialTheme.shapes.large, colors = colors, content = body)
    else Card(shape = MaterialTheme.shapes.large, colors = colors, content = body)
}

private const val NUDGE_COOLDOWN_MILLIS = 60_000L

private fun Int.toLocalTime(): LocalTime = LocalTime.of(this / 60, this % 60)
private fun LocalTime.toMinute(): Int = hour * 60 + minute
