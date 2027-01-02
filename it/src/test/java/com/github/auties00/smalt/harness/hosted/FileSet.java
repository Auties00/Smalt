package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.harness.reader.Hosted;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.PlainSound;
import com.github.auties00.smalt.transcode.OutputContainer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** The hosted files that bring their sound in a container of their own, and have no set of waveforms. */
final class FileSet {
    private static final Pattern MEDIA = Pattern.compile("(?i).*\\.(mp4|mov|m4a|m4b|m4v|3gp|3g2|isma|ismv|iso3|uvu|uvvu|mkv|webm|mka|ts|m2ts"
            + "|ogg|opus|oga|ogv|spx|flac|mp3|wav|aiff|aif|aifc|aac|amr|caf|ac3|ec3|eac3|wma|wv|ape|mpc|tak|thd|dsf|dff|bit)|.*-"
            + "(no-extension|unsupported-extension\\.xx)");

    /** Names in the sets that hold sound or video files, and nothing else. */
    private static final Pattern PICTURES = Pattern.compile("(av1|vp\\d\\d?|dav1d|invalid|argon)-.*");

    /** The codecs that Smalt decodes, as ffprobe names them. */
    private static final Pattern DECODED = Pattern.compile("aac|opus|vorbis|flac|alac|mp3|amr_nb|amr_wb|ac3|eac3|pcm_[usf].*");

    /** The video codecs that Smalt decodes, as ffprobe names them. */
    private static final Pattern SHOWN = Pattern.compile("h264|hevc|vp8|vp9|av1|mjpeg|rawvideo");

    /** Files without a container, which Smalt leaves out. */
    private static final Pattern BARE = Pattern.compile(".*\\.(ac3|ec3|eac3)");

    /** The files whose sound is encrypted with a key that no set publishes beside them. */
    private static final Pattern LOCKED = Pattern.compile("mpegff-(a3-tone-protected|18_pssh.*|audio_c.*|video_c(bc1|bcs|enc|ens).*)\\.mp4|axinom-.*|mpegff-FX-VY-9436R\\.3_qhd\\.mp4|fate-mov-.*encrypted"
            + "\\.\\w+|.*sample-aes.*|chromium-.*(_enc|cenc|cbcs|cens|cbc1|encrypted|-av_enc).*");

    /** Files that their suites made invalid, for a reader to refuse. */
    private static final Pattern INVALID = Pattern.compile("flac-cellar-faulty-\\d+\\.flac|mozilla-invalid-.*\\.opus");

    /** The samples of a frame of MPEG-1 layer III. */
    private static final int BLOCK = 1152;

    /** The seconds of the longest sound that is played in every way. */
    private static final int LONG = 400;

    /** The pixels of all pictures of the largest video that is shown in every way: a minute of 1920x1080. */
    private static final double VOLUME = 4e9;

    /** {@return whether a file says that its samples lie in another file, which nobody hosts} */
    private static boolean elsewhere(MediaException refusal) {
        return refusal instanceof MediaException.Unsupported && String.valueOf(refusal.getMessage()).contains("is stored in another file");
    }

    /** Streams without a sound of their own, one that changes its rate, and one of a single frame that ffmpeg takes for G.729. */
    private static final Pattern OWN_WAY = Pattern.compile("xiph-opus-malformed-.*\\.opus|minimp3-l3-nonstandard-(he_44_48khz|sideinfo-size|vbrtag-(corrupted|only|oob-read|empty|noframes)|id3v2)"
            + "\\.bit");

    /** Streams whose waveform holds one or two channels as the frame has them, or lacks the frames that are damaged. */
    private static final Pattern MIXED = Pattern.compile("minimp3-l3-(he_mode|nonstandard-compl-sideinfo-\\w+)\\.bit");

    private FileSet() {
        throw new AssertionError();
    }

    static List<Case<String>> cases() throws IOException {
        // the streams with a waveform of their set are held to that
        var layers = layers().stream().map(one -> one.input() + ".bit").collect(java.util.stream.Collectors.toSet());
        return Conformance.vectors("").stream().filter(name -> MEDIA.matcher(name).matches() && !PICTURES.matcher(name).matches()
                && !layers.contains(name))
                // a segment is played behind its initialization segment, by the checks on streaming
                .map(name -> new Case<>("file", name, name)).toList();
    }

    static Object stream(Path file, String kind) throws IOException {
        var result = Oracle.execute(Oracle.Tool.FFPROBE, Duration.ofMinutes(5), null, List.of("-v", "error", "-of", "json",
                "-select_streams", kind, "-show_streams", file.toString()));
        var streams = Json.list(result.exitCode() == 0 ? Json.parse(new String(result.stdout(), StandardCharsets.UTF_8))
                : java.util.Map.of("streams", List.of()), "streams");
        return streams.isEmpty() ? null : streams.getFirst();
    }

    /**
     * States that every frame of a stream with one or two channels a frame is that of the waveform of its set. Smalt plays the two of a
     * frame as their mean where the stream begins with one. Where frames are damaged, the waveform leaves some out and ffmpeg
     * others: then a frame has to be that of one of them, at a place that only moves by whole blocks, and one may be neither.
     */
    private static void mixed(CaseRun run, Path file, String name, Pcm played) throws Exception {
        var waveform = java.nio.ByteBuffer.wrap(java.nio.file.Files.readAllBytes(Corpus.file(Hosted.recipe(name.replace(".bit", ".pcm"))))).order(
                java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        var bytes = java.nio.file.Files.readAllBytes(file);
        var rates = new int[]{0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320};
        var mean = new float[played.frames()];
        var frames = 0;
        for (var at = 0; at + 4 <= bytes.length && waveform.hasRemaining() && !name.contains("sideinfo"); frames++) {
            var channels = (bytes[at + 3] & 0xC0) == 0xC0 ? 1 : 2;
            for (var index = 0; index < BLOCK; index++) {
                var sum = 0;
                for (var channel = 0; channel < channels; channel++) {
                    sum += waveform.get();
                }
                mean[frames * BLOCK + index] = sum / 32768f / channels;
            }
            at += 144000 * rates[(bytes[at + 2] & 0xF0) >> 4] / new int[]{44100, 48000, 32000}[bytes[at + 2] >> 2 & 3] + (bytes[at + 2] >> 1 & 1);
        }
        var others = new ArrayList<float[]>();
        if (frames > 0) {
            run.expect("reference.length", frames * BLOCK == played.frames() && !waveform.hasRemaining(), played.frames() + " samples, the waveform has "
                    + frames * BLOCK);
            others.add(mean);
        } else {
            var cut = new float[waveform.remaining()];
            for (var index = 0; index < cut.length; index++) {
                cut[index] = waveform.get() / 32768f;
            }
            others.add(cut);
            var theirs = Oracle.execute(Oracle.Tool.FFMPEG, Duration.ofMinutes(5), null, List.of("-v", "error", "-i", file.toString(),
                    "-c:a", "pcm_f32le", "-f", "wav", "-"));
            others.add(Pcm.wav(theirs.stdout(), "the sound of ffmpeg").planes()[0]);
        }
        var wrong = new ArrayList<Integer>();
        for (var block = 0; block < played.frames() / BLOCK; block++) {
            var found = false;
            for (var other : others) {
                for (var shift = frames > 0 ? 0 : -8 * BLOCK; shift <= (frames > 0 ? 0 : 2 * BLOCK) && !found; shift += BLOCK / 2) {
                    found = near(played.planes()[0], block * BLOCK, other, block * BLOCK + shift);
                }
            }
            if (!found) {
                wrong.add(block);
            }
        }
        run.measure("reference.neither", wrong);
        run.expect("reference.samples", wrong.size() <= (frames > 0 ? 0 : 1), "frames that are those of no other decoder: " + wrong);
    }

    private static boolean near(float[] ours, int from, float[] theirs, int place) {
        if (place < 0 || place + BLOCK > theirs.length) {
            return false;
        }
        for (var index = 0; index < BLOCK; index++) {
            if (Math.abs(ours[from + index] - theirs[place + index]) > 2f / 32768) {
                return false;
            }
        }
        return true;
    }

    /** States that a file plays as ffmpeg plays it, or is refused for the right reason where nothing can be played. */
    static void judge(CaseRun run, String name) throws Exception {
        var file = Corpus.file(Hosted.recipe(name));
        var stream = stream(file, "a:0");
        var codec = stream == null ? "none" : String.valueOf(Json.at(stream, "codec_name"));
        run.measure("codec", codec);
        if (stream != null && number(stream, "duration") > LONG) {
            // a sound is held in memory as a whole, several times over
            var directory = java.nio.file.Files.createTempDirectory(com.github.auties00.smalt.testkit.Scratch.directory("hosted"), "long");
            try {
                judge(run, name, beginning(run, file, "0:a:0", LONG / 4.0, directory), stream, codec);
            } finally {
                try (var files = java.nio.file.Files.list(directory)) {
                    for (var part : files.toList()) {
                        java.nio.file.Files.delete(part);
                    }
                }
                java.nio.file.Files.delete(directory);
            }
            return;
        }
        judge(run, name, file, stream, codec);
    }

    /** What is left to compare of a stream that Smalt refuses: nothing where there is none, and its packets where it does not decode them. */
    private static void refused(CaseRun run, Path file, Object stream, MediaException refusal, String kind) throws Exception {
        Skip.when(stream == null, "input:no-stream", "the file has no such stream, and Smalt says so");
        if (refusal instanceof MediaException.Unsupported.MissingProvider) {
            var directory = java.nio.file.Files.createTempDirectory(com.github.auties00.smalt.testkit.Scratch.directory("hosted"), "packets");
            try {
                VideoRules.packetsAlone(run, file, kind, directory);
            } finally {
                try (var files = java.nio.file.Files.list(directory)) {
                    for (var part : files.toList()) {
                        java.nio.file.Files.delete(part);
                    }
                }
                java.nio.file.Files.delete(directory);
            }
        }
    }

    private static double number(Object stream, String field) {
        try {
            return Double.parseDouble(String.valueOf(Json.at(stream, field)));
        } catch (NumberFormatException unknown) {
            return 0;
        }
    }

    /** {@return the file, or its beginning where the video has too many pixels to be shown in every way} */
    static Path shortened(CaseRun run, Path file, Object stream, Path directory) throws Exception {
        if (stream == null) {
            return file;
        }
        // Matroska says neither how many pictures a stream has nor how long it is, and the file is as long as its longest stream
        var seconds = number(stream, "duration") > 0 ? number(stream, "duration") : number(Json.at(Json.parse(new String(Oracle.execute(Oracle.Tool
                .FFPROBE, Duration.ofMinutes(5), null, List.of("-v", "error", "-of", "json", "-show_format", file.toString())).stdout(), StandardCharsets
                .UTF_8)), "format"), "duration");
        var rate = String.valueOf(Json.at(stream, "avg_frame_rate")).split("/");
        var pictures = number(stream, "nb_frames") > 0 ? number(stream, "nb_frames") : rate.length == 2 && !rate[1].equals("0") ? seconds * Double.parseDouble(
                rate[0]) / Double.parseDouble(rate[1]) : 0;
        var volume = number(stream, "width") * number(stream, "height") * pictures;
        return volume > VOLUME ? beginning(run, file, "0:v:0", seconds * VOLUME / volume, directory) : file;
    }

    /** Lets ffmpeg take the beginning of a book or a film, packet by packet, into a file of the same kind. */
    private static Path beginning(CaseRun run, Path file, String stream, double seconds, Path directory) throws Exception {
        var name = file.getFileName().toString();
        var part = directory.resolve("beginning" + name.substring(name.lastIndexOf('.')));
        var result = Oracle.execute(Oracle.Tool.FFMPEG, Duration.ofMinutes(5), null, List.of("-v", "error", "-i", file.toString(), "-map",
                stream, "-c", "copy", "-t", String.valueOf(seconds), part.toString()));
        Skip.unless(result.exitCode() == 0 && java.nio.file.Files.exists(part), "input:too-long", "ffmpeg cannot take the beginning of the file, "
                + "which is too long to be played in every way");
        run.measure("beginning", seconds + " s of it");
        return part;
    }

    private static void judge(CaseRun run, String name, Path file, Object stream, String codec) throws Exception {
        Pcm played;
        ContainerFormat container;
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            container = reader.format();
            played = Pcm.of(reader);
        } catch (MediaException refusal) {
            run.measure("refusal", refusal.toString());
            var reason = LOCKED.matcher(name).matches() ? refusal instanceof MediaException.MissingKey || refusal instanceof
                    MediaException.Unsupported : INVALID.matcher(name).matches() || Hosted.invalid(name) || Hosted.damaged(name)
                    || BARE.matcher(name).matches() || stream == null || !DECODED.matcher(codec).matches();
            reason |= cut(refusal) || elsewhere(refusal);
            if (!reason) {
                try {
                    Outside.ffmpeg(run, file);
                } catch (IllegalStateException | AssertionError other) {
                    // ffprobe names a stream that ffmpeg cannot play either
                    run.measure("ffmpeg.refused", String.valueOf(other.getMessage()).strip());
                    reason = true;
                }
            }
            run.expect("opens", reason, "the file is refused, ffmpeg plays its " + codec + ": " + refusal);
            refused(run, file, stream, refusal, "a:0");
            return;
        }
        run.expect("refuses", !LOCKED.matcher(name).matches() && !INVALID.matcher(name).matches() && !Hosted.invalid(name),
                "the file is encrypted or invalid, and plays");
        if (OWN_WAY.matcher(name).matches()) {
            Skip.now("input:no-judge", "a stream that is malformed on purpose, a tag without sound, one that changes its rate, or one frame that ffmpeg takes for another codec");
        }
        if (MIXED.matcher(name).matches()) {
            mixed(run, file, name, played);
            SoundRules.everywhere(run, file, played, Set.of(), EnumSet.allOf(OutputContainer.class), false);
            return;
        }
        Skip.unless(stream != null, "input:no-judge", "the file plays, and ffprobe finds no sound in it");
        if (stream == null) {
            return;
        }
        var sound = new PlainSound(played.rate(), played.channels());
        for (var frame = 0; frame < played.frames(); frame++) {
            for (var plane : played.planes()) {
                sound.add(plane[frame]);
            }
        }
        if (String.valueOf(Json.at(stream, "profile")).equals("xHE-AAC")) {
            // ffmpeg leaves out the first packet of such a stream, which primes the decoder and is to be played where no edit cuts it
            var theirs = Xaac.decode(run, file, 24);
            var stated = PlainSound.stated(file, "mp4/usac", played.rate());
            run.expect("length", stated < 0 || stated == played.frames(), played.frames() + " samples, the file states " + stated);
            for (var channel = 0; channel < played.channels(); channel++) {
                var wrong = theirs.frames() < played.frames() ? java.util.Optional.of("it has only " + theirs.frames() + " samples") : new Closeness
                        .Steps(14).wrong(Arrays.copyOf(theirs.planes()[channel], played.frames()), played.planes()[channel], 0);
                run.expect("libxaac.samples", wrong.isEmpty(), "channel " + channel + ": " + wrong.orElse(""));
            }
            SoundRules.everywhere(run, file, played, Set.of(), EnumSet.allOf(OutputContainer.class), false);
            return;
        }
        // ffmpeg calls all AAC one codec, and the kit knows where it reads USAC otherwise
        var format = String.valueOf(Json.at(stream, "profile")).equals("xHE-AAC") ? "usac" : codec;
        var note = Pattern.compile("iTunSMPB.{4,80}? 0{8} [0-9A-Fa-f]{8} [0-9A-Fa-f]{8} ([0-9A-Fa-f]{16})", Pattern.DOTALL).matcher(new String(
                java.nio.file.Files.readAllBytes(file), StandardCharsets.ISO_8859_1));
        if (container == ContainerFormat.MP4 && note.find()) {
            // iTunes states the samples of the sound here, which ffmpeg does not read
            run.expect("gapless", played.frames() == Long.parseLong(note.group(1), 16), played.frames() + " samples, iTunes noted "
                    + Long.parseLong(note.group(1), 16));
            var theirs = Outside.ffmpeg(run, file);
            // it reads the samples before the sound in the same note, and only those behind it stay
            for (var channel = 0; channel < played.channels(); channel++) {
                var wrong = new Closeness.Steps(15).wrong(Arrays.copyOf(theirs.planes()[channel], played.frames()), played.planes()[
                        channel], 0);
                run.expect("gapless.samples", wrong.isEmpty(), "channel " + channel + ": " + wrong.orElse(""));
            }
            SoundRules.everywhere(run, file, played, Set.of(), EnumSet.allOf(OutputContainer.class), true);
            return;
        }
        try {
            sound.judge(run, file, switch (container) {
                case MPEG_AUDIO -> "mp3";
                case MPEG_TS -> "mpegts";
                case ADTS, FLAC, AMR, AIFF, CAF, WAV, MP4, OGG, MATROSKA -> container.name().toLowerCase(java.util.Locale.ROOT);
                default -> throw new IllegalStateException("a sound in " + container);
            } + "/" + format);
        } catch (IllegalStateException refused) {
            // ffprobe names a stream that ffmpeg does not play
            run.measure("ffmpeg.refused", String.valueOf(refused.getMessage()).strip());
            Skip.now("input:no-judge", "ffmpeg does not play the sound");
        }
        SoundRules.everywhere(run, file, played, Set.of(), EnumSet.allOf(OutputContainer.class),
                // the noise of some AAC bands and the dither of AC-3 begin anew where a reader goes on, as its documentation says
                List.of("aac", "ac3", "eac3").contains(codec));
    }

    /** {@return whether a refusal says that the file ends before what it holds, which some of these were cut to do} */
    static boolean cut(MediaException refusal) {
        return refusal instanceof MediaException.Malformed && String.valueOf(refusal.getMessage()).contains("past the end of the");
    }

    /** States that the video of a file is the one that ffmpeg shows, or is refused for the right reason. */
    static void video(CaseRun run, String name, Path directory, Set<OutputContainer> containers) throws Exception {
        var file = Corpus.file(Hosted.recipe(name));
        // a cover is a picture beside the sound, and no video
        var stream = stream(file, "V:0");
        var codec = stream == null ? "none" : String.valueOf(Json.at(stream, "codec_name"));
        if (!LOCKED.matcher(name).matches()) {
            var part = shortened(run, file, stream, directory);
            if (!part.equals(file)) {
                // once from its start to its end, and then only its beginning in every way
                var whole = VideoRules.show(run, file, "opens");
                if (whole != null) {
                    run.measure("whole", whole.pictures().size());
                    run.expect("whole.judged", VideoRules.judge(run, file, whole, true), "ffmpeg does not show the film");
                }
                file = part;
            }
        }
        run.measure("codec", codec);
        Film film;
        try (var reader = com.github.auties00.smalt.video.VideoReader.open(MediaSource.of(file),
                com.github.auties00.smalt.video.VideoDecoderOptions.builder().highBitDepth(true).build())) {
            film = Film.of(reader);
        } catch (MediaException refusal) {
            run.measure("refusal", refusal.toString());
            run.expect("opens", LOCKED.matcher(name).matches() || Hosted.invalid(name) || Hosted.damaged(name) || stream == null
                    // a stream that is announced and has no packet that says its size
                    || "0".equals(String.valueOf(Json.at(stream, "width"))) || !SHOWN.matcher(codec).matches() || cut(refusal) || elsewhere(refusal), "the video is refused, ffprobe finds " + codec + ": " + refusal);
            refused(run, file, stream, refusal, "v:0");
            return;
        }
        run.measure("pictures", film.pictures().size());
        if (film.pictures().isEmpty()) {
            // a file of descriptions alone, or a segment without its pictures
            throw Skip.now("input:no-judge", "the file has no picture");
        }
        var judged = stream != null && VideoRules.judge(run, file, film, true);
        if (stream != null) {
            VideoRules.everywhere(run, file, film, Set.of(), containers, directory);
        }
        Skip.unless(judged, "input:no-judge", "the file shows " + film.pictures().size() + " pictures, and ffmpeg does not read it");
    }

    /** Names what is left of a sound after frames that a decoder cannot know, which the layer III of MPEG makes silent. */
    static void layerThree(CaseRun run, String name) throws Exception {
        var file = Conformance.vector(name + ".bit");
        var played = SoundRules.play(run, file, "opens");
        if (played != null) {
            var data = java.nio.ByteBuffer.wrap(java.nio.file.Files.readAllBytes(Conformance.vector(name + ".pcm"))).order(
                    java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer();
            var reference = new float[played.channels()][data.remaining() / played.channels()];
            for (var frame = 0; frame < reference[0].length; frame++) {
                for (var plane : reference) {
                    plane[frame] = data.get() / 32768f;
                }
            }
            var extra = played.frames() - reference[0].length;
            run.measure("reference.longer", extra);
            // the reference is rounded to 16 bits, which takes the whole mean error that the standard allows
            var rounded = Arrays.stream(played.planes()).map(plane -> {
                var samples = new float[plane.length];
                for (var index = 0; index < samples.length; index++) {
                    samples[index] = Math.clamp(Math.round(plane[index] * 32768.0), -32768, 32767) / 32768f;
                }
                return samples;
            }).toArray(float[][]::new);
            // the reference decoder leaves out the frames before its bit reservoir is filled, and a last one that is cut
            var place = -1;
            var said = new ArrayList<String>();
            for (var from = 0; from <= 2304 && place < 0; from += 1152) {
                var start = from;
                var wrong = java.util.stream.IntStream.range(0, reference.length).mapToObj(channel -> new Closeness.Steps(16)
                        .wrong(reference[channel], rounded[channel], start)).flatMap(java.util.Optional::stream).findFirst();
                if (wrong.isEmpty()) {
                    place = from;
                } else {
                    said.add("from " + from + ": " + wrong.get());
                }
            }
            run.measure("reference.place", place);
            run.expect("reference.samples", place >= 0, "not the sound of the reference: " + said);
            if (place > 0) {
                var silent = place;
                run.expect("reference.silent", Arrays.stream(played.planes()).allMatch(plane -> {
                    for (var index = 0; index < silent; index++) {
                        if (plane[index] != 0) {
                            return false;
                        }
                    }
                    return true;
                }), "the frames that the reference leaves out are not silent");
            }
            SoundRules.everywhere(run, file, played, EnumSet.of(OutputContainer.MP4, OutputContainer.MOV, OutputContainer.M4A,
                    OutputContainer.FRAGMENTED_MP4, OutputContainer.MATROSKA), EnumSet.allOf(OutputContainer.class),
                    false);
        }
    }

    static List<Case<String>> layers() throws IOException {
        // one that changes between one and two channels, those that it reads until their damage, and one that changes its rate
        return Conformance.vectors("minimp3-").stream().filter(name -> name.endsWith(".pcm")).map(name -> name.substring(0,
                name.length() - 4)).filter(name -> !name.matches("minimp3-(l1-.*|ILL2_(center2|tca21)|.*(sideinfo|44_48|oob|ofs|he_mode).*)"))
                .map(name -> new Case<>("minimp3", name.substring(8), name)).toList();
    }
}
