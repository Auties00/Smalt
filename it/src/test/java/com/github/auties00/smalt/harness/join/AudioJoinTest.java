package com.github.auties00.smalt.harness.join;

import com.github.auties00.smalt.audio.AudioDecoders;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.harness.join.AudioFaults.Kind;
import com.github.auties00.smalt.harness.join.AudioFaults.Output;
import com.github.auties00.smalt.harness.join.AudioStreams.Recovery;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.track.Packet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/** Starts every kind of audio stream anywhere and loses, cuts and damages its packets. */
@Tag("harness")
@Tag("harness-join")
@DisplayName("Start anywhere, lose anything: audio decoders")
class AudioJoinTest {
    // How many packets a fault is tried on.
    private static final int PLACES = 12;

    // The seed of the damaged bytes.
    private static final int SEED = 20_261_223;

    // The length the errors of converging codecs are compared over, in seconds.
    private static final double WINDOW = 1;

    // How much more error Smalt may have than the outside decoder has after the same fault, or than the two have
    // between their uncut decodes. Where both draw noise, each from a generator of its own, these errors are random:
    // 3 dB is far outside of what two draws of thousands of samples differ by, and below what is heard.
    private static final double MARGIN = 2;

    // The same for a single place: how far one replacement is from what was lost is a matter of luck for both decoders,
    // so that only the errors of all places together are held to the margin above.
    private static final double SINGLE = 10;

    // The error of a sample below which none counts: half a step of 16 bits, the finest any of these codecs is fed.
    private static final double FLOOR = 0x1p-16;

    // The error of a decoder of limited accuracy, by ISO/IEC 11172-4 and 14496-4: an RMS of 2^-11 / sqrt(12) of full
    // scale.
    private static final double ACCURACY = 0x1p-11 / Math.sqrt(12);

    @TestFactory
    @DisplayName("a decoder that starts late is right again after the pre-roll of the format")
    Stream<DynamicTest> late() throws Exception {
        return test("audio-late", (stream, run) -> {
            var tally = new Tally();
            for (var index : places(stream)) {
                var output = stream.decode(stream.packets, AudioFaults.all(stream.packets.size()), index);
                recovered(run, tally, stream, "start at " + index, output, index, 0,
                        stream.packets.subList(index, stream.packets.size()), true);
            }
            tally.state(run);
        });
    }

    @TestFactory
    @DisplayName("a decoder that skips or conceals a lost packet is right again after the pre-roll of the format")
    Stream<DynamicTest> lost() throws Exception {
        return test("audio-lost", (stream, run) -> {
            var tally = new Tally();
            boolean conceals;
            boolean integers;
            try (var decoder = AudioDecoders.create(stream.track)) {
                conceals = decoder.supportsConcealment();
                integers = decoder.supportsIntegerOutput();
            }
            run.measure("conceals", conceals);
            for (var index : places(stream)) {
                var left = new ArrayList<>(stream.packets);
                left.remove((int) index);
                var kinds = AudioFaults.all(stream.packets.size());
                kinds[index] = Kind.MISSING;
                recovered(run, tally, stream, "lost " + index, stream.decode(stream.packets, kinds, 0), index + 1, 0,
                        left, true);
                if (!conceals || stream.whole.frames(index) == 0) {
                    continue;
                }
                kinds[index] = Kind.CONCEALED;
                var output = stream.decode(stream.packets, kinds, 0);
                tally.expect("concealed.length", output.concealed()[index] == output.frames(index), () -> "lost "
                        + index + ": conceal() promises " + output.concealed()[index] + " samples, the polls give "
                        + output.frames(index));
                tally.expect("concealed.rejected", !output.rejected()[index], () -> "conceal() fails at " + index);
                // the decoders of independent packets blend the float samples after a loss with the replacement, over
                // less than one packet, which their documentation says; the integers are checked where there are any
                recovered(run, tally, stream, "concealed " + index, output, index + 1,
                        stream.sound.recovery() == Recovery.INDEPENDENT ? blended(stream, index + 1) : 0,
                        stream.lost(index), stream.sound.loss() != null);
                if (integers) {
                    tally.expect("concealed.integers", integers(stream, index), () -> "the integer samples after a "
                            + "concealed packet " + index + " are not those of the stream");
                }
            }
            tally.state(run);
        });
    }

    @TestFactory
    @DisplayName("a packet cut short is reported, and the output is right again after the pre-roll of the format")
    Stream<DynamicTest> cutShort() throws Exception {
        return changed("audio-short", data -> Arrays.copyOf(data, Math.max(1, data.length / 2)));
    }

    @TestFactory
    @DisplayName("a damaged packet is reported, and the output is right again after the pre-roll of the format")
    Stream<DynamicTest> damaged() throws Exception {
        return changed("audio-damaged", data -> {
            var random = new Random(SEED + data.length);
            var copy = data.clone();
            for (var i = data.length / 2; i < Math.min(data.length, data.length / 2 + 16); i++) {
                copy[i] ^= (byte) (1 + random.nextInt(255));
            }
            return copy;
        });
    }

    private static Stream<DynamicTest> changed(String operation, UnaryOperator<byte[]> change) throws Exception {
        return test(operation, (stream, run) -> {
            var tally = new Tally();
            for (var index : places(stream)) {
                var packets = new ArrayList<>(stream.packets);
                packets.set(index, packets.get(index).withData(change.apply(packets.get(index).data())));
                var output = stream.decode(packets, AudioFaults.all(packets.size()), 0);
                if (!output.rejected()[index] && !stream.same(output, index)) {
                    // samples that are not the stream's, given out as if they were
                    var complaints = stream.complaints(packets);
                    tally.expect(complaints.isEmpty() ? "reported.undetectable" : "reported", false, () -> "packet "
                            + index + " gives " + output.frames(index) + " other samples and no failure"
                            + complaints.lines().findFirst().map(line -> ", ffmpeg says " + line).orElse(""));
                } else {
                    tally.expect("reported", true, () -> "");
                }
                // where the outside decoder gives nothing for the packet and Smalt conceals it, both must conceal
                var heard = stream.sound.loss() != null && output.frames(index) > 0
                        && !stream.complaints(packets).isEmpty() ? stream.lost(index) : packets;
                recovered(run, tally, stream, "changed " + index, output, index + 1, 0, heard, false);
            }
            tally.state(run);
        });
    }

    private interface Body {
        void run(AudioFaults stream, CaseRun run) throws Exception;
    }

    private static Stream<DynamicTest> test(String operation, Body body) throws Exception {
        return Check.of(AudioJoinTest.class).cases(operation, AudioStreams.cases(), (sound, run) -> {
            var stream = AudioFaults.read(sound, Corpus.file(sound.recipe()));
            run.measure("packets", stream.packets.size());
            uncut(run, stream);
            body.run(stream, run);
        });
    }

    // Packets spread over the stream, far enough from its end for the pre-roll and something after it.
    private static List<Integer> places(AudioFaults stream) {
        var last = stream.packets.size() * 2 / 3;
        var out = new ArrayList<Integer>();
        for (var i = 1; i <= PLACES; i++) {
            var index = Math.max(1, last * i / PLACES);
            if (!out.contains(index)) {
                out.add(index);
            }
        }
        return out;
    }

    // States that the decode from the start is that of the outside decoder, as far as the format defines it.
    private static void uncut(CaseRun run, AudioFaults stream) throws Exception {
        var rejected = 0;
        for (var packet : stream.whole.rejected()) {
            rejected += packet ? 1 : 0;
        }
        run.expect("uncut.clean", rejected == 0 && stream.whole.finite(), rejected + " packets rejected, finite "
                + stream.whole.finite());
        var ours = AudioFaults.tail(stream.whole, 0);
        var theirs = stream.judge(run, stream.packets);
        var lag = lag(ours, theirs);
        var error = Math.sqrt(error(ours, Math.max(0, lag), theirs, Math.max(0, -lag), Integer.MAX_VALUE));
        stream.difference = error * error;
        run.measure("uncut.lag", lag);
        run.measure("uncut.rms", error);
        switch (stream.sound.recovery()) {
            case INDEPENDENT -> run.expect("uncut.reference", error == 0, "an RMS difference of " + error
                    + " from ffmpeg for a lossless codec");
            case EXACT -> run.expect("uncut.reference", error <= ACCURACY, "an RMS difference of " + error
                    + " from ffmpeg, " + ACCURACY + " allowed");
            // the noise of these is not defined, so the signal must stand out of the difference: 0 dB is no likeness
            case CONVERGING -> run.expect("uncut.reference", error < rms(theirs) / 2, "an RMS difference of " + error
                    + " from ffmpeg, whose signal has " + rms(theirs));
        }
    }

    // Finds how many samples more one output has at its start, from what the containers and decoders trim.
    private static int lag(float[][] ours, float[][] theirs) {
        var best = 0;
        var least = Double.MAX_VALUE;
        for (var lag = -4096; lag <= 4096; lag++) {
            // well inside, past any fade at the start
            var error = error(ours, 12_000 + Math.max(0, lag), theirs, 12_000 + Math.max(0, -lag), 2000);
            if (error < least) {
                least = error;
                best = lag;
            }
        }
        return best;
    }

    private static double rms(float[][] samples) {
        return Math.sqrt(error(samples, 0, new float[samples.length][samples[0].length], 0, Integer.MAX_VALUE));
    }

    // Returns the mean square of the difference of two outputs from two positions on.
    private static double error(float[][] left, int leftStart, float[][] right, int rightStart, int most) {
        var length = Math.min(most, Math.min(left[0].length - leftStart, right[0].length - rightStart));
        if (left.length != right.length || length <= 0) {
            throw new IllegalStateException("nothing to compare: " + left.length + " and " + right.length
                    + " channels, " + length + " samples");
        }
        var sum = 0.0;
        for (var channel = 0; channel < left.length; channel++) {
            for (var i = 0; i < length; i++) {
                var difference = (double) left[channel][leftStart + i] - right[channel][rightStart + i];
                sum += difference * difference;
            }
        }
        return sum / length / left.length;
    }

    // The packets after a concealed one whose float samples may be blended: those of the next 10 ms.
    private static int blended(AudioFaults stream, int from) {
        var count = 0;
        var samples = 0;
        while (samples < stream.track.sampleRate() / 100 && from + count < stream.packets.size()) {
            samples += stream.whole.frames(from + count);
            count++;
        }
        return count;
    }

    // States that the output is right again.
    private static void recovered(CaseRun run, Tally tally, AudioFaults stream, String name, Output output, int from,
                                  int extra, List<Packet> heard, boolean same) throws Exception {
        tally.expect("finite", output.finite(), () -> name + " gives samples that are not finite");
        var first = stream.sound.preroll().first(stream.packets, from) + extra;
        var last = stream.packets.size();
        if (first >= last) {
            // the stream has no later packet that decoding can start from
            run.measure("no.recovery.after", name);
            return;
        }
        var rejected = new ArrayList<Integer>();
        var different = new ArrayList<Integer>();
        for (var i = first; i < last; i++) {
            if (output.rejected()[i]) {
                rejected.add(i);
            } else if (output.frames(i) != stream.whole.frames(i)
                    || stream.sound.recovery() != Recovery.CONVERGING && !stream.same(output, i)) {
                different.add(i);
            }
        }
        tally.expect("recovered.accepted", rejected.isEmpty(), () -> name + ": packets rejected after the pre-roll, "
                + first + " on: " + rejected);
        tally.expect(stream.sound.recovery() == Recovery.CONVERGING ? "recovered.length" : "recovered.exact",
                different.isEmpty(), () -> name + ": other output after the pre-roll, " + first + " on: packets "
                        + different);
        if (stream.sound.recovery() != Recovery.CONVERGING || !different.isEmpty()) {
            return;
        }
        var window = (int) (WINDOW * stream.track.sampleRate());
        var whole = AudioFaults.tail(stream.whole, first);
        var error = error(AudioFaults.tail(output, first), 0, whole, 0, window);
        // both outputs of the outside decoder end with the same packet
        var reference = stream.judge(run, stream.packets);
        var joined = stream.judge(run, heard);
        var back = whole[0].length;
        var theirs = error(joined, Math.max(0, joined[0].length - back), reference,
                Math.max(0, reference[0].length - back), window);
        var length = Math.min(back, joined[0].length);
        var apart = error(AudioFaults.tail(output, first), back - length, joined, joined[0].length - length,
                Math.min(window, length));
        // which packets were heard, or that one was lost, is all the same for both decoders unless one of them concealed
        // a packet the other never got, or each made its own of a damaged one
        if (same && (stream.sound.settled() + 1) * window <= length) {
            var skipped = stream.sound.settled() * window;
            var apart = error(AudioFaults.tail(output, first), back - length + skipped, joined,
                    joined[0].length - length + skipped, window);
            var most = MARGIN * stream.difference + FLOOR * FLOOR;
            tally.expect("recovered.alike", apart <= most, () -> ("%s: an RMS difference of %.2e from an outside "
                    + "decoder after the same fault, %.2e allowed").formatted(name, Math.sqrt(apart), Math.sqrt(most)));
        }
        var measure = Math.max(theirs, stream.difference);
        var sums = tally.sums(name.substring(0, name.indexOf(' ')));
        sums[0] += error;
        sums[1] += MARGIN * measure + FLOOR * FLOOR;
        var allowed = SINGLE * measure + FLOOR * FLOOR;
        tally.expect("recovered.close", error <= allowed, () -> ("%s: an RMS error of %.2e after the pre-roll, "
                + "%.2e allowed").formatted(name, Math.sqrt(error), Math.sqrt(allowed)));
    }

    private static boolean integers(AudioFaults stream, int lost) throws Exception {
        try {
            return sameIntegers(stream, lost);
        } catch (MediaException.Malformed corrupt) {
            return false;
        }
    }

    private static boolean sameIntegers(AudioFaults stream, int lost) throws Exception {
        try (var decoder = AudioDecoders.create(stream.track); var clean = AudioDecoders.create(stream.track)) {
            for (var i = 0; i < stream.packets.size(); i++) {
                clean.decode(stream.packets.get(i));
                if (i == lost) {
                    decoder.conceal(stream.whole.frames(i));
                    while (decoder.poll() != null) {
                        // the replacement exists as floats only
                    }
                    while (clean.pollIntegers() != null) {
                        // lost
                    }
                    continue;
                }
                decoder.decode(stream.packets.get(i));
                for (var expected = clean.pollIntegers(); expected != null; expected = clean.pollIntegers()) {
                    var actual = decoder.pollIntegers();
                    if (actual == null || actual.frames() != expected.frames()) {
                        return false;
                    }
                    for (var channel = 0; channel < expected.planes().length; channel++) {
                        if (!Arrays.equals(actual.planes()[channel], 0, actual.frames(), expected.planes()[channel], 0,
                                expected.frames())) {
                            return false;
                        }
                    }
                }
                if (decoder.pollIntegers() != null) {
                    return false;
                }
            }
        }
        return true;
    }
}
