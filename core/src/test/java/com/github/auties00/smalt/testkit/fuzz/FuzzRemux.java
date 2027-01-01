package com.github.auties00.smalt.testkit.fuzz;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.mp4.Mp4Remuxer;
import com.github.auties00.smalt.container.mp4.RemuxResult;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.container.DemuxDump;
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

/** Checks that a file copied from another holds the packets of its input. */
public final class FuzzRemux {
    private FuzzRemux() {
        throw new AssertionError();
    }

    /**
     * Checks a file {@link Mp4Remuxer} wrote: it is read back with the tracks and the packet count the remuxer reports
     * and with the bytes, key frames and distances of the input's packets.
     *
     * @param data the input
     * @param output the file
     * @param result what the remuxer reports
     * @param valid whether the input is a valid file, so that times without decoding times, as those of Matroska, are
     *        right too
     */
    public static void check(byte[] data, byte[] output, RemuxResult result, boolean valid) throws IOException,
            InterruptedException {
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
                        sameTimes(copied, original, timeBases.get(copied), copy, track.timeBase(), valid);
                    }
                }
            }
            sameDistance(result.sourceTrackIds(), source, timeBases, demuxer.tracks(), written, valid);
        } catch (MediaException exception) {
            throw new AssertionError("the remuxed file does not demux", exception);
        }
    }

    /**
     * Checks that a file holds the packets of the tracks of another it was copied from, in the same order of tracks, at
     * the same distances.
     *
     * @param data the input
     * @param sourceIds the tracks of the input that were copied
     * @param output the file
     * @param rewritten whether the two containers frame the packets of a codec in their own ways, so that their bytes
     *        differ
     */
    public static void copied(byte[] data, List<Integer> sourceIds, byte[] output, boolean rewritten)
            throws IOException, InterruptedException {
        var sourceBases = new HashMap<Integer, Rational>();
        var source = presented(data, Fuzz.FILE_LIMITS, sourceIds, sourceBases);
        try (var demuxer = Containers.openDemuxer(MediaSource.of(output))) {
            var written = new HashMap<Integer, List<Packet>>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                written.computeIfAbsent(packet.trackId(), ignored -> new ArrayList<>()).add(packet);
            }
            var tracks = demuxer.tracks();
            if (tracks.size() != sourceIds.size()) {
                throw new AssertionError("the copy holds " + tracks + " of the tracks " + sourceIds);
            }
            for (var index = 0; index < tracks.size(); index++) {
                var track = tracks.get(index);
                if (track.codec().isPcm() || track.kind() == TrackKind.DATA) {
                    // cut into packets of its own by every container
                    continue;
                }
                var id = sourceIds.get(index);
                var original = source.getOrDefault(id, List.of());
                var copy = written.getOrDefault(track.id(), List.of());
                if (!rewritten) {
                    sameContents(id, track.kind() == TrackKind.VIDEO, original, copy);
                } else if (original.size() != copy.size()) {
                    throw new AssertionError("track " + id + " has " + original.size() + " packets, its copy "
                            + copy.size());
                }
                if (track.kind() == TrackKind.VIDEO && !original.isEmpty()) {
                    sameTimes(id, original, sourceBases.get(id), copy, track.timeBase(), true);
                }
            }
            sameDistance(sourceIds, source, sourceBases, tracks, written, true);
        } catch (MediaException exception) {
            throw new AssertionError("the copy does not demux", exception);
        }
    }

    /**
     * Checks that the first picture and the first sound of a file keep their distance, but for the rounding of the copy
     * to its clocks, so that they do not drift apart. Files whose timestamps step backwards are left out.
     */
    private static void sameDistance(List<Integer> sourceIds, Map<Integer, List<Packet>> source,
                                     Map<Integer, Rational> sourceBases, List<Track> tracks,
                                     Map<Integer, List<Packet>> written, boolean valid) {
        var before = new double[]{Double.NaN, Double.NaN};
        var after = new double[]{Double.NaN, Double.NaN};
        // an edit of an MP4 file starts a track at a millisecond of the movie, the nearest one
        var tolerance = 0.0005 + 2e-6;
        for (var index = 0; index < tracks.size(); index++) {
            var track = tracks.get(index);
            var original = source.getOrDefault(sourceIds.get(index), List.of());
            var copy = written.getOrDefault(track.id(), List.of());
            var kind = track.kind() == TrackKind.VIDEO ? 0 : 1;
            if (track.kind() == TrackKind.DATA || original.isEmpty() || copy.isEmpty() || !Double.isNaN(before[kind])
                    || !ordered(original, valid)) {
                continue;
            }
            var base = sourceBases.get(sourceIds.get(index));
            before[kind] = seconds(original.getFirst().pts(), base);
            after[kind] = seconds(copy.getFirst().pts(), track.timeBase());
            // the copy rounds each time to its own clock, and the source is read as it is
            tolerance += seconds(1, track.timeBase()) / 2;
        }
        if (Math.abs(before[0] - before[1] - (after[0] - after[1])) > tolerance) {
            throw new AssertionError("the first picture was " + (before[0] - before[1])
                    + " s after the first sound and is " + (after[0] - after[1]) + " s after it in the remuxed file");
        }
    }

    /**
     * {@return whether the timestamps of a track are present and its decoding timestamps never step backwards}
     *
     * @param valid whether none of the packets may have a decoding timestamp instead
     */
    private static boolean ordered(List<Packet> packets, boolean valid) {
        if (valid && packets.stream().allMatch(packet -> packet.pts() != Packet.NO_TIMESTAMP
                && packet.dts() == Packet.NO_TIMESTAMP)) {
            return true;
        }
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
     * bases. Files whose decoding timestamps step backwards, or are missing in a file that need not be valid, are left out, since
     * the remuxer repairs them.
     */
    private static void sameTimes(int trackId, List<Packet> source, Rational sourceBase, List<Packet> written,
                                  Rational writtenBase, boolean valid) {
        if (!ordered(source, valid)) {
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
}
