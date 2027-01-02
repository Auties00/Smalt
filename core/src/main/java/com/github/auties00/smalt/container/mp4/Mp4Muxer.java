package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.container.Chapter;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.ProtectionSystem;
import com.github.auties00.smalt.container.Timecode;
import com.github.auties00.smalt.container.internal.PlayedLength;
import com.github.auties00.smalt.container.internal.ConfigChanges;
import com.github.auties00.smalt.container.internal.MuxerCheckpoints;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.caption.QuickTimeCaptions;
import com.github.auties00.smalt.internal.codec.AudioConfigs;
import com.github.auties00.smalt.internal.io.CallOutput;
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
import com.github.auties00.smalt.track.SampleEncryption;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.track.VideoTrack;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Writes ISO base media files (MP4 and M4A) and QuickTime movies from the packets of the codecs
 * {@link #supports} lists for each {@linkplain Mp4MuxerOptions.Brand brand}.
 *
 * <p>The {@code moov} box is built by {@link #finish()}, so the muxer {@linkplain #supportsLateTracks() takes
 * tracks declared after the first packet}: a late track's chunks are stored from its first packet on and the
 * movie header lists it with the others.
 *
 * <p>Packets are grouped per track into chunks of at most
 * {@link Mp4MuxerOptions#interleaveMicros()} of media (or 8 MiB), and chunks are stored in the
 * order they complete, which interleaves tracks whose packets arrive interleaved. With
 * {@link Mp4MuxerOptions#fastStart()} the media data is spooled until {@link #finish()}, which
 * writes {@code ftyp}, then the {@code moov} with chunk offsets that account for its own size,
 * then the {@code mdat}; otherwise the {@code mdat} is written as packets arrive, its size is
 * patched when the muxer finishes (switching to a 64-bit size when needed), and the {@code moov}
 * follows it. Chunk offsets use {@code co64} when any offset exceeds 32 bits.
 *
 * <p>Each track gets a media timescale equal to the denominator of its time base, so timestamps
 * convert exactly. Sample durations come from the gaps between decoding timestamps (the last from
 * its packet's duration); composition offsets are written only when presentation and decoding
 * timestamps differ, as a version 1 {@code ctts} when an offset is negative; the sync sample table
 * is omitted when every sample is a sync sample. Tracks whose packets carry presentation
 * timestamps only get decoding timestamps derived from them. A PCM track is stored one frame per
 * sample in a timescale of its sampling rate: its frames follow each other without gaps from the
 * first packet's timestamp, and the timestamps of the later packets are not used.
 *
 * <p>The edit list mirrors the timing conventions of {@link Mp4Demuxer}: a track whose first
 * presentation timestamp is positive starts with an empty edit of that length, and an audio track that got no packet is
 * left out when another track has some; a video track whose
 * earliest presentation timestamp is below its first decoding timestamp gets a media time that
 * presents timestamp zero first; an audio track's {@link AudioTrack#skipSamples()} (plus the Opus
 * pre-skip) becomes the media time, so players trim the encoder priming, unless the packets start
 * that far or further before zero (as Ogg Opus packets do), in which case the media time is that
 * lead instead, so the priming is not counted twice; a track duration shorter than the media trims
 * the end; and a subtitle track that ends before the movie gets an edit of its own length, so
 * players do not stretch its last sample to the end of the movie. The track header matrix encodes
 * {@link VideoTrack#orientation()}, a declared color description becomes an {@code nclx}
 * {@code colr} box, followed by an {@code mdcv} box for its
 * {@linkplain com.github.auties00.smalt.image.ColorInfo#masteringDisplay() mastering display} and a
 * {@code clli} box for its
 * {@linkplain com.github.auties00.smalt.image.ColorInfo#contentLightLevel() content light level}
 * when it has them (chromaticities rounded to units of 0.00002, luminances to units of 0.0001
 * candelas per square meter), a declared {@link VideoTrack#sampleAspectRatio() sample aspect ratio} a
 * {@code pasp} box, and a declared {@link VideoTrack#interlacing() scan} a QuickTime {@code fiel} box. An H.264,
 * HEVC or AV1 track with a {@link VideoTrack#dolbyVision() Dolby Vision configuration} gets its configuration box
 * after the codec configuration box ({@code dvcC} up to profile 7, {@code dvvC} for profiles 8 to 10,
 * {@code dvwC} above); one whose base layer is not
 * {@linkplain com.github.auties00.smalt.track.DolbyVision#isBackwardCompatible() backward compatible} is stored
 * in a Dolby Vision sample entry ({@code dva1}, {@code dvh1} or {@code dav1}) instead of the base codec's, so
 * that players that do not understand Dolby Vision do not show its base layer.
 *
 * <p>A packet whose side data carries a
 * {@link com.github.auties00.smalt.track.PacketSideData#newCodecConfig() new codec configuration}
 * that differs from the one in use adds a sample description to its track (or returns to an
 * earlier one with the same configuration), which that packet and the following ones reference
 * through {@code stsc}; the chunk in progress ends there, since a chunk uses one description. The
 * description of a video track takes its picture size from the new configuration's sequence
 * parameter set when it has one, and that of an AAC track its sampling rate and channel count
 * from the new {@code AudioSpecificConfig}. A packet whose side data carries a
 * {@link com.github.auties00.smalt.track.PacketSideData#newTrack() new track description} of another codec adds a
 * description of that codec in the same way (ISO/IEC 14496-12 clause 8.5.2), for a track that switches between
 * H.264, HEVC, VVC, VP8, VP9, AV1, AAC, Opus, FLAC and ALAC.
 *
 * <p>Every audio and video sample entry of an ISO base media file gets a bit rate box ({@code btrt}) measured on
 * the samples. A {@linkplain VideoTrack#crop() crop} is written as a clean aperture box ({@code clap}), and the
 * {@linkplain VideoTrack#stereoVideo() eye views} as Apple's {@code vexu} and {@code hfov} boxes;
 * {@link #setTrackGroups} and {@link #setLoudness} add a track's {@code trgr} box and the {@code ludt} box of its
 * user data.
 *
 * <p>Encryption. {@link Mp4MuxerOptions#encryption()} encrypts the samples of the audio and video tracks as
 * {@link CommonEncryption} describes, the auxiliary information of every sample in the {@code moov}. A track whose
 * packets are already encrypted, as a demuxer that
 * {@linkplain com.github.auties00.smalt.container.DemuxerOptions#keepsEncryption() keeps the encryption} returns
 * them, is stored as it is instead once {@link #setEncryption} gives its protection, as
 * {@link FragmentedMp4Muxer#setEncryption} describes. {@link #addProtectionSystem} adds a {@code pssh} box to the
 * movie box. A PCM track, whose samples are single frames, is not encrypted.
 *
 * <p>Instances are not thread-safe. Output failures raise {@link IOException}; the output
 * sink is written from its position at construction and is never closed by the muxer. A
 * fast-start file is written strictly in order, so any {@link MediaSink} works, a streaming one
 * included; a file without fast start patches its {@code mdat} header at the end and needs a
 * seekable sink.
 *
 * @implNote This implementation relies on {@link Packet} payloads never changing: in fast-start
 * mode it holds the payload arrays of {@link #writePacket(Packet)} by reference until they reach
 * the output (or the temporary file past the in-memory limit), so a packet is copied once, when
 * it is written, instead of into a chunk buffer and then into the spool.
 */
public final class Mp4Muxer implements Muxer {
    static {
        MuxerCheckpoints.register(Mp4Muxer.class,
                (muxer, hold) -> MuxerCheckpoints.of(((Mp4Muxer) muxer).undo(true), ((Mp4Muxer) muxer).output, hold));
    }

    /**
     * The movie timescale of files with a video track.
     */
    private static final int MOVIE_TIMESCALE = 1000;

    /**
     * The largest chunk assembled in memory before it is written.
     */
    private static final int MAX_PENDING_BYTES = 8 << 20;

    /**
     * The largest value a 32-bit box field holds.
     */
    private static final long U32_MAX = 0xFFFFFFFFL;

    /**
     * The codecs a track may switch between when a packet describes it anew: those whose sample entry the codec
     * configuration alone determines.
     */
    private static final Set<Codec> SWITCHABLE = Collections.unmodifiableSet(EnumSet.of(Codec.H264, Codec.HEVC, Codec.VVC,
            Codec.VP8, Codec.VP9, Codec.AV1, Codec.AAC, Codec.OPUS, Codec.FLAC, Codec.ALAC));

    /**
     * The key of the tag that becomes the timecode track.
     */
    static final String TIMECODE_TAG = "timecode";

    /**
     * The output sink, or {@code null} for a planning muxer.
     */
    private final CallOutput output;

    /**
     * The muxer options.
     */
    private final Mp4MuxerOptions options;

    /**
     * The output position at construction, where the file starts.
     */
    private final long base;

    /**
     * The declared tracks, in declaration order.
     */
    private final List<MuxTrack> tracks;

    /**
     * The sample writers of the text subtitle tracks, which turn cue packets into samples.
     */
    private final List<TextSamples> textTracks = new ArrayList<>();

    /**
     * The spool of a fast-start file, or {@code null}.
     */
    private MdatSpool spool;

    /**
     * The number of media data bytes written or spooled.
     */
    private long dataSize;

    /**
     * The file offset of the media data of a file without fast start, once its header is
     * written, otherwise {@code -1}.
     */
    private long dataStart = -1;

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
     * The chapters of the tags, which also become a QuickTime chapter track.
     */
    private List<Chapter> chapters = List.of();

    /**
     * The chapter track laid out by {@link #finish()}, or {@code null} when there is none.
     */
    private Mp4ChapterTrack chapterTrack;

    /**
     * The offset of the chapter samples from the start of the media data.
     */
    private long chapterDataOffset;

    /**
     * The {@code timecode} tag, or {@code null} when the tags hold none.
     */
    private String timecodeText;

    /**
     * The timecode track laid out by {@link #finish()}, or {@code null} when there is none.
     */
    private Mp4TimecodeTrack timecodeTrack;

    /**
     * The offset of the timecode sample from the start of the media data.
     */
    private long timecodeDataOffset;

    /**
     * Whether a packet was written.
     */
    private boolean started;

    /**
     * The identifiers of the declared tracks the finished file leaves out.
     */
    private final Set<Integer> omitted = new HashSet<>();

    /**
     * Whether {@link #finish()} ran.
     */
    private boolean finished;

    /**
     * Whether chunk offsets and the media data size are always written as 64-bit values.
     */
    private boolean largeOffsets;

    /**
     * The presentation duration of the finished file in microseconds.
     */
    private long durationMicros;

    /**
     * Whether this muxer only plans the layout of a fast-start file, writing nothing.
     */
    private final boolean planning;

    /**
     * The {@code ftyp}, {@code moov} and {@code mdat} header computed by a planning muxer, or,
     * for a muxer that streams after a planned header, the header it wrote; {@code null}
     * otherwise.
     */
    private byte[] plannedHeader;

    /**
     * The encryptor of each encrypted track, by track identifier.
     */
    private final Map<Integer, TrackEncryptor> encryptors = new HashMap<>();

    /**
     * The protection system specific headers {@link #addProtectionSystem} added.
     */
    private final List<ProtectionSystem> protectionSystems = new ArrayList<>();

    /**
     * The source of the random initialization vectors of encrypted tracks, created on first use.
     */
    private SecureRandom random;

    /**
     * Constructs a muxer writing a fast-start MP4 to a sink from its current position.
     *
     * @param output the sink to write; not closed by this muxer
     * @throws IOException if the sink position cannot be read
     */
    public Mp4Muxer(MediaSink output) throws IOException {
        this(output, Mp4MuxerOptions.defaults());
    }

    /**
     * Constructs a muxer writing to a sink from its current position.
     *
     * @param output the sink to write; not closed by this muxer
     * @param options the muxer options
     * @throws IllegalArgumentException if the sink is not {@linkplain MediaSink#isSeekable() seekable} and the
     * options disable fast start, which patches the file after its media data
     * @throws IOException if the sink position cannot be read
     */
    public Mp4Muxer(MediaSink output, Mp4MuxerOptions options) throws IOException {
        this.output = new CallOutput(output);
        this.options = Objects.requireNonNull(options, "options");
        if (!options.fastStart() && !output.isSeekable()) {
            throw new IllegalArgumentException("an MP4 file without fast start patches its header after the media "
                    + "data, so it needs a seekable sink: enable fast start or write to a seekable sink");
        }
        this.tracks = new ArrayList<>();
        this.planning = false;
        this.base = this.output.start();
    }

    /**
     * Constructs a planning muxer, which computes the layout of a fast-start file from sample
     * sizes and timestamps alone and writes nothing.
     *
     * @param options the options of the muxer that will write the file
     */
    private Mp4Muxer(Mp4MuxerOptions options) {
        this.output = new CallOutput(MediaSink.memory());
        this.options = options.toBuilder().fastStart(true).build();
        this.tracks = new ArrayList<>();
        this.planning = true;
        this.base = 0;
    }

    /**
     * Returns a muxer that plans the layout of a fast-start file without writing anything.
     *
     * <p>The caller declares the same tracks and feeds the same sample sizes and timestamps, in
     * the same order, through {@link #planSample} that it will later write through a muxer set
     * up with {@link #streamAfter(byte[])}; {@link #finishPlan()} then returns the header that
     * muxer needs.
     *
     * @param options the options of the muxer that will write the file
     * @return the planning muxer
     */
    static Mp4Muxer planner(Mp4MuxerOptions options) {
        return new Mp4Muxer(options);
    }

    /**
     * Records the size and timing of one sample in a planning muxer.
     *
     * @param trackId the identifier of the sample's track
     * @param size the sample size in bytes
     * @param pts the presentation timestamp, or {@link Packet#NO_TIMESTAMP}
     * @param dts the decoding timestamp, or {@link Packet#NO_TIMESTAMP}
     * @param duration the duration, or {@link Packet#UNKNOWN_DURATION}
     * @param keyframe whether the sample is a sync sample
     * @throws IllegalArgumentException if the track was not declared or its decoding timestamps
     * decrease
     * @throws IllegalStateException if this muxer does not plan or is finished
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     */
    void planSample(int trackId, int size, long pts, long dts, long duration, boolean keyframe)
            throws IOException, MediaException.Malformed, MediaException.CapacityExceeded {
        planSample(trackId, size, pts, dts, duration, keyframe, null);
    }

    /**
     * Declares one sample of the planned file divided into sub-samples, as a TTML sample carrying image
     * resources is ({@link TtmlEntries#subsamples(byte[], int, int)}).
     *
     * @param trackId the identifier of the sample's track
     * @param size the sample size in bytes
     * @param pts the presentation timestamp, or {@link Packet#NO_TIMESTAMP}
     * @param dts the decoding timestamp, or {@link Packet#NO_TIMESTAMP}
     * @param duration the duration, or {@link Packet#UNKNOWN_DURATION}
     * @param keyframe whether the sample is a sync sample
     * @param subsamples the sub-sample sizes, or {@code null} for none
     * @throws IllegalArgumentException if the track was not declared or its decoding timestamps
     * decrease
     * @throws IllegalStateException if this muxer does not plan or is finished
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     */
    void planSample(int trackId, int size, long pts, long dts, long duration, boolean keyframe, int[] subsamples)
            throws IOException, MediaException.Malformed, MediaException.CapacityExceeded {
        if (!planning) {
            throw new IllegalStateException("not a planning muxer");
        }
        var track = accept(trackId, null, 0, size, pts, dts, duration, keyframe, false, null);
        if (subsamples != null) {
            track.addSubsamples(subsamples);
        }
    }

    /**
     * {@return why a sample of a declared track would be rejected, or {@code null} when it would be accepted}
     *
     * @param trackId the track identifier
     * @param size the sample size
     * @param pts the presentation timestamp, or {@link Packet#NO_TIMESTAMP}
     * @param dts the decoding timestamp, or {@link Packet#NO_TIMESTAMP}
     * @param duration the duration, or {@link Packet#UNKNOWN_DURATION}
     */
    String sampleProblem(int trackId, int size, long pts, long dts, long duration) {
        return declared(trackId).sampleProblem(size, pts, dts, duration);
    }

    /**
     * {@return why {@link #writePacket} would reject the timing or size of a packet of a declared track, or
     * {@code null} when it would accept them}
     *
     * @param packet the packet to write, addressed to a declared track
     */
    String packetProblem(Packet packet) {
        for (var text : textTracks) {
            if (text.trackId() == packet.trackId()) {
                var problem = text.problem(packet);
                return problem != null ? problem : sampleProblem(packet.trackId(), packet.size(),
                        packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts(), Packet.NO_TIMESTAMP,
                        packet.duration());
            }
        }
        return sampleProblem(packet.trackId(), packet.size(), packet.pts(), packet.dts(), packet.duration());
    }

    /**
     * {@return why a declared track cannot continue with another description, or {@code null} when the description
     * has the form {@link #changeTrack} and {@link #changeCodecConfig} take}
     *
     * @param trackId the track identifier
     * @param replacement the new description of the track, or {@code null} for none
     * @param config the new codec configuration, or {@code null} for none
     */
    String changeProblem(int trackId, Track replacement, byte[] config) {
        if (replacement != null) {
            var target = declared(trackId);
            if (replacement.kind() != target.kind()) {
                return "track " + trackId + " switches from " + target.kind() + " to " + replacement.kind();
            }
            config = replacement.codecConfig().orElse(null);
            if (config == null && replacement.codec() != target.codec()) {
                return "track " + trackId + " switches to " + replacement.codec().displayName()
                        + " without a codec configuration";
            }
        }
        return config != null && config.length == 0
                ? "track " + trackId + " changes to an empty codec configuration" : null;
    }

    /**
     * {@return why {@link #finish()} could not describe a declared track, or {@code null} when it can: a video track
     * whose codec needs a configuration has none, and none of its key frames holds one}
     */
    String descriptionProblem() {
        for (var track : tracks) {
            var needed = switch (track.codec()) {
                case H264, HEVC, VVC, VP8, VP9, AV1 -> true;
                default -> false;
            };
            if (needed && track.config == null) {
                return track.codec().displayName() + " track " + track.track.id()
                        + " has no codec configuration and no key frame it can be derived from";
            }
        }
        return null;
    }

    /**
     * Completes a plan and returns the {@code ftyp}, {@code moov} and {@code mdat} header of the
     * planned file.
     *
     * @return the header bytes
     * @throws IllegalStateException if this muxer does not plan or is finished
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted before the call had an effect
     */
    byte[] finishPlan()
            throws IOException, MediaException.Malformed, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                   InterruptedException {
        if (!planning) {
            throw new IllegalStateException("not a planning muxer");
        }
        finish();
        return plannedHeader;
    }

    /**
     * Makes this muxer write a planned header immediately and then store every chunk right after
     * it, instead of spooling the media data.
     *
     * <p>The packets written afterwards must have exactly the sizes and timestamps the plan was
     * built from; {@link #finish()} recomputes the header and throws {@link MediaException.Malformed} if it differs.
     *
     * @param header the header returned by {@link #finishPlan()}
     * @throws IllegalStateException if the muxer is not a fast-start muxer or a packet was already
     * written
     * @throws IOException if writing the sink fails
     * @throws InterruptedException if the thread is interrupted before the call had an effect
     */
    void streamAfter(byte[] header) throws IOException, InterruptedException {
        output.begin();
        try {
            streamHeader(header);
        } finally {
            output.end();
        }
    }

    private void streamHeader(byte[] header) throws IOException {
        if (planning || !options.fastStart() || started || finished || plannedHeader != null) {
            throw new IllegalStateException("cannot stream after a planned header now");
        }
        plannedHeader = header.clone();
        write(0, plannedHeader, 0, plannedHeader.length);
    }

    /**
     * Returns the presentation duration of the finished file: the longest track, edit lists
     * included.
     *
     * @return the duration in microseconds, or {@code 0} before {@link #finish()}
     */
    long durationMicros() {
        return durationMicros;
    }

    /**
     * Makes the muxer write every chunk offset as a 64-bit {@code co64} entry and the
     * {@code mdat} header with a 64-bit size, as it does on its own once an offset or the media
     * data exceeds 32 bits. A test hook: the large layout is otherwise reached only by files
     * over 4 GiB.
     */
    void forceLargeOffsets() {
        largeOffsets = true;
    }

    /**
     * Returns whether an MP4 file of a brand can carry a codec, so that {@link #addTrack(Track)}
     * accepts a track of it given the configuration the codec needs.
     *
     * <p>Every brand but {@link Mp4MuxerOptions.Brand#THREE_GPP} carries AAC, Opus, MP3, MP2, ALAC, FLAC, AMR-NB,
     * AMR-WB, AC-3 and E-AC-3; {@link Mp4MuxerOptions.Brand#MP4} and {@link Mp4MuxerOptions.Brand#QUICKTIME} add
     * H.264, HEVC, VVC, VP8, VP9, AV1, MPEG-4 Part 2, MPEG-1 and MPEG-2 video, H.263, Motion-JPEG, the 16-, 24- and
     * 32-bit integer and 32- and 64-bit float PCM formats, {@link Codec#MOV_TEXT}, {@link Codec#WEBVTT},
     * {@link Codec#TTML}, {@link Codec#CEA_608}, {@link Codec#CEA_708} and {@link Codec#DATA} (timed metadata and
     * other data, whose track must also name its sample entry); only {@link Mp4MuxerOptions.Brand#QUICKTIME} carries
     * {@link Codec#RAW_VIDEO uncompressed video} in the layouts of the QuickTime sample entries and 8-bit PCM.
     * {@link Mp4MuxerOptions.Brand#THREE_GPP} carries the codecs of 3GPP TS 26.244: H.263, MPEG-4 Part 2, H.264,
     * AMR-NB, AMR-WB, AAC and {@link Codec#MOV_TEXT}.
     *
     * @param brand the brand of the file
     * @param codec the codec of the track
     * @return {@code true} when the file can carry the codec
     */
    public static boolean supports(Mp4MuxerOptions.Brand brand, Codec codec) {
        Objects.requireNonNull(brand, "brand");
        if (brand == Mp4MuxerOptions.Brand.THREE_GPP) {
            return switch (Objects.requireNonNull(codec, "codec")) {
                case H263, MPEG4_PART2, H264, AMR_NB, AMR_WB, AAC, MOV_TEXT -> true;
                default -> false;
            };
        }
        return switch (Objects.requireNonNull(codec, "codec")) {
            case AAC, OPUS, MP3, MP2, ALAC, FLAC, AMR_NB, AMR_WB, AC3, EAC3 -> true;
            case H264, HEVC, VVC, VP8, VP9, AV1, MPEG4_PART2, MPEG1_VIDEO, MPEG2_VIDEO, H263,
                 MJPEG, MOV_TEXT, WEBVTT, TTML, CEA_608, CEA_708, DATA, PCM_S16LE, PCM_S16BE,
                 PCM_S24LE, PCM_S24BE, PCM_S32LE, PCM_S32BE, PCM_F32LE, PCM_F32BE, PCM_F64LE, PCM_F64BE ->
                    brand == Mp4MuxerOptions.Brand.MP4 || brand == Mp4MuxerOptions.Brand.QUICKTIME;
            case RAW_VIDEO, PCM_U8, PCM_S8 -> brand == Mp4MuxerOptions.Brand.QUICKTIME;
            default -> false;
        };
    }

    /**
     * {@inheritDoc}
     *
     * <p>The codecs are those {@link #supports} lists for the brand. H.264 and HEVC need their
     * {@code avcC}/{@code hvcC} configuration (the parameter sets of HEVC layers above the base
     * layer an {@code hvcC} holds are written to an {@code lhvC} box), and VVC its {@code vvcC} record (written as
     * {@code vvc1}); VP8, VP9 and AV1 (written as {@code vp08},
     * {@code vp09} and {@code av01}) take their {@code vpcC}/{@code av1C} record from the track or,
     * when it has none, derive it from the first key frame's headers; MPEG-4 Part 2 is an
     * {@code mp4v} entry whose {@code esds} holds the track's decoder configuration or the headers
     * that precede the first picture of the first frame; MPEG-1 and MPEG-2 video are {@code mp4v} entries of
     * object type {@code 0x6A} and of the profile's object type ({@code 0x60} to {@code 0x65}) whose {@code esds}
     * holds the track's sequence header or that of the first frame; H.263 is {@code s263} with a {@code d263}
     * box ({@code h263} in a QuickTime file); Motion-JPEG is {@code mp4v} with the JPEG object
     * type in an ISO file and {@code jpeg} ({@code mjpa} for Motion-JPEG format A frames,
     * {@code mjpb} for format B frames) in a QuickTime file, with the {@code mjqt} and {@code mjht} boxes of the
     * track's configuration. Uncompressed video
     * (QuickTime only) is stored under the sample entry of the frame layout of the track's
     * {@link com.github.auties00.smalt.video.RawVideoFormat}: {@code 2vuy}, {@code yuvs}, {@code v210},
     * {@code 24BG}, {@code BGRA}, {@code ABGR}, {@code RGBA}, {@code L565}, {@code B565}, {@code L555},
     * {@code b16g}, {@code b48r}, {@code b64a}, {@code j420}, or {@code raw } for RGB, gray and palette layouts with
     * rows padded to 2 bytes (with a color table unless the palette is the Macintosh default of its depth).
     * AAC, an {@code mp4a} entry, needs its
     * {@code AudioSpecificConfig}, Opus its {@code OpusHead}, ALAC its {@code ALACSpecificConfig}
     * and FLAC its metadata blocks; MP3 and MP2 are {@code mp4a}
     * entries with the MPEG-1 or MPEG-2 audio object type; AMR-NB and AMR-WB are {@code samr} and
     * {@code sawb} with a {@code damr} box listing the modes the samples use, each packet holding storage-format
     * frames.
     * PCM tracks need their sampling rate and channel layout, and each packet
     * a whole number of frames; an ISO file stores them as {@code ipcm} or {@code fpcm} with a
     * {@code pcmC} box (ISO/IEC 23003-5) and a {@code chnl} box, a QuickTime file as a version 1
     * sound description ({@code twos}, {@code sowt}, {@code raw }, {@code in24}, {@code in32},
     * {@code fl32}, {@code fl64}) or, for the encodings without one,
     * more than two channels or rates above 65535 Hz, a version 2 description ({@code lpcm} for
     * linear PCM), with a {@code chan} box. Every audio sample entry whose track layout carries every
     * {@linkplain com.github.auties00.smalt.audio.ChannelLayout#ambisonics() ambisonic} component of its
     * order with SN3D normalization, optionally with a front left and right pair, gets a spatial audio box
     * ({@code SA3D}) mapping each channel to its component, the pair as head-locked stereo. The text subtitle codecs
     * are {@link Codec#MOV_TEXT} (a
     * {@code tx3g} track) and {@link Codec#WEBVTT} (a {@code wvtt} track); their packets may
     * overlap and leave gaps, as cues do: the muxer cuts them into the gapless samples MP4 stores,
     * each holding the cues shown during it, starting the track at zero with an empty sample.
     * {@link Codec#TTML} is an {@code stpp} track (with the {@code subt} handler) whose packets are
     * stored as they are, one document per sample; they must not overlap, and a gap, the start of
     * the track included, becomes a sample holding a TTML document that shows nothing.
     * {@link Codec#CEA_608} and {@link Codec#CEA_708} are QuickTime closed caption
     * tracks ({@code c608} and {@code c708}, with the {@code clcp} handler): each packet becomes a {@code cdat} and a
     * {@code cdt2} atom holding its valid field 1 and field 2 byte pairs, or a {@code ccdp} atom holding a caption
     * distribution packet with its constructs (at most 31) and the frame rate the packet's duration gives.
     * {@link Codec#DATA} tracks are stored one packet per sample, under the sample entry their
     * {@link com.github.auties00.smalt.track.DataTrack#format() format} names with their configuration as its fields
     * and boxes (the form {@link Mp4Demuxer} returns): timed metadata ({@code mett}, {@code metx}, {@code urim},
     * whose configuration must hold the strings or the {@code uri } box ISO/IEC 14496-12 clause 12.3 requires),
     * QuickTime metadata ({@code mebx}, with its {@code keys} box), GoPro metadata ({@code gpmd}), camera motion
     * metadata ({@code camm}) or any other data entry, with a null media header and the track's handler when it is a
     * four-character data handler type ({@code camm} for a {@code camm} entry, {@code text} for an {@code stxt}
     * entry, {@code subt}, with a subtitle media header, for an {@code sbtt} entry, and {@code meta} otherwise); a
     * track without a format whose handler is {@code id3}, ID3 timed metadata as the transport stream demuxer returns
     * it, becomes a {@code urim} entry whose URI is {@code https://aomedia.org/emsg/ID3}. A plain text track, an
     * {@code stxt} or {@code sbtt} entry (ISO/IEC 14496-12 clauses 12.5 and 12.6, whose configuration must hold the
     * content encoding and MIME type strings) of {@code text/plain} samples, is cut into gapless samples as the text
     * subtitle codecs are, a gap becoming a sample of one line feed (a blank line) and cues shown together one sample
     * of their texts on separate lines.
     *
     * @throws IllegalArgumentException if the id is already used, the codec is not supported, the
     * configuration it needs is missing, a {@link Codec#DATA} track names no sample entry or one of a text codec, or
     * its {@code mett}, {@code stxt}, {@code sbtt}, {@code metx}, {@code urim} or {@code mebx} configuration is
     * incomplete, a TTML configuration is malformed, no QuickTime sample entry stores the frame layout of an
     * uncompressed video track, a PCM track has no sampling rate or channel layout, an AMR track has more than one
     * channel, or the brand cannot carry the track
     * @throws IllegalStateException if the muxer is finished
     * @throws MediaException.Malformed if the track's codec configuration, which the muxer reads to write it, is
     * corrupt
     * @throws MediaException.Unsupported if the options encrypt the file and the track is a PCM track, whose
     * samples are single frames, or an uncompressed video configuration names a pixel format or layout version this
     * release does not know
     */
    @Override
    public void addTrack(Track track) throws MediaException.Malformed, MediaException.Unsupported {
        Objects.requireNonNull(track, "track");
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        if (started && !supportsLateTracks()) {
            throw new IllegalStateException("tracks must be declared before the first packet of a planned header");
        }
        for (var existing : tracks) {
            if (existing.track.id() == track.id()) {
                throw new IllegalArgumentException("track id " + track.id() + " is already used");
            }
        }
        var codec = track.codec();
        if (!supports(options.brand(), codec)) {
            if (options.brand() == Mp4MuxerOptions.Brand.THREE_GPP && supports(Mp4MuxerOptions.Brand.MP4, codec)) {
                throw new IllegalArgumentException("the 3GP brand carries H.263, MPEG-4 Part 2, H.264, AMR, AAC and "
                        + "timed text only, not " + codec.displayName());
            }
            if (options.brand() == Mp4MuxerOptions.Brand.M4A && supports(Mp4MuxerOptions.Brand.MP4, codec)) {
                throw new IllegalArgumentException(codec.kind() != TrackKind.AUDIO ? "the M4A brand carries audio only"
                        : "the M4A brand does not carry " + codec.displayName() + "; the MP4 and QuickTime brands do");
            }
            if (supports(Mp4MuxerOptions.Brand.QUICKTIME, codec)) {
                throw new IllegalArgumentException(codec.displayName() + " tracks need the QuickTime brand");
            }
            throw new IllegalArgumentException("MP4 muxing of " + codec.displayName() + " is not supported");
        }
        MovieHeaderWriter.validateConfig(track);
        var state = new MuxTrack(track, tracks.size() + 1);
        state.quickTime = options.brand() == Mp4MuxerOptions.Brand.QUICKTIME;
        var encryption = options.encryption().orElse(null);
        if (encryption != null && (codec.kind() == TrackKind.AUDIO || codec.kind() == TrackKind.VIDEO)) {
            if (state.pcmFrameBytes > 0) {
                throw new MediaException.Unsupported.Feature("mp4 encryption", "a " + codec.displayName()
                        + " track of a progressive file, whose samples are single frames");
            }
            if (random == null) {
                random = new SecureRandom();
            }
            encryptors.put(track.id(), TrackEncryptor.of(encryption, state, random, true));
        }
        if (TextSamples.handles(track)) {
            textTracks.add(new TextSamples(track, this::writeTextSample));
        }
        tracks.add(state);
    }

    /**
     * Stores the packets of a track as the encrypted samples they are, protected as described; see
     * {@link FragmentedMp4Muxer#setEncryption}. The sample table of the track holds the auxiliary information of
     * every sample.
     *
     * @param trackId the identifier of a declared audio or video track
     * @param encryption the protection of the track, as {@link Mp4Demuxer#trackEncryption} reads it
     * @throws IllegalArgumentException if the track was not declared, is not an audio or video track, is encrypted
     * by the options
     * @throws IllegalStateException if a packet was already written
     * @throws MediaException.Unsupported if the track is PCM, whose samples are single frames
     */
    public void setEncryption(int trackId, TrackEncryption encryption) throws MediaException.Unsupported {
        Objects.requireNonNull(encryption, "encryption");
        if (started || finished) {
            throw new IllegalStateException("the encryption of a track is set before the first packet");
        }
        for (var track : tracks) {
            if (track.track.id() == trackId) {
                var known = encryptors.get(trackId);
                if (known != null && known.encrypts()) {
                    throw new IllegalArgumentException("track " + trackId + " is encrypted by the options");
                }
                if (track.pcmFrameBytes > 0) {
                    throw new MediaException.Unsupported.Feature("mp4 encryption", "a " + track.codec().displayName()
                            + " track of a progressive file, whose samples are single frames");
                }
                encryptors.put(trackId, TrackEncryptor.storing(encryption, track, true));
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
     * @throws IllegalStateException if the muxer is finished
     */
    public void setTrackGroups(int trackId, List<TrackGroup> groups) {
        var copy = List.copyOf(groups);
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        for (var track : tracks) {
            if (track.track.id() == trackId) {
                track.groups = copy;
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
     * @throws IllegalStateException if the muxer is finished
     */
    public void setLoudness(int trackId, List<Loudness> loudness) {
        var copy = List.copyOf(loudness);
        Loudness.checkAll(copy);
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        for (var track : tracks) {
            if (track.track.id() == trackId) {
                track.loudness = copy;
                return;
            }
        }
        throw new IllegalArgumentException("undeclared track " + trackId);
    }

    /**
     * Adds a protection system specific header box ({@code pssh}) to the movie box, before those of
     * {@link Mp4MuxerOptions#encryption()}.
     *
     * @param system the header, as {@link Mp4Demuxer#protectionSystems()} reads it
     * @throws IllegalStateException if the muxer is finished
     */
    public void addProtectionSystem(ProtectionSystem system) {
        Objects.requireNonNull(system, "system");
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        protectionSystems.add(system);
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code true} when {@link #finish()} writes the movie header that lists the tracks; {@code false} for a
     * muxer whose header was planned before its first packet, which lists only the planned tracks
     */
    @Override
    public boolean supportsLateTracks() {
        return !planning && plannedHeader == null;
    }

    /**
     * {@inheritDoc}
     *
     * <p>A FLAC or ALAC configuration replaces the track's until {@link #finish()} writes the movie
     * header, so the {@code dfLa} box carries the final {@code STREAMINFO} and the {@code alac} box
     * the final {@code ALACSpecificConfig}; a header planned up front, and every other codec, keep
     * their configuration.
     *
     * @throws IllegalArgumentException if the track was not declared, or an ALAC configuration describes another
     * frame length, sample size, channel count or sampling rate than the track's
     * @throws IllegalStateException if the muxer is finished
     * @throws MediaException.Malformed if a FLAC configuration does not start with a valid {@code STREAMINFO}, or an
     * ALAC configuration holds no valid {@code ALACSpecificConfig}
     */
    @Override
    public void updateCodecConfig(int trackId, byte[] config)
            throws MediaException.Malformed, MediaException.CapacityExceeded {
        Objects.requireNonNull(config, "config");
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        MuxTrack target = null;
        for (var existing : tracks) {
            if (existing.track.id() == trackId) {
                target = existing;
            }
        }
        if (target == null) {
            throw new IllegalArgumentException("undeclared track " + trackId);
        }
        var codec = target.track.codec();
        if ((codec != Codec.FLAC && codec != Codec.ALAC) || plannedHeader != null || planning) {
            return;
        }
        if (codec == Codec.FLAC) {
            AudioConfigs.parseFlac(config);
        } else {
            var replacement = AudioConfigs.parseAlac(AudioConfigs.alacConfig(config));
            AudioConfigs.AlacConfig initial;
            try {
                initial = AudioConfigs.parseAlac(AudioConfigs.alacConfig(target.config));
            } catch (MediaException.Malformed exception) {
                throw new AssertionError("addTrack validated the initial configuration", exception);
            }
            if (!replacement.equals(initial)) {
                throw new IllegalArgumentException("the final ALAC configuration of track " + trackId
                        + " describes another stream than the initial one");
            }
        }
        target.config = config.clone();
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
     * <p>The tags become a {@code udta} box at the end of {@code moov}: an iTunes {@code ilst}
     * with cover art in {@code covr}, the 3GPP location information boxes of the {@code loci} key (ISO 6709
     * coordinates), and a Nero {@code chpl} box for the chapters. Reverse-DNS keys such as
     * {@code com.apple.quicktime.make} go to a QuickTime keyed metadata {@code meta} box (handler {@code mdta})
     * after it, as text. The {@linkplain MediaTags#xmp() XMP packet} goes in a top-level {@code uuid} box after
     * {@code ftyp} (XMP Specification Part 3), or in an {@code XMP_} atom of {@code udta} in a
     * {@link Mp4MuxerOptions.Brand#QUICKTIME QuickTime} movie. The iTunes
     * integer atoms ({@code tmpo}, {@code rtng}, {@code stik}, {@code pgap}, {@code hdvd},
     * {@code tvsn}, {@code tves}, {@code plID} and the other store identifiers) take decimal
     * values. The chapters are also written as a QuickTime chapter track: a disabled text track,
     * after the declared tracks, whose samples hold the titles, follow the media data and are
     * referenced through {@code tref/chap} by every audio and video track. The tags of a declared
     * track become a {@code udta} box at the end of its {@code trak}: its name in a {@code name}
     * box, its dispositions in {@code kind} boxes of the DASH role scheme and its other entries in
     * an iTunes {@code ilst}; the track is enabled in its {@code tkhd} when it is
     * {@link com.github.auties00.smalt.track.TrackDisposition#DEFAULT} (the first video and the first
     * audio track stay enabled when no track of their kind is), and a track without tags stays enabled.
     *
     * <p>A {@code timecode} tag, a {@link com.github.auties00.smalt.container.Timecode} in its text form such as
     * {@code 01:00:00;00}, becomes a QuickTime timecode track instead of an iTunes item: a {@code tmcd} track after
     * the declared tracks (and after the chapter track), whose one sample holds the frame number of the address,
     * counted at the nominal rate of the first video track's frame rate rounded up, and which every video track
     * references through {@code tref/tmcd}. Without a video track that declares a frame rate, only a drop-frame
     * address is written, at 30000/1001 frames per second.
     *
     * @throws IllegalArgumentException if the {@code timecode} tag is not a time address, or not one the tracks
     * declared so far can count: it is invalid at the nominal rate of the first video track's frame rate, or there is
     * no such rate and it is not a drop-frame address
     * @throws MediaException.Unsupported if the value of an iTunes integer atom is not an integer
     * the atom holds, or a value of the {@code loci} key is not ISO 6709 coordinates
     */
    @Override
    public void setTags(MediaTags tags) throws MediaException.Unsupported, MediaException.CapacityExceeded {
        Objects.requireNonNull(tags, "tags");
        if (started || finished) {
            throw new IllegalStateException("tags must be set before the first packet");
        }
        var timecode = tags.get(TIMECODE_TAG).orElse(null);
        if (timecode != null) {
            checkTimecode(timecode.strip(), !tracks.isEmpty(), timecodeRate());
        }
        var quickTime = options.brand() == Mp4MuxerOptions.Brand.QUICKTIME;
        var userData = MuxerTags.mp4UserData(tags.toBuilder().remove(TIMECODE_TAG).build(), quickTime);
        for (var track : tags.tracks()) {
            // the track boxes are written with the movie box, but their values are checked now
            Mp4TrackMetadata.userData(track);
        }
        this.userData = userData;
        this.xmpBox = quickTime ? new byte[0] : MuxerTags.mp4Xmp(tags);
        this.chapters = tags.chapters();
        this.timecodeText = timecode == null ? null : timecode.strip();
        this.tags = tags;
    }

    /**
     * Checks that a {@code timecode} tag is a time address at the rate the declared tracks count it at or, before any
     * track is declared, at some nominal rate.
     *
     * @param text the tag value
     * @param declared whether a track is declared
     * @param rate the frame rate of the first declared video track that has one, or {@code null}
     * @throws IllegalArgumentException if the value is no time address at that rate; before any track is declared, if
     * it is none at the highest nominal rate, or for a drop-frame address at the highest multiple of 30
     */
    static void checkTimecode(String text, boolean declared, Rational rate) {
        if (declared) {
            Mp4TimecodeTrack.of(text, rate);
            return;
        }
        try {
            Timecode.parse(text, 255);
        } catch (IllegalArgumentException exception) {
            Timecode.parse(text, 240);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Timestamps may be {@link Packet#NO_TIMESTAMP}: a missing presentation timestamp equals
     * the decoding timestamp, a missing decoding timestamp follows the previous packet, and a
     * track whose first packet has a presentation timestamp only is treated as presentation-timed
     * throughout.
     *
     * @throws IllegalArgumentException if the track was not declared, its decoding timestamps
     * decrease, a new codec configuration is invalid, the packet of a TTML track starts before zero or before the
     * previous one ends
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the packet of a PCM track does not hold a whole positive number of frames,
     * or the encryption the packet carries names another scheme than the track's or has subsamples that do not
     * cover it
     * @throws MediaException.Unsupported if the packet changes the codec configuration of a text
     * track or of a codec whose sample description holds none (MP3, MP2, AMR, AC-3, E-AC-3, PCM,
     * H.263, Motion-JPEG)
     * @throws MediaException.CapacityExceeded if the packet takes a PCM track past {@code 2^32 - 1} frames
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
        if (planning) {
            throw new IllegalStateException("a planning muxer takes sample sizes, not packets");
        }
        if (!textTracks.isEmpty()) {
            for (var text : textTracks) {
                if (text.trackId() == packet.trackId()) {
                    if (finished) {
                        throw new IllegalStateException("the muxer is finished");
                    }
                    for (var track : tracks) {
                        if (track.track.id() == packet.trackId()) {
                            ConfigChanges.reject(packet, track.track.codecConfig().orElse(null), "MP4");
                        }
                    }
                    text.offer(packet);
                    return;
                }
            }
        }
        var data = packet.data();
        for (var track : tracks) {
            if (track.track.id() == packet.trackId()
                    && (track.codec() == Codec.CEA_608 || track.codec() == Codec.CEA_708)) {
                data = captionSample(track, packet);
            }
        }
        var newTrack = packet.sideData().newTrack().orElse(null);
        var newConfig = packet.sideData().newCodecConfig().orElse(null);
        if (newTrack != null) {
            retrack(packet.trackId(), newTrack);
        } else if (newConfig != null) {
            reconfigure(packet.trackId(), newConfig);
        }
        accept(packet.trackId(), data, 0, data.length, packet.pts(), packet.dts(), packet.duration(), packet.keyframe(),
                spooling(), packet.sideData().encryption().orElse(null));
    }

    /**
     * Converts a packet of a closed caption track to the sample QuickTime stores: {@code cdat} and {@code cdt2}
     * atoms for CEA-608, a {@code ccdp} atom for CEA-708 with the frame rate the packet's duration gives (29.97 Hz
     * when it has none).
     *
     * @param track the caption track
     * @param packet a packet of the track, holding {@code cc_data} constructs
     * @return the sample
     */
    static byte[] captionSample(MuxTrack track, Packet packet) {
        if (track.codec() == Codec.CEA_608) {
            return QuickTimeCaptions.toC608(packet.data());
        }
        var base = track.track.timeBase();
        var rate = packet.duration() > 0 ? QuickTimeCaptions.frameRateCode(base.denominator(),
                base.numerator() * packet.duration()) : 4;
        return QuickTimeCaptions.toC708(packet.data(), rate, track.cdpSequence++ & 0xFFFF);
    }

    /**
     * Makes the following samples of a track use the sample description of a codec configuration,
     * adding the description when no earlier one of the track has that configuration.
     *
     * @param trackId the identifier of the track
     * @param config the configuration, in the form {@link Track#codecConfig()} describes
     * @throws IllegalArgumentException if the track was not declared or the configuration is
     * invalid for its codec
     * @throws IllegalStateException if the muxer is finished
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported if the track's codec has no configuration in its sample
     * description that could change
     * @throws InterruptedException if the thread is interrupted before the call had an effect
     */
    void changeCodecConfig(int trackId, byte[] config)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, InterruptedException {
        output.begin();
        try {
            reconfigure(trackId, config);
        } finally {
            output.end();
        }
    }

    private void reconfigure(int trackId, byte[] config)
            throws IOException, MediaException.Malformed, MediaException.Unsupported {
        var target = declared(trackId);
        var current = target.entry == 0 ? target.config : target.extraConfigs.get(target.entry - 1);
        if (Arrays.equals(current, config)) {
            return;
        }
        var switched = target.entry == 0 ? null : target.extraTracks.get(target.entry - 1);
        checkConfigurable(target.codecOf(target.entry), trackId);
        selectDescription(target, switched == null ? null : SampleEntryWriter.describe(switched, config), config);
    }

    /**
     * Checks that the sample description of a codec holds a codec configuration a track can change.
     *
     * @param codec the codec of the track
     * @param trackId the identifier of the track
     * @throws MediaException.Unsupported if the description of the codec holds no configuration
     */
    private static void checkConfigurable(Codec codec, int trackId) throws MediaException.Unsupported {
        switch (codec) {
            case H264, HEVC, VVC, VP8, VP9, AV1, MPEG4_PART2, MPEG1_VIDEO, MPEG2_VIDEO, AAC, OPUS, ALAC, FLAC -> {
            }
            default -> throw ConfigChanges.unsupported("MP4", trackId);
        }
    }

    /**
     * Makes the following samples of a track use a sample description of another codec, as a packet whose
     * {@link com.github.auties00.smalt.track.PacketSideData#newTrack() side data} describes the track anew asks:
     * the description of the declared track when the new description has its codec, otherwise a description of the
     * new track, added when no earlier one of the track has its codec and configuration (ISO/IEC 14496-12 clause
     * 8.5.2 lets the samples of a track use descriptions of different coding formats).
     *
     * @param trackId the identifier of the track
     * @param replacement the description of the track from the next sample on
     * @throws IllegalArgumentException if the track was not declared, the description is of another kind of media
     * than the track's, or its codec configuration is missing or invalid
     * @throws IllegalStateException if the muxer is finished
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported if the brand cannot store the new codec, or the track cannot switch
     * between the two codecs
     * @throws InterruptedException if the thread is interrupted before the call had an effect
     */
    void changeTrack(int trackId, Track replacement)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, InterruptedException {
        output.begin();
        try {
            retrack(trackId, replacement);
        } finally {
            output.end();
        }
    }

    private void retrack(int trackId, Track replacement)
            throws IOException, MediaException.Malformed, MediaException.Unsupported {
        var target = declared(trackId);
        if (replacement.kind() != target.kind()) {
            throw new IllegalArgumentException("track " + trackId + " cannot switch from " + target.kind() + " to "
                    + replacement.kind());
        }
        var config = replacement.codecConfig().orElse(null);
        if (replacement.codec() == target.codec()) {
            if (config == null) {
                throw new MediaException.Unsupported.Feature("MP4 sample description change", "track " + trackId
                        + " changes the parameters of its " + replacement.codec().displayName()
                        + " description, which MP4 stores only for a codec configuration change");
            }
            var current = target.entry == 0 ? target.config : target.extraConfigs.get(target.entry - 1);
            if (target.codecOf(target.entry) == target.codec() && Arrays.equals(current, config)) {
                return;
            }
            checkConfigurable(target.codec(), trackId);
            selectDescription(target, null, config);
            return;
        }
        if (!SWITCHABLE.contains(target.codec()) || !SWITCHABLE.contains(replacement.codec())) {
            throw new MediaException.Unsupported.Feature("MP4 codec switch", "track " + trackId + " switches from "
                    + target.codec().displayName() + " to " + replacement.codec().displayName()
                    + ", which the MP4 muxer stores only between " + SWITCHABLE);
        }
        if (!supports(options.brand(), replacement.codec())) {
            throw new MediaException.Unsupported.Feature("MP4 codec switch", "the " + options.brand()
                    + " brand cannot store "
                    + replacement.codec().displayName());
        }
        if (config == null) {
            throw new IllegalArgumentException("track " + trackId + " switches to "
                    + replacement.codec().displayName() + " without a codec configuration");
        }
        if (target.entry != 0 && target.codecOf(target.entry) == replacement.codec()
                && Arrays.equals(target.extraConfigs.get(target.entry - 1), config)) {
            return;
        }
        selectDescription(target, replacement, config);
    }

    /**
     * Returns the state of a declared track.
     *
     * @param trackId the identifier of the track
     * @return the state
     * @throws IllegalArgumentException if the track was not declared
     * @throws IllegalStateException if the muxer is finished
     */
    private MuxTrack declared(int trackId) {
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        for (var existing : tracks) {
            if (existing.track.id() == trackId) {
                return existing;
            }
        }
        throw new IllegalArgumentException("undeclared track " + trackId);
    }

    /**
     * Makes the following samples of a track use the sample description of a codec and configuration, adding the
     * description when no earlier one of the track has them; the chunk in progress ends there.
     *
     * @param target the track
     * @param switched the track in the codec of the description, or {@code null} for the declared track's codec
     * @param config the configuration
     * @throws IllegalArgumentException if the configuration is invalid for the codec
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     */
    private void selectDescription(MuxTrack target, Track switched, byte[] config)
            throws IOException, MediaException.Malformed, MediaException.Unsupported {
        var codec = switched != null ? switched.codec() : target.codec();
        var index = codec == target.codec() && Arrays.equals(target.config, config) ? 0 : -1;
        for (var extra = 0; extra < target.extraConfigs.size() && index < 0; extra++) {
            if (target.codecOf(extra + 1) == codec && Arrays.equals(target.extraConfigs.get(extra), config)) {
                index = extra + 1;
            }
        }
        if (index < 0) {
            MovieHeaderWriter.validateConfig(switched != null ? switched : SampleEntryWriter.describe(target.track,
                    config));
            target.extraConfigs.add(config.clone());
            target.extraTracks.add(switched);
            index = target.extraConfigs.size();
        }
        if (target.pendingSamples > 0) {
            writeChunk(target);
        }
        target.entry = index;
    }

    /**
     * Makes a track's edit list the given one instead of the one derived from its timestamps.
     *
     * @param trackId the identifier of the track
     * @param edits three arrays: the duration of each edit and its media time (the presentation
     * timestamp presented first, {@code -1} for an empty edit), both in the track's time base, and
     * its integer media rate
     * @throws IllegalArgumentException if the track was not declared or the arrays differ in length
     */
    void setEdits(int trackId, long[][] edits) {
        if (edits.length != 3 || edits[0].length != edits[1].length || edits[0].length != edits[2].length) {
            throw new IllegalArgumentException("inconsistent edit list");
        }
        for (var existing : tracks) {
            if (existing.track.id() == trackId) {
                existing.edits = new long[][]{edits[0].clone(), edits[1].clone(), edits[2].clone()};
                return;
            }
        }
        throw new IllegalArgumentException("undeclared track " + trackId);
    }

    /**
     * Writes one sample of a text subtitle track.
     *
     * @param trackId the track identifier
     * @param data the sample, a new array
     * @param time the sample time
     * @param duration the sample duration
     * @param subsamples the sub-sample sizes of the sample, or {@code null} for none
     */
    private void writeTextSample(int trackId, byte[] data, long time, long duration, int[] subsamples)
            throws IOException, MediaException.Malformed, MediaException.CapacityExceeded {
        accept(trackId, data, 0, data.length, time, time, duration, true, spooling(), null).addSubsamples(subsamples);
    }

    /**
     * Writes one sample whose bytes are copied from a range of an array, as
     * {@link #writePacket(Packet)} writes a packet; the sample of a TTML track is written as it is, with the
     * sub-samples of its image resources.
     *
     * <p>The array may be reused by the caller as soon as this method returns.
     *
     * @param trackId the track identifier
     * @param data the array holding the sample bytes
     * @param offset the index of the first sample byte
     * @param size the sample size
     * @param pts the presentation timestamp, or {@link Packet#NO_TIMESTAMP}
     * @param dts the decoding timestamp, or {@link Packet#NO_TIMESTAMP}
     * @param duration the duration, or {@link Packet#UNKNOWN_DURATION}
     * @param keyframe whether the sample is a sync sample
     * @throws IllegalArgumentException if the track was not declared or its decoding timestamps
     * decrease
     * @throws IllegalStateException if the muxer is finished or only plans
     * @throws IOException if writing the output fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted before the call had an effect
     */
    void writeSample(int trackId, byte[] data, int offset, int size, long pts, long dts, long duration,
                     boolean keyframe)
            throws IOException, MediaException.Malformed, MediaException.CapacityExceeded, InterruptedException {
        output.begin();
        try {
            sample(trackId, data, offset, size, pts, dts, duration, keyframe);
        } finally {
            output.end();
        }
    }

    private void sample(int trackId, byte[] data, int offset, int size, long pts, long dts, long duration,
                        boolean keyframe)
            throws IOException, MediaException.Malformed, MediaException.CapacityExceeded {
        if (planning) {
            throw new IllegalStateException("a planning muxer takes sample sizes, not packets");
        }
        var track = accept(trackId, data, offset, size, pts, dts, duration, keyframe, false, null);

        if (track.codec() == Codec.TTML) {
            track.addSubsamples(TtmlEntries.subsamples(data, offset, size));
        }
    }

    /**
     * Returns whether the media data goes to the spool, where chunks are assembled from payloads
     * held by reference instead of copies.
     *
     * @return {@code true} for a fast-start muxer without a planned header
     */
    private boolean spooling() {
        return options.fastStart() && plannedHeader == null && !planning;
    }

    /**
     * Routes a sample to its declared track.
     *
     * @param trackId the track identifier
     * @param data the array holding the sample bytes, or {@code null} when planning
     * @param offset the index of the first sample byte in {@code data}
     * @param size the sample size
     * @param pts the presentation timestamp
     * @param dts the decoding timestamp
     * @param duration the sample duration in track time base units
     * @param keyframe whether the sample is a sync sample
     * @param hold whether {@code data} is an immutable whole-sample array that the chunk may hold
     * by reference
     * @param encryption the encryption of an already encrypted sample, or {@code null}
     * @return the track the sample was added to
     * @throws IllegalArgumentException if the track was not declared or its decoding timestamps
     * decrease
     * @throws IllegalStateException if the muxer is finished
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     */
    private MuxTrack accept(int trackId, byte[] data, int offset, int size, long pts, long dts, long duration,
                            boolean keyframe, boolean hold, SampleEncryption encryption)
            throws IOException, MediaException.Malformed, MediaException.CapacityExceeded {
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        for (var candidate : tracks) {
            if (candidate.track.id() == trackId) {
                record(candidate, data, offset, size, pts, dts, duration, keyframe, hold, encryption);
                return candidate;
            }
        }
        throw new IllegalArgumentException("sample for undeclared track " + trackId);
    }

    /**
     * Adds a sample to its track and to the chunk being assembled, writing the previous chunk
     * when the sample starts a new one.
     *
     * @param track the track the sample belongs to
     * @param data the array holding the sample bytes, or {@code null} when planning
     * @param offset the index of the first sample byte in {@code data}
     * @param size the sample size
     * @param pts the presentation timestamp
     * @param dts the decoding timestamp
     * @param duration the sample duration in track time base units
     * @param keyframe whether the sample is a sync sample
     * @param hold whether the chunk may hold {@code data} by reference instead of copying it
     * @param encryption the encryption of an already encrypted sample, or {@code null}
     */
    private void record(MuxTrack track, byte[] data, int offset, int size, long pts, long dts, long duration, boolean keyframe,
                        boolean hold, SampleEncryption encryption)
            throws IOException, MediaException.Malformed, MediaException.CapacityExceeded {
        started = true;
        if (keyframe) {
            track.deriveConfig(data, offset, size);
        }
        track.addSample(size, pts, dts, duration, keyframe, data, offset);
        var last = track.count - 1;
        var time = track.toMicros(track.ptsOnly ? track.pts[last] : track.dts[last]);
        var encryptor = data == null ? null : encryptors.get(track.track.id());
        if (encryptor != null) {
            var encrypted = new TrackEncryptor.Encrypted();
            if (encryptor.encrypts()) {
                var stamp = dts != Packet.NO_TIMESTAMP ? dts : pts;
                data = encryptor.encrypt(data, offset, size, stamp != Packet.NO_TIMESTAMP
                        ? track.track.timeBase().toMicros(stamp) : time, encrypted);
                offset = 0;
            } else {
                encryptor.store(size, encryption, encrypted);
            }
        }

        if (track.pendingSamples > 0 && (time - track.pendingStartMicros >= options.interleaveMicros()
                || track.pendingBytes + size > MAX_PENDING_BYTES)) {
            writeChunk(track);
        }
        if (track.pendingSamples == 0) {
            track.pendingStartMicros = time;
        }
        if (hold) {
            track.holdPending(data);
        } else {
            track.appendPending(data, offset, size);
        }
    }

    /**
     * Writes the pending chunk of a track.
     *
     * @param track the track whose pending samples are written
     */
    private void writeChunk(MuxTrack track) throws IOException {
        var offset = dataSize;
        if (track.heldCount > 0) {
            if (spool == null) {
                spool = new MdatSpool(options.temporaryDirectory().orElse(null));
            }
            for (var index = 0; index < track.heldCount; index++) {
                spool.hold(track.held[index]);
            }
            dataSize += track.pendingBytes;
        } else {
            writeData(track.pending, track.pendingBytes);
        }
        track.closeChunk(offset);
    }

    /**
     * Appends media data to the spool or the output.
     *
     * @param data the bytes
     * @param length the number of bytes from index zero
     */
    private void writeData(byte[] data, int length) throws IOException {
        if (planning) {
            dataSize += length;
            return;
        }
        if (plannedHeader != null) {
            write(plannedHeader.length + dataSize, data, 0, length);
            dataSize += length;
            return;
        }
        if (options.fastStart()) {
            if (spool == null) {
                spool = new MdatSpool(options.temporaryDirectory().orElse(null));
            }
            spool.write(data, 0, length);
        } else {
            if (dataStart < 0) {
                writeProgressiveHeader();
            }
            write(dataStart + dataSize, data, 0, length);
        }
        dataSize += length;
    }

    /**
     * Writes the {@code ftyp}, a {@code free} placeholder and the {@code mdat} header of a file
     * without fast start.
     */
    private void writeProgressiveHeader() throws IOException {
        var writer = new BoxWriter(64);
        writeFileType(writer);
        writer.begin(BoxTypes.FREE);
        writer.end();
        writer.u32(0);
        writer.u32(BoxTypes.MDAT);
        write(0, writer.buffer(), 0, writer.size());
        dataStart = writer.size();
    }

    /**
     * Writes bytes at a file offset.
     *
     * @param position the offset relative to the start of the file
     * @param data the array that holds the bytes
     * @param offset the index of the first byte in the array
     * @param length the number of bytes
     */
    private void write(long position, byte[] data, int offset, int length) throws IOException {
        output.position(base + position);
        output.write(data, offset, length);
    }

    /**
     * {@return the frame rate a {@code timecode} tag counts at, of the first declared video track that has one, or
     * {@code null}}
     */
    private Rational timecodeRate() {
        for (var track : tracks) {
            if (track.track instanceof VideoTrack video && video.frameRate().isPresent()) {
                return video.frameRate().get();
            }
        }
        return null;
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if the {@code timecode} tag is not a valid address at the nominal rate of
     * the first video track, or there is no video track with a frame rate and the address is not a drop-frame one
     * @throws IllegalStateException if the muxer is already finished, or a VP9 or AV1 track has no
     * configuration and no key frame it can be derived from
     * @throws IOException if writing the sink fails
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public void finish()
            throws IOException, MediaException.Malformed, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                   InterruptedException {
        output.<MediaException.Malformed, MediaException.LimitExceeded, MediaException.CapacityExceeded>finish(
                this::complete, undoFinish());
        releaseSpool();
    }

    /**
     * Saves the state that {@link #complete()} changes.
     *
     * @return puts the muxer back to its state at the time of this call
     */
    private Runnable undoFinish() {
        return undo(false);
    }

    /**
     * Saves the state that {@link #complete()} changes or, whole, also what the packets, configurations and tags
     * written before the finish of a holding checkpoint change: the sample tables of every track, the state of every
     * encryptor, the media data written or spooled, and the tags.
     *
     * @param whole whether later packets, configurations and tags are taken back, too
     * @return puts the muxer back to its state at the time of this call
     */
    private Runnable undo(boolean whole) {
        var userData = this.userData;
        var xmpBox = this.xmpBox;
        var started = this.started;
        var largeOffsets = this.largeOffsets;
        var timecodeText = this.timecodeText;
        var timecodeTrack = this.timecodeTrack;
        var finished = this.finished;
        var chapterTrack = this.chapterTrack;
        var chapterDataOffset = this.chapterDataOffset;
        var timecodeDataOffset = this.timecodeDataOffset;
        var durationMicros = this.durationMicros;
        var dataSize = this.dataSize;
        var dataStart = this.dataStart;
        var plannedHeader = this.plannedHeader;
        var spool = this.spool;
        var spooled = spool == null ? null : spool.undo();
        var undone = new ArrayList<Runnable>();
        for (var text : textTracks) {
            undone.add(text.undo());
            var encryptor = encryptors.get(text.trackId());
            if (encryptor != null && !whole) {
                undone.add(encryptor.undo());
            }
        }
        if (whole) {
            for (var encryptor : encryptors.values()) {
                undone.add(encryptor.undo());
            }
        }
        for (var track : tracks) {
            var text = whole;
            for (var candidate : textTracks) {
                text |= candidate.trackId() == track.track.id();
            }
            undone.add(track.undo(text));
        }
        return () -> {
            this.userData = userData;
            this.xmpBox = xmpBox;
            this.started = started;
            this.largeOffsets = largeOffsets;
            this.timecodeText = timecodeText;
            this.timecodeTrack = timecodeTrack;
            this.finished = finished;
            this.chapterTrack = chapterTrack;
            this.chapterDataOffset = chapterDataOffset;
            this.timecodeDataOffset = timecodeDataOffset;
            this.durationMicros = durationMicros;
            this.dataSize = dataSize;
            this.dataStart = dataStart;
            this.plannedHeader = plannedHeader;
            if (this.spool != spool) {
                this.spool.close();
            }
            this.spool = spool;
            if (spooled != null) {
                spooled.run();
            }
            undone.forEach(Runnable::run);
        };
    }

    /**
     * Returns whether the finished file holds a declared track: one of sound that got no packet is left out when another
     * track has some.
     *
     * @param trackId the identifier of a declared track
     * @return {@code false} for a track that is left out
     */
    public boolean holds(int trackId) {
        return !omitted.contains(trackId);
    }

    private void complete()
            throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded {
        if (finished) {
            throw new IllegalStateException("the muxer is already finished");
        }
        if (timecodeText != null && !tracks.isEmpty()) {
            timecodeTrack = Mp4TimecodeTrack.of(timecodeText, timecodeRate());
        }
        for (var text : textTracks) {
            text.finish();
        }
        finished = true;
        var pending = new ArrayList<MuxTrack>();
        for (var track : tracks) {
            if (track.pendingSamples > 0) {
                pending.add(track);
            }
        }
        pending.sort(Comparator.comparingLong(track -> track.pendingStartMicros));
        for (var track : pending) {
            writeChunk(track);
        }
        var plans = new ArrayList<TrackPlan>();
        for (var track : tracks) {
            track.deriveDecodingTimes();
            if (track.count == 0 && track.kind() == TrackKind.AUDIO
                    && tracks.stream().anyMatch(other -> other.count > 0)) {
                // sound of which no packet came, as of a range before it begins
                omitted.add(track.track.id());
                continue;
            }
            plans.add(new TrackPlan(track));
        }
        var movieTimescale = movieTimescale();
        var movieDuration = 0L;
        for (var plan : plans) {
            plan.resolveEdits(movieTimescale);
            movieDuration = Math.max(movieDuration, plan.trackDuration);
            durationMicros = Math.max(durationMicros, Mp4Track.rescale(plan.trackDuration, movieTimescale, 1_000_000));
        }
        for (var plan : plans) {
            plan.boundSubtitles(movieDuration);
        }
        if (!chapters.isEmpty() && !tracks.isEmpty()) {
            chapterTrack = Mp4ChapterTrack.of(chapters, durationMicros);
            chapterDataOffset = dataSize;
            writeData(chapterTrack.data(), chapterTrack.dataLength());
        }
        if (timecodeTrack != null) {
            timecodeDataOffset = dataSize;
            var sample = timecodeTrack.sample();
            writeData(sample, sample.length);
        }
        if (planning) {
            plannedHeader = fastStartHeader(plans, movieTimescale);
        } else if (plannedHeader != null) {
            if (!Arrays.equals(plannedHeader, fastStartHeader(plans, movieTimescale))) {
                throw new MediaException.Malformed("the input changed while it was remuxed: the samples differ from "
                        + "those the header was planned from");
            }
        } else if (options.fastStart()) {
            finishFastStart(plans, movieTimescale);
        } else {
            finishProgressive(plans, movieTimescale);
        }
    }

    /**
     * Writes a fast-start file: {@code ftyp}, {@code moov}, then the spooled {@code mdat}.
     *
     * @param plans the track layouts
     * @param movieTimescale the movie timescale
     */
    private void finishFastStart(List<TrackPlan> plans, long movieTimescale)
            throws IOException, MediaException.CapacityExceeded {
        var header = fastStartHeader(plans, movieTimescale);
        write(0, header, 0, header.length);
        if (spool != null) {
            // read when the call is committed: finish() closes the spool after that
            output.copy(spool, 0, spool.size());
        }
    }

    /**
     * Serializes the {@code ftyp}, the {@code moov} and the {@code mdat} header of a fast-start
     * file whose media data directly follows them.
     *
     * @param plans the track layouts
     * @param movieTimescale the movie timescale
     * @return the header bytes
     */
    private byte[] fastStartHeader(List<TrackPlan> plans, long movieTimescale) throws MediaException.CapacityExceeded {
        var fileType = new BoxWriter(64);
        writeFileType(fileType);
        var mdatHeader = largeOffsets || 8 + dataSize > U32_MAX ? 16 : 8;
        var co64 = largeOffsets;
        var moov = buildMovie(plans, movieTimescale, 0, co64, fileType.size());
        var start = fileType.size() + moov.length + mdatHeader;
        if (!co64 && start + dataSize > U32_MAX) {
            co64 = true;
            moov = buildMovie(plans, movieTimescale, 0, true, fileType.size());
            start = fileType.size() + moov.length + mdatHeader;
        }
        moov = buildMovie(plans, movieTimescale, start, co64, fileType.size());
        var header = new BoxWriter(16);
        if (mdatHeader == 16) {
            header.u32(1);
            header.u32(BoxTypes.MDAT);
            header.u64(16 + dataSize);
        } else {
            header.u32(8 + dataSize);
            header.u32(BoxTypes.MDAT);
        }
        var result = new byte[fileType.size() + moov.length + header.size()];
        System.arraycopy(fileType.buffer(), 0, result, 0, fileType.size());
        System.arraycopy(moov, 0, result, fileType.size(), moov.length);
        System.arraycopy(header.buffer(), 0, result, fileType.size() + moov.length, header.size());
        return result;
    }

    /**
     * Completes a file without fast start: patches the {@code mdat} size and appends the
     * {@code moov}.
     *
     * @param plans the track layouts
     * @param movieTimescale the movie timescale
     */
    private void finishProgressive(List<TrackPlan> plans, long movieTimescale)
            throws IOException, MediaException.CapacityExceeded {
        if (dataStart < 0) {
            writeProgressiveHeader();
        }
        var header = new BoxWriter(16);
        if (largeOffsets || 8 + dataSize > U32_MAX) {
            header.u32(1);
            header.u32(BoxTypes.MDAT);
            header.u64(16 + dataSize);
            write(dataStart - 16, header.buffer(), 0, header.size());
        } else {
            header.u32(8 + dataSize);
            write(dataStart - 8, header.buffer(), 0, header.size());
        }
        var co64 = largeOffsets || dataStart + dataSize > U32_MAX;
        var moov = buildMovie(plans, movieTimescale, dataStart, co64, dataStart + dataSize);
        write(dataStart + dataSize, moov, 0, moov.length);
    }

    /**
     * Releases the spool of an unfinished fast-start file; the output is not closed.
     */
    @Override
    public void close() {
        output.close();
        releaseSpool();
        finished = true;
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
     * Returns the movie timescale: the audio timescale of an audio-only file, so edit lists trim
     * priming to the sample, and {@value #MOVIE_TIMESCALE} otherwise.
     *
     * @return the movie timescale
     */
    private long movieTimescale() {
        var timescale = 0L;
        for (var track : tracks) {
            if (track.kind() != TrackKind.AUDIO) {
                return MOVIE_TIMESCALE;
            }
            if (timescale == 0) {
                timescale = track.timescale;
            }
        }
        return timescale == 0 ? MOVIE_TIMESCALE : timescale;
    }

    /**
     * Writes the {@code ftyp} box of the configured brand and the {@code uuid} box of the XMP packet.
     *
     * @param writer the box writer of the output
     */
    private void writeFileType(BoxWriter writer) {
        writer.begin(BoxTypes.FTYP);
        if (options.brand() == Mp4MuxerOptions.Brand.M4A) {
            writer.u32(BoxTypes.M4A);
            writer.u32(0x200);
            writer.u32(BoxTypes.M4A);
            writer.u32(BoxTypes.ISOM);
            writer.u32(BoxTypes.ISO2);
            writer.u32(BoxTypes.MP42);
        } else if (options.brand() == Mp4MuxerOptions.Brand.QUICKTIME) {
            writer.u32(BoxTypes.QT);
            writer.u32(0x200);
            writer.u32(BoxTypes.QT);
        } else if (options.brand() == Mp4MuxerOptions.Brand.THREE_GPP) {
            writer.u32(BoxTypes.THREE_GP6);
            writer.u32(0x200);
            writer.u32(BoxTypes.THREE_GP6);
            writer.u32(BoxTypes.THREE_GP5);
            writer.u32(BoxTypes.THREE_GP4);
            writer.u32(BoxTypes.ISOM);
        } else {
            writer.u32(BoxTypes.ISOM);
            writer.u32(0x200);
            writer.u32(BoxTypes.ISOM);
            writer.u32(BoxTypes.ISO2);
            writer.u32(BoxTypes.AVC1);
            writer.u32(BoxTypes.MP41);
        }
        writer.end();
        writer.bytes(xmpBox);
    }

    /**
     * Serializes the {@code moov} box.
     *
     * @param plans the track layouts
     * @param movieTimescale the movie timescale
     * @param dataStart the file offset of the first media data byte
     * @param co64 whether chunk offsets are 64-bit
     * @param movieStart the file offset of the {@code moov}, which the sample auxiliary information it holds is
     * located from
     * @return the box bytes
     */
    private byte[] buildMovie(List<TrackPlan> plans, long movieTimescale, long dataStart, boolean co64,
                              long movieStart) throws MediaException.CapacityExceeded {
        var writer = new BoxWriter(4096);
        var duration = 0L;
        for (var plan : plans) {
            duration = Math.max(duration, plan.trackDuration);
        }
        writer.begin(BoxTypes.MOOV);
        var chapterId = tracks.size() + 1;
        var timecodeId = chapterTrack != null ? chapterId + 1 : chapterId;
        MovieHeaderWriter.writeMovieHeader(writer, movieTimescale, duration,
                timecodeTrack != null ? timecodeId + 1 : timecodeId);
        var media = false;
        for (var track : tracks) {
            media |= track.kind() == TrackKind.AUDIO || track.kind() == TrackKind.VIDEO;
        }
        var kinds = new ArrayList<TrackKind>();
        var described = new ArrayList<TrackTags>();
        for (var plan : plans) {
            kinds.add(plan.track.kind());
            described.add(tags.track(plan.track.track.id()).orElse(null));
        }
        var enabled = Mp4TrackMetadata.enabled(kinds, described);
        for (var index = 0; index < plans.size(); index++) {
            var plan = plans.get(index);
            var kind = plan.track.kind();
            var references = chapterTrack != null && (kind == TrackKind.AUDIO || kind == TrackKind.VIDEO
                    || !media && plan.track == tracks.getFirst());
            writeTrack(writer, plan, dataStart, co64, references ? chapterId : -1,
                    timecodeTrack != null && kind == TrackKind.VIDEO ? timecodeId : -1, enabled[index],
                    described.get(index), movieStart);
        }
        if (chapterTrack != null) {
            writer.bytes(chapterTrack.trak(chapterId, movieTimescale, dataStart + chapterDataOffset, co64));
        }
        if (timecodeTrack != null) {
            writer.bytes(timecodeTrack.trak(timecodeId, movieTimescale, duration, dataStart + timecodeDataOffset, co64));
        }
        if (!encryptors.isEmpty() || !protectionSystems.isEmpty()) {
            var used = new ArrayList<TrackEncryptor>();
            for (var track : tracks) {
                var encryptor = encryptors.get(track.track.id());
                if (encryptor != null) {
                    used.add(encryptor);
                }
            }
            TrackEncryptor.writeProtectionSystems(writer, options.encryption().orElse(null), used,
                    protectionSystems, true);
        }
        writer.bytes(userData);
        writer.end();
        return writer.toByteArray();
    }

    /**
     * Serializes one {@code trak} box.
     *
     * @param writer the box writer of the output
     * @param plan the track layout
     * @param dataStart the file offset of the first media data byte
     * @param co64 whether chunk offsets are 64-bit
     * @param chapterId the identifier of the chapter track the track references, or {@code -1}
     * @param timecodeId the identifier of the timecode track the track references, or {@code -1}
     * @param enabled whether the track is enabled
     * @param described the tags of the track, or {@code null}
     * @param movieStart the file offset of the {@code moov}
     */
    private void writeTrack(BoxWriter writer, TrackPlan plan, long dataStart, boolean co64, int chapterId,
                            int timecodeId, boolean enabled, TrackTags described, long movieStart)
            throws MediaException.CapacityExceeded
            {
        writer.begin(BoxTypes.TRAK);
        MovieHeaderWriter.writeTrackHeader(writer, plan.track, plan.trackDuration, enabled);
        if (timecodeId > 0) {
            writer.begin(BoxTypes.TREF);
            if (chapterId > 0) {
                writer.bytes(Mp4ChapterTrack.chapReference(chapterId));
            }
            writer.bytes(Mp4TimecodeTrack.reference(timecodeId));
            writer.end();
        } else if (chapterId > 0) {
            writer.bytes(Mp4ChapterTrack.trackReference(chapterId));
        }
        TrackGroup.writeAll(writer, plan.track.groups);
        if (plan.hasEdits) {
            writer.begin(BoxTypes.EDTS);
            var wideEdits = false;
            for (var index = 0; index < plan.editDurations.length; index++) {
                wideEdits |= plan.editDurations[index] > U32_MAX || plan.editTimes[index] > Integer.MAX_VALUE
                        || plan.editTimes[index] < -1;
            }
            writer.beginFull(BoxTypes.ELST, wideEdits ? 1 : 0, 0);
            writer.u32(plan.editDurations.length);
            for (var index = 0; index < plan.editDurations.length; index++) {
                MovieHeaderWriter.writeLength(writer, plan.editDurations[index], wideEdits);
                MovieHeaderWriter.writeLength(writer, plan.editTimes[index], wideEdits);
                writer.u32((plan.editRates[index] & 0xFFFF) << 16);
            }
            writer.end();
            writer.end();
        }
        var encryptor = encryptors.get(plan.track.track.id());
        MovieHeaderWriter.writeMedia(writer, plan.track, plan.mediaDuration,
                media -> writeSampleTable(media, plan, dataStart, co64, encryptor, movieStart));
        writeUserData(writer, described, plan.track.loudness);
        writer.end();
    }

    /**
     * Writes the {@code udta} box of a track: the boxes of its tags, then its loudness box; nothing when it has
     * neither.
     *
     * @param writer the box writer, inside the {@code trak}
     * @param described the tags of the track, or {@code null}
     * @param loudness the loudness entries of the track
     */
    static void writeUserData(BoxWriter writer, TrackTags described, List<Loudness> loudness) {
        byte[] tags;
        try {
            tags = described == null ? new byte[0] : Mp4TrackMetadata.userData(described);
        } catch (MediaException exception) {
            throw new AssertionError("setTags checked the track tags", exception);
        }
        if (loudness.isEmpty()) {
            writer.bytes(tags);
            return;
        }
        writer.begin(BoxTypes.UDTA);
        if (tags.length > 8) {
            writer.bytes(Arrays.copyOfRange(tags, 8, tags.length));
        }
        Loudness.writeAll(writer, loudness);
        writer.end();
    }

    /**
     * Serializes the {@code stbl} box of a track.
     *
     * @param writer the box writer of the output
     * @param plan the track layout
     * @param dataStart the file offset of the first media data byte
     * @param co64 whether chunk offsets are 64-bit
     * @param encryptor the encryptor of the track, or {@code null} for a clear track
     * @param movieStart the file offset of the {@code moov}
     */
    private void writeSampleTable(BoxWriter writer, TrackPlan plan, long dataStart, boolean co64,
                                  TrackEncryptor encryptor, long movieStart) {
        var track = plan.track;
        var count = track.count;
        writer.begin(BoxTypes.STBL);
        writer.beginFull(BoxTypes.STSD, 0, 0);
        writer.u32(1 + track.extraConfigs.size());
        for (var description = 0; description <= track.extraConfigs.size(); description++) {
            if (encryptor == null) {
                var start = writer.size();
                SampleEntryWriter.write(writer, plan, description);
                SampleEntryWriter.writeBitRate(writer, start, plan);
            } else {
                var entry = new BoxWriter(512);
                SampleEntryWriter.write(entry, plan, description);
                SampleEntryWriter.writeBitRate(entry, 0, plan);
                writer.bytes(encryptor.protectEntry(entry.toByteArray(), track.kind() == TrackKind.VIDEO));
            }
        }
        writer.end();
        if (track.pcmFrameBytes > 0) {
            writePcmTables(writer, track, dataStart, co64);
            writer.end();
            return;
        }

        writer.beginFull(BoxTypes.STTS, 0, 0);
        var runsPosition = writer.size();
        writer.u32(0);
        var runs = 0;
        for (var index = 0; index < count; ) {
            var delta = Math.min(plan.durations[index], U32_MAX);
            var end = index + 1;
            while (end < count && Math.min(plan.durations[end], U32_MAX) == delta) {
                end++;
            }
            writer.u32(end - index);
            writer.u32(delta);
            runs++;
            index = end;
        }
        writer.patch32(runsPosition, runs);
        writer.end();

        if (plan.hasCompositionOffsets) {
            writer.beginFull(BoxTypes.CTTS, plan.negativeCompositionOffsets ? 1 : 0, 0);
            runsPosition = writer.size();
            writer.u32(0);
            runs = 0;
            for (var index = 0; index < count; ) {
                var offset = compositionOffset(plan, index);
                var end = index + 1;
                while (end < count && compositionOffset(plan, end) == offset) {
                    end++;
                }
                writer.u32(end - index);
                writer.u32(offset & U32_MAX);
                runs++;
                index = end;
            }
            writer.patch32(runsPosition, runs);
            writer.end();
        }

        if (!plan.allKeyframes) {
            writer.beginFull(BoxTypes.STSS, 0, 0);
            var keys = 0;
            for (var index = 0; index < count; index++) {
                if (track.keyframes[index]) {
                    keys++;
                }
            }
            writer.u32(keys);
            for (var index = 0; index < count; index++) {
                if (track.keyframes[index]) {
                    writer.u32(index + 1);
                }
            }
            writer.end();
        }

        writer.beginFull(BoxTypes.STSC, 0, 0);
        runsPosition = writer.size();
        writer.u32(0);
        runs = 0;
        var previous = -1;
        var previousEntry = -1;
        for (var chunk = 0; chunk < track.chunkCount; chunk++) {
            if (track.chunkSamples[chunk] != previous || track.chunkEntries[chunk] != previousEntry) {
                previous = track.chunkSamples[chunk];
                previousEntry = track.chunkEntries[chunk];
                writer.u32(chunk + 1);
                writer.u32(previous);
                writer.u32(previousEntry + 1);
                runs++;
            }
        }
        writer.patch32(runsPosition, runs);
        writer.end();

        writer.beginFull(BoxTypes.STSZ, 0, 0);
        var constant = count > 0 ? track.sizes[0] : 0;
        for (var index = 1; index < count && constant != 0; index++) {
            if (track.sizes[index] != constant) {
                constant = 0;
            }
        }
        writer.u32(constant);
        writer.u32(count);
        if (constant == 0) {
            for (var index = 0; index < count; index++) {
                writer.u32(track.sizes[index]);
            }
        }
        writer.end();

        writeChunkOffsets(writer, track, dataStart, co64);
        if (track.subsampledCount > 0) {
            TtmlEntries.writeSubsampleBox(writer, track.subsampled, track.subsampleSizes, track.subsampledCount);
        }
        if (encryptor != null) {
            encryptor.writeSampleTableBoxes(writer, movieStart);
        }
        writer.end();
    }


    /**
     * Writes the {@code stco} or {@code co64} box of a track.
     *
     * @param writer the box writer, inside the {@code stbl} box
     * @param track the track whose chunks are listed
     * @param dataStart the file offset of the first media data byte
     * @param co64 whether chunk offsets are 64-bit
     */
    private static void writeChunkOffsets(BoxWriter writer, MuxTrack track, long dataStart, boolean co64) {
        writer.beginFull(co64 ? BoxTypes.CO64 : BoxTypes.STCO, 0, 0);
        writer.u32(track.chunkCount);
        for (var chunk = 0; chunk < track.chunkCount; chunk++) {
            var offset = dataStart + track.chunkOffsets[chunk];
            if (co64) {
                writer.u64(offset);
            } else {
                writer.u32(offset);
            }
        }
        writer.end();
    }

    /**
     * Writes the timing, chunk and size tables of a PCM track, which store one frame per sample:
     * every sample lasts one tick of the sampling-rate timescale and has the frame size, and each
     * chunk counts the frames of the packets it holds.
     *
     * @param writer the box writer, inside the {@code stbl} box after the {@code stsd}
     * @param track the PCM track
     * @param dataStart the file offset of the first media data byte
     * @param co64 whether chunk offsets are 64-bit
     */
    private static void writePcmTables(BoxWriter writer, MuxTrack track, long dataStart, boolean co64) {
        var frameBytes = track.pcmFrameBytes;
        writer.beginFull(BoxTypes.STTS, 0, 0);
        writer.u32(track.pcmFrames > 0 ? 1 : 0);
        if (track.pcmFrames > 0) {
            writer.u32(track.pcmFrames);
            writer.u32(1);
        }
        writer.end();

        writer.beginFull(BoxTypes.STSC, 0, 0);
        var runsPosition = writer.size();
        writer.u32(0);
        var runs = 0;
        var previous = -1L;
        var previousEntry = -1;
        var packet = 0;
        for (var chunk = 0; chunk < track.chunkCount; chunk++) {
            var frames = 0L;
            for (var index = 0; index < track.chunkSamples[chunk]; index++) {
                frames += track.sizes[packet++] / frameBytes;
            }
            if (frames != previous || track.chunkEntries[chunk] != previousEntry) {
                previous = frames;
                previousEntry = track.chunkEntries[chunk];
                writer.u32(chunk + 1);
                writer.u32(frames);
                writer.u32(previousEntry + 1);
                runs++;
            }
        }
        writer.patch32(runsPosition, runs);
        writer.end();

        writer.beginFull(BoxTypes.STSZ, 0, 0);
        writer.u32(frameBytes);
        writer.u32(track.pcmFrames);
        writer.end();
        writeChunkOffsets(writer, track, dataStart, co64);
    }

    /**
     * Returns the composition offset of a sample, clamped to 32 bits.
     *
     * @param plan the layout of the track holding the sample
     * @param index the sample index
     * @return {@code pts - dts}, less what every sample of the track has
     */
    private static int compositionOffset(TrackPlan plan, int index) {
        var offset = plan.track.pts[index] - plan.track.dts[index] - plan.sharedOffset;
        return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, offset));
    }

    /**
     * Holds the derived layout of one track: durations, edit list and the flags that decide
     * which optional tables are written.
     */
    static final class TrackPlan {
        /**
         * The track.
         */
        final MuxTrack track;

        /**
         * The duration of each sample in media timescale units.
         */
        final long[] durations;

        /**
         * The sum of the sample durations.
         */
        final long mediaDuration;

        /**
         * Whether any sample's presentation timestamp differs from its decoding timestamp.
         */
        final boolean hasCompositionOffsets;

        /**
         * Whether any composition offset is negative.
         */
        final boolean negativeCompositionOffsets;

        /**
         * Whether every sample is a sync sample.
         */
        final boolean allKeyframes;

        /**
         * The composition offset left out of the sample table ({@link #sharedOffset(MuxTrack)}).
         */
        final long sharedOffset;

        /**
         * Whether the track gets an edit list.
         */
        boolean hasEdits;

        /**
         * The duration of each edit, in movie timescale units.
         */
        long[] editDurations = new long[0];

        /**
         * The media time of each edit in media timescale units, {@code -1} for an empty edit.
         */
        long[] editTimes = new long[0];

        /**
         * The integer media rate of each edit.
         */
        int[] editRates = new int[0];

        /**
         * The track duration in movie timescale units.
         */
        long trackDuration;

        /**
         * Returns the composition offset every packet of an audio track has at least. It is part of the time the sound
         * starts at, which the edit list tells: stored for each sample as well, readers would count it twice. What the
         * first packet alone has above it, as in some files, stays in the sample table.
         *
         * @param track the track the plan describes
         * @return the offset in media timescale units, 0 for a track of another kind or with an edit list of its own
         */
        private static long sharedOffset(MuxTrack track) {
            if (track.kind() != TrackKind.AUDIO || track.edits != null || track.count == 0) {
                return 0;
            }
            var offset = Long.MAX_VALUE;
            for (var index = 0; index < track.count; index++) {
                offset = Math.min(offset, track.pts[index] - track.dts[index]);
            }
            return offset;
        }

        /**
         * Derives the sample durations and table flags of a track.
         *
         * @param track the track the plan describes
         */
        TrackPlan(MuxTrack track) {
            this.track = track;
            this.durations = track.durations();
            this.sharedOffset = sharedOffset(track);
            var total = 0L;
            var composition = false;
            var negative = false;
            var keys = true;
            for (var index = 0; index < track.count; index++) {
                total += durations[index];
                var offset = track.pts[index] - track.dts[index] - sharedOffset;
                composition |= offset != 0;
                negative |= offset < 0;
                keys &= track.keyframes[index];
            }
            this.mediaDuration = total;
            this.hasCompositionOffsets = composition;
            this.negativeCompositionOffsets = negative;
            this.allKeyframes = keys;
        }

        /**
         * Derives the edit list and the track duration.
         *
         * @param movieTimescale the movie timescale
         */
        void resolveEdits(long movieTimescale) {
            if (track.count == 0) {
                trackDuration = 0;
                return;
            }
            if (track.edits != null) {
                useEdits(movieTimescale);
                return;
            }
            var firstDts = track.dts[0];
            var minPts = Long.MAX_VALUE;
            for (var index = 0; index < track.count; index++) {
                minPts = Math.min(minPts, track.pts[index]);
            }
            long start;
            long presentationEnd;
            long mediaTime;
            if (track.kind() == TrackKind.AUDIO) {
                var firstPts = firstDts + sharedOffset;
                start = Math.max(firstPts, 0);
                // packets that start before zero (Ogg Opus) already account for the priming
                mediaTime = Math.max(track.priming(), start - firstPts);
                presentationEnd = start + (mediaDuration - mediaTime);
            } else {
                start = Math.max(minPts, 0);
                mediaTime = start - firstDts;
                presentationEnd = track.presentationEnd(durations);
            }
            mediaTime = Math.max(mediaTime, 0);
            var whole = true;
            var declared = PlayedLength.end(track.track);
            if (declared > 0) {
                var declaredEnd = track.toMedia(declared);
                if (declaredEnd > start
                        && declaredEnd + track.toMedia(PlayedLength.rounding(track.track)) < presentationEnd) {
                    presentationEnd = declaredEnd;
                    whole = false;
                }
            }
            var segmentMedia = Math.max(presentationEnd - start, 0);
            // pictures behind the end may leave the edit as long as the samples together, which still hides them
            hasEdits = start > 0 || mediaTime != 0 || segmentMedia != mediaDuration || !whole;
            var emptyEdit = Mp4Track.rescale(start, track.timescale, movieTimescale);
            var segment = whole ? covering(segmentMedia, track.timescale, movieTimescale)
                    : Mp4Track.rescale(segmentMedia, track.timescale, movieTimescale);
            trackDuration = hasEdits ? emptyEdit + segment : Mp4Track.rescale(mediaDuration, track.timescale, movieTimescale);
            if (hasEdits && segment == 0) {
                hasEdits = false;
                trackDuration = Mp4Track.rescale(mediaDuration, track.timescale, movieTimescale);
            }
            if (hasEdits && emptyEdit > 0) {
                editDurations = new long[]{emptyEdit, segment};
                editTimes = new long[]{-1, mediaTime};
                editRates = new int[]{1, 1};
            } else if (hasEdits) {
                editDurations = new long[]{segment};
                editTimes = new long[]{mediaTime};
                editRates = new int[]{1};
            }
        }

        /**
         * Converts a duration to a coarser timescale without cutting it: an edit that plays to the end of the media and
         * is rounded down ends before the last samples, which players that follow it drop.
         *
         * @param value the duration
         * @param from the source timescale
         * @param to the target timescale
         * @return the duration, rounded up
         */
        static long covering(long value, long from, long to) {
            var nearest = Mp4Track.rescale(value, from, to);
            return Mp4Track.rescale(nearest, to, from) < value ? nearest + 1 : nearest;
        }

        /**
         * Gives a subtitle track without an edit list that ends before the movie an edit covering
         * its media, so that readers do not extend its last sample to the end of the movie.
         *
         * @param movieDuration the movie duration, in movie timescale units
         */
        void boundSubtitles(long movieDuration) {
            if (track.kind() != TrackKind.DATA || hasEdits || trackDuration <= 0 || trackDuration >= movieDuration) {
                return;
            }
            hasEdits = true;
            editDurations = new long[]{trackDuration};
            editTimes = new long[]{0};
            editRates = new int[]{1};
        }

        /**
         * Converts the edit list the caller set to the movie and media timescales: an edit's media
         * time is a presentation timestamp, which becomes a composition time measured from the
         * track's first decoding timestamp.
         *
         * @param movieTimescale the movie timescale
         */
        private void useEdits(long movieTimescale) {
            var count = track.edits[0].length;
            editDurations = new long[count];
            editTimes = new long[count];
            editRates = new int[count];
            var elapsed = 0L;
            var written = 0L;
            for (var index = 0; index < count; index++) {
                elapsed += track.toMedia(track.edits[0][index]);
                var end = Mp4Track.rescale(elapsed, track.timescale, movieTimescale);
                editDurations[index] = Math.max(0, end - written);
                written = end;
                var time = track.edits[1][index];
                editTimes[index] = time < 0 ? -1 : Math.max(0, track.toMedia(time) - track.dts[0]);
                editRates[index] = (int) track.edits[2][index];
            }
            hasEdits = count > 0;
            trackDuration = hasEdits ? written : Mp4Track.rescale(mediaDuration, track.timescale, movieTimescale);
        }
    }
}
