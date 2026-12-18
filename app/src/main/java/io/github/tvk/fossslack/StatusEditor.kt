package io.github.tvk.fossslack

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.text.format.DateFormat
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date

private enum class Clear(val label: String) { NEVER("Never"), AFTER("After"), AT("At a time") }
private enum class Interval(val label: String, val seconds: Long) {
    MINUTES("Minutes", 60), HOURS("Hours", 3600), DAYS("Days", 86400),
}

private data class Preset(val name: String, val text: String, val hours: Int)
private val presets = listOf(
    Preset("calendar", "In a meeting", 1), Preset("headphones", "Focusing", 2),
    Preset("sandwich", "At lunch", 1), Preset("house", "Working from home", 8),
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StatusEditor(state: Screen, actions: Actions, back: () -> Unit) {
    val current = state.status ?: ProfileStatus()
    val scheduled = state.scheduled
    val focus = LocalFocusManager.current
    val now = Instant.now().epochSecond
    var text by rememberSaveable { mutableStateOf(current.text) }
    var emoji by rememberSaveable { mutableStateOf(current.emoji) }
    var picking by rememberSaveable { mutableStateOf(false) }
    var later by rememberSaveable { mutableStateOf(false) }
    var start by rememberSaveable { mutableLongStateOf(now / 60 * 60 + 3600) }
    var clear by rememberSaveable { mutableStateOf(Clear.NEVER) }
    var amount by rememberSaveable { mutableStateOf("1") }
    var unit by rememberSaveable { mutableStateOf(Interval.HOURS) }
    var end by rememberSaveable { mutableLongStateOf(start) }
    var edited by rememberSaveable { mutableStateOf(false) }
    var pending by rememberSaveable { mutableStateOf(false) }

    // A profile request can finish after the editor opens. Never replace a draft in progress.
    LaunchedEffect(current) {
        if (!edited) {
            text = current.text
            emoji = current.emoji
            clear = if (current.expiresAt > 0) Clear.AT else Clear.NEVER
            end = current.expiresAt.takeIf { it > 0 } ?: start
        }
    }
    LaunchedEffect(pending, state.savingStatus, state.error) {
        if (pending && !state.savingStatus) {
            pending = false
            if (state.error == null) back()
        }
    }
    fun submit(value: ProfileStatus, startsAt: Long) {
        focus.clearFocus()
        pending = true
        actions.saveStatus(value, startsAt)
    }

    val busy = state.savingStatus || pending
    val count = text.codePointCount(0, text.length)
    val invalidTime = when {
        later && start <= now -> "Choose a start time in the future."
        clear == Clear.AT && end <= (if (later) start else now) -> "Choose a clear time after the start."
        clear == Clear.AFTER && (amount.toLongOrNull() ?: 0) < 1 -> "Enter a duration greater than zero."
        else -> null
    }
    Column(Modifier.fillMaxSize()) {
        Bar("Set your status", back, subtitle = state.account?.team)
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (scheduled != null) {
                ScheduledCard(scheduled, !busy, actions::cancelScheduledStatus)
            }
            OutlinedTextField(
                value = text,
                onValueChange = {
                    if (text != it) actions.userInteraction()
                    edited = true
                    text = it
                },
                singleLine = true,
                label = { Text("What’s your status?") },
                leadingIcon = {
                    IconButton(
                        onClick = {
                            focus.clearFocus()
                            picking = true
                        },
                        modifier = Modifier.testTag("status-emoji"),
                    ) {
                        if (emoji.isEmpty()) Icon(Icons.Rounded.AddReaction, "Choose emoji") else StatusEmoji(emoji)
                    }
                },
                supportingText = { Text("$count / 100") }, isError = count > 100,
                modifier = Modifier.fillMaxWidth().testTag("status-text"), shape = RoundedCornerShape(16.dp),
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (preset in presets) SuggestionChip(
                    onClick = {
                        focus.clearFocus()
                        edited = true
                        text = preset.text
                        emoji = ":${preset.name}:"
                        clear = Clear.AFTER
                        amount = preset.hours.toString()
                        unit = Interval.HOURS
                    },
                    label = { Text(preset.text) }, icon = { StatusEmoji(preset.name) },
                    modifier = Modifier.testTag("preset-${preset.name}"),
                )
            }
            Surface(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Starts", style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = !later, onClick = { later = false }, label = { Text("Now") })
                        FilterChip(
                            selected = later, modifier = Modifier.testTag("start-later"),
                            onClick = { focus.clearFocus(); later = true }, label = { Text("Later") },
                        )
                    }
                    if (later) {
                        DateTimeRow("start", start) {
                            actions.userInteraction()
                            start = it
                        }
                        Text(
                            "One upcoming status per workspace. Android may delay the start while your device sleeps.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    Text("Clear automatically", style = MaterialTheme.typography.titleMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (choice in Clear.entries) FilterChip(
                            selected = clear == choice, label = { Text(choice.label) },
                            modifier = Modifier.testTag("clear-${choice.name.lowercase()}"),
                            onClick = {
                                focus.clearFocus()
                                edited = true
                                if (choice == Clear.AT && clear != choice) {
                                    end = (if (later) start else now / 60 * 60) + 3600
                                }
                                clear = choice
                            },
                        )
                    }
                    when (clear) {
                        Clear.NEVER -> Unit
                        Clear.AT -> DateTimeRow("end", end) {
                            actions.userInteraction()
                            edited = true
                            end = it
                        }
                        Clear.AFTER -> DurationRow(
                            amount, unit,
                            change = {
                                if (amount != it) actions.userInteraction()
                                amount = it
                            },
                            select = {
                                actions.userInteraction()
                                unit = it
                            },
                        )
                    }
                    if (invalidTime != null) Text(
                        invalidTime, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            if (current.text.isNotBlank() || current.emoji.isNotBlank()) {
                TextButton(
                    onClick = { submit(ProfileStatus(), 0) }, enabled = !busy,
                    modifier = Modifier.testTag("clear-status").align(Alignment.CenterHorizontally),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("Clear current status") }
            }
        }
        Button(
            enabled = !busy && count <= 100 && (text.isNotBlank() || emoji.isNotBlank()) && invalidTime == null,
            modifier = Modifier.padding(16.dp).fillMaxWidth().heightIn(min = 52.dp).testTag("save-status"),
            shape = RoundedCornerShape(16.dp),
            onClick = {
                val expiresAt = when (clear) {
                    Clear.NEVER -> 0L
                    Clear.AFTER -> (if (later) start else Instant.now().epochSecond) + amount.toLong() * unit.seconds
                    Clear.AT -> end
                }
                submit(ProfileStatus(text.trim(), emoji, expiresAt), if (later) start else 0L)
            },
        ) {
            Text(when {
                busy -> "Saving…"
                !later -> "Save status"
                scheduled != null -> "Replace scheduled status"
                else -> "Schedule status"
            })
        }
    }
    if (picking) EmojiPicker(emoji, interaction = actions::userInteraction, dismiss = { picking = false }) {
        actions.userInteraction()
        edited = true
        emoji = it
        picking = false
    }
}

@Composable
private fun ScheduledCard(scheduled: ScheduledStatus, enabled: Boolean, cancel: () -> Unit) {
    val context = LocalContext.current
    val whenDue = Date(scheduled.startsAt * 1000)
    val date = DateFormat.getMediumDateFormat(context).format(whenDue)
    val time = DateFormat.getTimeFormat(context).format(whenDue)
    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.primaryContainer) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (scheduled.status.emoji.isNotBlank()) StatusEmoji(scheduled.status.emoji)
            Column(Modifier.weight(1f)) {
                Text("Scheduled for $date · $time", style = MaterialTheme.typography.labelMedium)
                if (scheduled.status.text.isNotEmpty()) Text(
                    scheduled.status.text, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(onClick = cancel, enabled = enabled, modifier = Modifier.testTag("cancel-scheduled")) {
                Text("Cancel")
            }
        }
    }
}

@Composable
private fun DurationRow(amount: String, unit: Interval, change: (String) -> Unit, select: (Interval) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            value = amount, onValueChange = { if (it.length <= 4 && it.all(Char::isDigit)) change(it) },
            label = { Text("Duration") }, singleLine = true, modifier = Modifier.weight(1f).testTag("duration"),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        Box {
            OutlinedButton(onClick = { expanded = true }, modifier = Modifier.testTag("duration-unit")) {
                Text(unit.label)
                Icon(Icons.Rounded.ArrowDropDown, null)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                for (item in Interval.entries) DropdownMenuItem(
                    text = { Text(item.label) }, onClick = { select(item); expanded = false },
                )
            }
        }
    }
}

@Composable
private fun DateTimeRow(tag: String, epoch: Long, change: (Long) -> Unit) {
    val context = LocalContext.current
    val dialogTheme = if (MaterialTheme.colorScheme.background.luminance() < 0.5f) {
        android.R.style.Theme_Material_Dialog_Alert
    } else 0
    val value = Date(epoch * 1000)
    val local = Instant.ofEpochSecond(epoch).atZone(ZoneId.systemDefault())
    var picker by rememberSaveable { mutableStateOf<String?>(null) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { picker = "date" }, modifier = Modifier.testTag("$tag-date")) {
            Icon(Icons.Rounded.Event, "Select date", Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(DateFormat.getMediumDateFormat(context).format(value))
        }
        TextButton(onClick = { picker = "time" }, modifier = Modifier.testTag("$tag-time")) {
            Icon(Icons.Rounded.Schedule, "Select time", Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(DateFormat.getTimeFormat(context).format(value))
        }
    }
    if (picker != null) DisposableEffect(picker, dialogTheme) {
        val dialog = if (picker == "date") DatePickerDialog(
            context, dialogTheme, { _, year, month, day ->
                change(local.with(LocalDate.of(year, month + 1, day)).toEpochSecond())
            }, local.year, local.monthValue - 1, local.dayOfMonth,
        ).apply { datePicker.minDate = System.currentTimeMillis() }
        else TimePickerDialog(
            context, dialogTheme, { _, hour, minute ->
                change(local.withHour(hour).withMinute(minute).withSecond(0).toEpochSecond())
            }, local.hour, local.minute, DateFormat.is24HourFormat(context),
        )
        dialog.setOnDismissListener { picker = null }
        dialog.show()
        onDispose { dialog.dismiss() }
    }
}

@Composable
internal fun StatusEmoji(code: String, onAvatar: Boolean = false) {
    val name = code.trim(':')
    val glyph = standardEmoji(name) ?: (LocalEmojiData.current[name] as? EmojiValue.Glyph)?.text
    // The badge is an icon inside a fixed-size photo. The editor follows the user's font scale.
    val body = MaterialTheme.typography.bodyLarge
    val style = if (onAvatar) with(LocalDensity.current) {
        body.copy(fontSize = 18.dp.toSp(), lineHeight = 22.dp.toSp(), letterSpacing = 0.sp)
    } else body.copy(fontSize = 19.sp, lineHeight = 24.sp)
    val description = Modifier.semantics { contentDescription = ":$name:" }
    // Let the font measure glyphs. A fixed dp box clips the baseline at larger font scales.
    if (glyph != null) {
        Text(glyph, description, style = style, maxLines = 1, softWrap = false)
        return
    }
    val side = with(LocalDensity.current) { style.lineHeight.toDp() }
    Box(
        Modifier.size(side).then(description),
        contentAlignment = Alignment.Center,
    ) {
        if (name in LocalCustomEmoji.current) CustomEmoji(name)
        else Icon(Icons.Rounded.EmojiEmotions, null)
    }
}

private val favorites = presets.map { it.name } + listOf(
    "coffee", "speech_balloon", "computer", "office", "car", "airplane", "palm_tree", "face_with_thermometer",
)

@Composable
private fun EmojiPicker(current: String, interaction: () -> Unit, dismiss: () -> Unit, select: (String) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val term = query.trim().trim(':').lowercase()
    val custom = LocalCustomEmoji.current
    val names = remember(term, custom) {
        (favorites.asSequence() + custom + standardEmojiNames)
            .filter { it.contains(term, ignoreCase = true) }
            .distinctBy { standardEmoji(it) ?: it }.toList()
    }
    val exact = term in custom || standardEmoji(term) != null
    AlertDialog(
        onDismissRequest = dismiss, title = { Text("Choose emoji") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = {
                        if (query != it) interaction()
                        query = it
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("emoji-search"),
                    label = { Text("Search or type :name:") },
                )
                if (names.isEmpty()) Text("No matching emoji")
                else key(term) {
                    LazyVerticalGrid(GridCells.Adaptive(48.dp), Modifier.heightIn(max = 280.dp)) {
                        items(names, key = { it }) { name ->
                            IconButton(onClick = { select(":$name:") }, modifier = Modifier.testTag("emoji-$name")) {
                                StatusEmoji(name)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (exact) TextButton(onClick = { select(":$term:") }, modifier = Modifier.testTag("use-emoji")) {
                Text("Use :$term:", maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else TextButton(onClick = dismiss) { Text("Cancel") }
        },
        dismissButton = {
            if (current.isNotBlank()) TextButton(onClick = { select("") }, modifier = Modifier.testTag("remove-emoji")) {
                Text("Remove emoji")
            }
        },
    )
}
