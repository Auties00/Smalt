package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.harness.Case;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

/** The sequences of ISO/IEC 23003-3 with their reference waveforms. */
final class UsacSet {
    /** What comes between the name of a sequence and the loudness and the dynamic range that a waveform was made for. */
    private static final String REQUEST = "__";

    /**
     * A sequence.
     *
     * @param name its name
     * @param member its member of the archive
     * @param reference the member of its waveform, or empty where the set has none for a player without requests
     */
    record Sequence(String name, String member, Optional<String> reference) {
        Path file() throws IOException {
            return Conformance.archive("iso-23003-3-usac-streams").member(member);
        }

        Pcm waveform() throws IOException {
            return Pcm.wav(Conformance.archive("iso-23003-3-usac-references").member(reference.orElseThrow()));
        }

        /** {@return the criterion of the clause on the tool that the sequence is for} */
        Closeness closeness() {
            return switch (name.substring(0, name.indexOf('_'))) {
                case "Fd" -> new Closeness.Steps(16);
                case "Lpd" -> new Closeness.Segments(name.contains("_Lpc_") ? 40 : 50);
                case "Cct" -> new Closeness.Segments(50);
                default -> new Closeness.Steps(14);
            };
        }
    }

    private UsacSet() {
        throw new AssertionError();
    }

    static List<Case<Sequence>> cases() throws IOException {
        var waveforms = new TreeMap<String, String>();
        for (var member : Conformance.archive("iso-23003-3-usac-references").members()) {
            if (!stem(member).contains(REQUEST)) {
                waveforms.put(stem(member), member);
            }
        }
        return Conformance.archive("iso-23003-3-usac-streams").members().stream().map(member -> new Case<>("usac", stem(member),
                new Sequence(stem(member), member, Optional.ofNullable(waveforms.get(stem(member)))))).toList();
    }

    private static String stem(String member) {
        return member.substring(member.lastIndexOf('/') + 1, member.lastIndexOf('.'));
    }
}
