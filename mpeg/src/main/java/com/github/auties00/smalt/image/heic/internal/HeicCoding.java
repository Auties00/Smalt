package com.github.auties00.smalt.image.heic.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.heic.HeicCodec;
import com.github.auties00.smalt.image.heic.HeicEncoderOptions;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.VideoEncoder;
import com.github.auties00.smalt.video.h264.encoder.H264Encoder;
import com.github.auties00.smalt.video.h264.encoder.H264EncoderOptions;
import com.github.auties00.smalt.video.h264.encoder.H264EncoderSpeed;
import com.github.auties00.smalt.video.h264.encoder.H264PacketFormat;
import com.github.auties00.smalt.video.h264.encoder.H264Profile;
import com.github.auties00.smalt.video.h264.encoder.H264RateControl;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoder;
import com.github.auties00.smalt.video.hevc.encoder.HevcEncoderOptions;
import com.github.auties00.smalt.video.hevc.encoder.HevcPacketFormat;
import com.github.auties00.smalt.video.hevc.encoder.HevcProfile;
import com.github.auties00.smalt.video.hevc.encoder.HevcRateControl;

import java.util.ArrayList;
import java.util.List;

/**
 * Chooses the video encoder, profile, item and sample entry types and brands of the images and sequences a HEIC
 * file codes with a {@link HeicCodec}.
 *
 * <p>Both codecs code the same pictures: any chroma format but 4:4:0 at 8, 10 or 12 bits, lossy at the quantizer of
 * a quality or lossless, with length-prefixed NAL units whose parameter sets go to the codec configuration record.
 * HEVC images are coded in the tightest profile of their depth and chroma format, a still picture profile where one
 * exists (ITU-T H.265 A.3); AVC images in the High profile family (ITU-T H.264 A.2).
 */
final class HeicCoding {
    /**
     * The most frames between two IDR pictures of a sequence with predicted frames.
     */
    private static final int KEYFRAME_INTERVAL = 60;

    /**
     * Prevents instantiation.
     */
    private HeicCoding() {
        throw new AssertionError();
    }

    /**
     * {@return the item type and sample entry type of a codec, {@code hvc1} or {@code avc1}}
     *
     * @param codec the codec of the image
     */
    static String itemType(HeicCodec codec) {
        return codec == HeicCodec.AVC ? "avc1" : "hvc1";
    }

    /**
     * {@return the configuration property and box type of a codec, {@code hvcC} or {@code avcC}}
     *
     * @param codec the codec of the image
     */
    static String configurationType(HeicCodec codec) {
        return codec == HeicCodec.AVC ? "avcC" : "hvcC";
    }

    /**
     * {@return whether HEVC images of a depth and chroma format need the {@code heix} brand rather than
     * {@code heic}: any image but 8-bit 4:2:0}
     *
     * @param depth the bit depth
     * @param format the chroma format
     */
    static boolean extended(int depth, ChromaFormat format) {
        return depth != 8 || format != ChromaFormat.YUV420;
    }

    /**
     * Returns the brand of the images of a file: {@code avci} for AVC, {@code heix} for extended HEVC images and
     * {@code heic} otherwise.
     *
     * @param codec the codec of the image
     * @param extended whether an HEVC image needs a format range extensions profile or more than 8 bits
     * @return the brand
     */
    static String imageBrand(HeicCodec codec, boolean extended) {
        return codec == HeicCodec.AVC ? "avci" : extended ? "heix" : "heic";
    }

    /**
     * Returns the compatible brands of a still image file: {@code mif1}, the image brand and {@code miaf}.
     *
     * @param codec the codec of the image
     * @param extended whether an HEVC image needs the {@code heix} brand
     * @return the brands
     */
    static List<String> stillBrands(HeicCodec codec, boolean extended) {
        return new ArrayList<>(List.of("mif1", imageBrand(codec, extended), "miaf"));
    }

    /**
     * Returns the compatible brands of an image sequence file: the image brand, {@code mif1}, {@code miaf},
     * {@code msf1}, the sequence brand ({@code hevc}, {@code hevx} or {@code avcs}) and {@code iso8}.
     *
     * @param codec the codec of the image
     * @param extended whether an HEVC image needs the {@code heix} brand
     * @return the brands
     */
    static List<String> sequenceBrands(HeicCodec codec, boolean extended) {
        var sequence = codec == HeicCodec.AVC ? "avcs" : extended ? "hevx" : "hevc";
        return List.of(imageBrand(codec, extended), "mif1", "miaf", "msf1", sequence, "iso8");
    }

    /**
     * Returns the HEVC profile of an image or sequence.
     *
     * @param depth the bit depth, 8, 10 or 12
     * @param format the chroma format
     * @param still whether the stream holds one still picture
     * @return the profile
     */
    static HevcProfile hevcProfile(int depth, ChromaFormat format, boolean still) {
        return switch (format) {
            case MONOCHROME -> depth == 8 ? HevcProfile.MONOCHROME
                    : depth == 10 ? HevcProfile.MONOCHROME_10 : HevcProfile.MONOCHROME_12;
            case YUV420 -> switch (depth) {
                case 8 -> still ? HevcProfile.MAIN_STILL_PICTURE : HevcProfile.MAIN;
                case 10 -> still ? HevcProfile.MAIN_10_STILL_PICTURE : HevcProfile.MAIN_10;
                default -> HevcProfile.MAIN_12;
            };
            case YUV422 -> switch (depth) {
                case 8 -> still ? HevcProfile.MAIN_444_STILL_PICTURE : HevcProfile.MAIN_422_10;
                case 10 -> still ? HevcProfile.MAIN_444_10 : HevcProfile.MAIN_422_10;
                default -> HevcProfile.MAIN_422_12;
            };
            default -> switch (depth) {
                case 8 -> still ? HevcProfile.MAIN_444_STILL_PICTURE : HevcProfile.MAIN_444;
                case 10 -> HevcProfile.MAIN_444_10;
                default -> HevcProfile.MAIN_444_12;
            };
        };
    }

    /**
     * Returns the AVC profile of an image or sequence.
     *
     * @param depth the bit depth, 8, 10 or 12
     * @param format the chroma format
     * @param lossless whether the stream is coded losslessly
     * @return the profile
     */
    static H264Profile avcProfile(int depth, ChromaFormat format, boolean lossless) {
        if (lossless || depth > 10 || format == ChromaFormat.YUV444) {
            return H264Profile.HIGH_444_PREDICTIVE;
        }
        if (format == ChromaFormat.YUV422) {
            return H264Profile.HIGH_422;
        }
        return depth > 8 ? H264Profile.HIGH_10 : H264Profile.HIGH;
    }

    /**
     * Creates the encoder of one still image.
     *
     * @param width the picture width
     * @param height the picture height
     * @param depth the bit depth, 8, 10 or 12
     * @param format the chroma format
     * @param quality the quality, from 0 to 100
     * @param color the color description the stream signals
     * @param threads the encoder threads, from 1 to 64
     * @param options the encoder settings, whose codec, losslessness, speed and limits apply
     * @return the encoder, emitting length-prefixed packets
     */
    static VideoEncoder still(int width, int height, int depth, ChromaFormat format, int quality, ColorInfo color,
                              int threads, HeicEncoderOptions options) throws MediaException.LimitExceeded {
        var quantizer = HeicStillEncoder.quantizer(quality);
        if (options.codec() == HeicCodec.AVC) {
            return new H264Encoder(width, height, avc(depth, format, quantizer, color, threads, options)
                    .keyframeInterval(1).bFrames(0).lookahead(0).build());
        }
        return new HevcEncoder(width, height, hevc(depth, format, quantizer, color, threads, options)
                .profile(hevcProfile(depth, format, true)).bFrames(0).build());
    }

    /**
     * Creates the encoder of the frames of an image sequence, timed in microseconds.
     *
     * @param width the canvas width
     * @param height the canvas height
     * @param depth the bit depth, 8, 10 or 12
     * @param format the chroma format
     * @param quality the quality, from 0 to 100
     * @param color the color description the stream signals
     * @param options the encoder settings, whose codec, losslessness, speed, threads, limits and
     * {@linkplain HeicEncoderOptions#interFrames() inter frames} apply; AVC frames predict from earlier frames only
     * (P pictures), so that the samples of every track of a sequence come in the same order
     * @return the encoder, emitting length-prefixed packets
     */
    static VideoEncoder sequence(int width, int height, int depth, ChromaFormat format, int quality, ColorInfo color,
                                 HeicEncoderOptions options) throws MediaException.LimitExceeded {
        var quantizer = HeicStillEncoder.quantizer(quality);
        var threads = HeicStillEncoder.threads(options);
        if (options.codec() == HeicCodec.AVC) {
            // the AVC encoder places its B pictures by the content, so the color and alpha tracks would order
            // their samples differently, while a reader pairs them by sample index: P pictures only
            var builder = avc(depth, format, quantizer, color, threads, options).timeBase(Rational.MICROSECONDS)
                    .keyframeInterval(options.interFrames() ? KEYFRAME_INTERVAL : 1).bFrames(0);
            return new H264Encoder(width, height, builder.build());
        }
        var builder = hevc(depth, format, quantizer, color, threads, options)
                .profile(hevcProfile(depth, format, false)).timeBase(Rational.MICROSECONDS);
        if (options.interFrames()) {
            builder.keyframeInterval(KEYFRAME_INTERVAL);
        } else {
            builder.keyframeInterval(1).bFrames(0);
        }
        return new HevcEncoder(width, height, builder.build());
    }

    /**
     * Returns the HEVC settings shared by images and sequences.
     *
     * @param depth the bit depth
     * @param format the chroma format
     * @param quantizer the constant quantizer
     * @param color the color description
     * @param threads the encoder threads
     * @param options the encoder settings
     * @return the builder
     */
    private static HevcEncoderOptions.Builder hevc(int depth, ChromaFormat format, int quantizer, ColorInfo color,
                                                   int threads, HeicEncoderOptions options) {
        return HevcEncoderOptions.builder().chromaFormat(format).bitDepth(depth)
                .rateControl(HevcRateControl.CONSTANT_QUALITY).quality(quantizer).lossless(options.lossless())
                .speed(options.speed()).color(color).threads(threads).packetFormat(HevcPacketFormat.LENGTH_PREFIXED)
                .limits(options.limits());
    }

    /**
     * Returns the AVC settings shared by images and sequences.
     *
     * @param depth the bit depth
     * @param format the chroma format
     * @param quantizer the constant quantizer
     * @param color the color description
     * @param threads the encoder threads
     * @param options the encoder settings
     * @return the builder
     */
    private static H264EncoderOptions.Builder avc(int depth, ChromaFormat format, int quantizer, ColorInfo color,
                                                  int threads, HeicEncoderOptions options) {
        return H264EncoderOptions.builder().profile(avcProfile(depth, format, options.lossless()))
                .chromaFormat(format).bitDepth(depth).rateControl(H264RateControl.CONSTANT_QUALITY).quality(quantizer)
                .lossless(options.lossless()).speed(H264EncoderSpeed.valueOf(options.speed().name())).color(color)
                .threads(threads).packetFormat(H264PacketFormat.LENGTH_PREFIXED).limits(options.limits());
    }
}
