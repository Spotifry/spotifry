package com.spotifry.music.ui.settings

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeView
import com.journeyapps.barcodescanner.CameraPreview
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import com.journeyapps.barcodescanner.Size
import com.spotifry.music.data.source.AddOn
import com.spotifry.music.data.source.addOnHost
import com.spotifry.music.data.sync.PairCode
import com.spotifry.music.data.sync.SYNC_PORT
import com.spotifry.music.data.sync.SyncAnswer
import com.spotifry.music.data.sync.parsePairCode
import com.spotifry.music.sync.PairResult
import com.spotifry.music.sync.SyncRunner
import com.spotifry.music.sync.SyncStatus
import com.spotifry.music.sync.SyncView
import com.spotifry.music.ui.Icons
import com.spotifry.music.ui.theme.AlwaysDark
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val UNREACHABLE = "Can't reach your computer. Check that Spotifry is open there, both are on the same Wi-Fi, and its firewall allows port $SYNC_PORT."
private const val NOT_A_CODE = "That isn't a pairing code."
/** Far longer than any code; a whole copied book would freeze the text field. */
private const val MAX_PASTE = 4_000
/** A question takes no tap for this long: a double tap was meant for what was there before. */
private const val NO_TAP_MS = 500L

internal class SyncActions(
    val pair: suspend (PairCode, (String) -> Unit) -> PairResult, val syncNow: () -> Unit, val answer: (String, Boolean) -> Unit,
    val unpair: () -> Unit, val update: () -> Unit, val turnOn: (AddOn) -> Unit, val keepOff: (AddOn) -> Unit,
)

/** Shows the camera and gives the text of every code it sees, or says that the camera doesn't work. */
internal typealias Scanner = @Composable (modifier: Modifier, onText: (String) -> Unit, onFail: () -> Unit) -> Unit

/** Settings > Sync. [onUpdate] opens where the app is updated. */
@Composable
fun SyncSettings(sync: SyncRunner, vm: SettingsViewModel, backup: BackupActions, onUpdate: () -> Unit, onBack: () -> Unit, bottomInset: Dp) {
    val view by sync.view.collectAsStateWithLifecycle()
    val addOns by vm.settings.addOns.collectAsStateWithLifecycle()
    val keptOff by vm.keptOff.collectAsStateWithLifecycle()
    val actions = remember(sync, vm, onUpdate) { SyncActions(sync::pair, sync::syncNow, sync::answer, sync::unpair, onUpdate, { vm.setAddOn(it.copy(on = true)) }, vm::keepOff) }
    SyncPage(view, addOns.filter { !it.on && it.name in view.newAddOns && it.base !in keptOff }, backup, actions, onBack, bottomInset)
}

private enum class CameraProblem { REFUSED, MISSING, FAILED }

private sealed interface PairStep {
    /** What sync is doing, or how to pair when it isn't paired. */
    data object Overview : PairStep
    /** How to pair, also when it is paired already. */
    data object Offer : PairStep
    class NoCamera(val why: CameraProblem) : PairStep
    data object Pairing : PairStep
    class Failed(val result: PairResult) : PairStep
}

/** Keeps a pairing through a rotation, in memory only: the code, the digits and the pasted text may not reach the disk. */
private class PairFlow : ViewModel() {
    var step by mutableStateOf<PairStep>(PairStep.Overview)
        private set
    var digits by mutableStateOf<String?>(null)
        private set
    var scanning by mutableStateOf(false)
    /** Null while the paste sheet is closed. */
    var pasted by mutableStateOf<String?>(null)
    private var job: Job? = null

    /** Leaving a pairing cancels it. */
    fun go(to: PairStep) { job?.cancel(); digits = null; step = to }

    fun pair(code: PairCode, run: suspend (PairCode, (String) -> Unit) -> PairResult) {
        leave()
        step = PairStep.Pairing
        job = viewModelScope.launch {
            val result = run(code) { digits = it }
            digits = null
            step = if (result == PairResult.Paired) PairStep.Overview else PairStep.Failed(result)
        }
    }

    fun leave() { go(PairStep.Overview); scanning = false; pasted = null }
}

@Composable
internal fun SyncPage(
    view: SyncView, newAddOns: List<AddOn>, backup: BackupActions, actions: SyncActions, onBack: () -> Unit, bottomInset: Dp,
    scanner: Scanner = { modifier, onText, onFail -> CameraScanner(modifier, onText, onFail) },
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val flow = viewModel { PairFlow() }
    val step = flow.step
    var unpairing by remember { mutableStateOf(false) }
    var asked by remember { mutableStateOf<String?>(null) }
    var choosing by remember { mutableStateOf(false) }
    // one that comes while another is open waits for Choose: nobody has read its numbers
    val token = view.asking?.token
    if (token != asked) { choosing = token != null && !choosing; asked = token }

    DisposableEffect(flow) { onDispose { if (activity?.isChangingConfigurations != true) flow.leave() } }

    fun openCamera() { if (flow.step is PairStep.NoCamera) flow.go(if (view.desktop == null) PairStep.Overview else PairStep.Offer); flow.scanning = true }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) openCamera() else flow.go(PairStep.NoCamera(CameraProblem.REFUSED)) }
    fun scan() = when {
        !context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) -> flow.go(PairStep.NoCamera(CameraProblem.MISSING))
        context.mayUseCamera() -> openCamera()
        else -> ask.launch(Manifest.permission.CAMERA)
    }
    fun paste() { flow.pasted = "" }
    fun pair(code: PairCode) = flow.pair(code, actions.pair)

    BackHandler(step != PairStep.Overview) { flow.go(PairStep.Overview) }
    // allowed in the phone's settings meanwhile
    if ((step as? PairStep.NoCamera)?.why == CameraProblem.REFUSED) LifecycleResumeEffect(Unit) {
        if (context.mayUseCamera()) openCamera()
        onPauseOrDispose {}
    }

    val offer = step == PairStep.Offer || step == PairStep.Overview && view.desktop == null && view.status == SyncStatus.NotPaired
    val shown = flow.digits
    val title = if (shown != null) "Compare the digits" else if (step is PairStep.NoCamera) "Scan the code" else "Sync"
    val getCode = listOf(CardButton("Scan a new code", true, Icons.Camera, ::scan), CardButton("Paste a code", onClick = ::paste))
    val card = when (step) {
        PairStep.Pairing -> Card(Icons.Link, Tone.BUSY, "Connecting to your computer", "Keep Spotifry open there.", busy = true, listOf(CardButton("Cancel") { flow.go(PairStep.Overview) }))
        is PairStep.Failed -> failedCard(step.result, getCode, actions)
        is PairStep.NoCamera -> noCameraCard(step.why, ::paste, ::scan) {
            runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))) }
        }
        else -> if (offer) Card(Icons.Link, Tone.OFF, "Sync with your computer", "Keeps playlists, notes and listening history the same on both, over your Wi-Fi.")
            else statusCard(view, actions, onChoose = { choosing = true }, onPairAgain = { flow.go(PairStep.Offer) })
    }

    // a page with another title starts at its top
    key(title) {
        Box(Modifier.semantics { paneTitle = title }) {
            Page(title, { if (step == PairStep.Overview) onBack() else flow.go(PairStep.Overview) }, bottomInset) {
                if (shown != null) Digits(shown) { flow.go(PairStep.Overview) }
                else {
                    if (card != null) StatusCard(card)
                    if (offer) {
                        Group("Before you pair") {
                            Item("Save a backup", backup.savedAt?.let { "Saved ${checkedText(it)}" } ?: "Optional. Playlists, history, trims and settings in one file.", onClick = backup.save) {
                                if (backup.savedAt != null) Icon(Icons.Check, null, Modifier.size(22.dp), tint = okColor())
                            }
                        }
                        Group("On your computer") {
                            Item("Get the code", "Open Spotifry there, go to Settings > Sync and click Pair a phone or Pair another phone. The code works for 2 minutes.")
                        }
                        Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 20.dp), Arrangement.spacedBy(8.dp)) {
                            BigButton(CardButton("Scan the code", true, Icons.Camera, ::scan))
                            BigButton(CardButton("Paste a code", onClick = ::paste))
                        }
                    }
                    if (step == PairStep.Overview && view.desktop != null) Group("Paired computer") {
                        Item(view.desktop, lastSynced(view))
                        Item("Unpair", "Your library stays on both.", danger = true, onClick = { unpairing = true })
                    }
                }
            }
        }
    }

    if (flow.scanning) ScanPage(scanner, onCode = ::pair, onFail = { flow.scanning = false; flow.go(PairStep.NoCamera(CameraProblem.FAILED)) }, onPaste = { flow.scanning = false; paste() }) { flow.scanning = false }
    flow.pasted?.let { text -> PasteSheet(text, { flow.pasted = it }, ::pair) { flow.pasted = null } }
    if (step == PairStep.Overview) {
        val question = view.asking
        val desktop = view.desktop ?: "your computer"
        val new = newAddOns.firstOrNull()
        val unpair = unpairing && view.desktop != null
        val open: Any? = if (unpair) Unit else if (question != null) question.takeIf { choosing } else new?.base
        var ready by remember(open) { mutableStateOf(false) }
        LaunchedEffect(open) { delay(NO_TAP_MS); ready = true }
        fun tap(act: () -> Unit) { if (ready) act() }
        when {
            unpair -> UnpairDialog(desktop, { tap { unpairing = false; actions.unpair() } }) { tap { unpairing = false } }
            question != null -> if (choosing) RemovalDialog(question, desktop, { tap { actions.answer(question.token, it) } }) { tap { choosing = false } }
            new != null -> AddOnDialog(new, desktop, { tap { actions.turnOn(new) } }) { tap { actions.keepOff(new) } }
        }
    }
}

/** The removal question over any other page. Once closed, or seen on the Sync page, it waits there and on the Settings row. */
@Composable
internal fun SyncQuestion(view: SyncView, onSyncPage: Boolean, onAnswer: (String, Boolean) -> Unit) {
    var closed by rememberSaveable { mutableStateOf<String?>(null) }
    val question = view.asking ?: return
    if (onSyncPage) closed = question.token
    if (question.token == closed) return
    // new numbers start the wait again, also under the same token, so a tap meant for the old ones does nothing
    var ready by remember(question) { mutableStateOf(false) }
    LaunchedEffect(question) { delay(NO_TAP_MS); ready = true }
    RemovalDialog(question, view.desktop ?: "your computer", { if (ready) onAnswer(question.token, it) }) { if (ready) closed = question.token }
}

private fun Context.mayUseCamera() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

/** The Sync row on the main Settings page. */
@Composable
internal fun SyncRow(view: SyncView, onClick: () -> Unit) {
    val line = if (view.asking != null) "Waiting for your answer" else when (val s = view.status) {
        SyncStatus.NotPaired -> "No computer paired"
        SyncStatus.Loading, SyncStatus.Idle -> if (view.desktop == null) "With your computer" else lastSynced(view)
        SyncStatus.Syncing -> "Syncing"
        SyncStatus.WaitingForDesktop -> "Waiting for your computer"
        SyncStatus.NoWifi -> "No Wi-Fi"
        SyncStatus.CantConnect -> "Can't reach your computer"
        SyncStatus.NotFinished -> "Sync didn't finish"
        is SyncStatus.UpdateNeeded -> updateTitle(s.desktop)
    }
    NavRow(Icons.Sync, "Sync", line, onClick)
}

@Composable
private fun lastSynced(view: SyncView) = view.lastAt?.let { "Last synced ${checkedText(it)}" } ?: "Not synced yet"

private fun updateTitle(desktop: Boolean) = "Update Spotifry on ${if (desktop) "your computer" else "this phone"}"

// the card on top

private enum class Tone { OFF, BUSY, GOOD, BAD }

private class CardButton(val label: String, val primary: Boolean = false, val icon: ImageVector? = null, val onClick: () -> Unit)

private class Card(val icon: ImageVector, val tone: Tone, val title: String, val text: String, val busy: Boolean = false, val buttons: List<CardButton> = emptyList())

/** Null while nothing is known yet. */
private fun statusCard(view: SyncView, actions: SyncActions, onChoose: () -> Unit, onPairAgain: () -> Unit): Card? {
    if (view.asking != null) return Card(Icons.Clock, Tone.BUSY, "Waiting for your answer", "This sync would remove a lot from this phone. Nothing syncs until you choose.", buttons = listOf(CardButton("Choose", true, onClick = onChoose)))
    return when (val s = view.status) {
        SyncStatus.NotPaired -> null
        SyncStatus.Loading -> if (view.desktop == null) null else Card(Icons.Clock, Tone.OFF, "Looking for Wi-Fi", "Sync starts by itself once this phone is connected.")
        SyncStatus.Idle -> Card(Icons.Check, Tone.GOOD, if (view.lastAt == null) "Paired" else "Synced", "This phone starts each sync by itself. Keep Spotifry open on both, on the same Wi-Fi.", buttons = listOf(CardButton("Sync now", onClick = actions.syncNow)))
        SyncStatus.Syncing -> Card(Icons.Sync, Tone.BUSY, "Syncing", "Keep Spotifry open on both until this is done.", busy = true)
        SyncStatus.WaitingForDesktop -> Card(Icons.Clock, Tone.BUSY, "Waiting for your computer", "Spotifry there is asking whether to remove or keep some things. Nothing syncs until you choose there.")
        SyncStatus.NoWifi -> Card(Icons.None, Tone.OFF, "No Wi-Fi", "Connect this phone to the same Wi-Fi as your computer. Sync then starts by itself.")
        SyncStatus.CantConnect -> Card(Icons.Close, Tone.BAD, "Can't connect", "$UNREACHABLE If that doesn't help, pair again.", buttons = listOf(CardButton("Try again", true, onClick = actions.syncNow), CardButton("Pair again", onClick = onPairAgain)))
        SyncStatus.NotFinished -> Card(Icons.Close, Tone.BAD, "Sync didn't finish", "Something went wrong on the way. Spotifry tries again by itself while it is open.", buttons = listOf(CardButton("Try again", true, onClick = actions.syncNow)))
        is SyncStatus.UpdateNeeded -> updateCard(s.desktop, listOf(CardButton("Try again", onClick = actions.syncNow)), actions)
    }
}

private fun updateCard(desktop: Boolean, afterwards: List<CardButton>, actions: SyncActions) =
    if (desktop) Card(Icons.Computer, Tone.BAD, updateTitle(true), "It is older than the one on this phone. Nothing syncs until you update it there.", buttons = afterwards)
    else Card(Icons.Phone, Tone.BAD, updateTitle(false), "It is older than the one on your computer. Nothing syncs until you update.", buttons = listOf(CardButton("Update", true, onClick = actions.update)))

private fun failedCard(result: PairResult, getCode: List<CardButton>, actions: SyncActions): Card? = when (result) {
    PairResult.Paired -> null
    PairResult.Refused -> Card(Icons.Close, Tone.BAD, "Pairing was stopped", "The digits were not confirmed on your computer. Nothing was synced. Get a new code there to try again.", buttons = getCode)
    PairResult.CodeExpired -> Card(Icons.Clock, Tone.BAD, "This code no longer works", "Each code works once, for 2 minutes. On your computer, click Make a new code.", buttons = getCode)
    PairResult.CantConnect -> Card(Icons.Close, Tone.BAD, "Can't connect", "$UNREACHABLE Then get a new code there to try again.", buttons = getCode)
    is PairResult.UpdateNeeded -> updateCard(result.desktop, getCode, actions)
}

private fun noCameraCard(why: CameraProblem, paste: () -> Unit, again: () -> Unit, phoneSettings: () -> Unit): Card {
    val pasteFirst = CardButton("Paste a code", true, onClick = paste)
    return when (why) {
        CameraProblem.REFUSED -> Card(Icons.Camera, Tone.OFF, "Spotifry can't use the camera", "It's only needed to scan the code. You can paste the code instead, or allow the camera in your phone's settings.",
            buttons = listOf(pasteFirst, CardButton("Open phone settings", onClick = phoneSettings)))
        CameraProblem.MISSING -> Card(Icons.Camera, Tone.OFF, "This phone has no camera", "It's only needed to scan the code. You can paste the code instead.", buttons = listOf(pasteFirst))
        CameraProblem.FAILED -> Card(Icons.Camera, Tone.OFF, "The camera didn't start", "Another app may be using it. You can paste the code instead.", buttons = listOf(pasteFirst, CardButton("Try again", onClick = again)))
    }
}

@Composable
private fun StatusCard(card: Card) {
    val scheme = MaterialTheme.colorScheme
    Group("") {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 22.dp, bottom = 16.dp)) {
            LinkPicture(card.icon, card.tone)
            Text(card.title, Modifier.padding(top = 20.dp).semantics { heading(); liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.headlineSmall, color = scheme.onSurface)
            Text(card.text, Modifier.padding(top = 4.dp, bottom = 4.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            if (card.busy) LinearProgressIndicator(Modifier.padding(top = 14.dp, bottom = 8.dp).fillMaxWidth().heightIn(min = 6.dp).clip(CircleShape), color = scheme.primary, trackColor = scheme.surfaceContainerHigh)
            if (card.buttons.isNotEmpty()) Column(Modifier.padding(top = 12.dp), Arrangement.spacedBy(8.dp)) { card.buttons.forEach { BigButton(it) } }
        }
    }
}

/** The phone, the computer and what is between them. The text under it says the same. */
@Composable
private fun LinkPicture(icon: ImageVector, tone: Tone) {
    val scheme = MaterialTheme.colorScheme
    val color = when (tone) { Tone.OFF -> scheme.onSurfaceVariant; Tone.BUSY -> scheme.primary; Tone.GOOD -> okColor(); Tone.BAD -> scheme.error }
    val device = @Composable { i: ImageVector ->
        Box(Modifier.size(52.dp).clip(RoundedCornerShape(16.dp)).background(scheme.surfaceContainerHigh), Alignment.Center) { Icon(i, null, Modifier.size(26.dp), tint = scheme.onSurface) }
    }
    Row(Modifier.fillMaxWidth().clearAndSetSemantics {}, verticalAlignment = Alignment.CenterVertically) {
        device(Icons.Phone)
        Line(color, tone == Tone.OFF || tone == Tone.BAD)
        Box(Modifier.size(36.dp).border(2.dp, color, CircleShape), Alignment.Center) { Icon(icon, null, Modifier.size(20.dp), tint = color) }
        Line(color, tone == Tone.OFF || tone == Tone.BAD)
        device(Icons.Computer)
    }
}

@Composable
private fun RowScope.Line(color: Color, dashed: Boolean) = Canvas(Modifier.weight(1f).padding(horizontal = 8.dp).heightIn(min = 2.dp)) {
    // Android 8 and older draw a dash effect as a solid line
    val dash = if (dashed) 4.dp.toPx() else size.width
    var x = 0f
    while (x < size.width) {
        drawLine(color, Offset(x, center.y), Offset(minOf(x + dash, size.width), center.y), 2.dp.toPx())
        x += dash * 2
    }
}

@Composable
private fun BigButton(b: CardButton) {
    val scheme = MaterialTheme.colorScheme
    Button(
        b.onClick, Modifier.fillMaxWidth().heightIn(min = 52.dp), shape = RoundedCornerShape(26.dp),
        colors = if (b.primary) ButtonDefaults.buttonColors(scheme.primary, scheme.onPrimary) else ButtonDefaults.buttonColors(scheme.surfaceContainerHigh, scheme.onSurface),
    ) {
        if (b.icon != null) Icon(b.icon, null, Modifier.padding(end = 8.dp).size(20.dp))
        Text(b.label, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
    }
}

// pairing

@Composable
private fun Digits(digits: String, onCancel: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Group("") {
        Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 36.dp), Alignment.Center) {
            BasicText(
                "${digits.take(3)} ${digits.drop(3)}", Modifier.semantics { contentDescription = digits.toList().joinToString(" ") },
                style = MaterialTheme.typography.displayLarge.copy(color = scheme.onSurface, fontSize = 68.sp, lineHeight = 75.sp, letterSpacing = 0.sp, fontFeatureSettings = "tnum"),
                maxLines = 1, softWrap = false, autoSize = TextAutoSize.StepBased(minFontSize = 20.sp, maxFontSize = 68.sp),
            )
        }
    }
    Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 8.dp), Arrangement.spacedBy(8.dp)) {
        val bold = SpanStyle(fontWeight = FontWeight.Bold)
        Text("Check that your computer shows the same 6\u00A0digits.", style = MaterialTheme.typography.bodyLarge, color = scheme.onBackground)
        Text(buildAnnotatedString {
            append("If they do, click "); withStyle(bold) { append("They match") }; append(" there. If not, click "); withStyle(bold) { append("They don't") }; append(".")
        }, style = MaterialTheme.typography.bodyLarge, color = scheme.onBackground)
    }
    Group("") {
        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 12.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(22.dp).clearAndSetSemantics {}, color = scheme.primary, strokeWidth = 2.5.dp, trackColor = scheme.surfaceContainerHigh)
            Text("Waiting for your computer", style = MaterialTheme.typography.bodyLarge, color = scheme.onSurface)
        }
    }
    Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 20.dp)) { BigButton(CardButton("Cancel", onClick = onCancel)) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PasteSheet(text: String, onText: (String) -> Unit, onCode: (PairCode) -> Unit, onClose: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val context = LocalContext.current
    var wrong by remember { mutableStateOf(false) }
    fun set(new: String) { onText(new.take(MAX_PASTE).trim()); wrong = false }
    ModalBottomSheet(onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = scheme.surface, shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)) {
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(start = 24.dp, end = 24.dp, bottom = 24.dp)) {
            Text("Paste a code", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("On your computer, click Copy code. Send it to this phone, then paste it here.", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            OutlinedTextField(
                text, ::set, Modifier.fillMaxWidth().padding(top = 14.dp), singleLine = true, shape = RoundedCornerShape(16.dp),
                label = { Text("Code") }, isError = wrong,
                supportingText = if (wrong) ({ Text("$NOT_A_CODE Click Copy code on your computer again.", Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }) else null,
                trailingIcon = {
                    TextButton({
                        context.getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.let { set(it.toString()) }
                    }) { Text("Paste") }
                },
                // a password's keyboard doesn't learn or suggest what is typed
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
            )
            Buttons {
                TextButton(onClose) { Text("Cancel") }
                Button({ parsePairCode(text)?.let(onCode) ?: run { wrong = true } }, Modifier.heightIn(min = 48.dp), colors = ButtonDefaults.buttonColors(scheme.primary, scheme.onPrimary)) { Text("Pair") }
            }
        }
    }
}

/** Over everything and always dark. A code that isn't ours gets a message, and scanning goes on. */
@Composable
private fun ScanPage(scanner: Scanner, onCode: (PairCode) -> Unit, onFail: () -> Unit, onPaste: () -> Unit, onClose: () -> Unit) {
    var wrong by remember { mutableStateOf(false) }
    var done by remember { mutableStateOf(false) }
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val view = LocalView.current
        SideEffect {
            (view.parent as? DialogWindowProvider)?.window?.let { w -> WindowCompat.getInsetsController(w, view).apply { isAppearanceLightStatusBars = false; isAppearanceLightNavigationBars = false } }
        }
        AlwaysDark(Color(0xFF0C0D10), systemBars = false) {
            BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                scanner(Modifier.fillMaxSize(), { text ->
                    // the camera goes on for a moment and may see the same code again
                    if (!done) parsePairCode(text)?.let { done = true; onCode(it) } ?: run { wrong = true }
                }, onFail)
                val most = maxHeight * .6f
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    IconButton(onClose, Modifier.align(Alignment.Start).size(48.dp)) { Icon(Icons.Back, "Back") }
                    // first, so its shade is under the words and Back
                    Box(Modifier.zIndex(-1f).weight(1f).fillMaxWidth().padding(vertical = 12.dp), Alignment.Center) {
                        Box(Modifier.sizeIn(maxWidth = 280.dp, maxHeight = 280.dp).aspectRatio(1f).drawBehind {
                            val far = 5_000.dp.toPx()
                            val around = Path().apply { fillType = PathFillType.EvenOdd; addRect(Rect(-far, -far, far, far)); addRoundRect(RoundRect(Rect(Offset.Zero, size), CornerRadius(28.dp.toPx()))) }
                            drawPath(around, Color(0xFF0C0D10).copy(alpha = .62f))
                        }.border(3.dp, Color.White, RoundedCornerShape(28.dp)))
                    }
                    Column(Modifier.widthIn(max = 480.dp).heightIn(max = most).verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Scan the code", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                        Text(
                            if (wrong) "$NOT_A_CODE On your computer, it's in Settings > Sync." else "Point your phone at the code on your computer.",
                            Modifier.padding(top = 4.dp, bottom = 20.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center,
                        )
                        BigButton(CardButton("Paste a code instead", onClick = onPaste))
                    }
                }
            }
        }
    }
}

/** The library's bare camera view: its own scanning page can write the picture of a code to the disk. */
@Composable
private fun CameraScanner(modifier: Modifier, onText: (String) -> Unit, onFail: () -> Unit) {
    val context = LocalContext.current
    val text by rememberUpdatedState(onText)
    val fail by rememberUpdatedState(onFail)
    val camera = remember(context) {
        BarcodeView(context).apply {
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
            framingRectSize = Size(Int.MAX_VALUE, Int.MAX_VALUE) // reads the whole picture, not only its middle
            addStateListener(object : CameraPreview.StateListener {
                override fun previewSized() {}
                override fun previewStarted() {}
                override fun previewStopped() {}
                override fun cameraError(error: Exception?) = fail()
                override fun cameraClosed() {}
            })
            decodeContinuous { result -> result.text?.let { text(it) } }
        }
    }
    AndroidView({ camera }, modifier)
    LifecycleResumeEffect(camera) {
        camera.resume()
        onPauseOrDispose { camera.pause() }
    }
}

// questions

/** The words scroll, so the buttons stay in view with a long name or large text. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Question(title: String, onClose: () -> Unit, buttons: @Composable () -> Unit, words: @Composable () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    BasicAlertDialog(onClose, Modifier.padding(24.dp), DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(shape = RoundedCornerShape(28.dp), color = scheme.surface, contentColor = scheme.onSurfaceVariant) {
            Column(Modifier.padding(24.dp)) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), Arrangement.spacedBy(14.dp)) {
                    Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall, color = scheme.onSurface)
                    words()
                }
                buttons()
            }
        }
    }
}

@Composable
private fun Words(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium)

@Composable
private fun Buttons(content: @Composable () -> Unit) =
    FlowRow(Modifier.fillMaxWidth().padding(top = 18.dp), Arrangement.spacedBy(8.dp, Alignment.End), itemVerticalAlignment = Alignment.CenterVertically) { content() }

@Composable
private fun UnpairDialog(desktop: String, onUnpair: () -> Unit, onClose: () -> Unit) = Question("Unpair $desktop?", onClose, {
    Buttons {
        TextButton(onClose) { Text("Cancel") }
        TextButton(onUnpair, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Unpair") }
    }
}) { Words("Syncing stops. Everything already on this phone and your computer stays. To sync again, pair again.") }

@Composable
private fun RemovalDialog(q: SyncAnswer.Ask, desktop: String, onAnswer: (Boolean) -> Unit, onClose: () -> Unit) = Question("Remove these from this phone?", onClose, {
    Column(Modifier.padding(top = 18.dp), Arrangement.spacedBy(8.dp)) {
        BigButton(CardButton("Keep and put back", true) { onAnswer(false) })
        TextButton({ onAnswer(true) }, Modifier.fillMaxWidth().heightIn(min = 48.dp), colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Remove here") }
    }
}) {
    val scheme = MaterialTheme.colorScheme
    Words("They are no longer on $desktop. Remove them here too, or keep them and put them back on the computer.")
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(scheme.surfaceContainerHigh).padding(horizontal = 14.dp, vertical = 6.dp)) {
        listOf(
            q.songs to if (q.songs == 1) "song in playlists" else "songs in playlists",
            q.playlists to if (q.playlists == 1) "playlist" else "playlists",
            q.notes to if (q.notes == 1) "note, trim, artist or station" else "notes, trims, artists and stations",
        ).filter { it.first > 0 }.forEach { (n, what) ->
            Row(Modifier.fillMaxWidth().padding(vertical = 7.dp).semantics(mergeDescendants = true) {}, Arrangement.spacedBy(12.dp)) {
                Text("$n", Modifier.widthIn(min = 30.dp).alignByBaseline(), style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"), fontWeight = FontWeight.Bold, color = scheme.onSurface, textAlign = TextAlign.End)
                Text(what, Modifier.weight(1f).alignByBaseline(), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurface)
            }
        }
    }
    Words("Saved song files stay on this phone. Nothing syncs until you choose.")
}

@Composable
private fun AddOnDialog(addOn: AddOn, desktop: String, onTurnOn: () -> Unit, onKeepOff: () -> Unit) = Question("New add-on", onKeepOff, {
    val scheme = MaterialTheme.colorScheme
    Buttons {
        TextButton(onTurnOn) { Text("Turn on") }
        Button(onKeepOff, Modifier.heightIn(min = 48.dp), colors = ButtonDefaults.buttonColors(scheme.surfaceContainerHigh, scheme.onSurface)) { Text("Keep it off") }
    }
}) {
    val scheme = MaterialTheme.colorScheme
    Words("It came from $desktop and is off on this phone.")
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(scheme.surfaceContainerHigh).padding(14.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(scheme.outline).clearAndSetSemantics {}, Alignment.Center) {
            Text(addOn.name.take(1).uppercase(), color = scheme.onSurface, fontWeight = FontWeight.ExtraBold, fontSize = 17.sp)
        }
        Column(Modifier.weight(1f)) {
            Text(addOn.name, style = MaterialTheme.typography.bodyLarge, color = scheme.onSurface)
            Text(addOnHost(addOn.base), style = MaterialTheme.typography.bodySmall)
        }
    }
    Words("If you turn it on, it gets the title, artist and length of songs, nothing else. You can also turn it on later in Sound & playback, under Lossless.")
}
