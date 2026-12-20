package io.github.tvk.fossslack

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

@Composable
internal fun LoginDiagnosticView(diagnostic: LoginDiagnostic) {
    val colors = MaterialTheme.colorScheme
    val clipboard = LocalClipboardManager.current
    val stage = when (diagnostic.stage) {
        LoginStage.WORKSPACE -> R.string.login_step_workspace
        LoginStage.PASSWORD -> R.string.login_step_password
        LoginStage.VERIFICATION -> R.string.login_step_verification
        LoginStage.SESSION -> R.string.login_step_session
        LoginStage.STORAGE -> R.string.login_step_storage
    }
    val feedback = stringResource(R.string.login_diagnostic_copied)
    var copied by remember(diagnostic.summary) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(2_000)
            copied = false
        }
    }
    Column(
        Modifier.fillMaxWidth().background(colors.primary.copy(alpha = 0.07f), RoundedCornerShape(12.dp))
            .padding(start = 12.dp, bottom = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(stage), Modifier.weight(1f).padding(vertical = 6.dp),
                style = MaterialTheme.typography.labelLarge, color = colors.onSurface,
            )
            IconButton(
                onClick = {
                    clipboard.setText(AnnotatedString(diagnostic.summary))
                    copied = true
                },
                modifier = Modifier.size(48.dp).testTag("login-copy-diagnostic").semantics {
                    liveRegion = LiveRegionMode.Polite
                    if (copied) stateDescription = feedback
                },
            ) {
                Icon(
                    if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                    stringResource(R.string.login_copy_diagnostic), Modifier.size(20.dp), tint = colors.primary,
                )
            }
        }
        SelectionContainer {
            Text(
                diagnostic.summary, Modifier.fillMaxWidth().padding(end = 12.dp).testTag("login-diagnostic"),
                style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                letterSpacing = 0.sp, color = colors.onSurface,
            )
        }
    }
}
