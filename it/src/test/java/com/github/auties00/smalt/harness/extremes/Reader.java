package com.github.auties00.smalt.harness.extremes;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.TrackKind;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** The times of the packets of a file as three readers find them: Smalt, ffprobe and, for MP4, MP4Box. */
public final class Reader {
    /**
     * When a packet is presented, how long it lasts and when it is decoded, in nanoseconds; {@code null} where the
     * reader has no value.
     */
    public record Time(BigDecimal at, BigDecimal lasts, BigDecimal decoded) {
    }

    /**
     * What a reader finds.
     *
     * @param tick the unit of its times, in nanoseconds
     * @param times the times of the packets, in the order of the file
     */
    record Times(BigDecimal tick, List<Time> times) {
    }

    // what MP4Box -diso says about times, in the order of the file
    private static final Pattern ENTRY = Pattern.compile("<(MediaHeaderBox|TimeToSampleEntry|CompositionOffsetEntry"
            + "|TrackFragmentHeaderBox|TrackFragmentBaseMediaDecodeTimeBox|TrackRunEntry) ([^>]*)>");

    private Reader() {
        throw new AssertionError();
    }

    /** Reads the first track of a kind with Smalt. */
    static Times smalt(Path file, TrackKind kind) throws Exception {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            var track = demuxer.tracks().stream().filter(candidate -> candidate.kind() == kind).findFirst()
                    .orElseThrow(() -> new IllegalStateException("no " + kind + " track"));
            var base = track.timeBase();
            var times = new ArrayList<Time>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                if (packet.trackId() == track.id()) {
                    times.add(new Time(packet.pts() == Packet.NO_TIMESTAMP ? null : Timing.nanos(packet.pts(), base),
                            packet.duration() < 0 ? null : Timing.nanos(packet.duration(), base),
                            packet.dts() == Packet.NO_TIMESTAMP ? null : Timing.nanos(packet.dts(), base)));
                }
            }
            return new Times(Timing.nanos(1, base), times);
        }
    }

    /** Reads the stream of a kind with the most packets with ffprobe; {@code null} when it finds none. */
    static Times ffprobe(CaseRun run, Path file, TrackKind kind) throws Exception {
        return ffprobe(run, file, kind == TrackKind.VIDEO ? "v" : "a", "packet");
    }

    /**
     * Reads the packets or the decoded frames of the longest stream with ffprobe.
     *
     * @param letter {@code v} or {@code a}
     * @param entry {@code packet} or {@code frame}
     */
    static Times ffprobe(CaseRun run, Path file, String letter, String entry) throws Exception {
        var fields = entry.equals("packet") ? "stream_index,pts,duration,dts" : "stream_index,pts,duration";
        var answer = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-select_streams", letter,
                "-show_entries", "stream=index,time_base:" + entry + "=" + fields, file.toString());
        Times longest = null;
        for (var stream : Json.list(answer, "streams")) {
            var fraction = Json.at(stream, "time_base").toString().split("/");
            var base = new Rational(Long.parseLong(fraction[0]), Long.parseLong(fraction[1]));
            var times = new ArrayList<Time>();
            for (var packet : Json.list(answer, entry + "s")) {
                if (Json.at(packet, "stream_index").equals(Json.at(stream, "index"))) {
                    times.add(new Time(time(Json.at(packet, "pts"), base), time(Json.at(packet, "duration"), base),
                            time(Json.at(packet, "dts"), base)));
                }
            }
            if (longest == null || times.size() > longest.times().size()) {
                longest = new Times(Timing.nanos(1, base), times);
            }
        }
        return longest;
    }

    private static BigDecimal time(Object ticks, Rational base) {
        return ticks == null ? null : Timing.nanos(Long.parseLong(ticks.toString()), base);
    }

    /**
     * Reads the first track of an MP4 file with MP4Box: the sample tables or the runs of the fragments, without the
     * edit list, so only the distances between its times count.
     */
    static Times mp4box(CaseRun run, Path file) throws Exception {
        var text = new String(run.judge(Oracle.Tool.MP4BOX, "-diso", file.toString(), "-std"),
                StandardCharsets.UTF_8);
        var scale = 0L;
        var usual = 0L;
        var decoded = 0L;
        var decodings = new ArrayList<Long>();
        var offsets = new ArrayList<Long>();
        var durations = new ArrayList<Long>();
        for (var entry = ENTRY.matcher(text); entry.find(); ) {
            var fields = entry.group(2);
            switch (entry.group(1)) {
                case "MediaHeaderBox" -> {
                    if (scale != 0) {
                        throw new IllegalStateException("a file of several tracks");
                    }
                    scale = field(fields, "TimeScale");
                }
                case "TimeToSampleEntry" -> {
                    for (var count = field(fields, "SampleCount"); count > 0; count--) {
                        decodings.add(decoded);
                        // 32 bits without a sign (ISO/IEC 14496-12, 8.6.1.2.2), which MP4Box prints with one
                        durations.add(Integer.toUnsignedLong((int) field(fields, "SampleDelta")));
                        decoded += durations.getLast();
                    }
                }
                case "CompositionOffsetEntry" -> {
                    for (var count = field(fields, "SampleCount"); count > 0; count--) {
                        offsets.add(field(fields, "CompositionOffset"));
                    }
                }
                case "TrackFragmentHeaderBox" -> usual = has(fields, "SampleDuration") ? field(fields,
                        "SampleDuration") : usual;
                case "TrackFragmentBaseMediaDecodeTimeBox" -> decoded = field(fields, "baseMediaDecodeTime");
                default -> {
                    decodings.add(decoded);
                    durations.add(has(fields, "Duration") ? field(fields, "Duration") : usual);
                    offsets.add(has(fields, "CTSOffset") ? field(fields, "CTSOffset") : 0);
                    decoded += durations.getLast();
                }
            }
        }
        var base = new Rational(1, scale);
        var times = new ArrayList<Time>();
        for (var index = 0; index < decodings.size(); index++) {
            times.add(new Time(Timing.nanos(decodings.get(index) + (offsets.isEmpty() ? 0 : offsets.get(index)), base),
                    Timing.nanos(durations.get(index), base), Timing.nanos(decodings.get(index), base)));
        }
        return new Times(Timing.nanos(1, base), times);
    }

    private static boolean has(String fields, String name) {
        return (" " + fields).contains(" " + name + "=");
    }

    private static long field(String fields, String name) {
        var matcher = Pattern.compile("\\b" + name + "=\"(-?\\d+)\"").matcher(fields);
        if (!matcher.find()) {
            throw new IllegalStateException("MP4Box names no " + name + " in " + fields);
        }
        return Long.parseLong(matcher.group(1));
    }
}
