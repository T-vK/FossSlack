package io.github.tvk.fossslack

import android.util.Patterns
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LoginForm(
    accounts: List<SavedAccount>, submit: (LoginDetails, Boolean) -> Unit, load: (String) -> LoginDetails?,
    forget: (String) -> Unit, modifier: Modifier = Modifier, submitting: Boolean = false, resetPassword: Int = 0,
    initialAccount: SavedAccount? = null,
) {
    // Keep typed credentials out of Android saved state. Selecting a row fills only its public fields.
    var workspace by remember { mutableStateOf(initialAccount?.workspace.orEmpty()) }
    var email by remember { mutableStateOf(initialAccount?.email.orEmpty()) }
    var password by remember(resetPassword) { mutableStateOf("") }
    var selectedId by remember(resetPassword) {
        mutableStateOf(if (resetPassword == 0) initialAccount?.id else null)
    }
    var save by remember(resetPassword) { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    val busy = reading || submitting
    var failed by remember { mutableStateOf(false) }
    val selected = accounts.firstOrNull { it.id == selectedId && it.workspace == workspace && it.email == email }
    val currentSelection by rememberUpdatedState(selected)
    val reuse = selected?.hasPassword == true
    val hasPassword = reuse || password.isNotEmpty()
    val workspaceError = loginUrl(workspace) == null || (hasPassword && workspace.isBlank())
    val emailError = if (email.isBlank()) hasPassword else !Patterns.EMAIL_ADDRESS.matcher(email.trim()).matches()
    val valid = !workspaceError && !emailError
    val canSave = valid && workspace.isNotBlank() && email.isNotBlank() && selected == null
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()

    fun clearSelection() {
        selectedId = null
        password = ""
        save = false
        failed = false
    }

    fun proceed() {
        if (!valid || busy) return
        focus.clearFocus()
        if (selected == null || !selected.hasPassword) {
            val details = LoginDetails(workspace.trim(), email.trim(), password)
            val optedIn = save && canSave
            clearSelection()
            submit(details, optedIn)
            return
        }
        reading = true
        scope.launch {
            val details = withContext(Dispatchers.IO) {
                try {
                    load(selected.id)
                } catch (_: Exception) {
                    null // A lost Keystore entry must leave manual sign-in usable.
                }
            }
            reading = false
            // Check the returned identity too, even if the account list changed underneath us.
            if (details == null || details.workspace != workspace || details.email != email ||
                details.password.isEmpty() || currentSelection?.id != selected.id
            ) {
                clearSelection()
                failed = true
            } else submit(details, false)
        }
    }

    // A profile row is an explicit sign-in action. Use the same identity and vault checks
    // as the form button. Never repeat the request after a recompose or a rejected attempt.
    var opening by remember { mutableStateOf(initialAccount != null) }
    LaunchedEffect(Unit) {
        if (opening && selected != null) proceed()
        opening = false
    }
    if (initialAccount != null && (opening || reading || submitting)) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                CircularProgressIndicator()
                Text(stringResource(R.string.login_signing_in))
                Text(workspace, style = MaterialTheme.typography.bodyMedium)
            }
        }
        return
    }

    val colors = MaterialTheme.colorScheme
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.chat_open_workspace), style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.login_intro), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        if (accounts.isNotEmpty()) {
            AccountPicker(accounts, enabled = !busy, choose = { account ->
                clearSelection()
                selectedId = account?.id
                workspace = account?.workspace.orEmpty()
                email = account?.email.orEmpty()
            }, forget = { id ->
                if (selectedId == id) {
                    clearSelection()
                    workspace = ""
                    email = ""
                }
                forget(id)
            })
        }
        OutlinedTextField(
            workspace, { if (workspace != it) { clearSelection(); workspace = it } },
            modifier = Modifier.fillMaxWidth().testTag("workspace"), singleLine = true, enabled = !busy,
            label = { Text(stringResource(R.string.chat_workspace_url)) },
            leadingIcon = { Icon(Icons.Rounded.Domain, null) },
            placeholder = { Text(stringResource(R.string.chat_workspace_example)) },
            isError = workspaceError, supportingText = if (workspaceError) {
                { Text(stringResource(R.string.chat_workspace_invalid)) }
            } else null,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
        )
        OutlinedTextField(
            email, { if (email != it) { clearSelection(); email = it } },
            modifier = Modifier.fillMaxWidth().testTag("login-email"), singleLine = true, enabled = !busy,
            label = { Text(stringResource(R.string.login_email)) },
            leadingIcon = { Icon(Icons.Rounded.AlternateEmail, null) },
            isError = emailError, supportingText = if (emailError) {
                { Text(stringResource(R.string.login_email_invalid)) }
            } else null,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
        )
        OutlinedTextField(
            password, {
                if (password != it) {
                    // Consent to save only an email must never extend to a newly typed password.
                    if (selectedId != null || password.isEmpty() != it.isEmpty()) clearSelection()
                    password = it
                }
            },
            modifier = Modifier.fillMaxWidth().testTag("login-password"), singleLine = true, enabled = !busy,
            label = { Text(stringResource(if (reuse) R.string.login_saved_password else R.string.login_password)) },
            leadingIcon = { Icon(Icons.Rounded.Lock, null) },
            trailingIcon = if (reuse) {
                {
                    IconButton(onClick = ::clearSelection, enabled = !busy, modifier = Modifier.testTag("login-skip-password")) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.login_skip_password))
                    }
                }
            } else null,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { proceed() }),
        )
        if (reuse) {
            Text(stringResource(R.string.login_replace_hint), style = MaterialTheme.typography.bodyMedium)
        } else if (selected == null) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("login-save")
                    .toggleable(save, enabled = canSave && !busy, role = Role.Checkbox) { save = it },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Checkbox(checked = save, enabled = canSave && !busy, onCheckedChange = null)
                Text(
                    stringResource(if (hasPassword) R.string.login_save_password else R.string.login_save_details),
                    color = if (canSave) colors.onSurface else colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        if (failed) Text(stringResource(R.string.login_accounts_unavailable), color = colors.error)
        Button(
            onClick = ::proceed, enabled = valid && !busy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("continue"),
        ) {
            Text(stringResource(when {
                submitting -> R.string.login_signing_in
                hasPassword -> R.string.login_direct
                else -> R.string.chat_continue_to_slack
            }))
        }
        if (hasPassword && !submitting) {
            TextButton(
                modifier = Modifier.fillMaxWidth().testTag("login-web"),
                enabled = !busy && loginUrl(workspace) != null && (email.isBlank() || !emailError),
                onClick = {
                    // This path never reads the saved password or passes a typed password to the web form.
                    focus.clearFocus()
                    clearSelection()
                    submit(LoginDetails(workspace.trim(), email.trim()), false)
                },
            ) { Text(stringResource(R.string.chat_continue_to_slack)) }
        }
        Text(stringResource(R.string.login_fill_help), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun AccountPicker(
    accounts: List<SavedAccount>, enabled: Boolean, choose: (SavedAccount?) -> Unit, forget: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<SavedAccount?>(null) }
    val focus = LocalFocusManager.current
    Box {
        Surface(
            onClick = { focus.clearFocus(); open = true }, enabled = enabled,
            modifier = Modifier.fillMaxWidth().testTag("login-accounts"), shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.1f), contentColor = MaterialTheme.colorScheme.primary,
        ) {
            Row(
                Modifier.padding(horizontal = 16.dp).heightIn(min = 52.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(Icons.Rounded.ManageAccounts, null)
                Text(stringResource(R.string.login_saved_accounts), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Icon(Icons.Rounded.ArrowDropDown, null)
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.widthIn(min = 264.dp, max = 344.dp)) {
            for (account in accounts) {
                DropdownMenuItem(
                    modifier = Modifier.testTag("login-account-${account.id}"),
                    text = {
                        Column(Modifier.padding(vertical = 8.dp)) {
                            Text(account.email, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(account.workspace, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    onClick = { open = false; choose(account) },
                    trailingIcon = {
                        IconButton(
                            modifier = Modifier.testTag("login-forget-${account.id}"),
                            onClick = { open = false; removing = account },
                        ) {
                            Icon(Icons.Rounded.DeleteOutline, stringResource(R.string.login_forget_description, account.email, account.workspace))
                        }
                    },
                )
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(stringResource(R.string.login_other)) }, leadingIcon = { Icon(Icons.Rounded.Add, null) },
                modifier = Modifier.testTag("login-other"), onClick = { open = false; choose(null) },
            )
        }
    }
    removing?.let { account ->
        AlertDialog(
            onDismissRequest = { removing = null }, title = { Text(stringResource(R.string.login_forget_title)) },
            text = { Text(stringResource(R.string.login_forget_explain, account.email, account.workspace)) },
            confirmButton = {
                TextButton(
                    onClick = { removing = null; forget(account.id) }, modifier = Modifier.testTag("login-confirm-forget"),
                ) { Text(stringResource(R.string.login_forget), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
