package com.github.auties00.smalt.container.internal;

import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.mp4.Mp4Demuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackKind;

import java.io.IOException;
import java.util.HashMap;
import java.util.Set;

/**
 * Finds when the media of a file begins to play.
 */
public final class PresentationStart {
    /**
     * How far past the earliest time found, in microseconds, packets are read for an earlier one.
     */
    private static final long SPAN_MICROS = 1_000_000;

    private PresentationStart() {
    }

    /**
     * Returns the earliest time a video or audio track presents something, from the index of an MP4 file and the first
     * packets of any other.
     *
     * @param demuxer a demuxer at its start, left at an unspecified position
     * @return the time in microseconds, not before zero, or -1 when the file presents nothing at a known time
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static long micros(Demuxer demuxer) throws IOException, MediaException, InterruptedException {
        return micros(demuxer, Set.of());
    }

    /**
     * Returns the earliest time one of some video or audio tracks presents something, as {@link #micros(Demuxer)} does.
     *
     * @param demuxer a demuxer at its start, left at an unspecified position
     * @param selected the identifiers of the tracks, or an empty set for every one
     * @return the time in microseconds, not before zero, or -1 when they present nothing at a known time
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static long micros(Demuxer demuxer, Set<Integer> selected) throws IOException, MediaException,
            InterruptedException {
        var earliest = Long.MAX_VALUE;
        var tracks = new HashMap<Integer, Track>();
        for (var track : demuxer.tracks()) {
            if (track.kind() != TrackKind.DATA && (selected.isEmpty() || selected.contains(track.id()))) {
                tracks.put(track.id(), track);
            }
        }
        if (demuxer instanceof Mp4Demuxer indexed) {
            for (var id : tracks.keySet()) {
                var start = indexed.trackStartMicros(id);
                if (start >= 0) {
                    earliest = Math.min(earliest, start);
                }
            }
            return earliest == Long.MAX_VALUE ? -1 : earliest;
        }
        for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
            var track = tracks.get(packet.trackId());
            var time = packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts();
            if (track == null || time == Packet.NO_TIMESTAMP) {
                continue;
            }
            var decoded = packet.dts() != Packet.NO_TIMESTAMP ? packet.dts() : time;
            if (earliest != Long.MAX_VALUE && track.timeBase().toMicros(decoded) - earliest >= SPAN_MICROS) {
                break;
            }
            if (!packet.flags().contains(PacketFlag.DISCARD)) {
                earliest = Math.min(earliest, Math.max(0, track.timeBase().toMicros(time)));
            }
        }
        return earliest == Long.MAX_VALUE ? -1 : earliest;
    }
}
