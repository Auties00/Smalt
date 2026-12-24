package com.github.auties00.smalt.harness.quality;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.harness.Recipe;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The sounds: ten seconds of stereo at 48 kHz each, as raw 32-bit floating-point samples. */
final class Sounds {
    static final int RATE = 48_000;

    /** The samples of each channel of a sound. */
    static final int SAMPLES = 10 * RATE;

    /** The name of the voices in the middle, whose channels are equal. */
    static final String CENTERED = "centered";

    /** The name of the clicks. */
    static final String CLICKS = "clicks";

    private static final String SPEECH = "edinburgh-clean-testset-subset";

    private Sounds() {
        throw new AssertionError();
    }

    /** {@return the sounds of one kind each, by the name of the kind} */
    static Map<String, Recipe> all() {
        var sounds = new LinkedHashMap<String, Recipe>();
        sounds.put("piano", excerpt("opengoldberg-05-variatio4.flac", 20, ""));
        sounds.put("speech", speech("0.5*c0"));
        sounds.put(CENTERED, speech("c0"));
        sounds.put("film", excerpt("blender-sintel-m+e-st.flac", 200, ""));
        sounds.put("dense", excerpt("flac-cellar-subset-25.flac", 5, ""));
        // bursts of noise that die away in a few milliseconds, three times a second, over a soft chord and room noise;
        // onset(int, int) knows these times
        sounds.put(CLICKS, generated("aevalsrc='0.7*(random(0)*2-1)*exp(-400*mod(t,0.35))+0.003*(random(2)*2-1)"
                + "+0.01*sin(1400*t)+0.01*sin(2100*t)|0.7*(random(1)*2-1)*exp(-400*mod(t+0.02,0.35))"
                + "+0.003*(random(3)*2-1)+0.01*sin(1400*t)+0.01*sin(2760*t)':c=stereo"));
        sounds.put("quiet", excerpt("blender-sintel-m+e-st.flac", 500, ",volume=-45dB"));
        return sounds;
    }

    /** Returns the sample a click of a channel starts at, from click 1: every 0.35 s, on the right 20 ms before. */
    static int onset(int channel, int click) {
        return click * 35 * RATE / 100 - channel * RATE / 50;
    }

    /** {@return a sound rounded to 16 bits, in 32-bit words that hold the 16-bit values} */
    static Recipe integers(Recipe sound) {
        return Recipe.tool(Oracle.Tool.FFMPEG, "s32", List.of(wav(sound)), "-v", "error", "-y", "-i", "{0}", "-af",
                "volume=volume=1/65536:precision=double", "-c:a", "pcm_s32le", "-f", "s32le", "{out}");
    }

    /** {@return a sound rounded to 16 bits, as a WAV file} */
    static Recipe wav(Recipe sound) {
        return Recipe.tool(Oracle.Tool.FFMPEG, "wav", List.of(sound), "-v", "error", "-y", "-f", "f32le", "-ar",
                Integer.toString(RATE), "-ac", "2", "-i", "{0}", "-c:a", "pcm_s16le", "-fflags", "+bitexact", "{out}");
    }

    private static Recipe excerpt(String vector, int start, String filters) {
        return Recipe.tool(Oracle.Tool.FFMPEG, "f32", List.of(Recipe.hosted(vector)), arguments(List.of("-ss",
                Integer.toString(start), "-i", "{0}"), "aresample=" + RATE + filters));
    }

    /** Returns voices, of which the right channel has a part. */
    private static Recipe speech(String right) {
        var files = List.of("p232_003", "p257_003", "p232_005", "p257_006", "p232_006");
        var arguments = new ArrayList<>(List.of("-v", "error", "-y"));
        for (var i = 0; i < files.size(); i++) {
            arguments.addAll(List.of("-i", "{" + i + "}"));
        }
        arguments.addAll(List.of("-filter_complex", "concat=n=" + files.size()
                + ":v=0:a=1,aresample=" + RATE + ",pan=stereo|c0=c0|c1=" + right + length(), "-c:a", "pcm_f32le", "-f",
                "f32le", "{out}"));
        return Recipe.tool(Oracle.Tool.FFMPEG, "f32", files.stream().map(name -> Recipe.hosted(SPEECH,
                "clean_testset_wav/" + name + ".wav")).toList(), arguments.toArray(String[]::new));
    }

    private static Recipe generated(String source) {
        return Recipe.tool(Oracle.Tool.FFMPEG, "f32", List.of(), arguments(List.of("-f", "lavfi", "-i", source
                + ":s=" + RATE + ":d=10"), "anull"));
    }

    private static String length() {
        // the last samples are silence where a recording ends early
        return ",apad,atrim=end_sample=" + SAMPLES;
    }

    private static String[] arguments(List<String> input, String filters) {
        var arguments = new ArrayList<>(List.of("-v", "error", "-y"));
        arguments.addAll(input);
        arguments.addAll(List.of("-af", filters + length(), "-ac", "2", "-c:a", "pcm_f32le", "-f", "f32le", "{out}"));
        return arguments.toArray(String[]::new);
    }

    /** Reads interleaved floating-point samples. */
    static float[] floats(byte[] bytes) {
        var samples = new float[bytes.length / 4];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(samples);
        return samples;
    }

    /** Reads the channels of a stereo file of 32-bit words. */
    static int[][] words(Path file) throws Exception {
        var words = ByteBuffer.wrap(Files.readAllBytes(file)).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        var planes = new int[2][words.remaining() / 2];
        for (var i = 0; i < planes[0].length; i++) {
            planes[0][i] = words.get();
            planes[1][i] = words.get();
        }
        return planes;
    }
}
