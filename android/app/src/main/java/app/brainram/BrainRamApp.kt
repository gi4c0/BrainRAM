package app.brainram

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.ProcessLifecycleOwner
import app.brainram.data.AppDb
import app.brainram.data.BlobStore
import app.brainram.data.Repository
import app.brainram.data.Tables
import app.brainram.reminders.Reminders
import app.brainram.sync.Api
import app.brainram.sync.HlcClock
import app.brainram.sync.Session
import app.brainram.sync.SyncEngine
import app.brainram.sync.SyncScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext

/** The app's object graph, built once per process. */
class Graph(context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val prefs = context.getSharedPreferences("brainram", Context.MODE_PRIVATE)
    val db = AppDb.open(context)
    val tables = Tables(db)
    val clock = HlcClock(
        lastWall = prefs.getLong("hlc_wall", 0),
        counter = prefs.getInt("hlc_counter", 0),
        persist = { w, c -> prefs.edit { putLong("hlc_wall", w); putInt("hlc_counter", c) } },
    )
    val blobs = BlobStore(context.filesDir, context.contentResolver)
    val session = Session(prefs)
    val api = Api(session)
    val sync = SyncEngine(db, tables, api, session, clock, blobs)
    val scheduler = SyncScheduler(context, sync, api, scope)
    val repo = Repository(db, tables, clock, blobs, onWrite = { scheduler.requestSoon() })
    val reminders = Reminders(context, db, repo, session, scope)

    /** Signs out and wipes local data, so another account never inherits it. */
    suspend fun signOutAndWipe(context: Context) {
        runCatching { api.logout() }
        session.signOut()
        withContext(Dispatchers.IO) {
            db.clearAllTables()
            context.filesDir.resolve("blobs").deleteRecursively()
        }
        reminders.clearNotifications()
    }
}

class BrainRamApp : Application() {
    lateinit var graph: Graph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = Graph(this)
        ProcessLifecycleOwner.get().lifecycle.addObserver(graph.scheduler)
        graph.scheduler.schedulePeriodic()
        graph.reminders.start()
    }
}

val Context.graph: Graph get() = (applicationContext as BrainRamApp).graph
