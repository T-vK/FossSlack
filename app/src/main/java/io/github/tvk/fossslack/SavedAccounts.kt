package io.github.tvk.fossslack

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.serialization.json.*
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal fun workspaceHost(workspace: String): String? =
    loginUrl(workspace)?.substringAfter("https://")?.substringBefore('/')

private fun accountId(workspace: String, email: String): String {
    val identity = workspace + "\n" + email.trim().lowercase()
    val hash = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
    return Base64.getUrlEncoder().withoutPadding().encodeToString(hash)
}

/** May be incomplete while signing in manually. Only save validates a complete identity. */
internal class LoginDetails(val workspace: String, val email: String, val password: String = "") {
    val id get() = accountId(workspaceHost(workspace).orEmpty(), email)
    override fun toString() = "LoginDetails(<redacted>)"
}

/** Sign-in picker entry. Passwords are read separately only on explicit submission. */
class SavedAccount(
    val id: String, val workspace: String, val email: String, val hasPassword: Boolean = true,
)

/** Independent of the current Slack session. Call from an IO dispatcher.
 * The encrypted index includes separately sealed passwords so listing sign-ins
 * never decrypts a password. One committed value keeps index and secrets atomic.
 */
internal class SavedAccounts(context: Context, namespace: String = "v1") {
    private val alias = "FossSlack.savedAccounts.$namespace"
    private val prefs = context.getSharedPreferences(alias, Context.MODE_PRIVATE)
    private val store get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private companion object {
        val lock = Any() // Serialize read-modify-write even across activity recreation.
        const val INDEX = "accounts"
        const val IV_BYTES = 12
    }

    fun list(): List<SavedAccount> = synchronized(lock) {
        index().map { (id, value) -> summary(id, value.jsonObject) }
    }

    fun read(id: String): LoginDetails? = synchronized(lock) {
        val entry = index()[id]?.jsonObject ?: return null
        val account = summary(id, entry)
        val password = if (account.hasPassword) unseal(id, entry.getValue("secret").jsonPrimitive.content) else ""
        LoginDetails(account.workspace, account.email, password)
    }

    fun save(details: LoginDetails) = synchronized(lock) {
        require(details.workspace.isNotBlank())
        val workspace = requireNotNull(workspaceHost(details.workspace))
        val email = details.email.trim()
        require(email.matches(Regex("""[^@\s\p{Cntrl}]+@[^@\s\p{Cntrl}]+""")))
        val records = index()
        val id = details.id
        val entry = buildJsonObject {
            put("workspace", workspace)
            put("email", email)
            if (details.password.isNotEmpty()) put("secret", seal(id, details.password))
        }
        write(JsonObject(records + (id to entry)))
    }

    fun forget(id: String) = synchronized(lock) {
        val records = index()
        if (id in records) {
            if (records.size == 1) forgetAll() else write(JsonObject(records - id))
        }
    }

    /** Explicit reset also works if a device has lost its Keystore entry. */
    fun forgetAll() = synchronized(lock) {
        check(prefs.edit().clear().commit())
        store.deleteEntry(alias)
    }

    private fun summary(id: String, record: JsonObject): SavedAccount {
        val workspace = record.getValue("workspace").jsonPrimitive.content
        val email = record.getValue("email").jsonPrimitive.content
        check(workspaceHost(workspace) == workspace && accountId(workspace, email) == id)
        return SavedAccount(id, workspace, email, "secret" in record)
    }

    private fun index(): JsonObject {
        val encoded = prefs.getString(INDEX, null) ?: return JsonObject(emptyMap())
        return Json.parseToJsonElement(unseal(INDEX, encoded)).jsonObject
    }

    private fun write(records: JsonObject) {
        check(prefs.edit().putString(INDEX, seal(INDEX, records.toString())).commit())
    }

    private fun key(): SecretKey {
        val current = store.getKey(alias, null)
        if (current != null) return current as SecretKey
        // Never rotate a missing key under an existing encrypted index.
        check(!prefs.contains(INDEX))
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    private fun seal(scope: String, value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(scope.toByteArray())
        check(cipher.iv.size == IV_BYTES)
        val plain = value.toByteArray()
        return try {
            Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(plain))
        } finally {
            plain.fill(0)
        }
    }

    private fun unseal(scope: String, value: String): String {
        val bytes = Base64.getDecoder().decode(value)
        check(bytes.size >= IV_BYTES + 16)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV_BYTES))
        cipher.updateAAD(scope.toByteArray())
        val plain = cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
        return try { plain.decodeToString(throwOnInvalidSequence = true) } finally { plain.fill(0) }
    }
}
