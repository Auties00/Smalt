package com.github.auties00.smalt.audio.voice;

import java.io.IOException;

/**
 * Prints {@code oracle-goldens.txt}: the SHA-256 of the WebRTC APM oracle's output for every case
 * of {@link VoiceProcessorOracleTest}. Run it after changing the oracle or the scenarios and replace
 * the resource with its output.
 */
public final class OracleGoldens {
    private OracleGoldens() {
    }

    public static void main(String[] args) throws IOException {
        System.out.println("# SHA-256 of the WebRTC APM oracle output (float32 little-endian) per configuration and scenario.");
        System.out.println("# Regenerate with OracleGoldens.");
        for (var c : VoiceProcessorOracleTest.cases()) {
            var streams = RateScenarios.of(VoiceProcessorOracleTest.scenarioOf(c.scenario()));
            var result = OracleHarness.run(c.options(), streams);
            var key = OracleHarness.key(c.options(), streams);
            if (!result.javaDigest().equals(result.oracleDigest()) || result.levelMismatches() != 0) {
                System.err.println("Java output differs from the oracle for " + key);
            }
            System.out.println(key + " " + result.oracleDigest());
        }
    }
}
