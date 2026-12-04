package app.brainram.sync

import app.brainram.data.GroupRow
import app.brainram.data.ItemRow
import app.brainram.data.ReminderRow
import app.brainram.data.SubItemRow
import app.brainram.data.SyncJson
import app.brainram.data.uuid7
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Round-trips rows through a real server: the client codec's names, timestamps and
 * nullable fields must be what the server accepts and returns. Runs only with
 * BRAINRAM_TEST_SERVER set (e.g. http://127.0.0.1:8080, registration open).
 */
class WireContractTest {
    private val server = System.getenv("BRAINRAM_TEST_SERVER")
    private val http = OkHttpClient()
    private val json = "application/json".toMediaType()

    private fun call(path: String, body: String?, token: String? = null): JsonObject {
        val b = Request.Builder().url(server + path).header(Api.PROTOCOL_HEADER, Api.PROTOCOL)
        if (token != null) b.header("Authorization", "Bearer $token")
        if (body != null) b.post(body.toRequestBody(json))
        http.newCall(b.build()).execute().use { r ->
            val text = r.body.string()
            assertTrue("$path -> ${r.code} $text", r.isSuccessful)
            return SyncJson.parseToJsonElement(text).jsonObject
        }
    }

    private fun <T> fields(ser: KSerializer<T>, row: T, names: Set<String>, hlc: String) = buildJsonObject {
        val o = SyncJson.encodeToJsonElement(ser, row).jsonObject
        for (n in names) put(n, JsonObject(mapOf("value" to o.getValue(n), "hlc" to JsonPrimitive(hlc))))
    }

    @Test
    fun pushThenPullRoundTrips() {
        assumeTrue("set BRAINRAM_TEST_SERVER to run", server != null)
        val email = "wire-${uuid7()}@example.test"
        val tokens = SyncJson.decodeFromJsonElement(
            Tokens.serializer(),
            call("/auth/register", """{"email":"$email","password":"correct horse battery","display_name":"T","device_name":"jvm"}""", null),
        )
        val clock = HlcClock()
        fun hlc() = HlcClock.withNode(clock.tick(), tokens.deviceId)
        val now = System.currentTimeMillis()

        val group = GroupRow(uuid7(), "Films", "V", now)
        val item = ItemRow(
            id = uuid7(), groupId = group.id, kind = "link", text = "Dune Part Two",
            url = "http://127.0.0.1:1/never", priority = 2, sortKey = "V", createdAt = now, updatedAt = now,
        )
        val sub = SubItemRow(uuid7(), item.id, "popcorn", "V", doneAt = now)
        val reminder = ReminderRow(uuid7(), item.id, fireAt = now + 3_600_000, snoozedUntil = now + 7_200_000)
        val writable = mapOf(
            "group" to setOf("name", "sort_key", "created_at", "deleted_at"),
            "item" to setOf("group_id", "kind", "text", "description", "url", "priority", "sort_key", "created_at", "updated_at", "done_at", "deleted_at", "geo_lat"),
            "sub_item" to setOf("item_id", "text", "sort_key", "done_at", "deleted_at"),
            "reminder" to setOf("item_id", "fire_at", "rrule", "snoozed_until", "fired_at", "deleted_at"),
        )
        val ops = listOf(
            PushOp(uuid7(), "group", group.id, fields(GroupRow.serializer(), group, writable.getValue("group"), hlc())),
            PushOp(uuid7(), "item", item.id, fields(ItemRow.serializer(), item, writable.getValue("item"), hlc())),
            PushOp(uuid7(), "sub_item", sub.id, fields(SubItemRow.serializer(), sub, writable.getValue("sub_item"), hlc())),
            PushOp(uuid7(), "reminder", reminder.id, fields(ReminderRow.serializer(), reminder, writable.getValue("reminder"), hlc())),
        )
        val pushed = call("/sync/push", SyncJson.encodeToString(mapOf("ops" to ops)), tokens.accessToken)
        assertEquals(pushed.toString(), 4, pushed.getValue("accepted").jsonArray.size)

        val pulled = call("/sync/pull?cursor=0", null, tokens.accessToken).getValue("changes").jsonArray
        val byId = pulled.associateBy { it.jsonObject.getValue("id").jsonPrimitive.content }
        fun data(id: String) = byId.getValue(id).jsonObject.getValue("data").jsonObject

        val g2 = SyncJson.decodeFromJsonElement(GroupRow.serializer(), data(group.id))
        assertEquals(group.copy(ownerId = tokens.userId, fieldHlc = g2.fieldHlc), g2)
        val i2 = SyncJson.decodeFromJsonElement(ItemRow.serializer(), data(item.id))
        // The server fills link_meta itself shortly after a url is set.
        assertEquals(item.copy(creatorId = tokens.userId, linkMeta = i2.linkMeta, fieldHlc = i2.fieldHlc), i2)
        i2.linkMeta?.let { assertTrue(it, SyncJson.parseToJsonElement(it) is JsonObject) }
        assertTrue(i2.fieldHlc.getValue("text").endsWith(tokens.deviceId))
        val s2 = SyncJson.decodeFromJsonElement(SubItemRow.serializer(), data(sub.id))
        assertEquals(sub.copy(fieldHlc = s2.fieldHlc), s2)
        val r2 = SyncJson.decodeFromJsonElement(ReminderRow.serializer(), data(reminder.id))
        assertEquals(reminder.copy(fieldHlc = r2.fieldHlc), r2)
    }
}
