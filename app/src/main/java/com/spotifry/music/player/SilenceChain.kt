package com.spotifry.music.player

import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.audio.ToInt16PcmAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import androidx.media3.exoplayer.audio.ToFloatPcmAudioProcessor
import java.nio.ByteBuffer

/**
 * The sound chain with our own silence skipper in place of the player's; [androidx.media3.exoplayer.ExoPlayer.setSkipSilenceEnabled]
 * still switches it. The skipper's numbers can't change once built, so when [rules] (dB, cut percent) has changed a new one
 * takes its place; [HiResSink] asks for that during a song.
 *
 * [before] starts with [Unpack]. The skipper only reads 16-bit, so a Hi-Res song is cut to that while Skip silence is on.
 */
@UnstableApi
class SilenceChain(
    private val before: Array<AudioProcessor>,
    private val rules: () -> Pair<Int, Int> = { SilenceRules.DEFAULT_DB to SilenceRules.DEFAULT_CUT_PERCENT },
) : DefaultAudioSink.AudioProcessorChain {
    private var built = rules()
    private var silence = newSilenceSkipper(built.first, built.second)
    private val toFloat = Only(ToFloatPcmAudioProcessor()) { it != C.ENCODING_PCM_16BIT }
    private val to16 = ToInt16PcmAudioProcessor()
    // it refuses float with an error that would stop the song
    private val skipper = Only(silence) { it == C.ENCODING_PCM_16BIT }
    private val sonic = SonicAudioProcessor()
    /** Set by [HiResSink] before each setup, since the player switches the chain only after it has asked for the steps. */
    var skip = false
    /** The skipper in use was built for other [rules]. */
    val outdated get() = skip && rules() != built

    override fun getAudioProcessors(): Array<AudioProcessor> =
        listOfNotNull(before.first(), toFloat, *before.drop(1).toTypedArray(), to16.takeIf { skip }, skipper, sonic).toTypedArray()
    override fun applyPlaybackParameters(p: PlaybackParameters) = p.also { sonic.setSpeed(p.speed); sonic.setPitch(p.pitch) }

    /** The sink has emptied the steps before this and starts them again right after, so the skipper can be swapped here. */
    override fun applySkipSilenceEnabled(on: Boolean): Boolean {
        skip = on
        val now = rules()
        if (now != built) { built = now; silence = newSilenceSkipper(now.first, now.second); skipper.swap(silence) }
        silence.setEnabled(on)
        return on
    }
    override fun getMediaDuration(playoutDuration: Long) = if (sonic.isActive) sonic.getMediaDuration(playoutDuration) else playoutDuration
    override fun getSkippedOutputFrameCount() = silence.skippedFrames
}

/** [p] for the formats that [fits] says, by encoding; it stands aside for the others. */
@UnstableApi
private class Only(private var p: AudioProcessor, private val fits: (Int) -> Boolean) : AudioProcessor {
    private var format = AudioProcessor.AudioFormat.NOT_SET
    private val on get() = format != AudioProcessor.AudioFormat.NOT_SET && fits(format.encoding)

    /** [new] in place of [p], for the same sound; to be followed by a flush. */
    fun swap(new: AudioProcessor) { p = new; if (on) p.configure(format) }
    override fun configure(f: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat { format = f; return if (on) p.configure(f) else f }
    override fun isActive() = on && p.isActive
    override fun queueInput(input: ByteBuffer) = p.queueInput(input)
    override fun queueEndOfStream() = p.queueEndOfStream()
    override fun getOutput(): ByteBuffer = p.output
    override fun isEnded() = p.isEnded
    @Deprecated("Deprecated in Java") override fun flush() = flush(AudioProcessor.StreamMetadata.DEFAULT)
    override fun flush(metadata: AudioProcessor.StreamMetadata) = p.flush(metadata)
    override fun getDurationAfterProcessorApplied(durationUs: Long) = p.getDurationAfterProcessorApplied(durationUs)
    override fun reset() { p.reset(); format = AudioProcessor.AudioFormat.NOT_SET }
}

@androidx.annotation.OptIn(UnstableApi::class)
fun newSilenceSkipper(db: Int = SilenceRules.DEFAULT_DB, cutPercent: Int = SilenceRules.DEFAULT_CUT_PERCENT) = SilenceSkippingAudioProcessor(
    SilenceRules.MIN_SILENCE_US, SilenceRules.retention(cutPercent), SilenceRules.MAX_KEPT_US, SilenceRules.MIN_VOLUME_PERCENT, SilenceRules.level(db),
)
