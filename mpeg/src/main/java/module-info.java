/**
 * Codecs of Smalt whose standards are licensed through patent pools or by Dolby: the H.264 decoder and encoder, the
 * HEVC decoder and encoder, the HEIC image decoder and encoder built on them, the AAC decoder and encoder, the AMR-NB
 * and AMR-WB decoders and encoders, and the AC-3 decoder and encoder with the E-AC-3 decoder and encoder.
 *
 * <p>The code is licensed under the MIT License, but H.264, HEVC, AAC and AMR are covered by patents licensed
 * separately (through the Via LA AVC and AAC pools, the Access Advance and Via LA HEVC pools, and the VoiceAge AMR-WB
 * pool), and E-AC-3 may be covered by Dolby patents (the AC-3 patents expired in 2017); they live in their own module
 * so an application can leave them out. The codecs register with {@code VideoDecoders}, {@code VideoEncoders},
 * {@code AudioDecoders} and {@code AudioEncoders} through the core's service-provider interfaces; the HEIC decoder
 * registers with {@code Images} the same way.
 *
 * <p>The launch requirements (the optional {@code --add-modules jdk.incubator.vector}, with
 * {@code -Dsmalt.simd=true} on Windows) and the threading model are those of the core module
 * ({@code com.github.auties00.smalt}).
 *
 * @provides com.github.auties00.smalt.spi.AudioCodecProvider AAC, AMR-NB and AMR-WB, AC-3 and E-AC-3
 * @provides com.github.auties00.smalt.spi.VideoCodecProvider H.264 and HEVC
 * @provides com.github.auties00.smalt.spi.ImageCodecProvider HEIC
 */
module com.github.auties00.smalt.mpeg {
    // Smalt core: the model and the codec service-provider interfaces
    requires transitive com.github.auties00.smalt;

    // Vector API: optional, selected at runtime by the core's internal.simd.Simd
    requires static jdk.incubator.vector;

    // Video codecs
    exports com.github.auties00.smalt.video.h264;
    exports com.github.auties00.smalt.video.h264.encoder;
    exports com.github.auties00.smalt.video.hevc;
    exports com.github.auties00.smalt.video.hevc.encoder;

    // Image codecs built on the video codecs
    exports com.github.auties00.smalt.image.heic;

    // Audio codecs and processing
    exports com.github.auties00.smalt.audio.aac;
    exports com.github.auties00.smalt.audio.amr;
    exports com.github.auties00.smalt.audio.ac3;

    // The codecs of this module
    provides com.github.auties00.smalt.spi.AudioCodecProvider with
            com.github.auties00.smalt.internal.provider.mpeg.AacCodecProvider,
            com.github.auties00.smalt.internal.provider.mpeg.AmrCodecProvider,
            com.github.auties00.smalt.internal.provider.mpeg.Ac3CodecProvider;
    provides com.github.auties00.smalt.spi.VideoCodecProvider with
            com.github.auties00.smalt.internal.provider.mpeg.H264CodecProvider,
            com.github.auties00.smalt.internal.provider.mpeg.HevcCodecProvider;
    provides com.github.auties00.smalt.spi.ImageCodecProvider with
            com.github.auties00.smalt.internal.provider.mpeg.HeicCodecProvider;
    // The HEIC decoder, for the HEIF decoders of the artifacts that do not depend on this one
    provides com.github.auties00.smalt.internal.heif.HeifImageCodec with
            com.github.auties00.smalt.internal.provider.mpeg.HeicImageCodec;
}
