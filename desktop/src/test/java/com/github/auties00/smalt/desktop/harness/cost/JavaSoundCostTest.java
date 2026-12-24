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
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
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
     * What a server may have sent on a connection the client has left, which differs from run to run: the send buffer
     * and the receive window, which the system grows to some megabytes on a fast connection. The file is much larger.
     */
    private static final long IN_FLIGHT = 8L << 20;

    /** The connections a reader that asks for ranges needs: for the head, the index and the media. */
    private static final int CONNECTIONS = 3;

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
        try (var server = new FixtureServer(); var behind = new FixtureServer()) {
            var data = Files.readAllBytes(file);
            server.put("/file.m4a", data).etag = "\"1\"";
            behind.put("/file.m4a", data).etag = "\"1\"";
            var uri = server.uri("/file.m4a");
            var taken = new AtomicLong();
            // connections opened through the URL are counted where their bytes are read; others by the server
            var url = URL.of(uri, new CountingHandler(behind.uri("/file.m4a").toURL(), taken));
            // what the same library needs when it is given the address itself
            download(run, server, taken, table, "core", () -> {
                try (var source = MediaSource.of(uri); var reader = AudioReader.open(source)) {
                    assertTrue(reader.read().frames() > 0);
                }
            });
            // Smalt's reader alone: AudioSystem asks the readers of the JDK first, each over a connection of its own
            var reader = new SmaltAudioFileReader();
            download(run, server, taken, table, "describe", () -> assertEquals(44_100, reader.getAudioFileFormat(url)
                    .getFormat().getSampleRate()));
            download(run, server, taken, table, "start", () -> {
                try (var encoded = reader.getAudioInputStream(url)) {
                    start(encoded);
                }
            });
        }
    }

    private static void download(CaseRun run, FixtureServer server, AtomicLong taken, PacketTable table, String name,
                                 Throwing.Runnable operation) throws Exception {
        server.reset();
        taken.set(0);
        operation.run();
        // the sample table of ALAC takes at most 20 bytes a packet: a size, a time run and a chunk offset
        var needed = Math.min(table.overhead(), 20L * table.packets().size()) + table.mostBytes(2) + WINDOWS;
        run.atMost(name, taken.get(), needed, "the index, two seconds of media and the windows read around them");
        run.atMost(name + ".requests", server.requests(), CONNECTIONS,
                "one for the head, the index and the media each");
        // the body of a range is counted exactly; one asked for whole is left in the middle
        var whole = server.ranges().stream().anyMatch(request -> request.endsWith(" null"));
        run.atMost(name + ".sent", server.bodyBytes(), needed + (whole ? IN_FLIGHT : 0),
                "the same, and what is in flight on one connection without a range");
    }

    /** Opens connections to another address in place of the one asked for, and counts the bytes read from them. */
    private static final class CountingHandler extends URLStreamHandler {
        private final URL target;
        private final AtomicLong taken;

        CountingHandler(URL target, AtomicLong taken) {
            this.target = target;
            this.taken = taken;
        }

        @Override
        protected URLConnection openConnection(URL url) throws IOException {
            var connection = target.openConnection();
            return new URLConnection(url) {
                @Override
                public void connect() throws IOException {
                    connection.connect();
                }

                @Override
                public void setRequestProperty(String key, String value) {
                    connection.setRequestProperty(key, value);
                }

                @Override
                public String getHeaderField(String name) {
                    return connection.getHeaderField(name);
                }

                @Override
                public InputStream getInputStream() throws IOException {
                    return new FilterInputStream(connection.getInputStream()) {
                        @Override
                        public int read() throws IOException {
                            var value = super.read();
                            taken.addAndGet(value < 0 ? 0 : 1);
                            return value;
                        }

                        @Override
                        public int read(byte[] buffer, int offset, int length) throws IOException {
                            var count = super.read(buffer, offset, length);
                            taken.addAndGet(Math.max(0, count));
                            return count;
                        }

                        @Override
                        public long skip(long count) throws IOException {
                            var skipped = super.skip(count);
                            taken.addAndGet(skipped);
                            return skipped;
                        }
                    };
                }
            };
        }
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
        return ChildJvm.output(List.of("-Xmx" + HEAP_MEGABYTES + "m"), Player.class, kind, file.toString());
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
