package com.github.auties00.smalt.audio;

import com.github.auties00.smalt.audio.loudness.ReplayGain;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.IoSupplier;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.TrackKind;

import java.io.EOFException;
import java.io.IOException;
import java.util.Locale;
import java.util.Objects;

/**
 * Reads the first audio track of any supported media file as planar float samples in a chosen
 * sampling rate and channel layout.
 *
 * <p>The reader recognizes the container from the content and feeds the track's packets to an
 * {@link AudioStreamDecoder}, which drops the encoder priming and end padding the container marks,
 * stops after the track's declared duration, mixes to the requested layout and resamples to the
 * requested rate: the output is exactly the samples a player would output, whatever the input (an
 * MP3, an M4A, a WebM or MP4 video, an Ogg file, a WAV). Corrupt packets are skipped as the stream
 * decoder describes.
 *
 * <p>Blocks are pulled with {@link #read()}, which returns {@code null} at the end; the returned
 * buffer is reused, so it is valid only until the next call. After {@link #seek(long)} the next
 * {@code read()} starts with the sample presented at the requested time. A reader opened with an
 * exact {@link AudioReaderOptions#sampleFormat()} returns the codec's own integer samples through
 * {@link #readIntegers()}, or 64-bit floats through {@link #readDoubles()}, in the same way. A reader
 * opened with {@link AudioReaderOptions#replayGain()} scales its float and double samples by the gain the
 * input's tags carry ({@link #replayGainDb()}).
 *
 * <p>A call that ends with {@link InterruptedException} had no effect: the same call made again returns what it would
 * have returned without the interrupt, and any other call works as if the interrupted one had never been made. A read
 * that ends with {@link IOException} or {@link MediaException} is not taken back: the next one goes on after the packet
 * that failed. After a {@link #seek(long)} that fails in one of these ways the reader must be positioned again.
 *
 * <p>Instances are not thread-safe.
 */
public final class AudioReader implements AutoCloseable {
    /**
     * Runs the calls. They have no state to put back: every wait comes before what it changes, so that a call made
     * again goes on with the wait an interrupt ended, and a seek takes back what it did to the demuxer.
     */
    private final ReaderCalls<ReaderState.None> calls = new ReaderCalls<>(ReaderState.None::new);

    /**
     * Reads a block of float samples; created once, as a read allocates nothing.
     */
    private final IoSupplier<AudioBuffer, MediaException> nextBlock = this::nextBlock;

    /**
     * Reads a block of integer samples.
     */
    private final IoSupplier<IntegerAudioBuffer, MediaException> nextIntegers = this::nextIntegers;

    /**
     * Reads a block of double samples.
     */
    private final IoSupplier<DoubleAudioBuffer, MediaException> nextDoubles = this::nextDoubles;

    /**
     * The packet taken from the demuxer that the decoder has not taken yet, or {@code null}.
     */
    private Packet submitting;

    /**
     * The demuxer reading the container.
     */
    private final Demuxer demuxer;

    /**
     * The track being decoded.
     */
    private final AudioTrack track;

    /**
     * The output rate, layout and limits of every decoder of the track.
     */
    private final AudioStreamDecoderOptions decoderOptions;

    /**
     * The block returned by {@link #read()}, reused across calls, or {@code null} when the output is
     * not float.
     */
    private final AudioBuffer block;

    /**
     * The block returned by {@link #readIntegers()}, recreated when the sample size becomes known,
     * or {@code null} when the output is not integer.
     */
    private IntegerAudioBuffer integerBlock;

    /**
     * The block returned by {@link #readDoubles()}, or {@code null} when the output is not double.
     */
    private final DoubleAudioBuffer doubleBlock;

    /**
     * The largest number of samples per block.
     */
    private final int blockFrames;

    /**
     * The decoder of the track, replaced by every seek.
     */
    private AudioStreamDecoder decoder;

    /**
     * The timing every seek restarts the decoder with, or {@code null} before the first seek.
     */
    private AudioStreamDecoder.Timing timing;

    /**
     * Whether the last seek failed, leaving the demuxer and the decoder out of step until the next
     * successful seek.
     */
    private boolean seekFailed;

    /**
     * The ReplayGain applied, in dB, 0 for none.
     */
    private final double replayGainDb;

    /**
     * The linear factor of {@link #replayGainDb}, {@code 1} for none.
     */
    private final double replayGainFactor;

    /**
     * Constructs a reader over an open demuxer.
     *
     * @param demuxer the demuxer, owned by the reader
     * @param track the track to decode
     * @param decoder the decoder of the track, owned by the reader
     * @param decoderOptions the output rate, layout and limits of every decoder of the track
     * @param blockFrames the largest number of samples per block
     * @param replayGainDb the ReplayGain to apply, in dB, 0 for none
     */
    private AudioReader(Demuxer demuxer, AudioTrack track, AudioStreamDecoder decoder,
                        AudioStreamDecoderOptions decoderOptions, int blockFrames, double replayGainDb) {
        this.demuxer = demuxer;
        this.track = track;
        this.decoder = decoder;
        this.decoderOptions = decoderOptions;
        this.blockFrames = blockFrames;
        this.replayGainDb = replayGainDb;
        this.replayGainFactor = replayGainDb == 0 ? 1 : StrictMath.pow(10, replayGainDb / 20);
        var format = decoderOptions.sampleFormat();
        this.block = format == SampleFormat.FLOAT ? new AudioBuffer(decoder.layout(), decoder.sampleRate(), blockFrames) : null;
        this.doubleBlock = format == SampleFormat.DOUBLE
                ? new DoubleAudioBuffer(decoder.layout(), decoder.sampleRate(), blockFrames) : null;
    }

    /**
     * Creates a reader of the first audio track of a media file that keeps the codec's rate and
     * layout, under the default limits.
     *
     * @param source the input, read by the reader and not closed by it
     * @return the reader, which the caller closes
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the container or the codec configuration is corrupt
     * @throws MediaException.Unsupported if the container is not recognized, has no audio track, or
     * its audio codec is not decodable
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static AudioReader open(MediaSource source) throws IOException, MediaException, InterruptedException {
        return open(source, AudioReaderOptions.defaults());
    }

    /**
     * Creates a reader of the first audio track of a media file.
     *
     * @param source the input, read by the reader and not closed by it
     * @param options the output rate, layout, sample format, block size and limits
     * @return the reader, which the caller closes
     * @throws IllegalArgumentException if the sample format is not {@link SampleFormat#FLOAT} and
     * the options ask for a rate or layout other than the codec's
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the container or the codec configuration is corrupt
     * @throws MediaException.Unsupported if the container is not recognized, has no audio track, or
     * its audio codec is not decodable, or the sample format is {@link SampleFormat#INTEGER} and the
     * codec has no integer output
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static AudioReader open(MediaSource source, AudioReaderOptions options) throws IOException, MediaException,
            InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        var demuxer = Containers.openDemuxer(source, DemuxerOptions.builder().limits(options.limits()).build());
        try {
            var track = demuxer.tracks().stream()
                    .filter(candidate -> candidate.kind() == TrackKind.AUDIO)
                    .map(AudioTrack.class::cast)
                    .findFirst()
                    .orElseThrow(() -> new MediaException.Unsupported.Feature("no audio",
                            "the input has no audio track"));
            var decoderOptions = decoderOptions(options);
            var gain = replayGain(source, demuxer.format(), options);
            var decoder = AudioStreamDecoder.create(track, decoderOptions);
            return new AudioReader(demuxer, track, decoder, decoderOptions, options.blockFrames(), gain);
        } catch (Throwable exception) {
            demuxer.close();
            throw exception;
        }
    }

    /**
     * Returns the ReplayGain the options ask for, read from the tags of the input.
     *
     * @param source the input
     * @param format the container the input was recognized as
     * @param options the reader options
     * @return the gain in dB, 0 when none applies
     * @throws IOException if reading the source fails
     * @throws MediaException if the tags are damaged, unsupported or above the limits
     * @throws InterruptedException if the thread is interrupted
     */
    private static double replayGain(MediaSource source, ContainerFormat format, AudioReaderOptions options)
            throws IOException, MediaException, InterruptedException {
        var mode = options.replayGain();
        if (mode.isEmpty() || !TagEditor.isSupported(format)) {
            return 0;
        }
        ReplayGain gains;
        try {
            gains = ReplayGain.fromTags(TagEditor.read(source));
        } catch (MediaException.Unsupported | MediaException.Malformed | MediaException.LimitExceeded
                 | EOFException exception) {
            // tags that cannot be read carry no gain; the audio itself may still decode
            return 0;
        }
        return gains.playbackGainDb(mode.get(), options.replayGainPreampDb(), options.replayGainClipPrevention())
                .orElse(0);
    }

    /**
     * {@return the ReplayGain applied to the samples {@link #read()} and {@link #readDoubles()} return, in
     * dB, or 0 when none applies}
     *
     * @see AudioReaderOptions#replayGain()
     */
    public double replayGainDb() {
        return replayGainDb;
    }

    /**
     * {@return the container the input was recognized as}
     */
    public ContainerFormat format() {
        return demuxer.format();
    }

    /**
     * {@return the short name of the container the input was recognized as, which identifies a container that
     * {@link ContainerFormat} does not name; see {@link com.github.auties00.smalt.container.Demuxer#formatName()}}
     */
    public String formatName() {
        return demuxer.formatName();
    }

    /**
     * {@return the track being decoded}
     */
    public AudioTrack track() {
        return track;
    }

    /**
     * {@return the sampling rate of the blocks this reader returns, in hertz}
     */
    public int sampleRate() {
        return decoder.sampleRate();
    }

    /**
     * {@return the channel layout of the blocks this reader returns}
     */
    public ChannelLayout layout() {
        return decoder.layout();
    }

    /**
     * {@return the duration of the audio this reader outputs as the container declares it, in
     * microseconds, or -1 when the container does not declare it}
     * @throws IOException if reading the source fails
     * @throws MediaException if the demuxer reads the input to find the duration and it is damaged, unsupported or
     * above the limits
     * @throws InterruptedException if the thread is interrupted
     */
    public long durationMicros() throws IOException, MediaException, InterruptedException {
        return calls.call(this::readDuration);
    }

    private long readDuration() throws IOException, MediaException, InterruptedException {
        return track.duration() >= 0 ? track.timeBase().toMicros(track.duration()) : demuxer.durationMicros();
    }

    /**
     * {@return the representation of the samples this reader returns}
     */
    public SampleFormat sampleFormat() {
        return decoderOptions.sampleFormat();
    }

    /**
     * Returns the sample size of the blocks {@link #readIntegers()} returns.
     *
     * @return the size in bits, from 1 to 32, or 0 when the output is not
     * {@link SampleFormat#INTEGER}, or before the first block when the stream declares no size
     */
    public int bitsPerSample() {
        return decoder.bitsPerSample();
    }

    /**
     * Returns the next block of converted samples.
     *
     * @return a block of up to {@link AudioReaderOptions#blockFrames()} samples per channel, valid
     * until the next call, or {@code null} at the end of the audio
     * @throws IllegalStateException if the last {@link #seek(long)} failed, or the sample format is
     * not {@link SampleFormat#FLOAT}
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the container is corrupt, too many consecutive packets are
     * corrupt, or the stream fails the integrity check {@link AudioReaderOptions#verifyIntegrity()}
     * requested
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public AudioBuffer read() throws IOException, MediaException, InterruptedException {
        return calls.call(nextBlock);
    }

    private AudioBuffer nextBlock() throws IOException, MediaException, InterruptedException {
        requireFormat(SampleFormat.FLOAT);
        fill();
        var frames = decoder.read(block.planes(), 0, blockFrames);
        if (frames == 0) {
            return null;
        }
        if (replayGainFactor != 1) {
            var factor = (float) replayGainFactor;
            for (var plane : block.planes()) {
                for (var index = 0; index < frames; index++) {
                    plane[index] *= factor;
                }
            }
        }
        block.setFrames(frames);
        return block;
    }

    /**
     * Returns the next block of the codec's integer samples.
     *
     * @return a block of up to {@link AudioReaderOptions#blockFrames()} samples per channel of
     * {@link #bitsPerSample()} bits, valid until the next call, or {@code null} at the end of the
     * audio
     * @throws IllegalStateException if the last {@link #seek(long)} failed, or the sample format is
     * not {@link SampleFormat#INTEGER}
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the container is corrupt, too many consecutive packets are
     * corrupt, or the stream fails the integrity check {@link AudioReaderOptions#verifyIntegrity()}
     * requested
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public IntegerAudioBuffer readIntegers() throws IOException, MediaException, InterruptedException {
        return calls.call(nextIntegers);
    }

    private IntegerAudioBuffer nextIntegers() throws IOException, MediaException, InterruptedException {
        requireFormat(SampleFormat.INTEGER);
        fill();
        if (decoder.available() == 0) {
            return null;
        }
        var bits = decoder.bitsPerSample();
        if (integerBlock == null || integerBlock.bitsPerSample() != bits) {
            integerBlock = new IntegerAudioBuffer(decoder.layout(), decoder.sampleRate(), bits, blockFrames);
        }
        integerBlock.setFrames(decoder.readIntegers(integerBlock.planes(), 0, blockFrames));
        return integerBlock;
    }

    /**
     * Returns the next block of 64-bit float samples.
     *
     * @return a block of up to {@link AudioReaderOptions#blockFrames()} samples per channel, valid
     * until the next call, or {@code null} at the end of the audio
     * @throws IllegalStateException if the last {@link #seek(long)} failed, or the sample format is
     * not {@link SampleFormat#DOUBLE}
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the container is corrupt, too many consecutive packets are
     * corrupt, or the stream fails the integrity check {@link AudioReaderOptions#verifyIntegrity()}
     * requested
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public DoubleAudioBuffer readDoubles() throws IOException, MediaException, InterruptedException {
        return calls.call(nextDoubles);
    }

    private DoubleAudioBuffer nextDoubles() throws IOException, MediaException, InterruptedException {
        requireFormat(SampleFormat.DOUBLE);
        fill();
        var frames = decoder.readDoubles(doubleBlock.planes(), 0, blockFrames);
        if (frames == 0) {
            return null;
        }
        if (replayGainFactor != 1) {
            for (var plane : doubleBlock.planes()) {
                for (var index = 0; index < frames; index++) {
                    plane[index] *= replayGainFactor;
                }
            }
        }
        doubleBlock.setFrames(frames);
        return doubleBlock;
    }

    /**
     * Rejects a read of the wrong form or after a failed seek.
     *
     * @param format the form of the read
     * @throws IllegalStateException if the last seek failed or the output is of another form
     */
    private void requireFormat(SampleFormat format) {
        if (seekFailed) {
            throw new IllegalStateException("the last seek failed; seek again before reading");
        }
        if (decoderOptions.sampleFormat() != format) {
            throw new IllegalStateException("the reader outputs " + decoderOptions.sampleFormat() + ", not " + format);
        }
    }

    /**
     * Decodes packets until a whole block is ready or the audio ends.
     */
    private void fill() throws IOException, MediaException, InterruptedException {
        var trackId = track.id();
        while (decoder.available() < blockFrames && !decoder.isDrained()) {
            if (submitting == null) {
                var packet = demuxer.read();
                if (packet == null) {
                    decoder.finish();
                    break;
                }
                if (packet.trackId() != trackId) {
                    continue;
                }
                submitting = packet;
            }
            var interrupted = false;
            try {
                decoder.decode(submitting);
            } catch (InterruptedException exception) {
                interrupted = true;
                throw exception;
            } finally {
                if (!interrupted) {
                    submitting = null;
                }
            }
        }
    }

    /**
     * {@return whether {@link #seek(long)} is supported, which depends on the container}
     */
    public boolean isSeekable() {
        return demuxer.isSeekable();
    }

    /**
     * Positions the reader so that the next {@link #read()}, {@link #readIntegers()} or
     * {@link #readDoubles()} starts at the sample presented at {@code micros}.
     *
     * <p>From {@code micros} on, the output equals a decode from the start of the track, except that
     * Opus, AMR, G.722 and G.726 output is not sample-exact until the codec state has converged, and AAC
     * noise-substituted bands and AC-3 and E-AC-3 dithered mantissas may differ. A time before zero
     * seeks to the start; a time at or past the end makes the next {@code read()} return {@code null}.
     *
     * <p>A seek that fails with {@link MediaException.Malformed} or {@link IOException} leaves
     * the reader unusable until a later seek succeeds: {@code read()} throws
     * {@link IllegalStateException} in between. A seek rejected with
     * {@link UnsupportedOperationException} changes nothing.
     *
     * @implNote This implementation pre-rolls by {@link AudioStreamDecoder.Timing#prerollMicros()}
     * after measuring, on the first seek, how the container's timestamps map to the decoder's output.
     * When container timestamps are coarser than a sample ({@link AudioStreamDecoder.Timing#isExact()}
     * is {@code false}), for AAC Main, LTP and LD, for MPEG-4 CELP and for IMA ADPCM in Apple's {@code ima4} layout,
     * whose prediction state reaches back to the start of the stream, and for AAC-ELD with low delay
     * spectral band replication, it decodes from the start of the track and drops the samples before {@code micros}.
     * @param micros the presentation time, in microseconds
     * @throws UnsupportedOperationException if the container cannot seek ({@link #isSeekable()} is
     * {@code false})
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the index needed to seek is corrupt
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public void seek(long micros) throws IOException, MediaException, InterruptedException {
        var failedBefore = seekFailed;
        try {
            calls.seekUnlessInterrupted(() -> seekTo(micros));
        } catch (InterruptedException exception) {
            seekFailed = failedBefore;
            throw exception;
        }
    }

    private void seekTo(long micros) throws IOException, MediaException, InterruptedException {
        if (!demuxer.isSeekable()) {
            throw new UnsupportedOperationException(demuxer.format().name().toLowerCase(Locale.ROOT)
                    + " input cannot seek");
        }
        seekFailed = true;
        var timing = timing();
        demuxer.seek(timing.seekMicros(micros));
        var replacement = AudioStreamDecoder.create(track, decoderOptions);
        try {
            replacement.startAt(micros, timing);
        } catch (Throwable exception) {
            replacement.close();
            throw exception;
        }
        var previous = decoder;
        decoder = replacement;
        submitting = null;
        seekFailed = false;
        previous.close();
    }

    /**
     * Returns how the track's timestamps map to the decoder's output, measured on the first seek
     * by decoding the first packets of the track once.
     *
     * @return the timing
     */
    private AudioStreamDecoder.Timing timing() throws IOException, MediaException, InterruptedException {
        if (timing == null) {
            timing = AudioStreamDecoder.measure(demuxer, track, decoderOptions);
        }
        return timing;
    }

    /**
     * Returns the stream decoder settings of reader options: their rate, layout, mixing, sample
     * format, integrity check and limits.
     *
     * @param options the reader options
     * @return the stream decoder options
     */
    private static AudioStreamDecoderOptions decoderOptions(AudioReaderOptions options) {
        var builder = AudioStreamDecoderOptions.builder().limits(options.limits())
                .sampleFormat(options.sampleFormat()).verifyIntegrity(options.verifyIntegrity())
                .mixing(options.mixing());
        options.sampleRate().ifPresent(builder::sampleRate);
        options.layout().ifPresent(builder::layout);
        return builder.build();
    }

    /**
     * Releases the decoder and the demuxer; the source is not closed.
     */
    @Override
    public void close() {
        try {
            decoder.close();
        } finally {
            demuxer.close();
        }
    }
}
