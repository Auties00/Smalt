package com.github.auties00.smalt.capture.harness.meter;

import com.github.auties00.smalt.capture.harness.meter.ContinuityMeter.Verdict;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Plants the faults of recordings and holds the meter to finding each of them. */
@DisplayName("Continuity meter")
class ContinuityMeterTest {
    private static final int RATE = 48_000;

    private static final float[][] SOUND = Noise.of(7, 10 * RATE, 0.25);

    private static final ContinuityMeter METER = new ContinuityMeter(SOUND, RATE, 0.9999, 0.5);

    /** Returns three seconds of the sound from a frame, no multiple of a block. */
    private static float[][] recording() {
        return Arrays.stream(SOUND).map(channel -> Arrays.copyOfRange(channel, 12_345, 12_345 + 3 * RATE)).toArray(float[][]::new);
    }

    private static float[][] cut(float[][] recording, int at, int frames) {
        return Arrays.stream(recording).map(channel -> {
            var result = new float[channel.length - frames];
            System.arraycopy(channel, 0, result, 0, at);
            System.arraycopy(channel, at + frames, result, at, result.length - at);
            return result;
        }).toArray(float[][]::new);
    }

    private static float[][] repeat(float[][] recording, int at, int frames) {
        return Arrays.stream(recording).map(channel -> {
            var result = new float[channel.length + frames];
            System.arraycopy(channel, 0, result, 0, at);
            System.arraycopy(channel, at - frames, result, at, channel.length - at + frames);
            return result;
        }).toArray(float[][]::new);
    }

    @Test
    @DisplayName("a perfect recording is right, block by block")
    void right() {
        var report = METER.judge(recording());
        assertEquals(300, report.count(Verdict.RIGHT), report.toString());
        assertEquals(12_345, report.lag());
        assertTrue(report.breaks().isEmpty());
    }

    @Test
    @DisplayName("another sound is told from a gap: quiet all the time, or loud for a tenth of a second")
    void other() {
        var other = Noise.of(8, 10 * RATE, 0.25);
        var meter = new ContinuityMeter(other, RATE, 0.9999, 0.5);
        var gap = recording();
        for (var channel : gap) {
            Arrays.fill(channel, 48_100, 48_200, 0);
        }
        assertEquals(1, METER.judge(gap).count(Verdict.DAMAGED));
        assertFalse(meter.isIn(gap));
        assertFalse(meter.isIn(cut(recording(), 60_100, 5_000)));
        var quiet = recording();
        var brief = recording();
        for (var channel = 0; channel < 2; channel++) {
            for (var frame = 0; frame < quiet[0].length; frame++) {
                quiet[channel][frame] += 0.05F * other[channel][frame + 777];
            }
            for (var frame = 60_000; frame < 64_800; frame++) {
                brief[channel][frame] += 0.5F * other[channel][frame + 777];
            }
        }
        assertTrue(meter.isIn(quiet));
        assertTrue(meter.isIn(brief));
        assertTrue(METER.isIn(gap));
    }

    @Test
    @DisplayName("lost, repeated and silenced frames are found, to the frame")
    void breaks() {
        for (var frames : new int[]{1, 100, 480, 5_000}) {
            var lost = METER.judge(cut(recording(), 60_100, frames));
            assertEquals(1, lost.breaks().size(), lost.toString());
            assertEquals(frames, lost.breaks().getFirst().lost(), lost.toString());
            assertEquals(60_100, lost.breaks().getFirst().at(), 480);
            assertEquals(12_345 + 60_100, lost.breaks().getFirst().position(), 480);
        }
        var repeated = METER.judge(repeat(recording(), 60_100, 480));
        assertEquals(1, repeated.breaks().size(), repeated.toString());
        assertEquals(-480, repeated.breaks().getFirst().lost(), repeated.toString());
        var silenced = recording();
        for (var channel : silenced) {
            Arrays.fill(channel, 48_000, 48_960, 0);
        }
        var silent = METER.judge(silenced);
        assertEquals(2, silent.count(Verdict.SILENT), silent.toString());
        assertEquals(1, silent.breaks().size(), silent.toString());
        assertEquals(0, silent.breaks().getFirst().lost());
    }

    @Test
    @DisplayName("every 25th packet dropped is a break each")
    void dropouts() {
        var recording = recording();
        for (var packet = 275; packet > 0; packet -= 25) {
            recording = cut(recording, packet * 480 + 13, 480);
        }
        var report = METER.judge(recording);
        assertEquals(11, report.breaks().size(), report.toString());
        assertEquals(11 * 480, report.lost());
    }

    @Test
    @DisplayName("a wrong level, exchanged channels, coarse samples and a second sound are told apart")
    void damage() {
        var quiet = recording();
        for (var channel : quiet) {
            for (var frame = 0; frame < channel.length; frame++) {
                channel[frame] *= 0.6f;
            }
        }
        assertEquals(300, METER.judge(quiet).count(Verdict.LEVEL));
        assertEquals(-4.44, METER.judge(quiet).worstLevel(), 0.01);
        var straight = recording();
        assertEquals(300, METER.judge(new float[][]{straight[1], straight[0]}).count(Verdict.SWAPPED));
        assertEquals(300, METER.judge(new float[][]{straight[0], straight[0]}).count(Verdict.DAMAGED));
        var coarse = recording();
        for (var channel : coarse) {
            for (var frame = 0; frame < channel.length; frame++) {
                channel[frame] = Math.round(channel[frame] * 16) / 16f;
            }
        }
        assertTrue(METER.judge(coarse).count(Verdict.RIGHT) < 10, METER.judge(coarse).toString());
        var mixed = recording();
        var other = Noise.of(8, 3 * RATE, 0.1);
        for (var channel = 0; channel < 2; channel++) {
            for (var frame = 0; frame < mixed[channel].length; frame++) {
                mixed[channel][frame] += other[channel][frame];
            }
        }
        assertEquals(300, METER.judge(mixed).count(Verdict.DAMAGED), METER.judge(mixed).toString());
        var late = recording();
        for (var channel = 0; channel < 2; channel++) {
            for (var frame = 0; frame < RATE; frame++) {
                late[channel][frame] += other[channel][frame];
            }
        }
        assertEquals(99, METER.judge(late).count(Verdict.DAMAGED), METER.judge(late).toString());
    }

    @Test
    @DisplayName("a recording of something else, and silence, have none of the sound")
    void nothing() {
        assertEquals(-1, METER.judge(Noise.of(9, RATE / 5, 0.25)).first());
        assertEquals(-1, METER.judge(new float[2][RATE]).first());
    }

    @Test
    @DisplayName("a sound converted to another rate and back is found by its low tones, one at another speed is not")
    void convertedBack() {
        // two seconds: each block that is nowhere in the sound is looked for in all of it
        var sound = Arrays.stream(SOUND).map(channel -> Arrays.copyOf(channel, 2 * RATE)).toArray(float[][]::new);
        var lower = Noise.resample(Noise.lowPass(sound, 0.44), RATE, 44_100);
        var low = new ContinuityMeter(Noise.lowPass(sound, 0.3), RATE, 0.7, 3);
        var back = Noise.lowPass(Noise.resample(lower, 44_100, RATE), 0.3);
        var found = low.aligned(back).judge(back);
        assertTrue(found.count(Verdict.RIGHT) >= back[0].length / 480 - 5, found.toString());
        // the frames of the lower rate taken for those of the higher one: the sound is a twelfth too fast
        var fast = Arrays.stream(Noise.lowPass(lower, 0.3)).map(channel -> Arrays.copyOf(channel, RATE / 2)).toArray(float[][]::new);
        var wrong = low.aligned(fast).judge(fast);
        assertEquals(0, wrong.count(Verdict.RIGHT) + wrong.count(Verdict.LEVEL), wrong.toString());
    }

    @Test
    @DisplayName("a recording taken between the frames of the sound, at another rate, is right once aligned")
    void resampled() {
        var low = Noise.lowPass(SOUND, 0.12);
        var sound = Noise.resample(low, RATE, 16_000);
        var late = Arrays.stream(low).map(channel -> Arrays.copyOfRange(channel, 1_001, 1_001 + 3 * RATE)).toArray(float[][]::new);
        var recording = Noise.resample(late, RATE, 16_000);
        var report = new ContinuityMeter(sound, 16_000, 0.99, 0.5).aligned(recording).judge(recording);
        assertEquals(300, report.count(Verdict.RIGHT), 1, report.toString());
        assertTrue(report.breaks().isEmpty(), report.toString());
    }
}
