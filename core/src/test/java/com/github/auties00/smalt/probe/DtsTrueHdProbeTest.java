package com.github.auties00.smalt.probe;

import com.github.auties00.smalt.Media;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.track.Codec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Probes DTS and Dolby TrueHD tracks, which films carry, in the containers that keep them: the sample rate, channel
 * count and codec must be those ffprobe reads from the same file; DTS in Matroska, MP4 and MPEG-TS, TrueHD in Matroska
 * and MP4. The DTS streams are encoded by ffmpeg's {@code dca} encoder; the TrueHD streams are ffmpeg's {@code truehd}
 * encoder output and the Atmos stream of the FATE suite.
 */
@DisplayName("DTS and TrueHD probing")
class DtsTrueHdProbeTest {
    private static final Pattern SAMPLE_RATE = Pattern.compile("\"sample_rate\"\\s*:\\s*\"(\\d+)\"");
    private static final Pattern CHANNELS = Pattern.compile("\"channels\"\\s*:\\s*(\\d+)");
    private static final Pattern CODEC = Pattern.compile("\"codec_name\"\\s*:\\s*\"(\\w+)\"");

    record Case(String name, Codec codec, Throwing.Supplier<Path> file) {
        @Override
        public String toString() {
            return name;
        }
    }

    static List<Case> cases() {
        var cases = new ArrayList<Case>();
        for (var extension : List.of("mka", "mp4", "ts")) {
            cases.add(new Case("DTS, 48 kHz stereo, in " + extension, Codec.DTS, () -> encoded(extension, "dca",
                    48_000, 2)));
            cases.add(new Case("DTS, 44.1 kHz 5.1, in " + extension, Codec.DTS, () -> encoded(extension, "dca",
                    44_100, 6)));
            if (extension.equals("ts")) {
                // stream type 0x83 is user private outside an HDMV (Blu-ray) program, and an HDMV program
                // interleaves TrueHD with its AC-3 core: neither is a TrueHD track here
                continue;
            }
            cases.add(new Case("TrueHD, 48 kHz stereo, in " + extension, Codec.TRUEHD, () -> encoded(extension,
                    "truehd", 48_000, 2)));
            cases.add(new Case("TrueHD, 96 kHz 5.1, in " + extension, Codec.TRUEHD, () -> encoded(extension,
                    "truehd", 96_000, 6)));
            cases.add(new Case("TrueHD Atmos of the FATE suite, in " + extension, Codec.TRUEHD,
                    () -> Fixtures.ffmpeg(extension, List.of("-i", Conformance.vector("fate-truehd-atmos.thd")
                            .toString()), List.of("-map", "0:a:0", "-c", "copy", "-strict", "-2"))));
        }
        return cases;
    }

    private static Path encoded(String extension, String encoder, int sampleRate, int channels) throws Exception {
        return Fixtures.ffmpeg(extension, List.of("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=" + sampleRate
                + ":duration=1"), List.of("-ac", Integer.toString(channels), "-strict", "-2", "-c:a", encoder));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    @DisplayName("reads the sample rate, the channel count and the codec ffprobe reads")
    void agreesWithFfprobe(Case sample) throws Exception {
        var file = sample.file().get();
        var expected = Oracle.probe(file);
        var streams = Media.probe(file).audioStreams();
        assertEquals(1, streams.size(), "audio streams");
        var stream = streams.getFirst();
        assertEquals(sample.codec(), stream.codec(), "codec");
        assertEquals(sample.codec() == Codec.DTS ? "dts" : "truehd", find(CODEC, expected), "ffprobe's codec");
        assertEquals(Integer.parseInt(find(SAMPLE_RATE, expected)), stream.sampleRate(), "sample rate");
        assertEquals(Integer.parseInt(find(CHANNELS, expected)), stream.channels(), "channels");
        stream.layout().ifPresent(layout -> assertEquals(stream.channels(), layout.channels(), "layout"));
    }

    private static String find(Pattern pattern, String json) {
        var matcher = pattern.matcher(json);
        assertTrue(matcher.find(), pattern + " in " + json);
        return matcher.group(1);
    }
}
