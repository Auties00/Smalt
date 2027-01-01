package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.transcode.OutputContainer;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * The table of generated media files the checks share: container x codec x options, each in any length. Every stream is
 * coded by an outside tool with the defaults of its encoder, so that features an encoder turns on by itself (noise
 * substitution, B-pyramids, a key frame every 250 frames) are there, unless the name of the options says otherwise.
 *
 * <p>Slow encoders code a clip that is then repeated without coding it again; the timestamps of the repeats are
 * regular.
 */
public final class Samples {
    /** The length of the short files, in seconds. */
    public static final int SHORT = 60;

    /** The length of the long files, in seconds: ten times the short ones, so that a cost that grows shows. */
    public static final int LONG = 600;

    /** Music-like stereo content with transients and noise, which makes the encoders use all of their tools. */
    private static final String MUSIC = "aevalsrc=0.25*sin(2*PI*440*t)+0.15*sin(2*PI*3100*t)*gt(mod(t\\,0.37)\\,0.3)"
            + "+0.05*random(1):s=%d:d=%s";

    /** The packets of a clip that is repeated: 28.4 s of AAC at 44.1 kHz. */
    private static final int CLIP_PACKETS = 1224;

    /**
     * One row of the table.
     *
     * @param format the container and the codec, {@code <container>/<codec>}
     * @param options what sets the row apart, {@code defaults} for the encoder's own choices
     * @param length makes the file of a length
     */
    public record Sample(String format, String options, Length length) {
        /**
         * Returns the recipe of the file of a length.
         *
         * @param seconds the length, {@link #SHORT} or {@link #LONG}; the file may be a little longer
         * @return the recipe
         */
        public Recipe seconds(int seconds) {
            return length.recipe(seconds);
        }
    }

    /** {@return the sample whose sound Smalt's muxer copied into another, if it is one of these} */
    public static java.util.Optional<Sample> copied(Sample sample) {
        return sample.options().equals("smalt-muxer") ? audio().stream().filter(other -> other.options().equals("defaults")
                && other.format().equals(sample.format().endsWith("/opus") ? "ogg/opus" : "mp4/aac")).findFirst()
                : java.util.Optional.empty();
    }

    /** Returns the recipe of the file of a length. */
    @FunctionalInterface
    public interface Length {
        /**
         * Returns the recipe.
         *
         * @param seconds the length in seconds
         * @return the recipe
         */
        Recipe recipe(int seconds);
    }

    private Samples() {
        throw new AssertionError();
    }

    /** {@return the rows as cases} */
    public static List<Case<Sample>> cases(List<Sample> samples) {
        return samples.stream().map(sample -> new Case<>(sample.format(), sample.options(), sample)).toList();
    }

    /** {@return the rows with one audio track} */
    public static List<Sample> audio() {
        var rows = new ArrayList<Sample>();
        // the two kinds of M4A: with every sample 1024 ticks long, as ffmpeg codes it, and with the few irregular ones
        // that the rounded times of a Matroska file leave behind
        rows.add(new Sample("mp4/aac", "defaults", seconds -> aac(seconds).then("m4a", "-c", "copy")));
        rows.add(new Sample("mp4/aac", "copied-from-matroska", seconds -> aac(seconds).then("mka", "-c", "copy")
                .then("m4a", "-c", "copy")));
        rows.add(new Sample("matroska/aac", "defaults", seconds -> aac(seconds).then("mka", "-c", "copy")));
        rows.add(new Sample("matroska/aac", "no-noise-substitution", seconds -> aac(seconds, "-aac_pns", "0")
                .then("mka", "-c", "copy")));
        rows.add(new Sample("mpegts/aac", "defaults", seconds -> aac(seconds).then("ts", "-c", "copy")));
        rows.add(new Sample("adts/aac", "defaults", seconds -> aac(seconds).then("aac", "-c", "copy")));
        // no channel configuration stands for this layout, so every frame carries a program config element
        rows.add(new Sample("adts/aac", "quad-with-pce", seconds -> music("aac", seconds, 44_100, "-ac", "4",
                "-channel_layout", "quad", "-c:a", "aac")));

        // what other muxers make of the same packets: mkvmerge laces them, Smalt's own files must be as cheap to read
        rows.add(new Sample("matroska/aac", "mkvmerge", seconds -> Recipe.tool(Oracle.Tool.MKVMERGE, "mka",
                List.of(aac(seconds)), "-q", "-o", "{out}", "{0}")));
        rows.add(new Sample("mp4/aac", "smalt-muxer", seconds -> muxed(aac(seconds), OutputContainer.MP4, "m4a")));
        rows.add(new Sample("caf/aac", "smalt-muxer", seconds -> muxed(aac(seconds), OutputContainer.CAF, "caf")));
        rows.add(new Sample("webm/opus", "smalt-muxer", seconds -> muxed(opus(seconds), OutputContainer.WEBM, "webm")));

        rows.add(new Sample("mp4/heaac", "v2-conformance-stream", seconds -> repeated(HE_AAC, "m4a", 1024, 7.848,
                seconds)));
        rows.add(new Sample("matroska/heaac", "v2-conformance-stream", seconds -> repeated(HE_AAC, "m4a", 1024, 7.848,
                seconds).then("mka", "-c", "copy")));

        rows.add(new Sample("mp4/usac", "conformance-stream", seconds -> repeated(USAC, "m4a", 1024, 1.0, seconds)));

        rows.add(new Sample("mp3/mp3", "defaults", seconds -> mp3(seconds)));
        rows.add(new Sample("mp3/mp3", "emphasis", seconds -> emphasis(mp3(seconds))));
        rows.add(new Sample("matroska/mp3", "defaults", seconds -> mp3(seconds).then("mka", "-c", "copy")));
        for (var codec : List.of("ac3", "eac3", "mp2")) {
            // each of these encoders codes ten minutes in a few seconds
            for (var container : List.of("matroska", "mpegts")) {
                rows.add(new Sample(container + "/" + codec, "defaults", seconds -> music(codec, seconds, 48_000,
                        "-ac", "2", "-c:a", codec).then(container.equals("matroska") ? "mka" : "ts", "-c", "copy")));
            }
        }
        rows.add(new Sample("ogg/opus", "defaults", Samples::opus));
        rows.add(new Sample("webm/opus", "defaults", seconds -> opus(seconds).then("webm", "-c", "copy")));
        rows.add(new Sample("mp4/opus", "defaults", seconds -> opus(seconds).then("mp4", "-c", "copy")));
        rows.add(new Sample("ogg/vorbis", "defaults", Samples::vorbis));
        rows.add(new Sample("webm/vorbis", "defaults", seconds -> vorbis(seconds).then("webm", "-c", "copy")));
        rows.add(new Sample("flac/flac", "defaults", Samples::flac));
        rows.add(new Sample("matroska/flac", "defaults", seconds -> flac(seconds).then("mka", "-c", "copy")));
        rows.add(new Sample("mp4/alac", "defaults", seconds -> music("m4a", seconds, 22_050, "-ac", "1", "-c:a",
                "alac", "-sample_fmt", "s16p")));
        rows.add(new Sample("wav/pcm", "defaults", seconds -> music("wav", seconds, 16_000, "-ac", "1")));
        rows.add(new Sample("aiff/pcm", "defaults", seconds -> music("aiff", seconds, 16_000, "-ac", "1")));
        rows.add(new Sample("caf/pcm", "defaults", seconds -> music("caf", seconds, 16_000, "-ac", "1")));
        return List.copyOf(rows);
    }

    /** {@return the rows with a video and an audio track} */
    public static List<Sample> video() {
        var rows = new ArrayList<Sample>();
        rows.add(new Sample("mp4/h264", "defaults", seconds -> video("libx264", "mp4", seconds)));
        rows.add(new Sample("matroska/h264", "defaults", seconds -> video("libx264", "mp4", seconds).then("mkv",
                "-c", "copy")));
        rows.add(new Sample("mpegts/h264", "defaults", seconds -> video("libx264", "mp4", seconds).then("ts",
                "-c", "copy")));
        rows.add(new Sample("mp4/hevc", "defaults", seconds -> video("libx265", "mp4", seconds)));
        rows.add(new Sample("webm/vp9", "defaults", seconds -> video("libvpx-vp9", "webm", seconds)));
        rows.add(new Sample("webm/vp8", "defaults", seconds -> video("libvpx", "webm", seconds)));
        rows.add(new Sample("mp4/av1", "defaults", seconds -> video("libsvtav1", "mp4", seconds)));
        return List.copyOf(rows);
    }

    /** An HE-AAC v2 stream of the hosted conformance data, explicitly signaled. */
    private static final Recipe HE_AAC = Recipe.hosted("aac-CT_DecoderCheck-sbr_i-ps_i.mp4");

    /** A USAC (xHE-AAC) stream of FATE, 1 s long. */
    private static final Recipe USAC = Recipe.hosted("aac-usac-xhe_target_level.m4a");

    private static Recipe music(String extension, int seconds, int rate, String... options) {
        var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", MUSIC.formatted(rate, seconds)));
        arguments.addAll(List.of(options));
        return Recipe.ffmpeg(extension, arguments.toArray(String[]::new));
    }

    /** Returns AAC as ffmpeg codes it, a clip of whole packets repeated with exact times. */
    private static Recipe aac(int seconds, String... options) {
        var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", MUSIC.formatted(44_100, "30"), "-ac", "2", "-c:a",
                "aac"));
        arguments.addAll(List.of(options));
        arguments.addAll(List.of("-frames:a", Integer.toString(CLIP_PACKETS)));
        var clip = Recipe.ffmpeg("m4a", arguments.toArray(String[]::new));
        // the first packet is the priming of the encoder, before time zero, which an edit list takes off again
        return clip.looped((int) Math.ceil(seconds / (CLIP_PACKETS * 1024 / 44_100.0)), "m4a", "-c", "copy", "-bsf:a",
                "setts=ts=N*1024-1024:duration=1024");
    }

    /** Repeats a clip whose packets each last a number of ticks of its time base. */
    private static Recipe repeated(Recipe clip, String extension, int ticks, double clipSeconds, int seconds) {
        return clip.looped((int) Math.ceil(seconds / clipSeconds), extension, "-c", "copy", "-bsf:a",
                "setts=ts=N*" + ticks + ":duration=" + ticks);
    }

    /** Copies the packets of a file into a container with Smalt's demuxer and muxer. */
    private static Recipe muxed(Recipe input, OutputContainer format, String extension) {
        return Recipe.java("mux as " + format, extension, List.of(input), (inputs, output) -> {
            try (var demuxer = Containers.openDemuxer(MediaSource.of(inputs.getFirst()));
                 var sink = MediaSink.of(output); var muxer = Containers.openMuxer(format, sink)) {
                for (var track : demuxer.tracks()) {
                    muxer.addTrack(track);
                }
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    muxer.writePacket(packet);
                }
                muxer.finish();
                sink.finish();
            }
        });
    }

    private static Recipe mp3(int seconds) {
        return music("mp3", seconds, 44_100, "-ac", "2", "-c:a", "libmp3lame");
    }

    private static Recipe opus(int seconds) {
        return music("ogg", seconds, 48_000, "-ac", "2", "-c:a", "libopus");
    }

    private static Recipe vorbis(int seconds) {
        return music("ogg", seconds, 44_100, "-ac", "2", "-c:a", "libvorbis");
    }

    private static Recipe flac(int seconds) {
        return music("flac", seconds, 22_050, "-ac", "1", "-c:a", "flac", "-sample_fmt", "s16");
    }

    private static Recipe video(String encoder, String extension, int seconds) {
        // 10 s at 25 frames a second is one group of pictures of x264's and x265's default length
        var clip = Recipe.ffmpeg(extension, "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=25:duration=10",
                "-pix_fmt", "yuv420p", "-c:v", encoder);
        return clip.looped(seconds / 10, extension, "-c", "copy");
    }

    /** Sets the 50/15 us emphasis bits in the header of every frame; no checksum covers them. */
    private static Recipe emphasis(Recipe mp3) {
        return Recipe.java("mp3 with emphasis 50/15", "mp3", List.of(mp3), (inputs, output) ->
                Files.write(output, withEmphasis(Files.readAllBytes(inputs.getFirst()))));
    }

    static byte[] withEmphasis(byte[] mp3) {
        var bitrates = new int[]{0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320};
        var rates = new int[]{44_100, 48_000, 32_000};
        var position = 0;
        if (mp3[0] == 'I' && mp3[1] == 'D' && mp3[2] == '3') {
            position = 10 + (mp3[6] << 21 | mp3[7] << 14 | mp3[8] << 7 | mp3[9]);
        }
        var frames = 0;
        while (position + 4 <= mp3.length) {
            // MPEG-1 Layer III without a checksum, as LAME writes it at these rates
            if ((mp3[position] & 0xFF) != 0xFF || (mp3[position + 1] & 0xFF) != 0xFB) {
                throw new IllegalArgumentException("no frame at " + position);
            }
            var header = mp3[position + 2] & 0xFF;
            mp3[position + 3] |= 1;
            position += 144_000 * bitrates[header >> 4] / rates[header >> 2 & 3] + (header >> 1 & 1);
            frames++;
        }
        if (frames < 100) {
            throw new IllegalArgumentException("only " + frames + " frames");
        }
        return mp3;
    }
}
