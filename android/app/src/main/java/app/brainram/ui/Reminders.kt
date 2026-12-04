package app.brainram.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import app.brainram.data.ReminderRow
import app.brainram.data.ReminderTimes
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** The detail screen's reminders: each one's time, plus a way to add another. */
@Composable
fun ReminderList(vm: AppViewModel, itemId: String) {
    val repo = vm.graph.repo
    val reminders by remember(itemId) { repo.reminders.forItem(itemId) }.collectAsState(emptyList())
    val askNotify = rememberNotificationPermission()
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        for (r in reminders) {
            ReminderRowView(
                r,
                onReschedule = { at -> askNotify(); vm.launch { repo.rescheduleReminder(r.id, at) } },
                onRemove = { vm.launch { repo.deleteReminder(r.id) } },
            )
        }
        ReminderMenu(onPick = { at -> askNotify(); vm.launch { repo.addReminder(itemId, at) } }) { open ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(onClick = open),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(Icons.Outlined.Add, null, tint = Br.inkFaint, modifier = Modifier.size(22.dp))
                Text("Add a reminder", style = Br.body.copy(color = Br.inkFaint))
            }
        }
    }
}

@Composable
private fun ReminderRowView(r: ReminderRow, onReschedule: (Long) -> Unit, onRemove: () -> Unit) {
    val fired = r.firedAt != null
    ReminderMenu(onPick = onReschedule) { open ->
        Row(
            Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(onClick = open),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(Icons.Outlined.NotificationsNone, null, tint = if (fired) Br.inkFaint else Br.accent, modifier = Modifier.size(22.dp))
            Column(Modifier.weight(1f)) {
                Text(absoluteTime(r.dueAt), style = Br.body.copy(color = if (fired) Br.inkMuted else Br.ink))
                when {
                    fired -> Text("Went off", style = Br.bodySm)
                    r.snoozedUntil != null -> Text("Snoozed", style = Br.bodySm)
                }
            }
            IconButton(onClick = onRemove, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Outlined.Close, "Remove reminder", tint = Br.inkFaint, modifier = Modifier.size(18.dp))
            }
        }
    }
}

/** The preset menu, then a date and a time picker for "Pick date & time". */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReminderMenu(onPick: (Long) -> Unit, anchor: @Composable (open: () -> Unit) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var pickDate by remember { mutableStateOf(false) }
    var pickTimeOn by remember { mutableStateOf<LocalDate?>(null) }
    val presets = remember(menu) { ReminderTimes.presets(ZonedDateTime.now()) }
    Box {
        anchor { menu = true }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            for (p in presets) {
                DropdownMenuItem(
                    text = { Text(p.label) },
                    trailingIcon = { Text(upcomingTime(p.at.toInstant().toEpochMilli()), style = Br.meta) },
                    onClick = { menu = false; onPick(p.at.toInstant().toEpochMilli()) },
                )
            }
            DropdownMenuItem(text = { Text("Pick date & time…") }, onClick = { menu = false; pickDate = true })
        }
    }
    if (pickDate) {
        val today = LocalDate.now()
        val state = rememberDatePickerState(
            initialSelectedDateMillis = today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = utcDate(utcTimeMillis) >= today
                override fun isSelectableYear(year: Int) = year >= today.year
            },
        )
        DatePickerDialog(
            onDismissRequest = { pickDate = false },
            confirmButton = {
                TextButton(onClick = {
                    pickDate = false
                    pickTimeOn = state.selectedDateMillis?.let(::utcDate)
                }) { Text("Next") }
            },
            dismissButton = { TextButton(onClick = { pickDate = false }) { Text("Cancel") } },
        ) { DatePicker(state) }
    }
    pickTimeOn?.let { date ->
        val context = LocalContext.current
        // Today starts at the next hour, so the first guess is never in the past.
        val hour = if (date == LocalDate.now()) (LocalTime.now().hour + 1).coerceAtMost(23) else 9
        val state = rememberTimePickerState(initialHour = hour, initialMinute = 0, is24Hour = DateFormat.is24HourFormat(context))
        AlertDialog(
            onDismissRequest = { pickTimeOn = null },
            text = { TimePicker(state) },
            confirmButton = {
                TextButton(onClick = {
                    pickTimeOn = null
                    val at = LocalDateTime.of(date, LocalTime.of(state.hour, state.minute)).atZone(ZoneId.systemDefault())
                    onPick(at.toInstant().toEpochMilli())
                }) { Text("Set") }
            },
            dismissButton = { TextButton(onClick = { pickTimeOn = null }) { Text("Cancel") } },
        )
    }
}

private fun utcDate(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate()

/** Asks once for the notification permission Android 13+ needs before a reminder can show. */
@Composable
private fun rememberNotificationPermission(): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    return {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}

/** "18:00", "Tomorrow 9:00", "Sat 9:00", "Dec 24": a time still ahead, short enough for a card. */
fun upcomingTime(ms: Long, now: Long = System.currentTimeMillis()): String {
    val zone = ZoneId.systemDefault()
    val at = Instant.ofEpochMilli(ms).atZone(zone)
    val days = ChronoUnit.DAYS.between(Instant.ofEpochMilli(now).atZone(zone).toLocalDate(), at.toLocalDate())
    val time = DateTimeFormatter.ofPattern("H:mm", Locale.getDefault()).format(at)
    return when {
        days <= 0L -> time
        days == 1L -> "Tomorrow $time"
        days < 7 -> DateTimeFormatter.ofPattern("EEE", Locale.getDefault()).format(at) + " " + time
        else -> DateTimeFormatter.ofPattern("MMM d", Locale.getDefault()).format(at)
    }
}
