package io.github.tvk.fossslack

import android.content.ActivityNotFoundException
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@StringRes
internal fun uploadError(code: String): Int? = when (code) {
    "upload_unreadable" -> R.string.upload_unreadable
    "upload_too_large" -> R.string.upload_too_large
    "upload_too_many" -> R.string.upload_too_many
    "upload_empty" -> R.string.upload_empty
    "upload_bad_name" -> R.string.upload_bad_name
    "upload_command" -> R.string.upload_command
    "upload_ticket", "upload_transfer" -> R.string.upload_transfer
    "upload_unconfirmed" -> R.string.upload_unconfirmed
    "snippet_too_large" -> R.string.upload_snippet_large
    "unknown_snippet_type" -> R.string.upload_snippet_type
    "storage_limit_reached", "file_upload_quota_exceeded" -> R.string.upload_storage
    "file_type_not_allowed", "file_upload_size_restricted", "file_uploads_disabled",
    "file_uploads_except_images_disabled", "blocked_file_type" -> R.string.upload_disabled
    else -> null
}

/** The parent scopes this picker to the draft's account, room and thread. Selection never sends a message. */
@Composable
internal fun AttachmentPicker(
    existingCount: Int, onAdd: (List<UploadAttachment>) -> Unit, onDismiss: () -> Unit,
    read: (suspend (Uri) -> UploadAttachment)? = null,
) {
    val resolver = LocalContext.current.applicationContext.contentResolver
    val scope = rememberCoroutineScope()
    var reading by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<Int?>(null) }
    var composingSnippet by remember { mutableStateOf(false) }
    val currentAdd by rememberUpdatedState(onAdd)
    val currentDismiss by rememberUpdatedState(onDismiss)
    val currentCount by rememberUpdatedState(existingCount)

    fun add(files: List<UploadAttachment>) {
        if (currentCount + files.size > MAX_UPLOAD_FILES) {
            problem = R.string.upload_too_many
            composingSnippet = false
            return
        }
        currentAdd(files)
        currentDismiss()
    }

    val documents = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { result ->
        if (result.isEmpty()) return@rememberLauncherForActivityResult
        val uris = result.distinct()
        if (uris.size + currentCount > MAX_UPLOAD_FILES) {
            problem = R.string.upload_too_many
            return@rememberLauncherForActivityResult
        }
        reading = true
        scope.launch {
            try {
                add(uris.map { uri -> read?.invoke(uri) ?: selectedAttachment(resolver, uri) })
            } catch (e: SlackError) {
                problem = uploadError(e.code) ?: R.string.upload_unreadable
            } finally {
                reading = false
            }
        }
    }

    fun pick(mime: String) {
        problem = null
        try {
            documents.launch(arrayOf(mime))
        } catch (_: ActivityNotFoundException) {
            problem = R.string.upload_unreadable
        } catch (_: SecurityException) {
            problem = R.string.upload_unreadable
        }
    }

    if (composingSnippet) {
        SnippetDialog(onAdd = { add(listOf(it)) }, cancel = { composingSnippet = false })
        return
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.upload_attach)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                if (reading) {
                    Text(stringResource(R.string.upload_reading))
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
                } else if (existingCount >= MAX_UPLOAD_FILES) {
                    Text(stringResource(R.string.upload_too_many))
                } else {
                    AttachmentOption("image", Icons.Rounded.Image, R.string.upload_image) { pick("image/*") }
                    AttachmentOption("file", Icons.Rounded.AttachFile, R.string.upload_file) { pick("*/*") }
                    AttachmentOption("snippet", Icons.Rounded.Code, R.string.upload_snippet) { composingSnippet = true }
                    Text(
                        stringResource(R.string.upload_pick), Modifier.padding(top = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    problem?.let {
                        Text(stringResource(it), Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("upload-cancel")) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
private fun AttachmentOption(tag: String, icon: ImageVector, @StringRes label: Int, select: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().testTag("upload-$tag").clickable(role = Role.Button, onClick = select)
            .heightIn(min = 52.dp).padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
        Text(stringResource(label), style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun syntaxLabel(key: String) = when (key) {
    "text" -> stringResource(R.string.upload_plain)
    "cpp" -> "C++"
    "csharp" -> "C#"
    "javascript" -> "JavaScript"
    "json", "html", "css", "sql", "php", "xml", "yaml" -> key.uppercase()
    else -> key.replaceFirstChar { it.uppercase() }
}

@Composable
private fun SnippetDialog(onAdd: (UploadAttachment) -> Unit, cancel: () -> Unit) {
    // Don't persist snippet contents in Android saved state.
    var filename by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var syntax by remember { mutableStateOf("text") }
    var choosing by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<Int?>(null) }
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(stringResource(R.string.upload_snippet)) },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = filename, onValueChange = { filename = it; problem = null },
                    singleLine = true, modifier = Modifier.fillMaxWidth().testTag("snippet-name"),
                    label = { Text(stringResource(R.string.upload_name)) },
                    placeholder = { Text(defaultSnippetName(syntax)) },
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                )
                Box {
                    OutlinedButton(
                        onClick = { choosing = true }, modifier = Modifier.fillMaxWidth().testTag("snippet-syntax"),
                    ) {
                        Text(stringResource(R.string.upload_syntax))
                        Spacer(Modifier.weight(1f))
                        Text(syntaxLabel(syntax))
                        Icon(Icons.Rounded.ArrowDropDown, null)
                    }
                    DropdownMenu(
                        expanded = choosing, onDismissRequest = { choosing = false },
                        modifier = Modifier.heightIn(max = 270.dp), containerColor = MaterialTheme.colorScheme.surface,
                    ) {
                        snippetTypes.forEach { type ->
                            DropdownMenuItem(
                                modifier = Modifier.testTag("snippet-type-$type"),
                                text = { Text(syntaxLabel(type)) },
                                onClick = { syntax = type; choosing = false; problem = null },
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = code, onValueChange = { code = it; problem = null },
                    minLines = 4, maxLines = 8, modifier = Modifier.fillMaxWidth().testTag("snippet-code"),
                    label = { Text(stringResource(R.string.upload_code)) },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                )
                problem?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(
                enabled = code.isNotBlank(), modifier = Modifier.testTag("snippet-attach"),
                onClick = {
                    try {
                        onAdd(snippetAttachment(filename, code, syntax))
                    } catch (e: SlackError) {
                        problem = uploadError(e.code) ?: R.string.upload_unreadable
                    }
                },
            ) { Text(stringResource(R.string.upload_confirm)) }
        },
        dismissButton = {
            TextButton(onClick = cancel, modifier = Modifier.testTag("snippet-cancel")) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
internal fun AttachmentStrip(files: List<UploadAttachment>, enabled: Boolean, onRemove: (UploadAttachment) -> Unit) {
    if (files.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        files.forEachIndexed { index, file ->
            val icon = when {
                file.snippetType != null -> Icons.Rounded.Code
                file.isImage -> Icons.Rounded.Image
                else -> Icons.Rounded.AttachFile
            }
            Surface(shape = RoundedCornerShape(14.dp), color = colors.surfaceVariant) {
                Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(icon, null, tint = colors.primary, modifier = Modifier.size(20.dp))
                    Column(Modifier.padding(start = 8.dp).widthIn(max = 190.dp)) {
                        Text(
                            file.filename, style = MaterialTheme.typography.labelLarge,
                            overflow = TextOverflow.Ellipsis, maxLines = 1,
                        )
                        Text(
                            Formatter.formatShortFileSize(context, file.size),
                            color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    IconButton(
                        enabled = enabled, modifier = Modifier.testTag("upload-remove-$index"),
                        onClick = { onRemove(file) },
                    ) { Icon(Icons.Rounded.Close, stringResource(R.string.upload_remove, file.filename)) }
                }
            }
        }
    }
}
