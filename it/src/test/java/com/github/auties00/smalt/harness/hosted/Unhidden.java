package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.harness.CaseRun;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The pictures that a movie hides by its edit and that show in a transport stream, which cannot hide any. One may be there if another picture that is
 * shown needs it, and none that nothing depends on.
 */
final class Unhidden {
    /** How far two times of one picture may be apart, in microseconds: a tick of 90 kHz and its rounding. */
    private static final double TICK = 23;

    private Unhidden() {
        throw new AssertionError();
    }

    private record Coded(double micros, boolean key, boolean needless) {
    }

    /** {@return the pictures of a copy without the hidden ones that others need, or all where it shows one more than these} */
    static Film without(CaseRun run, String rule, Path copy, Film shown, Film film) throws Exception {
        var kept = new ArrayList<Film.Shown>();
        var more = new ArrayList<Film.Shown>();
        for (var picture : shown.pictures()) {
            if (kept.size() < film.pictures().size() && film.pictures().get(kept.size()).plain().equals(picture.plain())) {
                kept.add(picture);
            } else {
                more.add(picture);
            }
        }
        if (more.isEmpty() || kept.size() < film.pictures().size()) {
            return shown;
        }
        var packets = packets(copy);
        for (var hidden : more) {
            var at = 0;
            while (at < packets.size() && Math.abs(packets.get(at).micros() - hidden.micros()) > TICK) {
                at++;
            }
            if (at == packets.size() || packets.get(at).needless()) {
                return shown;
            }
            var needed = false;
            for (var later = at + 1; later < packets.size() && !packets.get(later).key() && !needed; later++) {
                var micros = packets.get(later).micros();
                needed = kept.stream().anyMatch(picture -> Math.abs(picture.micros() - micros) <= TICK);
            }
            if (!needed) {
                return shown;
            }
        }
        run.measure(rule + ".unhidden", more.size());
        return new Film(kept, film.whole(), film.filled());
    }

    private static List<Coded> packets(Path copy) throws Exception {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(copy))) {
            var found = new ArrayList<Coded>();
            var track = demuxer.tracks().stream().filter(VideoTrack.class::isInstance).map(VideoTrack.class::cast).findFirst().orElseThrow();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                if (packet.trackId() == track.id() && packet.pts() != Packet.NO_TIMESTAMP) {
                    found.add(new Coded(packet.pts() * 1e6 * track.timeBase().numerator() / track.timeBase().denominator(), packet.keyframe(),
                            needless(packet.data(), track.codec().toString())));
                }
            }
            return found;
        }
    }

    /** {@return whether the units of a packet of H.264 or HEVC say that no other picture refers to it} */
    private static boolean needless(byte[] data, String codec) {
        if (!codec.equals("H264") && !codec.equals("HEVC")) {
            return false;
        }
        var codes = data.length > 4 && data[0] == 0 && data[1] == 0 && (data[2] == 1 || data[2] == 0 && data[3] == 1);
        var slices = 0;
        for (var at = 0; at + 4 < data.length; ) {
            int unit;
            if (codes) {
                if (data[at] != 0 || data[at + 1] != 0 || data[at + 2] != 1) {
                    at++;
                    continue;
                }
                unit = at + 3;
                at = unit;
            } else {
                unit = at + 4;
                at = unit + java.nio.ByteBuffer.wrap(data).getInt(at);
                if (at <= unit || at > data.length) {
                    return false;
                }
            }
            var type = codec.equals("H264") ? data[unit] & 0x1F : data[unit] >> 1 & 0x3F;
            if (codec.equals("H264") ? type >= 1 && type <= 5 : type < 32) {
                slices++;
                if (codec.equals("H264") ? (data[unit] & 0x60) != 0 : type >= 16 || type % 2 != 0) {
                    return false;
                }
            }
        }
        return slices > 0;
    }
}
