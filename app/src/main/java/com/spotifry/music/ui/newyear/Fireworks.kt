package com.spotifry.music.ui.newyear

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Fireworks from design/new-year. Every spark's place is worked out from the time alone, so nothing is stored between
 * frames. Places and sizes are in the mockup's units; the caller scales the canvas.
 */

internal val Gold = Color(0xFFFFC24D)
internal val Hot = Color(0xFFFFF4DC)
internal val Rose = Color(0xFFFF6F7D)

/** WILLOW hangs longer and falls in long tails; DOUBLE has a small ball inside the big one. */
internal enum class Burst(val sparks: Int, val life: Float, val drag: Float, val fall: Float, val tail: Float) {
    ROUND(60, 1.25f, 3.4f, 46f, .17f), DOUBLE(72, 1.25f, 3.4f, 46f, .17f), WILLOW(46, 1.9f, 2.3f, 62f, .34f)
}

/** The same numbers for the same seed, on every phone. */
internal class Dice(private var s: Long) {
    fun next(): Float { s = s * 16807 % 2147483647; return s / 2147483647f }
}

private class Spark(val dx: Float, val dy: Float, val life: Float, val width: Float, val phase: Float, val hot: Boolean)

/** One rocket: launched at [at] ms, bursting at [x], [y] with sparks that reach [r]. */
internal class Shell(val x: Float, val y: Float, val r: Float, val at: Float, val kind: Burst, val color: Color, seed: Long) {
    private val dice = Dice(seed)
    private val sparks = List(kind.sparks) { i ->
        val inner = kind == Burst.DOUBLE && i % 3 == 0
        val a = dice.next() * 2 * PI.toFloat()
        // a ball seen from the side, so its middle fills too
        val z = dice.next() * 2 - 1
        val v = (if (inner) .45f else 1f) * (.86f + .2f * dice.next()) * (.35f + .65f * sqrt(1 - z * z))
        Spark(cos(a) * v, sin(a) * v, kind.life * (.75f + .4f * dice.next()), .8f + dice.next() * .9f, dice.next() * 6.3f, inner || dice.next() < .18f)
    }
    private val sway = (dice.next() - .5f) * 26

    /** Seconds since the burst; below 0 while the rocket climbs. */
    fun age(ms: Float) = (ms - at) / 1000 - RISE

    /** Air slows a spark quickly, then it falls. */
    private fun place(p: Spark, t: Float): Offset {
        val e = 1 - exp(-kind.drag * t)
        return Offset(x + p.dx * r * e, y + p.dy * r * e + kind.fall * (t - e / kind.drag))
    }

    /** [floor]: where the rocket starts. [dark]: light adds up on a dark page; on a light one plain, deeper colours show better. */
    fun draw(d: DrawScope, ms: Float, floor: Float, dark: Boolean) {
        val t = age(ms)
        if (t < -RISE) return
        val blend = if (dark) BlendMode.Plus else BlendMode.SrcOver
        if (t < 0) return rocket(d, t + RISE, floor, dark, blend)
        if (t < FLASH) {
            val f = 1 - t / FLASH
            val light = if (dark) Color(0xFFFFF0CD).copy(alpha = .75f * f * f) else Color(0xFFFFBE5A).copy(alpha = .6f * f * f)
            d.drawCircle(Brush.radialGradient(listOf(light, light.copy(alpha = 0f)), Offset(x, y), r * .8f), r * .8f, Offset(x, y), blendMode = blend)
        }
        for (p in sparks) {
            val u = t / p.life
            if (u >= 1) continue
            var a = (1 - u).pow(1.25f)
            if (u > .5f) a *= .55f + .45f * sin(t * 42 + p.phase) // flickers as it dies
            if (a <= .02f) continue
            val c = if (!p.hot) color else if (dark) Hot else Color(0xFFD9820F)
            val head = place(p, t)
            var from = head
            for (j in 1..TAIL_PARTS) {
                val to = place(p, maxOf(0f, t - kind.tail * j / TAIL_PARTS))
                d.drawLine(c, from, to, p.width * (1.5f - .9f * j / TAIL_PARTS), StrokeCap.Round, alpha = a * (1 - (j - 1f) / TAIL_PARTS) * .9f, blendMode = blend)
                from = to
            }
            if (dark) d.drawCircle(Hot, p.width * .75f, head, a * (1 - u * .6f), blendMode = blend)
        }
    }

    private fun rocket(d: DrawScope, t: Float, floor: Float, dark: Boolean, blend: BlendMode) {
        for (j in 0 until 30) {
            val q = t - j * .008f
            if (q < 0) break
            val k = 1 - (1 - q / RISE).pow(2.2f)
            val c = if (j < 2) (if (dark) Hot else Color(0xFFC46A00)) else if (dark) Gold else Color(0xFFB4570A)
            d.drawCircle(c, 1.7f * (1 - j / 34f), Offset(x + sway * (1 - k) + sin(q * 60 + j) * .7f, floor + (y - floor) * k), (1 - j / 30f) * (1 - .5f * t / RISE) * .9f, blendMode = blend)
        }
    }

    private companion object {
        const val RISE = .62f
        const val FLASH = .28f
        const val TAIL_PARTS = 6
    }
}

/** Milliseconds since this first showed, frame by frame up to [end]; then nothing runs, and [onEnd] is called. */
@Composable
internal fun showClock(end: Float, onEnd: () -> Unit = {}): State<Float> {
    val ms = remember { mutableFloatStateOf(0f) }
    val done = rememberUpdatedState(onEnd)
    LaunchedEffect(end) {
        val start = withFrameMillis { it }
        while (ms.floatValue < end) withFrameMillis { ms.floatValue = minOf(end, (it - start).toFloat()) }
        done.value()
    }
    return ms
}
