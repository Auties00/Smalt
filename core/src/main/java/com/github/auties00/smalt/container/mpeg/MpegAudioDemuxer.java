package com.github.auties00.smalt.container.mpeg;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.internal.header.MpegAudioHeader;
import com.github.auties00.smalt.container.AttachedPicture;
import com.github.auties00.smalt.container.Chapter;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.internal.Annotations;
import com.github.auties00.smalt.container.internal.ExactSeeks;
import com.github.auties00.smalt.container.internal.SeekIndex;
import com.github.auties00.smalt.container.mpeg.internal.Id3v2;
import com.github.auties00.smalt.container.mpeg.internal.TrailingTags;
import com.github.auties00.smalt.internal.io.Backlog;
import com.github.auties00.smalt.internal.io.ForwardOnlySource;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.io.SegmentBacked;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Splits an MPEG audio elementary stream (MP3, MP2, MP1) into frames.
 *
 * <p>The stream may start with any number of ID3v2 tags (versions 2.2 to 2.4, with or without a
 * footer), which are skipped and whose text frames become {@link #metadata()}, and may end with
 * ID3v1, APE, Lyrics3 or appended ID3v2 tags, which are excluded from the audio. An ID3v2.4 tag
 * appended after the audio or located by a {@code SEEK} frame replaces the ID3v2 fields, pictures
 * and chapters read before it, or only those it holds when flagged as an update (ID3v2.4 section
 * 5); the APE tag and then the ID3v1 tag add the fields still missing, and APE cover art counts
 * only when no ID3v2 tag holds a picture. The first
 * frame is found by scanning up to {@value #INITIAL_SYNC_WINDOW} bytes for a header followed by
 * three compatible headers at the predicted positions (a stream that starts exactly after its
 * tags may be shorter); garbage between frames is skipped the same way, and a new format (sample
 * rate, version or layer) found after garbage replaces the old one. Free-format streams are
 * supported. A final frame cut short by the end of the file is still returned, shorter than its
 * header says, and decodes with the missing bytes treated as zeros.
 *
 * <p>The single {@link AudioTrack} has codec {@link Codec#MP3} for Layer III and
 * {@link Codec#MP2} for Layers I and II, the time base {@code 1/sampleRate} of the first frame,
 * and a mono or stereo layout. Every packet is one whole frame, header included, with
 * {@link Packet#pts()} equal to the number of samples the decoder output before it (converted to
 * the track rate if the stream changes rate) and {@link Packet#duration()} equal to the frame's
 * sample count.
 *
 * <p>A first frame carrying a Xing, Info or VBRI header is a silent tag frame: it is never
 * returned as a packet, and its frame count gives the exact duration. When the Xing or Info frame
 * also carries a LAME tag (encoder string starting with {@code LAME}, {@code Lavf} or
 * {@code Lavc}), the encoder delay {@code d} and padding {@code p} it records define gapless
 * playback: {@link AudioTrack#skipSamples()} is {@code d + 529} (the encoder delay plus the 529
 * samples of decoder delay of the MPEG synthesis filterbank) and {@link AudioTrack#duration()} is
 * {@code frames * samplesPerFrame - d - p}, the number of samples of the original signal. A reader
 * reproduces the original signal exactly by dropping the first {@code skipSamples} decoded
 * samples and keeping the next {@code duration} samples. Without a LAME tag, {@code skipSamples}
 * is zero and the duration is the frame count times the frame length.
 *
 * <p>{@link AudioTrack#duration()} is always exact when it is not {@code -1}, because readers
 * trim with it. Without a frame count from a Xing, Info or VBRI frame, a file of at most
 * {@value #SCAN_LIMIT} bytes is scanned frame by frame at construction to count its samples; a
 * larger file or a source of unknown size reports {@code -1}, and {@link #durationMicros()}
 * then returns an estimate from the first frame's bitrate and the payload size, or {@code -1}
 * when the payload size is unknown.
 *
 * <p>When that frame-by-frame count runs over a source that is not in memory, it also keeps the
 * packets of the frames it passes, up to {@value #MAX_KEPT_BYTES} bytes of them, and
 * {@link #read()} returns those before reading on from the first frame the count did not
 * keep: audio of up to that size is read once, and a larger file is read again only from where
 * the kept packets end.
 *
 * <p>ID3v2 {@code APIC} and {@code CHAP} frames become {@link #attachedPictures()} and
 * {@link #chapters()}.
 *
 * <p>A stream of known size can seek. A stream of at most {@value #SCAN_LIMIT} bytes is indexed
 * frame by frame on the first {@link #seek(long)} (every sixteenth frame header with its exact
 * timestamp), so the next packet is exactly the frame holding the target sample. A larger stream
 * jumps to the byte position the Xing seek table gives for the target, or the one the bitrate of
 * the first frame gives without a table, and resynchronizes there; its timestamps after the seek
 * are then estimated from that position, rounded to whole frames.
 *
 * <p>A source that reads its input once, front to back (a stream), is told after every frame which
 * bytes are no longer needed. Its trailing tags and the frame-by-frame count of a file without a
 * tag frame are read only when the whole input fits the source's memory budget; otherwise the
 * duration is the estimate above and the trailing tags are not read.
 *
 * @implNote This implementation keeps the count's packets because an exact duration without a
 * tag frame needs every frame header, and frames are at most 8 KiB apart, so the count reads the
 * whole file whatever it skips; reading the frames a second time would fetch a network source
 * twice. The kept packets are the ones {@link #read()} would allocate anyway, so the total
 * allocation is unchanged; only their lifetime grows, bounded by the budget (or
 * {@link MediaLimits#maxBytes()} when smaller). An in-memory source keeps nothing, since reading
 * it again costs no input.
 */
public final class MpegAudioDemuxer implements Demuxer {
    static {
        // a seek past the indexed size estimates where it lands
        ExactSeeks.register(MpegAudioDemuxer.class, demuxer -> ((MpegAudioDemuxer) demuxer).seeksExactly());
    }

    /**
     * The number of bytes after the leading tags searched for the first frame.
     */
    static final int INITIAL_SYNC_WINDOW = 1 << 20;

    /**
     * The largest payload whose frames are counted at construction when no tag frame gives the
     * duration.
     */
    static final long SCAN_LIMIT = 64L << 20;

    /**
     * The identifier of the single track.
     */
    private static final int TRACK_ID = 0;

    /**
     * The decoder delay of the MPEG synthesis filterbank that LAME tags assume, in samples.
     */
    private static final int DECODER_DELAY = 529;

    /**
     * The largest number of bytes of packets the construction-time frame count keeps for
     * {@link #read()}, counted as frame sizes plus {@link #PACKET_OVERHEAD} per packet.
     */
    private static final long MAX_KEPT_BYTES = 8L << 20;

    /**
     * The heap size charged to the kept-packet budget for each packet beyond its frame: the
     * packet and array headers and the queue slot.
     */
    private static final int PACKET_OVERHEAD = 64;

    /**
     * The source being demuxed.
     */
    private final MediaSource source;

    /**
     * The frame cursor that produces packets.
     */
    private final FrameCursor cursor;

    /**
     * The only track.
     */
    private final AudioTrack track;

    /**
     * The tracks, a list holding {@link #track}.
     */
    private final List<Track> tracks;

    /**
     * The tags read from ID3v2 and ID3v1.
     */
    private final Map<String, String> metadata;

    /**
     * The presentation duration in microseconds, exact or estimated, or {@code -1}.
     */
    private final long durationMicros;

    /**
     * The sampling rate of the track's time base.
     */
    private final int trackRate;

    /**
     * What changes while the demuxer reads.
     */
    private static final class State implements ReaderState<State> {
        /**
         * The timestamp, in track units, where the current rate segment starts.
         */
        private long segmentBase;

        /**
         * The number of samples output in the current rate segment.
         */
        private long segmentSamples;

        /**
         * The sampling rate of the current rate segment.
         */
        private int segmentRate;

        /**
         * Whether the cursor holds a frame that was located during construction but not returned yet.
         */
        private boolean pendingFirst;

        /**
         * The packets the construction-time frame count kept and {@link #read()} has not
         * returned; replaced by a queue sized for the count when packets are kept.
         */
        private final Backlog<Packet> kept = new Backlog<>();

        /**
         * Whether the end of the stream is known to lie right after the packets in {@link #kept}.
         */
        private boolean finished;

        /**
         * Whether {@link #read()} starts from the packets in {@link #kept}: set when the
         * construction-time count kept packets or found the end, so the other demuxes test one flag.
         */
        private boolean replaying;

        /**
         * The index of every sixteenth frame built on the first exact seek, or {@code null}: the
         * frame timestamp in the track's time base, its offset, the cursor's reference header
         * (state) and free-format size (extra) there.
         */
        private SeekIndex index;

        /**
         * The cursor end at the end of the walk that built {@link #index}.
         */
        private long indexEnd;

        /**
         * The total number of samples the walk that built {@link #index} counted, in the track's
         * time base.
         */
        private long indexSamples;

        /**
         * The place of {@link #cursor}.
         */
        private final FrameCursor.Place place = new FrameCursor.Place();

        @Override
        public void copyFrom(State from) {
            place.copyFrom(from.place);
            segmentBase = from.segmentBase;
            segmentSamples = from.segmentSamples;
            segmentRate = from.segmentRate;
            pendingFirst = from.pendingFirst;
            kept.copyFrom(from.kept);
            finished = from.finished;
            replaying = from.replaying;
            index = from.index;
            indexEnd = from.indexEnd;
            indexSamples = from.indexSamples;
        }
    }

    /**
     * Runs the calls of this demuxer, which an interrupt leaves as it was.
     */
    private final ReaderCalls<State> calls = new ReaderCalls<>(State::new);

    /**
     * The state {@link #calls} saves.
     */
    private final State state = calls.state();

    /**
     * The first byte of the audio region, after the leading tags.
     */
    private final long regionStart;

    /**
     * The offset of the first audio frame, after any tag frame.
     */
    private final long firstAudio;

    /**
     * The reference header of the cursor at the first audio frame.
     */
    private final int firstReference;

    /**
     * The free-format frame size of the cursor at the first audio frame.
     */
    private final int firstFreeFormat;

    /**
     * The end of the audio region.
     */
    private final long regionEnd;

    /**
     * The Xing, Info or VBRI tag of the stream, or {@code null}.
     */
    private final VbrInfo vbr;

    /**
     * The chapters of the ID3v2 tags.
     */
    private final List<Chapter> chapters;

    /**
     * The pictures of the ID3v2 tags.
     */
    private final List<AttachedPicture> pictures;

    /**
     * Constructs a demuxer over {@code source} with {@link DemuxerOptions#defaults()}.
     *
     * @param source the input, not closed by this demuxer
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if no MPEG audio frame is found
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public MpegAudioDemuxer(MediaSource source) throws IOException, MediaException, InterruptedException {
        this(source, DemuxerOptions.defaults());
    }

    /**
     * Constructs a demuxer over {@code source} that enforces the limits of {@code options}.
     *
     * @param source the input, not closed by this demuxer
     * @param options the demuxing options
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if no MPEG audio frame is found
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public MpegAudioDemuxer(MediaSource source, DemuxerOptions options) throws IOException, MediaException,
            InterruptedException {
        this(source, options.limits());
    }

    private MpegAudioDemuxer(MediaSource source, MediaLimits limits) throws IOException, MediaException.Malformed,
            MediaException.LimitExceeded, InterruptedException {
        this.source = Objects.requireNonNull(source, "source");
        Objects.requireNonNull(limits, "limits");
        var size = source.size();
        var end = size < 0 ? Long.MAX_VALUE : size;
        var tags = new LinkedHashMap<String, String>();
        var annotations = new Annotations();
        var leading = Id3v2.read(source, 0, end, tags, annotations);
        var start = leading.end();
        if (size >= 0 && ForwardOnlySource.isCheapToReach(source, end)) {
            var tail = new TrailingTags.Tail(source, start);
            tail.load(end);
            var trailing = TrailingTags.regions(tail, start, end);
            end = trailing.isEmpty() ? end : trailing.getFirst().offset();
            var located = TrailingTags.seekRegions(tail, leading.seekTarget(), start, end);
            TrailingTags.readMetadata(tail, located, trailing, tags, annotations, Id3v2.Merge.REPLACE);
        }
        this.metadata = Collections.unmodifiableMap(tags);
        var cursor = new FrameCursor(source, start, end, state.place);
        if (!cursor.next()) {
            throw new MediaException.Malformed("no MPEG audio frame found");
        }
        var first = new byte[cursor.frameLength()];
        if (!cursor.copy(cursor.frameOffset(), first, first.length)) {
            throw new MediaException.Malformed("truncated first MPEG audio frame");
        }
        var header = cursor.frameHeader();
        var firstOffset = cursor.frameOffset();
        var info = VbrInfo.parse(header, first);
        var pending = true;
        if (info != null) {
            pending = cursor.next();
        }
        this.vbr = info;
        this.regionStart = start;
        this.regionEnd = end;
        this.firstAudio = pending ? cursor.frameOffset() : -1;
        this.firstReference = pending ? cursor.reference() : 0;
        this.firstFreeFormat = pending ? cursor.freeFormatBytes() : 0;
        LimitChecks.checkChannels(limits, MpegAudioHeader.channels(header));
        this.trackRate = MpegAudioHeader.sampleRate(header);
        state.segmentRate = trackRate;
        var samplesPerFrame = MpegAudioHeader.samplesPerFrame(header);
        long skip = 0;
        long duration = -1;
        // frames behind the bytes the tag counts are sound as well, as where files were joined
        var counted = info != null && info.frames() >= 0 && (info.bytes() < 0 || size < 0
                || end - firstOffset - info.bytes() < 2L * first.length
                || !holdsFrames(firstOffset + info.bytes(), end));
        var stated = false;
        if (counted) {
            var total = info.frames() * samplesPerFrame;
            if (info.hasGapless()) {
                skip = info.delay() + DECODER_DELAY;
                duration = Math.max(0, total - info.delay() - info.padding());
            } else {
                duration = total;
                stated = true;
            }
        } else if (!pending) {
            duration = 0;
        } else if (size >= 0 && end - start <= SCAN_LIMIT && ForwardOnlySource.isCheapToReach(source, end)) {
            var budget = SegmentBacked.isInMemory(source) ? 0 : Math.min(MAX_KEPT_BYTES, limits.maxBytes());
            var walk = new FrameCursor(cursor);
            duration = countSamples(walk, MpegAudioHeader.samplesPerFrame(cursor.frameHeader()),
                    MpegAudioHeader.sampleRate(cursor.frameHeader()), cursor, info == null ? first : null, budget);
            pending = state.pendingFirst;
            if (info != null && info.hasGapless()) {
                skip = info.delay() + DECODER_DELAY;
                duration = Math.max(0, duration - skip);
            }
        } else if (info != null && info.hasGapless()) {
            skip = info.delay() + DECODER_DELAY;
        }
        this.durationMicros = duration >= 0
                ? Rational.timeBaseOf(trackRate).toMicros(duration)
                : estimateMicros(header, cursor.freeFormatBytes(), cursor.end() - firstOffset);
        var layout = MpegAudioHeader.isMono(header) ? ChannelLayout.MONO : ChannelLayout.STEREO;
        var codec = MpegAudioHeader.layer(header) == 3 ? Codec.MP3 : Codec.MP2;
        this.track = AudioTrack.builder().id(TRACK_ID).codec(codec).timeBase(Rational.timeBaseOf(trackRate))
                .duration(duration)
                .durationStated(stated)
                .sampleRate(trackRate)
                .layout(layout)
                .skipSamples(skip)
                .build();
        this.tracks = List.of(track);
        this.cursor = cursor;
        state.pendingFirst = pending;
        this.chapters = annotations.chapters(durationMicros);
        this.pictures = annotations.pictures();
    }


    /**
     * {@return whether a chain of frames follows soon behind an offset, and not only zeros or other bytes}
     *
     * @param from the offset
     * @param end the end of the audio region
     */
    private boolean holdsFrames(long from, long end) throws IOException, InterruptedException {
        return !ForwardOnlySource.isCheapToReach(source, end)
                || new FrameCursor(source, from, end, new FrameCursor.Place()).next();
    }

    /**
     * Counts the decoded samples of every frame from the cursor's current frame to the end,
     * keeping the packets of the frames visited first.
     *
     * <p>The pending frame of {@code reader} and then every frame the count visits are kept,
     * with exactly the packets {@link #read()} would return for them, while the packets fit
     * {@code budget} and every frame can be copied whole; keeping stops at the first frame that
     * fails either test. {@code reader} is then moved to the state the count had after the last
     * kept frame, so {@link #read()} continues with the first frame not kept; when every
     * frame up to the end is kept, the demuxer is marked finished instead, since
     * {@link #read()} would meet the same end.
     *
     * @param walk       a copy of the reading cursor, positioned after its current frame
     * @param firstFrame the samples of the frame the cursor points at
     * @param firstRate  the sampling rate of that frame
     * @param reader     the reading cursor, holding the pending frame
     * @param firstData  the bytes of the pending frame, or {@code null} to copy them
     * @param budget     the bytes of packets that may be kept, {@code 0} to keep none
     * @return the sample count converted to the track rate
     */
    private long countSamples(FrameCursor walk, long firstFrame, int firstRate, FrameCursor reader, byte[] firstData,
                              long budget) throws IOException, InterruptedException {
        state.pendingFirst = true;
        var used = budget > 0 ? 0L : -1L;
        if (used >= 0) {
            used = keep(reader, firstData, used, budget);
            if (used >= 0) {
                state.pendingFirst = false;
            }
        }
        var resumePosition = walk.position();
        var resumeReference = walk.reference();
        var resumeFreeFormat = walk.freeFormatBytes();
        var resumeEnd = walk.end();
        long base = 0;
        long samples = firstFrame;
        var rate = firstRate;
        while (walk.next()) {
            var frameRate = MpegAudioHeader.sampleRate(walk.frameHeader());
            if (frameRate != rate) {
                base += Rational.timeBaseOf(rate).rescale(samples, Rational.timeBaseOf(trackRate));
                samples = 0;
                rate = frameRate;
            }
            samples += MpegAudioHeader.samplesPerFrame(walk.frameHeader());
            if (used >= 0) {
                used = keep(walk, null, used, budget);
                if (used >= 0) {
                    resumePosition = walk.position();
                    resumeReference = walk.reference();
                    resumeFreeFormat = walk.freeFormatBytes();
                    resumeEnd = walk.end();
                } else {
                    reader.copyFrom(walk);
                    reader.restore(resumePosition, resumeReference, resumeFreeFormat, resumeEnd);
                }
            }
        }
        state.finished = used >= 0;
        state.replaying = state.finished || !state.kept.isEmpty();
        return base + Rational.timeBaseOf(rate).rescale(samples, Rational.timeBaseOf(trackRate));
    }

    /**
     * Queues the packet of a cursor's current frame, unless it does not fit the budget or
     * cannot be copied whole.
     *
     * @param cursor the cursor holding the frame
     * @param data   the bytes of the frame, or {@code null} to copy them from the cursor
     * @param used   the bytes of the budget already used
     * @param budget the bytes of packets that may be kept
     * @return the bytes of the budget used after keeping the frame, or {@code -1} when keeping
     *         stops
     */
    private long keep(FrameCursor cursor, byte[] data, long used, long budget) throws IOException,
            InterruptedException {
        var cost = used + cursor.frameLength() + PACKET_OVERHEAD;
        if (cost > budget) {
            return -1;
        }
        if (data == null) {
            data = new byte[cursor.frameLength()];
            if (!cursor.copy(cursor.frameOffset(), data, data.length)) {
                return -1;
            }
        }
        state.kept.add(packet(data, cursor.frameHeader()));
        return cost;
    }

    /**
     * Builds the packet of a frame and advances the timestamps past it.
     *
     * @param data   the bytes of the frame
     * @param header the frame header
     * @return the packet
     */
    private Packet packet(byte[] data, int header) {
        var rate = MpegAudioHeader.sampleRate(header);
        if (rate != state.segmentRate) {
            state.segmentBase += Rational.timeBaseOf(state.segmentRate).rescale(state.segmentSamples,
                    Rational.timeBaseOf(trackRate));
            state.segmentSamples = 0;
            state.segmentRate = rate;
        }
        var pts = state.segmentBase + Rational.timeBaseOf(state.segmentRate)
                .rescale(state.segmentSamples, Rational.timeBaseOf(trackRate));
        state.segmentSamples += MpegAudioHeader.samplesPerFrame(header);
        var next = state.segmentBase + Rational.timeBaseOf(state.segmentRate)
                .rescale(state.segmentSamples, Rational.timeBaseOf(trackRate));
        return new Packet(TRACK_ID, data, pts, pts, next - pts, true);
    }

    /**
     * Estimates the duration from the bitrate of one frame and the payload size.
     *
     * @param header          the frame header
     * @param freeFormatBytes the free-format frame size, or {@code 0}
     * @param payload         the payload size in bytes, or a huge value when unknown
     * @return the estimate in microseconds, or {@code -1} when the payload size is unknown
     */
    private static long estimateMicros(int header, int freeFormatBytes, long payload) {
        if (payload <= 0 || payload > Long.MAX_VALUE / 2) {
            return -1;
        }
        var frameBytes = MpegAudioHeader.frameBytes(header, freeFormatBytes);
        if (frameBytes <= 0) {
            return -1;
        }
        var frames = (double) payload / frameBytes;
        return Math.round(frames * MpegAudioHeader.samplesPerFrame(header) * 1_000_000.0 / MpegAudioHeader.sampleRate(header));
    }

    @Override
    public ContainerFormat format() {
        return ContainerFormat.MPEG_AUDIO;
    }

    @Override
    public List<Track> tracks() {
        return tracks;
    }

    @Override
    public Map<String, String> metadata() {
        return metadata;
    }

    @Override
    public long durationMicros() {
        return durationMicros;
    }

    @Override
    public List<Chapter> chapters() {
        return chapters;
    }

    @Override
    public List<AttachedPicture> attachedPictures() {
        return pictures;
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code true} for a stream of known size
     */
    @Override
    public boolean isSeekable() {
        return firstAudio >= 0 && regionEnd != Long.MAX_VALUE;
    }

    /**
     * Returns whether a seek lands on the packet, and the timestamp, a read from the start returns, rather than
     * estimating them from the bit rate.
     *
     * @return {@code true} when every seek is exact
     */
    private boolean seeksExactly() {
        return regionEnd - regionStart <= SCAN_LIMIT;
    }

    /**
     * {@inheritDoc}
     *
     * @throws UnsupportedOperationException if the size of the source is unknown
     * @throws IOException if reading the source fails
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void seek(long micros) throws IOException, MediaException, InterruptedException {
        calls.seek(() -> seekTo(micros));
    }

    private void seekTo(long micros) throws IOException, MediaException, InterruptedException {
        if (!isSeekable()) {
            throw new UnsupportedOperationException("an MPEG audio stream of unknown size cannot seek");
        }
        var target = micros <= 0 ? 0 : micros > Long.MAX_VALUE / trackRate ? Long.MAX_VALUE / 4
                : micros * trackRate / 1_000_000;
        if (regionEnd - regionStart <= SCAN_LIMIT) {
            seekExactly(target);
        } else {
            seekEstimated(target);
        }
    }

    /**
     * Seeks through the frame index, building it on first use.
     *
     * @param target the target in the track's time base
     */
    private void seekExactly(long target) throws IOException, InterruptedException {
        if (state.index == null) {
            buildIndex();
            calls.progress();
        }
        state.replaying = false;
        state.finished = false;
        state.kept.clear();
        state.pendingFirst = false;
        if (state.index.size() == 0 || target >= state.indexSamples) {
            cursor.restore(state.indexEnd, firstReference, firstFreeFormat, state.indexEnd);
            return;
        }
        var entry = Math.max(0, state.index.floor(target));
        var position = state.index.offset(entry);
        var reference = state.index.state(entry);
        var freeFormat = state.index.extra(entry);
        var pts = state.index.timestamp(entry);
        cursor.restore(position, reference, freeFormat, state.indexEnd);
        while (true) {
            var savedPosition = cursor.position();
            var savedReference = cursor.reference();
            var savedFreeFormat = cursor.freeFormatBytes();
            var savedEnd = cursor.end();
            if (!cursor.next()) {
                return;
            }
            var rate = MpegAudioHeader.sampleRate(cursor.frameHeader());
            var next = pts + Rational.timeBaseOf(rate).rescale(MpegAudioHeader.samplesPerFrame(cursor.frameHeader()),
                    Rational.timeBaseOf(trackRate));
            if (next > target) {
                cursor.restore(savedPosition, savedReference, savedFreeFormat, savedEnd);
                startSegment(pts, rate);
                return;
            }
            pts = next;
        }
    }

    /**
     * Restarts the timestamp segments at a frame.
     *
     * @param pts  the timestamp of the next frame, in the track's time base
     * @param rate the sampling rate of the next frame
     */
    private void startSegment(long pts, int rate) {
        state.segmentBase = pts;
        state.segmentSamples = 0;
        state.segmentRate = rate;
    }

    /**
     * Walks every frame from the first audio frame, indexing every sixteenth one.
     */
    private void buildIndex() throws IOException, InterruptedException {
        var walk = new FrameCursor(source, regionStart, regionEnd, new FrameCursor.Place());
        walk.restore(firstAudio, firstReference, firstFreeFormat, regionEnd);
        var built = new SeekIndex();
        var base = 0L;
        var samples = 0L;
        var rate = trackRate;
        var count = 0L;
        while (true) {
            var position = walk.position();
            var reference = walk.reference();
            var freeFormat = walk.freeFormatBytes();
            if (!walk.next()) {
                break;
            }
            var frameRate = MpegAudioHeader.sampleRate(walk.frameHeader());
            if (frameRate != rate) {
                base += Rational.timeBaseOf(rate).rescale(samples, Rational.timeBaseOf(trackRate));
                samples = 0;
                rate = frameRate;
            }
            var pts = base + Rational.timeBaseOf(rate).rescale(samples, Rational.timeBaseOf(trackRate));
            if (count % 16 == 0) {
                var compatible = reference != 0 && MpegAudioHeader.isCompatible(reference, walk.frameHeader());
                built.add(pts, compatible ? position : walk.frameOffset(), compatible ? reference : walk.reference(),
                        compatible ? freeFormat : walk.freeFormatBytes());
            }
            samples += MpegAudioHeader.samplesPerFrame(walk.frameHeader());
            count++;
        }
        state.indexSamples = base + Rational.timeBaseOf(rate).rescale(samples, Rational.timeBaseOf(trackRate));
        state.indexEnd = walk.end();
        state.index = built;
    }

    /**
     * Jumps to the byte position the Xing seek table or the first frame's bitrate gives for a
     * target, estimating the timestamps from there.
     *
     * @param target the target in the track's time base
     */
    private void seekEstimated(long target) throws IOException, InterruptedException {
        var samplesPerFrame = MpegAudioHeader.samplesPerFrame(firstReference);
        var payload = regionEnd - firstAudio;
        var total = vbr != null && vbr.frames() > 0 ? vbr.frames() * samplesPerFrame : -1L;
        long position;
        if (total > 0 && vbr.toc() != null) {
            var bytes = vbr.bytes() > 0 ? vbr.bytes() : payload;
            var percent = Math.min(99.999, 100.0 * target / total);
            var lower = (int) percent;
            var a = vbr.toc()[lower] & 0xFF;
            var b = lower < 99 ? vbr.toc()[lower + 1] & 0xFF : 256;
            var fraction = (a + (b - a) * (percent - lower)) / 256.0;
            position = firstAudio + (long) (fraction * bytes);
        } else {
            var frameBytes = Math.max(1, MpegAudioHeader.frameBytes(firstReference, firstFreeFormat));
            position = firstAudio + target / samplesPerFrame * frameBytes;
        }
        position = Math.clamp(position, firstAudio, regionEnd);
        state.replaying = false;
        state.finished = false;
        state.kept.clear();
        state.pendingFirst = false;
        if (position == firstAudio) {
            cursor.restore(firstAudio, firstReference, firstFreeFormat, regionEnd);
            startSegment(0, MpegAudioHeader.sampleRate(firstReference));
            return;
        }
        cursor.restore(position, firstReference, firstFreeFormat, regionEnd);
        if (!cursor.next()) {
            return;
        }
        var found = cursor.frameOffset();
        var estimate = (double) (found - firstAudio) / Math.max(1, payload);
        long frames;
        if (total > 0 && vbr.toc() != null) {
            var bytes = vbr.bytes() > 0 ? vbr.bytes() : payload;
            var fraction = (double) (found - firstAudio) / bytes * 256.0;
            var percent = 0;
            while (percent < 99 && (vbr.toc()[percent + 1] & 0xFF) <= fraction) {
                percent++;
            }
            var a = vbr.toc()[percent] & 0xFF;
            var b = percent < 99 ? vbr.toc()[percent + 1] & 0xFF : 256;
            var within = b > a ? (fraction - a) / (b - a) : 0;
            frames = Math.round((percent + within) / 100.0 * total / samplesPerFrame);
        } else {
            var frameBytes = Math.max(1, MpegAudioHeader.frameBytes(firstReference, firstFreeFormat));
            frames = total > 0 ? Math.round(estimate * total / samplesPerFrame) : (found - firstAudio) / frameBytes;
        }
        cursor.restore(found, cursor.reference(), cursor.freeFormatBytes(), cursor.end());
        startSegment(frames * samplesPerFrame, MpegAudioHeader.sampleRate(cursor.reference()));
    }

    @Override
    public Packet read() throws IOException, MediaException, InterruptedException {
        return calls.call(this::nextPacket);
    }

    private Packet nextPacket() throws IOException, MediaException, InterruptedException {
        if (state.replaying) {
            var packet = state.kept.poll();
            if (packet != null || state.finished) {
                return packet;
            }
            state.replaying = false;
        }
        if (state.pendingFirst) {
            state.pendingFirst = false;
        } else if (!cursor.next()) {
            return null;
        }
        var data = new byte[cursor.frameLength()];
        if (!cursor.copy(cursor.frameOffset(), data, data.length)) {
            return null;
        }
        calls.release(source, cursor.lowestRead());
        return packet(data, cursor.frameHeader());
    }
}
