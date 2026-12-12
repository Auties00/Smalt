package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.CameraPosition;
import com.github.auties00.smalt.capture.CaptureMode;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.track.Rational;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Translates between the video formats of PipeWire camera nodes and this backend's Video4Linux2 pixel
 * formats, and reads the properties that describe a camera node.
 *
 * <p>A camera node, from PipeWire's {@code libcamera} or {@code v4l2} plugin, describes what it captures
 * with {@code EnumFormat} objects ({@link SpaPod#readObject}): a media subtype, raw video with a
 * {@code spa_video_format} or Motion-JPEG, H.264 or HEVC, and sizes and frame rates, each a value or a
 * choice. Every raw format whose memory layout matches a Video4Linux2 format ({@link #pixelFormat}) is
 * converted by the same {@link FrameConverter}; the planes of a buffer that carries them in separate data
 * blocks, as the {@code libcamera} plugin does, are read as the multi-planar variant of that format. A
 * negotiated {@code Format} may name the Y'CbCr matrix and range; what it leaves out defaults as
 * Video4Linux2's {@code V4L2_COLORSPACE_SRGB} does for Y'CbCr (BT.601, limited range), and to the full
 * range of JFIF for Motion-JPEG.
 */
final class PipeWireCameraFormats {
    /**
     * The {@code SPA_FORMAT_VIDEO_colorRange} and {@code SPA_FORMAT_VIDEO_colorMatrix} keys.
     */
    static final int KEY_COLOR_RANGE = 0x2000C, KEY_COLOR_MATRIX = 0x2000D;

    /**
     * The {@code spa_video_color_range} values of full and limited range.
     */
    static final int RANGE_FULL = 1, RANGE_LIMITED = 2;

    /**
     * The {@code spa_video_color_matrix} values of BT.709, BT.601, SMPTE 240M and BT.2020.
     */
    static final int MATRIX_BT709 = 3, MATRIX_BT601 = 4, MATRIX_SMPTE240M = 5, MATRIX_BT2020 = 6;

    /**
     * The most offers a node may describe.
     */
    static final int MAX_OFFERS = 4096;

    /**
     * The {@code V4L2_COLORSPACE_JPEG} colorspace.
     */
    private static final int COLORSPACE_JPEG = 7;

    private PipeWireCameraFormats() {
        throw new AssertionError();
    }

    /**
     * Returns the Video4Linux2 pixel format with the memory layout of a PipeWire video format.
     *
     * @param subtype the media subtype
     * @param format the {@code spa_video_format} of a raw subtype, ignored otherwise
     * @param planes the data blocks of a buffer: {@code 1} for planes that follow each other, more for
     * one block per plane
     * @return the pixel format, or {@code null} when this backend does not read it
     */
    static V4l2PixelFormat pixelFormat(int subtype, int format, int planes) {
        return switch (subtype) {
            case SpaPod.SUBTYPE_MJPG -> V4l2PixelFormat.MJPEG;
            case SpaPod.SUBTYPE_H264 -> V4l2PixelFormat.H264;
            case SpaPod.SUBTYPE_H265 -> V4l2PixelFormat.HEVC;
            case SpaPod.SUBTYPE_RAW -> planes > 1 ? multiPlanar(format) : raw(format);
            default -> null;
        };
    }

    /**
     * Maps a raw {@code spa_video_format} whose planes follow each other in one block.
     *
     * <p>The names of the packed R'G'B' formats give the bytes in memory order in both systems' own
     * way: PipeWire's {@code BGRx} is the bytes B, G, R, x, which Video4Linux2 calls {@code XBGR32}.
     */
    private static V4l2PixelFormat raw(int format) {
        return switch (format) {
            case 2 -> V4l2PixelFormat.YUV420;
            case 3 -> V4l2PixelFormat.YVU420;
            case 4 -> V4l2PixelFormat.YUYV;
            case 5 -> V4l2PixelFormat.UYVY;
            case 7 -> V4l2PixelFormat.RGBX32;
            case 8 -> V4l2PixelFormat.XBGR32;
            case 9 -> V4l2PixelFormat.XRGB32;
            case 10 -> V4l2PixelFormat.BGRX32;
            case 11 -> V4l2PixelFormat.RGBA32;
            case 12 -> V4l2PixelFormat.ABGR32;
            case 13 -> V4l2PixelFormat.ARGB32;
            case 14 -> V4l2PixelFormat.BGRA32;
            case 15 -> V4l2PixelFormat.RGB24;
            case 16 -> V4l2PixelFormat.BGR24;
            case 18 -> V4l2PixelFormat.YUV422P;
            case 19 -> V4l2PixelFormat.YVYU;
            case 23 -> V4l2PixelFormat.NV12;
            case 24 -> V4l2PixelFormat.NV21;
            case 25 -> V4l2PixelFormat.GREY;
            case 26 -> V4l2PixelFormat.Y16_BE;
            case 27 -> V4l2PixelFormat.Y16;
            case 29 -> V4l2PixelFormat.RGB565;
            case 51 -> V4l2PixelFormat.NV16;
            case 52 -> V4l2PixelFormat.NV24;
            case 60 -> V4l2PixelFormat.NV61;
            case 62 -> V4l2PixelFormat.P010;
            case 64 -> V4l2PixelFormat.VYUY;
            default -> null;
        };
    }

    /**
     * Maps a raw {@code spa_video_format} whose planes lie in separate blocks.
     */
    private static V4l2PixelFormat multiPlanar(int format) {
        return switch (format) {
            case 2 -> V4l2PixelFormat.YUV420M;
            case 3 -> V4l2PixelFormat.YVU420M;
            case 18 -> V4l2PixelFormat.YUV422M;
            case 23 -> V4l2PixelFormat.NV12M;
            case 24 -> V4l2PixelFormat.NV21M;
            case 51 -> V4l2PixelFormat.NV16M;
            case 60 -> V4l2PixelFormat.NV61M;
            default -> null;
        };
    }

    /**
     * One way a camera node captures: a pixel format at a size and rate, and the PipeWire format that
     * asks for it.
     *
     * @param offer the pixel format, size and rate
     * @param subtype the media subtype
     * @param format the {@code spa_video_format} of a raw subtype, {@code 0} otherwise
     */
    record Offer(V4l2Formats.Offer offer, int subtype, int format) {
        /**
         * Returns the {@code EnumFormat} that asks the node for exactly this offer.
         *
         * @return the pod, in native byte order
         */
        byte[] enumFormat() {
            var rate = offer.rate();
            return SpaPod.cameraEnumFormat(subtype, List.of(format), offer.width(), offer.height(),
                    (int) rate.numerator(), (int) rate.denominator());
        }
    }

    /**
     * Lists the offers of a node's {@code EnumFormat} parameters.
     *
     * <p>Every combination of a format, a size and a rate of one parameter is an offer. A size or rate
     * given as a range contributes its default and its maximum, the values in between being unlistable;
     * a variable rate ({@code 0/1}) and the formats this backend does not read are left out.
     *
     * @param params the pods of the parameters, in native byte order
     * @return the distinct offers, in the order of the parameters
     * @throws CaptureException.DeviceFailure if a pod is malformed, or the parameters describe more than
     * {@value #MAX_OFFERS} offers
     */
    static List<Offer> offers(List<byte[]> params) throws CaptureException.DeviceFailure {
        var offers = new LinkedHashSet<Offer>();
        var combinations = 0;
        for (var param : params) {
            var properties = SpaPod.readObject(param);
            if (properties == null || !isVideo(properties)) {
                continue;
            }
            var subtype = single(properties.get(SpaPod.KEY_MEDIA_SUBTYPE));
            if (subtype < 0) {
                continue;
            }
            var formats = new ArrayList<Integer>();
            if (subtype == SpaPod.SUBTYPE_RAW) {
                var values = properties.get(SpaPod.KEY_VIDEO_FORMAT);
                if (values == null) {
                    continue;
                }
                for (var value : values.alternatives()) {
                    formats.add(value[0]);
                }
            } else {
                formats.add(0);
            }
            var sizes = properties.get(SpaPod.KEY_VIDEO_SIZE);
            var rates = properties.get(SpaPod.KEY_VIDEO_FRAMERATE);
            if (sizes == null || rates == null || sizes.type() != SpaPod.TYPE_RECTANGLE || rates.type() != SpaPod.TYPE_FRACTION) {
                continue;
            }
            var validSizes = sizes.alternatives().stream()
                    .filter(size -> size[0] >= 2 && size[1] >= 2 && size[0] <= SpaPod.MAX_SIDE && size[1] <= SpaPod.MAX_SIDE)
                    .toList();
            var validRates = rates.alternatives().stream().filter(rate -> rate[0] > 0 && rate[1] > 0).toList();
            for (var format : formats) {
                var pixelFormat = pixelFormat(subtype, format, 1);
                if (pixelFormat == null) {
                    continue;
                }
                for (var size : validSizes) {
                    for (var rate : validRates) {
                        if (++combinations > MAX_OFFERS) {
                            throw new CaptureException.DeviceFailure("read EnumFormat", "a camera node with more than " + MAX_OFFERS + " formats");
                        }
                        offers.add(new Offer(new V4l2Formats.Offer(pixelFormat, size[0], size[1],
                                new Rational(rate[0], rate[1]).reduce()), subtype, subtype == SpaPod.SUBTYPE_RAW ? format : 0));
                    }
                }
            }
        }
        return List.copyOf(offers);
    }

    /**
     * Lists the capture modes of a node's offers.
     *
     * @param offers the formats a node offers, as its {@code EnumFormat} parameters describe them
     * @return one mode per distinct size, rate and pixel format family, ordered as the Video4Linux2
     * cameras' modes
     */
    static List<CaptureMode> modes(List<Offer> offers) {
        return V4l2Formats.modes(offers.stream().map(Offer::offer).toList());
    }

    /**
     * Chooses the offer that captures a mode.
     *
     * <p>Without a mode, the default is the decodable offer that best matches 1280x720 at 30 frames per
     * second, ranked as the Video4Linux2 cameras rank theirs. With a mode, the first offer of the mode's
     * size and rate is chosen, among the formats of the mode's family when it names one, else among the
     * formats a picture session converts.
     *
     * @param offers the node's offers
     * @param mode the requested mode, or {@code null} for the default
     * @param compressed whether the frames are passed on undecoded, so the mode must name a compressed
     * family
     * @return the offer
     * @throws CaptureException.Unsupported if the node cannot capture {@code mode}, or offers no format this
     * backend reads
     */
    static Offer select(List<Offer> offers, CaptureMode mode, boolean compressed) throws CaptureException.Unsupported {
        if (mode == null) {
            return offers.stream()
                    .filter(offer -> offer.offer().format().family().decodable())
                    .min((first, second) -> V4l2Formats.defaultOrder().compare(first.offer(), second.offer()))
                    .orElseThrow(() -> new CaptureException.Unsupported("pipewire camera format",
                            "the camera offers no video format this backend converts"));
        }
        var rate = mode.frameRate().reduce();
        for (var offer : offers) {
            var family = offer.offer().format().family();
            var wanted = mode.format() == null ? family.decodable() && !compressed : family == mode.format();
            if (wanted && offer.offer().width() == mode.width() && offer.offer().height() == mode.height()
                    && offer.offer().rate().equals(rate)) {
                return offer;
            }
        }
        throw new CaptureException.Unsupported("pipewire camera mode", "the camera cannot capture "
                + mode.width() + "x"
                + mode.height() + " at " + rate + " frames per second in "
                + (mode.format() == null ? "a supported pixel format" : mode.format()));
    }

    /**
     * Describes the color of the frames of a negotiated format.
     *
     * @param format the properties of the {@code Format}
     * @param pixelFormat the pixel format the frames are read as
     * @return the color: the matrix and range the format names, the defaults otherwise
     */
    static ColorInfo color(Map<Integer, SpaPod.Values> format, V4l2PixelFormat pixelFormat) {
        var defaults = V4l2Colors.colorInfo(pixelFormat.kind() == V4l2PixelFormat.Kind.JPEG ? COLORSPACE_JPEG : 0, 0, 0, 0);
        var matrix = switch (single(format.get(KEY_COLOR_MATRIX))) {
            case MATRIX_BT709 -> MatrixCoefficients.BT709;
            case MATRIX_BT601 -> MatrixCoefficients.BT601;
            case MATRIX_SMPTE240M -> MatrixCoefficients.SMPTE240M;
            case MATRIX_BT2020 -> MatrixCoefficients.BT2020_NCL;
            default -> defaults.matrix();
        };
        var range = switch (single(format.get(KEY_COLOR_RANGE))) {
            case RANGE_FULL -> ColorRange.FULL;
            case RANGE_LIMITED -> ColorRange.LIMITED;
            default -> defaults.range();
        };
        return new ColorInfo(matrix, range, defaults.primaries(), defaults.transfer());
    }

    /**
     * Returns whether a format object describes video.
     *
     * @param properties the properties of the object
     * @return whether its media type is video
     */
    static boolean isVideo(Map<Integer, SpaPod.Values> properties) {
        return single(properties.get(SpaPod.KEY_MEDIA_TYPE)) == SpaPod.MEDIA_VIDEO;
    }

    /**
     * Returns the fixed value of a one-number property.
     *
     * @param values the property, or {@code null}
     * @return the value, or {@code -1} when the property is missing or empty
     */
    static int single(SpaPod.Values values) {
        var fixed = values == null ? null : values.fixed();
        return fixed == null ? -1 : fixed[0];
    }

    /**
     * Returns whether the properties of a PipeWire node describe a camera.
     *
     * <p>A camera node is a video source ({@code media.class} {@code Video/Source}) in the camera role
     * ({@code media.role} {@code Camera}), which the session manager gives the nodes of the
     * {@code libcamera} and {@code v4l2} plugins and which the camera portal also requires; a screen cast
     * or another application's video stream is no camera.
     *
     * @param properties the node's properties
     * @return whether the node is a camera
     */
    static boolean isCamera(Map<String, String> properties) {
        return "Video/Source".equals(properties.get("media.class")) && "Camera".equals(properties.get("media.role"))
                && properties.containsKey("node.name");
    }

    /**
     * Returns the {@code /dev/videoN} node a camera node captures from through PipeWire's {@code v4l2}
     * plugin, so that a camera Video4Linux2 also lists is listed once.
     *
     * @param properties the node's properties
     * @return the device path, or {@code null} for another plugin
     */
    static String v4l2Path(Map<String, String> properties) {
        var path = properties.get("api.v4l2.path");
        if (path != null && !path.isEmpty()) {
            return path;
        }
        var object = properties.get("object.path");
        return object != null && object.startsWith("v4l2:") ? object.substring("v4l2:".length()) : null;
    }

    /**
     * Returns the label of a camera node.
     *
     * @param properties the node's properties
     * @return {@code node.description}, else {@code node.nick}, else {@code node.name}
     */
    static String name(Map<String, String> properties) {
        for (var key : List.of("node.description", "node.nick", "node.name")) {
            var value = properties.get(key);
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    /**
     * Returns where a camera node sits, from the location {@code libcamera} reports.
     *
     * @param properties the node's properties
     * @return the position of {@code api.libcamera.location} ({@code front}, {@code back} or
     * {@code external}), else {@link CameraPosition#UNKNOWN}
     */
    static CameraPosition position(Map<String, String> properties) {
        var location = properties.get("api.libcamera.location");
        return switch (location == null ? "" : location) {
            case "front" -> CameraPosition.FRONT;
            case "back" -> CameraPosition.BACK;
            case "external" -> CameraPosition.EXTERNAL;
            default -> CameraPosition.UNKNOWN;
        };
    }
}
