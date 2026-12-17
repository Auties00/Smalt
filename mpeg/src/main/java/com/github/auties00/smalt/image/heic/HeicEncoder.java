package com.github.auties00.smalt.image.heic;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationWriter;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.image.heic.internal.HeicAnimationWriter;
import com.github.auties00.smalt.image.heic.internal.HeicStillEncoder;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.MediaSink;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

/**
 * Encodes HEIC images (ISO/IEC 23008-12 with HEVC images, MIAF ISO/IEC 23000-22), or HEIF images coded with AVC
 * (Annex E): still pictures as image items, and animations as image sequences.
 *
 * <p>A still picture is coded as one picture at a constant quality, with
 * {@link com.github.auties00.smalt.video.hevc.encoder.HevcEncoder HevcEncoder} in the HEVC profile of its depth and
 * chroma format (Main Still Picture for 8-bit 4:2:0, Main 10 Still Picture for 10-bit 4:2:0, the format range
 * extensions profiles otherwise, as {@link HeicEncoderOptions#bitDepth()} lists), or with
 * {@link com.github.auties00.smalt.video.h264.encoder.H264Encoder H264Encoder} when the options'
 * {@linkplain HeicEncoderOptions#codec() codec} is AVC.
 * The file holds the color item and, for a picture with transparency, an alpha auxiliary item; its properties
 * describe the size, bit depth, color (an {@code nclx} description and an optional ICC profile), the display
 * orientation ({@code irot} and {@code imir}) and, for high dynamic range content, the content light level and
 * mastering display. Pictures over the size of HEVC level 5.1, or any picture when the options ask for it, are
 * split into an image grid of separately coded images. Exif and XMP metadata become items that describe the
 * primary item. The file's brands are {@code heic} (or {@code heix} for 10 and 12 bits and chroma formats other
 * than 4:2:0, and {@code avci} for AVC), {@code mif1} and {@code miaf}.
 *
 * <p>Lossy images are 4:2:0 unless the options set a {@linkplain HeicEncoderOptions#chromaFormat() chroma format}
 * (monochrome, 4:2:0, 4:2:2 or 4:4:4): RGB pictures are converted with the options' color description, and planar
 * pictures keep their own description, their chroma resampled and their depth rescaled to 8, 10 or 12 bits.
 * {@linkplain HeicEncoderOptions#lossless() Lossless} images reproduce their samples exactly: RGB pictures are
 * coded as 4:4:4 with the identity matrix and planar pictures in their own chroma format. A picture of odd width or
 * height whose chroma format halves that dimension is coded one sample larger and cropped back by a clean aperture
 * property.
 *
 * <p>The options also add thumbnails ({@link HeicEncoderOptions#thumbnailSizes()}). Auxiliary images such as depth
 * maps go with a picture through {@link #encode(Picture, List, HeicEncoderOptions)}, and a gain map (ISO 21496-1)
 * through {@link #encode(Picture, GainMap, HeicEncoderOptions, HeicEncoderOptions)}, as a tone map derived image
 * item in an alternatives entity group with the picture.
 *
 * <p>Encoding runs on the module's shared helper threads, the calling thread taking part, unless the options ask
 * for one thread; the file does not depend on the threading.
 */
public final class HeicEncoder {
    /**
     * Prevents instantiation.
     */
    private HeicEncoder() {
        throw new AssertionError();
    }

    /**
     * Encodes a picture as a HEIC file with the {@link HeicEncoderOptions#defaults()}.
     *
     * @param picture the image to encode
     * @return the HEIC file
     * @throws MediaException.Unsupported if the picture's color description cannot be coded
     * @throws MediaException.LimitExceeded if the picture exceeds the default limits
     * @throws MediaException.CapacityExceeded if the picture needs a grid of more than 256 images per side or more
     * images than the file's 65535 items hold, or the file would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     * @see #encode(Picture, HeicEncoderOptions)
     */
    public static byte[] encode(Picture picture)
            throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                    InterruptedException {
        try {
            return encode(picture, HeicEncoderOptions.defaults());
        } catch (MediaException.Malformed exception) {
            throw new AssertionError("the default options carry no color profile", exception);
        }
    }

    /**
     * Encodes a picture as a HEIC file.
     *
     * <p>An {@link com.github.auties00.smalt.image.RgbaPicture RgbaPicture} or
     * {@link com.github.auties00.smalt.image.Rgba16Picture Rgba16Picture} contributes an alpha item only when it
     * reports alpha and is not fully opaque; so does a planar picture with an alpha plane.
     *
     * @param picture the image to encode
     * @param options the encoder settings
     * @return the HEIC file
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the picture's color description cannot be coded: a YCgCo-R matrix, or
     * the identity matrix without lossless 4:4:4 coding
     * @throws MediaException.LimitExceeded if the picture exceeds the options' limits
     * @throws MediaException.CapacityExceeded if the picture needs a grid of more than 256 images per side or more
     * images than the file's 65535 items hold, or the file would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(Picture picture, HeicEncoderOptions options)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(picture, "picture");
        Objects.requireNonNull(options, "options");
        try (var _ = ParallelBands.operation()) {
            LimitChecks.checkPictureLimits(options.limits(), picture.width(), picture.height());
            return HeicStillEncoder.encode(picture, options);
        }
    }

    /**
     * Encodes a picture as a HEIC file and writes it to a sink, from its position.
     *
     * <p>The bytes written are those {@link #encode(Picture, HeicEncoderOptions)} returns.
     *
     * @param picture the image to encode
     * @param options the encoder settings
     * @param sink the output; not closed
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the picture's color description cannot be coded
     * @throws MediaException.LimitExceeded if the picture exceeds the options' limits
     * @throws MediaException.CapacityExceeded if the picture needs a grid of more than 256 images per side or more
     * images than the file's 65535 items hold, or the file would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static void encode(Picture picture, HeicEncoderOptions options, MediaSink sink)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(sink, "sink");
        sink.write(encode(picture, options));
    }

    /**
     * Encodes a picture with auxiliary images, such as a depth map, as a HEIC file.
     *
     * <p>The picture is encoded as {@link #encode(Picture, HeicEncoderOptions)} encodes it; each auxiliary image
     * becomes an image item of its {@linkplain HeicAuxiliaryPicture#type() type}, referencing the picture's color
     * item, as {@link HeicAuxiliaryPicture} describes.
     *
     * @param picture the image to encode
     * @param auxiliaryImages the auxiliary images, in item order
     * @param options the encoder settings, of the auxiliary images too
     * @return the HEIC file
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if a picture's color description cannot be coded
     * @throws MediaException.LimitExceeded if a picture exceeds the options' limits
     * @throws MediaException.CapacityExceeded if a picture needs a grid of more than 256 images per side, the file
     * would hold more than 65535 items, or the file would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(Picture picture, List<HeicAuxiliaryPicture> auxiliaryImages,
                                HeicEncoderOptions options)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(picture, "picture");
        Objects.requireNonNull(auxiliaryImages, "auxiliaryImages");
        Objects.requireNonNull(options, "options");
        var auxiliary = List.copyOf(auxiliaryImages);
        try (var _ = ParallelBands.operation()) {
            LimitChecks.checkPictureLimits(options.limits(), picture.width(), picture.height());
            for (var entry : auxiliary) {
                LimitChecks.checkPictureLimits(options.limits(), entry.picture().width(), entry.picture().height());
            }
            return HeicStillEncoder.encode(picture, options, auxiliary, null, null);
        }
    }

    /**
     * Encodes a picture with its gain map as a HEIC file, with the {@link HeicEncoderOptions#defaults()} for both
     * images.
     *
     * @param picture the picture, the base rendition
     * @param gainMap the gain map of the picture
     * @return the HEIC file
     * @throws IllegalArgumentException if a metadata value is too large for a 32-bit fraction
     * @throws MediaException.Unsupported if the picture's color description cannot be coded
     * @throws MediaException.LimitExceeded if a picture exceeds the default limits
     * @throws MediaException.CapacityExceeded if the picture needs a grid of more than 256 images per side or more
     * images than the file's 65535 items hold, or the file would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     * @see #encode(Picture, GainMap, HeicEncoderOptions, HeicEncoderOptions)
     */
    public static byte[] encode(Picture picture, GainMap gainMap)
            throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                    InterruptedException {
        try {
            return encode(picture, gainMap, HeicEncoderOptions.defaults(), HeicEncoderOptions.defaults());
        } catch (MediaException.Malformed exception) {
            throw new AssertionError("the default options carry no color profile", exception);
        }
    }

    /**
     * Encodes a picture with its gain map as a HEIC file (ISO/IEC 23008-12 tone map derived image item, with
     * ISO 21496-1 metadata), which readers without gain map support show as the picture alone.
     *
     * <p>The picture is encoded as {@link #encode(Picture, HeicEncoderOptions)} encodes it, and stays the primary
     * item. The gain map image is encoded with {@code gainMapOptions}, in the codec of {@code options}, as a hidden
     * item: monochrome when it is a gray picture, 4:4:4 with the identity matrix otherwise, full range, whatever the
     * chroma format and color of {@code gainMapOptions}, with the orientation of the picture. A tone map item
     * ({@code tmap}) whose payload is a version byte, 0, followed by the binary metadata
     * ({@link com.github.auties00.smalt.image.gainmap.GainMapMetadata#toByteArray()}) derives the alternate
     * rendition from the color item and the gain map item, in that order; it carries the size of the picture, the
     * {@linkplain GainMap#alternateProfile() alternate color} (an {@code nclx} property for a profile with a CICP
     * description, an ICC one otherwise) and the alternate light level, but no orientation, which its two inputs
     * carry, and an alternatives entity group ({@code altr}) prefers it to the color item. The file gains the
     * {@code tmap} brand. {@link HeicDecoder#decodeGainMap(com.github.auties00.smalt.io.MediaSource)} reads the gain
     * map back.
     *
     * @param picture the picture, the base rendition
     * @param gainMap the gain map of the picture
     * @param options the encoder settings of the picture, including its metadata
     * @param gainMapOptions the encoder settings of the gain map image: quality, speed, bit depth, losslessness,
     * grid and threads
     * @return the HEIC file
     * @throws IllegalArgumentException if a metadata value is too large for a 32-bit fraction
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the picture's color description cannot be coded
     * @throws MediaException.LimitExceeded if a picture exceeds the limits of its options
     * @throws MediaException.CapacityExceeded if a picture needs a grid of more than 256 images per side, or the file
     * would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(Picture picture, GainMap gainMap, HeicEncoderOptions options,
                                HeicEncoderOptions gainMapOptions)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(picture, "picture");
        Objects.requireNonNull(gainMap, "gainMap");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(gainMapOptions, "gainMapOptions");
        try (var _ = ParallelBands.operation()) {
            LimitChecks.checkPictureLimits(options.limits(), picture.width(), picture.height());
            LimitChecks.checkPictureLimits(gainMapOptions.limits(), gainMap.image().width(), gainMap.image().height());
            return HeicStillEncoder.encode(picture, options, List.of(), gainMap, gainMapOptions);
        }
    }

    /**
     * Encodes a picture with its gain map as a HEIC file and writes it to a sink, from its position.
     *
     * <p>The bytes written are those {@link #encode(Picture, GainMap, HeicEncoderOptions, HeicEncoderOptions)}
     * returns.
     *
     * @param picture the picture, the base rendition
     * @param gainMap the gain map of the picture
     * @param options the encoder settings of the picture
     * @param gainMapOptions the encoder settings of the gain map image
     * @param sink the output; not closed
     * @throws IllegalArgumentException if a metadata value is too large for a 32-bit fraction
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the picture's color description cannot be coded
     * @throws MediaException.LimitExceeded if a picture exceeds the limits of its options
     * @throws MediaException.CapacityExceeded if the picture needs a grid of more than 256 images per side or more
     * images than the file's 65535 items hold, or the file would exceed 2 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public static void encode(Picture picture, GainMap gainMap, HeicEncoderOptions options,
                              HeicEncoderOptions gainMapOptions, MediaSink sink)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(sink, "sink");
        sink.write(encode(picture, gainMap, options, gainMapOptions));
    }

    /**
     * Creates a writer that encodes an animation as a HEIC image sequence ({@code msf1}) into a sink.
     *
     * <p>The color frames form a track of the options' codec, in the sequence profile of the depth and chroma format
     * (for HEVC 4:2:0, Main at 8 bits, Main 10 or Main 12); transparent animations carry an alpha track that refers
     * to it. Whether the frames after the first predict from other frames follows
     * {@link HeicEncoderOptions#interFrames()}. The file also holds the first frame as its primary image, for
     * readers that only show still images, and the Exif and XMP metadata of the options become items that describe
     * it. The major brand is that of a still image ({@code heic}, {@code heix} or {@code avci}), and the compatible
     * brands add {@code msf1}, {@code hevc} ({@code hevx}, or {@code avcs} for AVC) and {@code iso8} for the
     * sequence.
     *
     * @param width the canvas width, positive
     * @param height the canvas height, positive
     * @param options the encoder settings, including the loop count
     * @param sink the output, written from its position when the writer finishes; not closed
     * @return the writer, which the caller finishes and closes
     * @throws IllegalArgumentException if a dimension is not positive or exceeds the HEVC or AVC picture size
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.LimitExceeded if the canvas exceeds the options' limits; the writer's {@code finish}
     * throws {@link MediaException.CapacityExceeded} when the file would exceed 2 GiB
     */
    public static AnimationWriter openAnimationWriter(int width, int height, HeicEncoderOptions options,
                                                      MediaSink sink)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(sink, "sink");
        if (width < 1 || height < 1) {
            throw new IllegalArgumentException("invalid canvas size " + width + "x" + height);
        }
        LimitChecks.checkPictureLimits(options.limits(), width, height);
        return new HeicAnimationWriter(width, height, options, sink);
    }
}
