package ch.snepilatch.app.logic.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #1159: the login ends only on the web player's own origin, and odd cookie parts are skipped. */
class LoginCookiesTest {

    @Test
    fun theWebPlayerOriginFinishesTheLogin() {
        assertTrue(isLoginFinishedUrl("https://open.spotify.com/"))
        assertTrue(isLoginFinishedUrl("https://open.spotify.com/?x=1"))
    }

    @Test
    fun anotherHostDoesNotFinishTheLogin() {
        assertFalse(isLoginFinishedUrl("https://example.org/open.spotify.com"))
        assertFalse(isLoginFinishedUrl("https://example.org/?next=open.spotify.com"))
        assertFalse(isLoginFinishedUrl("https://open.spotify.com.example.org/"))
    }

    @Test
    fun plainHttpDoesNotFinishTheLogin() {
        assertFalse(isLoginFinishedUrl("http://open.spotify.com/"))
    }

    @Test
    fun aMalformedAddressDoesNotFinishTheLogin() {
        assertFalse(isLoginFinishedUrl("https://open.spotify.com/ bad^path"))
        assertFalse(isLoginFinishedUrl(""))
    }

    @Test
    fun cookiePartsWithoutAValueAreSkipped() {
        assertEquals(mapOf("a" to "b", "c" to "d=e"), parseCookieString("a=b; flag; c=d=e; "))
    }
}
