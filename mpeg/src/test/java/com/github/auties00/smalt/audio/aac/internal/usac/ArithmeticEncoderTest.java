package com.github.auties00.smalt.audio.aac.internal.usac;

import com.github.auties00.smalt.audio.aac.internal.AacBitReader;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.bits.MsbBitWriter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks that {@link ArithmeticEncoder} codes spectra that {@link ArithmeticDecoder}, the decoder of ISO/IEC 23003-3
 * subclause 7.4 this module conforms with, reads back exactly: line for line, ending at the bit the encoder counted,
 * with the context carried across windows and frames, escapes for large magnitudes and the stop symbol.
 */
class ArithmeticEncoderTest {
    /**
     * Returns the lines of one window: sparse, decaying values of a quantized spectrum, with a few large ones.
     */
    private static int[] spectrum(Random random, int length, int coded, double scale) {
        var lines = new int[length];
        for (var i = 0; i < coded; i++) {
            var envelope = scale * Math.exp(-4.0 * i / coded);
            var value = (int) Math.round(random.nextGaussian() * envelope);
            if (random.nextInt(200) == 0) {
                value = (random.nextBoolean() ? 1 : -1) * (100 + random.nextInt(8000));
            }
            lines[i] = value;
        }
        return lines;
    }

    @ParameterizedTest(name = "{0} windows of {1} lines, {2} coded, scale {3}")
    @CsvSource({"1, 1024, 1024, 6", "1, 1024, 600, 2", "1, 1024, 400, 0.3", "8, 128, 128, 4", "8, 128, 64, 1",
            "1, 768, 768, 5", "8, 96, 80, 3"})
    @DisplayName("the decoder reads the coded frames back line for line, across frames")
    void roundTrip(int windows, int window, int coded, double scale) throws MediaException.Malformed {
        var random = new Random(window * 31L + coded);
        var encoder = new ArithmeticEncoder();
        var decoder = new ArithmeticDecoder();
        for (var frame = 0; frame < 6; frame++) {
            var reset = frame % 3 == 0;
            var writer = new MsbBitWriter(16384);
            var expected = new int[windows * window];
            encoder.prepare(window, reset);
            var counted = 0;
            for (var w = 0; w < windows; w++) {
                var lines = spectrum(random, window, coded, scale);
                System.arraycopy(lines, 0, expected, w * window, window);
                counted += encoder.encode(expected, w * window, coded / 2, window / 2, writer);
            }
            assertEquals(writer.bitCount(), counted, "counted bits");
            var tail = writer.bitCount();
            writer.write(0x5A5A, 16);
            var reader = new AacBitReader(writer.toByteArray());
            var decoded = new int[windows * window];
            decoder.prepare(window, reset);
            for (var w = 0; w < windows; w++) {
                decoder.decode(reader, decoded, w * window, coded / 2, window / 2);
            }
            assertArrayEquals(expected, decoded, "frame " + frame);
            assertEquals(tail, reader.bitPosition(), "the decoder stops after the encoder's last bit");
        }
    }

    @Test
    @DisplayName("counting and writing give the same bits for a spectrum ending in a long zero tail")
    void stopSymbol() throws MediaException.Malformed {
        var lines = new int[1024];
        lines[3] = 5;
        lines[10] = -2;
        var encoder = new ArithmeticEncoder();
        encoder.prepare(1024, true);
        var counted = encoder.encode(lines, 0, 512, 512, null);
        encoder.prepare(1024, true);
        var writer = new MsbBitWriter(1024);
        assertEquals(counted, encoder.encode(lines, 0, 512, 512, writer));
        assertEquals(counted, writer.bitCount());
        writer.write(0, 16);
        var decoder = new ArithmeticDecoder();
        decoder.prepare(1024, true);
        var decoded = new int[1024];
        Arrays.fill(decoded, 7);
        decoder.decode(new AacBitReader(writer.toByteArray()), decoded, 0, 512, 512);
        assertArrayEquals(lines, decoded);
    }
}
