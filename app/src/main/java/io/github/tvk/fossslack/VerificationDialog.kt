package io.github.tvk.fossslack

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
internal fun VerificationDialog(
    method: PinMethod, pending: Boolean, invalid: Boolean, submit: (String) -> Unit,
    cancel: () -> Unit, web: () -> Unit,
) {
    var code by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val canSubmit = !pending && validPin(code)
    fun verify() {
        if (!pending && validPin(code)) {
            val value = code
            code = ""
            submit(value)
        }
    }
    AlertDialog(
        onDismissRequest = { if (!pending) cancel() },
        title = { Text(stringResource(R.string.login_pin_title)) },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(when (method) {
                    PinMethod.EMAIL -> R.string.login_pin_email
                    PinMethod.SMS -> R.string.login_pin_sms
                    PinMethod.AUTHENTICATOR -> R.string.login_pin_app
                    PinMethod.OTHER -> R.string.login_pin_generic
                }))
                OutlinedTextField(
                    value = code, onValueChange = { input ->
                        val digits = input.filterNot { it.isWhitespace() || it == '-' }
                        if (digits.length <= 9 && digits.all { it in '0'..'9' }) code = digits
                    },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("login-pin"),
                    label = { Text(stringResource(R.string.login_pin_label)) },
                    singleLine = true, enabled = !pending, isError = invalid && code.isEmpty(),
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        autoCorrectEnabled = false, keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { verify() }),
                )
                if (invalid && code.isEmpty()) {
                    Text(stringResource(R.string.login_pin_invalid), color = MaterialTheme.colorScheme.error)
                }
                if (pending) LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton(onClick = web, enabled = !pending, modifier = Modifier.testTag("login-pin-web")) {
                    Text(stringResource(R.string.chat_continue_to_slack))
                }
            }
            LaunchedEffect(pending) { if (!pending) focus.requestFocus() }
        },
        confirmButton = {
            Button(onClick = ::verify, enabled = canSubmit, modifier = Modifier.testTag("login-verify")) {
                Text(stringResource(R.string.login_verify))
            }
        },
        dismissButton = {
            TextButton(onClick = cancel, enabled = !pending, modifier = Modifier.testTag("login-pin-cancel")) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
