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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

private fun Context.exempt(): Boolean =
    getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true

@Composable
internal fun CloudPushSettings(state: Screen, actions: Actions) {
    val push = state.push
    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
    Setting(
        stringResource(R.string.ws_push_title), stringResource(R.string.ws_push_hint),
        push.enabled, "cloud-push", actions::cloudPush,
    )
    val result = when (push) {
        PushState.OFF -> return
        PushState.TESTING -> R.string.ws_push_testing
        PushState.VERIFIED -> R.string.ws_push_verified
        PushState.UNAVAILABLE -> R.string.ws_push_unavailable
        PushState.REGISTRATION_FAILED -> R.string.ws_push_registration_failed
        PushState.SLACK_REJECTED -> R.string.ws_push_slack_rejected
        PushState.SESSION_UNSUPPORTED -> R.string.ws_push_session
        PushState.TIMEOUT -> R.string.ws_push_timeout
        PushState.FAILED -> R.string.ws_push_failed
    }
    val message = stringResource(result)
    Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
        Text(
            if (push.enabled) message else stringResource(R.string.ws_push_fallback, message),
            modifier = Modifier.testTag("cloud-push-state").semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium,
            color = if (push.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
        )
        if (!push.enabled && push != PushState.SESSION_UNSUPPORTED) {
            TextButton(onClick = { actions.cloudPush(true) }, modifier = Modifier.testTag("cloud-push-retry")) {
                Text(stringResource(R.string.ws_push_retry))
            }
        } else if (push == PushState.VERIFIED && state.keepActive) {
            Text(
                stringResource(R.string.ws_push_active), Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun RealTimeSettings(state: Screen, actions: Actions) {
    val context = LocalContext.current
    var exempt by remember { mutableStateOf(context.exempt()) }
    var unsupported by remember { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        exempt = context.exempt()
    }
    val push = state.alerts && state.push.enabled
    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
    Setting(
        stringResource(R.string.ws_live_alerts),
        stringResource(if (push && !state.realTime) R.string.ws_push_live_disabled else R.string.ws_live_hint),
        state.realTime, "real-time", actions::realTime, enabled = !push,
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
