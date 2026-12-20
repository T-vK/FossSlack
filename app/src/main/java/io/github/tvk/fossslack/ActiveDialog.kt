package io.github.tvk.fossslack

import android.content.Context
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.util.Date

internal fun activeTime(context: Context, deadline: Long): String {
    val end = Date(deadline)
    val time = DateFormat.getTimeFormat(context).format(end)
    return if (DateUtils.isToday(deadline)) time else DateFormat.getDateFormat(context).format(end) + " " + time
}

/** Only an explicit confirmation may start or extend Active mode. */
@Composable
internal fun ActiveDialog(until: Long?, dismiss: () -> Unit, confirm: (minutes: Int?) -> Unit) {
    var timed by rememberSaveable { mutableStateOf(until != null) }
    val remaining = remember {
        if (until == null) 60L else ((until - System.currentTimeMillis() + 59_999) / 60_000).coerceAtLeast(1)
    }
    var unit by rememberSaveable {
        mutableStateOf(Interval.entries.last { remaining * 60 % it.seconds == 0L })
    }
    var amount by rememberSaveable { mutableStateOf((remaining * 60 / unit.seconds).toString()) }
    val minutes = amount.toLongOrNull()?.let { it * (unit.seconds / 60) }?.takeIf { it in 1..Int.MAX_VALUE }?.toInt()
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.active_title)) },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(R.string.active_warning))
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("active-timer")
                        .toggleable(timed, role = Role.Checkbox, onValueChange = { timed = it }),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Checkbox(checked = timed, onCheckedChange = null)
                    Text(stringResource(R.string.active_return_after), style = MaterialTheme.typography.titleSmall)
                }
                if (timed) {
                    DurationRow(amount, unit, change = { amount = it }, select = { unit = it })
                    if (minutes == null) Text(
                        stringResource(R.string.status_invalid_duration), color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { confirm(if (timed) minutes else null) },
                enabled = !timed || minutes != null, modifier = Modifier.testTag("active-confirm"),
            ) { Text(stringResource(R.string.active_confirm)) }
        },
        dismissButton = {
            TextButton(onClick = dismiss, modifier = Modifier.testTag("active-cancel")) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
