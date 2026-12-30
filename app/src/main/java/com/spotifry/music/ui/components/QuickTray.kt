package com.spotifry.music.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.spotifry.music.data.source.Song
import com.spotifry.music.data.source.isLocal
import com.spotifry.music.data.source.isRadio
import com.spotifry.music.ui.Icons
import com.spotifry.music.ui.nowplaying.SaveUi
import com.spotifry.music.ui.theme.isDark

val QUICK_TRAY_HEIGHT = 76.dp

/** The buttons that open when the mini player is held. [stays]: a tap on it leaves the tray open, to skip several songs. */
enum class Quick(val stays: Boolean = false) {
    Previous(stays = true), PlayPause(stays = true), Next(stays = true), Save,
    /** Already on this phone: only shown. It never removes the song, as a slip of the finger would lose the download. */
    Saved,
    Playlist, Sleep,
}

/** Left to right. The full bar has its own pause and next; the circle's sit at the right, nearest the thumb. Live radio has none: too few of them work on a station. */
fun quickButtons(song: Song, folded: Boolean, save: SaveUi): List<Quick> {
    val keep = if (save is SaveUi.Saved || save is SaveUi.Saving) Quick.Saved else Quick.Save
    val all = if (folded) listOf(keep, Quick.Playlist, Quick.Previous, Quick.PlayPause, Quick.Next)
    else listOf(Quick.Previous, keep, Quick.Playlist, Quick.Sleep)
    return when {
        song.isRadio -> emptyList()
        song.isLocal -> all - keep
        else -> all
    }
}

/** Whether the tray is open, and which button the held finger is on. */
class QuickHold {
    var open by mutableStateOf(false)
        private set
    var hot by mutableStateOf<Quick?>(null)
        private set
    internal var player: LayoutCoordinates? = null
    internal val cells = mutableMapOf<Quick, LayoutCoordinates>()

    fun open() { open = true }
    fun close() { open = false; hot = null }

    /** [at] is measured from the mini player's own corner. */
    internal fun moveTo(at: Offset) {
        val root = player?.takeIf { it.isAttached }?.localToRoot(at)
        hot = if (root == null) null else cells.entries.firstOrNull { (q, c) -> q != Quick.Saved && c.isAttached && c.boundsInRoot().contains(root) }?.key
    }

    internal fun leave() { hot = null }
}

/**
 * Hold to open the tray, then slide onto a button and let go to run it; letting go elsewhere leaves the tray open. It listens
 * before the mini player's own buttons do, so a hold can start on them and its release is not also a tap.
 */
fun Modifier.quickHold(hold: QuickHold, onPick: (Quick) -> Unit): Modifier = composed {
    val haptics = LocalHapticFeedback.current
    val pick by rememberUpdatedState(onPick)
    semantics { onLongClick("Quick buttons") { hold.open(); true } }
        .onGloballyPositioned { hold.player = it }
        .pointerInput(hold) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val wasOpen = hold.open
                if (wasOpen) down.consume()
                else {
                    val ended = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                        while (true) {
                            val c = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id }
                            if (c == null || !c.pressed || (c.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                        }
                        true
                    }
                    if (ended != null) return@awaitEachGesture
                    hold.open()
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                }
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val c = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!wasOpen) hold.moveTo(c.position)
                        event.changes.forEach { it.consume() }
                        if (!c.pressed) {
                            if (wasOpen) hold.close() else hold.hot?.let { hold.close(); pick(it) }
                            break
                        }
                    }
                } finally { hold.leave() }
            }
        }
}

/** The row of buttons itself. The caller puts it above the mini player. */
@Composable
fun QuickTray(hold: QuickHold, buttons: List<Quick>, playing: Boolean, folded: Boolean, onPick: (Quick) -> Unit, modifier: Modifier = Modifier) {
    val still = rememberStill()
    // out of the mini player: the bar's middle, or the circle at the right end
    val from = TransformOrigin(if (folded) .92f else .5f, 1f)
    val ease = CubicBezierEasing(.2f, .8f, .2f, 1f)
    AnimatedVisibility(
        hold.open, modifier,
        enter = if (still) EnterTransition.None else fadeIn(tween(160)) + scaleIn(tween(240, easing = ease), .9f, from),
        exit = if (still) ExitTransition.None else fadeOut(tween(160)) + scaleOut(tween(200, easing = ease), .9f, from),
    ) {
        val dark = isDark()
        val shape = RoundedCornerShape(32.dp)
        val shade = if (dark) Color.Black.copy(alpha = .45f) else Color(0xFF15181C).copy(alpha = .10f)
        Row(
            Modifier.fillMaxWidth().height(QUICK_TRAY_HEIGHT).shadow(14.dp, shape, ambientColor = shade, spotColor = shade).clip(shape)
                .background(MaterialTheme.colorScheme.surface.copy(alpha = .94f))
                .border(1.dp, if (dark) Color.White.copy(alpha = .10f) else Color(0xFF15181C).copy(alpha = .08f), shape).padding(5.dp),
        ) {
            buttons.forEach { q ->
                androidx.compose.runtime.key(q) {
                    Cell(q, playing, hold.hot == q, still, hold, Modifier.weight(1f)) { if (!q.stays) hold.close(); onPick(q) }
                }
            }
        }
    }
}

@Composable
private fun Cell(q: Quick, playing: Boolean, hot: Boolean, still: Boolean, hold: QuickHold, modifier: Modifier, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val (icon, label) = face(q, playing)
    val size by animateFloatAsState(if (hot) 1.25f else 1f, tween(if (still) 0 else 140), label = "quick icon")
    DisposableEffect(q) { onDispose { hold.cells.remove(q) } }
    Column(
        modifier.fillMaxHeight().onGloballyPositioned { hold.cells[q] = it }.clip(RoundedCornerShape(27.dp))
            .background(if (hot) scheme.onBackground.copy(alpha = .11f) else Color.Transparent)
            .then(if (q == Quick.Saved) Modifier.semantics(mergeDescendants = true) {} else Modifier.clickable(role = Role.Button, onClick = onClick)),
        Arrangement.spacedBy(4.dp, Alignment.CenterVertically), Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, Modifier.size(24.dp).scale(size), tint = if (hot || q == Quick.Saved) scheme.primary else scheme.onSurface)
        Text(label, color = scheme.onSurface, fontSize = 12.sp, lineHeight = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private fun face(q: Quick, playing: Boolean): Pair<ImageVector, String> = when (q) {
    Quick.Previous -> Icons.Prev to "Previous"
    Quick.PlayPause -> if (playing) Icons.Pause to "Pause" else Icons.Play to "Play"
    Quick.Next -> Icons.Next to "Next"
    Quick.Save -> Icons.Download to "Save"
    Quick.Saved -> Icons.Check to "Saved"
    Quick.Playlist -> Icons.PlaylistAdd to "Playlist"
    Quick.Sleep -> Icons.Clock to "Sleep"
}
