package io.github.tvk.fossslack

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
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
private fun DeliveryOption(title: Int, hint: Int, selected: Boolean, tag: String, choose: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().testTag(tag).selectable(selected, role = Role.RadioButton) {
            if (!selected) choose()
        }.padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.weight(1f)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(hint), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun NotificationSettings(state: Screen, actions: Actions) {
    Setting(
        stringResource(R.string.ws_background_alerts), stringResource(R.string.ws_background_hint),
        state.alerts, "alerts", actions::alerts,
    )
    if (state.alerts) {
        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
        Text(
            stringResource(R.string.delivery_method), Modifier.padding(start = 16.dp, top = 14.dp),
            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge,
        )
        Column(Modifier.selectableGroup()) {
            val cloud = state.push.enabled
            DeliveryOption(R.string.ws_push_title, R.string.ws_push_hint, cloud, "cloud-push") {
                actions.cloudPush(true)
            }
            PushStatus(state, actions)
            DeliveryOption(R.string.ws_live_alerts, R.string.ws_live_hint, !cloud && state.realTime, "real-time") {
                if (state.push != PushState.OFF) actions.cloudPush(false)
                actions.realTime(true)
            }
            DeliveryOption(R.string.delivery_checks, R.string.delivery_checks_hint, !cloud && !state.realTime, "regular-checks") {
                if (state.push != PushState.OFF) actions.cloudPush(false)
                actions.realTime(false)
            }
        }
    }
    if (state.keepActive || state.realTime) ConnectionSettings(state)
}

@Composable
private fun PushStatus(state: Screen, actions: Actions) {
    val push = state.push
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
    Column(Modifier.padding(start = 54.dp, end = 16.dp, bottom = 8.dp)) {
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
        if (push == PushState.VERIFIED) {
            val testing = state.deliveryTest in setOf(DeliveryTest.COUNTDOWN, DeliveryTest.WAITING)
            val label = when (state.deliveryTest) {
                DeliveryTest.IDLE -> null
                DeliveryTest.COUNTDOWN -> R.string.delivery_countdown
                DeliveryTest.WAITING -> R.string.delivery_wait
                DeliveryTest.RECEIVED -> R.string.delivery_received
                DeliveryTest.FAILED -> R.string.delivery_failed
                DeliveryTest.TIMEOUT -> R.string.delivery_timeout
                DeliveryTest.BLOCKED -> R.string.delivery_blocked
            }
            OutlinedButton(
                onClick = actions::testPush, enabled = !testing,
                modifier = Modifier.padding(top = 8.dp).testTag("test-push"),
            ) { Text(stringResource(R.string.delivery_test)) }
            if (label != null) {
                Text(
                    stringResource(label),
                    Modifier.padding(top = 4.dp).testTag("test-push-result").semantics { liveRegion = LiveRegionMode.Polite },
                    color = if (testing || state.deliveryTest == DeliveryTest.RECEIVED) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun ConnectionSettings(state: Screen) {
    val context = LocalContext.current
    var exempt by remember { mutableStateOf(context.exempt()) }
    var unsupported by remember { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        exempt = context.exempt()
    }
    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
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
