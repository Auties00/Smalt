package com.github.auties00.smalt.image.png;

import com.github.auties00.smalt.io.MediaSource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Holds the ancillary chunks of a PNG datastream that describe the image without changing how its
 * pixels decode: {@code bKGD}, {@code sBIT}, {@code tIME}, {@code sPLT} and {@code hIST} (PNG 3rd
 * edition, 11.3), and {@code oFFs}, {@code pCAL}, {@code sCAL} and {@code sTER} (Extensions to the
 * PNG 1.2 Specification, version 1.6.0, section 4).
 *
 * <p>{@link PngDecoder#readAncillaryChunks(MediaSource)} reads them. Every value is kept as the
 * datastream stores it: a background or a significant-bit count is in the image's sample depth, a
 * floating-point value of {@code pCAL} or {@code sCAL} is the text the chunk holds, with a parsed
 * form beside it. A chunk is kept only when it is valid and where the specifications place it, and
 * only the first of each kind is kept ({@code sPLT} excepted, which may repeat under distinct
 * names):
 * <ul>
 *   <li>{@code sBIT} before {@code PLTE}, of the length its color type gives, every count from 1 to
 *       the sample depth (8 for indexed color);</li>
 *   <li>{@code bKGD} after {@code PLTE}, of the length its color type gives, a gray level or color
 *       within the sample depth or a palette index within the palette;</li>
 *   <li>{@code hIST} after {@code PLTE}, one count per palette entry;</li>
 *   <li>{@code sPLT} with a name of 1 to 79 bytes, a sample depth of 8 or 16 and whole entries,
 *       the first of each name;</li>
 *   <li>{@code tIME} anywhere, with a month from 1 to 12, a day from 1 to 31, an hour from 0 to 23, a
 *       minute from 0 to 59 and a second from 0 to 60;</li>
 *   <li>{@code oFFs} with unit 0 or 1, {@code pCAL} with distinct {@code X0} and {@code X1}, a defined
 *       equation and its number of parameters, {@code sCAL} with unit 1 or 2 and two positive
 *       values, and {@code sTER} with mode 0 or 1;</li>
 *   <li>every chunk but {@code tIME} before the image data, and none with a CRC mismatch.</li>
 * </ul>
 *
 * <p>Instances are immutable and thread-safe; arrays are copied on the way out.
 */
public final class PngAncillaryChunks {
    /**
     * The floating-point string syntax of PNG Extensions 1.6.0, section 4.2.
     */
    private static final Pattern FLOAT = Pattern.compile("[+-]?([0-9]+\\.?[0-9]*|\\.[0-9]+)([eE][+-]?[0-9]+)?");

    /**
     * The longest keyword of a {@code sPLT} or {@code pCAL} name, in bytes.
     */
    private static final int MAX_NAME = 79;

    /**
     * The {@code bKGD} chunk, or {@code null}.
     */
    private final Background background;

    /**
     * The {@code sBIT} chunk, or {@code null}.
     */
    private final SignificantBits significantBits;

    /**
     * The {@code tIME} chunk, or {@code null}.
     */
    private final ModificationTime modificationTime;

    /**
     * The {@code sPLT} chunks, in datastream order.
     */
    private final List<SuggestedPalette> suggestedPalettes;

    /**
     * The {@code hIST} frequencies, or {@code null}.
     */
    private final int[] histogram;

    /**
     * The {@code oFFs} chunk, or {@code null}.
     */
    private final ImageOffset offset;

    /**
     * The {@code pCAL} chunk, or {@code null}.
     */
    private final PixelCalibration pixelCalibration;

    /**
     * The {@code sCAL} chunk, or {@code null}.
     */
    private final PhysicalScale physicalScale;

    /**
     * The {@code sTER} chunk, or {@code null}.
     */
    private final StereoMode stereoMode;

    /**
     * Constructs the chunks from a collector.
     *
     * @param collector the collected chunks
     */
    private PngAncillaryChunks(Collector collector) {
        this.background = collector.background;
        this.significantBits = collector.significantBits;
        this.modificationTime = collector.modificationTime;
        this.suggestedPalettes = List.copyOf(collector.suggestedPalettes);
        this.histogram = collector.histogram;
        this.offset = collector.offset;
        this.pixelCalibration = collector.pixelCalibration;
        this.physicalScale = collector.physicalScale;
        this.stereoMode = collector.stereoMode;
    }

    /**
     * Returns the background color of {@code bKGD}.
     *
     * @return the background, empty without a valid {@code bKGD}
     */
    public Optional<Background> background() {
        return Optional.ofNullable(background);
    }

    /**
     * Returns the significant bits of {@code sBIT}.
     *
     * @return the significant bits, empty without a valid {@code sBIT}
     */
    public Optional<SignificantBits> significantBits() {
        return Optional.ofNullable(significantBits);
    }

    /**
     * Returns the time of the last modification of {@code tIME}.
     *
     * @return the time, empty without a valid {@code tIME}
     */
    public Optional<ModificationTime> modificationTime() {
        return Optional.ofNullable(modificationTime);
    }

    /**
     * Returns the suggested palettes of the {@code sPLT} chunks.
     *
     * @return the palettes in datastream order, possibly empty
     */
    public List<SuggestedPalette> suggestedPalettes() {
        return suggestedPalettes;
    }

    /**
     * Returns the palette histogram of {@code hIST}: the approximate usage frequency of each
     * palette entry, in palette order.
     *
     * @return a copy of the frequencies, empty without a valid {@code hIST}
     */
    public Optional<int[]> histogram() {
        return histogram == null ? Optional.empty() : Optional.of(histogram.clone());
    }

    /**
     * Returns the image position of {@code oFFs}.
     *
     * @return the offset, empty without a valid {@code oFFs}
     */
    public Optional<ImageOffset> offset() {
        return Optional.ofNullable(offset);
    }

    /**
     * Returns the calibration of the samples of {@code pCAL}.
     *
     * @return the calibration, empty without a valid {@code pCAL}
     */
    public Optional<PixelCalibration> pixelCalibration() {
        return Optional.ofNullable(pixelCalibration);
    }

    /**
     * Returns the physical size of a pixel of {@code sCAL}.
     *
     * @return the scale, empty without a valid {@code sCAL}
     */
    public Optional<PhysicalScale> physicalScale() {
        return Optional.ofNullable(physicalScale);
    }

    /**
     * Returns the stereo layout of {@code sTER}.
     *
     * @return the layout, empty without a valid {@code sTER}
     */
    public Optional<StereoMode> stereoMode() {
        return Optional.ofNullable(stereoMode);
    }

    /**
     * Tells whether no chunk of this class is present.
     *
     * @return whether every accessor is empty
     */
    public boolean isEmpty() {
        return background == null && significantBits == null && modificationTime == null
                && suggestedPalettes.isEmpty() && histogram == null && offset == null && pixelCalibration == null
                && physicalScale == null && stereoMode == null;
    }

    @Override
    public String toString() {
        return "PngAncillaryChunks[background=" + background + ", significantBits=" + significantBits
                + ", modificationTime=" + modificationTime + ", suggestedPalettes=" + suggestedPalettes.size()
                + ", histogram=" + (histogram == null ? "none" : histogram.length + " entries") + ", offset=" + offset
                + ", pixelCalibration=" + pixelCalibration + ", physicalScale=" + physicalScale
                + ", stereoMode=" + stereoMode + "]";
    }

    /**
     * The background color of {@code bKGD}, in the form the color type gives it.
     */
    public sealed interface Background {
        /**
         * The background of a grayscale image, with or without alpha.
         *
         * @param level the gray level, in the image's sample depth
         */
        record Gray(int level) implements Background {
        }

        /**
         * The background of a truecolor image, with or without alpha.
         *
         * @param red the red sample, in the image's sample depth
         * @param green the green sample, in the image's sample depth
         * @param blue the blue sample, in the image's sample depth
         */
        record Rgb(int red, int green, int blue) implements Background {
        }

        /**
         * The background of an indexed-color image.
         *
         * @param index the palette index
         */
        record Indexed(int index) implements Background {
        }
    }

    /**
     * The number of significant bits of each channel of {@code sBIT}, as the image was before
     * its samples were scaled to the stored sample depth.
     *
     * <p>A channel the color type does not have is 0: grayscale images report {@code gray} (and
     * {@code alpha}), the others {@code red}, {@code green} and {@code blue} (and {@code alpha}).
     *
     * @param red the significant bits of red, or 0
     * @param green the significant bits of green, or 0
     * @param blue the significant bits of blue, or 0
     * @param gray the significant bits of gray, or 0
     * @param alpha the significant bits of alpha, or 0
     */
    public record SignificantBits(int red, int green, int blue, int gray, int alpha) {
    }

    /**
     * The time of the last modification of the image, in UTC, as {@code tIME} stores it.
     *
     * @param year the complete year, such as 2024
     * @param month the month, from 1 to 12
     * @param day the day of the month, from 1 to 31
     * @param hour the hour, from 0 to 23
     * @param minute the minute, from 0 to 59
     * @param second the second, from 0 to 60 (60 being a leap second)
     */
    public record ModificationTime(int year, int month, int day, int hour, int minute, int second) {
        /**
         * Returns the time as an instant.
         *
         * <p>A leap second, and a day past the end of its month, carry into what follows, so
         * second 60 is the first second of the next minute.
         *
         * @return the instant
         */
        public Instant toInstant() {
            return LocalDateTime.of(year, month, 1, hour, minute)
                    .plusDays(day - 1L)
                    .plusSeconds(second)
                    .toInstant(ZoneOffset.UTC);
        }
    }

    /**
     * A suggested palette of {@code sPLT}.
     *
     * @param name the palette name, decoded as Latin-1
     * @param sampleDepth the sample depth of the entries, 8 or 16
     * @param entries the entries, in the order stored
     */
    public record SuggestedPalette(String name, int sampleDepth, List<Entry> entries) {
        /**
         * Constructs a suggested palette.
         *
         * @param name the palette name
         * @param sampleDepth the sample depth of the entries
         * @param entries the entries, copied
         */
        public SuggestedPalette {
            Objects.requireNonNull(name, "name");
            entries = List.copyOf(entries);
        }

        /**
         * One entry of a suggested palette.
         *
         * @param red the red sample, in the palette's sample depth
         * @param green the green sample, in the palette's sample depth
         * @param blue the blue sample, in the palette's sample depth
         * @param alpha the alpha sample, in the palette's sample depth; 0 is fully transparent
         * @param frequency the relative usage frequency, from 0 to 65535
         */
        public record Entry(int red, int green, int blue, int alpha, int frequency) {
        }
    }

    /**
     * The unit of an {@link ImageOffset}.
     */
    public enum OffsetUnit {
        /**
         * Unit 0: pixels.
         */
        PIXEL,

        /**
         * Unit 1: micrometers.
         */
        MICROMETER
    }

    /**
     * The position of the image on a larger page or screen, of {@code oFFs}.
     *
     * @param x the distance of the image's left edge from the page's left edge; negative is to the
     * left
     * @param y the distance of the image's top edge from the page's top edge; negative is above
     * @param unit the unit of both distances
     */
    public record ImageOffset(int x, int y, OffsetUnit unit) {
    }

    /**
     * The equation of a {@link PixelCalibration}, mapping the original sample value {@code x}
     * (in {@code X0..X1}) to a physical value with the parameters {@code p0, p1, ...}; {@code d}
     * is {@code X1 - X0}.
     */
    public enum Equation {
        /**
         * Type 0: {@code p0 + p1 * x / d}, with two parameters.
         */
        LINEAR(2),

        /**
         * Type 1: {@code p0 + p1 * e^(p2 * x / d)}, with three parameters.
         */
        BASE_E_EXPONENTIAL(3),

        /**
         * Type 2: {@code p0 + p1 * p2^(p3 * x / d)}, with four parameters.
         */
        ARBITRARY_BASE_EXPONENTIAL(4),

        /**
         * Type 3: {@code p0 + p1 * sinh(p2 * (x - p3) / d)}, with four parameters.
         */
        HYPERBOLIC(4);

        /**
         * The number of parameters.
         */
        private final int parameters;

        /**
         * Constructs an equation.
         *
         * @param parameters the number of parameters
         */
        Equation(int parameters) {
            this.parameters = parameters;
        }

        /**
         * Returns the number of parameters the equation takes.
         *
         * @return the count
         */
        public int parameterCount() {
            return parameters;
        }
    }

    /**
     * The calibration of {@code pCAL}: the stored samples map linearly onto original values
     * {@code x0..x1}, which an equation maps to physical values in a unit.
     *
     * @param name the calibration name, decoded as Latin-1
     * @param x0 the original value of stored sample 0
     * @param x1 the original value of the largest stored sample
     * @param equation the equation that maps original values to physical values
     * @param unit the unit of the physical values, decoded as Latin-1, possibly empty
     * @param parameters the parameters, as the chunk spells them
     */
    public record PixelCalibration(String name, int x0, int x1, Equation equation, String unit,
                                   List<String> parameters) {
        /**
         * Constructs a calibration.
         *
         * @param name the calibration name
         * @param x0 the original value of stored sample 0
         * @param x1 the original value of the largest stored sample
         * @param equation the equation that maps original values to physical values
         * @param unit the unit of the physical values
         * @param parameters the parameters, copied
         * @throws IllegalArgumentException if a parameter is not a floating-point string of PNG
         * Extensions 4.2, their number does not match the equation, or {@code x0} equals {@code x1}
         */
        public PixelCalibration {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(equation, "equation");
            Objects.requireNonNull(unit, "unit");
            parameters = List.copyOf(parameters);
            if (x0 == x1) {
                throw new IllegalArgumentException("x0 and x1 are both " + x0);
            }
            if (parameters.size() != equation.parameterCount()) {
                throw new IllegalArgumentException(equation + " takes " + equation.parameterCount()
                        + " parameters, not " + parameters.size());
            }
            for (var parameter : parameters) {
                if (!FLOAT.matcher(parameter).matches()) {
                    throw new IllegalArgumentException("invalid floating-point parameter " + parameter);
                }
            }
        }

        /**
         * Returns the original value of a stored sample, {@code x0 + (sample * (x1 - x0) + max / 2) / max}
         * with the division truncating toward zero, as PNG Extensions 4.2 defines it.
         *
         * @param sample the stored sample, from 0 to {@code max}
         * @param max the largest stored sample, {@code 2^depth - 1}
         * @return the original value
         * @throws IllegalArgumentException if {@code max} is not positive or the sample is outside
         * {@code 0..max}
         */
        public long originalValue(int sample, int max) {
            if (max <= 0 || sample < 0 || sample > max) {
                throw new IllegalArgumentException("sample " + sample + " is outside 0.." + max);
            }
            return x0 + ((long) sample * ((long) x1 - x0) + max / 2) / max;
        }

        /**
         * Returns the physical value of an original value, by the equation.
         *
         * @param original the original value, from {@link #originalValue(int, int)}
         * @return the physical value, in {@link #unit()}
         */
        public double physicalValue(long original) {
            var p = new double[parameters.size()];
            for (var i = 0; i < p.length; i++) {
                p[i] = Double.parseDouble(parameters.get(i));
            }
            var range = (double) ((long) x1 - x0);
            return switch (equation) {
                case LINEAR -> p[0] + p[1] * original / range;
                case BASE_E_EXPONENTIAL -> p[0] + p[1] * StrictMath.exp(p[2] * original / range);
                case ARBITRARY_BASE_EXPONENTIAL -> p[0] + p[1] * StrictMath.pow(p[2], p[3] * original / range);
                case HYPERBOLIC -> p[0] + p[1] * StrictMath.sinh(p[2] * (original - p[3]) / range);
            };
        }
    }

    /**
     * The unit of a {@link PhysicalScale}.
     */
    public enum ScaleUnit {
        /**
         * Unit 1: meters.
         */
        METER,

        /**
         * Unit 2: radians.
         */
        RADIAN
    }

    /**
     * The physical size of a pixel of {@code sCAL}.
     *
     * @param unit the unit of both sizes
     * @param width the width of a pixel, as the chunk spells it
     * @param height the height of a pixel, as the chunk spells it
     */
    public record PhysicalScale(ScaleUnit unit, String width, String height) {
        /**
         * Constructs a scale.
         *
         * @param unit the unit both sizes are measured in
         * @param width the width of a pixel
         * @param height the height of a pixel
         * @throws IllegalArgumentException if a size is not a positive floating-point string of PNG
         * Extensions 4.2
         */
        public PhysicalScale {
            Objects.requireNonNull(unit, "unit");
            if (!positive(width) || !positive(height)) {
                throw new IllegalArgumentException("invalid pixel size " + width + " x " + height);
            }
        }

        /**
         * Returns the width of a pixel.
         *
         * @return the parsed width
         */
        public double widthValue() {
            return Double.parseDouble(width);
        }

        /**
         * Returns the height of a pixel.
         *
         * @return the parsed height
         */
        public double heightValue() {
            return Double.parseDouble(height);
        }

        /**
         * Tells whether a text is a floating-point string of a positive value.
         *
         * @param text the text, possibly {@code null}
         * @return whether it is
         */
        private static boolean positive(String text) {
            return text != null && FLOAT.matcher(text).matches() && Double.parseDouble(text) > 0;
        }
    }

    /**
     * The layout of a stereo pair of {@code sTER}: the image holds the two subimages side by side,
     * separated by padding so that each starts on a whole column.
     */
    public enum StereoMode {
        /**
         * Mode 0: the right-eye image is on the left, for cross-fused viewing.
         */
        CROSS_FUSE,

        /**
         * Mode 1: the left-eye image is on the left, for divergent (parallel) viewing.
         */
        DIVERGING_FUSE
    }

    /**
     * Collects the ancillary chunks of a datastream as {@link PngReader} meets them, applying the
     * rules of the class.
     */
    static final class Collector {
        /**
         * The suggested palettes collected.
         */
        private final List<SuggestedPalette> suggestedPalettes = new ArrayList<>();

        /**
         * The background, or {@code null}.
         */
        private Background background;

        /**
         * The significant bits, or {@code null}.
         */
        private SignificantBits significantBits;

        /**
         * The modification time, or {@code null}.
         */
        private ModificationTime modificationTime;

        /**
         * The histogram, or {@code null}.
         */
        private int[] histogram;

        /**
         * The offset, or {@code null}.
         */
        private ImageOffset offset;

        /**
         * The calibration, or {@code null}.
         */
        private PixelCalibration pixelCalibration;

        /**
         * The scale, or {@code null}.
         */
        private PhysicalScale physicalScale;

        /**
         * The stereo layout, or {@code null}.
         */
        private StereoMode stereoMode;

        /**
         * Whether a chunk of each single-instance kind was met, valid or not, by chunk type.
         */
        private final Set<Integer> seen = new HashSet<>();

        /**
         * Tells whether the collector reads a chunk type.
         *
         * @param type the packed chunk type
         * @return whether {@link #accept} takes it
         */
        static boolean collects(int type) {
            return switch (type) {
                case PngChunks.BKGD, PngChunks.SBIT, PngChunks.TIME, PngChunks.SPLT, PngChunks.HIST,
                     PngChunks.OFFS, PngChunks.PCAL, PngChunks.SCAL, PngChunks.STER -> true;
                default -> false;
            };
        }

        /**
         * Takes one chunk.
         *
         * @param type the packed chunk type, one {@link #collects(int)} accepts
         * @param data the chunk data, or {@code null} when its CRC did not match
         * @param header the image header
         * @param paletteEntries the number of entries of the {@code PLTE} met so far, or -1 when none
         * was met
         * @param imageData whether the chunk follows the image data
         */
        void accept(int type, byte[] data, PngHeader header, int paletteEntries, boolean imageData) {
            if (type == PngChunks.SPLT) {
                if (data != null && !imageData) {
                    var palette = suggestedPalette(data);
                    if (palette != null && suggestedPalettes.stream().noneMatch(p -> p.name().equals(palette.name()))) {
                        suggestedPalettes.add(palette);
                    }
                }
                return;
            }
            if (!seen.add(type) || data == null || (imageData && type != PngChunks.TIME)) {
                return;
            }
            try {
                switch (type) {
                    case PngChunks.BKGD -> background = background(data, header, paletteEntries);
                    case PngChunks.SBIT -> significantBits = paletteEntries < 0 ? significantBits(data, header) : null;
                    case PngChunks.TIME -> modificationTime = time(data);
                    case PngChunks.HIST -> histogram = histogram(data, paletteEntries);
                    case PngChunks.OFFS -> offset = offset(data);
                    case PngChunks.PCAL -> pixelCalibration = calibration(data);
                    case PngChunks.SCAL -> physicalScale = scale(data);
                    case PngChunks.STER -> stereoMode = data.length == 1 && (data[0] & 0xFF) <= 1
                            ? StereoMode.values()[data[0]] : null;
                    default -> throw new IllegalArgumentException("not an ancillary chunk this class reads");
                }
            } catch (IllegalArgumentException invalid) {
                // an invalid chunk is ignored
            }
        }

        /**
         * Returns the chunks collected.
         *
         * @return the chunks
         */
        PngAncillaryChunks build() {
            return new PngAncillaryChunks(this);
        }

        /**
         * Parses {@code bKGD}.
         *
         * @param data the chunk data
         * @param header the image header
         * @param paletteEntries the entries of the palette met before, or -1
         * @return the background, or {@code null} when invalid
         */
        private static Background background(byte[] data, PngHeader header, int paletteEntries) {
            var limit = header.colorType() == PngHeader.PALETTE ? 0 : (1 << header.bitDepth()) - 1;
            return switch (header.colorType()) {
                case PngHeader.PALETTE -> data.length == 1 && paletteEntries > 0 && (data[0] & 0xFF) < paletteEntries
                        ? new Background.Indexed(data[0] & 0xFF) : null;
                case PngHeader.GRAY, PngHeader.GRAY_ALPHA -> data.length == 2 && u16(data, 0) <= limit
                        ? new Background.Gray(u16(data, 0)) : null;
                default -> data.length == 6 && u16(data, 0) <= limit && u16(data, 2) <= limit && u16(data, 4) <= limit
                        ? new Background.Rgb(u16(data, 0), u16(data, 2), u16(data, 4)) : null;
            };
        }

        /**
         * Parses {@code sBIT}.
         *
         * @param data the chunk data
         * @param header the image header
         * @return the significant bits, or {@code null} when invalid
         */
        private static SignificantBits significantBits(byte[] data, PngHeader header) {
            var colorType = header.colorType();
            var depth = colorType == PngHeader.PALETTE ? 8 : header.bitDepth();
            var length = switch (colorType) {
                case PngHeader.GRAY -> 1;
                case PngHeader.GRAY_ALPHA -> 2;
                case PngHeader.RGB, PngHeader.PALETTE -> 3;
                default -> 4;
            };
            if (data.length != length) {
                return null;
            }
            for (var value : data) {
                if (value <= 0 || value > depth) {
                    return null;
                }
            }
            return switch (colorType) {
                case PngHeader.GRAY -> new SignificantBits(0, 0, 0, data[0], 0);
                case PngHeader.GRAY_ALPHA -> new SignificantBits(0, 0, 0, data[0], data[1]);
                case PngHeader.RGB, PngHeader.PALETTE -> new SignificantBits(data[0], data[1], data[2], 0, 0);
                default -> new SignificantBits(data[0], data[1], data[2], 0, data[3]);
            };
        }

        /**
         * Parses {@code tIME}.
         *
         * @param data the chunk data
         * @return the time, or {@code null} when invalid
         */
        private static ModificationTime time(byte[] data) {
            if (data.length != 7) {
                return null;
            }
            var month = data[2] & 0xFF;
            var day = data[3] & 0xFF;
            var hour = data[4] & 0xFF;
            var minute = data[5] & 0xFF;
            var second = data[6] & 0xFF;
            if (month < 1 || month > 12 || day < 1 || day > 31 || hour > 23 || minute > 59 || second > 60) {
                return null;
            }
            return new ModificationTime(u16(data, 0), month, day, hour, minute, second);
        }

        /**
         * Parses {@code sPLT}.
         *
         * @param data the chunk data
         * @return the palette, or {@code null} when invalid
         */
        private static SuggestedPalette suggestedPalette(byte[] data) {
            var end = terminator(data, 0);
            if (end < 1 || end > MAX_NAME || end + 2 > data.length) {
                return null;
            }
            var depth = data[end + 1] & 0xFF;
            var size = depth == 8 ? 6 : depth == 16 ? 10 : 0;
            var start = end + 2;
            if (size == 0 || (data.length - start) % size != 0) {
                return null;
            }
            var entries = new ArrayList<SuggestedPalette.Entry>((data.length - start) / size);
            for (var at = start; at < data.length; at += size) {
                entries.add(depth == 8
                        ? new SuggestedPalette.Entry(data[at] & 0xFF, data[at + 1] & 0xFF, data[at + 2] & 0xFF,
                        data[at + 3] & 0xFF, u16(data, at + 4))
                        : new SuggestedPalette.Entry(u16(data, at), u16(data, at + 2), u16(data, at + 4),
                        u16(data, at + 6), u16(data, at + 8)));
            }
            return new SuggestedPalette(latin1(data, 0, end), depth, entries);
        }

        /**
         * Parses {@code hIST}.
         *
         * @param data the chunk data
         * @param paletteEntries the entries of the palette met before, or -1
         * @return the frequencies, or {@code null} when invalid
         */
        private static int[] histogram(byte[] data, int paletteEntries) {
            if (paletteEntries <= 0 || data.length != paletteEntries * 2) {
                return null;
            }
            var frequencies = new int[paletteEntries];
            for (var i = 0; i < paletteEntries; i++) {
                frequencies[i] = u16(data, i * 2);
            }
            return frequencies;
        }

        /**
         * Parses {@code oFFs}.
         *
         * @param data the chunk data
         * @return the offset, or {@code null} when invalid
         */
        private static ImageOffset offset(byte[] data) {
            if (data.length != 9 || (data[8] & 0xFF) > 1) {
                return null;
            }
            return new ImageOffset(i32(data, 0), i32(data, 4), OffsetUnit.values()[data[8]]);
        }

        /**
         * Parses {@code pCAL}.
         *
         * @param data the chunk data
         * @return the calibration, or {@code null} when invalid
         * @throws IllegalArgumentException if a parameter or the value range is invalid
         */
        private static PixelCalibration calibration(byte[] data) {
            var end = terminator(data, 0);
            if (end < 1 || end > MAX_NAME || end + 11 > data.length) {
                return null;
            }
            var x0 = i32(data, end + 1);
            var x1 = i32(data, end + 5);
            var type = data[end + 9] & 0xFF;
            var count = data[end + 10] & 0xFF;
            if (type >= Equation.values().length) {
                return null;
            }
            var unitStart = end + 11;
            var unitEnd = terminator(data, unitStart);
            if (unitEnd < 0) {
                return null;
            }
            var parameters = new ArrayList<String>(count);
            var at = unitEnd + 1;
            for (var i = 0; i < count; i++) {
                if (at > data.length) {
                    return null;
                }
                var next = i == count - 1 ? data.length : terminator(data, at);
                if (next < 0) {
                    return null;
                }
                parameters.add(latin1(data, at, next));
                at = next + 1;
            }
            return new PixelCalibration(latin1(data, 0, end), x0, x1, Equation.values()[type],
                    latin1(data, unitStart, unitEnd), parameters);
        }

        /**
         * Parses {@code sCAL}.
         *
         * @param data the chunk data
         * @return the scale, or {@code null} when invalid
         * @throws IllegalArgumentException if a size is invalid
         */
        private static PhysicalScale scale(byte[] data) {
            if (data.length < 4) {
                return null;
            }
            var unit = data[0] & 0xFF;
            var separator = terminator(data, 1);
            if (unit < 1 || unit > 2 || separator < 0) {
                return null;
            }
            return new PhysicalScale(ScaleUnit.values()[unit - 1], latin1(data, 1, separator),
                    latin1(data, separator + 1, data.length));
        }

        /**
         * Returns the index of the first zero byte at or after a position.
         *
         * @param data the bytes
         * @param from the first index searched
         * @return the index, or -1 when there is none
         */
        private static int terminator(byte[] data, int from) {
            for (var i = from; i < data.length; i++) {
                if (data[i] == 0) {
                    return i;
                }
            }
            return -1;
        }

        /**
         * Decodes a range of bytes as Latin-1.
         *
         * @param data the bytes
         * @param from the first index
         * @param to the end index, exclusive
         * @return the text
         */
        private static String latin1(byte[] data, int from, int to) {
            return new String(data, from, to - from, StandardCharsets.ISO_8859_1);
        }

        /**
         * Reads an unsigned big-endian 16-bit value.
         *
         * @param data the bytes
         * @param at the index of the high byte
         * @return the value
         */
        private static int u16(byte[] data, int at) {
            return (data[at] & 0xFF) << 8 | data[at + 1] & 0xFF;
        }

        /**
         * Reads a signed big-endian 32-bit value.
         *
         * @param data the bytes
         * @param at the index of the high byte
         * @return the value
         */
        private static int i32(byte[] data, int at) {
            return (data[at] & 0xFF) << 24 | (data[at + 1] & 0xFF) << 16 | (data[at + 2] & 0xFF) << 8
                    | data[at + 3] & 0xFF;
        }
    }
}
