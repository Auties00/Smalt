package com.github.auties00.smalt.desktop.sound;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks that integer samples of more than 24 bits keep every bit through Java Sound decoding, from a PCM file read
 * directly and from a lossless codec converted to PCM.
 */
@DisplayName("Java Sound 32-bit integer samples")
class JavaSoundIntegerPcmTest {
    private static final int RATE = 16_000;

    /** {@return 32-bit samples whose low 8 bits are all set in turn} */
    private static int[] samples() {
        var samples = new int[3_000];
        for (var i = 0; i < samples.length; i++) {
            samples[i] = (int) (Math.sin(i * 0.01) * 0x7FFF_0000) | (i & 0xFF);
        }
        return samples;
    }

    /** {@return the samples as 32-bit little-endian bytes} */
    private static byte[] littleEndian(int[] samples) {
        var bytes = ByteBuffer.allocate(samples.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (var sample : samples) {
            bytes.putInt(sample);
        }
        return bytes.array();
    }

    /** Builds a mono AIFF-C file of 32-bit little-endian ({@code sowt}) samples. */
    private static byte[] sowt(int[] samples) {
        var comm = ByteBuffer.allocate(24).putShort((short) 1).putInt(samples.length).putShort((short) 32);
        // 16000 as an 80-bit IEEE 754 extended value
        comm.putShort((short) (16383 + 13)).putLong(16_000L << (63 - 13));
        comm.put("sowt".getBytes(StandardCharsets.US_ASCII)).putShort((short) 0);
        var body = new ByteArrayOutputStream();
        body.writeBytes("AIFC".getBytes(StandardCharsets.US_ASCII));
        JavaSoundJdkVariantsTest.chunk(body, "FVER", ByteBuffer.allocate(4).putInt(0xA2805140).array(), false);
        JavaSoundJdkVariantsTest.chunk(body, "COMM", comm.array(), false);
        var data = littleEndian(samples);
        var ssnd = ByteBuffer.allocate(8 + data.length).putInt(0).putInt(0).put(data);
        JavaSoundJdkVariantsTest.chunk(body, "SSND", ssnd.array(), false);
        var file = new ByteArrayOutputStream();
        JavaSoundJdkVariantsTest.chunk(file, "FORM", body.toByteArray(), false);
        return file.toByteArray();
    }

    @Test
    @DisplayName("a 32-bit AIFF-C file reads as 32-bit PCM with its low bits")
    void pcmFile(@TempDir Path directory) throws Exception {
        var samples = samples();
        var file = Files.write(directory.resolve("in.aifc"), sowt(samples));
        try (var stream = AudioSystem.getAudioInputStream(file.toFile())) {
            assertEquals(AudioFormat.Encoding.PCM_SIGNED, stream.getFormat().getEncoding());
            assertEquals(32, stream.getFormat().getSampleSizeInBits());
            assertEquals(samples.length, stream.getFrameLength());
            assertArrayEquals(littleEndian(samples), stream.readAllBytes());
        }
    }

    @Test
    @DisplayName("a 32-bit FLAC file converts to 32-bit PCM with its low bits")
    void flacFile(@TempDir Path directory) throws Exception {
        var samples = samples();
        var bytes = littleEndian(samples);
        var format = new AudioFormat(RATE, 32, 1, true, false);
        var file = directory.resolve("out.flac").toFile();
        try (var pcm = new AudioInputStream(new ByteArrayInputStream(bytes), format, samples.length)) {
            AudioSystem.write(pcm, SmaltAudioFormats.FLAC, file);
        }
        try (var encoded = AudioSystem.getAudioInputStream(file);
             var decoded = AudioSystem.getAudioInputStream(format, encoded)) {
            assertEquals(32, decoded.getFormat().getSampleSizeInBits());
            assertEquals(samples.length, decoded.getFrameLength());
            assertArrayEquals(bytes, decoded.readAllBytes());
        }
    }
}
