package com.github.auties00.smalt.internal.provider.video;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.spi.VideoCodecProvider;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoDecoder;
import com.github.auties00.smalt.video.VideoDecoderOptions;
import com.github.auties00.smalt.video.VideoDecoders;
import com.github.auties00.smalt.video.VideoEncoder;
import com.github.auties00.smalt.video.VideoEncoderOptions;
import com.github.auties00.smalt.video.VideoEncoders;
import com.github.auties00.smalt.video.vp9.Vp9Decoder;
import com.github.auties00.smalt.video.vp9.Vp9Encoder;
import com.github.auties00.smalt.video.vp9.Vp9EncoderOptions;
import com.github.auties00.smalt.video.vp9.Vp9EncoderSpeed;
import com.github.auties00.smalt.video.vp9.Vp9Subsampling;

import java.util.Set;

/**
 * Provides {@link Vp9Decoder} to {@link VideoDecoders} for VP9 tracks and {@link Vp9Encoder} to
 * {@link VideoEncoders}.
 *
 * @implNote This implementation passes the codec-independent decoder options to the decoder
 * unchanged. It maps the codec-independent encoder options as follows:
 * <ul>
 *   <li>real-time: {@link Vp9EncoderOptions#forRealtime()}, the one-pass constant bitrate engine,
 *       with the frame rate and bitrate;</li>
 *   <li>a quality: {@link Vp9EncoderOptions#ofQuality(int)} at the constant quality level
 *       {@code round((100 - quality) * 63 / 100)}, libvpx's {@code -crf} with {@code -b:v 0}, with the frame rate
 *       and the {@link Vp9EncoderSpeed#SPEED_4} speed;</li>
 *   <li>otherwise, for a file or an on-demand stream: {@link Vp9EncoderOptions#ofBitrate(long)} at
 *       the bitrate, with the frame rate and the {@link Vp9EncoderSpeed#SPEED_4} speed, libvpx's
 *       good-quality usage at {@code cpu-used} 4; the lookahead holds frames back until
 *       {@link VideoEncoder#finish()};</li>
 *   <li>a key frame interval or the absence of periodic key frames in place of the preset's;</li>
 *   <li>a thread count above one: {@link Vp9EncoderOptions#threads()}, which caps it at 64;
 *       {@code 0} and {@code 1} keep the single thread of the presets;</li>
 *   <li>a color description: {@link Vp9EncoderOptions.Builder#color}, and a chroma format (4:2:0 by default) and
 *       bit depth: {@link Vp9EncoderOptions.Builder#pictureFormat} at 8, 10 or 12 bits, the depth rounded up (a
 *       depth above 12 at 12 bits), which make the stream profile 0 (8-bit 4:2:0), 1 (8-bit 4:2:2, 4:4:0 or
 *       4:4:4), 2 (deeper 4:2:0) or 3;</li>
 *   <li>alpha: {@link Vp9EncoderOptions.Builder#alpha(boolean)}, a second stream at the default alpha
 *       quantizer.</li>
 * </ul>
 */
public final class Vp9CodecProvider implements VideoCodecProvider {
    /**
     * The chroma formats VP9 codes.
     */
    private static final Set<ChromaFormat> CHROMA_FORMATS = Set.of(ChromaFormat.YUV420, ChromaFormat.YUV422,
            ChromaFormat.YUV440, ChromaFormat.YUV444);

    /**
     * Constructs the provider; {@link java.util.ServiceLoader} calls this constructor.
     */
    public Vp9CodecProvider() {
    }

    @Override
    public boolean decodes(Codec codec) {
        return codec == Codec.VP9;
    }

    @Override
    public VideoDecoder createDecoder(VideoTrack track, VideoDecoderOptions options) {
        return new Vp9Decoder(track, options);
    }

    @Override
    public boolean encodes(Codec codec) {
        return codec == Codec.VP9;
    }

    @Override
    public boolean encodesAlpha(Codec codec) {
        return codec == Codec.VP9;
    }

    @Override
    public Set<ChromaFormat> chromaFormats(Codec codec) {
        return codec == Codec.VP9 ? CHROMA_FORMATS : Set.of();
    }

    @Override
    public boolean encodesQuality(Codec codec) {
        return codec == Codec.VP9;
    }

    @Override
    public VideoEncoder createEncoder(Codec codec, VideoEncoderOptions options) throws MediaException.LimitExceeded {
        Vp9EncoderOptions.Builder builder;
        if (options.realtime()) {
            builder = Vp9EncoderOptions.forRealtime().toBuilder().bitrate(options.bitrate());
        } else if (options.quality().isPresent()) {
            var level = Math.round((100 - options.quality().getAsInt()) * 63 / 100.0f);
            builder = Vp9EncoderOptions.ofQuality(level).toBuilder().speed(Vp9EncoderSpeed.SPEED_4);
        } else {
            builder = Vp9EncoderOptions.ofBitrate(options.bitrate()).toBuilder().speed(Vp9EncoderSpeed.SPEED_4);
        }
        builder.frameRate(options.frameRate());
        if (!options.periodicKeyframes()) {
            builder.noPeriodicKeyframes();
        } else {
            options.keyframeInterval().ifPresent(builder::keyframeInterval);
        }
        if (options.threads() > 1) {
            builder.threads(options.threads());
        }
        options.color().ifPresent(builder::color);
        var subsampling = switch (options.chromaFormat().orElse(ChromaFormat.YUV420)) {
            case YUV422 -> Vp9Subsampling.YUV422;
            case YUV440 -> Vp9Subsampling.YUV440;
            case YUV444 -> Vp9Subsampling.YUV444;
            default -> Vp9Subsampling.YUV420;
        };
        builder.pictureFormat(subsampling, options.bitDepth() <= 8 ? 8 : options.bitDepth() <= 10 ? 10 : 12);
        builder.alpha(options.alpha());
        return new Vp9Encoder(options.width(), options.height(), builder.build());
    }
}
