package com.github.auties00.smalt.internal.provider.mpeg;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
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
import com.github.auties00.smalt.video.h264.H264Decoder;
import com.github.auties00.smalt.video.h264.H264DecoderOptions;
import com.github.auties00.smalt.video.h264.encoder.H264Encoder;
import com.github.auties00.smalt.video.h264.encoder.H264EncoderOptions;
import com.github.auties00.smalt.video.h264.encoder.H264Profile;
import com.github.auties00.smalt.video.h264.encoder.H264RateControl;

import java.util.Map;
import java.util.Set;

/**
 * Provides {@link H264Decoder} to {@link VideoDecoders} for H.264 tracks and {@link H264Encoder}
 * to {@link VideoEncoders}.
 *
 * @implNote This implementation decodes up to {@link VideoDecoderOptions#threads()} pictures at
 *           once when the thread count is above one, and one picture at a time otherwise, and
 *           passes {@link VideoDecoderOptions#highBitDepth()} on. It maps the codec-independent
 *           encoder options as follows:
 *           <ul>
 *             <li>real-time: {@link H264EncoderOptions#forRealtime()} with the frame rate and
 *                 bitrate;</li>
 *             <li>otherwise: {@link H264EncoderOptions#forFile()} with the frame rate and
 *                 bitrate, an IDR picture every two seconds of the frame rate, and the time base
 *                 {@code 1/frameRate}, so a frame's timestamp is its index;</li>
 *             <li>a key frame interval: {@link H264EncoderOptions.Builder#keyframeInterval(int)}, and
 *                 no periodic key frames: {@link H264EncoderOptions.Builder#noPeriodicKeyframes()},
 *                 in place of the preset's;</li>
 *             <li>a thread count above one: {@link H264EncoderOptions.Builder#threads(int)} capped at
 *                 64; {@code 0} and {@code 1} keep the single thread of the presets;</li>
 *             <li>a color description: {@link H264EncoderOptions.Builder#color};</li>
 *             <li>a sample aspect ratio: {@link H264EncoderOptions.Builder#sampleAspectRatio}, in lowest
 *                 terms, or the closest ratio of 16-bit terms when the terms do not fit the VUI;</li>
 *             <li>a constant quality (never with real-time tuning):
 *                 {@link H264RateControl#CONSTANT_QUALITY} at the quantizer
 *                 {@code round((100 - quality) * 51 / 100)}, libx264's {@code -qp};</li>
 *             <li>a bit depth above 8: {@link H264EncoderOptions.Builder#bitDepth(int)}, the deeper
 *                 depths coded at 14 bits;</li>
 *             <li>a chroma format: {@link H264EncoderOptions.Builder#chromaFormat(ChromaFormat)}
 *                 (monochrome, 4:2:0, 4:2:2 or 4:4:4);</li>
 *             <li>a profile, by libx264's {@code -profile:v} names: {@code baseline}
 *                 ({@link H264Profile#CONSTRAINED_BASELINE}), {@code main}, {@code high},
 *                 {@code high10}, {@code high422} and {@code high444} ({@link H264Profile#HIGH_444_PREDICTIVE});
 *                 a profile that cannot code the chroma format or bit depth is rejected;</li>
 *             <li>without a profile, the least capable one coding the chroma format and bit depth:
 *                 the preset's for 8-bit 4:2:0, {@link H264Profile#HIGH} for 8-bit monochrome,
 *                 {@link H264Profile#HIGH_10} for deeper 4:2:0 or monochrome up to 10 bits,
 *                 {@link H264Profile#HIGH_422} for 4:2:2 up to 10 bits and
 *                 {@link H264Profile#HIGH_444_PREDICTIVE} otherwise.</li>
 *           </ul>
 */
public final class H264CodecProvider implements VideoCodecProvider {
    /**
     * The most threads the encoder options accept.
     */
    private static final int MAX_ENCODER_THREADS = 64;

    /**
     * The deepest samples the encoder codes, in bits.
     */
    private static final int MAX_BIT_DEPTH = 14;

    /**
     * The chroma formats the encoder codes.
     */
    private static final Set<ChromaFormat> CHROMA_FORMATS = Set.of(ChromaFormat.MONOCHROME, ChromaFormat.YUV420,
            ChromaFormat.YUV422, ChromaFormat.YUV444);

    /**
     * The profiles by their libx264 {@code -profile:v} names.
     */
    private static final Map<String, H264Profile> PROFILES = Map.of(
            "baseline", H264Profile.CONSTRAINED_BASELINE,
            "main", H264Profile.MAIN,
            "high", H264Profile.HIGH,
            "high10", H264Profile.HIGH_10,
            "high422", H264Profile.HIGH_422,
            "high444", H264Profile.HIGH_444_PREDICTIVE);

    /**
     * Constructs the provider; {@link java.util.ServiceLoader} calls this constructor.
     */
    public H264CodecProvider() {
    }

    @Override
    public boolean decodes(Codec codec) {
        return codec == Codec.H264;
    }

    @Override
    public VideoDecoder createDecoder(VideoTrack track, VideoDecoderOptions options)
            throws MediaException, InterruptedException {
        return new H264Decoder(track, H264DecoderOptions.builder()
                .limits(options.limits())
                .threads(options.threads())
                .highBitDepth(options.highBitDepth())
                .build());
    }

    @Override
    public boolean encodes(Codec codec) {
        return codec == Codec.H264;
    }

    @Override
    public Set<ChromaFormat> chromaFormats(Codec codec) {
        return codec == Codec.H264 ? CHROMA_FORMATS : Set.of();
    }

    @Override
    public boolean encodesQuality(Codec codec) {
        return codec == Codec.H264;
    }

    @Override
    public Set<String> profiles(Codec codec) {
        return codec == Codec.H264 ? PROFILES.keySet() : Set.of();
    }

    @Override
    public VideoEncoder createEncoder(Codec codec, VideoEncoderOptions options) throws MediaException.LimitExceeded {
        var frameRate = options.frameRate();
        var builder = options.realtime()
                ? H264EncoderOptions.forRealtime().toBuilder()
                : H264EncoderOptions.forFile().toBuilder()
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
            builder.rateControl(H264RateControl.CONSTANT_QUALITY)
                    .quality(Math.round((100 - options.quality().getAsInt()) * H264EncoderOptions.MAX_QUANTIZER
                            / 100.0f));
        }
        var depth = options.bitDepth() <= 8 ? 8 : Math.min(MAX_BIT_DEPTH, options.bitDepth());
        var chroma = options.chromaFormat().orElse(ChromaFormat.YUV420);
        var profile = options.profile().map(PROFILES::get).orElseGet(() -> profile(chroma, depth));
        if (profile != null) {
            builder.profile(profile);
        }
        builder.chromaFormat(chroma).bitDepth(depth);
        return new H264Encoder(options.width(), options.height(), builder.build());
    }

    /**
     * Chooses the least capable profile coding a chroma format at a bit depth.
     *
     * @param chroma the chroma format
     * @param depth the bit depth, from 8 to 14
     * @return the profile, or {@code null} to keep the preset's for 8-bit 4:2:0
     */
    private static H264Profile profile(ChromaFormat chroma, int depth) {
        return switch (chroma) {
            case YUV420 -> depth == 8 ? null : depth <= 10 ? H264Profile.HIGH_10 : H264Profile.HIGH_444_PREDICTIVE;
            case MONOCHROME -> depth == 8 ? H264Profile.HIGH
                    : depth <= 10 ? H264Profile.HIGH_10 : H264Profile.HIGH_444_PREDICTIVE;
            case YUV422 -> depth <= 10 ? H264Profile.HIGH_422 : H264Profile.HIGH_444_PREDICTIVE;
            default -> H264Profile.HIGH_444_PREDICTIVE;
        };
    }
}
