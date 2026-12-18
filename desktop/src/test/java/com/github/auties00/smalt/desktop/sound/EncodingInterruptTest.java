package com.github.auties00.smalt.desktop.sound;

import com.github.auties00.smalt.track.Codec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayOutputStream;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Interrupts of Java Sound encoding: a write to a file that an interrupt ends leaves the file as it was, and a read of
 * an encoded stream that an interrupt ends loses nothing.
 */
@DisplayName("Java Sound encoding under interrupts")
class EncodingInterruptTest {
    private static final int RATE = 44_100;

    @AfterEach
    void clearInterrupt() {
        Thread.interrupted();
    }

    @Test
    @DisplayName("an interrupted write to a file leaves the file as it was, and no file beside it")
    void file(@TempDir Path directory) throws Exception {
        var pcm = JavaSoundEncodeTest.tone(RATE, 2, RATE, 16);
        var file = directory.resolve("out.flac");
        Files.writeString(file, "before");
        Thread.currentThread().interrupt();
        assertThrows(InterruptedIOException.class, () -> AudioSystem.write(JavaSoundEncodeTest.stream(pcm, RATE, 2, 16),
                SmaltAudioFormats.FLAC, file.toFile()));
        assertTrue(Thread.interrupted(), "the interrupt status is set");
        assertEquals("before", Files.readString(file));
        try (var files = Files.list(directory)) {
            assertEquals(List.of(file), files.toList());
        }
        AudioSystem.write(JavaSoundEncodeTest.stream(pcm, RATE, 2, 16), SmaltAudioFormats.FLAC, file.toFile());
        var fresh = directory.resolve("fresh.flac");
        AudioSystem.write(JavaSoundEncodeTest.stream(pcm, RATE, 2, 16), SmaltAudioFormats.FLAC, fresh.toFile());
        assertArrayEquals(Files.readAllBytes(fresh), Files.readAllBytes(file), "the repeated write");
    }

    @Test
    @DisplayName("an encoded stream read under interrupts holds the bytes of a run without them")
    void stream() throws Exception {
        var pcm = JavaSoundEncodeTest.tone(RATE, 2, RATE, 16);
        var encoding = SmaltAudioFormats.encodingOf(Codec.FLAC);
        byte[] plain;
        try (var encoded = AudioSystem.getAudioInputStream(encoding, JavaSoundEncodeTest.stream(pcm, RATE, 2, 16))) {
            plain = encoded.readAllBytes();
        }
        var bytes = new ByteArrayOutputStream();
        var interrupted = 0;
        try (var encoded = AudioSystem.getAudioInputStream(encoding, JavaSoundEncodeTest.stream(pcm, RATE, 2, 16))) {
            var buffer = new byte[1000];
            while (true) {
                Thread.currentThread().interrupt();
                int read;
                try {
                    read = encoded.read(buffer);
                } catch (InterruptedIOException exception) {
                    assertTrue(Thread.interrupted(), "the interrupt status is set");
                    interrupted++;
                    read = encoded.read(buffer);
                }
                Thread.interrupted();
                if (read < 0) {
                    break;
                }
                bytes.write(buffer, 0, read);
            }
        }
        assertTrue(interrupted > 1, "reads were interrupted: " + interrupted);
        assertArrayEquals(plain, bytes.toByteArray());
    }
}
