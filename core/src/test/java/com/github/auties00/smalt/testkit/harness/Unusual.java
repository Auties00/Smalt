package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Oracle;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Valid files that few tools write: several tracks, large or late chunks, other orders of chunks and bytes after the
 * end.
 */
public final class Unusual {
    /** More than the 64 MiB that some readers are ready to skip; the size of an ID3v2 tag goes up to 256 MiB. */
    private static final int LARGE_TAG = 65 << 20;

    private static final String[] TONE = {"-f", "lavfi", "-i",
            "aevalsrc=0.3*sin(2*PI*440*t)|0.2*sin(2*PI*1250*t):s=44100:d=2.013"};

    private Unusual() {
        throw new AssertionError();
    }

    /** {@return the media files} */
    public static List<Case<Recipe>> files() {
        var cases = new ArrayList<Case<Recipe>>();
        var mp3 = Recipe.ffmpeg("mp3", with("-c:a", "libmp3lame"));
        var wav = Recipe.ffmpeg("wav", with("-bitexact", "-c:a", "pcm_s24le"));
        var m4a = Recipe.ffmpeg("m4a", with("-c:a", "aac"));

        for (var container : List.of("mkv", "mp4", "mov", "webm", "ts")) {
            // the second track is the one a player takes: flagged where the container has a flag, with as many channels
            // as the first, so that nothing else speaks for it
            var codec = container.equals("webm") ? "libopus" : "aac";
            cases.add(new Case<>(container + "/" + codec, "second-track-default", Recipe.ffmpeg(container, "-f",
                    "lavfi", "-i", "sine=440:r=48000:d=2", "-f", "lavfi", "-i", "sine=880:r=48000:d=2", "-map", "0",
                    "-map", "1", "-ac", "2", "-c:a", codec, "-metadata:s:a:0", "language=fin", "-metadata:s:a:1",
                    "language=swe", "-disposition:a:0", "0", "-disposition:a:1", "default")));
        }
        cases.add(new Case<>("matroska/aac", "mkvmerge-second-track-default", Recipe.tool(Oracle.Tool.MKVMERGE, "mka",
                List.of(m4a, m4a), "-q", "-o", "{out}", "--default-track-flag", "0:no", "{0}", "--default-track-flag",
                "0:yes", "{1}")));

        cases.add(new Case<>("mp3/mp3", "tag-of-65-megabytes", Recipe.java("a large ID3v2 tag before an MP3", "mp3",
                List.of(mp3), (inputs, output) -> {
                    try (var out = Files.newOutputStream(output)) {
                        // a title and padding; every byte of a tag size holds seven bits (ID3v2.4 section 3.1)
                        out.write(new byte[]{'I', 'D', '3', 4, 0, 0});
                        out.write(sevens(LARGE_TAG));
                        out.write("TIT2".getBytes(StandardCharsets.US_ASCII));
                        out.write(sevens(6));
                        out.write(new byte[]{0, 0, 3, 'T', 'i', 't', 'l', 'e'});
                        out.write(new byte[LARGE_TAG - 16]);
                        out.write(stripped(Files.readAllBytes(inputs.getFirst())));
                    }
                })));
        cases.add(new Case<>("mp3/mp3", "trailing-zeros", appended(mp3, "mp3", new byte[4096])));
        cases.add(new Case<>("mp3/mp3", "lame-cbr", Recipe.tool(Oracle.Tool.LAME, "mp3", List.of(Recipe.ffmpeg("wav",
                with("-bitexact"))), "--quiet", "-b", "128", "{0}", "{out}")));
        cases.add(new Case<>("mp3/mp3", "lame-no-tag", Recipe.tool(Oracle.Tool.LAME, "mp3", List.of(Recipe.ffmpeg(
                "wav", with("-bitexact"))), "--quiet", "-V2", "-t", "{0}", "{out}")));
        cases.add(new Case<>("mp3/mp3", "lame-vbr", Recipe.tool(Oracle.Tool.LAME, "mp3", List.of(Recipe.ffmpeg("wav",
                with("-bitexact"))), "--quiet", "-V2", "{0}", "{out}")));

        cases.add(new Case<>("wav/pcm", "late-fmt", Recipe.java("a WAV with 3 MB before fmt", "wav", List.of(wav),
                (inputs, output) -> Files.write(output, beforeFormat(Files.readAllBytes(inputs.getFirst()))))));
        cases.add(new Case<>("wav/pcm", "trailing-junk", appended(wav, "wav", "junk after the end of the RIFF chunk"
                .getBytes(StandardCharsets.US_ASCII))));
        cases.add(new Case<>("wav/pcm", "endless-data-size", Recipe.java("a WAV from a pipe", "wav", List.of(wav),
                (inputs, output) -> {
                    // what a writer that cannot seek leaves behind
                    var data = Files.readAllBytes(inputs.getFirst());
                    var buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
                    buffer.putInt(4, -1);
                    buffer.putInt(position(data, "data") + 4, -1);
                    Files.write(output, data);
                })));
        cases.add(new Case<>("aiff/pcm", "late-comm", Recipe.java("an AIFF with its sound before COMM", "aiff",
                List.of(Recipe.ffmpeg("aiff", with("-bitexact", "-c:a", "pcm_s16be"))), (inputs, output) ->
                        Files.write(output, commonLast(Files.readAllBytes(inputs.getFirst()))))));
        for (var layout : List.of(Map.entry("3.0", 3), Map.entry("5.1(side)", 6), Map.entry("7.1", 8))) {
            // a chunk CHAN names the speakers, in another order than that of their number
            cases.add(new Case<>("aiff/pcm", "speakers-" + layout.getKey(), Recipe.ffmpeg("aiff", "-f", "lavfi", "-i", "aevalsrc="
                    + IntStream.range(0, layout.getValue()).mapToObj(channel -> "0.3*sin(2*PI*" + (200 + 100 * channel) + "*t)")
                    .collect(Collectors.joining("|")) + ":c=" + layout.getKey() + ":d=1:s=44100", "-c:a", "pcm_s16be")));
        }

        cases.add(new Case<>("mp4/aac", "large-free-box", Recipe.java("an MP4 with 3 MB of free space first", "m4a",
                List.of(m4a.then("m4a", "-c", "copy", "-movflags", "empty_moov+frag_keyframe+default_base_moof")),
                (inputs, output) -> Files.write(output, freeFirst(Files.readAllBytes(inputs.getFirst()))))));
        cases.add(new Case<>("mp4/aac", "index-first", m4a.then("m4a", "-c", "copy", "-movflags", "faststart")));
        cases.add(new Case<>("mp4/aac", "trailing-junk", appended(m4a, "m4a", new byte[]{0, 0, 0, 24, 'f', 'r', 'e',
                'e', 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 0, 0, 0})));

        var flac = Recipe.tool(Oracle.Tool.FLAC, "flac", List.of(wav), "-s", "-f", "-o", "{out}", "{0}");
        cases.add(new Case<>("flac/flac", "reference-encoder-24-bit", flac));
        cases.add(new Case<>("flac/flac", "no-seek-table-large-padding", Recipe.tool(Oracle.Tool.FLAC, "flac",
                List.of(wav), "-s", "-f", "--no-seektable", "--padding=3000000", "-o", "{out}", "{0}")));
        cases.add(new Case<>("flac/flac", "in-ogg", flac.then("oga", "-c", "copy")));
        cases.add(new Case<>("flac/flac", "unknown-length", Recipe.java("a FLAC without a sample count", "flac",
                List.of(flac), (inputs, output) -> {
                    var data = Files.readAllBytes(inputs.getFirst());
                    // the count is the last 36 bits before the MD5 of the first block (RFC 9639 section 8.2)
                    data[21] &= (byte) 0xF0;
                    data[22] = data[23] = data[24] = data[25] = 0;
                    Files.write(output, data);
                })));
        return cases;
    }

    /** {@return the pictures and animations} */
    public static List<Case<Recipe>> pictures() {
        var cases = new ArrayList<Case<Recipe>>();
        var animation = animation("apng", "rgb24", "apng");
        var deep = animation("apng", "rgba64be", "apng");
        cases.add(new Case<>("apng", "defaults", animation));
        cases.add(new Case<>("apng", "16-bit", deep));
        cases.add(new Case<>("apng", "text-of-70-kilobytes-first", Recipe.java("an APNG with 70 KB of text before its"
                + " acTL chunk", "apng", List.of(animation), (inputs, output) -> Files.write(output,
                textFirst(Files.readAllBytes(inputs.getFirst()), 70_000)))));
        cases.add(new Case<>("apng", "text-of-1-megabyte-first", Recipe.java("an APNG with 1 MB of text before its"
                + " acTL chunk", "apng", List.of(animation), (inputs, output) -> Files.write(output,
                textFirst(Files.readAllBytes(inputs.getFirst()), 1 << 20)))));
        // named apng, since ffprobe takes a file named png for a single picture
        cases.add(new Case<>("apng", "trailing-junk", appended(animation, "apng", new byte[1000])));
        cases.add(new Case<>("png", "16-bit", still("png", "rgb48be", "png")));
        cases.add(new Case<>("png", "text-of-70-kilobytes-first", Recipe.java("a PNG with 70 KB of text", "png",
                List.of(still("png", "rgb24", "png")), (inputs, output) -> Files.write(output,
                        textFirst(Files.readAllBytes(inputs.getFirst()), 70_000)))));
        cases.add(new Case<>("gif", "animation", animation("gif", "bgr8", "gif")));
        cases.add(new Case<>("webp", "animation", animation("webp", "bgra", "libwebp_anim", "-lossless", "1")));
        cases.add(new Case<>("webp", "lossless", still("webp", "bgra", "libwebp", "-lossless", "1")));
        cases.add(new Case<>("avif", "animation-10-bit", animation("avif", "yuv444p10le", "libaom-av1", "-cpu-used",
                "8")));
        cases.add(new Case<>("jxl", "16-bit", Recipe.tool(Oracle.Tool.CJXL, "jxl", List.of(still("png", "rgb48be",
                "png")), "--quiet", "-d", "0", "{0}", "{out}")));
        for (var kind : List.of("gray", "ya8", "rgba")) {
            // the picture is opaque on one side and clear on the other, and no two rows or columns of it are alike
            cases.add(new Case<>("jxl", kind.equals("gray") ? "grey" : kind.equals("ya8") ? "grey-alpha" : "alpha", Recipe.tool(Oracle.Tool.CJXL,
                    "jxl", List.of(Recipe.ffmpeg("png", "-f", "lavfi", "-i", "nullsrc=s=71x43,format=rgba,geq=" + (kind.equals("rgba")
                            ? "r='X*3+10':g='Y*5+20':b='255-X-Y'" : "r='X*2+Y*2':g='X*2+Y*2':b='X*2+Y*2'")
                            + ":a='X*255/70'", "-frames:v", "1", "-pix_fmt", kind)), "--quiet", "-d", "0", "{0}", "{out}")));
        }
        cases.add(new Case<>("jxl", "animation", Recipe.tool(Oracle.Tool.CJXL, "jxl", List.of(animation), "--quiet",
                "-d", "0", "{0}", "{out}")));
        cases.add(new Case<>("jxl", "animation-16-bit", Recipe.tool(Oracle.Tool.CJXL, "jxl", List.of(deep), "--quiet",
                "-d", "0", "{0}", "{out}")));
        cases.add(new Case<>("tiff", "16-bit", still("tiff", "rgb48le", "tiff")));
        cases.add(new Case<>("bmp", "trailing-junk", appended(still("bmp", "bgr24", "bmp"), "bmp", new byte[1000])));
        cases.add(new Case<>("jpeg", "trailing-junk", appended(still("jpg", "yuvj420p", "mjpeg"), "jpg",
                new byte[1000])));
        return cases;
    }

    /** The frames of an animation, whose sides, length and delays are like no default. */
    private static Recipe animation(String extension, String pixels, String encoder, String... options) {
        return picture(extension, 7, pixels, encoder, options);
    }

    private static Recipe still(String extension, String pixels, String encoder, String... options) {
        return picture(extension, 1, pixels, encoder, options);
    }

    private static Recipe picture(String extension, int frames, String pixels, String encoder, String... options) {
        var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", "gradients=size=71x43:rate=8:seed=5:speed=0.3:"
                + "c0=0x4080ff:c1=0xff2010:nb_colors=2", "-frames:v", Integer.toString(frames), "-pix_fmt", pixels,
                "-c:v", encoder));
        arguments.addAll(List.of(options));
        return Recipe.ffmpeg(extension, arguments.toArray(String[]::new));
    }

    /** Puts a comment after the header of a PNG; text chunks go anywhere between the first and the last. */
    private static byte[] textFirst(byte[] png, int length) {
        // the signature and the header chunk
        var header = 8 + 25;
        var chunk = ByteBuffer.allocate(12 + length).putInt(length).put("tEXtComment\0".getBytes(
                StandardCharsets.US_ASCII));
        while (chunk.position() < 8 + length) {
            chunk.put((byte) ('a' + chunk.position() % 26));
        }
        var crc = new java.util.zip.CRC32();
        crc.update(chunk.array(), 4, 4 + length);
        chunk.putInt((int) crc.getValue());
        return ByteBuffer.allocate(png.length + chunk.capacity()).put(png, 0, header).put(chunk.array()).put(png,
                header, png.length - header).array();
    }

    private static String[] with(String... options) {
        var all = new ArrayList<>(List.of(TONE));
        all.addAll(List.of(options));
        return all.toArray(String[]::new);
    }

    private static Recipe appended(Recipe input, String extension, byte[] tail) {
        return Recipe.java("a file with " + tail.length + " bytes after its end", extension, List.of(input),
                (inputs, output) -> {
                    var out = new ByteArrayOutputStream();
                    out.write(Files.readAllBytes(inputs.getFirst()));
                    out.write(tail);
                    Files.write(output, out.toByteArray());
                });
    }

    private static byte[] sevens(int size) {
        return new byte[]{(byte) (size >> 21 & 0x7F), (byte) (size >> 14 & 0x7F), (byte) (size >> 7 & 0x7F),
                (byte) (size & 0x7F)};
    }

    /** Returns an MP3 without the ID3v2 tag before it. */
    private static byte[] stripped(byte[] mp3) {
        if (mp3[0] != 'I') {
            return mp3;
        }
        var size = 10 + (mp3[6] << 21 | mp3[7] << 14 | mp3[8] << 7 | mp3[9]);
        return java.util.Arrays.copyOfRange(mp3, size, mp3.length);
    }

    private static int position(byte[] data, String id) {
        for (var position = 12; ; position++) {
            if (new String(data, position, 4, StandardCharsets.ISO_8859_1).equals(id)) {
                return position;
            }
        }
    }

    /** Puts a chunk of an unknown type before the format chunk, which readers have to skip. */
    private static byte[] beforeFormat(byte[] wav) {
        var chunk = 3 << 20;
        var out = ByteBuffer.allocate(wav.length + 8 + chunk).order(ByteOrder.LITTLE_ENDIAN);
        out.put(wav, 0, 12).put("LGWV".getBytes(StandardCharsets.US_ASCII)).putInt(chunk).position(20 + chunk);
        out.put(wav, 12, wav.length - 12).putInt(4, out.capacity() - 8);
        return out.array();
    }

    /** Moves the common chunk behind the sound data: the order of the chunks is free (AIFF 1.3, "Chunks"). */
    private static byte[] commonLast(byte[] aiff) {
        var common = position(aiff, "COMM");
        var size = 8 + ByteBuffer.wrap(aiff).getInt(common + 4);
        var out = new ByteArrayOutputStream();
        out.write(aiff, 0, common);
        out.write(aiff, common + size, aiff.length - common - size);
        out.write(aiff, common, size);
        return out.toByteArray();
    }

    /** Puts free space after the file type box; the fragments address their data from themselves. */
    private static byte[] freeFirst(byte[] mp4) {
        var type = ByteBuffer.wrap(mp4).getInt(0);
        var free = 3 << 20;
        var out = ByteBuffer.allocate(mp4.length + free);
        out.put(mp4, 0, type).putInt(free).put("free".getBytes(StandardCharsets.US_ASCII)).position(type + free);
        out.put(mp4, type, mp4.length - type);
        return out.array();
    }
}
