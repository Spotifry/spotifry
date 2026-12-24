package com.spotifry.music.player

import android.content.Context
import android.media.MediaFormat
import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import java.nio.ByteBuffer

/** A lossless song above CD quality: more than 16 bits, or a higher rate than 48 kHz. */
fun isHiRes(f: Format): Boolean =
    (f.sampleMimeType == MimeTypes.AUDIO_FLAC || f.sampleMimeType == MimeTypes.AUDIO_ALAC || f.sampleMimeType == MimeTypes.AUDIO_RAW) &&
        ((bitsOf(f.pcmEncoding) ?: 16) > 16 || f.sampleRate > 48_000)

/** The player's sound parts, with our own steps in between. Each player needs its own steps. */
@UnstableApi
fun soundRenderers(context: Context, equalizer: EqualizerProcessor, loudness: LoudnessProcessor, spatial: SpatialProcessor, sweep: SweepProcessor, tune: FineTuneProcessor, silence: () -> Pair<Int, Int>) =
    object : DefaultRenderersFactory(context) {
        override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
            soundSink(context, equalizer, loudness, spatial, sweep, tune, silence)

        override fun buildAudioRenderers(context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector, enableDecoderFallback: Boolean, audioSink: AudioSink, eventHandler: Handler, eventListener: AudioRendererEventListener, out: ArrayList<Renderer>) {
            out.add(object : MediaCodecAudioRenderer(context, codecAdapterFactory, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, audioSink) {
                // the player asks for float from every decoder once the sink takes it; only Hi-Res songs gain from the extra work
                override fun getMediaFormat(format: Format, codecMimeType: String, codecMaxInputSize: Int, codecOperatingRate: Float): MediaFormat =
                    super.getMediaFormat(format, codecMimeType, codecMaxInputSize, codecOperatingRate)
                        .apply { if (!isHiRes(format)) setInteger(MediaFormat.KEY_PCM_ENCODING, C.ENCODING_PCM_16BIT) }
            })
        }
    }

@UnstableApi
fun soundSink(context: Context, equalizer: EqualizerProcessor, loudness: LoudnessProcessor, spatial: SpatialProcessor, sweep: SweepProcessor, tune: FineTuneProcessor, silence: () -> Pair<Int, Int>): AudioSink {
    val unpack = Unpack()
    val chain = SilenceChain(arrayOf(unpack, *soundChain(equalizer, loudness, spatial, sweep, tune)), silence)
    return HiResSink(DefaultAudioSink.Builder(context).setAudioProcessorChain(chain).build(), unpack, chain)
}

/**
 * Keeps Hi-Res songs whole. The player's sink either cuts everything to 16-bit before our steps, or keeps float and skips
 * our steps. So it is told a Hi-Res song is 16-bit sound with more channels, the same number of bytes per frame, which it
 * leaves as it is; [Unpack], first in our chain, says what the bytes really are.
 */
@UnstableApi
private class HiResSink(sink: AudioSink, private val unpack: Unpack, private val chain: SilenceChain) : ForwardingAudioSink(sink) {
    /** The Hi-Res sound it's set up for; null for a 16-bit song. */
    private var hiRes: AudioSink.AudioSinkConfig? = null

    private var setUpSkipping = false
    /** The last piece of sound was taken whole; the setup must not change halfway through one. */
    private var between = true

    // the player sets up again only for another song, not for this one started over, so changes to Skip silence are looked for here
    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (between) {
            val now = hiRes
            if (now != null && setUpSkipping != skipSilenceEnabled) {
                // the player doesn't expect this error here, and it would close the app; as this kind it only stops the song
                try { configure(now) } catch (e: AudioSink.ConfigurationException) { throw IllegalStateException(e) }
            } else if (chain.outdated) setSkipSilenceEnabled(skipSilenceEnabled) // makes the sink empty the chain and switch it again
        }
        return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount).also { between = it }
    }

    override fun flush() { super.flush(); between = true }
    override fun reset() { super.reset(); between = true }

    // what makes the player ask the decoder for float
    override fun getFormatSupport(format: Format): Int =
        if (format.sampleMimeType == MimeTypes.AUDIO_RAW && format.pcmEncoding == C.ENCODING_PCM_FLOAT) AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY else super.getFormatSupport(format)

    override fun configure(config: AudioSink.AudioSinkConfig) {
        setUpSkipping = skipSilenceEnabled
        chain.skip = setUpSkipping
        val f = config.format
        val packed = if (f.sampleMimeType == MimeTypes.AUDIO_RAW && Util.isEncodingHighResolutionPcm(f.pcmEncoding) && config.outputChannelMapping == null)
            Util.getPcmFrameSize(f.pcmEncoding, f.channelCount) else 1
        // shortcut: an odd frame size (24-bit mono) can't pass as 16-bit, so it is cut to 16-bit as before; widen it here if such songs turn up
        if (packed % 2 != 0) { hiRes = null; unpack.real = null; super.configure(config); return }
        hiRes = config
        unpack.real = AudioProcessor.AudioFormat(f.sampleRate, f.channelCount, f.pcmEncoding)
        val asIf16 = f.buildUpon().setPcmEncoding(C.ENCODING_PCM_16BIT).setChannelCount(packed / 2).setChannelMask(Format.NO_VALUE).build()
        super.configure(AudioSink.AudioSinkConfig.Builder(asIf16).setTimeline(config.timeline).setMediaPeriodId(config.mediaPeriodId).build())
    }
}

/** The other half of [HiResSink]: passes the bytes on under their real format. Not in the path for 16-bit songs. */
@UnstableApi
class Unpack : BaseAudioProcessor() {
    /** Set just before the chain is configured, on the same thread; null when the sound is what it says it is. */
    var real: AudioProcessor.AudioFormat? = null

    override fun onConfigure(f: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat = real ?: AudioProcessor.AudioFormat.NOT_SET

    override fun queueInput(input: ByteBuffer) {
        if (!input.hasRemaining()) return
        replaceOutputBuffer(input.remaining()).put(input).flip()
    }
}

/** The two sample formats our steps work in. */
@UnstableApi
internal fun takes(f: AudioProcessor.AudioFormat) = f.encoding == C.ENCODING_PCM_16BIT || f.encoding == C.ENCODING_PCM_FLOAT

internal val AudioProcessor.AudioFormat.float @UnstableApi get() = encoding == C.ENCODING_PCM_FLOAT

/** The next sample, -1..1. */
internal fun ByteBuffer.sample(float: Boolean): Float = if (float) getFloat() else getShort() / 32768f

internal fun ByteBuffer.putSample(x: Float, float: Boolean) {
    if (float) putFloat(x) else putShort(Math.round(x * 32768f).coerceIn(-32768, 32767).toShort())
}
