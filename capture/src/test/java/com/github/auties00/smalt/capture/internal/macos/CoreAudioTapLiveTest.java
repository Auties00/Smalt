package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDeviceEvent;
import com.github.auties00.smalt.capture.audio.AudioDeviceFormat;
import com.github.auties00.smalt.capture.audio.AudioDeviceListener;
import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.audio.AudioPlaybackSession;
import com.github.auties00.smalt.capture.audio.AudioSampleFormat;
import com.github.auties00.smalt.capture.audio.AudioShareMode;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.audio.ProcessLoopbackMode;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.testkit.Skip;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Captures what the test itself plays through a process tap on a real device: the output half of
 * {@code smalt.test.audioLoopback} (CI provisions BlackHole). A system without process taps skips, as
 * does a process without the System Audio Recording permission; CI grants it and lists
 * {@code audio-tap} in {@code smalt.capture.requireDevices}, so there both fail. The refusal test needs
 * {@code smalt.test.tapPermissionScript}, a script that writes a decision into the permission database.
 */
@Timeout(120)
@DisplayName("CoreAudio process tap (live)")
class CoreAudioTapLiveTest {
    /** The frames each playing writer has handed to its playback. */
    private static final ConcurrentHashMap<AudioPlaybackSession, AtomicLong> WRITTEN = new ConcurrentHashMap<>();

    /** Receives the report of each tap session: the console, and the log of CoreAudioTapSoakLiveTest while it runs. */
    static volatile Consumer<String> reports = System.out::println;

    @BeforeAll
    static void requireMac() {
        Skip.unless(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("mac"), "platform:macos",
                "the macOS backend runs only on macOS");
        Skip.unless(Boolean.parseBoolean(Skip.setting("smalt.capture.live", "SMALT_CAPTURE_LIVE")), "opt-in:capture-live",
                "set -Dsmalt.capture.live=true (or SMALT_CAPTURE_LIVE=true) to open devices");
        Skip.unlessDevice(CoreAudio.processTapsAvailable(), "audio-tap", "process taps need macOS 14.2");
        Skip.unlessDevice(CoreAudio.tapPermission() == 0, "audio-tap", "the process lacks the System Audio Recording permission");
    }

    static AudioDevice.Output output() throws CaptureException {
        var part = Skip.setting("smalt.test.audioLoopback", "SMALT_TEST_AUDIO_LOOPBACK").split("\\|", -1)[0];
        Optional<AudioDevice.Output> output = part.isEmpty() ? Optional.empty() : AudioDevices.outputs().stream()
                .filter(device -> device.name().toLowerCase(Locale.ROOT).contains(part.toLowerCase(Locale.ROOT)))
                .findFirst();
        Skip.unlessDevice(output.isPresent(), "audio-loopback", "no output named " + part + "; set smalt.test.audioLoopback");
        return output.orElseThrow();
    }

    /**
     * Sines of prime frequencies in hertz: the period is exactly one second, the range the correlation searches
     * however long the signal has played, and within it only one lag correlates.
     */
    private static double signal(double frame, int rate) {
        var t = frame / rate;
        return 0.2 * Math.sin(2 * Math.PI * 317 * t) + 0.15 * Math.sin(2 * Math.PI * 733 * t)
               + 0.1 * Math.sin(2 * Math.PI * 1571 * t) + 0.05 * Math.sin(2 * Math.PI * 3203 * t);
    }

    /** Keeps a device running with silence. */
    private static Thread playSilence(AudioPlaybackSession player) {
        return Thread.ofPlatform().daemon().start(() -> {
            var samples = new float[player.periodFrames() * player.channels()];
            try {
                while (!Thread.currentThread().isInterrupted() && player.write(samples, 0, player.periodFrames()) == player.periodFrames()) {
                    Thread.onSpinWait();
                }
            } catch (InterruptedException exception) {
                // stopped
            } catch (CaptureException exception) {
                throw new AssertionError(exception);
            }
        });
    }

    private static Thread play(AudioPlaybackSession player) {
        return play(player, false);
    }

    /** Plays the signal on every channel, inverted on the second one when asked, so the channels can be told apart. */
    private static Thread play(AudioPlaybackSession player, boolean invertSecond) {
        var written = new AtomicLong();
        WRITTEN.put(player, written);
        return Thread.ofPlatform().daemon().start(() -> {
            var position = 0L;
            var frames = player.periodFrames();
            var channels = player.channels();
            var samples = new float[frames * channels];
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    for (var i = 0; i < frames; i++) {
                        var value = (float) signal(position + i, player.sampleRate());
                        for (var c = 0; c < channels; c++) {
                            samples[i * channels + c] = invertSecond && c == 1 ? -value : value;
                        }
                    }
                    if (player.write(samples, 0, frames) < frames) {
                        return;
                    }
                    position += frames;
                    written.addAndGet(frames);
                }
            } catch (InterruptedException exception) {
                // stopped
            } catch (CaptureException exception) {
                throw new AssertionError(exception);
            }
        });
    }

    /**
     * The best match of a window with the signal.
     *
     * @param correlation the normalized cross-correlation, 0 for a silent window
     * @param lag the lag into the signal, in frames to a sixteenth of a frame, at which the window matches best
     */
    private record Match(double correlation, double lag) {
    }

    /**
     * Returns the largest normalized cross-correlation of a window with the signal over one second of lags, the best
     * whole-sample lag refined to a sixteenth of a sample: the delay through a tap is not a whole number of samples at
     * a converted rate, and half a sample at 16 kHz alone costs the 3.2 kHz sine 0.63 radians, a correlation of 0.983.
     */
    private static Match match(float[] captured, int rate) {
        var length = captured.length;
        var reference = new double[length + rate];
        for (var i = 0; i < reference.length; i++) {
            reference[i] = signal(i, rate);
        }
        var capturedEnergy = 0.0;
        for (var sample : captured) {
            capturedEnergy += sample * sample;
        }
        if (capturedEnergy == 0) {
            return new Match(0, 0);
        }
        var best = 0.0;
        var bestLag = 0;
        var referenceEnergy = 0.0;
        for (var i = 0; i < length; i++) {
            referenceEnergy += reference[i] * reference[i];
        }
        for (var lag = 0; lag < rate; lag++) {
            var product = 0.0;
            for (var i = 0; i < length; i++) {
                product += captured[i] * reference[lag + i];
            }
            var correlation = product / Math.sqrt(capturedEnergy * referenceEnergy);
            if (correlation > best) {
                best = correlation;
                bestLag = lag;
            }
            referenceEnergy += reference[lag + length] * reference[lag + length] - reference[lag] * reference[lag];
        }
        var refined = (double) bestLag;
        for (var step = -16; step <= 16; step++) {
            var lag = bestLag + step / 16.0;
            var product = 0.0;
            var energy = 0.0;
            for (var i = 0; i < length; i++) {
                var value = signal(lag + i, rate);
                product += captured[i] * value;
                energy += value * value;
            }
            var correlation = product / Math.sqrt(capturedEnergy * energy);
            if (correlation > best) {
                best = correlation;
                refined = lag;
            }
        }
        return new Match(best, refined);
    }

    private static float[] mono(float[] interleaved, int channels) {
        var mono = new float[interleaved.length / channels];
        for (var i = 0; i < mono.length; i++) {
            mono[i] = interleaved[i * channels];
        }
        return mono;
    }

    private static double rms(float[] samples) {
        var sum = 0.0;
        for (var sample : samples) {
            sum += sample * sample;
        }
        return Math.sqrt(sum / samples.length);
    }

    /**
     * Tells where a mono stream breaks, in blocks of 10 ms: the signal's arrival, the silent blocks after it, and the
     * blocks of a window that are signal but not at the window's lag. A window that holds the exact signal at one lag
     * and silence elsewhere has a correlation of the square root of its share of signal, the signature of the failures
     * this reports on: a late start of the signal leaves no silent block after it, dropouts do, and a lag that moves
     * within a window (frames dropped, repeated or resampled) leaves blocks off its lag instead.
     */
    private static String whereBroken(float[] settle, float[][] windows, Match[] matches, int rate) {
        var block = rate / 100;
        var stream = new float[settle.length + windows.length * windows[0].length];
        System.arraycopy(settle, 0, stream, 0, settle.length);
        for (var i = 0; i < windows.length; i++) {
            System.arraycopy(windows[i], 0, stream, settle.length + i * windows[i].length, windows[i].length);
        }
        var onset = -1;
        var silent = 0;
        var firstSilent = -1;
        var off = 0;
        var firstOff = -1;
        for (var start = 0; start + block <= stream.length; start += block) {
            var sum = 0.0;
            for (var i = start; i < start + block; i++) {
                sum += stream[i] * stream[i];
            }
            var quiet = Math.sqrt(sum / block) < 0.02;
            if (!quiet && onset < 0) {
                onset = start;
            } else if (quiet && onset >= 0) {
                silent++;
                firstSilent = firstSilent < 0 ? start : firstSilent;
            }
            var window = (start - settle.length) / windows[0].length;
            if (quiet || start < settle.length || matches[window].correlation() < 0.5) {
                continue;
            }
            var lag = matches[window].lag() + start - settle.length - window * windows[0].length;
            var product = 0.0;
            var energy = 0.0;
            for (var i = start; i < start + block; i++) {
                var value = signal(lag + i - start, rate);
                product += stream[i] * value;
                energy += value * value;
            }
            // silence over part of a block lowers its correlation and its level alike; a lag that moved, only the first
            var correlation = product / Math.sqrt(sum * energy);
            if (correlation < 0.9 && correlation < Math.sqrt(sum / energy) - 0.2) {
                off++;
                firstOff = firstOff < 0 ? start : firstOff;
            }
        }
        var milliseconds = 1_000.0 / rate;
        if (onset < 0) {
            return "no signal in " + Math.round(stream.length * milliseconds) + " ms of the stream";
        }
        return "signal from " + Math.round(onset * milliseconds) + " ms of the stream (the windows start at "
               + Math.round(settle.length * milliseconds) + " ms), " + silent + " silent 10 ms blocks after it"
               + (firstSilent < 0 ? "" : ", the first at " + Math.round(firstSilent * milliseconds) + " ms")
               + ", " + off + " blocks of signal off their window's lag"
               + (firstOff < 0 ? "" : ", the first at " + Math.round(firstOff * milliseconds) + " ms");
    }

    /** The frequencies of {@link #signal(double, int)} in hertz and their amplitudes. */
    private static final double[][] TONES = {{317, 0.2}, {733, 0.15}, {1571, 0.1}, {3203, 0.05}};

    /** The correlation with the signal at which a block of 10 ms counts as the exact signal. */
    private static final double EXACT = 0.995;

    /**
     * Measures how the tap recovers, in blocks of 10 ms over the whole stream read (the settling second and the
     * windows): a block is exact when it correlates with the signal at {@link #EXACT} or more at the offset of the
     * exact block before it, at a window's offset, or at the offset its own phases give, so a block holding the signal
     * at any lag counts, however many frames were lost before it. Tells when the first exact block came and the
     * longest run of blocks after it that are not exact (lost, silent, ending in zeros or moved), which the tap soak
     * bounds: a tap that recovers breaks briefly, one that does not breaks to the end.
     */
    private static String recovery(float[] settle, float[][] windows, Match[] matches, int rate) {
        var block = rate / 100;
        var stream = new float[settle.length + windows.length * windows[0].length];
        System.arraycopy(settle, 0, stream, 0, settle.length);
        for (var i = 0; i < windows.length; i++) {
            System.arraycopy(windows[i], 0, stream, settle.length + i * windows[i].length, windows[i].length);
        }
        var candidates = new double[matches.length];
        for (var i = 0; i < matches.length; i++) {
            candidates[i] = matches[i].lag() - settle.length - (double) i * windows[0].length;
        }
        var offset = Double.NaN;
        var first = -1;
        var run = 0;
        var runStart = -1;
        var longest = 0;
        var longestAt = -1;
        var longestToEnd = false;
        var breaks = 0;
        var broken = 0;
        for (var start = 0; start + block <= stream.length; start += block) {
            var exact = !Double.isNaN(offset) && blockCorrelation(stream, start, block, offset, rate) >= EXACT;
            for (var i = 0; !exact && i < candidates.length; i++) {
                if (blockCorrelation(stream, start, block, candidates[i], rate) >= EXACT) {
                    offset = candidates[i];
                    exact = true;
                }
            }
            if (!exact) {
                var estimate = phaseOffset(stream, start, block, rate);
                if (!Double.isNaN(estimate)) {
                    var best = 0.0;
                    var bestOffset = estimate;
                    for (var step = -24; step <= 24; step++) {
                        var correlation = blockCorrelation(stream, start, block, estimate + step / 16.0, rate);
                        if (correlation > best) {
                            best = correlation;
                            bestOffset = estimate + step / 16.0;
                        }
                    }
                    if (best >= EXACT) {
                        offset = bestOffset;
                        exact = true;
                    }
                }
            }
            if (exact) {
                if (first < 0) {
                    first = start;
                }
                if (run > 0) {
                    breaks++;
                    if (run > longest) {
                        longest = run;
                        longestAt = runStart;
                        longestToEnd = false;
                    }
                }
                run = 0;
            } else if (first >= 0) {
                if (run == 0) {
                    runStart = start;
                }
                run++;
                broken++;
            }
        }
        if (run > 0) {
            breaks++;
            if (run > longest) {
                longest = run;
                longestAt = runStart;
                longestToEnd = true;
            }
        }
        var milliseconds = 1_000.0 / rate;
        if (first < 0) {
            return "no exact signal in " + Math.round(stream.length * milliseconds) + " ms of the stream";
        }
        return "exact signal from " + Math.round(first * milliseconds) + " ms of the stream, longest break " + longest * 10
               + " ms" + (longestAt < 0 ? "" : " at " + Math.round(longestAt * milliseconds) + " ms" + (longestToEnd ? " to the end" : ""))
               + ", " + breaks + " breaks, " + broken * 10 + " ms broken in all";
    }

    /** Returns the correlation of a block with the signal at an offset: the block's frame i against signal(offset + i). */
    private static double blockCorrelation(float[] stream, int start, int length, double offset, int rate) {
        var product = 0.0;
        var energy = 0.0;
        var reference = 0.0;
        for (var i = start; i < start + length; i++) {
            var value = signal(offset + i, rate);
            product += stream[i] * value;
            energy += stream[i] * stream[i];
            reference += value * value;
        }
        return energy == 0 ? 0 : product / Math.sqrt(energy * reference);
    }

    /**
     * Returns the offset into the signal at which a block's tones have the phases it shows, to a frame, from a least
     * squares fit of a cosine and a sine of each tone over the block and a search of the second's offsets; or NaN for a
     * silent block.
     */
    private static double phaseOffset(float[] stream, int start, int length, int rate) {
        var size = TONES.length * 2;
        var gram = new double[size][size + 1];
        var basis = new double[size];
        for (var i = start; i < start + length; i++) {
            for (var k = 0; k < TONES.length; k++) {
                var angle = 2 * Math.PI * TONES[k][0] * i / rate;
                basis[2 * k] = Math.cos(angle);
                basis[2 * k + 1] = Math.sin(angle);
            }
            for (var row = 0; row < size; row++) {
                for (var column = 0; column < size; column++) {
                    gram[row][column] += basis[row] * basis[column];
                }
                gram[row][size] += basis[row] * stream[i];
            }
        }
        var fit = solve(gram);
        if (fit == null) {
            return Double.NaN;
        }
        // a tone a*sin(w(o + i)) fits as a*sin(wo) on the cosine and a*cos(wo) on the sine
        var real = new double[TONES.length];
        var imaginary = new double[TONES.length];
        var stepReal = new double[TONES.length];
        var stepImaginary = new double[TONES.length];
        var level = 0.0;
        for (var k = 0; k < TONES.length; k++) {
            var phase = Math.atan2(fit[2 * k], fit[2 * k + 1]);
            level += Math.hypot(fit[2 * k], fit[2 * k + 1]);
            real[k] = Math.cos(phase);
            imaginary[k] = Math.sin(phase);
            var delta = 2 * Math.PI * TONES[k][0] / rate;
            stepReal[k] = Math.cos(delta);
            stepImaginary[k] = -Math.sin(delta);
        }
        if (level < 1e-4) {
            return Double.NaN;
        }
        var best = Double.NEGATIVE_INFINITY;
        var bestOffset = 0;
        for (var candidate = 0; candidate < rate; candidate++) {
            var score = 0.0;
            for (var k = 0; k < TONES.length; k++) {
                score += TONES[k][1] * real[k];
                var nextReal = real[k] * stepReal[k] - imaginary[k] * stepImaginary[k];
                imaginary[k] = real[k] * stepImaginary[k] + imaginary[k] * stepReal[k];
                real[k] = nextReal;
            }
            if (score > best) {
                best = score;
                bestOffset = candidate;
            }
        }
        return bestOffset;
    }

    /** Solves an augmented linear system by Gaussian elimination with partial pivoting, or returns null when singular. */
    private static double[] solve(double[][] augmented) {
        var size = augmented.length;
        for (var column = 0; column < size; column++) {
            var pivot = column;
            for (var row = column + 1; row < size; row++) {
                if (Math.abs(augmented[row][column]) > Math.abs(augmented[pivot][column])) {
                    pivot = row;
                }
            }
            if (Math.abs(augmented[pivot][column]) < 1e-12) {
                return null;
            }
            var swap = augmented[pivot];
            augmented[pivot] = augmented[column];
            augmented[column] = swap;
            for (var row = 0; row < size; row++) {
                if (row != column) {
                    var factor = augmented[row][column] / augmented[column][column];
                    for (var k = column; k <= size; k++) {
                        augmented[row][k] -= factor * augmented[column][k];
                    }
                }
            }
        }
        var solution = new double[size];
        for (var row = 0; row < size; row++) {
            solution[row] = augmented[row][size] / augmented[row][row];
        }
        return solution;
    }

    /**
     * Reads a settling second and then six windows of a quarter of a second, correlates them only then, so the
     * correlation of a cold JVM takes no time from the threads that play, and checks the tap's reports. A scheduling
     * hiccup of the runner may break a window; a broken tap fails them all. The report gives each window's correlation,
     * rms and lag (a window follows the one before it at the window's length on, unless frames were lost between them),
     * where the stream breaks, how long the reads took (a burst of queued audio reads faster than the stream plays) and
     * how much audio the device took from the playback meanwhile (less when the device stalled), to a period, and the
     * tap's overruns and the playback's underruns before and while the windows were read.
     */
    private static void assertCaptures(AudioCaptureSession tap, AudioPlaybackSession player, String label)
            throws CaptureException, InterruptedException {
        var rate = tap.sampleRate();
        var channels = tap.channels();
        var window = rate / 4;
        var overrunsBefore = tap.overruns();
        var underrunsBefore = player.underruns();
        var written = WRITTEN.get(player);
        var takenBefore = written.get() - player.queued();
        var restartsBefore = CoreAudioStream.restarts();
        var realignsBefore = CoreAudioStream.realigns();
        var started = System.nanoTime();
        var settle = new float[rate * channels];
        assertEquals(rate, tap.read(settle, 0, rate));
        var windows = new float[6][window * channels];
        for (var samples : windows) {
            assertEquals(window, tap.read(samples, 0, window));
        }
        var readMillis = (System.nanoTime() - started) / 1_000_000;
        var takenMillis = (written.get() - player.queued() - takenBefore) * 1_000 / player.sampleRate();
        var overruns = tap.overruns() - overrunsBefore;
        var underruns = player.underruns() - underrunsBefore;
        var monoWindows = new float[windows.length][];
        var matches = new Match[windows.length];
        var best = 0.0;
        var loudest = 0.0;
        var each = new StringBuilder();
        for (var i = 0; i < windows.length; i++) {
            monoWindows[i] = mono(windows[i], channels);
            matches[i] = match(monoWindows[i], rate);
            var level = rms(monoWindows[i]);
            each.append(each.isEmpty() ? "" : ", ").append(String.format(Locale.ROOT, "%.4f/%.4f/%.4f",
                    matches[i].correlation(), level, matches[i].lag()));
            if (matches[i].correlation() > best) {
                best = matches[i].correlation();
                loudest = level;
            }
        }
        var trace = CoreAudioTap.trace(tap);
        var report = label + " of " + tap.device().name() + ": " + rate + " Hz, " + channels + " channels, correlation "
                     + best + ", rms " + loudest + "; windows (correlation/rms/lag) " + each + "; "
                     + whereBroken(mono(settle, channels), monoWindows, matches, rate) + "; "
                     + recovery(mono(settle, channels), monoWindows, matches, rate) + "; "
                     + (window * windows.length + rate) * 1_000L / rate + " ms of stream read in " + readMillis
                     + " ms, while the playback took " + takenMillis + " ms of audio from its queue; tap overruns "
                     + overrunsBefore + " before the reads and " + overruns + " during them, playback underruns "
                     + underrunsBefore + " before and " + underruns + " during, playback restarts "
                     + (CoreAudioStream.restarts() - restartsBefore) + " during the reads and " + restartsBefore
                     + " before in this JVM, of which a tap asked for " + (CoreAudioStream.realigns() - realignsBefore) + " during the reads"
                     + "; after the correlation latency " + tap.latencyMicros() + " us, delay "
                     + tap.delayMicros() + " us, overruns " + tap.overruns() + (trace.isEmpty() ? "" : "; " + trace);
        reports.accept(report);
        assertTrue(best >= 0.999, report);
        assertTrue(loudest > 0.1 && loudest < 0.4, report);
        assertTrue(tap.timestampMicros() > 0);
        assertTrue(tap.delayMicros() >= 0 && tap.delayMicros() < 10_000_000, "delay " + tap.delayMicros());
        assertAdvances(tap, new float[window * channels], window);
    }

    /** The stamps come from the callback's host time, so they advance with the frames read unless frames were dropped. */
    private static void assertAdvances(AudioCaptureSession tap, float[] captured, int window) throws CaptureException,
            InterruptedException {
        var overruns = tap.overruns();
        assertEquals(window, tap.read(captured, 0, window));
        var first = tap.timestampMicros();
        assertEquals(window, tap.read(captured, 0, window));
        var advance = tap.timestampMicros() - first;
        var expected = window * 1_000_000L / tap.sampleRate();
        System.out.println("timestamps advance " + advance + " us over " + expected + " us of frames");
        if (tap.overruns() == overruns) {
            assertTrue(Math.abs(advance - expected) < 50_000, "advance " + advance + " over " + expected);
        }
    }

    private static void setPermission(String script, int decision) throws IOException, InterruptedException {
        var process = new ProcessBuilder("bash", script, Integer.toString(decision)).inheritIO().start();
        assertEquals(0, process.waitFor(), "the permission script failed");
    }

    @Test
    @DisplayName("captures the played signal with correlation of at least 0.999, each channel its own")
    void correlation() throws CaptureException, InterruptedException {
        var device = output();
        var playOptions = AudioStreamOptions.builder().bufferDuration(Duration.ofSeconds(1)).build();
        var tapOptions = AudioStreamOptions.builder().bufferDuration(Duration.ofSeconds(4)).build();
        try (var player = AudioDevices.openPlayback(device, playOptions);
             var tap = AudioDevices.openLoopback(device, tapOptions)) {
            assertSame(device, tap.device());
            assertEquals(player.sampleRate(), tap.sampleRate(), "the tap runs at the device's rate");
            assertEquals(player.channels(), tap.channels(), "the tap has the device's channels");
            var writer = play(player, true);
            try {
                assertCaptures(tap, player, "tap");
                var frames = tap.sampleRate() / 4;
                var captured = new float[frames * tap.channels()];
                assertEquals(frames, tap.read(captured, 0, frames));
                var sum = 0.0;
                var left = 0.0;
                for (var i = 0; i < frames; i++) {
                    var l = captured[i * tap.channels()];
                    sum += Math.abs(l + captured[i * tap.channels() + 1]);
                    left += Math.abs(l);
                }
                assertTrue(sum < 0.01 * left, "the second channel is the first one inverted: " + sum + " over " + left);
            } finally {
                writer.interrupt();
                player.close();
                writer.join(2_000);
            }
        }
    }

    @Test
    @DisplayName("delivers the signal at 16 kHz mono through the rate and channel conversion")
    void converted() throws CaptureException, InterruptedException {
        var device = output();
        var tapOptions = AudioStreamOptions.forVoice().toBuilder().bufferDuration(Duration.ofSeconds(4)).build();
        try (var player = AudioDevices.openPlayback(device, AudioStreamOptions.builder().bufferDuration(Duration.ofSeconds(1)).build());
             var tap = AudioDevices.openLoopback(device, tapOptions)) {
            assertEquals(16_000, tap.sampleRate());
            assertEquals(1, tap.channels());
            var writer = play(player);
            try {
                assertCaptures(tap, player, "converted tap");
            } finally {
                writer.interrupt();
                player.close();
                writer.join(2_000);
            }
        }
    }

    @Test
    @DisplayName("the process loopback of this process captures what it plays on the default output; without it, not")
    void processLoopback() throws CaptureException, InterruptedException {
        var device = AudioDevices.defaultOutput();
        Skip.unlessDevice(device.isPresent(), "audio-output", "no default output");
        var self = ProcessHandle.current();
        var tapOptions = AudioStreamOptions.builder().bufferDuration(Duration.ofSeconds(4)).build();
        try (var player = AudioDevices.openPlayback(device.get(), AudioStreamOptions.builder().bufferDuration(Duration.ofSeconds(1)).build())) {
            var writer = play(player);
            try {
                try (var tap = AudioDevices.openProcessLoopback(self, ProcessLoopbackMode.INCLUDE_TREE, tapOptions)) {
                    assertEquals("process-loopback:include:" + self.pid(), tap.device().id());
                    assertCaptures(tap, player, "process loopback of this process");
                }
                try (var tap = AudioDevices.openProcessLoopback(self, ProcessLoopbackMode.EXCLUDE_TREE, tapOptions)) {
                    // the tap delivers nothing while no other process plays, so the wait for its frames is bounded
                    var window = tap.sampleRate() / 2;
                    var deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
                    while (tap.available() < window && System.nanoTime() < deadline) {
                        Thread.sleep(20);
                    }
                    var frames = Math.min(window, tap.available());
                    var captured = new float[frames * tap.channels()];
                    if (frames > 0) {
                        assertEquals(frames, tap.read(captured, 0, frames));
                    }
                    // a few milliseconds of other sound may match any signal
                    var correlation = frames < tap.sampleRate() / 10 ? 0
                            : match(mono(captured, tap.channels()), tap.sampleRate()).correlation();
                    System.out.println("process loopback without this process: " + frames + " frames, correlation " + correlation);
                    assertTrue(correlation < 0.3, "the signal of this process is left out: " + correlation);
                }
            } finally {
                writer.interrupt();
                player.close();
                writer.join(2_000);
            }
        }
    }

    /** Plays a WAV file on the default output from another process. */
    private static final Path AFPLAY = Path.of("/usr/bin/afplay");

    /** The frequency of the tone the other process plays, in hertz: far from the test signal's. */
    private static final double TONE = 1_009;

    /**
     * Writes a 16-bit stereo WAV file of the tone, sounding for {@code onMillis} and then exactly zero for
     * {@code offMillis}, over and over, or always when {@code offMillis} is 0.
     */
    private static void writeTone(Path file, int rate, int seconds, int onMillis, int offMillis) throws IOException {
        var frames = rate * seconds;
        var on = rate * onMillis / 1_000;
        var cycle = on + rate * offMillis / 1_000;
        var data = ByteBuffer.allocate(44 + frames * 4).order(ByteOrder.LITTLE_ENDIAN);
        data.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + frames * 4).put("WAVE".getBytes(StandardCharsets.US_ASCII));
        data.put("fmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 2).putInt(rate)
                .putInt(rate * 4).putShort((short) 4).putShort((short) 16);
        data.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(frames * 4);
        for (var i = 0; i < frames; i++) {
            var sounding = offMillis == 0 || i % cycle < on;
            var value = sounding ? (short) Math.round(0.3 * 32_767 * Math.sin(2 * Math.PI * TONE * i / rate)) : 0;
            data.putShort(value).putShort(value);
        }
        Files.write(file, data.array());
    }

    /** Reads what the tap delivers for a time without waiting past it, interleaved. */
    private static float[] listen(AudioCaptureSession tap, Duration duration) throws CaptureException, InterruptedException {
        var channels = tap.channels();
        var captured = new float[(int) ((duration.toMillis() + 1_000) * tap.sampleRate() / 1_000) * channels];
        var frames = 0;
        var deadline = System.nanoTime() + duration.toNanos();
        while (System.nanoTime() < deadline) {
            var available = Math.min(tap.available(), captured.length / channels - frames);
            if (available <= 0) {
                Thread.sleep(10);
                continue;
            }
            var read = tap.read(captured, frames * channels, available);
            if (read < 0) {
                break;
            }
            frames += read;
        }
        return Arrays.copyOf(captured, frames * channels);
    }

    /** Counts the windows of a tenth of a second of the first channel that hold the tone, loud and alone. */
    private static int toneWindows(float[] interleaved, int channels, int rate) {
        var window = rate / 10;
        var count = 0;
        for (var start = 0; (start + window) * channels <= interleaved.length; start += window) {
            var mono = new float[window];
            for (var i = 0; i < window; i++) {
                mono[i] = interleaved[(start + i) * channels];
            }
            var coefficient = 2 * Math.cos(2 * Math.PI * TONE / rate);
            double s1 = 0;
            double s2 = 0;
            for (var sample : mono) {
                var s0 = sample + coefficient * s1 - s2;
                s2 = s1;
                s1 = s0;
            }
            var energy = rms(mono) * rms(mono) * window;
            var ratio = energy == 0 ? 0 : 2 * (s1 * s1 + s2 * s2 - coefficient * s1 * s2) / (window * energy);
            if (rms(mono) > 0.05 && ratio > 0.9) {
                count++;
            }
        }
        return count;
    }

    /**
     * Starts a shell that waits for a line on its standard input and then plays a file through a child, so the root
     * of the tree and its player open audio only once asked.
     */
    private static Process waitingPlayer(Path wav) throws IOException {
        return new ProcessBuilder("/bin/sh", "-c", "read line; /usr/bin/afplay \"$1\"; true", "sh", wav.toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    private static void stopTree(Process process) throws InterruptedException {
        process.descendants().forEach(ProcessHandle::destroy);
        process.destroy();
        process.waitFor();
    }

    @Test
    @DisplayName("the process loopback of a tree records a child that opens audio after the session opened")
    void processLoopbackFollowsTree(@TempDir Path directory) throws IOException, CaptureException, InterruptedException {
        Skip.unless(Files.isExecutable(AFPLAY), "env:afplay", "afplay plays the sound of another process");
        Skip.unlessDevice(AudioDevices.defaultOutput().isPresent(), "audio-output", "no default output");
        var wav = directory.resolve("tone.wav");
        var player = waitingPlayer(wav);
        try (var tap = AudioDevices.openProcessLoopback(player.toHandle(), ProcessLoopbackMode.INCLUDE_TREE,
                AudioStreamOptions.builder().bufferDuration(Duration.ofSeconds(4)).build())) {
            writeTone(wav, tap.sampleRate(), 3, 1_000, 0);
            player.getOutputStream().write('\n');
            player.getOutputStream().flush();
            var captured = listen(tap, Duration.ofSeconds(4));
            var windows = toneWindows(captured, tap.channels(), tap.sampleRate());
            var trace = CoreAudioTap.trace(tap);
            var report = "process loopback of a tree whose child plays after the open: " + captured.length / tap.channels()
                         + " frames, " + windows + " windows of a tenth of a second hold the child's tone" + (trace.isEmpty() ? "" : "; " + trace);
            reports.accept(report);
            assertTrue(windows >= 10, report);
        } finally {
            stopTree(player);
        }
    }

    @Test
    @DisplayName("the process loopback without a tree leaves out a child that opens audio after the session opened")
    void processLoopbackLeavesOutTree(@TempDir Path directory) throws IOException, CaptureException, InterruptedException {
        Skip.unless(Files.isExecutable(AFPLAY), "env:afplay", "afplay plays the sound of another process");
        Skip.unlessDevice(AudioDevices.defaultOutput().isPresent(), "audio-output", "no default output");
        var wav = directory.resolve("tone.wav");
        var player = waitingPlayer(wav);
        try (var tap = AudioDevices.openProcessLoopback(player.toHandle(), ProcessLoopbackMode.EXCLUDE_TREE,
                AudioStreamOptions.builder().bufferDuration(Duration.ofSeconds(4)).build())) {
            writeTone(wav, tap.sampleRate(), 3, 1_000, 0);
            player.getOutputStream().write('\n');
            player.getOutputStream().flush();
            var captured = listen(tap, Duration.ofSeconds(4));
            var frames = captured.length / tap.channels();
            var windows = toneWindows(captured, tap.channels(), tap.sampleRate());
            var trace = CoreAudioTap.trace(tap);
            var report = "process loopback without a tree whose child plays after the open: " + frames + " frames, " + windows
                         + " windows of a tenth of a second hold the child's tone" + (trace.isEmpty() ? "" : "; " + trace);
            reports.accept(report);
            // a tap delivers nothing while only processes it leaves out play, so a tap that leaves the child out
            // records little or nothing (a window or two may come before it learns of the child), while a tap that
            // misses the child records its three seconds whole
            assertTrue(windows < 3, report);
        } finally {
            stopTree(player);
        }
    }

    @Test
    @DisplayName("a tone gated with digital silence from another process rebuilds the tap at most three times")
    void gatedTone(@TempDir Path directory) throws IOException, CaptureException, InterruptedException {
        Skip.unless(Files.isExecutable(AFPLAY), "env:afplay", "afplay plays the sound of another process");
        var device = AudioDevices.defaultOutput();
        Skip.unlessDevice(device.isPresent(), "audio-output", "no default output");
        var wav = directory.resolve("gated.wav");
        var rebuildsBefore = CoreAudioTap.tailRebuilds();
        try (var tap = AudioDevices.openLoopback(device.get(), AudioStreamOptions.builder().bufferDuration(Duration.ofSeconds(4)).build())) {
            writeTone(wav, tap.sampleRate(), 5, 30, 20);
            var player = new ProcessBuilder(AFPLAY.toString(), wav.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            try {
                var captured = listen(tap, Duration.ofSeconds(5));
                var channels = tap.channels();
                var frames = captured.length / channels;
                var loud = 0;
                var zeros = 0;
                var longestZeros = 0;
                for (var i = 0; i < frames; i++) {
                    var silent = true;
                    for (var c = 0; c < channels; c++) {
                        silent &= captured[i * channels + c] == 0f;
                    }
                    zeros = silent ? zeros + 1 : 0;
                    longestZeros = Math.max(longestZeros, zeros);
                    loud += Math.abs(captured[i * channels]) > 0.1f ? 1 : 0;
                }
                var rebuilds = CoreAudioTap.tailRebuilds() - rebuildsBefore;
                var trace = CoreAudioTap.trace(tap);
                var report = "tap of a tone gated 30 ms on, 20 ms off, from another process: " + frames + " frames in blocks of "
                             + tap.periodFrames() + ", " + loud + " loud, longest run of exact zeros " + longestZeros + " frames, "
                             + rebuilds + " rebuilds after zero tails" + (trace.isEmpty() ? "" : "; " + trace);
                reports.accept(report);
                assertTrue(loud >= tap.sampleRate(), "the tap hears the tone: " + report);
                assertTrue(longestZeros >= tap.sampleRate() / 100, "the gaps reach the tap as exact zeros: " + report);
                // the zero-tail heuristic takes gated digital silence for a broken tap, as the README states: the
                // rebuilds are bounded by its back-off
                assertTrue(rebuilds <= 3, report);
            } finally {
                stopTree(player);
            }
        }
    }

    @Test
    @DisplayName("the volume and mute of the loopback output are read back as set, and restored")
    void volumeAndMute() throws CaptureException {
        var device = output();
        float volume;
        try {
            volume = AudioDevices.volume(device);
        } catch (CaptureException.Unsupported unsupported) {
            Skip.unlessDevice(false, "audio-volume", device.name() + " has no volume control: " + unsupported.getMessage());
            return;
        }
        try {
            for (var level : new float[]{0.25f, 0.5f, 1f}) {
                AudioDevices.setVolume(device, level);
                assertEquals(level, AudioDevices.volume(device), 0.01, device.name() + " volume");
            }
        } finally {
            AudioDevices.setVolume(device, volume);
        }
    }

    @Test
    @DisplayName("opened on an idle device, captures what starts playing afterwards")
    void startsIdle() throws CaptureException, InterruptedException {
        var device = output();
        try (var tap = AudioDevices.openLoopback(device, AudioStreamOptions.builder().bufferDuration(Duration.ofSeconds(4)).build())) {
            Thread.sleep(500);
            try (var player = AudioDevices.openPlayback(device, AudioStreamOptions.builder().bufferDuration(Duration.ofSeconds(1)).build())) {
                var writer = play(player);
                try {
                    assertCaptures(tap, player, "tap opened idle");
                } finally {
                    writer.interrupt();
                    player.close();
                    writer.join(2_000);
                }
            }
        }
    }

    @Test
    @DisplayName("delivers silence while a client keeps the device running without playing anything")
    void silence() throws CaptureException, InterruptedException {
        var device = output();
        try (var player = AudioDevices.openPlayback(device, AudioStreamOptions.builder().bufferDuration(Duration.ofSeconds(1)).build());
             var tap = AudioDevices.openLoopback(device, AudioStreamOptions.forVoice())) {
            var writer = playSilence(player);
            try {
                var captured = new float[8_000];
                assertEquals(8_000, tap.read(captured, 0, 8_000));
                var peak = 0f;
                for (var sample : captured) {
                    peak = Math.max(peak, Math.abs(sample));
                }
                assertTrue(peak < 0.01f, "peak " + peak);
            } finally {
                writer.interrupt();
                player.close();
                writer.join(2_000);
            }
        }
    }

    @Test
    @DisplayName("is reported as denied access, naming the permission, once the user has refused it")
    void refused() throws IOException, CaptureException, InterruptedException {
        var script = Skip.setting("smalt.test.tapPermissionScript", "SMALT_TEST_TAP_PERMISSION_SCRIPT");
        Skip.unless(!script.isEmpty(), "opt-in:capture-tap-refused",
                "set smalt.test.tapPermissionScript to a script that writes the permission decision");
        var device = output();
        setPermission(script, 0);
        try {
            assertEquals(CoreAudio.TAP_PERMISSION_DENIED, CoreAudio.tapPermission());
            var failure = assertThrows(CaptureException.AccessDenied.class, () -> AudioDevices.openLoopback(device));
            assertTrue(failure.getMessage().contains("System Audio Recording"), failure.getMessage());
        } finally {
            setPermission(script, 2);
        }
        assertEquals(0, CoreAudio.tapPermission());
    }

    @Test
    @DisplayName("keeps the session's rate and signal across a change of the device's rate")
    void rateChange() throws CaptureException, InterruptedException {
        var device = output();
        var object = CoreAudioDevices.resolve(device.id());
        var previous = (int) Math.round(CoreAudio.doubleProperty(object, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL, 0));
        var other = previous == 44_100 ? 48_000 : 44_100;
        try (var player = AudioDevices.openPlayback(device, AudioStreamOptions.builder().bufferDuration(Duration.ofSeconds(1)).build());
             var tap = AudioDevices.openLoopback(device, AudioStreamOptions.builder().bufferDuration(Duration.ofSeconds(4)).build())) {
            assertEquals(previous, tap.sampleRate());
            var writer = play(player);
            try {
                assertEquals(0, CoreAudio.setDoubleProperty(object, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL, other));
                Thread.sleep(1_000);
                assertEquals(previous, tap.sampleRate());
                assertCaptures(tap, player, "tap across a rate change");
            } finally {
                writer.interrupt();
                player.close();
                writer.join(2_000);
                CoreAudio.setDoubleProperty(object, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL, previous);
                Thread.sleep(500);
            }
        }
    }

    @Test
    @DisplayName("hears what this process plays to the device exclusively")
    void beside() throws CaptureException, InterruptedException {
        var device = output();
        var exclusive = AudioStreamOptions.builder().shareMode(AudioShareMode.EXCLUSIVE).bufferDuration(Duration.ofSeconds(1)).build();
        try (var player = AudioDevices.openPlayback(device, exclusive);
             var tap = AudioDevices.openLoopback(device, AudioStreamOptions.builder().bufferDuration(Duration.ofSeconds(4)).build())) {
            var writer = play(player);
            try {
                assertCaptures(tap, player, "tap beside an exclusive playback");
            } finally {
                writer.interrupt();
                player.close();
                writer.join(2_000);
            }
        }
    }

    @Test
    @DisplayName("two taps of one device capture side by side")
    void twoTaps() throws CaptureException, InterruptedException {
        var device = output();
        var options = AudioStreamOptions.builder().bufferDuration(Duration.ofSeconds(4)).build();
        try (var player = AudioDevices.openPlayback(device, AudioStreamOptions.builder().bufferDuration(Duration.ofSeconds(1)).build());
             var first = AudioDevices.openLoopback(device, options);
             var second = AudioDevices.openLoopback(device, options)) {
            var writer = play(player);
            try {
                assertCaptures(first, player, "first tap");
                assertCaptures(second, player, "second tap");
            } finally {
                writer.interrupt();
                player.close();
                writer.join(2_000);
            }
        }
    }

    @Test
    @DisplayName("refuses the exclusive mode")
    void exclusive() {
        var options = AudioStreamOptions.builder().shareMode(AudioShareMode.EXCLUSIVE).build();
        assertThrows(CaptureException.Unsupported.class, () -> AudioDevices.openLoopback(output(), options));
    }

    @Test
    @DisplayName("fails on a device that does not exist")
    void missingDevice() {
        var ghost = new AudioDevice.Output("no-such-device-uid", "ghost", false,
                List.of(new AudioDeviceFormat(48_000, 2, AudioSampleFormat.FLOAT32)));
        assertThrows(CaptureException.DeviceUnavailable.class, () -> AudioDevices.openLoopback(ghost));
    }

    @Test
    @DisplayName("leaves no device behind, reopens repeatedly, and ends a blocked read on close")
    void lifecycle() throws CaptureException, InterruptedException {
        var device = output();
        var before = AudioDevices.inputs().size() + AudioDevices.outputs().size();
        var events = new CopyOnWriteArrayList<AudioDeviceEvent>();
        AudioDeviceListener listener = events::add;
        AudioDevices.addListener(listener);
        try (var player = AudioDevices.openPlayback(device, AudioStreamOptions.builder().bufferDuration(Duration.ofSeconds(1)).build())) {
            var writer = playSilence(player);
            try {
                for (var i = 0; i < 5; i++) {
                    var tap = AudioDevices.openLoopback(device, AudioStreamOptions.forVoice());
                    var frame = new float[160];
                    assertEquals(160, tap.read(frame, 0, 160));
                    assertFalse(AudioDevices.inputs().stream().anyMatch(input -> input.id().startsWith(CoreAudioTap.NAME_PREFIX)),
                            "the aggregate is not listed");
                    assertFalse(AudioDevices.outputs().stream().anyMatch(other -> other.id().startsWith(CoreAudioTap.NAME_PREFIX)),
                            "the aggregate is not listed");
                    tap.close();
                    tap.close();
                    assertNull(tap.read());
                }
            } finally {
                writer.interrupt();
                player.close();
                writer.join(2_000);
            }
        }
        assertEquals(before, AudioDevices.inputs().size() + AudioDevices.outputs().size());
        Thread.sleep(500);
        AudioDevices.removeListener(listener);
        assertFalse(events.stream().anyMatch(event -> event.toString().contains(CoreAudioTap.NAME_PREFIX)), "no listener hears of the aggregate: " + events);
        var tap = AudioDevices.openLoopback(device, AudioStreamOptions.forVoice());
        var reader = Thread.ofPlatform().daemon().start(() -> {
            var frame = new float[160];
            try {
                while (tap.read(frame, 0, 160) == 160) {
                    Thread.onSpinWait();
                }
            } catch (InterruptedException exception) {
                // stopped
            } catch (CaptureException exception) {
                throw new AssertionError(exception);
            }
        });
        Thread.sleep(200);
        tap.close();
        reader.join(5_000);
        assertFalse(reader.isAlive(), "close ends the read");
    }
}
