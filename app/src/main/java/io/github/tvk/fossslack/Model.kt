package io.github.tvk.fossslack

import androidx.annotation.StringRes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

data class Account(val team: String, val teamId: String, val user: String, val userId: String)
data class Contact(val id: String, val name: String, val handle: String = "")
data class UiError(@StringRes val resource: Int, val code: String? = null)
data class PreviewParts(val mine: Boolean = false, @StringRes val fallback: Int? = null)
enum class NotifyMode { ALL, MENTIONS, MUTED }
data class Room(
    val id: String,
    val title: String,
    val direct: Boolean,
    val unread: Int = 0,
    val mentions: Int = 0,
    val lastRead: String = "0",
    val latest: String = "0",
    val mentionsKnown: Boolean = true,
    val preview: String = "",
    val avatarUrl: String? = null,
    val unreadExact: Boolean = true,
    val previewParts: PreviewParts = PreviewParts(),
    val slackNotifyMode: NotifyMode = NotifyMode.ALL,
    val notifyOverride: NotifyMode? = null,
    val lastMention: String = "0",
    val mentionOrder: String? = null,
    val memberId: String? = null,
    val statusEmoji: String = "",
    val memberActive: Boolean? = null,
) {
    val notifyMode get() = notifyOverride ?: slackNotifyMode
    val hasPreview get() = preview.isNotBlank() || previewParts.fallback != null
}
data class Message(
    val id: String,
    val author: String,
    val text: String,
    val mine: Boolean,
    val mentionsMe: Boolean = false,
    val replyCount: Int = 0,
    val threadTs: String? = null,
    val images: List<SlackImage> = emptyList(),
    val markup: SlackMarkup? = null,
    val avatarUrl: String? = null,
    val authorId: String? = null,
    val reactions: List<MessageReaction> = emptyList(),
    val pinned: Boolean = false,
    val editSource: String? = null,
)
enum class Presence { AUTO, AWAY, ACTIVE }
internal data class PresenceStatus(val mode: Presence, val active: Boolean)

/** Requests a presence check after a hello or a successfully sent activity signal. */
internal interface PresenceConnection {
    val connected: kotlinx.coroutines.flow.StateFlow<Boolean>? get() = null
    val selfPresence: kotlinx.coroutines.flow.StateFlow<Boolean?>? get() = null
    val memberPresence: kotlinx.coroutines.flow.StateFlow<Map<String, Boolean>>? get() = null
    fun observeSelf(userId: String) {}
    fun observeMembers(userIds: Set<String>) {}
    fun foreground(visible: Boolean) {}
    fun networkChanged() {}
    val events: Flow<kotlinx.serialization.json.JsonObject> get() = emptyFlow()
    val changes: Flow<String> get() = emptyFlow()
    suspend fun connect(onConnected: () -> Unit)
    fun userInteraction() {}
    fun reportFocus() {}
    fun keepActive(enabled: Boolean) {}
}

data class Inbox(
    val rooms: List<Room>,
    val presence: Presence,
    val active: Boolean,
    val contacts: List<Contact> = emptyList(),
    val avatarUrl: String? = null,
)

fun interface Rpc {
    suspend fun call(method: String, args: Map<String, String>): kotlinx.serialization.json.JsonObject
}

internal interface Slack {
    val discovery: Discovery? get() = null
    val profile: Profile? get() = null
    val connection: PresenceConnection? get() = null
    suspend fun account(): Account
    suspend fun inbox(forcePresence: Boolean = false): Inbox
    suspend fun preview(roomId: String): Room? = null
    fun liveMessage(row: kotlinx.serialization.json.JsonObject, me: String): Message? = null
    suspend fun openDirect(userId: String): Room
    suspend fun history(roomId: String, after: String? = null): List<Message> // oldest first, id is Slack ts
    /** Parent when returned by Slack, followed by replies in chronological order. */
    suspend fun replies(roomId: String, threadTs: String, after: String? = null): List<Message>
    suspend fun send(roomId: String, text: String, threadTs: String? = null)
    suspend fun changeMessage(roomId: String, message: Message, action: MessageAction): Message? =
        throw SlackError("unknown_method")
    suspend fun upload(roomId: String, text: String, threadTs: String?, files: List<UploadAttachment>): Unit =
        throw SlackError("unknown_method")
    suspend fun command(command: SlashCommand): CommandReceipt = throw SlackError("unknown_method")
    suspend fun mark(roomId: String, timestamp: String)
    suspend fun presence(value: Presence)
    suspend fun refreshPresence(): PresenceStatus
}

open class SlackError(val code: String, val retrySeconds: Int? = null) : Exception(code)

enum class DeliveryTest { IDLE, COUNTDOWN, WAITING, RECEIVED, TIMEOUT, FAILED, BLOCKED }

enum class PushState {
    OFF, TESTING, VERIFIED, UNAVAILABLE, REGISTRATION_FAILED, SLACK_REJECTED, SESSION_UNSUPPORTED, TIMEOUT, FAILED;

    val enabled get() = this == TESTING || this == VERIFIED
}

data class Screen(
    val account: Account? = null,
    val inbox: Inbox? = null,
    val room: Room? = null,
    val messages: List<Message> = emptyList(),
    val typing: Set<Typist> = emptySet(),
    val changingMessage: String? = null,
    val loading: Boolean = false,
    val sending: Boolean = false,
    val alerts: Boolean = false,
    val error: UiError? = null,
    val draft: String = "",
    val attachments: List<UploadAttachment> = emptyList(),
    val pendingCommand: SlashCommand? = null,
    val commandReceipt: CommandReceipt? = null,
    val checkingLogin: Boolean = true,
    /** In a thread, [messages] contains only the replies to this parent. */
    val thread: Message? = null,
    val status: ProfileStatus? = null,
    val scheduled: ScheduledStatus? = null,
    val savingStatus: Boolean = false,
    val statusPresets: List<StatusPreset> = emptyList(),
    val loadingPresets: Boolean = false,
    val refreshing: Boolean = false,
    val favorites: Set<String> = emptySet(),
    val favoriteOrder: List<String> = emptyList(),
    val realTime: Boolean = false,
    val warnOnDisconnect: Boolean = false,
    val push: PushState = PushState.OFF,
    val deliveryTest: DeliveryTest = DeliveryTest.IDLE,
    val connected: Boolean = false,
    val livePresence: Boolean? = null,
    /** A local request, independent of Slack's reported availability. */
    val keepActive: Boolean = false,
    /** Local wall-clock deadline, in milliseconds. Null for indefinite Active or when disabled. */
    val activeUntil: Long? = null,
)

internal val Screen.backgroundPolling get() = alerts && push != PushState.VERIFIED
internal val Screen.needsService get() = backgroundPolling || keepActive
internal val Screen.liveInBackground get() = (backgroundPolling && realTime) || keepActive
internal val Screen.needsDisconnectWarning get() = warnOnDisconnect && liveInBackground && !connected

// Prefer Slack's own live events while subscribed. The Web API also reports
// manual Away and remains the fallback before hello and on unsupported workspaces.
internal val Screen.available: Boolean?
    get() = when {
        inbox?.presence == Presence.AWAY -> false
        connected && livePresence != null -> livePresence
        else -> inbox?.active
    }

/** Before the first drag, existing favorites keep their chronological order. */
internal fun Screen.orderedFavorites(): List<String> {
    val current = inbox?.rooms.orEmpty().filter { it.id in favorites }
    val remaining = current.mapTo(mutableSetOf()) { it.id }
    val ranked = favoriteOrder.filter { remaining.remove(it) }
    return ranked + current.filter { it.id in remaining }
        .sortedByDescending { (it.regular()?.latest ?: it.latest).toBigDecimalOrNull() }.map { it.id }
}

interface Actions {
    fun discovery(account: Account): Discovery? = null
    fun userInteraction() {}
    fun loadStatus() {}
    fun loadStatusPresets() {}
    fun saveStatus(status: ProfileStatus, startsAt: Long) {}
    fun cancelScheduledStatus() {}
    fun login()
    suspend fun savedAccounts(): List<SavedAccount> = emptyList()
    suspend fun forgetAccount(id: String) {}
    fun switchAccount(id: String) { login() }
    fun logout()
    fun open(room: Room)
    fun openThread(message: Message)
    fun back()
    fun refresh()
    fun draft(text: String)
    fun addAttachments(files: List<UploadAttachment>) {}
    fun removeAttachment(file: UploadAttachment) {}
    fun send()
    fun changeMessage(message: Message, action: MessageAction) {}
    fun confirmCommand(command: SlashCommand) {}
    fun dismissCommand() {}
    fun setPresence(value: Presence, activeMinutes: Int? = null)
    fun alerts(enabled: Boolean)
    fun realTime(enabled: Boolean) {}
    fun warnOnDisconnect(enabled: Boolean) {}
    fun cloudPush(enabled: Boolean) {}
    fun testPush() {}
    fun toggleFavorite(room: Room) {}
    fun setNotifyMode(room: Room, mode: NotifyMode?) {}
    fun moveFavorite(roomId: String, beforeId: String?) {}
    fun dismissError()
    fun startDirect(contact: Contact)
}
