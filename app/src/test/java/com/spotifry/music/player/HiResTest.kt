package com.spotifry.music.player

import android.media.AudioFormat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.audio.AudioSink
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAudioTrack
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Plays through the real sink and our whole chain, and reads what Android is handed. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [34])
class HiResTest {
    private val sent = ByteArrayOutputStream()
    private var sentAs = 0
    private var rules = SilenceRules.DEFAULT_DB to SilenceRules.DEFAULT_CUT_PERCENT
    private val equalizer = EqualizerProcessor()
    private val loudness = LoudnessProcessor().apply { enabled = false }
    private val sink = soundSink(ApplicationProvider.getApplicationContext(), equalizer, loudness, SpatialProcessor(), SweepProcessor(), FineTuneProcessor()) { rules }

    @After fun tearDown() { sink.release(); ShadowAudioTrack.resetTest() }

    private fun format(encoding: Int, channels: Int = 2, rate: Int = 48_000) =
        Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setPcmEncoding(encoding).setChannelCount(channels).setSampleRate(rate).build()

    private fun play(f: Format, bytes: ByteBuffer) {
        ShadowAudioTrack.addAudioDataListener { _, data, format -> sent.write(data); sentAs = format.encoding }
        sink.configure(AudioSink.AudioSinkConfig.Builder(f).build())
        sink.play()
        var tries = 0
        while (!sink.handleBuffer(bytes, 0, 1) && ++tries < 1_000) Unit
        sink.playToEndOfStream()
        assertTrue("all of it was taken", !bytes.hasRemaining())
    }

    private fun buffer(size: Int) = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
    private fun pcm24(s: IntArray) = buffer(s.size * 3).also { b -> s.forEach { b.put(it.toByte()); b.put((it shr 8).toByte()); b.put((it shr 16).toByte()) }; b.flip() }
    private fun floats() = ByteBuffer.wrap(sent.toByteArray()).order(ByteOrder.nativeOrder()).asFloatBuffer().let { b -> FloatArray(b.remaining()) { b.get() } }

    /** Every sample equal, after the 20 ms the player itself fades in when it starts. */
    private fun same(wanted: FloatArray, got: FloatArray) {
        assertEquals(wanted.size, got.size)
        for (i in 2_000 until wanted.size) assertEquals("sample $i", wanted[i], got[i], 0f)
    }

    /** Quiet detail 16 bits can't hold, and peaks close to full level. */
    private val song = IntArray(9_600) { when (it % 4) { 0 -> 1; 1 -> -3; 2 -> 8_300_000; else -> -8_388_608 } }
    private val songAsFloat = FloatArray(song.size) { song[it] / 8_388_608f }

    @Test fun `a 24-bit song with everything off reaches Android whole`() {
        play(format(C.ENCODING_PCM_24BIT), pcm24(song))
        assertEquals(AudioFormat.ENCODING_PCM_FLOAT, sentAs)
        same(songAsFloat, floats())
    }

    @Test fun `float from the decoder reaches Android whole, mono too`() {
        play(format(C.ENCODING_PCM_FLOAT, channels = 1, rate = 96_000), buffer(song.size * 4).also { b -> songAsFloat.forEach { b.putFloat(it) }; b.flip() })
        assertEquals(AudioFormat.ENCODING_PCM_FLOAT, sentAs)
        same(songAsFloat, floats())
    }

    @Test fun `the equalizer works on a 24-bit song`() {
        equalizer.set(List(EQ_BANDS) { -1200 })
        play(format(C.ENCODING_PCM_24BIT), pcm24(IntArray(9_600) { if (it / 48 % 2 == 0) 4_000_000 else -4_000_000 }))
        assertEquals(AudioFormat.ENCODING_PCM_FLOAT, sentAs)
        val tail = floats().drop(4_800)
        assertTrue("peak ${tail.maxOf { abs(it) }}", tail.maxOf { abs(it) } in .05f..0.3f)
    }

    @Test fun `double speed halves a 24-bit song`() {
        sink.playbackParameters = androidx.media3.common.PlaybackParameters(2f)
        play(format(C.ENCODING_PCM_24BIT), pcm24(song))
        assertEquals(AudioFormat.ENCODING_PCM_FLOAT, sentAs)
        assertEquals(song.size / 2f, floats().size.toFloat(), song.size * .1f)
    }

    @Test fun `skip silence still cuts a 24-bit song, in 16-bit`() {
        sink.skipSilenceEnabled = true
        play(format(C.ENCODING_PCM_24BIT), pcm24(IntArray(192_000)))
        assertEquals(AudioFormat.ENCODING_PCM_16BIT, sentAs)
        assertTrue("sent ${sent.size()}", sent.size() < 192_000)
    }

    /** Two more seconds of silence into a song that is already playing. */
    private fun moreSilence(bytes: Int, atUs: Long) {
        sent.reset(); sentAs = 0
        val b = buffer(bytes)
        var tries = 0
        while (!sink.handleBuffer(b, atUs, 1) && ++tries < 1_000) org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(20))
        assertTrue("taken", !b.hasRemaining())
    }

    private fun start(encoding: Int) {
        ShadowAudioTrack.addAudioDataListener { _, data, format -> sent.write(data); sentAs = format.encoding }
        sink.configure(AudioSink.AudioSinkConfig.Builder(format(encoding)).build())
        sink.play()
    }

    @Test fun `skip silence switched during a 24-bit song takes hold at once, both ways`() {
        val size = 96_000 * 6
        start(C.ENCODING_PCM_24BIT)
        moreSilence(size, 0); assertEquals(AudioFormat.ENCODING_PCM_FLOAT, sentAs)
        sink.skipSilenceEnabled = true
        moreSilence(size, 2_000_000); assertEquals(AudioFormat.ENCODING_PCM_16BIT, sentAs)
        assertTrue("sent ${sent.size()}", sent.size() < 192_000)
        sink.skipSilenceEnabled = false
        // the same song started over: the player empties the sink but doesn't set it up again
        sink.flush()
        moreSilence(size, 0); assertEquals(AudioFormat.ENCODING_PCM_FLOAT, sentAs)
    }

    @Test fun `the silence sliders take hold during a song, and when it is started over`() {
        for (encoding in listOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT)) {
            val size = 96_000 * if (encoding == C.ENCODING_PCM_16BIT) 4 else 6
            sink.reset(); ShadowAudioTrack.resetTest()
            rules = SilenceRules.DEFAULT_DB to 100
            sink.skipSilenceEnabled = true
            start(encoding)
            moreSilence(size, 0); moreSilence(size, 2_000_000)
            val all = sent.size()
            rules = SilenceRules.DEFAULT_DB to 10
            moreSilence(size, 4_000_000)
            val little = sent.size()
            assertTrue("cut 100%: $all, then 10%: $little", little > 100_000 && little > all * 2)
            rules = SilenceRules.DEFAULT_DB to 100
            sink.flush()
            moreSilence(size, 0)
            assertTrue("back to 100%: ${sent.size()}", sent.size() < little / 2)
        }
    }

    @Test fun `a 16-bit song with everything off stays 16-bit and whole`() {
        val song = ShortArray(65_536) { (it - 32_768).toShort() }
        play(format(C.ENCODING_PCM_16BIT), buffer(song.size * 2).also { b -> song.forEach { b.putShort(it) }; b.flip() })
        assertEquals(AudioFormat.ENCODING_PCM_16BIT, sentAs)
        val out = ByteBuffer.wrap(sent.toByteArray()).order(ByteOrder.nativeOrder()).asShortBuffer()
        same(FloatArray(song.size) { song[it].toFloat() }, FloatArray(out.remaining()) { out.get().toFloat() })
    }

    @Test fun `spatial, tuning and the badge filter take float`() {
        val f = AudioProcessor.AudioFormat(96_000, 2, C.ENCODING_PCM_FLOAT)
        val steps = listOf(
            SpatialProcessor().apply { set(true, null) } to .2f,
            FineTuneProcessor().apply { set(FineTuneSetting(gainDb = -6)) } to .2506f,
            // the filter has only just started, so nearly nothing of the sound is through yet
            SweepProcessor().apply { set(FILTER_LOWPASS, 200f) } to 0f,
        )
        for ((p, wanted) in steps) {
            p.configure(f); p.flush(AudioProcessor.StreamMetadata.DEFAULT)
            assertTrue(p.javaClass.simpleName, p.isActive)
            p.queueInput(buffer(8).apply { putFloat(.5f); putFloat(-.1f); flip() })
            val out = p.output
            assertEquals(p.javaClass.simpleName, 8, out.remaining())
            assertEquals(p.javaClass.simpleName, wanted, out.getFloat(), .01f)
        }
    }

    @Test fun `only songs above CD quality ask the decoder for float`() {
        fun flac(bits: Int, rate: Int) = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_FLAC).setPcmEncoding(bits).setSampleRate(rate).build()
        assertTrue(isHiRes(flac(C.ENCODING_PCM_24BIT, 44_100)))
        assertTrue(isHiRes(flac(C.ENCODING_PCM_16BIT, 96_000)))
        assertTrue(!isHiRes(flac(C.ENCODING_PCM_16BIT, 48_000)))
        assertTrue(!isHiRes(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_OPUS).setSampleRate(48_000).build()))
    }
}
