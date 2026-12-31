package com.spotifry.music.ui.newyear

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.spotifry.music.ui.components.rememberStill
import com.spotifry.music.ui.settings.BlurBehind
import com.spotifry.music.ui.theme.isDark
import java.time.LocalDate
import kotlin.math.exp

/*
 * New Year 2027: a greeting and fireworks on Home, and a thank-you popup after the update. It ends by itself after
 * [LAST_DAY]; the whole package and its few callers can be deleted then.
 */

private val FIRST_DAY = LocalDate.of(2026, 12, 31)
private val LAST_DAY = LocalDate.of(2027, 1, 7)

fun isNewYear(day: LocalDate) = day in FIRST_DAY..LAST_DAY

/** Home's greeting without its full stop, or null on every other day. */
fun newYearGreeting(day: LocalDate): String? = if (!isNewYear(day)) null else if (day == FIRST_DAY) "Goodbye, 2026" else "Happy New Year"

/** The popup is for people who updated: a new install has the welcome screens. */
fun newYearPopupDue(day: LocalDate, shown: Boolean, newInstall: Boolean) = isNewYear(day) && !shown && !newInstall

/** Kept in its own file, so it stays out of backups and sync. */
object NewYearSeen {
    private fun prefs(context: Context) = context.getSharedPreferences("new_year", Context.MODE_PRIVATE)
    fun popup(context: Context) = prefs(context).getBoolean("popup_2027", false)
    fun markPopup(context: Context) = prefs(context).edit().putBoolean("popup_2027", true).apply()
    /** Home's fireworks go off once each time the app starts. */
    var home = false
}

private const val HOME_MS = 5600f

/** Four fireworks behind the top of Home, once, then [onEnd]. Takes no touches. */
@Composable
fun HomeFireworks(onEnd: () -> Unit) {
    val dark = isDark()
    val accent = MaterialTheme.colorScheme.primary
    val shells = remember(dark, accent) {
        listOf(
            Shell(318f, 92f, 92f, 150f, Burst.ROUND, accent, 11),
            Shell(110f, 74f, 62f, 800f, Burst.ROUND, if (dark) Gold else Color(0xFFB4570A), 23),
            Shell(224f, 66f, 70f, 1350f, Burst.DOUBLE, if (dark) Rose else Color(0xFFC22B45), 37),
            Shell(330f, 104f, 112f, 2150f, Burst.WILLOW, if (dark) Gold else Color(0xFFA86400), 51),
        )
    }
    val ms by showClock(HOME_MS, onEnd)
    val status = WindowInsets.statusBars
    Canvas(Modifier.fillMaxSize()) {
        // the mockup is 412 wide with a 30 high status bar; a tablet spreads the bursts instead of blowing them up
        val k = size.width / 412f
        val u = minOf(k, 1.3f * density)
        val top = status.getTop(this) - 30.dp.toPx()
        shells.forEach { s ->
            drawContext.canvas.save()
            drawContext.canvas.translate(s.x * k - s.x * u, top)
            scale(u, Offset.Zero) { s.draw(this, ms, 400f, dark) }
            drawContext.canvas.restore()
        }
    }
}

private const val W = 340f
private const val H = 230f
private const val POPUP_MS = 7200f
/** The moment shown when the phone's animations are off: the willow hangs open. */
private const val POPUP_STILL = 3100f

@Composable
fun NewYearDialog(onDismiss: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Dialog(onDismiss) {
        BlurBehind()
        Surface(Modifier.widthIn(max = 340.dp), RoundedCornerShape(28.dp), scheme.surface) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                NightShow()
                Column(Modifier.padding(start = 24.dp, top = 22.dp, end = 24.dp, bottom = 20.dp)) {
                    Text("Happy New Year", Modifier.semantics { heading() }, style = type.headlineSmall.copy(fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight(650)))
                    Text(
                        "Thank you for listening with Spotifry. We hope 2027 is full of songs you love.",
                        Modifier.padding(top = 8.dp), style = type.bodyLarge.copy(lineHeight = 23.sp), color = scheme.onSurfaceVariant,
                    )
                    Button(onDismiss, Modifier.padding(top = 20.dp).fillMaxWidth().heightIn(min = 52.dp)) { Text("Start listening", style = type.labelLarge.copy(fontSize = 16.sp)) }
                }
            }
        }
    }
}

/** The popup's picture: fireworks over a city, always at night whatever the theme. */
@Composable
private fun NightShow() {
    val scene = remember { NightScene() }
    val ms by if (rememberStill()) remember { mutableFloatStateOf(POPUP_STILL) } else showClock(POPUP_MS)
    Canvas(Modifier.fillMaxWidth().aspectRatio(W / H).clipToBounds()) { scale(size.width / W, Offset.Zero) { scene.draw(this, ms) } }
}

private class Building(val x: Float, val width: Float, val height: Float)

private class NightScene {
    private val shells = listOf(
        Shell(92f, 92f, 72f, 200f, Burst.ROUND, Color(0xFFFF8A3D), 5), Shell(246f, 76f, 82f, 900f, Burst.DOUBLE, Rose, 17),
        Shell(168f, 76f, 92f, 1800f, Burst.WILLOW, Gold, 29), Shell(70f, 70f, 56f, 2900f, Burst.ROUND, Hot, 41),
        Shell(270f, 96f, 66f, 3300f, Burst.ROUND, Color(0xFFFF8A3D), 53), Shell(170f, 78f, 88f, 4100f, Burst.DOUBLE, Gold, 67),
    )
    private class Dot(val at: Offset, val r: Float, val alpha: Float)
    private val stars = Dice(97).let { d -> List(34) { Dot(Offset(d.next() * W, d.next() * 150), .4f + d.next() * .7f, .18f + d.next() * .4f) } }

    /** Five buildings shaped like the logo's five bars, tallest first unless [flip]. */
    private fun block(x: Float, w: Float, gap: Float, tall: Float, flip: Boolean): List<Building> {
        val bars = listOf(1f, .77f, .54f, .31f, .15f).let { if (flip) it.reversed() else it }
        return bars.mapIndexed { i, b -> Building(x + i * (w + gap), w, tall * (.3f + .7f * b)) }
    }
    private val near = block(-6f, 15f, 4f, 58f, false) + block(92f, 15f, 4f, 48f, true) + block(189f, 15f, 4f, 62f, false) + block(286f, 15f, 4f, 46f, true)
    private val farPath = outline(block(-14f, 19f, 5f, 72f, true) + block(108f, 19f, 5f, 84f, false) + block(228f, 19f, 5f, 78f, true))
    private val nearPath = outline(near)
    private fun outline(city: List<Building>) = Path().apply {
        city.forEach { b ->
            val round = CornerRadius(b.width / 2)
            addRoundRect(RoundRect(Rect(b.x, H - b.height, b.x + b.width, H + 10), round, round))
        }
    }
    private val windows = Dice(211).let { d ->
        buildList {
            near.forEach { b ->
                var y = H - b.height + 12
                while (y < H - 6) {
                    for (x in listOf(b.x + 4, b.x + b.width - 6.5f)) if (d.next() < .26f) add(Dot(Offset(x, y), 0f, .35f + d.next() * .5f))
                    y += 9
                }
            }
        }
    }

    /** How strongly a burst [t] seconds old lights what is around it. */
    private fun glow(t: Float) = if (t < 0) 0f else if (t < .06f) t / .06f else exp(-(t - .06f) * 2.6f)

    private fun DrawScope.pool(at: Offset, r: Float, c: Color, a: Float) = drawCircle(
        Brush.radialGradient(0f to c.copy(alpha = a), .35f to c.copy(alpha = a * .5f), .7f to c.copy(alpha = a * .12f), 1f to c.copy(alpha = 0f), center = at, radius = r),
        r, at, blendMode = BlendMode.Plus,
    )

    fun draw(d: DrawScope, ms: Float) = with(d) {
        drawRect(Brush.verticalGradient(0f to Color(0xFF090A14), .6f to Color(0xFF17152C), 1f to Color(0xFF3A2338), startY = 0f, endY = H), size = Size(W, H))
        stars.forEach { drawCircle(Color.White, it.r, it.at, it.alpha) }
        shells.forEach { s ->
            val t = s.age(ms)
            glow(t).let { if (it > .01f) pool(Offset(s.x, s.y), s.r * 2.3f, s.color, .42f * it) }
            // smoke, drifting off after the burst
            if (t > .3f && t < 4.5f) {
                val a = minOf(1f, (t - .3f) / .8f) * (1 - (t - .3f) / 4.2f)
                repeat(4) { i -> pool(Offset(s.x + (i - 1.5f) * s.r * .42f + t * 7, s.y + (if (i % 2 == 0) -7 else 9) - t * 2), s.r * .55f, Color(0xFF8C86A8), .085f * a) }
            }
        }
        shells.forEach { it.draw(this, ms, H - 20, true) }
        // the city stands in front, and each burst lights the side of it that is near
        city(farPath, Color(0xFF1C182F), .5f, ms)
        city(nearPath, Color(0xFF0C0B17), .32f, ms)
        windows.forEach { drawRect(Color(0xFFFFC879), it.at, Size(2.5f, 3.5f), it.alpha) }
    }

    private fun DrawScope.city(path: Path, color: Color, catches: Float, ms: Float) {
        drawPath(path, color)
        clipPath(path) { shells.forEach { s -> glow(s.age(ms)).let { if (it > .01f) pool(Offset(s.x, s.y + 20), s.r * 2.4f, s.color, catches * it) } } }
    }
}
