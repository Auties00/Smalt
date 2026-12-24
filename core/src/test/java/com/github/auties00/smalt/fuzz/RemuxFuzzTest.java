package com.github.auties00.smalt.fuzz;

import com.code_intelligence.jazzer.junit.FuzzTest;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.mp4.Mp4Remuxer;
import com.github.auties00.smalt.container.mp4.RemuxOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.metadata.TagReadOptions;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.container.DemuxDump;
import com.github.auties00.smalt.testkit.fuzz.Fuzz;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackKind;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Fuzz target of the MP4 remuxer ({@link Mp4Remuxer}), which reads any container Smalt demuxes and writes its
 * tracks to a fast-start MP4 file. A remuxed file must be read back by Smalt's demuxer with the tracks and the
 * packet count the remuxer reports and with the bytes, key frames and distances of the input's packets; with the input's tags
 * carried over, its tags must read back and its chapters add their chapter track and its timecode its timecode track.
 */
class RemuxFuzzTest {
    @FuzzTest
    void mp4(byte[] data) throws Exception {
        var run = Fuzz.start("remux");
        var options = RemuxOptions.builder()
                .limits(Fuzz.FILE_LIMITS)
                .allAudioTracks()
                .allSubtitleTracks()
                .noTags()
                .build();
        var sink = MediaSink.memory();
        Throwing.ifPresent(run.value("remux", () -> Mp4Remuxer.remux(MediaSource.of(data), sink, options)), result -> {
            var output = sink.toByteArray();
            if (output.length != result.outputSize()) {
                throw new AssertionError("wrote " + output.length + " bytes, reported " + result.outputSize());
            }
            // the remuxer copies every packet of a track while the MP4 demuxer counts samples against the frame
            // limit, so the output is read back with a limit that holds every packet
            var limits = Fuzz.FILE_LIMITS.toBuilder().maxFrames((int) Math.min(Integer.MAX_VALUE, result.packets() + 1))
                    .build();
            try (var demuxer = Containers.openDemuxer(MediaSource.of(output), DemuxerOptions.builder()
                    .limits(limits)
                    .build())) {
                if (demuxer.tracks().size() != result.tracks().size()) {
                    throw new AssertionError("the remuxed file holds " + demuxer.tracks() + ", reported "
                            + result.tracks());
                }
                // the muxer cuts PCM audio and timed text into samples of its own
                var recut = result.tracks().stream()
                        .anyMatch(track -> track.codec().isPcm() || track.kind() == TrackKind.DATA);
                var written = new HashMap<Integer, List<Packet>>();
                var packets = 0L;
                for (Packet packet; (recut || packets <= result.packets()) && (packet = demuxer.read()) != null;
                        packets++) {
                    written.computeIfAbsent(packet.trackId(), ignored -> new ArrayList<>()).add(packet);
                }
                // an MP4 input's samples are copied with their edit list, which trims the packets a demuxer
                // presents, so the output must present the input's packets of the copied tracks
                var timeBases = new HashMap<Integer, Rational>();
                var source = presented(data, limits, result.sourceTrackIds(), timeBases);
                var expected = result.inputFormat() == ContainerFormat.MP4 && packets < result.packets()
                        ? source.values().stream().mapToLong(List::size).sum() : result.packets();
                if (packets != expected && !recut) {
                    throw new AssertionError("the remuxed file holds " + packets + " packets, expected " + expected
                            + " (reported " + result.packets() + ")");
                }
                for (var index = 0; index < demuxer.tracks().size(); index++) {
                    var track = demuxer.tracks().get(index);
                    if (!track.codec().isPcm() && track.kind() != TrackKind.DATA) {
                        var copied = result.sourceTrackIds().get(index);
                        var original = source.getOrDefault(copied, List.of());
                        var copy = written.getOrDefault(track.id(), List.of());
                        sameContents(copied, track.kind() == TrackKind.VIDEO, original, copy);
                        if (track.kind() == TrackKind.VIDEO && !original.isEmpty()) {
                            sameTimes(copied, original, timeBases.get(copied), copy, track.timeBase());
                        }
                    }
                }
                sameDistance(result.sourceTrackIds(), source, timeBases, demuxer.tracks(), written);
            } catch (MediaException exception) {
                throw new AssertionError("the remuxed file does not demux", exception);
            }
            run.output();
        });
    }

    /**
     * Checks that the first picture and the first sound of a file keep their distance, within a tick of every time base
     * and a millisecond, so that they do not drift apart. Files whose timestamps step backwards are left out.
     */
    private static void sameDistance(List<Integer> sourceIds, Map<Integer, List<Packet>> source,
                                     Map<Integer, Rational> sourceBases, List<Track> tracks,
                                     Map<Integer, List<Packet>> written) {
        var before = new double[]{Double.NaN, Double.NaN};
        var after = new double[]{Double.NaN, Double.NaN};
        var tolerance = 1e-3;
        for (var index = 0; index < tracks.size(); index++) {
            var track = tracks.get(index);
            var original = source.getOrDefault(sourceIds.get(index), List.of());
            var copy = written.getOrDefault(track.id(), List.of());
            var kind = track.kind() == TrackKind.VIDEO ? 0 : 1;
            if (track.kind() == TrackKind.DATA || original.isEmpty() || copy.isEmpty() || !Double.isNaN(before[kind])
                    || !ordered(original)) {
                continue;
            }
            var base = sourceBases.get(sourceIds.get(index));
            before[kind] = seconds(original.getFirst().pts(), base);
            after[kind] = seconds(copy.getFirst().pts(), track.timeBase());
            tolerance += seconds(1, base) + seconds(1, track.timeBase());
        }
        if (Math.abs(before[0] - before[1] - (after[0] - after[1])) > tolerance) {
            throw new AssertionError("the first picture was " + (before[0] - before[1]) + " s after the first sound and is "
                    + (after[0] - after[1]) + " s after it in the remuxed file");
        }
    }

    /** {@return whether the timestamps of a track are present and its decoding timestamps never step backwards} */
    private static boolean ordered(List<Packet> packets) {
        for (var index = 0; index < packets.size(); index++) {
            var packet = packets.get(index);
            if (packet.pts() == Packet.NO_TIMESTAMP || packet.dts() == Packet.NO_TIMESTAMP
                    || Math.abs(packet.pts()) > 1L << 40 || packet.dts() > packet.pts()
                    || index > 0 && packet.dts() < packets.get(index - 1).dts()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Checks that the packets of a track kept their bytes and, in a video track, their key frames, which a copy never
     * changes. Every audio sample of an MP4 file is a sync sample, whatever the flag of the packet it comes from.
     */
    private static void sameContents(int trackId, boolean video, List<Packet> source, List<Packet> written) {
        if (source.size() != written.size()) {
            throw new AssertionError("track " + trackId + " has " + source.size() + " packets, its copy "
                    + written.size());
        }
        for (var index = 0; index < source.size(); index++) {
            var original = source.get(index);
            var copy = written.get(index);
            if (!Arrays.equals(original.data(), copy.data()) || video && original.keyframe() != copy.keyframe()) {
                throw new AssertionError("packet " + index + " of track " + trackId + " changed: "
                        + DemuxDump.packet(original) + " became " + DemuxDump.packet(copy));
            }
        }
    }

    /**
     * Checks that the pictures of a video track keep their distance from its first one, within a tick of both time
     * bases. Files whose decoding timestamps step backwards or are missing are left out, since the remuxer repairs them.
     */
    private static void sameTimes(int trackId, List<Packet> source, Rational sourceBase, List<Packet> written,
                                  Rational writtenBase) {
        if (!ordered(source)) {
            return;
        }
        var tolerance = seconds(1, sourceBase) + seconds(1, writtenBase) + 1e-9;
        for (var index = 1; index < source.size(); index++) {
            var before = seconds(source.get(index).pts() - source.getFirst().pts(), sourceBase);
            var after = seconds(written.get(index).pts() - written.getFirst().pts(), writtenBase);
            if (!(Math.abs(before - after) <= tolerance)) {
                throw new AssertionError("packet " + index + " of track " + trackId + " moved from " + before + " s to "
                        + after + " s after the first: " + DemuxDump.packet(source.get(index)) + " became "
                        + DemuxDump.packet(written.get(index)));
            }
        }
    }

    private static double seconds(long ticks, Rational timeBase) {
        return (double) ticks * timeBase.numerator() / timeBase.denominator();
    }

    /**
     * {@return the packets a demuxer presents for the given tracks of an input, by track}
     *
     * @param timeBases receives the time base of every track
     */
    private static Map<Integer, List<Packet>> presented(byte[] data, MediaLimits limits, List<Integer> trackIds,
                                                        Map<Integer, Rational> timeBases) throws IOException,
            InterruptedException {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(data), DemuxerOptions.builder()
                .limits(limits)
                .build())) {
            var packets = new HashMap<Integer, List<Packet>>();
            Packet packet;
            while ((packet = demuxer.read()) != null) {
                if (trackIds.contains(packet.trackId())) {
                    packets.computeIfAbsent(packet.trackId(), ignored -> new ArrayList<>()).add(packet);
                }
            }
            demuxer.tracks().forEach(track -> timeBases.put(track.id(), track.timeBase()));
            return packets;
        } catch (MediaException exception) {
            throw new AssertionError("the remuxed input no longer demuxes", exception);
        }
    }

    @FuzzTest
    void tags(byte[] data) throws Exception {
        var run = Fuzz.start("remux tags");
        var options = RemuxOptions.builder()
                .limits(Fuzz.FILE_LIMITS)
                .allAudioTracks()
                .build();
        var sink = MediaSink.memory();
        Throwing.ifPresent(run.value("remux", () -> Mp4Remuxer.remux(MediaSource.of(data), sink, options)), result -> {
            var output = sink.toByteArray();
            MediaTags tags;
            try {
                tags = TagEditor.read(MediaSource.of(output), TagReadOptions.builder()
                        .limits(Fuzz.FILE_LIMITS).build());
            } catch (MediaException exception) {
                throw new AssertionError("the tags of the remuxed file do not read back", exception);
            }
            // the result reports the copied tracks; the chapters add a chapter track and a timecode a timecode track
            var expected = result.tracks().size() + (tags.chapters().isEmpty() ? 0 : 1)
                    + (tags.get("timecode").isEmpty() ? 0 : 1);
            try (var demuxer = Containers.openDemuxer(MediaSource.of(output), DemuxerOptions.builder()
                    .limits(Fuzz.FILE_LIMITS.toBuilder().maxFrames(Integer.MAX_VALUE).build())
                    .build())) {
                if (demuxer.tracks().size() != expected) {
                    throw new AssertionError("the remuxed file holds " + demuxer.tracks() + ", reported "
                            + result.tracks() + " and " + tags.chapters().size() + " chapters");
                }
            } catch (MediaException exception) {
                throw new AssertionError("the remuxed file does not demux", exception);
            }
            run.output();
        });
    }
}
