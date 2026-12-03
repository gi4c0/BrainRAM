package app.brainram.sync

import android.content.Context
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.brainram.BrainRamApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

/**
 * When to sync: shortly after a local write, on launch and foreground, when the
 * server nudges over the WebSocket (foreground only), and from WorkManager when the
 * app is closed or the network comes back.
 */
class SyncScheduler(
    private val context: Context,
    private val engine: SyncEngine,
    private val api: Api,
    private val scope: CoroutineScope,
) : DefaultLifecycleObserver {
    private var pending: Job? = null
    private var socket: WebSocket? = null
    private var foreground = false

    /** Coalesces bursts of writes into one pass. */
    fun requestSoon(delayMs: Long = 800) {
        pending?.cancel()
        pending = scope.launch {
            delay(delayMs)
            if (!engine.sync()) enqueueOnNetwork()
        }
    }

    fun schedulePeriodic() {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "sync-periodic", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).setConstraints(online).build(),
        )
    }

    private fun enqueueOnNetwork() {
        WorkManager.getInstance(context).enqueueUniqueWork(
            "sync-once", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(online).build(),
        )
    }

    override fun onStart(owner: LifecycleOwner) {
        foreground = true
        requestSoon(0)
        connect()
    }

    override fun onStop(owner: LifecycleOwner) {
        foreground = false
        socket?.close(1000, null)
        socket = null
    }

    /** Re-opens the nudge socket (after sign-in or a drop) while in the foreground. */
    fun connect() {
        if (!foreground || socket != null) return
        socket = api.openNudges(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text == "changes") requestSoon(200)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = dropped(webSocket)
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = dropped(webSocket)
        })
    }

    private fun dropped(ws: WebSocket) {
        scope.launch {
            if (socket !== ws) return@launch
            socket = null
            delay(10_000)
            // A dropped socket usually means an expired token or lost network: a
            // sync refreshes the token, then try again.
            engine.sync()
            connect()
        }
    }

    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val engine = (applicationContext as BrainRamApp).graph.sync
        return if (engine.sync()) Result.success() else Result.retry()
    }
}
