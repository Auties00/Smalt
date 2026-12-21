package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.container.EventMessage;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.internal.Languages;
import com.github.auties00.smalt.container.internal.MuxerCheckpoints;
import com.github.auties00.smalt.container.matroska.WebmEncryption;
import com.github.auties00.smalt.container.mp4.CommonEncryption;
import com.github.auties00.smalt.container.mp4.FragmentedMp4Muxer;
import com.github.auties00.smalt.container.mp4.FragmentedMp4MuxerOptions;
import com.github.auties00.smalt.container.ts.TsMuxer;
import com.github.auties00.smalt.container.ts.TsMuxerOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.codec.AudioConfigs;
import com.github.auties00.smalt.internal.io.Undo;
import com.github.auties00.smalt.internal.subtitle.SubtitleCheckpoints;
import com.github.auties00.smalt.internal.tags.TagCarry;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.subtitle.ClosedCaptions;
import com.github.auties00.smalt.subtitle.SubtitleCue;
import com.github.auties00.smalt.subtitle.SubtitleDecoder;
import com.github.auties00.smalt.subtitle.SubtitleEncoder;
import com.github.auties00.smalt.subtitle.SubtitleMarkup;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.track.VideoTrack;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Packages the renditions of one presentation from their packets: it creates the muxers of every stream, routes
 * each packet to the muxers of its rendition, cuts the WebVTT subtitle segments at the reference stream's segment
 * boundaries, and writes the playlists and the manifest, after every segment for an event or live presentation and
 * once at the end.
 *
 * <p>Packets are written per rendition in decoding order; across renditions they may come in any order, although
 * subtitle segments are written only once the audio and video of every rendition have passed their end, so a cue
 * written after the audio and video it overlaps may miss its segment.
 *
 * <p>Period boundaries ({@link PackagingOptions#periodStarts()}) are placed by the cue reference, the first video
 * stream (or the first audio stream): at its first key frame at or after a boundary's time. Until that frame comes,
 * the packets of the other CMAF streams at or after the boundary's time are held back, so that every stream starts a
 * new segment at its first packet at or after the placed time, a key frame for video. Instances are not
 * thread-safe.
 */
final class Presentation implements AutoCloseable {
    /**
     * Writes what a stream still holds once the inputs end.
     */
    @FunctionalInterface
    private interface Drain {
        /**
         * Writes it.
         *
         * @throws IOException if writing a file of the package fails
         * @throws MediaException.Malformed if a muxer reads the data of a packet it writes and that data is corrupt
         * @throws MediaException.Unsupported if a muxer cannot store a packet it writes
         * @throws MediaException.LimitExceeded if a declared size exceeds the limits
         * @throws MediaException.CapacityExceeded if a file of the package exceeds what its container can represent
         * @throws InterruptedException if the thread is interrupted while it waits for the output
         */
        void run() throws IOException, MediaException.Malformed, MediaException.Unsupported,
                MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException;
    }

    /**
     * The minimum buffer time declared in DASH manifests, in microseconds.
     */
    static final long MIN_BUFFER_MICROS = 2_000_000;

    /**
     * The 90 kHz timestamp of media time zero in transport stream segments: the multiplexing delay of the muxer
     * options.
     */
    static final long TS_ZERO = TsMuxerOptions.defaults().delayMicros() * 9 / 100;

    /**
     * The scheme of SCTE-35 splice information in an event message.
     */
    static final String SCTE35_SCHEME = "urn:scte:scte35:2013:bin";

    /**
     * The scheme of ID3 timed metadata in an event message (AOM, "Carriage of ID3 Timed Metadata in the Common Media
     * Application Format").
     */
    static final String ID3_SCHEME = "https://aomedia.org/emsg/ID3";

    /**
     * Apple's scheme of ID3 timed metadata in an event message.
     */
    static final String APPLE_ID3_SCHEME = "https://developer.apple.com/streaming/emsg-id3";

    /**
     * Enumerates the kinds of streams written.
     */
    enum Role {
        /**
         * Transport stream segments of a variant: its video and, without audio renditions, its audio.
         */
        MUXED,

        /**
         * The CMAF video track of a variant.
         */
        VIDEO,

        /**
         * Audio: the CMAF audio track of a variant or an audio rendition, or the transport stream segments of an
         * audio rendition.
         */
        AUDIO,

        /**
         * The WebVTT segments of a subtitle rendition, for HLS.
         */
        SUBTITLES,

        /**
         * The CMAF text track of a subtitle rendition, for DASH.
         */
        TEXT,

        /**
         * The CMAF key frames of a variant's video, for DASH trick play.
         */
        TRICK
    }

    /**
     * One rendition, with the tracks chosen for it.
     */
    static final class Member {
        /**
         * The position of the rendition in the presentation.
         */
        final int index;

        /**
         * The rendition name.
         */
        final String name;

        /**
         * The rendition.
         */
        final Rendition rendition;

        /**
         * The video track of a variant, or {@code null}.
         */
        final VideoTrack video;

        /**
         * The audio track packaged, or {@code null}.
         */
        final AudioTrack audio;

        /**
         * The text subtitle track of a subtitle rendition, or {@code null}.
         */
        final Track text;

        /**
         * The tags of the rendition, or {@code null} when the options do not use them.
         */
        final MediaTags tags;

        /**
         * The dispositions of the audio or text track.
         */
        final Set<TrackDisposition> dispositions;

        /**
         * Where the packets of each track go.
         */
        final List<TrackRoutes> routes = new ArrayList<>();

        /**
         * Returns where the packets of a track go.
         *
         * @param trackId the track identifier in the rendition
         * @return the routes of the track, or {@code null} for a track the rendition does not package
         */
        TrackRoutes routesOf(int trackId) {
            for (var candidate : routes) {
                if (candidate.track.id() == trackId) {
                    return candidate;
                }
            }
            return null;
        }

        /**
         * Constructs a member.
         *
         * @param index the position of the rendition
         * @param name the rendition name
         * @param rendition the rendition as the caller gave it
         * @param video the video track, or {@code null}
         * @param audio the audio track, or {@code null}
         * @param text the text subtitle track, or {@code null}
         * @param tags the tags, or {@code null}
         * @param dispositions the dispositions of the audio or text track
         */
        Member(int index, String name, Rendition rendition, VideoTrack video, AudioTrack audio, Track text,
               MediaTags tags, Set<TrackDisposition> dispositions) {
            this.index = index;
            this.name = name;
            this.rendition = rendition;
            this.video = video;
            this.audio = audio;
            this.text = text;
            this.tags = tags;
            this.dispositions = Set.copyOf(dispositions);
        }

        /**
         * {@return the kind of the rendition}
         */
        Rendition.Kind kind() {
            return rendition.kind();
        }

        /**
         * {@return the RFC 5646 language tag the manifests declare, the primary language of an ISO 639-2 code
         * shortened to its ISO 639-1 code when it has one, or {@code null}}
         */
        String language() {
            if (rendition.language().isPresent()) {
                return Manifests.languageTag(rendition.language().get());
            }
            var track = text != null ? text : audio;
            return track == null ? null : track.language().filter(code -> !code.equals("und"))
                    .map(Languages::languageTag).orElse(null);
        }

        /**
         * {@return the name players show}
         */
        String label() {
            return rendition.label().orElse(name);
        }
    }

    /**
     * One stream written: its files and segments, and what writes them.
     */
    static final class Output {
        /**
         * The files and segments.
         */
        final SegmentedStream stream;

        /**
         * The kind of stream.
         */
        final Role role;

        /**
         * The rendition it comes from.
         */
        final Member member;

        /**
         * The muxer, or {@code null} for WebVTT segments.
         */
        Muxer muxer;

        /**
         * The WebVTT segmenter, or {@code null}.
         */
        WebVttSegments subtitles;

        /**
         * The stream a trick-play stream takes its key frames from, or {@code null}.
         */
        Output main;

        /**
         * Whether an HLS I-frame playlist describes the stream.
         */
        boolean iFrames;

        /**
         * The audio group the stream belongs to, or {@code null}.
         */
        String group;

        /**
         * The single-file muxer of a stream indexed by one segment index, or {@code null}.
         */
        FragmentedMp4Muxer indexed;

        /**
         * The number of video packets written: every frame of a video stream, the key frames of a trick-play
         * stream.
         */
        long samples;

        /**
         * Decides where the segments of a stream that HLS playlists list end, or {@code null} for a stream whose
         * muxer cuts its segments itself (the streams of DASH alone, the text of DASH) or a low-latency stream,
         * which {@link #writeMedia(Output, Track, Packet, boolean)} cuts.
         */
        SegmentCutter cutter;

        /**
         * The presentation time of the packet that opened the low-latency segment being written, in milliseconds,
         * or {@link Long#MIN_VALUE} before the first packet.
         */
        long segmentStart = Long.MIN_VALUE;

        /**
         * The presentation time of the last key frame of a low-latency video stream, in milliseconds, or
         * {@link Long#MIN_VALUE} before the first.
         */
        long lastKey = Long.MIN_VALUE;

        /**
         * The longest interval between two key frames of a low-latency video stream so far, in milliseconds.
         */
        long longestKey;

        /**
         * The presentation time of the last packet of a low-latency stream, in milliseconds, or
         * {@link Long#MIN_VALUE}.
         */
        long lastPresented = Long.MIN_VALUE;

        /**
         * The presentation time step between the last two packets of a low-latency stream, in milliseconds.
         */
        long presentedStep;

        /**
         * The end of the latest packet of a low-latency stream, its presentation time plus its duration, in
         * milliseconds, or {@link Long#MIN_VALUE}.
         */
        long presentedEnd = Long.MIN_VALUE;

        /**
         * The decoding time of the packet that opened the low-latency part being written, in microseconds.
         */
        long partStart;

        /**
         * The decoding time of the last packet of a low-latency stream, in microseconds, or {@link Long#MIN_VALUE}.
         */
        long lastTime = Long.MIN_VALUE;

        /**
         * The decoding time step between the last two packets of a low-latency stream, in microseconds.
         */
        long lastStep;

        /**
         * The packets held back until the cue reference places the next period boundary, in order.
         */
        final ArrayDeque<Packet> held = new ArrayDeque<>();

        /**
         * The index of the next period boundary the stream has not passed.
         */
        int boundary;

        /**
         * The data tracks of a transport stream that carries the events delivered in band, SCTE-35 splice information
         * first and ID3 timed metadata second, or {@code null}.
         */
        DataTrack[] eventTracks;

        /**
         * The events delivered in band that a transport stream has yet to carry, in presentation order.
         */
        final List<EventMessage> pendingEvents = new ArrayList<>();

        /**
         * The time of the last packet written on each of {@link #eventTracks}, in its time base, or
         * {@link Long#MIN_VALUE} before the first; {@code null} without them.
         */
        long[] lastEventTimes;

        /**
         * The index of the first segment of the period each boundary starts, by boundary, or -1 while the stream
         * has not passed it.
         */
        int[] firstSegment = new int[0];

        /**
         * Constructs an output.
         *
         * @param stream the files and segments
         * @param role the kind of stream
         * @param member the rendition it comes from
         */
        Output(SegmentedStream stream, Role role, Member member) {
            this.stream = stream;
            this.role = role;
            this.member = member;
        }

        /**
         * Records the whole state of the output, its muxer and its stream included, for a finish that is taken back.
         *
         * @param kept receives the checkpoints of the muxers, released once the finish is not taken back
         * @return puts the output back to this time
         */
        Runnable checkpoint(List<MuxerCheckpoints.Checkpoint> kept) {
            var muxer = this.muxer;
            var muxerState = muxer == null ? null : MuxerCheckpoints.checkpoint(muxer);
            if (muxerState != null) {
                kept.add(muxerState);
            }
            var streamState = stream.checkpoint();
            var subtitles = this.subtitles;
            var subtitleState = subtitles == null ? null : subtitles.checkpoint();
            var main = this.main;
            var iFrames = this.iFrames;
            var group = this.group;
            var indexed = this.indexed;
            var samples = this.samples;
            var cutter = this.cutter;
            var cutterState = cutter == null ? null : cutter.checkpoint();
            var segmentStart = this.segmentStart;
            var lastKey = this.lastKey;
            var longestKey = this.longestKey;
            var lastPresented = this.lastPresented;
            var presentedStep = this.presentedStep;
            var presentedEnd = this.presentedEnd;
            var partStart = this.partStart;
            var lastTime = this.lastTime;
            var lastStep = this.lastStep;
            var held = List.copyOf(this.held);
            var boundary = this.boundary;
            var eventTracks = this.eventTracks;
            var pendingEvents = List.copyOf(this.pendingEvents);
            var lastEventTimes = this.lastEventTimes;
            var lastEventTimesCopy = lastEventTimes == null ? null : lastEventTimes.clone();
            var firstSegment = this.firstSegment;
            var firstSegments = firstSegment.clone();
            return () -> {
                this.muxer = muxer;
                if (muxerState != null) {
                    muxerState.restore();
                }
                // after the muxer, whose restore may tell the stream that its calls were taken back
                streamState.run();
                this.subtitles = subtitles;
                if (subtitleState != null) {
                    subtitleState.run();
                }
                this.main = main;
                this.iFrames = iFrames;
                this.group = group;
                this.indexed = indexed;
                this.samples = samples;
                this.cutter = cutter;
                if (cutterState != null) {
                    cutterState.run();
                }
                this.segmentStart = segmentStart;
                this.lastKey = lastKey;
                this.longestKey = longestKey;
                this.lastPresented = lastPresented;
                this.presentedStep = presentedStep;
                this.presentedEnd = presentedEnd;
                this.partStart = partStart;
                this.lastTime = lastTime;
                this.lastStep = lastStep;
                this.held.clear();
                this.held.addAll(held);
                this.boundary = boundary;
                this.eventTracks = eventTracks;
                this.pendingEvents.clear();
                this.pendingEvents.addAll(pendingEvents);
                if (lastEventTimes != null) {
                    System.arraycopy(lastEventTimesCopy, 0, lastEventTimes, 0, lastEventTimes.length);
                }
                this.lastEventTimes = lastEventTimes;
                System.arraycopy(firstSegments, 0, firstSegment, 0, firstSegments.length);
                this.firstSegment = firstSegment;
            };
        }

        /**
         * {@return the HLS media playlist name}
         */
        String playlistName() {
            return stream.name + ".m3u8";
        }

        /**
         * {@return the HLS I-frame playlist name}
         */
        String iFramePlaylistName() {
            return stream.name + "_iframes.m3u8";
        }

        /**
         * {@return whether the stream carries video}
         */
        boolean hasVideo() {
            return stream.video() != null;
        }
    }

    /**
     * The receivers of the packets of one track of a rendition.
     */
    static final class TrackRoutes {
        /**
         * The track.
         */
        final Track track;

        /**
         * The clock slot of an audio or video track, or -1 for a text track.
         */
        final int slot;

        /**
         * The receivers, in the order they were added.
         */
        final List<Route> receivers = new ArrayList<>();

        /**
         * Constructs the routes of a track.
         *
         * @param track the audio, video or text track of the rendition
         * @param slot the clock slot, or -1
         */
        TrackRoutes(Track track, int slot) {
            this.track = track;
            this.slot = slot;
        }
    }

    /**
     * Receives the packets of one track.
     */
    @FunctionalInterface
    interface Route {
        /**
         * Receives one packet.
         *
         * @param packet the packet, carrying the track's identifier in its rendition
         * @throws IOException if writing a file of the package fails
         * @throws MediaException.Malformed if a muxer reads the packet's data and that data is corrupt
         * @throws MediaException.Unsupported if a muxer cannot store the packet
         * @throws MediaException.LimitExceeded if the packet is a subtitle document above the default limits
         * @throws MediaException.CapacityExceeded if the packet makes a file exceed what its container can represent
         * @throws InterruptedException if the thread is interrupted while it waits for the output
         */
        void write(Packet packet) throws IOException, MediaException.Malformed, MediaException.Unsupported,
                MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException;
    }

    /**
     * The renditions, in order.
     */
    final List<Member> members;

    /**
     * The streams, in rendition order.
     */
    final List<Output> outputs = new ArrayList<>();

    /**
     * The packaging options.
     */
    final PackagingOptions options;

    /**
     * The destination of the files, with the operations a call still owes ({@link OwedOutput}).
     */
    private final OwedOutput output;

    /**
     * Keeps the interrupt checks of the muxers and the codecs out of a call's body, which only the files answer
     * ({@link OwedOutput}).
     */
    private final ParallelBands.Shield shield = new ParallelBands.Shield();

    /**
     * The names of the files written, in the order they were first completed.
     */
    final List<String> files = new ArrayList<>();

    /**
     * The actions that write what the subtitle converters hold back, run before the muxers finish.
     */
    private final List<Drain> drains = new ArrayList<>();

    /**
     * The subtitle decoders that the drains flush, whose state a finish taken back puts back.
     */
    private final List<SubtitleDecoder> drained = new ArrayList<>();

    /**
     * The checkpoints of the muxers taken before a finish, which keep what it would release until it is not taken
     * back.
     */
    private final List<MuxerCheckpoints.Checkpoint> kept = new ArrayList<>();

    /**
     * The encryption, or {@code null} for clear segments.
     */
    final Keys keys;

    /**
     * Whether the presentation has audio renditions.
     */
    final boolean alternateAudio;

    /**
     * The target duration the segments of HLS playlists are cut to fit, in seconds: the declared one, or else the
     * segment duration rounded to whole seconds, at least one (see {@link PackagingOptions#targetDuration()}).
     */
    final long boundSeconds;

    /**
     * The stream whose segments set the boundaries of the WebVTT segments: the first with video, or else the
     * first audio stream.
     */
    private Output reference;

    /**
     * The latest decoding time written for each audio and video track, in microseconds, by clock slot.
     */
    private long[] latest = new long[0];

    /**
     * The availability start of a dynamic DASH manifest and the time of HLS program dates.
     */
    final Instant start;

    /**
     * The HLS protocol version of every playlist.
     */
    final int version;

    /**
     * Whether the master playlist has been written during an event or live presentation.
     */
    private boolean masterWritten;

    /**
     * Whether the presentation has ended.
     */
    boolean ended;

    /**
     * Whether the muxers were finished or closed.
     */
    private boolean released;

    /**
     * The latest publish time of the dynamic DASH manifest.
     */
    Instant published;

    /**
     * A boundary whose time the cue reference has not placed yet.
     */
    static final long UNPLACED = Long.MIN_VALUE;

    /**
     * A boundary that starts no period: placed at the time of an earlier one, or not reached before the end.
     */
    static final long SKIPPED = Long.MAX_VALUE;

    /**
     * The media times of the period boundaries the options ask for, in microseconds.
     */
    private final long[] cues;

    /**
     * The time each period boundary was placed at, in microseconds of the cue reference's packets, or
     * {@link #UNPLACED} or {@link #SKIPPED}.
     */
    final long[] boundaries;

    /**
     * The stream that places the period boundaries: the first video stream, or else the first audio stream.
     */
    Output cueReference;

    /**
     * The events the manifests list, in the order they were added.
     */
    final List<EventMessage> events = new ArrayList<>();

    /**
     * The schemes and values of the events carried in band, each once, as {@code {schemeIdUri, value}}.
     */
    final Set<List<String>> inbandSchemes = new LinkedHashSet<>();

    /**
     * Constructs the presentation, creating the muxers of every stream.
     *
     * @param members the renditions, with their tracks
     * @param output the destination of the files
     * @param options the packaging options
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported if a muxer rejects a track
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    Presentation(List<Member> members, PackageOutput output, PackagingOptions options) throws IOException,
            MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        this.members = List.copyOf(members);
        this.output = new OwedOutput(output);
        this.options = options;
        this.keys = Keys.of(options);
        this.alternateAudio = members.stream().anyMatch(member -> member.kind() == Rendition.Kind.AUDIO);
        this.boundSeconds = options.targetDuration().isPresent() ? options.targetDuration().getAsInt()
                : Math.max(1, (Math.min(options.segmentMicros(), Long.MAX_VALUE / 4) + 500_000) / 1_000_000);
        this.start = options.programDateTime().orElseGet(() -> Instant.now().truncatedTo(ChronoUnit.MILLIS));
        this.cues = options.periodStarts().stream().mapToLong(Long::longValue).toArray();
        this.boundaries = new long[cues.length];
        Arrays.fill(boundaries, UNPLACED);
        var cmaf = options.segmentFormat() == PackagingOptions.SegmentFormat.CMAF;
        var version = Manifests.hlsVersion(cmaf, options.byteRanges());
        if (keys != null) {
            version = Math.max(version, keys.hlsVersion());
        }
        if (options.trickPlay() && options.hlsEnabled()) {
            version = Math.max(version, cmaf ? 4 : 5);
        }
        this.version = version;
        try {
            writeKeyFile();
            for (var member : this.members) {
                plan(member);
            }
            checkNames();
            for (var candidate : outputs) {
                if (candidate.role == Role.SUBTITLES || candidate.role == Role.TEXT || candidate.role == Role.TRICK) {
                    continue;
                }
                if (reference == null || candidate.hasVideo() && !reference.hasVideo()) {
                    reference = candidate;
                }
            }
            for (var candidate : outputs) {
                candidate.stream.onSegment(stream -> segmentDone(candidate));
                candidate.firstSegment = new int[cues.length];
                Arrays.fill(candidate.firstSegment, -1);
                if (cueReference == null && candidate.role == Role.VIDEO) {
                    cueReference = candidate;
                }
            }
            for (var candidate : outputs) {
                if (cueReference == null && candidate.role == Role.AUDIO) {
                    cueReference = candidate;
                }
            }
            for (var member : options.preselections()) {
                checkPreselection(member);
            }
            for (var event : options.events()) {
                addEvent(event);
            }
        } catch (Throwable exception) {
            close();
            throw exception;
        }
    }

    /**
     * Checks that the components of a preselection name renditions whose audio is a stream of its own.
     *
     * @param preselection the preselection, whose components name renditions
     * @throws IllegalArgumentException if a component names no rendition, or one without its own audio stream
     */
    private void checkPreselection(Preselection preselection) {
        for (var name : preselection.components()) {
            if (audioOf(name) == null) {
                throw new IllegalArgumentException("preselection " + preselection.id() + " names " + name
                        + ", which is no rendition with an audio stream of its own");
            }
        }
    }

    /**
     * Returns the audio stream of a rendition.
     *
     * @param name the rendition name
     * @return its CMAF audio stream, or {@code null}
     */
    Output audioOf(String name) {
        for (var candidate : outputs) {
            if (candidate.role == Role.AUDIO && candidate.member.name.equals(name)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * Adds a timed event: to the events the manifests list (the DASH manifest's event streams, the date ranges of
     * the HLS media playlists), or to the segments of every stream that carries events in band, the video streams
     * or, without video, the audio streams.
     *
     * @param event the event message, timed on the presentation timeline
     * @throws IllegalArgumentException if the DASH manifest cannot hold the event's message data, an HLS date
     * range its scheme or value, or transport stream segments its scheme
     * @throws IllegalStateException if the presentation has neither a DASH manifest nor HLS playlists with a program
     * date and time for an event delivered in the manifests, or neither CMAF nor transport stream segments for one
     * delivered in band
     */
    void addEvent(EventMessage event) {
        if (options.eventDelivery() == PackagingOptions.EventDelivery.MANIFEST) {
            if (!options.dashEnabled() && options.programDateTime().isEmpty()) {
                throw new IllegalStateException("events delivered in the manifests need a DASH manifest, or HLS "
                        + "playlists with a program date and time");
            }
            if (options.dashEnabled()) {
                Manifests.checkEvent(event);
            }
            if (options.hlsEnabled() && options.programDateTime().isPresent()) {
                Manifests.checkDateRange(event);
            }
            events.add(event);
            return;
        }
        if (options.segmentFormat() == PackagingOptions.SegmentFormat.MPEG_TS) {
            checkTransportEvent(event);
            for (var candidate : outputs) {
                if (candidate.eventTracks != null) {
                    var index = 0;
                    while (index < candidate.pendingEvents.size()
                            && candidate.pendingEvents.get(index).presentationMicros() <= event.presentationMicros()) {
                        index++;
                    }
                    candidate.pendingEvents.add(index, event);
                }
            }
            return;
        }
        if (options.segmentFormat() != PackagingOptions.SegmentFormat.CMAF) {
            throw new IllegalStateException("events delivered in band need CMAF or MPEG-TS segments");
        }
        inbandSchemes.add(List.of(event.schemeIdUri(), event.value()));
        for (var candidate : outputs) {
            if (carriesEvents(candidate) && candidate.muxer instanceof FragmentedMp4Muxer muxer) {
                muxer.addEventMessage(event);
            }
        }
    }

    /**
     * Checks that transport stream segments can carry an event in band: SCTE-35 splice information
     * ({@code urn:scte:scte35:2013:bin}) as an SCTE 35 stream, or ID3 timed metadata ({@code
     * https://aomedia.org/emsg/ID3} or {@code https://developer.apple.com/streaming/emsg-id3}) as an ID3 timed metadata
     * stream.
     *
     * @param event the event to carry
     * @throws IllegalArgumentException if the event is of another scheme
     */
    static void checkTransportEvent(EventMessage event) {
        if (transportEventTrack(event) < 0) {
            throw new IllegalArgumentException("transport stream segments carry SCTE-35 splice information ("
                    + SCTE35_SCHEME + ") and ID3 timed metadata (" + ID3_SCHEME + ") in band, not events of "
                    + event.schemeIdUri());
        }
    }

    /**
     * {@return the index of the data track of a transport stream that carries an event, 0 for SCTE-35 splice
     * information and 1 for ID3 timed metadata, or -1 for an event of another scheme}
     *
     * @param event the event to carry
     */
    private static int transportEventTrack(EventMessage event) {
        return switch (event.schemeIdUri()) {
            case SCTE35_SCHEME -> 0;
            case ID3_SCHEME, APPLE_ID3_SCHEME -> 1;
            default -> -1;
        };
    }

    /**
     * Writes the pending events of a transport stream that carries events in band whose presentation time is at most
     * a time, each as a packet of its data track at its presentation time.
     *
     * @param target the output
     * @param time the presentation time reached, in microseconds; {@link Long#MAX_VALUE} for every event
     */
    private void writeEvents(Output target, long time) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        while (!target.pendingEvents.isEmpty() && target.pendingEvents.getFirst().presentationMicros() <= time) {
            var event = target.pendingEvents.removeFirst();
            var index = transportEventTrack(event);
            var track = target.eventTracks[index];
            // an event whose time has passed goes with the next packet, after those already written
            var pts = Math.max(target.lastEventTimes[index],
                    Rational.MICROSECONDS.rescale(Math.max(0, event.presentationMicros()), track.timeBase()));
            target.lastEventTimes[index] = pts;
            var duration = event.duration() == EventMessage.UNKNOWN_DURATION ? Packet.UNKNOWN_DURATION
                    : Rational.timeBaseOf(event.timescale()).rescale(event.duration(), track.timeBase());
            writeTo(target.muxer, new Packet(track.id(), event.messageData(), pts, pts, duration, true));
        }
    }

    /**
     * {@return whether a stream carries the events delivered in band: a video stream, or an audio stream of a
     * presentation without video}
     *
     * @param candidate the stream
     */
    boolean carriesEvents(Output candidate) {
        if (candidate.role == Role.VIDEO) {
            return true;
        }
        return candidate.role == Role.AUDIO && outputs.stream().noneMatch(other -> other.role == Role.VIDEO);
    }

    /**
     * Writes the key file of the encryption, when it names one.
     */
    private void writeKeyFile() throws IOException, InterruptedException {
        if (keys == null || keys.settings.keyFileName().isEmpty()) {
            return;
        }
        var keyFile = keys.settings.keyFileName().get();
        var sink = output.open(keyFile);
        try {
            sink.write(ByteBuffer.wrap(keys.settings.key()));
            sink.finish();
        } finally {
            sink.close();
        }
        files.add(keyFile);
    }

    /**
     * Creates the streams of a rendition and routes its tracks to them.
     *
     * @param member the rendition
     * @throws IllegalArgumentException if the rendition declares closed captions without video that carries them
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    private void plan(Member member) throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        if (!member.rendition.closedCaptions().isEmpty()
                && (member.video == null || !ClosedCaptions.carries(member.video.codec()))) {
            throw new IllegalArgumentException("rendition " + member.name + " declares closed captions without video "
                    + "that carries them (H.264, HEVC, VVC, MPEG-1 or MPEG-2 video, AV1)");
        }
        var format = options.segmentFormat();
        var ts = format == PackagingOptions.SegmentFormat.MPEG_TS;
        var packed = format == PackagingOptions.SegmentFormat.PACKED_AUDIO;
        switch (member.kind()) {
            case VARIANT -> {
                Output videoOutput;
                var iFrames = member.video != null && options.trickPlay() && options.hlsEnabled();
                if (packed) {
                    videoOutput = member.video != null ? tsOutput(member, member.name + "_video", Role.VIDEO,
                            List.of(member.video), iFrames) : null;
                    if (member.audio != null) {
                        packedOutput(member, member.name + "_audio", member.audio);
                    }
                } else if (ts) {
                    var tracks = new ArrayList<Track>();
                    if (member.video != null) {
                        tracks.add(member.video);
                    }
                    if (member.audio != null) {
                        tracks.add(member.audio);
                    }
                    var muxed = tsOutput(member, member.name, Role.MUXED, tracks, iFrames);
                    videoOutput = member.video != null ? muxed : null;
                } else {
                    videoOutput = member.video != null ? trackOutput(member, member.name + "_video", Role.VIDEO,
                            member.video, iFrames) : null;
                    if (member.audio != null) {
                        trackOutput(member, member.name + "_audio", Role.AUDIO, member.audio, false);
                    }
                }
                if (videoOutput != null && options.trickPlay() && options.dashEnabled()) {
                    var trick = trackOutput(member, member.name + "_trick", Role.TRICK, member.video, false);
                    trick.main = videoOutput;
                }
            }
            case AUDIO -> {
                if (ts) {
                    tsOutput(member, member.name, Role.AUDIO, List.of(member.audio), false);
                } else if (packed) {
                    packedOutput(member, member.name + "_audio", member.audio);
                } else {
                    trackOutput(member, member.name + "_audio", Role.AUDIO, member.audio, false);
                }
            }
            case SUBTITLES -> {
                if (options.hlsEnabled()) {
                    var stream = new SegmentedStream(member.name, member.name, List.of(member.text), ".vtt", false,
                            output, files);
                    var subtitles = new Output(stream, Role.SUBTITLES, member);
                    subtitles.subtitles = new WebVttSegments(stream, member.text, ts || packed ? TS_ZERO : 0);
                    outputs.add(subtitles);
                    route(member, member.text, packet -> subtitles.subtitles.add(packet));
                }
                if (options.dashEnabled()) {
                    textOutput(member);
                }
            }
        }
    }

    /**
     * Creates a transport stream output and routes its tracks to it.
     *
     * @param member the rendition
     * @param name the stream name
     * @param role the kind of stream
     * @param tracks the tracks, video first
     * @param iFrames whether an I-frame playlist describes the stream
     * @return the output
     */
    private Output tsOutput(Member member, String name, Role role, List<Track> tracks, boolean iFrames)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, InterruptedException {
        var stream = new SegmentedStream(name, member.name, tracks, ".ts", options.byteRanges(), output, files);
        var target = new Output(stream, role, member);
        outputs.add(target);
        if (iFrames) {
            target.iFrames = true;
            stream.scanKeyFrames(SegmentedStream.Scan.TRANSPORT_STREAM);
        }
        // the cutter ends the segments, transport streams being HLS only
        var builder = TsMuxerOptions.builder().segmentMicros(Long.MAX_VALUE).timestampOriginMicros(0);
        if (keys != null && keys.settings.method() == PackagingEncryption.Method.SAMPLE_AES) {
            builder.sampleAes(keys.settings.key(), keys.iv);
        } else if (keys != null) {
            stream.encryptSegments(keys.settings.key(), keys.iv);
        }
        var muxer = new TsMuxer(segment -> stream.openSegment(segment.sequenceNumber(), segment.startMicros(),
                segment.durationMicros(), segment.independent()), builder.build());
        target.muxer = muxer;
        for (var track : tracks) {
            declare(muxer, track, member.name);
        }
        var carrier = tracks.getFirst();
        if (options.eventDelivery() == PackagingOptions.EventDelivery.IN_BAND
                && options.segmentFormat() == PackagingOptions.SegmentFormat.MPEG_TS
                && (carrier instanceof VideoTrack || members.stream().noneMatch(other -> other.video != null))) {
            // SCTE-35 splice information and ID3 timed metadata, on identifiers after the media tracks'
            var id = 0;
            for (var track : tracks) {
                id = Math.max(id, track.id());
            }
            target.eventTracks = new DataTrack[]{
                    DataTrack.builder().id(id + 1).timeBase(Rational.timeBaseOf(90_000)).handler("scte35").build(),
                    DataTrack.builder().id(id + 2).timeBase(Rational.timeBaseOf(90_000)).handler("id3").build()};
            target.lastEventTimes = new long[]{Long.MIN_VALUE, Long.MIN_VALUE};
            for (var track : target.eventTracks) {
                muxer.addTrack(track);
            }
        }
        setTags(muxer, member, tracks);
        var video = tracks.stream().anyMatch(track -> track instanceof VideoTrack);
        var cutter = new SegmentCutter(name, video, options.segmentMicros(), boundSeconds, strictTarget(), false,
                (track, packet, cut) -> tsWrite(target, muxer, carrier, track, packet, cut));
        target.cutter = cutter;
        for (var track : tracks) {
            route(member, track, packet -> cutter.offer(track, packet, false));
        }
        return target;
    }

    /**
     * Writes a packet of a transport stream output, as its cutter passes it on: the events it carries in band up to
     * the packet, the packet, starting a new segment with it when the cutter cuts there, and the events at its time.
     *
     * @param target the output
     * @param muxer the output's muxer
     * @param carrier the track whose packets carry the events in band
     * @param track the track of the packet
     * @param packet the packet to write
     * @param cut whether a new segment starts with the packet
     */
    private void tsWrite(Output target, TsMuxer muxer, Track carrier, Track track, Packet packet, boolean cut)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, InterruptedException {
        var stream = target.stream;
        var stamp = packet.dts() != Packet.NO_TIMESTAMP ? packet.dts() : packet.pts();
        var reached = track == carrier && target.eventTracks != null && stamp != Packet.NO_TIMESTAMP
                ? track.timeBase().toMicros(stamp) : Long.MIN_VALUE;
        if (reached != Long.MIN_VALUE) {
            // the events before the packet, which may open the next segment, stay in the segment it ends
            writeEvents(target, reached - 1);
        }
        if (track instanceof VideoTrack) {
            target.samples++;
        }
        if (track instanceof AudioTrack) {
            stream.audioFrames.putIfAbsent(track.id(), packet.data());
        }
        if (track instanceof VideoTrack && packet.keyframe()) {
            if (stream.keyFrame == null) {
                stream.keyFrame = packet.data();
            }
            if (target.iFrames) {
                stream.pendingKeyTimes.add(track.timeBase().toMicros(presentationTime(packet)));
            }
        }
        if (cut) {
            muxer.startSegment();
        }
        writeTo(muxer, packet);
        if (reached != Long.MIN_VALUE) {
            // an event at the packet's time goes with it, into the segment the packet opens
            writeEvents(target, reached);
        }
    }

    /**
     * {@return whether a segment of an HLS playlist that cannot fit the target duration fails packaging: in an event
     * or live presentation, whose playlists declare the target before the segments exist, and with a declared
     * target; on demand without one, the target is the longest segment}
     */
    private boolean strictTarget() {
        return options.presentation() != PackagingOptions.Presentation.ON_DEMAND
                || options.targetDuration().isPresent();
    }

    /**
     * Creates the packed audio output of an audio track and routes the track to it.
     *
     * @param member the rendition
     * @param name the stream name
     * @param track the audio track
     */
    private void packedOutput(Member member, String name, AudioTrack track) throws IOException,
            MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
        var declared = TagCarry.withoutEmbeddedTags(withLanguage(track, member));
        var stream = new SegmentedStream(name, member.name, List.of(declared),
                PackedAudioMuxer.extension(track.codec()), options.byteRanges(), output, files);
        var target = new Output(stream, Role.AUDIO, member);
        outputs.add(target);
        byte[] key = null;
        if (keys != null && keys.settings.method() == PackagingEncryption.Method.SAMPLE_AES) {
            key = keys.settings.key();
        } else if (keys != null) {
            stream.encryptSegments(keys.settings.key(), keys.iv);
        }
        var iv = key == null ? null : keys.iv;
        // the cutter ends the segments, packed audio being HLS only
        var muxer = new PackedAudioMuxer((sequence, startMicros, durationMicros) -> stream.openSegment(sequence,
                startMicros, durationMicros, true), Long.MAX_VALUE, TS_ZERO, key, iv);
        target.muxer = muxer;
        declare(muxer, declared, member.name);
        var cutter = new SegmentCutter(name, false, options.segmentMicros(), boundSeconds, strictTarget(), false,
                (ignored, packet, cut) -> {
                    stream.audioFrames.putIfAbsent(track.id(), packet.data());
                    if (cut) {
                        muxer.startSegment();
                    }
                    writeTo(muxer, packet);
                });
        target.cutter = cutter;
        route(member, track, packet -> cutter.offer(track, packet, false));
    }

    /**
     * Creates the output of one track in the segment format of the options, CMAF or WebM, and routes the track to
     * it.
     *
     * @param member the rendition
     * @param name the stream name
     * @param role the kind of stream: video, audio or trick play
     * @param track the track the output carries
     * @param iFrames whether an I-frame playlist describes the stream
     * @return the output
     */
    private Output trackOutput(Member member, String name, Role role, Track track, boolean iFrames) throws IOException,
            MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        if (options.segmentFormat() == PackagingOptions.SegmentFormat.WEBM) {
            return webmOutput(member, name, role, track);
        }
        return cmafOutput(member, name, role, track, iFrames);
    }

    /**
     * Creates a WebM output of one track and routes the track to it.
     *
     * @param member the rendition
     * @param name the stream name
     * @param role the kind of stream: video, audio or trick play
     * @param track the track the output carries
     * @return the output
     */
    private Output webmOutput(Member member, String name, Role role, Track track) throws IOException,
            MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        var declared = role == Role.AUDIO ? TagCarry.withoutEmbeddedTags(withLanguage(track, member)) : track;
        var stream = new SegmentedStream(name, member.name, List.of(declared), ".webm", options.byteRanges(), output,
                files);
        var target = new Output(stream, role, member);
        outputs.add(target);
        WebmEncryption encryption = null;
        if (keys != null) {
            var builder = WebmEncryption.builder().keyId(keys.settings.keyId().orElseThrow()).key(keys.settings.key());
            if (keys.iv != null) {
                // a WebM initialization vector is the eight bytes a Common Encryption one starts with
                builder.initializationVector(Arrays.copyOf(keys.iv, 8));
            }
            encryption = builder.build();
        }
        var muxer = new WebmSegmentMuxer(stream, options.segmentMicros(), options.segmentIndex(), encryption);
        target.muxer = muxer;
        declare(muxer, declared, member.name);
        setTags(muxer, member, List.of(declared));
        attach(member, target, track);
        return target;
    }

    /**
     * Creates a CMAF output of one track and routes the track to it.
     *
     * @param member the rendition
     * @param name the stream name
     * @param role the kind of stream: video, audio or trick play
     * @param track the track the output carries
     * @param iFrames whether an I-frame playlist describes the stream
     * @return the output
     */
    private Output cmafOutput(Member member, String name, Role role, Track track, boolean iFrames) throws IOException,
            MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        var declared = role == Role.AUDIO ? TagCarry.withoutEmbeddedTags(withLanguage(track, member)) : track;
        var stream = new SegmentedStream(name, member.name, List.of(declared), ".m4s", options.byteRanges(), output,
                files);
        var target = new Output(stream, role, member);
        outputs.add(target);
        if (iFrames) {
            target.iFrames = true;
            stream.scanKeyFrames(SegmentedStream.Scan.FRAGMENTS);
        }
        if (keys != null && keys.settings.method() == PackagingEncryption.Method.AES_128) {
            stream.encryptSegments(keys.settings.key(), keys.iv);
        }
        var lowLatency = options.partMicros().isPresent() && role != Role.TRICK;
        if (lowLatency) {
            stream.lowLatency(ignored -> partDone(target), options.hlsEnabled());
        } else if (options.hlsEnabled()) {
            // a trick-play stream is DASH's alone, but cut where its video stream is: as writeMedia cuts a
            // low-latency one, which cannot wait for the next key frame
            var trick = role == Role.TRICK;
            target.cutter = new SegmentCutter(name, role != Role.AUDIO, options.segmentMicros(), boundSeconds,
                    strictTarget() && !trick, trick && options.partMicros().isPresent(),
                    (written, packet, cut) -> writeMedia(target, written, packet, cut));
        }
        var muxer = cmafMuxer(target, fragmentOptions(keys != null && keys.settings.method()
                != PackagingEncryption.Method.AES_128, lowLatency || target.cutter != null));
        declare(muxer, declared, member.name);
        setTags(muxer, member, List.of(declared));
        attach(member, target, track);
        return target;
    }

    /**
     * Routes a track to the CMAF or WebM output of one track: every packet, or the key frames of a trick-play
     * stream, timed by their presentation times.
     *
     * @param member the rendition
     * @param target the output
     * @param track the track the output carries
     */
    private void attach(Member member, Output target, Track track) {
        var stream = target.stream;
        if (target.role == Role.TRICK) {
            route(member, track, packet -> {
                if (!packet.keyframe()) {
                    return;
                }
                target.samples++;
                if (stream.keyFrame == null) {
                    stream.keyFrame = packet.data();
                }
                var time = presentationTime(packet);
                admit(target, track, packet.withTiming(time, time, Packet.UNKNOWN_DURATION));
            });
        } else {
            route(member, track, packet -> {
                if (track instanceof VideoTrack) {
                    target.samples++;
                }
                if (track instanceof AudioTrack) {
                    stream.audioFrames.putIfAbsent(track.id(), packet.data());
                }
                if (stream.keyFrame == null && track instanceof VideoTrack && packet.keyframe()) {
                    stream.keyFrame = packet.data();
                }
                admit(target, track, packet);
            });
        }
    }

    /**
     * Creates the CMAF text output of a subtitle rendition: WebVTT ({@code wvtt}) cues, converted from other text
     * subtitle codecs, or TTML documents ({@code stpp}).
     *
     * @param member the subtitle rendition
     */
    private void textOutput(Member member) throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        var source = member.text;
        var passThrough = source.codec() == Codec.WEBVTT || source.codec() == Codec.TTML;
        Track declared = passThrough ? source : SubtitleEncoder.track(Codec.WEBVTT, source.id());
        declared = withLanguage(declared, member);
        if (declared.language().isEmpty() && source.language().isPresent() && !passThrough) {
            declared = ((DataTrack) declared).toBuilder().language(source.language().get()).build();
        }
        var stream = new SegmentedStream(member.name + "_text", member.name, List.of(declared), ".m4s",
                options.byteRanges(), output, files);
        var target = new Output(stream, Role.TEXT, member);
        outputs.add(target);
        var muxer = cmafMuxer(target, fragmentOptions(false, false));
        declare(muxer, declared, member.name);
        setTags(muxer, member, List.of(declared));
        var text = declared;
        if (passThrough) {
            route(member, source, packet -> {
                if (stream.keyFrame == null) {
                    stream.keyFrame = packet.data();
                }
                admit(target, text, packet);
            });
            return;
        }
        var decoder = new SubtitleDecoder(source);
        var encoder = new SubtitleEncoder(declared);
        route(member, source, packet -> {
            for (var cue : decodeCues(decoder, packet)) {
                admit(target, text, encoder.encode(cue, SubtitleMarkup.WEBVTT));
            }
        });
        drained.add(decoder);
        drains.add(() -> {
            for (var cue : decoder.flush(SubtitleMarkup.WEBVTT)) {
                admit(target, text, encoder.encode(cue, SubtitleMarkup.WEBVTT));
            }
        });
    }

    /**
     * Decodes the cues of a packet of a text subtitle track other than WebVTT and TTML, in WebVTT markup.
     *
     * @param decoder the decoder of the track
     * @param packet the packet to write
     * @return the cues
     * @throws MediaException.Malformed if the packet's subtitle data is corrupt
     */
    private static List<SubtitleCue> decodeCues(SubtitleDecoder decoder, Packet packet)
            throws MediaException.Malformed {
        try {
            return decoder.decodeAll(packet, SubtitleMarkup.WEBVTT);
        } catch (MediaException.Malformed exception) {
            throw exception;
        } catch (MediaException exception) {
            throw new AssertionError("a text subtitle packet other than TTML fails to decode only when it is corrupt",
                    exception);
        }
    }

    /**
     * Writes a packet to the muxer of a CMAF stream, starting a new segment at each period boundary the packet
     * passes, or holds it back while the cue reference has not placed the boundary it reaches.
     *
     * @param target the CMAF stream
     * @param track the track of the packet, whose time base times it
     * @param packet the packet of the track to write
     */
    private void admit(Output target, Track track, Packet packet) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        if (cues.length == 0) {
            cut(target, track, packet, false);
            return;
        }
        if (!target.held.isEmpty() || mustHold(target, track, packet)) {
            target.held.addLast(packet);
            return;
        }
        pass(target, track, packet);
    }

    /**
     * {@return whether a packet must wait for the cue reference to place the next boundary}
     *
     * @param target the CMAF stream
     * @param track the track of the packet
     * @param packet the packet of the track to write
     */
    private boolean mustHold(Output target, Track track, Packet packet) {
        return target != cueReference && target.boundary < cues.length && boundaries[target.boundary] == UNPLACED
                && micros(track, packet) >= cues[target.boundary];
    }

    /**
     * Writes a packet that need not wait: places the boundaries the cue reference reaches, starts a new segment at
     * each boundary the packet passes, and releases the packets the placed boundaries held back.
     *
     * @param target the CMAF stream
     * @param track the track of the packet
     * @param packet the packet of the track to write
     */
    private void pass(Output target, Track track, Packet packet) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        var time = micros(track, packet);
        var eligible = !(target.role == Role.VIDEO || target.role == Role.TRICK) || packet.keyframe();
        var placed = false;
        var cut = false;
        while (target.boundary < cues.length) {
            var index = target.boundary;
            if (boundaries[index] == UNPLACED) {
                if (target != cueReference || time < cues[index] || !eligible) {
                    break;
                }
                boundaries[index] = time;
                for (var later = index + 1; later < cues.length && cues[later] <= time; later++) {
                    boundaries[later] = SKIPPED;
                }
                placed = true;
            }
            if (boundaries[index] == SKIPPED) {
                target.boundary++;
                continue;
            }
            if (time < boundaries[index] || !eligible) {
                break;
            }
            if (!cut) {
                if (target.muxer instanceof WebmSegmentMuxer webm) {
                    webm.startSegment();
                    deliver();
                }
                cut = true;
            }
            target.boundary++;
        }
        cut(target, track, packet, cut);
        if (cut) {
            // the cut flushed the fragment before the packet: the period's segments start with the next one
            for (var index = 0; index < target.boundary; index++) {
                if (target.firstSegment[index] < 0 && boundaries[index] != SKIPPED) {
                    target.firstSegment[index] = target.stream.segments.size();
                }
            }
        }
        if (placed) {
            release();
        }
    }

    /**
     * Writes a packet of a CMAF stream through its cutter, which cuts the segments of HLS playlists to the target
     * duration, or straight to its muxer.
     *
     * @param target the stream
     * @param track the track of the packet
     * @param packet the packet of the track to write
     * @param boundary whether a period boundary starts a new segment at the packet
     */
    private void cut(Output target, Track track, Packet packet, boolean boundary) throws IOException,
            MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        if (target.cutter != null) {
            target.cutter.offer(track, packet, boundary);
        } else {
            writeMedia(target, track, packet, boundary);
        }
    }

    /**
     * Writes a packet to the muxer of a CMAF or WebM stream, starting a new segment with it when asked. A low-latency
     * stream is cut into parts and segments here rather than by its muxer: a new segment starts at the first packet
     * that may start one (a key frame of video, any packet of audio) once the segment lasts the segment duration,
     * or where a period boundary starts one, and a new part starts before a packet that would take the part past
     * the part duration (judged by the packet's duration, or else by the step from the packet before), so that no
     * part exceeds it. With HLS playlists, whose segments must fit the target duration, a segment also ends at a
     * key frame when the next could come too late (the longest interval between key frames so far would take the
     * segment to the target duration plus half a second), or before an audio frame that would take it there;
     * parts already published cannot move to another segment, so the stream cannot wait to see where the next key
     * frame falls.
     *
     * @param target the stream
     * @param track the track of the packet
     * @param packet the packet of the track to write
     * @param boundary whether a new segment starts at the packet: a period boundary, or the cut of a
     * {@link SegmentCutter}
     * @throws MediaException.Unsupported.Feature if a low-latency segment of HLS playlists reaches the target
     * duration plus half a second without a key frame to end it
     * @throws IOException if writing a file of the package fails
     * @throws MediaException.Malformed if the muxer reads the packet's data and that data is corrupt
     * @throws MediaException.Unsupported if the muxer cannot store the packet, or a playlist cannot describe a
     * completed segment or part
     * @throws MediaException.LimitExceeded if the packet is above the default limits
     * @throws MediaException.CapacityExceeded if the packet makes a file exceed what its container can represent
     * @throws InterruptedException if the thread is interrupted while it waits for the output
     */
    private void writeMedia(Output target, Track track, Packet packet, boolean boundary) throws IOException,
            MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        if (!target.stream.isLowLatency()) {
            if (boundary && target.muxer instanceof FragmentedMp4Muxer fragmented) {
                fragmented.startFragment();
            }
            writeTo(target.muxer, packet);
            return;
        }
        var muxer = (FragmentedMp4Muxer) target.muxer;
        var stamp = packet.dts() != Packet.NO_TIMESTAMP ? packet.dts() : packet.pts();
        var time = stamp == Packet.NO_TIMESTAMP ? target.lastTime : track.timeBase().toMicros(stamp);
        if (target.lastTime != Long.MIN_VALUE && time > target.lastTime) {
            target.lastStep = time - target.lastTime;
        }
        var step = packet.duration() > 0 ? track.timeBase().toMicros(packet.duration()) : target.lastStep;
        var presented = presentationTime(packet);
        var shown = presented == Packet.NO_TIMESTAMP ? Long.MIN_VALUE
                : Math.floorDiv(track.timeBase().toMicros(presented) + 500, 1000);
        if (shown != Long.MIN_VALUE) {
            if (target.lastPresented != Long.MIN_VALUE && shown > target.lastPresented) {
                target.presentedStep = shown - target.lastPresented;
            }
            target.lastPresented = shown;
            if (target.segmentStart != Long.MIN_VALUE && shown < target.segmentStart
                    && (target.role != Role.VIDEO || packet.keyframe())) {
                // the timestamps went back: the segment this packet starts ends where its own packets do
                target.presentedEnd = Long.MIN_VALUE;
            }
            var lasts = packet.duration() > 0 ? track.timeBase().toMicros(packet.duration()) : 0;
            target.presentedEnd = Math.max(target.presentedEnd,
                    Math.floorDiv(track.timeBase().toMicros(presented) + lasts + 500, 1000));
        }
        var key = target.role == Role.VIDEO && packet.keyframe();
        if (key && shown != Long.MIN_VALUE) {
            if (target.lastKey != Long.MIN_VALUE && shown > target.lastKey) {
                target.longestKey = Math.max(target.longestKey, shown - target.lastKey);
            }
            target.lastKey = shown;
        }
        var eligible = target.role != Role.VIDEO || packet.keyframe();
        var length = target.segmentStart == Long.MIN_VALUE || shown == Long.MIN_VALUE ? Long.MIN_VALUE
                : shown - target.segmentStart;
        var bounded = options.hlsEnabled();
        var limit = boundSeconds * 1000 + 500;
        if (bounded && length >= limit) {
            throw SegmentCutter.exceeded(target.stream.name, target.segmentStart, shown, boundSeconds);
        }
        boolean newSegment;
        if (target.segmentStart == Long.MIN_VALUE || boundary) {
            newSegment = true;
        } else if (!eligible || length == Long.MIN_VALUE) {
            newSegment = false;
        } else {
            // the next key frame comes at most the longest interval so far later, the next audio frame a frame later
            var next = target.role == Role.VIDEO ? target.longestKey
                    : packet.duration() > 0 ? Math.floorDiv(track.timeBase().toMicros(packet.duration()) + 500, 1000)
                    : target.presentedStep;
            newSegment = length < 0 || length >= Math.ceilDiv(options.segmentMicros(), 1000)
                    || bounded && length + next >= limit;
        }
        var segmentCut = newSegment && target.segmentStart != Long.MIN_VALUE;
        // two microseconds absorb the rounding of the packet times to microseconds
        var partCut = !newSegment && time + step - target.partStart > options.partMicros().getAsLong() + 2;
        if (segmentCut || partCut) {
            muxer.startFragment();
        }
        if (newSegment && shown != Long.MIN_VALUE) {
            target.segmentStart = shown;
        }
        if (newSegment || partCut) {
            target.partStart = time;
        }
        target.lastTime = time;
        writeTo(muxer, packet);
        if (segmentCut) {
            // the cut flushed the last part of the segment before the packet: the packet opens the next segment
            target.stream.startSegment();
            deliver();
        }
    }

    /**
     * Reacts to a low-latency part of an output: for HLS, rewrites its media playlists, and the master playlist
     * once every stream has a segment.
     *
     * @param target the output that wrote the part
     */
    private void partDone(Output target) throws IOException, MediaException.Unsupported.Feature, InterruptedException {
        if (ended || !options.hlsEnabled()) {
            return;
        }
        writePlaylists(target);
        if (!masterWritten && ready()) {
            masterWritten = true;
            writeFile(options.masterPlaylistName(), Manifests.masterPlaylist(this));
        }
    }

    /**
     * Writes the held packets that no longer wait, in order, stream by stream.
     */
    private void release() throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        for (var candidate : outputs) {
            var track = candidate.stream.tracks.getFirst();
            while (!candidate.held.isEmpty() && !mustHold(candidate, track, candidate.held.peekFirst())) {
                pass(candidate, track, candidate.held.removeFirst());
            }
        }
    }

    /**
     * Skips the period boundaries the cue reference never reached and writes every held packet, before the muxers
     * finish.
     */
    private void endPeriods() throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        if (cues.length == 0) {
            return;
        }
        for (var index = 0; index < boundaries.length; index++) {
            if (boundaries[index] == UNPLACED) {
                boundaries[index] = SKIPPED;
            }
        }
        release();
    }

    /**
     * Returns the time of a packet on the timeline of the segments, in microseconds: its presentation time, less the
     * priming of an audio track, which the edit list of its CMAF track skips ({@link AudioTrack#skipSamples()} and
     * the Opus pre-skip, as {@link FragmentedMp4Muxer} writes them), so that a period boundary falls where players
     * present it.
     *
     * @param track the track of the packet
     * @param packet the packet, possibly without a timestamp
     * @return the time, or {@link Long#MIN_VALUE} for a packet without a timestamp
     */
    private static long micros(Track track, Packet packet) {
        var time = presentationTime(packet);
        if (time == Packet.NO_TIMESTAMP) {
            return Long.MIN_VALUE;
        }
        var micros = track.timeBase().toMicros(time);
        if (track instanceof AudioTrack audio) {
            if (audio.sampleRate() > 0 && audio.skipSamples() > 0) {
                micros -= Rational.timeBaseOf(audio.sampleRate()).toMicros(audio.skipSamples());
            }
            var preSkip = audio.codec() == Codec.OPUS ? AudioConfigs.opusPreSkip(audio.codecConfig().orElse(null))
                    : -1;
            if (preSkip > 0) {
                micros -= Rational.timeBaseOf(48_000).toMicros(preSkip);
            }
        }
        return micros;
    }

    /**
     * Returns a track with the language its rendition declares.
     *
     * @param track the track the output carries
     * @param member the rendition
     * @return the track, with the rendition's language as an ISO 639-2 code when it declares one
     */
    private static Track withLanguage(Track track, Member member) {
        if (member.rendition.language().isEmpty()) {
            return track;
        }
        var code = Languages.bibliographicCode(member.rendition.language().get());
        return switch (track) {
            case VideoTrack video -> video.toBuilder().language(code).build();
            case AudioTrack audio -> audio.toBuilder().language(code).build();
            case DataTrack data -> data.toBuilder().language(code).build();
        };
    }

    /**
     * Returns the fragment options of CMAF streams.
     *
     * @param encrypted whether the samples are encrypted with Common Encryption
     * @param cutHere whether the packager cuts the stream's segments rather than the muxer: a stream written in
     * low-latency parts, which {@link #writeMedia(Output, Track, Packet, boolean)} cuts, or one a
     * {@link SegmentCutter} cuts
     * @return the options
     */
    private FragmentedMp4MuxerOptions fragmentOptions(boolean encrypted, boolean cutHere) {
        var builder = (options.segmentIndex() ? FragmentedMp4MuxerOptions.dashOnDemand()
                : FragmentedMp4MuxerOptions.cmaf()).toBuilder().fragmentMicros(options.segmentMicros());
        if (cutHere) {
            builder.fragmentMicros(Long.MAX_VALUE).keyframeAligned(false);
        }
        if (encrypted) {
            builder.encryption(keys.commonEncryption());
        }
        return builder.build();
    }

    /**
     * Creates the CMAF muxer of an output: a segmented muxer, or a single-file muxer whose layout is recorded at
     * the end when the options ask for a single segment index.
     *
     * @param target the output
     * @param fragmentOptions the fragment options
     * @return the muxer
     */
    private FragmentedMp4Muxer cmafMuxer(Output target, FragmentedMp4MuxerOptions fragmentOptions) throws IOException,
            InterruptedException {
        var stream = target.stream;
        FragmentedMp4Muxer muxer;
        if (fragmentOptions.segmentIndex() == FragmentedMp4MuxerOptions.SegmentIndex.SINGLE) {
            muxer = new FragmentedMp4Muxer(stream.openIndexed(), fragmentOptions);
            target.indexed = muxer;
        } else {
            muxer = new FragmentedMp4Muxer(stream.segmentSink(), fragmentOptions);
        }
        target.muxer = muxer;
        return muxer;
    }

    /**
     * Adds a route of a track, giving an audio or video track a clock slot.
     *
     * @param member the rendition
     * @param track the track whose packets the route receives
     * @param route the receiver of the packets
     */
    private void route(Member member, Track track, Route route) {
        var routes = member.routesOf(track.id());
        if (routes == null) {
            var slot = -1;
            if (track.kind() != TrackKind.DATA) {
                slot = latest.length;
                latest = new long[slot + 1];
                Arrays.fill(latest, Long.MIN_VALUE);
            }
            routes = new TrackRoutes(track, slot);
            member.routes.add(routes);
        }
        routes.receivers.add(route);
    }

    /**
     * Rejects two streams or playlists with one name.
     *
     * @throws IllegalArgumentException if two names collide
     */
    private void checkNames() {
        var names = new HashSet<String>();
        for (var candidate : outputs) {
            for (var name : List.of(candidate.stream.name + "#", candidate.playlistName(),
                    candidate.iFramePlaylistName())) {
                if (!names.add(name)) {
                    throw new IllegalArgumentException("two streams of the presentation are named " + name
                            + "; rename a rendition");
                }
            }
        }
        for (var name : List.of(options.masterPlaylistName(), options.manifestName())) {
            if (names.contains(name)) {
                throw new IllegalArgumentException("a stream playlist is named as the manifest " + name);
            }
        }
    }

    /**
     * Writes a packet of a rendition to the streams of its track.
     *
     * @param member the rendition index
     * @param packet the packet, carrying the track identifier of the rendition
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if a muxer rejects the packet
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted before the call, or while it waits for the files an
     * earlier call owes: the call had no effect. An interrupt while the call waits for a file of its own leaves that
     * operation and the later ones owed to the next call, and the call returns with the interrupt status set
     */
    void write(int member, Packet packet) throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        output.settle();
        shield.enter();
        output.defer();
        try {
            dispatch(member, packet);
        } finally {
            output.end();
            shield.exit();
        }
    }

    /**
     * Writes a packet of a rendition to the streams of its track, the body of {@link #write(int, Packet)}.
     *
     * @param member the rendition index
     * @param packet the packet to write
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if a muxer rejects the packet
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted outside a shielded body whose files are owed
     */
    private void dispatch(int member, Packet packet) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        var routes = members.get(member).routesOf(packet.trackId());
        if (routes == null) {
            return;
        }
        for (var route : routes.receivers) {
            route.write(packet);
        }
        if (routes.slot >= 0) {
            var time = packet.dts() != Packet.NO_TIMESTAMP ? packet.dts() : packet.pts();
            if (time != Packet.NO_TIMESTAMP) {
                latest[routes.slot] = Math.max(latest[routes.slot], routes.track.timeBase().toMicros(time));
                flushSubtitles(clock());
            }
        }
        deliver();
    }

    /**
     * {@return the time up to which every audio and video track has been written, or {@link Long#MIN_VALUE}}
     */
    private long clock() {
        var clock = Long.MAX_VALUE;
        for (var value : latest) {
            clock = Math.min(clock, value);
        }
        return latest.length == 0 ? Long.MIN_VALUE : clock;
    }

    /**
     * Writes the WebVTT segments the reference stream and the clock allow.
     *
     * @param clock the time up to which every cue has been written
     */
    private void flushSubtitles(long clock) throws IOException, InterruptedException {
        if (reference == null) {
            return;
        }
        for (var candidate : outputs) {
            if (candidate.subtitles != null) {
                candidate.subtitles.flush(reference.stream.segments, clock);
            }
        }
    }

    /**
     * Reacts to a media segment of an output: cuts subtitle segments and, for an event or live presentation,
     * rewrites the manifests.
     *
     * @param target the output that wrote the segment
     */
    private void segmentDone(Output target) throws IOException, MediaException.Unsupported.Feature,
            InterruptedException {
        if (target == reference) {
            flushSubtitles(clock());
        }
        if (options.presentation() == PackagingOptions.Presentation.ON_DEMAND || ended) {
            return;
        }
        if (options.hlsEnabled()) {
            writePlaylists(target);
            if (!masterWritten && ready()) {
                masterWritten = true;
                writeFile(options.masterPlaylistName(), Manifests.masterPlaylist(this));
            }
        }
        if (options.dashEnabled() && ready()) {
            writeFile(options.manifestName(), Manifests.dashManifest(this));
        }
        if (options.removeExpiredSegments()) {
            // a segment stays available for its own duration plus the window's after it leaves the window
            var first = Manifests.windowStart(this, target.stream);
            target.stream.removeBefore(first - (target.stream.segments.size() - first) - 1);
        }
    }

    /**
     * {@return whether every stream has a segment, so that the manifests can describe them all}
     */
    private boolean ready() {
        for (var candidate : outputs) {
            if (candidate.stream.segments.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Writes the HLS media playlist of an output, and its I-frame playlist once it lists a key frame: the parts of a
     * low-latency stream rewrite the media playlist before its first segment, whose key frame the I-frame playlist
     * addresses, is complete.
     *
     * @param target the output
     */
    private void writePlaylists(Output target) throws IOException, MediaException.Unsupported.Feature,
            InterruptedException {
        if (target.role == Role.TEXT || target.role == Role.TRICK) {
            return;
        }
        writeFile(target.playlistName(), Manifests.mediaPlaylist(this, target));
        if (target.iFrames && (ended || !target.stream.keyFrames.isEmpty())) {
            writeFile(target.iFramePlaylistName(), Manifests.iFramePlaylist(this, target));
        }
    }

    /**
     * Ends the presentation: finishes every muxer and writes the complete manifests.
     *
     * @return the description of what was written
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if a muxer rejects what was written
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted before the call, while it waits for the files an
     * earlier call owes, or while it writes its own files before it replaced or deleted a file that was there before:
     * the call had no effect (the files it wrote are taken back, see {@link OwedOutput#commit()}), and it may be made
     * again, or a write may follow. An interrupt once it replaced such a file does not stop it: it completes, and
     * returns with the interrupt status set
     */
    PackagingResult finish() throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        output.settle();
        var state = checkpoint();
        shield.enter();
        output.gather();
        PackagingResult result;
        try {
            // nothing reached the output: a failure other than the sink's takes the finish back whole
            try (var takeBack = Undo.of(state::run)) {
                try {
                    result = end();
                } catch (IOException | Error failure) {
                    // the presentation is unusable but for close()
                    takeBack.cancel();
                    releaseCheckpoints();
                    throw failure;
                }
                takeBack.cancel();
            }
        } finally {
            output.end();
            shield.exit();
        }
        var interrupted = false;
        try {
            output.commit();
        } catch (InterruptedException interrupt) {
            // the files are as before: the finish is taken back whole
            interrupted = true;
            state.run();
            throw interrupt;
        } finally {
            if (!interrupted) {
                releaseCheckpoints();
            }
        }
        return result;
    }

    /**
     * Lets go of what the checkpoints of the muxers keep for a finish that may be taken back.
     */
    private void releaseCheckpoints() {
        for (var checkpoint : kept) {
            checkpoint.release();
        }
        kept.clear();
    }

    /**
     * Records the whole state of the presentation between two calls, when its output owes nothing, for a finish
     * that is taken back: its outputs, muxers, streams and subtitle decoders, and the files of its output.
     *
     * @return drops the file operations owed since and puts the presentation back to this time, and forgets the
     * checkpoints of the muxers
     */
    private Runnable checkpoint() {
        var files = output.checkpoint();
        var outputStates = new ArrayList<Runnable>(outputs.size());
        for (var candidate : outputs) {
            outputStates.add(candidate.checkpoint(kept));
        }
        var decoderStates = new ArrayList<Runnable>(drained.size());
        for (var decoder : drained) {
            decoderStates.add(SubtitleCheckpoints.checkpoint(decoder));
        }
        var written = List.copyOf(this.files);
        var reference = this.reference;
        var latest = this.latest;
        var latestValues = latest.clone();
        var masterWritten = this.masterWritten;
        var ended = this.ended;
        var released = this.released;
        var published = this.published;
        var boundaries = this.boundaries.clone();
        var cueReference = this.cueReference;
        var events = List.copyOf(this.events);
        var inbandSchemes = List.copyOf(this.inbandSchemes);
        return () -> {
            files.run();
            outputStates.forEach(Runnable::run);
            decoderStates.forEach(Runnable::run);
            this.files.clear();
            this.files.addAll(written);
            this.reference = reference;
            System.arraycopy(latestValues, 0, latest, 0, latestValues.length);
            this.latest = latest;
            this.masterWritten = masterWritten;
            this.ended = ended;
            this.released = released;
            this.published = published;
            System.arraycopy(boundaries, 0, this.boundaries, 0, boundaries.length);
            this.cueReference = cueReference;
            this.events.clear();
            this.events.addAll(events);
            this.inbandSchemes.clear();
            this.inbandSchemes.addAll(inbandSchemes);
            kept.clear();
        };
    }

    /**
     * Ends the presentation with every file operation owed, the body of {@link #finish()}.
     *
     * @return the description of what was written
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if a muxer rejects what was written
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted outside a shielded body whose files are owed
     */
    private PackagingResult end() throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        released = true;
        endPeriods();
        for (var candidate : outputs) {
            if (candidate.cutter != null) {
                // the key frames of a trick-play stream end where its video does
                candidate.cutter.finish(candidate.main != null && candidate.main.cutter != null
                        ? candidate.main.cutter.end() : candidate.main != null ? candidate.main.presentedEnd
                        : Long.MIN_VALUE);
            } else if (candidate.stream.isLowLatency() && options.hlsEnabled()
                    && candidate.segmentStart != Long.MIN_VALUE
                    && candidate.presentedEnd - candidate.segmentStart >= boundSeconds * 1000 + 500) {
                // the last low-latency segment ends with the stream, past the target plus half a second
                throw SegmentCutter.exceeded(candidate.stream.name, candidate.segmentStart, candidate.presentedEnd,
                        boundSeconds);
            }
        }
        for (var drain : drains) {
            drain.run();
        }
        for (var candidate : outputs) {
            if (candidate.eventTracks != null) {
                writeEvents(candidate, Long.MAX_VALUE);
            }
            if (candidate.muxer != null) {
                candidate.muxer.finish();
            }
            candidate.stream.startSegment();
            deliver();
        }
        for (var candidate : outputs) {
            if (candidate.indexed != null) {
                candidate.stream.indexed(candidate.indexed.indexLayout().orElseThrow());
            }
        }
        for (var candidate : outputs) {
            if (candidate.subtitles != null) {
                candidate.subtitles.drain();
                if (reference != null) {
                    candidate.subtitles.flush(reference.stream.segments, Long.MAX_VALUE);
                }
            }
        }
        deliver();
        for (var candidate : outputs) {
            candidate.stream.finish();
        }
        deliver();
        closeStreams();
        ended = true;
        if (options.hlsEnabled()) {
            for (var candidate : outputs) {
                writePlaylists(candidate);
            }
            writeFile(options.masterPlaylistName(), Manifests.masterPlaylist(this));
        }
        if (options.dashEnabled()) {
            writeFile(options.manifestName(), Manifests.dashManifest(this));
        }
        var described = new ArrayList<PackagedStream>();
        for (var candidate : outputs) {
            var stream = candidate.stream;
            var codecs = stream.tracks.stream().map(Track::codec).toList();
            var kinds = stream.tracks.stream().map(Track::kind).toList();
            var format = switch (candidate.role) {
                case MUXED -> PackagedStream.Format.TRANSPORT_STREAM;
                case SUBTITLES -> PackagedStream.Format.WEBVTT;
                case TEXT -> PackagedStream.Format.CMAF;
                case AUDIO, VIDEO, TRICK -> switch (stream.extension()) {
                    case ".ts" -> PackagedStream.Format.TRANSPORT_STREAM;
                    case ".m4s" -> PackagedStream.Format.CMAF;
                    case ".webm" -> PackagedStream.Format.WEBM;
                    default -> PackagedStream.Format.PACKED_AUDIO;
                };
            };
            var playlist = options.hlsEnabled() && candidate.role != Role.TEXT && candidate.role != Role.TRICK
                    ? Optional.of(candidate.playlistName()) : Optional.<String>empty();
            var iFrames = candidate.iFrames ? Optional.of(candidate.iFramePlaylistName()) : Optional.<String>empty();
            described.add(new PackagedStream(stream.name, stream.rendition, candidate.member.kind(), format,
                    candidate.role == Role.TRICK, codecs, kinds,
                    candidate.role == Role.SUBTITLES ? "" : stream.codecString(), stream.segments.size(),
                    stream.longestSegment(), stream.durationMicros(), stream.peakBandwidth(),
                    stream.averageBandwidth(), playlist, iFrames));
        }
        return new PackagingResult(files, Optional.ofNullable(options.hlsEnabled() ? options.masterPlaylistName()
                : null), Optional.ofNullable(options.dashEnabled() ? options.manifestName() : null), durationMicros(),
                described);
    }

    /**
     * {@return the duration of the presentation: the end of its longest stream, in microseconds}
     */
    long durationMicros() {
        var duration = 0L;
        for (var candidate : outputs) {
            duration = Math.max(duration, candidate.stream.durationMicros());
        }
        return duration;
    }

    /**
     * Closes the single files of byte-range streams.
     */
    private void closeStreams() throws IOException {
        for (var candidate : outputs) {
            candidate.stream.close();
        }
    }

    /**
     * Releases the muxers and files of a presentation that did not finish; the manifests are not written. A file
     * that cannot be released is left to the system: the presentation is abandoned, and the failure that ended it
     * is the one its caller reports.
     */
    @Override
    public void close() {
        if (!released) {
            released = true;
            for (var candidate : outputs) {
                if (candidate.muxer != null) {
                    try {
                        candidate.muxer.close();
                    } catch (RuntimeException ignored) {
                        // closing after a failure must not hide it
                    }
                }
            }
            try {
                closeStreams();
            } catch (IOException _) {
                // see above
            }
        }
        // the files whose operations are owed are closed, the operations dropped
        output.abandon();
        releaseCheckpoints();
    }

    /**
     * Writes a text file, recording its name the first time.
     *
     * @param name the file name
     * @param text the content
     */
    private void writeFile(String name, String text) throws IOException, InterruptedException {
        var sink = output.open(name);
        try {
            sink.write(ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)));
            sink.finish();
        } finally {
            sink.close();
        }
        if (!files.contains(name)) {
            files.add(name);
        }
    }

    /**
     * Writes a packet to a muxer, reporting a packet it rejects as malformed input.
     *
     * @param muxer the muxer of a stream
     * @param packet the packet to write
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the muxer rejects the packet
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    private void writeTo(Muxer muxer, Packet packet) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        try {
            muxer.writePacket(packet);
        } catch (IllegalArgumentException exception) {
            throw new MediaException.Malformed("a packet of track " + packet.trackId() + " cannot be packaged: "
                    + exception.getMessage(), exception);
        }
        deliver();
    }

    /**
     * Reacts to the segments and parts the streams completed since the last call ({@link SegmentedStream#deliver()}),
     * until no stream has one left.
     *
     * @throws IOException if writing a file of the package fails
     * @throws MediaException.Unsupported if a playlist cannot describe a completed segment or part
     * @throws InterruptedException if the thread is interrupted while it waits for the output
     */
    private void deliver() throws IOException, MediaException.Unsupported, InterruptedException {
        var ran = true;
        while (ran) {
            ran = false;
            for (var candidate : outputs) {
                ran |= candidate.stream.deliver();
            }
        }
    }

    /**
     * {@return the presentation timestamp of a packet, or its decoding timestamp when it has none}
     *
     * @param packet the packet whose time is returned
     */
    private static long presentationTime(Packet packet) {
        return packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts();
    }

    /**
     * Declares a track to a muxer, reporting a track the segment format cannot carry as unsupported.
     *
     * @param muxer the muxer of the stream
     * @param track the track to declare
     * @param rendition the rendition name, for the message
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported if the muxer rejects the track, for example an AAC configuration ADTS
     * cannot express
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    private static void declare(Muxer muxer, Track track, String rendition) throws IOException,
            MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
        try {
            muxer.addTrack(track);
        } catch (IllegalArgumentException exception) {
            throw new MediaException.Unsupported.Feature("packaging", "rendition " + rendition + ": "
                    + exception.getMessage());
        }
    }

    /**
     * Gives a muxer the tags of the tracks it writes, as the options select.
     *
     * @param muxer the muxer, with its tracks declared
     * @param member the rendition
     * @param tracks the tracks the muxer writes, under their identifiers in the rendition
     */
    private void setTags(Muxer muxer, Member member, List<Track> tracks) throws IOException,
            MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        var ids = new HashMap<Integer, Integer>();
        for (var track : tracks) {
            ids.put(track.id(), track.id());
        }
        var given = options.tags().orElse(null);
        var input = member.tags == null ? MediaTags.empty() : member.tags;
        var resolved = TagCarry.resolve(options.tagMode(), given, input,
                new TagCarry.Mapping(ids, Set.of(), false, false, 0, -1));
        TagCarry.apply(muxer, resolved, options.tagMode(), given);
    }

    /**
     * The encryption of one packaging: the settings and the initialization vector its segments use.
     *
     * @param settings the encryption settings
     * @param iv the initialization vector: the one of every AES-128 segment or {@code null} for their media sequence
     * numbers, the SAMPLE-AES one of transport stream samples and the constant {@code cbcs} one of CMAF samples, or
     * the first {@code cenc} one, or {@code null} for random ones
     */
    record Keys(PackagingEncryption settings, byte[] iv) {
        /**
         * Returns the encryption of a packaging, drawing the initialization vector it needs.
         *
         * @param options the packaging options
         * @return the encryption, or {@code null} for clear segments
         */
        static Keys of(PackagingOptions options) {
            var settings = options.encryption().orElse(null);
            if (settings == null) {
                return null;
            }
            var iv = settings.initializationVector().orElse(null);
            if (iv == null && settings.method() == PackagingEncryption.Method.SAMPLE_AES) {
                iv = new byte[16];
                new SecureRandom().nextBytes(iv);
            }
            return new Keys(settings, iv);
        }

        /**
         * {@return the Common Encryption of CMAF segments}
         */
        CommonEncryption commonEncryption() {
            var builder = CommonEncryption.builder()
                    .scheme(settings.method() == PackagingEncryption.Method.SAMPLE_AES ? CommonEncryption.Scheme.CBCS
                            : CommonEncryption.Scheme.CENC)
                    .keyId(settings.keyId().orElseThrow()).key(settings.key());
            if (iv != null) {
                builder.initializationVector(iv);
            }
            return builder.build();
        }

        /**
         * {@return the scheme DASH manifests declare, or {@code null} when they declare none}
         */
        String dashScheme() {
            return switch (settings.method()) {
                case SAMPLE_AES -> "cbcs";
                case SAMPLE_AES_CTR -> "cenc";
                case AES_128 -> null;
            };
        }

        /**
         * {@return the lowest HLS protocol version the key tag needs (RFC 8216 clause 7)}
         */
        int hlsVersion() {
            if (settings.method() != PackagingEncryption.Method.AES_128 || settings.keyFormat().isPresent()) {
                return 5;
            }
            return iv != null ? 2 : 1;
        }

        /**
         * {@return the {@code EXT-X-KEY} tag of the media playlists}
         */
        String playlistTag() {
            var tag = new StringBuilder("#EXT-X-KEY:METHOD=").append(switch (settings.method()) {
                case AES_128 -> "AES-128";
                case SAMPLE_AES -> "SAMPLE-AES";
                case SAMPLE_AES_CTR -> "SAMPLE-AES-CTR";
            });
            tag.append(",URI=\"").append(settings.keyUri().orElseThrow()).append('"');
            if (iv != null && iv.length == 16 && settings.method() != PackagingEncryption.Method.SAMPLE_AES_CTR) {
                tag.append(",IV=0x").append(HexFormat.of().formatHex(iv));
            }
            settings.keyFormat().ifPresent(format -> tag.append(",KEYFORMAT=\"").append(format).append('"'));
            return tag.toString();
        }
    }
}
