package com.github.auties00.smalt.audio.ac3;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the object audio decoding of ETSI TS 103 420 (Dolby Atmos joint object coding) on the JOC streams of
 * Dolby's Dolby Digital Plus online delivery kit 1.4.1.
 *
 * <p>No decoder available here outputs the objects of these streams (ffmpeg and Windows Media Foundation decode the
 * 5.1 bed only), so the reconstruction is checked against the bed it was coded from: joint object coding transmits
 * the objects as a matrix applied to the bed, which the encoder computes so that the objects mixed back give the
 * bed. The objects these streams place at the front left, front right and center loudspeakers must then reappear
 * with unit gain in those bed channels, and every bed channel must be a mix of the objects. The syntax of the side
 * information and the metadata is checked bit-exactly by {@code ObjectPayloadsTest}, the filter bank and the
 * renderer by {@code ObjectRenderingTest}.
 */
class Ac3ObjectAudioTest {
    /**
     * The Living Room stream of the delivery kit.
     */
    private static final String LIVING_ROOM = "audio/Living-Room-Atmos_6ch_640kbps_ddp_joc.ec3";

    private static byte[] stream(String member) throws IOException {
        return Ac3TestSupport.read(Conformance.archive("dolby-ddp-odk-1.4.1-audio").member(member));
    }

    /**
     * Decodes access units, flushing at the end, and collects the planes and the updates of each unit.
     */
    private static Decode decode(List<byte[]> units, Ac3DecoderOptions options) throws Exception {
        var planes = new ArrayList<float[]>();
        var layout = new ChannelLayout[1];
        var frames = new int[1];
        var updates = new ArrayList<List<Ac3ObjectUpdate>>();
        try (var decoder = new Ac3Decoder(Ac3TestSupport.track(Codec.EAC3), options)) {
            Throwing.Consumer<AudioBuffer> sink = buffer -> {
                if (layout[0] == null) {
                    layout[0] = buffer.layout();
                    for (var ch = 0; ch < buffer.channels(); ch++) {
                        planes.add(new float[0]);
                    }
                }
                assertEquals(layout[0], buffer.layout());
                for (var ch = 0; ch < buffer.channels(); ch++) {
                    var grown = Arrays.copyOf(planes.get(ch), frames[0] + buffer.frames());
                    System.arraycopy(buffer.plane(ch), 0, grown, frames[0], buffer.frames());
                    planes.set(ch, grown);
                }
                frames[0] += buffer.frames();
            };
            for (var unit : units) {
                Codecs.decode(decoder, new Packet(0, unit, 0, 0, Ac3TestSupport.samples(unit), true), sink);
                updates.add(decoder.objectUpdates());
            }
            Codecs.finish(decoder, sink);
            return new Decode(layout[0], planes, frames[0], updates, decoder.delay());
        }
    }

    private record Decode(ChannelLayout layout, List<float[]> planes, int frames, List<List<Ac3ObjectUpdate>> updates,
                          int delay) {
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {LIVING_ROOM, "audio/Silent-Atmos_6ch_448kbps_ddp_joc.ec3",
            "audio/Silent-Atmos_6ch_640kbps_ddp_joc.ec3", "audio/AVSync_6ch_640kbps_25fps_ddp_joc.ec3"})
    @DisplayName("output the 16 objects of every access unit with their metadata, aligned with the bed")
    void objects(String member) throws Exception {
        var units = Ac3TestSupport.units(stream(member)).subList(0, 200);
        var bed = decode(units, Ac3DecoderOptions.fullRange());
        var objects = decode(units, Ac3DecoderOptions.fullRange().toBuilder().objectAudio(Ac3ObjectAudio.OBJECTS)
                .build());
        assertEquals(577, objects.delay());
        assertEquals(bed.frames(), objects.frames(), "the delay is hidden: as many samples come out as go in");
        var speakers = new ArrayList<Speaker>();
        speakers.add(Speaker.LOW_FREQUENCY);
        for (var i = 0; i < 15; i++) {
            speakers.add(Speaker.UNKNOWN);
        }
        assertEquals(new ChannelLayout(speakers), objects.layout());
        assertArrayEquals(bed.planes().get(3), objects.planes().get(0), "the LFE object is the bed's LFE channel");
        for (var unit = 0; unit < units.size(); unit++) {
            var updates = objects.updates().get(unit);
            assertFalse(updates.isEmpty(), "unit " + unit);
            assertEquals(0, updates.size() % 16, "unit " + unit);
            for (var update : updates) {
                if (update.object() == 0) {
                    assertEquals(Ac3ObjectAnchor.SPEAKER, update.anchor());
                    assertEquals(Optional.of(Speaker.LOW_FREQUENCY), update.speaker());
                } else {
                    assertTrue(update.anchor() != Ac3ObjectAnchor.SPEAKER, update.toString());
                    assertTrue(update.x() >= 0 && update.x() <= 1 && update.y() >= 0 && update.y() <= 1
                            && update.z() >= -1 && update.z() <= 1, update.toString());
                }
                assertTrue(update.sampleOffset() >= 0 && update.sampleOffset() < 1536 + 2048, update.toString());
            }
        }
    }

    @Test
    @DisplayName("reconstruct objects that mix back into the bed, the front objects with unit gain")
    void reconstruction() throws Exception {
        var units = Ac3TestSupport.units(stream(LIVING_ROOM)).subList(0, 600);
        var bed = decode(units, Ac3DecoderOptions.fullRange());
        var objects = decode(units, Ac3DecoderOptions.fullRange().toBuilder().objectAudio(Ac3ObjectAudio.OBJECTS)
                .build());
        var last = objects.updates().getLast();
        // the stream's objects 1, 2 and 3 sit at the front left, front right and center loudspeakers
        assertEquals(List.of(0.0, 0.0, 0.0), List.of(last.get(1).x(), last.get(1).y(), last.get(1).z()));
        assertEquals(List.of(1.0, 0.0, 0.0), List.of(last.get(2).x(), last.get(2).y(), last.get(2).z()));
        assertEquals(List.of(0.5, 0.0, 0.0), List.of(last.get(3).x(), last.get(3).y(), last.get(3).z()));
        var count = objects.planes().size();
        for (var ch : new int[]{0, 1, 2, 4, 5}) {
            var target = bed.planes().get(ch);
            var gains = leastSquares(objects.planes(), target);
            var fit = new float[target.length];
            for (var obj = 0; obj < count; obj++) {
                var plane = objects.planes().get(obj);
                for (var i = 0; i < fit.length; i++) {
                    fit[i] += (float) (gains[obj] * plane[i]);
                }
            }
            var snr = snr(target, fit);
            System.out.printf("bed channel %d: fit SNR %.2f dB, gains %s%n", ch, snr, Arrays.toString(gains));
            // floor measured on the whole stream (9.4 to 11.5 dB) and rounded down; a wrong band map, channel
            // order or dequantization leaves the bed uncorrelated with the objects
            assertTrue(snr > 9, "channel " + ch + " fit SNR " + snr);
            if (ch < 3) {
                assertEquals(1.0, gains[ch + 1], 0.1, "gain of the object at the position of channel " + ch);
            }
        }
    }

    @Test
    @DisplayName("render a bed without objects onto its own layout unchanged, the delay hidden")
    void bedPassThrough() throws Exception {
        var sample = Ac3TestSupport.SAMPLES.get(3);
        var units = Ac3TestSupport.units(Ac3TestSupport.read(sample.file()));
        var bed = decode(units, Ac3DecoderOptions.fullRange());
        var rendered = decode(units, Ac3DecoderOptions.fullRange().toBuilder().objectAudio(Ac3ObjectAudio.RENDERED)
                .objectLayout(bed.layout()).build());
        assertEquals(bed.layout(), rendered.layout());
        assertEquals(bed.frames(), rendered.frames());
        for (var ch = 0; ch < bed.planes().size(); ch++) {
            var snr = snr(bed.planes().get(ch), rendered.planes().get(ch));
            assertTrue(snr > 70, "channel " + ch + " SNR " + snr);
        }
        assertTrue(rendered.updates().stream().allMatch(List::isEmpty));
    }

    @Test
    @DisplayName("render the objects onto 7.1.4 by default, the LFE untouched")
    void rendered() throws Exception {
        var units = Ac3TestSupport.units(stream("audio/AVSync_6ch_640kbps_25fps_ddp_joc.ec3")).subList(0, 150);
        var bed = decode(units, Ac3DecoderOptions.fullRange());
        var options = Ac3DecoderOptions.fullRange().toBuilder().objectAudio(Ac3ObjectAudio.RENDERED).build();
        var rendered = decode(units, options);
        assertEquals(options.objectLayout(), rendered.layout());
        assertEquals(12, rendered.layout().channels());
        assertEquals(bed.frames(), rendered.frames());
        var bedLfe = bed.planes().get(3);
        var renderedLfe = rendered.planes().get(3);
        for (var i = 0; i < bedLfe.length; i++) {
            assertTrue(bedLfe[i] == renderedLfe[i], "LFE sample " + i);
        }
        try (var decoder = new Ac3Decoder(Ac3TestSupport.track(Codec.EAC3), options)) {
            assertEquals(options.objectLayout(), decoder.layout());
        }
    }

    @Test
    @DisplayName("reject options that object audio cannot honor")
    void options() {
        var builder = Ac3DecoderOptions.builder().objectAudio(Ac3ObjectAudio.RENDERED);
        assertThrows(IllegalArgumentException.class, () -> builder.downmix(Ac3Downmix.STEREO).build());
        assertThrows(IllegalArgumentException.class, () -> builder.downmix(Ac3Downmix.NONE).preNoiseHoldback(true)
                .build());
        assertThrows(IllegalArgumentException.class, () -> builder.preNoiseHoldback(false).channelExtensions(false)
                .build());
        assertThrows(IllegalArgumentException.class, () -> builder.channelExtensions(true)
                .objectLayout(ChannelLayout.defaultFor(9)).build());
        assertEquals(Ac3ObjectAudio.BED, Ac3DecoderOptions.defaults().objectAudio());
        try (var decoder = new Ac3Decoder(Ac3TestSupport.track(Codec.EAC3))) {
            assertEquals(0, decoder.delay());
            assertTrue(decoder.objectUpdates().isEmpty());
        }
    }

    private static double[] leastSquares(List<float[]> columns, float[] target) {
        var n = columns.size();
        var matrix = new double[n][n + 1];
        for (var i = 0; i < target.length; i++) {
            for (var r = 0; r < n; r++) {
                var vr = columns.get(r)[i];
                for (var c = 0; c < n; c++) {
                    matrix[r][c] += vr * (double) columns.get(c)[i];
                }
                matrix[r][n] += vr * (double) target[i];
            }
        }
        for (var c = 0; c < n; c++) {
            var pivot = c;
            for (var r = c + 1; r < n; r++) {
                if (Math.abs(matrix[r][c]) > Math.abs(matrix[pivot][c])) {
                    pivot = r;
                }
            }
            var row = matrix[c];
            matrix[c] = matrix[pivot];
            matrix[pivot] = row;
            for (var r = 0; r < n; r++) {
                if (r != c && matrix[c][c] != 0) {
                    var factor = matrix[r][c] / matrix[c][c];
                    for (var k = c; k <= n; k++) {
                        matrix[r][k] -= factor * matrix[c][k];
                    }
                }
            }
        }
        var gains = new double[n];
        for (var r = 0; r < n; r++) {
            gains[r] = matrix[r][r] != 0 ? matrix[r][n] / matrix[r][r] : 0;
        }
        return gains;
    }

    private static double snr(float[] expected, float[] actual) {
        double signal = 0;
        double error = 0;
        for (var i = 0; i < expected.length; i++) {
            signal += expected[i] * (double) expected[i];
            var difference = expected[i] - actual[i];
            error += difference * (double) difference;
        }
        return 10 * Math.log10(signal / error);
    }
}
