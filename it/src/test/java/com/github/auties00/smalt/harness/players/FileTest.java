package com.github.auties00.smalt.harness.players;

import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import com.github.auties00.smalt.io.MediaSink;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/** Single files Smalt writes play in Chrome by themselves as the files ffmpeg writes with the same packets do. */
@Tag("harness")
@Tag("harness-players")
@DisplayName("Players: single files")
class FileTest {
    private static final double RATE = 4;
    private static final int LIMIT = 60;

    /**
     * A file.
     *
     * @param container the container Smalt writes
     * @param extension the extension it is served under
     * @param input the packets, in a file ffmpeg wrote in the same container
     * @param pictures whether it holds pictures
     */
    private record Single(OutputContainer container, String extension, Recipe input, boolean pictures) {
    }

    private static String[] video(String codec, String... sound) {
        var video = switch (codec) {
            case "h264" -> new String[]{"-c:v", "libx264", "-preset", "veryfast", "-bf", "2"};
            case "vp8" -> new String[]{"-c:v", "libvpx", "-deadline", "realtime", "-cpu-used", "8", "-b:v", "300k"};
            case "vp9" -> new String[]{"-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8", "-b:v", "300k"};
            case "av1" -> new String[]{"-c:v", "libaom-av1", "-usage", "realtime", "-cpu-used", "8", "-crf",
                    "20", "-b:v", "0"};
            default -> throw new IllegalArgumentException(codec);
        };
        return Shows.join(video, new String[]{"-g", "50", "-keyint_min", "50"}, sound);
    }

    private static Case<Single> both(OutputContainer container, String extension, String codecs, String... options) {
        return new Case<>(extension, container.name().toLowerCase(Locale.ROOT) + "-" + codecs, new Single(
                container, extension, Content.both(extension, Content.SECONDS, options), true));
    }

    private static Case<Single> sound(OutputContainer container, String extension, String codec, String... options) {
        return new Case<>(extension, container.name().toLowerCase(Locale.ROOT) + "-" + codec, new Single(
                container, extension, Content.sound(extension, "en", Content.SECONDS, options), false));
    }

    private static List<Case<Single>> cases() {
        return List.of(
                both(OutputContainer.MP4, "mp4", "h264-aac", video("h264", "-c:a", "aac", "-b:a", "128k")),
                both(OutputContainer.FRAGMENTED_MP4, "mp4", "h264-aac", video("h264", "-c:a", "aac", "-b:a", "128k")),
                both(OutputContainer.MP4, "mp4", "vp9-opus", video("vp9", "-c:a", "libopus", "-b:a", "96k")),
                both(OutputContainer.MP4, "mp4", "av1-opus", video("av1", "-c:a", "libopus", "-b:a", "96k")),
                both(OutputContainer.MP4, "mp4", "h264-flac16", video("h264", "-c:a", "flac", "-sample_fmt", "s16")),
                both(OutputContainer.MP4, "mp4", "h264-flac24", video("h264", "-c:a", "flac", "-sample_fmt", "s32")),
                both(OutputContainer.WEBM, "webm", "vp8-vorbis", video("vp8", "-c:a", "libvorbis", "-b:a", "96k")),
                both(OutputContainer.WEBM, "webm", "vp9-opus", video("vp9", "-c:a", "libopus", "-b:a", "96k")),
                both(OutputContainer.WEBM, "webm", "av1-opus", video("av1", "-c:a", "libopus", "-b:a", "96k")),
                sound(OutputContainer.M4A, "m4a", "aac", "-c:a", "aac", "-b:a", "128k"),
                sound(OutputContainer.OGG, "opus", "opus", "-c:a", "libopus", "-b:a", "96k"),
                sound(OutputContainer.OGG, "ogg", "vorbis", "-c:a", "libvorbis", "-b:a", "96k"),
                sound(OutputContainer.OGG_FLAC, "oga", "flac", "-c:a", "flac"),
                sound(OutputContainer.FLAC, "flac", "flac", "-c:a", "flac"),
                sound(OutputContainer.MP3, "mp3", "mp3", "-c:a", "libmp3lame", "-b:a", "128k"),
                sound(OutputContainer.ADTS, "aac", "aac", "-c:a", "aac", "-b:a", "128k"),
                sound(OutputContainer.WAV, "wav", "pcm", "-c:a", "pcm_s16le"));
    }

    @TestFactory
    @DisplayName("a file plays to its end, and seeks land where they should")
    Stream<DynamicTest> files() throws Exception {
        return Check.of(FileTest.class).cases("file", cases(), (single, run) -> {
            var input = Corpus.file(single.input());
            var sink = MediaSink.memory();
            try (var source = MediaSource.of(input)) {
                Transcoder.transcode(source, sink, TranscodeOptions.remux(single.container()));
            }
            var written = sink.toByteArray();
            var reference = Files.readAllBytes(input);
            Rules.settle(run, () -> play(run, single, written), () -> play(run, single, reference));
        });
    }

    private static Rules play(CaseRun run, Single single, byte[] file) throws Exception {
        var body = Published.Body.of(file);
        var rules = new Rules();
        var site = Player.origin().mount((name, query) -> body);
        try (var session = Player.NATIVE.load(run, Map.of("url", site.address() + "file." + single.extension(), "sound",
                true))) {
            var state = session.state();
            rules.state("loads", session.loaded(), "never ready to play: " + Json.write(state), Rules.failure(state));
            if (session.loaded()) {
                var played = session.play(RATE, LIMIT);
                rules.wholePlay(played, Content.SECONDS, single.pictures());
                rules.heard(played, Content.SECONDS, "en");
                for (var time : new double[]{Content.SECONDS - 2.6, 3.3, 0.3, 7.3}) {
                    rules.seek(session.seek(time, single.pictures()), time, single.pictures(), "en");
                }
                var late = session.lateness("en");
                run.measure("late", late);
                // Chrome lands 156 to 218 ms off in FLAC in Ogg, in ffmpeg's file as well, and not alike each time
                if (!single.extension().equals("oga")) {
                    rules.sync(late, Player.delay(run));
                }
            }
        }
        return rules;
    }
}
