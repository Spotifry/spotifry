package com.spotifry.music.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.spotifry.music.Routes
import com.spotifry.music.data.source.Song
import com.spotifry.music.player.PlayerUiState
import com.spotifry.music.ui.BarTab
import com.spotifry.music.ui.FadeBar
import com.spotifry.music.ui.FadeBarSpec
import com.spotifry.music.ui.Icons
import com.spotifry.music.ui.nowplaying.SaveUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QuickTrayTest {
    @get:Rule val compose = createComposeRule()
    private val song = Song("abc", "Sample song", "Artist", 200, null)
    private val hold = QuickHold()
    private val picked = mutableListOf<Quick>()
    private var opened = 0
    private var toggled = 0
    private var folded by mutableStateOf(false)
    private var save by mutableStateOf<SaveUi>(SaveUi.Unsaved)

    private fun show() = compose.setContent {
        MaterialTheme {
            Box(Modifier.fillMaxSize()) {
                FadeBar(listOf(BarTab(Routes.LISTEN, "Home", Icons.Home)), Routes.LISTEN, {}, playing = true, modifier = Modifier.align(Alignment.BottomCenter), folded = folded, dimmed = hold.open, onDimTap = hold::close) { f, w ->
                    MiniPlayer(PlayerUiState(current = song, isPlaying = true), { 0L }, { toggled++ }, {}, { opened++ }, Modifier.quickHold(hold) { picked += it }, fold = f, width = w)
                }
                QuickTray(hold, quickButtons(song, folded, save), true, folded, { picked += it }, Modifier.align(Alignment.BottomCenter).padding(horizontal = FadeBarSpec.SIDE).padding(bottom = FadeBarSpec.quickTray(folded, 0.dp)))
            }
        }
    }

    private fun centre(n: SemanticsNodeInteraction): Offset = n.fetchSemanticsNode().boundsInRoot.center
    private fun holdAt(at: Offset) {
        compose.onRoot().performTouchInput { down(at); advanceEventTime(700); move() }
        compose.waitForIdle()
    }
    private fun slideTo(at: Offset) = compose.onRoot().performTouchInput { moveTo(at); up() }.also { compose.waitForIdle() }

    @Test fun whichButtonsShow() {
        assertEquals(listOf(Quick.Previous, Quick.Save, Quick.Playlist, Quick.Sleep), quickButtons(song, false, SaveUi.Failed))
        assertEquals(listOf(Quick.Saved, Quick.Playlist, Quick.Previous, Quick.PlayPause, Quick.Next), quickButtons(song, true, SaveUi.Saved))
        val station = song.copy(id = "radio:1")
        assertEquals(listOf(Quick.Sleep), quickButtons(station, false, SaveUi.Unsaved))
        assertEquals(listOf(Quick.PlayPause), quickButtons(station, true, SaveUi.Unsaved))
    }

    @Test fun holdThenSlideRunsOnce_andDoesNotOpenThePlayer() {
        show()
        holdAt(centre(compose.onNodeWithText(song.title)))
        assertTrue(hold.open)
        slideTo(centre(compose.onNodeWithText("Playlist")))
        assertEquals(listOf(Quick.Playlist), picked)
        assertFalse(hold.open)
        assertEquals(0, opened)
    }

    @Test fun lettingGoElsewhereKeepsItOpen_tapsWork_nextStays() {
        folded = true
        show()
        val puck = centre(compose.onNodeWithContentDescription("${song.title}, open player"))
        holdAt(puck); slideTo(puck)
        assertTrue(hold.open)
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Next").performClick()
        assertTrue(hold.open)
        compose.onNodeWithText("Save").performClick()
        assertEquals(listOf(Quick.Next, Quick.Next, Quick.Save), picked)
        assertFalse(hold.open)
        assertEquals(0, opened)
    }

    @Test fun savedOnlyShows() {
        save = SaveUi.Saved
        show()
        holdAt(centre(compose.onNodeWithText(song.title)))
        val saved = centre(compose.onNodeWithText("Saved"))
        slideTo(saved)
        compose.onRoot().performTouchInput { click(saved) }
        assertTrue(hold.open)
        assertEquals(emptyList<Quick>(), picked)
    }

    @Test fun holdOnPauseOpens_tapOnPausePauses_tapOnThePlayerStillOpensIt() {
        show()
        val pause = centre(compose.onNodeWithContentDescription("Pause"))
        holdAt(pause); slideTo(pause)
        assertTrue(hold.open)
        assertEquals(0, toggled)
        compose.onRoot().performTouchInput { click(pause) }
        assertFalse("a tap on the player closes the buttons", hold.open)
        assertEquals(0, toggled)
        compose.waitForIdle()
        compose.onRoot().performTouchInput { click(pause) }
        assertEquals(1, toggled)
        compose.onNodeWithText(song.title).performClick()
        assertEquals(1, opened)
    }

    @Test fun aTapOnTheDimmedTabsCloses() {
        show()
        compose.runOnUiThread { hold.open() }
        compose.waitForIdle()
        val tab = centre(compose.onNodeWithText("Home"))
        compose.onRoot().performTouchInput { click(tab) }
        assertFalse(hold.open)
    }
}
