package com.spotifry.music.ui.nowplaying

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Slider
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import com.spotifry.music.data.cast.Renderer
import com.spotifry.music.player.CastState
import com.spotifry.music.player.LostTv
import kotlin.math.roundToInt
import com.spotifry.music.player.AudioReadings
import com.spotifry.music.player.OutputInfo
import com.spotifry.music.player.OutputKind
import com.spotifry.music.player.OutputLook
import com.spotifry.music.player.PipelineIcon
import com.spotifry.music.player.bitsOf
import com.spotifry.music.player.codecName
import com.spotifry.music.player.hzText
import com.spotifry.music.player.outputInfo
import com.spotifry.music.ui.Icons

/** Where the sound goes now, updated when headphones come or go. */
@Composable
fun rememberOutput(): OutputInfo {
    val context = LocalContext.current
    val out by produceState(outputInfo(context), context) {
        val audio = context.getSystemService(AudioManager::class.java)
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) { value = outputInfo(context) }
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) { value = outputInfo(context) }
        }
        audio.registerAudioDeviceCallback(callback, android.os.Handler(android.os.Looper.getMainLooper()))
        awaitDispose { audio.unregisterAudioDeviceCallback(callback) }
    }
    return out
}

fun outputIcon(look: OutputLook): ImageVector = when (look) {
    OutputLook.Speaker -> Icons.Output
    OutputLook.Headphones -> Icons.Headphones
    OutputLook.Earbuds -> Icons.Earbuds
}

/** "FLAC · 24-bit · 96 kHz", from the same readings as the Audio pipeline; null before anything has played. */
internal fun formatSummary(r: AudioReadings): String? {
    if (r.mime == null) return null
    return listOfNotNull(codecName(r.mime), r.decodedEncoding?.let(::bitsOf)?.let { "$it-bit" }, r.sampleRate?.let(::hzText)).joinToString(" · ")
}

/**
 * The output button's sheet: the device playing now, the way to Android's own output choice ([onOtherDevice], left out
 * when the phone has none), TVs and speakers on the same Wi-Fi, and the Audio pipeline. Volume only for a TV: the phone's
 * own is on its keys. While a TV plays, the pipeline is left out, since none of its steps touch what is heard.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OutputSheet(
    output: OutputInfo, canPick: Boolean, format: String?, onOtherDevice: () -> Unit, onPipeline: () -> Unit, onDismiss: () -> Unit,
    tv: CastState = CastState(), onSearch: () -> Unit = {}, onConnect: (Renderer) -> Unit = {}, onLeave: () -> Unit = {}, onVolume: (Int) -> Unit = {},
) {
    ModalBottomSheet(onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        OutputList(output, canPick, format, onOtherDevice, onPipeline, tv, onSearch, onConnect, onLeave, onVolume)
    }
}

/** What the sheet holds, apart so a test can show it without the sheet's window. */
@Composable
internal fun OutputList(
    output: OutputInfo, canPick: Boolean, format: String?, onOtherDevice: () -> Unit, onPipeline: () -> Unit,
    tv: CastState, onSearch: () -> Unit, onConnect: (Renderer) -> Unit, onLeave: () -> Unit, onVolume: (Int) -> Unit,
) {
    val faint = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 24.dp)) {
        Text("Audio output", Modifier.padding(start = 24.dp, end = 24.dp, bottom = 14.dp), style = SheetTitle)
        val on = tv.on
        if (on == null) {
            val kind = when (output.kind) { OutputKind.Phone -> "This phone"; OutputKind.Bluetooth -> "Bluetooth"; OutputKind.Usb -> "USB"; OutputKind.Wired -> "Wired" }
            OutputCard(outputIcon(output.look), output.name, "$kind · playing here", on = true)
        } else {
            OutputCard(Icons.TvSpeaker, on.name, "Playing here", on = true) { tv.volume?.let { TvVolume(it, onVolume) } }
            Text(
                (if (tv.volume == null) "Change the volume on the device itself. " else "") +
                    "Keep this phone on the same Wi-Fi: it sends the music. Equalizer, same volume, fades, speed and skip silence don't work here.",
                Modifier.padding(start = 24.dp, end = 24.dp, bottom = 14.dp), fontSize = 14.sp, lineHeight = 20.sp, color = faint,
            )
            OutputCard(outputIcon(output.look), "Play on this phone", "Goes on from the same second", onClick = onLeave)
        }
        Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp).height(48.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Text("TVs and speakers", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            if (tv.searching) Row(Modifier.padding(end = 12.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                Text("Searching", fontSize = 14.sp, color = faint)
                Spinner()
            } else TextButton(onSearch, Modifier.height(48.dp)) { Text("Search again", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface) }
        }
        val others = tv.devices.filter { it.id != on?.id }
        for (d in others) {
            val busy = tv.connecting == d.id
            val failed = tv.failed == d.id
            OutputCard(
                Icons.TvSpeaker, d.name, if (busy) "Connecting…" else if (failed) "Couldn't connect. Tap to try again" else d.model ?: "On this Wi-Fi",
                bad = failed, busy = busy, onClick = { onConnect(d) },
            )
        }
        if (others.isEmpty() && !tv.searching) Text(
            if (on != null) "No other device found." else "Nothing found. Turn the TV or speaker on, and connect it to the same Wi-Fi as this phone.",
            Modifier.padding(start = 24.dp, end = 24.dp, bottom = 16.dp), fontSize = 15.sp, lineHeight = 22.sp, color = faint,
        )
        if (on == null) {
            if (canPick) OutputCard(pipelineIcon(PipelineIcon.Bluetooth), "Another device", "Bluetooth, USB or wired headphones", onClick = onOtherDevice)
            OutputCard(pipelineIcon(PipelineIcon.Equalizer), "Audio pipeline", format ?: "Every step from the file to your ears", onClick = onPipeline)
        }
    }
}

@Composable
private fun Spinner() = CircularProgressIndicator(Modifier.size(20.dp), color = MaterialTheme.colorScheme.onSurface, strokeWidth = 2.5.dp)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TvVolume(volume: Int, onVolume: (Int) -> Unit) {
    val ink = MaterialTheme.colorScheme.onSurface
    Row(Modifier.fillMaxWidth().padding(top = 8.dp).height(48.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
        Box(Modifier.size(44.dp), Alignment.Center) { Icon(pipelineIcon(PipelineIcon.Volume), null, Modifier.size(22.dp)) }
        Slider(
            volume.toFloat(), { onVolume(it.roundToInt()) }, Modifier.weight(1f).height(48.dp).semantics { contentDescription = "Volume" }, valueRange = 0f..100f,
            thumb = { Spacer(Modifier.size(0.dp, 20.dp)) },
            track = {
                Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(ink.copy(alpha = .16f))) {
                    Box(Modifier.fillMaxWidth(volume / 100f).height(6.dp).clip(CircleShape).background(ink))
                }
            },
        )
        Text("$volume", Modifier.width(26.dp), fontSize = 14.sp, textAlign = TextAlign.End, maxLines = 1)
    }
}

/** The TV stopped answering in the middle of a song. The phone stays quiet until asked: it could be in a pocket or a meeting. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LostTvSheet(lost: LostTv, onPhone: () -> Unit, onRetry: () -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.navigationBarsPadding().padding(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            Text("Lost ${lost.device.name}", Modifier.padding(horizontal = 8.dp), style = SheetTitle)
            Text(
                "${lost.title.ifBlank { "The song" }} stopped at ${formatTime(lost.positionMs)}. The device may be off, or the Wi-Fi dropped.",
                Modifier.padding(start = 8.dp, end = 8.dp, top = 12.dp, bottom = 18.dp), fontSize = 15.sp, lineHeight = 22.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onPhone, Modifier.fillMaxWidth().height(52.dp)) { Text("Play on this phone", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
            FilledTonalButton(onRetry, Modifier.padding(top = 10.dp).fillMaxWidth().height(52.dp)) {
                Text("Try ${lost.device.name} again", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun OutputCard(icon: ImageVector, title: String, detail: String, on: Boolean = false, bad: Boolean = false, busy: Boolean = false, onClick: (() -> Unit)? = null, below: @Composable () -> Unit = {}) {
    val scheme = MaterialTheme.colorScheme
    fun mix(a: Float) = scheme.onSurface.copy(alpha = a).compositeOver(scheme.surface)
    Column(
        Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp).fillMaxWidth().defaultMinSize(minHeight = 76.dp).clip(RoundedCornerShape(22.dp))
            .background(mix(if (on) .13f else .06f)).let { if (onClick != null) it.clickable(enabled = !busy, onClick = onClick) else it }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        Arrangement.Center,
    ) {
    Row(
        Modifier.fillMaxWidth(),
        Arrangement.spacedBy(14.dp), Alignment.CenterVertically,
    ) {
        Box(Modifier.size(44.dp).clip(CircleShape).background(mix(.10f)), Alignment.Center) { Icon(icon, null, Modifier.size(24.dp)) }
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, Modifier.padding(top = 2.dp), fontSize = 14.sp, color = if (bad) scheme.error else scheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (on) Icon(Icons.Check, "Playing here", Modifier.size(22.dp))
        else if (busy) Spinner()
        else Icon(Icons.Chevron, null, Modifier.size(22.dp), tint = scheme.onSurfaceVariant)
    }
    below()
    }
}

internal val SheetTitle @Composable get() = MaterialTheme.typography.headlineSmall.copy(fontSize = 21.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp)
