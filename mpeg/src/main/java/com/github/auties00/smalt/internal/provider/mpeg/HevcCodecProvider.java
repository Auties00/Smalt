package com.github.auties00.smalt.internal.provider.mpeg;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.internal.codec.SampleAspects;
import com.github.auties00.smalt.spi.VideoCodecProvider;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoDecoder;
import com.github.auties00.smalt.video.VideoDecoderOptions;
import com.github.auties00.smalt.video.VideoDecoders;
import com.github.auties00.smalt.video.VideoEncoder;
import com.github.auties00.smalt.video.VideoEncoderOptions;
import com.github.auties00.smalt.video.VideoEncoders;
import com.github.auties00.smalt.video.hevc.HevcDecoder;
import com.github.auties00.smalt.video.hevc.HevcDecoderOptions;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoder;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoderOptions;
import com.github.auties00.smalt.video.hevc.encoder.HevcProfile;
import com.github.auties00.smalt.video.hevc.encoder.HevcRateControl;

import java.util.Map;
import java.util.Set;

/**
 * Provides {@link HevcDecoder} to {@link VideoDecoders} for HEVC tracks and {@link HevcEncoder} to
 * {@link VideoEncoders}.
 *
 * @implNote This implementation maps the codec-independent decoder options onto
 *           {@link HevcDecoderOptions}: the limits, the thread count and the high bit depth request carry
 *           over unchanged. It maps the codec-independent encoder options as follows:
 *           <ul>
 *             <li>real-time: {@link HevcEncoderOptions#forRealtime()} with the frame rate and bitrate;</li>
 *             <li>otherwise: {@link HevcEncoderOptions#forFile()} with the frame rate and bitrate, an IDR
 *                 picture every two seconds of the frame rate, and the time base {@code 1/frameRate}, so a
 *                 frame's timestamp is its index;</li>
 *             <li>a key frame interval: {@link HevcEncoderOptions.Builder#keyframeInterval(int)}, and no
 *                 periodic key frames: {@link HevcEncoderOptions.Builder#noPeriodicKeyframes()}, in place of the
 *                 preset's;</li>
 *             <li>a thread count above one: {@link HevcEncoderOptions.Builder#threads(int)} capped at 64;
 *                 {@code 0} and {@code 1} keep the single thread of the presets;</li>
 *             <li>a color description: {@link HevcEncoderOptions.Builder#color};</li>
 *             <li>a sample aspect ratio: {@link HevcEncoderOptions.Builder#sampleAspectRatio}, in lowest
 *                 terms, or the closest ratio of 16-bit terms when the terms do not fit the VUI;</li>
 *             <li>a constant quality (never with real-time tuning):
 *                 {@link HevcRateControl#CONSTANT_QUALITY} at the quantizer
 *                 {@code round((100 - quality) * 51 / 100)}, libx265's {@code -qp};</li>
 *             <li>a bit depth: 8 bits, 10 bits for 9 or 10, and 12 bits above 10;</li>
 *             <li>a chroma format: {@link HevcEncoderOptions.Builder#chromaFormat(ChromaFormat)} (monochrome,
 *                 4:2:0, 4:2:2 or 4:4:4); without one, 4:4:4 for the identity matrix, which needs it, and 4:2:0
 *                 otherwise;</li>
 *             <li>a profile, by libx265's {@code -profile:v} names: {@code main}, {@code main10},
 *                 {@code main12}, {@code main422-10}, {@code main422-12}, {@code main444-8}, {@code main444-10}
 *                 and {@code main444-12}, and {@code monochrome}, {@code monochrome10} and {@code monochrome12},
 *                 which libx265 does not name; a profile that cannot code the chroma format or bit depth is
 *                 rejected;</li>
 *             <li>without a profile, the least capable one coding the chroma format and bit depth: the preset's
 *                 for 8-bit 4:2:0, {@link HevcProfile#MAIN_10} and {@link HevcProfile#MAIN_12} for deeper 4:2:0,
 *                 {@link HevcProfile#MAIN_422_10} and {@link HevcProfile#MAIN_422_12} for 4:2:2,
 *                 {@link HevcProfile#MAIN_444}, {@link HevcProfile#MAIN_444_10} and
 *                 {@link HevcProfile#MAIN_444_12} for 4:4:4, and {@link HevcProfile#MONOCHROME},
 *                 {@link HevcProfile#MONOCHROME_10} and {@link HevcProfile#MONOCHROME_12} for monochrome.</li>
 *           </ul>
 */
public final class HevcCodecProvider implements VideoCodecProvider {
    /**
     * The most threads the encoder options accept.
     */
    private static final int MAX_ENCODER_THREADS = 64;

    /**
     * The chroma formats the encoder codes.
     */
    private static final Set<ChromaFormat> CHROMA_FORMATS = Set.of(ChromaFormat.MONOCHROME, ChromaFormat.YUV420,
            ChromaFormat.YUV422, ChromaFormat.YUV444);

    /**
     * The profiles by their libx265 {@code -profile:v} names, and the monochrome ones libx265 does not name.
     */
    private static final Map<String, HevcProfile> PROFILES = Map.ofEntries(
            Map.entry("main", HevcProfile.MAIN),
            Map.entry("main10", HevcProfile.MAIN_10),
            Map.entry("main12", HevcProfile.MAIN_12),
            Map.entry("main422-10", HevcProfile.MAIN_422_10),
            Map.entry("main422-12", HevcProfile.MAIN_422_12),
            Map.entry("main444-8", HevcProfile.MAIN_444),
            Map.entry("main444-10", HevcProfile.MAIN_444_10),
            Map.entry("main444-12", HevcProfile.MAIN_444_12),
            Map.entry("monochrome", HevcProfile.MONOCHROME),
            Map.entry("monochrome10", HevcProfile.MONOCHROME_10),
            Map.entry("monochrome12", HevcProfile.MONOCHROME_12));

    /**
     * Constructs the provider; {@link java.util.ServiceLoader} calls this constructor.
     */
    public HevcCodecProvider() {
    }

    @Override
    public boolean decodes(Codec codec) {
        return codec == Codec.HEVC;
    }

    @Override
    public VideoDecoder createDecoder(VideoTrack track, VideoDecoderOptions options)
            throws MediaException, InterruptedException {
        var hevcOptions = HevcDecoderOptions.builder()
                .limits(options.limits())
                .threads(options.threads())
                .highBitDepth(options.highBitDepth())
                .dolbyVisionBaseLayer(options.dolbyVisionBaseLayer())
                .build();
        return new HevcDecoder(track, hevcOptions);
    }

    @Override
    public boolean encodes(Codec codec) {
        return codec == Codec.HEVC;
    }

    @Override
    public Set<ChromaFormat> chromaFormats(Codec codec) {
        return codec == Codec.HEVC ? CHROMA_FORMATS : Set.of();
    }

    @Override
    public boolean encodesQuality(Codec codec) {
        return codec == Codec.HEVC;
    }

    @Override
    public Set<String> profiles(Codec codec) {
        return codec == Codec.HEVC ? PROFILES.keySet() : Set.of();
    }

    @Override
    public VideoEncoder createEncoder(Codec codec, VideoEncoderOptions options) throws MediaException.LimitExceeded {
        var frameRate = options.frameRate();
        var builder = options.realtime()
                ? HevcEncoderOptions.forRealtime().toBuilder()
                : HevcEncoderOptions.forFile().toBuilder()
                        .timeBase(frameRate.invert())
                        .keyframeInterval((int) Math.max(1,
                                Math.min(Integer.MAX_VALUE, Math.round(2 * frameRate.toDouble()))));
        builder.frameRate(frameRate).bitrate(options.bitrate());
        if (!options.periodicKeyframes()) {
            builder.noPeriodicKeyframes();
        } else {
            options.keyframeInterval().ifPresent(builder::keyframeInterval);
        }
        if (options.threads() > 1) {
            builder.threads(Math.min(MAX_ENCODER_THREADS, options.threads()));
        }
        options.color().ifPresent(builder::color);
        options.sampleAspectRatio().ifPresent(sar -> builder.sampleAspectRatio(SampleAspects.fit(sar, 65535)));
        if (options.quality().isPresent()) {
            builder.rateControl(HevcRateControl.CONSTANT_QUALITY)
                    .quality(Math.round((100 - options.quality().getAsInt()) * HevcEncoderOptions.MAX_QUANTIZER
                            / 100.0f));
        }
        var depth = options.bitDepth() <= 8 ? 8 : options.bitDepth() <= 10 ? 10 : 12;
        var identity = options.color().map(ColorInfo::matrix).orElse(null) == MatrixCoefficients.IDENTITY;
        var chroma = options.chromaFormat().orElse(identity ? ChromaFormat.YUV444 : ChromaFormat.YUV420);
        var profile = options.profile().map(PROFILES::get).orElseGet(() -> profile(chroma, depth));
        if (profile != null) {
            builder.profile(profile);
        }
        builder.chromaFormat(chroma).bitDepth(depth);
        return new HevcEncoder(options.width(), options.height(), builder.build());
    }

    /**
     * Chooses the least capable profile coding a chroma format at a bit depth.
     *
     * @param chroma the chroma format
     * @param depth the bit depth: 8, 10 or 12
     * @return the profile, or {@code null} to keep the preset's for 8-bit 4:2:0
     */
    private static HevcProfile profile(ChromaFormat chroma, int depth) {
        return switch (chroma) {
            case MONOCHROME -> depth == 8 ? HevcProfile.MONOCHROME
                    : depth == 10 ? HevcProfile.MONOCHROME_10 : HevcProfile.MONOCHROME_12;
            case YUV422 -> depth <= 10 ? HevcProfile.MAIN_422_10 : HevcProfile.MAIN_422_12;
            case YUV444 -> depth == 8 ? HevcProfile.MAIN_444
                    : depth == 10 ? HevcProfile.MAIN_444_10 : HevcProfile.MAIN_444_12;
            default -> depth == 8 ? null : depth == 10 ? HevcProfile.MAIN_10 : HevcProfile.MAIN_12;
        };
    }
}
