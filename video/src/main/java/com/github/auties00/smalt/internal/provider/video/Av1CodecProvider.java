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
import com.github.auties00.smalt.video.av1.Av1Decoder;
import com.github.auties00.smalt.video.av1.Av1DecoderOptions;
import com.github.auties00.smalt.video.av1.Av1Encoder;
import com.github.auties00.smalt.video.av1.Av1EncoderOptions;
import com.github.auties00.smalt.video.av1.Av1EncoderSpeed;

import java.util.Set;

/**
 * Provides {@link Av1Decoder} to {@link VideoDecoders} for AV1 tracks and {@link Av1Encoder} to
 * {@link VideoEncoders}.
 *
 * @implNote This implementation passes the limits, the thread count and the high bit depth choice
 *           of the codec-independent decoder options to {@link Av1DecoderOptions}. It maps the
 *           codec-independent encoder options as follows:
 *           <ul>
 *             <li>real-time: {@link Av1EncoderOptions#forRealtime()}, the one-pass low-delay
 *                 engine, with the frame rate and bitrate;</li>
 *             <li>a quality: {@link Av1EncoderOptions#ofQuality(int)} at that quality, whose scale is the
 *                 codec-independent one, with the frame rate and the {@link Av1EncoderSpeed#FAST} speed;</li>
 *             <li>otherwise, for a file or an on-demand stream:
 *                 {@link Av1EncoderOptions#ofBitrate(long)} at the bitrate, with the frame rate and
 *                 the {@link Av1EncoderSpeed#FAST} speed, libaom's good-quality usage at
 *                 {@code cpu-used} 6. The lookahead holds frames back until
 *                 {@link VideoEncoder#finish()}; on 720p video this spends about 60% fewer
 *                 bits than the real-time engine for the same PSNR and SSIM, at about nine times
 *                 its encoding time, and the slower good-quality speeds save a further 1 to 2% for
 *                 a third more time;</li>
 *             <li>a key frame interval: {@link Av1EncoderOptions.Builder#keyframeInterval(int)}, and
 *                 no periodic key frames: {@link Av1EncoderOptions.Builder#noPeriodicKeyframes()},
 *                 in place of the preset's;</li>
 *             <li>a thread count above one: {@link Av1EncoderOptions#threads()}, which caps it
 *                 at 64; {@code 0} and {@code 1} keep the single thread of the presets;</li>
 *             <li>a color description: {@link Av1EncoderOptions.Builder#color}, and a chroma format (4:2:0 by
 *                 default) and bit depth: {@link Av1EncoderOptions.Builder#pictureFormat} at 8, 10 or 12 bits, the
 *                 depth rounded up, which make the stream's profile main (4:2:0 and monochrome up to 10 bits), high
 *                 (4:4:4 up to 10 bits) or professional (4:2:2, and 12 bits).</li>
 *           </ul>
 */
public final class Av1CodecProvider implements VideoCodecProvider {
    /**
     * The chroma formats AV1 codes.
     */
    private static final Set<ChromaFormat> CHROMA_FORMATS = Set.of(ChromaFormat.MONOCHROME, ChromaFormat.YUV420,
            ChromaFormat.YUV422, ChromaFormat.YUV444);

    /**
     * Constructs the provider; {@link java.util.ServiceLoader} calls this constructor.
     */
    public Av1CodecProvider() {
    }

    @Override
    public boolean decodes(Codec codec) {
        return codec == Codec.AV1;
    }

    @Override
    public VideoDecoder createDecoder(VideoTrack track, VideoDecoderOptions options) throws MediaException,
            InterruptedException {
        return new Av1Decoder(track, Av1DecoderOptions.builder()
                .limits(options.limits())
                .threads(options.threads())
                .highBitDepth(options.highBitDepth())
                .build());
    }

    @Override
    public boolean encodes(Codec codec) {
        return codec == Codec.AV1;
    }

    @Override
    public Set<ChromaFormat> chromaFormats(Codec codec) {
        return codec == Codec.AV1 ? CHROMA_FORMATS : Set.of();
    }

    @Override
    public boolean encodesQuality(Codec codec) {
        return codec == Codec.AV1;
    }

    @Override
    public VideoEncoder createEncoder(Codec codec, VideoEncoderOptions options) throws MediaException.LimitExceeded {
        Av1EncoderOptions.Builder builder;
        if (options.realtime()) {
            builder = Av1EncoderOptions.forRealtime().toBuilder().bitrate(options.bitrate());
        } else if (options.quality().isPresent()) {
            builder = Av1EncoderOptions.ofQuality(options.quality().getAsInt()).toBuilder().speed(Av1EncoderSpeed.FAST);
        } else {
            builder = Av1EncoderOptions.ofBitrate(options.bitrate()).toBuilder().speed(Av1EncoderSpeed.FAST);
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
        builder.pictureFormat(options.chromaFormat().orElse(ChromaFormat.YUV420),
                options.bitDepth() <= 8 ? 8 : options.bitDepth() <= 10 ? 10 : 12);
        return new Av1Encoder(options.width(), options.height(), builder.build());
    }
}
