package io.github.tvk.fossslack

import android.content.Context
import kotlinx.serialization.json.*
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.WebStorage
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Only this app's own, explicitly signed-in workspace. Never log session material. */
internal class Session private constructor(
    val token: String,
    val teamId: String,
    val workspaceCookie: String,
    val isNative: Boolean,
) {
    constructor(token: String, teamId: String, workspaceCookie: String) :
        this(token, teamId, workspaceCookie, false)

    companion object {
        fun native(token: String, teamId: String): Session = Session(token, teamId, "", true)
    }

    init {
        require(teamId.matches(Regex("T[A-Z0-9]+")))
        if (isNative) {
            require(workspaceCookie.isEmpty() && !token.startsWith("xoxc-"))
            require(token.length <= 8192 && token.matches(Regex("xox[a-z]+-[A-Za-z0-9._-]{8,4096}")))
        } else {
            require(token.matches(Regex("xoxc-[A-Za-z0-9._-]{8,4096}")))
            require(workspaceCookie.matches(Regex("d=[!-~]{4,8192}")) && ';' !in workspaceCookie)
        }
    }
}

// Tapping the current account should not discard its drafts, scheduled status or push registration.
// Still replace a stale session or an explicit change of sign-in method (e.g. web to native).
internal suspend fun Session.canKeepFor(candidate: Session, account: Account, validate: suspend () -> Account): Boolean {
    if (teamId != candidate.teamId || isNative != candidate.isNative) return false
    if (token == candidate.token && workspaceCookie == candidate.workspaceCookie) return true
    val current = try {
        validate()
    } catch (_: SlackError) {
        return false
    }
    return current.teamId == account.teamId && current.userId == account.userId
}

// The discriminator is encrypted and authenticated, and cannot be a legacy team ID.
private const val NATIVE_RECORD = "native:1"

internal enum class DeliveryMethod { CLOUD, WEBSOCKETS, POLLING }

internal class SessionStore(context: Context) {
    private val prefs = context.getSharedPreferences("private", Context.MODE_PRIVATE)
    // Keep choices across sign-ins, never registration data, message cursors or Active.
    private val choices = context.getSharedPreferences("notification_choices", Context.MODE_PRIVATE)
    private val deliveryAccount get() = prefs.getString("deliveryAccount", null)

    /** Called once the authenticated member is known and the activity can ask for permission. */
    fun initialDelivery(account: Account, push: PushState): DeliveryMethod? {
        if (!prefs.contains("workspace")) return null
        val key = roomHash(account, "delivery")
        if (deliveryAccount != key) prefs.edit().putString("deliveryAccount", key).apply()
        // Existing installations persisted an explicit off, polling or WebSocket choice.
        // Never start a new registration on every resume after a failed test.
        if (prefs.contains("alerts")) {
            if (!choices.contains("$key.method")) {
                preferredDelivery = when {
                    push != PushState.OFF -> DeliveryMethod.CLOUD
                    realTime -> DeliveryMethod.WEBSOCKETS
                    alerts -> DeliveryMethod.POLLING
                    else -> DeliveryMethod.CLOUD
                }
            }
            if (!choices.contains("$key.enabled")) choices.edit().putBoolean("$key.enabled", alerts).apply()
            return null
        }
        return preferredDelivery.takeIf { choices.getBoolean("$key.enabled", true) }
    }

    var preferredDelivery: DeliveryMethod
        get() {
            val saved = choices.getString("$deliveryAccount.method", null)
            return DeliveryMethod.entries.find { it.name == saved } ?: DeliveryMethod.CLOUD
        }
        set(value) {
            val key = deliveryAccount ?: return
            choices.edit().putString("$key.method", value.name).apply()
        }

    var warnOnDisconnect: Boolean
        get() = choices.getBoolean("$deliveryAccount.warn", false)
        set(value) {
            val key = deliveryAccount ?: return
            choices.edit().putBoolean("$key.warn", value).apply()
        }

    // A cold application process must never silently resume forced availability.
    fun endPreviousActiveSession() {
        if (keepActive || activeUntil != null) saveActive(false, null)
    }

    private val alias = "FossSlack.workspace"
    private val store get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    var realTime: Boolean
        get() = prefs.getBoolean("realTime", false)
        set(value) { prefs.edit().putBoolean("realTime", value).apply() }

    val keepActive: Boolean get() = prefs.getBoolean("keepActive", false)
    val activeUntil: Long? get() = prefs.getLong("activeUntil", 0).takeIf { it > 0 }

    fun saveActive(enabled: Boolean, until: Long?) {
        val edit = prefs.edit().putBoolean("keepActive", enabled)
        if (enabled && until != null) edit.putLong("activeUntil", until) else edit.remove("activeUntil")
        edit.apply()
    }

    // Hash local settings by workspace and member so another login cannot inherit them.
    internal fun roomHash(account: Account, room: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val key = "${account.teamId}/${account.userId}/$room"
        return Base64.encodeToString(digest.digest(key.toByteArray()), Base64.NO_WRAP)
    }

    private fun favoriteKey(account: Account, room: String) = "favorite." + roomHash(account, room)

    fun roomPreference(account: Account, room: String): RoomPreference {
        val fields = prefs.getString("notify." + roomHash(account, room), null)?.split('|')
            ?: return RoomPreference()
        val mode = NotifyMode.entries.find { it.name == fields.first() }
        fun stamp(i: Int) = fields.getOrNull(i)?.takeIf { it.matches(Regex("[0-9]{1,14}([.][0-9]{1,9})?")) }
        return RoomPreference(mode, stamp(1), fields.getOrNull(2)?.toIntOrNull() ?: 0, stamp(3))
    }

    fun setRoomPreference(account: Account, room: String, pref: RoomPreference) {
        val key = "notify." + roomHash(account, room)
        if (pref == RoomPreference()) prefs.edit().remove(key).apply()
        else prefs.edit().putString(key, listOf(pref.mode?.name.orEmpty(), pref.order.orEmpty(), pref.mentions, pref.pendingAfter.orEmpty())
            .joinToString("|")).apply()
    }

    fun favorite(account: Account, room: String) = prefs.getBoolean(favoriteKey(account, room), false)

    fun setFavorite(account: Account, room: String, enabled: Boolean) {
        val key = favoriteKey(account, room)
        if (enabled) prefs.edit().putBoolean(key, true).apply() else prefs.edit().remove(key).apply()
    }

    // Keep an ordered list of the same hashed keys, never Slack names or IDs.
    private fun orderKey(account: Account) = "order." + favoriteKey(account, "")

    fun favoriteOrder(account: Account, favorites: Set<String>): List<String> {
        val saved = prefs.getString(orderKey(account), null) ?: return emptyList()
        val rooms = favorites.associateBy { favoriteKey(account, it) }
        return saved.split(',').mapNotNull(rooms::get).distinct()
    }

    fun setFavoriteOrder(account: Account, ids: List<String>) {
        val key = orderKey(account)
        val edit = prefs.edit()
        if (ids.isEmpty()) edit.remove(key)
        else edit.putString(key, ids.joinToString(",") { favoriteKey(account, it) })
        edit.apply()
    }

    var alerts: Boolean
        get() = prefs.getBoolean("alerts", false)
        set(value) {
            deliveryAccount?.let { choices.edit().putBoolean("$it.enabled", value).apply() }
            if (value == alerts && prefs.contains("alerts")) return
            val update = prefs.edit().putBoolean("alerts", value)
            prefs.all.keys.filter { it.startsWith("seen.") }.forEach { update.remove(it) }
            if (value) update.putLong("since", System.currentTimeMillis()) else update.remove("since").remove("realTime")
            update.apply()
        }

    // Only timestamps and hashed room identifiers are needed to catch up after a process restart.
    fun alertTracker(): Alerts {
        val now = System.currentTimeMillis()
        val since = prefs.getLong("since", now).coerceIn(now - 86_400_000L, now)
        fun key(id: String): String {
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
            return "seen." + Base64.encodeToString(hash, Base64.NO_WRAP)
        }
        return Alerts(
            since.toBigDecimal().movePointLeft(3).toPlainString(),
            load = { prefs.getString(key(it), null) },
            save = { id, ts -> if (alerts) prefs.edit().putString(key(id), ts).apply() },
        )
    }

    fun save(session: Session) {
        val key = store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val record = if (session.isNative) {
            listOf(NATIVE_RECORD, session.teamId, session.token)
        } else {
            listOf(session.teamId, session.token, session.workspaceCookie)
        }
        val data = cipher.iv + cipher.doFinal(record.joinToString("\n").toByteArray())
        // Preferences scoped to a workspace and user can stay. Never transfer an
        // old account's scheduled status, background service or alert cursors.
        val replace = prefs.edit().remove("scheduled").remove("push").remove("keepActive").remove("activeUntil")
            .remove("realTime").remove("deliveryAccount")
            .remove("alerts").remove("since").putString("workspace", Base64.encodeToString(data, Base64.NO_WRAP))
        prefs.all.keys.filter { it.startsWith("seen.") }.forEach { replace.remove(it) }
        check(replace.commit())
    }

    fun load(): Session? {
        val encoded = prefs.getString("workspace", null) ?: return null
        val data = Base64.decode(encoded, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, store.getKey(alias, null) as SecretKey, GCMParameterSpec(128, data, 0, 12))
        val plain = cipher.doFinal(data, 12, data.size - 12).decodeToString()
        val fields = plain.split('\n', limit = 4)
        require(fields.size == 3)
        return if (fields[0] == NATIVE_RECORD) Session.native(token = fields[2], teamId = fields[1])
        else Session(token = fields[1], teamId = fields[0], workspaceCookie = fields[2])
    }

    /** Bind the FCM address to exactly this login, even for two people on one team. */
    fun savePush(session: Session, value: PushRegistration?) {
        if (value == null) {
            check(prefs.edit().remove("push").commit())
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, store.getKey(alias, null) as SecretKey)
        cipher.updateAAD(("push:" + session.token).toByteArray())
        val plain = listOf(value.checkedAt, value.deviceId, value.token).joinToString("\n")
        val data = cipher.iv + cipher.doFinal(plain.toByteArray())
        check(prefs.edit().putString("push", Base64.encodeToString(data, Base64.NO_WRAP)).commit())
    }

    fun loadPush(session: Session): PushRegistration? {
        val encoded = prefs.getString("push", null) ?: return null
        return runCatching {
            val data = Base64.decode(encoded, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, store.getKey(alias, null) as SecretKey, GCMParameterSpec(128, data, 0, 12))
            cipher.updateAAD(("push:" + session.token).toByteArray())
            val (time, device, token) = cipher.doFinal(data, 12, data.size - 12).decodeToString().split('\n')
            PushRegistration(token, device, time.toLong())
        }.getOrNull()
    }

    fun schedule(value: ScheduledStatus?) {
        if (value == null) {
            if (!prefs.edit().remove("scheduled").commit()) throw SlackError("schedule_failed")
            return
        }
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, store.getKey(alias, null) as SecretKey)
            cipher.updateAAD("scheduled".toByteArray())
            val plain = value.startsAt.toString() + "\n" + value.status.payload()
            val data = cipher.iv + cipher.doFinal(plain.toByteArray())
            check(prefs.edit().putString("scheduled", Base64.encodeToString(data, Base64.NO_WRAP)).commit())
        } catch (_: Exception) {
            throw SlackError("schedule_failed")
        }
    }

    fun scheduled(): ScheduledStatus? {
        val encoded = prefs.getString("scheduled", null) ?: return null
        return runCatching {
            val data = Base64.decode(encoded, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, store.getKey(alias, null) as SecretKey, GCMParameterSpec(128, data, 0, 12))
            cipher.updateAAD("scheduled".toByteArray())
            val plain = cipher.doFinal(data, 12, data.size - 12).decodeToString()
            ScheduledStatus(Json.parseToJsonElement(plain.substringAfter('\n')).jsonObject.toStatus(),
                plain.substringBefore('\n').toLong())
        }.getOrNull()
    }

    fun clear() {
        prefs.edit().clear().apply()
        runCatching { store.deleteEntry(alias) }
        clearBrowser()
    }

    fun clearBrowser() {
        CookieManager.getInstance().removeAllCookies { CookieManager.getInstance().flush() }
        WebStorage.getInstance().deleteAllData()
        android.webkit.WebViewDatabase.getInstance(appContext).clearHttpAuthUsernamePassword()
    }

    private val appContext = context.applicationContext
}
