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
import androidx.compose.ui.res.stringResource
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
        stringResource(R.string.ws_live_alerts),
        stringResource(R.string.ws_live_hint),
        state.realTime, "real-time", actions::realTime,
    )
    if (state.realTime || state.keepActive) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
            Text(
                stringResource(if (state.connected) R.string.ws_connected else R.string.ws_connecting),
                style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("connection-state"),
            )
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(when {
                    exempt -> R.string.ws_battery_exempt
                    unsupported -> R.string.ws_battery_manual
                    else -> R.string.ws_battery_hint
                }),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!exempt && !unsupported) {
                TextButton(onClick = {
                    val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.fromParts("package", context.packageName, null))
                    runCatching { request.launch(direct) }.recoverCatching {
                        request.launch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }.onFailure { unsupported = true }
                }, modifier = Modifier.testTag("battery-settings")) { Text(stringResource(R.string.ws_allow_battery)) }
            }
        }
    }
}
