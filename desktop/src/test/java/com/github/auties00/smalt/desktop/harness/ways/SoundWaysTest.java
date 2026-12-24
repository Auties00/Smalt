package com.github.auties00.smalt.desktop.harness.ways;

import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Openings;
import com.github.auties00.smalt.testkit.harness.PlainSound;
import com.github.auties00.smalt.testkit.harness.Programs;
import com.github.auties00.smalt.testkit.harness.Samples;
import com.github.auties00.smalt.testkit.harness.Ways;
import com.github.auties00.smalt.testkit.Throwing;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.UnsupportedAudioFileException;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/**
 * Every way to open a file through {@link AudioSystem} gives what the {@code File} gives: its description and its
 * samples; ffmpeg judges the {@code File}. Reading, skipping and going back to a mark in any order gives the bytes of
 * reading through.
 */
@Tag("harness")
@Tag("harness-ways")
@DisplayName("Every way to open a file agrees: Java Sound")
class SoundWaysTest {
    /** The bytes read at a time. */
    private static final int BLOCK = 1 << 16;

    /** Programs of a case, and the operations of each. */
    private static final int PROGRAMS = 6;
    private static final int OPERATIONS = 12;

    /** The most bytes an operation asks for: a second of 44.1 kHz stereo, several packets of every codec. */
    private static final int MOST = 44_100 * 4;

    /** Something that opens as a description and as sound. */
    private record Opener(String name, Throwing.Supplier<AudioFileFormat> describe,
                          Throwing.Supplier<AudioInputStream> open) {
    }

    private static List<Case<Samples.Sample>> samples() {
        return Samples.cases(Openings.audio());
    }

    @TestFactory
    @DisplayName("a sound is the same however it is opened")
    Stream<DynamicTest> sounds() throws Exception {
        return Check.of(SoundWaysTest.class).cases("sound", samples(), SoundWaysTest::agree);
    }

    @TestFactory
    @DisplayName("a stream that never ends is described and played")
    Stream<DynamicTest> endless() throws Exception {
        return Check.of(SoundWaysTest.class).cases("sound-endless", Openings.endless(), SoundWaysTest::endless);
    }

    @TestFactory
    @DisplayName("reading, skipping and marking in any order gives the bytes of reading through")
    Stream<DynamicTest> sequences() throws Exception {
        return Check.of(SoundWaysTest.class).cases("sound-sequence", samples(), SoundWaysTest::sequence);
    }

    private static Opener file(Ways ways, java.io.File file) {
        return new Opener("file", () -> AudioSystem.getAudioFileFormat(file), () -> AudioSystem.getAudioInputStream(
                file));
    }

    private static Opener url(String name, URL url) {
        return new Opener(name, () -> AudioSystem.getAudioFileFormat(url), () -> AudioSystem.getAudioInputStream(url));
    }

    /** Describes and then plays one and the same stream: describing gives it back as it was. */
    private static Opener stream(String name, Throwing.Supplier<InputStream> stream) {
        var described = new InputStream[1];
        return new Opener(name, () -> {
            described[0] = stream.get();
            return AudioSystem.getAudioFileFormat(described[0]);
        }, () -> {
            var input = described[0] != null ? described[0] : stream.get();
            described[0] = null;
            return AudioSystem.getAudioInputStream(input);
        });
    }

    private static List<Opener> others(Ways ways, java.io.File file) throws Exception {
        var openers = new ArrayList<Opener>();
        openers.add(url("file-url", file.toURI().toURL()));
        for (var way : Ways.Way.values()) {
            if (way.http()) {
                openers.add(url(way.id(), ways.uri(way).toURL()));
            }
        }
        openers.add(stream("buffered-stream", ways::buffered));
        openers.add(stream("reluctant-stream", ways::reluctant));
        return openers;
    }

    private static void agree(Samples.Sample sample, CaseRun run) throws Exception {
        var path = Corpus.file(sample.seconds(Samples.SHORT));
        try (var ways = new Ways(path)) {
            var opener = file(ways, path.toFile());
            Map<String, Object> plain;
            try {
                plain = describe(opener);
                var sound = new PlainSound[1];
                plain.putAll(play(opener, Long.MAX_VALUE, sound));
                PlainSound.judge(run, path, sound[0]);
            } catch (UnsupportedAudioFileException | IOException refused) {
                // ffmpeg made and plays every one of these files
                run.expect("file.opens", false, "the file itself is refused: " + refused);
                return;
            }
            run.measure("plain", plain.toString());
            for (var other : others(ways, path.toFile())) {
                Map<String, Object> parts;
                ways.server().reset();
                try {
                    parts = describe(other);
                    parts.putAll(play(other, Long.MAX_VALUE, null));
                } catch (UnsupportedAudioFileException | IOException refused) {
                    run.expect(other.name() + ".opens", false, "the file opens, this way gives " + refused);
                    continue;
                }
                for (var part : plain.entrySet()) {
                    var value = parts.get(part.getKey());
                    // the reader's contract: only what the container declares, unless it is a file
                    var unknown = part.getKey().equals("duration") && value == null && !other.name().equals("file-url");
                    run.expect(other.name() + "." + part.getKey(), unknown || String.valueOf(part.getValue()).equals(
                            String.valueOf(value)), value + ", not " + part.getValue());
                }
                if (other.name().equals("http-ranges") && !jdk(plain)) {
                    // the same library asks this server for ranges when it is given the address itself
                    var asked = ways.server().ranges().stream().filter(request -> !request.endsWith(" null")).count();
                    run.expect("http-ranges.asks", asked > 0, "the server offers ranges and none of its "
                            + ways.server().requests() + " requests asks for one");
                }
            }
        }
    }

    /** Returns whether the JDK's own readers read a file: Smalt leaves these to them. */
    private static boolean jdk(Map<String, Object> plain) {
        return List.of("WAVE", "AU", "AIFF", "AIFF-C").contains(String.valueOf(plain.get("type")));
    }

    private static Map<String, Object> describe(Opener opener) throws Exception {
        var parts = new LinkedHashMap<String, Object>();
        var format = opener.describe().get();
        parts.put("type", format.getType().toString());
        parts.put("format", format.getFormat() + " " + format.getFormat().properties());
        parts.put("duration", format.properties().get("duration"));
        return parts;
    }

    private static AudioInputStream decoded(AudioInputStream encoded) {
        return AudioSystem.getAudioInputStream(AudioFormat.Encoding.PCM_SIGNED, encoded);
    }

    private static Map<String, Object> play(Opener opener, long limit, PlainSound[] sound) throws Exception {
        var parts = new LinkedHashMap<String, Object>();
        try (var encoded = opener.open().get(); var pcm = decoded(encoded)) {
            var format = pcm.getFormat();
            parts.put("decoded", format.toString());
            var checksum = new CRC32();
            var window = new float[PlainSound.LENGTH];
            var start = (long) PlainSound.AT * (int) format.getSampleRate() * format.getFrameSize();
            var bytes = 0L;
            while (bytes < limit) {
                var block = pcm.readNBytes((int) Math.min(BLOCK / format.getFrameSize() * format.getFrameSize(),
                        limit - bytes));
                if (block.length == 0) {
                    break;
                }
                checksum.update(block);
                if (sound != null) {
                    gather(format, block, bytes - start, window);
                }
                bytes += block.length;
            }
            parts.put("samples", bytes + " bytes, checksum " + Long.toHexString(checksum.getValue()));
            if (sound != null) {
                sound[0] = new PlainSound((int) format.getSampleRate(), format.getChannels(), bytes
                        / format.getFrameSize(), window);
            }
        }
        return parts;
    }

    /** Adds the channels of a block of PCM, which begins at a byte of the window, to the window. */
    private static void gather(AudioFormat format, byte[] block, long offset, float[] window) {
        var width = format.getFrameSize() / format.getChannels();
        var buffer = ByteBuffer.wrap(block).order(format.isBigEndian() ? ByteOrder.BIG_ENDIAN
                : ByteOrder.LITTLE_ENDIAN);
        for (var position = (int) Math.max(0, -offset); position + width <= block.length; position += width) {
            var index = (offset + position) / format.getFrameSize();
            if (index >= window.length) {
                return;
            }
            window[(int) index] += switch (width) {
                case 2 -> buffer.getShort(position) / 32_768f;
                case 4 -> buffer.getInt(position) / 0x1p31f;
                default -> throw new IllegalStateException("samples of " + width + " bytes");
            };
        }
    }

    private static void endless(Openings.Endless endless, CaseRun run) throws Exception {
        var path = Corpus.file(endless.sample().seconds(Samples.SHORT));
        try (var ways = new Ways(path)) {
            var plain = file(ways, path.toFile());
            // half of the file: the trimmed end of the last packet belongs to the file alone
            long half;
            try (var pcm = decoded(plain.open().get())) {
                half = 30L * (int) pcm.getFormat().getSampleRate() * pcm.getFormat().getFrameSize();
            }
            var expected = play(plain, half, null);
            var tail = endless.tail().apply(ways.data());
            var uri = ways.endless(tail, 64L << 20);
            for (var opener : List.of(url("http", uri.toURL()), stream("stream", () -> Ways.reluctant(
                    new SequenceInputStream(ways.buffered(), new Forever(tail, 64L << 20)))))) {
                var before = ways.exhausted();
                try {
                    opener.describe().get();
                    var parts = play(opener, half, null);
                    run.expect(opener.name() + ".samples", parts.equals(expected), parts + ", not " + expected);
                } catch (UnsupportedAudioFileException | IOException refused) {
                    run.expect(opener.name() + ".plays", false, refused.toString());
                }
                run.expect(opener.name() + ".leaves", ways.exhausted() == before, "the reader took 64 MB past the"
                        + " file");
            }
        }
    }

    /** What follows a file, over and over; a reader that takes all of it has lost its way. */
    private static final class Forever extends InputStream {
        private final byte[] data;
        private long left;
        private int position;

        Forever(byte[] data, long limit) {
            this.data = data;
            this.left = limit;
        }

        @Override
        public int read() throws IOException {
            var one = new byte[1];
            read(one, 0, 1);
            return one[0] & 0xFF;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (left <= 0) {
                throw new IOException("the reader took more of an endless stream than it can need");
            }
            var count = Math.min(length, data.length - position);
            System.arraycopy(data, position, buffer, offset, count);
            position = (position + count) % data.length;
            left -= count;
            return count;
        }
    }

    /** One call on a stream; the amounts are in bytes, and not of whole frames for every call. */
    private record Operation(String name, int amount) {
        @Override
        public String toString() {
            return name + (amount > 0 ? " " + amount : "");
        }

        static Operation draw(Random random) {
            return switch (random.nextInt(8)) {
                case 0, 1, 2 -> new Operation("read", 1 + random.nextInt(MOST));
                case 3, 4 -> new Operation("skip", 1 + random.nextInt(MOST));
                case 5 -> new Operation("mark", 0);
                case 6 -> new Operation("reset", 0);
                default -> new Operation("available", 0);
            };
        }
    }

    private static void sequence(Samples.Sample sample, CaseRun run) throws Exception {
        var path = Corpus.file(sample.seconds(Samples.SHORT));
        try (var ways = new Ways(path)) {
            var openers = new ArrayList<>(List.of(file(ways, path.toFile()), stream("buffered-stream",
                    ways::buffered), url("http-ranges", ways.uri(Ways.Way.HTTP_RANGES).toURL())));
            byte[] linear;
            try (var pcm = decoded(openers.getFirst().open().get())) {
                linear = pcm.readNBytes(OPERATIONS * MOST);
            } catch (UnsupportedAudioFileException refused) {
                run.expect("file.opens", false, "the file itself is refused: " + refused);
                return;
            }
            for (var opener : openers) {
                Programs.check(run, opener.name(), PROGRAMS, OPERATIONS, Operation::draw,
                        program -> execute(opener, program, linear));
            }
        }
    }

    private static String execute(Opener opener, List<Operation> program, byte[] linear) throws Exception {
        try (var pcm = decoded(opener.open().get())) {
            var frame = pcm.getFormat().getFrameSize();
            var position = 0;
            var mark = -1;
            for (var operation : program) {
                // Java Sound reads whole frames
                var amount = operation.amount() / frame * frame;
                switch (operation.name()) {
                    case "read" -> {
                        var bytes = pcm.readNBytes(amount);
                        var expected = Math.min(amount, linear.length - position);
                        if (bytes.length < expected || !java.util.Arrays.equals(bytes, 0, expected, linear, position,
                                position + expected)) {
                            return operation + " at byte " + position + " gives " + bytes.length + " other bytes";
                        }
                        position += bytes.length;
                    }
                    case "skip" -> {
                        var skipped = pcm.skip(amount);
                        if (skipped < 0 || skipped > amount || skipped % frame != 0) {
                            return operation + " at byte " + position + " skips " + skipped;
                        }
                        position += (int) skipped;
                    }
                    case "mark" -> {
                        if (pcm.markSupported()) {
                            pcm.mark(Integer.MAX_VALUE);
                            mark = position;
                        }
                    }
                    case "reset" -> {
                        if (mark >= 0) {
                            pcm.reset();
                            position = mark;
                        }
                    }
                    default -> {
                        var available = pcm.available();
                        if (available < 0) {
                            return "available() is " + available;
                        }
                    }
                }
                if (position >= linear.length) {
                    return null;
                }
            }
            return null;
        }
    }
}
