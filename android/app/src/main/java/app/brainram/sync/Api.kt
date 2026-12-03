package app.brainram.sync

import app.brainram.data.SyncJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit

@Serializable
data class Tokens(
    @SerialName("access_token") val accessToken: String,
    @SerialName("refresh_token") val refreshToken: String,
    @SerialName("user_id") val userId: String,
    @SerialName("device_id") val deviceId: String,
)

@Serializable
data class Device(
    val id: String,
    val name: String,
    @SerialName("last_seen_at") val lastSeenAt: String? = null,
    val current: Boolean = false,
)

@Serializable
data class PushOp(
    @SerialName("op_id") val opId: String,
    val entity: String,
    val id: String,
    val fields: JsonObject,
)

@Serializable
data class Rejected(@SerialName("op_id") val opId: String, val reason: String)

@Serializable
data class PushResult(val accepted: List<String>, val rejected: List<Rejected>)

@Serializable
data class Change(
    val entity: String,
    val id: String,
    val data: JsonObject? = null,
    val revoked: Boolean = false,
)

@Serializable
data class PullResult(val changes: List<Change>, val cursor: Long, @SerialName("has_more") val hasMore: Boolean)

@Serializable
private data class ApiError(val error: String = "", val message: String = "")

class ApiException(val status: Int, val code: String, message: String) : Exception(message)

/** The BrainRAM server API (backend/README.md). Refreshes the access token on 401. */
class Api(private val session: Session) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()
    private val refreshLock = Mutex()
    private val json = "application/json".toMediaType()

    // ---- auth (no session yet)

    suspend fun register(server: String, email: String, password: String, name: String, device: String): Tokens =
        post(server, "/auth/register", mapOf("email" to email, "password" to password, "display_name" to name, "device_name" to device))

    suspend fun login(server: String, email: String, password: String, device: String): Tokens =
        post(server, "/auth/login", mapOf("email" to email, "password" to password, "device_name" to device))

    private suspend inline fun <reified T> post(server: String, path: String, body: Map<String, String>): T {
        val req = Request.Builder().url(server.trimEnd('/') + path)
            .post(SyncJson.encodeToString(body).toRequestBody(json)).build()
        return withContext(Dispatchers.IO) { http.newCall(req).execute().use { SyncJson.decodeFromString(read(it)) } }
    }

    // ---- signed in

    suspend fun logout() { authed { it.url("/auth/logout").post(ByteArray(0).toRequestBody()) }.close() }

    suspend fun devices(): List<Device> = authedJson { it.url("/devices") }

    suspend fun revokeDevice(id: String) { authed { it.url("/devices/$id").delete() }.close() }

    suspend fun push(ops: List<PushOp>): PushResult = authedJson {
        it.url("/sync/push").post(SyncJson.encodeToString(mapOf("ops" to ops)).toRequestBody(json))
    }

    suspend fun pull(cursor: Long): PullResult = authedJson { it.url("/sync/pull?cursor=$cursor&limit=1000") }

    suspend fun putBlob(hash: String, file: File, mime: String) {
        authed { it.url("/blobs/$hash").put(file.asRequestBody(mime.toMediaType())) }.close()
    }

    /** Streams a blob into [sink]; the response is closed afterwards. */
    suspend fun <R> getBlob(hash: String, sink: (InputStream) -> R): R =
        authed { it.url("/blobs/$hash") }.use { r -> sink(r.body.byteStream()) }

    /** Opens the change-nudge socket; null when signed out. */
    fun openNudges(listener: WebSocketListener): WebSocket? {
        val account = session.account.value ?: return null
        val token = session.accessToken ?: return null
        val url = account.serverUrl.trimEnd('/').replaceFirst(Regex("^http"), "ws") + "/sync/ws"
        val req = Request.Builder().url(url)
            .header("Authorization", "Bearer $token")
            .header(PROTOCOL_HEADER, PROTOCOL)
            .build()
        return http.newWebSocket(req, listener)
    }

    private suspend inline fun <reified T> authedJson(noinline build: (Builder) -> Request.Builder): T {
        val body = authed(build).use { read(it) }
        return SyncJson.decodeFromString(body)
    }

    class Builder(private val base: String) {
        val request = Request.Builder()
        fun url(path: String): Request.Builder = request.url(base + path)
    }

    /** Runs a request with the access token, refreshing once on 401. Throws on non-2xx. */
    suspend fun authed(build: (Builder) -> Request.Builder): Response = withContext(Dispatchers.IO) {
        val account = session.account.value ?: throw ApiException(401, "signed_out", "Not signed in")
        val base = account.serverUrl.trimEnd('/')
        fun call(token: String?): Response {
            val req = build(Builder(base))
                .header("Authorization", "Bearer ${token.orEmpty()}")
                .header(PROTOCOL_HEADER, PROTOCOL)
                .build()
            return http.newCall(req).execute()
        }
        val used = session.accessToken
        var res = call(used)
        if (res.code == 401) {
            res.close()
            res = call(refresh(base, used))
        }
        if (!res.isSuccessful) res.use { read(it) }
        res
    }

    private suspend fun refresh(base: String, stale: String?): String = refreshLock.withLock {
        // Another caller may have refreshed while we waited.
        session.accessToken?.takeIf { it != stale }?.let { return it }
        val token = session.refreshToken ?: throw ApiException(401, "signed_out", "Not signed in")
        val req = Request.Builder().url("$base/auth/refresh")
            .post(SyncJson.encodeToString(mapOf("refresh_token" to token)).toRequestBody(json)).build()
        val tokens = try {
            http.newCall(req).execute().use { SyncJson.decodeFromString<Tokens>(read(it)) }
        } catch (e: ApiException) {
            if (e.status == 401) session.signOut()
            throw e
        }
        session.updateTokens(tokens)
        tokens.accessToken
    }

    private fun read(r: Response): String {
        val body = r.body.string()
        if (!r.isSuccessful) {
            val err = runCatching { SyncJson.decodeFromString<ApiError>(body) }.getOrNull()
            throw ApiException(r.code, err?.error ?: "http_${r.code}", err?.message?.ifEmpty { null } ?: "HTTP ${r.code}")
        }
        return body
    }

    companion object {
        const val PROTOCOL_HEADER = "X-BrainRAM-Protocol"
        const val PROTOCOL = "1"
    }
}

private fun ByteArray.toRequestBody(): RequestBody = toRequestBody(null)
