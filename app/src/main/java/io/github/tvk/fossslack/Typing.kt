package io.github.tvk.fossslack

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class Typist(val room: String, val user: String, val thread: String? = null)

/** Slack emits typing pulses, not a matching stop. Only keep ephemeral UI state for visible chats. */
internal class TypingTracker(private val render: (Set<Typist>) -> Unit) {
    private val timers = linkedMapOf<Typist, Job>()

    fun pulse(scope: CoroutineScope, person: Typist) {
        val existing = timers.remove(person)
        existing?.cancel()
        timers[person] = scope.launch {
            delay(6_000)
            timers.remove(person)
            render(timers.keys.toSet())
        }
        if (existing == null) render(timers.keys.toSet())
    }

    fun posted(room: String, user: String, thread: String?) {
        val timer = timers.remove(Typist(room, user, thread)) ?: return
        timer.cancel()
        render(timers.keys.toSet())
    }

    fun clear() {
        if (timers.isEmpty()) return
        timers.values.forEach { it.cancel() }
        timers.clear()
        render(emptySet())
    }
}

@Composable
internal fun typingLabel(state: Screen, room: Room, thread: String? = null): String? {
    if (state.typing.isEmpty()) return null
    val users = state.typing.filter { it.room == room.id && it.thread == thread }
    if (users.isEmpty()) return null
    if (users.size == 1 && room.id.startsWith('D')) return stringResource(R.string.typing_dm)
    val contacts = state.inbox?.contacts.orEmpty()
    val names = users.take(2).mapNotNull { person ->
        contacts.find { it.id == person.user }?.name?.takeIf { it.isNotBlank() }
    }
    return when {
        users.size == 1 && names.size == 1 -> stringResource(R.string.typing_one, names.first())
        users.size == 1 -> stringResource(R.string.typing_unknown)
        users.size == 2 && names.size == 2 -> stringResource(R.string.typing_pair, names[0], names[1])
        else -> stringResource(R.string.typing_many)
    }
}
