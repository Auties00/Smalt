package com.github.auties00.smalt.desktop.sound;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.io.MediaSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InterruptedIOException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("decoded audio stream after an interrupt")
class DecodingInterruptTest {
    @AfterEach
    void clear() {
        Thread.interrupted();
    }

    @Test
    @DisplayName("an interrupted read throws InterruptedIOException with the status set, and the next read goes on")
    void interrupted() throws Exception {
        var format = new AudioFormat(48_000, 16, 1, true, false);
        var samples = new byte[200_000];
        for (var index = 0; index < samples.length; index++) {
            samples[index] = (byte) (index * 31 >>> 3);
        }
        var file = new ByteArrayOutputStream();
        AudioSystem.write(new AudioInputStream(new ByteArrayInputStream(samples), format, 100_000),
                AudioFileFormat.Type.WAVE, file);
        var read = new ByteArrayOutputStream();
        try (var stream = new DecodingInputStream(AudioReader.open(MediaSource.of(file.toByteArray())), format, null)) {
            read.write(stream.read());
            var buffer = new byte[50_000];
            Thread.currentThread().interrupt();
            // the bytes decoded before the interrupt come first
            var count = stream.read(buffer);
            assertTrue(Thread.currentThread().isInterrupted(), "a short read leaves the interrupt status set");
            read.write(buffer, 0, count);
            for (var attempt = 0; attempt < 2; attempt++) {
                Thread.currentThread().interrupt();
                assertThrows(InterruptedIOException.class, () -> stream.read(buffer));
                assertTrue(Thread.interrupted(), "the interrupt status is set again");
            }
            stream.transferTo(read);
        }
        assertArrayEquals(samples, read.toByteArray());
    }
}
