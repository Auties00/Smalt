package com.github.auties00.smalt.harness.extremes;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioEncoderOptions;
import com.github.auties00.smalt.audio.AudioEncoders;
import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.audio.AudioWriter;
import com.github.auties00.smalt.audio.AudioWriterOptions;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.property.Catalog;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Sounds of no sample, of one, and of a frame of the codec give or take one, in every container; and writers that are
 * finished before anything was written.
 */
@Tag("harness")
@Tag("harness-extremes")
@DisplayName("Extreme values: lengths")
public class LengthExtremesTest {
    /** The containers without a place for the padding of the last packet (ISO/IEC 13818-7 Annex A, RFC 4867 5). */
    private static final List<OutputContainer> PADDED = List.of(OutputContainer.ADTS, OutputContainer.AMR,
            OutputContainer.MPEG_TS);

    /** The containers whose header names the rate of a sound, which ffprobe reads without a packet. */
    private static final List<OutputContainer> HEADED = List.of(OutputContainer.MP4, OutputContainer.MOV,
            OutputContainer.M4A, OutputContainer.FRAGMENTED_MP4, OutputContainer.WAV, OutputContainer.AIFF,
            OutputContainer.FLAC, OutputContainer.AMR);

    /** The containers that are only frames: without one, nothing says what the file is. */
    private static final List<OutputContainer> BARE = List.of(OutputContainer.ADTS, OutputContainer.MP3,
            OutputContainer.MPEG_TS);

    /** An audio writer and how many samples it gets. */
    public record Input(OutputContainer container, Codec codec, int frames) {
    }

    private static List<Case<Input>> inputs() throws Exception {
        var cases = new ArrayList<Case<Input>>();
        for (var container : OutputContainer.values()) {
            for (var codec : container.audioCodecs()) {
                if (!AudioEncoders.isSupported(codec)) {
                    continue;
                }
                int frame;
                try (var encoder = AudioEncoders.create(codec, AudioEncoderOptions.of(rate(codec), layout(codec)))) {
                    // PCM has no frame of its own
                    frame = encoder.frameSize() > 0 ? encoder.frameSize() : 1024;
                }
                for (var length : new int[]{0, 1, frame - 1, frame, frame + 1}) {
                    var name = length <= 1 ? Integer.toString(length) : length == frame ? "frame" : length < frame
                            ? "frame-minus-1" : "frame-plus-1";
                    cases.add(new Case<>(MuxExtremesTest.id(container) + "/" + MuxExtremesTest.id(codec), name,
                            new Input(container, codec, length)));
                }
            }
        }
        return cases;
    }

    private static int rate(Codec codec) {
        return switch (codec) {
            case AMR_NB -> 8000;
            case AMR_WB -> 16_000;
            default -> 48_000;
        };
    }

    private static ChannelLayout layout(Codec codec) {
        return codec == Codec.AMR_NB || codec == Codec.AMR_WB ? ChannelLayout.MONO : ChannelLayout.STEREO;
    }

    @TestFactory
    @DisplayName("a sound of any length comes back as long as it was")
    Stream<DynamicTest> lengths() throws Exception {
        return Check.of(LengthExtremesTest.class).cases("length", inputs(), LengthExtremesTest::length);
    }

    @TestFactory
    @DisplayName("a writer finished before anything was written leaves a file that opens, or says why not")
    Stream<DynamicTest> nothing() throws Exception {
        var cases = new ArrayList<Case<Nothing>>();
        for (var container : OutputContainer.values()) {
            cases.add(new Case<>(MuxExtremesTest.id(container), "no-packet", new Nothing(container, sink -> {
                try (var muxer = Containers.openMuxer(container, sink)) {
                    var codecs = Stream.of(container.videoCodecs(), container.audioCodecs(), container.subtitleCodecs())
                            .flatMap(List::stream).filter(Catalog.smaltCodecs()::contains).toList();
                    if (!codecs.isEmpty()) {
                        muxer.addTrack(Catalog.stream(container, codecs.getFirst()).track());
                    }
                    muxer.finish();
                }
            })));
        }
        for (var format : ImageFormat.values()) {
            if (Images.isAnimationEncodable(format)) {
                cases.add(new Case<>(MuxExtremesTest.id(format), "no-frame", new Nothing(null, sink -> {
                    try (var writer = Images.openAnimationWriter(format, 64, 64, sink)) {
                        writer.finish();
                    }
                })));
            }
            if (Images.isPageEncodable(format)) {
                cases.add(new Case<>(MuxExtremesTest.id(format), "no-page", new Nothing(null, sink -> {
                    try (var writer = Images.openPageWriter(format, sink)) {
                        writer.finish();
                    }
                })));
            }
        }
        return Check.of(LengthExtremesTest.class).cases("nothing", cases, LengthExtremesTest::nothing);
    }

    /** A writer that is finished at once, and the container it writes, or {@code null} for pictures. */
    private record Nothing(OutputContainer container, Throwing.Consumer<MediaSink> write) {
    }

    private static void nothing(Nothing input, CaseRun run) throws Exception {
        var file = Scratch.directory("extremes").resolve("nothing-" + System.identityHashCode(input));
        Files.deleteIfExists(file);
        try (var sink = new BoundedSink(file)) {
            input.write().accept(sink);
            sink.finish();
        } catch (MediaException | IllegalStateException refused) {
            // a caller learns from it that there is no file
            run.expect("reason", refused.getMessage() != null, "refused without a message: " + refused);
            run.measure("refused", refused.toString());
            return;
        }
        var size = Files.exists(file) ? Files.size(file) : 0;
        run.expect("empty-file", size > 0, "finish() returns and the file is empty");
        if (size > 0 && input.container() != null && !BARE.contains(input.container())) {
            try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
                // a document of subtitles is a packet of its own
                run.expect("smalt.packets", input.container().audioCodecs().isEmpty() || demuxer.read() == null,
                        "a file nothing was written to has a packet");
            } catch (MediaException refused) {
                run.expect("smalt.opens", false, "Smalt does not open a file it wrote: " + refused);
            }
        }
        Files.deleteIfExists(file);
    }

    /** The level of the signal: 0.5 of a wave. */
    private static final double LEVEL = 0.5 / Math.sqrt(2);

    private static float signal(int frame, int channel) {
        // 380 Hz at the 8 kHz of AMR, which cuts what is lower than a voice, and 2.3 kHz at 48 kHz
        return (float) (0.5 * Math.cos(frame * 0.3 * (channel + 1)));
    }

    /** States the rules for one length. */
    public static void length(Input input, CaseRun run) throws Exception {
        var file = Scratch.directory("extremes").resolve("length-" + input.hashCode() + "." + input.container()
                .extension());
        Files.deleteIfExists(file);
        var rate = rate(input.codec());
        var layout = layout(input.codec());
        var options = AudioWriterOptions.builder().codec(input.codec()).sampleRate(rate).layout(layout)
                .outputSampleRate(rate).outputLayout(layout).build();
        long packet;
        try (var sink = new BoundedSink(file); var writer = AudioWriter.open(sink, input.container(), options)) {
            var buffer = new AudioBuffer(layout, rate, Math.max(1, input.frames()));
            for (var channel = 0; channel < buffer.channels(); channel++) {
                for (var frame = 0; frame < input.frames(); frame++) {
                    buffer.plane(channel)[frame] = signal(frame, channel);
                }
            }
            buffer.setFrames(input.frames());
            if (input.frames() > 0) {
                writer.write(buffer);
            }
            writer.finish();
            sink.finish();
        } catch (MediaException | RuntimeException failed) {
            run.expect("finish", false, "with " + input.frames() + " samples: " + failed);
            run.expect("empty-file", Files.exists(file) && Files.size(file) > 0, "the file is lost");
            return;
        }
        run.expect("empty-file", Files.size(file) > 0, "finish() leaves an empty file");
        if (Files.size(file) == 0) {
            return;
        }
        try (var encoder = AudioEncoders.create(input.codec(), AudioEncoderOptions.of(rate, layout))) {
            packet = Math.max(1, encoder.frameSize());
            // an encoder may need one more packet to get its delay out
            packet = 2 * packet + encoder.delay();
        }
        if (input.frames() == 0) {
            // whether such a file opens is a question to ffmpeg too: where it knows the rate of a sound, Smalt can
            var answer = Oracle.execute(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), null, List.of("-v", "error",
                    "-show_entries", "stream=sample_rate", "-of", "csv=p=0", file.toString()));
            var found = new String(answer.stdout(), StandardCharsets.UTF_8).strip();
            run.measure("ffprobe.rate", found);
            run.expect("ffprobe.opens", !HEADED.contains(input.container()) || found.equals(Integer.toString(rate)),
                    "ffprobe finds a rate of '" + found + "' in the header, written " + rate);
            var refused = BARE.contains(input.container()) ? null : opens(file);
            run.expect("smalt.opens", refused == null, "Smalt does not open a file it wrote: " + refused);
            Files.delete(file);
            return;
        }
        long read;
        var energy = 0.0;
        var error = 0.0;
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            read = 0;
            for (var block = reader.read(); block != null; block = reader.read()) {
                for (var frame = 0; frame < block.frames(); frame++) {
                    var sample = block.plane(0)[frame];
                    var written = read + frame < input.frames() ? signal((int) (read + frame), 0) : 0;
                    energy += sample * sample;
                    error = Math.max(error, Math.abs(sample - written));
                }
                read += block.frames();
            }
        } catch (MediaException refused) {
            run.expect("smalt.opens", false, "Smalt does not read its own file: " + refused);
            return;
        }
        var lossless = input.codec().isPcm() || input.codec() == Codec.FLAC || input.codec() == Codec.ALAC;
        var padded = PADDED.contains(input.container());
        run.expect("smalt.length", padded ? read >= input.frames() && read <= input.frames() + packet
                : read == input.frames(), read + " samples, written " + input.frames() + more(read, input));
        // the depth of the lossless ones is 16 bits; a frame of the others has at least half of the level it was given,
        // and less than 128 samples are less than their transforms resolve
        var level = Math.sqrt(energy / input.frames());
        run.expect("smalt.content", lossless ? error <= 1.0 / 32_768 : input.frames() < 128 || level > LEVEL / 2
                && level < LEVEL * 2, "samples off by up to " + error + ", at a level of " + level);
        if (input.container() == OutputContainer.MP3 && input.frames() == 1) {
            run.measure("ffmpeg", "it takes no MP3 file of a single frame");
            Files.delete(file);
            return;
        }
        var arguments = new ArrayList<>(List.of("-v", "error"));
        // a few packets are too few for ffmpeg to guess these formats by
        switch (input.container()) {
            case ADTS -> arguments.addAll(List.of("-f", "aac"));
            case MP3 -> arguments.addAll(List.of("-f", "mp3"));
            case MPEG_TS -> arguments.addAll(List.of("-f", "mpegts"));
            default -> {
            }
        }
        arguments.addAll(List.of("-i", file.toString(), "-c:a", "pcm_s16le", "-ar", Integer.toString(rate), "-ac",
                Integer.toString(layout.channels()), "-f", "wav", "-"));
        var pcm = run.judge(Oracle.Tool.FFMPEG, arguments.toArray(String[]::new));
        // the header ffmpeg writes to a pipe is 44 bytes, and 78 with the LIST chunk that names the encoder
        var header = new String(pcm, StandardCharsets.ISO_8859_1).indexOf("data") + 8;
        var played = (pcm.length - header) / (2L * layout.channels());
        // ffmpeg plays nothing of an Opus sound in MP4 that ends within its priming, nor of one it wrote itself
        if (input.codec() == Codec.OPUS && input.container().format() == ContainerFormat.MP4 && played == 0
                && input.frames() < 312) {
            run.measure("ffmpeg.silent", input.frames());
            Files.delete(file);
            return;
        }
        // ffmpeg plays the padding of the last packet but for Opus outside MP4, and an MP4 file says where to cut in
        // milliseconds. Of an Ogg file of Vorbis it leaves out the first 128 samples, also of one that libvorbis made
        var ogg = input.container() == OutputContainer.OGG;
        var mp4 = input.container().format() == ContainerFormat.MP4;
        var trims = lossless || input.codec() == Codec.OPUS && !mp4 && !padded;
        var missing = ogg && input.codec() == Codec.VORBIS ? 128 : mp4 ? rate / 1000 : 0;
        run.expect("ffmpeg.length", trims ? played == input.frames() : played >= input.frames() - missing
                && played <= input.frames() + packet, played + " samples, written " + input.frames()
                + more(played, input));
        Files.delete(file);
    }

    /** Returns why an empty file does not open, or {@code null}. */
    private static String opens(Path file) throws Exception {
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            return reader.read() == null ? null : "it plays something";
        } catch (MediaException refused) {
            return refused.toString();
        }
    }

    /** Says how many samples too many or too few there are, which tells one cause from another. */
    private static String more(long read, Input input) {
        var more = read - input.frames();
        return more == 0 ? "" : ", " + Math.abs(more) + (more > 0 ? " more" : " fewer");
    }
}
