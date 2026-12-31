package com.spotifry.music.ui.newyear

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.spotifry.music.ui.home.HomeContent
import com.spotifry.music.ui.home.greetingText
import com.spotifry.music.ui.theme.MusicTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NewYearTest {
    @get:Rule val compose = createComposeRule()

    private fun words(y: Int, m: Int, d: Int) = greetingText(19, Color.Red, LocalDate.of(y, m, d)).text

    @Test fun greetingChangesForTheseDaysOnly() {
        assertEquals("Good evening.", words(2026, 12, 30))
        assertEquals("Goodbye, 2026.", words(2026, 12, 31))
        assertEquals("Happy New Year.", words(2027, 1, 1))
        assertEquals("Happy New Year.", words(2027, 1, 7))
        assertEquals("Good evening.", words(2027, 1, 8))
        assertEquals("Good evening.", words(2027, 12, 31))
    }

    @Test fun popupIsOncePerUpdateAndNotForNewInstalls() {
        val day = LocalDate.of(2027, 1, 2)
        assertTrue(newYearPopupDue(day, shown = false, newInstall = false))
        assertFalse(newYearPopupDue(day, shown = true, newInstall = false))
        assertFalse(newYearPopupDue(day, shown = false, newInstall = true))
        assertFalse(newYearPopupDue(LocalDate.of(2027, 1, 8), shown = false, newInstall = false))
    }

    @Test fun popupPlaysThroughAndCloses() {
        var closed = 0
        compose.setContent { MusicTheme { NewYearDialog { closed++ } } }
        compose.onNodeWithText("Happy New Year").assertIsDisplayed()
        compose.onNodeWithText("Start listening").performClick()
        assertEquals(1, closed)
    }

    @Test fun homeFireworksEndOnce() {
        var ended = 0
        compose.setContent { MusicTheme { HomeContent(emptyList(), emptySet(), { _, _, _ -> }, {}, fireworks = true, onFireworksEnd = { ended++ }) } }
        compose.waitForIdle()
        assertEquals(1, ended)
    }
}
