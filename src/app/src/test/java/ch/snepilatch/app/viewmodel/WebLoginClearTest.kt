package ch.snepilatch.app.viewmodel

import androidx.lifecycle.viewModelScope
import ch.snepilatch.app.logic.shared.AccountStore
import ch.snepilatch.app.logic.shared.SavedAccount
import ch.snepilatch.app.logic.shared.SessionHolder
import io.mockk.mockk
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * The login WebView keeps its own cookie store on disk. It is wiped once a login has handed its
 * cookies over and on every sign out, and left alone when a login is opened or backed out of.
 */
class WebLoginClearTest {

    private val rig = PlaybackTestRig()

    @Before fun setUp() = rig.install()

    @After fun tearDown() {
        // A finished login leaves its session start running; it must not reach the next test.
        rig.vm.viewModelScope.cancel()
        AccountStore.accounts.value = emptyList()
        rig.uninstall()
    }

    @Test fun finishedLogin_clearsTheWebViewOnce() {
        rig.vm.onLoginComplete(mapOf("sp_dc" to "a"))
        assertEquals(1, rig.webLoginClears)
    }

    @Test fun openedOrCancelledLogin_leavesTheWebViewAlone() {
        rig.vm.showLogin()
        rig.vm.cancelLogin()
        assertEquals(0, rig.webLoginClears)
    }

    @Test fun loggingOutTheLastAccount_clearsTheWebViewOnce() = runBlocking {
        AccountStore.accounts.value = listOf(SavedAccount("only", "Only", null, mapOf("sp_dc" to "a")))
        SessionHolder.username = "only"

        rig.vm.logout(mockk(relaxed = true))?.join()

        assertEquals(1, rig.webLoginClears)
    }

    @Test fun loggingOut_withAnotherAccountSaved_clearsTheWebViewOnce() = runBlocking {
        AccountStore.accounts.value = listOf(
            SavedAccount("gone", "Gone", null, mapOf("sp_dc" to "a")),
            SavedAccount("other", "Other", null, mapOf("sp_dc" to "b")),
        )
        SessionHolder.username = "gone"

        rig.vm.logout(mockk(relaxed = true))?.join()

        assertEquals(1, rig.webLoginClears)
    }
}
