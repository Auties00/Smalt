package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Recipe;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * The times of Matroska are whole milliseconds, and the packets of most sounds are not. What is only rounded is no pause: every sample
 * follows the one before it. A pause that is longer than the rounding stays, where it is and as long as it is, and takes no sample away.
 * The sound is noise without one silent sample, so that what is put in can be told from it.
 *
 * <p>MP4 names its times in samples. There nothing is rounded, and a pause of one sample is a pause.
 */
@Tag("harness")
@Tag("harness-hosted")
@DisplayName("Pauses in Matroska and MP4")
class HostedPauseTest {
    /** The shortest run of silence that is no chance: coded noise crosses zero, and does not stay there. */
    static final int RUN = 3;

    /** The samples at the start that are not searched: no pause lies there. */
    private static final int START = 600;

    /** What the times of two packets can be off together, in seconds: each is rounded to a millisecond. */
    static final double ROUNDING = 0.0021;

    /**
     * One file.
     *
     * @param codec the encoder of ffmpeg
     * @param rate the rate
     * @param pause the length of the pause, 0 for none: milliseconds in Matroska, and samples in MP4
     * @param packet the packet before which it lies
     * @param writer {@code mkvmerge}, which puts several packets into one block, or {@code ffmpeg}, or {@code mp4} and {@code fragments} for
     * an MP4 file of ffmpeg
     */
    private record Pause(String codec, int rate, int pause, int packet, String writer) {
        String name() {
            return codec.replace("lib", "") + "-" + rate + "/" + (pause == 0 ? "none" : pause + (exact() ? "-samples" : "ms") + "-before-" + packet) + "/" + writer;
        }

        boolean exact() {
            return writer.equals("mp4") || writer.equals("fragments");
        }

        /** {@return the length of the pause in seconds} */
        double seconds() {
            return exact() ? (double) pause / rate : pause / 1000.0;
        }
    }

    private static List<Case<Pause>> cases() {
        var cases = new ArrayList<Case<Pause>>();
        for (var codec : List.of("aac-44100", "aac-48000", "aac-24000", "aac-88200", "aac-96000", "libmp3lame-44100", "libmp3lame-32000",
                "libvorbis-44100", "libvorbis-48000", "libopus-48000", "flac-44100", "flac-48000", "ac3-44100", "ac3-48000")) {
            var name = codec.substring(0, codec.indexOf('-'));
            var rate = Integer.parseInt(codec.substring(codec.indexOf('-') + 1));
            for (var merged : List.of("ffmpeg", "mkvmerge")) {
                cases.add(of(new Pause(name, rate, 0, 0, merged)));
                for (var pause : new int[]{10, 50, 1000}) {
                    // the first one lies where no time has been seen to be a little off yet
                    for (var packet : new int[]{3, 40}) {
                        cases.add(of(new Pause(name, rate, pause, packet, merged)));
                    }
                }
            }
        }
        for (var codec : List.of("aac-44100", "aac-48000", "libmp3lame-44100", "libopus-48000", "flac-48000", "ac3-48000")) {
            var name = codec.substring(0, codec.indexOf('-'));
            var rate = Integer.parseInt(codec.substring(codec.indexOf('-') + 1));
            for (var writer : List.of("mp4", "fragments")) {
                cases.add(of(new Pause(name, rate, 0, 0, writer)));
                // one sample, half a millisecond, one and a half, and fifty
                for (var pause : new int[]{1, rate / 2000, 3 * rate / 2000, rate / 20}) {
                    for (var packet : new int[]{3, 40}) {
                        cases.add(of(new Pause(name, rate, pause, packet, writer)));
                    }
                }
            }
        }
        return cases;
    }

    private static Case<Pause> of(Pause pause) {
        return new Case<>("pause", pause.name(), pause);
    }

    @TestFactory
    @DisplayName("keep their length, and rounded times are none")
    Stream<DynamicTest> pauses() throws Exception {
        return Check.of(HostedPauseTest.class).cases("pause", cases(), HostedPauseTest::judge);
    }

    private static void judge(Pause pause, CaseRun run) throws Exception {
        var plain = Corpus.file(Recipe.ffmpeg(pause.exact() ? "mp4" : "mkv", "-f", "lavfi", "-i", "anoisesrc=d=6:c=white:r=" + pause.rate() + ":a=0.3:s=7", "-ac", "2",
                "-c:a", pause.codec()));
        var directory = Files.createTempDirectory(Scratch.directory("hosted"), "pause");
        try {
            var file = directory.resolve(pause.exact() ? "paused.mp4" : "paused.mkv");
            var arguments = new ArrayList<>(List.of("-v", "error", "-i", plain.toString(), "-c", "copy", "-bsf:a", "setts=ts=TS+gte(N\\," + pause
                    .packet() + ")*" + pause.pause()));
            if (pause.writer().equals("fragments")) {
                arguments.addAll(List.of("-movflags", "delay_moov+default_base_moof", "-frag_duration", "500000"));
            }
            arguments.add(file.toString());
            silent(Oracle.Tool.FFMPEG, file, arguments.toArray(String[]::new));
            if (pause.writer().equals("mkvmerge")) {
                var merged = directory.resolve("merged.mkv");
                silent(Oracle.Tool.MKVMERGE, merged, "-q", "-o", merged.toString(), file.toString());
                file = merged;
            }
            var times = times(run, file);
            // the sound as it is without a pause, by another decoder and without the times of a container
            Pcm played;
            try (var reader = AudioReader.open(MediaSource.of(file))) {
                played = Pcm.of(reader);
            }
            // it complains of the last packet of Opus, which is cut, and plays it
            var sound = Pcm.wav(run.judge(Oracle.Tool.FFMPEG, "-v", "quiet", "-i", plain.toString(), "-c:a", "pcm_f32le", "-f", "wav", "-"), "the sound of ffmpeg");
            var silences = silences(played, pause.exact() ? 1 : RUN);
            run.measure("silences", silences.stream().map(one -> one[1] + " at " + one[0]).toList());
            if (pause.pause() > 0) {
                // mkvmerge closes the pauses of some codecs, whose times it counts itself: then there is nothing to keep
                var before = times(run, plain);
                var longer = times[pause.packet()] - times[0] - before[pause.packet()] + before[0];
                Skip.unless(longer >= pause.seconds() / 2, "input:no-pause", "the writer of the file left the pause out");
                run.expect("one", silences.size() == 1, silences.size() + " silences, and the file has one pause");
            } else {
                run.expect("joined", silences.isEmpty(), silences.isEmpty() ? "" : "silence is put into a sound without a pause: " + silences.getFirst()[1]
                        + " samples at " + silences.getFirst()[0]);
            }
            if (!silences.isEmpty()) {
                var silence = silences.stream().max(java.util.Comparator.comparingInt(one -> one[1])).orElseThrow();
                var length = (double) silence[1] / played.rate();
                run.expect("length", pause.pause() == 0 || (pause.exact() ? silence[1] == pause.pause() : Math.abs(length - pause.seconds()) <= ROUNDING),
                        silence[1] + " samples, " + length * 1000 + " ms, and the pause has " + pause.seconds() * 1000);
                var ends = (double) (silence[0] + silence[1]) / played.rate();
                // what the codec leaves out before the sound shifts all of it, by less than two packets
                var packet = times[1] - times[0];
                run.expect("place", pause.pause() == 0 || Math.abs(ends - times[pause.packet()] + times[0]) <= 2 * packet + ROUNDING, "it ends at " + ends
                        + " s, and the packet behind it begins at " + times[pause.packet()] + " s");
            }
            kept(run, played, sound, silences, pause.codec().equals("ac3"));
        } finally {
            try (var files = Files.list(directory)) {
                for (Path left : files.toList()) {
                    Files.delete(left);
                }
            }
            Files.delete(directory);
        }
    }

    /** {@return the seconds at which the packets of a file begin} */
    static double[] times(CaseRun run, Path file) throws Exception {
        return new String(run.judge(Oracle.Tool.FFPROBE, "-v", "error", "-show_entries", "packet=pts_time", "-of", "csv=p=0", file.toString()),
                StandardCharsets.UTF_8).lines().filter(line -> !line.isBlank()).mapToDouble(line -> Double.parseDouble(line.replace(",", "")))
                .toArray();
    }

    /** Runs a tool that has nothing to say where all goes well. */
    static void silent(Oracle.Tool tool, Path written, String... arguments) throws Exception {
        var result = Oracle.execute(tool, Duration.ofMinutes(2), null, List.of(arguments));
        // mkvmerge ends with 1 where it only warns
        if (result.exitCode() > (tool == Oracle.Tool.MKVMERGE ? 1 : 0) || !Files.exists(written)) {
            throw new IllegalStateException(tool + " wrote nothing: " + result.stderr() + new String(result.stdout(), StandardCharsets.UTF_8));
        }
    }

    /** States that the sound without the silence is that of the other decoder, of which each may leave out some before and behind. */
    private static void kept(CaseRun run, Pcm played, Pcm sound, List<int[]> silences, boolean noisy) {
        var ours = played.planes()[0];
        var joined = new float[ours.length - silences.stream().mapToInt(one -> one[1]).sum()];
        var from = 0;
        var at = 0;
        for (var silence : silences) {
            System.arraycopy(ours, from, joined, at, silence[0] - from);
            at += silence[0] - from;
            from = silence[0] + silence[1];
        }
        System.arraycopy(ours, from, joined, at, ours.length - from);
        var theirs = sound.planes()[0];
        // AC-3 draws the noise of some lines anew in every decoder
        var limit = noisy ? 0.05 : 1e-3;
        var best = Double.MAX_VALUE;
        var place = 0;
        for (var shift = -2400; shift <= 2400 && best > limit; shift++) {
            var most = 0.0;
            for (var index = 4000; index < 6000 && most < best; index++) {
                most = Math.max(most, Math.abs(joined[index] - theirs[index + shift]));
            }
            if (most < best) {
                best = most;
                place = shift;
            }
        }
        run.measure("shift", place);
        var first = -1;
        var end = Math.min(joined.length, theirs.length - place);
        for (var index = Math.max(0, -place); index < end && first < 0; index++) {
            first = Math.abs(joined[index] - theirs[index + place]) > limit ? index : -1;
        }
        run.expect("kept", first < 0, "the sound without the silence differs from sample " + first + " on");
        run.expect("whole", Math.abs(joined.length + place - theirs.length) <= 2400, joined.length + " samples without the silence, ffmpeg plays " + theirs.length);
    }

    static List<int[]> silences(Pcm played, int least) {
        var silences = new ArrayList<int[]>();
        var samples = played.planes()[0];
        var run = 0;
        var sounds = false;
        for (var index = 0; index < samples.length; index++) {
            if (samples[index] == 0) {
                run++;
                continue;
            }
            if (sounds && run >= least) {
                silences.add(new int[]{index - run, run});
            }
            // the first samples come out of an empty decoder, and some of them are nothing
            sounds = index > START;
            run = 0;
        }
        return silences;
    }
}
