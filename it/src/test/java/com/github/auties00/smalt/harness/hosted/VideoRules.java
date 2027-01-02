package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.harness.ways.Contents;
import com.github.auties00.smalt.harness.ways.WaysTest;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.metadata.TagWriteOptions;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Ways;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import com.github.auties00.smalt.video.VideoDecoderOptions;
import com.github.auties00.smalt.video.VideoReader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** What holds for every hosted video, whatever its codec. */
final class VideoRules {
    /** The pictures read by every way to open a file, which cannot change a decoder: all packets are compared as well. */
    private static final int SOME = 25;

    /** The coarsest clock of the containers written here, that of Matroska, rounded twice. */
    private static final double TICK = 1001;

    /**
     * The streams in which no reader can start at every key picture, proven by decoding them from there on: the first changes a
     * parameter set between two key pictures, and comes out right only behind all sets that came before; the others are {@code avc3} and have
     * their sets in the first sample alone, which ISO/IEC 14496-15 does not allow.
     */
    private static final Pattern UNSEEKABLE = Pattern.compile("video:(hevc/rext-GENERAL_(8|12)b_444_RExt_Sony_2|file/mpegff-lhevc_avc3_lh[ev]1\\.mp4"
            // ffmpeg marks pictures of these as starts, at which dav1d cannot begin either
            + "|argon/profile0_core/test1209_5887_3232|argon/profile2_core/test15399_5160)");

    private static final VideoDecoderOptions DEEP = VideoDecoderOptions.builder().highBitDepth(true).build();

    /** The containers in which a packet is the one of another to the bit. */
    private static final Set<OutputContainer> WHOLE = EnumSet.of(OutputContainer.MP4, OutputContainer.MOV, OutputContainer
            .FRAGMENTED_MP4, OutputContainer.MATROSKA, OutputContainer.WEBM);

    private VideoRules() {
        throw new AssertionError();
    }

    /** Shows a file from its start, or states that it is refused. */
    static Film show(CaseRun run, Path file, String rule) throws Exception {
        try (var reader = VideoReader.open(MediaSource.of(file), DEEP)) {
            return Film.of(reader);
        } catch (MediaException refused) {
            // both only of a hosted file, and never of a copy
            Skip.when(rule.equals("opens") && FileSet.cut(refused), "input:cut", "the file ends before what it holds, and Smalt says so");
            Skip.when(rule.equals("opens") && refused instanceof MediaException.LimitExceeded, "input:limit", "the pictures are larger than the default limits of Smalt allow");
            run.expect(rule, false, "the file is refused: " + refused);
            return null;
        }
    }

    /** A file and its pictures. */
    record Contained(Path file, Film film) {
    }

    /**
     * Puts a stream without a container into Matroska, and into MP4 where the tool gives its pictures times out of order, as
     * mkvmerge does for some streams of single fields; returns nothing for a stream that Smalt refuses.
     */
    static Optional<Contained> contained(CaseRun run, Path stream, Path directory) throws Exception {
        var file = contain(run, stream, directory);
        Film film;
        try (var reader = VideoReader.open(MediaSource.of(file), DEEP)) {
            film = Film.of(reader);
        } catch (MediaException refused) {
            // mkvmerge may leave a file without a track of a stream that it does not know
            film = null;
        }
        if (file.toString().endsWith(".mkv") && (film == null || !film.ascends())) {
            try {
                file = movie(run, stream, directory);
            } catch (IllegalStateException refused) {
                Skip.unless(film != null, "input:no-container", "neither mkvmerge nor MP4Box puts the stream into a file");
            }
            film = show(run, file, "opens");
            if (film != null && !film.ascends()) {
                // the edit of a movie hides the pictures to which MP4Box gave a time before it: then each packet gets the next time
                var stamped = stamped(run, stream, directory);
                var all = stamped.isEmpty() ? null : show(run, stamped.get(), "opens");
                if (all != null && all.pictures().size() > film.pictures().size()) {
                    file = stamped.get();
                    film = all;
                }
            }
        }
        if (film != null && file.toString().endsWith("stream.mkv")) {
            // mkvmerge drops the pictures in front of the first one whose parameter sets it has understood
            var stamped = stamped(run, stream, directory);
            if (stamped.isPresent() && packets(run, stamped.get()).size() > packets(run, file).size()) {
                var all = show(run, stamped.get(), "opens");
                if (all != null && all.pictures().size() > film.pictures().size()) {
                    run.measure("mkvmerge.lost", all.pictures().size() - film.pictures().size());
                    file = stamped.get();
                    film = all;
                }
            }
        }
        if (film != null && file.toString().endsWith("stream.mp4") && packets(run, file).size() > film.pictures().size()) {
            // MP4Box cuts the pictures of some streams into several samples, 120 into 300 in PPH444I3_2008
            var stamped = stamped(run, stream, directory);
            var all = stamped.isEmpty() || packets(run, stamped.get()).size() != film.pictures().size() ? null : show(run, stamped.get(), "opens");
            if (all != null && all.pictures().size() == film.pictures().size()) {
                run.measure("MP4Box.cut", packets(run, file).size());
                file = stamped.get();
                film = all;
            }
        }
        if (film != null) {
            run.measure("pictures", film.pictures().size());
            run.measure("ascends", film.ascends());
        }
        return film == null ? Optional.empty() : Optional.of(new Contained(file, film));
    }

    private static Optional<Path> stamped(CaseRun run, Path stream, Path directory) throws Exception {
        var matroska = directory.resolve("stamped.mkv");
        var result = Oracle.execute(Oracle.Tool.FFMPEG, java.time.Duration.ofMinutes(5), null, List.of("-v", "error", "-i", stream.toString(),
                "-map", "0:v:0", "-c", "copy", "-bsf:v", "setts=pts=N*40:dts=N*40:time_base=1/1000", matroska.toString()));
        // of color planes coded apart it writes an empty file and is content, and of others one that nobody can open
        if (result.exitCode() != 0 || Files.size(matroska) == 0) {
            return Optional.empty();
        }
        try {
            packets(run, matroska);
            return Optional.of(matroska);
        } catch (IllegalStateException unread) {
            return Optional.empty();
        }
    }

    private static Path movie(CaseRun run, Path stream, Path directory) throws Exception {
        if (stream.toString().endsWith(".ivf")) {
            // it has times of its own, and MP4Box calls pictures of VP8 clean starts that are none
            var bytes = Files.readAllBytes(stream);
            if (new String(bytes, 8, 4, StandardCharsets.ISO_8859_1).equals("I420")) {
                // four streams of libvpx name their pictures here, and not their codec
                System.arraycopy("VP80".getBytes(StandardCharsets.ISO_8859_1), 0, bytes, 8, 4);
                stream = Files.write(directory.resolve("named.ivf"), bytes);
            }
            var copy = directory.resolve("copied.mkv");
            var result = Oracle.execute(Oracle.Tool.FFMPEG, java.time.Duration.ofMinutes(5), null, List.of("-v", "error", "-i", stream.toString(),
                    "-map", "0:v:0", "-c", "copy", copy.toString()));
            if (result.exitCode() == 0) {
                run.measure("contained-by", "ffmpeg");
                return copy;
            }
        }
        run.measure("contained-by", "MP4Box");
        var movie = directory.resolve("stream.mp4");
        run.ask(Oracle.Tool.MP4BOX, "-add", stream.toString(), "-new", movie.toString());
        return movie;
    }

    /**
     * Puts a stream without a container into Matroska with a tool of others, or else into MP4.
     *
     * @param run the run
     * @param stream the stream
     * @param directory where the file is put
     * @return the file
     */
    static Path contain(CaseRun run, Path stream, Path directory) throws Exception {
        var matroska = directory.resolve("stream.mkv");
        try {
            run.ask(Oracle.Tool.MKVMERGE, "-q", "--disable-track-statistics-tags", "-o", matroska.toString(), stream.toString());
            return matroska;
        } catch (IllegalStateException refused) {
            // it ends with 1 after a warning, and the file is whole
            if (Files.exists(matroska) && refused.getMessage().contains("exited with 1:") || refused.getMessage().contains(
                    "answered nothing") && Files.exists(matroska)) {
                return matroska;
            }
        }
        try {
            return movie(run, stream, directory);
        } catch (IllegalStateException refused) {
            var stamped = stamped(run, stream, directory);
            Skip.unless(stamped.isPresent(), "input:no-container", "no tool here puts the stream into a file");
            return stamped.orElseThrow();
        }
    }

    /**
     * States that ffmpeg shows the same pictures at the same distances, in their own format; returns whether it reads the
     * file at all.
     */
    static boolean judge(CaseRun run, Path file, Film film, boolean pictures) throws Exception {
        var arguments = new String[]{"-v", "error", "-noautorotate", "-apply_cropping", "codec", "-i", file.toString(), "-map", first(file),
                "-noautoscale", "-fps_mode", "passthrough", "-enc_time_base", "demux", "-f", "framemd5", "-"};
        byte[] answer;
        try {
            answer = run.judge(Oracle.Tool.FFMPEG, arguments);
        } catch (IllegalStateException | AssertionError refused) {
            run.measure("ffmpeg.refused", String.valueOf(refused.getMessage()).strip());
            return false;
        }
        var lines = new String(answer, StandardCharsets.UTF_8).lines().toList();
        var unit = lines.stream().filter(line -> line.startsWith("#tb 0:")).findFirst().orElseThrow().substring(6).strip()
                .split("/");
        var shown = lines.stream().filter(line -> !line.startsWith("#")).map(line -> line.split(",")).toList();
        if (shown.isEmpty()) {
            run.measure("ffmpeg.refused", "it shows no picture");
            return false;
        }
        var wrong = film.wrong(shown.stream().map(fields -> fields[5].strip()).toList());
        if (pictures && film.damaged() && broken(file)) {
            // both say that the stream is broken, and what either makes up for the lost parts is its own affair
            run.measure("damaged", wrong.orElse("the same pictures all the same"));
            run.measure("ffmpeg.count", film.pictures().size() + " pictures, ffmpeg " + shown.size());
            // but a picture that Smalt calls whole was decoded from whole ones, and then ffmpeg has it too
            var theirs = shown.stream().map(fields -> fields[5].strip()).collect(java.util.stream.Collectors.toSet());
            var whole = film.pictures().stream().filter(one -> !one.damaged()).toList();
            var unknown = whole.stream().filter(one -> !theirs.contains(one.plain())).toList();
            run.measure("ffmpeg.whole", whole.size());
            // it leaves pictures out until the next place that it takes for a clean one
            run.expect("ffmpeg.whole", unknown.size() <= Math.max(0, film.pictures().size() - shown.size()), unknown.size() + " of " + whole.size() + " pictures without damage are none of ffmpeg's, which leaves out " + (film.pictures().size() - shown.size()) + ", the first is "
                    + (unknown.isEmpty() ? "" : film.pictures().indexOf(unknown.getFirst())));
        } else if (pictures) {
            // two decoders of JPEG may round a sample otherwise
            var near = wrong.isPresent() && new String(run.judge(Oracle.Tool.FFPROBE, "-v", "error", "-select_streams", "v:0",
                    "-show_entries", "stream=codec_name", "-of", "csv=p=0", file.toString()), StandardCharsets.UTF_8).startsWith("mjpeg")
                    && rounded(run, file);
            run.expect("ffmpeg.pictures", wrong.isEmpty() || near, wrong.orElse(""));
        } else {
            // the reference of the set decides, and the report says where ffmpeg shows something else
            run.measure("ffmpeg.agrees", wrong.orElse("yes"));
            if (shown.size() != film.pictures().size()) {
                return true;
            }
        }
        for (var index = 0; film.ascends() && index < Math.min(shown.size(), film.pictures().size()); index++) {
            var expected = 1e6 * (Long.parseLong(shown.get(index)[2].strip()) - Long.parseLong(shown.getFirst()[2].strip()))
                    * Long.parseLong(unit[0]) / Long.parseLong(unit[1]);
            var late = film.pictures().get(index).micros() - film.pictures().getFirst().micros() - expected;
            if (Math.abs(late) > TICK) {
                run.expect("ffmpeg.times", false, "picture " + index + " comes " + late + " us late");
                return true;
            }
        }
        run.expect("ffmpeg.times", true, "");
        return true;
    }

    /** {@return whether every sample of every picture is that of ffmpeg or the one beside it} */
    private static boolean rounded(CaseRun run, Path file) throws Exception {
        var theirs = run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-noautorotate", "-apply_cropping", "codec", "-i", file.toString(), "-map", first(file),
                "-noautoscale", "-fps_mode", "passthrough", "-f", "rawvideo", "-");
        var at = 0;
        var sum = 0L;
        try (var reader = VideoReader.open(MediaSource.of(file))) {
            for (var frame = reader.read(); frame != null; frame = reader.read()) {
                for (var sample : Film.planes(frame.picture())) {
                    if (at == theirs.length || Math.abs((sample & 0xFF) - (theirs[at] & 0xFF)) > 1) {
                        return false;
                    }
                    sum += (sample & 0xFF) - (theirs[at++] & 0xFF);
                }
            }
        }
        run.measure("ffmpeg.rounding", sum / (double) at);
        return at == theirs.length && Math.abs(sum) <= 0.05 * at;
    }

    /** {@return whether ffmpeg complains of the video of a file} */
    private static boolean broken(Path file) throws Exception {
        return !Oracle.execute(Oracle.Tool.FFMPEG, java.time.Duration.ofMinutes(5), null, List.of("-v", "error", "-i", file.toString(),
                "-map", first(file), "-f", "null", "-")).stderr().isBlank();
    }

    /** States what has to hold for a file whose pictures were compared with a reference: the same ones on every way to them. */
    static void everywhere(CaseRun run, Path file, Film film, Set<OutputContainer> containers, Set<OutputContainer> some,
                           Path directory) throws Exception {
        // the tools guess the times of a stream without any, some of them out of order: then no time means a picture
        if (film.ascends() && !film.pictures().isEmpty()) {
            seeks(run, file, film);
        }
        var ways = Arrays.stream(Ways.Way.values()).filter(way -> way != Ways.Way.FILE).toList();
        ContainerFormat format;
        try (var reader = VideoReader.open(MediaSource.of(file), DEEP)) {
            format = reader.format();
        }
        // such a file says its length nowhere, or piece by piece
        var measured = Set.of(ContainerFormat.OGG, ContainerFormat.MPEG_TS).contains(format) || new String(Files.readAllBytes(file),
                StandardCharsets.ISO_8859_1).contains("moof");
        WaysTest.agree(run, file, measured, ways, source -> {
            var parts = Contents.video(source, SOME);
            if (measured) {
                // the rate of a fragmented file is counted from its fragments, which a source that only goes forward has not seen yet
                parts.computeIfPresent("format", (_, tracks) -> String.valueOf(tracks).replaceAll("frameRate=[^,]+", "frameRate"));
            }
            return parts;
        });
        WaysTest.agree(run, file, measured, ways, Contents::packets);
        // the pictures of a transport stream have start codes, and those of a file their lengths
        List<String> packets = null;
        if (format != ContainerFormat.MPEG_TS) {
            try {
                packets = packets(run, file);
            } catch (IllegalStateException unread) {
                run.measure("unread", "ffprobe lists no packet of the file");
            }
        }
        var name = file.getFileName().toString();
        for (var all : new boolean[]{false, true}) {
            var rule = all ? "strip-tags" : "strip-location";
            var target = directory.resolve(rule + name.substring(name.lastIndexOf('.')));
            Files.copy(file, target);
            if (!SoundRules.edited(run, rule, file, target, all)) {
                continue;
            }
            kept(run, rule, file, target, film, packets);
        }
        var refused = new ArrayList<String>();
        for (var container : OutputContainer.values()) {
            var rule = "copy-" + container.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
            var target = directory.resolve(rule + "." + container.extension());
            try (var sink = MediaSink.of(target)) {
                Transcoder.transcode(MediaSource.of(file), sink, TranscodeOptions.remux(container).toBuilder().noAudio()
                        .noSubtitles().build());
                sink.finish();
            } catch (MediaException | RuntimeException refusal) {
                refused.add(container + ": " + refusal);
                SoundRules.kind(run, rule, refusal);
                run.expect(rule + ".takes", !containers.contains(container), "refused: " + refusal);
                continue;
            }
            run.expect(rule + ".refuses", containers.contains(container) || some.contains(container),
                    "a container that has no form for the codec took it");
            kept(run, rule, file, target, film, WHOLE.contains(container) ? packets : null);
        }
        run.measure("refused", refused);
    }

    private static void seeks(CaseRun run, Path file, Film film) throws Exception {
        var pictures = film.pictures();
        try (var reader = VideoReader.open(MediaSource.of(file), DEEP)) {
            run.expect("seek.can", reader.isSeekable(), "the reader of a file cannot seek");
            if (!reader.isSeekable()) {
                return;
            }
            for (var place : new double[]{0.9, 0.4, 0}) {
                var index = (int) (pictures.size() * place);
                // at its start: what follows its end, which the file may put right behind, belongs to the next one
                var time = (long) Math.ceil(pictures.get(index).micros());
                var wrong = "";
                Film found = null;
                try {
                    reader.seek(time);
                    found = Film.of(reader);
                    wrong = found.wrong(pictures.subList(index, pictures.size()).stream().map(Film.Shown::plain).toList()).orElse("");
                } catch (MediaException refused) {
                    wrong = refused.toString();
                }
                var lost = !wrong.isEmpty() && lost(run, file, time, pictures.size() - index);
                if (lost && UNSEEKABLE.matcher(run.id()).matches()) {
                    run.measure("seek.lost", "ffmpeg shows other pictures from picture " + index + " on too: " + wrong);
                } else if (found == null) {
                    run.expect("seek.reads", false, "to picture " + index + ": " + wrong + (lost ? ", and ffmpeg shows others there too" : ""));
                } else {
                    same(run, "seek", found, film, index, "at picture " + index);
                }
            }
        }
    }

    /**
     * {@return whether ffmpeg, too, shows other pictures from a time on than it shows when it plays the file} The streams of some
     * suites change their parameter sets between key frames, and no reader that starts behind such a change can know them.
     */
    private static boolean lost(CaseRun run, Path file, long micros, int count) throws Exception {
        List<String> all;
        try {
            all = shown(run, file);
        } catch (IllegalStateException refused) {
            // no judge, and so no excuse
            return false;
        }
        var played = Oracle.execute(Oracle.Tool.FFMPEG, java.time.Duration.ofMinutes(5), null, List.of("-v", "error",
                "-noautorotate", "-apply_cropping", "codec", "-ss", micros + "us", "-i", file.toString(), "-map", first(file), "-noautoscale", "-fps_mode", "passthrough", "-f",
                "framemd5", "-"));
        var later = new String(played.stdout(), StandardCharsets.UTF_8).lines().filter(line -> !line.startsWith("#")).map(line -> line
                .substring(line.lastIndexOf(',') + 1).strip()).toList();
        return later.isEmpty() && !played.stderr().isBlank() || later.size() == count && all.size() >= count && !all.subList(all.size() - count, all.size()).equals(later);
    }

    /** {@return how ffmpeg selects the video that Smalt shows} A transport stream has several, and each tool lists them in its own order. */
    private static String first(Path file) throws Exception {
        try (var reader = VideoReader.open(MediaSource.of(file), DEEP)) {
            return reader.format() == ContainerFormat.MPEG_TS ? "0:v:i:" + reader.track().id() : "0:v:0";
        } catch (MediaException refused) {
            return "0:v:0";
        }
    }

    private static List<String> shown(CaseRun run, Path file) throws Exception {
        return new String(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-noautorotate", "-apply_cropping", "codec", "-i", file.toString(), "-map", first(file),
                "-noautoscale", "-fps_mode", "passthrough", "-f", "framemd5", "-"), StandardCharsets.UTF_8).lines().filter(line -> !line.startsWith(
                "#")).map(line -> line.substring(line.lastIndexOf(',') + 1).strip()).toList();
    }

    private static void kept(CaseRun run, String rule, Path source, Path target, Film film, List<String> packets) throws Exception {
        var shown = show(run, target, rule + ".opens");
        var held = shown != null && rule.equals("copy-mpeg-ts") ? Unhidden.without(run, rule, target, shown, film) : shown;
        if (packets != null) {
            var found = packets(run, target);
            var at = 0;
            while (at < Math.min(found.size(), packets.size()) && found.get(at).equals(packets.get(at))) {
                at++;
            }
            run.expect(rule + ".packets", found.equals(packets), "ffprobe finds " + found.size() + " packets of " + packets.size()
                    + ", the first other one is " + at);
        } else {
            // the packets have another form there, so ffmpeg has to show the pictures: Smalt alone would not see what only it reads
            try {
                // what it shows of the file itself, as it shows some of them otherwise than their set
                var expected = shown(run, source);
                if (expected.isEmpty()) {
                    // it reads the copy and not the file: then the copy is held to what Smalt shows
                    expected = film.pictures().stream().map(Film.Shown::plain).toList();
                }
                var found = shown(run, target);
                var same = found.equals(expected) || film.damaged()
                        // a hidden picture that others need shows there, in ffmpeg as in Smalt
                        || held != shown && found.equals(shown.pictures().stream().map(Film.Shown::plain).toList());
                if (!same) {
                    // some streams lose a picture in ffmpeg as soon as they have no list of their packets, whoever wrote them
                    var own = target.resolveSibling("own-" + target.getFileName());
                    Oracle.execute(Oracle.Tool.FFMPEG, java.time.Duration.ofMinutes(5), null, List.of("-v", "error", "-y", "-i", source
                            .toString(), "-map", first(source), "-c", "copy", own.toString()));
                    same = Files.exists(own) && found.size() < expected.size() && found.equals(shown(run, own));
                    run.measure(rule + ".own-copy", same ? "ffmpeg shows the same of its own copy" : "ffmpeg's own copy is another one");
                }
                run.expect(rule + ".ffmpeg", same, "ffmpeg shows " + found.size() + " pictures of "
                        + expected.size() + ", or others");
            } catch (IllegalStateException | AssertionError refused) {
                run.measure(rule + ".unread", String.valueOf(refused.getMessage()).strip());
            }
        }
        if (shown != null) {
            same(run, rule, held, film, 0, "the whole video");
        }
    }

    private static void same(CaseRun run, String rule, Film found, Film film, int from, String where) {
        var expected = film.pictures().subList(from, film.pictures().size());
        var wrong = found.wrong(expected.stream().map(Film.Shown::plain).toList());
        run.expect(rule + ".pictures", wrong.isEmpty(), where + ": " + wrong.orElse(""));
        for (var index = 0; film.ascends() && index < Math.min(expected.size(), found.pictures().size()); index++) {
            var late = found.pictures().get(index).micros() - found.pictures().getFirst().micros() - expected.get(index).micros()
                    + expected.getFirst().micros();
            if (Math.abs(late) > TICK) {
                run.expect(rule + ".times", false, where + ": picture " + index + " comes " + late + " us late");
                return;
            }
        }
        run.expect(rule + ".times", true, "");
    }

    /**
     * States for a stream that Smalt does not decode that its packets stay the same without tags and in every other container that takes it.
     *
     * @param kind how ffprobe selects the stream: {@code v:0} or {@code a:0}
     */
    static void packetsAlone(CaseRun run, Path file, String kind, Path directory) throws Exception {
        List<String> packets;
        try {
            packets = packets(run, file, kind);
        } catch (IllegalStateException | AssertionError refused) {
            packets = List.of();
        }
        Skip.when(packets.isEmpty(), "input:no-judge", "Smalt does not decode the codec, and ffprobe lists no packet of it");
        run.measure("packets", packets.size());
        var name = file.getFileName().toString();
        for (var all : new boolean[]{false, true}) {
            var rule = all ? "strip-tags" : "strip-location";
            var target = directory.resolve(rule + name.substring(name.lastIndexOf('.')));
            Files.copy(file, target);
            if (SoundRules.edited(run, rule, file, target, all)) {
                var found = packets(run, target, kind);
                run.expect(rule + ".packets", found.equals(packets), "ffprobe finds " + found.size() + " packets of " + packets.size() + ", or others");
            }
        }
        var refused = new ArrayList<String>();
        for (var container : WHOLE) {
            var rule = "copy-" + container.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
            var target = directory.resolve(rule + "." + container.extension());
            var options = TranscodeOptions.remux(container).toBuilder().noSubtitles();
            try (var sink = MediaSink.of(target)) {
                Transcoder.transcode(MediaSource.of(file), sink, (kind.startsWith("v") ? options.noAudio() : options.noVideo()).build());
                sink.finish();
            } catch (MediaException | RuntimeException refusal) {
                refused.add(container + ": " + refusal);
                SoundRules.kind(run, rule, refusal);
                continue;
            }
            try {
                var found = packets(run, target, kind);
                if (kind.startsWith("a") && !found.equals(packets)) {
                    bytes(run, rule, file, target);
                } else {
                    run.expect(rule + ".packets", found.equals(packets), "ffprobe finds " + found.size() + " packets of " + packets.size() + ", or others");
                }
            } catch (IllegalStateException unread) {
                run.measure(rule + ".unread", String.valueOf(unread.getMessage()).strip());
            }
        }
        run.measure("refused", refused);
    }

    /**
     * States that a copy holds the bytes of a sound. A recording of a broadcast begins and ends in the middle of a packet, and what there is of
     * those two is no packet: that much may stay behind, and nothing between them.
     */
    private static void bytes(CaseRun run, String rule, Path file, Path target) throws Exception {
        var source = raw(run, file);
        var copy = raw(run, target);
        var longest = new String(run.judge(Oracle.Tool.FFPROBE, "-v", "error", "-select_streams", "a:0", "-show_entries", "packet=size", "-of",
                "csv=p=0", file.toString()), StandardCharsets.UTF_8).lines().map(line -> line.replaceAll("\\D", "")).filter(line -> !line
                .isEmpty()).mapToInt(Integer::parseInt).max().orElse(0);
        var missing = source.length - copy.length;
        var front = 0;
        while (front <= Math.min(missing, longest) && java.util.Arrays.mismatch(source, front, Math.min(source.length, front + copy.length), copy, 0,
                copy.length) >= 0) {
            front++;
        }
        run.measure(rule + ".cut", missing);
        run.expect(rule + ".packets", file.toString().matches(".*\\.(ts|m2ts|mts)") && missing >= 0 && front <= missing && front < longest && missing - front
                < longest, "the copy holds " + copy.length + " of " + source.length + " bytes, and not all but the cut packets at the two ends");
    }

    private static byte[] raw(CaseRun run, Path file) throws Exception {
        return run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", file.toString(), "-map", "0:a:0", "-c", "copy", "-f", "data", "-");
    }

    static List<String> packets(CaseRun run, Path file) throws Exception {
        return packets(run, file, "v:0");
    }

    /** {@return the checksum of every packet of the video, as the container holds it, by ffprobe} */
    private static List<String> packets(CaseRun run, Path file, String kind) throws Exception {
        if (kind.startsWith("a")) {
            // what one packet of a sound holds differs between the containers, and the bytes of all of them do not
            return List.of(java.util.HexFormat.of().formatHex(Film.md5().digest(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", file.toString(),
                    "-map", "0:a:0", "-c", "copy", "-f", "data", "-"))));
        }
        return new String(run.judge(Oracle.Tool.FFPROBE, "-v", "error", "-fflags", "+nofillin+noparse", "-select_streams", kind,
                "-show_entries", "packet=data_hash", "-show_data_hash", "sha256", "-of", "csv=p=0", file.toString()),
                StandardCharsets.UTF_8).lines().filter(line -> !line.isBlank()).map(line -> line.replaceAll(",+$", "")).toList();
    }
}
