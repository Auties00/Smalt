package com.github.auties00.smalt.image.jxl;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChannelPicture;
import com.github.auties00.smalt.image.ColorModel;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.image.jxl.internal.encode.CodestreamWriter;
import com.github.auties00.smalt.image.jxl.internal.encode.GainMapWriter;
import com.github.auties00.smalt.image.jxl.internal.encode.HeaderWriter;
import com.github.auties00.smalt.image.jxl.internal.encode.JpegRecompressor;
import com.github.auties00.smalt.image.jxl.internal.encode.JxlBitWriter;
import com.github.auties00.smalt.image.jxl.internal.encode.JxlImageEncoder;
import com.github.auties00.smalt.image.jxl.internal.encode.PhotonNoise;
import com.github.auties00.smalt.image.jxl.internal.encode.PictureSource;
import com.github.auties00.smalt.image.jxl.internal.encode.SplineWriter;
import com.github.auties00.smalt.image.jxl.internal.frame.Splines;
import com.github.auties00.smalt.image.jxl.internal.header.ColorEncoding;
import com.github.auties00.smalt.image.jxl.internal.header.ExtraChannelInfo;
import com.github.auties00.smalt.image.jxl.internal.header.ImageHeader;
import com.github.auties00.smalt.internal.io.SourceBytes;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MemoryMediaSource;
import com.github.auties00.smalt.MediaLimits;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Encodes JPEG XL images (ISO/IEC 18181-1 and -2) and recompresses JPEG files losslessly into JPEG XL.
 *
 * <p>Lossless coding writes a modular frame: palettes, reversible color transforms and a meta-adaptive context
 * tree learned from the image, every sample decoding to its exact value. Lossy coding converts the color to XYB
 * and writes a VarDCT frame at the requested {@linkplain JxlEncoderOptions#distance() distance}; alpha and other
 * extra channels are coded losslessly as modular channels of the same frame.
 *
 * <p>An {@link com.github.auties00.smalt.image.RgbaPicture RgbaPicture} codes alpha only when
 * {@link Picture#hasAlpha()} is set; one whose color samples are all gray, without a color profile or with a gray
 * one, is coded as a gray image. A {@link com.github.auties00.smalt.image.Rgba16Picture Rgba16Picture} or a
 * 16-bit channel picture is coded at 16 bits, an {@code Rgba16Picture} of gray samples with a gray profile as a
 * gray image. A {@link ChannelPicture} keeps its channels: gray, RGB
 * or CMYK (the ink amounts, black as an extra channel) followed by alpha, depth, spot color, selection mask,
 * thermal and other channels, at 8 or 16 bits or as 32-bit floating-point samples; CMYK is always coded
 * losslessly. YUV pictures are converted with {@link com.github.auties00.smalt.image.ops.ImageOps#toRgba(Picture)}
 * first.
 *
 * <p>The colors are sRGB unless the options give a {@linkplain JxlEncoderOptions#colorProfile() profile}: an RGB
 * sRGB profile, and a high-dynamic-range PQ or HLG profile with BT.709, BT.2020 or Display P3 primaries, are
 * written as enumerated color encodings, any other profile is embedded. A file holds a bare codestream unless EXIF
 * or XMP metadata, the options or conformance level 10 (see {@link JxlEncoderOptions#container()}) ask for an ISO
 * base media file format container.
 *
 * <p>The options also select progressive passes, lossy modular frames, lossy alpha, photon noise, patches,
 * splines, a coded bit depth of 1 to 16 and a preview frame; {@link #encodeLayers(int, int, List,
 * JxlEncoderOptions)} writes a layered image and {@link #encode(Picture, GainMap, JxlEncoderOptions,
 * JxlEncoderOptions)} adds a gain map in a {@code jhgm} box.
 *
 * <p>Groups of the image are transformed, quantized and tokenized on the shared threads
 * {@link com.github.auties00.smalt.MediaRuntime MediaRuntime} describes; the file does not depend on the thread
 * count. This class is thread-safe.
 */
public final class JxlEncoder {
    private static final int MAX_SIDE = 1 << 30;

    private JxlEncoder() {
        throw new AssertionError();
    }

    /**
     * Encodes a picture with the {@link JxlEncoderOptions#defaults()}.
     *
     * @param picture the picture to encode
     * @return the JPEG XL file
     * @throws MediaException.Unsupported if the picture holds ink separations, which the encoder cannot convert to the
     * samples it codes
     * @throws MediaException.CapacityExceeded if a side exceeds 2^30 pixels
     * @throws InterruptedException if the thread is interrupted
     * @see #encode(Picture, JxlEncoderOptions)
     */
    public static byte[] encode(Picture picture)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        try {
            return encode(picture, JxlEncoderOptions.defaults());
        } catch (MediaException.Malformed | MediaException.LimitExceeded exception) {
            throw new AssertionError("the default options carry no color profile", exception);
        }
    }

    /**
     * Encodes a picture and writes the file to a sink.
     *
     * <p>The bytes written are those {@link #encode(Picture, JxlEncoderOptions)} returns.
     *
     * @param picture the picture to encode
     * @param options the encoder settings
     * @param sink the output, written from its position and not closed
     * @throws IllegalArgumentException if the color profile does not describe the picture's channels
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the picture holds ink separations, which the encoder cannot convert to the
     * samples it codes, or the color profile of the options cannot take the role of a source profile, such as a device
     * link
     * @throws MediaException.LimitExceeded if a tag of the color profile of the options exceeds the limits it was
     * parsed under
     * @throws MediaException.CapacityExceeded if a side exceeds 2^30 pixels
     * @throws InterruptedException if the thread is interrupted
     */
    public static void encode(Picture picture, JxlEncoderOptions options, MediaSink sink)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(sink, "sink");
        sink.write(encode(picture, options));
    }

    /**
     * Encodes a picture.
     *
     * @param picture the picture to encode
     * @param options the encoder settings
     * @return the JPEG XL file
     * @throws IllegalArgumentException if the color profile does not describe the picture's channels, a CMYK
     * picture has no CMYK profile, the options have splines and the coding is lossless or the splines exceed
     * what the format allows for the image, the options set a bit depth for floating-point samples, or the
     * preview's channels do not match the picture's
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the picture holds ink separations, which the encoder cannot convert to the
     * samples it codes, or the color profile of the options cannot take the role of a source profile, such as a device
     * link
     * @throws MediaException.LimitExceeded if a tag of the color profile of the options exceeds the limits it was
     * parsed under
     * @throws MediaException.CapacityExceeded if a side exceeds 2^30 pixels
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(Picture picture, JxlEncoderOptions options)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(picture, "picture");
        Objects.requireNonNull(options, "options");
        checkSize(picture.width(), picture.height());
        try (var _ = ParallelBands.operation()) {
            var codestream = codestream(picture, options);
            return wrap(codestream, options, null);
        }
    }

    /**
     * Encodes a picture with its gain map, with the {@link JxlEncoderOptions#defaults()} for both images.
     *
     * @param picture the picture, the base rendition
     * @param gainMap the gain map of the picture
     * @return the JPEG XL file
     * @throws IllegalArgumentException as {@link #encode(Picture, GainMap, JxlEncoderOptions, JxlEncoderOptions)}
     * describes
     * @throws MediaException.Unsupported if a picture holds ink separations, which the encoder cannot convert to the
     * samples it codes
     * @throws MediaException.CapacityExceeded if a side exceeds 2^30 pixels
     * @throws InterruptedException if the thread is interrupted
     * @see #encode(Picture, GainMap, JxlEncoderOptions, JxlEncoderOptions)
     */
    public static byte[] encode(Picture picture, GainMap gainMap)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        try {
            return encode(picture, gainMap, JxlEncoderOptions.defaults(), JxlEncoderOptions.defaults());
        } catch (MediaException.Malformed | MediaException.LimitExceeded exception) {
            throw new AssertionError("the default options carry no color profile", exception);
        }
    }

    /**
     * Encodes a picture with its gain map (ISO/IEC 18181-2 {@code jhgm} box, ISO 21496-1 gain map metadata),
     * which readers that ignore gain maps show as the picture alone.
     *
     * <p>The picture is encoded with {@code options} as {@link #encode(Picture, JxlEncoderOptions)} encodes it,
     * in a container; the gain map image is encoded with {@code gainMapOptions} as a bare codestream (their
     * metadata and container settings are ignored) and stored, after the binary metadata and the
     * {@linkplain GainMap#alternateProfile() ICC profile of the alternate rendition} when it has one, in a
     * {@code jhgm} box of version 0, the layout of libjxl's {@code JxlGainMapWriteBundle}.
     * {@link JxlDecoder#decodeGainMap(MediaSource)} reads it back.
     *
     * @param picture the picture, the base rendition
     * @param gainMap the gain map of the picture
     * @param options the settings of the picture
     * @param gainMapOptions the settings of the gain map image
     * @return the JPEG XL file
     * @throws IllegalArgumentException as {@link #encode(Picture, JxlEncoderOptions)} describes for either image,
     * or if the binary metadata exceeds 65535 bytes
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if a picture holds ink separations, which the encoder cannot convert to the
     * samples it codes, or the color profile of the options cannot take the role of a source profile, such as a device
     * link
     * @throws MediaException.LimitExceeded if a tag of the color profile of the options exceeds the limits it was
     * parsed under
     * @throws MediaException.CapacityExceeded if a side exceeds 2^30 pixels
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encode(Picture picture, GainMap gainMap, JxlEncoderOptions options,
                                JxlEncoderOptions gainMapOptions)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(picture, "picture");
        Objects.requireNonNull(gainMap, "gainMap");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(gainMapOptions, "gainMapOptions");
        checkSize(picture.width(), picture.height());
        checkSize(gainMap.image().width(), gainMap.image().height());
        var metadata = gainMap.metadata().toByteArray();
        var icc = gainMap.alternateProfile().map(ColorProfile::toByteArray).orElse(null);
        try (var _ = ParallelBands.operation()) {
            var map = codestream(gainMap.image(), gainMapOptions);
            var bundle = GainMapWriter.write(metadata, icc, map);
            var main = codestream(picture, options);
            return CodestreamWriter.container(main, options.exif().orElse(null), options.xmp().orElse(null),
                    CodestreamWriter.level(main, iccSize(options)), null, null, bundle);
        }
    }

    /**
     * Encodes a layered still image: each layer is a frame of zero duration placed on the canvas and blended with
     * the layers before it, the first layer onto a canvas of zero samples, and decoders show the composite.
     *
     * <p>Every layer is coded with the options as {@link #encode(Picture, JxlEncoderOptions)} codes a picture,
     * cropped to its own size; the layers must have the channels, color model and sample depth of the first one.
     * Splines and a preview are rejected and patches ignored.
     *
     * @param width the canvas width, at least 1
     * @param height the canvas height, at least 1
     * @param layers the layers, bottom first, at least one
     * @param options the encoder settings
     * @return the JPEG XL file
     * @throws IllegalArgumentException if the canvas size is invalid, there is no layer, the layers' channels
     * differ, a layer uses a blend mode that needs alpha in an image without it, or the options have splines or
     * a preview
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if a layer holds ink separations, which the encoder cannot convert to the
     * samples it codes, or the color profile of the options cannot take the role of a source profile, such as a device
     * link
     * @throws MediaException.LimitExceeded if a tag of the color profile of the options exceeds the limits it was
     * parsed under
     * @throws MediaException.CapacityExceeded if a side exceeds 2^30 pixels
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] encodeLayers(int width, int height, List<JxlLayer> layers, JxlEncoderOptions options)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(layers, "layers");
        Objects.requireNonNull(options, "options");
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("invalid canvas size " + width + "x" + height);
        }
        checkSize(width, height);
        if (layers.isEmpty()) {
            throw new IllegalArgumentException("a layered image needs a layer");
        }
        if (!options.splines().isEmpty() || options.preview().isPresent()) {
            throw new IllegalArgumentException("layered images take neither splines nor a preview");
        }
        for (var layer : layers) {
            Objects.requireNonNull(layer, "layer");
            checkSize(layer.picture().width(), layer.picture().height());
        }
        try (var _ = ParallelBands.operation()) {
            var lossless = isLossless(layers.getFirst().picture(), options);
            var sources = new ArrayList<JxlImageEncoder.Source>();
            for (var layer : layers) {
                var source = depth(source(layer.picture(), options, lossless, false), options);
                if (!sources.isEmpty() && !sameChannels(sources.getFirst(), source)) {
                    throw new IllegalArgumentException("a layer's channels, sample depth or color model differ"
                            + " from the first layer's");
                }
                sources.add(source);
            }
            var first = sources.getFirst();
            var alpha = alphaIndex(first);
            var canvas = new JxlImageEncoder.Source(width, height, first.color(), first.depth(), first.extra(),
                    first.extraInfo(), first.colorEncoding(), first.icc(), first.orientation());
            var header = JxlImageEncoder.header(canvas, !lossless, null, toneOf(first.colorEncoding()));
            var out = new JxlBitWriter(4096);
            JxlImageEncoder.writeHeaders(out, first, header);
            for (var i = 0; i < layers.size(); i++) {
                var layer = layers.get(i);
                var mode = layer.blendMode();
                if (mode.usesAlpha() && alpha < 0) {
                    throw new IllegalArgumentException("blend mode " + mode + " needs an alpha channel");
                }
                var source = sources.get(i);
                var frame = new HeaderWriter.Frame();
                frame.isLast = i == layers.size() - 1;
                frame.saveAsReference = frame.isLast ? 0 : 1;
                frame.name = layer.name();
                frame.blendMode = mode.code();
                frame.blendSource = 1;
                frame.blendAlpha = Math.max(alpha, 0);
                frame.haveCrop = layer.x() != 0 || layer.y() != 0 || source.width() != width
                        || source.height() != height;
                frame.x0 = layer.x();
                frame.y0 = layer.y();
                frame.width = source.width();
                frame.height = source.height();
                var coding = coding(options, lossless, source, false);
                JxlImageEncoder.writeFrame(out, coded(source, options, lossless), header, frame, coding);
            }
            return wrap(out.toByteArray(), options, null);
        }
    }

    private static int alphaIndex(JxlImageEncoder.Source s) {
        for (var i = 0; i < s.extraInfo().size(); i++) {
            if (s.extraInfo().get(i).type() == ExtraChannelInfo.TYPE_ALPHA) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Returns whether two sources have the same channels, sample depths and color model.
     *
     * @param a a source
     * @param b another source
     * @return whether frames of both fit one image header
     */
    static boolean sameChannels(JxlImageEncoder.Source a, JxlImageEncoder.Source b) {
        if (a.color().size() != b.color().size() || !a.depth().equals(b.depth())
                || a.extraInfo().size() != b.extraInfo().size()) {
            return false;
        }
        for (var i = 0; i < a.extraInfo().size(); i++) {
            var x = a.extraInfo().get(i);
            var y = b.extraInfo().get(i);
            if (x.type() != y.type() || !x.bitDepth().equals(y.bitDepth())
                    || x.alphaAssociated() != y.alphaAssociated() || !x.name().equals(y.name())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Recompresses a JPEG file losslessly with the {@link JxlEncoderOptions#defaults()}.
     *
     * @param jpeg the JPEG file
     * @return the JPEG XL file
     * @throws MediaException.Malformed if the JPEG file is invalid or truncated
     * @throws MediaException.Unsupported if the JPEG file uses a coding process or a table layout that JPEG XL
     * cannot hold
     * @throws MediaException.LimitExceeded if the file exceeds the default limits
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see #recompressJpeg(MediaSource, JxlEncoderOptions)
     */
    public static byte[] recompressJpeg(MediaSource jpeg) throws IOException, MediaException, InterruptedException {
        return recompressJpeg(jpeg, JxlEncoderOptions.defaults());
    }

    /**
     * Recompresses a JPEG file losslessly: the quantized DCT coefficients are coded as a VarDCT frame and the
     * file's markers, tables and scan layout in a {@code jbrd} box, so that
     * {@link JxlDecoder#reconstructJpeg(MediaSource)} rebuilds the original file byte for byte.
     *
     * <p>The ICC profile, EXIF and XMP segments of the JPEG file are moved to the codestream and to the
     * {@code Exif} and {@code xml } boxes, and decoders show the image as the JPEG decodes. The options supply
     * only the {@linkplain JxlEncoderOptions#effort() effort}; their metadata and color profile are ignored, the
     * file's own being kept.
     *
     * <p>Baseline, extended and progressive Huffman-coded JPEG files of 8-bit samples with one or three
     * components are supported; arithmetic coding, lossless, hierarchical and 12-bit JPEG files, files whose height
     * a DNL marker defines, and files with other component counts or sampling layouts that JPEG XL cannot hold, are
     * not.
     *
     * @param jpeg the JPEG file
     * @param options the encoder settings
     * @return the JPEG XL file
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the JPEG file is invalid or truncated
     * @throws MediaException.Unsupported if the JPEG file uses a coding process or a table layout that JPEG XL
     * cannot hold
     * @throws MediaException.LimitExceeded if the file exceeds the default limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] recompressJpeg(MediaSource jpeg, JxlEncoderOptions options) throws IOException, MediaException,
            InterruptedException {
        return recompressJpeg(jpeg, options, MediaLimits.DEFAULT);
    }

    /**
     * Recompresses a JPEG file losslessly under resource limits; otherwise as
     * {@link #recompressJpeg(MediaSource, JxlEncoderOptions)} does.
     *
     * @param jpeg the JPEG file
     * @param options the encoder settings
     * @param limits the bounds of the file size, the image size and the memory the coefficients take
     * @return the JPEG XL file
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the JPEG file is invalid or truncated
     * @throws MediaException.Unsupported if the JPEG file uses a coding process or a table layout that JPEG XL
     * cannot hold
     * @throws MediaException.LimitExceeded if the file or the image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] recompressJpeg(MediaSource jpeg, JxlEncoderOptions options, MediaLimits limits)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(jpeg, "jpeg");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(limits, "limits");
        try (var _ = ParallelBands.operation()) {
            var data = SourceBytes.readAll(jpeg, limits, false);
            return JpegRecompressor.recompress(data, options.effort(), limits);
        }
    }

    /**
     * Recompresses a JPEG file in memory losslessly with the {@link JxlEncoderOptions#defaults()}.
     *
     * @param jpeg the JPEG file
     * @return the JPEG XL file
     * @throws MediaException.Malformed if the JPEG file is invalid or truncated
     * @throws MediaException.Unsupported if the JPEG file uses a coding process or a table layout that JPEG XL
     * cannot hold
     * @throws MediaException.LimitExceeded if the file exceeds the default limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see #recompressJpeg(MemoryMediaSource, JxlEncoderOptions)
     */
    public static byte[] recompressJpeg(MemoryMediaSource jpeg) throws MediaException, InterruptedException {
        return recompressJpeg(jpeg, JxlEncoderOptions.defaults());
    }

    /**
     * Recompresses a JPEG file in memory losslessly, as {@link #recompressJpeg(MediaSource, JxlEncoderOptions)}
     * does.
     *
     * @param jpeg the JPEG file
     * @param options the encoder settings
     * @return the JPEG XL file
     * @throws MediaException.Malformed if the JPEG file is invalid or truncated
     * @throws MediaException.Unsupported if the JPEG file uses a coding process or a table layout that JPEG XL
     * cannot hold
     * @throws MediaException.LimitExceeded if the file exceeds the default limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] recompressJpeg(MemoryMediaSource jpeg, JxlEncoderOptions options) throws MediaException,
            InterruptedException {
        return recompressJpeg(jpeg, options, MediaLimits.DEFAULT);
    }

    /**
     * Recompresses a JPEG file in memory losslessly under resource limits, as
     * {@link #recompressJpeg(MediaSource, JxlEncoderOptions, MediaLimits)} does.
     *
     * @param jpeg the JPEG file
     * @param options the encoder settings
     * @param limits the bounds of the file size, the image size and the memory the coefficients take
     * @return the JPEG XL file
     * @throws MediaException.Malformed if the JPEG file is invalid or truncated
     * @throws MediaException.Unsupported if the JPEG file uses a coding process or a table layout that JPEG XL
     * cannot hold
     * @throws MediaException.LimitExceeded if the file or the image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] recompressJpeg(MemoryMediaSource jpeg, JxlEncoderOptions options, MediaLimits limits)
            throws MediaException, InterruptedException {
        Objects.requireNonNull(jpeg, "jpeg");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(limits, "limits");
        try (var _ = ParallelBands.operation()) {
            return JpegRecompressor.recompress(SourceBytes.readAll(jpeg, limits), options.effort(), limits);
        }
    }

    private static void checkSize(int width, int height) throws MediaException.CapacityExceeded {
        if (width > MAX_SIDE || height > MAX_SIDE) {
            throw new MediaException.CapacityExceeded("JPEG XL image of " + width + "x" + height
                    + " exceeds 2^30 pixels per side");
        }
    }

    /**
     * Encodes the codestream of a still picture.
     *
     * @param picture the picture to encode
     * @param options the settings
     * @return the codestream
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the picture has no form the encoder codes
     * @throws MediaException.LimitExceeded if the picture exceeds the limits of the encoder
     * @throws MediaException.CapacityExceeded if the output exceeds what the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    static byte[] codestream(Picture picture, JxlEncoderOptions options)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded, InterruptedException {
        var lossless = isLossless(picture, options);
        if (lossless && !options.splines().isEmpty()) {
            throw new IllegalArgumentException("splines need lossy coding");
        }
        var source = depth(source(picture, options, lossless, true), options);
        var header = JxlImageEncoder.header(source, !lossless, null, toneOf(source.colorEncoding()));
        var preview = options.preview().orElse(null);
        if (preview != null) {
            header = new ImageHeader(header.width(), header.height(), header.orientation(), 0, 0, preview.width(),
                    preview.height(), null, header.bitDepth(), header.modular16Bit(), header.extraChannels(),
                    header.xybEncoded(), header.colorEncoding(), header.toneMapping(), header.opsinInverse(),
                    header.upsampling2(), header.upsampling4(), header.upsampling8());
        }
        var out = new JxlBitWriter(4096);
        JxlImageEncoder.writeHeaders(out, source, header);
        if (preview != null) {
            var small = previewSource(preview, options, lossless, source);
            JxlImageEncoder.writeFrame(out, coded(small, options, lossless), header, new HeaderWriter.Frame(),
                    JxlImageEncoder.Coding.plain(lossless, options.distance(), options.effort()));
        }
        JxlImageEncoder.writeFrame(out, coded(source, options, lossless), header, new HeaderWriter.Frame(),
                coding(options, lossless, source, true));
        return out.toByteArray();
    }

    /**
     * Converts a preview picture to the channels and depth of the image.
     */
    private static JxlImageEncoder.Source previewSource(Picture preview, JxlEncoderOptions options, boolean lossless,
                                                        JxlImageEncoder.Source image)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        var source = source(preview, options, lossless, image.color().size() == 1);
        if (!source.depth().floatSample() && !image.depth().floatSample()) {
            source = PictureSource.withBitDepth(source, image.depth().bitsPerSample());
        }
        if (source.extra().isEmpty() && !image.extra().isEmpty()
                && image.extraInfo().stream().allMatch(e -> e.type() == ExtraChannelInfo.TYPE_ALPHA)) {
            var extra = new ArrayList<int[]>();
            for (var info : image.extraInfo()) {
                var plane = new int[source.width() * source.height()];
                var depth = info.bitDepth();
                Arrays.fill(plane, depth.floatSample() ? Float.floatToRawIntBits(1.0f)
                        : (int) ((1L << depth.bitsPerSample()) - 1));
                extra.add(plane);
            }
            source = new JxlImageEncoder.Source(source.width(), source.height(), source.color(), source.depth(),
                    extra, image.extraInfo(), source.colorEncoding(), source.icc(), source.orientation());
        }
        if (!sameChannels(image, source)) {
            throw new IllegalArgumentException("the preview's channels, sample depth or color model differ from the"
                    + " picture's");
        }
        return source;
    }

    /**
     * Rescales a source to the bit depth of the options, when they set one.
     *
     * @param source the picture to encode
     * @param options the settings
     * @return the source at the coded depth
     * @throws IllegalArgumentException if the options set a depth for floating-point samples
     * @throws InterruptedException if the thread is interrupted
     */
    static JxlImageEncoder.Source depth(JxlImageEncoder.Source source, JxlEncoderOptions options)
            throws InterruptedException {
        return options.bitDepth() == 0 ? source : PictureSource.withBitDepth(source, options.bitDepth());
    }

    /**
     * Returns how a frame of the options codes a source.
     *
     * @param options the settings
     * @param lossless whether the color channels are coded losslessly
     * @param source the source of the frame, for the size the noise and the splines depend on
     * @param still whether the frame is a still image, which alone takes patches and splines
     * @return the coding
     * @throws IllegalArgumentException if the splines exceed what the format allows for the frame
     */
    static JxlImageEncoder.Coding coding(JxlEncoderOptions options, boolean lossless, JxlImageEncoder.Source source,
                                         boolean still) {
        int[] noise = null;
        if (!lossless && options.photonNoiseIso() > 0) {
            noise = PhotonNoise.lut(source.width(), source.height(), options.photonNoiseIso());
        }
        var splines = new ArrayList<SplineWriter.Spec>();
        if (still && !lossless) {
            for (var spline : options.splines()) {
                var points = new long[spline.points().size() * 2];
                for (var i = 0; i < spline.points().size(); i++) {
                    points[2 * i] = spline.points().get(i).x();
                    points[2 * i + 1] = spline.points().get(i).y();
                }
                splines.add(new SplineWriter.Spec(points, spline.color(), spline.sigma()));
            }
            checkSplines(splines, source.width(), source.height());
        }
        return new JxlImageEncoder.Coding(lossless, options.distance(), options.effort(), options.progressive(),
                options.modular(), options.alphaDistance(), noise, splines, still && options.patches());
    }

    /**
     * Checks splines against the limits decoders enforce (ISO/IEC 18181-2 level 10).
     */
    private static void checkSplines(List<SplineWriter.Spec> splines, int width, int height) {
        if (splines.isEmpty()) {
            return;
        }
        var pixels = (long) width * height;
        if (splines.size() >= Math.min(1L << 24, pixels / 4)) {
            throw new IllegalArgumentException(splines.size() + " splines are too many for a " + width + "x"
                    + height + " image");
        }
        long points = 0;
        for (var spline : splines) {
            points += spline.points().length / 2 - 1;
        }
        if (points > Math.min(1L << 20, pixels / 2)) {
            throw new IllegalArgumentException(points + " spline control points are too many for a " + width + "x"
                    + height + " image");
        }
        Splines quantized = SplineWriter.quantize(splines, 0.0f, 1.0f);
        if (quantized.estimateArea(0.0f, 1.0f) > Math.min(1L << 42, 1024 * pixels + (1L << 32))) {
            throw new IllegalArgumentException("the splines cover too large an area for a " + width + "x" + height
                    + " image");
        }
    }

    /**
     * Returns whether a picture is coded losslessly: when the options say so, and always for CMYK.
     *
     * @param picture the picture to encode
     * @param options the settings
     * @return whether the color channels are coded losslessly
     */
    static boolean isLossless(Picture picture, JxlEncoderOptions options) {
        return options.isLossless()
                || picture instanceof ChannelPicture c && c.layout().colorModel() == ColorModel.CMYK;
    }

    /**
     * Converts a picture to the source the image header describes: its samples in the color space of the options,
     * which a high-dynamic-range profile JPEG XL enumerates describes as an enumerated encoding.
     *
     * @param picture the picture to encode
     * @param options the settings
     * @param lossless whether the color channels are coded losslessly
     * @param allowGray whether an RGBA picture of gray samples may be coded as gray
     * @return the source
     */
    static JxlImageEncoder.Source source(Picture picture, JxlEncoderOptions options, boolean lossless,
                                         boolean allowGray) throws MediaException.Unsupported,
            MediaException.CapacityExceeded, InterruptedException {
        var profile = options.colorProfile().orElse(null);
        var hdr = profile != null ? hdrEncoding(profile) : null;
        var source = PictureSource.of(picture, hdr != null ? null : profile, options.orientation().exifCode(),
                lossless, allowGray);
        return hdr != null ? withEncoding(source, hdr) : source;
    }

    /**
     * Returns the samples a frame codes from a source: the source itself, or for lossy coding of an embedded
     * profile its colors converted to linear BT.2020, which the XYB conversion starts from.
     *
     * @param source the source the image header describes
     * @param options the settings
     * @param lossless whether the color channels are coded losslessly
     * @return the samples to code
     * @throws MediaException.Malformed if the color profile of the options is damaged
     * @throws MediaException.Unsupported if the picture has no form the encoder codes
     * @throws MediaException.LimitExceeded if the picture exceeds the limits of the encoder
     * @throws InterruptedException if the thread is interrupted
     */
    static JxlImageEncoder.Source coded(JxlImageEncoder.Source source, JxlEncoderOptions options, boolean lossless)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                    InterruptedException {
        if (lossless || source.icc() == null) {
            return source;
        }
        return PictureSource.linearized(source, options.colorProfile().orElseThrow());
    }

    /**
     * Wraps a codestream in a container when the options, the metadata or its conformance level need one.
     *
     * @param codestream the bare codestream
     * @param options the settings
     * @param jbrd the JPEG reconstruction box, or {@code null}
     * @return the file
     */
    static byte[] wrap(byte[] codestream, JxlEncoderOptions options, byte[] jbrd) {
        var exif = options.exif().orElse(null);
        var xmp = options.xmp().orElse(null);
        var level = CodestreamWriter.level(codestream, iccSize(options));
        if (exif == null && xmp == null && jbrd == null && level == 5 && !options.container()) {
            return codestream;
        }
        return CodestreamWriter.container(codestream, exif, xmp, level, null, jbrd);
    }

    private static int iccSize(JxlEncoderOptions options) {
        return options.colorProfile().filter(p -> hdrEncoding(p) == null).map(p -> p.toByteArray().length)
                .orElse(0);
    }

    static ImageHeader.ToneMapping toneOf(ColorEncoding encoding) {
        if (encoding.wantIcc()) {
            return ImageHeader.ToneMapping.DEFAULT;
        }
        return switch (encoding.transfer()) {
            case ColorEncoding.TF_PQ -> new ImageHeader.ToneMapping(10000, 0, false, 0);
            case ColorEncoding.TF_HLG -> new ImageHeader.ToneMapping(1000, 0, false, 0);
            default -> ImageHeader.ToneMapping.DEFAULT;
        };
    }

    /**
     * Returns the enumerated encoding of a high-dynamic-range profile, or {@code null} when the profile is not
     * one or JPEG XL cannot enumerate it.
     *
     * @param profile the color profile to describe
     * @return the encoding, or {@code null}
     */
    static ColorEncoding hdrEncoding(ColorProfile profile) {
        var info = profile.colorInfo().orElse(null);
        if (info == null) {
            return null;
        }
        var transfer = switch (info.transfer()) {
            case PQ -> ColorEncoding.TF_PQ;
            case HLG -> ColorEncoding.TF_HLG;
            default -> -1;
        };
        var primaries = info.primaries() == ColorPrimaries.BT2020 ? ColorEncoding.PRIMARIES_BT2100
                : info.primaries() == ColorPrimaries.SMPTE432 ? ColorEncoding.PRIMARIES_P3
                : info.primaries() == ColorPrimaries.BT709 || info.primaries() == ColorPrimaries.UNSPECIFIED
                ? ColorEncoding.PRIMARIES_SRGB : -1;
        if (transfer < 0 || primaries < 0 || info.transfer() == TransferCharacteristics.UNSPECIFIED) {
            return null;
        }
        return new ColorEncoding(false, ColorEncoding.RGB, ColorEncoding.WHITE_D65, null, primaries, null, transfer,
                0, 0);
    }

    private static JxlImageEncoder.Source withEncoding(JxlImageEncoder.Source s, ColorEncoding encoding) {
        var color = s.color();
        if (color.size() == 1) {
            color = java.util.List.of(color.getFirst(), color.getFirst().clone(), color.getFirst().clone());
        }
        return new JxlImageEncoder.Source(s.width(), s.height(), color, s.depth(), s.extra(), s.extraInfo(),
                encoding, null, s.orientation());
    }
}
