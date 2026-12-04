package app.brainram.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/*
 * Synced rows mirror the server tables (backend/migrations/0001_init.sql). Each is
 * @Serializable with the server's snake_case names, so the sync codec turns a row
 * into wire fields and back without per-entity mapping code. No foreign keys:
 * pulls may deliver a child before its parent.
 */

@Serializable
@Entity(tableName = "item_group")
data class GroupRow(
    @PrimaryKey val id: String,
    val name: String,
    @SerialName("sort_key") val sortKey: String,
    @SerialName("created_at") @Serializable(Rfc3339::class) val createdAt: Long,
    @SerialName("deleted_at") @Serializable(Rfc3339::class) val deletedAt: Long? = null,
    @SerialName("owner_id") val ownerId: String? = null,
    @SerialName("merged_into") val mergedInto: String? = null,
    @SerialName("field_hlc") val fieldHlc: Map<String, String> = emptyMap(),
)

@Serializable
@Entity(
    tableName = "item",
    indices = [Index("groupId"), Index("createdAt"), Index("doneAt")],
)
data class ItemRow(
    @PrimaryKey val id: String,
    @SerialName("group_id") val groupId: String? = null,
    @SerialName("creator_id") val creatorId: String? = null,
    @SerialName("assignee_id") val assigneeId: String? = null,
    val kind: String = "text",
    val text: String = "",
    val description: String = "",
    val url: String? = null,
    @SerialName("link_meta") @Serializable(JsonText::class) val linkMeta: String? = null,
    val priority: Int = 0,
    @SerialName("geo_lat") val geoLat: Double? = null,
    @SerialName("geo_lng") val geoLng: Double? = null,
    @SerialName("geo_radius_m") val geoRadiusM: Int? = null,
    @SerialName("geo_label") val geoLabel: String? = null,
    @SerialName("sort_key") val sortKey: String,
    @SerialName("created_at") @Serializable(Rfc3339::class) val createdAt: Long,
    @SerialName("updated_at") @Serializable(Rfc3339::class) val updatedAt: Long,
    @SerialName("done_at") @Serializable(Rfc3339::class) val doneAt: Long? = null,
    @SerialName("done_by") val doneBy: String? = null,
    @SerialName("deleted_at") @Serializable(Rfc3339::class) val deletedAt: Long? = null,
    @SerialName("field_hlc") val fieldHlc: Map<String, String> = emptyMap(),
)

@Serializable
@Entity(tableName = "sub_item", indices = [Index("itemId")])
data class SubItemRow(
    @PrimaryKey val id: String,
    @SerialName("item_id") val itemId: String,
    val text: String,
    @SerialName("sort_key") val sortKey: String,
    @SerialName("done_at") @Serializable(Rfc3339::class) val doneAt: Long? = null,
    @SerialName("deleted_at") @Serializable(Rfc3339::class) val deletedAt: Long? = null,
    @SerialName("field_hlc") val fieldHlc: Map<String, String> = emptyMap(),
)

@Serializable
@Entity(tableName = "attachment", indices = [Index("itemId")])
data class AttachmentRow(
    @PrimaryKey val id: String,
    @SerialName("item_id") val itemId: String,
    @SerialName("blob_hash") val blobHash: String,
    val mime: String,
    @SerialName("size_bytes") val sizeBytes: Long,
    @SerialName("file_name") val fileName: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    @SerialName("thumb_hash") val thumbHash: String? = null,
    @SerialName("sort_key") val sortKey: String,
    @SerialName("deleted_at") @Serializable(Rfc3339::class) val deletedAt: Long? = null,
    @SerialName("field_hlc") val fieldHlc: Map<String, String> = emptyMap(),
    /** Local only: the blob still has to be uploaded from this device. */
    @Transient val pendingUpload: Boolean = false,
)

@Serializable
@Entity(tableName = "reminder", indices = [Index("itemId")])
data class ReminderRow(
    @PrimaryKey val id: String,
    @SerialName("item_id") val itemId: String,
    @SerialName("fire_at") @Serializable(Rfc3339::class) val fireAt: Long,
    val rrule: String? = null,
    @SerialName("snoozed_until") @Serializable(Rfc3339::class) val snoozedUntil: Long? = null,
    @SerialName("fired_at") @Serializable(Rfc3339::class) val firedAt: Long? = null,
    @SerialName("deleted_at") @Serializable(Rfc3339::class) val deletedAt: Long? = null,
    @SerialName("field_hlc") val fieldHlc: Map<String, String> = emptyMap(),
) {
    /** When it goes off next: the snooze, else the set time. */
    val dueAt: Long get() = snoozedUntil ?: fireAt
}

/** A local write waiting to be pushed, in write order. */
@Entity(tableName = "outbox")
data class OutboxOp(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    val opId: String,
    val entity: String,
    val entityId: String,
    /** JSON object of field name to {value, hlc}. */
    val fields: String,
)

/** Epoch millis locally, RFC 3339 on the wire (the server sends `+00:00` offsets). */
object Rfc3339 : KSerializer<Long> {
    private val FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'")
    override val descriptor = PrimitiveSerialDescriptor("Rfc3339", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: Long) =
        encoder.encodeString(format(value))
    override fun deserialize(decoder: Decoder): Long = parse(decoder.decodeString())

    fun format(ms: Long): String = FORMAT.format(Instant.ofEpochMilli(ms).atOffset(ZoneOffset.UTC))
    fun parse(s: String): Long = OffsetDateTime.parse(s).toInstant().toEpochMilli()
}

/** A JSON object kept as its text in SQLite (link_meta). */
object JsonText : KSerializer<String> {
    override val descriptor = PrimitiveSerialDescriptor("JsonText", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: String) {
        (encoder as JsonEncoder).encodeJsonElement(SyncJson.parseToJsonElement(value))
    }
    override fun deserialize(decoder: Decoder): String {
        val el: JsonElement = (decoder as JsonDecoder).decodeJsonElement()
        return if (el is JsonNull) "null" else el.toString()
    }
}
