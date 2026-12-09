package ch.snepilatch.app.logic.shared

import org.junit.Assert.assertEquals
import org.junit.Test

class UpdateNewestTest {

    @Test
    fun theHighestVersionWins_notGithubsOrder() {
        val listed = listOf("3.3.0-nightly.9", "3.3.0-nightly.8", "3.3.0-nightly.11", "3.3.0-nightly.10", "3.2.0")
        assertEquals("3.3.0-nightly.11", UpdateService.newest(listed) { it })
    }

    @Test
    fun aFullReleaseOutranksItsNightlies() {
        assertEquals("3.3.0", UpdateService.newest(listOf("3.3.0-nightly.11", "3.3.0", "3.3.0-nightly.12")) { it })
    }
}
