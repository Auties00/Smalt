package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.container.EventMessage;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.ProtectionSystem;
import com.github.auties00.smalt.container.internal.PlayedLength;
import com.github.auties00.smalt.container.internal.ConfigChanges;
import com.github.auties00.smalt.container.internal.MuxerCheckpoints;
import com.github.auties00.smalt.container.internal.TakenBackSegments;
import com.github.auties00.smalt.container.Segment;
import com.github.auties00.smalt.container.SegmentSink;
import com.github.auties00.smalt.internal.io.CallOutput;
import com.github.auties00.smalt.internal.io.FourCc;
import com.github.auties00.smalt.internal.tags.Mp4ChapterTrack;
import com.github.auties00.smalt.internal.tags.Mp4TimecodeTrack;
import com.github.auties00.smalt.internal.tags.Mp4TrackMetadata;
import com.github.auties00.smalt.internal.tags.MuxerTags;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.TrackTags;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.track.VideoTrack;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Writes fragmented ISO base media files (ISO/IEC 14496-12 clause 8.8), including CMAF track
 * files, from the packets of the codecs {@link #supports} lists: those {@link Mp4Muxer} writes in
 * an MP4 file, text subtitles included, and ProRes and DNxHD.
 *
 * <p>The output starts with an initialization segment, {@code ftyp} and a {@code moov} whose
 * sample tables are empty and whose {@code mvex} declares every track, and continues with one
 * media segment per fragment: a {@code moof} with one {@code traf} per track that has samples in
 * it ({@code tfhd} with {@code default-base-is-moof}, {@code tfdt} with the decoding time of the
 * first sample, and a {@code trun} with the duration, size and flags of every sample, plus
 * composition offsets when they are not all zero), then the {@code mdat} holding each track's
 * samples contiguously in declaration order. Fragments are cut as
 * {@link FragmentedMp4MuxerOptions} describes. The initialization segment is written with the
 * first fragment, so that configurations derived from the first key frame (VP9, AV1) are known.
 * Sample descriptions are those of {@link Mp4Muxer}: a declared color description becomes a
 * {@code colr} box, with the {@code mdcv} and {@code clli} boxes of its high-dynamic-range
 * metadata. The packets of a text subtitle track (or of a plain text {@code stxt} or {@code sbtt} track) become
 * gapless samples as {@link Mp4Muxer}
 * writes them (cues cut at their boundaries, TTML documents one per sample); a sample is written
 * once the boundaries that end it are known, so a text track's samples can reach a later fragment
 * than the media they overlap, with their own {@code tfdt}.
 *
 * <p>Timing. Each track's media timescale is the denominator of its time base, and its decoding
 * times are the packets' decoding times moved so that the first is zero, or the first decoding
 * time when that is positive, so a track that starts late keeps its offset in its {@code tfdt}.
 * Composition offsets are the gaps between presentation and decoding timestamps, and the first
 * sample's offset (the reordering delay of B-frames) becomes the media time of an edit list, so
 * players and {@link Mp4Demuxer} present the packets at their presentation timestamps. For CMAF
 * video the offsets are instead measured from the first sample's and written as negative values
 * in a version 1 {@code trun} where needed, which needs no edit list. A track whose packets carry
 * presentation timestamps only (H.264 from Matroska) gets decoding times from the sorted
 * presentation times of each fragment, delayed by the reordering of its first fragment. A
 * sample's duration is the gap to the next decoding time of its track, so the last sample of each
 * track before a cut moves to the next fragment unless its successor is already known; the very
 * last sample takes its packet's duration, or else the previous gap. An audio track's priming
 * ({@link AudioTrack#skipSamples()}, plus the Opus pre-skip) becomes the media time of its edit
 * list. An edit written before the length of the track is known has a duration of zero, which
 * in a fragmented file means "to the end of the fragments".
 *
 * <p>Outputs. With a {@link MediaSink} the whole file goes to one sink, written strictly in
 * order, so a streaming sink works; when the sink is seekable, {@link #finish()} also fills in
 * the {@code mehd} fragment duration and the edit list durations, trimming each track to its
 * declared duration, which a streaming sink cannot. With a {@link SegmentSink} the
 * initialization segment and every media segment ({@code styp}, optional {@code sidx},
 * {@code moof}, {@code mdat}) go to a sink of their own, which the muxer closes once written:
 * the shape DASH and HLS packaging needs. A
 * {@code sidx} before each fragment references that fragment, measured on the first video track
 * (or the first track); a {@code mfra} index closes a single-file output when enabled.
 *
 * <p>Single segment index. With {@link FragmentedMp4MuxerOptions.SegmentIndex#SINGLE} the file
 * is laid out for the DASH on-demand profile (ISO/IEC 23009-1 clause 8.3): {@code ftyp} (with the
 * {@code dash} compatible brand) and {@code moov}, one version 1 {@code sidx} that references
 * every fragment as a subsegment (its size, its duration and whether it starts with a stream
 * access point, measured on the reference track as above), then the fragments. The fragments are
 * held until {@link #finish()} (in memory up to a threshold, then in a temporary file), so the
 * output still goes strictly in order to any {@link MediaSink}; {@link #indexLayout()} then gives
 * the byte ranges a DASH {@code SegmentBase} (its {@code Initialization range} and
 * {@code indexRange}) or an HLS byte-range playlist needs. This layout needs a {@link MediaSink}
 * output. Up to 65535 fragments are referenced from one {@code sidx}; a longer file gets a
 * hierarchical index (ISO/IEC 14496-12 clause 8.16.3): {@code sidx} boxes that each reference a
 * group of consecutive fragments sit before those fragments, and the first {@code sidx} references
 * them, with as many levels as it takes for every reference to fit its 31-bit size and 32-bit
 * duration and every {@code sidx} its 65535 references; {@link #indexLayout()} then describes the
 * first {@code sidx}, from which a reader follows the others.
 *
 * <p>Encryption. {@link FragmentedMp4MuxerOptions#encryption()} encrypts the samples of the audio and video tracks
 * as {@link CommonEncryption} describes. A track whose packets are already encrypted, as a demuxer that
 * {@linkplain com.github.auties00.smalt.container.DemuxerOptions#keepsEncryption() keeps the encryption} returns
 * them, is stored as it is instead once {@link #setEncryption} gives its protection: its sample entry gets the
 * {@code sinf} of that protection and each fragment the initialization vectors and subsample maps of the packets'
 * {@link com.github.auties00.smalt.track.SampleEncryption}, with {@code seig} sample groups for the packets whose key
 * differs from the track's default key and for the clear packets of a protected track. {@link #addProtectionSystem}
 * adds a {@code pssh} box to the movie box.
 *
 * <p>Events. {@link #addEventMessage} adds a timed event (SCTE-35 splice information, ID3 timed metadata), written
 * as a version 1 {@code emsg} box before the {@code moof} of the fragment its presentation time falls in, as CMAF
 * carries events in band; {@link Mp4Demuxer#eventMessages()} reads them back. {@link #startFragment()} cuts the
 * next fragment where an application needs a boundary, such as a DASH period start.
 *
 * <p>Instances are not thread-safe.
 *
 * @apiNote Use this muxer for streaming, recording that must survive a crash (every finished
 * fragment is playable), Media Source Extensions and adaptive streaming; use {@link Mp4Muxer}
 * for files that are complete when written and should be indexed in a single {@code moov}.
 */
public final class FragmentedMp4Muxer implements Muxer {
    static {
        MuxerCheckpoints.register(FragmentedMp4Muxer.class, (muxer, hold) -> ((FragmentedMp4Muxer) muxer).checkpoint(hold));
    }

    /**
     * Describes one fragment of a file indexed by a single segment index.
     *
     * @param offset the offset of the fragment's {@code moof} from the first byte the muxer wrote
     * @param size the size of the fragment ({@code moof} and {@code mdat}) in bytes
     * @param startMicros the earliest presentation time of the fragment, in microseconds
     * @param durationMicros the duration of the fragment measured on the reference track, in
     * microseconds
     * @param independent whether the fragment starts with a key frame of every video track
     */
    public record Subsegment(long offset, long size, long startMicros, long durationMicros, boolean independent) {
    }

    /**
     * Describes the layout of a file indexed by a single segment index, as the DASH
     * {@code SegmentBase} addressing needs it.
     *
     * <p>Offsets count from the first byte the muxer wrote: the initialization segment ({@code ftyp}, the
     * {@code uuid} box of an XMP packet and {@code moov}) spans {@code [0, initializationSize)}, the first
     * {@code sidx} {@code [indexOffset, indexOffset + indexSize)}, and the subsegments follow it in
     * order, with the {@code sidx} boxes of a hierarchical index between them.
     *
     * @param initializationSize the size of the initialization segment in bytes
     * @param indexOffset the offset of the first {@code sidx}, equal to the initialization size
     * @param indexSize the size of the first {@code sidx} in bytes
     * @param subsegments the fragments the {@code sidx} references, in order
     */
    public record IndexLayout(long initializationSize, long indexOffset, long indexSize, List<Subsegment> subsegments) {
        /**
         * Validates the layout and copies the subsegments.
         */
        public IndexLayout {
            subsegments = List.copyOf(subsegments);
        }
    }

    /**
     * The movie timescale of files with a video track.
     */
    private static final int MOVIE_TIMESCALE = 1000;

    /**
     * The largest number of references of one {@code sidx}.
     */
    private static final int MAX_INDEX_REFERENCES = 0xFFFF;

    /**
     * The largest {@code referenced_size} of a {@code sidx} reference, a 31-bit field.
     */
    private static final long MAX_REFERENCED_SIZE = 0x7FFFFFFFL;

    /**
     * The fragment size at which a fragment is cut whatever its duration or the next key frame.
     */
    private static final long MAX_FRAGMENT_BYTES = 64L << 20;

    /**
     * The most pictures that H.264, HEVC and VVC decode before one that is shown ahead of them.
     */
    private static final int MAX_REORDERED = 16;

    /**
     * The time from which on the first picture of a track lies behind the delay of any reordering.
     */
    private static final long EARLY_MICROS = 2_000_000;

    /**
     * The sample flags of a sync sample: {@code sample_depends_on = 2}.
     */
    private static final int SYNC_SAMPLE_FLAGS = 0x02000000;

    /**
     * The sample flags of a non-sync sample: {@code sample_depends_on = 1} and
     * {@code sample_is_non_sync_sample}.
     */
    private static final int NON_SYNC_SAMPLE_FLAGS = 0x01010000;

    /**
     * The {@code tfhd} flag making the {@code moof} the base of every data offset.
     */
    private static final int TFHD_DEFAULT_BASE_IS_MOOF = 0x020000;

    /**
     * The {@code trun} flags: data offset, sample duration, size and flags.
     */
    private static final int TRUN_FLAGS = 0x000001 | 0x000100 | 0x000200 | 0x000400;

    /**
     * The {@code trun} flag announcing composition offsets.
     */
    private static final int TRUN_COMPOSITION = 0x000800;

    /**
     * The single-file output; for a segmented output one over memory that carries the writes of the segments.
     */
    private final CallOutput output;

    /**
     * The segmented output, or {@code null} for a single-file output.
     */
    private final SegmentSink segments;

    /**
     * The configuration.
     */
    private final FragmentedMp4MuxerOptions options;

    /**
     * The single-file output position at construction, where the file starts.
     */
    private final long base;

    /**
     * The declared tracks, in declaration order.
     */
    private final List<FragmentTrack> tracks = new ArrayList<>();

    /**
     * The source of the random initialization vectors of encrypted tracks, created on first use.
     */
    private SecureRandom random;

    /**
     * The protection system specific headers {@link #addProtectionSystem} added.
     */
    private final List<ProtectionSystem> protectionSystems = new ArrayList<>();

    /**
     * The sample writers of the text subtitle tracks, which turn cue packets into samples.
     */
    private final List<TextSamples> textTracks = new ArrayList<>();

    /**
     * The track that decides fragment boundaries and indexes: the first video track, or the
     * first track.
     */
    private FragmentTrack reference;

    /**
     * The decoding time of the earliest sample of the fragment being assembled, in microseconds.
     */
    private long fragmentStartMicros;

    /**
     * The number of samples waiting for the next fragment.
     */
    private int pendingSamples;

    /**
     * The event messages waiting for the fragment that holds them, in the order they were added.
     */
    private final List<EventMessage> events = new ArrayList<>();

    /**
     * Whether the next sample starts a new fragment, as {@link #startFragment()} asks.
     */
    private boolean cutRequested;

    /**
     * The number of sample bytes waiting for the next fragment.
     */
    private long pendingBytes;

    /**
     * The number of fragments written.
     */
    private int sequence;

    /**
     * The absolute offset of the {@code mehd} fragment duration, or {@code -1}.
     */
    private long mehdOffset = -1;

    /**
     * The movie timescale.
     */
    private long movieTimescale;

    /**
     * The {@code udta} box the tags were encoded to, empty without tags.
     */
    private byte[] userData = new byte[0];

    /**
     * The top-level {@code uuid} box of the XMP packet, written after {@code ftyp}, empty without one.
     */
    private byte[] xmpBox = new byte[0];

    /**
     * The tags of {@link #setTags(MediaTags)}, whose track tags go in the {@code trak} boxes.
     */
    private MediaTags tags = MediaTags.empty();

    /**
     * The {@code timecode} tag written as a timecode track, or {@code null}.
     */
    private String timecodeText;

    /**
     * The timecode track laid out when the first packet arrives, or {@code null} when there is none.
     */
    private Mp4TimecodeTrack timecodeTrack;

    /**
     * Whether the sample of the timecode track was written in a fragment.
     */
    private boolean timecodeWritten;

    /**
     * The chapter track of the tags, or {@code null} when there is none.
     */
    private Mp4ChapterTrack chapterTrack;

    /**
     * Whether the samples of the chapter track were written in a fragment.
     */
    private boolean chaptersWritten;

    /**
     * The offset of the duration of the last chapter sample within the first fragment's {@code moof}, or
     * {@code -1}.
     */
    private int chapterDurationField = -1;

    /**
     * The absolute offset of the first fragment's {@code moof} in the output, or {@code -1} until it is known.
     */
    private long chapterFragmentOffset = -1;

    /**
     * Whether a packet was accepted.
     */
    private boolean started;

    /**
     * Whether the initialization segment was written.
     */
    private boolean initialized;

    /**
     * The spool holding the fragments of a single segment index until {@link #finish()}, or
     * {@code null}.
     */
    private MdatSpool spool;

    /**
     * The fragments spooled for a single segment index: offset in the spool, size, earliest
     * presentation time and duration in the reference track's timescale, start time and duration
     * in microseconds, and whether the fragment starts with a stream access point and is
     * independent (1 or 0), seven values per fragment.
     */
    private long[] spooled = new long[7 * 16];

    /**
     * The number of fragments spooled for a single segment index.
     */
    private int spooledCount;

    /**
     * The layout of a single-index file, known after {@link #finish()}, or {@code null}.
     */
    private IndexLayout layout;

    /**
     * Whether {@link #finish()} or {@link #close()} ran.
     */
    private boolean finished;

    /**
     * Whether a checkpoint keeps the spool, which {@link #finish()} then leaves open.
     */
    private boolean spoolKept;

    /**
     * Constructs a muxer writing a fragmented MP4 to a sink with
     * {@link FragmentedMp4MuxerOptions#defaults()}.
     *
     * @param output the sink, written from its position; not closed by this muxer
     * @throws IOException if the sink position cannot be read
     */
    public FragmentedMp4Muxer(MediaSink output) throws IOException {
        this(output, FragmentedMp4MuxerOptions.defaults());
    }

    /**
     * Constructs a muxer writing a single fragmented file to a sink.
     *
     * @param output the sink, written from its position; not closed by this muxer
     * @param options the configuration
     * @throws IOException if the sink position cannot be read
     */
    public FragmentedMp4Muxer(MediaSink output, FragmentedMp4MuxerOptions options) throws IOException {
        this.output = new CallOutput(output);
        this.segments = null;
        this.options = Objects.requireNonNull(options, "options");
        this.base = this.output.start();
    }

    /**
     * Constructs a muxer writing the initialization segment and every media segment to sinks of
     * their own.
     *
     * @param segments the provider of the segment sinks
     * @param options the configuration; its {@code mfra} setting is ignored
     * @throws IllegalArgumentException if the options ask for a
     * {@linkplain FragmentedMp4MuxerOptions.SegmentIndex#SINGLE single segment index}
     */
    public FragmentedMp4Muxer(SegmentSink segments, FragmentedMp4MuxerOptions options) {
        this.output = new CallOutput(MediaSink.memory());
        this.segments = Objects.requireNonNull(segments, "segments");
        this.options = Objects.requireNonNull(options, "options");
        if (options.segmentIndex() == FragmentedMp4MuxerOptions.SegmentIndex.SINGLE) {
            throw new IllegalArgumentException("a single segment index needs a MediaSink output");
        }
        this.base = 0;
    }

    /**
     * Returns whether fragmented MP4 files can carry a codec.
     *
     * @param codec the codec to look up
     * @return {@code true} for the codecs {@link Mp4Muxer#supports} lists for the
     * {@link Mp4MuxerOptions.Brand#MP4} brand (H.264, HEVC, VVC, VP8, VP9, AV1, MPEG-4 Part 2, MPEG-1 and MPEG-2
     * video, H.263, Motion-JPEG, AAC, Opus, MP3, MP2, ALAC, FLAC, AMR-NB, AMR-WB, AC-3, E-AC-3, the 16-, 24- and
     * 32-bit integer and 32- and 64-bit float PCM formats, {@link Codec#MOV_TEXT}, {@link Codec#WEBVTT},
     * {@link Codec#TTML}, {@link Codec#CEA_608}, {@link Codec#CEA_708} and {@link Codec#DATA})
     */
    public static boolean supports(Codec codec) {
        Objects.requireNonNull(codec, "codec");
        return Mp4Muxer.supports(Mp4MuxerOptions.Brand.MP4, codec);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The sample descriptions are those {@link Mp4Muxer#addTrack} writes with the
     * {@link Mp4MuxerOptions.Brand#MP4} brand, and the
     * packets of a text subtitle track become gapless samples the same way: cues are cut into
     * samples, TTML documents are stored one per sample with empty documents in the gaps. A
     * sample belongs to the fragment it starts in. A PCM track stores
     * each packet as one sample of its frames; the frames follow each other without gaps from the
     * first packet's timestamp.
     *
     * @throws IllegalArgumentException if the id is already used, the codec is not supported, the
     * configuration it needs is missing, a TTML configuration is malformed, a PCM
     * track has no sampling rate or channel layout, an AMR track has more than one channel, or a CMAF file
     * would get a second track
     */
    @Override
    public void addTrack(Track track) throws MediaException.Malformed, MediaException.Unsupported {
        Objects.requireNonNull(track, "track");
        if (started || finished) {
            throw new IllegalStateException("tracks must be declared before the first packet");
        }
        for (var existing : tracks) {
            if (existing.media.track.id() == track.id()) {
                throw new IllegalArgumentException("track id " + track.id() + " is already used");
            }
        }
        if (options.brand() == FragmentedMp4MuxerOptions.Brand.CMAF && !tracks.isEmpty()) {
            throw new IllegalArgumentException("a CMAF track file carries one track");
        }
        var codec = track.codec();
        if (!supports(codec)) {
            throw new IllegalArgumentException("fragmented MP4 muxing of " + codec.displayName() + " is not supported");
        }
        MovieHeaderWriter.validateConfig(track);
        var media = new MuxTrack(track, tracks.size() + 1);
        var added = new FragmentTrack(media, options.brand() == FragmentedMp4MuxerOptions.Brand.CMAF);
        var encryption = options.encryption().orElse(null);
        if (encryption != null) {
            if (random == null) {
                random = new SecureRandom();
            }
            added.encryptor = TrackEncryptor.of(encryption, media, random, false);
        }
        tracks.add(added);
        if (TextSamples.handles(track)) {
            textTracks.add(new TextSamples(track, this::acceptTextSample));
        }
    }

    /**
     * Stores the packets of a track as the encrypted samples they are, protected as described.
     *
     * <p>Each packet of the track is written as it is, with the initialization vector, subsample map and key
     * identifier of its {@link com.github.auties00.smalt.track.PacketSideData#encryption()}; a packet without one
     * is a clear sample. The sample entry of the track becomes {@code encv} or {@code enca} with a {@code sinf}
     * box declaring the protection: the scheme, the default key identifier, the initialization vector size or
     * constant vector and the pattern.
     *
     * @param trackId the identifier of a declared audio or video track
     * @param encryption the protection of the track, as {@link Mp4Demuxer#trackEncryption} reads it
     * @throws IllegalArgumentException if the track was not declared, is not an audio or video track, is encrypted
     * by the options
     * @throws IllegalStateException if a packet was already written
     */
    public void setEncryption(int trackId, TrackEncryption encryption) {
        Objects.requireNonNull(encryption, "encryption");
        if (started || finished) {
            throw new IllegalStateException("the encryption of a track is set before the first packet");
        }
        for (var track : tracks) {
            if (track.media.track.id() == trackId) {
                if (track.encryptor != null && track.encryptor.encrypts()) {
                    throw new IllegalArgumentException("track " + trackId + " is encrypted by the options");
                }
                track.encryptor = TrackEncryptor.storing(encryption, track.media, false);
                return;
            }
        }
        throw new IllegalArgumentException("undeclared track " + trackId);
    }

    /**
     * Makes a track a member of groups of tracks, written as the track group box ({@code trgr}) of its
     * {@code trak}; see {@link TrackGroup}.
     *
     * @param trackId the identifier of a declared track
     * @param groups the groups, in the order their boxes are written; none removes the box
     * @throws IllegalArgumentException if the track was not declared
     * @throws IllegalStateException if a packet was already written
     */
    public void setTrackGroups(int trackId, List<TrackGroup> groups) {
        var copy = List.copyOf(groups);
        if (started || finished) {
            throw new IllegalStateException("the groups of a track are set before the first packet");
        }
        for (var track : tracks) {
            if (track.media.track.id() == trackId) {
                track.media.groups = copy;
                return;
            }
        }
        throw new IllegalArgumentException("undeclared track " + trackId);
    }

    /**
     * Sets the loudness of an audio track, written as the loudness box ({@code ludt}) of its user data; see
     * {@link Loudness}.
     *
     * @param trackId the identifier of a declared track
     * @param loudness the track and album entries; none removes the box
     * @throws IllegalArgumentException if the track was not declared, or more than 63 track or album entries are
     * given
     * @throws IllegalStateException if a packet was already written
     */
    public void setLoudness(int trackId, List<Loudness> loudness) {
        var copy = List.copyOf(loudness);
        Loudness.checkAll(copy);
        if (started || finished) {
            throw new IllegalStateException("the loudness of a track are set before the first packet");
        }
        for (var track : tracks) {
            if (track.media.track.id() == trackId) {
                track.media.loudness = copy;
                return;
            }
        }
        throw new IllegalArgumentException("undeclared track " + trackId);
    }

    /**
     * Adds a protection system specific header box ({@code pssh}) to the movie box, before those of
     * {@link FragmentedMp4MuxerOptions#encryption()}.
     *
     * @param system the header, as {@link Mp4Demuxer#protectionSystems()} reads it
     * @throws IllegalStateException if a packet was already written
     */
    public void addProtectionSystem(ProtectionSystem system) {
        Objects.requireNonNull(system, "system");
        if (started || finished) {
            throw new IllegalStateException("protection systems are added before the first packet");
        }
        protectionSystems.add(system);
    }

    /**
     * Adds an event message, written as a version 1 {@code emsg} box (ISO/IEC 23009-1 clause 5.10.3.3) before the
     * {@code moof} of a fragment, as CMAF carries events in-band (ISO/IEC 23000-19 clause 7.4.5): the first fragment
     * written after this call whose media is presented past the event's presentation time, or else the last
     * fragment. An event whose time has passed goes into the next fragment, as an event signaled late; one added
     * ahead of time waits for the fragment it falls in. With a {@link SegmentSink} the box opens the fragment's
     * media segment, after its {@code styp} and per-fragment {@code sidx}, whose reference covers it; with a
     * single segment index it opens the fragment's subsegment. The presentation time of the event counts on the
     * media timeline of the tracks, where the first packets start (see the timing of this class); events added
     * after the last packet go into the last fragment, and none are written by a muxer that writes no fragment.
     *
     * @param event the event message, its scheme, value, presentation time and message data
     * @throws IllegalStateException if the muxer is finished
     */
    public void addEventMessage(EventMessage event) {
        Objects.requireNonNull(event, "event");
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        events.add(event);
    }

    /**
     * Ends the fragment being assembled at the next sample: the next packet written starts a new fragment (with a
     * {@link SegmentSink}, a new media segment) whatever the fragment duration, as at a DASH period boundary or an
     * ad insertion point. For a text subtitle track the new fragment starts with the next sample its cues produce,
     * which may begin before the packet that produced it. Make the next packet of a video track a key frame for the
     * fragment to be independent. Without a fragment being assembled, the next packet starts one anyway.
     *
     * @throws IllegalStateException if the muxer is finished
     */
    public void startFragment() {
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        cutRequested = true;
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code true}
     */
    @Override
    public boolean supportsTags() {
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The tags become a {@code udta} box at the end of the initialization segment's
     * {@code moov}: an iTunes {@code ilst} with cover art in {@code covr}, the {@code loci} boxes and the keyed
     * metadata of {@link Mp4Muxer#setTags(MediaTags)}, and a Nero {@code chpl} box for the chapters. The
     * {@linkplain MediaTags#xmp() XMP packet} goes in a top-level {@code uuid} box (XMP Specification Part 3) between
     * the {@code ftyp} and the {@code moov} of the initialization segment. The iTunes integer atoms ({@code tmpo},
     * {@code rtng}, {@code stik} and the others {@link Mp4Muxer#setTags(MediaTags)} lists) take decimal values. The
     * track tags go in the {@code trak} boxes and the enabled flags of their {@code tkhd}, as {@code Mp4Muxer} writes
     * them.
     *
     * <p>The chapters are also written as a QuickTime chapter track, as {@link Mp4Muxer#setTags(MediaTags)}
     * describes, declared after the declared tracks with an empty sample table: its samples, one per chapter, are
     * in the first fragment, whose {@code tfdt} for the track is the start of the first chapter. A last chapter
     * without an end lasts until the end of the movie: a seekable output gets that duration when
     * {@link #finish()} knows it (bounding a declared end too), a streaming one or a {@link SegmentSink} output
     * a duration of zero, which {@link Mp4Demuxer} reads as an end it does not know.
     *
     * <p>A {@code timecode} tag becomes a QuickTime timecode track as {@link Mp4Muxer#setTags(MediaTags)}
     * describes, declared after the declared tracks (and after the chapter track) and referenced by every video
     * track: its one sample, the
     * frame number of the address, is in the first fragment and lasts that fragment's duration on the reference
     * track. The address is counted at the rate of the first video track that declares one, known when the
     * first packet arrives. A {@link FragmentedMp4MuxerOptions.Brand#CMAF CMAF} track file carries one track,
     * so there the tag stays a free-form iTunes item and the chapters are only in the {@code chpl} box.
     *
     * @throws IllegalArgumentException if the {@code timecode} tag of a file that is not a CMAF track file is not
     * a time address, or not one the tracks declared so far can count: it is invalid at the nominal rate of the first
     * video track's frame rate, or there is no such rate and it is not a drop-frame address
     * @throws MediaException.Unsupported if the value of an iTunes integer atom is not an integer
     * the atom holds, or a value of the {@code loci} key is not ISO 6709 coordinates
     * @throws MediaException.CapacityExceeded if a chapter lasts longer than a 32-bit sample duration in
     * milliseconds holds
     */
    @Override
    public void setTags(MediaTags tags) throws MediaException.Unsupported, MediaException.CapacityExceeded {
        Objects.requireNonNull(tags, "tags");
        if (started || initialized || finished) {
            throw new IllegalStateException("tags must be set before the first packet");
        }
        var chapters = options.brand() == FragmentedMp4MuxerOptions.Brand.CMAF ? null
                : tags.chapters().isEmpty() ? null : Mp4ChapterTrack.of(tags.chapters(), -1);
        var timecode = options.brand() == FragmentedMp4MuxerOptions.Brand.CMAF ? null
                : tags.get(Mp4Muxer.TIMECODE_TAG).map(String::strip).orElse(null);
        if (timecode != null) {
            Mp4Muxer.checkTimecode(timecode, !tracks.isEmpty(), timecodeRate());
        }
        var userData = MuxerTags.mp4UserData(timecode == null ? tags
                : tags.toBuilder().remove(Mp4Muxer.TIMECODE_TAG).build(), false);
        for (var track : tags.tracks()) {
            // the track boxes are written with the initialization segment, but their values are checked now
            Mp4TrackMetadata.userData(track);
        }
        this.userData = userData;
        this.xmpBox = MuxerTags.mp4Xmp(tags);
        this.timecodeText = timecode;
        this.chapterTrack = chapters;
        this.tags = tags;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Timestamps may be {@link Packet#NO_TIMESTAMP}: a missing presentation timestamp equals
     * the decoding timestamp, a missing decoding timestamp follows the previous packet, and a
     * track whose first packet has a presentation timestamp only is treated as
     * presentation-timed throughout.
     *
     * @throws IllegalArgumentException if the track was not declared, its decoding timestamps
     * decrease, a timestamp overflows the media timescale, the packet of a TTML track starts before zero or before
     * the previous one ends, or the packet is the first one and the {@code timecode} tag is not a
     * valid address at the nominal rate of the first video track, or there is no video track with a
     * frame rate and the address is not a drop-frame one
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the packet of a PCM track does not hold a whole positive number of
     * frames, the encryption the packet carries names another scheme than the track's or has subsamples that do
     * not cover it, or, under {@link FragmentedMp4MuxerOptions#encryption()}, a NAL unit length of an H.264 or HEVC
     * packet runs past the packet
     * @throws MediaException.Unsupported if the packet changes the codec configuration, which the
     * initialization segment fixes, or, under {@link FragmentedMp4MuxerOptions#encryption()}, the
     * packet needs more subsamples than the 255 bytes of its auxiliary information describe (more
     * than about 40 slices, VP9 frames or AV1 tiles)
     * @throws MediaException.CapacityExceeded if a fragment the packet completes is too large for its
     * per-fragment segment index reference
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public void writePacket(Packet packet)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.CapacityExceeded,
                   InterruptedException {
        output.begin();
        try {
            put(packet);
        } finally {
            output.end();
        }
    }

    private void put(Packet packet)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.CapacityExceeded {
        Objects.requireNonNull(packet, "packet");
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        for (var text : textTracks) {
            if (text.trackId() == packet.trackId()) {
                for (var candidate : tracks) {
                    if (candidate.media.track.id() == packet.trackId()) {
                        ConfigChanges.reject(packet, candidate.media.config, "fragmented MP4");
                    }
                }
                text.offer(packet);
                return;
            }
        }
        accept(packet, null);
    }

    /**
     * Adds one sample of a text subtitle track, as {@link TextSamples} produces it.
     *
     * @param trackId the track identifier
     * @param data the sample, a new array
     * @param time the sample time
     * @param duration the sample duration
     * @param subsamples the sub-sample sizes of the sample, or {@code null} for none
     */
    private void acceptTextSample(int trackId, byte[] data, long time, long duration, int[] subsamples)
            throws IOException, MediaException.Malformed, MediaException.CapacityExceeded {
        try {
            accept(new Packet(trackId, data, time, time, duration, true), subsamples);
        } catch (MediaException.Unsupported exception) {
            throw new AssertionError("a text sample changes no configuration and is never encrypted", exception);
        }
    }

    /**
     * Adds a packet, or a text sample, to the fragment being assembled, cutting the fragment
     * first when the packet starts a new one.
     *
     * @param packet the packet of a declared track
     * @param subsamples the sub-sample sizes of the packet's sample, or {@code null} for none
     */
    private void accept(Packet packet, int[] subsamples)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.CapacityExceeded {
        FragmentTrack track = null;
        for (var candidate : tracks) {
            if (candidate.media.track.id() == packet.trackId()) {
                track = candidate;
            }
        }
        if (track == null) {
            throw new IllegalArgumentException("packet for undeclared track " + packet.trackId());
        }
        ConfigChanges.reject(packet, track.media.config, "fragmented MP4");
        if (track.media.codec() == Codec.CEA_608 || track.media.codec() == Codec.CEA_708) {
            packet = packet.withData(Mp4Muxer.captionSample(track.media, packet));
        }
        if (!started) {
            layOutTimecode();
            started = true;
            for (var candidate : tracks) {
                if (candidate.video && reference == null) {
                    reference = candidate;
                }
            }
            if (reference == null) {
                reference = tracks.getFirst();
            }
        }
        var sample = track.toSample(packet);
        sample.subsamples = subsamples;
        if (track.encryptor != null) {
            var encrypted = new TrackEncryptor.Encrypted();
            if (track.encryptor.encrypts()) {
                var time = packet.dts() != Packet.NO_TIMESTAMP ? packet.dts() : packet.pts();
                sample.data = track.encryptor.encrypt(sample.data, 0, sample.data.length,
                        time != Packet.NO_TIMESTAMP ? track.media.track.timeBase().toMicros(time)
                                : track.media.toMicros(sample.dts), encrypted);
            } else {
                track.encryptor.store(sample.data.length, packet.sideData().encryption().orElse(null), encrypted);
            }
            sample.encryption = encrypted;
        }
        var micros = track.media.toMicros(sample.dts);
        if (pendingSamples > 0 && (cutRequested || shouldCut(track, sample, micros))) {
            flush(track, sample.pts, false);
        }
        cutRequested = false;
        track.pending.add(sample);
        if (pendingSamples == 0 || micros < fragmentStartMicros) {
            fragmentStartMicros = micros;
        }
        pendingSamples++;
        pendingBytes += sample.data.length;
    }

    /**
     * Returns whether a sample starts a new fragment.
     *
     * @param track the sample's track
     * @param sample the sample about to be added
     * @param micros its decoding time in microseconds
     * @return {@code true} when the fragment reached its duration (at a reference key frame, when
     * fragments are aligned), or the sample would take it past its size limit
     */
    private boolean shouldCut(FragmentTrack track, Sample sample, long micros) {
        if (pendingBytes + sample.data.length > MAX_FRAGMENT_BYTES) {
            return true;
        }
        if (!initialized) {
            for (var other : tracks) {
                if (other.delayOpen(other == track ? sample : null)) {
                    return false;
                }
            }
        }
        var longEnough = micros - fragmentStartMicros >= options.fragmentMicros();
        if (options.keyframeAligned() && reference.video) {
            return longEnough && track == reference && sample.key;
        }
        return longEnough;
    }

    /**
     * {@inheritDoc}
     *
     * <p>A muxer without packets writes the initialization segment only (and, with a single
     * segment index, a {@code sidx} without references).
     *
     * @throws IllegalArgumentException if no packet was written and the {@code timecode} tag is not a
     * valid address at the nominal rate of the first video track, or there is no video track with a
     * frame rate and the address is not a drop-frame one
     * @throws IllegalStateException if the muxer is already finished, or a VP9 or AV1 track has no
     * configuration and no key frame it can be derived from
     * @throws IOException if writing the sink fails
     * @throws MediaException.CapacityExceeded if a fragment is too large for a segment index reference
     * (more than {@code 2^31 - 1} bytes, or more than {@code 2^32 - 1} ticks of the reference
     * track), or a single segment index of more than 65535 fragments cannot group them under
     * references that each fit those limits
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public void finish()
            throws IOException, MediaException.Malformed, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                   InterruptedException {
        output.<MediaException.Malformed, MediaException.LimitExceeded, MediaException.CapacityExceeded>finish(
                this::complete, undoFinish());
        if (!spoolKept) {
            releaseSpool();
        }
    }

    /**
     * Records the state of the muxer between two of its calls, for a package whose finish is taken back: what its
     * packets and its finish change, its output's position and its spool, which a finish then leaves open until the
     * checkpoint is released.
     *
     * @return the checkpoint
     */
    private MuxerCheckpoints.Checkpoint checkpoint(boolean hold) throws IOException, InterruptedException {
        var fields = undoFinish();
        var position = hold ? output.hold() : output.checkpoint();
        spoolKept = true;
        return new MuxerCheckpoints.Checkpoint() {
            @Override
            public void restore() {
                fields.run();
                position.run();
                spoolKept = false;
            }

            @Override
            public boolean kept() {
                return output.finishing();
            }

            @Override
            public void release() {
                spoolKept = false;
                if (finished) {
                    releaseSpool();
                }
            }
        };
    }

    /**
     * Saves the state that {@link #complete()} changes.
     *
     * @return puts the muxer back to its state at the time of this call
     */
    private Runnable undoFinish() {
        var random = this.random;
        var reference = this.reference;
        var fragmentStartMicros = this.fragmentStartMicros;
        var pendingSamples = this.pendingSamples;
        var events = List.copyOf(this.events);
        var cutRequested = this.cutRequested;
        var pendingBytes = this.pendingBytes;
        var sequence = this.sequence;
        var mehdOffset = this.mehdOffset;
        var movieTimescale = this.movieTimescale;
        var timecodeTrack = this.timecodeTrack;
        var timecodeWritten = this.timecodeWritten;
        var chapterTrack = this.chapterTrack;
        var chaptersWritten = this.chaptersWritten;
        var chapterDurationField = this.chapterDurationField;
        var chapterFragmentOffset = this.chapterFragmentOffset;
        var started = this.started;
        var initialized = this.initialized;
        var spool = this.spool;
        var spoolUndo = spool == null ? null : spool.undo();
        var spooled = this.spooled;
        var spooledCount = this.spooledCount;
        var layout = this.layout;
        var finished = this.finished;
        var undone = new ArrayList<Runnable>();
        for (var text : textTracks) {
            undone.add(text.undo());
        }
        for (var track : tracks) {
            undone.add(track.undo());
        }
        return () -> {
            if (segments instanceof TakenBackSegments sink) {
                sink.takenBack();
            }
            this.random = random;
            this.reference = reference;
            this.fragmentStartMicros = fragmentStartMicros;
            this.pendingSamples = pendingSamples;
            this.events.clear();
            this.events.addAll(events);
            this.cutRequested = cutRequested;
            this.pendingBytes = pendingBytes;
            this.sequence = sequence;
            this.mehdOffset = mehdOffset;
            this.movieTimescale = movieTimescale;
            this.timecodeTrack = timecodeTrack;
            this.timecodeWritten = timecodeWritten;
            this.chapterTrack = chapterTrack;
            this.chaptersWritten = chaptersWritten;
            this.chapterDurationField = chapterDurationField;
            this.chapterFragmentOffset = chapterFragmentOffset;
            this.started = started;
            this.initialized = initialized;
            if (this.spool != spool) {
                this.spool.close();
            }
            this.spool = spool;
            if (spoolUndo != null) {
                spoolUndo.run();
            }
            // spooling a fragment only appends, so what follows the saved count was zero before
            Arrays.fill(spooled, 7 * spooledCount, spooled.length, 0);
            this.spooled = spooled;
            this.spooledCount = spooledCount;
            this.layout = layout;
            this.finished = finished;
            undone.forEach(Runnable::run);
        };
    }

    private void complete()
            throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded {
        if (finished) {
            throw new IllegalStateException("the muxer is already finished");
        }
        if (!started) {
            layOutTimecode();
        }
        for (var text : textTracks) {
            text.finish();
        }
        finished = true;
        if (pendingSamples > 0) {
            flush(null, Packet.NO_TIMESTAMP, true);
        }
        if (!initialized) {
            writeInit();
        }
        if (segments != null) {
            return;
        }
        if (options.segmentIndex() == FragmentedMp4MuxerOptions.SegmentIndex.SINGLE) {
            writeSingleIndex();
        }
        if (options.randomAccessIndex()) {
            writeRandomAccessIndex();
        }
        if (output.isSeekable()) {
            var end = output.position();
            patchDurations();
            output.position(end);
        }
    }

    /**
     * Marks the muxer finished without writing the samples still waiting for a fragment; the
     * output is not closed.
     */
    @Override
    public void close() {
        finished = true;
        output.close();
        releaseSpool();
    }

    private void releaseSpool() {
        if (spool != null) {
            try {
                spool.close();
            } finally {
                spool = null;
            }
        }
    }

    /**
     * Returns the layout of a file indexed by a single segment index.
     *
     * @return the layout, present once {@link #finish()} has written a file with
     * {@link FragmentedMp4MuxerOptions.SegmentIndex#SINGLE}, empty otherwise
     */
    public Optional<IndexLayout> indexLayout() {
        return Optional.ofNullable(layout);
    }

    /**
     * Lays out the timecode track of the {@code timecode} tag, counted at the frame rate of the first video
     * track that declares one.
     *
     * @throws IllegalArgumentException if the address is not valid at that rate, or there is no such track and
     * the address is not a drop-frame one
     */
    private void layOutTimecode() {
        if (timecodeText == null || tracks.isEmpty() || timecodeTrack != null) {
            return;
        }
        timecodeTrack = Mp4TimecodeTrack.of(timecodeText, timecodeRate());
    }

    /**
     * {@return the frame rate a {@code timecode} tag counts at, of the first declared video track that has one, or
     * {@code null}}
     */
    private Rational timecodeRate() {
        for (var track : tracks) {
            if (track.media.track instanceof VideoTrack video && video.frameRate().isPresent()) {
                return video.frameRate().get();
            }
        }
        return null;
    }

    /**
     * {@return the identifier of the chapter track, after the declared tracks}
     */
    private int chapterId() {
        return tracks.size() + 1;
    }

    /**
     * {@return the identifier of the timecode track, after the declared tracks and the chapter track}
     */
    private int timecodeId() {
        return chapterTrack != null ? tracks.size() + 2 : tracks.size() + 1;
    }

    /**
     * Writes the samples waiting for a fragment as one fragment.
     *
     * @param trigger the track of the sample that caused the cut, or {@code null}
     * @param nextPts the media presentation time of that sample, or {@link Packet#NO_TIMESTAMP}
     * @param last whether this is the final fragment, which takes every waiting sample
     */
    private void flush(FragmentTrack trigger, long nextPts, boolean last)
            throws IOException, MediaException.CapacityExceeded {
        var runs = new ArrayList<Run>();
        for (var track : tracks) {
            var run = track.takeRun(track == trigger ? nextPts : Packet.NO_TIMESTAMP, last);
            if (run != null) {
                runs.add(run);
            }
        }
        pendingSamples = 0;
        pendingBytes = 0;
        fragmentStartMicros = Long.MAX_VALUE;
        for (var track : tracks) {
            for (var sample : track.pending) {
                pendingSamples++;
                pendingBytes += sample.data.length;
                fragmentStartMicros = Math.min(fragmentStartMicros, track.media.toMicros(sample.dts));
            }
        }
        if (runs.isEmpty()) {
            return;
        }
        if (!initialized) {
            writeInit();
        }
        sequence++;
        writeFragment(runs, last);
    }

    /**
     * Takes the event messages a fragment holds: those whose presentation time comes before the end of its media,
     * or every one waiting for the last fragment.
     *
     * @param runs the runs of the fragment
     * @param last whether this is the final fragment
     * @return the {@code emsg} boxes back to back, empty when the fragment holds none
     */
    private byte[] takeEvents(List<Run> runs, boolean last) {
        if (events.isEmpty()) {
            return new byte[0];
        }
        var end = Long.MIN_VALUE;
        for (var run : runs) {
            for (var sample = 0; sample < run.samples.length; sample++) {
                end = Math.max(end, run.track.media.toMicros(run.track.presentation(run.decode[sample]
                        + run.offsets[sample] + run.durations[sample])));
            }
        }
        var boxes = new ByteArrayOutputStream();
        for (var iterator = events.iterator(); iterator.hasNext(); ) {
            var event = iterator.next();
            if (last || event.presentationMicros() < end) {
                boxes.writeBytes(event.toBox());
                iterator.remove();
            }
        }
        return boxes.toByteArray();
    }

    /**
     * Writes the initialization segment.
     */
    private void writeInit() throws IOException, MediaException.CapacityExceeded {
        initialized = true;
        if (tracks.isEmpty()) {
            chapterTrack = null;
        }
        movieTimescale = MOVIE_TIMESCALE;
        var audioOnly = !tracks.isEmpty();
        for (var track : tracks) {
            audioOnly &= !track.video;
        }
        if (audioOnly) {
            movieTimescale = tracks.getFirst().media.timescale;
        }
        var writer = new BoxWriter(4096);
        writer.begin(BoxTypes.FTYP);
        writer.u32(FourCc.of("iso6"));
        writer.u32(0);
        writer.u32(FourCc.of("iso6"));
        if (options.brand() == FragmentedMp4MuxerOptions.Brand.CMAF) {
            writer.u32(FourCc.of("cmfc"));
        }
        if (options.segmentIndex() == FragmentedMp4MuxerOptions.SegmentIndex.SINGLE) {
            writer.u32(FourCc.of("dash"));
        }
        writer.u32(BoxTypes.ISOM);
        writer.u32(BoxTypes.MP41);
        writer.end();
        writer.bytes(xmpBox);
        writer.begin(BoxTypes.MOOV);
        var chapterId = chapterId();
        var timecodeId = timecodeId();
        MovieHeaderWriter.writeMovieHeader(writer, movieTimescale, 0, timecodeTrack != null ? timecodeId + 1 : timecodeId);
        var patchable = segments == null && output.isSeekable();
        var kinds = new ArrayList<TrackKind>();
        var described = new ArrayList<TrackTags>();
        for (var track : tracks) {
            kinds.add(track.media.kind());
            described.add(tags.track(track.media.track.id()).orElse(null));
        }
        var enabled = Mp4TrackMetadata.enabled(kinds, described);
        var media = false;
        for (var kind : kinds) {
            media |= kind == TrackKind.AUDIO || kind == TrackKind.VIDEO;
        }
        for (var index = 0; index < tracks.size(); index++) {
            var track = tracks.get(index);
            var kind = kinds.get(index);
            var chapters = chapterTrack != null && (kind == TrackKind.AUDIO || kind == TrackKind.VIDEO
                    || !media && index == 0);
            writeTrack(writer, track, patchable, chapters ? chapterId : -1,
                    timecodeTrack != null && track.video ? timecodeId : -1, enabled[index], described.get(index));
        }
        if (chapterTrack != null) {
            writer.bytes(chapterTrack.fragmentedTrak(chapterId));
        }
        if (timecodeTrack != null) {
            writer.bytes(timecodeTrack.fragmentedTrak(timecodeId));
        }
        writer.begin(BoxTypes.MVEX);
        if (patchable) {
            writer.beginFull(BoxTypes.MEHD, 1, 0);
            mehdOffset = writer.size();
            writer.u64(0);
            writer.end();
        }
        for (var track : tracks) {
            writer.beginFull(BoxTypes.TREX, 0, 0);
            writer.u32(track.media.number);
            writer.u32(1);
            writer.u32(0);
            writer.u32(0);
            writer.u32(0);
            writer.end();
        }
        if (chapterTrack != null) {
            writer.beginFull(BoxTypes.TREX, 0, 0);
            writer.u32(chapterId);
            writer.u32(1);
            writer.u32(0);
            writer.u32(0);
            writer.u32(0);
            writer.end();
        }
        if (timecodeTrack != null) {
            writer.beginFull(BoxTypes.TREX, 0, 0);
            writer.u32(timecodeId);
            writer.u32(1);
            writer.u32(0);
            writer.u32(0);
            writer.u32(0);
            writer.end();
        }
        writer.end();
        var encryptors = new ArrayList<TrackEncryptor>();
        for (var track : tracks) {
            if (track.encryptor != null) {
                encryptors.add(track.encryptor);
            }
        }
        TrackEncryptor.writeProtectionSystems(writer, options.encryption().orElse(null), encryptors,
                protectionSystems, false);
        writer.bytes(userData);
        writer.end();
        if (segments == null) {
            var start = output.position();
            if (mehdOffset >= 0) {
                mehdOffset += start;
            }
            for (var track : tracks) {
                if (track.elstOffset >= 0) {
                    track.elstOffset += start;
                }
            }
            output.write(writer.buffer(), 0, writer.size());
        } else {
            var segment = new Segment(Segment.Kind.INIT, 0, 0, 0, true, writer.size());
            var buffer = writer.buffer();
            var size = writer.size();
            output.step(() -> {
                try (var sink = segments.open(segment)) {
                    sink.write(ByteBuffer.wrap(buffer, 0, size));
                    sink.finish();
                }
            });
        }
    }

    /**
     * Serializes the {@code trak} box of a track, with empty sample tables.
     *
     * @param writer the destination of the box
     * @param track the track the box describes
     * @param patchable whether the edit list duration is patched by {@link #finish()}
     * @param chapterId the identifier of the chapter track the track references, or {@code -1}
     * @param timecodeId the identifier of the timecode track the track references, or {@code -1}
     * @param enabled whether the track is enabled
     * @param described the tags of the track, or {@code null}
     */
    private void writeTrack(BoxWriter writer, FragmentTrack track, boolean patchable, int chapterId, int timecodeId,
                            boolean enabled, TrackTags described) throws MediaException.CapacityExceeded {
        var media = track.media;
        writer.begin(BoxTypes.TRAK);
        MovieHeaderWriter.writeTrackHeader(writer, media, 0, enabled);
        if (chapterId > 0 || timecodeId > 0) {
            writer.begin(BoxTypes.TREF);
            if (chapterId > 0) {
                writer.bytes(Mp4ChapterTrack.chapReference(chapterId));
            }
            if (timecodeId > 0) {
                writer.bytes(Mp4TimecodeTrack.reference(timecodeId));
            }
            writer.end();
        }
        TrackGroup.writeAll(writer, media.groups);
        var mediaTime = track.mediaTime();
        // the pictures behind the end of a track that has one are hidden by an edit alone
        var ends = patchable && media.kind() == TrackKind.VIDEO && PlayedLength.end(media.track) > 0;
        if (mediaTime > 0 || ends) {
            writer.begin(BoxTypes.EDTS);
            writer.beginFull(BoxTypes.ELST, 1, 0);
            writer.u32(1);
            if (patchable) {
                track.elstOffset = writer.size();
            }
            writer.u64(0);
            writer.u64(mediaTime);
            writer.u32(0x00010000);
            writer.end();
            writer.end();
        }
        MovieHeaderWriter.writeMedia(writer, media, 0, table -> writeEmptySampleTable(table, media, track.encryptor));
        Mp4Muxer.writeUserData(writer, described, media.loudness);
        writer.end();
    }

    /**
     * Writes an {@code stbl} box with the sample description of a track and empty tables, as
     * the samples of a fragmented file live in its fragments.
     *
     * @param writer the destination
     * @param media the track
     * @param encryptor the encryptor of the track's samples, or {@code null} for a clear track
     */
    private static void writeEmptySampleTable(BoxWriter writer, MuxTrack media, TrackEncryptor encryptor) {
        writer.begin(BoxTypes.STBL);
        writer.beginFull(BoxTypes.STSD, 0, 0);
        writer.u32(1);
        if (encryptor != null) {
            var entry = new BoxWriter(512);
            SampleEntryWriter.write(entry, new Mp4Muxer.TrackPlan(media));
            writer.bytes(encryptor.protectEntry(entry.toByteArray(), media.kind() == TrackKind.VIDEO));
        } else {
            SampleEntryWriter.write(writer, new Mp4Muxer.TrackPlan(media));
        }
        writer.end();
        for (var table : new int[]{BoxTypes.STTS, BoxTypes.STSC, BoxTypes.STCO}) {
            writer.beginFull(table, 0, 0);
            writer.u32(0);
            writer.end();
        }
        writer.beginFull(BoxTypes.STSZ, 0, 0);
        writer.u32(0);
        writer.u32(0);
        writer.end();
        writer.end();
    }

    /**
     * Puts the producer reference time box of a fragment before its event message boxes, when the options ask for
     * one: the time of their clock, and the earliest presentation time of the reference track's samples.
     *
     * @param messages the event message boxes of the fragment
     * @param indexRun the samples of the reference track in the fragment
     * @return the boxes that precede the {@code moof}
     */
    private byte[] withProducerReference(byte[] messages, Run indexRun) {
        var clock = options.producerReferenceClock().orElse(null);
        if (clock == null) {
            return messages;
        }
        var earliest = Long.MAX_VALUE;
        for (var sample = 0; sample < indexRun.samples.length; sample++) {
            earliest = Math.min(earliest, indexRun.track.presentation(indexRun.decode[sample] + indexRun.offsets[sample]));
        }
        var writer = new BoxWriter(32 + messages.length);
        new ProducerReferenceTime(indexRun.track.media.number, ProducerReferenceTime.ntpTimestamp(clock.instant()),
                Math.max(0, earliest), ProducerReferenceTime.WRITTEN).write(writer);
        writer.bytes(messages);
        return writer.toByteArray();
    }

    /**
     * Writes one fragment: the optional {@code styp} and {@code sidx}, the producer reference time box and the
     * {@code emsg} boxes of the events it holds, the {@code moof} and the {@code mdat}.
     *
     * @param runs the samples of each track in the fragment, in declaration order
     * @param finalFragment whether this is the final fragment, which takes every event still waiting
     */
    private void writeFragment(List<Run> runs, boolean finalFragment)
            throws IOException, MediaException.CapacityExceeded {
        var moof = new BoxWriter(1024);
        moof.begin(BoxTypes.MOOF);
        moof.beginFull(BoxTypes.MFHD, 0, 0);
        moof.u32(sequence);
        moof.end();
        var dataOffsetFields = new int[runs.size()];
        for (var index = 0; index < runs.size(); index++) {
            var run = runs.get(index);
            moof.begin(BoxTypes.TRAF);
            moof.beginFull(BoxTypes.TFHD, 0, TFHD_DEFAULT_BASE_IS_MOOF);
            moof.u32(run.track.media.number);
            moof.end();
            moof.beginFull(BoxTypes.TFDT, 1, 0);
            moof.u64(run.decode[0]);
            moof.end();
            writeSubsamples(moof, run);
            var composition = false;
            var negative = false;
            for (var offset : run.offsets) {
                composition |= offset != 0;
                negative |= offset < 0;
            }
            moof.beginFull(BoxTypes.TRUN, negative ? 1 : 0, TRUN_FLAGS | (composition ? TRUN_COMPOSITION : 0));
            moof.u32(run.samples.length);
            dataOffsetFields[index] = moof.size();
            moof.u32(0);
            for (var sample = 0; sample < run.samples.length; sample++) {
                moof.u32(run.durations[sample]);
                moof.u32(run.samples[sample].data.length);
                moof.u32(run.samples[sample].key ? SYNC_SAMPLE_FLAGS : NON_SYNC_SAMPLE_FLAGS);
                if (composition) {
                    moof.u32(run.offsets[sample] & 0xFFFFFFFFL);
                }
            }
            moof.end();
            if (run.track.encryptor != null) {
                var encrypted = new TrackEncryptor.Encrypted[run.samples.length];
                for (var sample = 0; sample < run.samples.length; sample++) {
                    encrypted[sample] = run.samples[sample].encryption;
                }
                run.track.encryptor.writeSampleEncryption(moof, encrypted);
            }
            moof.end();
        }
        var indexRun = runs.getFirst();
        for (var run : runs) {
            if (run.track == reference) {
                indexRun = run;
            }
        }
        var indexDuration = 0L;
        for (var duration : indexRun.durations) {
            indexDuration += duration;
        }
        var chapterData = chapterTrack != null && !chaptersWritten ? chapterTrack.data() : null;
        var chapterOffsetField = -1;
        if (chapterData != null) {
            chaptersWritten = true;
            moof.begin(BoxTypes.TRAF);
            moof.beginFull(BoxTypes.TFHD, 0, TFHD_DEFAULT_BASE_IS_MOOF);
            moof.u32(chapterId());
            moof.end();
            moof.beginFull(BoxTypes.TFDT, 1, 0);
            moof.u64(chapterTrack.startUnits());
            moof.end();
            var count = chapterTrack.sampleCount();
            moof.beginFull(BoxTypes.TRUN, 0, TRUN_FLAGS);
            moof.u32(count);
            chapterOffsetField = moof.size();
            moof.u32(0);
            for (var index = 0; index < count; index++) {
                var last = index == count - 1;
                if (last) {
                    chapterDurationField = moof.size();
                }
                moof.u32(last && chapterTrack.openEnded() ? 0 : chapterTrack.sampleDuration(index));
                moof.u32(chapterTrack.sampleSize(index));
                moof.u32(SYNC_SAMPLE_FLAGS);
            }
            moof.end();
            moof.end();
        }
        var timecodeSample = timecodeTrack != null && !timecodeWritten ? timecodeTrack.sample() : null;
        var timecodeOffsetField = -1;
        if (timecodeSample != null) {
            timecodeWritten = true;
            moof.begin(BoxTypes.TRAF);
            moof.beginFull(BoxTypes.TFHD, 0, TFHD_DEFAULT_BASE_IS_MOOF);
            moof.u32(timecodeId());
            moof.end();
            moof.beginFull(BoxTypes.TFDT, 1, 0);
            moof.u64(0);
            moof.end();
            moof.beginFull(BoxTypes.TRUN, 0, TRUN_FLAGS);
            moof.u32(1);
            timecodeOffsetField = moof.size();
            moof.u32(0);
            moof.u32(timecodeTrack.fragmentSampleDuration(indexDuration, indexRun.track.media.timescale));
            moof.u32(timecodeSample.length);
            moof.u32(SYNC_SAMPLE_FLAGS);
            moof.end();
            moof.end();
        }
        var encryption = options.encryption().orElse(null);
        if (encryption != null && encryption.keyRotation().isPresent()) {
            var keys = new ArrayList<CommonEncryption.Key>();
            for (var run : runs) {
                for (var sample : run.samples) {
                    if (sample.encryption != null && sample.encryption.key != null && !keys.contains(sample.encryption.key)) {
                        keys.add(sample.encryption.key);
                    }
                }
            }
            TrackEncryptor.writeFragmentProtectionSystems(moof, encryption, keys);
        }
        moof.end();
        var extra = trailingSamples(chapterData, timecodeSample);

        var dataSize = extra != null ? (long) extra.length : 0L;
        for (var run : runs) {
            dataSize += run.bytes;
        }
        var mdatHeader = 8 + dataSize > 0xFFFFFFFFL ? 16 : 8;
        var position = (long) moof.size() + mdatHeader;
        for (var index = 0; index < runs.size(); index++) {
            moof.patch32(dataOffsetFields[index], position);
            position += runs.get(index).bytes;
        }
        if (chapterOffsetField >= 0) {
            moof.patch32(chapterOffsetField, position);
            position += chapterData.length;
        }
        if (timecodeOffsetField >= 0) {
            moof.patch32(timecodeOffsetField, position);
        }
        var messages = withProducerReference(takeEvents(runs, finalFragment), indexRun);
        var prefix = new BoxWriter(128);
        if (segments != null) {
            prefix.begin(BoxTypes.STYP);
            if (options.brand() == FragmentedMp4MuxerOptions.Brand.CMAF) {
                prefix.u32(FourCc.of("cmfs"));
                prefix.u32(0);
                prefix.u32(FourCc.of("cmfs"));
                prefix.u32(FourCc.of("cmff"));
            } else {
                prefix.u32(FourCc.of("msdh"));
                prefix.u32(0);
            }
            prefix.u32(FourCc.of("msdh"));
            if (options.segmentIndex() == FragmentedMp4MuxerOptions.SegmentIndex.PER_FRAGMENT) {
                prefix.u32(FourCc.of("msix"));
            }
            prefix.end();
        }
        if (options.segmentIndex() == FragmentedMp4MuxerOptions.SegmentIndex.PER_FRAGMENT) {
            var earliest = Long.MAX_VALUE;
            var duration = 0L;
            for (var sample = 0; sample < indexRun.samples.length; sample++) {
                earliest = Math.min(earliest, indexRun.track.presentation(indexRun.decode[sample] + indexRun.offsets[sample]));
                duration += indexRun.durations[sample];
            }
            prefix.beginFull(BoxTypes.SIDX, 1, 0);
            prefix.u32(indexRun.track.media.number);
            prefix.u32(indexRun.track.media.timescale);
            prefix.u64(earliest);
            prefix.u64(0);
            prefix.u16(0);
            prefix.u16(1);
            var referenced = messages.length + moof.size() + mdatHeader + dataSize;
            if (referenced > MAX_REFERENCED_SIZE || duration > 0xFFFFFFFFL) {
                throw new MediaException.CapacityExceeded("fragment " + sequence + " is too large for a segment index");
            }
            prefix.u32(referenced);
            prefix.u32(duration);
            prefix.u32(indexRun.samples[0].key ? 0x90000000L : 0);
            prefix.end();
        }
        var mdat = new BoxWriter(16);
        if (mdatHeader == 16) {
            mdat.u32(1);
            mdat.u32(BoxTypes.MDAT);
            mdat.u64(16 + dataSize);
        } else {
            mdat.u32(8 + dataSize);
            mdat.u32(BoxTypes.MDAT);
        }
        var independent = true;
        var start = Long.MAX_VALUE;
        // the earliest composition time before the edit list cuts it at zero: the priming of a first fragment
        // starts before its presentation, so the fragment is presented for that much less than it lasts
        var earliest = Long.MAX_VALUE;
        for (var trafIndex = 0; trafIndex < runs.size(); trafIndex++) {
            var run = runs.get(trafIndex);
            independent &= !run.track.video || run.samples[0].key;
            for (var sample = 0; sample < run.samples.length; sample++) {
                var composition = run.decode[sample] + run.offsets[sample];
                start = Math.min(start, run.track.media.toMicros(run.track.presentation(composition)));
                earliest = Math.min(earliest, run.track.media.toMicros(composition - run.track.mediaTime()));
            }
        }
        var presentedMicros = Math.max(0, indexRun.track.media.toMicros(indexDuration) - Math.max(0, start - earliest));
        if (options.segmentIndex() == FragmentedMp4MuxerOptions.SegmentIndex.SINGLE) {
            spoolFragment(runs, indexRun, messages, moof, mdat, extra, start,
                    indexRun.track.media.toMicros(indexDuration), independent);
            return;
        }
        if (segments != null) {
            var size = (long) prefix.size() + messages.length + moof.size() + mdat.size() + dataSize;
            var segment = new Segment(Segment.Kind.MEDIA, sequence, start, presentedMicros, independent, size);
            output.step(() -> {
                try (var sink = segments.open(segment)) {
                    sink.write(ByteBuffer.wrap(prefix.buffer(), 0, prefix.size()));
                    if (messages.length > 0) {
                        sink.write(ByteBuffer.wrap(messages));
                    }
                    sink.write(ByteBuffer.wrap(moof.buffer(), 0, moof.size()));
                    sink.write(ByteBuffer.wrap(mdat.buffer(), 0, mdat.size()));
                    for (var run : runs) {
                        for (var sample : run.samples) {
                            sink.write(ByteBuffer.wrap(sample.data));
                        }
                    }
                    if (extra != null) {
                        sink.write(ByteBuffer.wrap(extra));
                    }
                    sink.finish();
                }
            });
            return;
        }
        output.write(prefix.buffer(), 0, prefix.size());
        if (messages.length > 0) {
            output.write(messages);
        }
        var moofOffset = output.position() - base;
        for (var trafIndex = 0; trafIndex < runs.size(); trafIndex++) {
            var run = runs.get(trafIndex);
            if (run.samples[0].key || !run.track.video) {
                run.track.addRandomAccess(run.track.presentation(run.decode[0] + run.offsets[0]), moofOffset, trafIndex + 1);
            }
        }
        if (chapterOffsetField >= 0) {
            chapterFragmentOffset = output.position();
        }
        output.write(moof.buffer(), 0, moof.size());
        output.write(mdat.buffer(), 0, mdat.size());
        for (var run : runs) {
            for (var sample : run.samples) {
                output.write(sample.data);
            }
        }
        if (extra != null) {
            output.write(extra);
        }
    }

    /**
     * Joins the samples a fragment holds after the runs' samples.
     *
     * @param chapters the samples of the chapter track, or {@code null}
     * @param timecode the sample of the timecode track, or {@code null}
     * @return the samples back to back, chapters first, or {@code null} when there are none
     */
    private static byte[] trailingSamples(byte[] chapters, byte[] timecode) {
        if (chapters == null || timecode == null) {
            return chapters != null ? chapters : timecode;
        }
        var joined = Arrays.copyOf(chapters, chapters.length + timecode.length);
        System.arraycopy(timecode, 0, joined, chapters.length, timecode.length);
        return joined;
    }

    /**
     * Writes the {@code subs} box of a run whose samples include some divided into sub-samples.
     *
     * @param moof the destination, inside the run's {@code traf}
     * @param run the samples of one track in the fragment
     */
    private static void writeSubsamples(BoxWriter moof, Run run) {
        var count = 0;
        for (var sample : run.samples) {
            if (sample.subsamples != null) {
                count++;
            }
        }
        if (count == 0) {
            return;
        }
        var samples = new int[count];
        var sizes = new int[count][];
        var entry = 0;
        for (var index = 0; index < run.samples.length; index++) {
            if (run.samples[index].subsamples != null) {
                samples[entry] = index;
                sizes[entry++] = run.samples[index].subsamples;
            }
        }
        TtmlEntries.writeSubsampleBox(moof, samples, sizes, count);
    }

    /**
     * Appends a fragment to the spool of a single segment index and records its reference.
     *
     * @param runs the runs of the fragment
     * @param indexRun the run of the reference track
     * @param messages the {@code emsg} boxes that open the fragment, possibly none
     * @param moof the serialized {@code moof}
     * @param mdat the serialized {@code mdat} header
     * @param extra the samples of the chapter and timecode tracks the fragment holds after the runs' samples, or
     * {@code null}
     * @param startMicros the earliest presentation time of the fragment, in microseconds
     * @param durationMicros the duration of the fragment on the reference track, in microseconds
     * @param independent whether the fragment starts with a key frame of every video track
     */
    private void spoolFragment(List<Run> runs, Run indexRun, byte[] messages, BoxWriter moof, BoxWriter mdat,
                               byte[] extra, long startMicros, long durationMicros, boolean independent)
            throws IOException {
        if (spool == null) {
            spool = new MdatSpool(options.temporaryDirectory().orElse(null));
        }
        var offset = spool.size();
        for (var trafIndex = 0; trafIndex < runs.size(); trafIndex++) {
            var run = runs.get(trafIndex);
            if (run.samples[0].key || !run.track.video) {
                run.track.addRandomAccess(run.track.presentation(run.decode[0] + run.offsets[0]),
                        offset + messages.length, trafIndex + 1);
            }
        }
        spool.write(messages, 0, messages.length);
        spool.write(moof.buffer(), 0, moof.size());
        spool.write(mdat.buffer(), 0, mdat.size());
        for (var run : runs) {
            for (var sample : run.samples) {
                spool.write(sample.data, 0, sample.data.length);
            }
        }
        if (extra != null) {
            spool.write(extra, 0, extra.length);
        }
        var earliest = Long.MAX_VALUE;
        var duration = 0L;
        for (var sample = 0; sample < indexRun.samples.length; sample++) {
            earliest = Math.min(earliest, indexRun.track.presentation(indexRun.decode[sample] + indexRun.offsets[sample]));
            duration += indexRun.durations[sample];
        }
        if (7 * spooledCount + 7 > spooled.length) {
            spooled = Arrays.copyOf(spooled, spooled.length * 2);
        }
        var at = 7 * spooledCount++;
        spooled[at] = offset;
        spooled[at + 1] = spool.size() - offset;
        spooled[at + 2] = earliest;
        spooled[at + 3] = duration;
        spooled[at + 4] = startMicros;
        spooled[at + 5] = durationMicros;
        spooled[at + 6] = (indexRun.samples[0].key ? 2 : 0) | (independent ? 1 : 0);
    }

    /**
     * Writes the single segment index after the initialization segment, then the spooled
     * fragments, and records the layout.
     *
     * <p>Up to {@value #MAX_INDEX_REFERENCES} fragments are referenced by one {@code sidx}. Beyond
     * that, the index is hierarchical (ISO/IEC 14496-12 clause 8.16.3): consecutive fragments are
     * grouped under {@code sidx} boxes placed right before them, each group small enough for its
     * size to fit the 31-bit {@code referenced_size} and its duration the 32-bit
     * {@code subsegment_duration} of a reference, and the top {@code sidx} references the groups
     * with {@code reference_type} 1, adding levels until it needs at most
     * {@value #MAX_INDEX_REFERENCES} references. A reference to a group declares that it starts
     * with a stream access point only when every fragment of the group does.
     *
     * @throws IOException if writing the sink fails
     * @throws MediaException.CapacityExceeded if one fragment is larger than {@code 2^31 - 1} bytes or
     * lasts more than {@code 2^32 - 1} ticks of the reference track's timescale, or the fragments
     * are so long that groups of them cannot reduce the references to
     * {@value #MAX_INDEX_REFERENCES}
     */
    private void writeSingleIndex() throws IOException, MediaException.CapacityExceeded {
        var initializationSize = output.position() - base;
        var leaves = new IndexLevel(spooledCount, false);
        for (var index = 0; index < spooledCount; index++) {
            var at = 7 * index;
            if (spooled[at + 1] > MAX_REFERENCED_SIZE || spooled[at + 3] > 0xFFFFFFFFL) {
                throw new MediaException.CapacityExceeded("fragment " + (index + 1)
                        + " is too large for a segment index");
            }
            leaves.sizes[index] = spooled[at + 1];
            leaves.durations[index] = spooled[at + 3];
            leaves.earliest[index] = spooled[at + 2];
            leaves.sap[index] = (spooled[at + 6] & 2) != 0;
        }
        var levels = IndexLevel.tree(leaves);
        var top = levels.size() - 1;
        var root = indexBox(levels.get(top), 0, levels.get(top).count, top > 0, spooledCount == 0 ? 0 : spooled[2]);
        output.write(root.buffer(), 0, root.size());
        var leafOffsets = new long[spooledCount];
        var written = new long[]{initializationSize + root.size()};
        for (var node = 0; node < levels.get(top).count; node++) {
            writeIndexNode(levels, top, node, leafOffsets, written);
        }
        if (chapterDurationField >= 0 && spooledCount > 0) {
            chapterFragmentOffset = base + leafOffsets[0];
        }
        var subsegments = new ArrayList<Subsegment>(spooledCount);
        var spoolOffsets = new long[spooledCount];
        for (var index = 0; index < spooledCount; index++) {
            var at = 7 * index;
            spoolOffsets[index] = spooled[at];
            subsegments.add(new Subsegment(leafOffsets[index], spooled[at + 1], spooled[at + 4], spooled[at + 5],
                    (spooled[at + 6] & 1) != 0));
        }
        for (var track : tracks) {
            for (var index = 0; index < track.randomAccessCount; index++) {
                // the moof of a fragment follows the event messages that open it
                var offset = track.randomAccess[3 * index + 1];
                var leaf = Arrays.binarySearch(spoolOffsets, offset);
                if (leaf < 0) {
                    leaf = -leaf - 2;
                }
                track.randomAccess[3 * index + 1] = leafOffsets[leaf] + offset - spoolOffsets[leaf];
            }
        }
        layout = new IndexLayout(initializationSize, initializationSize, root.size(), subsegments);
    }

    /**
     * Writes one node of a segment index tree: a fragment copied from the spool, or the
     * {@code sidx} of a group followed by the nodes it references.
     *
     * @param levels the levels of the tree, fragments first
     * @param level the level of the node
     * @param node the index of the node in its level
     * @param leafOffsets receives the offset of each fragment from the first byte the muxer wrote
     * @param written the offset of the next byte from the first byte the muxer wrote, in its only
     * element
     */
    private void writeIndexNode(List<IndexLevel> levels, int level, int node, long[] leafOffsets, long[] written)
            throws IOException {
        if (level == 0) {
            leafOffsets[node] = written[0];
            output.copy(spool, spooled[7 * node], spooled[7 * node + 1]);
            written[0] += spooled[7 * node + 1];
            return;
        }
        var group = levels.get(level);
        var first = group.firstChild[node];
        var box = indexBox(levels.get(level - 1), first, group.childCount[node], level > 1, group.earliest[node]);
        output.write(box.buffer(), 0, box.size());
        written[0] += box.size();
        for (var child = first; child < first + group.childCount[node]; child++) {
            writeIndexNode(levels, level - 1, child, leafOffsets, written);
        }
    }

    /**
     * Serializes a version 1 {@code sidx} whose references are consecutive nodes of one level.
     *
     * @param level the level of the referenced nodes
     * @param first the index of the first referenced node
     * @param count the number of references, at most {@value #MAX_INDEX_REFERENCES}
     * @param indexes whether the references are to {@code sidx} boxes ({@code reference_type} 1)
     * @param earliest the earliest presentation time of the referenced material, in the reference
     * track's timescale
     * @return the box
     */
    private BoxWriter indexBox(IndexLevel level, int first, int count, boolean indexes, long earliest) {
        var writer = new BoxWriter(IndexLevel.boxSize(count));
        writer.beginFull(BoxTypes.SIDX, 1, 0);
        writer.u32(reference == null ? 1 : reference.media.number);
        writer.u32(reference == null ? MOVIE_TIMESCALE : reference.media.timescale);
        writer.u64(earliest);
        writer.u64(0);
        writer.u16(0);
        writer.u16(count);
        for (var node = first; node < first + count; node++) {
            writer.u32((indexes ? 0x80000000L : 0) | level.sizes[node]);
            writer.u32(level.durations[node]);
            writer.u32(level.sap[node] ? 0x90000000L : 0);
        }
        writer.end();
        return writer;
    }

    /**
     * Holds one level of a segment index tree: the fragments, or the groups of nodes of the level
     * below that one {@code sidx} each references.
     */
    static final class IndexLevel {
        /**
         * The number of nodes.
         */
        final int count;

        /**
         * The size of each node in bytes, its {@code sidx} included for a group.
         */
        final long[] sizes;

        /**
         * The duration of each node in the reference track's timescale.
         */
        final long[] durations;

        /**
         * The earliest presentation time of each node in the reference track's timescale.
         */
        final long[] earliest;

        /**
         * Whether each node starts with a stream access point.
         */
        final boolean[] sap;

        /**
         * The index of the first node of the level below in each group, or {@code null} for the
         * fragments.
         */
        final int[] firstChild;

        /**
         * The number of nodes of the level below in each group, or {@code null} for the fragments.
         */
        final int[] childCount;

        /**
         * Constructs a level.
         *
         * @param count the number of nodes
         * @param groups whether the nodes are groups rather than fragments
         */
        IndexLevel(int count, boolean groups) {
            this.count = count;
            this.sizes = new long[count];
            this.durations = new long[count];
            this.earliest = new long[count];
            this.sap = new boolean[count];
            this.firstChild = groups ? new int[count] : null;
            this.childCount = groups ? new int[count] : null;
        }

        /**
         * Returns the size of a version 1 {@code sidx} box.
         *
         * @param references the number of references
         * @return the size in bytes
         */
        static int boxSize(int references) {
            return 40 + 12 * references;
        }

        /**
         * Builds the levels of a segment index tree over the fragments: the fragments, then
         * levels of {@linkplain #group() groups} until the top level has at most
         * {@value #MAX_INDEX_REFERENCES} nodes.
         *
         * @param leaves the level of the fragments
         * @return the levels, fragments first
         * @throws MediaException.CapacityExceeded if a node is too large to fit in a group alone, or a
         * level cannot be grouped into fewer nodes
         */
        static List<IndexLevel> tree(IndexLevel leaves) throws MediaException.CapacityExceeded {
            var levels = new ArrayList<IndexLevel>();
            levels.add(leaves);
            while (levels.getLast().count > MAX_INDEX_REFERENCES) {
                var groups = levels.getLast().group();
                if (groups.count == levels.getLast().count) {
                    throw new MediaException.CapacityExceeded("the " + leaves.count
                            + " fragments are too long to be grouped under segment index references");
                }
                levels.add(groups);
            }
            return levels;
        }

        /**
         * Groups the nodes of this level, in order and greedily, into the fewest groups that one
         * reference each can describe: at most {@value #MAX_INDEX_REFERENCES} nodes, a total size,
         * the group's {@code sidx} included, of at most {@code 2^31 - 1} bytes, and a total
         * duration of at most {@code 2^32 - 1} ticks. A group starts with a stream access point
         * when each of its nodes does, the meaning of {@code starts_with_SAP} in a reference to a
         * {@code sidx} (ISO/IEC 14496-12 clause 8.16.3.3).
         *
         * @return the level of the groups
         * @throws MediaException.CapacityExceeded if a node is too large to fit in a group alone
         */
        IndexLevel group() throws MediaException.CapacityExceeded {
            var firsts = new int[count];
            var counts = new int[count];
            var groups = 0;
            var node = 0;
            while (node < count) {
                var size = 0L;
                var duration = 0L;
                var members = 0;
                while (node + members < count && members < MAX_INDEX_REFERENCES
                        && boxSize(members + 1) + size + sizes[node + members] <= MAX_REFERENCED_SIZE
                        && duration + durations[node + members] <= 0xFFFFFFFFL) {
                    size += sizes[node + members];
                    duration += durations[node + members];
                    members++;
                }
                if (members == 0) {
                    throw new MediaException.CapacityExceeded("a segment index group cannot hold node " + node);
                }
                firsts[groups] = node;
                counts[groups] = members;
                groups++;
                node += members;
            }
            var result = new IndexLevel(groups, true);
            for (var group = 0; group < groups; group++) {
                var first = firsts[group];
                result.firstChild[group] = first;
                result.childCount[group] = counts[group];
                result.earliest[group] = earliest[first];
                var size = (long) boxSize(counts[group]);
                var duration = 0L;
                var startsWithSap = true;
                for (var member = first; member < first + counts[group]; member++) {
                    size += sizes[member];
                    duration += durations[member];
                    startsWithSap &= sap[member];
                }
                result.sap[group] = startsWithSap;
                result.sizes[group] = size;
                result.durations[group] = duration;
            }
            return result;
        }
    }

    /**
     * Writes the {@code mfra} box: one {@code tfra} per track listing the fragments that start
     * with a sync sample, then the {@code mfro}.
     */
    private void writeRandomAccessIndex() throws IOException {
        var writer = new BoxWriter(256);
        writer.begin(BoxTypes.MFRA);
        for (var track : tracks) {
            writer.beginFull(FourCc.of("tfra"), 1, 0);
            writer.u32(track.media.number);
            writer.u32(0);
            writer.u32(track.randomAccessCount);
            for (var index = 0; index < track.randomAccessCount; index++) {
                writer.u64(track.randomAccess[3 * index]);
                writer.u64(track.randomAccess[3 * index + 1]);
                writer.u8((int) Math.min(track.randomAccess[3 * index + 2], 0xFF));
                writer.u8(1);
                writer.u8(1);
            }
            writer.end();
        }
        writer.beginFull(FourCc.of("mfro"), 0, 0);
        writer.u32(0);
        writer.end();
        writer.end();
        writer.patch32(writer.size() - 4, writer.size());
        output.write(writer.buffer(), 0, writer.size());
    }

    /**
     * Fills in the {@code mehd} fragment duration and the edit list durations of a seekable
     * single-file output.
     */
    private void patchDurations() throws IOException {
        var longest = 0L;
        var longestMicros = 0L;
        for (var track : tracks) {
            var media = track.media;
            var presented = Math.max(track.presentationEnd - track.mediaTime(), 0);
            var declared = PlayedLength.end(media.track);
            var whole = declared <= 0
                    || media.toMedia(declared) + media.toMedia(PlayedLength.rounding(media.track)) >= presented;
            if (!whole) {
                presented = media.toMedia(declared);
            }
            var movie = whole ? Mp4Muxer.TrackPlan.covering(presented, media.timescale, movieTimescale)
                    : Mp4Track.rescale(presented, media.timescale, movieTimescale);
            longest = Math.max(longest, movie);
            longestMicros = Math.max(longestMicros, media.toMicros(presented));
            if (track.elstOffset >= 0) {
                var field = new BoxWriter(8);
                field.u64(movie);
                output.position(track.elstOffset);
                output.write(field.buffer(), 0, field.size());
            }
        }
        if (mehdOffset >= 0) {
            var field = new BoxWriter(8);
            field.u64(longest);
            output.position(mehdOffset);
            output.write(field.buffer(), 0, field.size());
        }
        if (chapterFragmentOffset >= 0 && chapterDurationField >= 0) {
            var field = new BoxWriter(4);
            field.u32(chapterTrack.lastDuration(longestMicros));
            output.position(chapterFragmentOffset + chapterDurationField);
            output.write(field.buffer(), 0, field.size());
        }
    }

    /**
     * Holds one sample waiting for a fragment, with its timing in media timescale units before
     * the track's decode-time mapping.
     */
    private static final class Sample {
        /**
         * The sample bytes, held by reference, or encrypted into a new array.
         */
        byte[] data;

        /**
         * The encryption of the sample, or {@code null} for a sample of a clear track.
         */
        TrackEncryptor.Encrypted encryption;

        /**
         * The sub-sample sizes, or {@code null} for a sample without sub-samples.
         */
        int[] subsamples;

        /**
         * The presentation time.
         */
        final long pts;

        /**
         * The decoding time; for a presentation-timed track, the presentation time until the
         * fragment's decoding times are derived.
         */
        final long dts;

        /**
         * The duration the packet declared, or {@code 0}.
         */
        final long declared;

        /**
         * Whether the sample is a sync sample.
         */
        final boolean key;

        /**
         * The gap to the next decoding time of the track, or {@code -1} until it is known.
         */
        long duration = -1;

        /**
         * Constructs a sample.
         *
         * @param data the bytes
         * @param pts the presentation time
         * @param dts the decoding time
         * @param declared the declared duration
         * @param key whether it is a sync sample
         */
        Sample(byte[] data, long pts, long dts, long declared, boolean key) {
            this.data = data;
            this.pts = pts;
            this.dts = dts;
            this.declared = declared;
            this.key = key;
        }
    }

    /**
     * Holds the samples of one track in one fragment, with their final timing.
     */
    private static final class Run {
        /**
         * The track.
         */
        final FragmentTrack track;

        /**
         * The samples, in decoding order.
         */
        final Sample[] samples;

        /**
         * The media decoding time of each sample.
         */
        final long[] decode;

        /**
         * The duration of each sample.
         */
        final long[] durations;

        /**
         * The composition offset of each sample.
         */
        final int[] offsets;

        /**
         * The number of sample bytes.
         */
        final long bytes;

        /**
         * Constructs a run.
         *
         * @param track the track the samples belong to
         * @param samples the samples of the run, in decoding order
         * @param decode the decoding times
         * @param durations the duration of each sample, in media time-base units
         * @param offsets the composition offsets
         */
        Run(FragmentTrack track, Sample[] samples, long[] decode, long[] durations, int[] offsets) {
            this.track = track;
            this.samples = samples;
            this.decode = decode;
            this.durations = durations;
            this.offsets = offsets;
            var total = 0L;
            for (var sample : samples) {
                total += sample.data.length;
            }
            this.bytes = total;
        }
    }

    /**
     * Holds the timing state of one output track.
     *
     * <p>Decoding times in the file are the packets' decoding times moved so that the first one
     * is {@link #start}: the first decoding time, or zero when it is negative. With positive
     * composition offsets the composition times are then the presentation times moved the same
     * way, and an edit whose media time is {@link #mediaTime()} maps them back; with negative
     * offsets (CMAF video) the offsets are measured from the first sample's, so the composition
     * times equal the presentation times and no edit is needed.
     */
    private static final class FragmentTrack {
        /**
         * The track description, timescale and configuration.
         */
        final MuxTrack media;

        /**
         * Whether the track is video.
         */
        final boolean video;

        /**
         * Whether composition offsets are measured from the first sample's, so they may be
         * negative, instead of signaling the first offset with an edit list.
         */
        final boolean negativeOffsets;

        /**
         * The samples waiting for a fragment, in decoding order.
         */
        final List<Sample> pending = new ArrayList<>();

        /**
         * The encryptor of the track's samples, or {@code null} for a clear track.
         */
        TrackEncryptor encryptor;

        /**
         * Whether the packets carry presentation timestamps only.
         */
        boolean ptsOnly;

        /**
         * Whether a packet was seen.
         */
        boolean seen;

        /**
         * Whether the timing origin is fixed.
         */
        boolean mapped;

        /**
         * The first decoding time, before mapping.
         */
        long firstDecode;

        /**
         * The first presentation time, before mapping.
         */
        long firstPresentation;

        /**
         * The mapped decoding time of the first sample.
         */
        long start;

        /**
         * The reorder delay subtracted from the sorted presentation times of a
         * presentation-timed track to derive its decoding times.
         */
        long reorderDelay;

        /**
         * The decoding time of the previous packet, before mapping.
         */
        long lastDts;

        /**
         * The presentation time of the previous packet, before mapping.
         */
        long lastPts;

        /**
         * The duration of the last sample.
         */
        long lastDuration;

        /**
         * The declared duration of the previous packet.
         */
        long lastDeclared;

        /**
         * The latest composition time plus duration of a written sample.
         */
        long presentationEnd;

        /**
         * The composition time of the sample presented last, or {@link Long#MIN_VALUE} before the first fragment.
         */
        private long latest = Long.MIN_VALUE;

        /**
         * The absolute offset of the edit list duration, or {@code -1}.
         */
        long elstOffset = -1;

        /**
         * The random access entries: presentation time, {@code moof} offset and {@code traf}
         * number, three longs per entry.
         */
        long[] randomAccess = new long[48];

        /**
         * The number of random access entries.
         */
        int randomAccessCount;

        /**
         * Constructs the state of a track.
         *
         * @param media the track description
         * @param negativeOffsets whether video composition offsets are measured from the first
         * sample's
         */
        FragmentTrack(MuxTrack media, boolean negativeOffsets) {
            this.media = media;
            this.video = media.kind() == TrackKind.VIDEO;
            this.negativeOffsets = negativeOffsets && video;
        }

        /**
         * Fixes the timing origin from the first decoding and presentation times.
         *
         * @param decode the first decoding time
         * @param presentation the first presentation time
         */
        private void map(long decode, long presentation) {
            mapped = true;
            firstDecode = decode;
            firstPresentation = presentation;
            start = Math.max(negativeOffsets ? presentation : decode, 0);
        }

        /**
         * Returns the media time of the edit that maps composition times to presentation times.
         *
         * <p>For audio this also covers the priming ({@link AudioTrack#skipSamples()} plus the
         * Opus pre-skip); when the packets already start at a negative time that accounts for
         * the priming, as the Ogg demuxer's Opus packets do, the larger of the two is used, so
         * the priming is not counted twice.
         *
         * @return the media time, non-negative; zero when the track needs no edit
         */
        long mediaTime() {
            if (!mapped) {
                if (!seen) {
                    return video ? 0 : media.priming();
                }
                var first = pending.isEmpty() ? null : pending.getFirst();
                if (video && ptsOnly && first == null) {
                    // its first picture caused the cut and waits for the next fragment, which tells the delay
                    return 0;
                }
                if (ptsOnly && first != null) {
                    // the header comes before the first fragment of this track: its pictures are decoded before they
                    // are shown by as much as they are reordered, which those that came so far tell
                    var delay = reordering();
                    if (first.pts >= delay) {
                        // no edit is needed, and the first fragment tells the delay exactly
                        return 0;
                    }
                    reorderDelay = delay;
                    map(first.pts - delay, first.pts);
                } else {
                    map(first == null ? lastDts : first.dts, first == null ? lastPts : first.pts);
                }
            }
            if (negativeOffsets) {
                return 0;
            }
            var lead = start - firstDecode;
            return video ? lead : Math.max(media.priming(), lead);
        }

        /**
         * {@return whether the header has to wait for more pictures of this track: it has no decoding times, begins so early
         * that the header may need an edit for the delay of its pictures, and too few came to tell that delay}
         *
         * @param next the sample of this track about to be added, or {@code null} when it is one of another track
         */
        boolean delayOpen(Sample next) {
            if (!video || !ptsOnly || !seen || mapped || pending.size() > MAX_REORDERED
                    || next != null && next.key && !pending.isEmpty()) {
                return false;
            }
            var first = pending.isEmpty() ? lastPts : pending.getFirst().pts;
            return media.toMicros(first) < EARLY_MICROS;
        }

        /**
         * {@return how much later than its turn in decoding order a picture of the samples waiting is shown at most}
         */
        private long reordering() {
            var shown = pending.stream().mapToLong(sample -> sample.pts).sorted().toArray();
            var delay = 0L;
            for (var index = 0; index < shown.length; index++) {
                delay = Math.max(delay, shown[index] - pending.get(index).pts);
            }
            return delay;
        }

        /**
         * Converts a mapped composition time to a presentation time.
         *
         * @param composition the composition time
         * @return the presentation time, non-negative
         */
        long presentation(long composition) {
            return Math.max(0, composition - mediaTime());
        }

        /**
         * Converts a packet into a sample, completing the duration of the previous sample.
         *
         * @param packet the packet of the track
         * @return the sample
         * @throws IllegalArgumentException if the decoding timestamps decrease or overflow
         * @throws MediaException.Malformed if a packet of a PCM track does not hold whole frames
         */
        Sample toSample(Packet packet) throws MediaException.Malformed {
            var pcm = media.pcmFrameBytes > 0;
            if (!seen) {
                ptsOnly = !pcm && packet.dts() == Packet.NO_TIMESTAMP && packet.pts() != Packet.NO_TIMESTAMP;
            }
            long declared;
            if (pcm) {
                if (packet.size() == 0 || packet.size() % media.pcmFrameBytes != 0) {
                    throw new MediaException.Malformed("a packet of PCM track " + media.track.id() + " holds "
                            + packet.size() + " bytes, not a whole number of " + media.pcmFrameBytes + "-byte frames");
                }
                declared = packet.size() / media.pcmFrameBytes;
            } else {
                declared = packet.duration() > 0 ? media.toMedia(packet.duration()) : 0;
            }
            var step = lastDeclared > 0 ? lastDeclared : Math.max(lastDuration, 0);
            long dts;
            long pts;
            if (pcm) {
                if (seen) {
                    dts = lastDts + lastDeclared;
                } else {
                    var first = packet.dts() != Packet.NO_TIMESTAMP ? packet.dts() : packet.pts();
                    dts = first == Packet.NO_TIMESTAMP ? 0 : media.toMedia(first);
                }
                pts = dts;
                if (!pending.isEmpty()) {
                    pending.getLast().duration = dts - pending.getLast().dts;
                }
            } else if (ptsOnly) {
                pts = packet.pts() != Packet.NO_TIMESTAMP ? media.toMedia(packet.pts()) : lastPts + step;
                dts = pts;
            } else {
                dts = packet.dts() != Packet.NO_TIMESTAMP ? media.toMedia(packet.dts())
                        : seen ? lastDts + step : 0;
                pts = packet.pts() != Packet.NO_TIMESTAMP ? media.toMedia(packet.pts()) : dts;
                if (seen && dts < lastDts) {
                    throw new IllegalArgumentException("decoding timestamps of track " + media.track.id() + " decrease: "
                            + lastDts + " then " + dts);
                }
                if (!pending.isEmpty()) {
                    pending.getLast().duration = dts - pending.getLast().dts;
                }
            }
            if (seen) {
                lastDuration = ptsOnly ? Math.abs(pts - lastPts) : dts - lastDts;
            }
            if (!seen && media.firstBytes == null) {
                media.firstBytes = Arrays.copyOf(packet.data(),
                        Math.min(packet.size(), MuxTrack.firstBytesLength(media.track.codec())));
            }
            if (packet.keyframe()) {
                media.deriveConfig(packet.data(), 0, packet.size());
            }
            seen = true;
            lastDts = dts;
            lastPts = pts;
            lastDeclared = declared;
            return new Sample(packet.data(), pts, dts, declared, !video || packet.keyframe());
        }

        /**
         * Takes the samples that go into the next fragment and fixes their timing.
         *
         * @param nextPts the presentation time of the track's next sample, or
         * {@link Packet#NO_TIMESTAMP}
         * @param last whether this is the final fragment
         * @return the run, or {@code null} when no sample is ready
         */
        Run takeRun(long nextPts, boolean last) {
            if (pending.isEmpty()) {
                return null;
            }
            int count;
            long[] decode;
            long[] durations;
            if (ptsOnly) {
                count = pending.size();
                decode = new long[count];
                for (var index = 0; index < count; index++) {
                    decode[index] = pending.get(index).pts;
                }
                Arrays.sort(decode);
                durations = new long[count];
                for (var index = 0; index + 1 < count; index++) {
                    durations[index] = decode[index + 1] - decode[index];
                }
                durations[count - 1] = stepAfter(nextPts, decode[count - 1], count > 1 ? durations[count - 2] : 0);
                if (!mapped) {
                    for (var index = 0; index < count; index++) {
                        reorderDelay = Math.max(reorderDelay, decode[index] - pending.get(index).pts);
                    }
                }
                for (var index = 0; index < count; index++) {
                    decode[index] -= reorderDelay;
                }
            } else {
                count = last ? pending.size() : 0;
                if (!last) {
                    while (count < pending.size() && pending.get(count).duration >= 0) {
                        count++;
                    }
                }
                if (count == 0) {
                    return null;
                }
                decode = new long[count];
                durations = new long[count];
                for (var index = 0; index < count; index++) {
                    var sample = pending.get(index);
                    decode[index] = sample.dts;
                    durations[index] = sample.duration >= 0 ? sample.duration
                            : finalDuration(sample, index > 0 ? durations[index - 1] : lastDuration);
                }
            }
            var samples = pending.subList(0, count).toArray(new Sample[0]);
            pending.subList(0, count).clear();
            if (!mapped) {
                map(decode[0], samples[0].pts);
            }
            var originOffset = negativeOffsets ? firstPresentation - firstDecode : 0;
            var offsets = new int[count];
            for (var index = 0; index < count; index++) {
                var offset = samples[index].pts - decode[index] - originOffset;
                offsets[index] = (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, offset));
                decode[index] = Math.max(0, decode[index] - firstDecode + start);
                var shown = decode[index] + offsets[index];
                if (shown >= latest) {
                    // the step to the next sample decoded takes in a pause between pictures presented before this one
                    latest = shown;
                    presentationEnd = shown + (samples[index].declared > 0 ? samples[index].declared
                            : Math.min(durations[index], durations[count - 1] > 0 ? durations[count - 1] : Long.MAX_VALUE));
                }
            }
            lastDuration = durations[count - 1];
            return new Run(this, samples, decode, durations, offsets);
        }

        /**
         * Returns the duration of the last sample of a fragment of a track without decoding times: the step to the
         * earliest presentation time after it. In a track that reorders pictures the next sample may be a key frame
         * that pictures presented before it follow, so its time does not tell that step; the picture presented last
         * then lasts what its packet declares, or else the previous step.
         *
         * @param nextPts the presentation time of the track's next sample, or {@link Packet#NO_TIMESTAMP}
         * @param lastTime the latest presentation time of the fragment
         * @param previous the duration of the previous sample, or {@code 0}
         * @return the duration
         */
        private long stepAfter(long nextPts, long lastTime, long previous) {
            var shown = pending.getLast();
            var reorders = reorderDelay > 0;
            for (var sample : pending) {
                if (sample.pts == lastTime) {
                    reorders |= sample != pending.getLast();
                    shown = sample;
                }
            }
            if (nextPts == Packet.NO_TIMESTAMP || nextPts <= lastTime) {
                return finalDuration(shown, previous);
            }
            var step = nextPts - lastTime;
            var own = reorders ? finalDuration(shown, previous) : 0;
            return own > 0 ? Math.min(step, own) : step;
        }

        /**
         * Returns the duration of a sample whose successor is unknown.
         *
         * @param sample the last sample of the track
         * @param previous the duration of the previous sample, or {@code 0}
         * @return the declared duration, else the previous duration, else the codec's frame
         * duration, else {@code 0}
         */
        private long finalDuration(Sample sample, long previous) {
            if (sample.declared > 0) {
                return sample.declared;
            }
            if (previous > 0) {
                return previous;
            }
            if (media.track instanceof AudioTrack audio && audio.sampleRate() > 0) {
                var frame = switch (audio.codec()) {
                    case AAC -> 1024;
                    case MP3 -> audio.sampleRate() >= 32000 ? 1152 : 576;
                    default -> 0;
                };
                return Mp4Track.rescale(frame, audio.sampleRate(), media.timescale);
            }
            return 0;
        }

        /**
         * Records the state of the track that a call changes.
         *
         * @return what puts the recorded state back
         */
        Runnable undo() {
            var pending = List.copyOf(this.pending);
            var durations = new long[pending.size()];
            for (var index = 0; index < durations.length; index++) {
                durations[index] = pending.get(index).duration;
            }
            var ptsOnly = this.ptsOnly;
            var seen = this.seen;
            var mapped = this.mapped;
            var firstDecode = this.firstDecode;
            var firstPresentation = this.firstPresentation;
            var start = this.start;
            var reorderDelay = this.reorderDelay;
            var lastDts = this.lastDts;
            var lastPts = this.lastPts;
            var lastDuration = this.lastDuration;
            var lastDeclared = this.lastDeclared;
            var presentationEnd = this.presentationEnd;
            var latest = this.latest;
            var elstOffset = this.elstOffset;
            var randomAccess = this.randomAccess;
            var randomAccessCount = this.randomAccessCount;
            var offsets = new long[randomAccessCount];
            for (var index = 0; index < randomAccessCount; index++) {
                offsets[index] = randomAccess[3 * index + 1];
            }
            var firstBytes = media.firstBytes;
            var encryption = encryptor == null ? null : encryptor.undo();
            return () -> {
                this.pending.clear();
                this.pending.addAll(pending);
                for (var index = 0; index < durations.length; index++) {
                    pending.get(index).duration = durations[index];
                }
                this.ptsOnly = ptsOnly;
                this.seen = seen;
                this.mapped = mapped;
                this.firstDecode = firstDecode;
                this.firstPresentation = firstPresentation;
                this.start = start;
                this.reorderDelay = reorderDelay;
                this.lastDts = lastDts;
                this.lastPts = lastPts;
                this.lastDuration = lastDuration;
                this.lastDeclared = lastDeclared;
                this.presentationEnd = presentationEnd;
                this.latest = latest;
                this.elstOffset = elstOffset;
                // a random access point is only appended, so what follows the saved count was zero before
                Arrays.fill(randomAccess, 3 * randomAccessCount, randomAccess.length, 0);
                for (var index = 0; index < randomAccessCount; index++) {
                    randomAccess[3 * index + 1] = offsets[index];
                }
                this.randomAccess = randomAccess;
                this.randomAccessCount = randomAccessCount;
                media.firstBytes = firstBytes;
                if (encryption != null) {
                    encryption.run();
                }
            };
        }

        /**
         * Records a fragment that starts with a sync sample of this track.
         *
         * @param time the presentation time of the sample in media units
         * @param moofOffset the offset of the fragment's {@code moof} from the start of the file
         * @param trafNumber the one-based index of the track's {@code traf} in the {@code moof}
         */
        void addRandomAccess(long time, long moofOffset, int trafNumber) {
            if (3 * randomAccessCount + 3 > randomAccess.length) {
                randomAccess = Arrays.copyOf(randomAccess, randomAccess.length * 2);
            }
            randomAccess[3 * randomAccessCount] = time;
            randomAccess[3 * randomAccessCount + 1] = moofOffset;
            randomAccess[3 * randomAccessCount + 2] = trafNumber;
            randomAccessCount++;
        }
    }
}
