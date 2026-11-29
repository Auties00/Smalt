package com.github.auties00.smalt.audio.ac3.internal;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the tools of the object audio decoder against their references: the filter bank against the analysis
 * and synthesis of ETSI TS 103 420 clause 7 evaluated directly, and the renderer against the gains the EBU ADM
 * Renderer (the reference implementation of Recommendation ITU-R BS.2127) computes for the same objects
 * ({@code ac3-objects-ear-gains.txt}, written by {@code tools/testdata/ac3-objects/ear-gains.py}).
 */
class ObjectRenderingTest {
    /**
     * The speaker of each BS.2051 channel name.
     */
    private static final Map<String, Speaker> SPEAKERS = Map.ofEntries(
            Map.entry("M+030", Speaker.FRONT_LEFT), Map.entry("M-030", Speaker.FRONT_RIGHT),
            Map.entry("M+000", Speaker.FRONT_CENTER), Map.entry("LFE1", Speaker.LOW_FREQUENCY),
            Map.entry("LFE2", Speaker.LOW_FREQUENCY_2), Map.entry("M+110", Speaker.SIDE_LEFT),
            Map.entry("M-110", Speaker.SIDE_RIGHT), Map.entry("M+090", Speaker.SIDE_LEFT),
            Map.entry("M-090", Speaker.SIDE_RIGHT), Map.entry("M+135", Speaker.BACK_LEFT),
            Map.entry("M-135", Speaker.BACK_RIGHT), Map.entry("M+180", Speaker.BACK_CENTER),
            Map.entry("M+060", Speaker.WIDE_LEFT), Map.entry("M-060", Speaker.WIDE_RIGHT),
            Map.entry("U+030", Speaker.TOP_FRONT_LEFT), Map.entry("U-030", Speaker.TOP_FRONT_RIGHT),
            Map.entry("U+045", Speaker.TOP_FRONT_LEFT), Map.entry("U-045", Speaker.TOP_FRONT_RIGHT),
            Map.entry("U+000", Speaker.TOP_FRONT_CENTER), Map.entry("U+090", Speaker.TOP_SIDE_LEFT),
            Map.entry("U-090", Speaker.TOP_SIDE_RIGHT), Map.entry("U+110", Speaker.TOP_BACK_LEFT),
            Map.entry("U-110", Speaker.TOP_BACK_RIGHT), Map.entry("U+135", Speaker.TOP_BACK_LEFT),
            Map.entry("U-135", Speaker.TOP_BACK_RIGHT), Map.entry("U+180", Speaker.TOP_BACK_CENTER),
            Map.entry("T+000", Speaker.TOP_CENTER), Map.entry("B+000", Speaker.BOTTOM_FRONT_CENTER),
            Map.entry("B+045", Speaker.BOTTOM_FRONT_LEFT), Map.entry("B-045", Speaker.BOTTOM_FRONT_RIGHT));

    @Test
    @DisplayName("render dynamic objects onto BS.2051 layouts with the gains of the EBU ADM Renderer")
    void earGains() throws IOException {
        var lines = Files.readAllLines(Conformance.vector("ac3-objects-ear-gains.txt"));
        var layouts = new HashMap<String, ChannelLayout>();
        var renderers = new HashMap<String, ObjectRenderer>();
        var cases = 0;
        for (var line : lines) {
            var fields = line.trim().split(" ");
            if (line.startsWith("# ") && fields.length > 2 && !fields[1].equals("layout")) {
                var speakers = new ArrayList<Speaker>();
                for (var i = 2; i < fields.length; i++) {
                    speakers.add(SPEAKERS.get(fields[i]));
                }
                var layout = new ChannelLayout(speakers);
                layouts.put(fields[1], layout);
                renderers.put(fields[1], new ObjectRenderer(layout));
                continue;
            }
            if (line.startsWith("#") || line.isBlank()) {
                continue;
            }
            var layout = layouts.get(fields[0]);
            var state = new ObjectAudioMetadata.State();
            state.gain = 0;
            state.xBits = Integer.parseInt(fields[1]);
            state.yBits = Integer.parseInt(fields[2]);
            state.zBits = Integer.parseInt(fields[3]);
            var distance = fields[4].equals("inf") ? Float.POSITIVE_INFINITY : Float.parseFloat(fields[4]);
            state.distanceSpecified = distance != 0;
            state.distanceFactor = state.distanceSpecified ? distance : 1;
            state.width = (float) Double.parseDouble(fields[5]);
            state.depth = (float) Double.parseDouble(fields[6]);
            state.height = (float) Double.parseDouble(fields[7]);
            state.snap = fields[8].equals("1");
            state.zone = Integer.parseInt(fields[9]);
            state.elevation = fields[10].equals("1");
            var gains = new float[layout.channels()];
            renderers.get(fields[0]).objectGains(state, gains);
            for (var ch = 0; ch < layout.channels(); ch++) {
                var expected = Double.parseDouble(fields[11 + ch]);
                assertEquals(expected, gains[ch], 2e-6, line + " channel " + ch);
            }
            cases++;
        }
        assertEquals(8 * 132, cases);
    }

    @Test
    @DisplayName("analyse and synthesize as clause 7 does, reconstructing the input 577 samples later")
    void filterBank() {
        var random = new Random(7);
        var input = new float[64 * 40];
        for (var i = 0; i < input.length; i++) {
            input[i] = (float) random.nextGaussian() * 0.25f;
        }
        var analysis = new ComplexQmf.Analysis();
        var synthesis = new ComplexQmf.Synthesis();
        var real = new float[64];
        var imaginary = new float[64];
        var output = new float[input.length];
        var state = new double[640];
        double[] window = new double[640];
        for (var i = 0; i < 640; i++) {
            window[i] = ObjectAudioTables.WINDOW[i];
        }
        var worst = 0.0;
        for (var slot = 0; slot < 40; slot++) {
            analysis.analyse(input, slot * 64, real, imaginary, 0);
            // clause 7.2, pseudocode 8 to 12, in double precision
            System.arraycopy(state, 0, state, 64, 576);
            for (var j = 0; j < 64; j++) {
                state[j] = input[slot * 64 + 63 - j];
            }
            for (var sb = 0; sb < 64; sb++) {
                double re = 0;
                double im = 0;
                for (var j = 0; j < 128; j++) {
                    double u = 0;
                    for (var k = 0; k < 5; k++) {
                        u += state[j + 128 * k] * window[j + 128 * k];
                    }
                    var angle = Math.PI * (sb + 0.5) * (j - 0.5) / 64;
                    re += u * Math.cos(angle);
                    im += u * Math.sin(angle);
                }
                worst = Math.max(worst, Math.max(Math.abs(re - real[sb]), Math.abs(im - imaginary[sb])));
            }
            synthesis.synthesize(real, imaginary, 0, output, slot * 64);
        }
        assertTrue(worst < 1e-5, "analysis error " + worst);
        double signal = 0;
        double error = 0;
        for (var i = 1280; i < input.length; i++) {
            signal += input[i - ComplexQmf.DELAY] * (double) input[i - ComplexQmf.DELAY];
            var difference = output[i] - input[i - ComplexQmf.DELAY];
            error += difference * (double) difference;
        }
        var snr = 10 * Math.log10(signal / error);
        assertTrue(snr > 70, "reconstruction SNR " + snr);
    }

    @Test
    @DisplayName("refuse layouts without BS.2051 loudspeaker positions")
    void layouts() {
        assertTrue(ObjectRenderer.supports(ChannelLayout.SURROUND_5_1));
        assertTrue(ObjectRenderer.supports(ChannelLayout.STEREO));
        assertFalse(ObjectRenderer.supports(new ChannelLayout(List.of(Speaker.LOW_FREQUENCY))));
        assertFalse(ObjectRenderer.supports(ChannelLayout.defaultFor(12)));
        assertFalse(ObjectRenderer.supports(new ChannelLayout(List.of(Speaker.FRONT_LEFT, Speaker.FRONT_LEFT))));
    }
}
