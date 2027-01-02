package com.github.auties00.smalt.harness.structured;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.PlainSound;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.TrackKind;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * When the sound and the pictures of a file begin. Players compare sounds from their first sample on, so a sound that is
 * late as a whole is only seen here, beside pictures as well as alone.
 *
 * <p>The time that counts is that of the first sample a player keeps. For Smalt it is that of the first packet, whatever
 * is skipped of it (Mp4Demuxer documents it). ffprobe gives the first packet as much earlier as it says to skip.
 */
public final class Starts {
    private Starts() {
        throw new AssertionError();
    }

    /** A track: which one of its kind. */
    record Which(TrackKind kind, int rank) {
        /** {@return how the rules name it} */
        String id() {
            return (rank == 0 ? "" : "second-") + (kind == TrackKind.AUDIO ? "sound" : "pictures");
        }

        String text() {
            return id().replace('-', ' ');
        }
    }

    /** What Smalt was given is not rounded. */
    private static final double[] NONE = {0, 0};

    static final Which SOUND = new Which(TrackKind.AUDIO, 0);
    static final Which PICTURES = new Which(TrackKind.VIDEO, 0);

    /**
     * States that Smalt begins each kind of track where ffprobe does, and the two as far apart.
     *
     * @param given when each track of a file that Smalt wrote was given to begin, in seconds
     * @param clock whether the times of the file begin anywhere, as those of a transport stream do, so that only the
     * distance says something
     * @param moved the seconds by which the whole file is moved, one short block of Vorbis, 0 for a file that is not
     */
    static void judge(CaseRun run, Path file, List<Which> kinds, Map<Which, Double> given, boolean clock, double moved) throws Exception {
        var ours = ours(file);
        var theirs = new HashMap<Which, double[]>();
        for (var kind : kinds) {
            var start = theirs(run, file, kind);
            Skip.when(start == null, "input:no-judge", "ffprobe finds no time of the first packet of the " + kind
                    .text());
            theirs.put(kind, start);
        }
        for (var kind : clock ? List.<Which>of() : kinds) {
            var start = ours.get(kind);
            var name = kind.text();
            run.expect("start." + kind.id(), start != null && near(start[0] - theirs.get(kind)[0], start, theirs.get(kind)),
                    "the " + name + " begin" + (kind.kind() == TrackKind.AUDIO ? "s" : "") + " at " + (start == null ? "no time"
                            : micros(start[0])) + " us, ffprobe says " + micros(theirs.get(kind)[0]));
        }
        if (kinds.containsAll(List.of(SOUND, PICTURES)) && ours.containsKey(SOUND) && ours.containsKey(PICTURES)) {
            var sound = theirs.get(SOUND);
            var pictures = theirs.get(PICTURES);
            var apart = ours.get(SOUND)[0] - ours.get(PICTURES)[0];
            run.expect("start.offset", near(apart - (sound[0] - pictures[0]), new double[]{0, ours.get(SOUND)[1]
                    + ours.get(PICTURES)[1]}, new double[]{0, sound[1] + pictures[1]}), "the sound begins "
                    + micros(apart) + " us after the pictures, ffprobe says " + micros(sound[0] - pictures[0]));
        }
        // two readers agree on a file that was written wrong
        var first = given.containsKey(PICTURES) ? PICTURES : SOUND;
        if (!clock && given.containsKey(first) && given.get(first) >= 0) {
            var late = theirs.get(first)[0] - given.get(first) - moved;
            var ticks = new double[]{0, theirs.get(first)[1] + PlainSound.movieTick(file) / 2};
            run.expect("start." + first.id() + "-written", near(late, NONE, ticks), "the " + first.text() + " was given "
                    + micros(given.get(first)) + " us, ffprobe finds it at " + micros(theirs.get(first)[0]) + ", " + micros(late)
                    + " us later" + delay(late, ticks));
        }
        for (var kind : kinds) {
            if (kind.equals(first) || !given.containsKey(kind) || !given.containsKey(first)) {
                continue;
            }
            var asked = given.get(kind) - given.get(first);
            var found = theirs.get(kind)[0] - theirs.get(first)[0];
            // an edit starts a late track at a tick of the movie, the nearest one is right
            var movie = PlainSound.movieTick(file);
            var own = theirs.get(kind)[1] + theirs.get(first)[1];
            var ticks = new double[]{0, own + movie / 2};
            // two late tracks are rounded each, which can be a whole tick together, but only this one
            var both = movie > 0 && given.get(kind) > 0 && given.get(first) > 0 && near((Math.rint(given.get(kind) / movie)
                    - Math.rint(given.get(first) / movie)) * movie - found, NONE, new double[]{0, own});
            run.expect("start." + (kind.equals(SOUND) ? "" : kind.id() + "-") + "written", both || near(asked - found, NONE, ticks), "the "
                    + kind.text() + " was given " + micros(asked) + " us after the " + first.text() + ", ffprobe finds it at "
                    + micros(found) + ", " + micros(found - asked) + " us later" + delay(found - asked, ticks));
        }
    }

    /**
     * How far a time in ticks may be from the true one: a tick, as some tools round down, but where a tick is long less than
     * half of it, so that a track that begins a whole tick late is late.
     */
    static double slack(double tick) {
        return tick > 0.001 + 1e-9 ? 0.49 * tick : tick;
    }

    /** Says that a distance is the delay of Opus, 312 samples of 48 kHz, but for the rounding of a millisecond, and which track has it. */
    private static String delay(double apart, double[] ticks) {
        return Math.abs(Math.abs(apart) - 0.0065) <= Math.min(ticks[1], 0.001) + 2e-6 ? ", the delay of Opus of the " + (apart > 0 ? "later" : "first")
                + " one" : "";
    }

    /** Whether two times are one, but for the rounding of each to its ticks. */
    private static boolean near(double apart, double[] ours, double[] theirs) {
        return Math.abs(apart) <= ours[1] + theirs[1] + 1e-9;
    }

    private static long micros(double seconds) {
        return Math.round(seconds * 1e6);
    }

    /**
     * States that a file that was played into another keeps the distance of a track from another, by ffprobe on both.
     *
     * @param kinds the track that is asked for, and the one it is measured from
     */
    static void apart(CaseRun run, Path before, Path after, List<Which> kinds) throws Exception {
        var was = new double[2][];
        var is = new double[2][];
        for (var side = 0; side < 2; side++) {
            var kind = kinds.get(side);
            was[side] = theirs(run, before, kind);
            is[side] = theirs(run, after, kind);
            Skip.when(was[side] == null || is[side] == null, "input:no-judge", "ffprobe finds no time of the first packet of the "
                    + kind.text());
        }
        var moved = is[0][0] - is[1][0] - was[0][0] + was[1][0];
        // which of the two moved: the other begins where it did
        // a transport stream has a clock of its own, whose first time is the one a copy begins with
        var other = is[1][0] - (before.toString().endsWith(".ts") ? Math.max(0, was[1][0] - was[0][0]) : was[1][0]);
        run.expect("apart", Math.abs(moved) <= is[0][1] + is[1][1] + was[0][1] + was[1][1] + 1e-9, "the "
                + kinds.getFirst().text() + " was " + micros(was[0][0] - was[1][0]) + " us after the " + kinds.getLast().text() + " and is " + micros(is[0][0] - is[1][0]) + ": "
                + micros(moved) + " us later, the " + kinds.getLast().text() + (Math.abs(other) <= is[1][1] + was[1][1] + 1e-9
                ? " begin where they did" : " begin " + micros(other) + " us later than before"));
    }

    /** The time of the first packet of each track, and a tick of the track, in seconds. */
    static Map<Which, double[]> ours(Path file) throws Exception {
        var starts = new HashMap<Which, double[]>();
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            var tracks = new HashMap<Integer, Which>();
            var ticks = new HashMap<Integer, Double>();
            var opus = file.toString().endsWith(".ts") && demuxer.tracks().stream().filter(track -> track.kind()
                    == TrackKind.AUDIO).findFirst().filter(track -> track.codec() == com.github.auties00.smalt.track.Codec.OPUS).isPresent();
            for (var track : demuxer.tracks()) {
                tracks.put(track.id(), new Which(track.kind(), (int) tracks.values().stream().filter(other -> other.kind()
                        == track.kind()).count()));
                ticks.put(track.id(), (double) track.timeBase().numerator() / track.timeBase().denominator());
            }
            for (var packet = demuxer.read(); packet != null && starts.size() < tracks.size(); packet = demuxer.read()) {
                var which = tracks.get(packet.trackId());
                if (which != null && packet.pts() != Packet.NO_TIMESTAMP) {
                    var tick = ticks.get(packet.trackId());
                    // the first packet of Opus in a transport stream says how much of it is left out, and has its own time
                    var left = opus && which.equals(SOUND) ? PlainSound.trimmed(file) / 48_000.0 : 0;
                    starts.putIfAbsent(which, new double[]{packet.pts() * tick + left, slack(tick)});
                }
            }
        }
        return starts;
    }

    /** The same by ffprobe, with what it says to skip added, which it takes off the time of the first packet. */
    static double[] theirs(CaseRun run, Path file, Which kind) throws Exception {
        var answer = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-select_streams", (kind
                .kind() == TrackKind.AUDIO ? "a:" : "v:") + kind.rank(), "-read_intervals", "%+#4", "-show_entries",
                "stream=time_base,sample_rate,codec_name,initial_padding:packet=pts,flags:packet_side_data=skip_samples", file.toString());
        var streams = Json.list(answer, "streams");
        var packets = Json.list(answer, "packets");
        if (streams.isEmpty() || packets.isEmpty() || Json.at(packets.getFirst(), "pts") == null) {
            return null;
        }
        var stream = streams.getFirst();
        var base = Json.at(stream, "time_base").toString().split("/");
        var tick = Double.parseDouble(base[0]) / Double.parseDouble(base[1]);
        var first = seconds(packets.getFirst(), tick);
        if (kind.kind() == TrackKind.VIDEO) {
            return new double[]{first, slack(tick), tick};
        }
        var rate = Double.parseDouble(Json.at(stream, "sample_rate").toString());
        if (file.toString().endsWith(".mp3")) {
            // an MP3 has no times: its sound begins the file, and ffprobe counts what the encoder put before it
            return new double[]{0, 1 / rate, 1 / rate};
        }
        var edit = kind.rank() > 0 ? 0 : PlainSound.edited(file, (int) rate);
        if (edit > 0) {
            // ffprobe leaves the edit of some files out, or misreads what it skips: the file says it
            var late = PlainSound.late(file);
            var read = Math.abs(first - late) > tick + 1e-6 && (first < 0 || Math.abs(first - late + edit / rate) <= tick + 1e-6
                    // its first packet lies behind what the edit leaves out, and the decoder takes the pre-skip off all the same
                    || first > late && "opus".equals(Json.at(stream, "codec_name"))
                    || Json.list(packets.getFirst(), "side_data_list").stream().map(side -> Json.at(side, "skip_samples"))
                    .filter(Objects::nonNull).anyMatch(skip -> Double.parseDouble(skip.toString()) == edit));
            return new double[]{read ? first + edit / rate : first, slack(tick), tick};
        }
        // the delay of the codec that a Matroska file states, which ffprobe takes off the times; a packet with padding at
        // its end has side data that says it skips nothing at its start
        var delayed = file.toString().endsWith(".mkv") || file.toString().endsWith(".webm");
        // a packet of which nothing is kept is marked as a whole
        var kept = packets.stream().map(Object.class::cast).filter(packet -> !Json.at(packet, "flags").toString().contains("D")
                && Json.at(packet, "pts") != null).findFirst().orElse(packets.getFirst());
        // in MP4 the edit list says what is left out, and the pre-skip of dOps does not ("Encapsulation of Opus in ISO Base
        // Media File Format", 4.3), so a file without an edit begins with its first packet
        var movie = Stream.of(".mp4", ".mov", ".m4a").anyMatch(file.toString()::endsWith);
        if (movie && seconds(kept, tick) < 0) {
            // of a second sound: a time before zero is what the edit leaves out
            return new double[]{0, slack(tick), tick};
        }
        var skipped = Json.list(kept, "side_data_list").stream().map(side -> Json.at(side, "skip_samples")).filter(
                skip -> skip != null && !(delayed && Double.parseDouble(skip.toString()) == 0)).findFirst().orElse("opus".equals(Json.at(stream, "codec_name")) && !movie || delayed ? Json.at(
                stream, "initial_padding") : null);
        if ((skipped == null || Double.parseDouble(skipped.toString()) == 0) && file.toString().endsWith(".ts") && "opus".equals(Json.at(stream, "codec_name"))) {
            // ffprobe does not read the trim in the header of the packet
            skipped = PlainSound.trimmed(file);
        }
        return new double[]{seconds(kept, tick) + (skipped == null ? 0 : Double.parseDouble(skipped.toString()) / rate), slack(tick), tick};
    }

    /**
     * The same of the first sound, but when it is heard: the first block of Vorbis makes no sound (Vorbis I, 4.3.8), and Ogg counts
     * the samples that are heard, so ffprobe puts that block before them. ffmpeg plays as many samples as the last page counts.
     */
    static double[] heard(CaseRun run, Path file) throws Exception {
        var sound = theirs(run, file, SOUND);
        if (sound == null || !file.toString().endsWith(".ogg")) {
            return sound;
        }
        var answer = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-select_streams", "a:0", "-read_intervals", "%+#1",
                "-show_entries", "stream=codec_name:packet=duration_time", file.toString());
        var silent = "vorbis".equals(Json.at(answer, "streams", 0, "codec_name")) ? Json.at(answer, "packets", 0, "duration_time") : null;
        return silent == null ? sound : new double[]{sound[0] + Double.parseDouble(silent.toString()), sound[1], sound[2]};
    }

    /**
     * Returns when the first sound of a file begins, counted from time zero of the file, by ffprobe alone: the time of its first
     * packet with the edit of the file and the delay of the codec applied. A transport stream has a clock of its own, whose
     * zero is the first time of any of its tracks.
     *
     * @return the seconds and how far they may be from the true ones, or null where ffprobe finds no time of the sound
     */
    public static double[] sound(CaseRun run, Path file) throws Exception {
        var sound = heard(run, file);
        if (sound == null || !file.toString().matches("(?i).*\\.(ts|m2ts|mts)")) {
            return sound == null ? null : new double[]{sound[0], sound[1]};
        }
        var answer = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-read_intervals", "%+#64", "-show_entries",
                "packet=pts_time", file.toString());
        var zero = Json.list(answer, "packets").stream().map(packet -> Json.at(packet, "pts_time")).filter(Objects::nonNull)
                .mapToDouble(time -> Double.parseDouble(time.toString())).min().orElse(sound[0]);
        return new double[]{sound[0] - zero, sound[1]};
    }

    private static double seconds(Object packet, double tick) {
        return Long.parseLong(Json.at(packet, "pts").toString()) * tick;
    }
}
