package io.github.tvk.fossslack

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.util.Locale

internal enum class Language(val tag: String, val nativeName: String) {
    SYSTEM("", ""), ENGLISH("en", "English"), GERMAN("de", "Deutsch"),
    FRENCH("fr", "Français"), SPANISH("es", "Español");

    @Composable fun label() = if (this == SYSTEM) stringResource(R.string.follow_system) else nativeName
}

internal fun Context.selectedLanguage(): Language {
    val tag = if (Build.VERSION.SDK_INT >= 33) {
        getSystemService(LocaleManager::class.java)?.applicationLocales?.get(0)?.language
    } else getSharedPreferences("appearance", Context.MODE_PRIVATE).getString("language", null)
    return Language.entries.firstOrNull { it.tag == tag } ?: Language.SYSTEM
}

// Android 13+ applies the per-app locale to activities and services itself.
// Older Android versions need a localized context at both entry points.
internal fun Context.localized(): Context {
    if (Build.VERSION.SDK_INT >= 33) return this
    val language = selectedLanguage()
    if (language == Language.SYSTEM) return this
    val config = Configuration(resources.configuration)
    config.setLocale(Locale.forLanguageTag(language.tag))
    return createConfigurationContext(config)
}

internal fun Activity.selectLanguage(language: Language) {
    if (language == selectedLanguage()) return
    if (Build.VERSION.SDK_INT >= 33) {
        requireNotNull(getSystemService(LocaleManager::class.java)).applicationLocales =
            LocaleList.forLanguageTags(language.tag)
    } else {
        getSharedPreferences("appearance", Context.MODE_PRIVATE).edit()
            .putString("language", language.tag.ifEmpty { null }).apply()
        application.refreshAlertLanguage()
        recreate()
    }
}

@Composable
internal fun LanguagePicker() {
    val context = LocalContext.current
    val host = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().first()
    }
    val selected = remember(host, LocalConfiguration.current) { host.selectedLanguage() }
    var open by remember { mutableStateOf(false) }
    val title = stringResource(R.string.language)
    Surface(shape = RoundedCornerShape(20.dp)) {
        Row(
            Modifier.fillMaxWidth().testTag("language").clickable { open = true }.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Translate, null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(selected.label(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.Rounded.ArrowDropDown, null)
        }
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                for (choice in Language.entries) {
                    val chosen = selected == choice
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 52.dp)
                            .testTag("language-" + choice.tag.ifBlank { "system" })
                            .selectable(chosen, role = Role.RadioButton) {
                                open = false
                                host.selectLanguage(choice)
                            },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        RadioButton(selected = chosen, onClick = null)
                        Text(choice.label(), style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
internal fun Room.localizedPreview(): String {
    val suffix = previewParts.fallback?.let { stringResource(it) }.orEmpty()
    val content = if (preview.isNotEmpty() && suffix.isNotEmpty()) "$preview $suffix" else preview + suffix
    return if (previewParts.mine) stringResource(R.string.own_preview, content) else content
}
