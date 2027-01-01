package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Oracle;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The packets of a file as ffprobe lists them, in file order: the outside description of where the media lies, from
 * which a check derives what an operation needs to read.
 */
public final class PacketTable {
    /**
     * One packet.
     *
     * @param stream the index of its stream
     * @param seconds its presentation time, or its decoding time where it has no other, in seconds
     * @param size its bytes
     * @param key whether it is a key frame
     */
    public record Packet(int stream, double seconds, int size, boolean key) {
    }

    private final long fileSize;
    private final List<Packet> packets;

    private PacketTable(long fileSize, List<Packet> packets) {
        this.fileSize = fileSize;
        this.packets = List.copyOf(packets);
    }

    /**
     * Asks ffprobe for the packets of every stream of a file.
     *
     * @param run the run, which records the tool as its judge
     * @param file the file
     * @return the table
     * @throws IllegalStateException if ffprobe lists no packet, one without a time, or more bytes than the file has
     */
    public static PacketTable of(CaseRun run, Path file) throws IOException {
        var output = new String(run.judge(Oracle.Tool.FFPROBE, "-v", "error", "-show_entries",
                "packet=stream_index,pts_time,dts_time,size,flags", "-of", "compact=p=0", file.toString()),
                StandardCharsets.UTF_8);
        var packets = new ArrayList<Packet>();
        for (var line : output.lines().toList()) {
            var stream = -1;
            var pts = Double.NaN;
            var dts = Double.NaN;
            var size = -1;
            var key = false;
            for (var field : line.split("\\|")) {
                var separator = field.indexOf('=');
                if (separator < 0) {
                    continue;
                }
                var value = field.substring(separator + 1);
                switch (field.substring(0, separator)) {
                    case "stream_index" -> stream = Integer.parseInt(value);
                    case "pts_time" -> pts = value.equals("N/A") ? Double.NaN : Double.parseDouble(value);
                    case "dts_time" -> dts = value.equals("N/A") ? Double.NaN : Double.parseDouble(value);
                    case "size" -> size = Integer.parseInt(value);
                    case "flags" -> key = value.startsWith("K");
                    default -> {
                    }
                }
            }
            if (stream < 0) {
                continue;
            }
            var seconds = Double.isNaN(pts) ? dts : pts;
            if (Double.isNaN(seconds) || size < 0) {
                throw new IllegalStateException("ffprobe gives a packet of " + file + " no time or size: " + line);
            }
            packets.add(new Packet(stream, seconds, size, key));
        }
        if (packets.isEmpty()) {
            throw new IllegalStateException("ffprobe lists no packet of " + file);
        }
        var size = Files.size(file);
        var listed = packets.stream().mapToLong(Packet::size).sum();
        if (listed > size) {
            // budgets grow with the sizes, so sizes that cannot be true would let anything pass
            throw new IllegalStateException("ffprobe lists " + listed + " bytes of packets in the " + size + " of "
                    + file);
        }
        return new PacketTable(size, packets);
    }

    /** {@return the size of the file in bytes} */
    public long fileSize() {
        return fileSize;
    }

    /** {@return the packets of every stream, in file order} */
    public List<Packet> packets() {
        return packets;
    }

    /** {@return the number of packets of a stream} */
    public long count(int stream) {
        return packets.stream().filter(packet -> packet.stream() == stream).count();
    }

    /**
     * Returns the packets of a stream a decoder has to take for the picture shown at a time: from the last key frame at
     * or before it, in file order, to the last packet shown no later.
     *
     * @param stream the stream
     * @param seconds the time, from the earliest packet of the file
     * @return the number of packets
     */
    public long packetsTo(int stream, double seconds) {
        var time = seconds + packets.stream().mapToDouble(Packet::seconds).min().orElseThrow();
        var own = packets.stream().filter(packet -> packet.stream() == stream).toList();
        var first = 0;
        var last = 0;
        for (var i = 0; i < own.size(); i++) {
            if (own.get(i).seconds() <= time) {
                last = i;
                first = own.get(i).key() ? i : first;
            }
        }
        return last - first + 1;
    }

    /** {@return the end of the presentation, the latest time of a packet, in seconds} */
    public double seconds() {
        return packets.stream().mapToDouble(Packet::seconds).max().orElseThrow();
    }

    /** {@return the bytes of the file that are not packets of ffprobe's list: headers, indexes and framing} */
    public long overhead() {
        return fileSize - packets.stream().mapToLong(Packet::size).sum();
    }

    /**
     * Returns the most packets of one stream in any stretch of time.
     *
     * @param stream the stream
     * @param length the length of the stretch, in seconds
     * @return the number of packets
     */
    public long mostPackets(int stream, double length) {
        return most(packets.stream().filter(packet -> packet.stream() == stream).toList(), length, false);
    }

    /**
     * Returns the most bytes of packets of all streams in any stretch of time.
     *
     * @param length the length of the stretch, in seconds
     * @return the number of bytes
     */
    public long mostBytes(double length) {
        return most(packets, length, true);
    }

    private static long most(List<Packet> packets, double length, boolean bytes) {
        var sorted = packets.stream().sorted(Comparator.comparingDouble(Packet::seconds)).toList();
        var most = 0L;
        var sum = 0L;
        var first = 0;
        for (var packet : sorted) {
            sum += bytes ? packet.size() : 1;
            while (packet.seconds() - sorted.get(first).seconds() > length) {
                sum -= bytes ? sorted.get(first).size() : 1;
                first++;
            }
            most = Math.max(most, sum);
        }
        return most;
    }

    /**
     * Returns the longest time from one key frame of a stream to the next, or to the end.
     *
     * @param stream the stream
     * @return the time in seconds
     * @throws IllegalStateException if the stream has no key frame
     */
    public double longestKeyInterval(int stream) {
        var keys = packets.stream().filter(packet -> packet.stream() == stream && packet.key())
                .mapToDouble(Packet::seconds).sorted().toArray();
        if (keys.length == 0) {
            throw new IllegalStateException("no key frame in stream " + stream);
        }
        var longest = seconds() - keys[keys.length - 1];
        for (var i = 1; i < keys.length; i++) {
            longest = Math.max(longest, keys[i] - keys[i - 1]);
        }
        return longest;
    }
}
