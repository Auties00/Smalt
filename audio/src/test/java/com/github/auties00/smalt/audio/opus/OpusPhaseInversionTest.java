package com.github.auties00.smalt.audio.opus;

import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Tolerance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Checks {@link OpusDecoderOptions#phaseInversionDisabled()} against libopus with
 * {@code OPUS_SET_PHASE_INVERSION_DISABLED}, as ffmpeg's {@code -apply_phase_inv 0} sets it, on low-bitrate stereo
 * and 5.1 streams whose high bands libopus codes as intensity stereo with the phase inverted.
 */
class OpusPhaseInversionTest {
    /** The rule each decoded channel meets against libopus' decode of it, as in the other differential tests. */
    private static final Tolerance TOLERANCE = Tolerance.opusCompare(1, 48000).and(Tolerance.snr(60));

    @ParameterizedTest(name = "{0} ch, {1} bps, {2} ms")
    @CsvSource({
            "2,24000,20",
            "2,48000,10",
            "6,96000,20"
    })
    @DisplayName("decoding without phase inversion matches libopus with OPUS_SET_PHASE_INVERSION_DISABLED")
    void matchesLibopusWithoutInversion(int channels, int bitrate, String duration) throws Exception {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var encoder = new ArrayList<>(List.of("-ac", Integer.toString(channels), "-c:a", "libopus",
                "-application", "audio", "-b:a", Integer.toString(bitrate), "-frame_duration", duration));
        if (channels > 2) {
            encoder.addAll(List.of("-mapping_family", "1"));
        }
        var file = Fixtures.ffmpeg("opus", OpusDecoderDifferentialTest.source(channels, 4, "tones"), encoder);
        var reference = OpusDecoderDifferentialTest.decodeLibopus(file, List.of("-apply_phase_inv", "0"));
        var options = OpusDecoderOptions.builder().phaseInversionDisabled(true).build();
        var ours = OpusDecoderDifferentialTest.decodeOurs(file, options, Long.MAX_VALUE).samples();
        assertEquals(reference.length, ours.length, "decoded length");
        for (var c = 0; c < channels; c++) {
            TOLERANCE.assertPcm("channel " + c, OpusDecoderDifferentialTest.channel(reference, channels, c),
                    OpusDecoderDifferentialTest.channel(ours, channels, c));
        }
        var inverted = OpusDecoderDifferentialTest.decodeOurs(file, OpusDecoderOptions.defaults(), Long.MAX_VALUE)
                .samples();
        assertFalse(Arrays.equals(inverted, ours), "the stream codes no band with the phase inverted");
    }
}
