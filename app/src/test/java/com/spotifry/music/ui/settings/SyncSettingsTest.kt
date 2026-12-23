package com.spotifry.music.ui.settings

import android.Manifest
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import com.spotifry.music.data.source.AddOn
import com.spotifry.music.data.sync.PairCode
import com.spotifry.music.data.sync.SyncAnswer
import com.spotifry.music.sync.PairResult
import com.spotifry.music.sync.SyncStatus
import com.spotifry.music.sync.SyncView
import com.spotifry.music.ui.theme.MusicTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private val CODE = "spotifry-sync:1?h=192.168.1.20&p=47821&k=${"A".repeat(43)}&s=${"B".repeat(42)}A"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp")
class SyncSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private var view by mutableStateOf(SyncView(SyncStatus.NotPaired))
    private var newAddOns by mutableStateOf(emptyList<AddOn>())
    private var savedAt by mutableStateOf<Long?>(null)
    private var shown by mutableStateOf(true)
    private val done = mutableListOf<String>()

    /** What the fake desktop does: digits when completed, then a result. */
    private var toDigits = CompletableDeferred<String>()
    private var toResult = CompletableDeferred<PairResult>()
    private val pairs = mutableListOf<PairCode>()
    private var cancelled = 0

    private var seen: (String) -> Unit = {}
    private var cameraFails: () -> Unit = {}
    private var allow: Boolean? = null

    private val actions = SyncActions(
        pair = { code, onDigits ->
            pairs += code
            try { onDigits(toDigits.await()); toResult.await() } catch (e: CancellationException) { cancelled++; throw e }
        },
        syncNow = { done += "sync" }, answer = { token, remove -> done += "$token remove=$remove" }, unpair = { done += "unpair" }, update = { done += "update" },
        turnOn = { a -> done += "on ${a.name}"; newAddOns -= a }, keepOff = { a -> done += "off ${a.name}"; newAddOns -= a },
    )
    private val registry = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                done += "asked for $input"
                allow?.let { dispatchResult(requestCode, it) }
            }
        }
    }

    @Before fun aCamera() = shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)

    @androidx.compose.runtime.Composable
    private fun Content() = CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
        MusicTheme {
            if (shown) SyncPage(view, newAddOns, BackupActions({ done += "backup" }, {}, savedAt), actions, { done += "back" }, 0.dp) { modifier, onText, onFail ->
                seen = onText; cameraFails = onFail
                Box(modifier)
            }
        }
    }
    private fun open(v: SyncView = view) { view = v; compose.setContent { Content() } }
    private fun paired(status: SyncStatus, asking: SyncAnswer.Ask? = null) = SyncView(status, "living-room-pc", System.currentTimeMillis(), asking)
    private fun click(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()
    private fun text(t: String) = compose.onNodeWithText(t, substring = true)
    /** A question takes no tap in its first moment. */
    private fun ready() { compose.waitForIdle(); compose.mainClock.advanceTimeBy(700); compose.waitForIdle() }
    private fun rotate() {
        compose.activityRule.scenario.recreate()
        compose.runOnUiThread { compose.activity.setContent { Content() } }
        compose.waitForIdle()
    }
    private fun allowCamera() = shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
    private fun back() = compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    private fun pasteCode(code: String = CODE) {
        app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("", code))
        click("Paste a code"); click("Paste"); click("Pair")
        compose.waitForIdle()
    }
    private fun showDigits() { open(); pasteCode(); toDigits.complete("482913"); compose.waitForIdle() }

    @Test fun each_state_has_its_own_text() {
        open()
        val states = listOf(
            Triple(SyncStatus.NotPaired, "Sync with your computer", null),
            Triple(SyncStatus.Idle, "Synced", "Sync now"),
            Triple(SyncStatus.Syncing, "Syncing", null),
            Triple(SyncStatus.WaitingForDesktop, "Waiting for your computer", null),
            Triple(SyncStatus.NoWifi, "No Wi-Fi", null),
            Triple(SyncStatus.CantConnect, "Can't connect", "Try again"),
            Triple(SyncStatus.NotFinished, "Sync didn't finish", "Try again"),
            Triple(SyncStatus.UpdateNeeded(desktop = true), "Update Spotifry on your computer", "Try again"),
            Triple(SyncStatus.UpdateNeeded(desktop = false), "Update Spotifry on this phone", "Update"),
        )
        for ((status, title, button) in states) {
            view = if (status == SyncStatus.NotPaired) SyncView(status) else paired(status)
            compose.waitForIdle()
            compose.onNode(hasText(title) and isHeading()).assertExists()
            for (other in states.map { it.second } - title) compose.onNode(hasText(other) and isHeading()).assertDoesNotExist()
            for (b in listOf("Sync now", "Try again", "Update")) compose.onNodeWithText(b).run { if (b == button) assertExists() else assertDoesNotExist() }
            if (status != SyncStatus.NotPaired) { text("living-room-pc").assertExists(); text("Last synced today, ").assertExists() }
        }
        click("Update")
        view = paired(SyncStatus.Idle)
        click("Sync now")
        assertEquals(listOf("update", "sync"), done)
    }

    @Test fun a_new_pairing_is_not_called_synced() {
        open(SyncView(SyncStatus.Idle, "living-room-pc"))
        compose.onNodeWithText("Paired").assertExists()
        compose.onNodeWithText("Not synced yet").assertExists()
        compose.onNodeWithText("Synced").assertDoesNotExist()
    }

    @Test fun loading_shows_no_false_state() {
        open(SyncView())
        for (t in listOf("Sync with your computer", "Scan the code", "Can't", "No Wi-Fi", "Synced", "Paired computer")) text(t).assertDoesNotExist()
        view = SyncView(SyncStatus.Loading, "living-room-pc", 1)
        compose.waitForIdle()
        compose.onNodeWithText("living-room-pc").assertExists()
        for (t in listOf("Scan the code", "Can't", "No Wi-Fi", "Synced")) text(t).assertDoesNotExist()
    }

    @Test fun the_settings_row_says_what_is_wrong() {
        compose.setContent { MusicTheme { SyncRow(view) {} } }
        val at = System.currentTimeMillis()
        for ((v, line) in listOf(
            SyncView() to "With your computer", SyncView(SyncStatus.NotPaired) to "No computer paired",
            SyncView(SyncStatus.CantConnect, "pc", at) to "Can't reach your computer", SyncView(SyncStatus.Idle, "pc", at) to "Last synced today, ",
            SyncView(SyncStatus.NotFinished, "pc", at) to "Sync didn't finish",
            SyncView(SyncStatus.Loading, "pc", at) to "Last synced today, ", SyncView(SyncStatus.Idle, "pc", at, SyncAnswer.Ask("t", 1, 1, 1)) to "Waiting for your answer",
        )) { view = v; compose.waitForIdle(); text(line).assertExists() }
    }

    @Test fun unpair_asks_first() {
        open(paired(SyncStatus.Idle))
        click("Unpair")
        compose.onNodeWithText("Unpair living-room-pc?").assertExists()
        ready()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Unpair living-room-pc?").assertDoesNotExist()
        assertTrue(done.isEmpty())
        click("Unpair")
        ready()
        compose.onNode(hasText("Unpair") and SemanticsMatcher("in the dialog") { it.root != compose.onNodeWithText("Paired computer").fetchSemanticsNode().root }).performClick()
        assertEquals(listOf("unpair"), done)
    }

    @Test fun question_names_the_numbers() {
        open(paired(SyncStatus.Idle, SyncAnswer.Ask("t1", 61, 2, 3)))
        text("no longer on living-room-pc").assertExists()
        for (t in listOf("61", "songs in playlists", "2", "playlists", "3", "notes, trims, artists and stations")) compose.onNodeWithText(t, useUnmergedTree = true).assertExists()
        ready()
        compose.onNodeWithText("Remove here").performClick()
        view = paired(SyncStatus.Idle)
        compose.waitForIdle()
        compose.onNodeWithText("Remove here").assertDoesNotExist()
        view = paired(SyncStatus.Idle, SyncAnswer.Ask("t2", 1, 0, 0))
        compose.waitForIdle()
        compose.onNodeWithText("song in playlists", useUnmergedTree = true).assertExists()
        text("trim").assertDoesNotExist()
        ready()
        compose.onNodeWithText("Keep and put back").performClick()
        assertEquals(listOf("t1 remove=true", "t2 remove=false"), done)
    }

    @Test fun new_numbers_take_no_early_tap() {
        open(paired(SyncStatus.Idle, SyncAnswer.Ask("t1", 61, 2, 3)))
        ready()
        view = paired(SyncStatus.Idle, SyncAnswer.Ask("t1", 60, 0, 3))
        compose.waitForIdle()
        compose.onNodeWithText("Remove here").performClick()
        assertTrue(done.isEmpty())
        ready()
        compose.onNodeWithText("Remove here").performClick()
        assertEquals(listOf("t1 remove=true"), done)
    }

    @Test fun a_closed_question_can_be_opened_again() {
        open(paired(SyncStatus.Idle, SyncAnswer.Ask("t1", 61, 2, 3)))
        ready()
        compose.runOnUiThread { (org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.activity.ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithText("Remove here").assertDoesNotExist()
        compose.onNodeWithText("Waiting for your answer").assertExists()
        compose.onNodeWithText("Synced").assertDoesNotExist()
        assertTrue(done.isEmpty())
        click("Choose")
        compose.onNodeWithText("Remove here").assertExists()
    }

    @Test fun question_shows_on_any_page() {
        var onSyncPage by mutableStateOf(false)
        view = paired(SyncStatus.Idle)
        compose.setContent { MusicTheme { SyncQuestion(view, onSyncPage, actions.answer) } }
        fun shows(yes: Boolean) = compose.waitForIdle().also { compose.onNodeWithText("Remove here").run { if (yes) assertExists() else assertDoesNotExist() } }
        shows(false)
        view = paired(SyncStatus.Idle, SyncAnswer.Ask("t1", 61, 2, 3))
        shows(true)
        compose.onNodeWithText("Remove here").performClick() // too early
        ready()
        view = paired(SyncStatus.Idle, SyncAnswer.Ask("t1", 60, 0, 3)) // the desktop put some back
        shows(true)
        compose.onNodeWithText("Remove here").performClick()
        assertTrue(done.isEmpty())
        ready()
        compose.onNodeWithText("Remove here").performClick()
        assertEquals(listOf("t1 remove=true"), done)
        // closed: not again for the same question
        view = paired(SyncStatus.Idle, SyncAnswer.Ask("t2", 61, 2, 3))
        shows(true); ready()
        compose.runOnUiThread { (org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.activity.ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        shows(false)
        // the Sync page asks by itself, so leaving it doesn't ask twice
        onSyncPage = true
        view = paired(SyncStatus.Idle, SyncAnswer.Ask("t3", 61, 2, 3))
        shows(false)
        onSyncPage = false
        shows(false)
        view = paired(SyncStatus.Idle, SyncAnswer.Ask("t4", 61, 2, 3))
        shows(true)
        assertEquals(1, done.size)
    }

    @Test fun backup_is_offered_before_scanning() {
        allowCamera()
        open()
        val backup = compose.onNodeWithText("Save a backup").getUnclippedBoundsInRoot()
        assertTrue(backup.bottom < compose.onNodeWithText("Scan the code").getUnclippedBoundsInRoot().top)
        click("Save a backup")
        assertEquals(listOf("backup"), done)
        savedAt = System.currentTimeMillis()
        compose.waitForIdle()
        text("Saved today, ").assertExists()
        savedAt = null
        click("Scan the code") // without one
        text("Point your phone at the code").assertExists()
    }

    @Test fun the_camera_is_asked_for_only_on_scan() {
        allow = true
        open()
        assertTrue(done.isEmpty())
        click("Scan the code")
        assertEquals(listOf("asked for ${Manifest.permission.CAMERA}"), done)
        text("Point your phone at the code").assertExists()
    }

    @Test fun camera_refused_still_lets_you_paste() {
        allow = false
        open()
        click("Scan the code")
        compose.onNodeWithText("Spotifry can't use the camera").assertExists()
        click("Open phone settings")
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(compose.activity).nextStartedActivity.action)
        pasteCode()
        assertEquals(1, pairs.size)
    }

    @Test fun without_a_camera_you_can_paste() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, false)
        open()
        click("Scan the code")
        compose.onNodeWithText("This phone has no camera").assertExists()
        assertTrue(done.isEmpty())
        pasteCode()
        assertEquals(1, pairs.size)
    }

    @Test fun a_camera_that_fails_lets_you_paste() {
        allowCamera()
        open()
        click("Scan the code")
        compose.waitForIdle()
        compose.runOnUiThread { cameraFails() }
        compose.onNodeWithText("The camera didn't start").assertExists()
        pasteCode()
        assertEquals(1, pairs.size)
    }

    @Test fun a_scanned_code_pairs_once() {
        allowCamera()
        open()
        click("Scan the code")
        compose.waitForIdle()
        compose.runOnUiThread { seen("https://example.com/?s=secret") }
        text("That isn't a pairing code.").assertExists()
        text("example.com").assertDoesNotExist()
        compose.runOnUiThread { seen(CODE); seen(CODE) }
        compose.waitForIdle()
        assertEquals(1, pairs.size)
        assertEquals(listOf("192.168.1.20"), pairs[0].hosts)
        compose.onNodeWithText("Connecting to your computer").assertExists()
    }

    @Test fun a_wrong_pasted_text_gets_a_plain_message() {
        open()
        pasteCode("see you at eight")
        text("That isn't a pairing code. Click Copy code on your computer again.").assertExists()
        compose.onNode(hasText("see you at eight")).performTextInput("x")
        text("That isn't a pairing code.").assertDoesNotExist()
        assertTrue(pairs.isEmpty())
    }

    @Test fun the_digits_page_shows_them_and_closes_with_the_answer() {
        showDigits()
        compose.onNodeWithText("482 913").assert(SemanticsMatcher("is read digit by digit") { it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf("4 8 2 9 1 3") })
        text("They match").assertExists()
        view = SyncView(SyncStatus.Idle, "living-room-pc")
        toResult.complete(PairResult.Paired)
        compose.waitForIdle()
        compose.onNodeWithText("482 913").assertDoesNotExist()
        compose.onNodeWithText("living-room-pc").assertExists()
        assertEquals(0, cancelled)
    }

    @Test fun cancelling_the_digits_page_cancels_pairing() {
        showDigits()
        click("Cancel")
        compose.waitForIdle()
        assertEquals(1, cancelled)
        compose.onNodeWithText("482 913").assertDoesNotExist()
        pasteCode() // the digits of the last time may not show while connecting
        compose.onNodeWithText("Connecting to your computer").assertDoesNotExist() // toDigits is done already
        back()
        compose.waitForIdle()
        assertEquals(2, cancelled)
        pasteCode()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitForIdle()
        assertEquals(3, cancelled)
        assertTrue(done.isEmpty())
    }

    @Test fun leaving_the_page_cancels_pairing() {
        showDigits()
        shown = false
        compose.waitForIdle()
        assertEquals(1, cancelled)
    }

    @Test fun connecting_can_be_cancelled() {
        open(); pasteCode()
        compose.onNodeWithText("Connecting to your computer").assertExists()
        click("Cancel")
        compose.waitForIdle()
        assertEquals(1, cancelled)
        compose.onNodeWithText("Sync with your computer").assertExists()
    }

    @Test fun each_pair_result_has_its_own_text() {
        open()
        toDigits.complete("482913")
        for ((result, title, button) in listOf(
            Triple(PairResult.Refused, "Pairing was stopped", "Scan a new code"),
            Triple(PairResult.CodeExpired, "This code no longer works", "Scan a new code"),
            Triple(PairResult.CantConnect, "Can't connect", "Scan a new code"),
            Triple(PairResult.UpdateNeeded(desktop = true), "Update Spotifry on your computer", "Scan a new code"),
            Triple(PairResult.UpdateNeeded(desktop = false), "Update Spotifry on this phone", "Update"),
        )) {
            toResult = CompletableDeferred(result)
            pasteCode()
            compose.onNodeWithText(title).assertExists()
            compose.onNodeWithText(button).assertExists()
            compose.onNodeWithText("Scan the code").assertDoesNotExist()
            back()
            compose.waitForIdle()
            compose.onNodeWithText("Sync with your computer").assertExists()
        }
    }

    @Test fun cant_connect_text() {
        open(paired(SyncStatus.CantConnect))
        compose.onNodeWithText("Can't reach your computer. Check that Spotifry is open there, both are on the same Wi-Fi, and its firewall allows port 47821. If that doesn't help, pair again.").assertExists()
        click("Try again")
        assertEquals(listOf("sync"), done)
        click("Pair again")
        compose.onNodeWithText("Save a backup").assertExists()
        compose.onNodeWithText("Unpair").assertDoesNotExist()
        back()
        compose.waitForIdle()
        compose.onNodeWithText("Can't connect").assertExists()
    }

    @Test fun new_add_on_is_named_and_off() {
        newAddOns = listOf(AddOn("north", "https://northlight.example/", "Northlight", on = false))
        open(paired(SyncStatus.Idle))
        text("It came from living-room-pc and is off on this phone.").assertExists()
        compose.onNodeWithText("Northlight").assertExists()
        compose.onNodeWithText("northlight.example").assertExists()
        assertTrue(done.isEmpty())
        ready()
        compose.onNodeWithText("Turn on").performClick()
        assertEquals(listOf("on Northlight"), done)
    }

    @Test fun a_double_tap_answers_for_one_add_on() {
        open(paired(SyncStatus.Idle))
        for ((button, word) in listOf("Turn on" to "on", "Keep it off" to "off")) {
            done.clear()
            newAddOns = listOf("Northlight", "Southlight").map { AddOn(it, "https://${it.lowercase()}.example/", it, on = false) }
            ready()
            compose.onNodeWithText(button).performClick()
            compose.onNodeWithText("Southlight").assertExists()
            compose.onNodeWithText(button).performClick()
            compose.waitForIdle()
            assertEquals(listOf("$word Northlight"), done)
            ready()
            compose.onNodeWithText(button).performClick()
            assertEquals(listOf("$word Northlight", "$word Southlight"), done)
        }
    }

    @Test fun a_question_that_changes_while_open_closes() {
        open(paired(SyncStatus.Idle, SyncAnswer.Ask("t1", 61, 2, 3)))
        ready()
        view = paired(SyncStatus.Idle, SyncAnswer.Ask("t2", 500, 9, 9))
        ready()
        compose.onNodeWithText("Remove here").assertDoesNotExist()
        compose.onNodeWithText("Waiting for your answer").assertExists()
        assertTrue(done.isEmpty())
        click("Choose")
        compose.onNodeWithText("500", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Remove here").performClick() // still the tap on Choose
        assertTrue(done.isEmpty())
        ready()
        compose.onNodeWithText("Remove here").performClick()
        assertEquals(listOf("t2 remove=true"), done)
        view = paired(SyncStatus.Idle)
        compose.waitForIdle()
        compose.onNodeWithText("Remove here").assertDoesNotExist()
        compose.onNodeWithText("Synced").assertExists()
    }

    @Test fun rotating_keeps_the_pairing() {
        showDigits()
        rotate()
        compose.onNodeWithText("482 913").assertExists()
        assertEquals(1, pairs.size)
        assertEquals(0, cancelled)
        click("Cancel")
        compose.waitForIdle()
        assertEquals(1, cancelled)
        compose.onNodeWithText("Sync with your computer").assertExists()
        assertEquals(1, pairs.size)
    }

    @Test fun leaving_after_rotating_cancels_pairing() {
        showDigits()
        rotate()
        shown = false
        compose.waitForIdle()
        assertEquals(1, cancelled)
        shown = true
        compose.waitForIdle()
        compose.onNodeWithText("Sync with your computer").assertExists()
    }

    @Test fun rotating_keeps_the_scanner_and_the_pasted_text() {
        allowCamera()
        open()
        click("Scan the code")
        rotate()
        text("Point your phone at the code").assertExists()
        click("Paste a code instead")
        compose.onNode(hasSetTextAction()).performTextInput("half a co")
        rotate()
        compose.onNodeWithText("half a co").assertExists()
        click("Cancel")
        click("Paste a code")
        compose.onNodeWithText("half a co").assertDoesNotExist()
    }

    @Test fun a_camera_allowed_in_the_phones_settings_opens() {
        allow = false
        open()
        click("Scan the code")
        compose.onNodeWithText("Spotifry can't use the camera").assertExists()
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        allowCamera()
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        text("Point your phone at the code").assertExists()
    }

    @Test fun nothing_of_a_pairing_is_saved() {
        val restore = StateRestorationTester(compose)
        restore.setContent { Content() }
        pasteCode()
        toDigits.complete("482913")
        compose.onNodeWithText("482 913").assertExists()
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("482 913").assertDoesNotExist()
        compose.onNodeWithText("Sync with your computer").assertExists()
        assertEquals(1, pairs.size)
        assertEquals(1, cancelled)
        // typed but not used
        click("Paste a code"); click("Paste")
        restore.emulateSavedInstanceStateRestore()
        text("spotifry-sync").assertDoesNotExist()
    }

    // only the real text engine measures widths
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test @Config(qualifiers = "w320dp-h640dp", fontScale = 2f) fun the_digits_fit_with_large_text() {
        showDigits()
        val digits = compose.onNodeWithText("482 913").getUnclippedBoundsInRoot()
        assertTrue("$digits", digits.width <= 272.dp && digits.width > 150.dp)
        compose.onNodeWithText("482 913").assert(SemanticsMatcher("isn't cut") { n ->
            val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            n.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
            !results.single().hasVisualOverflow
        })
        compose.onNodeWithText("Cancel").performScrollTo().assertIsDisplayed()
    }

    @Test @Config(qualifiers = "w320dp-h480dp", fontScale = 2f) fun the_questions_buttons_stay_in_view() {
        open(SyncView(SyncStatus.Idle, "the-old-desktop-computer-in-the-upstairs-study-with-two-screens".repeat(3), 1, SyncAnswer.Ask("t", 61, 2, 3)))
        for (b in listOf("Keep and put back", "Remove here")) {
            compose.onNodeWithText(b).assertIsDisplayed()
            assertTrue(compose.onNodeWithText(b).getUnclippedBoundsInRoot().height >= 48.dp)
        }
        // 24 dp beside the card and 24 dp in it
        assertEquals(48.dp, compose.onNodeWithText("Remove these from this phone?").getUnclippedBoundsInRoot().left)
        view = view.copy(asking = null)
        click("Unpair")
        compose.onNodeWithText("Cancel").assertIsDisplayed()
    }
}
