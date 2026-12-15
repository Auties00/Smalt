package com.github.auties00.smalt.image.jpeg;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.image.AuxiliaryImage;
import com.github.auties00.smalt.image.AuxiliaryImageType;
import com.github.auties00.smalt.image.Channel16Picture;
import com.github.auties00.smalt.image.Channel8Picture;
import com.github.auties00.smalt.image.ChannelType;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorModel;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.ImageInfo;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.PixelLayout;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.color.ProfileColorSpace;
import com.github.auties00.smalt.image.exif.ExifReader;
import com.github.auties00.smalt.image.internal.raster.RasterOutput;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.image.jpeg.internal.JpegContainer;
import com.github.auties00.smalt.image.jpeg.internal.JpegImages;
import com.github.auties00.smalt.image.jpeg.internal.JpegProbe;
import com.github.auties00.smalt.image.jpeg.internal.JpegReader;
import com.github.auties00.smalt.image.jpeg.internal.JpegXt;
import com.github.auties00.smalt.image.jpeg.internal.UltraHdr;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.internal.codec.XmpPackets;
import com.github.auties00.smalt.internal.gainmap.AppleGainMaps;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.io.SourceBytes;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MemoryMediaSource;
import com.github.auties00.smalt.metadata.XmpPacket;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Decodes JPEG images (ITU-T T.81, JFIF, EXIF and Adobe variants).
 *
 * <p>Supported: baseline and extended sequential (SOF0, SOF1) and progressive (SOF2) Huffman
 * coding, and sequential and progressive arithmetic coding (SOF9, SOF10), all at 8-bit and 12-bit
 * precision, any sampling factors from 1 to 4, arbitrary component identifiers and scan order,
 * 16-bit quantization tables, and streams without Huffman tables (which use the tables of T.81
 * Annex K, as Motion-JPEG frames expect); lossless Huffman and arithmetic coding (SOF3, SOF11) at
 * any precision from 2 to 16, any sampling factors from 1 to 4, every predictor and point
 * transform, in one scan or several, each interleaving up to four components or coding one, with
 * tables and restart intervals that may change between scans; frames of 1 to 255 components; and,
 * for every process, restart intervals and frame heights defined by DNL. A lossless restart
 * interval that starts within a row of minimum coded units, which T.81 does not allow, restarts
 * the prediction at its first unit, the rest of that row being the first line of the interval. A
 * lossless JFIF image of 9-bit precision whose three or four components are not subsampled holds
 * RGB samples (and alpha) through the reversible transform ffmpeg's lossless JPEG encoder applies,
 * and decodes to them:
 * {@code G = Y - ((U + V - 512) >> 2)}, {@code B = U - 256 + G}, {@code R = V - 256 + G} for the
 * components {@code Y}, {@code U}, {@code V} of each sample. Corrupt or truncated entropy-coded
 * data does not fail the decode: damaged restart intervals of a DCT frame decode as gray and
 * decoding resumes at the next restart marker, and a lossless frame whose data ends early decodes
 * as if the data went on with zero bits. Only a DCT frame with no decodable data at all is
 * rejected. Motion-JPEG frames are decoded by {@link MjpegDecoder}.
 *
 * <p>Unsupported, and rejected with {@link MediaException.Unsupported}: 16-bit precision of the
 * DCT processes ({@code "jpeg 16-bit precision"}), which T.81 does not define; hierarchical images (T.81
 * annex J, {@code "jpeg hierarchical"}); JPEG-LS images (ITU-T T.87, {@code "jpeg-ls"}); and the reserved JPG
 * extension marker ({@code "jpeg extensions"}). A differential frame without a DHP segment is malformed. A
 * frame of more components than {@link com.github.auties00.smalt.MediaLimits#maxChannels()} is rejected with
 * {@link MediaException.LimitExceeded}.
 *
 * <p>A JPEG XT file decodes through its backward-compatible base layer; its high dynamic range image, which the
 * extension layer its {@code APP11} segments carry rebuilds from the base layer, decodes with
 * {@link #decodeHdr(MediaSource, ImageDecoderOptions)}. The JPEG-HDR coding of ISO/IEC 18477-2 and profile B of
 * ISO/IEC 18477-7 are supported; the boxes of the other JPEG XT profiles and parts (profiles A and C, the integer
 * coding of part 6, the lossless coding of part 8, the alpha channel of part 9) are rejected by {@code decodeHdr}
 * with {@link MediaException.Unsupported} ({@code "jpeg xt profile"}), since neither their specification nor a
 * reference decoder under a permissive license is available to implement and check them.
 *
 * <p>The images a file holds after its primary image, which {@link #decode} ignores, are listed by
 * {@link #auxiliaryImages(MediaSource, MediaLimits)} and decode one by one; the gain map of an Ultra HDR or Adobe
 * gain map file decodes with {@link #decodeGainMap(MediaSource, ImageDecoderOptions)}, for
 * {@link com.github.auties00.smalt.image.gainmap.GainMaps#apply}.
 *
 * <p>Every decoded component plane of a DCT frame is bit-exact with libjpeg-turbo's accurate
 * integer IDCT ({@code djpeg -dct int}; its reduced-size IDCTs at 1/2, 1/4 and 1/8), at 8 and at
 * 12 bits, so converting the output with libjpeg's upsampling and color tables reproduces djpeg's
 * output exactly. At a
 * reduced size every component is reduced by the same factor, so chroma keeps its stored
 * subsampling. A lossless frame decodes to exactly the samples it codes.
 *
 * <p>This class is thread-safe.
 */
public final class JpegDecoder {
    /**
     * The input, named in failure messages.
     */
    private static final String WHAT = "JPEG stream";

    /**
     * Prevents instantiation.
     */
    private JpegDecoder() {
        throw new AssertionError();
    }

    /**
     * Reads the size and orientation of a JPEG image from its headers.
     *
     * <p>Only the header segments are read: the SOF segment for the size and the first
     * {@code APP1 Exif} segment for the orientation. Frames whose coding this decoder does not
     * support are still probed, since their headers are well defined.
     *
     * @param source the input
     * @return the summary; a JPEG has one frame and no alpha
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the input is not a JPEG stream with a valid frame header
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static ImageInfo probe(MediaSource source) throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        try (var _ = ParallelBands.operation()) {
            return JpegProbe.probe(source);
        }
    }

    /**
     * Reads the size and orientation of a JPEG image in memory from its headers, as {@link #probe(MediaSource)}
     * does.
     *
     * @param source the input
     * @return the summary; a JPEG has one frame and no alpha
     * @throws MediaException.Malformed if the input is not a JPEG stream with a valid frame header, or ends before
     * its frame header
     * @throws MediaException.Unsupported if the input is a hierarchical or JPEG-LS image
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static ImageInfo probe(MemoryMediaSource source) throws MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        try (var _ = ParallelBands.operation()) {
            return JpegProbe.probe(Input.of(source));
        }
    }

    /**
     * Decodes a JPEG image at full size under the {@link ImageDecoderOptions#defaults()}.
     *
     * @param source the input
     * @return the decoded image
     * @throws MediaException.Malformed if the stream is invalid or holds no decodable data
     * @throws MediaException.Unsupported if the stream uses a coding feature listed on the class
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     * @see #decode(MediaSource, ImageDecoderOptions)
     */
    public static DecodedImage decode(MediaSource source) throws IOException, MediaException, InterruptedException {
        return decode(source, ImageDecoderOptions.defaults());
    }

    /**
     * Decodes a JPEG image.
     *
     * <p>Gray and YCbCr images decode to a {@link YuvPicture} with {@link ColorInfo#JPEG} in their
     * stored subsampling ({@link ChromaFormat#MONOCHROME}, {@link ChromaFormat#YUV420},
     * {@link ChromaFormat#YUV422}, {@link ChromaFormat#YUV444} or {@link ChromaFormat#YUV440}); layouts
     * that match none of these (4:1:1, unusual factors, chroma components sampled differently) are
     * upsampled to
     * {@link ChromaFormat#YUV444} with libjpeg's triangle filter. Images coded as RGB (an Adobe
     * transform of 0, or component identifiers {@code R}, {@code G}, {@code B}), CMYK and YCCK
     * decode to an opaque {@link RgbaPicture}; CMYK samples follow the inverted Adobe convention.
     * The planes of a {@link YuvPicture} are MCU-padded, so their strides may exceed the width.
     *
     * <p>A 12-bit image and a lossless image decode to the same picture types, with every sample
     * rescaled to 8 bits as {@code round(v * 255 / (2^P - 1))} when its precision {@code P} is not 8;
     * the samples of a 12-bit image are rescaled before any upsampling or color conversion. With
     * {@link ImageDecoderOptions#highBitDepth()} set, such an image of more than 8 bits keeps its
     * precision instead: a gray or YCbCr image decodes to a
     * {@link com.github.auties00.smalt.image.Yuv16Picture Yuv16Picture} of bit depth {@code P} with
     * {@link ColorInfo#JPEG}, holding the samples as decoded (in its stored subsampling, or upsampled
     * to 4:4:4 at 12 bits, for a 12-bit image; with tight strides for a lossless one, in its stored
     * subsampling when that is 4:2:0, 4:2:2 or 4:4:0 and with its components replicated to 4:4:4
     * otherwise), and an RGB image to an opaque
     * {@link com.github.auties00.smalt.image.Rgba16Picture Rgba16Picture}, every sample rescaled as
     * {@code round(v * 65535 / (2^P - 1))}; a CMYK or YCCK image is still reduced to 8 bits, except
     * as the next paragraph describes. A lossless image holding RGB samples through the reversible
     * transform the class description gives decodes to an {@link RgbaPicture}, with alpha when it
     * has a fourth component, whatever the options.
     *
     * <p>With {@link ImageDecoderOptions#keepChannels()} set (and {@link ImageDecoderOptions#convertToSrgb()}
     * not set), a CMYK or YCCK image decodes to a {@link Channel8Picture} of the {@link PixelLayout#CMYK} layout
     * instead, YCCK being converted to CMYK as libjpeg-turbo does. Its samples follow the picture convention, 0
     * being no ink: they are the stored samples inverted when an Adobe {@code APP14} segment is present (the
     * convention of Adobe applications) and the stored samples otherwise. The result carries the embedded
     * profile as its {@link DecodedImage#colorProfile()} when that profile is a CMYK one, so
     * {@link ImageOps#toSrgb(DecodedImage)} converts it as the {@code convertToSrgb} option does. A lossless
     * CMYK image of more than 8 bits decodes, with {@link ImageDecoderOptions#highBitDepth()} also set, to a
     * {@link com.github.auties00.smalt.image.Channel16Picture Channel16Picture} with every sample rescaled as
     * {@code round(v * 65535 / (2^P - 1))}. For an image with an Adobe segment, converting the channel picture
     * with {@link ImageOps#toRgba(Picture)} gives exactly the default output.
     *
     * <p>With {@link ImageDecoderOptions#keepChannels()} set (and {@code convertToSrgb} not set), an image
     * of two or more than four components, to which JPEG gives no color meaning, decodes to a channel
     * picture: a {@link Channel8Picture}, or, with {@link ImageDecoderOptions#highBitDepth()} also set and
     * a precision {@code P} above 8, a {@link Channel16Picture} with every sample rescaled as
     * {@code round(v * 65535 / (2^P - 1))}. It has one channel per component in frame order, at the image
     * size: subsampled components are upsampled as the chroma of a Y'CbCr image is, replicated for a
     * lossless image. The channels take their meaning from the embedded ICC profile: a multi-ink profile
     * of as many channels as the image has makes them inks ({@link ColorModel#INK}) named by its colorant
     * table (unnamed without one); a gray, RGB or CMYK profile of fewer channels names the leading ones
     * (CMYK samples inverted when an Adobe {@code APP14} segment is present) and leaves the others
     * {@link ChannelType#UNSPECIFIED}; with any other profile or none, the first channel is gray and the
     * others unspecified. The result carries
     * the profile as its {@link DecodedImage#colorProfile()} when it describes the leading channels.
     * Without the option, such an image decodes to the picture {@link ImageOps#toRgba(Picture)} makes of
     * that channel picture ({@link ImageOps#toRgba16(Picture)} for a 16-bit one), the extra channels
     * dropped, with the profile only when it is gray or RGB; an image of inks, and any of these images
     * when {@link ImageDecoderOptions#convertToSrgb()} is set, is converted with
     * {@link ImageOps#toSrgb(DecodedImage)}, and an image of inks whose profile does not convert to sRGB
     * is rejected with {@link MediaException.Unsupported} ({@code "jpeg ink set"}).
     *
     * <p>When the options ask for a minimum size, the image is decoded at the smallest of 1/1,
     * 1/2, 1/4 and 1/8 of its stored size that still covers it, with reduced-size inverse DCTs, so
     * the work saved is real; the result reports the full size through
     * {@link DecodedImage#sourceWidth()} and {@link DecodedImage#sourceHeight()}. At 1/8 a
     * progressive image is rebuilt from its DC coefficients alone and its AC scans are not
     * decoded, so such a decode fails as {@link MediaException.Malformed} when the DC scans hold
     * no decodable data, whatever the AC scans hold. A lossless image always decodes at full size.
     *
     * <p>The result carries the orientation of the first {@code APP1 Exif} segment, that segment's
     * TIFF block, the ICC profile reassembled from the {@code APP2 ICC_PROFILE} segments, and the
     * packet of the first {@code APP1} XMP segment, with the properties of the Extended XMP packet
     * it names merged into it when its segments hold the whole extended packet. Its
     * {@link DecodedImage#density()} is the density of the first JFIF {@code APP0} segment or, when that
     * segment is absent, holds a zero density or an unknown unit, or gives only an aspect ratio, the resolution
     * of the EXIF {@code IFD0} when it has a physical unit; failing both, the aspect ratio either declares.
     *
     * <p>A CMYK or YCCK image is returned as RGBA converted without color management, from the
     * samples taken as stored inverted (the convention of Adobe applications):
     * {@code R = round(C * K / 255)}, likewise for G and B, YCCK being converted to CMYK first. Its
     * {@link DecodedImage#colorProfile()} is then empty, since its embedded CMYK profile does not
     * describe those pixels. With {@link ImageDecoderOptions#convertToSrgb()} set, such an image
     * with an embedded CMYK profile is converted to sRGB through that profile instead, its samples
     * taken as stored inverted when an Adobe {@code APP14} segment is present; every other image
     * with a profile is converted by {@link ImageOps#toSrgb(DecodedImage)}.
     *
     * <p>With a {@linkplain ImageDecoderOptions#region() region}, a DCT frame is entropy-decoded from its first
     * MCU row down to the last one the region needs, skipping the restart intervals that hold none of its MCUs,
     * and only the MCUs that cover the region are transformed and converted, at the reduction the hint scaled
     * from the region to the image selects; the limits bound those MCUs rather than the frame, except that a
     * progressive or 12-bit frame, which keeps the coefficients of the whole frame, is bounded as a whole. A
     * lossless image, and a frame whose height a {@code DNL} segment gives, decodes whole and is cropped.
     *
     * @param source the input
     * @param options the limits, the size hint, the region and the other decoding settings
     * @return the decoded image
     * @throws IllegalArgumentException if the region does not lie inside the image
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the stream is invalid or holds no decodable data
     * @throws MediaException.Unsupported if the stream uses a coding feature listed on the class
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static DecodedImage decode(MediaSource source, ImageDecoderOptions options) throws IOException,
            MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        try (var _ = ParallelBands.operation()) {
            var data = SourceBytes.readAll(source, options.limits(), true);
            return JpegImages.decode(data, 0, data.length, options);
        }
    }

    /**
     * Decodes a JPEG image in memory at full size under the {@link ImageDecoderOptions#defaults()}.
     *
     * @param source the input
     * @return the decoded image
     * @throws MediaException.Malformed if the stream is invalid or holds no decodable data
     * @throws MediaException.Unsupported if the stream uses a coding feature listed on the class
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see #decode(MemoryMediaSource, ImageDecoderOptions)
     */
    public static DecodedImage decode(MemoryMediaSource source) throws MediaException, InterruptedException {
        return decode(source, ImageDecoderOptions.defaults());
    }

    /**
     * Decodes a JPEG image in memory, as {@link #decode(MediaSource, ImageDecoderOptions)} does.
     *
     * @param source the input
     * @param options the limits, the size hint, the region and the other decoding settings
     * @return the decoded image
     * @throws IllegalArgumentException if the region does not lie inside the image
     * @throws MediaException.Malformed if the stream is invalid or holds no decodable data
     * @throws MediaException.Unsupported if the stream uses a coding feature listed on the class
     * @throws MediaException.LimitExceeded if the image or the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static DecodedImage decode(MemoryMediaSource source, ImageDecoderOptions options) throws MediaException,
            InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        try (var _ = ParallelBands.operation()) {
            var data = SourceBytes.readAll(source, options.limits());
            return JpegImages.decode(data, 0, data.length, options);
        }
    }

    /**
     * Decodes the gain map of a JPEG file under the {@link ImageDecoderOptions#defaults()}.
     *
     * @param source the input
     * @return the gain map, or empty when the file has none
     * @throws MediaException.Malformed if the file or its gain map image is invalid
     * @throws MediaException.Unsupported if the gain map image uses a coding feature listed on the class
     * @throws MediaException.LimitExceeded if the input or the gain map image exceeds the limits
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     * @see #decodeGainMap(MediaSource, ImageDecoderOptions)
     */
    public static Optional<GainMap> decodeGainMap(MediaSource source) throws IOException, MediaException,
            InterruptedException {
        return decodeGainMap(source, ImageDecoderOptions.defaults());
    }

    /**
     * Decodes the gain map of a JPEG file: of an Ultra HDR file, or of an Adobe gain map JPEG file.
     *
     * <p>The gain map is the first image after the primary one, among those the Multi-Picture Format index of
     * the primary image's {@code APP2 MPF} segment lists, or without an index those the container directory of
     * its XMP packet lists, whose header holds gain map metadata: an ISO 21496-1 {@code APP2} segment
     * ({@code urn:iso:std:iso:ts:21496:-1}) with more than its version fields, or else the {@code hdrgm}
     * properties of its XMP packet. Metadata that does not parse is skipped as if absent. The gain map image is
     * decoded as {@link #decode(MediaSource, ImageDecoderOptions)} decodes it under the limits and the bit depth
     * choice of the options, without color conversion; its embedded RGB ICC profile, if any, is the
     * {@linkplain GainMap#alternateProfile() color space of the alternate rendition}. Without such an image, an
     * Apple gain map (a secondary image whose XMP declares {@code HDRGainMap:HDRGainMapVersion}) is converted to the
     * ISO 21496-1 model as the HEIC decoder converts Apple gain maps, with the headroom of
     * the Apple maker note of the primary image's EXIF block.
     *
     * @param source the input
     * @param options the limits and the bit depth choice of the gain map image; the size hint and the color
     * conversion are ignored
     * @return the gain map, or empty when the file has none
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the file or its gain map image is invalid
     * @throws MediaException.Unsupported if the gain map image uses a coding feature listed on the class
     * @throws MediaException.LimitExceeded if the input or the gain map image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static Optional<GainMap> decodeGainMap(MediaSource source, ImageDecoderOptions options)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        try (var _ = ParallelBands.operation()) {
            return gainMap(SourceBytes.readAll(source, options.limits(), true), options);
        }
    }

    /**
     * Decodes the gain map of a JPEG file in memory under the {@link ImageDecoderOptions#defaults()}.
     *
     * @param source the input
     * @return the gain map, or empty when the file has none
     * @throws MediaException.Malformed if the file or its gain map image is invalid
     * @throws MediaException.Unsupported if the gain map image uses a coding feature listed on the class
     * @throws MediaException.LimitExceeded if the input or the gain map image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see #decodeGainMap(MemoryMediaSource, ImageDecoderOptions)
     */
    public static Optional<GainMap> decodeGainMap(MemoryMediaSource source) throws MediaException,
            InterruptedException {
        return decodeGainMap(source, ImageDecoderOptions.defaults());
    }

    /**
     * Decodes the gain map of a JPEG file in memory, as {@link #decodeGainMap(MediaSource, ImageDecoderOptions)}
     * does.
     *
     * @param source the input
     * @param options the limits and the bit depth choice of the gain map image; the size hint and the color
     * conversion are ignored
     * @return the gain map, or empty when the file has none
     * @throws MediaException.Malformed if the file or its gain map image is invalid
     * @throws MediaException.Unsupported if the gain map image uses a coding feature listed on the class
     * @throws MediaException.LimitExceeded if the input or the gain map image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static Optional<GainMap> decodeGainMap(MemoryMediaSource source, ImageDecoderOptions options)
            throws MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        try (var _ = ParallelBands.operation()) {
            return gainMap(SourceBytes.readAll(source, options.limits()), options);
        }
    }

    /**
     * Decodes the gain map of a JPEG file read whole.
     *
     * @param data the file
     * @param options the decoding settings of the gain map image
     * @return the gain map, or empty when the file has none
     */
    private static Optional<GainMap> gainMap(byte[] data, ImageDecoderOptions options) throws MediaException,
            InterruptedException {
        var secondaries = UltraHdr.secondaries(data, options.limits());
        for (var secondary : secondaries) {
            if (secondary.metadata() == null) {
                continue;
            }
            var image = secondary.image();
            var decoded = JpegImages.decode(data, image.offset(), image.length(), plain(options));
            var profile = decoded.colorProfile().filter(value -> value.colorSpace() == ProfileColorSpace.RGB);
            return Optional.of(new GainMap(secondary.metadata(), decoded.picture(), profile, Optional.empty()));
        }
        for (var secondary : secondaries) {
            if (!secondary.isApple()) {
                continue;
            }
            var image = secondary.image();
            var decoded = JpegImages.decode(data, image.offset(), image.length(), plain(options));
            var reader = new JpegReader(data, 0, data.length, options.limits());
            reader.readHeaders();
            var primaryXmp = reader.xmp(options.limits());
            var packets = new ArrayList<XmpPacket>();
            packets.add(secondary.xmp());
            packets.add(primaryXmp == null ? null : parseXmp(primaryXmp, options.limits()));
            return AppleGainMaps.convert(decoded.picture(), reader.exif(), packets);
        }
        return Optional.empty();
    }

    /**
     * Decodes the high dynamic range image of a JPEG XT file under the {@link ImageDecoderOptions#defaults()}.
     *
     * @param source the input
     * @return the image, or empty when the file has no high dynamic range extension
     * @throws MediaException.Malformed if the file or its extension layer is invalid
     * @throws MediaException.Unsupported if the extension uses a coding feature listed on the class
     * @throws MediaException.LimitExceeded if the input or a layer exceeds the limits
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     * @see #decodeHdr(MediaSource, ImageDecoderOptions)
     */
    public static Optional<DecodedImage> decodeHdr(MediaSource source) throws IOException, MediaException,
            InterruptedException {
        return decodeHdr(source, ImageDecoderOptions.defaults());
    }

    /**
     * Decodes the high dynamic range image of a JPEG XT file: the base layer merged with the extension layer its
     * {@code APP11} segments carry, in linear light.
     *
     * <p>Two codings are read. A JPEG-HDR file (ISO/IEC 18477-2) carries a parameter segment of identifier
     * {@code DD} (format version 2.1) and residual segments holding a JPEG image of the log luminance ratio and the
     * chroma residuals; each pixel is the base pixel, linearized by the {@code bga} table of the header (by default
     * the sRGB transfer function) and mapped by its {@code csb} matrix, plus the chroma residual scaled by its
     * luminance, times the luminance ratio, clamped at zero. A JPEG XT profile B file (ISO/IEC 18477-7) carries
     * JPEG XT boxes in segments of identifier {@code JP}: a file type box compatible with {@code xrxd}, a merging
     * specification box of curves, point transformations, optional matrices to XYZ and the output conversion, and
     * the residual image; each pixel is the linearized base pixel (mapped to XYZ when the file has a base matrix)
     * divided by the residual raised to its gamma and scaled into its range, times the exposure of the output
     * conversion. The segments of one box join in packet sequence order, and a legacy checksum box ({@code LCHK})
     * must match the Fletcher-16 checksum of the base layer's entropy-coded data, or the file is malformed: its base
     * layer was edited without its extension. Both layers decode as libjpeg decodes them to 8-bit samples, so the
     * result matches the reference decoders of the two parts up to the rounding of their floating-point power
     * functions.
     *
     * <p>The image has the size of the base layer and one gray channel or three color channels: RGB in the
     * primaries of the JPEG-HDR {@code cst} matrix (linear BT.709 without one), or linear BT.709 for profile B,
     * whose base and residual matrices map them to CIE XYZ when present, as its
     * {@link DecodedImage#colorProfile()} reports. The samples are floating point: with
     * {@link ImageDecoderOptions#keepChannels()} the result is a
     * {@link com.github.auties00.smalt.image.ChannelFloatPicture}; otherwise packed RGBA of 8 bits, or 16 bits with
     * {@link ImageDecoderOptions#highBitDepth()}, values clamped to 0..1 without a transfer function, and
     * {@link ImageDecoderOptions#convertToSrgb()} converts the floating-point samples to sRGB first. The result
     * carries the orientation of the base layer's first {@code APP1 Exif} segment.
     *
     * @param source the input
     * @param options the limits, the channel and bit depth choices and the color conversion; the size hint and the
     * region are ignored
     * @return the image, or empty when the file has no high dynamic range extension
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the file or its extension layer is invalid
     * @throws MediaException.Unsupported if the file has JPEG XT boxes of another profile or part, or a layer
     * that is not an 8-bit DCT image of gray, Y'CbCr or (but for a JPEG-HDR residual) RGB samples
     * @throws MediaException.LimitExceeded if the input or a layer exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static Optional<DecodedImage> decodeHdr(MediaSource source, ImageDecoderOptions options)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        try (var _ = ParallelBands.operation()) {
            return hdr(SourceBytes.readAll(source, options.limits(), true), options);
        }
    }

    /**
     * Decodes the high dynamic range image of a JPEG XT file in memory under the
     * {@link ImageDecoderOptions#defaults()}.
     *
     * @param source the input
     * @return the image, or empty when the file has no high dynamic range extension
     * @throws MediaException.Malformed if the file or its extension layer is invalid
     * @throws MediaException.Unsupported if the extension uses a coding feature listed on the class
     * @throws MediaException.LimitExceeded if the input or a layer exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see #decodeHdr(MemoryMediaSource, ImageDecoderOptions)
     */
    public static Optional<DecodedImage> decodeHdr(MemoryMediaSource source) throws MediaException,
            InterruptedException {
        return decodeHdr(source, ImageDecoderOptions.defaults());
    }

    /**
     * Decodes the high dynamic range image of a JPEG XT file in memory, as
     * {@link #decodeHdr(MediaSource, ImageDecoderOptions)} does.
     *
     * @param source the input
     * @param options the limits, the channel and bit depth choices and the color conversion; the size hint and the
     * region are ignored
     * @return the image, or empty when the file has no high dynamic range extension
     * @throws MediaException.Malformed if the file or its extension layer is invalid
     * @throws MediaException.Unsupported if the file has JPEG XT boxes of another profile or part, or a layer
     * that is not an 8-bit DCT image of gray, Y'CbCr or (but for a JPEG-HDR residual) RGB samples
     * @throws MediaException.LimitExceeded if the input or a layer exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static Optional<DecodedImage> decodeHdr(MemoryMediaSource source, ImageDecoderOptions options)
            throws MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        try (var _ = ParallelBands.operation()) {
            return hdr(SourceBytes.readAll(source, options.limits()), options);
        }
    }

    /**
     * Decodes the high dynamic range image of a JPEG XT file read whole.
     *
     * @param data the file
     * @param options the decoding settings
     * @return the image, or empty when the file has no high dynamic range extension
     */
    private static Optional<DecodedImage> hdr(byte[] data, ImageDecoderOptions options) throws MediaException,
            InterruptedException {
        var hdr = JpegXt.decode(data, options.limits());
        if (hdr == null) {
            return Optional.empty();
        }
        var reader = new JpegReader(data, 0, data.length, options.limits());
        reader.readHeaders();
        var exif = reader.exif();
        var orientation = exif == null ? Orientation.NORMAL : ExifReader.orientation(exif);
        return Optional.of(RasterOutput.finish(hdr.picture(), ImageFormat.JPEG, orientation, hdr.profile(), null,
                options));
    }

    /**
     * Lists the images a JPEG file holds after its primary image, within the
     * {@linkplain MediaLimits#DEFAULT default limits}.
     *
     * @param source the input
     * @return the images, as {@link #auxiliaryImages(MediaSource, MediaLimits)} describes
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the input is not a JPEG stream
     * @throws MediaException.LimitExceeded if the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static List<AuxiliaryImage> auxiliaryImages(MediaSource source) throws IOException, MediaException,
            InterruptedException {
        return auxiliaryImages(source, MediaLimits.DEFAULT);
    }

    /**
     * Lists the images a JPEG file holds after its primary image: those its Multi-Picture Format index lists
     * (thumbnails, the views of stereo and multi-angle images, disparity images, gain maps), or without an index
     * those its XMP container directory lists (Ultra HDR gain maps, Dynamic Depth images).
     *
     * <p>Each image is listed with the size of its frame header; an index entry whose image does not start
     * with an SOI marker or has no valid frame header is left out. An image whose header holds gain map
     * metadata, or that the container directory names {@code GainMap}, is a
     * {@link AuxiliaryImageType#GAIN_MAP}; one it names {@code Depth} a {@link AuxiliaryImageType#DEPTH}; the
     * others take their role from their Multi-Picture Format type code. The file is read whole.
     *
     * @param source the input
     * @param limits the bounds of the input and of the XMP packets
     * @return the images in file order, indexed from 0; empty for a file of one image
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the input is not a JPEG stream
     * @throws MediaException.LimitExceeded if the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static List<AuxiliaryImage> auxiliaryImages(MediaSource source, MediaLimits limits) throws IOException,
            MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(limits, "limits");
        try (var _ = ParallelBands.operation()) {
            return auxiliaries(SourceBytes.readAll(source, limits, true), limits);
        }
    }

    /**
     * Lists the images a JPEG file in memory holds after its primary image, within the
     * {@linkplain MediaLimits#DEFAULT default limits}.
     *
     * @param source the input
     * @return the images, as {@link #auxiliaryImages(MediaSource, MediaLimits)} describes
     * @throws MediaException.Malformed if the input is not a JPEG stream
     * @throws MediaException.LimitExceeded if the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static List<AuxiliaryImage> auxiliaryImages(MemoryMediaSource source) throws MediaException,
            InterruptedException {
        return auxiliaryImages(source, MediaLimits.DEFAULT);
    }

    /**
     * Lists the images a JPEG file in memory holds after its primary image, as
     * {@link #auxiliaryImages(MediaSource, MediaLimits)} does.
     *
     * @param source the input
     * @param limits the bounds of the input and of the XMP packets
     * @return the images in file order, indexed from 0; empty for a file of one image
     * @throws MediaException.Malformed if the input is not a JPEG stream
     * @throws MediaException.LimitExceeded if the input exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static List<AuxiliaryImage> auxiliaryImages(MemoryMediaSource source, MediaLimits limits)
            throws MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(limits, "limits");
        try (var _ = ParallelBands.operation()) {
            return auxiliaries(SourceBytes.readAll(source, limits), limits);
        }
    }

    /**
     * Lists the images a JPEG file read whole holds after its primary image.
     *
     * @param data the file
     * @param limits the bounds of the XMP packets
     * @return the images in file order
     */
    private static List<AuxiliaryImage> auxiliaries(byte[] data, MediaLimits limits) throws MediaException {
        return List.copyOf(listed(data, limits).stream().map(Listed::description).toList());
    }

    /**
     * Decodes an image a JPEG file holds after its primary image under the
     * {@link ImageDecoderOptions#defaults()}.
     *
     * @param source the input
     * @param index the index of the image in the list of {@link #auxiliaryImages(MediaSource)}
     * @return the decoded image
     * @throws IndexOutOfBoundsException if the file lists no image of that index
     * @throws MediaException.Malformed if the file or the image is invalid
     * @throws MediaException.Unsupported if the image uses a coding feature listed on the class
     * @throws MediaException.LimitExceeded if the input or the image exceeds the limits
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     * @see #decodeAuxiliaryImage(MediaSource, int, ImageDecoderOptions)
     */
    public static DecodedImage decodeAuxiliaryImage(MediaSource source, int index) throws IOException, MediaException,
            InterruptedException {
        return decodeAuxiliaryImage(source, index, ImageDecoderOptions.defaults());
    }

    /**
     * Decodes an image a JPEG file holds after its primary image, as
     * {@link #decode(MediaSource, ImageDecoderOptions)} decodes a JPEG file.
     *
     * @param source the input
     * @param index the index of the image in the list of {@link #auxiliaryImages(MediaSource, MediaLimits)}
     * @param options the limits, the size hint, the bit depth choice and the color conversion; the region is
     * ignored
     * @return the decoded image
     * @throws IndexOutOfBoundsException if the file lists no image of that index
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the file or the image is invalid
     * @throws MediaException.Unsupported if the image uses a coding feature listed on the class
     * @throws MediaException.LimitExceeded if the input or the image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static DecodedImage decodeAuxiliaryImage(MediaSource source, int index, ImageDecoderOptions options)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        try (var _ = ParallelBands.operation()) {
            return auxiliary(SourceBytes.readAll(source, options.limits(), true), index, options);
        }
    }

    /**
     * Decodes an image a JPEG file in memory holds after its primary image under the
     * {@link ImageDecoderOptions#defaults()}.
     *
     * @param source the input
     * @param index the index of the image in the list of {@link #auxiliaryImages(MemoryMediaSource)}
     * @return the decoded image
     * @throws IndexOutOfBoundsException if the file lists no image of that index
     * @throws MediaException.Malformed if the file or the image is invalid
     * @throws MediaException.Unsupported if the image uses a coding feature listed on the class
     * @throws MediaException.LimitExceeded if the input or the image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see #decodeAuxiliaryImage(MemoryMediaSource, int, ImageDecoderOptions)
     */
    public static DecodedImage decodeAuxiliaryImage(MemoryMediaSource source, int index) throws MediaException,
            InterruptedException {
        return decodeAuxiliaryImage(source, index, ImageDecoderOptions.defaults());
    }

    /**
     * Decodes an image a JPEG file in memory holds after its primary image, as
     * {@link #decodeAuxiliaryImage(MediaSource, int, ImageDecoderOptions)} does.
     *
     * @param source the input
     * @param index the index of the image in the list of {@link #auxiliaryImages(MemoryMediaSource, MediaLimits)}
     * @param options the limits, the size hint, the bit depth choice and the color conversion; the region is
     * ignored
     * @return the decoded image
     * @throws IndexOutOfBoundsException if the file lists no image of that index
     * @throws MediaException.Malformed if the file or the image is invalid
     * @throws MediaException.Unsupported if the image uses a coding feature listed on the class
     * @throws MediaException.LimitExceeded if the input or the image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static DecodedImage decodeAuxiliaryImage(MemoryMediaSource source, int index,
                                                    ImageDecoderOptions options) throws MediaException,
            InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        try (var _ = ParallelBands.operation()) {
            return auxiliary(SourceBytes.readAll(source, options.limits()), index, options);
        }
    }

    /**
     * Decodes an image a JPEG file read whole holds after its primary image.
     *
     * @param data the file
     * @param index the index of the image
     * @param options the decoding settings
     * @return the decoded image
     */
    private static DecodedImage auxiliary(byte[] data, int index, ImageDecoderOptions options) throws MediaException,
            InterruptedException {
        var listed = listed(data, options.limits());
        Objects.checkIndex(index, listed.size());
        var image = listed.get(index).image();
        return JpegImages.decode(data, image.offset(), image.length(), options.toBuilder().wholeImage().build());
    }

    /**
     * A listed secondary image.
     *
     * @param image the location of the image in the file
     * @param description its description
     */
    private record Listed(JpegContainer.Image image, AuxiliaryImage description) {
    }

    /**
     * Lists the secondary images of a file that have a valid frame header.
     *
     * @param data the file
     * @param limits the bounds of the XMP packets
     * @return the images
     */
    private static List<Listed> listed(byte[] data, MediaLimits limits) throws MediaException {
        var result = new ArrayList<Listed>();
        for (var secondary : UltraHdr.secondaries(data, limits)) {
            var image = secondary.image();
            ImageInfo info;
            try {
                info = JpegProbe.probe(Input.of(MediaSource.of(data, image.offset(), image.length())));
            } catch (MediaException.Malformed | MediaException.Unsupported exception) {
                continue;
            }
            result.add(new Listed(image, UltraHdr.describe(result.size(), secondary, info.width(), info.height())));
        }
        return result;
    }

    /**
     * {@return a parsed XMP packet, or {@code null} when it does not parse or exceeds the limits}
     */
    private static XmpPacket parseXmp(byte[] xmp, MediaLimits limits) {
        try {
            return XmpPackets.parse(xmp, limits);
        } catch (MediaException exception) {
            return null;
        }
    }

    /**
     * {@return the options of a gain map image: the limits and the bit depth choice of others, without color
     * conversion or size hint}
     */
    private static ImageDecoderOptions plain(ImageDecoderOptions options) {
        return ImageDecoderOptions.builder().limits(options.limits()).highBitDepth(options.highBitDepth()).build();
    }
}
