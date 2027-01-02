package com.github.auties00.smalt.harness.content;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Every way to say where the channels of a sound belong: each speaker plays the samples that ffmpeg gives it. Every
 * channel holds a level of its own, so that two that change places are seen.
 */
@Tag("harness")
@Tag("harness-content")
@DisplayName("Content of channel layouts")
class SpeakerContentTest {
    private static final int FRAMES = 480;

    /** The layout tags of Core Audio Types, CoreAudioBaseTypes.h, by the channels each has; 147 is TMH 10.2 discrete. */
    private static final Map<Integer, Integer> TAGS = tags();

    /** The names ffmpeg gives the speakers. */
    private static final Map<String, Speaker> SPEAKERS = new TreeMap<>(Map.ofEntries(Map.entry("FL", Speaker.FRONT_LEFT),
            Map.entry("FR", Speaker.FRONT_RIGHT), Map.entry("FC", Speaker.FRONT_CENTER), Map.entry("LFE", Speaker
                    .LOW_FREQUENCY), Map.entry("BL", Speaker.BACK_LEFT), Map.entry("BR", Speaker.BACK_RIGHT), Map.entry("FLC",
                    Speaker.FRONT_LEFT_OF_CENTER), Map.entry("FRC", Speaker.FRONT_RIGHT_OF_CENTER), Map.entry("BC", Speaker
                    .BACK_CENTER), Map.entry("SL", Speaker.SIDE_LEFT), Map.entry("SR", Speaker.SIDE_RIGHT), Map.entry("TC",
                    Speaker.TOP_CENTER), Map.entry("TFL", Speaker.TOP_FRONT_LEFT), Map.entry("TFC", Speaker.TOP_FRONT_CENTER),
            Map.entry("TFR", Speaker.TOP_FRONT_RIGHT), Map.entry("TBL", Speaker.TOP_BACK_LEFT), Map.entry("TBC", Speaker
                    .TOP_BACK_CENTER), Map.entry("TBR", Speaker.TOP_BACK_RIGHT), Map.entry("WL", Speaker.WIDE_LEFT), Map.entry("WR",
                    Speaker.WIDE_RIGHT), Map.entry("SDL", Speaker.SURROUND_DIRECT_LEFT), Map.entry("SDR", Speaker
                    .SURROUND_DIRECT_RIGHT), Map.entry("LFE2", Speaker.LOW_FREQUENCY_2), Map.entry("TSL", Speaker.TOP_SIDE_LEFT),
            Map.entry("TSR", Speaker.TOP_SIDE_RIGHT), Map.entry("BFC", Speaker.BOTTOM_FRONT_CENTER), Map.entry("BFL", Speaker
                    .BOTTOM_FRONT_LEFT), Map.entry("BFR", Speaker.BOTTOM_FRONT_RIGHT)));

    private static Map<Integer, Integer> tags() {
        var tags = new TreeMap<Integer, Integer>();
        var counts = "122222244568833445555666678888834345455676778";
        for (var index = 0; index < counts.length(); index++) {
            tags.put(100 + index, counts.charAt(index) - '0');
        }
        counts = "7234445677778888888845666777788899788";
        for (var index = 0; index < counts.length(); index++) {
            tags.put(148 + index, counts.charAt(index) - '0');
        }
        return tags;
    }

    /**
     * A file and the same one without the chunk that names the speakers, or {@code null}.
     */
    private record Input(String container, int channels, byte[] file, byte[] silent) {
    }

    private static List<Case<Input>> inputs() {
        var cases = new ArrayList<Case<Input>>();
        TAGS.forEach((tag, channels) -> {
            cases.add(new Case<>("caf", "tag-" + tag, new Input("caf", channels, caf(channels, chan(tag << 16 | channels, 0)), caf(channels, null))));
            cases.add(new Case<>("aiff", "tag-" + tag, new Input("aiff", channels, aiff(channels, chan(tag << 16 | channels, 0)), aiff(channels, null))));
        });
        // the masks of the usual layouts (ksmedia.h), then any of the 18 bits
        var masks = new ArrayList<>(List.of(0x4, 0x3, 0xB, 0x7, 0x107, 0x33, 0x603, 0x37, 0x607, 0x3F, 0x60F, 0x13F, 0x70F, 0x637, 0x63F,
                0xFF, 0x2D63F & 0x3FFFF, 0x503F, 0x560F));
        var random = new Random(4);
        while (masks.size() < 60) {
            var mask = random.nextInt(1, 1 << 18) & random.nextInt(1 << 18);
            if (Integer.bitCount(mask) > 0 && Integer.bitCount(mask) <= 8 && !masks.contains(mask)) {
                masks.add(mask);
            }
        }
        for (var mask : masks) {
            var channels = Integer.bitCount(mask);
            var name = "mask-" + Integer.toHexString(mask);
            cases.add(new Case<>("wav", name, new Input("wav", channels, wav(channels, mask), null)));
            // kAudioChannelLayoutTag_UseChannelBitmap is 1 << 16
            cases.add(new Case<>("caf", name, new Input("caf", channels, caf(channels, chan(1 << 16, mask)), caf(channels, null))));
        }
        return cases;
    }

    @TestFactory
    @DisplayName("each speaker plays what ffmpeg gives it")
    Stream<DynamicTest> speakers() throws Exception {
        return Check.of(SpeakerContentTest.class).cases("speakers", inputs(), SpeakerContentTest::speakers);
    }

    private static void speakers(Input input, CaseRun run) throws Exception {
        var file = Scratch.directory("content").resolve("speakers-" + Arrays.hashCode(input.file()) + "." + input.container());
        Files.write(file, input.file());
        var theirs = ffmpeg(run, file, input.channels());
        var ours = smalt(run, file, input.channels(), theirs == null);
        Files.delete(file);
        if (theirs == null) {
            throw Skip.now("input:unnamed-layout", "ffmpeg names no speakers, Smalt says " + ours);
        }
        var cause = "";
        if (input.silent() != null) {
            Files.write(file, input.silent());
            cause = smalt(run, file, input.channels(), false).equals(ours) ? ", as for a file that names no speakers" : "";
            Files.delete(file);
        }
        for (var sides : List.of(ours, theirs)) {
            if (!sides.containsKey(Speaker.BACK_LEFT) && !sides.containsKey(Speaker.BACK_RIGHT) && sides.containsKey(Speaker.SIDE_LEFT)
                    && sides.containsKey(Speaker.SIDE_RIGHT)) {
                // the only surround pair: Core Audio calls it the back one of WAVE (CoreAudioBaseTypes.h, LeftSurround), ffmpeg the side one
                sides.put(Speaker.BACK_LEFT, sides.remove(Speaker.SIDE_LEFT));
                sides.put(Speaker.BACK_RIGHT, sides.remove(Speaker.SIDE_RIGHT));
            }
        }
        run.expect("speakers", ours.equals(theirs), "Smalt plays " + ours + ", ffmpeg " + theirs + cause);
    }

    /** Returns which channel of the file each speaker plays. */
    private static Map<Speaker, String> smalt(CaseRun run, Path file, int channels, boolean unnamed) throws Exception {
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            var layout = reader.layout();
            run.expect("channels", layout.channels() == channels, "Smalt reads " + layout.channels() + " channels of " + channels);
            var planes = new float[layout.channels()][FRAMES + 1];
            var count = 0;
            for (var block = reader.read(); block != null; block = reader.read()) {
                for (var channel = 0; channel < planes.length; channel++) {
                    System.arraycopy(block.planes()[channel], 0, planes[channel], count, Math.min(block.frames(), FRAMES + 1 - count));
                }
                count += block.frames();
            }
            run.expect("length", count == FRAMES, count + " samples of " + FRAMES);
            var speakers = new TreeMap<Speaker, String>();
            for (var channel = 0; channel < planes.length; channel++) {
                // what ffmpeg does not name stays in the order of the file
                run.expect("order", !unnamed || level(planes[channel]).equals(Integer.toString(channel + 1)), "channel " + channel + " holds "
                        + level(planes[channel]));
                speakers.merge(layout.speakers().get(channel), level(planes[channel]), (one, other) -> one + "," + other);
            }
            return speakers;
        }
    }

    /** Returns which channel of the file a plane is, by its level, or every level there is if it is none of them. */
    private static String level(float[] plane) {
        var levels = new java.util.TreeSet<String>();
        for (var index = 0; index < FRAMES; index++) {
            var level = plane[index] * 32768 / 1000;
            levels.add(level == Math.rint(level) ? Integer.toString((int) level) : Float.toString(level));
        }
        return String.join("/", levels);
    }

    private static Map<Speaker, String> ffmpeg(CaseRun run, Path file, int channels) throws Exception {
        var answer = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_entries", "stream=channels,channel_layout",
                file.toString());
        var stated = String.valueOf(Json.at(answer, "streams", 0, "channel_layout"));
        var names = names(run).getOrDefault(stated, stated.replaceAll(".*\\((.*)\\)", "$1"));
        var speakers = names.split("\\+");
        if (speakers.length != channels || !Arrays.stream(speakers).allMatch(SPEAKERS::containsKey)) {
            run.measure("ffmpeg", stated);
            return null;
        }
        var bytes = ByteBuffer.wrap(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", file.toString(), "-f", "s16le", "-"))
                .order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        var levels = new TreeMap<Speaker, String>();
        for (var channel = 0; channel < channels; channel++) {
            var plane = new float[FRAMES];
            for (var frame = 0; frame < FRAMES; frame++) {
                plane[frame] = bytes.get(frame * channels + channel) / 32768f;
            }
            levels.put(SPEAKERS.get(speakers[channel]), level(plane));
        }
        return levels;
    }

    private static Map<String, String> layouts;

    /** {@return the speakers of each layout that ffmpeg has a name for, as it lists them itself} */
    private static synchronized Map<String, String> names(CaseRun run) throws Exception {
        if (layouts == null) {
            var names = new TreeMap<String, String>();
            new String(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-layouts"), StandardCharsets.UTF_8).lines().map(line -> line
                    .split("\\s+")).filter(words -> words.length == 2 && words[1].matches("[A-Z0-9]+(\\+[A-Z0-9]+)*")).forEach(words ->
                    names.put(words[0], words[1]));
            layouts = names;
        }
        return layouts;
    }

    /** Samples of 16 bits: channel {@code n} holds {@code 1000 * (n + 1)}. */
    private static byte[] samples(int channels, ByteOrder order) {
        var data = ByteBuffer.allocate(FRAMES * channels * 2).order(order);
        for (var index = 0; index < FRAMES * channels; index++) {
            data.putShort((short) (1000 * (index % channels + 1)));
        }
        return data.array();
    }

    /** An AudioChannelLayout: the tag, the bitmap and no descriptions. */
    private static byte[] chan(int tag, int bitmap) {
        return ByteBuffer.allocate(12).putInt(tag).putInt(bitmap).putInt(0).array();
    }

    /** Apple Core Audio Format Specification 1.0. */
    private static byte[] caf(int channels, byte[] layout) {
        var data = samples(channels, ByteOrder.BIG_ENDIAN);
        var chunk = layout == null ? new byte[0] : ByteBuffer.allocate(12 + layout.length).put("chan".getBytes(StandardCharsets.US_ASCII))
                .putLong(layout.length).put(layout).array();
        return ByteBuffer.allocate(8 + 12 + 32 + chunk.length + 12 + 4 + data.length).put("caff".getBytes(StandardCharsets
                        .US_ASCII)).putShort((short) 1).putShort((short) 0).put("desc".getBytes(StandardCharsets.US_ASCII)).putLong(32)
                .putDouble(48_000).put("lpcm".getBytes(StandardCharsets.US_ASCII)).putInt(0).putInt(2 * channels).putInt(1).putInt(
                        channels).putInt(16).put(chunk).put("data"
                        .getBytes(StandardCharsets.US_ASCII)).putLong(4 + data.length).putInt(0).put(data).array();
    }

    /** AIFF 1.3 with the CHAN chunk of Core Audio. */
    private static byte[] aiff(int channels, byte[] layout) {
        var data = samples(channels, ByteOrder.BIG_ENDIAN);
        var chunk = layout == null ? new byte[0] : ByteBuffer.allocate(8 + layout.length).put("CHAN".getBytes(StandardCharsets.US_ASCII))
                .putInt(layout.length).put(layout).array();
        var size = 4 + 8 + 18 + chunk.length + 8 + 8 + data.length;
        return ByteBuffer.allocate(8 + size).put("FORM".getBytes(StandardCharsets.US_ASCII)).putInt(size).put("AIFFCOMM".getBytes(
                        StandardCharsets.US_ASCII)).putInt(18).putShort((short) channels).putInt(FRAMES).putShort((short) 16)
                // 48,000 as a number of 80 bits
                .putShort((short) 0x400E).putLong(0xBB80L << 48).put(chunk).put("SSND".getBytes(StandardCharsets.US_ASCII)).putInt(8 + data.length).putLong(0).put(data).array();
    }

    /** WAVEFORMATEXTENSIBLE. */
    private static byte[] wav(int channels, int mask) {
        var data = samples(channels, ByteOrder.LITTLE_ENDIAN);
        return ByteBuffer.allocate(12 + 8 + 40 + 8 + data.length).order(ByteOrder.LITTLE_ENDIAN).put("RIFF".getBytes(StandardCharsets
                        .US_ASCII)).putInt(4 + 8 + 40 + 8 + data.length).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(40)
                .putShort((short) 0xFFFE).putShort((short) channels).putInt(48_000).putInt(48_000 * 2 * channels).putShort((short) (2
                        * channels)).putShort((short) 16).putShort((short) 22).putShort((short) 16).putInt(mask).put(new byte[]{1, 0, 0, 0,
                        0, 0, 0x10, 0, (byte) 0x80, 0, 0, (byte) 0xAA, 0, 0x38, (byte) 0x9B, 0x71}).put("data".getBytes(StandardCharsets
                        .US_ASCII)).putInt(data.length).put(data).array();
    }
}
