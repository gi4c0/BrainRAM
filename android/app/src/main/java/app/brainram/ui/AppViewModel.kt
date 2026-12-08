package app.brainram.ui

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.brainram.Graph
import app.brainram.data.GroupSummary
import app.brainram.data.AttachmentRow
import app.brainram.data.ItemCard
import app.brainram.data.ItemRow
import app.brainram.data.ReminderRow
import app.brainram.data.SubItemRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Which list is on screen. */
sealed interface View {
    data object All : View
    data object Inbox : View
    data class Group(val id: String) : View
    data object Groups : View
    data object Done : View
    data object Settings : View
}

data class ItemDetailData(
    val item: ItemRow,
    val subs: List<SubItemRow>,
    val files: List<AttachmentRow>,
    val reminders: List<ReminderRow>,
)

/** A toast above the composer: what happened, and the way back when there is one. */
data class Undo(val message: String, val id: Long, val action: (suspend () -> Unit)?)

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModel(val graph: Graph) : ViewModel() {
    private val repo = graph.repo

    val view = MutableStateFlow<View>(View.All)
    /** The item open in the detail screen or pane. */
    val selected = MutableStateFlow<String?>(null)

    val groups: StateFlow<List<GroupSummary>> =
        repo.groups.live().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val inboxCount: StateFlow<Int> =
        repo.items.inboxCount().stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    private val feeds = mutableMapOf<View, StateFlow<List<ItemCard>?>>()

    /**
     * Cards of a feed view, null until first loaded. The tab feeds stay loaded so switching
     * slides in a full list; a group's feed is kept while shown. Groups and Settings show none.
     */
    fun feed(v: View): StateFlow<List<ItemCard>?> = feeds.getOrPut(v) {
        val cards = when (v) {
            View.All -> repo.items.all()
            View.Inbox -> repo.items.inbox()
            is View.Group -> repo.items.inGroup(v.id)
            View.Done -> repo.items.done()
            View.Groups, View.Settings -> flowOf(emptyList())
        }
        cards.stateIn(viewModelScope, if (v is View.Group) SharingStarted.WhileSubscribed(5_000) else SharingStarted.Eagerly, null)
    }

    /** The selected item with everything its detail shows, loaded together so it opens whole. */
    val detail: StateFlow<ItemDetailData?> = selected.flatMapLatest { id ->
        if (id == null) flowOf(null)
        else combine(
            repo.items.observe(id), repo.subItems.forItem(id), repo.attachments.forItem(id), repo.reminders.forItem(id),
        ) { item, subs, files, reminders -> item?.let { ItemDetailData(it, subs, files, reminders) } }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _undo = MutableStateFlow<Undo?>(null)
    val undo: StateFlow<Undo?> = _undo.asStateFlow()
    private var undoJob: Job? = null

    fun open(v: View) {
        view.value = v
        selected.value = null
    }

    fun capture(text: String) = launch {
        repo.capture(text, (view.value as? View.Group)?.id)
    }

    fun attach(uris: List<Uri>, caption: String) = launch {
        if (uris.isEmpty()) return@launch
        try {
            repo.captureFiles(uris, caption, (view.value as? View.Group)?.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // An unreadable or vanished file: say so instead of crashing.
            android.util.Log.w("BrainRAM", "attach failed", e)
            offerUndo(if (uris.size == 1) "Couldn't attach that file" else "Couldn't attach those files", null)
        }
    }

    fun markDone(id: String) = launch {
        repo.setDone(id, true)
        if (selected.value == id) selected.value = null
        offerUndo("Marked done") { repo.setDone(id, false) }
    }

    fun restore(id: String) = launch {
        repo.setDone(id, false)
        offerUndo("Restored") { repo.setDone(id, true) }
    }

    fun delete(id: String) = launch {
        repo.setDeleted(id, true)
        if (selected.value == id) selected.value = null
        offerUndo("Deleted") { repo.setDeleted(id, false) }
    }

    /** Moves an item to a group (null = Inbox), with undo back to its old place. */
    fun moveTo(id: String, groupId: String?) = launch { move(id, groupId) }

    /** Moves an item to the group named [name], creating it if there is none. */
    fun moveToNewGroup(id: String, name: String) = launch { move(id, repo.groupNamed(name).id) }

    private suspend fun move(id: String, groupId: String?) {
        val before = repo.items.get(id) ?: return
        if (before.groupId == groupId) return
        repo.moveItem(id, groupId)
        val name = groupId?.let { repo.groups.get(it)?.name } ?: "Inbox"
        offerUndo("Moved to $name") { repo.moveItem(id, before.groupId, before.sortKey) }
    }

    fun reorder(id: String, beforeKey: String?, afterKey: String?) = launch { repo.reorder(id, beforeKey, afterKey) }

    fun reorderGroup(id: String, beforeKey: String?, afterKey: String?) = launch { repo.reorderGroup(id, beforeKey, afterKey) }

    fun runUndo() {
        val action = _undo.value?.action ?: return
        _undo.value = null
        launch { action() }
    }

    fun dismissUndo() { _undo.value = null }

    private fun offerUndo(message: String, action: (suspend () -> Unit)?) {
        val u = Undo(message, System.nanoTime(), action)
        _undo.value = u
        undoJob?.cancel()
        undoJob = viewModelScope.launch {
            delay(5_000)
            if (_undo.value?.id == u.id) _undo.value = null
        }
    }

    fun launch(block: suspend () -> Unit) { viewModelScope.launch { block() } }
}
