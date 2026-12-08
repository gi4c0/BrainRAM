package app.brainram.data

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json

val SyncJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
}

/** A feed card: the item plus what its meta row shows. */
data class ItemCard(
    @Embedded val item: ItemRow,
    val groupName: String?,
    val subTotal: Int,
    val subDone: Int,
    /** Blob to show as the card thumbnail: an image's thumbnail, else the image. */
    val imageHash: String?,
    val fileName: String?,
    /** When the item's next reminder goes off, if it has one waiting. */
    val nextReminderAt: Long?,
)

data class GroupSummary(
    @Embedded val group: GroupRow,
    val activeCount: Int,
    /** When an item was last filed here (the group's creation if none): ranks quick picks. */
    val lastUsedAt: Long,
)

private const val CARD_SELECT = """
    SELECT i.*, g.name AS groupName,
      (SELECT count(*) FROM sub_item s WHERE s.itemId = i.id AND s.deletedAt IS NULL) AS subTotal,
      (SELECT count(*) FROM sub_item s WHERE s.itemId = i.id AND s.deletedAt IS NULL AND s.doneAt IS NOT NULL) AS subDone,
      (SELECT coalesce(a.thumbHash, a.blobHash) FROM attachment a
         WHERE a.itemId = i.id AND a.deletedAt IS NULL AND a.mime LIKE 'image/%'
         ORDER BY a.sortKey LIMIT 1) AS imageHash,
      (SELECT a.fileName FROM attachment a WHERE a.itemId = i.id AND a.deletedAt IS NULL
         ORDER BY a.sortKey LIMIT 1) AS fileName,
      (SELECT min(coalesce(r.snoozedUntil, r.fireAt)) FROM reminder r
         WHERE r.itemId = i.id AND r.deletedAt IS NULL AND r.firedAt IS NULL) AS nextReminderAt
    FROM item i LEFT JOIN item_group g ON g.id = i.groupId
"""
private const val ACTIVE = "i.deletedAt IS NULL AND i.doneAt IS NULL"

@Dao
interface ItemDao {
    @Query("$CARD_SELECT WHERE $ACTIVE ORDER BY i.createdAt DESC")
    fun all(): Flow<List<ItemCard>>

    @Query("$CARD_SELECT WHERE $ACTIVE AND i.groupId IS NULL ORDER BY i.createdAt DESC")
    fun inbox(): Flow<List<ItemCard>>

    @Query("$CARD_SELECT WHERE $ACTIVE AND i.groupId = :groupId ORDER BY i.sortKey, i.id")
    fun inGroup(groupId: String): Flow<List<ItemCard>>

    @Query("$CARD_SELECT WHERE i.deletedAt IS NULL AND i.doneAt IS NOT NULL ORDER BY i.doneAt DESC")
    fun done(): Flow<List<ItemCard>>

    @Query("SELECT count(*) FROM item i WHERE $ACTIVE AND i.groupId IS NULL")
    fun inboxCount(): Flow<Int>

    @Query("SELECT * FROM item WHERE id = :id")
    fun observe(id: String): Flow<ItemRow?>

    @Query("SELECT * FROM item WHERE id = :id")
    suspend fun get(id: String): ItemRow?

    @Query("SELECT min(sortKey) FROM item WHERE groupId IS :groupId")
    suspend fun firstSortKey(groupId: String?): String?

    @Query("SELECT * FROM item WHERE groupId = :groupId AND deletedAt IS NULL")
    suspend fun inGroupNow(groupId: String): List<ItemRow>

    @Upsert
    suspend fun upsert(row: ItemRow)

    @Query("DELETE FROM item WHERE id = :id")
    suspend fun purge(id: String)
}

@Dao
interface GroupDao {
    @Query(
        """SELECT g.*, (SELECT count(*) FROM item i WHERE i.groupId = g.id AND $ACTIVE) AS activeCount,
             coalesce((SELECT max(i.createdAt) FROM item i WHERE i.groupId = g.id AND i.deletedAt IS NULL), g.createdAt) AS lastUsedAt
           FROM item_group g WHERE g.deletedAt IS NULL ORDER BY g.createdAt, g.id"""
    )
    fun live(): Flow<List<GroupSummary>>

    @Query("SELECT * FROM item_group WHERE deletedAt IS NULL")
    suspend fun liveNow(): List<GroupRow>

    @Query("SELECT * FROM item_group WHERE id = :id")
    suspend fun get(id: String): GroupRow?

    @Query("SELECT max(sortKey) FROM item_group")
    suspend fun lastSortKey(): String?

    @Upsert
    suspend fun upsert(row: GroupRow)

    @Query("UPDATE item SET groupId = :to WHERE groupId = :from")
    suspend fun remapItems(from: String, to: String)

    @Query("DELETE FROM item_group WHERE id = :id")
    suspend fun purge(id: String)
}

@Dao
interface SubItemDao {
    @Query("SELECT * FROM sub_item WHERE itemId = :itemId AND deletedAt IS NULL ORDER BY sortKey, id")
    fun forItem(itemId: String): Flow<List<SubItemRow>>

    @Query("SELECT * FROM sub_item WHERE id = :id")
    suspend fun get(id: String): SubItemRow?

    @Query("SELECT max(sortKey) FROM sub_item WHERE itemId = :itemId")
    suspend fun lastSortKey(itemId: String): String?

    @Upsert
    suspend fun upsert(row: SubItemRow)

    @Query("DELETE FROM sub_item WHERE id = :id")
    suspend fun purge(id: String)
}

@Dao
interface AttachmentDao {
    @Query("SELECT * FROM attachment WHERE itemId = :itemId AND deletedAt IS NULL ORDER BY sortKey, id")
    fun forItem(itemId: String): Flow<List<AttachmentRow>>

    @Query("SELECT * FROM attachment WHERE id = :id")
    suspend fun get(id: String): AttachmentRow?

    @Query("SELECT * FROM attachment WHERE pendingUpload = 1")
    suspend fun pendingUploads(): List<AttachmentRow>

    @Query("UPDATE attachment SET pendingUpload = 0 WHERE blobHash = :hash")
    suspend fun markUploaded(hash: String)

    @Upsert
    suspend fun upsert(row: AttachmentRow)

    @Query("DELETE FROM attachment WHERE id = :id")
    suspend fun purge(id: String)
}

@Dao
interface ReminderDao {
    @Query("SELECT * FROM reminder WHERE itemId = :itemId AND deletedAt IS NULL ORDER BY fireAt, id")
    fun forItem(itemId: String): Flow<List<ReminderRow>>

    /**
     * Reminders still to go off for [me] (null = signed out, so every item is mine):
     * on live, open items whose recipient is the assignee, else the creator. An item
     * not yet synced has no creator and is this device's.
     */
    @Query(
        """SELECT r.* FROM reminder r JOIN item i ON i.id = r.itemId
           WHERE r.deletedAt IS NULL AND r.firedAt IS NULL AND $ACTIVE
             AND (:me IS NULL OR coalesce(i.assigneeId, i.creatorId, :me) = :me)
           ORDER BY coalesce(r.snoozedUntil, r.fireAt)"""
    )
    fun pendingFor(me: String?): Flow<List<ReminderRow>>

    @Query("SELECT * FROM reminder WHERE id = :id")
    suspend fun get(id: String): ReminderRow?

    @Upsert
    suspend fun upsert(row: ReminderRow)

    @Query("DELETE FROM reminder WHERE id = :id")
    suspend fun purge(id: String)
}

@Dao
interface OutboxDao {
    @Insert
    suspend fun insert(op: OutboxOp)

    @Query("SELECT * FROM outbox ORDER BY seq LIMIT :limit")
    suspend fun head(limit: Int): List<OutboxOp>

    @Query("DELETE FROM outbox WHERE seq IN (:seqs)")
    suspend fun delete(seqs: List<Long>)

    @Query("SELECT count(*) FROM outbox")
    fun size(): Flow<Int>
}

class Converters {
    @TypeConverter
    fun hlcToText(m: Map<String, String>): String = SyncJson.encodeToString(m)

    @TypeConverter
    fun textToHlc(s: String): Map<String, String> = SyncJson.decodeFromString(s)
}

@Database(
    entities = [GroupRow::class, ItemRow::class, SubItemRow::class, AttachmentRow::class, ReminderRow::class, OutboxOp::class],
    version = 2,
    autoMigrations = [AutoMigration(from = 1, to = 2)],
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class AppDb : RoomDatabase() {
    abstract fun items(): ItemDao
    abstract fun groups(): GroupDao
    abstract fun subItems(): SubItemDao
    abstract fun attachments(): AttachmentDao
    abstract fun reminders(): ReminderDao
    abstract fun outbox(): OutboxDao

    companion object {
        fun open(context: Context): AppDb =
            Room.databaseBuilder(context, AppDb::class.java, "brainram.db").build()
    }
}
