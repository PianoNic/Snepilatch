package ch.snepilatch.app.viewmodel

import ch.snepilatch.app.data.Screen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

/** Regression cover for "back opens the player": overlays must not sit on the back stack. */
@OptIn(ExperimentalCoroutinesApi::class)
class NavigationStackTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private lateinit var vm: PlaybackViewModel

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        vm = PlaybackViewModel()
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test fun backFromPageOpenedFromPlayerReturnsToContentNotPlayer() {
        vm.navigateTo(Screen.PLAYLIST_DETAIL) // stack=[HOME]
        vm.navigateTo(Screen.NOW_PLAYING) // stack=[HOME, PLAYLIST_DETAIL]
        vm.navigateTo(Screen.EQUALIZER) // overlay→content: stack unchanged
        assertEquals(Screen.EQUALIZER, vm.currentScreen.value)

        vm.goBack()
        // The bug was this returning NOW_PLAYING; it must be the page beneath the player.
        assertEquals(Screen.PLAYLIST_DETAIL, vm.currentScreen.value)
    }

    @Test fun backFromLyricsReturnsToPlayer() {
        vm.navigateTo(Screen.NOW_PLAYING)
        vm.navigateTo(Screen.LYRICS)
        vm.goBack()
        assertEquals(Screen.NOW_PLAYING, vm.currentScreen.value)
    }

    @Test fun interfacePageReturnsToAccount() {
        vm.navigateTo(Screen.ACCOUNT)
        vm.navigateTo(Screen.INTERFACE)
        assertEquals(Screen.INTERFACE, vm.currentScreen.value)

        vm.goBack()
        assertEquals(Screen.ACCOUNT, vm.currentScreen.value)
    }

    @Test fun backFromPlayerCollapsesToContentBeneath() {
        vm.navigateTo(Screen.NOW_PLAYING)
        vm.goBack()
        assertEquals(Screen.HOME, vm.currentScreen.value)
    }

    @Test fun tabSwitchResetsStackAndBackReturnsToHome() {
        vm.navigateTo(Screen.PLAYLIST_DETAIL)
        vm.navigateTo(Screen.NOW_PLAYING)
        vm.navigateToTab(Screen.SEARCH)
        assertEquals(Screen.SEARCH, vm.currentScreen.value)

        vm.goBack()
        assertEquals(Screen.HOME, vm.currentScreen.value)
    }

    @Test fun homeTabLeavesEmptyStack() {
        vm.navigateTo(Screen.PLAYLIST_DETAIL)
        vm.navigateToTab(Screen.HOME)
        assertEquals(Screen.HOME, vm.currentScreen.value)
        assertFalse(vm.goBack())
    }

    @Test fun duplicateNavigateDoesNotStackOntoItself() {
        vm.navigateTo(Screen.EQUALIZER)
        vm.navigateTo(Screen.EQUALIZER)
        vm.goBack()
        assertEquals(Screen.HOME, vm.currentScreen.value)
    }

    @Test fun backFromADetailOpenedOnADetailPutsTheFirstBack() {
        // #1183: artist to related artist and back skipped the first artist and showed the second.
        var shown = "home"
        vm.navigateTo(Screen.ARTIST_DETAIL)
        shown = "artist A"
        val a = shown
        ch.snepilatch.app.logic.shared.Navigator.navigateTo(Screen.ARTIST_DETAIL) { shown = a }
        shown = "artist B"

        vm.goBack()
        assertEquals(Screen.ARTIST_DETAIL, vm.currentScreen.value)
        assertEquals("artist A", shown)
    }

    @Test fun aDetailOpenedFromThePlayerRestoresThePageBeneathIt() {
        var shown = "album"
        vm.navigateTo(Screen.ALBUM_DETAIL)
        vm.navigateTo(Screen.NOW_PLAYING)
        ch.snepilatch.app.logic.shared.Navigator.navigateTo(Screen.ARTIST_DETAIL) { shown = "album" }
        shown = "artist"

        vm.goBack()
        assertEquals(Screen.ALBUM_DETAIL, vm.currentScreen.value)
        assertEquals("album", shown)
    }
}
