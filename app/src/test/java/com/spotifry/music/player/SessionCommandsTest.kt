package com.spotifry.music.player

import android.os.Bundle
import androidx.media3.session.SessionCommand
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SessionCommandsTest {
    @Test fun androidAutoMayBrowseTheLibrary() {
        // without these, Android Auto's request for the library root was refused and it kept reconnecting
        val commands = PlaybackService.sessionCommands(browse = true, own = false)
        listOf(
            SessionCommand.COMMAND_CODE_LIBRARY_GET_LIBRARY_ROOT,
            SessionCommand.COMMAND_CODE_LIBRARY_GET_CHILDREN,
            SessionCommand.COMMAND_CODE_LIBRARY_GET_ITEM,
        ).forEach { assertTrue("command $it", commands.contains(it)) }
    }

    @Test fun otherAppsMayNotBrowseTheLibrary() {
        val commands = PlaybackService.sessionCommands(browse = false, own = false)
        assertFalse(commands.contains(SessionCommand.COMMAND_CODE_LIBRARY_GET_LIBRARY_ROOT))
        assertFalse(commands.contains(SessionCommand.COMMAND_CODE_LIBRARY_GET_CHILDREN))
    }

    @Test fun onlyThisAppGetsItsOwnCommands() {
        for (name in listOf(PlaybackService.SMART_SHUFFLE, PlaybackService.SET_UPCOMING, PlaybackService.MUFFLE)) {
            val command = SessionCommand(name, Bundle.EMPTY)
            assertTrue(name, PlaybackService.sessionCommands(browse = true, own = true).contains(command))
            assertFalse(name, PlaybackService.sessionCommands(browse = true, own = false).contains(command))
        }
    }

    @Test fun theCarMaySaveTheSongAndOtherAppsMayNot() {
        val save = SessionCommand(PlaybackService.SAVE_SONG, Bundle.EMPTY)
        assertTrue(PlaybackService.sessionCommands(browse = true, own = false).contains(save))
        assertFalse(PlaybackService.sessionCommands(browse = false, own = false).contains(save))
    }
}
