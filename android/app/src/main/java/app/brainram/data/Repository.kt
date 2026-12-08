package app.brainram.data

import android.net.Uri
import androidx.room.withTransaction
import app.brainram.sync.HlcClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Every local mutation. Each write updates SQLite and queues an outbox op in the
 * same transaction, stamping the changed fields with a fresh HLC.
 */
class Repository(
    private val db: AppDb,
    val tables: Tables,
    private val clock: HlcClock,
    private val blobs: BlobStore,
    private val onWrite: () -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    val items get() = db.items()
    val groups get() = db.groups()
    val subItems get() = db.subItems()
    val attachments get() = db.attachments()
    val reminders get() = db.reminders()

    // ---- capture

    /** Files composer text: `#name` picks (or creates) the group, else [defaultGroupId]. */
    suspend fun capture(input: String, defaultGroupId: String? = null, fileByTag: Boolean = true): String? {
        val c = CaptureParser.parse(input, fileByTag)
        if (c.text.isEmpty() && c.groupName == null) return null
        return db.withTransaction {
            val groupId = c.groupName?.let { groupNamed(it).id } ?: defaultGroupId
            createItem(groupId, if (c.url != null) "link" else "text", c.text, c.url)
        }
    }

    /** One item per file; [caption] (with its #group) goes on the first. */
    suspend fun captureFiles(uris: List<Uri>, caption: String = "", defaultGroupId: String? = null, fileByTag: Boolean = true) {
        val stored = withContext(Dispatchers.IO) { uris.map { blobs.import(it) } }
        val c = CaptureParser.parse(caption, fileByTag)
        db.withTransaction {
            val groupId = c.groupName?.let { groupNamed(it).id } ?: defaultGroupId
            stored.forEachIndexed { i, b ->
                val kind = if (b.mime.startsWith("image/")) "image" else "file"
                val text = if (i == 0) c.text else ""
                val itemId = createItem(groupId, kind, text, null)
                write(
                    tables.attachment, null,
                    AttachmentRow(
                        id = uuid7(), itemId = itemId, blobHash = b.hash, mime = b.mime,
                        sizeBytes = b.size, fileName = b.fileName, width = b.width, height = b.height,
                        sortKey = SortKey.FIRST, pendingUpload = true,
                    ),
                )
            }
        }
    }

    private suspend fun createItem(groupId: String?, kind: String, text: String, url: String?): String {
        val t = now()
        val row = ItemRow(
            id = uuid7(t), groupId = groupId, kind = kind, text = text, url = url,
            sortKey = topKey(groupId), createdAt = t, updatedAt = t,
        )
        write(tables.item, null, row)
        return row.id
    }

    private suspend fun topKey(groupId: String?) = SortKey.between(null, items.firstSortKey(groupId))

    // ---- items

    suspend fun updateItem(id: String, change: (ItemRow) -> ItemRow) = db.withTransaction {
        val before = items.get(id) ?: return@withTransaction
        val after = change(before)
        if (after != before) write(tables.item, before, after.copy(updatedAt = now()))
    }

    suspend fun setDone(id: String, done: Boolean) =
        updateItem(id) { it.copy(doneAt = if (done) now() else null) }

    suspend fun setDeleted(id: String, deleted: Boolean) =
        updateItem(id) { it.copy(deletedAt = if (deleted) now() else null) }

    /**
     * Moves an item to a group (null = Inbox): at [sortKey] when given (an undo putting
     * it back where it was), else on top of the target list.
     */
    suspend fun moveItem(id: String, groupId: String?, sortKey: String? = null) = db.withTransaction {
        val key = sortKey ?: topKey(groupId)
        updateItem(id) { if (it.groupId == groupId) it else it.copy(groupId = groupId, sortKey = key) }
    }

    /** Places an item between two neighbours in its group's manual order. */
    suspend fun reorder(id: String, beforeKey: String?, afterKey: String?) {
        if (beforeKey != null && afterKey != null && beforeKey >= afterKey) return
        updateItem(id) { it.copy(sortKey = SortKey.between(beforeKey, afterKey)) }
    }

    // ---- sub-items

    suspend fun addSubItem(itemId: String, text: String) = db.withTransaction {
        if (text.isBlank()) return@withTransaction
        val key = SortKey.between(subItems.lastSortKey(itemId), null)
        write(tables.subItem, null, SubItemRow(uuid7(), itemId, text.trim(), key))
    }

    suspend fun updateSubItem(id: String, change: (SubItemRow) -> SubItemRow) = db.withTransaction {
        val before = subItems.get(id) ?: return@withTransaction
        write(tables.subItem, before, change(before))
    }

    suspend fun toggleSubItem(id: String) =
        updateSubItem(id) { it.copy(doneAt = if (it.doneAt == null) now() else null) }

    suspend fun deleteSubItem(id: String) = updateSubItem(id) { it.copy(deletedAt = now()) }

    // ---- reminders

    suspend fun addReminder(itemId: String, at: Long) = db.withTransaction {
        write(tables.reminder, null, ReminderRow(uuid7(), itemId, fireAt = at))
    }

    suspend fun updateReminder(id: String, change: (ReminderRow) -> ReminderRow) = db.withTransaction {
        val before = reminders.get(id) ?: return@withTransaction
        write(tables.reminder, before, change(before))
    }

    /** Sets a new time, which also re-arms a reminder that already went off. */
    suspend fun rescheduleReminder(id: String, at: Long) =
        updateReminder(id) { it.copy(fireAt = at, snoozedUntil = null, firedAt = null) }

    suspend fun snoozeReminder(id: String, until: Long) =
        updateReminder(id) { it.copy(snoozedUntil = until, firedAt = null) }

    /** Recorded so the recipient's other devices don't ring for it again. */
    suspend fun markReminderFired(id: String) = updateReminder(id) { it.copy(firedAt = now()) }

    suspend fun deleteReminder(id: String) = updateReminder(id) { it.copy(deletedAt = now()) }

    // ---- groups

    /** The live group with this name (case-insensitive), created if missing. */
    suspend fun groupNamed(name: String): GroupRow = db.withTransaction {
        val norm = CaptureParser.normalize(name)
        groups.liveNow().firstOrNull { CaptureParser.normalize(it.name) == norm }
            ?: GroupRow(
                id = uuid7(), name = name.trim(),
                sortKey = SortKey.between(groups.lastSortKey(), null), createdAt = now(),
            ).also { write(tables.group, null, it) }
    }

    /** Renames a group; false if another live group already has that name. */
    suspend fun renameGroup(id: String, name: String): Boolean = db.withTransaction {
        val norm = CaptureParser.normalize(name)
        if (norm.isEmpty()) return@withTransaction false
        if (groups.liveNow().any { it.id != id && CaptureParser.normalize(it.name) == norm }) {
            return@withTransaction false
        }
        val before = groups.get(id) ?: return@withTransaction false
        write(tables.group, before, before.copy(name = name.trim()))
        true
    }

    /** Places a group between two neighbours in the groups list. */
    suspend fun reorderGroup(id: String, beforeKey: String?, afterKey: String?) = db.withTransaction {
        if (beforeKey != null && afterKey != null && beforeKey >= afterKey) return@withTransaction
        val before = groups.get(id) ?: return@withTransaction
        write(tables.group, before, before.copy(sortKey = SortKey.between(beforeKey, afterKey)))
    }

    /** Deletes a group; its items move to the Inbox, as the server does. */
    suspend fun deleteGroup(id: String) = db.withTransaction {
        for (item in items.inGroupNow(id)) moveItem(item.id, null)
        val before = groups.get(id) ?: return@withTransaction
        write(tables.group, before, before.copy(deletedAt = now()))
    }

    // ---- write path

    private suspend fun <T : Any> write(table: Table<T>, before: T?, after: T) {
        val newObj = table.encode(after)
        val oldObj = before?.let(table::encode)
        val changed = table.writable.filter { oldObj == null || oldObj[it] != newObj[it] }
        if (changed.isEmpty()) {
            table.put(after)
            return
        }
        val hlc = clock.tick()
        table.put(table.withHlc(after, table.hlc(after) + changed.associateWith { hlc }))
        val fields = buildJsonObject {
            for (f in changed) {
                put(f, JsonObject(mapOf("value" to newObj.getValue(f), "hlc" to JsonPrimitive(hlc))))
            }
        }
        db.outbox().insert(OutboxOp(opId = uuid7(), entity = table.wire, entityId = table.id(after), fields = fields.toString()))
        onWrite()
    }
}
