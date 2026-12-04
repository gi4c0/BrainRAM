package app.brainram.data

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * How the write path and the sync engine see one synced table: its wire name,
 * codec, storage and the fields a client may write (backend/README.md).
 */
class Table<T : Any>(
    val wire: String,
    val serializer: KSerializer<T>,
    val writable: Set<String>,
    val id: (T) -> String,
    val hlc: (T) -> Map<String, String>,
    val withHlc: (T, Map<String, String>) -> T,
    val get: suspend (String) -> T?,
    val put: suspend (T) -> Unit,
    val purge: suspend (String) -> Unit,
    /** Carries local-only columns from the stored row into a merged one. */
    val keepLocal: (merged: T, local: T) -> T = { m, _ -> m },
) {
    fun encode(row: T): JsonObject = SyncJson.encodeToJsonElement(serializer, row).jsonObject
    fun decode(obj: JsonObject): T = SyncJson.decodeFromJsonElement(serializer, obj)
}

class Tables(db: AppDb) {
    val group = Table(
        wire = "group",
        serializer = GroupRow.serializer(),
        writable = setOf("name", "sort_key", "created_at", "deleted_at"),
        id = { it.id }, hlc = { it.fieldHlc }, withHlc = { r, h -> r.copy(fieldHlc = h) },
        get = db.groups()::get, put = db.groups()::upsert, purge = db.groups()::purge,
    )
    val item = Table(
        wire = "item",
        serializer = ItemRow.serializer(),
        // done_by is left out: it must name the signed-in user, which an offline
        // capture doesn't know yet.
        writable = setOf(
            "group_id", "assignee_id", "kind", "text", "description", "url", "priority",
            "geo_lat", "geo_lng", "geo_radius_m", "geo_label", "sort_key", "created_at",
            "updated_at", "done_at", "deleted_at",
        ),
        id = { it.id }, hlc = { it.fieldHlc }, withHlc = { r, h -> r.copy(fieldHlc = h) },
        get = db.items()::get, put = db.items()::upsert, purge = db.items()::purge,
    )
    val subItem = Table(
        wire = "sub_item",
        serializer = SubItemRow.serializer(),
        writable = setOf("item_id", "text", "sort_key", "done_at", "deleted_at"),
        id = { it.id }, hlc = { it.fieldHlc }, withHlc = { r, h -> r.copy(fieldHlc = h) },
        get = db.subItems()::get, put = db.subItems()::upsert, purge = db.subItems()::purge,
    )
    val attachment = Table(
        wire = "attachment",
        serializer = AttachmentRow.serializer(),
        writable = setOf(
            "item_id", "blob_hash", "mime", "size_bytes", "file_name", "width", "height",
            "sort_key", "deleted_at",
        ),
        id = { it.id }, hlc = { it.fieldHlc }, withHlc = { r, h -> r.copy(fieldHlc = h) },
        get = db.attachments()::get, put = db.attachments()::upsert, purge = db.attachments()::purge,
        keepLocal = { m, l -> m.copy(pendingUpload = l.pendingUpload) },
    )

    val reminder = Table(
        wire = "reminder",
        serializer = ReminderRow.serializer(),
        writable = setOf("item_id", "fire_at", "rrule", "snoozed_until", "fired_at", "deleted_at"),
        id = { it.id }, hlc = { it.fieldHlc }, withHlc = { r, h -> r.copy(fieldHlc = h) },
        get = db.reminders()::get, put = db.reminders()::upsert, purge = db.reminders()::purge,
    )

    val byWire: Map<String, Table<*>> = listOf(group, item, subItem, attachment, reminder).associateBy { it.wire }
}
