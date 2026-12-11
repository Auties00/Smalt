package com.github.auties00.smalt.testkit.subtitle;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Packet;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Reads the packets ffmpeg demuxes from the first stream of a file (black box): their presentation timestamps, in
 * the stream's time base, from the packet list of ffprobe, and their data, which ffmpeg copies out back to back.
 */
public final class FfmpegPackets {
    private FfmpegPackets() {
        throw new AssertionError();
    }

    /**
     * Returns the packets ffmpeg demuxes from the first stream of a file.
     *
     * @param file the file
     * @return the packets, in order, of track 0 with a duration of 1
     * @throws IllegalStateException if ffmpeg copies out other data than its packets hold
     */
    public static List<Packet> read(Path file) throws IOException {
        var listing = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(2), List.of("-v", "error",
                "-select_streams", "0", "-show_entries", "packet=pts,size", "-of", "csv=p=0", file.toString())),
                StandardCharsets.US_ASCII);
        var data = Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), List.of("-v", "error", "-i",
                file.toString(), "-map", "0:0", "-c", "copy", "-f", "data", "-"));
        var packets = new ArrayList<Packet>();
        var offset = 0;
        for (var line : listing.strip().split("\\R")) {
            if (line.isBlank()) {
                continue;
            }
            var fields = line.split(",");
            var pts = Long.parseLong(fields[0]);
            var size = Integer.parseInt(fields[1]);
            if (offset + size > data.length) {
                throw new IllegalStateException("ffmpeg copied out less data than its packets hold");
            }
            packets.add(new Packet(0, Arrays.copyOfRange(data, offset, offset + size), pts, pts, 1, true));
            offset += size;
        }
        if (offset != data.length) {
            throw new IllegalStateException("ffmpeg copied out more data than its packets hold");
        }
        return packets;
    }
}
