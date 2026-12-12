package com.github.auties00.smalt.video;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.internal.provider.Artifacts;
import com.github.auties00.smalt.internal.provider.Providers;
import com.github.auties00.smalt.spi.VideoCodecProvider;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.TrackKind;

import java.util.Objects;
import java.util.Set;

/**
 * Creates a video encoder for a codec.
 *
 * <p>The encoder comes from the first {@link VideoCodecProvider} that encodes the codec, which
 * maps the codec-independent {@link VideoEncoderOptions} onto the codec's own configuration. The
 * Smalt artifacts encode H.264 ({@code smalt-mpeg}), VP8 and Motion-JPEG ({@code smalt-image}),
 * and VP9, AV1, ProRes, DNxHD, FFV1, Theora, DV and QuickTime Animation ({@code smalt-video}); a codec no
 * provider encodes raises
 * {@link MediaException.Unsupported} naming it and, when a Smalt artifact encodes it, the artifact
 * to add.
 *
 * <p>The options a codec may not honor, alpha, a chroma format, a constant quality and a profile, are checked against
 * what the provider declares ({@link #encodesAlpha(Codec)}, {@link #chromaFormats(Codec)},
 * {@link #encodesQuality(Codec)}, {@link #profiles(Codec)}) before the encoder is created, so that a caller that
 * picks a codec at run time can ask first and is never handed an encoder that silently ignores them.
 *
 * @apiNote The registry suits callers that pick a codec at run time. A caller that needs a codec's other parameters
 * (rate control, quantizer window, temporal layers) constructs that codec's encoder directly.
 */
public final class VideoEncoders {
    /**
     * Prevents instantiation.
     */
    private VideoEncoders() {
        throw new AssertionError();
    }

    /**
     * Returns whether a codec can be encoded with the artifacts present at run time.
     *
     * @param codec the codec to look up
     * @return {@code true} when {@link #create(Codec, VideoEncoderOptions)} accepts it
     */
    public static boolean isSupported(Codec codec) {
        return provider(Objects.requireNonNull(codec, "codec")) != null;
    }

    /**
     * Returns whether a codec can be encoded with its alpha planes ({@link VideoEncoderOptions#alpha()}), in its own
     * bitstream or as a second stream, with the artifacts present at run time.
     *
     * @param codec the codec to look up
     * @return {@code true} when {@link #create(Codec, VideoEncoderOptions)} accepts options asking for alpha
     * @see #encodesAlphaInBand(Codec)
     */
    public static boolean encodesAlpha(Codec codec) {
        var provider = provider(Objects.requireNonNull(codec, "codec"));
        return provider != null && (provider.encodesAlphaInBand(codec) || provider.encodesAlpha(codec));
    }

    /**
     * Returns whether a codec codes the alpha planes of {@link VideoEncoderOptions#alpha()} in its own bitstream with
     * the artifacts present at run time, rather than as a second stream that only some containers store
     * ({@link com.github.auties00.smalt.track.VideoTrack#hasAlpha()}).
     *
     * @param codec the codec to look up
     * @return {@code true} when the codec codes alpha in band, {@code false} when it codes it as a second stream, codes
     * none or is not encodable
     */
    public static boolean encodesAlphaInBand(Codec codec) {
        var provider = provider(Objects.requireNonNull(codec, "codec"));
        return provider != null && provider.encodesAlphaInBand(codec);
    }

    /**
     * Returns the chroma formats a codec codes when {@link VideoEncoderOptions#chromaFormat()} names one, with the
     * artifacts present at run time.
     *
     * @param codec the codec to look up
     * @return the formats, an unmodifiable set, empty when the codec is not encodable or codes only its default format
     */
    public static Set<ChromaFormat> chromaFormats(Codec codec) {
        var provider = provider(Objects.requireNonNull(codec, "codec"));
        return provider == null ? Set.of() : Set.copyOf(provider.chromaFormats(codec));
    }

    /**
     * Returns whether a codec codes at the constant quality of {@link VideoEncoderOptions#quality()} with the
     * artifacts present at run time.
     *
     * @param codec the codec to look up
     * @return {@code true} when {@link #create(Codec, VideoEncoderOptions)} accepts options with a quality
     */
    public static boolean encodesQuality(Codec codec) {
        var provider = provider(Objects.requireNonNull(codec, "codec"));
        return provider != null && provider.encodesQuality(codec);
    }

    /**
     * Returns the profile names {@link VideoEncoderOptions#profile()} may name for a codec, with the artifacts present
     * at run time.
     *
     * @param codec the codec to look up
     * @return the lower-case names, an unmodifiable set, empty when the codec is not encodable or has no profile to
     * choose
     */
    public static Set<String> profiles(Codec codec) {
        var provider = provider(Objects.requireNonNull(codec, "codec"));
        return provider == null ? Set.of() : Set.copyOf(provider.profiles(codec));
    }

    /**
     * Creates an encoder for a codec.
     *
     * @param codec the codec to produce
     * @param options the picture size, frame rate, bitrate, tuning and thread count
     * @return the encoder, which the caller closes
     * @throws IllegalArgumentException if {@code codec} is not a video codec, the codec cannot code the picture size
     * or bitrate, or the options combine a profile with a chroma format or alpha the profile cannot code
     * @throws MediaException.Unsupported if the codec is not encodable, or the options ask for alpha
     * ({@link #encodesAlpha(Codec)}), a chroma format ({@link #chromaFormats(Codec)}), a constant quality
     * ({@link #encodesQuality(Codec)}) or a profile ({@link #profiles(Codec)}) the codec cannot code
     * @throws MediaException.LimitExceeded if the picture size exceeds the default limits
     */
    public static VideoEncoder create(Codec codec, VideoEncoderOptions options) throws MediaException.Unsupported,
            MediaException.LimitExceeded {
        Objects.requireNonNull(codec, "codec");
        Objects.requireNonNull(options, "options");
        if (codec.kind() != TrackKind.VIDEO) {
            throw new IllegalArgumentException(codec.displayName() + " is not a video codec");
        }
        var provider = provider(codec);
        if (provider == null) {
            throw Artifacts.missingProvider(codec, "encodable", Artifacts.encoderOf(codec));
        }
        if (options.alpha() && !provider.encodesAlphaInBand(codec) && !provider.encodesAlpha(codec)) {
            throw new MediaException.Unsupported.Feature("alpha", codec.displayName() + " cannot code alpha");
        }
        var chroma = options.chromaFormat().orElse(null);
        if (chroma != null && !provider.chromaFormats(codec).contains(chroma)) {
            throw new MediaException.Unsupported.Feature("chroma format", codec.displayName() + " cannot code " + chroma
                    + " pictures; it codes " + provider.chromaFormats(codec));
        }
        if (options.quality().isPresent() && !provider.encodesQuality(codec)) {
            throw new MediaException.Unsupported.Feature("constant quality", codec.displayName()
                    + " has no constant quality mode");
        }
        var profile = options.profile().orElse(null);
        if (profile != null && !provider.profiles(codec).contains(profile)) {
            throw new MediaException.Unsupported.Feature("profile", codec.displayName() + " has no profile " + profile
                    + "; its profiles are " + provider.profiles(codec));
        }
        return provider.createEncoder(codec, options);
    }

    /**
     * Finds the provider that encodes a codec.
     *
     * @param codec the codec to look up
     * @return the first provider whose {@link VideoCodecProvider#encodes(Codec)} accepts {@code codec}, or {@code null}
     * when none does
     */
    private static VideoCodecProvider provider(Codec codec) {
        for (var provider : Providers.video()) {
            if (provider.encodes(codec)) {
                return provider;
            }
        }
        return null;
    }
}
