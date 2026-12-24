package com.spotifry.music.player

import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import com.spotifry.music.data.DownloadState
import com.spotifry.music.data.source.Song
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class CarButtonsTest {
    private fun icons(shuffle: Boolean = false, repeat: Int = Player.REPEAT_MODE_OFF, save: DownloadState? = null) = carButtons(shuffle, repeat, save).map { it.icon }

    @Test fun `the icons show what is on`() {
        assertEquals(listOf(CommandButton.ICON_SHUFFLE_OFF, CommandButton.ICON_REPEAT_OFF), icons())
        assertEquals(listOf(CommandButton.ICON_SHUFFLE_ON, CommandButton.ICON_REPEAT_ONE), icons(shuffle = true, repeat = Player.REPEAT_MODE_ONE))
        assertEquals(CommandButton.ICON_PLUS_CIRCLE_UNFILLED, icons(save = DownloadState.Idle).last())
        assertEquals(CommandButton.ICON_PLUS_CIRCLE_UNFILLED, icons(save = DownloadState.Failed("x")).last())
        assertEquals(CommandButton.ICON_SYNC, icons(save = DownloadState.Waiting).last())
        assertEquals(CommandButton.ICON_CHECK_CIRCLE_FILLED, icons(save = DownloadState.Saved).last())
    }

    @Test fun `a tap goes to the next choice`() {
        assertEquals(true, carButtons(false, Player.REPEAT_MODE_OFF, null)[0].parameter)
        assertEquals(false, carButtons(true, Player.REPEAT_MODE_OFF, null)[0].parameter)
        assertEquals(
            listOf(Player.REPEAT_MODE_ALL, Player.REPEAT_MODE_ONE, Player.REPEAT_MODE_OFF),
            listOf(Player.REPEAT_MODE_OFF, Player.REPEAT_MODE_ALL, Player.REPEAT_MODE_ONE).map { carButtons(false, it, null)[1].parameter },
        )
    }

    @Test fun `the car gets the large cover, and a video keeps its own`() {
        fun art(url: String) = Song("id", "T", "A", 100, url).toMediaItem().mediaMetadata.artworkUri.toString()
        assertEquals("https://lh3.googleusercontent.com/abc=w544-h544-l90-rj", art("https://lh3.googleusercontent.com/abc=w120-h120-l90-rj"))
        assertEquals("https://i.ytimg.com/vi/id/sddefault.jpg", art("https://i.ytimg.com/vi/id/sddefault.jpg"))
        // the app itself keeps the address it was given
        assertEquals("https://lh3.googleusercontent.com/abc=w120-h120-l90-rj", Song("id", "T", "A", 100, "https://lh3.googleusercontent.com/abc=w120-h120-l90-rj").toMediaItem().toSong().thumbnailUrl)
    }
}
