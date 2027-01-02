package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.harness.CaseRun;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The sounds that decoders of other makers play from a file. */
final class Outside {
    private Outside() {
        throw new AssertionError();
    }

    /**
     * Asks ffmpeg and libxaac for the sound of an AAC file. One that refuses the file is left out and named in the measures.
     *
     * @param run the run
     * @param file the file
     * @return the sounds by the name of the decoder
     */
    static Map<String, Pcm> aac(CaseRun run, Path file) throws Exception {
        var sounds = new LinkedHashMap<String, Pcm>();
        var refused = new ArrayList<String>();
        try {
            sounds.put("ffmpeg", ffmpeg(run, file));
        } catch (IllegalStateException | AssertionError refusal) {
            refused.add("ffmpeg: " + brief(refusal));
        }
        try {
            sounds.put("libxaac", Xaac.decode(run, file, 16));
        } catch (IllegalStateException | AssertionError refusal) {
            refused.add("libxaac: " + brief(refusal));
        }
        run.measure("outside.refused", refused);
        return sounds;
    }

    private static String brief(Throwable refusal) {
        var text = String.valueOf(refusal.getMessage()).strip();
        return text.substring(Math.max(0, text.length() - 200));
    }

    /** Plays the first sound of a file with ffmpeg, which has to read all of it without an error. */
    static Pcm ffmpeg(CaseRun run, Path file, String... decoder) throws Exception {
        var arguments = new ArrayList<>(List.of("-v", "error"));
        arguments.addAll(List.of(decoder));
        arguments.addAll(List.of("-i", file.toString(), "-map", "0:a:0", "-map_metadata", "-1", "-c:a", "pcm_f32le", "-f", "wav", "-"));
        var result = Oracle.execute(Oracle.Tool.FFMPEG, Duration.ofMinutes(5), null, arguments);
        if (result.exitCode() != 0 || !result.stderr().isBlank() || result.stdout().length == 0) {
            throw new IllegalStateException(result.stderr());
        }
        return Pcm.wav(run.judge(Oracle.Tool.FFMPEG, arguments.toArray(String[]::new)), "the sound of ffmpeg");
    }
}
