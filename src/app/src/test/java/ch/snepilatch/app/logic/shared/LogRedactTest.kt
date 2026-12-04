package ch.snepilatch.app.logic.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

class LogRedactTest {

    @Test
    fun aSignInAddress_losesItsQuery() {
        assertEquals(
            "accounts.example.com/en/login",
            LogRedact.url("https://accounts.example.com/en/login?login_hint=someone%40example.com&continue=x"),
        )
    }

    @Test
    fun aJamToken_showsOnlyItsStart() {
        assertEquals("K8ZA…", LogRedact.token("K8ZAF4DsTKMS"))
        assertEquals("K8ZA…", LogRedact.token("https://snepirelay.pianonic.ch/jam/K8ZAF4DsTKMS/?x=1"))
    }

    @Test
    fun anAccount_isAStableHash_withoutTheName() {
        val hashed = LogRedact.account("someuser")
        assertEquals(hashed, LogRedact.account("someuser"))
        assertNotEquals(hashed, LogRedact.account("otheruser"))
        assertFalse(hashed.contains("someuser"))
    }
}
