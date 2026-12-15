package com.github.auties00.smalt.container;

import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.container.mp4.BitRate;
import com.github.auties00.smalt.container.mp4.FragmentedMp4Muxer;
import com.github.auties00.smalt.container.mp4.FragmentedMp4MuxerOptions;
import com.github.auties00.smalt.container.mp4.LevelAssignment;
import com.github.auties00.smalt.container.mp4.Loudness;
import com.github.auties00.smalt.container.mp4.Mp4Demuxer;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.container.mp4.Mp4MuxerOptions;
import com.github.auties00.smalt.container.mp4.Mp4Remuxer;
import com.github.auties00.smalt.container.mp4.ProducerReferenceTime;
import com.github.auties00.smalt.container.mp4.SubsegmentLevels;
import com.github.auties00.smalt.container.mp4.TrackGroup;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.SphericalVideo;
import com.github.auties00.smalt.track.StereoMode;
import com.github.auties00.smalt.track.StereoVideo;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoCrop;
import com.github.auties00.smalt.track.VideoTrack;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The clean aperture ({@code clap}) and Matroska {@code PixelCrop} of {@link VideoTrack#crop()}, Apple's
 * {@code vexu} and {@code hfov} boxes of {@link VideoTrack#stereoVideo()}, the {@code SmDm} and {@code CoLL} boxes
 * of the VP codec ISO binding, and the informative ISO base media boxes the MP4 demuxer reads and the muxers write:
 * {@code btrt}, {@code trgr}, {@code ludt}, {@code prft}, {@code leva} and {@code ssix}.
 *
 * <p>The oracles are ffprobe 8 (the "Frame Cropping", "Stereo 3D", "Spherical Mapping" and mastering side data it
 * reads from the same bytes) and the GPAC dumps that the MPEG file format conformance suite ships with its files.
 */
@DisplayName("MP4 crop, stereo views and informative boxes")
class Mp4InformativeBoxesTest {
    /** A crop that removes a different amount from each edge. */
    private static final VideoCrop CROP = new VideoCrop(4, 8, 2, 6);

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"dv-fate-dvcprohd_1080i50.mov", "dv-fate-dvcprohd_720p50.mov",
            "fate-mov-fcp_export8-236.mov", "prores-fate-prores4444_with_transparency.mov", "smalt-crop-ffmpeg.mp4",
            "smalt-crop-mkvmerge.mkv"})
    @DisplayName("reads the clean aperture and PixelCrop of third-party files as ffprobe does")
    void readsCrop(String name) throws Exception {
        var file = Conformance.vector(name);
        assertEquals(ffprobeCrop(file), video(demux(file)).crop().orElseThrow());
    }

    @Test
    @DisplayName("declares no crop for a file without clean aperture")
    void noCrop() throws Exception {
        assertTrue(video(demux(Conformance.vector("smalt-switch-h264.mp4"))).crop().isEmpty());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mp4", "mov", "fragmented", "mkv"})
    @DisplayName("writes a crop that ffprobe and the demuxer read back")
    void writesCrop(String container) throws Exception {
        var source = demux(Conformance.vector("smalt-switch-h264.mp4"));
        var cropped = video(source).toBuilder().crop(CROP).build();
        var output = mux(container, cropped, source.order(), muxer -> {
        });
        var file = MuxSupport.save("crop-" + container + "." + (container.equals("mkv") ? "mkv" : "mp4"), output);
        assertEquals(CROP, ffprobeCrop(file));
        var again = video(MuxSupport.demux(output));
        assertEquals(CROP, again.crop().orElseThrow());
        assertEquals(176, again.width());
        assertEquals(144, again.height());
    }

    @Test
    @DisplayName("keeps the sample aspect ratio of a cropped Matroska track")
    void cropAndAspect() throws Exception {
        var source = demux(Conformance.vector("smalt-switch-h264.mp4"));
        var cropped = video(source).toBuilder().crop(CROP)
                .sampleAspectRatio(new com.github.auties00.smalt.track.Rational(4, 3)).build();
        for (var container : List.of("mkv", "mp4")) {
            var again = video(MuxSupport.demux(mux(container, cropped, source.order(), muxer -> {
            })));
            assertEquals(new com.github.auties00.smalt.track.Rational(4, 3), again.sampleAspectRatio().orElseThrow(),
                    container);
            assertEquals(CROP, again.crop().orElseThrow(), container);
        }
    }

    @Test
    @DisplayName("remuxes the PixelCrop of a Matroska file into a clean aperture")
    void remuxesCrop() throws IOException, MediaException, InterruptedException {
        var sink = MediaSink.memory();
        Mp4Remuxer.remux(MediaSource.of(read(Conformance.vector("smalt-crop-mkvmerge.mkv"))), sink);
        var file = MuxSupport.save("crop-remux.mp4", MuxSupport.validated("crop-remux", sink.toByteArray()));
        assertEquals(new VideoCrop(4, 8, 2, 6), ffprobeCrop(file));
    }

    @Test
    @DisplayName("writes the eye views and field of view that ffprobe reads back")
    void writesStereoVideo() throws Exception {
        var source = demux(Conformance.vector("smalt-switch-h264.mp4"));
        var stereo = new StereoVideo(true, true, false, true, StereoVideo.Eye.RIGHT, 63500, -150, 90000);
        var output = mux("mp4", video(source).toBuilder().stereoVideo(stereo).build(), source.order(), muxer -> {
        });
        var file = MuxSupport.save("stereo-video.mp4", output);
        var probed = ffprobeSideData(file, "Stereo 3D");
        assertEquals("packed", probed.get("view"));
        assertEquals("right", probed.get("primary_eye"));
        assertEquals("1", probed.get("inverted"));
        assertEquals("63500", probed.get("baseline"));
        assertEquals("-150/10000", probed.get("horizontal_disparity_adjustment"));
        assertEquals("90000/1000", probed.get("horizontal_field_of_view"));
        assertEquals(stereo, video(MuxSupport.demux(output)).stereoVideo().orElseThrow());
    }

    @Test
    @DisplayName("reads the packing and projection of a vexu box as ffprobe does")
    void readsVexuPackingAndProjection() throws Exception {
        var base = read(Conformance.vector("smalt-switch-h264.mp4"));
        var eyes = box("eyes", fullBox("stri", 0, new byte[]{2}), fullBox("hero", 0, new byte[]{2}));
        var vexu = box("vexu", eyes, box("proj", fullBox("prji", 0, ascii("equi"))),
                box("pack", fullBox("pkin", 0, ascii("over"))));
        var file = MuxSupport.save("vexu-packing.mp4", withEntryBoxes(base, vexu, box("hfov", u32(65000))));
        var stereo = ffprobeSideData(file, "Stereo 3D");
        assertEquals("top and bottom", stereo.get("type"));
        assertEquals("right", stereo.get("view"));
        assertEquals("65000/1000", stereo.get("horizontal_field_of_view"));
        assertTrue(ffprobeSideData(file, "Spherical Mapping").get("projection").endsWith("equirectangular"));
        var video = video(demux(file));
        assertEquals(StereoMode.TOP_BOTTOM_LEFT_FIRST, video.stereoMode().orElseThrow());
        assertEquals(SphericalVideo.Equirectangular.FULL, video.spherical().orElseThrow().projection());
        assertEquals(new StereoVideo(false, true, false, false, StereoVideo.Eye.RIGHT, 0, 0, 65000),
                video.stereoVideo().orElseThrow());
    }

    @Test
    @DisplayName("reads the SmDm and CoLL boxes of a VP9 entry as ffprobe does")
    void readsSmpteMastering() throws Exception {
        var base = read(Conformance.vector("smalt-vp9-pq-ffmpeg.mp4"));
        var smdm = ByteBuffer.allocate(24);
        for (var value : new double[]{0.708, 0.292, 0.170, 0.797, 0.131, 0.046, 0.3127, 0.3290}) {
            smdm.putShort((short) Math.round(value * 65536));
        }
        smdm.putInt(1000 << 8).putInt((int) Math.round(0.005 * 16384));
        var file = MuxSupport.save("vp9-smdm.mp4", withEntryBoxes(base, fullBox("SmDm", 0, smdm.array()),
                fullBox("CoLL", 0, new byte[]{0x03, (byte) 0xE8, 0x01, (byte) 0x90})));
        var probed = ffprobeSideData(file, "Mastering display metadata");
        var color = video(demux(file)).color().orElseThrow();
        var mastering = color.masteringDisplay().orElseThrow();
        assertEquals(fraction(probed.get("red_x")), mastering.red().x(), 1e-9);
        assertEquals(fraction(probed.get("red_y")), mastering.red().y(), 1e-9);
        assertEquals(fraction(probed.get("green_x")), mastering.green().x(), 1e-9);
        assertEquals(fraction(probed.get("green_y")), mastering.green().y(), 1e-9);
        assertEquals(fraction(probed.get("blue_x")), mastering.blue().x(), 1e-9);
        assertEquals(fraction(probed.get("blue_y")), mastering.blue().y(), 1e-9);
        assertEquals(fraction(probed.get("white_point_x")), mastering.whitePoint().x(), 1e-9);
        assertEquals(fraction(probed.get("white_point_y")), mastering.whitePoint().y(), 1e-9);
        assertEquals(fraction(probed.get("max_luminance")), mastering.maxLuminance(), 1e-9);
        assertEquals(fraction(probed.get("min_luminance")), mastering.minLuminance(), 1e-9);
        var light = ffprobeSideData(file, "Content light level metadata");
        var level = color.contentLightLevel().orElseThrow();
        assertEquals(Integer.parseInt(light.get("max_content")), level.maxContentLightLevel());
        assertEquals(Integer.parseInt(light.get("max_average")), level.maxFrameAverageLightLevel());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mpegff-21_segment.mp4", "mpegff-sg-tl-st.mp4", "mpegff-video-720x480-500000.ismv"})
    @DisplayName("reads the bit rate boxes of conformance files as GPAC dumps them")
    void readsBitRate(String name) throws IOException, MediaException, InterruptedException {
        var dump = gpac(name);
        var checked = 0;
        try (var demuxer = new Mp4Demuxer(MediaSource.of(read(Conformance.vector(name))))) {
            for (var trak : boxes(dump, "TrackBoxes", "TrackBox")) {
                var id = Integer.parseInt(text(boxes(trak, "TrackHeaderBox").getFirst(), "@TrackID"));
                var expected = boxes(trak, "BitRateBox");
                if (expected.isEmpty()) {
                    assertTrue(demuxer.bitRate(id).isEmpty());
                    continue;
                }
                var box = expected.getFirst();
                assertEquals(new BitRate(Long.parseLong(text(box, "@BufferSizeDB")),
                        Long.parseLong(text(box, "@maxBitRate")), Long.parseLong(text(box, "@avgBitRate"))),
                        demuxer.bitRate(id).orElseThrow(), "track " + id);
                checked++;
            }
        }
        assertTrue(checked > 0, "no btrt checked");
    }

    @Test
    @DisplayName("writes a bit rate box measured on the samples, and none in a QuickTime movie")
    void writesBitRate() throws Exception {
        var source = demux(Conformance.vector("smalt-switch-h264.mp4"));
        var track = video(source);
        var packets = source.order();
        var output = mux("mp4", track, packets, muxer -> {
        });
        var largest = 0L;
        var total = 0L;
        var duration = 0L;
        for (var packet : packets) {
            largest = Math.max(largest, packet.size());
            total += packet.size();
            duration += packet.duration();
        }
        // every sample decodes within the first second, so the peak window holds them all
        var seconds = (double) duration * track.timeBase().numerator() / track.timeBase().denominator();
        assertTrue(seconds < 1);
        try (var demuxer = new Mp4Demuxer(MediaSource.of(output))) {
            var rate = demuxer.bitRate(track.id()).orElseThrow();
            assertEquals(largest, rate.bufferSize());
            assertEquals(total * 8, rate.maxBitrate());
            assertEquals((long) (total * 8 / seconds), rate.averageBitrate(), 1.0);
        }
        try (var demuxer = new Mp4Demuxer(MediaSource.of(mux("mov", track, packets, muxer -> {
        })))) {
            assertTrue(demuxer.bitRate(track.id()).isEmpty());
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mpegff-21_segment.mp4", "mpegff-audio-und-128000.isma", "mpegff-data-2-Data3_3.mp4",
            "mpegff-video-720x480-500000.ismv"})
    @DisplayName("reads the producer reference times of conformance files as GPAC dumps them")
    void readsProducerReferenceTimes(String name) throws IOException, MediaException, InterruptedException {
        var expected = boxes(gpac(name), "ProducerReferenceTimeBox");
        assertFalse(expected.isEmpty());
        try (var demuxer = new Mp4Demuxer(MediaSource.of(read(Conformance.vector(name))))) {
            while (demuxer.read() != null) {
                // the fragments of the file are read as the demux reaches them
            }
            var actual = demuxer.producerReferenceTimes();
            assertEquals(expected.size(), actual.size());
            for (var index = 0; index < actual.size(); index++) {
                var box = expected.get(index);
                var time = actual.get(index);
                assertEquals(Long.parseLong(text(box, "@referenceTrackID")), time.trackId());
                assertEquals(Long.parseUnsignedLong(text(box, "@NTP")), time.ntpTimestamp());
                assertEquals(Long.parseUnsignedLong(text(box, "@timestamp")), time.mediaTime());
                assertEquals(Integer.parseInt(text(box, "@Flags")), time.flags());
                assertEquals(Instant.parse(text(box, "@UTC")).toEpochMilli(), time.time().toEpochMilli());
            }
        }
    }

    @Test
    @DisplayName("writes a producer reference time before each fragment with the time of the clock")
    void writesProducerReferenceTimes() throws Exception {
        var source = demux(Conformance.vector("smalt-switch-h264.mp4"));
        var track = video(source);
        var instant = Instant.parse("2026-12-01T12:00:00.25Z");
        var options = FragmentedMp4MuxerOptions.builder().fragmentMicros(80_000).keyframeAligned(false)
                .producerReferenceClock(InstantSource.fixed(instant)).build();
        var sink = MediaSink.memory();
        try (var muxer = new FragmentedMp4Muxer(sink, options)) {
            muxer.addTrack(track);
            for (var element : source.order()) {
                muxer.writePacket(element);
            }
            muxer.finish();
        }
        var output = MuxSupport.validated("prft", sink.toByteArray());
        MuxSupport.save("prft.mp4", output);
        try (var demuxer = new Mp4Demuxer(MediaSource.of(output))) {
            var firstPts = new ArrayList<Long>();
            Packet packet;
            while ((packet = demuxer.read()) != null) {
                firstPts.add(packet.pts());
            }
            var times = demuxer.producerReferenceTimes();
            assertTrue(times.size() > 1, times.toString());
            var starts = new ArrayList<Long>();
            for (var time : times) {
                assertEquals(1, time.trackId());
                assertEquals(ProducerReferenceTime.WRITTEN, time.flags());
                assertEquals(instant, time.time());
                starts.add(time.mediaTime());
            }
            assertEquals(firstPts.stream().mapToLong(Long::longValue).min().orElseThrow(), starts.getFirst());
            for (var index = 1; index < starts.size(); index++) {
                assertTrue(starts.get(index) > starts.get(index - 1), starts.toString());
                assertTrue(firstPts.contains(starts.get(index)), starts.toString());
            }
        }
    }

    @Test
    @DisplayName("reads the level assignment and subsegment index of a conformance file as GPAC dumps them")
    void readsLevels() throws IOException, MediaException, InterruptedException {
        var name = "mpegff-sg-tl-st.mp4";
        var dump = gpac(name);
        try (var demuxer = new Mp4Demuxer(MediaSource.of(read(Conformance.vector(name))))) {
            while (demuxer.read() != null) {
                // the subsegment index boxes are read as the demux reaches them
            }
            var leva = boxes(dump, "LevelAssignmentBox").getFirst();
            var assignments = list(((Map<?, ?>) leva).get("Assignement"));
            var levels = demuxer.levelAssignments();
            assertEquals(Integer.parseInt(text(leva, "@level_count")), levels.size());
            for (var index = 0; index < levels.size(); index++) {
                var expected = assignments.get(index);
                var level = levels.get(index);
                assertEquals(index + 1, level.level());
                assertEquals(Long.parseLong(text(expected, "@track_id")), level.trackId());
                assertEquals(!text(expected, "@padding_flag").equals("0"), level.padding());
                assertEquals(Integer.parseInt(text(expected, "@assignement_type")), level.assignmentType());
                assertEquals(text(expected, "@grouping_type"), level.groupingType());
            }
            var ssix = boxes(dump, "SubsegmentIndexBox");
            var expected = new ArrayList<SubsegmentLevels.Range>();
            for (var box : ssix) {
                for (var subsegment : list(((Map<?, ?>) box).get("Subsegment"))) {
                    for (var range : list(((Map<?, ?>) subsegment).get("Range"))) {
                        expected.add(new SubsegmentLevels.Range(Integer.parseInt(text(range, "@level")),
                                Integer.parseInt(text(range, "@range_size"))));
                    }
                }
            }
            var actual = demuxer.subsegmentLevels().stream().flatMap(levelsOf -> levelsOf.ranges().stream())
                    .toList();
            assertFalse(expected.isEmpty());
            assertEquals(expected, actual);
            assertTrue(levels.stream().map(LevelAssignment::groupingType).allMatch("tele"::equals));
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mpegff-trgr_hvc1.mp4", "mpegff-vvc_subpicture_tracks.mp4",
            "mpegff-vvc_mixed_nal_subpicture_tracks.mp4"})
    @DisplayName("reads the track groups of conformance files as GPAC dumps them")
    void readsTrackGroups(String name) throws IOException, MediaException, InterruptedException {
        var dump = gpac(name);
        var checked = 0;
        try (var demuxer = new Mp4Demuxer(MediaSource.of(read(Conformance.vector(name))))) {
            for (var trak : boxes(dump, "TrackBoxes", "TrackBox")) {
                var id = Integer.parseInt(text(boxes(trak, "TrackHeaderBox").getFirst(), "@TrackID"));
                var expected = new ArrayList<String>();
                for (var group : boxes(trak, "TrackGroupTypeBox")) {
                    expected.add(text(group, "@Type") + ":" + text(group, "@track_group_id"));
                }
                var actual = demuxer.trackGroups(id).stream().map(group -> group.type() + ":" + group.id()).toList();
                assertEquals(expected, actual, "track " + id);
                checked += expected.size();
            }
        }
        assertTrue(checked > 0);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mp4", "fragmented"})
    @DisplayName("writes track groups and loudness that the demuxer reads back")
    void writesGroupsAndLoudness(String container) throws Exception {
        var source = demux(Conformance.vector("smalt-switch-h264.mp4"));
        var track = video(source);
        var groups = List.of(TrackGroup.of("msrc", 7), new TrackGroup("ster", 0xFFFFFFFFL,
                // the StereoVideoGroupBox fields of ISO/IEC 14496-12: left_view_flag set, 31 reserved bits
                new byte[]{(byte) 0x80, 0, 0, 0}));
        var loudness = List.of(
                new Loudness(false, 0, 0, 0, 640, 600, 2, 3, List.of(new Loudness.Measurement(1, 140, 2, 3),
                        new Loudness.Measurement(2, 150, 1, 2))),
                new Loudness(true, 0, 3, 5, 0, 0, 0, 0, List.of(new Loudness.Measurement(1, 120, 2, 3))));
        var output = mux(container, track, source.order(), muxer -> {
            switch (muxer) {
                case Mp4Muxer mp4 -> {
                    mp4.setTrackGroups(track.id(), groups);
                    mp4.setLoudness(track.id(), loudness);
                }
                case FragmentedMp4Muxer fragmented -> {
                    fragmented.setTrackGroups(track.id(), groups);
                    fragmented.setLoudness(track.id(), loudness);
                }
                default -> throw new AssertionError(muxer);
            }
        });
        MuxSupport.save("groups-loudness-" + container + ".mp4", output);
        try (var demuxer = new Mp4Demuxer(MediaSource.of(output))) {
            assertEquals(groups, demuxer.trackGroups(track.id()));
            assertEquals(loudness, demuxer.loudness(track.id()));
            assertEquals(-57.75 + 140 / 4.0, demuxer.loudness(track.id()).getFirst().measurements().getFirst()
                    .loudness().orElseThrow());
            assertEquals(0.0, demuxer.loudness(track.id()).getFirst().samplePeakDb().orElseThrow());
        }
    }

    @Test
    @DisplayName("keeps the track groups of a conformance file through a remux")
    void remuxesTrackGroups() throws IOException, MediaException, InterruptedException {
        var input = read(Conformance.vector("mpegff-trgr_hvc1.mp4"));
        var sink = MediaSink.memory();
        Mp4Remuxer.remux(MediaSource.of(input), sink);
        try (var original = new Mp4Demuxer(MediaSource.of(input));
             var remuxed = new Mp4Demuxer(MediaSource.of(sink.toByteArray()))) {
            // the remux keeps the first video track of the two alternatives
            var expected = original.trackGroups(original.tracks().getFirst().id());
            assertFalse(expected.isEmpty());
            assertEquals(expected, remuxed.trackGroups(remuxed.tracks().getFirst().id()));
        }
    }

    @Test
    @DisplayName("survives damaged vexu, hfov, SmDm, CoLL, clap, btrt and ludt boxes")
    void robust() throws IOException, InterruptedException {
        var base = read(Conformance.vector("smalt-switch-h264.mp4"));
        var random = new Random(15);
        var types = List.of("vexu", "hfov", "SmDm", "CoLL", "clap", "btrt", "eyes");
        for (var round = 0; round < 200; round++) {
            var payload = new byte[random.nextInt(40)];
            random.nextBytes(payload);
            var nested = random.nextBoolean() ? box("eyes", box("stri", payload)) : payload;
            var file = withEntryBoxes(base, box(types.get(random.nextInt(types.size())), nested));
            try (var demuxer = new Mp4Demuxer(MediaSource.of(file))) {
                assertNotNull(demuxer.tracks());
                while (demuxer.read() != null) {
                    // every packet still reads
                }
            } catch (MediaException expected) {
                // a damaged file may be refused, but only as a media exception
            }
        }
    }

    /** Muxes a track's packets into a container of a kind, after letting the test configure the muxer. */
    private static byte[] mux(String container, Track track, List<Packet> packets,
                              java.util.function.Consumer<Muxer> configure) throws IOException,
            MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        var sink = MediaSink.memory();
        Muxer muxer = switch (container) {
            case "mp4" -> new Mp4Muxer(sink);
            case "mov" -> new Mp4Muxer(sink, Mp4MuxerOptions.quickTime());
            case "fragmented" -> new FragmentedMp4Muxer(sink);
            case "mkv" -> new MatroskaMuxer(sink);
            default -> throw new IllegalArgumentException(container);
        };
        try (muxer) {
            muxer.addTrack(track);
            configure.accept(muxer);
            for (var element : packets) {
                muxer.writePacket(element);
            }
            muxer.finish();
        }
        return MuxSupport.validated(container, sink.toByteArray());
    }

    /** Demuxes every packet of a file. */
    private static ContainerProbe.Demuxed demux(Path file) throws Exception {
        return ContainerProbe.demux(file, Containers::openDemuxer);
    }

    /** Returns the video track of a demuxed file. */
    private static VideoTrack video(ContainerProbe.Demuxed demuxed) {
        return (VideoTrack) demuxed.tracks().stream().filter(VideoTrack.class::isInstance).findFirst().orElseThrow();
    }

    /** Returns the crop ffprobe reads from the first video stream of a file. */
    private static VideoCrop ffprobeCrop(Path file) throws IOException {
        var crop = ffprobeSideData(file, "Frame Cropping");
        assertFalse(crop.isEmpty(), "ffprobe reads no crop");
        return new VideoCrop(Integer.parseInt(crop.get("crop_top")), Integer.parseInt(crop.get("crop_bottom")),
                Integer.parseInt(crop.get("crop_left")), Integer.parseInt(crop.get("crop_right")));
    }

    /** Returns the side data of one type ffprobe reads from the first stream of a file. */
    private static Map<String, String> ffprobeSideData(Path file, String type) throws IOException {
        Oracle.assume(Oracle.Tool.FFPROBE);
        return ThirdPartyDemux.sideData(ThirdPartyDemux.sideData(file).get(0), type);
    }

    /** Parses a fraction ffprobe prints, such as {@code 46399/65536}. */
    private static double fraction(String text) {
        var slash = text.indexOf('/');
        return slash < 0 ? Double.parseDouble(text)
                : Double.parseDouble(text.substring(0, slash)) / Double.parseDouble(text.substring(slash + 1));
    }

    /** Reads the GPAC dump the conformance suite ships with a file. */
    private static Object gpac(String name) throws IOException {
        var dump = Conformance.vector(name.substring(0, name.lastIndexOf('.')) + "_gpac.json");
        return GpacDump.json(Files.readString(dump, StandardCharsets.UTF_8));
    }

    /** Returns the objects under keys of a GPAC dump, at any depth, in document order. */
    private static List<Object> boxes(Object root, String... keys) {
        var found = new ArrayList<Object>();
        collect(root, List.of(keys), found);
        return found;
    }

    private static void collect(Object node, List<String> keys, List<Object> found) {
        switch (node) {
            case Map<?, ?> map -> {
                for (var entry : map.entrySet()) {
                    if (keys.contains(String.valueOf(entry.getKey()))) {
                        found.addAll(list(entry.getValue()));
                    } else {
                        collect(entry.getValue(), keys, found);
                    }
                }
            }
            case List<?> items -> items.forEach(item -> collect(item, keys, found));
            case null, default -> {
            }
        }
    }

    /** Returns a value of a GPAC dump as a list: a list as it is, another value as a list of one. */
    private static List<Object> list(Object value) {
        if (value instanceof List<?> items) {
            return new ArrayList<>(items);
        }
        return value == null ? List.of() : List.of(value);
    }

    /** Returns a field of an object of a GPAC dump. */
    private static String text(Object object, String key) {
        var value = ((Map<?, ?>) object).get(key);
        assertNotNull(value, key);
        return String.valueOf(value);
    }

    /** Reads a file. */
    private static byte[] read(Path file) throws IOException {
        return Files.readAllBytes(file);
    }

    /**
     * Appends child boxes to the first sample entry of a file whose {@code moov} follows its {@code mdat}, fixing
     * the sizes of the boxes that hold the entry; the chunk offsets stay valid.
     */
    static byte[] withEntryBoxes(byte[] file, byte[]... boxes) {
        var extra = concat(boxes);
        var path = List.of("moov", "trak", "mdia", "minf", "stbl", "stsd");
        var starts = new ArrayList<Integer>();
        var offset = 0;
        var end = file.length;
        for (var type : path) {
            var found = -1;
            for (var position = offset; position + 8 <= end; position += size(file, position)) {
                if (type(file, position).equals(type)) {
                    found = position;
                    break;
                }
                if (size(file, position) < 8) {
                    break;
                }
            }
            assertTrue(found >= 0, type);
            if (type.equals("moov")) {
                var mdat = -1;
                for (var position = 0; position + 8 <= file.length; position += size(file, position)) {
                    if (type(file, position).equals("mdat")) {
                        mdat = position;
                        break;
                    }
                }
                assertTrue(mdat >= 0 && mdat < found, "the moov must follow the mdat");
            }
            starts.add(found);
            end = found + size(file, found);
            offset = found + (type.equals("stsd") ? 16 : 8);
        }
        var entry = offset;
        starts.add(entry);
        var insertAt = entry + size(file, entry);
        var out = new ByteArrayOutputStream();
        out.write(file, 0, insertAt);
        out.writeBytes(extra);
        out.write(file, insertAt, file.length - insertAt);
        var patched = out.toByteArray();
        for (var start : starts) {
            ByteBuffer.wrap(patched).putInt(start, size(file, start) + extra.length);
        }
        return patched;
    }

    private static int size(byte[] file, int position) {
        return ByteBuffer.wrap(file).getInt(position);
    }

    private static String type(byte[] file, int position) {
        return new String(file, position + 4, 4, StandardCharsets.ISO_8859_1);
    }

    static byte[] box(String type, byte[]... payload) {
        var body = concat(payload);
        return ByteBuffer.allocate(8 + body.length).putInt(8 + body.length).put(ascii(type)).put(body).array();
    }

    static byte[] fullBox(String type, int version, byte[] payload) {
        return box(type, new byte[]{(byte) version, 0, 0, 0}, payload);
    }

    private static byte[] u32(long value) {
        return ByteBuffer.allocate(4).putInt((int) value).array();
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] concat(byte[]... parts) {
        var out = new ByteArrayOutputStream();
        for (var part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }
}
