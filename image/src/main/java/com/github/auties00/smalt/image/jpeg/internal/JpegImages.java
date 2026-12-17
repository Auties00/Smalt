package com.github.auties00.smalt.image.jpeg.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.image.AuxiliaryImage;
import com.github.auties00.smalt.image.AuxiliaryImageType;
import com.github.auties00.smalt.image.Channel;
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
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.image.color.ColorTransform;
import com.github.auties00.smalt.image.color.Colorant;
import com.github.auties00.smalt.image.color.ProfileColorSpace;
import com.github.auties00.smalt.image.exif.ExifReader;
import com.github.auties00.smalt.image.internal.raster.RasterOutput;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.Region;
import com.github.auties00.smalt.internal.codec.XmpPackets;
import com.github.auties00.smalt.internal.gainmap.AppleGainMaps;
import com.github.auties00.smalt.internal.io.SourceBytes;
import com.github.auties00.smalt.internal.region.ImageRegions;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.XmpPacket;

import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Decodes the image of a JPEG stream held in memory, the core of
 * {@link com.github.auties00.smalt.image.jpeg.JpegDecoder} that its readers of a source and the in-memory path of
 * the image provider share.
 */
public final class JpegImages {
    /**
     * Prevents instantiation.
     */
    private JpegImages() {
        throw new AssertionError();
    }

    /**
     * Decodes the image of a JPEG stream.
     *
     * <p>The caller runs the decode inside a {@link ParallelBands#operation()}.
     *
     * @param data the array holding the stream
     * @param offset the index of the first byte of the stream
     * @param length the number of bytes of the stream
     * @param options the limits, the size hint, the region and the other decoding settings
     * @return the decoded image
     * @throws IllegalArgumentException if the region does not lie inside the image
     * @throws MediaException.Malformed if the stream is invalid or holds no decodable data
     * @throws MediaException.Unsupported if the stream uses an unsupported coding feature
     * @throws MediaException.LimitExceeded if the image exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static DecodedImage decode(byte[] data, int offset, int length, ImageDecoderOptions options)
            throws MediaException, InterruptedException {
        var reader = new JpegReader(data, offset, length, options.limits());
        var frame = reader.readHeaders();
        reader.checkSupported();
        var region = options.region().orElse(null);
        DecodedImage image;
        if (region == null) {
            image = decodeImage(reader, frame, options, null);
        } else {
            image = decodeRegion(reader, frame, options, region);
        }
        return image.withDensity(Optional.ofNullable(reader.density()));
    }

    /**
     * Decodes a region of the image of a stream whose headers are read.
     *
     * <p>A DCT frame decodes the MCUs covering the region grown by {@link ImageRegions#expand}, at the reduction
     * the hint scaled to the image selects, converts them as the whole image is, and crops the region; a lossless
     * image decodes whole and is cropped.
     *
     * @param reader the reader, its headers read and checked
     * @param frame the frame header
     * @param options the decoder options
     * @param region the region, in pixels of the full-size image
     * @return the decoded region, without its pixel density
     * @throws IllegalArgumentException if the region does not lie inside the image
     * @throws MediaException if the content cannot be handled
     * @throws InterruptedException if the thread is interrupted
     */
    private static DecodedImage decodeRegion(JpegReader reader, JpegFrame frame, ImageDecoderOptions options,
                                             Region region)
            throws MediaException, InterruptedException {
        var whole = options.toBuilder().wholeImage().build();
        if (!reader.windowable() || frame.height() == 0) {
            // the size of a frame whose height a DNL segment gives is known once decoded
            return ImageRegions.crop(decodeImage(reader, frame, whole.toBuilder().fullSize().build(), null), region);
        }
        ImageRegions.check(region, frame.width(), frame.height());
        var hint = ImageRegions.scaledHint(whole, region, frame.width(), frame.height());
        var scale = reader.chooseScale(hint.minWidth(), hint.minHeight());
        var width = (frame.width() + (1 << scale) - 1) >> scale;
        var height = (frame.height() + (1 << scale) - 1) >> scale;
        var mapped = ImageRegions.map(region, frame.width(), frame.height(), width, height);
        var rectangle = ImageRegions.expand(mapped, width, height);
        var origin = reader.windowOrigin(scale, rectangle);
        var image = decodeImage(reader, frame, hint, rectangle);
        return ImageRegions.withPicture(image, ImageOps.crop(image.picture(), mapped.x() - origin[0],
                mapped.y() - origin[1], mapped.width(), mapped.height()));
    }

    /**
     * Decodes the image of a stream whose headers are read, or the window of whole MCUs of it that covers a
     * rectangle.
     *
     * @param reader the reader, its headers read and checked
     * @param frame the frame header
     * @param options the decoder options; the region is ignored
     * @param rectangle the rectangle, in pixels of the picture at the reduction the hint selects, or {@code null}
     * for the whole image; only for a stream whose {@link JpegReader#windowable()} holds
     * @return the decoded image, or the window, without its pixel density
     */
    private static DecodedImage decodeImage(JpegReader reader, JpegFrame frame, ImageDecoderOptions options,
                                            Region rectangle)
            throws MediaException, InterruptedException {
        var reversible = LosslessOutput.reversibleRgb(reader);
        var colorSpace = reversible ? JpegColorSpace.RGB : reader.colorSpace();
        if (colorSpace == JpegColorSpace.UNKNOWN) {
            return decodeChannels(reader, options, rectangle);
        }
        Picture wide = null;
        JpegPlanes planes = null;
        if (!reader.lossless()) {
            var scale = reader.chooseScale(options.minWidth(), options.minHeight());
            if (options.highBitDepth() && LosslessOutput.keepsPrecision(reader, colorSpace)) {
                wide = JpegOutput.toWidePicture(reader.decodeWidePlanes(scale, rectangle), colorSpace,
                        options.limits());
            } else {
                planes = reader.decodePlanes(scale, rectangle);
            }
        } else if (reversible) {
            wide = LosslessOutput.decodeReversibleRgb(reader, options.limits());
        } else if (options.highBitDepth() && LosslessOutput.keepsPrecision(reader, colorSpace)) {
            wide = LosslessOutput.decodePicture(reader, colorSpace, options.limits());
        } else if (options.highBitDepth() && options.keepChannels() && !options.convertToSrgb()
                && LosslessOutput.keepsCmykPrecision(reader, colorSpace)) {
            wide = LosslessOutput.decodeCmyk(reader, reader.hasAdobeMarker(), options.limits());
        } else {
            planes = LosslessOutput.decodePlanes(reader, options.limits());
        }
        var exif = reader.exif();
        var orientation = exif == null ? Orientation.NORMAL : ExifReader.orientation(exif);
        var icc = reader.iccProfile();
        var xmp = Optional.ofNullable(reader.xmp(options.limits()));
        if (wide != null) {
            var image = new DecodedImage(wide, ImageFormat.JPEG, orientation, frame.width(), frame.height(),
                    Optional.ofNullable(icc), Optional.ofNullable(exif)).withXmp(xmp);
            if (colorSpace == JpegColorSpace.CMYK) {
                return new DecodedImage(wide, ImageFormat.JPEG, orientation, frame.width(), frame.height(),
                        Optional.ofNullable(icc), Optional.ofNullable(exif), xmp, cmykProfile(image));
            }
            return options.convertToSrgb() ? ImageOps.toSrgb(image) : image;
        }
        var cmyk = colorSpace == JpegColorSpace.CMYK || colorSpace == JpegColorSpace.YCCK;
        if (cmyk && options.convertToSrgb()) {
            var converted = cmykToSrgb(planes, colorSpace, reader.hasAdobeMarker(), icc, options.limits());
            if (converted != null) {
                return new DecodedImage(converted, ImageFormat.JPEG, orientation, frame.width(), frame.height(),
                        Optional.empty(), Optional.ofNullable(exif), xmp, Optional.of(ColorProfile.srgb()));
            }
        }
        if (cmyk && options.keepChannels() && !options.convertToSrgb()) {
            var kept = keptCmyk(planes, colorSpace, reader.hasAdobeMarker(), options.limits());
            var image = new DecodedImage(kept, ImageFormat.JPEG, orientation, frame.width(), frame.height(),
                    Optional.ofNullable(icc), Optional.ofNullable(exif));
            return new DecodedImage(kept, ImageFormat.JPEG, orientation, frame.width(), frame.height(),
                    Optional.ofNullable(icc), Optional.ofNullable(exif), xmp, cmykProfile(image));
        }
        var picture = JpegOutput.toPicture(planes, colorSpace, options.limits());
        if (cmyk) {
            return new DecodedImage(picture, ImageFormat.JPEG, orientation, frame.width(), frame.height(),
                    Optional.ofNullable(icc), Optional.ofNullable(exif), xmp, Optional.empty());
        }
        var image = new DecodedImage(picture, ImageFormat.JPEG, orientation, frame.width(), frame.height(),
                Optional.ofNullable(icc), Optional.ofNullable(exif)).withXmp(xmp);
        return options.convertToSrgb() ? ImageOps.toSrgb(image) : image;
    }

    /**
     * Decodes a frame of two or more than four components to a channel picture.
     *
     * @param reader the reader, its headers read
     * @param options the decoder options
     * @param rectangle the rectangle of the reduced picture whose MCUs decode, or {@code null} for all of them
     * @return the decoded image
     */
    private static DecodedImage decodeChannels(JpegReader reader, ImageDecoderOptions options, Region rectangle)
            throws MediaException, InterruptedException {
        var frame = reader.frame();
        var count = frame.components().size();
        var limits = options.limits();
        var icc = reader.iccProfile();
        ColorProfile profile = null;
        if (icc != null) {
            try {
                profile = ColorProfile.parse(icc);
            } catch (MediaException.Malformed | MediaException.Unsupported exception) {
                // a profile that does not parse leaves the channels without a color meaning
            }
        }
        var layout = channelLayout(count, profile);
        var colors = layout.colorChannels();
        var wide = options.highBitDepth() && frame.precision() > 8;
        Picture picture;
        if (reader.lossless()) {
            picture = wide ? LosslessOutput.decodeChannels(reader, layout, limits)
                    : JpegOutput.toChannels(LosslessOutput.decodePlanes(reader, limits), layout, limits);
        } else {
            var scale = reader.chooseScale(options.minWidth(), options.minHeight());
            picture = wide && frame.precision() == 12
                    ? JpegOutput.toWideChannels(reader.decodeWidePlanes(scale, rectangle), layout, limits)
                    : JpegOutput.toChannels(reader.decodePlanes(scale, rectangle), layout, limits);
        }
        if (layout.colorModel() == ColorModel.CMYK && reader.hasAdobeMarker()) {
            invertInks(picture, count);
        }
        var exif = reader.exif();
        var orientation = exif == null ? Orientation.NORMAL : ExifReader.orientation(exif);
        var xmp = Optional.ofNullable(reader.xmp(limits));
        var declared = profile != null && profile.channels() == colors ? Optional.of(profile)
                : Optional.<ColorProfile>empty();
        var image = new DecodedImage(picture, ImageFormat.JPEG, orientation, frame.width(), frame.height(),
                Optional.ofNullable(icc), Optional.ofNullable(exif), xmp, declared);
        if (options.keepChannels() && !options.convertToSrgb()) {
            return image;
        }
        var model = layout.colorModel();
        if (options.convertToSrgb() || model == ColorModel.INK) {
            try {
                return ImageOps.toSrgb(image);
            } catch (MediaException.Unsupported exception) {
                if (model != ColorModel.INK) {
                    throw exception;
                }
                throw new MediaException.Unsupported.Feature("jpeg ink set",
                        "the embedded ICC profile of the JPEG image of "
                        + count + " inks does not convert to sRGB");
            }
        }
        var packed = picture instanceof Channel16Picture ? ImageOps.toRgba16(picture) : ImageOps.toRgba(picture);
        var describes = model == ColorModel.RGB || model == ColorModel.GRAY ? declared : Optional.<ColorProfile>empty();
        return new DecodedImage(packed, ImageFormat.JPEG, orientation, frame.width(), frame.height(),
                Optional.ofNullable(icc), Optional.ofNullable(exif), xmp, describes);
    }

    /**
     * Returns the names of the inks of a multi-ink profile.
     *
     * @param profile the embedded multi-ink profile
     * @param count the number of inks
     * @return the names of its colorant table, or empty names when it has none of {@code count} colorants or a
     * damaged one
     */
    private static List<String> inkNames(ColorProfile profile, int count) throws MediaException {
        List<Colorant> colorants;
        try {
            colorants = profile.colorants();
        } catch (MediaException.Malformed exception) {
            colorants = List.of();
        }
        if (colorants.size() != count) {
            return Collections.nCopies(count, "");
        }
        return colorants.stream().map(Colorant::name).toList();
    }

    /**
     * Returns the layout of a frame of two or more than four components: as many leading channels
     * as the embedded profile has, of its color model (gray, RGB, CMYK, or inks named by its colorant
     * table for a multi-ink profile of every component), followed by unspecified extra channels; the
     * first component gray when no profile fits.
     *
     * @param count the number of components
     * @param profile the embedded profile, or {@code null}
     * @return the layout
     */
    private static PixelLayout channelLayout(int count, ColorProfile profile) throws MediaException {
        if (profile == null) {
            return JpegOutput.rawLayout(count);
        }
        var colors = profile.channels();
        PixelLayout layout;
        if (colors == count && profile.colorSpace() == ProfileColorSpace.INK) {
            return PixelLayout.ofInks(inkNames(profile, count));
        } else if (colors < count && profile.colorSpace() == ProfileColorSpace.RGB) {
            layout = PixelLayout.RGB;
        } else if (colors < count && profile.colorSpace() == ProfileColorSpace.CMYK) {
            layout = PixelLayout.CMYK;
        } else {
            return JpegOutput.rawLayout(count);
        }
        for (var c = layout.count(); c < count; c++) {
            layout = layout.withChannel(Channel.of(ChannelType.UNSPECIFIED));
        }
        return layout;
    }

    /**
     * Inverts the four leading ink channels of a channel picture, stored inverted as Adobe
     * applications write them.
     *
     * @param picture the 8-bit or 16-bit channel picture
     * @param count the number of channels
     */
    private static void invertInks(Picture picture, int count) {
        switch (picture) {
            case Channel8Picture channels -> {
                var pixels = channels.pixels();
                for (var i = 0; i < pixels.length; i += count) {
                    for (var c = 0; c < 4; c++) {
                        pixels[i + c] = (byte) ~pixels[i + c];
                    }
                }
            }
            case Channel16Picture channels -> {
                var pixels = channels.pixels();
                for (var i = 0; i < pixels.length; i += count) {
                    for (var c = 0; c < 4; c++) {
                        pixels[i + c] = (short) ~pixels[i + c];
                    }
                }
            }
            default -> throw new IllegalStateException("not a channel picture: " + picture);
        }
    }

    /**
     * Returns the CMYK samples of a CMYK or YCCK frame in the picture convention, 0 being no ink.
     *
     * @param planes the decoded planes
     * @param colorSpace {@link JpegColorSpace#CMYK} or {@link JpegColorSpace#YCCK}
     * @param inverted whether the samples are stored inverted (Adobe convention)
     * @param limits the resource bounds checked before every allocation
     * @return the picture of the {@link PixelLayout#CMYK} layout
     * @throws MediaException.Malformed if the coded data is corrupt
     * @throws MediaException.Unsupported.Feature if the image uses a feature that is not supported
     * @throws MediaException.LimitExceeded if the picture exceeds the limits
     * @throws InterruptedException if the call was interrupted
     */
    private static Channel8Picture keptCmyk(JpegPlanes planes, JpegColorSpace colorSpace, boolean inverted,
                                            MediaLimits limits) throws MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded, InterruptedException {
        var samples = JpegOutput.toCmyk(planes, colorSpace, limits);
        if (inverted) {
            for (var i = 0; i < samples.length; i++) {
                samples[i] = (byte) ~samples[i];
            }
        }
        var width = planes.width();
        return Channel8Picture.of(width, planes.height(), width * 4, samples, PixelLayout.CMYK);
    }

    /**
     * Returns the color profile of a decoded CMYK image: its parsed profile when that is a CMYK one.
     *
     * @param image the image, its profile parsed from the embedded bytes
     * @return the CMYK profile, or empty
     */
    private static Optional<ColorProfile> cmykProfile(DecodedImage image) {
        return image.colorProfile().filter(profile -> profile.colorSpace() == ProfileColorSpace.CMYK);
    }

    /**
     * Converts the samples of a CMYK or YCCK frame to sRGB through an embedded CMYK profile.
     *
     * @param planes the decoded planes
     * @param colorSpace {@link JpegColorSpace#CMYK} or {@link JpegColorSpace#YCCK}
     * @param inverted whether the samples are stored inverted (Adobe convention)
     * @param icc the embedded ICC profile, or {@code null}
     * @param limits the resource bounds checked before every allocation
     * @return the opaque sRGB picture, or {@code null} when there is no usable CMYK profile
     * @throws MediaException if the content cannot be handled
     * @throws InterruptedException if the call was interrupted, checked at every row
     */
    private static RgbaPicture cmykToSrgb(JpegPlanes planes, JpegColorSpace colorSpace, boolean inverted, byte[] icc,
                                          MediaLimits limits)
            throws MediaException, InterruptedException {
        if (icc == null) {
            return null;
        }
        ColorTransform transform;
        try {
            var profile = ColorProfile.parse(icc);
            if (profile.colorSpace() != ProfileColorSpace.CMYK) {
                return null;
            }
            transform = ColorTransform.create(profile, ColorProfile.srgb());
        } catch (MediaException.Malformed | MediaException.Unsupported exception) {
            return null;
        }
        var samples = JpegOutput.toCmyk(planes, colorSpace, limits);
        var width = planes.width();
        var height = planes.height();
        var bands = ParallelBands.bands(height, 32L * width * height);
        ParallelBands.<RuntimeException>runInterruptibly(bands, band -> {
            var top = ParallelBands.start(band, bands, height);
            var bottom = ParallelBands.start(band + 1, bands, height);
            for (var row = top; row < bottom; row++) {
                // a row is a unit of work; the transform converts each pixel alone
                ParallelBands.checkStop();
                var start = row * width * 4;
                var end = start + width * 4;
                if (inverted) {
                    for (var i = start; i < end; i++) {
                        samples[i] = (byte) ~samples[i];
                    }
                }
                transform.transform(samples, start, 4, samples, start, 4, width);
                for (var i = start + 3; i < end; i += 4) {
                    samples[i] = (byte) 0xFF;
                }
            }
        });
        return RgbaPicture.of(width, height, width * 4, samples, false);
    }
}
