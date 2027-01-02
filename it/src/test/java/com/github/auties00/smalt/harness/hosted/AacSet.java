package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** The streams of ISO/IEC 14496-26 with their reference waveforms. */
final class AacSet {
    private static final String STREAMS = "mpeg4audio-ed2-streams";

    private static final String REFERENCES = "mpeg4audio-ed2-references";

    /** The streams of Low Complexity and of its extensions; the others hold object types that Smalt leaves out. */
    private static final Pattern KEPT = Pattern.compile("al\\d.*|al_sbr_.*");

    /** The streams that code with noise, which every decoder draws for itself. */
    static final Pattern NOISY = Pattern.compile("al1[89](sf)?_\\d+");

    /** The samples of the longest packet of Low Complexity. */
    private static final int FIRST = 1024;

    /** The speakers that the names of the waveforms stand for, up to six channels. */
    private static final Map<String, Speaker> SPEAKERS = Map.of("f00", Speaker.FRONT_CENTER, "f01", Speaker.FRONT_LEFT, "f02",
            Speaker.FRONT_RIGHT, "b00", Speaker.BACK_LEFT, "b01", Speaker.BACK_RIGHT, "l00", Speaker.LOW_FREQUENCY);

    /** The criterion of ISO/IEC 14496-4 for an output of 16 bits. */
    private static final Closeness CLOSE = new Closeness.Steps(16);

    /**
     * How near the decoders of others have to be, which are off from the reference by as much themselves.
     */
    private static final Closeness NEAR = new Closeness.Steps(15);

    /**
     * The streams of 960 samples with a bandwidth extension have no waveform, ffmpeg leaves the extension out, and libxaac computes
     * in integers: on the same tools at 1024 samples it is up to 0.8 of a step in the mean and 5 at the peak from the waveforms.
     */
    private static final Closeness INTEGERS = new Closeness.Steps(10);

    /** With parametric stereo libxaac is further off: 40.6 dB from ffmpeg on the worst stream of 1024 samples (al_sbr_ps_03). */
    private static final Closeness STEREO = new Closeness.Segments(40);

    /**
     * A stream.
     *
     * @param name its name
     * @param member its member of the archive
     * @param references the members of its waveforms, by the name of their channel, or by an empty one for all channels
     */
    record Stream(String name, String member, Map<String, String> references) {
        Path file() throws IOException {
            return Conformance.archive(STREAMS).member(member);
        }

        boolean kept() {
            return KEPT.matcher(name).matches();
        }
    }

    private AacSet() {
        throw new AssertionError();
    }

    static List<Case<Stream>> cases() throws IOException {
        var waveforms = new TreeMap<String, String>();
        for (var member : Conformance.archive(REFERENCES).members()) {
            waveforms.put(stem(member), member);
        }
        var cases = new ArrayList<Case<Stream>>();
        for (var member : Conformance.archive(STREAMS).members()) {
            var name = stem(member);
            var references = new TreeMap<String, String>();
            // the waveforms of the full decoder of the bandwidth extension have a name of their own
            for (var base : List.of(name, name.replaceFirst("^al_sbr_", "al_sbr_hq_"))) {
                var channel = Pattern.compile(Pattern.quote(base) + "(?:_([fsbl]\\d\\d))?");
                waveforms.forEach((waveform, path) -> {
                    var matcher = channel.matcher(waveform);
                    if (matcher.matches()) {
                        references.put(matcher.group(1) == null ? "" : matcher.group(1), path);
                    }
                });
            }
            cases.add(new Case<>("aac", name, new Stream(name, member, references)));
        }
        return cases;
    }

    private static String stem(String member) {
        return member.substring(member.lastIndexOf('/') + 1, member.lastIndexOf('.'));
    }

    /** States that a stream plays as its waveforms say, or as the other decoders do where the set has none. */
    static void judge(CaseRun run, Stream stream, Pcm played) throws Exception {
        var others = Outside.aac(run, stream.file());
        var references = new TreeMap<String, Pcm>();
        if (NOISY.matcher(stream.name()).matches()) {
            run.expect("others", others.size() == 2, "the noise shows only between two decoders: " + others.keySet());
            if (others.size() == 2) {
                noise(run, stream, played, List.copyOf(others.values()));
            }
            return;
        }
        for (var reference : stream.references().entrySet()) {
            references.put(reference.getKey(), Pcm.wav(Conformance.archive(REFERENCES).member(reference.getValue())));
        }
        if (!references.isEmpty()) {
            reference(run, stream, played, references, others);
        }
        var agree = new ArrayList<String>();
        for (var other : others.entrySet()) {
            var sound = other.getKey().equals("libxaac") ? other.getValue().unwrapped(played) : other.getValue();
            var wrong = wrong(played, sound, stream.name().startsWith("al960_sbr_ps_") ? STEREO
                    : stream.name().startsWith("al960_") ? INTEGERS : NEAR);
            run.measure(other.getKey() + ".agrees", wrong.isEmpty() ? "yes" : wrong);
            if (wrong.isEmpty()) {
                agree.add(other.getKey());
            }
        }
        if (references.isEmpty()) {
            run.expect("others", !agree.isEmpty(), "no other decoder plays this sound: " + others.keySet());
        }
    }

    private static Pcm behind(Pcm sound, int from) {
        return new Pcm(sound.rate(), java.util.Arrays.stream(sound.planes()).map(plane -> java.util.Arrays.copyOfRange(plane, Math
                .min(from, plane.length), plane.length)).toArray(float[][]::new), sound.speakers());
    }

    private static void noise(CaseRun run, Stream stream, Pcm played, List<Pcm> others) throws Exception {
        var waveform = Pcm.wav(Conformance.archive(REFERENCES).member(stream.references().get("")));
        for (var sound : List.of(others.getFirst(), others.getLast(), waveform)) {
            run.expect("noise.format", played.rate() == sound.rate() && played.channels() == sound.channels(), sound.channels()
                    + " channels at " + sound.rate() + " Hz, not " + played.channels() + " at " + played.rate());
        }
        run.measure("reference.longer", played.frames() - waveform.frames());
        // Smalt draws its noise as ffmpeg does, so that even here every sample can be compared
        // (the first packet apart: it has no packet before it whose window it could follow, and ffmpeg takes another one)
        var wrong = wrong(behind(played, FIRST), behind(others.getFirst(), FIRST), NEAR);
        run.expect("noise.samples", wrong.isEmpty(), "not the sound of ffmpeg: " + wrong);
        for (var channel = 0; channel < played.channels(); channel++) {
            Noise.judge(run, "noise", played.planes()[channel], others.getFirst().planes()[channel], others.getLast()
                    .planes()[channel]);
            if (waveform.frames() == played.frames()) {
                Noise.judge(run, "waveform", played.planes()[channel], waveform.planes()[channel], others.getFirst()
                        .planes()[channel]);
            }
        }
    }

    /** Says what is wrong with a sound held to that of another decoder, which plays the last packet to its end. */
    private static String wrong(Pcm played, Pcm other, Closeness closeness) {
        if (played.rate() != other.rate() || played.channels() != other.channels() || other.frames() < played.frames()) {
            return played.channels() + " channels at " + played.rate() + " Hz with " + played.frames() + " samples, not "
                    + other.channels() + " at " + other.rate() + " with " + other.frames();
        }
        for (var channel = 0; channel < played.channels(); channel++) {
            var theirs = java.util.Arrays.copyOf(other.planes()[channel], played.frames());
            for (var index = 0; index < theirs.length; index++) {
                theirs[index] = Math.clamp(theirs[index], -1f, 8388607 / 8388608f);
            }
            var wrong = closeness.wrong(theirs, played.planes()[channel], 0);
            if (wrong.isPresent()) {
                return "channel " + channel + ": " + wrong.get();
            }
        }
        return "";
    }

    private static void reference(CaseRun run, Stream stream, Pcm played, Map<String, Pcm> references, Map<String, Pcm> others) {
        var frame = stream.name().matches("al\\d+sf_.*|al960.*") ? 960 : 1024;
        var first = references.values().iterator().next();
        run.expect("reference.rate", played.rate() == first.rate(), played.rate() + " Hz, not " + first.rate());
        // the waveforms begin at the first packet or behind one or two that prime the decoder, and do not say so: where they
        // begin in what another decoder plays is where they have to begin here
        var place = -1;
        for (var other : others.entrySet()) {
            for (var from = 0; from <= 4 * frame && place < 0; from += frame) {
                if (matches(references, other.getValue(), from, new Closeness.Steps(12))) {
                    place = from;
                    run.measure("reference.placed-by", other.getKey());
                }
            }
        }
        if (place < 0) {
            run.measure("reference.placed-by", "nobody");
            for (var from = 0; from <= 4 * frame && place < 0; from += frame) {
                if (matches(references, played, from, new Closeness.Steps(12))) {
                    place = from;
                }
            }
            place = Math.max(0, place);
        }
        run.measure("reference.place", place);
        run.measure("reference.longer", played.frames() - place - first.frames());
        var whole = references.get("");
        if (whole != null) {
            // one channel with a bandwidth extension may have parametric stereo from any packet on: then both are the same until there is some
            var twice = played.channels() == 2 && whole.channels() == 1 && Arrays.equals(played.planes()[0], played.planes()[1]);
            run.measure("reference.twice", twice);
            run.expect("reference.channels", twice || played.channels() == whole.channels(), played.channels() + " channels, not "
                    + whole.channels());
        }
        for (var reference : references.entrySet()) {
            for (var channel = 0; channel < reference.getValue().channels(); channel++) {
                var expected = reference.getValue().planes()[channel];
                var ours = whole != null ? channel : played.channels() > 6 || stream.name().startsWith("al_sbr_cm_") ? nearest(played, expected, place)
                        : played.speakers().indexOf(SPEAKERS.getOrDefault(reference.getKey(), Speaker.FRONT_CENTER));
                run.expect("reference.speaker", ours >= 0 && ours < played.channels(), "no channel for " + reference.getKey()
                        + " in " + played.speakers());
                if (ours >= 0 && ours < played.channels()) {
                    var wrong = CLOSE.wrong(expected, played.planes()[ours], place);
                    run.expect("reference.samples", wrong.isEmpty(), "channel " + ours + ", waveform '" + reference.getKey()
                            + "': " + wrong.orElse(""));
                }
            }
        }
    }

    /** {@return whether every waveform is a channel of a sound from a sample on} */
    private static boolean matches(Map<String, Pcm> references, Pcm sound, int from, Closeness closeness) {
        return references.values().stream().allMatch(reference -> java.util.Arrays.stream(reference.planes()).allMatch(expected ->
                java.util.Arrays.stream(sound.planes()).anyMatch(plane -> closeness.wrong(expected, plane, from).isEmpty())));
    }

    private static int nearest(Pcm sound, float[] expected, int from) {
        var best = -1;
        var least = Double.POSITIVE_INFINITY;
        for (var channel = 0; channel < sound.channels(); channel++) {
            var error = 0.0;
            for (var index = 0; index < expected.length; index++) {
                var difference = expected[index] - (index + from < sound.frames() ? sound.planes()[channel][index + from] : 0);
                error += difference * difference;
            }
            if (error < least) {
                least = error;
                best = channel;
            }
        }
        return best;
    }
}
