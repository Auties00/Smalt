package com.github.auties00.smalt.harness.reader;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.property.Streams;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Harmless;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Reading;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import com.github.auties00.smalt.video.VideoEncoders;
import com.github.auties00.smalt.video.VideoWriter;
import com.github.auties00.smalt.video.VideoWriterOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/** Every container and codec through {@link VideoWriter}, read by ffprobe and ffmpeg. */
@Tag("harness")
@Tag("harness-reader")
@DisplayName("Second reader: the video writer")
class VideoWriterReaderTest {
    /** What sets a file apart. */
    private enum Variant {DEFAULTS, COLOR, TURNED, IRREGULAR, NTSC}

    /** Values that are neither a default nor alike, with a matrix that ffmpeg decodes. */
    private static final ColorInfo COLOR = new ColorInfo(MatrixCoefficients.BT709, ColorRange.FULL,
            ColorPrimaries.SMPTE432, TransferCharacteristics.HLG);

    /**
     * One file.
     *
     * @param container the container
     * @param codec the codec
     * @param variant what sets it apart
     */
    record Film(OutputContainer container, Codec codec, Variant variant) {
    }

    @TestFactory
    @DisplayName("a file is read as it was written")
    Stream<DynamicTest> files() throws Exception {
        var cases = new ArrayList<Case<Film>>();
        for (var container : OutputContainer.values()) {
            for (var codec : Codec.values()) {
                if (codec.kind() == TrackKind.VIDEO && codec != Codec.RAW_VIDEO && VideoEncoders.isSupported(codec)
                        && container.supports(codec)) {
                    for (var variant : Variant.values()) {
                        cases.add(new Case<>(MuxReaderTest.name(container) + "/" + codec.name().toLowerCase(
                                Locale.ROOT), variant.name().toLowerCase(Locale.ROOT), new Film(container, codec,
                                variant)));
                    }
                }
            }
        }
        return Check.of(VideoWriterReaderTest.class).cases("video-writer", cases, VideoWriterReaderTest::film);
    }

    private static void film(Film film, CaseRun run) throws Exception {
        var container = film.container();
        var rate = film.variant() == Variant.NTSC ? new Rational(30_000, 1001) : new Rational(25, 1);
        var options = VideoWriterOptions.of(Sources.WIDTH, Sources.HEIGHT, rate).toBuilder().codec(film.codec())
                .threads(1);
        var stored = container.format() == ContainerFormat.MP4 || container.format() == ContainerFormat.MATROSKA;
        if (stored || container.format() == ContainerFormat.MPEG_TS) {
            options.language("swe");
        }
        switch (film.variant()) {
            case COLOR -> options.color(COLOR);
            case TURNED -> options.orientation(Orientation.ROTATE_90);
            case IRREGULAR -> options.timeBase(new Rational(1, 90_000));
            default -> {
            }
        }
        if (film.codec() == Codec.MJPEG) {
            // every picture is a key frame: the default rate has 400 bytes left for one of this size, which says
            // nothing about its content
            options.bitrate(2_000_000);
        }
        var times = new ArrayList<Double>();
        var file = Scratch.directory("reader").resolve("video-" + MuxReaderTest.name(container) + "-" + film.codec()
                + "-" + film.variant() + "." + container.extension());
        try (var sink = MediaSink.of(file); var writer = VideoWriter.open(sink, container, options.build())) {
            for (var frame = 0; frame < 11; frame++) {
                var picture = Streams.picture(Sources.WIDTH, Sources.HEIGHT, frame, 7);
                if (film.variant() == Variant.IRREGULAR) {
                    // whole milliseconds, no two gaps alike
                    var micros = 40_000L * frame + 1000L * frame * frame;
                    writer.write(picture, micros);
                    times.add(micros / 1e6);
                } else {
                    writer.write(picture);
                    times.add(frame / rate.toDouble());
                }
            }
            writer.finish();
            sink.finish();
        } catch (MediaException.Unsupported | IllegalArgumentException refused) {
            run.measure("refused", refused.toString());
            // a transport stream and Ogg have no field for a turn; ffmpeg and mkvmerge write the roll of the
            // projection for it in Matroska (RFC 9559 section 5.1.4.1.28.46), and ffprobe reads it back
            run.expect("refusal", film.variant() == Variant.TURNED && !stored, "Smalt refuses it: " + refused);
            return;
        }
        var reading = Reading.of(run, file);
        var index = reading.stream("video", 0);
        if (index < 0 && film.codec() == Codec.AV1 && container.format() == ContainerFormat.MPEG_TS) {
            // ffprobe reads no AV1 in a transport stream: GPAC's own of Smalt's MP4, which other cases judge
            var plain = Scratch.directory("reader").resolve("video-av1-plain.mp4");
            Transcoder.transcode(file, plain, TranscodeOptions.remux(OutputContainer.MP4));
            run.expect("frames", SecondJudge.transportStream(run, file, plain, times) == times.size(), "written "
                    + times.size() + " pictures");
            content(run, film, plain, times.size());
            return;
        }
        run.expect("stream", index >= 0, "ffprobe finds no pictures");
        if (index < 0) {
            return;
        }
        if (container.format() == ContainerFormat.OGG && film.codec() == Codec.VP8) {
            SecondJudge.granules(run, reading, index, file);
        }
        var control = MuxReaderTest.with(Control.warnings(container, film.codec(), null), Harmless.of(reading, file));
        Reading.expectQuiet(run, "warning", reading.warnings(), control);
        TrackRules.equal(run, "codec", TrackRules.codecName(container, film.codec()), reading.text(index,
                "codec_name"));
        TrackRules.equal(run, "size", Sources.WIDTH + "x" + Sources.HEIGHT, reading.text(index, "width") + "x"
                + reading.text(index, "height"));
        if (stored) {
            TrackRules.equal(run, "language", "swe", reading.text(index, "tags", "language"));
        }
        var inStream = film.codec() == Codec.H264 || film.codec() == Codec.HEVC || film.codec() == Codec.AV1;
        if (film.variant() == Variant.COLOR && (stored || inStream)) {
            TrackRules.equal(run, "color.primaries", "smpte432", reading.text(index, "color_primaries"));
            TrackRules.equal(run, "color.transfer", "arib-std-b67", reading.text(index, "color_transfer"));
            if (film.codec() != Codec.MJPEG) {
                // JFIF fixes the matrix of a JPEG
                TrackRules.equal(run, "color.matrix", "bt709", reading.text(index, "color_space"));
            }
            TrackRules.equal(run, "color.range", "pc", reading.text(index, "color_range"));
        }
        if (film.variant() == Variant.TURNED) {
            var matrix = reading.sideData(index, "Display Matrix");
            // ffprobe gives the turn counterclockwise
            TrackRules.equal(run, "rotation", "-90", matrix == null ? null : String.valueOf(Json.at(matrix,
                    "rotation")));
        }
        if (film.variant() == Variant.NTSC && stored) {
            TrackRules.near(run, "frame-rate", rate.toDouble(), reading.value(index, "avg_frame_rate"), 0.01);
        }
        var shown = reading.packets(index).stream().map(Reading.Packet::pts).sorted().toList();
        run.expect("frames", shown.size() == times.size(), "written " + times.size() + ", ffprobe reads "
                + shown.size());
        var wrong = new TrackRules.Mismatch();
        var start = container.format() == ContainerFormat.MPEG_TS ? shown.getFirst() : 0;
        for (var frame = 0; frame < Math.min(shown.size(), times.size()); frame++) {
            // a tick of the container and the microsecond of Smalt's API
            wrong.add(Math.abs(shown.get(frame) - start - times.get(frame)) <= reading.tick(index) + 1e-6, frame,
                    times.get(frame), shown.get(frame) - start);
        }
        wrong.state(run, "times");
        var pictures = Reading.pictures(run, file, index);
        Reading.expectQuiet(run, "warning", pictures.getLast(), control);
        run.expect("pictures", pictures.getFirst().size() == times.size(), "written " + times.size() + ", decoded "
                + pictures.getFirst().size());
        if (film.codec() == Codec.MJPEG) {
            Control.wholePictures(run, file);
        }
        content(run, film, file, times.size());
        if (stored && film.variant() != Variant.IRREGULAR) {
            // the last picture lasts as long as the others
            var last = reading.packets(index).stream().mapToDouble(Reading.Packet::duration).filter(Double::isFinite)
                    .max();
            if (last.isPresent()) {
                TrackRules.near(run, "duration", times.size() / rate.toDouble(), shown.getLast() + last.getAsDouble(),
                        2 * reading.tick(index) + 1e-3);
            } else {
                run.measure("undecided.duration", "ffprobe has none for these packets");
            }
            var length = reading.value(index, "duration");
            if (!Double.isNaN(length)) {
                TrackRules.near(run, "track-duration", times.size() / rate.toDouble(), length, 2 * reading.tick(index)
                        + 1e-3);
            }
        }
    }

    /**
     * The least peak signal to noise ratio of a decoded plane over the written one, in dB. The noise in the pictures,
     * even over nine values, has a mean square of 20/3: a coder that takes all of it away is at 39.9 dB, and one that
     * loses five times as much again at 32. A picture squeezed into the limited range is at 29 dB, another one of the
     * film under 20.
     */
    private static final double SAME_LUMA = 32;

    /**
     * The same for a JPEG, whose full range makes every error a sixth larger. A picture that was not
     * brought to the full range is at 23 dB.
     */
    private static final double SAME_JPEG_LUMA = 28;

    /** The same for the chroma, which has no noise but an edge every 30 to 40 samples that a coder blurs. */
    private static final double SAME_CHROMA = 25;

    /** States that every plane of every picture is the one that was written. */
    private static void content(CaseRun run, Film film, java.nio.file.Path file, int frames) throws Exception {
        var raw = run.judge(com.github.auties00.smalt.testkit.Oracle.Tool.FFMPEG, "-v", "error", "-noautorotate", "-i",
                file.toString(), "-map", "0:v:0", "-fps_mode", "passthrough", "-f", "rawvideo", "-");
        var luma = Sources.WIDTH * Sources.HEIGHT;
        run.expect("raw-size", raw.length == frames * luma * 3 / 2, raw.length + " bytes for " + frames
                + " pictures of 4:2:0");
        for (var frame = 0; (frame + 1) * luma * 3 / 2 <= raw.length; frame++) {
            var picture = Streams.picture(Sources.WIDTH, Sources.HEIGHT, frame, 7);
            var start = frame * luma * 3 / 2;
            for (var plane : List.of(0, 1, 2)) {
                var planes = List.of(picture.y(), picture.u(), picture.v()).stream().map(samples -> film
                        .codec() == Codec.MJPEG ? expanded(samples, samples == picture.y()) : samples).toList();
                var written = planes.get(plane);
                var stride = plane == 0 ? picture.yStride() : picture.uvStride();
                var width = plane == 0 ? Sources.WIDTH : Sources.WIDTH / 2;
                var height = plane == 0 ? Sources.HEIGHT : Sources.HEIGHT / 2;
                var from = start + (plane == 0 ? 0 : luma + (plane - 1) * luma / 4);
                var ratio = ratio(written, stride, raw, from, width, height);
                var least = plane != 0 ? SAME_CHROMA : film.codec() == Codec.MJPEG ? SAME_JPEG_LUMA : SAME_LUMA;
                run.expect("content", ratio >= least, "plane " + plane + " of picture " + frame + ": " + ratio
                        + " dB");
                if (plane > 0) {
                    var other = ratio(planes.get(3 - plane), stride, raw, from, width, height);
                    run.expect("chroma", ratio > other, "plane " + plane + " of picture " + frame + " is "
                            + ratio + " dB from its own and " + other + " dB from the other plane");
                }
            }
        }
    }

    /** {@return samples of the limited range in the full one, which a JPEG has (JFIF 1.02)} */
    private static byte[] expanded(byte[] samples, boolean luma) {
        var full = new byte[samples.length];
        for (var index = 0; index < full.length; index++) {
            var value = samples[index] & 0xFF;
            full[index] = (byte) Math.clamp(Math.round(luma ? (value - 16) * 255 / 219.0 : (value - 128) * 255 / 224.0
                    + 128), 0, 255);
        }
        return full;
    }

    private static double ratio(byte[] written, int stride, byte[] raw, int from, int width, int height) {
        var sum = 0.0;
        for (var row = 0; row < height; row++) {
            for (var column = 0; column < width; column++) {
                var difference = (written[row * stride + column] & 0xFF) - (raw[from + row * width + column] & 0xFF);
                sum += difference * difference;
            }
        }
        return sum == 0 ? 99 : 10 * Math.log10(255.0 * 255 * width * height / sum);
    }
}
