package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.container.EventMessage;
import com.github.auties00.smalt.internal.check.Checks;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.TagMode;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Holds the settings of a {@link Packager}: the manifests written, the segment format, the segment
 * duration and the file layout. Instances are immutable and thread-safe; create them with
 * {@link #builder()} or a preset such as {@link #hls()}.
 */
public final class PackagingOptions {
    /**
     * Enumerates the segment formats.
     */
    public enum SegmentFormat {
        /**
         * MPEG-2 transport stream segments ({@code .ts}), audio and video of a rendition muxed
         * together. HLS only.
         */
        MPEG_TS,

        /**
         * CMAF segments: one fragmented MP4 track per stream, an initialization segment
         * ({@code _init.mp4}) and media segments ({@code .m4s}).
         */
        CMAF,

        /**
         * HLS packed audio (RFC 8216 clause 3.4): each audio stream in segments of its own coded frames, AAC in
         * ADTS framing ({@code .aac}), MP3 ({@code .mp3}), AC-3 ({@code .ac3}) or E-AC-3 ({@code .ec3}), each
         * segment opening with an ID3 tag whose {@code com.apple.streaming.transportStreamTimestamp} frame holds the
         * MPEG-2 timestamp of its first frame; video in transport stream segments of its own ({@code .ts}), with a
         * variant's audio as its audio group. With {@link PackagingEncryption.Method#SAMPLE_AES} the frames are
         * encrypted as Apple's "MPEG-2 Stream Encryption Format for HTTP Live Streaming" defines for packed audio
         * (AAC, AC-3 and E-AC-3 only), and each tag also holds the audio setup information. HLS only.
         */
        PACKED_AUDIO,

        /**
         * WebM segments, as the WebM Project's DASH guidelines lay them out: one track per stream, an
         * initialization segment ({@code _init.webm}: the EBML header and the segment's {@code Info} and
         * {@code Tracks}) and media segments ({@code .webm}) of whole clusters, each opening with a key frame; VP8,
         * VP9, AV1, Opus and Vorbis. With {@link PackagingOptions#segmentIndex()} each stream is one file whose
         * {@code Cues} index its segments, the WebM on-demand profile.
         * {@link PackagingEncryption.Method#SAMPLE_AES_CTR} encrypts the frames as the WebM encryption format does
         * (AES-CTR, {@code ContentEncKeyID}). Subtitle renditions stay CMAF text tracks. DASH only.
         */
        WEBM
    }

    /**
     * Enumerates the timelines of a presentation.
     */
    public enum Presentation {
        /**
         * Video on demand: the manifests are written once, complete, after the last segment (HLS
         * {@code EXT-X-PLAYLIST-TYPE:VOD}, a static DASH manifest).
         */
        ON_DEMAND,

        /**
         * An event: the manifests are written after every segment and list every segment written so far, so that
         * players start while the presentation is still being packaged (HLS {@code EXT-X-PLAYLIST-TYPE:EVENT}, a
         * dynamic DASH manifest); the end of the presentation completes them.
         */
        EVENT,

        /**
         * A live presentation with a sliding window: the manifests are written after every segment and list the
         * last {@link PackagingOptions#windowSegments()} segments (HLS playlists without a playlist type whose
         * {@code EXT-X-MEDIA-SEQUENCE} advances, a dynamic DASH manifest with a {@code timeShiftBufferDepth}); the
         * end of the presentation completes them.
         */
        LIVE
    }

    /**
     * Enumerates how the {@link PackagingOptions#events() events} of a presentation reach players.
     */
    public enum EventDelivery {
        /**
         * In the manifests: in the DASH manifest, an {@code EventStream} element (ISO/IEC 23009-1 clause 5.10.2) per
         * scheme, value and timescale in the period each event falls in; in the HLS media playlists of a presentation
         * with a {@link PackagingOptions#programDateTime() program date and time}, an {@code EXT-X-DATERANGE} tag
         * (rfc8216bis clause 4.4.5.1) per event, starting at the program date and time of its presentation time.
         *
         * <p>A date range's {@code ID} is the event's scheme, value and identifier; its {@code CLASS} the scheme, its
         * {@code DURATION} the event's known duration. SCTE-35 splice information ({@code urn:scte:scte35:2013:bin})
         * maps as clause 4.4.5.1.1 asks: a {@code splice_insert} out of the network to {@code SCTE35-OUT} (with the
         * duration as {@code PLANNED-DURATION}), one back into the network to {@code SCTE35-IN} under the
         * {@code ID} and {@code START-DATE} of the {@code SCTE35-OUT} of the same {@code splice_event_id}, with the
         * break's {@code DURATION}, and every other command to {@code SCTE35-CMD}; the {@code ID} of a
         * {@code splice_insert} break is {@code splice-}, its {@code splice_event_id}, a hyphen and the event
         * identifier of its {@code SCTE35-OUT}, and that of another command {@code scte35-} and the event
         * identifier. Other events carry their value
         * in an {@code X-EVENT-VALUE} attribute and their message data, in hexadecimal, in {@code X-EVENT-DATA}. A
         * live playlist lists the date ranges that end at or after the start of its window.
         */
        MANIFEST,

        /**
         * In the segments: a version 1 {@code emsg} box (ISO/IEC 23009-1 clause 5.10.3.3, ISO/IEC 23000-19 clause
         * 7.4.5) before the {@code moof} of the CMAF segment each event falls in, in every video stream (every audio
         * stream when there is no video), whose DASH adaptation sets declare the scheme in an
         * {@code InbandEventStream}. Transport stream segments carry SCTE-35 splice information
         * ({@code urn:scte:scte35:2013:bin}) in an SCTE 35 stream ({@code stream_type 0x86}) and ID3 timed metadata
         * ({@code https://aomedia.org/emsg/ID3} or {@code https://developer.apple.com/streaming/emsg-id3}) in an ID3
         * timed metadata stream ({@code stream_type 0x15}) of the same streams, each event before the first packet
         * whose decoding time reaches its presentation time; they carry no other scheme.
         */
        IN_BAND
    }

    /**
     * The default nominal segment duration, in microseconds: six seconds, the target duration the HLS
     * authoring guidelines recommend.
     */
    public static final long DEFAULT_SEGMENT_MICROS = 6_000_000;

    /**
     * The default number of segments of a live window: six, so that the window lasts at least three target durations,
     * as RFC 8216 clause 6.2.2 requires, even when segments are half the target duration.
     */
    public static final int DEFAULT_WINDOW_SEGMENTS = 6;

    /**
     * The options of {@link #hls()}.
     */
    private static final PackagingOptions HLS = new PackagingOptions(true, false, SegmentFormat.MPEG_TS,
            DEFAULT_SEGMENT_MICROS, false, false, "master.m3u8", "manifest.mpd", TagMode.COPY, null, null,
            Presentation.ON_DEMAND, DEFAULT_WINDOW_SEGMENTS, false, null, false, 0, List.of(), EventDelivery.MANIFEST,
            List.of(), List.of(), 0, List.of(), null, List.of());

    /**
     * The options of {@link #hlsCmaf()}.
     */
    private static final PackagingOptions HLS_CMAF = HLS.toBuilder().segmentFormat(SegmentFormat.CMAF).build();

    /**
     * The options of {@link #dash()}.
     */
    private static final PackagingOptions DASH = HLS.toBuilder().hls(false).dash(true)
            .segmentFormat(SegmentFormat.CMAF).build();

    /**
     * The options of {@link #cmaf()}.
     */
    private static final PackagingOptions CMAF = HLS.toBuilder().dash(true).segmentFormat(SegmentFormat.CMAF).build();

    /**
     * The options of {@link #hlsPackedAudio()}.
     */
    private static final PackagingOptions HLS_PACKED_AUDIO = HLS.toBuilder()
            .segmentFormat(SegmentFormat.PACKED_AUDIO).build();

    /**
     * The options of {@link #dashWebm()}.
     */
    private static final PackagingOptions DASH_WEBM = DASH.toBuilder().segmentFormat(SegmentFormat.WEBM).build();

    /**
     * The options of {@link #dashOnDemand()}.
     */
    private static final PackagingOptions DASH_ON_DEMAND = DASH.toBuilder().byteRanges(true).segmentIndex(true).build();

    private final boolean hls;
    private final boolean dash;
    private final SegmentFormat segmentFormat;
    private final long segmentMicros;
    private final boolean byteRanges;
    private final boolean segmentIndex;
    private final String masterPlaylistName;
    private final String manifestName;
    private final TagMode tagMode;

    /**
     * The tags of {@link TagMode#REPLACE} and {@link TagMode#MERGE}, or {@code null}.
     */
    private final MediaTags tags;

    /**
     * The encryption, or {@code null} for clear segments.
     */
    private final PackagingEncryption encryption;

    private final Presentation presentation;
    private final int windowSegments;
    private final boolean removeExpiredSegments;

    /**
     * The wall-clock time of media time zero, or {@code null} for none.
     */
    private final Instant programDateTime;

    private final boolean trickPlay;

    /**
     * The declared target duration in seconds, or 0 to derive it from the segments.
     */
    private final int targetDuration;
    private final List<EventMessage> events;
    private final EventDelivery eventDelivery;
    private final List<Long> periodStarts;
    private final List<Preselection> preselections;

    /**
     * The duration of low-latency parts in microseconds, or 0 for whole segments only.
     */
    private final long partMicros;
    private final List<SessionData> sessionData;

    /**
     * The content steering, or {@code null} for none.
     */
    private final ContentSteering contentSteering;
    private final List<TimeSource> timeSources;

    private PackagingOptions(boolean hls, boolean dash, SegmentFormat segmentFormat, long segmentMicros,
                             boolean byteRanges, boolean segmentIndex, String masterPlaylistName, String manifestName,
                             TagMode tagMode, MediaTags tags, PackagingEncryption encryption, Presentation presentation,
                             int windowSegments, boolean removeExpiredSegments, Instant programDateTime,
                             boolean trickPlay, int targetDuration, List<EventMessage> events,
                             EventDelivery eventDelivery, List<Long> periodStarts, List<Preselection> preselections,
                             long partMicros, List<SessionData> sessionData, ContentSteering contentSteering,
                             List<TimeSource> timeSources) {
        this.hls = hls;
        this.dash = dash;
        this.segmentFormat = segmentFormat;
        this.segmentMicros = segmentMicros;
        this.byteRanges = byteRanges;
        this.segmentIndex = segmentIndex;
        this.masterPlaylistName = masterPlaylistName;
        this.manifestName = manifestName;
        this.tagMode = tagMode;
        this.tags = tags;
        this.encryption = encryption;
        this.presentation = presentation;
        this.windowSegments = windowSegments;
        this.removeExpiredSegments = removeExpiredSegments;
        this.programDateTime = programDateTime;
        this.trickPlay = trickPlay;
        this.targetDuration = targetDuration;
        this.events = events;
        this.eventDelivery = eventDelivery;
        this.periodStarts = periodStarts;
        this.preselections = preselections;
        this.partMicros = partMicros;
        this.sessionData = sessionData;
        this.contentSteering = contentSteering;
        this.timeSources = timeSources;
    }

    /**
     * Returns HLS with MPEG transport stream segments, the most compatible layout.
     *
     * @return the options
     */
    public static PackagingOptions hls() {
        return HLS;
    }

    /**
     * Returns HLS with CMAF (fragmented MP4) segments.
     *
     * @return the options
     */
    public static PackagingOptions hlsCmaf() {
        return HLS_CMAF;
    }

    /**
     * Returns HLS with packed audio segments for audio and transport stream segments for video (see
     * {@link SegmentFormat#PACKED_AUDIO}).
     *
     * @return the options
     */
    public static PackagingOptions hlsPackedAudio() {
        return HLS_PACKED_AUDIO;
    }

    /**
     * Returns DASH with CMAF segments.
     *
     * @return the options
     */
    public static PackagingOptions dash() {
        return DASH;
    }

    /**
     * Returns DASH with WebM segments (see {@link SegmentFormat#WEBM}).
     *
     * @return the options
     */
    public static PackagingOptions dashWebm() {
        return DASH_WEBM;
    }

    /**
     * Returns HLS and DASH over one set of CMAF segments.
     *
     * @return the options
     */
    public static PackagingOptions cmaf() {
        return CMAF;
    }

    /**
     * Returns a DASH manifest of the on-demand profile (ISO/IEC 23009-1 clause 8.3): CMAF streams,
     * each one file opening with a single {@code sidx}, addressed by a {@code SegmentBase}.
     *
     * @return the options
     */
    public static PackagingOptions dashOnDemand() {
        return DASH_ON_DEMAND;
    }

    /**
     * Returns a builder initialized with {@link #hls()}.
     *
     * @return the builder
     */
    public static Builder builder() {
        return new Builder(HLS);
    }

    /**
     * {@return a builder initialized with these options}
     */
    public Builder toBuilder() {
        return new Builder(this);
    }

    /**
     * {@return whether an HLS master playlist and media playlists are written; {@code true} in
     * {@link #hls()}}
     */
    public boolean hlsEnabled() {
        return hls;
    }

    /**
     * {@return whether a DASH manifest is written, which needs {@link SegmentFormat#CMAF} or {@link SegmentFormat#WEBM}
     * segments; {@code false} in {@link #hls()}}
     */
    public boolean dashEnabled() {
        return dash;
    }

    /**
     * {@return the segment format; {@link SegmentFormat#MPEG_TS} in {@link #hls()}}
     */
    public SegmentFormat segmentFormat() {
        return segmentFormat;
    }

    /**
     * {@return the nominal segment duration, in microseconds; positive; {@link #DEFAULT_SEGMENT_MICROS} in every
     * preset}
     *
     * <p>A segment of video ends at the first key frame after it lasts this long, and a segment of audio alone at
     * the first frame. With {@link #hlsEnabled() HLS}, a segment must also fit the {@link #targetDuration() target
     * duration}: a video segment ends earlier, at the last key frame before the target plus half a second, when the
     * next key frame would come later, and an audio segment before the frame that would take it there. Without HLS,
     * segments may run longer when key frames are sparse.
     */
    public long segmentMicros() {
        return segmentMicros;
    }

    /**
     * {@return whether each stream is written as one file whose segments the manifests address by byte
     * range; {@code false} in {@link #hls()}}
     */
    public boolean byteRanges() {
        return byteRanges;
    }

    /**
     * {@return whether each stream's file is indexed by a single segment index, which needs {@link #byteRanges()}
     * and CMAF or WebM segments; {@code false} in {@link #hls()}}
     *
     * <p>A CMAF file opens with a {@code sidx} indexing its fragments, and the DASH manifest addresses it with a
     * {@code SegmentBase} (the ISO/IEC 23009-1 on-demand profile), while HLS playlists keep their byte ranges. A
     * WebM file ends with the {@code Cues} of its segments' clusters, which the {@code SegmentBase} names as its
     * index (the WebM on-demand profile).
     */
    public boolean segmentIndex() {
        return segmentIndex;
    }

    /**
     * {@return the file name of the HLS master playlist, with no path separator; {@code master.m3u8} by
     * default}
     */
    public String masterPlaylistName() {
        return masterPlaylistName;
    }

    /**
     * {@return the file name of the DASH manifest, with no path separator; {@code manifest.mpd} by
     * default}
     */
    public String manifestName() {
        return manifestName;
    }

    /**
     * {@return which tags, attached pictures, chapters and track tags each rendition's segments carry;
     * {@link TagMode#COPY}, the rendition's, by default}
     *
     * <p>The tags are on the terms of each rendition's input and mapped as {@link TagMode} describes. A CMAF
     * initialization segment (or single file) stores the tags, pictures and chapters, and the track tags of its
     * track; transport stream segments store the track names and some audio dispositions only.
     */
    public TagMode tagMode() {
        return tagMode;
    }

    /**
     * {@return the tags {@link TagMode#REPLACE} writes or {@link TagMode#MERGE} merges into each rendition's, or
     * empty for the other modes; empty by default}
     */
    public Optional<MediaTags> tags() {
        return Optional.ofNullable(tags);
    }

    /**
     * {@return the encryption of the segments, or empty for clear segments; empty by default}
     *
     * <p>The HLS media playlists then carry an {@code EXT-X-KEY} tag after the initialization segment's
     * {@code EXT-X-MAP} (RFC 8216 clause 4.3.2.4) with the method, the key URI, the initialization vector the method
     * signals and the key format, and the DASH manifest of {@code cbcs} or {@code cenc} CMAF segments declares the
     * scheme and the default key identifier in a {@code ContentProtection} element of the
     * {@code urn:mpeg:dash:mp4protection:2011} scheme in each adaptation set, followed by the W3C Clear Key one
     * ({@code urn:uuid:e2719d58-a985-b3c9-781a-b030af78d30e}). {@link PackagingEncryption} describes each method.
     */
    public Optional<PackagingEncryption> encryption() {
        return Optional.ofNullable(encryption);
    }

    /**
     * {@return the timeline of the presentation; {@link Presentation#ON_DEMAND} in every preset}
     *
     * <p>An event or live presentation rewrites each media playlist after each of its segments, the DASH manifest
     * after every segment, and the master playlist once every stream has a segment and again at the end; a
     * {@link PackageOutput} that serves the files replaces a file whenever it is opened again. The HLS target
     * duration of a growing playlist never changes (RFC 8216 clause 4.3.3.1): it is {@link #targetDuration()}, or
     * the segment duration rounded to whole seconds. The dynamic DASH manifest declares its
     * {@code availabilityStartTime} at {@link #programDateTime()}, or at the time packaging started without one,
     * and a {@code publishTime} of that time plus the media time reached, so it describes the presentation as a live
     * source producing it in real time would; its {@code UTCTiming} gives that publish time, or names the
     * {@link #timeSources()}.
     */
    public Presentation presentation() {
        return presentation;
    }

    /**
     * {@return the number of segments a {@link Presentation#LIVE} window lists, at least 1;
     * {@link #DEFAULT_WINDOW_SEGMENTS} by default}
     *
     * <p>The window grows past this number when that is needed to last three target durations (RFC 8216 clause
     * 6.2.2).
     */
    public int windowSegments() {
        return windowSegments;
    }

    /**
     * {@return whether the segment files a {@link Presentation#LIVE} window no longer lists are deleted through
     * {@link PackageOutput#delete(String)}, once the window has moved by its own length and one more segment past
     * them, so that players holding an older playlist still find them (RFC 8216 clause 6.2.2: for the duration of
     * the segment plus that of the playlist); {@code false} by default}
     *
     * <p>The transport stream segment whose program tables an I-frame playlist names as its {@code EXT-X-MAP} is
     * kept.
     */
    public boolean removeExpiredSegments() {
        return removeExpiredSegments;
    }

    /**
     * {@return the wall-clock time of media time zero, or empty for none; empty by default}
     *
     * <p>Each HLS media segment then carries an {@code EXT-X-PROGRAM-DATE-TIME} tag with this time plus its start,
     * and a dynamic DASH manifest takes it as its {@code availabilityStartTime}.
     */
    public Optional<Instant> programDateTime() {
        return Optional.ofNullable(programDateTime);
    }

    /**
     * {@return whether trick play (fast forward, rewind and scrubbing thumbnails) is described; {@code false} by
     * default}
     *
     * <p>HLS gets an I-frame playlist ({@code EXT-X-I-FRAME-STREAM-INF}, RFC 8216 clause 4.3.4.3) per video stream,
     * whose byte ranges address the key frames of its segments: every key frame of transport stream segments, the
     * first of each CMAF segment. DASH gets a trick-play adaptation set per video adaptation set (DASH-IF IOP clause
     * 3.2.9: an {@code EssentialProperty} of the {@code http://dashif.org/guidelines/trickmode} scheme naming the
     * video adaptation set), whose CMAF segments hold the key frames only, each lasting until the next.
     */
    public boolean trickPlay() {
        return trickPlay;
    }

    /**
     * {@return the HLS target duration ({@code EXT-X-TARGETDURATION}) every media and I-frame playlist declares, in
     * seconds, or empty to derive it; empty by default}
     *
     * <p>Every playlist of a presentation declares one target (RFC 8216 clause 6.2.4), which never changes during an
     * event or live presentation (clause 6.2.1). Without a declared target, the playlists of an event or live
     * presentation declare {@link #segmentMicros()} rounded to whole seconds, at least one, and those on demand the
     * longest segment of any of them, rounded to whole seconds. The segments of HLS playlists are cut to fit the
     * declared target or, without one, the segment duration rounded to whole seconds, since a segment's duration
     * rounded to whole seconds must not exceed the target (clause 4.3.3.1): a segment of video ends at the first key
     * frame after the segment duration when that one comes before the target plus half a second, and otherwise at the
     * last key frame before, so that segments are shorter, never longer, when key frames are irregular. To learn where
     * the next key frame falls, the packets after a key frame that comes before the segment duration wait until the
     * next key frame or until the target plus half a second, which delays the segment they end, not the playlists of
     * the ones before. A low-latency stream ({@link #partMicros()}) cannot wait, since its parts are published as they
     * are written: it ends a segment at a key frame when the longest interval between key frames so far could take the
     * segment past the target plus half a second.
     *
     * <p>Every segment therefore fits when key frames are less than the target plus half a second apart (for a
     * low-latency stream, when no interval between key frames is longer than every one before it by enough to overrun).
     * When none comes in time, the segment cannot fit: packaging fails with {@link
     * com.github.auties00.smalt.exception.MediaException.Unsupported} as soon as the segment reaches the target plus
     * half a second, in an event or live presentation and with a declared target, before any playlist lists it; on
     * demand without a declared target, the segment runs on to the next key frame and the target grows to fit it. A
     * declared target longer than the segment duration leaves room for sparser key frames, at the cost of latency:
     * players start three target durations from the end of a live playlist (a low-latency one, from its part hold
     * back), and a {@link Presentation#LIVE} window lasts three target durations. Without {@link #hlsEnabled() HLS} the
     * declared target has no effect, and segments are not cut to any.
     */
    public OptionalInt targetDuration() {
        return targetDuration == 0 ? OptionalInt.empty() : OptionalInt.of(targetDuration);
    }

    /**
     * {@return the timed events of the presentation, such as SCTE-35 splice information or ID3 timed metadata, in
     * the order given; empty by default}
     *
     * <p>Each event's presentation time counts on the media timeline of the renditions, where their first packets
     * start; {@link #eventDelivery()} chooses whether the manifests list them or the segments carry them.
     * A {@link PackageWriter} adds events as the presentation goes, with {@link PackageWriter#writeEvent}. In the
     * manifest, an {@code Event} carries the message as its text, which needs message data that is UTF-8 text an
     * XML document can hold; SCTE-35 splice information ({@code urn:scte:scte35:2013:bin}, binary) is instead
     * listed under the scheme {@code urn:scte:scte35:2014:xml+bin} as the base64 {@code Binary} of a
     * {@code Signal} element (ANSI/SCTE 214-1 clause 6.8).
     */
    public List<EventMessage> events() {
        return events;
    }

    /**
     * {@return how the {@link #events()} reach players; {@link EventDelivery#MANIFEST} by default}
     */
    public EventDelivery eventDelivery() {
        return eventDelivery;
    }

    /**
     * {@return the media times at which new DASH periods start, in microseconds, increasing; empty, a single period,
     * by default}
     *
     * <p>A period boundary, as an ad insertion point or a program change needs (ISO/IEC 23009-1 clause 5.3.2), moves
     * to the first key frame at or after its time on the first video stream, or to the first frame of the first
     * audio stream when there is no video, and every stream starts a new segment there: at the first packet at or
     * after it, a key frame for video. The manifest then lists one {@code Period} per boundary reached, each with the
     * segments that start in it, a {@code presentationTimeOffset} at its start and, after the first, the same
     * adaptation set identifiers and a period continuity descriptor
     * ({@code urn:mpeg:dash:period-continuity:2015}) naming the period before, so that players play across the
     * boundary seamlessly. A boundary after the last key frame starts no period. HLS playlists list the same
     * segments without a discontinuity, since the timestamps continue.
     */
    public List<Long> periodStarts() {
        return periodStarts;
    }

    /**
     * {@return the DASH preselections of the presentation, which group audio renditions players decode together;
     * empty by default}
     */
    public List<Preselection> preselections() {
        return preselections;
    }

    /**
     * {@return the duration of the low-latency parts of an event or live presentation, in microseconds, or empty to
     * publish whole segments only; empty by default}
     *
     * <p>With low latency, each CMAF audio and video segment is written as a run of CMAF chunks (a {@code moof} and
     * an {@code mdat} each), its parts, so that players fetch the media as soon as a part is written rather than
     * after the whole segment. The first part of a segment opens with its key frame; a part ends before the frame that
     * would take it past this duration, so none lasts longer and each but the last of its segment lasts at least 85%
     * of it (rfc8216bis clause 4.4.4.9) when frames last at most 15% of it: packaging fails with
     * {@link com.github.auties00.smalt.exception.MediaException.Unsupported} otherwise.
     * <ul>
     *   <li>HLS media playlists are Low-Latency HLS playlists (rfc8216bis): an {@code EXT-X-PART-INF} with this
     *       duration as the part target, an {@code EXT-X-SERVER-CONTROL} with {@code CAN-BLOCK-RELOAD=YES} and a
     *       {@code PART-HOLD-BACK} of three part targets, an {@code EXT-X-PART} per part of the segments that end
     *       within three target durations of the end and of the segment being written ({@code INDEPENDENT=YES} for a
     *       part opening with a key frame), an {@code EXT-X-PRELOAD-HINT} naming the next part, and an
     *       {@code EXT-X-RENDITION-REPORT} for each other low-latency playlist of the presentation; the segments
     *       are cut to the target duration as {@link #targetDuration()} describes. The media playlists are
     *       rewritten after every part. Each part is a file of its own ({@code r0_video_part00001.m4s}, ...,
     *       numbered across the stream) next to its segment's file, or with {@link #byteRanges()} a byte range of the
     *       stream's file. {@code CAN-BLOCK-RELOAD=YES} commits the server to blocking playlist reloads:
     *       {@link LowLatencyPlaylists} answers the {@code _HLS_msn} and {@code _HLS_part} requests from the
     *       playlists as they are written.</li>
     *   <li>The DASH manifest is a low-latency manifest (DASH-IF IOP, low-latency modes): while the presentation
     *       grows, each {@code SegmentTemplate} or {@code SegmentList} has an {@code availabilityTimeOffset} of the
     *       segment duration less one part, with {@code availabilityTimeComplete="false"}, so that players request
     *       a segment while it is still being written; a {@code ServiceDescription} declares a target latency of
     *       three parts, measured against the {@code ProducerReferenceTime} of an adaptation set of the first period
     *       listed, the first video stream's (else the first audio stream's) when it lists that stream and its
     *       representations share a timescale, or of a representation when no set there has representations that
     *       share one: that of least bandwidth, the one whose timescale players read it in. Every adaptation set,
     *       trick play and text included, declares one with an identifier of its own (one per representation when
     *       they count time in different timescales): media time zero is produced at the
     *       {@code availabilityStartTime}, so each gives the {@code presentationTimeOffset} of its period's start
     *       and the wall-clock time of that start, on the clock of the manifest's first {@code UTCTiming}, which it
     *       carries: the first of the {@link #timeSources()}, as the DASH-IF low-latency profile asks, or else the
     *       publish time of the manifest; the manifest's profiles add the DASH-IF low-latency profile. The
     *       {@code SegmentTimeline} lists the completed segments, and players address the next one by its number. No
     *       part files are written for DASH alone: the segment files are written part by part, so an HTTP server
     *       that sends a growing file with chunked transfer encoding serves them as they grow.</li>
     * </ul>
     * Subtitle renditions stay whole segments, and so do trick-play streams.
     */
    public OptionalLong partMicros() {
        return partMicros == 0 ? OptionalLong.empty() : OptionalLong.of(partMicros);
    }

    /**
     * {@return the session data the HLS master playlist lists in {@code EXT-X-SESSION-DATA} tags, in order; empty by
     * default}
     */
    public List<SessionData> sessionData() {
        return sessionData;
    }

    /**
     * {@return the content steering of the presentation, or empty for none; empty by default}
     *
     * <p>{@link ContentSteering} describes how the master playlist and the manifest declare the pathways.
     */
    public Optional<ContentSteering> contentSteering() {
        return Optional.ofNullable(contentSteering);
    }

    /**
     * {@return the HTTP time sources an event or live DASH manifest names for players to set their clock by, most
     * preferred first; empty by default}
     *
     * <p>The clock of a dynamic DASH manifest is the one its segments become available on, from its
     * {@code availabilityStartTime}; a player sets its own clock by a {@code UTCTiming} element of the manifest
     * (ISO/IEC 23009-1 clause 5.8.4.11), whose order is the order of preference.
     * <ul>
     *   <li>With time sources, the manifest lists one {@code UTCTiming} element per source, in this order, its
     *       {@code value} the URL, and no other; with {@link #partMicros() low latency}, every
     *       {@code ProducerReferenceTime} carries a {@code UTCTiming} identical to the first, the clock of its
     *       {@code wallClockTime} (DASH-IF IOP low-latency modes clauses 9.X.4.2 and 9.X.4.3). The servers at the
     *       URLs give UTC, so the availability times count on UTC from {@link #programDateTime()}, or from the time
     *       packaging started without one: time sources suit a presentation packaged as it is produced, whose
     *       program date and time is the wall-clock time of its media time zero, and its segments are available at
     *       the times the manifest announces (DASH-IF IOP clause 4.7.2) only while packaging keeps pace with
     *       them.</li>
     *   <li>Without, the manifest gives its own publish time in a {@code UTCTiming} of the
     *       {@code urn:mpeg:dash:utc:direct:2014} scheme, which a player reads as the time it loaded the manifest,
     *       and the {@code ProducerReferenceTime} elements carry it too. That scheme is not one of those the DASH-IF
     *       low-latency profile allows, so a low-latency manifest conforms to that profile only with time
     *       sources.</li>
     * </ul>
     */
    public List<TimeSource> timeSources() {
        return timeSources;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof PackagingOptions that && hls == that.hls && dash == that.dash
                && segmentFormat == that.segmentFormat && segmentMicros == that.segmentMicros
                && byteRanges == that.byteRanges && segmentIndex == that.segmentIndex
                && masterPlaylistName.equals(that.masterPlaylistName)
                && manifestName.equals(that.manifestName)
                && tagMode == that.tagMode
                && Objects.equals(tags, that.tags)
                && Objects.equals(encryption, that.encryption)
                && presentation == that.presentation && windowSegments == that.windowSegments
                && removeExpiredSegments == that.removeExpiredSegments
                && Objects.equals(programDateTime, that.programDateTime) && trickPlay == that.trickPlay
                && targetDuration == that.targetDuration && events.equals(that.events)
                && eventDelivery == that.eventDelivery && periodStarts.equals(that.periodStarts)
                && preselections.equals(that.preselections) && partMicros == that.partMicros
                && sessionData.equals(that.sessionData) && Objects.equals(contentSteering, that.contentSteering)
                && timeSources.equals(that.timeSources);
    }

    @Override
    public int hashCode() {
        return Objects.hash(hls, dash, segmentFormat, segmentMicros, byteRanges, segmentIndex, masterPlaylistName,
                manifestName, tagMode, tags, encryption, presentation, windowSegments, removeExpiredSegments,
                programDateTime, trickPlay, targetDuration, events, eventDelivery, periodStarts, preselections,
                partMicros, sessionData, contentSteering, timeSources);
    }

    @Override
    public String toString() {
        return "PackagingOptions[hls=" + hls + ", dash=" + dash + ", segmentFormat=" + segmentFormat
                + ", segmentMicros=" + segmentMicros + ", byteRanges=" + byteRanges + ", segmentIndex=" + segmentIndex
                + ", masterPlaylistName="
                + masterPlaylistName + ", manifestName=" + manifestName + ", tagMode=" + tagMode
                + (tags == null ? "" : ", tags=" + tags) + (encryption == null ? "" : ", encryption=" + encryption)
                + ", presentation=" + presentation + ", windowSegments=" + windowSegments + ", removeExpiredSegments="
                + removeExpiredSegments + (programDateTime == null ? "" : ", programDateTime=" + programDateTime)
                + ", trickPlay=" + trickPlay + (targetDuration == 0 ? "" : ", targetDuration=" + targetDuration)
                + (events.isEmpty() ? "" : ", events=" + events.size() + ", eventDelivery=" + eventDelivery)
                + (periodStarts.isEmpty() ? "" : ", periodStarts=" + periodStarts)
                + (preselections.isEmpty() ? "" : ", preselections=" + preselections)
                + (partMicros == 0 ? "" : ", partMicros=" + partMicros)
                + (sessionData.isEmpty() ? "" : ", sessionData=" + sessionData)
                + (contentSteering == null ? "" : ", contentSteering=" + contentSteering)
                + (timeSources.isEmpty() ? "" : ", timeSources=" + timeSources) + "]";
    }

    /**
     * Assembles {@link PackagingOptions} setting by setting.
     *
     * <p>Setters reject {@code null} and store their value unchecked; {@link #build()} checks the
     * ranges, the file names and the combination of settings. Instances are not thread-safe.
     */
    public static final class Builder {
        private boolean hls;
        private boolean dash;
        private SegmentFormat segmentFormat;
        private long segmentMicros;
        private boolean byteRanges;
        private boolean segmentIndex;
        private String masterPlaylistName;
        private String manifestName;
        private TagMode tagMode;
        private MediaTags tags;
        private PackagingEncryption encryption;
        private Presentation presentation;
        private int windowSegments;
        private boolean removeExpiredSegments;
        private Instant programDateTime;
        private boolean trickPlay;

        /**
         * The declared target duration in seconds, or {@code null} to derive it from the segments.
         */
        private Integer targetDuration;

        private List<EventMessage> events;
        private EventDelivery eventDelivery;
        private List<Long> periodStarts;
        private List<Preselection> preselections;

        /**
         * The part duration in microseconds, or {@code null} for whole segments only.
         */
        private Long partMicros;
        private List<SessionData> sessionData;
        private ContentSteering contentSteering;
        private List<TimeSource> timeSources;

        private Builder(PackagingOptions options) {
            this.hls = options.hls;
            this.dash = options.dash;
            this.segmentFormat = options.segmentFormat;
            this.segmentMicros = options.segmentMicros;
            this.byteRanges = options.byteRanges;
            this.segmentIndex = options.segmentIndex;
            this.masterPlaylistName = options.masterPlaylistName;
            this.manifestName = options.manifestName;
            this.tagMode = options.tagMode;
            this.tags = options.tags;
            this.encryption = options.encryption;
            this.presentation = options.presentation;
            this.windowSegments = options.windowSegments;
            this.removeExpiredSegments = options.removeExpiredSegments;
            this.programDateTime = options.programDateTime;
            this.trickPlay = options.trickPlay;
            this.targetDuration = options.targetDuration == 0 ? null : options.targetDuration;
            this.events = options.events;
            this.eventDelivery = options.eventDelivery;
            this.periodStarts = options.periodStarts;
            this.preselections = options.preselections;
            this.partMicros = options.partMicros == 0 ? null : options.partMicros;
            this.sessionData = options.sessionData;
            this.contentSteering = options.contentSteering;
            this.timeSources = options.timeSources;
        }

        /**
         * Sets whether HLS playlists are written; see {@link PackagingOptions#hlsEnabled()}.
         *
         * @param enabled the value
         * @return this builder
         */
        public Builder hls(boolean enabled) {
            this.hls = enabled;
            return this;
        }

        /**
         * Sets whether a DASH manifest is written; see {@link PackagingOptions#dashEnabled()}.
         *
         * @param enabled the value
         * @return this builder
         */
        public Builder dash(boolean enabled) {
            this.dash = enabled;
            return this;
        }

        /**
         * Sets the segment format; see {@link PackagingOptions#segmentFormat()}.
         *
         * @param format the value
         * @return this builder
         */
        public Builder segmentFormat(SegmentFormat format) {
            this.segmentFormat = Objects.requireNonNull(format, "format");
            return this;
        }

        /**
         * Sets the nominal segment duration; see {@link PackagingOptions#segmentMicros()}.
         *
         * @param micros the value
         * @return this builder
         */
        public Builder segmentMicros(long micros) {
            this.segmentMicros = micros;
            return this;
        }

        /**
         * Sets whether streams are single files addressed by byte ranges; see
         * {@link PackagingOptions#byteRanges()}.
         *
         * @param enabled the value
         * @return this builder
         */
        public Builder byteRanges(boolean enabled) {
            this.byteRanges = enabled;
            return this;
        }

        /**
         * Sets whether each stream's file opens with a single segment index; see
         * {@link PackagingOptions#segmentIndex()}.
         *
         * @param enabled the value
         * @return this builder
         */
        public Builder segmentIndex(boolean enabled) {
            this.segmentIndex = enabled;
            return this;
        }

        /**
         * Sets the name of the HLS master playlist; see {@link PackagingOptions#masterPlaylistName()}.
         *
         * @param name the value
         * @return this builder
         */
        public Builder masterPlaylistName(String name) {
            this.masterPlaylistName = Objects.requireNonNull(name, "name");
            return this;
        }

        /**
         * Sets the name of the DASH manifest; see {@link PackagingOptions#manifestName()}.
         *
         * @param name the value
         * @return this builder
         */
        public Builder manifestName(String name) {
            this.manifestName = Objects.requireNonNull(name, "name");
            return this;
        }

        /**
         * Writes each rendition's tags, pictures, chapters and track tags, setting the tag mode to
         * {@link TagMode#COPY}; see {@link PackagingOptions#tagMode()}.
         *
         * @return this builder
         */
        public Builder copyTags() {
            this.tagMode = TagMode.COPY;
            this.tags = null;
            return this;
        }

        /**
         * Writes no tag, picture, chapter or track tag, setting the tag mode to {@link TagMode#DROP}; see
         * {@link PackagingOptions#tagMode()}.
         *
         * @return this builder
         */
        public Builder noTags() {
            this.tagMode = TagMode.DROP;
            this.tags = null;
            return this;
        }

        /**
         * Writes the given tags instead of each rendition's, setting the tag mode to {@link TagMode#REPLACE}; see
         * {@link PackagingOptions#tags()}.
         *
         * @param tags the value, on the renditions' terms
         * @return this builder
         */
        public Builder tags(MediaTags tags) {
            this.tags = Objects.requireNonNull(tags, "tags");
            this.tagMode = TagMode.REPLACE;
            return this;
        }

        /**
         * Writes each rendition's tags updated with the given ones, setting the tag mode to {@link TagMode#MERGE};
         * see {@link PackagingOptions#tags()}.
         *
         * @param tags the value, on the renditions' terms
         * @return this builder
         */
        public Builder mergeTags(MediaTags tags) {
            this.tags = Objects.requireNonNull(tags, "tags");
            this.tagMode = TagMode.MERGE;
            return this;
        }

        /**
         * Sets the encryption of the segments; see {@link PackagingOptions#encryption()}.
         *
         * @param encryption the value
         * @return this builder
         */
        public Builder encryption(PackagingEncryption encryption) {
            this.encryption = Objects.requireNonNull(encryption, "encryption");
            return this;
        }

        /**
         * Writes clear segments, the default; see {@link PackagingOptions#encryption()}.
         *
         * @return this builder
         */
        public Builder noEncryption() {
            this.encryption = null;
            return this;
        }

        /**
         * Sets the timeline of the presentation; see {@link PackagingOptions#presentation()}.
         *
         * @param presentation the value
         * @return this builder
         */
        public Builder presentation(Presentation presentation) {
            this.presentation = Objects.requireNonNull(presentation, "presentation");
            return this;
        }

        /**
         * Sets the number of segments of a live window; see {@link PackagingOptions#windowSegments()}.
         *
         * @param segments the value
         * @return this builder
         */
        public Builder windowSegments(int segments) {
            this.windowSegments = segments;
            return this;
        }

        /**
         * Sets whether expired live segments are deleted; see {@link PackagingOptions#removeExpiredSegments()}.
         *
         * @param enabled the value
         * @return this builder
         */
        public Builder removeExpiredSegments(boolean enabled) {
            this.removeExpiredSegments = enabled;
            return this;
        }

        /**
         * Sets the wall-clock time of media time zero; see {@link PackagingOptions#programDateTime()}.
         *
         * @param time the value
         * @return this builder
         */
        public Builder programDateTime(Instant time) {
            this.programDateTime = Objects.requireNonNull(time, "time");
            return this;
        }

        /**
         * Writes no program date and time, the default; see {@link PackagingOptions#programDateTime()}.
         *
         * @return this builder
         */
        public Builder noProgramDateTime() {
            this.programDateTime = null;
            return this;
        }

        /**
         * Sets whether trick play is described; see {@link PackagingOptions#trickPlay()}.
         *
         * @param enabled the value
         * @return this builder
         */
        public Builder trickPlay(boolean enabled) {
            this.trickPlay = enabled;
            return this;
        }

        /**
         * Sets the HLS target duration every playlist declares; see {@link PackagingOptions#targetDuration()}.
         *
         * @param seconds the value, in seconds; {@link #build()} rejects a value that is not positive
         * @return this builder
         */
        public Builder targetDuration(int seconds) {
            this.targetDuration = seconds;
            return this;
        }

        /**
         * Derives the HLS target duration from the segment duration, or on demand from the segments, the default; see
         * {@link PackagingOptions#targetDuration()}.
         *
         * @return this builder
         */
        public Builder automaticTargetDuration() {
            this.targetDuration = null;
            return this;
        }

        /**
         * Sets the timed events of the presentation; see {@link PackagingOptions#events()}.
         *
         * @param events the events, copied
         * @return this builder
         */
        public Builder events(List<EventMessage> events) {
            this.events = List.copyOf(events);
            return this;
        }

        /**
         * Sets how the events reach players; see {@link PackagingOptions#eventDelivery()}.
         *
         * @param delivery the value
         * @return this builder
         */
        public Builder eventDelivery(EventDelivery delivery) {
            this.eventDelivery = Objects.requireNonNull(delivery, "delivery");
            return this;
        }

        /**
         * Sets the media times at which new DASH periods start; see {@link PackagingOptions#periodStarts()}.
         *
         * @param micros the times, in microseconds, copied; {@link #build()} rejects times that are not positive
         * or not increasing
         * @return this builder
         */
        public Builder periodStarts(List<Long> micros) {
            this.periodStarts = List.copyOf(micros);
            return this;
        }

        /**
         * Sets the DASH preselections; see {@link PackagingOptions#preselections()}.
         *
         * @param preselections the preselections, copied; {@link #build()} rejects two with one identifier
         * @return this builder
         */
        public Builder preselections(List<Preselection> preselections) {
            this.preselections = List.copyOf(preselections);
            return this;
        }

        /**
         * Publishes the CMAF segments of an event or live presentation in parts of a duration; see
         * {@link PackagingOptions#partMicros()}.
         *
         * @param partMicros the part duration in microseconds; {@link #build()} rejects a value that is not positive
         * or exceeds the segment duration
         * @return this builder
         */
        public Builder lowLatency(long partMicros) {
            this.partMicros = partMicros;
            return this;
        }

        /**
         * Publishes whole segments only, the default; see {@link PackagingOptions#partMicros()}.
         *
         * @return this builder
         */
        public Builder noLowLatency() {
            this.partMicros = null;
            return this;
        }

        /**
         * Sets the session data of the HLS master playlist; see {@link PackagingOptions#sessionData()}.
         *
         * @param data the session data, copied; {@link #build()} rejects two items of one data identifier and
         * language
         * @return this builder
         */
        public Builder sessionData(List<SessionData> data) {
            this.sessionData = List.copyOf(data);
            return this;
        }

        /**
         * Sets the content steering; see {@link PackagingOptions#contentSteering()}.
         *
         * @param steering the value
         * @return this builder
         */
        public Builder contentSteering(ContentSteering steering) {
            this.contentSteering = Objects.requireNonNull(steering, "steering");
            return this;
        }

        /**
         * Serves the presentation from one place, without content steering, the default; see
         * {@link PackagingOptions#contentSteering()}.
         *
         * @return this builder
         */
        public Builder noContentSteering() {
            this.contentSteering = null;
            return this;
        }

        /**
         * Sets the HTTP time sources of an event or live DASH manifest, most preferred first; an empty list restores
         * the default, the manifest's publish time; see {@link PackagingOptions#timeSources()}.
         *
         * @param sources the time sources, copied; {@link #build()} rejects two that are equal
         * @return this builder
         */
        public Builder timeSources(List<TimeSource> sources) {
            this.timeSources = List.copyOf(sources);
            return this;
        }

        /**
         * Builds the options.
         *
         * @return the options
         * @throws IllegalArgumentException if no manifest is requested, DASH is requested with
         * transport stream or packed audio segments, HLS with WebM segments, a segment index is requested without
         * byte ranges or CMAF or WebM segments, the segment duration is not positive, a name is empty or holds a path
         * separator, or the encryption does not fit the other settings: HLS without a key URI,
         * {@link PackagingEncryption.Method#AES_128} with DASH or a segment index,
         * {@link PackagingEncryption.Method#SAMPLE_AES_CTR} with transport stream or packed audio segments,
         * {@link PackagingEncryption.Method#SAMPLE_AES} with WebM segments, a method that encrypts CMAF or WebM samples
         * without a key identifier, or a key file named as the master playlist or the manifest; or if the live window
         * is not positive, an event or live presentation asks for a single segment index, expired segments are removed
         * outside a live presentation or from byte-range files, or HLS trick play is asked of
         * {@link PackagingEncryption.Method#AES_128} segments, whose key frames cannot be decrypted alone; or if the
         * declared
         * target duration is not positive, or, with HLS, below the segment duration rounded to whole seconds, which
         * every segment but the last lasts at least; or if events are delivered in the manifest without DASH or with
         * message data a DASH manifest cannot hold (see {@link PackagingOptions#events()}), with a scheme or value an
         * HLS date range cannot hold (a double quote or a line break), or in band without CMAF or MPEG-TS segments or
         * with a scheme MPEG-TS segments do not carry; or if period starts are given without DASH or with a single
         * segment index, or are not positive and increasing; or if preselections are given without DASH or two share an
         * identifier; or if low latency is
         * asked of a presentation on demand, of segments other than CMAF, or with a part duration that is not
         * positive or exceeds the segment duration, or with {@link PackagingEncryption.Method#AES_128}; or if session
         * data is given without HLS or two items share a data identifier and a language; or if time sources are given
         * without DASH or of a presentation on demand, or two are equal
         */
        public PackagingOptions build() {
            if (encryption != null) {
                var method = encryption.method();
                if (hls && encryption.keyUri().isEmpty()) {
                    throw new IllegalArgumentException("encrypted HLS playlists need the key URI");
                }
                if (method == PackagingEncryption.Method.AES_128 && (dash || segmentIndex)) {
                    throw new IllegalArgumentException("AES-128 segment encryption is HLS only and cannot be indexed "
                            + "by a single segment index");
                }
                if (method == PackagingEncryption.Method.SAMPLE_AES_CTR && segmentFormat != SegmentFormat.CMAF
                        && segmentFormat != SegmentFormat.WEBM) {
                    throw new IllegalArgumentException("SAMPLE-AES-CTR encrypts CMAF and WebM segments only");
                }
                if (method == PackagingEncryption.Method.SAMPLE_AES && segmentFormat == SegmentFormat.WEBM) {
                    throw new IllegalArgumentException("WebM segments are encrypted with SAMPLE-AES-CTR only");
                }
                if (method != PackagingEncryption.Method.AES_128 && (segmentFormat == SegmentFormat.CMAF
                        || segmentFormat == SegmentFormat.WEBM) && encryption.keyId().isEmpty()) {
                    throw new IllegalArgumentException("Common Encryption of CMAF segments and WebM encryption need "
                            + "the key identifier");
                }
                var keyFile = encryption.keyFileName().orElse(null);
                if (keyFile != null && (hls && keyFile.equals(masterPlaylistName)
                        || dash && keyFile.equals(manifestName))) {
                    throw new IllegalArgumentException("the key file \"" + keyFile + "\" would replace a manifest");
                }
            }
            Checks.positive("live window", windowSegments);
            if (presentation != Presentation.ON_DEMAND && segmentIndex) {
                throw new IllegalArgumentException("a single segment index is written at the end and cannot be live");
            }
            if (removeExpiredSegments && (presentation != Presentation.LIVE || byteRanges)) {
                throw new IllegalArgumentException("expired segments are removed from the segment files of a live "
                        + "presentation only");
            }
            if (trickPlay && hls && encryption != null && encryption.method() == PackagingEncryption.Method.AES_128) {
                throw new IllegalArgumentException("I-frame playlists cannot address key frames of AES-128 segments");
            }
            if (targetDuration != null) {
                Checks.positive("target duration", targetDuration.intValue());
                if (hls && segmentMicros > targetDuration * 1_000_000L + 499_999) {
                    throw new IllegalArgumentException("segments of at least " + segmentMicros + " us exceed the "
                            + "target duration of " + targetDuration + " s");
                }
            }
            if (!hls && !dash) {
                throw new IllegalArgumentException("neither HLS nor DASH is requested");
            }
            if (dash && segmentFormat != SegmentFormat.CMAF && segmentFormat != SegmentFormat.WEBM) {
                throw new IllegalArgumentException("DASH is requested with " + segmentFormat + " segments; it needs "
                        + "CMAF or WebM");
            }
            if (hls && segmentFormat == SegmentFormat.WEBM) {
                throw new IllegalArgumentException("HLS is requested with WebM segments, which it cannot carry");
            }
            if (segmentIndex && (!byteRanges || segmentFormat != SegmentFormat.CMAF
                    && segmentFormat != SegmentFormat.WEBM)) {
                throw new IllegalArgumentException("a segment index is requested without byte ranges and CMAF or WebM "
                        + "segments");
            }
            if (!events.isEmpty()) {
                if (eventDelivery == EventDelivery.MANIFEST) {
                    if (!dash && programDateTime == null) {
                        throw new IllegalArgumentException("events delivered in the manifest need a DASH manifest, "
                                + "or HLS playlists with a program date and time, which date ranges are placed by");
                    }
                    for (var event : events) {
                        if (dash) {
                            Manifests.checkEvent(event);
                        }
                        if (hls && programDateTime != null) {
                            Manifests.checkDateRange(event);
                        }
                    }
                } else if (segmentFormat == SegmentFormat.MPEG_TS) {
                    for (var event : events) {
                        com.github.auties00.smalt.container.packaging.Presentation.checkTransportEvent(event);
                    }
                } else if (segmentFormat != SegmentFormat.CMAF) {
                    throw new IllegalArgumentException("events delivered in band need CMAF or MPEG-TS segments");
                }
            }
            if (!periodStarts.isEmpty()) {
                if (!dash || segmentIndex) {
                    throw new IllegalArgumentException("period starts need a DASH manifest without a single segment "
                            + "index");
                }
                var previous = 0L;
                for (var start : periodStarts) {
                    if (start <= previous) {
                        throw new IllegalArgumentException("period starts must be positive and increasing: "
                                + periodStarts);
                    }
                    previous = start;
                }
            }
            if (!preselections.isEmpty()) {
                if (!dash) {
                    throw new IllegalArgumentException("preselections need a DASH manifest");
                }
                var ids = new HashSet<String>();
                for (var preselection : preselections) {
                    if (!ids.add(preselection.id())) {
                        throw new IllegalArgumentException("two preselections are identified as " + preselection.id());
                    }
                }
            }
            if (partMicros != null) {
                Checks.positive("part duration", partMicros.longValue());
                if (presentation == Presentation.ON_DEMAND) {
                    throw new IllegalArgumentException("low latency needs an event or live presentation");
                }
                if (segmentFormat != SegmentFormat.CMAF) {
                    throw new IllegalArgumentException("low latency needs CMAF segments");
                }
                if (partMicros > segmentMicros) {
                    throw new IllegalArgumentException("parts of " + partMicros + " us exceed the segments of "
                            + segmentMicros + " us");
                }
                if (encryption != null && encryption.method() == PackagingEncryption.Method.AES_128) {
                    throw new IllegalArgumentException("the parts of AES-128 segments cannot be decrypted alone");
                }
            }
            if (!sessionData.isEmpty()) {
                if (!hls) {
                    throw new IllegalArgumentException("session data needs an HLS master playlist");
                }
                var keys = new HashSet<String>();
                for (var data : sessionData) {
                    if (!keys.add(data.dataId() + "\n" + data.language().orElse(""))) {
                        throw new IllegalArgumentException("two items of session data " + data.dataId()
                                + " share a language");
                    }
                }
            }
            if (!timeSources.isEmpty()) {
                if (!dash || presentation == Presentation.ON_DEMAND) {
                    throw new IllegalArgumentException("time sources need the DASH manifest of an event or live "
                            + "presentation");
                }
                if (Set.copyOf(timeSources).size() != timeSources.size()) {
                    throw new IllegalArgumentException("a time source is listed twice: " + timeSources);
                }
            }
            return new PackagingOptions(hls, dash, segmentFormat, Checks.positive("segment duration", segmentMicros),
                    byteRanges, segmentIndex, checkName("master playlist name", masterPlaylistName),
                    checkName("manifest name", manifestName), tagMode, tags, encryption, presentation,
                    windowSegments, removeExpiredSegments, programDateTime, trickPlay,
                    targetDuration == null ? 0 : targetDuration, events, eventDelivery, periodStarts, preselections,
                    partMicros == null ? 0 : partMicros, sessionData, contentSteering, timeSources);
        }

        /**
         * Validates a file name.
         *
         * @param setting the setting, for the message
         * @param name the file name to check
         * @return the name
         * @throws IllegalArgumentException if {@code name} is empty or holds a path separator
         */
        private static String checkName(String setting, String name) {
            Checks.notEmpty(setting, name);
            if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
                throw new IllegalArgumentException(setting + " \"" + name + "\" holds a path separator");
            }
            return name;
        }
    }
}
