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
class LengthExtremesTest {
    /** The containers without a place for the padding of the last packet (ISO/IEC 13818-7 Annex A, RFC 4867 5). */
    private static final List<OutputContainer> PADDED = List.of(OutputContainer.ADTS, OutputContainer.AMR,
            OutputContainer.MPEG_TS);

    private record Input(OutputContainer container, Codec codec, int frames) {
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
        var cases = new ArrayList<Case<Throwing.Consumer<MediaSink>>>();
        for (var container : OutputContainer.values()) {
            cases.add(new Case<>(MuxExtremesTest.id(container), "no-packet", sink -> {
                try (var muxer = Containers.openMuxer(container, sink)) {
                    var codecs = Stream.of(container.videoCodecs(), container.audioCodecs(), container.subtitleCodecs())
                            .flatMap(List::stream).filter(Catalog.smaltCodecs()::contains).toList();
                    if (!codecs.isEmpty()) {
                        muxer.addTrack(Catalog.stream(container, codecs.getFirst()).track());
                    }
                    muxer.finish();
                }
            }));
        }
        for (var format : ImageFormat.values()) {
            if (Images.isAnimationEncodable(format)) {
                cases.add(new Case<>(MuxExtremesTest.id(format), "no-frame", sink -> {
                    try (var writer = Images.openAnimationWriter(format, 64, 64, sink)) {
                        writer.finish();
                    }
                }));
            }
            if (Images.isPageEncodable(format)) {
                cases.add(new Case<>(MuxExtremesTest.id(format), "no-page", sink -> {
                    try (var writer = Images.openPageWriter(format, sink)) {
                        writer.finish();
                    }
                }));
            }
        }
        return Check.of(LengthExtremesTest.class).cases("nothing", cases, LengthExtremesTest::nothing);
    }

    private static void nothing(Throwing.Consumer<MediaSink> write, CaseRun run) throws Exception {
        var file = Scratch.directory("extremes").resolve("nothing-" + System.identityHashCode(write));
        Files.deleteIfExists(file);
        try (var sink = new BoundedSink(file)) {
            write.accept(sink);
            sink.finish();
        } catch (MediaException | IllegalStateException refused) {
            // a caller learns from it that there is no file
            run.expect("reason", refused.getMessage() != null, "refused without a message: " + refused);
            run.measure("refused", refused.toString());
            return;
        }
        run.expect("empty-file", Files.exists(file) && Files.size(file) > 0, "finish() returns and the file is empty");
        Files.deleteIfExists(file);
    }

    private static void length(Input input, CaseRun run) throws Exception {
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
                    buffer.plane(channel)[frame] = (float) (0.5 * Math.sin(frame * 0.05 * (channel + 1)));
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
            run.expect("smalt.opens", !found.equals(Integer.toString(rate)) || opens(file), "ffprobe opens the file,"
                    + " Smalt does not");
            Files.delete(file);
            return;
        }
        long read;
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            read = 0;
            for (var block = reader.read(); block != null; block = reader.read()) {
                read += block.frames();
            }
        } catch (MediaException refused) {
            run.expect("smalt.opens", false, "Smalt does not read its own file: " + refused);
            return;
        }
        var padded = PADDED.contains(input.container());
        run.expect("smalt.length", padded ? read >= input.frames() && read <= input.frames() + packet
                : read == input.frames(), read + " samples, written " + input.frames());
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
        var lossless = input.codec().isPcm() || input.codec() == Codec.FLAC || input.codec() == Codec.ALAC;
        // ffmpeg plays the padding of the last packet of some formats, and an MP4 file says where to cut in milliseconds.
        // Of an Ogg file of Vorbis it leaves out the first 128 samples, also of one that libvorbis made
        var missing = input.container() == OutputContainer.OGG && input.codec() == Codec.VORBIS ? 128 : rate / 1000;
        run.expect("ffmpeg.length", lossless ? played == input.frames() : played >= input.frames() - missing
                && played <= input.frames() + packet, played + " samples, written " + input.frames());
        Files.delete(file);
    }

    private static boolean opens(Path file) throws Exception {
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            return reader.read() == null;
        } catch (MediaException refused) {
            return false;
        }
    }
}
