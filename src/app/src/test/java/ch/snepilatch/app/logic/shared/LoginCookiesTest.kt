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
        assertTrue(isLoginFinishedUrl("https://open.spotify.com/intl-de/"))
        assertTrue(isLoginFinishedUrl("https://open.spotify.com:443/"))
    }

    @Test
    fun theWebPlayerOriginIsReadTheWayABrowserReadsIt() {
        assertTrue(isLoginFinishedUrl("https://open.spotify.com/?x=a|b"))
        assertTrue(isLoginFinishedUrl("https://open.spotify.com/ bad^path"))
        assertTrue(isLoginFinishedUrl("HTTPS://OPEN.SPOTIFY.COM/"))
    }

    @Test
    fun anotherHostDoesNotFinishTheLogin() {
        assertFalse(isLoginFinishedUrl("https://example.org/open.spotify.com"))
        assertFalse(isLoginFinishedUrl("https://example.org/?next=open.spotify.com"))
        assertFalse(isLoginFinishedUrl("https://open.spotify.com.example.org/"))
        assertFalse(isLoginFinishedUrl("https://open.spotify.com@example.org/"))
    }

    @Test
    fun theLoginStartAddressDoesNotFinishTheLogin() {
        assertFalse(
            isLoginFinishedUrl("https://accounts.spotify.com/login?continue=https%3A%2F%2Fopen.spotify.com")
        )
    }

    @Test
    fun anotherSchemeOrPortDoesNotFinishTheLogin() {
        assertFalse(isLoginFinishedUrl("http://open.spotify.com/"))
        assertFalse(isLoginFinishedUrl("https://open.spotify.com:8443/"))
    }

    @Test
    fun anInvalidAddressDoesNotFinishTheLogin() {
        assertFalse(isLoginFinishedUrl("https://"))
        assertFalse(isLoginFinishedUrl("not a url"))
        assertFalse(isLoginFinishedUrl(""))
    }

    @Test
    fun cookiePartsWithoutANameOrValueAreSkipped() {
        assertEquals(mapOf("a" to "b", "c" to "d=e"), parseCookieString("a=b; flag; c=d=e; =orphan; "))
    }
}
