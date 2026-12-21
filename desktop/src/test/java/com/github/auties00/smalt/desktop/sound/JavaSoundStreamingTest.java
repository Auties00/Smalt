package com.github.auties00.smalt.desktop.sound;

import com.github.auties00.smalt.testkit.Fixtures;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks that Java Sound streams and URLs are read as they are decoded, not into memory first: a stream that never
 * ends opens, describes and decodes.
 */
@DisplayName("Java Sound streaming")
class JavaSoundStreamingTest {
    /** The decoded bytes read from each stream: 5 s of 16-bit stereo at 48 kHz. */
    private static final int DECODED = 5 * 48_000 * 4;

    /** {@return an ADTS file of 1.5 s, which repeated is a valid ADTS stream} */
    private static byte[] adts() throws IOException {
        return Files.readAllBytes(Fixtures.tone("aac", 440, 48_000, 2, 1.5, List.of("-c:a", "aac", "-b:a", "128k")));
    }

    /** A stream that repeats bytes forever, counting the bytes it supplies. */
    private static final class Endless extends InputStream {
        private final byte[] data;
        private final AtomicLong supplied;
        private int position;

        Endless(byte[] data, AtomicLong supplied) {
            this.data = data;
            this.supplied = supplied;
        }

        @Override
        public int read() {
            supplied.incrementAndGet();
            var value = data[position] & 0xFF;
            position = (position + 1) % data.length;
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            var count = Math.min(length, data.length - position);
            System.arraycopy(data, position, buffer, offset, count);
            position = (position + count) % data.length;
            supplied.addAndGet(count);
            return count;
        }
    }

    @Test
    @DisplayName("an endless InputStream is described, reset and decoded")
    void endlessStream() throws Exception {
        var data = adts();
        var supplied = new AtomicLong();
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            var stream = new BufferedInputStream(new Endless(data, supplied));
            assertEquals(SmaltAudioFormats.AAC, AudioSystem.getAudioFileFormat(stream).getType());
            assertEquals(data[0], (byte) stream.read(), "the stream is reset after describing it");
            stream = new BufferedInputStream(new Endless(data, supplied));
            try (var encoded = AudioSystem.getAudioInputStream(stream);
                 var pcm = AudioSystem.getAudioInputStream(AudioFormat.Encoding.PCM_SIGNED, encoded)) {
                assertEquals(DECODED, pcm.readNBytes(DECODED).length);
            }
        });
        assertTrue(supplied.get() < 20L * data.length, supplied.get() + " bytes taken from the streams");
    }

    @Test
    @DisplayName("an endless HTTP response is described and decoded")
    void endlessUrl() throws Exception {
        var data = adts();
        var supplied = new AtomicLong();
        // a server that answers every request with a body that never ends, and no length
        try (var server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                while (!server.isClosed()) {
                    try {
                        var socket = server.accept();
                        Thread.ofVirtual().start(() -> {
                            try (socket; var endless = new Endless(data, supplied)) {
                                var in = socket.getInputStream();
                                var last = 0;
                                for (var b = in.read(); b >= 0; b = in.read()) {
                                    last = (last << 8 | b) & 0xFFFFFFFF;
                                    if (last == 0x0D0A0D0A) {
                                        break;
                                    }
                                }
                                var out = socket.getOutputStream();
                                out.write(("HTTP/1.1 200 OK\r\nContent-Type: audio/aac\r\nConnection: close\r\n\r\n")
                                        .getBytes(StandardCharsets.US_ASCII));
                                var buffer = new byte[8192];
                                while (true) {
                                    out.write(buffer, 0, endless.read(buffer, 0, buffer.length));
                                }
                            } catch (IOException closed) {
                                // the client hung up
                            }
                        });
                    } catch (IOException closed) {
                        // the test ended
                    }
                }
            });
            var url = URI.create("http://" + server.getInetAddress().getHostAddress() + ":" + server.getLocalPort()
                    + "/radio.aac").toURL();
            assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
                assertEquals(SmaltAudioFormats.AAC, AudioSystem.getAudioFileFormat(url).getType());
                try (var encoded = AudioSystem.getAudioInputStream(url);
                     var pcm = AudioSystem.getAudioInputStream(AudioFormat.Encoding.PCM_SIGNED, encoded)) {
                    assertEquals(DECODED, pcm.readNBytes(DECODED).length);
                }
            });
        }
    }
}
