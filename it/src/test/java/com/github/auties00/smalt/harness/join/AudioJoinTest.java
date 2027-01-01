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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/** Starts every kind of audio stream anywhere and loses, cuts and damages its packets. */
@Tag("harness")
@Tag("harness-join")
@DisplayName("Start anywhere, lose anything: audio decoders")
public class AudioJoinTest {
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

    // How much larger than those of the outside decoder within 50 ms the largest error of a sample may be, and the error of
    // 10 ms, and that of all that follows: of 440 faults the most were 1.40, 1.23 and 1.02 (AC-3, E-AC-3, AC-3).
    private static final double SAMPLE = 2;
    private static final double MOMENT = 1.5;
    private static final double REST = 1.2;

    // The error of a sample below which none counts there: two steps of the 13 bits of AMR.
    private static final double STEP = 0x1p-11;

    // The error of a sample below which none counts: half a step of 16 bits, the finest any of these codecs is fed.
    private static final double FLOOR = 0x1p-16;

    // The error of a decoder of limited accuracy, by ISO/IEC 11172-4 and 14496-4: an RMS of 2^-11 / sqrt(12) of full
    // scale.
    private static final double ACCURACY = 0x1p-11 / Math.sqrt(12);

    @TestFactory
    @DisplayName("a decoder that starts late is right again after the pre-roll of the format")
    Stream<DynamicTest> late() throws Exception {
        return test("audio-late", (stream, run) -> late(stream, run, places(stream)));
    }

    private static void late(AudioFaults stream, CaseRun run, List<Integer> places) throws Exception {
        var tally = new Tally();
        for (var index : places) {
            var output = stream.decode(stream.packets, AudioFaults.all(stream.packets.size()), index);
            recovered(run, tally, stream, "start at " + index, output, index, 0,
                    stream.packets.subList(index, stream.packets.size()), true);
        }
        tally.state(run);
    }

    /** {@return the codec and the name of every stream {@link #fault} takes, in its order} */
    public static java.nio.file.Path file(int stream) throws Exception {
        return Corpus.file(AudioStreams.cases().get(stream).input().recipe());
    }

    /** {@return the names of the streams} */
    public static List<String> streams() {
        return AudioStreams.cases().stream().map(input -> input.format() + "/" + input.name()).toList();
    }

    private static final Map<Integer, AudioFaults> SOUNDS = new HashMap<>();

    /**
     * States the rules of this class for one fault of one stream.
     *
     * @param run the run
     * @param stream the index of the stream among {@link #streams}
     * @param change what is done to it; two packets do not change places here
     * @param place where, from 0 for the first packet up to 1
     */
    public static void fault(CaseRun run, int stream, VideoJoinTest.Change change, double place) throws Exception {
        var sound = SOUNDS.get(stream);
        if (sound == null) {
            var input = AudioStreams.cases().get(stream).input();
            sound = AudioFaults.read(input, Corpus.file(input.recipe()));
            SOUNDS.put(stream, sound);
        }
        // what the outside decoder and Smalt differ by without any fault, which the rules allow for; stated every time, so that an
        // input says the same whichever came before it
        uncut(run, sound);
        var places = List.of(Math.max(1, (int) (place * (sound.packets.size() * 2 / 3))));
        switch (change) {
            case LATE -> late(sound, run, places);
            case LOST, SWAPPED -> lost(sound, run, places);
            case SHORT -> changed(sound, run, places, AudioJoinTest::half);
            case DAMAGED -> changed(sound, run, places, AudioJoinTest::damage);
        }
    }

    @TestFactory
    @DisplayName("a decoder that skips or conceals a lost packet is right again after the pre-roll of the format")
    Stream<DynamicTest> lost() throws Exception {
        return test("audio-lost", (stream, run) -> lost(stream, run, places(stream)));
    }

    private static void lost(AudioFaults stream, CaseRun run, List<Integer> places) throws Exception {
        var tally = new Tally();
        boolean conceals;
        boolean integers;
        try (var decoder = AudioDecoders.create(stream.track)) {
            conceals = decoder.supportsConcealment();
            integers = decoder.supportsIntegerOutput();
        }
        run.measure("conceals", conceals);
        for (var index : places) {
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
    }

    @TestFactory
    @DisplayName("a packet cut short is reported, and the output is right again after the pre-roll of the format")
    Stream<DynamicTest> cutShort() throws Exception {
        return changed("audio-short", AudioJoinTest::half);
    }

    private static byte[] half(byte[] data) {
        return Arrays.copyOf(data, Math.max(1, data.length / 2));
    }

    @TestFactory
    @DisplayName("a damaged packet is reported, and the output is right again after the pre-roll of the format")
    Stream<DynamicTest> damaged() throws Exception {
        return changed("audio-damaged", AudioJoinTest::damage);
    }

    private static byte[] damage(byte[] data) {
        var random = new Random(SEED + data.length);
        var copy = data.clone();
        for (var i = data.length / 2; i < Math.min(data.length, data.length / 2 + 16); i++) {
            copy[i] ^= (byte) (1 + random.nextInt(255));
        }
        return copy;
    }

    private static Stream<DynamicTest> changed(String operation, UnaryOperator<byte[]> change) throws Exception {
        return test(operation, (stream, run) -> changed(stream, run, places(stream), change));
    }

    private static void changed(AudioFaults stream, CaseRun run, List<Integer> places, UnaryOperator<byte[]> change)
            throws Exception {
        var tally = new Tally();
        for (var index : places) {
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
        if (!name.startsWith("start")) {
            // what is decoded before the fault cannot be changed by it
            var fault = Integer.parseInt(name.substring(name.indexOf(' ') + 1));
            var changed = IntStream.range(0, fault).filter(i -> !stream.same(output, i)).boxed().toList();
            tally.expect("before", changed.isEmpty(), () -> name + ": other output before it: packets " + changed);
        }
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
        // both decoders have the same history unless one concealed a packet the other never got, or each made its own of
        // a damaged one
        if (same && (stream.sound.settled() + 1) * window <= length) {
            var skipped = stream.sound.settled() * window;
            var apart = error(AudioFaults.tail(output, first), back - length + skipped, joined,
                    joined[0].length - length + skipped, window);
            var most = MARGIN * stream.difference + FLOOR * FLOOR;
            tally.expect("recovered.alike", apart <= most, () -> ("%s: an RMS difference of %.2e from an outside "
                    + "decoder after the same fault, %.2e allowed").formatted(name, Math.sqrt(apart),
                    Math.sqrt(most)));
        }
        var measure = Math.max(theirs, stream.difference);
        var sums = tally.sums(name.substring(0, name.indexOf(' ')));
        sums[0] += error;
        var allowed = SINGLE * measure + FLOOR * FLOOR;
        // of a fault tried at one place there is only the luck of that one
        sums[1] = sums[2]++ == 0 ? allowed : (sums[2] == 2 ? sums[3] : sums[1]) + MARGIN * measure + FLOOR * FLOOR;
        sums[3] = sums[2] == 1 ? MARGIN * measure + FLOOR * FLOOR : sums[3];
        tally.expect("recovered.close", error <= allowed, () -> ("%s: an RMS error of %.2e after the pre-roll, "
                + "%.2e allowed").formatted(name, Math.sqrt(error), Math.sqrt(allowed)));
        // where each made its own of a damaged packet, a coder that predicts from the sound before needs a while longer
        near(tally, stream, name, AudioFaults.tail(output, first), whole, joined, reference, length,
                !same && stream.sound.loss() != null || error > allowed ? window : 0);
        // and it stays right to the end, each second as near as the outside decoder comes in it, and as near to that one,
        // as the noise of a coder may go another way after a fault
        for (var at = window; at + window / 10 < length; at += window) {
            var later = error(AudioFaults.tail(output, first), back - length + at, whole, back - length + at, window);
            var outside = error(joined, joined[0].length - length + at, reference, reference[0].length - length + at, window);
            var limit = SINGLE * Math.max(outside, stream.difference) + FLOOR * FLOOR;
            var second = at / window;
            if (same && second >= stream.sound.settled()) {
                var apart = error(AudioFaults.tail(output, first), back - length + at, joined, joined[0].length - length + at, window);
                var most = MARGIN * stream.difference + FLOOR * FLOOR;
                tally.expect("recovered.later-alike", apart <= most, () -> ("%s: an RMS difference of %.2e from an outside decoder "
                        + "in second %d after the same fault, %.2e allowed").formatted(name, Math.sqrt(apart), second, Math.sqrt(most)));
            }
            tally.expect("recovered.later", later <= limit, () -> ("%s: an RMS error of %.2e in second %d after the pre-roll, "
                    + "%.2e allowed").formatted(name, Math.sqrt(later), second, Math.sqrt(limit)));
        }
    }

    // States that the output stays as near as the outside decoder comes, so that a single wrong sample, a hole or a noise
    // shows that is lost in the error of a second. The four end with the same sample, and are compared from there.
    private static void near(Tally tally, AudioFaults stream, String name, float[][] output, float[][] whole,
                             float[][] joined, float[][] reference, int length, int from) {
        var step = stream.track.sampleRate() / 100;
        var moments = (length - from) / step;
        if (moments <= 0) {
            return;
        }
        var most = new double[2][moments];
        var mean = new double[2][moments];
        for (var moment = 0; moment < moments; moment++) {
            for (var channel = 0; channel < whole.length; channel++) {
                for (var i = length - from - moment * step; i > length - from - (moment + 1) * step; i--) {
                    var right = whole[channel][whole[channel].length - i];
                    var other = reference[channel][reference[channel].length - i];
                    var ours = Math.abs((double) output[channel][output[channel].length - i] - right);
                    var theirs = Math.max(Math.abs((double) joined[channel][joined[channel].length - i] - other),
                            Math.abs((double) right - other));
                    most[0][moment] = Math.max(most[0][moment], ours);
                    most[1][moment] = Math.max(most[1][moment], theirs);
                    mean[0][moment] += ours * ours / step / whole.length;
                    mean[1][moment] += theirs * theirs / step / whole.length;
                }
            }
        }
        var samples = new ArrayList<Integer>();
        var parts = new ArrayList<Integer>();
        for (var moment = 0; moment < moments; moment++) {
            var least = Math.max(0, moment - 5);
            var last = Math.min(moments, moment + 6);
            if (most[0][moment] > SAMPLE * Arrays.stream(most[1], least, last).max().orElseThrow() + STEP) {
                samples.add(from / step + moment);
            }
            if (Math.sqrt(mean[0][moment]) > MOMENT * Math.sqrt(Arrays.stream(mean[1], least, last).max().orElseThrow()) + STEP / 2) {
                parts.add(from / step + moment);
            }
        }
        tally.expect("recovered.sample", samples.isEmpty(), () -> ("%s: samples further from the right ones than ffmpeg's, by up "
                + "to %.2e, in these 10 ms after the pre-roll: %s").formatted(name, Arrays.stream(most[0]).max().orElseThrow(), few(samples)));
        tally.expect("recovered.moment", parts.isEmpty(), () -> ("%s: an RMS error above that of ffmpeg, up to %.2e, in these "
                + "10 ms after the pre-roll: %s").formatted(name, Math.sqrt(Arrays.stream(mean[0]).max().orElseThrow()), few(parts)));
        // half a second at least, as less of a noise is a matter of luck
        if (moments >= 50) {
            var ours = Math.sqrt(Arrays.stream(mean[0]).average().orElseThrow());
            var allowed = REST * Math.sqrt(Arrays.stream(mean[1]).average().orElseThrow()) + FLOOR;
            tally.expect("recovered.rest", ours <= allowed, () -> ("%s: an RMS error of %.2e from %d ms after the pre-roll to the "
                    + "end, %.2e allowed").formatted(name, ours, from / step * 10, allowed));
        }
    }

    private static String few(List<Integer> all) {
        return all.size() <= 8 ? all.toString() : all.subList(0, 8) + " and " + (all.size() - 8) + " more";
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
