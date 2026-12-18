package io.github.tvk.fossslack

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

private fun Context.exempt(): Boolean =
    getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true

@Composable
internal fun RealTimeSettings(state: Screen, actions: Actions) {
    val context = LocalContext.current
    var exempt by remember { mutableStateOf(context.exempt()) }
    var unsupported by remember { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        exempt = context.exempt()
    }
    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
    Setting(
        "Real-time alerts",
        "Keep a live connection for direct messages and mentions. Warn after 30 seconds offline. " +
            "This turns on background alerts and can use substantially more battery.",
        state.realTime, "real-time", actions::realTime,
    )
    if (state.realTime || state.keepActive) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
            Text(
                if (state.connected) "Connected to Slack" else "Connecting to Slack…",
                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("connection-state"),
            )
            Spacer(Modifier.height(6.dp))
            Text(
                when {
                    exempt -> "Battery optimization is off for FossSlack."
                    unsupported -> "In Android settings, allow unrestricted battery use for FossSlack."
                    else -> "Android can pause alerts while the screen is off. Allow unrestricted battery use for faster delivery."
                },
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!exempt && !unsupported) {
                TextButton(onClick = {
                    val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.fromParts("package", context.packageName, null))
                    runCatching { request.launch(direct) }.recoverCatching {
                        request.launch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }.onFailure { unsupported = true }
                }, modifier = Modifier.testTag("battery-settings")) { Text("Allow unrestricted battery use") }
            }
        }
    }
}
