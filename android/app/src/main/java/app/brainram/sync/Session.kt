package app.brainram.sync

import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class Account(
    val serverUrl: String,
    val userId: String,
    val deviceId: String,
    val email: String,
)

/** Signed-in account, tokens and sync cursor, in app-private preferences. */
class Session(private val prefs: SharedPreferences) {
    private val _account = MutableStateFlow(load())
    val account: StateFlow<Account?> = _account.asStateFlow()

    val accessToken: String? get() = prefs.getString("access", null)
    val refreshToken: String? get() = prefs.getString("refresh", null)

    var cursor: Long
        get() = prefs.getLong("cursor", 0)
        set(v) = prefs.edit { putLong("cursor", v) }

    var lastServerUrl: String
        get() = prefs.getString("last_server", "") ?: ""
        set(v) = prefs.edit { putString("last_server", v) }

    fun signIn(serverUrl: String, email: String, t: Tokens) {
        prefs.edit {
            putString("server", serverUrl)
            putString("email", email)
            putString("user", t.userId)
            putString("device", t.deviceId)
            putString("last_server", serverUrl)
            putTokens(t)
        }
        _account.value = load()
    }

    fun updateTokens(t: Tokens) = prefs.edit { putTokens(t) }

    fun signOut() {
        prefs.edit {
            listOf("server", "email", "user", "device", "access", "refresh", "cursor").forEach(::remove)
        }
        _account.value = null
    }

    private fun SharedPreferences.Editor.putTokens(t: Tokens) {
        putString("access", t.accessToken)
        putString("refresh", t.refreshToken)
    }

    private fun load(): Account? {
        val server = prefs.getString("server", null) ?: return null
        return Account(
            serverUrl = server,
            userId = prefs.getString("user", null) ?: return null,
            deviceId = prefs.getString("device", null) ?: return null,
            email = prefs.getString("email", "") ?: "",
        )
    }
}
