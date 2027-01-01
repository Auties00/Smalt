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

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

/**
 * FLAC in CAF without a magic cookie, as ffmpeg writes it (BUGS.md H176). The CAF specification asks for the cookie only
 * "if the audio data format contained in a CAF file requires magic cookie data" and does not name FLAC, and a frame of
 * FLAC states its own rate and depth so that a decoder can start "even without having received a streaminfo metadata
 * block" (RFC 9639, section 6). Such a file plays. A frame whose header leaves the depth to the stream info (9.1.4) cannot
 * be decoded without it: the file is refused. The rate (9.1.2) also stands in the description of the CAF file.
 */
@Tag("harness")
@Tag("harness-reader")
@DisplayName("Reader: FLAC in CAF without a magic cookie")
class FlacCookieTest {
    private static final int RATE = 44_100;

    @TempDir
    private static Path folder;

    /** What the headers of the frames leave to the stream info that is not there. */
    private enum Missing {
        NOTHING, DEPTH, RATE
    }

    @TestFactory
    @DisplayName("plays where the frames say everything, and is refused where they point to what is missing")
    Stream<DynamicTest> cookies() throws Exception {
        return Check.of(FlacCookieTest.class).cases("cookie", Stream.of(Missing.values()).map(missing -> new Case<>("caf",
                missing.name().toLowerCase(), missing)).toList(), FlacCookieTest::judge);
    }

    private static void judge(Missing missing, CaseRun run) throws Exception {
        var file = folder.resolve(missing + ".caf");
        run.ask(Oracle.Tool.FFMPEG, "-v", "info", "-y", "-f", "lavfi", "-i", "sine=300:duration=0.5:sample_rate=" + RATE, "-c:a",
                "flac", "-sample_fmt", "s16", file.toString());
        var sound = run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", file.toString(), "-f", "s16le", "-");
        var data = Files.readAllBytes(file);
        if (missing != Missing.NOTHING) {
            strip(data, missing);
            Files.write(file, data);
            var plain = Oracle.execute(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), null, List.of("-v", "error", "-i",
                    file.toString(), "-f", "s16le", "-"));
            if (plain.stdout().length != 0 || !plain.stderr().contains("not found in STREAMINFO")) {
                throw new IllegalStateException("ffmpeg does not miss the stream info: " + plain.stderr());
            }
        }
        String refused = null;
        byte[] played = null;
        try {
            played = play(file);
        } catch (MediaException refusal) {
            refused = refusal.getMessage();
        }
        run.measure("smalt", refused == null ? "plays" : refused);
        var same = java.util.Arrays.equals(sound, played);
        switch (missing) {
            case NOTHING -> run.expect("plays", same, refused == null ? "it plays another sound than ffmpeg" : "ffmpeg plays"
                    + " it, Smalt refuses it: " + refused);
            case DEPTH -> run.expect("refused", refused != null && !refused.isBlank(), "no frame says how deep its samples"
                    + " are, and " + (refused == null ? "it plays" : "it is refused without a reason"));
            case RATE -> run.expect("rate", refused != null && !refused.isBlank() || same, "the frames leave the rate to"
                    + " the stream info, and it " + (refused == null ? "plays another sound" : "is refused without a reason"));
        }
    }

    private static byte[] play(Path file) throws Exception {
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            var out = new ByteArrayOutputStream();
            for (var block = reader.read(); block != null; block = reader.read()) {
                for (var frame = 0; frame < block.frames(); frame++) {
                    var sample = Math.round(block.plane(0)[frame] * 32768);
                    out.write(sample);
                    out.write(sample >> 8);
                }
            }
            return reader.sampleRate() == RATE ? out.toByteArray() : new byte[0];
        }
    }

    /** Makes every frame leave a value to the stream info, with the checksums that go with it. */
    private static void strip(byte[] file, Missing missing) {
        var in = ByteBuffer.wrap(file).order(ByteOrder.BIG_ENDIAN);
        int data = 0, table = 0;
        for (long at = 8; at + 12 <= file.length; at += 12 + in.getLong((int) at + 4)) {
            switch (in.getInt((int) at)) {
                case 0x64617461 -> data = (int) at + 16;
                case 0x70616B74 -> table = (int) at + 12;
                default -> {
                }
            }
        }
        var next = table + 24;
        for (var packet = in.getLong(table); packet > 0; packet--) {
            var size = 0;
            do {
                size = size << 7 | file[next] & 0x7F;
            } while (file[next++] < 0);
            if (size == 0) {
                // ffmpeg ends with a packet without a byte, which carried the stream info that it does not write
                continue;
            }
            // RFC 9639, 9.1: four bytes, the number in the form of UTF-8, and the block size and the rate where uncommon
            var ones = Integer.numberOfLeadingZeros(~(file[data + 4] << 24));
            var block = (file[data + 2] & 0xF0) >> 4;
            var rate = file[data + 2] & 0x0F;
            var header = 4 + Math.max(1, ones) + (block == 6 ? 1 : block == 7 ? 2 : 0) + (rate == 12 ? 1 : rate > 12 ? 2 : 0);
            if (crc(file, data, header, 8, 0x07) != (file[data + header] & 0xFF) || rate != 9) {
                throw new IllegalStateException("not the header of a frame at " + data);
            }
            if (missing == Missing.DEPTH) {
                file[data + 3] &= (byte) 0xF1;
            } else {
                file[data + 2] &= (byte) 0xF0;
            }
            file[data + header] = (byte) crc(file, data, header, 8, 0x07);
            in.putShort(data + size - 2, (short) crc(file, data, size - 2, 16, 0x8005));
            data += size;
        }
    }

    private static int crc(byte[] data, int from, int length, int bits, int polynomial) {
        var crc = 0;
        for (var at = from; at < from + length; at++) {
            crc ^= (data[at] & 0xFF) << bits - 8;
            for (var bit = 0; bit < 8; bit++) {
                crc = crc << 1 ^ (crc >> bits - 1 & 1) * polynomial;
            }
            crc &= (1 << bits) - 1;
        }
        return crc;
    }
}
