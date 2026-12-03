package app.brainram.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.brainram.sync.Account
import app.brainram.sync.Device
import app.brainram.sync.SyncStatus
import kotlinx.coroutines.launch

/** Sign in to a self-hosted server, see sync state, manage devices, sign out. */
@Composable
fun SettingsScreen(vm: AppViewModel, modifier: Modifier) {
    val account by vm.graph.session.account.collectAsState()
    Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        val a = account
        if (a == null) SignIn(vm) else Account(vm, a)
    }
}

@Composable
private fun SignIn(vm: AppViewModel) {
    val g = vm.graph
    val scope = rememberCoroutineScope()
    var server by remember { mutableStateOf(g.session.lastServerUrl.ifEmpty { "https://" }) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var register by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    Text("Sync", style = Br.title)
    Text(
        "Everything works offline on this device. Sign in to your BrainRAM server to sync across devices. What you've captured so far is uploaded after sign-in.",
        style = Br.bodySm,
    )
    OutlinedTextField(server, { server = it.trim() }, label = { Text("Server URL") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
    OutlinedTextField(email, { email = it.trim() }, label = { Text("Email") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email))
    OutlinedTextField(password, { password = it }, label = { Text("Password") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
    if (register) {
        OutlinedTextField(name, { name = it }, label = { Text("Your name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    }
    error?.let { Text(it, style = Br.bodySm.copy(color = Br.danger)) }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Button(
            enabled = !busy && server.startsWith("http") && email.isNotBlank() && password.isNotEmpty() && (!register || name.isNotBlank()),
            onClick = {
                busy = true; error = null
                scope.launch {
                    try {
                        val url = server.trimEnd('/')
                        val device = "${Build.MANUFACTURER} ${Build.MODEL}"
                        val tokens = if (register) g.api.register(url, email, password, name.trim(), device)
                        else g.api.login(url, email, password, device)
                        g.session.signIn(url, email, tokens)
                        g.scheduler.requestSoon(0)
                        g.scheduler.connect()
                    } catch (e: Exception) {
                        error = e.message ?: "Couldn't reach the server"
                    } finally {
                        busy = false
                    }
                }
            },
        ) { Text(if (register) "Create account" else "Sign in") }
        TextButton(onClick = { register = !register; error = null }) {
            Text(if (register) "I have an account" else "Create an account")
        }
    }
}

@Composable
private fun Account(vm: AppViewModel, a: Account) {
    val g = vm.graph
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by g.sync.status.collectAsState()
    val pending by remember { g.db.outbox().size() }.collectAsState(0)
    var devices by remember { mutableStateOf<List<Device>>(emptyList()) }
    var confirmSignOut by remember { mutableStateOf(false) }
    suspend fun loadDevices() { devices = runCatching { g.api.devices() }.getOrDefault(devices) }
    LaunchedEffect(a) { loadDevices() }

    Text("Sync", style = Br.title)
    Card {
        Text(a.email, style = Br.headline)
        Text(a.serverUrl, style = Br.bodySm)
        val line = when (val s = status) {
            SyncStatus.Idle -> "Not synced yet"
            SyncStatus.Running -> "Syncing…"
            is SyncStatus.Done -> "Synced ${relativeTime(s.at)}"
            is SyncStatus.Failed -> "Sync failed: ${s.message}"
        }
        Text(line + if (pending > 0) " · $pending changes waiting" else "", style = Br.meta.copy(color = if (status is SyncStatus.Failed) Br.danger else Br.inkMuted))
        OutlinedButton(onClick = { scope.launch { g.sync.sync() } }) { Text("Sync now") }
    }

    Text("DEVICES", style = Br.meta.copy(color = Br.inkFaint))
    for (d in devices) {
        Card {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(d.name + if (d.current) " · this device" else "", style = Br.body)
                    d.lastSeenAt?.let { runCatching { app.brainram.data.Rfc3339.parse(it) }.getOrNull() }
                        ?.let { Text("Last seen ${relativeTime(it)}", style = Br.meta) }
                }
                if (!d.current) TextButton(onClick = {
                    scope.launch { runCatching { g.api.revokeDevice(d.id) }; loadDevices() }
                }) { Text("Revoke", color = Br.danger) }
            }
        }
    }

    OutlinedButton(onClick = { confirmSignOut = true }) { Text("Sign out", color = Br.danger) }

    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            title = { Text("Sign out?") },
            text = {
                Text(
                    "This removes all items and files from this device. They stay on the server." +
                        if (pending > 0) " $pending changes haven't synced yet and will be lost." else ""
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmSignOut = false
                    scope.launch { g.signOutAndWipe(context); vm.open(View.All) }
                }) { Text("Sign out", color = Br.danger) }
            },
            dismissButton = { TextButton(onClick = { confirmSignOut = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(Br.surface1).border(1.dp, Br.line, shape).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) { content() }
}
