package com.spotifry.music.ui.nowplaying

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.spotifry.music.data.cast.Renderer
import com.spotifry.music.player.CastState
import com.spotifry.music.player.OutputInfo
import com.spotifry.music.player.OutputKind
import com.spotifry.music.player.OutputLook
import com.spotifry.music.ui.theme.MusicTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class OutputListTest {
    @get:Rule val compose = createComposeRule()
    private val tv = Renderer("1", "Living room TV", "LG webOS TV", "http://a/", "http://a/")
    private val box = Renderer("2", "Kitchen", null, "http://b/", null)
    private var picked: Renderer? = null
    private var left = 0

    private fun show(state: CastState) = compose.setContent {
        MusicTheme { OutputList(OutputInfo(OutputKind.Phone, "This phone", null, null, look = OutputLook.Speaker), true, null, {}, {}, state, {}, { picked = it }, { left++ }, {}) }
    }

    @Test fun aFoundDeviceCanBePicked() {
        show(CastState(devices = listOf(tv, box)))
        compose.onNodeWithText("Living room TV").performClick()
        assertEquals(tv, picked)
        compose.onNodeWithText("Audio pipeline").assertExists()
    }

    @Test fun nothingFoundSaysWhatToCheck() {
        show(CastState())
        compose.onNodeWithText("Nothing found. Turn the TV or speaker on, and connect it to the same Wi-Fi as this phone.").assertExists()
        compose.onNodeWithText("Search again").assertExists()
    }

    @Test fun aFailedDeviceOffersAnotherTry() {
        show(CastState(devices = listOf(tv), failed = "1"))
        compose.onNodeWithText("Couldn't connect. Tap to try again").performClick()
        assertEquals(tv, picked)
    }

    @Test fun connectedShowsVolumeAndTheWayBack() {
        show(CastState(devices = listOf(tv, box), on = tv, volume = 35))
        compose.onNodeWithContentDescription("Volume").assertExists()
        compose.onAllNodesWithText("Living room TV").assertCountEquals(1)
        compose.onAllNodesWithText("Audio pipeline").assertCountEquals(0)
        compose.onNodeWithText("Play on this phone").performClick()
        assertEquals(1, left)
    }

    @Test fun withoutVolumeItSaysToUseTheDevice() {
        show(CastState(devices = listOf(tv), on = tv))
        compose.onNodeWithText("Change the volume on the device itself.", substring = true).assertExists()
        compose.onNodeWithContentDescription("Volume").assertDoesNotExist()
    }
}
