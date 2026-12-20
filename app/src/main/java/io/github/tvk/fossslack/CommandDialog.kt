package io.github.tvk.fossslack

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun CommandDialog(state: Screen, actions: Actions) {
    val command = state.pendingCommand
    val receipt = state.commandReceipt
    if (command == null && receipt == null) return
    AlertDialog(
        onDismissRequest = actions::dismissCommand,
        title = {
            Text(if (command != null) stringResource(R.string.command_confirm, command.name)
                else stringResource(R.string.command_received, requireNotNull(receipt).name))
        },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (command != null) {
                    Text(when {
                        command.reminderChannel != null ->
                            stringResource(R.string.command_post_channel, command.reminderChannel)
                        else -> stringResource(R.string.command_effect)
                    })
                    Text(command.preview, Modifier.testTag("command-preview"), style = MaterialTheme.typography.bodyLarge)
                } else if (receipt != null) {
                    SelectionContainer {
                        Text(
                            receipt.message.ifBlank { stringResource(R.string.command_check_slack) },
                            Modifier.testTag("command-result"),
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (command != null) Button(
                onClick = { actions.confirmCommand(command) }, modifier = Modifier.testTag("command-run"),
            ) { Text(stringResource(R.string.command_run)) }
            else TextButton(onClick = actions::dismissCommand, modifier = Modifier.testTag("command-close")) {
                Text(stringResource(R.string.chat_close))
            }
        },
        dismissButton = {
            if (command != null) TextButton(
                onClick = actions::dismissCommand, modifier = Modifier.testTag("command-cancel"),
            ) { Text(stringResource(R.string.cancel)) }
        },
    )
}
