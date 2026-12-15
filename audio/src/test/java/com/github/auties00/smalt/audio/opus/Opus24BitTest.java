package com.github.auties00.smalt.audio.opus;

import com.github.auties00.smalt.exception.MediaException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks the 24-bit integer API of libopus 1.6 ({@code opus_encode24}, {@code opus_decode24}). In libopus's float
 * build {@code opus_encode24} scales each sample by {@code 1/2^23} ({@code INT24TORES}) and codes it at the full
 * 24-bit depth exactly as {@code opus_encode_float} does (its analysis downmix {@code INT24TOSIG}, {@code x/256}, equals
 * the float path's {@code FLOAT2SIG} of the scaled sample, both exact in float), and {@code opus_decode24} decodes as
 * {@code opus_decode_float} does and rounds {@code 2^23 * x} to the nearest integer ({@code RES2INT24},
 * {@code lrintf}). So the 24-bit packets must equal the float API's on the scaled samples and the 24-bit output the
 * rounded float output, whose bit-exactness with libopus the golden tests establish.
 */
class Opus24BitTest {
    @ParameterizedTest(name = "{0} Hz, {1} channels, {2}")
    @CsvSource({"48000, 2, AUDIO", "16000, 1, VOIP", "8000, 1, AUDIO", "24000, 1, RESTRICTED_SILK",
            "48000, 2, RESTRICTED_CELT"})
    @DisplayName("24-bit packets and samples equal the float API's on the scaled samples")
    void matchesFloat(int rate, int channels, OpusApplication application) throws MediaException, InterruptedException {
        var options = OpusEncoderOptions.builder().format(rate, channels).application(application).bitrate(
                32000 * channels).build();
        var frame = rate / 50;
        var random = new Random(rate + channels);
        var ints = new int[frame * channels];
        var floats = new float[frame * channels];
        try (var intEncoder = new OpusEncoder(options); var floatEncoder = new OpusEncoder(options);
             var intDecoder = new OpusDecoder(OpusDecoderOptions.of(rate, channels));
             var floatDecoder = new OpusDecoder(OpusDecoderOptions.of(rate, channels))) {
            var phase = 0.0;
            for (var n = 0; n < 25; n++) {
                for (var i = 0; i < frame; i++) {
                    phase += 2 * Math.PI * 440 / rate;
                    for (var c = 0; c < channels; c++) {
                        var value = (int) (Math.sin(phase + c) * 4_000_000) + random.nextInt(2001) - 1000;
                        ints[i * channels + c] = value;
                        floats[i * channels + c] = (1.0f / 32768 / 256) * value;
                    }
                }
                var intPacket = new byte[OpusEncoder.maxPacketBytes()];
                var floatPacket = new byte[OpusEncoder.maxPacketBytes()];
                var intLength = intEncoder.encode(ints, 0, frame, intPacket, 0, intPacket.length);
                var floatLength = floatEncoder.encode(floats, 0, frame, floatPacket, 0, floatPacket.length);
                assertArrayEquals(Arrays.copyOf(floatPacket, floatLength), Arrays.copyOf(intPacket, intLength),
                        "packet " + n);
                var decodedInts = new int[frame * channels];
                var decodedFloats = new float[frame * channels];
                assertEquals(frame, intDecoder.decode(intPacket, 0, intLength, decodedInts, 0, frame));
                assertEquals(frame, floatDecoder.decode(intPacket, 0, intLength, decodedFloats, 0, frame));
                for (var i = 0; i < decodedInts.length; i++) {
                    assertEquals((int) Math.rint(8388608.0f * decodedFloats[i]), decodedInts[i],
                            "packet " + n + ", sample " + i);
                }
            }
        }
    }
}
