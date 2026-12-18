package io.github.tvk.fossslack

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SavedAccountsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val namespace = "test." + UUID.randomUUID()
    private val alias = "FossSlack.savedAccounts.$namespace"
    private val prefs = context.getSharedPreferences(alias, Context.MODE_PRIVATE)
    private val store get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val vault get() = SavedAccounts(context, namespace)
    private val first = LoginDetails("https://Northwind.SLACK.COM/", "Sam@Example.invalid", " test\n\"fixture 🔒 ")
    private val second = LoginDetails("southwind", first.email)

    @After fun cleanup() {
        context.deleteSharedPreferences(alias)
        store.deleteEntry(alias)
    }

    @Test fun upsertUsesWorkspaceAndEmailAndOnlyExplicitForgetRemovesTheLastKey() {
        assertTrue(vault.list().isEmpty())
        assertFalse(store.containsAlias(alias))
        vault.save(first)
        vault.save(second)
        val third = LoginDetails("northwind", "other@example.invalid", "other-fixture")
        vault.save(third)
        val saved = vault.list().associateBy { it.id }
        assertEquals(setOf(first.id, second.id, third.id), saved.keys)
        assertEquals("northwind.slack.com", saved.getValue(first.id).workspace)
        assertEquals(first.email, saved.getValue(first.id).email)
        assertTrue(saved.getValue(first.id).hasPassword)
        assertFalse(saved.getValue(second.id).hasPassword)
        assertEquals(first.password, vault.read(first.id)?.password)
        assertEquals("", vault.read(second.id)?.password)

        val replacement = LoginDetails(" Northwind ", " sam@example.INVALID ", "new-fixture")
        assertEquals(first.id, replacement.id)
        vault.save(replacement)
        assertEquals(3, vault.list().size)
        assertEquals(replacement.password, vault.read(first.id)?.password)
        vault.save(LoginDetails("northwind", first.email))
        assertFalse(vault.list().single { it.id == first.id }.hasPassword)
        assertEquals("", vault.read(first.id)?.password)
        vault.forget(first.id)
        vault.forget(first.id)
        assertNull(vault.read(first.id))
        vault.forget(second.id)
        assertTrue(store.containsAlias(alias))
        assertEquals(third.password, vault.read(third.id)?.password)
        vault.forget(third.id)
        assertTrue(vault.list().isEmpty())
        assertTrue(prefs.all.isEmpty())
        assertFalse(store.containsAlias(alias))
    }

    @Test fun manualEntryIsAllowedButInvalidSavedIdentitiesAreRejectedWithoutWriting() {
        for (invalid in listOf(
            LoginDetails("", ""), LoginDetails("", first.email), LoginDetails("example", ""),
            LoginDetails("northwind.slack.com.example.invalid", first.email),
            LoginDetails("northwind", "invalid address@example.invalid"),
        )) assertTrue(runCatching { vault.save(invalid) }.isFailure)
        assertTrue(vault.list().isEmpty())
        assertFalse(store.containsAlias(alias))
    }

    @Test fun encryptedIndexAndPasswordsRejectTamperingWithoutOverwritingOtherSignIns() {
        vault.save(first)
        vault.save(second)
        val encoded = requireNotNull(prefs.getString("accounts", null))
        val data = Base64.getDecoder().decode(encoded)
        assertNull(store.getKey(alias, null).encoded)
        for (value in listOf(first.id, first.email, first.password, "northwind.slack.com", second.workspace)) {
            assertFalse(first.toString().contains(value))
            assertFalse(vault.list().toString().contains(value))
            assertFalse(prefs.all.toString().contains(value))
            assertFalse(data.decodeToString().contains(value))
        }
        data[data.lastIndex] = (data.last().toInt() xor 1).toByte()
        val damaged = Base64.getEncoder().encodeToString(data)
        check(prefs.edit().putString("accounts", damaged).commit())
        assertTrue(runCatching { vault.list() }.isFailure)
        assertTrue(runCatching { vault.read(first.id) }.isFailure)
        assertTrue(runCatching { vault.save(first) }.isFailure)
        assertTrue(runCatching { vault.forget(second.id) }.isFailure)
        assertEquals(damaged, prefs.getString("accounts", null))
        check(prefs.edit().putString("accounts", encoded).commit())
        assertEquals(first.password, vault.read(first.id)?.password)
        assertEquals(2, vault.list().size)
    }

    @Test fun lostKeyNeedsAnExplicitResetBeforeSavingAgain() {
        vault.save(first)
        val original = prefs.all
        store.deleteEntry(alias)
        assertTrue(runCatching { vault.read(first.id) }.isFailure)
        assertTrue(runCatching { vault.save(second) }.isFailure)
        assertFalse(store.containsAlias(alias))
        assertEquals(original, prefs.all)
        vault.forgetAll()
        assertTrue(vault.list().isEmpty())
        vault.save(second)
        assertEquals(second.id, vault.list().single().id)
        vault.forgetAll()
        assertFalse(store.containsAlias(alias))
    }

    @Test fun explicitSessionLogoutLeavesOptedInAccountsIntact() {
        val session = SessionStore(context)
        check(!context.getSharedPreferences("private", Context.MODE_PRIVATE).contains("workspace") &&
            !store.containsAlias("FossSlack.workspace")) { "Run on an isolated test install." }
        vault.save(first)
        try {
            session.save(Session("xoxc-localfixture", "TTEST", "d=fixture"))
            assertNotNull(session.load())
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { session.clear() }
        }
        assertNull(session.load())
        assertEquals(first.id, vault.list().single().id)
        assertEquals(first.password, vault.read(first.id)?.password)
    }
}
