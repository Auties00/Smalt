package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.harness.structured.Starts;
import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.transcode.AudioTranscodeOptions;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import com.github.auties00.smalt.video.VideoReader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Every packet and every sample that is in a file comes out, whatever length the file states.
 *
 * <p>mkvmerge states how long a track is without the time before it, and ffmpeg where it ends. A sound or a video that begins late ({@code --sync}), a
 * part of a file ({@code --split}) and two files joined ({@code append}) tell a reader that takes the one for the other: it loses the end, by the
 * length of the delay. Many pauses of one length, as a codec that sends nothing in silence makes them, and pauses right beside each other tell one that
 * takes a pause for a rounded time. Two MP3 files one behind the other tell one that believes the head of the first.
 */
@Tag("harness")
@Tag("harness-hosted")
@DisplayName("Whole files, whatever length they state")
class HostedEndTest {
    private static final List<String> CODECS = List.of("aac-44100", "aac-48000", "libopus-48000", "libmp3lame-44100", "flac-44100", "ac3-48000",
            "libvorbis-44100");

    /** The seconds of the sound and the video of the first and of the second file. */
    private static final int LONG = 6;
    private static final int SHORT = 4;

    /** How far the sound of two decoders of one stream may be apart; AC-3 draws the noise of some lines anew in every one. */
    private static final double NEAR = 1e-3;
    private static final double NOISY = 0.05;

    private record Made(String codec, int rate, String kind, String writer) {
        String name() {
            return codec.replace("lib", "") + "-" + rate + "/" + kind + "/" + writer;
        }

        double limit() {
            return codec.endsWith("ac3") ? NOISY : NEAR;
        }
    }

    private static Made made(String codec, String kind, String writer) {
        var dash = codec.indexOf('-');
        return new Made(codec.substring(0, dash), Integer.parseInt(codec.substring(dash + 1)), kind, writer);
    }

    @TestFactory
    @DisplayName("a late start, a part and a joined file are whole")
    Stream<DynamicTest> ends() throws Exception {
        var cases = new ArrayList<Case<Made>>();
        for (var codec : CODECS) {
            for (var kind : List.of("plain", "sound-40-late", "sound-5000-late", "video-40-late", "video-5000-late", "alone-5000-late", "part-1", "part-2",
                    "part-3", "joined")) {
                // the file of mkvmerge itself, and what ffmpeg makes of it, which states the end
                for (var writer : List.of("mkvmerge", "ffmpeg", "mp4", "fragments")) {
                    var made = made(codec, kind, writer);
                    cases.add(new Case<>("end", made.name(), made));
                }
            }
        }
        return Check.of(HostedEndTest.class).cases("end", cases, (made, run) -> within(directory -> end(run, made, directory)));
    }

    @TestFactory
    @DisplayName("many pauses of one length stay, each in its place")
    Stream<DynamicTest> pauses() throws Exception {
        var cases = new ArrayList<Case<Made>>();
        for (var codec : List.of("aac-44100", "aac-48000", "libopus-48000")) {
            for (var kind : List.of("speech-all", "speech-first", "speech-middle", "two-beside-each-other", "spread")) {
                for (var writer : List.of("ffmpeg", "mkvmerge", "webm", "ogg", "mp4", "fragments", "mpegts")) {
                    if (codec.contains("opus") || !List.of("webm", "ogg").contains(writer)) {
                        var made = made(codec, kind, writer);
                        cases.add(new Case<>("pauses", made.name(), made));
                    }
                }
            }
        }
        return Check.of(HostedEndTest.class).cases("pauses", cases, (made, run) -> within(directory -> pauses(run, made, directory)));
    }

    @TestFactory
    @DisplayName("two MP3 files one behind the other are both heard")
    Stream<DynamicTest> joined() throws Exception {
        var cases = new ArrayList<Case<Made>>();
        for (var codec : List.of("libmp3lame-44100", "libmp3lame-48000", "libmp3lame-22050")) {
            // the head of a file states its own frames, and with no head none are stated
            for (var head : List.of("with-heads", "first-head-only", "without-heads")) {
                var made = made(codec, head, "bytes");
                cases.add(new Case<>("bytes", made.name(), made));
            }
        }
        return Check.of(HostedEndTest.class).cases("bytes", cases, (made, run) -> within(directory -> bytes(run, made, directory)));
    }

    @TestFactory
    @DisplayName("ten copies between MP4 and Matroska leave a sound as it is")
    Stream<DynamicTest> again() throws Exception {
        var cases = new ArrayList<Case<Made>>();
        for (var codec : List.of("aac-44100", "aac-48000", "ac3-44100", "ac3-48000", "eac3-44100", "eac3-48000", "libmp3lame-44100", "flac-44100", "alac-44100",
                "libopus-48000")) {
            // coded into the container itself, or come out of Matroska, whose times are rounded, as films often do
            for (var from : List.of("mp4", "mkv", "mkv-to-mp4", "mkvmerge-to-mp4")) {
                var made = made(codec, "ten-copies", from);
                cases.add(new Case<>("again", made.name(), made));
            }
        }
        return Check.of(HostedEndTest.class).cases("again", cases, (made, run) -> within(directory -> again(run, made, directory)));
    }

    private interface Body {
        void accept(Path directory) throws Exception;
    }

    private static void within(Body body) throws Exception {
        var directory = Files.createTempDirectory(Scratch.directory("hosted"), "end");
        try {
            body.accept(directory);
        } finally {
            try (var files = Files.list(directory)) {
                for (var left : files.toList()) {
                    Files.delete(left);
                }
            }
            Files.delete(directory);
        }
    }

    private static Path sound(Made made, int seconds, int seed, String container, String... more) throws Exception {
        var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", "anoisesrc=d=" + seconds + ":c=white:r=" + made.rate() + ":a=0.3:s=" + seed, "-ac", "2",
                "-c:a", made.codec()));
        if (made.codec().equals("aac")) {
            // what stands for noise every decoder draws anew, and another one behind another sound
            arguments.addAll(List.of("-aac_pns", "0"));
        }
        arguments.addAll(List.of(more));
        return Corpus.file(Recipe.ffmpeg(container, arguments.toArray(String[]::new)));
    }

    private static Path video(int seconds) throws Exception {
        return Corpus.file(Recipe.ffmpeg("mkv", "-f", "lavfi", "-i", "testsrc2=s=160x120:r=25:d=" + seconds, "-c:v", "libx264", "-g", "25", "-bf", "0",
                "-pix_fmt", "yuv420p"));
    }

    private static void merge(Path file, String... arguments) throws Exception {
        merge(file, file, arguments);
    }

    private static void merge(Path file, Path named, String... arguments) throws Exception {
        var all = new ArrayList<>(List.of("-q", "-o", named.toString()));
        all.addAll(List.of(arguments));
        var result = Oracle.execute(Oracle.Tool.MKVMERGE, java.time.Duration.ofMinutes(2), null, all);
        // it neither joins nor splits FLAC, and says so; a warning is no error
        Skip.when(result.exitCode() > 1 && new String(result.stdout(), java.nio.charset.StandardCharsets.UTF_8).contains("of this type is not supported"), "input:no-container",
                "mkvmerge neither joins nor splits the codec");
        if (result.exitCode() > 1 || !Files.exists(file)) {
            throw new IllegalStateException("mkvmerge wrote nothing: " + new String(result.stdout(), java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private static void end(CaseRun run, Made made, Path directory) throws Exception {
        var first = sound(made, LONG, 7, "mkv");
        var second = sound(made, SHORT, 9, "mkv");
        var video = video(LONG);
        var file = directory.resolve("made.mkv");
        var kind = made.kind();
        // what has to be heard, one sound behind the other
        var sounds = new ArrayList<>(List.of(first));
        if (kind.equals("plain")) {
            merge(file, video.toString(), first.toString());
        } else if (kind.startsWith("sound-")) {
            merge(file, video.toString(), "--sync", "0:" + kind.split("-")[1], first.toString());
        } else if (kind.startsWith("video-")) {
            merge(file, "--sync", "0:" + kind.split("-")[1], video.toString(), first.toString());
        } else if (kind.startsWith("alone-")) {
            merge(file, "--sync", "0:" + kind.split("-")[1], first.toString());
        } else if (kind.startsWith("part-")) {
            var parts = directory.resolve("part-%03d.mkv");
            var wanted = directory.resolve("part-00" + kind.substring(5) + ".mkv");
            merge(wanted, parts, "--split", "duration:2s", video.toString(), first.toString());
            file = wanted;
        } else {
            var one = directory.resolve("one.mkv");
            var two = directory.resolve("two.mkv");
            merge(one, video.toString(), first.toString());
            merge(two, video(SHORT).toString(), second.toString());
            merge(file, one.toString(), "+" + two);
            sounds.add(second);
        }
        if (!made.writer().equals("mkvmerge")) {
            var copied = directory.resolve(made.writer().equals("ffmpeg") ? "copied.mkv" : "copied.mp4");
            var arguments = new ArrayList<>(List.of("-v", "error", "-copyts", "-i", file.toString(), "-map", "0", "-c", "copy"));
            if (made.writer().equals("fragments")) {
                arguments.addAll(List.of("-movflags", "delay_moov+default_base_moof", "-frag_duration", "500000"));
            }
            arguments.addAll(List.of("-strict", "-2", copied.toString()));
            var result = Oracle.execute(Oracle.Tool.FFMPEG, java.time.Duration.ofMinutes(2), null, arguments);
            Skip.unless(result.exitCode() == 0 && Files.exists(copied), "input:no-container", "ffmpeg does not put the codec into the container");
            file = copied;
        }
        var whole = !kind.startsWith("part-");
        packets(run, file);
        Pcm played;
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            run.measure("stated", reader.durationMicros());
            played = Pcm.of(reader);
        }
        // ffmpeg plays the packets of the same file one behind the other, and cuts them where a block or an edit says so
        var heard = Pcm.wav(run.judge(Oracle.Tool.FFMPEG, "-v", "quiet", "-i", file.toString(), "-map", "0:a:0", "-c:a", "pcm_f32le", "-f", "wav", "-"), "the sound of ffmpeg");
        var ours = joined(played);
        run.measure("samples", List.of(played.frames(), ours.length, heard.frames()));
        if (whole) {
            var from = 0;
            for (var index = 0; index < sounds.size(); index++) {
                var source = Pcm.wav(run.judge(Oracle.Tool.FFMPEG, "-v", "quiet", "-i", sounds.get(index).toString(), "-c:a", "pcm_f32le", "-f", "wav", "-"), "the source");
                from = holds(run, index == 0 ? "first" : "second", ours, source.planes()[0], from, made);
            }
        }
        // to the last sample that ffmpeg gives, but for the millisecond to which an edit or a block is rounded
        var place = place(ours, heard.planes()[0], 0, made.limit());
        run.expect("found", place != NOWHERE, "the sound is not that of ffmpeg");
        if (place != NOWHERE) {
            var missing = heard.frames() - ours.length - place;
            run.measure("missing", missing);
            run.expect("end", missing <= made.rate() / 1000 + 1, missing + " samples at the end do not come out, of " + heard.frames());
            run.expect("samples", apart(ours, heard.planes()[0], place, made.limit()) < 0, "the sound differs from sample "
                    + apart(ours, heard.planes()[0], place, made.limit()) + " on");
        }
        seek(run, file, played, made);
        pictures(run, file);
        copies(run, file, played, directory);
    }

    /** States that the demuxer gives every packet of every track that ffprobe finds. */
    private static void packets(CaseRun run, Path file) throws Exception {
        var sounds = 0;
        var pictures = 0;
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                var id = packet.trackId();
                var track = demuxer.tracks().stream().filter(one -> one.id() == id).findFirst().orElseThrow();
                sounds += track instanceof AudioTrack ? 1 : 0;
                pictures += track instanceof VideoTrack ? 1 : 0;
            }
        }
        run.expect("packets.sound", sounds == all(run, file, "a:0"), sounds + " packets, ffprobe finds " + all(run, file, "a:0"));
        run.expect("packets.video", pictures == all(run, file, "v:0"), pictures + " packets, ffprobe finds " + all(run, file, "v:0"));
    }

    private static long all(CaseRun run, Path file, String stream) throws Exception {
        return count(run, file, stream, "-ignore_editlist", "1");
    }

    /** {@return how many packets ffprobe finds, none where the file has no such stream} */
    private static long count(CaseRun run, Path file, String stream, String... more) throws Exception {
        var arguments = new ArrayList<>(List.of("-v", "error"));
        arguments.addAll(List.of(more));
        arguments.addAll(List.of("-select_streams", stream, "-show_entries", "packet=size", "-of", "csv=p=0", file.toString()));
        // a file without the stream gives no answer, which is one here
        return new String(Oracle.execute(Oracle.Tool.FFPROBE, java.time.Duration.ofMinutes(1), null, arguments).stdout(), java.nio.charset.StandardCharsets.UTF_8).lines().filter(
                line -> !line.isBlank()).count();
    }

    /** States that half a second before the end half a second is left, counted from time zero of the file. */
    private static void seek(CaseRun run, Path file, Pcm played, Made made) throws Exception {
        var start = Starts.sound(run, file);
        var late = start == null || start[0] <= start[1] ? 0 : Math.round(1e6 * start[0]);
        var back = made.rate() / 2;
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            reader.seek(late + (played.frames() - back) * 1_000_000L / played.rate());
            var left = Pcm.of(reader).frames();
            run.expect("seek.end", Math.abs(left - back) <= made.rate() / 500 + 1, left + " samples behind a seek to " + back + " before the end");
        }
    }

    private static void pictures(CaseRun run, Path file) throws Exception {
        var theirs = all(run, file, "v:0");
        if (theirs == 0) {
            return;
        }
        var ours = 0;
        try (var reader = VideoReader.open(MediaSource.of(file))) {
            while (reader.read() != null) {
                ours++;
            }
        }
        run.expect("pictures", ours == theirs, ours + " pictures, and the file holds " + theirs);
    }

    private static void copies(CaseRun run, Path file, Pcm played, Path directory) throws Exception {
        for (var container : List.of(OutputContainer.MATROSKA, OutputContainer.MP4)) {
            var rule = "copy-" + container.name().toLowerCase(java.util.Locale.ROOT);
            var target = directory.resolve(rule + "." + container.extension());
            try (var sink = MediaSink.of(target)) {
                Transcoder.transcode(MediaSource.of(file), sink, TranscodeOptions.remux(container).toBuilder().audio(AudioTranscodeOptions.copy()).build());
                sink.finish();
            } catch (com.github.auties00.smalt.exception.MediaException.Unsupported refused) {
                run.measure(rule + ".refused", refused.toString());
                continue;
            }
            for (var stream : List.of("a:0", "v:0")) {
                // without leave to look behind an edit: what a player is shown
                var found = count(run, target, stream, new String[0]);
                run.expect(rule + ".packets." + stream.charAt(0), found == all(run, file, stream), found + " packets, and the file holds " + all(run, file, stream));
            }
            try (var reader = AudioReader.open(MediaSource.of(target))) {
                var copy = Pcm.of(reader).frames();
                run.expect(rule + ".length", Math.abs(copy - played.frames()) <= played.rate() / 1000 + 1, copy + " samples, not " + played.frames());
            }
        }
    }

    private static void pauses(CaseRun run, Made made, Path directory) throws Exception {
        var plain = sound(made, LONG, 7, "mkv");
        // in milliseconds, the clock of Matroska
        var times = switch (made.kind()) {
            // a packet every 400 ms, as Opus sends it in silence and a radio at the press of a key
            case "speech-all" -> "N*400";
            case "speech-first" -> "TS+min(N\\,10)*380";
            case "speech-middle" -> "TS+min(max(N-39\\,0)\\,30)*380";
            case "two-beside-each-other" -> "TS+(gte(N\\,40)+gte(N\\,41))*1000";
            default -> "TS+min(max(N-39\\,0)\\,10)*20";
        };
        var spaced = directory.resolve("spaced.mkv");
        HostedPauseTest.silent(Oracle.Tool.FFMPEG, spaced, "-v", "error", "-i", plain.toString(), "-c", "copy", "-frames:a", "120", "-bsf:a", "setts=ts=" + times,
                spaced.toString());
        var file = spaced;
        if (!made.writer().equals("ffmpeg")) {
            file = directory.resolve("made." + switch (made.writer()) {
                case "mkvmerge" -> "mkv";
                case "fragments" -> "mp4";
                case "mpegts" -> "ts";
                default -> made.writer();
            });
            if (made.writer().equals("mkvmerge")) {
                merge(file, spaced.toString());
            } else {
                var arguments = new ArrayList<>(List.of("-v", "error", "-i", spaced.toString(), "-c", "copy"));
                if (made.writer().equals("fragments")) {
                    arguments.addAll(List.of("-movflags", "delay_moov+default_base_moof", "-frag_duration", "500000"));
                }
                arguments.add(file.toString());
                HostedPauseTest.silent(Oracle.Tool.FFMPEG, file, arguments.toArray(String[]::new));
            }
        }
        Pcm played;
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            played = Pcm.of(reader);
        }
        // the pauses are those that the times of the packets in this very file leave, by ffprobe
        var begins = HostedPauseTest.times(run, file);
        var packet = made.codec().equals("aac") ? 1024.0 / made.rate() : 0.02;
        var gaps = new ArrayList<double[]>();
        for (var index = 1; index < begins.length; index++) {
            var gap = begins[index] - begins[index - 1] - packet;
            if (gap > HostedPauseTest.ROUNDING) {
                gaps.add(new double[]{begins[index] - begins[0], gap});
            }
        }
        Skip.when(gaps.isEmpty(), "input:no-pause", "the writer of the file left the pauses out");
        var silences = HostedPauseTest.silences(played, HostedPauseTest.RUN);
        run.measure("pauses", List.of(gaps.size(), silences.size()));
        var pausing = gaps.stream().mapToDouble(gap -> gap[1]).sum();
        var silent = silences.stream().mapToInt(one -> one[1]).sum() / (double) played.rate();
        // the first ones may lie where the empty decoder is silent itself
        run.expect("each", gaps.size() - silences.size() >= 0 && gaps.size() - silences.size() <= 1, silences.size() + " silences, and the file has " + gaps.size()
                + " pauses");
        run.expect("sum", Math.abs(silent - pausing) <= HostedPauseTest.ROUNDING * gaps.size() + (gaps.size() > silences.size() ? gaps.getFirst()[1] : 0), silent
                + " s of silence, and the pauses are " + pausing + " s");
        for (var index = 1; index <= Math.min(gaps.size(), silences.size()); index++) {
            var gap = gaps.get(gaps.size() - index);
            var silence = silences.get(silences.size() - index);
            var length = silence[1] / (double) played.rate();
            var ends = (silence[0] + silence[1]) / (double) played.rate();
            if (Math.abs(length - gap[1]) > HostedPauseTest.ROUNDING || Math.abs(ends - gap[0]) > 2 * packet + HostedPauseTest.ROUNDING) {
                run.expect("place", false, "the pause before " + gap[0] + " s lasts " + gap[1] + " s, and a silence of " + length + " s ends at " + ends + " s");
                break;
            }
        }
        var source = Pcm.wav(run.judge(Oracle.Tool.FFMPEG, "-v", "quiet", "-i", plain.toString(), "-c:a", "pcm_f32le", "-f", "wav", "-"), "the source").planes()[0];
        var ours = joined(played);
        var place = place(ours, source, 0, made.limit());
        run.expect("kept", place != NOWHERE && apart(ours, source, place, made.limit()) < 0, place == NOWHERE ? "the sound between the pauses is another one"
                : "the sound without its pauses differs from sample " + apart(ours, source, place, made.limit()) + " on");
        run.expect("whole", Math.abs(ours.length - begins.length * packet * played.rate()) <= 2 * packet * played.rate(), ours.length + " samples without the pauses, and "
                + begins.length + " packets hold " + Math.round(begins.length * packet * played.rate()));
    }

    private static void bytes(CaseRun run, Made made, Path directory) throws Exception {
        var with = new String[]{"-id3v2_version", "0", "-write_id3v1", "0", "-write_xing", "1"};
        var without = new String[]{"-id3v2_version", "0", "-write_id3v1", "0", "-write_xing", "0"};
        var first = sound(made, LONG, 7, "mp3", made.kind().equals("without-heads") ? without : with);
        var second = sound(made, SHORT, 9, "mp3", made.kind().equals("with-heads") ? with : without);
        var head = Files.readAllBytes(first);
        var tail = Files.readAllBytes(second);
        var file = Files.write(directory.resolve("joined.mp3"), head);
        Files.write(file, tail, java.nio.file.StandardOpenOption.APPEND);
        Pcm played;
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            run.measure("stated", reader.durationMicros());
            played = Pcm.of(reader);
        }
        var from = 0;
        for (var source : List.of(first, second)) {
            var sound = Pcm.wav(run.judge(Oracle.Tool.FFMPEG, "-v", "quiet", "-i", source.toString(), "-c:a", "pcm_f32le", "-f", "wav", "-"), "the source").planes()[0];
            from = holds(run, source == first ? "first" : "second", played.planes()[0], sound, from, made);
        }
    }

    private static void again(CaseRun run, Made made, Path directory) throws Exception {
        var file = sound(made, LONG, 7, made.writer().equals("mp4") ? "mp4" : "mkv", "-strict", "-2");
        if (made.writer().endsWith("-to-mp4")) {
            if (made.writer().startsWith("mkvmerge")) {
                var merged = directory.resolve("merged.mkv");
                merge(merged, video(LONG).toString(), file.toString());
                file = merged;
            }
            var movie = directory.resolve("source.mp4");
            HostedPauseTest.silent(Oracle.Tool.FFMPEG, movie, "-v", "error", "-copyts", "-i", file.toString(), "-map", "0", "-c", "copy", "-strict", "-2", movie.toString());
            file = movie;
        }
        Pcm first;
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            first = Pcm.of(reader);
        }
        // ten equal copies of a sound that is wrong already would prove nothing: the source is held to ffmpeg, to the last sample that was coded
        var heard = Pcm.wav(run.judge(Oracle.Tool.FFMPEG, "-v", "quiet", "-i", file.toString(), "-map", "0:a:0", "-c:a", "pcm_f32le", "-f", "wav", "-"), "the sound of ffmpeg");
        var coded = LONG * made.rate();
        var place = place(first.planes()[0], heard.planes()[0], 0, made.limit());
        run.expect("source.found", place != NOWHERE, "the sound is not that of ffmpeg");
        run.measure("source", List.of(first.frames(), heard.frames(), coded));
        run.expect("source.whole", first.frames() >= coded, first.frames() + " samples, and " + coded + " were coded");
        if (place != NOWHERE) {
            var apart = apart(first.planes()[0], heard.planes()[0], place, made.limit());
            run.expect("source.samples", apart < 0 || apart >= coded, "the source differs from ffmpeg from sample " + apart + " on");
        }
        var packets = all(run, file, "a:0");
        var last = file;
        for (var round = 1; round <= 10; round++) {
            var container = last.toString().endsWith(".mp4") ? OutputContainer.MATROSKA : OutputContainer.MP4;
            var target = directory.resolve("copy-" + round + "." + (container == OutputContainer.MP4 ? "mp4" : "mkv"));
            try (var sink = MediaSink.of(target)) {
                Transcoder.transcode(MediaSource.of(last), sink, TranscodeOptions.remux(container).toBuilder().audio(AudioTranscodeOptions.copy()).build());
                sink.finish();
            }
            Pcm played;
            try (var reader = AudioReader.open(MediaSource.of(target))) {
                played = Pcm.of(reader);
            }
            var where = -1;
            for (var channel = 0; channel < first.channels() && where < 0; channel++) {
                where = java.util.Arrays.mismatch(played.planes()[channel], first.planes()[channel]);
            }
            run.expect("same", where < 0, "copy " + round + ", into " + container + ", plays " + played.frames() + " samples of " + first.frames()
                    + ", and sample " + where + " is the first other one");
            run.expect("packets", all(run, target, "a:0") == packets, "copy " + round + ", into " + container + ", holds " + all(run, target, "a:0")
                    + " packets of " + packets);
            if (where >= 0) {
                return;
            }
            last = target;
        }
    }

    /** States that a sound holds another one from a place on, but for the packets at its two ends, and returns where that one ends. */
    private static int holds(CaseRun run, String rule, float[] ours, float[] source, int from, Made made) {
        // behind another sound a decoder of Opus takes some time until it has forgotten that one
        var edge = made.codec().equals("libopus") && from > 0 ? made.rate() / 2 : 2400;
        var at = NOWHERE;
        for (var index = from; index + PROBE <= ours.length && at == NOWHERE; index++) {
            at = near(ours, index, source, edge, made.limit()) ? index - edge : NOWHERE;
        }
        run.expect(rule + ".heard", at != NOWHERE, "the " + rule + " sound is not in what is played");
        if (at == NOWHERE) {
            return from;
        }
        // the last packets of the source stand against the silence behind it there, and against the next sound here
        var end = source.length - 2400;
        run.expect(rule + ".whole", at + end <= ours.length, "the " + rule + " sound ends after " + (ours.length - at) + " of " + source.length + " samples");
        for (var index = edge; index < Math.min(end, ours.length - at); index++) {
            if (Math.abs(ours[at + index] - source[index]) > made.limit()) {
                run.expect(rule + ".same", false, "the " + rule + " sound differs from sample " + index + " on");
                break;
            }
        }
        return at + end;
    }

    private static final int PROBE = 1500;

    private static final int NOWHERE = Integer.MIN_VALUE;

    private static boolean near(float[] ours, int at, float[] theirs, int from, double limit) {
        for (var index = 0; index < PROBE; index++) {
            if (from + index >= theirs.length || Math.abs(ours[at + index] - theirs[from + index]) > limit) {
                return false;
            }
        }
        return true;
    }

    /** {@return by how many samples another sound begins before this one} */
    private static int place(float[] ours, float[] theirs, int from, double limit) {
        for (var shift = 0; shift <= 5000; shift++) {
            for (var one : new int[]{shift, -shift}) {
                if (ours.length > from + 5000 + PROBE && from + 5000 + one >= 0 && near(ours, from + 5000, theirs, from + 5000 + one, limit)) {
                    return one;
                }
            }
        }
        return NOWHERE;
    }

    /** {@return the first sample at which two sounds differ behind their first packets, or -1} */
    private static int apart(float[] ours, float[] theirs, int place, double limit) {
        for (var index = Math.max(2400, 2400 - place); index < Math.min(ours.length, theirs.length - place); index++) {
            if (Math.abs(ours[index] - theirs[index + place]) > limit) {
                return index;
            }
        }
        return -1;
    }

    /** {@return the first channel of a sound without the silences that pauses put into it} */
    private static float[] joined(Pcm played) {
        var silences = HostedPauseTest.silences(played, HostedPauseTest.RUN);
        var all = played.planes()[0];
        var found = new float[all.length - silences.stream().mapToInt(one -> one[1]).sum()];
        var from = 0;
        var at = 0;
        for (var silence : silences) {
            System.arraycopy(all, from, found, at, silence[0] - from);
            at += silence[0] - from;
            from = silence[0] + silence[1];
        }
        System.arraycopy(all, from, found, at, all.length - from);
        return found;
    }
}
