package com.github.auties00.smalt.harness.quality;

import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.video.VideoEncoder;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.av1.Av1Encoder;
import com.github.auties00.smalt.video.av1.Av1EncoderOptions;
import com.github.auties00.smalt.video.av1.Av1EncoderSpeed;
import com.github.auties00.smalt.video.av1.Av1EncoderUsage;
import com.github.auties00.smalt.video.av1.Av1FirstPass;
import com.github.auties00.smalt.video.h264.encoder.H264Encoder;
import com.github.auties00.smalt.video.h264.encoder.H264EncoderOptions;
import com.github.auties00.smalt.video.h264.encoder.H264EncoderSpeed;
import com.github.auties00.smalt.video.h264.encoder.H264FirstPass;
import com.github.auties00.smalt.video.h264.encoder.H264PacketFormat;
import com.github.auties00.smalt.video.h264.encoder.H264Profile;
import com.github.auties00.smalt.video.h264.encoder.H264RateControl;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoder;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoderOptions;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoderSpeed;
import com.github.auties00.smalt.video.hevc.encoder.HevcFirstPass;
import com.github.auties00.smalt.video.hevc.encoder.HevcPacketFormat;
import com.github.auties00.smalt.video.hevc.encoder.HevcRateControl;
import com.github.auties00.smalt.video.vp8.Vp8Encoder;
import com.github.auties00.smalt.video.vp8.Vp8EncoderOptions;
import com.github.auties00.smalt.video.vp8.Vp8EncoderSpeed;
import com.github.auties00.smalt.video.vp8.Vp8FirstPass;
import com.github.auties00.smalt.video.vp9.Vp9Encoder;
import com.github.auties00.smalt.video.vp9.Vp9EncoderOptions;
import com.github.auties00.smalt.video.vp9.Vp9EncoderSpeed;
import com.github.auties00.smalt.video.vp9.Vp9FirstPass;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * One speed of an encoder and the speed of the reference encoder it is compared with. Both write raw streams, IVF or
 * Annex B, whose sizes count the same things.
 *
 * @param codec the codec
 * @param speed the speed
 * @param extension the extension of the files, {@code ivf} for a codec whose size is that of its packets
 * @param decoder the ffmpeg decoder that decodes the files of both encoders
 * @param qualities the settings of Smalt's encoder at a constant quality, finest first
 * @param references the settings of the reference encoder at a constant quality, finest first
 * @param engine makes Smalt's encoder
 * @param reference returns the ffmpeg options of the reference encoder
 */
record VideoCoder(String codec, String speed, String extension, String decoder, List<Integer> qualities,
                  List<Integer> references, Engine engine,
                  Function<Aim, List<String>> reference) {
    /** The threads of an encode that runs alone; the output does not depend on them. */
    private static final int THREADS = 4;

    /** Longer than any clip: the key frames are those the encoders choose. */
    private static final int NO_KEYFRAMES = 600;

    /** What makes x265 deterministic, quiet and silent about itself in the stream. */
    private static final String X265 = "keyint=" + NO_KEYFRAMES + ":info=0:pools=none:frame-threads=1:log-level=error";

    /** The duration of a frame in the encoders' time base of 90 kHz. */
    private static final int TICKS = 90_000 / Clips.RATE;

    /** What an encode aims for. */
    sealed interface Aim {
        /** {@return the threads of the encoder: several qualities are coded side by side} */
        default int threads() {
            return this instanceof Quality ? 1 : THREADS;
        }

        /** A constant quality, in the encoder's own scale. */
        record Quality(int value) implements Aim {
        }

        /** An average bitrate in bits per second, in one pass or after a first pass over the same frames. */
        record Bitrate(int bits, boolean twoPass) implements Aim {
        }
    }

    /** Makes an encoder for a clip. */
    @FunctionalInterface
    interface Engine {
        VideoEncoder open(List<YuvPicture> clip, Aim aim) throws Exception;
    }

    /** {@return the encoders and speeds compared} */
    static List<VideoCoder> all() {
        var coders = new ArrayList<VideoCoder>();
        // paired by what the documentation of each speed says it searches
        coders.add(h264(H264EncoderSpeed.FAST, "veryfast"));
        coders.add(h264(H264EncoderSpeed.BALANCED, "fast"));
        coders.add(h264(H264EncoderSpeed.SLOW, "slow"));
        coders.add(hevc(HevcEncoderSpeed.FAST, "veryfast"));
        coders.add(hevc(HevcEncoderSpeed.BALANCED, "medium"));
        // the speeds of these three carry the number of the reference's cpu-used
        coders.add(av1(Av1EncoderSpeed.FAST));
        coders.add(av1(Av1EncoderSpeed.SLOW));
        coders.add(vp9(Vp9EncoderSpeed.SPEED_4));
        coders.add(vp9(Vp9EncoderSpeed.SPEED_2));
        coders.add(vp8(Vp8EncoderSpeed.SPEED_4));
        coders.add(vp8(Vp8EncoderSpeed.SPEED_0));
        return List.copyOf(coders);
    }

    /** {@return the format part of the case ids} */
    String format() {
        return codec + "/" + speed;
    }

    private static VideoCoder h264(H264EncoderSpeed speed, String preset) {
        // both tuned for the metrics: without psychovisual decisions, which trade them for texture
        return new VideoCoder("h264", name(speed), "h264", "h264", List.of(20, 26, 32, 38), List.of(20, 26, 32, 38),
                (clip, aim) -> {
            var options = H264EncoderOptions.forFile().toBuilder().profile(H264Profile.HIGH).speed(speed)
                    .psychovisualStrength(0).keyframeInterval(NO_KEYFRAMES).color(Clips.COLOR).threads(aim.threads())
                    .packetFormat(H264PacketFormat.ANNEX_B);
            switch (aim) {
                case Aim.Quality quality -> options.rateControl(H264RateControl.CONSTANT_QUALITY)
                        .quality(quality.value());
                case Aim.Bitrate bitrate -> {
                    options.rateControl(H264RateControl.AVERAGE_BITRATE).bitrate(bitrate.bits());
                    if (bitrate.twoPass()) {
                        var pass = new H264FirstPass(Clips.WIDTH, Clips.HEIGHT, options.build());
                        feed(clip, pass::add);
                        options.firstPassStats(pass.finish());
                    }
                }
            }
            return new H264Encoder(Clips.WIDTH, Clips.HEIGHT, options.build());
        }, aim -> options(aim, "libx264", quality -> List.of("-crf", quality), "-preset", preset, "-tune", "ssim",
                "-bsf:v", "filter_units=remove_types=6"));
    }

    private static VideoCoder hevc(HevcEncoderSpeed speed, String preset) {
        return new VideoCoder("hevc", name(speed), "hevc", "hevc", List.of(20, 26, 32, 38), List.of(20, 26, 32, 38),
                (clip, aim) -> {
            var options = HevcEncoderOptions.forFile().toBuilder().speed(speed).keyframeInterval(NO_KEYFRAMES)
                    .color(Clips.COLOR).threads(aim.threads()).packetFormat(HevcPacketFormat.ANNEX_B);
            switch (aim) {
                case Aim.Quality quality -> options.rateControl(HevcRateControl.CONSTANT_QUALITY)
                        .quality(quality.value());
                case Aim.Bitrate bitrate -> {
                    options.rateControl(HevcRateControl.AVERAGE_BITRATE).bitrate(bitrate.bits());
                    if (bitrate.twoPass()) {
                        var pass = new HevcFirstPass(Clips.WIDTH, Clips.HEIGHT, options.build());
                        feed(clip, pass::add);
                        options.firstPassStats(pass.finish());
                    }
                }
            }
            return new HevcEncoder(Clips.WIDTH, Clips.HEIGHT, options.build());
        }, aim -> options(aim, "libx265", quality -> List.of("-crf", quality), "-preset", preset, "-tune", "ssim",
                "-x265-params", X265));
    }

    private static VideoCoder av1(Av1EncoderSpeed speed) {
        // quality 100 - q * 100 / 63 is libaom's quantizer q
        return new VideoCoder("av1", name(speed), "ivf", "libdav1d", List.of(76, 60, 44, 28), List.of(15, 25, 35, 45),
                (clip, aim) -> {
            var options = (switch (aim) {
                case Aim.Quality quality -> Av1EncoderOptions.ofQuality(quality.value());
                case Aim.Bitrate bitrate -> Av1EncoderOptions.ofBitrate(bitrate.bits());
            }).toBuilder().speed(speed).color(Clips.COLOR).threads(aim.threads());
            if (aim instanceof Aim.Bitrate bitrate && bitrate.twoPass()) {
                var pass = new Av1FirstPass(Clips.WIDTH, Clips.HEIGHT, options.build());
                for (var picture : clip) {
                    pass.analyze(picture);
                }
                options.firstPassStatistics(pass.statistics());
            }
            return new Av1Encoder(Clips.WIDTH, Clips.HEIGHT, options.build());
        }, aim -> options(aim, "libaom-av1", quality -> List.of("-crf", quality, "-b:v", "0"), "-cpu-used",
                Integer.toString(speed.level(Av1EncoderUsage.GOOD_QUALITY))));
    }

    private static VideoCoder vp9(Vp9EncoderSpeed speed) {
        // both after a first pass: with one pass libvpx is a weak reference, up to 40% behind itself with two
        return new VideoCoder("vp9", name(speed), "ivf", "libvpx-vp9", List.of(15, 25, 35, 45),
                List.of(15, 25, 35, 45), (clip, aim) -> {
            var options = (switch (aim) {
                case Aim.Quality quality -> Vp9EncoderOptions.ofQuality(quality.value());
                case Aim.Bitrate bitrate -> Vp9EncoderOptions.ofBitrate(bitrate.bits());
            }).toBuilder().speed(speed).keyframeInterval(NO_KEYFRAMES).color(Clips.COLOR).threads(aim.threads());
            if (!(aim instanceof Aim.Bitrate bitrate) || bitrate.twoPass()) {
                var pass = new Vp9FirstPass(Clips.WIDTH, Clips.HEIGHT, options.build());
                feed(clip, pass::add);
                options.firstPassStats(pass.finish());
            }
            return new Vp9Encoder(Clips.WIDTH, Clips.HEIGHT, options.build());
        }, aim -> options(aim, "libvpx-vp9", quality -> List.of("-crf", quality, "-b:v", "0"), "-deadline", "good",
                "-cpu-used", Integer.toString(speed.level()), "-lag-in-frames", "25", "-auto-alt-ref", "1"));
    }

    private static VideoCoder vp8(Vp8EncoderSpeed speed) {
        // libvpx has no constant quality for VP8 in one pass, so the quantizers are fixed instead
        return new VideoCoder("vp8", name(speed), "ivf", "libvpx", List.of(8, 20, 32, 44), List.of(8, 20, 32, 44),
                (clip, aim) -> {
            var options = Vp8EncoderOptions.ofBitrate(aim instanceof Aim.Bitrate bitrate ? bitrate.bits() : 1_000_000)
                    .toBuilder().speed(speed).keyframeInterval(NO_KEYFRAMES).threads(aim.threads());
            switch (aim) {
                case Aim.Quality quality -> options.quantizers(quality.value(), quality.value());
                case Aim.Bitrate bitrate -> {
                    if (bitrate.twoPass()) {
                        var pass = new Vp8FirstPass(Clips.WIDTH, Clips.HEIGHT, options.build());
                        feed(clip, pass::add);
                        options.firstPassStats(pass.finish());
                    }
                }
            }
            return new Vp8Encoder(Clips.WIDTH, Clips.HEIGHT, options.build());
        }, aim -> options(aim, "libvpx", quality -> List.of("-b:v", "1M", "-qmin", quality, "-qmax", quality),
                "-deadline", "good", "-cpu-used", speed.name().substring(6), "-lag-in-frames", "25", "-auto-alt-ref",
                "1"));
    }

    /** Returns the options of a reference encoder for an aim, with those every one of them takes. */
    private static List<String> options(Aim aim, String encoder, Function<String, List<String>> quality,
                                        String... others) {
        var options = new ArrayList<>(List.of("-c:v", encoder, "-g", Integer.toString(NO_KEYFRAMES), "-threads", "1"));
        options.addAll(switch (aim) {
            case Aim.Quality value -> quality.apply(Integer.toString(value.value()));
            // the buffer of one second at twice the bitrate that Smalt's encoders have for a file
            case Aim.Bitrate bitrate -> List.of("-b:v", Integer.toString(bitrate.bits()), "-maxrate",
                    Integer.toString(2 * bitrate.bits()), "-bufsize", Integer.toString(2 * bitrate.bits()));
        });
        options.addAll(List.of(others));
        return options;
    }

    private static String name(Enum<?> speed) {
        return speed.name().toLowerCase(Locale.ROOT).replace("_", "-");
    }

    private static void feed(List<YuvPicture> clip, Throwing.Consumer<VideoFrame> sink) throws Exception {
        for (var i = 0; i < clip.size(); i++) {
            sink.accept(new VideoFrame(clip.get(i), (long) i * TICKS, TICKS, false));
        }
    }

    /** Encodes a clip with Smalt and writes the stream. */
    void encode(List<YuvPicture> clip, Aim aim, Path output) throws Exception {
        var packets = new ArrayList<Packet>();
        try (var encoder = engine.open(clip, aim)) {
            feed(clip, frame -> Codecs.encode(encoder, frame, packets::add));
            Codecs.finish(encoder, packets::add);
        }
        var stream = new ByteArrayOutputStream();
        if (extension.equals("ivf")) {
            stream.writeBytes(ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
                    .put("DKIF".getBytes(StandardCharsets.US_ASCII)).putShort((short) 0).putShort((short) 32)
                    .put((codec.equals("av1") ? "AV01" : codec.equals("vp9") ? "VP90" : "VP80")
                            .getBytes(StandardCharsets.US_ASCII))
                    .putShort((short) Clips.WIDTH)
                    .putShort((short) Clips.HEIGHT).putInt(90_000).putInt(1).putInt(packets.size()).array());
        }
        for (var packet : packets) {
            if (extension.equals("ivf")) {
                stream.writeBytes(ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(packet.size())
                        .putLong(packet.pts()).array());
            }
            stream.writeBytes(packet.data());
        }
        Files.write(output, stream.toByteArray());
    }

    /** Returns the stream of the reference encoder. */
    Recipe reference(Recipe clip, Aim aim) {
        var options = reference.apply(aim);
        if (aim instanceof Aim.Bitrate bitrate ? bitrate.twoPass() : codec.equals("vp9")) {
            // two runs with a file between them, which a recipe of one command cannot name
            return Recipe.java("two passes " + options, extension, List.of(clip), (inputs, output) -> {
                var log = Scratch.directory("quality").resolve("first-pass").toString();
                for (var pass = 1; pass <= 2; pass++) {
                    var arguments = new ArrayList<>(List.of("-v", "error", "-y", "-i", inputs.getFirst().toString()));
                    arguments.addAll(options);
                    if (codec.equals("hevc")) {
                        // ffmpeg hands -pass to every encoder but this one, whose own option it takes last
                        arguments.set(arguments.indexOf("-x265-params") + 1, X265 + ":pass=" + pass + ":stats="
                                + log.replace('\\', '/'));
                    } else {
                        arguments.addAll(List.of("-pass", Integer.toString(pass), "-passlogfile", log));
                    }
                    arguments.addAll(List.of("-fflags", "+bitexact", "-f", extension, output.toString()));
                    Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(5), arguments);
                }
            });
        }
        var arguments = new ArrayList<>(List.of("-v", "error", "-y", "-i", "{0}"));
        arguments.addAll(options);
        arguments.addAll(List.of("-fflags", "+bitexact", "{out}"));
        return Recipe.tool(Oracle.Tool.FFMPEG, extension, List.of(clip), arguments.toArray(String[]::new));
    }

    /** Returns the coded size of a stream, without the framing of IVF. */
    long size(Path stream) throws Exception {
        if (!extension.equals("ivf")) {
            return Files.size(stream);
        }
        var bytes = ByteBuffer.wrap(Files.readAllBytes(stream)).order(ByteOrder.LITTLE_ENDIAN);
        var size = 0L;
        for (var position = 32; position < bytes.limit(); position += 12 + bytes.getInt(position)) {
            size += bytes.getInt(position);
        }
        return size;
    }
}
