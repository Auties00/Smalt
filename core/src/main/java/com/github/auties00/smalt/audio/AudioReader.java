package com.github.auties00.smalt.audio;

import com.github.auties00.smalt.internal.codec.PacketSamples;
import com.github.auties00.smalt.audio.loudness.ReplayGain;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.internal.ExactSeeks;
import com.github.auties00.smalt.container.internal.TrackTimings;
import com.github.auties00.smalt.container.matroska.MatroskaDemuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.codec.PacketTimes;
import com.github.auties00.smalt.internal.io.ForwardOnlySource;
import com.github.auties00.smalt.internal.io.IoSupplier;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.TrackKind;

import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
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
     * The time of the track's first sample in microseconds, or {@code -1} until it is asked for; a fact about the file,
     * kept across seeks and interrupts.
     */
    private long start = -1;

    /**
     * Whether the last seek failed, leaving the demuxer and the decoder out of step until the next
     * successful seek.
     */
    private boolean seekFailed;

    /**
     * The states of a decode from the start of the track that a seek restarts in, recorded by every decoder of the
     * track that decodes as from the start and by replays of the packet headers, or {@code null} for a codec whose
     * restarts are never exact; facts about the file, kept across seeks and interrupts.
     */
    private final SeekPoints points;

    /**
     * The state before the first packet whose timestamps no check reached yet, with what the check carries there, or
     * {@code null} before any check; a fact about the file, kept across seeks and interrupts.
     */
    private Checked checked;

    /**
     * Whether a check showed the track's timestamps not following its samples, or could not tell, so that no seek
     * places packets by them; a fact about the file, kept across seeks and interrupts.
     */
    private boolean timestampsDistrusted;

    /**
     * The packets of the track that a seek read from where the demuxer stood and no decoder has taken yet, in order:
     * read apart from the seek ({@link ReaderCalls#apart}), they outlive a seek given up, which then had no effect on
     * the demuxer either. Reads take them before the demuxer's next ones.
     */
    private final ArrayList<Packet> held = new ArrayList<>();

    /**
     * The bytes of the packets in {@link #held}, which a source read once bounds by
     * {@link com.github.auties00.smalt.MediaLimits#maxBytes()}.
     */
    private long heldBytes;

    /**
     * Whether the source reads its input once, front to back: a seek then reads on from the decoder in use rather than
     * finding its state again by moving the demuxer.
     */
    private final boolean readOnce;

    /**
     * How many of {@link #held} the running seek gave on, from the first, since it last started over from the decoder
     * in use.
     */
    private int heldTaken;

    /**
     * Whether the running seek moved the demuxer, after which it reads the demuxer directly and {@link #held} no longer
     * follows the demuxer's position.
     */
    private boolean demuxerMoved;

    /**
     * How far a check of the track's timestamps reached.
     *
     * @param point the state before the first packet not checked, or {@code null} when the whole track was
     * @param carried what the check carries at the point
     */
    private record Checked(SeekPoints.Point point, long[] carried) {
    }

    /**
     * The last packets of the track the decoder received, oldest first, which a restart in its state decodes first
     * to prime the codec: at least {@value #RECENT_PACKETS} and {@value #RECENT_BYTES} bytes when the track has them.
     */
    private ArrayDeque<Packet> recent = new ArrayDeque<>();

    /**
     * The first packets of the track, which the decoder decoded from the start, kept until the first seek measures
     * the track from them without moving the demuxer; {@code null} once that seek ran or the decoder no longer decodes
     * from the start.
     */
    private List<Packet> head = new ArrayList<>();

    /**
     * Whether {@link #head} holds the whole track.
     */
    private boolean headEnded;

    /**
     * The number of packets of the track {@link #recent} keeps at least.
     */
    private static final int RECENT_PACKETS = 16;

    /**
     * The number of bytes of the track's packets {@link #recent} keeps at least, which covers the bit reservoir of
     * MP3 at any bitrate.
     */
    private static final int RECENT_BYTES = 4096;

    /**
     * The most packets {@link #recent} keeps.
     */
    private static final int MAX_RECENT_PACKETS = 1024;

    /**
     * The largest number of packets a restarted decoder decodes before the packet of its point.
     */
    private static final int MAX_WARMUP_PACKETS = 1 << 16;

    /**
     * The distance, in seconds of the track, past which a seek on a source that rewinds finds the state of the decoder
     * in use again by moving the demuxer rather than reading on from it and holding the packets it reads.
     */
    private static final int HELD_SECONDS = 30;

    /**
     * The largest number of packets a replay keeps for the restart that follows it.
     */
    private static final int MAX_REPLAY_PACKETS = 8192;

    /**
     * The time a seek lands at least before the packet of a point, so that the codec is primed when it arrives, in
     * microseconds; two seconds for MP3, whose bit reservoir reaches back 511 bytes, under a second at low bitrates.
     */
    private static final long LANDING_MICROS = 200_000;

    /**
     * The time a seek in MP3 lands at least before the packet of a point, in microseconds.
     */
    private static final long MP3_LANDING_MICROS = 2_000_000;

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
                        AudioStreamDecoderOptions decoderOptions, int blockFrames, double replayGainDb,
                        boolean readOnce) {
        this.demuxer = demuxer;
        this.readOnce = readOnce;
        this.track = track;
        this.decoder = decoder;
        this.decoderOptions = decoderOptions;
        this.blockFrames = blockFrames;
        this.replayGainDb = replayGainDb;
        this.points = switch (track.codec()) {
            case MP3, VORBIS, AAC, FLAC, ALAC -> new SeekPoints(decoder.codecRate());
            default -> track.codec().isPcm() ? new SeekPoints(decoder.codecRate()) : null;
        };
        if (points != null) {
            decoder.recordInto(points, PacketSamples.of(track, decoder.codecRate()));
        }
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
            return new AudioReader(demuxer, track, decoder, decoderOptions, options.blockFrames(), gain,
                    ForwardOnlySource.isForwardOnly(source));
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
     * {@return the time the audio ends as the container declares it, in microseconds counted from time zero of the
     * file, or -1 when the container does not declare it; the audio itself lasts from {@link #startMicros()} to it}
     * @throws IOException if reading the source fails
     * @throws MediaException if the demuxer reads the input to find the duration and it is damaged, unsupported or
     * above the limits
     * @throws InterruptedException if the thread is interrupted
     */
    public long durationMicros() throws IOException, MediaException, InterruptedException {
        return calls.call(this::readDuration);
    }

    /**
     * Returns when the sound begins: the presentation time of the first sample of the track, counted from time zero of
     * the file, which the pictures of the file count from too. {@link #read()} returns no silence for the time before.
     * After {@link #seek(long)} to a time the next sample is the one presented at the later of that time and this one.
     *
     * <p>Reads the first packets of the track when nothing was read yet.
     *
     * @return the time in microseconds, {@code 0} when the track has no packet with a timestamp
     * @throws IllegalStateException if the last {@link #seek(long)} failed
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled
     * @throws InterruptedException if the thread is interrupted
     */
    public long startMicros() throws IOException, MediaException, InterruptedException {
        return calls.call(this::findStart);
    }

    private long findStart() throws IOException, MediaException, InterruptedException {
        if (timing != null) {
            return timing.startTimeMicros();
        }
        if (seekFailed) {
            throw new IllegalStateException("the last seek failed; seek again before reading");
        }
        if (start < 0) {
            var first = new ArrayDeque<>(head);
            if (submitting != null) {
                first.add(submitting);
            }
            heldTaken = 0;
            demuxerMoved = false;
            var found = AudioStreamDecoder.UNKNOWN;
            while (found == AudioStreamDecoder.UNKNOWN) {
                var packet = first.isEmpty() ? nextAhead() : first.poll();
                if (packet == null) {
                    break;
                }
                found = AudioStreamDecoder.presentationStart(packet);
            }
            heldTaken = 0;
            start = found == AudioStreamDecoder.UNKNOWN ? 0 : track.timeBase().toMicros(found);
        }
        return start;
    }

    private long readDuration() throws IOException, MediaException, InterruptedException {
        if (track.durationStated()) {
            // the packets count where they go on behind the length a header states
            return demuxer instanceof MatroskaDemuxer matroska ? matroska.trackEndMicros(track.id())
                    : demuxer.durationMicros();
        }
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
                var packet = held.isEmpty() ? demuxer.read() : takeHeld();
                if (packet == null) {
                    headEnded = head != null && head.size() < AudioStreamDecoder.CALIBRATION_PACKETS;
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
                    if (points != null) {
                        remember(recent, submitting);
                    }
                    if (head != null && head.size() < AudioStreamDecoder.CALIBRATION_PACKETS) {
                        head.add(submitting);
                    }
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
     * Times count from time zero of the file, as those of {@link com.github.auties00.smalt.video.VideoReader#seek(long)
     * video} do, so in a file whose sound begins late a time before {@link #startMicros()} positions the reader at the
     * first sample, which is presented at {@code startMicros()}.
     *
     * <p>In MPEG audio and ADTS files of up to 64 MiB and in WAV, AIFF, CAF, FLAC and AMR files, whose timestamps count
     * samples, a seek costs the same wherever the target lies. Elsewhere timestamps are not trusted until the packets
     * are shown to start where they put them: in an MP4 file the sample table shows it for AAC and ALAC without reading
     * media data, so that a seek costs the same anywhere; otherwise the first seek past what the reader has read reads
     * the track up to the target, without decoding it for PCM, MP3 and Vorbis and, while the timestamps hold, for FLAC,
     * ALAC and AAC Low Complexity, and a seek within what was read is as cheap as elsewhere. Matroska, WebM, MPEG-TS,
     * HLS and DASH round their timestamps: there FLAC, ALAC and AAC decode the track up to the target on such a first
     * seek, and codecs other than these and PCM, MP3 and Vorbis decode from the start of the track, as they do
     * elsewhere when the timestamps do not hold. MPEG audio and ADTS streams larger than 64 MiB, and AC-3 ones in WAV
     * files and HLS packed audio, whose seeks estimate where they land, go on from what the reader decoded when the
     * target lies less than 30 seconds ahead (any distance ahead on a source read once) and otherwise from the start of
     * the track, reading only the frame headers for MP3 and decoding for other codecs. AAC decodes from the start, as
     * USAC and AAC Main, LTP and LD do, when its first packets or those the reader decoded show spectral band
     * replication, parametric stereo, MPEG-D DRC or a program configuration in the stream, and in a container that
     * rounds its timestamps it decodes from the last state before its noise substitution first draws noise: such seeks
     * take longer the later the target.
     *
     * <p>On a source read once ({@link MediaSource#of(java.io.InputStream, long)}), a seek that needs bytes the
     * source no longer holds fails with {@link MediaException.Unsupported}: a seek back past them, and a seek that
     * decodes from the start of the track. A seek ahead reads on from where the reader is and keeps the packets it
     * passes until it ends, so that one given up loses none; past
     * {@link com.github.auties00.smalt.MediaLimits#maxBytes()} of them it fails with
     * {@link MediaException.LimitExceeded}.
     *
     * <p>A seek that fails with {@link MediaException.Malformed}, {@link MediaException.Unsupported} or
     * {@link IOException} leaves the reader unusable until a later seek succeeds: {@code read()} throws
     * {@link IllegalStateException} in between. A seek rejected with {@link UnsupportedOperationException} changes
     * nothing.
     *
     * @implNote This implementation pre-rolls by {@link AudioStreamDecoder.Timing#prerollMicros()}
     * after measuring, on the first seek, how the container's timestamps map to the decoder's output. For PCM, MP3,
     * Vorbis, FLAC, ALAC and AAC Low Complexity outside the files whose timestamps count samples it restarts the
     * decoder in the exact state a decode from the start has before a packet: a state its decoders recorded while
     * they decoded as from the start, the state of the decoder in use for a target ahead of it, or one computed from
     * the packet headers, or from the timestamps while each packet starts where they put it; the packets before that
     * one prime the codec. Other codecs restart where the timestamps put the target once a replay of the packets
     * showed the timestamps exact up to it. It decodes from the start where neither serves.
     * @param micros the presentation time, in microseconds
     * @throws UnsupportedOperationException if the container cannot seek ({@link #isSeekable()} is
     * {@code false})
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the index needed to seek is corrupt
     * @throws MediaException.Unsupported if the source is read once and the seek needs bytes it no longer holds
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
        if (seekFailed) {
            // a seek that failed may have moved the demuxer past the packets held
            dropHeld(held.size());
        }
        var live = seekFailed ? null : decoder.livePoint();
        var check = seekFailed ? null : decoder.timestampCheck();
        seekFailed = true;
        heldTaken = 0;
        demuxerMoved = false;
        var measuring = false;
        if (timing == null) {
            if (head != null && live != null && head.size() < AudioStreamDecoder.CALIBRATION_PACKETS && !headEnded) {
                // the first packets the decoder has not received yet follow the demuxer's position
                var first = new ArrayList<>(head);
                if (submitting != null) {
                    first.add(submitting);
                }
                var ended = false;
                while (first.size() < AudioStreamDecoder.CALIBRATION_PACKETS) {
                    var packet = nextAhead();
                    if (packet == null) {
                        ended = true;
                        break;
                    }
                    first.add(packet);
                }
                timing = AudioStreamDecoder.calibrate(track, decoderOptions, first, ended, points,
                        AudioStreamDecoder.rounded(demuxer));
            } else if (!(head != null && (head.size() == AudioStreamDecoder.CALIBRATION_PACKETS || headEnded))) {
                // measuring without the first packets moves the demuxer away from the decoder in use
                live = null;
                measuring = true;
            }
        }
        var timing = timing();
        demuxerMoved |= measuring;
        var restartable = !timing.restartsAtStart() && decoder.converges();
        var stamped = timing.isExact() && !timing.rounded();
        var pointed = restartable && points != null && timing.points() != AudioStreamDecoder.Timing.NONE;
        var counted = pointed && timing.points() == AudioStreamDecoder.Timing.COUNTED && points.countsTrusted();
        // a demuxer that estimates where a seek lands restarts only from the decoder in use or from the start
        var landable = ExactSeeks.exact(demuxer);
        var timestamps = false;
        var byPoints = false;
        if (!landable) {
            byPoints = pointed;
        } else if (stamped && countsSamples(demuxer.format())) {
            timestamps = restartable;
        } else if (counted || (pointed && !stamped)) {
            byPoints = true;
        } else if (restartable && stamped) {
            timestamps = trusted(timing, micros, check);
            byPoints = !timestamps && pointed;
            if (demuxerMoved) {
                // the check moved the demuxer away from the decoder in use
                live = null;
            }
        }
        if (!byPoints || !seekByPoints(micros, timing, live, landable)) {
            // a seek that cannot place packets by their timestamps decodes from the start of the track
            moveDemuxer(timestamps ? timing.seekMicros(micros) : timing.startMicros());
            var replacement = AudioStreamDecoder.create(track, decoderOptions);
            try {
                replacement.startAt(micros, timing);
            } catch (Throwable exception) {
                replacement.close();
                throw exception;
            }
            commit(replacement, new ArrayDeque<>(), null);
        }
        seekFailed = false;
    }

    /**
     * Returns whether a container computes its packets' timestamps from their sample counts, so that timestamps the
     * first packets show exact stay exact: MPEG audio, ADTS, WAV, AIFF, CAF, FLAC and AMR files.
     *
     * @param format the container
     * @return {@code true} for such a container
     */
    private static boolean countsSamples(ContainerFormat format) {
        return switch (format) {
            case MPEG_AUDIO, ADTS, WAV, AIFF, CAF, FLAC, AMR -> true;
            default -> false;
        };
    }

    /**
     * Adds the points a check of the timestamps that ended with them holding recorded to {@link #points}.
     *
     * @param replay the check
     */
    private void keep(TimelineReplay replay) {
        if (points != null) {
            points.addAll(replay.points(), replay.verifiedStamp());
        }
    }

    /**
     * Returns the record a check of the timestamps adds the points it passes to, which join {@link #points} once the
     * check ends with the timestamps holding: its states are then exact, as every count before a recorded packet was
     * shown right by a later packet the timestamps placed, and a rejected packet's time is filled exactly. The record
     * is kept nowhere when the track has no points or the counter cannot tell rejected packets.
     *
     * @param counter the counter the check counts with
     * @return the record
     */
    private SeekPoints recordable(PacketSamples counter) {
        return points != null && !counter.predictsRejection() ? points.emptyCopy()
                : new SeekPoints(Long.MAX_VALUE / 4);
    }

    /**
     * Returns whether the track's timestamps place its packets exactly up to where a seek to a time restarts: a check
     * replayed the packets up to there, counting their samples from the codec's framing, and found each starting where
     * its timestamp puts it. The check starts where an earlier one stopped: in an MP4 file the sample table gives the
     * whole track without reading the media data; otherwise it reads the packets, from the decoder in use when it
     * decoded from the start and the target lies ahead, else from the state the last check reached.
     *
     * @param timing the timing of the track
     * @param micros the target in microseconds
     * @param check the state of the decoder in use as a decode from the start, or {@code null}
     * @return {@code true} when a seek may place packets by their timestamps
     */
    private boolean trusted(AudioStreamDecoder.Timing timing, long micros, AudioStreamDecoder.TimestampCheck check)
            throws IOException, MediaException, InterruptedException {
        if (timestampsDistrusted) {
            return false;
        }
        var rate = timing.codecRate();
        var codecBase = Rational.timeBaseOf(rate);
        var trackRate = track.sampleRate() > 0 ? track.sampleRate() : rate;
        var priming = Math.round((double) track.skipSamples() * rate / trackRate);
        var limit = timing.indexAt(micros) + priming;
        if (checked != null && (checked.point() == null || checked.point().position() > limit)) {
            return true;
        }
        var counter = PacketSamples.nominal(track, rate);
        if (counter == null || timing.start() == null) {
            timestampsDistrusted = true;
            return false;
        }
        if (checked == null && !counter.readsData()) {
            // packets without their bytes cannot be found again, so the walk records no points
            var replay = new TimelineReplay(track, timing.start(), counter, new SeekPoints(Long.MAX_VALUE / 4),
                    maxFill(rate));
            var stopped = new boolean[1];
            var walked = TrackTimings.walk(demuxer, track.id(), packet -> {
                if (!replay.advance(packet)) {
                    stopped[0] = true;
                    return false;
                }
                return !replay.drifted();
            });
            if (walked) {
                timestampsDistrusted = stopped[0] || replay.drifted();
                checked = timestampsDistrusted ? null : new Checked(null, null);
                return !timestampsDistrusted;
            }
        }
        var source = new ArrayDeque<Packet>();
        SeekPoints.Point origin;
        long[] carried;
        if (check != null && !demuxerMoved && check.point().position() <= limit
                && (checked == null || checked.point().position() <= check.point().position())) {
            // forward from the decoder in use, which checked every timestamp it decoded: read on from it, or found
            // again on a source that rewinds when the packets read on would be many
            origin = check.point();
            carried = check.carried();
            if (!readOnce && limit - origin.position() > HELD_SECONDS * (long) rate) {
                moveDemuxer(landing(origin, timing));
            } else {
                source.addAll(recent);
                if (submitting != null) {
                    source.add(submitting);
                }
                heldTaken = 0;
            }
        } else {
            origin = checked != null ? checked.point() : timing.start();
            carried = checked != null ? checked.carried() : null;
            moveDemuxer(landing(origin, timing));
        }
        var replay = (TimelineReplay) null;
        for (var read = 0; ; read++) {
            var packet = source.isEmpty() ? nextAhead() : source.poll();
            if (packet == null) {
                if (replay == null) {
                    timestampsDistrusted = true;
                    return false;
                }
                checked = new Checked(null, null);
                keep(replay);
                return true;
            }
            if (replay == null) {
                var stamp = stamp(packet);
                if (!origin.matches(packet, stamp)) {
                    if (read > MAX_WARMUP_PACKETS || (stamp != Packet.NO_TIMESTAMP && stamp >= origin.timestamp())) {
                        timestampsDistrusted = true;
                        return false;
                    }
                    continue;
                }
                replay = new TimelineReplay(track, origin, counter, recordable(counter), maxFill(rate), carried);
            }
            if (replay.position() > limit) {
                var reached = replay.candidate();
                if (reached != null) {
                    checked = new Checked(reached, replay.carried());
                }
                keep(replay);
                return true;
            }
            if (!replay.advance(packet) || replay.drifted()) {
                timestampsDistrusted = true;
                return false;
            }
        }
    }

    /**
     * Seeks by restarting a decoder in the state a decode from the start has before a packet, recorded at a point or
     * taken from the decoder in use, after replaying the packet headers up to the target when they tell the samples.
     *
     * <p>Nothing visible changes unless the seek succeeds: the decoder in use and the packets it holds stay as they
     * are, and only {@link #points} keeps what the seek learned.
     *
     * @param micros the target in microseconds
     * @param timing the timing of the track
     * @param live the state of the decoder in use before the packet it received last, or {@code null}
     * @param landable whether the demuxer's seeks land on the packets a read from the start returns, so that a
     * recorded point can be found again
     * @return {@code true} when the seek succeeded, {@code false} when it must restart at the start of the track
     */
    private boolean seekByPoints(long micros, AudioStreamDecoder.Timing timing, SeekPoints.Point live,
                                 boolean landable)
            throws IOException, MediaException, InterruptedException {
        var rate = timing.codecRate();
        var codecBase = Rational.timeBaseOf(rate);
        var trackRate = track.sampleRate() > 0 ? track.sampleRate() : rate;
        var priming = Math.round((double) track.skipSamples() * rate / trackRate);
        var target = timing.indexAt(micros) + priming;
        var limit = Math.max(0, target - Rational.MICROSECONDS.rescale(timing.prerollMicros(), codecBase));
        var counted = timing.points() == AudioStreamDecoder.Timing.COUNTED && points.countsTrusted();
        // a seek to the start of the track lands exactly in every demuxer, so the packet headers can be replayed
        // from there when no other point can be found again
        var recorded = landable ? points.floor(limit) : counted ? timing.start() : null;
        var source = new ArrayDeque<Packet>();
        var forward = live != null && live.position() <= target && live.rate() == rate;
        SeekPoints.Point origin = null;
        var far = forward && !readOnce && target - live.position() > HELD_SECONDS * (long) rate;
        if (far && landable) {
            // reading on from the decoder in use would hold many packets: its state is found again as a recorded one,
            // the later of the two
            var later = recorded != null && recorded.position() > live.position() ? recorded : live;
            moveDemuxer(landing(later, timing));
            origin = later;
        } else if (far) {
            // a demuxer that estimates its seeks lands exactly only at the start of the track
            if (recorded == null) {
                return false;
            }
            moveDemuxer(landing(recorded, timing));
            origin = recorded;
        } else if (recorded != null && !(forward && (readOnce || recorded.position() <= live.position()
                || !held.isEmpty()))) {
            // a source read once seeks back only where it still holds the bytes, which a seek that may still read on
            // from the decoder in use must not try: a demuxer it called takes part in taking the seek back
            moveDemuxer(landing(recorded, timing));
            origin = recorded;
        }
        if (origin == null) {
            if (!forward) {
                return false;
            }
            // forward from the decoder in use: its last packets prime the codec, the packets it holds and those read
            // ahead come next, and a point among the latter lies behind the demuxer
            origin = live;
            source.addAll(recent);
            if (submitting != null) {
                source.add(submitting);
            }
            heldTaken = 0;
        }
        if (attempt(micros, timing, origin, source, target, limit, counted)) {
            return true;
        }
        // the state of the decoder in use did not serve, as before a target the resampler restarts behind; the
        // attempt may have shown the packet headers wrong, which drops the points replays recorded
        var fallback = origin == live && landable ? points.floor(limit) : null;
        if (fallback == null) {
            return false;
        }
        moveDemuxer(landing(fallback, timing));
        source.clear();
        return attempt(micros, timing, fallback, source, target, limit,
                timing.points() == AudioStreamDecoder.Timing.COUNTED && points.countsTrusted());
    }

    /**
     * Restarts at a point, after replaying the packet headers up to the target when they tell the samples.
     *
     * @param micros the target in microseconds
     * @param timing the timing of the track
     * @param origin the point
     * @param source the packets to decode before those of the demuxer
     * @param target the output position of the target, priming included
     * @param limit the output position a restart point must be at or before
     * @param counted whether the packet headers tell the samples
     * @return {@code true} when the seek succeeded
     */
    private boolean attempt(long micros, AudioStreamDecoder.Timing timing, SeekPoints.Point origin,
                            ArrayDeque<Packet> source, long target, long limit, boolean counted)
            throws IOException, MediaException, InterruptedException {
        var start = origin;
        var counter = counted ? PacketSamples.of(track, origin.rate()) : null;
        if (counter != null && limit - origin.position() > 2L * origin.rate()) {
            start = replay(origin, source, limit, counter);
            if (start == null) {
                return false;
            }
        }
        return restart(micros, timing, start, source, target);
    }

    /**
     * Returns the time a seek lands at to restart at a point: before its packet by the codec's pre-roll or more,
     * never after it.
     *
     * @param point the recorded state to restart in
     * @param timing the timing of the track
     * @return the time in microseconds
     */
    private long landing(SeekPoints.Point point, AudioStreamDecoder.Timing timing) {
        var lead = Math.max(timing.prerollMicros(), track.codec() == Codec.MP3 ? MP3_LANDING_MICROS : LANDING_MICROS);
        return track.timeBase().toMicros(point.timestamp()) - lead;
    }

    /**
     * Replays the packet headers from a point up to the last packet a restart can find at or before a position,
     * keeping the packets read for the restart.
     *
     * @param origin the point the replay starts at, whose packet is the first of {@code source} or of the demuxer to
     * match it
     * @param source the packets to replay before those of the demuxer; on return, the packets from a little before
     * the returned point's packet on
     * @param limit the output position the point must be at or before
     * @param counter the counter of the track's samples
     * @return the point, or {@code null} when none was found
     */
    private SeekPoints.Point replay(SeekPoints.Point origin, ArrayDeque<Packet> source, long limit,
                                    PacketSamples counter)
            throws IOException, MediaException, InterruptedException {
        var kept = new ArrayDeque<Packet>();
        var pending = new ArrayDeque<>(source);
        source.clear();
        TimelineReplay replay = null;
        for (var read = 0; ; read++) {
            var packet = pending.isEmpty() ? nextAhead() : pending.poll();
            if (packet == null) {
                break;
            }
            kept.add(packet);
            if (replay == null) {
                if (!origin.matches(packet, stamp(packet))) {
                    var stamp = stamp(packet);
                    if (read > MAX_WARMUP_PACKETS || (stamp != Packet.NO_TIMESTAMP && stamp >= origin.timestamp())) {
                        return null;
                    }
                    trim(kept);
                    continue;
                }
                replay = new TimelineReplay(track, origin, counter, points, maxFill(origin.rate()));
            }
            if (replay.position() > limit || !replay.advance(packet)) {
                break;
            }
            if (replay.candidatePacket() == packet) {
                // the packets before the latest point that prime the codec, and the point's
                trim(kept);
            } else if (kept.size() > MAX_REPLAY_PACKETS) {
                return null;
            }
        }
        var point = replay == null ? null : replay.candidate();
        if (point == null || point.position() > limit) {
            return null;
        }
        source.addAll(kept);
        return point;
    }

    /**
     * Restarts a decoder at a point and decodes up to the target, so that a restart that does not continue as a
     * decode from the start fails here rather than in a later read.
     *
     * @param micros the target in microseconds
     * @param timing the timing of the track
     * @param point the recorded state to restart in
     * @param source the packets to decode before those of the demuxer
     * @param target the output position of the target, priming included
     * @return {@code true} when the decoder took the point's state and decoded to the target as a decode from the
     * start does
     */
    private boolean restart(long micros, AudioStreamDecoder.Timing timing, SeekPoints.Point point,
                            ArrayDeque<Packet> source, long target)
            throws IOException, MediaException, InterruptedException {
        var replacement = AudioStreamDecoder.create(track, decoderOptions);
        var kept = new ArrayDeque<Packet>();
        var succeeded = false;
        try {
            replacement.recordInto(points, PacketSamples.of(track, point.rate()));
            replacement.restartAt(micros, timing, point);
            var warmup = 0;
            while (true) {
                if (replacement.isAdopting() && warmup++ > MAX_WARMUP_PACKETS) {
                    return false;
                }
                if (!replacement.isAdopting() && (replacement.adoptFailed() || replacement.countMismatch()
                        || replacement.position() >= target)) {
                    break;
                }
                var packet = source.isEmpty() ? nextAhead() : source.poll();
                if (packet == null) {
                    replacement.finish();
                    break;
                }
                replacement.decode(packet);
                remember(kept, packet);
            }
            if (replacement.isAdopting() || replacement.adoptFailed() || replacement.countMismatch()) {
                return false;
            }
            // packets read ahead go to the decoder before the demuxer's next ones
            while (!source.isEmpty()) {
                var packet = source.poll();
                replacement.decode(packet);
                remember(kept, packet);
            }
            commit(replacement, kept, null);
            succeeded = true;
            return true;
        } finally {
            if (!succeeded) {
                replacement.close();
            }
        }
    }

    /**
     * Makes a decoder the reader's.
     *
     * @param replacement the decoder
     * @param packets the last packets of the track it received
     * @param pending the packet of the track read and not given to it, or {@code null}
     */
    private void commit(AudioStreamDecoder replacement, ArrayDeque<Packet> packets, Packet pending) {
        dropHeld(demuxerMoved ? held.size() : heldTaken);
        head = null;
        var previous = decoder;
        decoder = replacement;
        recent = packets;
        submitting = pending;
        previous.close();
    }

    /**
     * Returns the next packet of the track from the demuxer.
     *
     * @return the packet, or {@code null} at the end of the input
     */
    private Packet nextOfTrack() throws IOException, MediaException, InterruptedException {
        for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
            if (packet.trackId() == track.id()) {
                return packet;
            }
        }
        return null;
    }

    /**
     * Returns the next packet of the track for the running seek: once it moved the demuxer, the demuxer's next one;
     * before, the next of {@link #held}, else one read from where the demuxer stands apart from the seek and kept
     * there, so that a seek given up loses none of them.
     *
     * @return the packet, or {@code null} at the end of the input
     */
    private Packet nextAhead() throws IOException, MediaException, InterruptedException {
        if (demuxerMoved) {
            return nextOfTrack();
        }
        if (heldTaken < held.size()) {
            return held.get(heldTaken++);
        }
        var read = new Packet[1];
        ReaderCalls.apart(() -> read[0] = nextOfTrack());
        if (read[0] != null) {
            held.add(read[0]);
            heldTaken++;
            heldBytes += read[0].data().length;
            if (readOnce) {
                LimitChecks.checkAllocationLimits(decoderOptions.limits(), heldBytes);
            }
        }
        return read[0];
    }

    /**
     * Takes the first packet of {@link #held} for a read.
     *
     * @return the packet
     */
    private Packet takeHeld() {
        var packet = held.removeFirst();
        heldBytes -= packet.data().length;
        return packet;
    }

    /**
     * Drops the first packets of {@link #held}.
     *
     * @param count how many
     */
    private void dropHeld(int count) {
        var dropped = held.subList(0, count);
        for (var packet : dropped) {
            heldBytes -= packet.data().length;
        }
        dropped.clear();
    }

    /**
     * Moves the demuxer for the running seek, which then reads it directly.
     *
     * @param micros the time to seek the demuxer to
     */
    private void moveDemuxer(long micros) throws IOException, MediaException, InterruptedException {
        demuxer.seek(micros);
        demuxerMoved = true;
    }

    /**
     * Returns the longest gap a decoder fills with silence under the reader's limits, in samples at a codec rate.
     *
     * @param rate the codec rate
     * @return the length
     */
    private long maxFill(int rate) {
        var bytes = decoderOptions.limits().maxBytes();
        var perSample = (long) decoder.layout().channels()
                * (decoderOptions.sampleFormat() == SampleFormat.DOUBLE ? Double.BYTES : Float.BYTES);
        var outputRate = decoder.sampleRate();
        return (long) ((double) bytes / perSample * rate / outputRate / 2);
    }

    /**
     * Returns the timestamp that places a packet.
     *
     * @param packet the packet to place or keep
     * @return its presentation timestamp, else its decoding timestamp, else {@link Packet#NO_TIMESTAMP}
     */
    private static long stamp(Packet packet) {
        return PacketTimes.start(packet);
    }

    /**
     * Adds a packet to a queue of the last packets, dropping the oldest it no longer needs to prime a codec.
     *
     * @param queue the queue of the last packets
     * @param packet the packet to place or keep
     */
    private static void remember(ArrayDeque<Packet> queue, Packet packet) {
        queue.add(packet);
        trim(queue);
    }

    /**
     * Drops the oldest packets of a queue while it keeps more than {@value #RECENT_PACKETS} packets and
     * {@value #RECENT_BYTES} bytes after them, or more than {@value #MAX_RECENT_PACKETS} packets.
     *
     * @param queue the queue of the last packets
     */
    private static void trim(ArrayDeque<Packet> queue) {
        if (queue.size() <= RECENT_PACKETS) {
            return;
        }
        // the newest packets that reach both bounds, summed from the newest
        var bytes = 0L;
        var kept = 0;
        var iterator = queue.descendingIterator();
        while (iterator.hasNext() && (kept < RECENT_PACKETS || bytes < RECENT_BYTES)) {
            bytes += iterator.next().data().length;
            kept++;
        }
        while (queue.size() > Math.min(kept, MAX_RECENT_PACKETS)) {
            queue.poll();
        }
    }

    /**
     * Returns how the track's timestamps map to the decoder's output, measured on the first seek
     * by decoding the first packets of the track once.
     *
     * @return the timing
     */
    private AudioStreamDecoder.Timing timing() throws IOException, MediaException, InterruptedException {
        if (timing == null) {
            timing = head != null && (head.size() == AudioStreamDecoder.CALIBRATION_PACKETS || headEnded)
                    ? AudioStreamDecoder.calibrate(track, decoderOptions, head, headEnded, points,
                    AudioStreamDecoder.rounded(demuxer))
                    : AudioStreamDecoder.measure(demuxer, track, decoderOptions, points);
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
