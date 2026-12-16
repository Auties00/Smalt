package com.github.auties00.smalt.container.matroska;

import com.github.auties00.smalt.container.ContainerProbe;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.MuxSupport;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.tags.EbmlIds;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.TrackDisposition;
import com.github.auties00.smalt.track.VideoTrack;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import static com.github.auties00.smalt.container.matroska.EbmlWriter.file;
import static com.github.auties00.smalt.container.matroska.EbmlWriter.master;
import static com.github.auties00.smalt.container.matroska.EbmlWriter.string;
import static com.github.auties00.smalt.container.matroska.EbmlWriter.uint;
import static com.github.auties00.smalt.container.matroska.MatroskaTrackOperation.PlaneType.BACKGROUND;
import static com.github.auties00.smalt.container.matroska.MatroskaTrackOperation.PlaneType.LEFT_EYE;
import static com.github.auties00.smalt.container.matroska.MatroskaTrackOperation.PlaneType.RIGHT_EYE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Writes virtual tracks whose {@code TrackOperation} combines the planes of a 3D picture or joins the blocks of
 * tracks, checks the elements against mkvinfo's reading of them and the eyes ffprobe gives the plane tracks, and
 * reads them back, along with hand-built operations that name unknown tracks or undefined plane types.
 */
@DisplayName("Matroska TrackOperation")
class MatroskaTrackOperationTest {
    /**
     * A VP8 video file, whose frames serve as the left and right eye.
     */
    private static final String BEAR = "chromium-bear-320x240.webm";

    private record Stereo(byte[] file, MatroskaTrackOperation combined, MatroskaTrackOperation joined) {
    }

    private static Stereo stereo() throws IOException, MediaException, InterruptedException {
        VideoTrack video;
        var frames = new ArrayList<Packet>();
        try (var demuxer = Containers.openDemuxer(MediaSource.of(Conformance.vector(BEAR)))) {
            video = (VideoTrack) demuxer.tracks().stream().filter(track -> track instanceof VideoTrack).findFirst()
                    .orElseThrow();
            for (var packet = demuxer.read(); packet != null && frames.size() < 20; packet = demuxer.read()) {
                if (packet.trackId() == video.id()) {
                    frames.add(packet);
                }
            }
        }
        var left = video.toBuilder().id(1).build();
        var right = video.toBuilder().id(2).build();
        var combined = MatroskaTrackOperation.combinePlanes(new MatroskaTrackOperation.Plane(1, LEFT_EYE),
                new MatroskaTrackOperation.Plane(2, RIGHT_EYE));
        var joined = MatroskaTrackOperation.joinBlocks(1, 2);
        var sink = MediaSink.memory();
        try (var muxer = new MatroskaMuxer(sink)) {
            muxer.addTrack(left);
            muxer.addTrack(right, EnumSet.noneOf(TrackDisposition.class));
            muxer.addVirtualTrack(video.toBuilder().id(3).build(), EnumSet.noneOf(TrackDisposition.class), combined);
            muxer.addVirtualTrack(video.toBuilder().id(4).build(), EnumSet.noneOf(TrackDisposition.class), joined);
            for (var frame : frames) {
                muxer.writePacket(frame.withTrackId(1));
                muxer.writePacket(frame.withTrackId(2));
            }
            muxer.finish();
        }
        return new Stereo(MuxSupport.validated("track-operation", sink.toByteArray()), combined, joined);
    }

    @Test
    @DisplayName("writes TrackCombinePlanes and TrackJoinBlocks that the demuxer reads back")
    void roundTrip() throws IOException, MediaException, InterruptedException {
        var stereo = stereo();
        var structure = MatroskaStructure.check(stereo.file());
        assertEquals(4, structure.tracks.size());
        assertTrue(structure.blocks.stream().allMatch(block -> block[2] <= 2), "the virtual tracks have no blocks");
        try (var demuxer = new MatroskaDemuxer(MediaSource.of(stereo.file()))) {
            assertEquals(4, demuxer.tracks().size());
            assertEquals(Optional.empty(), demuxer.trackOperation(1));
            assertEquals(Optional.of(stereo.combined()), demuxer.trackOperation(3));
            assertEquals(Optional.of(stereo.joined()), demuxer.trackOperation(4));
        }
    }

    @Test
    @DisplayName("writes the TrackOperation elements mkvinfo finds, which ffprobe resolves to the eyes of the planes")
    void oracles() throws IOException, MediaException, InterruptedException {
        var stereo = stereo();
        var saved = MuxSupport.save("track-operation.mkv", stereo.file());
        // ffmpeg resolves the TrackPlaneUID of each plane to its track and tags it with the eye its type names
        var probe = ContainerProbe.probe(saved);
        assertTrue(probe.streams().get(0).get("tag:stereo_mode").startsWith("left"), probe.streams().get(0).fields()
                .toString());
        assertTrue(probe.streams().get(1).get("tag:stereo_mode").startsWith("right"), probe.streams().get(1).fields()
                .toString());
        Oracle.assume(Oracle.Tool.MKVINFO);
        var arguments = new ArrayList<>(englishInterface());
        arguments.add(saved.toString());
        var info = new String(Oracle.run(Oracle.Tool.MKVINFO, Duration.ofMinutes(1), arguments),
                StandardCharsets.UTF_8);
        // mkvinfo 102.0 names the elements without printing their values
        assertEquals(2, count(info, "TrackOperation;"), info);
        assertEquals(1, count(info, "TrackCombinePlanes;"), info);
        assertEquals(2, count(info, "TrackPlaneUID;"), info);
        assertEquals(2, count(info, "TrackPlaneType;"), info);
        assertEquals(1, count(info, "TrackJoinBlocks;"), info);
        assertEquals(2, count(info, "TrackJoinUID;"), info);
    }

    /**
     * Returns the options that make mkvinfo name the elements in English: the translation its {@code --ui-language
     * list} calls English, whose code differs between builds ({@code en} on Windows; the Linux builds refuse it), or
     * none, for a build that lists no English translation and prints English unless the locale names another.
     */
    private static List<String> englishInterface() throws IOException {
        var list = new String(Oracle.run(Oracle.Tool.MKVINFO, Duration.ofMinutes(1),
                List.of("--ui-language", "list")), StandardCharsets.UTF_8);
        return list.lines()
                .map(String::strip)
                .filter(line -> line.endsWith("(English)") && line.indexOf(' ') > 0)
                .map(line -> List.of("--ui-language", line.substring(0, line.indexOf(' '))))
                .findFirst()
                .orElse(List.of());
    }

    /**
     * Returns how many times a text occurs in another.
     */
    private static long count(String text, String part) {
        return Pattern.compile(Pattern.quote(part)).matcher(text).results().count();
    }

    @Test
    @DisplayName("leaves out planes of undefined types and UIDs no track has")
    void filters() throws IOException, MediaException, InterruptedException {
        var operation = master(EbmlIds.TRACK_OPERATION,
                master(EbmlIds.TRACK_COMBINE_PLANES,
                        master(EbmlIds.TRACK_PLANE, uint(EbmlIds.TRACK_PLANE_UID, 1), uint(EbmlIds.TRACK_PLANE_TYPE, 2)),
                        master(EbmlIds.TRACK_PLANE, uint(EbmlIds.TRACK_PLANE_UID, 1), uint(EbmlIds.TRACK_PLANE_TYPE, 9)),
                        master(EbmlIds.TRACK_PLANE, uint(EbmlIds.TRACK_PLANE_UID, 77), uint(EbmlIds.TRACK_PLANE_TYPE, 0)),
                        master(EbmlIds.TRACK_PLANE, uint(EbmlIds.TRACK_PLANE_TYPE, 1))),
                master(EbmlIds.TRACK_JOIN_BLOCKS, uint(EbmlIds.TRACK_JOIN_UID, 0), uint(EbmlIds.TRACK_JOIN_UID, 1)));
        var orphan = master(EbmlIds.TRACK_OPERATION, master(EbmlIds.TRACK_JOIN_BLOCKS, uint(EbmlIds.TRACK_JOIN_UID, 5)));
        var data = file("matroska", false, master(EbmlIds.INFO, uint(EbmlIds.TIMESTAMP_SCALE, 1_000_000)),
                master(EbmlIds.TRACKS,
                        audio(1), audioWith(2, operation), audioWith(3, orphan)));
        try (var demuxer = new MatroskaDemuxer(MediaSource.of(data))) {
            assertEquals(Optional.of(new MatroskaTrackOperation(
                    List.of(new MatroskaTrackOperation.Plane(1, BACKGROUND)), List.of(1))), demuxer.trackOperation(2));
            assertEquals(Optional.empty(), demuxer.trackOperation(3), "an operation naming no track of the file");
        }
    }

    private static EbmlWriter.Node audio(int number) {
        return audioWith(number, null);
    }

    private static EbmlWriter.Node audioWith(int number, EbmlWriter.Node extra) {
        var children = new ArrayList<EbmlWriter.Node>(List.of(uint(EbmlIds.TRACK_NUMBER, number),
                uint(EbmlIds.TRACK_UID, number), uint(EbmlIds.TRACK_TYPE, 2), string(EbmlIds.CODEC_ID, "A_PCM/INT/LIT"),
                master(EbmlIds.AUDIO, EbmlWriter.floating(EbmlIds.SAMPLING_FREQUENCY, 8000), uint(EbmlIds.CHANNELS, 1),
                        uint(EbmlIds.BIT_DEPTH, 16))));
        if (extra != null) {
            children.add(extra);
        }
        return master(EbmlIds.TRACK_ENTRY, children);
    }

    @Test
    @DisplayName("rejects virtual tracks in WebM, after the first packet, packets for them and unknown operands")
    void rejects() throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.CapacityExceeded, InterruptedException {
        var video = VideoTrack.builder().id(1).codec(Codec.VP8).timeBase(Rational.MILLISECONDS).width(16).height(16)
                .build();
        var operation = MatroskaTrackOperation.joinBlocks(1);
        try (var muxer = new MatroskaMuxer(MediaSink.memory(), MatroskaMuxerOptions.webm())) {
            muxer.addTrack(video);
            assertThrows(IllegalArgumentException.class, () -> muxer.addVirtualTrack(video.toBuilder().id(2).build(),
                    EnumSet.noneOf(TrackDisposition.class), operation));
        }
        try (var muxer = new MatroskaMuxer(MediaSink.memory())) {
            muxer.addTrack(video);
            muxer.addVirtualTrack(video.toBuilder().id(2).build(), EnumSet.noneOf(TrackDisposition.class), operation);
            assertThrows(IllegalArgumentException.class,
                    () -> muxer.writePacket(new Packet(2, new byte[8], 0, 0, 33, true)));
            muxer.writePacket(new Packet(1, new byte[8], 0, 0, 33, true));
            assertThrows(IllegalStateException.class, () -> muxer.addVirtualTrack(video.toBuilder().id(3).build(),
                    EnumSet.noneOf(TrackDisposition.class), operation));
        }
        try (var muxer = new MatroskaMuxer(MediaSink.memory())) {
            muxer.addTrack(video);
            muxer.addVirtualTrack(video.toBuilder().id(2).build(), EnumSet.noneOf(TrackDisposition.class),
                    MatroskaTrackOperation.joinBlocks(1, 9));
            assertThrows(IllegalArgumentException.class, muxer::finish);
        }
        assertThrows(IllegalArgumentException.class, () -> new MatroskaTrackOperation(List.of(), List.of()));
        assertThrows(NullPointerException.class, () -> new MatroskaTrackOperation.Plane(1, null));
    }
}
