package com.ssbmedia.twogether.ui.dateideas

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.ssbmedia.twogether.ServiceLocator
import com.ssbmedia.twogether.data.datastore.AppSettings
import com.ssbmedia.twogether.data.db.DEFAULT_LIST_ID
import com.ssbmedia.twogether.data.db.DateIdea
import com.ssbmedia.twogether.data.db.ListAlarm
import com.ssbmedia.twogether.data.db.ListCategory
import com.ssbmedia.twogether.data.db.alarm
import com.ssbmedia.twogether.events.AppEvents
import com.ssbmedia.twogether.stats.StatsCalculator
import com.ssbmedia.twogether.ui.components.DatePickerField
import com.ssbmedia.twogether.ui.components.EmptyState
import com.ssbmedia.twogether.ui.components.SimpleViewModelFactory
import com.ssbmedia.twogether.ui.components.rememberSoundPicker
import com.ssbmedia.twogether.ui.components.soundName
import com.ssbmedia.twogether.util.DateFormats
import com.ssbmedia.twogether.util.RelativeTime
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * "Our Lists": what used to be one flat global "Date Ideas" checklist is now any number of named,
 * couple-shared lists (Date Ideas, Movie Watchlist, ...) - see ListCategory's own doc. Every existing
 * Date Ideas behavior (add/check-off/delete an idea, debounced auto-sync, Completed-section collapse)
 * is unchanged, just scoped per-list via DateIdea.listId instead of being global.
 */
class OurListsViewModel : ViewModel() {
    val lists = ServiceLocator.listCategoryRepository.observeActive()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val ideas = ServiceLocator.dateIdeaRepository.observeActive()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        // Opportunistic self-heal, same reasoning as CapsulesViewModel's own init collector: the sync-
        // time sweep in GattSyncManager.applyPayload (via ListCategoryRepository.mergeRemoteWithIdeas)
        // already catches a newly-orphaned idea the moment it arrives, but this also catches anything
        // that became orphaned BEFORE that sweep existed, or from a legacy build, simply by opening this
        // screen, rather than requiring a fresh sync to ever notice it.
        //
        // BLOCKER fix, round 2: this used to derive "the current valid list ids" from
        // combine(lists, ideas)'s own snapshot and pass it into reassignOrphans() as a caller-supplied
        // set - but lists/ideas are two SEPARATE Room Flows that don't update in lockstep with each
        // other even when the underlying write that changed both was atomic (see
        // ListCategoryRepository.reassignOrphanIdeas' doc for the full reasoning), so that snapshot could
        // itself be transiently inconsistent and cause exactly the corruption this mechanism exists to
        // prevent. A single one-shot call to the no-arg self-heal entry point on screen open - which
        // reads both tables fresh, itself, at the moment it runs - has no such risk, and is all this
        // "catch legacy corruption" backstop was ever meant to do; ongoing/future corruption from a live
        // sync is already handled atomically by the GattSyncManager path.
        viewModelScope.launch {
            ServiceLocator.listCategoryRepository.reassignOrphanIdeas()
        }
    }

    // Feature B: debounces an auto-sync request so a burst of quick actions (checking off several
    // ideas in a row, etc) fires one GATT round-trip after things settle rather than one per action.
    // Cancelling+relaunching on every call is what gives the debounce - only the LAST action within the
    // window actually triggers a request.
    private var autoSyncJob: Job? = null

    private fun scheduleAutoSyncIfTogether() {
        autoSyncJob?.cancel()
        autoSyncJob = viewModelScope.launch {
            delay(AUTO_SYNC_DEBOUNCE_MILLIS)
            // Only worth requesting while genuinely together right now - the service's own manual-sync
            // collector already no-ops (and reports failure) when apart, but checking here avoids even
            // emitting a doomed request and flashing a spurious "Couldn't sync" message from an action
            // taken while apart (e.g. reviewing/pruning the list solo).
            if (ServiceLocator.proximityStateStore.current().isTogether) {
                AppEvents.requestManualSync()
            }
        }
    }

    fun addList(name: String) {
        if (name.isBlank()) return
        viewModelScope.launch { ServiceLocator.listCategoryRepository.add(name.trim()) }
        scheduleAutoSyncIfTogether()
    }

    fun deleteList(category: ListCategory) {
        viewModelScope.launch { ServiceLocator.listCategoryRepository.delete(category) }
        scheduleAutoSyncIfTogether()
    }

    /** UX-FIX-PLAN.md Phase 3 item 19: renames a list - see ListCategoryRepository.rename's own doc. */
    fun renameList(category: ListCategory, name: String) {
        if (name.isBlank()) return
        viewModelScope.launch { ServiceLocator.listCategoryRepository.rename(category, name.trim()) }
        scheduleAutoSyncIfTogether()
    }

    fun add(text: String, listId: String) {
        if (text.isBlank()) return
        viewModelScope.launch { ServiceLocator.dateIdeaRepository.add(text.trim(), listId) }
        scheduleAutoSyncIfTogether()
    }

    fun toggleDone(idea: DateIdea) {
        viewModelScope.launch { ServiceLocator.dateIdeaRepository.setDone(idea, !idea.done) }
        scheduleAutoSyncIfTogether()
    }

    fun delete(idea: DateIdea) {
        viewModelScope.launch { ServiceLocator.dateIdeaRepository.softDelete(idea) }
        scheduleAutoSyncIfTogether()
    }

    /** UX-FIX-PLAN.md Phase 3 item 19: renames an idea's text - see DateIdeaRepository.rename's own doc. */
    fun renameIdea(idea: DateIdea, text: String) {
        if (text.isBlank()) return
        viewModelScope.launch { ServiceLocator.dateIdeaRepository.rename(idea, text.trim()) }
        scheduleAutoSyncIfTogether()
    }

    /** Alarms stay on this phone, so unlike the changes above these don't ask for a sync. */
    fun setIdeaAlarm(idea: DateIdea, alarm: ListAlarm) = viewModelScope.launch {
        ServiceLocator.dateIdeaRepository.setAlarm(idea, alarm)
        if (alarm.day != idea.remindDay || alarm.onlyThatDay != idea.remindOnlyThatDay) allowRingAgain("idea:${idea.id}")
    }

    fun setListAlarm(list: ListCategory, alarm: ListAlarm) = viewModelScope.launch {
        ServiceLocator.listCategoryRepository.setAlarm(list, alarm)
        if (alarm.day != list.remindDay || alarm.onlyThatDay != list.remindOnlyThatDay) allowRingAgain("list:${list.id}")
    }

    /** An alarm rings once per time together. Moved to another day, it has to be able to ring on that day even if
     * the couple never part in between. */
    private suspend fun allowRingAgain(key: String) {
        ServiceLocator.proximityStateStore.update { it.copy(remindersFiredForSession = it.remindersFiredForSession - key) }
    }

    /** Asks the proximity service (which owns the live BLE/GATT connection) to sync right now. */
    fun syncNow() {
        AppEvents.requestManualSync()
    }

    companion object {
        private const val AUTO_SYNC_DEBOUNCE_MILLIS = 1_500L
    }
}

@Composable
fun OurListsScreen(
    onBack: () -> Unit,
    // Item 24 (UX-FIX-PLAN.md): non-null exactly once, right after the user taps a list/list-item
    // reminder notification - see NavGraph's own doc for the latch-then-consume pattern that feeds this
    // (mirrors MilestonesScreen's initialMilestoneId param). Auto-expands that list so the reminder's
    // tap-through actually lands somewhere useful instead of just the flat list-of-lists.
    initialExpandListId: String? = null
) {
    val vm: OurListsViewModel = viewModel(factory = SimpleViewModelFactory { OurListsViewModel() })
    val lists by vm.lists.collectAsState()
    val ideas by vm.ideas.collectAsState()
    var lastSyncAt by remember { mutableStateOf(0L) }
    var syncing by remember { mutableStateOf(false) }
    var syncMessage by remember { mutableStateOf<String?>(null) }
    // True once this manual sync attempt has resolved to us holding the passive GATT server role (see
    // AppEvents.syncListening) - suppresses the generic timeout-driven failure message below, since a
    // server can't force an on-demand result and "nothing happened yet" doesn't mean anything is broken.
    var isListeningRole by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<DateIdea?>(null) }
    var pendingDeleteList by remember { mutableStateOf<ListCategory?>(null) }
    var showAddListDialog by remember { mutableStateOf(false) }
    // UX-FIX-PLAN.md Phase 3 item 19: rename affordances for both a whole list and a single idea.
    var pendingRenameIdea by remember { mutableStateOf<DateIdea?>(null) }
    var pendingRenameList by remember { mutableStateOf<ListCategory?>(null) }
    // Which idea or list the alarm dialog is open for. Ids, saved, because choosing a sound leaves the app and
    // the dialog has to survive the PIN lock.
    var alarmIdeaId by rememberSaveable { mutableStateOf<String?>(null) }
    var alarmListId by rememberSaveable { mutableStateOf<String?>(null) }
    // Per-list UI state, keyed by ListCategory.id - each card's own expansion and its own independent
    // "show completed" toggle, exactly mirroring the single global `showCompleted` the old flat screen
    // had, just one map entry per list instead of one screen-wide bool.
    val expandedListIds = remember { mutableStateOf(setOf<String>()) }
    val showCompletedListIds = remember { mutableStateOf(setOf<String>()) }
    val coroutineScope = rememberCoroutineScope()
    // Phase 1 item 2 of UX-FIX-PLAN.md: "Last synced Xm ago" used to be computed once at composition
    // time with no ticker, so it visibly froze the whole time this screen stayed open - matches
    // HomeScreen's own 30s ticker pattern.
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = System.currentTimeMillis()
        }
    }

    androidx.compose.runtime.LaunchedEffect(initialExpandListId) {
        initialExpandListId?.let { id -> expandedListIds.value = expandedListIds.value + id }
    }

    androidx.compose.runtime.LaunchedEffect(Unit) {
        lastSyncAt = ServiceLocator.settingsStore.current().lastSyncAt
    }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        AppEvents.syncListening.collect {
            isListeningRole = true
            syncing = false
            syncMessage = "Listening for your partner's phone…"
        }
    }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        AppEvents.syncCompleted.collect { success ->
            syncing = false
            isListeningRole = false
            // MAJOR fix (ultimate-app-review, Fable F-4, assertion 6): a merge can succeed while still
            // having dropped some incoming rows as implausible (even after the clock-skew correction, a
            // row can still be genuinely implausible) - say so instead of an unqualified "Synced!" that
            // would hide real, silent data loss from the person who'd want to know their partner's
            // clock might be off.
            val dropped = AppEvents.lastSyncDroppedCount.value
            // MAJOR fix (ultimate-app-review round 1, Opus+Sonnet): both independently live-reproduced a
            // permanent sync lockout after a partner reinstall, with the generic "make sure you're
            // together" message actively misleading the user (the devices really were together and really
            // did connect) - see GattSyncManager.lastSyncFailedDueToPartnerMismatch's doc. This is the one
            // failure reason worth distinguishing here, since it's the one with an actual fix the user can
            // take (every other failure reason - not together, timeout - really is just "try again later").
            syncMessage = when {
                !success && AppEvents.lastSyncFailedDueToPartnerMismatch.value ->
                    "Couldn't sync — this phone doesn't match your paired partner. Unpair, then create a new pairing code to reconnect."
                !success -> "Couldn't sync — make sure you're together"
                dropped > 0 -> "Synced, but $dropped item${if (dropped == 1) "" else "s"} skipped — check both phones' clocks"
                else -> "Synced! 💛"
            }
            if (success) lastSyncAt = ServiceLocator.settingsStore.current().lastSyncAt
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("Our Lists") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, contentDescription = "Back") } }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { showAddListDialog = true }) { Icon(Icons.Filled.Add, contentDescription = "New list") }
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = syncMessage
                        ?: if (lastSyncAt > 0) "Last synced ${RelativeTime.relativeAgo((now - lastSyncAt).coerceAtLeast(0L))}" else "Not synced yet",
                    style = MaterialTheme.typography.bodySmall
                )
                TextButton(
                    onClick = {
                        syncing = true
                        isListeningRole = false
                        syncMessage = null
                        vm.syncNow()
                        // Belt-and-suspenders: whatever the underlying cause (foreground service not
                        // running at all so AppEvents.requestManualSync() has no collector, a GATT
                        // connection that drops silently, etc), the button must never stay stuck
                        // "Syncing…" forever. If no syncCompleted event has arrived within a few
                        // seconds, resolve to a visible failure ourselves - UNLESS this attempt already
                        // resolved to us being the passive GATT server (isListeningRole), in which case
                        // "nothing happened yet" is expected/honest behavior, not a failure.
                        coroutineScope.launch {
                            delay(8_000)
                            if (syncing && !isListeningRole) {
                                syncing = false
                                syncMessage = "Couldn't sync — make sure you're together"
                            }
                        }
                    },
                    enabled = !syncing
                ) { Text(if (syncing) "Syncing…" else "Sync now") }
            }

            if (lists.isEmpty()) {
                // Shouldn't normally happen post-migration since the default "Date Ideas" list always
                // exists - defensive only (e.g. a mid-sync race where the local list_categories row hasn't
                // landed yet).
                EmptyState(
                    emoji = "💌",
                    title = "No lists yet",
                    subtitle = "Tap the + button to start your first list — it'll sync with your partner's phone automatically when you're together.",
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    // Bottom inset so the New-list FAB never covers the last list's actions (FAB ~56dp + margin).
                    contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 88.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(lists, key = { it.id }) { list ->
                        val listIdeas = remember(ideas, list.id) { ideas.filter { it.listId == list.id } }
                        val activeIdeas = remember(listIdeas) { listIdeas.filter { !it.done } }
                        val completedIdeas = remember(listIdeas) { listIdeas.filter { it.done } }
                        val isExpanded = list.id in expandedListIds.value
                        val showCompleted = list.id in showCompletedListIds.value

                        ListCategoryCard(
                            list = list,
                            activeCount = activeIdeas.size,
                            expanded = isExpanded,
                            onToggleExpanded = {
                                expandedListIds.value = if (isExpanded) {
                                    expandedListIds.value - list.id
                                } else {
                                    expandedListIds.value + list.id
                                }
                            },
                            onDeleteClick = { pendingDeleteList = list },
                            onRenameClick = { pendingRenameList = list },
                            onReminderClick = { alarmListId = list.id },
                            onAddIdea = { text -> vm.add(text, list.id) },
                            activeIdeas = activeIdeas,
                            completedIdeas = completedIdeas,
                            showCompleted = showCompleted,
                            onToggleShowCompleted = {
                                showCompletedListIds.value = if (showCompleted) {
                                    showCompletedListIds.value - list.id
                                } else {
                                    showCompletedListIds.value + list.id
                                }
                            },
                            onToggleIdea = { idea -> vm.toggleDone(idea) },
                            onDeleteIdea = { idea -> pendingDelete = idea },
                            onRenameIdea = { idea -> pendingRenameIdea = idea },
                            onReminderIdeaClick = { idea -> alarmIdeaId = idea.id }
                        )
                    }
                }
            }
        }
    }

    pendingDelete?.let { idea ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete this idea?") },
            text = { Text("\"${idea.text}\" will be removed for both of you once you next sync.") },
            confirmButton = {
                TextButton(onClick = { vm.delete(idea); pendingDelete = null }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("Cancel") } }
        )
    }

    pendingDeleteList?.let { list ->
        AlertDialog(
            onDismissRequest = { pendingDeleteList = null },
            title = { Text("Delete this list?") },
            text = { Text("\"${list.name}\" and everything in it will be removed for both of you once you next sync.") },
            confirmButton = {
                TextButton(onClick = { vm.deleteList(list); pendingDeleteList = null }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { pendingDeleteList = null }) { Text("Cancel") } }
        )
    }

    if (showAddListDialog) {
        AddListDialog(
            onDismiss = { showAddListDialog = false },
            onAdd = { name -> vm.addList(name); showAddListDialog = false }
        )
    }

    // UX-FIX-PLAN.md Phase 3 item 19: rename dialogs, both sharing the same generic RenameDialog.
    pendingRenameList?.let { list ->
        RenameDialog(
            title = "Rename list",
            initialText = list.name,
            onDismiss = { pendingRenameList = null },
            onSave = { name -> vm.renameList(list, name); pendingRenameList = null }
        )
    }
    pendingRenameIdea?.let { idea ->
        RenameDialog(
            title = "Rename idea",
            initialText = idea.text,
            onDismiss = { pendingRenameIdea = null },
            onSave = { text -> vm.renameIdea(idea, text); pendingRenameIdea = null }
        )
    }

    ideas.find { it.id == alarmIdeaId }?.let { idea ->
        ListAlarmDialog(
            title = "Remind me about this idea",
            current = idea.alarm,
            onDismiss = { alarmIdeaId = null },
            onSave = { vm.setIdeaAlarm(idea, it); alarmIdeaId = null }
        )
    }

    lists.find { it.id == alarmListId }?.let { list ->
        ListAlarmDialog(
            title = "Remind me about \"${list.name}\"",
            current = list.alarm,
            onDismiss = { alarmListId = null },
            onSave = { vm.setListAlarm(list, it); alarmListId = null }
        )
    }
}

/** UX-FIX-PLAN.md Phase 3 item 19: a plain single-text-field rename dialog, shared by both a whole list
 * and an individual idea (the only difference between the two is the title and which repository call the
 * caller wires [onSave] to). */
@Composable
private fun RenameDialog(title: String, initialText: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember(initialText) { mutableStateOf(initialText) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(enabled = text.isNotBlank(), onClick = { onSave(text) }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

/**
 * One list, collapsed by default (just the name + an active-idea-count hint + a delete icon + a
 * chevron), expanding in place to reveal the same add-idea row / active-idea list / collapsible
 * Completed section the old flat DateIdeasScreen had, now scoped to just this list.
 */
@Composable
private fun ListCategoryCard(
    list: ListCategory,
    activeCount: Int,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onDeleteClick: () -> Unit,
    onRenameClick: () -> Unit,
    onReminderClick: () -> Unit,
    onAddIdea: (String) -> Unit,
    activeIdeas: List<DateIdea>,
    completedIdeas: List<DateIdea>,
    showCompleted: Boolean,
    onToggleShowCompleted: () -> Unit,
    onToggleIdea: (DateIdea) -> Unit,
    onDeleteIdea: (DateIdea) -> Unit,
    onRenameIdea: (DateIdea) -> Unit,
    onReminderIdeaClick: (DateIdea) -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large
    ) {
        Column(modifier = Modifier.padding(4.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.medium)
                    .clickable(onClick = onToggleExpanded)
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    // BUG fix (user-reported "faded text", live-confirmed): this Card has no explicit
                    // containerColor/contentColor pairing of its own, so with no explicit color here this
                    // Text inherited whatever muted ambient content color was in effect upstream - same
                    // visible symptom as SettingsSection's confirmed bug (see its own doc in
                    // SettingsScreen.kt), rendering nearly indistinguishable from the "N ideas" subtitle
                    // right below it, which is deliberately onSurfaceVariant. Explicit onSurface here
                    // guarantees the correct full-emphasis role regardless of what's ambient upstream.
                    Text(
                        list.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = if (activeCount == 1) "1 idea" else "$activeCount ideas",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    AlarmSummary(list.alarm)
                }
                // Reminder stays a direct icon because its tint shows, at a glance, whether a reminder is
                // already set (Item 24: "remind me about this list every X+ min together"). Rename and
                // Delete moved into an overflow menu - user-reported crowding: three icons + the chevron
                // squeezed a longer list name down to two lines on a narrow phone.
                IconButton(onClick = onReminderClick) {
                    Icon(
                        Icons.Filled.Notifications,
                        contentDescription = if (list.defaultRemindAfterTogetherMinutes != null) "Reminder set - tap to change" else "Set a reminder for this list",
                        tint = if (list.defaultRemindAfterTogetherMinutes != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Box {
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(Icons.Filled.MoreVert, contentDescription = "More options")
                    }
                    DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                        // Renaming is allowed for every list, including the default one.
                        DropdownMenuItem(
                            text = { Text("Rename") },
                            onClick = { menuExpanded = false; onRenameClick() }
                        )
                        // The default "Date Ideas" list is the permanent fallback reassignOrphans relies on
                        // always existing (see ListCategoryRepository.delete's guard), so it has no delete.
                        if (list.id != DEFAULT_LIST_ID) {
                            DropdownMenuItem(
                                text = { Text("Delete") },
                                onClick = { menuExpanded = false; onDeleteClick() }
                            )
                        }
                    }
                }
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = if (expanded) "Collapse" else "Expand"
                )
            }

            if (expanded) {
                var text by remember(list.id) { mutableStateOf("") }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        placeholder = { Text("Add an idea… 🍿") },
                        modifier = Modifier.weight(1f),
                        shape = MaterialTheme.shapes.large
                    )
                    TextButton(onClick = {
                        onAddIdea(text)
                        text = ""
                    }) { Text("Add") }
                }

                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                    if (activeIdeas.isEmpty()) {
                        Text(
                            "Nothing active — add a new idea above, or check Completed below 🎉",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(vertical = 8.dp)
                        )
                    } else {
                        // BLOCKER fix (independent audit, live-reproducible): rememberSwipeToDismissBoxState
                        // (material3 1.3.0) creates its SwipeToDismissBoxState via a plain rememberSaveable
                        // with NO inputs, so it's created once per COMPOSITION SLOT and permanently captures
                        // whichever confirmValueChange lambda (and the onDelete it closes over) was live the
                        // first time that slot composed. A bare forEach matches slots by POSITION, not by
                        // idea identity - so checking off (or deleting) any idea before the LAST one in this
                        // list shifts every idea after it into a slot that still holds a PREVIOUS idea's
                        // captured delete closure. Swiping the row now showing "Picnic" could silently
                        // delete "Movie night" instead - the single most common action on this screen.
                        // key(idea.id) ties each row's slot to that specific idea's stable id, so a
                        // reshuffle moves the SLOT (and its captured state) along with its idea, rather than
                        // reusing a stale slot for a new one.
                        activeIdeas.forEach { idea ->
                            key(idea.id) {
                                DateIdeaRow(
                                    idea = idea,
                                    onToggle = { onToggleIdea(idea) },
                                    onDelete = { onDeleteIdea(idea) },
                                    onRename = { onRenameIdea(idea) },
                                    onReminderClick = { onReminderIdeaClick(idea) },
                                    modifier = Modifier.padding(vertical = 4.dp)
                                )
                            }
                        }
                    }

                    if (completedIdeas.isNotEmpty()) {
                        // Feature C: completed items collapse into a "Completed (N)" section, collapsed
                        // by default, so a long-lived couple's growing pile of finished ideas doesn't
                        // push the still-relevant active ones off screen - now per-list, so each list's
                        // Completed section expands/collapses independently of every other list's.
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp)
                                .clip(MaterialTheme.shapes.medium)
                                .clickable(onClick = onToggleShowCompleted),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Completed (${completedIdeas.size})",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Icon(
                                imageVector = if (showCompleted) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                contentDescription = if (showCompleted) "Collapse" else "Expand"
                            )
                        }
                        if (showCompleted) {
                            // See the activeIdeas forEach's own doc just above for why key() is required here.
                            completedIdeas.forEach { idea ->
                                key(idea.id) {
                                    DateIdeaRow(
                                        idea = idea,
                                        onToggle = { onToggleIdea(idea) },
                                        onDelete = { onDeleteIdea(idea) },
                                        onRename = { onRenameIdea(idea) },
                                        onReminderClick = { onReminderIdeaClick(idea) },
                                        modifier = Modifier.padding(vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
// User-requested redesign: "Tap to Edit and Slide left to delete (confirm before deleting) - that's
// more intuitive." Swipe-left reveals a delete background and, on release, triggers the SAME
// confirmation dialog the old trash icon already used (onDelete -> pendingDelete -> the existing
// AlertDialog at this screen's own call site - no new confirmation mechanism needed). confirmValueChange
// always returns false for EndToStart, so the row visually snaps back immediately rather than staying
// "open" - the confirmation dialog is the real gate, not the swipe gesture itself. Tapping the row's
// text/label area now opens Edit directly (replacing the old separate pencil icon); the Checkbox keeps
// its own independent tap-to-toggle-complete behavior, and SwipeToDismissBox's own gesture arbitration
// already distinguishes a horizontal swipe from a tap on either child, so no custom disambiguation is
// needed. The reminder bell stays a separate icon - a third action doesn't fit a binary tap/swipe split.
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
private fun DateIdeaRow(
    idea: DateIdea,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
    onRename: () -> Unit,
    onReminderClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    // MINOR-but-defense-in-depth (independent audit): rememberSwipeToDismissBoxState's own rememberSaveable
    // has no inputs, so it (and whatever confirmValueChange closure was passed the FIRST time this
    // composition slot ran) never gets recreated on a later recomposition of the SAME slot - the key(idea.id)
    // wrapper at both call sites is what stops a DIFFERENT idea from ever reusing this slot, but reading
    // onDelete through rememberUpdatedState here too means even a same-idea recomposition (e.g. its text
    // was renamed, same id, same slot) always calls the CURRENT onDelete, not whatever was captured on
    // first composition.
    val currentOnDelete by rememberUpdatedState(onDelete)
    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            if (value == SwipeToDismissBoxValue.EndToStart) currentOnDelete()
            false
        }
    )
    SwipeToDismissBox(
        state = dismissState,
        modifier = modifier,
        enableDismissFromStartToEnd = false,
        backgroundContent = {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(MaterialTheme.shapes.large)
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Filled.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer)
            }
        }
    ) {
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(
                containerColor = if (idea.done) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.secondaryContainer
            )
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f).clickable(onClick = onRename)
                ) {
                    Checkbox(checked = idea.done, onCheckedChange = { onToggle() })
                    Column {
                        Text(
                            text = idea.text,
                            textDecoration = if (idea.done) TextDecoration.LineThrough else null,
                            style = MaterialTheme.typography.bodyLarge
                        )
                        if (!idea.done) AlarmSummary(idea.alarm)
                    }
                }
                // Item 24 (UX-FIX-PLAN.md): "remind me about this specific idea X minutes after we're
                // together" - tinted primary when set, same visual convention as the list-level reminder
                // icon in ListCategoryCard's header.
                IconButton(onClick = onReminderClick) {
                    Icon(
                        Icons.Filled.Notifications,
                        contentDescription = if (idea.remindAfterTogetherMinutes != null) "Reminder set - tap to change" else "Set a reminder for this idea",
                        tint = if (idea.remindAfterTogetherMinutes != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/** Sets or clears the alarm of an idea or a whole list. Blank minutes mean no alarm. */
@Composable
private fun ListAlarmDialog(title: String, current: ListAlarm, onDismiss: () -> Unit, onSave: (ListAlarm) -> Unit) {
    val dayStartHour by remember { ServiceLocator.settingsStore.settings.map { it.dayStartHour } }
        .collectAsState(AppSettings.DEFAULT_DAY_START_HOUR)
    val today = StatsCalculator.logicalDayOf(System.currentTimeMillis(), ZoneId.systemDefault(), dayStartHour)
    var text by rememberSaveable { mutableStateOf(current.minutes?.toString() ?: "") }
    var day by rememberSaveable { mutableStateOf(current.day) }
    var onlyThatDay by rememberSaveable { mutableStateOf(current.onlyThatDay) }
    var sound by rememberSaveable { mutableStateOf(current.sound) }
    val pickSound = rememberSoundPicker("Alarm sound", sound) { sound = it }

    val parsed = text.toIntOrNull()
    val maxMinutes = com.ssbmedia.twogether.data.repo.DateIdeaRepository.MAX_REMIND_AFTER_TOGETHER_MINUTES
    val alarm = if (parsed == null) ListAlarm() else ListAlarm(parsed, day, onlyThatDay, sound)
    val error: String? = when {
        text.isBlank() -> null // blank = clear the alarm, always valid
        parsed == null -> "Enter a valid number of minutes"
        parsed <= 0 -> "Must be greater than zero"
        parsed > maxMinutes -> "Keep it to $maxMinutes minutes or less"
        alarm.isOver(today) -> "That day has already passed. Pick a later one."
        else -> null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Remind me this many minutes after we're together (leave blank to turn off).",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.filter { c -> c.isDigit() }.take(5) },
                    placeholder = { Text("e.g. 120") },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Which day", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = day == null, onClick = { day = null; onlyThatDay = false }, label = { Text("Any day") })
                    FilterChip(
                        selected = day != null && !onlyThatDay,
                        onClick = { day = day ?: today.toEpochDay(); onlyThatDay = false },
                        label = { Text("From a date on") }
                    )
                    FilterChip(
                        selected = day != null && onlyThatDay,
                        onClick = { day = day ?: today.toEpochDay(); onlyThatDay = true },
                        label = { Text("Only on one date") }
                    )
                }
                day?.let { d ->
                    DatePickerField(
                        label = if (onlyThatDay) "Only on" else "From",
                        date = LocalDate.ofEpochDay(d),
                        onDateChange = { day = it.toEpochDay() }
                    )
                    Text(
                        (if (onlyThatDay) "Rings only on this date." else "Rings each time you're together, starting on this date.") +
                            " A day starts at ${DateFormats.formatTime(LocalTime.of(dayStartHour, 0))}, and minutes together before that don't count.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Text("Sound", style = MaterialTheme.typography.labelLarge)
                OutlinedButton(onClick = pickSound, modifier = Modifier.fillMaxWidth()) { Text(soundName(sound)) }
                Text("The alarm and its sound are only for this phone.", style = MaterialTheme.typography.bodySmall)
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = error == null, onClick = { onSave(alarm) }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

/** The alarm in words, under the list or idea it belongs to. Nothing if there's none. */
@Composable
private fun AlarmSummary(alarm: ListAlarm) {
    val minutes = alarm.minutes ?: return
    val date = alarm.day?.let { DateFormats.formatDateLong(LocalDate.ofEpochDay(it)) }
    Text(
        text = "🔔 After $minutes min together" + when {
            date == null -> ""
            alarm.onlyThatDay -> ", only on $date"
            else -> ", from $date"
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun AddListDialog(onDismiss: () -> Unit, onAdd: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New list") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                placeholder = { Text("List name…") },
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = { onAdd(name) }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
