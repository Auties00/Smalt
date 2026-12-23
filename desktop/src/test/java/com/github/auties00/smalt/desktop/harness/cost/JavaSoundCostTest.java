package com.github.auties00.smalt.desktop.harness.cost;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.desktop.sound.SmaltAudioFileReader;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.ChildJvm;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.PacketTable;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.testkit.harness.Samples;
import com.github.auties00.smalt.testkit.io.FixtureServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.BufferedInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What describing and starting to play a large file takes through Java Sound: the bytes a server sends for a URL, and
 * the heap for a stream, with the index before the media and after it.
 */
@Tag("harness")
@Tag("harness-cost")
@DisplayName("Cost: Java Sound URLs and streams")
class JavaSoundCostTest {
    /** The decoded bytes read to start playing: a second of 16-bit stereo. */
    private static final int STARTED = 44_100 * 4;

    /**
     * What a server may have sent on a connection the client has left, which differs from run to run: the send buffer and
     * the receive window, which the system grows to some megabytes on a fast connection. The file is much larger.
     */
    private static final long IN_FLIGHT = 8L << 20;

    /** The bytes read around the index and the media: a window at the head and at the tail of the file. */
    private static final long WINDOWS = 2L << 20;

    /**
     * The heap of the child JVM: 16 MiB, the memory a source over a stream keeps before it spills to a file
     * ({@code StreamSourceOptions.DEFAULT_MEMORY_BUDGET}), as much for the arrays it moves them through, and 16 MiB for
     * the JDK, the index and the decoder.
     */
    private static final int HEAP_MEGABYTES = 48;

    /** Tens of megabytes of ALAC, whose index lies after the media unless ffmpeg moves it. */
    private static List<Case<Recipe>> files() {
        var last = Recipe.ffmpeg("m4a", "-f", "lavfi", "-i", "anoisesrc=r=44100:a=0.5:seed=3:d=" + 3 * Samples.LONG / 2,
                "-ac",
                "2", "-c:a", "alac", "-sample_fmt", "s16p");
        return List.of(new Case<>("mp4/alac", "index-last", last), new Case<>("mp4/alac", "index-first",
                last.then("m4a", "-c", "copy", "-movflags", "faststart")));
    }

    @TestFactory
    @DisplayName("a URL whose server honors ranges is described and started without downloading the media")
    Stream<DynamicTest> urls() throws Exception {
        return Check.of(JavaSoundCostTest.class).cases("sound-url", files(), JavaSoundCostTest::url);
    }

    @TestFactory
    @DisplayName("a stream is played from in a heap smaller than the file")
    Stream<DynamicTest> streams() throws Exception {
        return Check.of(JavaSoundCostTest.class).cases("sound-stream", files(), JavaSoundCostTest::stream);
    }

    private static void url(Recipe recipe, CaseRun run) throws Exception {
        var file = Corpus.file(recipe);
        var table = PacketTable.of(run, file);
        run.measure("file", table.fileSize());
        try (var server = new FixtureServer()) {
            server.put("/file.m4a", Files.readAllBytes(file)).etag = "\"1\"";
            var url = server.uri("/file.m4a").toURL();
            // what the same library needs when it is given the address itself
            download(run, server, table, "core", () -> {
                try (var source = MediaSource.of(URI.create(url.toString())); var reader = AudioReader.open(source)) {
                    assertTrue(reader.read().frames() > 0);
                }
            });
            // Smalt's reader alone: AudioSystem asks the readers of the JDK first, each over a connection of its own
            var reader = new SmaltAudioFileReader();
            download(run, server, table, "describe", () -> assertEquals(44_100, reader.getAudioFileFormat(url)
                    .getFormat().getSampleRate()));
            download(run, server, table, "start", () -> {
                try (var encoded = reader.getAudioInputStream(url)) {
                    start(encoded);
                }
            });
        }
    }

    private static void download(CaseRun run, FixtureServer server, PacketTable table, String name,
                                 Throwing.Runnable operation) throws Exception {
        server.reset();
        operation.run();
        run.measure(name + ".requests", server.requests());
        // the sample table of ALAC takes at most 20 bytes a packet: a size, a time run and a chunk offset
        var index = Math.min(table.overhead(), 20L * table.packets().size());
        run.atMost(name, server.bodyBytes(), index + table.mostBytes(2) + WINDOWS
                + server.requests() * IN_FLIGHT, "the index, two seconds of media, the windows read around them and"
                + " what is in flight on each connection");
    }

    private static void start(AudioInputStream encoded) throws Exception {
        try (var pcm = AudioSystem.getAudioInputStream(AudioFormat.Encoding.PCM_SIGNED, encoded)) {
            assertEquals(STARTED, pcm.readNBytes(STARTED).length);
        }
    }

    private static void stream(Recipe recipe, CaseRun run) throws Exception {
        var file = Corpus.file(recipe);
        run.measure("file", PacketTable.of(run, file).fileSize());
        run.expect("input", Files.size(file) > HEAP_MEGABYTES << 20, "the file fits the heap");
        // the JVM starts and plays the file from the disk in this heap, so a failure below is the stream's
        run.expect("control", child("file", file).equals("started"), "the file does not play in this heap");
        var output = child("stream", file);
        run.expect("heap", output.equals("started"), "in a heap of " + HEAP_MEGABYTES + " MB: " + output);
    }

    private static String child(String kind, Path file) throws Exception {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx" + HEAP_MEGABYTES + "m", "--add-modules", "jdk.incubator.vector"));
        command.addAll(ChildJvm.cpuArgs());
        command.addAll(List.of("-cp", System.getProperty("java.class.path"), Player.class.getName(), kind,
                file.toString()));
        var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            if (!process.waitFor(5, TimeUnit.MINUTES) || process.exitValue() != 0 || output.isEmpty()) {
                throw new IllegalStateException("the child JVM ended without a verdict: " + output);
            }
            return output;
        } finally {
            process.destroyForcibly();
        }
    }

    /** Plays a second of a file in a JVM of its own, and prints whether its heap sufficed. */
    static final class Player {
        public static void main(String[] arguments) throws Exception {
            var file = Path.of(arguments[1]);
            try {
                if (arguments[0].equals("file")) {
                    try (var encoded = AudioSystem.getAudioInputStream(file.toFile())) {
                        start(encoded);
                    }
                } else {
                    try (var encoded = AudioSystem.getAudioInputStream(new BufferedInputStream(
                            Files.newInputStream(file)))) {
                        start(encoded);
                    }
                }
                System.out.println("started");
            } catch (OutOfMemoryError error) {
                System.out.println(error);
            }
        }
    }
}
