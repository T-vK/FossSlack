package io.github.tvk.fossslack

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

internal enum class ThemeMode(@StringRes val title: Int) {
    BRIGHT(R.string.ws_bright), DARK(R.string.ws_dark), SYSTEM(R.string.ws_system);

    fun isDark(systemDark: Boolean): Boolean = when (this) {
        BRIGHT -> false
        DARK -> true
        SYSTEM -> systemDark
    }
}

/** Device preference, independent of the current Slack session. */
internal class ThemePreference(context: Context) {
    private val prefs = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
    private val saved = prefs.getString("theme", null)
    var mode by mutableStateOf(ThemeMode.entries.firstOrNull { it.name == saved } ?: ThemeMode.SYSTEM)
        private set

    fun select(value: ThemeMode) {
        mode = value
        prefs.edit().putString("theme", value.takeUnless { it == ThemeMode.SYSTEM }?.name).apply()
    }
}

@Composable
internal fun rememberThemePreference(): ThemePreference {
    val context = LocalContext.current
    return remember(context) { ThemePreference(context) }
}

@Composable
internal fun ThemePicker(appearance: ThemePreference) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.ws_theme), style = MaterialTheme.typography.titleMedium)
            Row(
                Modifier.fillMaxWidth().selectableGroup().background(colors.surfaceVariant, RoundedCornerShape(15.dp))
                    .padding(4.dp),
            ) {
                for (choice in ThemeMode.entries) {
                    val selected = appearance.mode == choice
                    val tint = if (selected) colors.onPrimary else colors.onSurfaceVariant
                    val icon = when (choice) {
                        ThemeMode.BRIGHT -> Icons.Rounded.LightMode
                        ThemeMode.DARK -> Icons.Rounded.DarkMode
                        ThemeMode.SYSTEM -> Icons.Rounded.BrightnessAuto
                    }
                    Column(
                        Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                            .background(if (selected) colors.primary else colors.surfaceVariant)
                            .testTag("theme-${choice.name.lowercase()}")
                            .selectable(selected, role = Role.RadioButton, onClick = { appearance.select(choice) })
                            .padding(vertical = 9.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(icon, null, Modifier.size(20.dp), tint = tint)
                        Text(stringResource(choice.title), color = tint, style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}
