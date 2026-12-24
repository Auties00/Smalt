package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Oracle;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * The files opened in every way: those of {@link Samples}, and some whose layout decides how they can be opened: an
 * index in front, none at all, a lot of metadata before the media, two tracks to choose from, sizes nobody filled in;
 * and streams that never end.
 */
public final class Openings {
    /** More than the 64 MiB some readers skip, and far below the 256 MiB an ID3v2 tag may take. */
    private static final int LARGE_TAG = 65 << 20;

    /**
     * A stream without an end.
     *
     * @param sample the file it begins with
     * @param tail returns what follows, over and over, given the file
     */
    public record Endless(Samples.Sample sample, java.util.function.UnaryOperator<byte[]> tail) {
    }

    private Openings() {
        throw new AssertionError();
    }

    /**
     * {@return the rows with audio to play, those of {@link Samples} included, but for MP2, which Smalt carries and
     * does not decode}
     */
    public static List<Samples.Sample> audio() {
        var rows = new ArrayList<>(Samples.audio().stream().filter(row -> !row.format().endsWith("/mp2")).toList());
        rows.add(row("mp4/aac", "index-first", sample("mp4/aac", "defaults"), "m4a", "-c", "copy", "-movflags",
                "faststart"));
        rows.add(row("mp4/aac", "fragmented", sample("mp4/aac", "defaults"), "m4a", "-c", "copy", "-movflags",
                "empty_moov+default_base_moof", "-frag_duration", "1000000"));
        rows.add(row("matroska/aac", "live", sample("matroska/aac", "defaults"), "mka", "-c", "copy", "-live", "1"));
        for (var container : List.of("mp4", "matroska")) {
            // the first track is mono, the default one stereo and of another pitch
            rows.add(new Samples.Sample(container + "/aac", "second-track-default", seconds -> Recipe.ffmpeg(
                    container.equals("mp4") ? "mp4" : "mka", "-f", "lavfi", "-i", "sine=f=300:r=44100:d=" + seconds,
                    "-f", "lavfi", "-i", "aevalsrc=0.3*sin(2*PI*500*t)|0.2*sin(2*PI*700*t):s=44100:d=" + seconds,
                    "-map", "0", "-map", "1", "-c:a", "aac", "-disposition:a:0", "0", "-disposition:a:1", "default")));
        }
        for (var row : List.of(List.of("wav/pcm", "wav", "pcm_s16le"), List.of("flac/flac", "flac", "flac"),
                List.of("mp4/aac", "m4a", "aac"), List.of("ogg/opus", "ogg", "libopus"))) {
            // the other rows have the same sound in every channel; the noise makes every moment different
            rows.add(new Samples.Sample(row.get(0), "channels-differ", seconds -> Recipe.ffmpeg(row.get(1), "-f",
                    "lavfi", "-i", "aevalsrc=0.3*sin(2*PI*500*t)+0.1*random(1)|0.2*sin(2*PI*700*t)+0.1*random(2)"
                    + ":s=48000:d="                    + seconds, "-c:a", row.get(2))));
        }
        rows.add(new Samples.Sample("mp3/mp3", "large-tag", seconds -> edited("ID3v2 tag of 65 MiB", "mp3",
                sample("mp3/mp3", "defaults").seconds(seconds), Openings::withLargeTag)));
        rows.add(new Samples.Sample("flac/flac", "large-picture", seconds -> Recipe.tool(Oracle.Tool.FFMPEG, "flac",
                List.of(sample("flac/flac", "defaults").seconds(seconds)), "-v", "error", "-y", "-i", "{0}", "-f",
                "lavfi", "-i", "testsrc2=size=2000x1500:rate=1,noise=alls=80:all_seed=7", "-map", "0", "-map", "1",
                "-frames:v", "1", "-c:a", "copy", "-c:v", "png", "-disposition:v", "attached_pic", "-fflags",
                "+bitexact", "{out}")));
        rows.add(new Samples.Sample("wav/pcm", "unknown-size", seconds -> edited("sizes of a pipe", "wav",
                sample("wav/pcm", "defaults").seconds(seconds), Openings::withoutSizes)));
        return List.copyOf(rows);
    }

    /**
     * Returns whether a file does not say how long it is, so that a reader finds out at its end, and does not know
     * before that end is there: frames one after the other, pages and fragments with a time each, and sizes left open.
     *
     * @param sample the file
     * @return {@code true} if its length has to be measured
     */
    public static boolean measured(Samples.Sample sample) {
        return sample.format().startsWith("adts/") || sample.format().startsWith("ogg/")
                || sample.format().startsWith("mpegts/") || List.of("fragmented", "live", "unknown-size").contains(
                        sample.options());
    }

    /** {@return the rows with pictures to play, those of {@link Samples} included} */
    public static List<Samples.Sample> video() {
        var rows = new ArrayList<>(Samples.video());
        for (var codec : List.of("h264", "hevc")) {
            var sample = Samples.video().stream().filter(row -> row.format().equals("mp4/" + codec)).findFirst()
                    .orElseThrow();
            rows.add(row("mp4/" + codec, "index-first", sample, "mp4", "-c", "copy", "-movflags", "faststart"));
            rows.add(row("mp4/" + codec, "fragmented", sample, "mp4", "-c", "copy", "-movflags",
                    "frag_keyframe+empty_moov"));
        }
        rows.add(row("matroska/h264", "live", Samples.video().getFirst(), "mkv", "-c", "copy", "-live", "1"));
        return List.copyOf(rows);
    }

    /** {@return the streams without an end, of every format that can be read as it arrives} */
    public static List<Case<Endless>> endless() {
        var rows = new ArrayList<Case<Endless>>();
        // these formats are streams: the file again is the next song
        for (var name : List.of("adts/aac", "mp3/mp3", "ogg/opus", "ogg/vorbis", "mpegts/aac", "mpegts/ac3")) {
            endless(rows, sample(name, "defaults"), file -> file);
        }
        // a box or an element that means nothing may follow the media any number of times
        var free = box("free");
        endless(rows, find(audio(), "mp4/aac", "index-first"), file -> free);
        endless(rows, find(audio(), "mp4/aac", "fragmented"), file -> free);
        var unknown = new byte[1 << 16];
        unknown[0] = (byte) 0xEC;
        // an EBML Void element, its size in two bytes
        ByteBuffer.wrap(unknown, 1, 3).put((byte) 0x20).putShort((short) (unknown.length - 4));
        endless(rows, find(audio(), "matroska/aac", "live"), file -> unknown);
        // silence, for as long as the pipe is open
        endless(rows, find(audio(), "wav/pcm", "unknown-size"), file -> new byte[1 << 16]);
        return List.copyOf(rows);
    }

    private static void endless(List<Case<Endless>> rows, Samples.Sample sample,
                                java.util.function.UnaryOperator<byte[]> tail) {
        rows.add(new Case<>(sample.format(), sample.options(), new Endless(sample, tail)));
    }

    private static byte[] box(String type) {
        var box = ByteBuffer.allocate(1 << 16);
        box.putInt(box.capacity()).put(type.getBytes(StandardCharsets.US_ASCII));
        return box.array();
    }

    private static Samples.Sample sample(String format, String options) {
        return find(Samples.audio(), format, options);
    }

    private static Samples.Sample find(List<Samples.Sample> rows, String format, String options) {
        return rows.stream().filter(row -> row.format().equals(format) && row.options().equals(options)).findFirst()
                .orElseThrow();
    }

    private static Samples.Sample row(String format, String options, Samples.Sample sample, String extension,
                                      String... arguments) {
        return new Samples.Sample(format, options, seconds -> sample.seconds(seconds).then(extension, arguments));
    }

    @FunctionalInterface
    private interface Edit {
        byte[] apply(byte[] file) throws IOException;
    }

    private static Recipe edited(String name, String extension, Recipe input, Edit edit) {
        return Recipe.java(name, extension, List.of(input), (List<Path> inputs, Path output) -> Files.write(output,
                edit.apply(Files.readAllBytes(inputs.getFirst()))));
    }

    /** Puts an ID3v2.4 tag with one private frame of noise in front, in place of the tag that is there. */
    private static byte[] withLargeTag(byte[] mp3) throws IOException {
        var start = 0;
        if (mp3[0] == 'I' && mp3[1] == 'D' && mp3[2] == '3') {
            start = 10 + (mp3[6] << 21 | mp3[7] << 14 | mp3[8] << 7 | mp3[9]);
        }
        var out = new ByteArrayOutputStream(LARGE_TAG + mp3.length);
        out.writeBytes(new byte[]{'I', 'D', '3', 4, 0, 0});
        out.writeBytes(synchsafe(LARGE_TAG));
        out.writeBytes(new byte[]{'P', 'R', 'I', 'V'});
        out.writeBytes(synchsafe(LARGE_TAG - 10));
        out.writeBytes(new byte[2]);
        var data = new byte[LARGE_TAG - 10];
        new Random(5).nextBytes(data);
        for (var index = 0; index < data.length; index++) {
            // no byte of the tag looks like the start of a frame, which unsynchronization would have to hide
            data[index] &= 0x7F;
        }
        data[7] = 0;
        out.writeBytes(data);
        out.write(mp3, start, mp3.length - start);
        return out.toByteArray();
    }

    private static byte[] synchsafe(int value) {
        return new byte[]{(byte) (value >> 21 & 0x7F), (byte) (value >> 14 & 0x7F), (byte) (value >> 7 & 0x7F),
                (byte) (value & 0x7F)};
    }

    /** Sets the sizes of the RIFF and data chunks to what a program writes that cannot go back to fill them in. */
    private static byte[] withoutSizes(byte[] wav) {
        var buffer = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(4, -1);
        for (var position = 12; ; position += 8 + buffer.getInt(position + 4)) {
            if (buffer.getInt(position) == 0x61746164) {
                buffer.putInt(position + 4, -1);
                return wav;
            }
        }
    }
}
