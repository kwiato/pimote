package io.github.kwiato.pimote

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.time.temporal.WeekFields
import java.util.Locale

/** API weekday (0 = Sunday … 6 = Saturday) to java.time. */
fun apiDay(d: Int): DayOfWeek = DayOfWeek.of(if (d == 0) 7 else d)
fun DayOfWeek.toApi(): Int = value % 7

/** The seven API weekdays in the order of the phone's locale (Monday first in Poland). */
fun localeWeek(locale: Locale = Locale.getDefault()): List<Int> {
    val first = WeekFields.of(locale).firstDayOfWeek
    return (0 until 7).map { first.plus(it.toLong()).toApi() }
}

fun daysText(days: List<Int>, everyDay: String, locale: Locale = Locale.getDefault()): String =
    if (days.isEmpty() || days.toSet().size == 7) everyDay
    else localeWeek(locale).filter { it in days }.joinToString(" ") { apiDay(it).getDisplayName(TextStyle.SHORT, locale) }

@Composable
fun ScheduleScreen(store: Store, modifier: Modifier, onLoggedOut: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<ScheduleEntry>?>(null) }
    var tz by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<ScheduleEntry?>(null) }

    fun fail(e: Throwable) {
        if ((e as? ApiException)?.code == "unauthorized") onLoggedOut() else error = errorText(ctx, e)
    }

    fun save(list: List<ScheduleEntry>) {
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { store.api().saveSchedule(list) } }
                .onSuccess { entries = it; error = null }.onFailure(::fail)
        }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { runCatching { store.api().schedule() } }
            .onSuccess { entries = it.entries; tz = it.tz; error = null }.onFailure(::fail)
    }

    Box(modifier) {
        LazyColumn(Modifier.fillMaxWidth()) {
            item {
                Column(Modifier.padding(16.dp)) {
                    if (tz.isNotEmpty()) Text(stringResource(R.string.schedule_tz, tz), style = MaterialTheme.typography.bodySmall)
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (entries?.isEmpty() == true) Text(stringResource(R.string.schedule_empty), Modifier.padding(top = 16.dp))
                }
            }
            items(entries.orEmpty(), key = { it.id }) { e ->
                ListItem(
                    headlineContent = { Text("${e.time}  ${actionText(ctx, e.action)}") },
                    supportingContent = {
                        Text(listOf(daysText(e.days, stringResource(R.string.schedule_every_day)), e.label).filter { it.isNotEmpty() }.joinToString(" · "))
                    },
                    trailingContent = {
                        Switch(e.enabled, { on -> save(entries.orEmpty().map { if (it.id == e.id) it.copy(enabled = on) else it }) })
                    },
                    modifier = Modifier.clickable { editing = e },
                )
                HorizontalDivider()
            }
        }
        if (entries != null) {
            ExtendedFloatingActionButton(
                onClick = { editing = ScheduleEntry() },
                icon = { Icon(Icons.Filled.Add, null) },
                text = { Text(stringResource(R.string.schedule_add)) },
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
            )
        }
    }

    editing?.let { e ->
        EntryDialog(
            e,
            onDismiss = { editing = null },
            onSave = { new ->
                editing = null
                val list = entries.orEmpty()
                save(if (new.id.isEmpty()) list + new else list.map { if (it.id == new.id) new else it })
            },
            onDelete = if (e.id.isEmpty()) null else ({ editing = null; save(entries.orEmpty().filter { it.id != e.id }) }),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun EntryDialog(entry: ScheduleEntry, onDismiss: () -> Unit, onSave: (ScheduleEntry) -> Unit, onDelete: (() -> Unit)?) {
    val ctx = LocalContext.current
    val (h, m) = entry.time.split(":").map { it.toInt() }
    val time = rememberTimePickerState(h, m, is24Hour = android.text.format.DateFormat.is24HourFormat(ctx))
    var action by remember { mutableStateOf(entry.action) }
    var days by remember { mutableStateOf(entry.days.toSet()) }
    var label by remember { mutableStateOf(entry.label) }
    val locale = Locale.getDefault()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (entry.id.isEmpty()) R.string.schedule_new else R.string.schedule_edit)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val actions = listOf("wake", "sleep", "poweroff")
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    actions.forEachIndexed { i, a ->
                        SegmentedButton(action == a, { action = a }, SegmentedButtonDefaults.itemShape(i, actions.size)) {
                            Text(actionText(ctx, a), maxLines = 1)
                        }
                    }
                }
                TimeInput(time)
                Text(stringResource(R.string.schedule_days), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    localeWeek(locale).forEach { d ->
                        FilterChip(
                            selected = d in days,
                            onClick = { days = if (d in days) days - d else days + d },
                            label = { Text(apiDay(d).getDisplayName(TextStyle.SHORT, locale)) },
                        )
                    }
                }
                Text(
                    daysText(days.toList(), stringResource(R.string.schedule_every_day)),
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(label, { label = it.take(60) }, singleLine = true, label = { Text(stringResource(R.string.schedule_label)) })
            }
        },
        confirmButton = {
            TextButton({
                val d = if (days.size == 7) emptyList() else days.sorted()
                onSave(entry.copy(action = action, time = "%02d:%02d".format(time.hour, time.minute), days = d, label = label.trim()))
            }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = {
            Row {
                onDelete?.let { TextButton(it) { Text(stringResource(R.string.schedule_delete), color = MaterialTheme.colorScheme.error) } }
                TextButton(onDismiss) { Text(stringResource(R.string.cancel)) }
            }
        },
    )
}
