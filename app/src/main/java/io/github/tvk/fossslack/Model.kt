package io.github.tvk.fossslack

data class Account(val team: String, val teamId: String, val user: String, val userId: String)
data class Contact(val id: String, val name: String)
data class Room(
    val id: String,
    val title: String,
    val direct: Boolean,
    val unread: Int = 0,
    val mentions: Int = 0,
    val lastRead: String = "0",
    val latest: String = "0",
    val mentionsKnown: Boolean = true,
)
data class Message(val id: String, val author: String, val text: String, val mine: Boolean, val mentionsMe: Boolean = false)
enum class Presence { AUTO, AWAY }
data class Inbox(
    val rooms: List<Room>,
    val presence: Presence,
    val active: Boolean,
    val contacts: List<Contact> = emptyList(),
)

fun interface Rpc {
    suspend fun call(method: String, args: Map<String, String>): kotlinx.serialization.json.JsonObject
}

interface Slack {
    suspend fun account(): Account
    suspend fun inbox(): Inbox
    suspend fun openDirect(userId: String): Room
    suspend fun history(roomId: String, after: String? = null): List<Message> // oldest first, id is Slack ts
    suspend fun send(roomId: String, text: String)
    suspend fun mark(roomId: String, timestamp: String)
    suspend fun presence(value: Presence)
}

class SlackError(val code: String, val retrySeconds: Int? = null) : Exception(code)

data class Screen(
    val account: Account? = null,
    val inbox: Inbox? = null,
    val room: Room? = null,
    val messages: List<Message> = emptyList(),
    val loading: Boolean = false,
    val sending: Boolean = false,
    val alerts: Boolean = false,
    val error: String? = null,
    val draft: String = "",
    val checkingLogin: Boolean = true,
)

interface Actions {
    fun login()
    fun logout()
    fun open(room: Room)
    fun back()
    fun refresh()
    fun draft(text: String)
    fun send()
    fun setPresence(value: Presence)
    fun alerts(enabled: Boolean)
    fun dismissError()
    fun startDirect(contact: Contact)
}
