package io.github.tvk.fossslack

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class GmsRegistrationTest {
    @Test fun broadcastNeedsTheMatchingRequestIdIncludingItsDelimiter() {
        fun broadcast(token: String) = gmsRegistrationResult(17, token, null, direct = false)
        assertEquals("abc:def", broadcast("|ID|17|:abc:def")?.getOrThrow())
        assertEquals("abc:def", broadcast("|ID|17|abc:def")?.getOrThrow())
        for (invalid in listOf("abc:def", "|ID|170|:abc", "|ID|1|abc", "|ID|17", "|ID|:abc")) {
            assertNull(broadcast(invalid))
        }
    }

    @Test fun privateReplyCanOmitThePrefixButCannotOverrideIt() {
        assertEquals("token", gmsRegistrationResult(17, "token", null, direct = true)?.getOrThrow())
        assertNull(gmsRegistrationResult(17, "|ID|18|token", null, direct = true))
        assertNull(gmsRegistrationResult(17, null, null, direct = true))
    }

    @Test fun onlyCorrelatedErrorsEndTheRequestAndTheyDoNotExposeProviderData() {
        assertNull(gmsRegistrationResult(17, null, "unrelated", direct = false))
        assertNull(gmsRegistrationResult(17, null, "|ID|18|secret", direct = true))
        for (direct in listOf(true, false)) {
            val error = gmsRegistrationResult(17, "|ID|17|secret", "|ID|17|private", direct)?.exceptionOrNull()
            assertTrue(error is IOException)
            assertEquals("Push registration failed", error?.message)
        }
    }

    @Test fun malformedTokensAreRejectedRatherThanRepaired() {
        for (token in listOf("", ":", " x", "token\n", "a\u0000b", "|ID|18|abc", "x".repeat(4097))) {
            val result = gmsRegistrationResult(17, "|ID|17|$token", null, direct = false)
            assertTrue(result?.isFailure == true)
        }
    }
}
