package io.github.tvk.fossslack

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val Day = lightColorScheme(
    primary = Color(0xff006c5b), onPrimary = Color.White,
    primaryContainer = Color(0xffc7f5e5), onPrimaryContainer = Color(0xff005344),
    secondaryContainer = Color(0xffdce9ff), onSecondaryContainer = Color(0xff264874),
    tertiaryContainer = Color(0xffffe2cf), onTertiaryContainer = Color(0xff8a401f),
    background = Color(0xfff6f9f8), onBackground = Color(0xff162a2d),
    surface = Color.White, onSurface = Color(0xff162a2d),
    surfaceVariant = Color(0xffe6eeed), onSurfaceVariant = Color(0xff526664),
    outlineVariant = Color(0xffd8e2e0),
)
private val Night = darkColorScheme(
    primary = Color(0xff71dfbf), onPrimary = Color(0xff00382c),
    primaryContainer = Color(0xff064e41), onPrimaryContainer = Color(0xffadf4de),
    secondaryContainer = Color(0xff233e60), onSecondaryContainer = Color(0xffbfd8ff),
    tertiaryContainer = Color(0xff68351b), onTertiaryContainer = Color(0xffffd6bd),
    background = Color(0xff0f191b), onBackground = Color(0xffe7f2ef),
    surface = Color(0xff182426), onSurface = Color(0xffe7f2ef),
    surfaceVariant = Color(0xff243335), onSurfaceVariant = Color(0xffadbfbb),
    outlineVariant = Color(0xff324244),
)

internal fun appColors(dark: Boolean) = if (dark) Night else Day

@Composable
internal fun FossSlackScreen(
    state: Screen, actions: Actions, appearance: ThemePreference = rememberThemePreference(),
) {
    MaterialTheme(colorScheme = appColors(appearance.mode.isDark(isSystemInDarkTheme()))) {
        key(state.account?.teamId, state.account?.userId) {
            AccountScreen(state, actions, appearance)
        }
    }
}

private enum class Page { WORKSPACE, ACCOUNT, NEW_DM, STATUS }

@Composable
private fun AccountScreen(state: Screen, actions: Actions, appearance: ThemePreference) {
    var page by rememberSaveable { mutableStateOf(Page.WORKSPACE) }
    var statusOrigin by rememberSaveable { mutableStateOf(Page.WORKSPACE) }
    fun openStatus() {
        statusOrigin = page
        page = Page.STATUS
    }
    fun goBack() {
        page = if (page == Page.STATUS) statusOrigin else Page.WORKSPACE
    }
    val room = state.room
    val account = state.account
    val pages = rememberSaveableStateHolder()
    LaunchedEffect(account?.teamId, account?.userId) { if (account != null) actions.loadStatus() }
    LaunchedEffect(room?.id) { if (room != null) page = Page.WORKSPACE }
    BackHandler(enabled = account != null && (room != null || page != Page.WORKSPACE)) {
        if (room != null) actions.back() else goBack()
    }
    Surface(color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().imePadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            state.error?.let { problem ->
                Surface(color = MaterialTheme.colorScheme.errorContainer) {
                    Row(
                        Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(start = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (problem.code == null) stringResource(problem.resource)
                            else stringResource(problem.resource, problem.code),
                            Modifier.weight(1f).padding(vertical = 8.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 4, overflow = TextOverflow.Ellipsis,
                        )
                        Tool("dismiss-error", stringResource(R.string.chat_dismiss_error), Icons.Rounded.Close, actions::dismissError)
                    }
                }
            }
            Box(Modifier.weight(1f).widthIn(max = 720.dp).fillMaxWidth()) {
                when {
                    account == null && state.checkingLogin -> Loading()
                    account == null -> Welcome(actions::login)
                    room != null -> key(room.id) { Conversation(room, state, actions) }
                    page == Page.ACCOUNT -> pages.SaveableStateProvider("settings") {
                        Preferences(account, state, actions, appearance, editStatus = ::openStatus, back = ::goBack)
                    }
                    page == Page.STATUS -> StatusEditor(state, actions, back = ::goBack)
                    page == Page.NEW_DM -> ContactPicker(
                        account, state.inbox?.contacts.orEmpty(),
                        interaction = actions::userInteraction,
                        back = { page = Page.WORKSPACE },
                        select = {
                            page = Page.WORKSPACE
                            actions.startDirect(it)
                        },
                    )
                    else -> pages.SaveableStateProvider("workspace") {
                        Workspace(account, state, actions,
                            preferences = { page = Page.ACCOUNT },
                            compose = { page = Page.NEW_DM },
                            editStatus = ::openStatus,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Welcome(login: () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(28.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(painterResource(R.drawable.ic_logo), null, Modifier.size(88.dp), tint = Color.Unspecified)
        Spacer(Modifier.height(20.dp))
        Text(stringResource(R.string.app_name), fontSize = 42.sp, lineHeight = 48.sp, letterSpacing = (-1.6).sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text(
            stringResource(R.string.chat_welcome),
            style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(40.dp))
        Button(
            onClick = login,
            modifier = Modifier.testTag("login").fillMaxWidth().heightIn(min = 56.dp),
            shape = RoundedCornerShape(18.dp),
        ) {
            Text(stringResource(R.string.chat_sign_in_with_slack), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.width(10.dp))
            Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, Modifier.size(20.dp))
        }
        Spacer(Modifier.height(16.dp))
        Text(
            stringResource(R.string.chat_sign_in_notice),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
        LanguagePicker()
    }
}

@Composable
internal fun Tool(tag: String, description: String, image: ImageVector, action: () -> Unit) {
    IconButton(onClick = action, modifier = Modifier.testTag(tag)) { Icon(image, description) }
}

@Composable
internal fun Bar(
    title: String, back: () -> Unit, refresh: (() -> Unit)? = null, subtitle: String? = null,
    extraAction: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Tool("back", stringResource(R.string.chat_back), Icons.AutoMirrored.Rounded.ArrowBack, back)
        Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
            Text(
                title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) Text(
                subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        extraAction?.invoke()
        if (refresh != null) Tool("refresh", stringResource(R.string.chat_refresh), Icons.Rounded.Refresh, refresh)
    }
}

@Composable
internal fun Avatar(
    name: String, modifier: Modifier = Modifier, url: String? = null,
) {
    val palette = MaterialTheme.colorScheme
    val pictures = LocalPictures.current
    var bitmap by remember(pictures, url) { mutableStateOf<Bitmap?>(null) }
    if (pictures != null && !url.isNullOrBlank()) {
        LaunchedEffect(pictures, url) { bitmap = pictures.load(url, 128) }
    }
    val (bg, fg) = when (Math.floorMod(name.hashCode(), 3)) {
        0 -> palette.primaryContainer to palette.onPrimaryContainer
        1 -> palette.secondaryContainer to palette.onSecondaryContainer
        else -> palette.tertiaryContainer to palette.onTertiaryContainer
    }
    Box(modifier.clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
        val photo = bitmap
        if (photo != null) {
            Image(photo.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            val initials = remember(name) {
                val parts = name.trim().ifEmpty { "?" }.split(Regex("\\s+"))
                listOfNotNull(parts.first(), parts.last().takeIf { parts.size > 1 })
                    .joinToString("") { it.substring(0, it.offsetByCodePoints(0, 1)) }.uppercase()
            }
            Text(initials, style = MaterialTheme.typography.titleMedium, color = fg, maxLines = 1)
        }
    }
}

@Composable
internal fun Loading() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 3.dp)
    }
}

@Composable
internal fun Empty(text: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
