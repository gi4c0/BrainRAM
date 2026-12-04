package app.brainram.reminders

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.brainram.R
import app.brainram.data.AppDb
import app.brainram.data.ReminderRow
import app.brainram.data.ReminderTimes
import app.brainram.data.Repository
import app.brainram.graph
import app.brainram.sync.Session
import app.brainram.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.time.ZonedDateTime

/**
 * Fires reminders on this device, offline included. One alarm is kept set for the
 * earliest reminder whose recipient is the signed-in user; when it goes off, every
 * reminder now due is shown as a notification and marked fired, which syncs so the
 * user's other devices stay quiet. Reassigning an item moves its reminders with it.
 */
class Reminders(
    private val context: Context,
    private val db: AppDb,
    private val repo: Repository,
    private val session: Session,
    private val scope: CoroutineScope,
) {
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private val notifications = NotificationManagerCompat.from(context)

    private fun me() = session.account.value?.userId
    private suspend fun pending() = db.reminders().pendingFor(me()).first()

    /** Keeps the alarm on the next due reminder for as long as the process lives. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun start() {
        createChannel()
        scope.launch {
            session.account.map { it?.userId }.distinctUntilChanged()
                .flatMapLatest { db.reminders().pendingFor(it) }
                .map { list -> list.minOfOrNull { it.dueAt } }
                .distinctUntilChanged()
                .collect(::setAlarm)
        }
    }

    private fun setAlarm(at: Long?) {
        val pi = PendingIntent.getBroadcast(
            context, 0, Intent(context, ReminderReceiver::class.java).setAction(ACTION_FIRE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        if (at == null) return alarms.cancel(pi)
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()
        if (exact) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
    }

    /** Re-sets the alarm from the database, after a reboot or an app update cleared it. */
    suspend fun reschedule() = setAlarm(pending().minOfOrNull { it.dueAt })

    /** Shows every reminder that is due and marks it fired. */
    suspend fun fireDue(now: Long = System.currentTimeMillis()) {
        for (r in pending().filter { it.dueAt <= now + SLACK_MS }) {
            notify(r)
            repo.markReminderFired(r.id)
        }
    }

    suspend fun done(reminderId: String, itemId: String) {
        notifications.cancel(notificationId(reminderId))
        repo.setDone(itemId, true)
    }

    suspend fun snooze(reminderId: String, until: Long) {
        notifications.cancel(notificationId(reminderId))
        repo.snoozeReminder(reminderId, until)
    }

    fun clearNotifications() = notifications.cancelAll()

    private suspend fun notify(r: ReminderRow) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        ) return
        val item = db.items().get(r.itemId) ?: return
        val id = notificationId(r.id)
        val open = PendingIntent.getActivity(
            context, id,
            Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_ITEM, r.itemId)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(item.text.ifBlank { "Reminder" })
            .apply { item.description.takeIf { it.isNotBlank() }?.let(::setContentText) }
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setWhen(r.dueAt)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setContentIntent(open)
            .addAction(0, "Done", action(ACTION_DONE, r, id))
            .addAction(0, "In 1 hour", action(ACTION_SNOOZE_HOUR, r, id))
            .addAction(0, "Tomorrow", action(ACTION_SNOOZE_TOMORROW, r, id))
            .build()
        @Suppress("MissingPermission") // checked above
        notifications.notify(id, n)
    }

    private fun action(action: String, r: ReminderRow, id: Int) = PendingIntent.getBroadcast(
        context, id,
        Intent(context, ReminderReceiver::class.java).setAction(action)
            .putExtra(EXTRA_REMINDER, r.id).putExtra(EXTRA_ITEM, r.itemId),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun createChannel() {
        // A plain notification: sound and status bar, no pop-up over the screen.
        val channel = NotificationChannel(CHANNEL, "Reminders", NotificationManager.IMPORTANCE_DEFAULT)
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL = "reminders"
        const val ACTION_FIRE = "app.brainram.reminder.FIRE"
        const val ACTION_DONE = "app.brainram.reminder.DONE"
        const val ACTION_SNOOZE_HOUR = "app.brainram.reminder.SNOOZE_HOUR"
        const val ACTION_SNOOZE_TOMORROW = "app.brainram.reminder.SNOOZE_TOMORROW"
        const val EXTRA_REMINDER = "reminder"
        const val EXTRA_ITEM = "item"
        /** An alarm may be delivered a little early; treat that as on time. */
        private const val SLACK_MS = 5_000L

        fun notificationId(reminderId: String) = reminderId.hashCode()
    }
}

/** Alarm, notification actions, and the broadcasts after which alarms must be set again. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val reminders = context.graph.reminders
        val reminderId = intent.getStringExtra(Reminders.EXTRA_REMINDER)
        val itemId = intent.getStringExtra(Reminders.EXTRA_ITEM)
        val result = goAsync()
        context.graph.scope.launch {
            try {
                when (intent.action) {
                    Reminders.ACTION_FIRE -> reminders.fireDue()
                    Reminders.ACTION_DONE -> if (reminderId != null && itemId != null) reminders.done(reminderId, itemId)
                    Reminders.ACTION_SNOOZE_HOUR -> if (reminderId != null) reminders.snooze(reminderId, System.currentTimeMillis() + 3_600_000)
                    Reminders.ACTION_SNOOZE_TOMORROW -> if (reminderId != null) {
                        reminders.snooze(reminderId, ReminderTimes.tomorrowMorning(ZonedDateTime.now()).toInstant().toEpochMilli())
                    }
                    else -> reminders.reschedule() // boot, app update
                }
            } finally {
                result.finish()
            }
        }
    }
}
