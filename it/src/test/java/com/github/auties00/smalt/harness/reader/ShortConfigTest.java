package com.github.auties00.smalt.harness.reader;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

/**
 * HE-AAC as the encoder of Windows describes it (BUGS.md H193). Its AudioSpecificConfig (ISO/IEC 14496-3, 1.6.2.1) has 24
 * bits, and the fields need 25: the last one, the flag of an extension, which is 0 for AAC LC, is missing. ffmpeg, Chrome
 * and Windows play these files. A description that lacks more than this flag says too little, and is refused.
 *
 * <p>The file is a second of two tones, made by {@code ffmpeg -f lavfi -i
 * "aevalsrc=0.3*sin(2*PI*300*t)|0.3*sin(2*PI*470*t):s=48000:d=1" -c:a aac_mf -profile:a 4 -b:a 48k} on Windows, the only
 * system that has the encoder.
 */
@Tag("harness")
@Tag("harness-reader")
@DisplayName("Reader: AAC whose description is a flag too short")
class ShortConfigTest {
    private static final byte[] CONFIG = HexFormat.of().parseHex("2b1188");

    @TempDir
    private static Path folder;

    /** How much of the description there is, whose fields would need 25 bits. */
    private enum Kept {
        /** All but the last flag, as Windows writes it. */
        ALL_BUT_A_FLAG("2b1188"),
        /** Neither all of the rate of the output nor the kind of the core. */
        TWO_BYTES("2b11"),
        ONE_BYTE("2b"),
        /** AAC LC of 48 kHz in stereo that depends on another coder, and the 14 bits of its delay are missing. */
        A_DELAY("1192"),
        /** The same with an extension, whose own flag is missing. */
        AN_EXTENSION("1191");

        private final String config;

        Kept(String config) {
            this.config = config;
        }
    }

    @TestFactory
    @DisplayName("plays without the last flag, and is refused without more")
    Stream<DynamicTest> configs() throws Exception {
        return Check.of(ShortConfigTest.class).cases("short-config", Stream.of(Kept.values()).map(kept -> new Case<>("m4a",
                kept.name().toLowerCase().replace('_', '-'), kept)).toList(), ShortConfigTest::judge);
    }

    private static void judge(Kept kept, CaseRun run) throws Exception {
        byte[] data;
        try (var in = ShortConfigTest.class.getResourceAsStream("he-aac-windows-encoder.m4a")) {
            data = in.readAllBytes();
        }
        data = described(data, HexFormat.of().parseHex(kept.config));
        var file = folder.resolve(kept + ".m4a");
        Files.write(file, data);
        String refused = null;
        var frames = 0L;
        var peak = 0f;
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            for (var block = reader.read(); block != null; block = reader.read()) {
                frames += block.frames();
                for (var sample : Arrays.copyOf(block.plane(0), block.frames())) {
                    peak = Math.max(peak, Math.abs(sample));
                }
            }
        } catch (MediaException refusal) {
            refused = refusal.getMessage();
        }
        run.measure("smalt", refused == null ? "plays " + frames + " samples up to " + peak : refused);
        if (kept == Kept.ALL_BUT_A_FLAG) {
            var channels = 2;
            var theirs = run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", file.toString(), "-f", "s16le", "-").length / 2 / channels;
            run.expect("plays", refused == null, "ffmpeg plays " + theirs + " samples, Smalt refuses the file: " + refused);
            if (refused == null) {
                run.expect("sound", Math.abs(frames - theirs) <= 2048 && peak > 0.2 && peak < 0.4, "ffmpeg plays " + theirs
                        + " samples of a tone up to 0.3, Smalt " + frames + " up to " + peak);
            }
        } else {
            // with another description than its own the sound is refused all the same, later and for its packets
            run.expect("refused", refused != null && !refused.isBlank() && !refused.contains("packets"), "the description lacks"
                    + " more than its last flag, and " + (refused == null ? "it plays" : "it is taken: " + refused));
        }
    }

    /** Puts another description into the file, whose boxes and descriptors around it get as much shorter. */
    private static byte[] described(byte[] data, byte[] config) {
        var in = ByteBuffer.wrap(data);
        var at = 0;
        // ISO/IEC 14496-14, 5.6: the descriptor 5 of the esds box, with a length of four bytes, as ffmpeg writes it
        while (in.getInt(at) != 0x05808080 || data[at + 4] != CONFIG.length || !Arrays.equals(data, at + 5, at + 5 + CONFIG.length,
                CONFIG, 0, CONFIG.length)) {
            at++;
        }
        var less = CONFIG.length - config.length;
        data[at + 4] -= (byte) less;
        for (var before = at - 1; before > at - 40; before--) {
            if (in.getInt(before) == 0x04808080 || in.getInt(before) == 0x03808080) {
                data[before + 4] -= (byte) less;
            }
        }
        for (var name : List.of("moov", "trak", "mdia", "minf", "stbl", "stsd", "mp4a", "esds")) {
            var box = at;
            while (in.getInt(box) != ByteBuffer.wrap(name.getBytes(StandardCharsets.US_ASCII)).getInt()) {
                box--;
            }
            in.putInt(box - 4, in.getInt(box - 4) - less);
        }
        // the sound lies before the description, so that no offset changes
        var out = new byte[data.length - less];
        System.arraycopy(data, 0, out, 0, at + 5);
        System.arraycopy(config, 0, out, at + 5, config.length);
        System.arraycopy(data, at + 5 + CONFIG.length, out, at + 5 + config.length, data.length - at - 5 - CONFIG.length);
        return out;
    }
}
