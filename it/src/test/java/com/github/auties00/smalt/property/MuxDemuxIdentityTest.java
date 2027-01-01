package com.github.auties00.smalt.property;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioDecoders;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.validate.Validators;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.transcode.OutputContainer;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Muxing then demuxing preserves every packet, for every container Smalt writes and every codec it can carry: the
 * demuxer returns, per track, the packets the muxer was given, in the same order, with the same bytes, key frame
 * flags and timestamps (to the precision of the container's clock), behind a track of the same codec, size, rate
 * and channel count. Multi-track containers are also checked with a video and an audio track interleaved. Every
 * output also passes the test kit's container validators (and the reference validators CI provisions) for the
 * containers they cover.
 */
@DisplayName("Mux then demux")
public class MuxDemuxIdentityTest {
    static Stream<Arguments> singleTrack() {
        var arguments = new ArrayList<Arguments>();
        for (var container : OutputContainer.values()) {
            for (var codec : Catalog.smaltCodecs()) {
                if (container.supports(codec)) {
                    arguments.add(Arguments.of(container, codec));
                }
            }
        }
        return arguments.stream();
    }

    static Stream<Arguments> twoTracks() {
        var arguments = new ArrayList<Arguments>();
        for (var container : OutputContainer.values()) {
            var video = Catalog.smaltCodecs().stream()
                    .filter(codec -> codec.kind() == TrackKind.VIDEO && container.supports(codec)).findFirst();
            var audio = Catalog.smaltCodecs().stream()
                    .filter(codec -> codec.kind() == TrackKind.AUDIO && container.supports(codec)).findFirst();
            if (video.isPresent() && audio.isPresent()) {
                arguments.add(Arguments.of(container, video.get(), audio.get()));
            }
        }
        return arguments.stream();
    }

    @ParameterizedTest(name = "{0} carrying {1}")
    @MethodSource("singleTrack")
    @DisplayName("returns the packets of one track unchanged")
    void single(OutputContainer container, Codec codec) throws Exception {
        var stream = Catalog.stream(container, codec);
        assertRoundTrip(container, List.of(stream));
    }

    @ParameterizedTest(name = "{0} carrying {1} and {2}")
    @MethodSource("twoTracks")
    @DisplayName("returns the packets of an interleaved video and audio track unchanged")
    void interleaved(OutputContainer container, Codec video, Codec audio) throws Exception {
        assertRoundTrip(container, List.of(Catalog.stream(video), Catalog.stream(audio)));
    }

    static Stream<Arguments> alphaTracks() {
        return Stream.of(OutputContainer.MATROSKA, OutputContainer.WEBM)
                .flatMap(container -> Stream.of(Codec.VP8, Codec.VP9).map(codec -> Arguments.of(container, codec)));
    }

    @ParameterizedTest(name = "{0} carrying transparent {1}")
    @MethodSource("alphaTracks")
    @DisplayName("returns the alpha frames of a transparent track unchanged")
    void alpha(OutputContainer container, Codec codec) throws Exception {
        var rate = new com.github.auties00.smalt.track.Rational(10, 1);
        var options = com.github.auties00.smalt.video.VideoEncoderOptions.of(48, 32, rate, 400_000).toBuilder()
                .alpha(true).build();
        var packets = new ArrayList<Packet>();
        VideoTrack track;
        try (var encoder = com.github.auties00.smalt.video.VideoEncoders.create(codec, options)) {
            for (var index = 0; index < 12; index++) {
                Codecs.encode(encoder, new com.github.auties00.smalt.video.VideoFrame(
                        com.github.auties00.smalt.testkit.image.AlphaClips.frame(index, 48, 32),
                        Packet.NO_TIMESTAMP, Packet.UNKNOWN_DURATION, false),
                        packet -> packets.add(packet.withTrackId(1)));
            }
            Codecs.finish(encoder, packet -> packets.add(packet.withTrackId(1)));
            track = VideoTrack.builder().id(1).codec(codec).timeBase(encoder.timeBase()).width(48).height(32)
                    .frameRate(rate).alpha(true).build();
        }
        var sink = MediaSink.memory();
        try (var muxer = Containers.openMuxer(container, sink)) {
            muxer.addTrack(track);
            for (var element : packets) {
                muxer.writePacket(element);
            }
            muxer.finish();
        }
        var data = sink.toByteArray();
        Validators.assertValid("identity-alpha-" + container.extension() + "-" + codec.name().toLowerCase(java.util.Locale.ROOT)
                + "." + container.extension(), data);
        try (var demuxer = Containers.openDemuxer(MediaSource.of(data))) {
            var demuxed = (VideoTrack) demuxer.tracks().getFirst();
            assertEquals(true, demuxed.hasAlpha(), container + " " + codec);
            var index = 0;
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read(), index++) {
                var original = packets.get(index);
                assertArrayEquals(original.data(), packet.data(), container + " " + codec + " packet " + index);
                assertEquals(original.sideData().alphaFrame().map(Arrays::toString),
                        packet.sideData().alphaFrame().map(Arrays::toString), container + " " + codec + " alpha " + index);
            }
            assertEquals(packets.size(), index, container + " " + codec + " packet count");
        }
    }

    static void assertRoundTrip(OutputContainer container, List<Streams.Encoded> streams) throws Exception {
        var sink = MediaSink.memory();
        try (var muxer = Containers.openMuxer(container, sink)) {
            for (var stream : streams) {
                muxer.addTrack(stream.track());
            }
            var all = new ArrayList<Packet>();
            streams.forEach(stream -> all.addAll(stream.packets()));
            all.sort(Comparator.comparingLong(packet -> micros(streams, packet, packet.dts() != Packet.NO_TIMESTAMP
                    ? packet.dts() : packet.pts())));
            for (var element : all) {
                muxer.writePacket(element);
            }
            muxer.finish();
        }
        var data = sink.toByteArray();
        var name = new StringBuilder("identity-").append(container.name().toLowerCase(java.util.Locale.ROOT));
        streams.forEach(stream -> name.append('-').append(stream.track().codec().name().toLowerCase(java.util.Locale.ROOT)));
        Validators.assertValid(name.append('.').append(container.extension()).toString(), data);
        try (var demuxer = Containers.openDemuxer(MediaSource.of(data))) {
            var tracks = demuxer.tracks();
            assertEquals(streams.size(), tracks.size(), container + " track count");
            var read = new ArrayList<List<Packet>>();
            for (var index = 0; index < tracks.size(); index++) {
                read.add(new ArrayList<>());
            }
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                for (var index = 0; index < tracks.size(); index++) {
                    if (tracks.get(index).id() == packet.trackId()) {
                        read.get(index).add(packet);
                    }
                }
            }
            for (var index = 0; index < streams.size(); index++) {
                var original = streams.get(index);
                var demuxed = tracks.stream().filter(track -> track.codec() == original.track().codec()
                                || isPcm(track.codec()) && isPcm(original.track().codec())).findFirst()
                        .orElseThrow(() -> new AssertionError(container + " lost the " + original.track().codec()
                                + " track, read " + tracks));
                var packets = read.get(tracks.indexOf(demuxed));
                var what = container + " " + original.track().codec();
                assertTrack(what, original.track(), demuxed);
                assertPackets(what, container, original, demuxed, packets);
            }
        }
    }

    private static long micros(List<Streams.Encoded> streams, Packet packet, long time) {
        for (var stream : streams) {
            if (stream.track().id() == packet.trackId()) {
                return stream.track().timeBase().toMicros(time);
            }
        }
        throw new AssertionError("packet of unknown track " + packet.trackId());
    }

    static void assertTrack(String what, Track original, Track demuxed) {
        if (!isPcm(original.codec())) {
            assertEquals(original.codec(), demuxed.codec(), what + " codec");
        }
        if (original instanceof VideoTrack video && demuxed instanceof VideoTrack read) {
            assertEquals(video.width(), read.width(), what + " width");
            assertEquals(video.height(), read.height(), what + " height");
        }
        if (original instanceof AudioTrack audio && demuxed instanceof AudioTrack read) {
            assertEquals(audio.sampleRate(), read.sampleRate(), what + " sample rate");
            assertEquals(audio.layout().map(ChannelLayout::channels), read.layout().map(ChannelLayout::channels),
                    what + " channels");
        }
    }

    /**
     * Fails unless a container gives back the packets of a track, as this class compares them.
     *
     * @param what what is compared, for the message
     * @param container the container
     * @param original the track and its packets as they were written
     * @param demuxed the track as it was read
     * @param packets the packets that were read
     */
    public static void assertPackets(String what, OutputContainer container, Streams.Encoded original, Track demuxed,
                                     List<Packet> packets) throws Exception {
        if (isPcm(original.track().codec())) {
            // PCM has no packets of its own: WAV and AIFF re-chunk it and Matroska stores some layouts in another
            // byte order, so the samples are compared.
            assertArrayEquals(pcm(original.track(), original.packets()), pcm(demuxed, packets), what + " samples");
            return;
        }
        var expected = original.packets();
        assertEquals(expected.size(), packets.size(), what + " packet count");
        var tick = Math.max(original.track().timeBase().toMicros(1), demuxed.timeBase().toMicros(1)) + 1;
        if (container.format() == ContainerFormat.MATROSKA) {
            tick = Math.max(tick, 1001);
        }
        if (container.format() == ContainerFormat.ASS) {
            // SSA and ASS count centiseconds
            tick = Math.max(tick, 5001);
        }
        // A container with a timeline of its own is compared from its middle packet on, whose time it does not
        // derive from the stream start (the first Vorbis packet of an Ogg stream decodes to nothing).
        var own = anchorsItsOwnTimeline(container, original.track().codec());
        var anchor = own ? expected.size() / 2 : 0;
        var offset = demuxed.timeBase().toMicros(packets.get(anchor).pts())
                - original.track().timeBase().toMicros(expected.get(anchor).pts());
        if (Math.abs(offset) > tick && !own) {
            throw new AssertionError(what + " moved the first packet by " + offset + " us");
        }
        var config = original.track().codecConfig().orElse(null);
        for (var index = 0; index < expected.size(); index++) {
            var want = expected.get(index);
            var got = packets.get(index);
            if (!sameContents(original.track().codec(), config, want.data(), got.data())) {
                throw new AssertionError(what + " packet " + index + " differs: " + want.size() + " bytes written, "
                        + got.size() + " read");
            }
            assertEquals(want.keyframe(), got.keyframe(), what + " packet " + index + " key frame flag");
            var wantPts = original.track().timeBase().toMicros(want.pts()) + offset;
            var gotPts = demuxed.timeBase().toMicros(got.pts());
            if (Math.abs(wantPts - gotPts) > tick && !(own && index == 0)) {
                throw new AssertionError(what + " packet " + index + " pts " + gotPts + " us, expected " + wantPts);
            }
            if (want.dts() != Packet.NO_TIMESTAMP && got.dts() != Packet.NO_TIMESTAMP && !(own && index == 0)) {
                var wantDts = original.track().timeBase().toMicros(want.dts()) + offset;
                var gotDts = demuxed.timeBase().toMicros(got.dts());
                if (Math.abs(wantDts - gotDts) > tick) {
                    throw new AssertionError(what + " packet " + index + " dts " + gotDts + " us, expected " + wantDts);
                }
            }
        }
    }

    /** Returns whether two packets hold the same but for what the containers place in their own ways. */
    private static boolean sameContents(Codec codec, byte[] config, byte[] written, byte[] read) {
        return switch (codec) {
            case H264, HEVC -> sameSlices(codec, config, written, read);
            case AV1 -> sameObus(written, read);
            default -> Arrays.equals(written, read);
        };
    }

    /**
     * Returns what a copy of a track changed of its contents, or {@code null}: the number of its packets, their bytes
     * but for what the containers place in their own ways, their key frames, its parameter sets, and of PCM, which
     * every container cuts in its own way, the samples. The size of the pictures, the rate and the channels of a sound,
     * and what the codec configuration declares are contents too.
     *
     * @param original the track and its packets
     * @param copy the same track of the copy
     */
    public static String changed(Streams.Encoded original, Streams.Encoded copy) throws Exception {
        var codec = original.track().codec();
        if (isPcm(codec)) {
            var want = pcm(original.track(), original.packets());
            var got = pcm(copy.track(), copy.packets());
            var at = Arrays.mismatch(want, got);
            return at < 0 ? null : want.length != got.length ? got.length + " samples, not " + want.length
                    : "sample " + at + " is " + got[at] + ", not " + want[at];
        }
        if (codec != copy.track().codec()) {
            return "the copy is " + copy.track().codec() + ", not " + codec;
        }
        var declared = declared(original.track(), copy.track());
        if (declared != null) {
            return declared;
        }
        var expected = original.packets();
        var packets = copy.packets();
        if (expected.size() != packets.size()) {
            return packets.size() + " packets, not " + expected.size();
        }
        var config = original.track().codecConfig().orElse(null);
        var copied = copy.track().codecConfig().orElse(null);
        for (var index = 0; index < expected.size(); index++) {
            var want = expected.get(index);
            var got = packets.get(index);
            if (!sameContents(codec, config, want.data(), got.data())) {
                return "packet " + index + " of " + want.size() + " bytes has " + got.size() + " or other ones";
            }
            if (codec.kind() == TrackKind.VIDEO && want.keyframe() != got.keyframe()) {
                return "packet " + index + (got.keyframe() ? " is" : " is no longer") + " a key frame";
            }
        }
        if ((codec == Codec.H264 || codec == Codec.HEVC) && config != null) {
            var sets = hex(parameterSets(codec, config));
            var found = hex(parameterSets(codec, copied));
            if (!sets.equals(found)) {
                return "the parameter sets are " + found + ", not " + sets;
            }
        }
        if (codec == Codec.AV1) {
            var sets = sequences(original);
            var found = sequences(copy);
            if (!sets.equals(found)) {
                return "the sequence headers are " + found + ", not " + sets;
            }
        }
        return null;
    }

    /** Returns what the track of a copy says otherwise about its pictures or its sound, or {@code null}. */
    private static String declared(Track original, Track copy) {
        if (original instanceof VideoTrack want && copy instanceof VideoTrack got
                && (want.width() != got.width() || want.height() != got.height())) {
            return got.width() + "x" + got.height() + ", not " + want.width() + "x" + want.height();
        }
        if (original instanceof AudioTrack want && copy instanceof AudioTrack got) {
            if (want.sampleRate() != got.sampleRate()) {
                return got.sampleRate() + " Hz, not " + want.sampleRate();
            }
            var channels = want.layout().map(ChannelLayout::channels);
            if (channels.isPresent() && !channels.equals(got.layout().map(ChannelLayout::channels))) {
                return got.layout() + ", not " + want.layout();
            }
        }
        var before = original.codecConfig().orElse(null);
        var after = copy.codecConfig().orElse(null);
        if (before == null || after == null) {
            return null;
        }
        if (original.codec() == Codec.VORBIS) {
            // the header between the two holds the tags, which a container keeps elsewhere
            var want = java.util.HexFormat.of().formatHex(withoutComments(before));
            var got = java.util.HexFormat.of().formatHex(withoutComments(after));
            return want.equals(got) ? null : "the headers are " + got + ", not " + want;
        }
        if (original.codec() == Codec.HEVC && before.length > 18 && after.length > 18
                && !Arrays.equals(before, 16, 19, after, 16, 19)) {
            return "the configuration states other samples: " + java.util.HexFormat.of().formatHex(after, 16, 19)
                    + ", not " + java.util.HexFormat.of().formatHex(before, 16, 19);
        }
        // the bytes that state the profile, the level and the format of the samples; of Opus the gain and the channel
        // mapping, and of FLAC the STREAMINFO: a seek table points into a file that the copy is not (RFC 9639, 8.5). Of Opus
        // after the padding and the rate before coding, which not every container keeps
        var end = switch (original.codec()) {
            case H264, AV1 -> 4;
            case HEVC -> 13;
            case AAC -> 2;
            case FLAC -> 42;
            case ALAC, OPUS -> Math.max(before.length, after.length);
            default -> 0;
        };
        var from = switch (original.codec()) {
            case H264, AV1, HEVC -> 1;
            case OPUS -> 16;
            // behind the marker and the header of the block, which says whether another one follows
            case FLAC -> 8;
            default -> 0;
        };
        if (original.codec() == Codec.OPUS && before.length > 11 && after.length > 11) {
            var want = before[10] & 0xFF | (before[11] & 0xFF) << 8;
            var got = after[10] & 0xFF | (after[11] & 0xFF) << 8;
            // WAV and a stream that starts late have none
            if (want != 0 && got != 0 && want != got) {
                return "the pre-skip is " + got + ", not " + want;
            }
        }
        return Arrays.equals(before, Math.min(from, before.length), Math.min(end, before.length),
                after, Math.min(from, after.length), Math.min(end, after.length)) ? null : "the configuration is "
                + java.util.HexFormat.of().formatHex(after) + ", not " + java.util.HexFormat.of().formatHex(before);
    }

    /** Returns the first and the third of the headers of Vorbis, which Xiph lacing puts one after the other. */
    private static byte[] withoutComments(byte[] config) {
        var position = 1;
        var sizes = new int[2];
        for (var header = 0; header < 2; header++) {
            int part;
            do {
                part = config[position++] & 0xFF;
                sizes[header] += part;
            } while (part == 255);
        }
        var kept = new java.io.ByteArrayOutputStream();
        kept.write(config, position, sizes[0]);
        kept.write(config, position + sizes[0] + sizes[1], config.length - position - sizes[0] - sizes[1]);
        return kept.toByteArray();
    }

    /** Returns the sequence headers of an AV1 track, of its configuration and its packets, as hex strings. */
    private static Set<String> sequences(Streams.Encoded stream) {
        var found = new TreeSet<String>();
        stream.track().codecConfig().filter(config -> config.length > 4)
                .ifPresent(config -> found.addAll(obus(Arrays.copyOfRange(config, 4, config.length), 1)));
        stream.packets().forEach(packet -> found.addAll(obus(packet.data(), 1)));
        return found;
    }

    /**
     * Returns the first packet of a copy whose time from the start of its track differs from the original's by more than
     * the clocks of the two round, or {@code null}. A copy may begin elsewhere, and the first packet of a sound may be
     * placed by its padding.
     *
     * @param original the track and its packets
     * @param copy the same track of the copy, with as many packets
     */
    public static String moved(Streams.Encoded original, Streams.Encoded copy) throws Exception {
        var before = original.track().timeBase();
        var after = copy.track().timeBase();
        // both ends are rounded, and Matroska counts milliseconds whatever the clock of its track
        var tolerance = 2 * Math.max(1000, Math.max(before.toMicros(1), after.toMicros(1))) + 2;
        if (isPcm(original.track().codec())) {
            // cut otherwise in every container: what lies between the first sample and the last has to last as long
            var want = span(original);
            var got = span(copy);
            if (Math.abs(want - got) <= tolerance) {
                return null;
            }
            var played = samples(copy) * 1_000_000L / ((AudioTrack) copy.track()).sampleRate();
            return "the sound spans " + got + " us, not " + want + (want > got && Math.abs(got - played) <= tolerance
                    ? ", without its pauses" : "");
        }
        var size = original.packets().size();
        var middle = java.util.stream.IntStream.range(0, size).map(index -> (index + size / 2) % size).filter(index ->
                original.packets().get(index).pts() != Packet.NO_TIMESTAMP).findFirst().orElse(-1);
        if (middle < 0) {
            return null;
        }
        for (var index = 0; index < size; index++) {
            if (original.packets().get(index).pts() != Packet.NO_TIMESTAMP
                    && copy.packets().get(index).pts() == Packet.NO_TIMESTAMP) {
                return "packet " + index + " has no time any more";
            }
        }
        var offset = after.toMicros(copy.packets().get(middle).pts())
                - before.toMicros(original.packets().get(middle).pts());
        for (var index = 1; index < size; index++) {
            if (original.packets().get(index).pts() == Packet.NO_TIMESTAMP) {
                continue;
            }
            var want = before.toMicros(original.packets().get(index).pts()) + offset;
            var got = after.toMicros(copy.packets().get(index).pts());
            if (Math.abs(want - got) > tolerance) {
                return "packet " + index + " is at " + got + " us, not " + want + full(original, copy) + even(copy);
            }
        }
        return null;
    }

    /** Says that every packet of a copy of a sound lasts as long as the first, as if none of them were shorter (H179). */
    private static String even(Streams.Encoded copy) {
        var packets = copy.packets();
        if (!(copy.track() instanceof AudioTrack) || packets.size() < 3) {
            return "";
        }
        var step = packets.get(1).pts() - packets.getFirst().pts();
        return java.util.stream.IntStream.range(1, packets.size()).allMatch(index -> packets.get(index).pts()
                - packets.get(index - 1).pts() == step) ? ", every packet lasts as long as the first" : "";
    }

    /** Says that the longest step between two packets of a copy is the most that 32 bits of its ticks hold. */
    private static String full(Streams.Encoded original, Streams.Encoded copy) {
        var most = 0L;
        var asked = 0L;
        for (var index = 1; index < copy.packets().size(); index++) {
            most = Math.max(most, copy.packets().get(index).pts() - copy.packets().get(index - 1).pts());
            asked = Math.max(asked, original.track().timeBase().toMicros(original.packets().get(index).pts()
                    - original.packets().get(index - 1).pts()));
        }
        return most == (1L << 32) - 1 && asked > copy.track().timeBase().toMicros(most) ? ", the longest step of the copy"
                + " is the most that 32 bits hold" : "";
    }

    /** Returns how many samples of each channel the packets of a PCM track hold. */
    public static long samples(Streams.Encoded stream) throws Exception {
        var track = (AudioTrack) stream.track();
        return pcm(track, stream.packets()).length / track.layout().orElseThrow().channels();
    }

    /** From the first sample to the last: Matroska does not say how long the last packet lasts, its samples do. */
    private static long span(Streams.Encoded stream) throws Exception {
        var track = (AudioTrack) stream.track();
        var last = stream.packets().getLast();
        var frames = pcm(track, List.of(last)).length / track.layout().orElseThrow().channels();
        return track.timeBase().toMicros(last.pts() - stream.packets().getFirst().pts()) + frames * 1_000_000L
                / track.sampleRate();
    }

    private static Set<String> hex(List<byte[]> units) {
        return units.stream().map(java.util.HexFormat.of()::formatHex).collect(Collectors.toCollection(TreeSet::new));
    }

    /**
     * Returns whether a container stamps a codec's packets on a timeline of its own: Ogg derives every timestamp
     * from granule positions (an Opus stream starting at minus its pre-skip, a Vorbis one ending its first packet at
     * zero), Matroska stamps an Opus block with its time plus the pre-skip, which it signals in band, and WAV stores
     * no timestamps, so its Opus packets start at minus the pre-skip of the format's {@code OpusHead}, as in Ogg.
     */
    private static boolean anchorsItsOwnTimeline(OutputContainer container, Codec codec) {
        return container.format() == ContainerFormat.OGG
                || (container.format() == ContainerFormat.MATROSKA || container.format() == ContainerFormat.WAV)
                && codec == Codec.OPUS;
    }

    private static boolean isPcm(Codec codec) {
        return codec.name().startsWith("PCM_");
    }

    /** Decodes PCM packets into the samples of every channel, one channel after the other. */
    private static float[] pcm(Track track, List<Packet> packets) throws Exception {
        var channels = new java.util.ArrayList<java.io.ByteArrayOutputStream>();
        try (var decoder = AudioDecoders.create((AudioTrack) track)) {
            Throwing.Consumer<AudioBuffer> sink = buffer -> {
                while (channels.size() < buffer.channels()) {
                    channels.add(new java.io.ByteArrayOutputStream());
                }
                for (var channel = 0; channel < buffer.channels(); channel++) {
                    var plane = buffer.plane(channel);
                    for (var index = 0; index < buffer.frames(); index++) {
                        var bits = Float.floatToRawIntBits(plane[index]);
                        channels.get(channel).write(bits >>> 24);
                        channels.get(channel).write(bits >>> 16);
                        channels.get(channel).write(bits >>> 8);
                        channels.get(channel).write(bits);
                    }
                }
            };
            Throwing.forEach(packets, packet -> Codecs.decode(decoder, packet, sink));
            Codecs.finish(decoder, sink);
        }
        var all = new java.io.ByteArrayOutputStream();
        channels.forEach(channel -> all.writeBytes(channel.toByteArray()));
        var bytes = all.toByteArray();
        var samples = new float[bytes.length / 4];
        for (var index = 0; index < samples.length; index++) {
            samples[index] = Float.intBitsToFloat((bytes[4 * index] & 0xFF) << 24 | (bytes[4 * index + 1] & 0xFF) << 16
                    | (bytes[4 * index + 2] & 0xFF) << 8 | bytes[4 * index + 3] & 0xFF);
        }
        return samples;
    }

    /**
     * Returns the NAL units of a length-prefixed H.264 or HEVC packet without the access unit delimiters and the
     * copies of the track's parameter sets, which a transport stream carries in band.
     */
    private static List<byte[]> slices(Codec codec, byte[] config, byte[] data) {
        var parameterSets = configNals(codec, config);
        var units = new ArrayList<byte[]>();
        for (var offset = 0; offset < data.length; ) {
            if (data.length - offset < 4) {
                units.add(Arrays.copyOfRange(data, offset, data.length));
                return units;
            }
            var length = (data[offset] & 0xFF) << 24 | (data[offset + 1] & 0xFF) << 16 | (data[offset + 2] & 0xFF) << 8
                    | data[offset + 3] & 0xFF;
            if (length <= 0 || length > data.length - offset - 4) {
                // no unit: what is left counts as it is
                units.add(Arrays.copyOfRange(data, offset, data.length));
                return units;
            }
            var unit = Arrays.copyOfRange(data, offset + 4, Math.min(data.length, offset + 4 + length));
            offset += 4 + length;
            var type = codec == Codec.HEVC ? (unit[0] >> 1) & 0x3F : unit[0] & 0x1F;
            var delimiter = codec == Codec.HEVC ? type == 35 : type == 9;
            if (!delimiter && parameterSets.stream().noneMatch(set -> Arrays.equals(set, unit))) {
                units.add(unit);
            }
        }
        return units;
    }

    /** Returns the parameter sets of a record: an {@code hvcC} may hold messages beside them (ISO/IEC 14496-15, 8.3.2). */
    private static List<byte[]> parameterSets(Codec codec, byte[] config) {
        return configNals(codec, config).stream().filter(unit -> codec != Codec.HEVC || (unit[0] >> 1 & 0x3F) >= 32
                && (unit[0] >> 1 & 0x3F) <= 34).toList();
    }

    /** Returns the NAL units of an {@code avcC} or {@code hvcC} record. */
    private static List<byte[]> configNals(Codec codec, byte[] config) {
        var units = new ArrayList<byte[]>();
        if (config == null) {
            return units;
        }
        if (codec == Codec.H264) {
            var offset = 5;
            for (var kind = 0; kind < 2 && offset < config.length; kind++) {
                var count = config[offset++] & (kind == 0 ? 0x1F : 0xFF);
                for (var index = 0; index < count && offset + 2 <= config.length; index++) {
                    var length = (config[offset] & 0xFF) << 8 | config[offset + 1] & 0xFF;
                    units.add(Arrays.copyOfRange(config, offset + 2, offset + 2 + length));
                    offset += 2 + length;
                }
            }
        } else {
            var offset = 22;
            var arrays = config[offset++] & 0xFF;
            for (var array = 0; array < arrays; array++) {
                offset++;
                var count = (config[offset] & 0xFF) << 8 | config[offset + 1] & 0xFF;
                offset += 2;
                for (var index = 0; index < count; index++) {
                    var length = (config[offset] & 0xFF) << 8 | config[offset + 1] & 0xFF;
                    units.add(Arrays.copyOfRange(config, offset + 2, offset + 2 + length));
                    offset += 2 + length;
                }
            }
        }
        return units;
    }

    /**
     * Returns whether two AV1 temporal units hold the same OBUs but for temporal delimiters and sequence headers,
     * which a transport stream adds to key frames and drops.
     */
    private static boolean sameObus(byte[] written, byte[] read) {
        return obus(written, -1).equals(obus(read, -1));
    }

    /**
     * Returns the payloads of the OBUs of one type as hex strings, or for a negative type all OBUs but temporal
     * delimiters and sequence headers.
     */
    private static List<String> obus(byte[] unit, int only) {
        var result = new ArrayList<String>();
        for (var offset = 0; offset < unit.length; ) {
            var header = unit[offset] & 0xFF;
            var position = offset + ((header & 0x04) != 0 ? 2 : 1);
            var size = 0L;
            for (var shift = 0; ; shift += 7) {
                var b = unit[position++] & 0xFF;
                size |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    break;
                }
            }
            var end = position + (int) size;
            var type = (header >> 3) & 0x0F;
            if (only >= 0 ? type == only : type != 1 && type != 2) {
                result.add(java.util.HexFormat.of().formatHex(unit, only >= 0 ? position : offset, end));
            }
            offset = end;
        }
        return result;
    }

    private static boolean sameSlices(Codec codec, byte[] config, byte[] written, byte[] read) {
        var want = slices(codec, config, written);
        var got = slices(codec, config, read);
        if (want.size() != got.size()) {
            return false;
        }
        for (var index = 0; index < want.size(); index++) {
            if (!Arrays.equals(want.get(index), got.get(index))) {
                return false;
            }
        }
        return true;
    }
}
