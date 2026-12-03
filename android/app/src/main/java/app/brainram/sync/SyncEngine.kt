package app.brainram.sync

import androidx.room.withTransaction
import app.brainram.data.AppDb
import app.brainram.data.BlobStore
import app.brainram.data.OutboxOp
import app.brainram.data.SyncJson
import app.brainram.data.Table
import app.brainram.data.Tables
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

sealed interface SyncStatus {
    data object Idle : SyncStatus
    data object Running : SyncStatus
    data class Done(val at: Long) : SyncStatus
    data class Failed(val message: String) : SyncStatus
}

/**
 * One sync pass: push the outbox, upload pending blobs, then pull every change
 * since the cursor and merge it field by field (newer HLC wins).
 */
class SyncEngine(
    private val db: AppDb,
    private val tables: Tables,
    private val api: Api,
    private val session: Session,
    private val clock: HlcClock,
    private val blobs: BlobStore,
) {
    private val lock = Mutex()
    private val _status = MutableStateFlow<SyncStatus>(SyncStatus.Idle)
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    /** Returns false when the pass failed and should be retried later. */
    suspend fun sync(): Boolean = lock.withLock {
        val account = session.account.value ?: return true
        _status.value = SyncStatus.Running
        try {
            withContext(Dispatchers.IO) {
                push(account.deviceId)
                uploadBlobs()
                pull()
            }
            _status.value = SyncStatus.Done(System.currentTimeMillis())
            true
        } catch (e: Exception) {
            _status.value = SyncStatus.Failed(e.message ?: e.javaClass.simpleName)
            false
        }
    }

    private suspend fun push(deviceId: String) {
        while (true) {
            val batch = db.outbox().head(PUSH_BATCH)
            if (batch.isEmpty()) return
            val ops = batch.map { op ->
                // Stamps were made under the local node id; the server wants this device's.
                val fields = JsonObject(SyncJson.parseToJsonElement(op.fields).jsonObject.mapValues { (_, f) ->
                    val o = f.jsonObject
                    JsonObject(o + ("hlc" to JsonPrimitive(HlcClock.withNode(o.getValue("hlc").jsonPrimitive.content, deviceId))))
                })
                PushOp(op.opId, op.entity, op.entityId, fields)
            }
            val result = api.push(ops)
            val rejected = result.rejected.associateBy { it.opId }
            db.withTransaction {
                for (op in batch) if (op.opId in rejected) revert(op)
                db.outbox().delete(batch.filter { it.opId in rejected || it.opId in result.accepted }.map { it.seq })
            }
            // The server has the truth for reverted rows: re-read everything.
            if (rejected.isNotEmpty()) session.cursor = 0
            if (batch.size < PUSH_BATCH) return
        }
    }

    /** Forgets a rejected op's stamps, so the server's values win on the next pull. */
    private suspend fun revert(op: OutboxOp) {
        val table = tables.byWire[op.entity] ?: return
        revertIn(table, op)
    }

    private suspend fun <T : Any> revertIn(table: Table<T>, op: OutboxOp) {
        val row = table.get(op.entityId) ?: return
        val fields = SyncJson.parseToJsonElement(op.fields).jsonObject
        val hlc = table.hlc(row).toMutableMap()
        for ((name, f) in fields) {
            if (hlc[name] == f.jsonObject["hlc"]?.jsonPrimitive?.content) hlc.remove(name)
        }
        table.put(table.withHlc(row, hlc))
    }

    private suspend fun uploadBlobs() {
        for (a in db.attachments().pendingUploads()) {
            val file = blobs.file(a.blobHash)
            if (file == null || a.deletedAt != null) {
                db.attachments().markUploaded(a.blobHash)
                continue
            }
            try {
                api.putBlob(a.blobHash, file, a.mime)
            } catch (e: ApiException) {
                // Not visible to us any more (or never accepted): nothing to upload.
                if (e.status != 403 && e.status != 404) throw e
            }
            db.attachments().markUploaded(a.blobHash)
        }
    }

    private suspend fun pull() {
        while (true) {
            val page = api.pull(session.cursor)
            db.withTransaction { for (c in page.changes) apply(c) }
            session.cursor = page.cursor
            if (!page.hasMore) return
        }
    }

    private suspend fun apply(c: Change) {
        val table = tables.byWire[c.entity] ?: return // e.g. reminders: not in this client yet
        if (c.revoked || c.data == null) {
            table.purge(c.id)
            return
        }
        merge(table, c.data)
        if (c.entity == "group") {
            val into = (c.data["merged_into"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (into != null) db.groups().remapItems(c.id, into)
        }
    }

    private suspend fun <T : Any> merge(table: Table<T>, remote: JsonObject) {
        val remoteHlc = (remote["field_hlc"] as? JsonObject).orEmpty()
            .mapValues { it.value.jsonPrimitive.content }
        remoteHlc.values.forEach(clock::observe)
        val id = remote.getValue("id").jsonPrimitive.content
        val local = table.get(id)
        val merged = if (local == null) {
            table.decode(remote)
        } else {
            val fields = table.encode(local).toMutableMap<String, JsonElement>()
            val hlc = table.hlc(local).toMutableMap()
            for ((k, v) in remote) {
                if (k == "field_hlc") continue
                val rh = remoteHlc[k]
                when {
                    // Server-set columns (owner_id, creator_id, merged_into) carry no stamp.
                    rh == null -> if (k !in table.writable && k in fields) fields[k] = v
                    rh > (hlc[k] ?: "") -> { fields[k] = v; hlc[k] = rh }
                }
            }
            fields["field_hlc"] = JsonObject(hlc.mapValues { JsonPrimitive(it.value) })
            table.keepLocal(table.decode(JsonObject(fields)), local)
        }
        table.put(merged)
    }

    /** Downloads a blob this device doesn't have yet; null if it can't be fetched now. */
    suspend fun fetchBlob(hash: String): File? {
        blobs.file(hash)?.let { return it }
        if (session.account.value == null) return null
        return withContext(Dispatchers.IO) {
            runCatching { api.getBlob(hash) { blobs.save(hash, it) } }.getOrNull()
        }
    }

    companion object {
        const val PUSH_BATCH = 500
    }
}
