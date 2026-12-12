package com.github.auties00.smalt.image.tiff;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.tiff.internal.TiffDirectory;

import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.TreeMap;

/**
 * Holds the georeferencing of a TIFF page, as OGC GeoTIFF 1.1 (OGC 19-008r4) stores it: the
 * raster-to-model transformation ({@code ModelPixelScaleTag} 33550 with {@code ModelTiepointTag}
 * 33922, or {@code ModelTransformationTag} 34264) and the GeoKeys of the {@code GeoKeyDirectoryTag}
 * (34735), whose values are short integers, doubles from {@code GeoDoubleParamsTag} (34736) or text
 * from {@code GeoAsciiParamsTag} (34737).
 *
 * <p>{@link TiffPage#geoTiff()} reads it; {@link TiffEncoderOptions.Builder#geoTiff(GeoTiff)} writes
 * it. A key's value is kept as the file stores it; the constants of this class name the keys and
 * codes of GeoTIFF 1.1, and a code such as {@link #projectedCrs()} is an EPSG code unless it is
 * {@link #USER_DEFINED}.
 *
 * <p>Instances are immutable and thread-safe; arrays are copied on the way in and out.
 */
public final class GeoTiff {
    /**
     * {@code GTModelTypeGeoKey}: the model space, {@link #MODEL_PROJECTED}, {@link #MODEL_GEOGRAPHIC} or
     * {@link #MODEL_GEOCENTRIC}.
     */
    public static final int GT_MODEL_TYPE = 1024;
    /** {@code GTRasterTypeGeoKey}: {@link #RASTER_PIXEL_IS_AREA} or {@link #RASTER_PIXEL_IS_POINT}. */
    public static final int GT_RASTER_TYPE = 1025;
    /** {@code GTCitationGeoKey}: a description of the coordinate reference system. */
    public static final int GT_CITATION = 1026;
    /** {@code GeodeticCRSGeoKey} ({@code GeographicTypeGeoKey} in GeoTIFF 1.0): the geodetic CRS code. */
    public static final int GEODETIC_CRS = 2048;
    /** {@code GeodeticCitationGeoKey}. */
    public static final int GEODETIC_CITATION = 2049;
    /** {@code GeodeticDatumGeoKey}. */
    public static final int GEODETIC_DATUM = 2050;
    /** {@code PrimeMeridianGeoKey}. */
    public static final int PRIME_MERIDIAN = 2051;
    /** {@code GeogLinearUnitsGeoKey}. */
    public static final int GEOG_LINEAR_UNITS = 2052;
    /** {@code GeogAngularUnitsGeoKey}. */
    public static final int GEOG_ANGULAR_UNITS = 2054;
    /** {@code EllipsoidGeoKey}. */
    public static final int ELLIPSOID = 2056;
    /** {@code EllipsoidSemiMajorAxisGeoKey}. */
    public static final int ELLIPSOID_SEMI_MAJOR_AXIS = 2057;
    /** {@code EllipsoidInvFlatteningGeoKey}. */
    public static final int ELLIPSOID_INV_FLATTENING = 2059;
    /** {@code ProjectedCRSGeoKey} ({@code ProjectedCSTypeGeoKey} in GeoTIFF 1.0): the projected CRS code. */
    public static final int PROJECTED_CRS = 3072;
    /** {@code ProjectedCitationGeoKey}. */
    public static final int PROJECTED_CITATION = 3073;
    /** {@code ProjectionGeoKey}. */
    public static final int PROJECTION = 3074;
    /** {@code ProjMethodGeoKey}. */
    public static final int PROJ_METHOD = 3075;
    /** {@code ProjLinearUnitsGeoKey}. */
    public static final int PROJ_LINEAR_UNITS = 3076;
    /** {@code VerticalGeoKey} ({@code VerticalCSTypeGeoKey} in GeoTIFF 1.0): the vertical CRS code. */
    public static final int VERTICAL_CRS = 4096;
    /** {@code VerticalCitationGeoKey}. */
    public static final int VERTICAL_CITATION = 4097;
    /** {@code VerticalDatumGeoKey}. */
    public static final int VERTICAL_DATUM = 4098;
    /** {@code VerticalUnitsGeoKey}. */
    public static final int VERTICAL_UNITS = 4099;

    /** The {@link #GT_MODEL_TYPE} of a projected CRS. */
    public static final int MODEL_PROJECTED = 1;
    /** The {@link #GT_MODEL_TYPE} of a geographic 2D CRS. */
    public static final int MODEL_GEOGRAPHIC = 2;
    /** The {@link #GT_MODEL_TYPE} of a geocentric CRS. */
    public static final int MODEL_GEOCENTRIC = 3;
    /** The {@link #GT_RASTER_TYPE} of pixels that cover an area, their corner at integer raster coordinates. */
    public static final int RASTER_PIXEL_IS_AREA = 1;
    /** The {@link #GT_RASTER_TYPE} of pixels that are points, their center at integer raster coordinates. */
    public static final int RASTER_PIXEL_IS_POINT = 2;
    /** The code of a user-defined value, which other keys then describe. */
    public static final int USER_DEFINED = 32767;

    /** {@code ModelPixelScaleTag}. */
    static final int MODEL_PIXEL_SCALE_TAG = 33550;
    /** {@code ModelTiepointTag}. */
    static final int MODEL_TIEPOINT_TAG = 33922;
    /** {@code ModelTransformationTag}. */
    static final int MODEL_TRANSFORMATION_TAG = 34264;
    /** {@code GeoKeyDirectoryTag}. */
    static final int GEO_KEY_DIRECTORY_TAG = 34735;
    /** {@code GeoDoubleParamsTag}. */
    static final int GEO_DOUBLE_PARAMS_TAG = 34736;
    /** {@code GeoAsciiParamsTag}. */
    static final int GEO_ASCII_PARAMS_TAG = 34737;

    /** The {@code KeyDirectoryVersion}, {@code KeyRevision} and {@code MinorRevision}. */
    private final int[] version;

    /** The pixel scale, three values, or {@code null}. */
    private final double[] pixelScale;

    /** The tie points, six values each. */
    private final double[] tiePoints;

    /** The transformation matrix, sixteen values in row-major order, or {@code null}. */
    private final double[] transformation;

    /** The keys by id. */
    private final Map<Integer, KeyValue> keys;

    /**
     * Holds the value of one GeoKey.
     */
    public sealed interface KeyValue permits Shorts, Doubles, Text {
    }

    /**
     * Holds short integer values, stored in the key directory itself.
     *
     * @param values the values, each from 0 to 65535
     */
    public record Shorts(int[] values) implements KeyValue {
        /**
         * Validates and copies the values.
         *
         * @throws IllegalArgumentException if there is no value or a value is outside 0..65535
         */
        public Shorts {
            Objects.requireNonNull(values, "values");
            if (values.length == 0) {
                throw new IllegalArgumentException("a GeoKey needs at least one value");
            }
            for (var value : values) {
                if (value < 0 || value > 0xFFFF) {
                    throw new IllegalArgumentException("GeoKey short value " + value + " is not in [0, 65535]");
                }
            }
            values = values.clone();
        }

        /**
         * {@return a copy of the values}
         */
        @Override
        public int[] values() {
            return values.clone();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Shorts that && Arrays.equals(values, that.values);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(values);
        }

        @Override
        public String toString() {
            return "Shorts" + Arrays.toString(values);
        }
    }

    /**
     * Holds double values, stored in {@code GeoDoubleParamsTag}.
     *
     * @param values the double values of the key
     */
    public record Doubles(double[] values) implements KeyValue {
        /**
         * Validates and copies the values.
         *
         * @throws IllegalArgumentException if there is no value
         */
        public Doubles {
            Objects.requireNonNull(values, "values");
            if (values.length == 0) {
                throw new IllegalArgumentException("a GeoKey needs at least one value");
            }
            values = values.clone();
        }

        /**
         * {@return a copy of the values}
         */
        @Override
        public double[] values() {
            return values.clone();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Doubles that && Arrays.equals(values, that.values);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(values);
        }

        @Override
        public String toString() {
            return "Doubles" + Arrays.toString(values);
        }
    }

    /**
     * Holds a text value, stored in {@code GeoAsciiParamsTag}.
     *
     * @param value the text, without the {@code |} that terminates it in the file
     */
    public record Text(String value) implements KeyValue {
        /**
         * Validates the text.
         *
         * @throws NullPointerException if {@code value} is {@code null}
         */
        public Text {
            Objects.requireNonNull(value, "value");
        }
    }

    /**
     * Constructs an instance from a builder.
     *
     * @param builder the builder whose keys and tags are copied
     */
    private GeoTiff(Builder builder) {
        this.version = builder.version.clone();
        this.pixelScale = builder.pixelScale == null ? null : builder.pixelScale.clone();
        this.tiePoints = builder.tiePoints.stream().flatMapToDouble(Arrays::stream).toArray();
        this.transformation = builder.transformation == null ? null : builder.transformation.clone();
        this.keys = Collections.unmodifiableMap(new TreeMap<>(builder.keys));
    }

    /**
     * {@return a builder of an empty instance, with the version numbers of GeoTIFF 1.1 (1, 1, 1)}
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * {@return a builder holding the values of this instance}
     */
    public Builder toBuilder() {
        var builder = new Builder();
        builder.version = version.clone();
        builder.pixelScale = pixelScale == null ? null : pixelScale.clone();
        for (var i = 0; i < tiePoints.length; i += 6) {
            builder.tiePoints.add(Arrays.copyOfRange(tiePoints, i, i + 6));
        }
        builder.transformation = transformation == null ? null : transformation.clone();
        builder.keys.putAll(keys);
        return builder;
    }

    /**
     * {@return the {@code KeyDirectoryVersion}, {@code KeyRevision} and {@code MinorRevision} of the key
     * directory: 1, 1, 0 for GeoTIFF 1.0 and 1, 1, 1 for GeoTIFF 1.1}
     */
    public int[] version() {
        return version.clone();
    }

    /**
     * {@return the {@code ModelPixelScaleTag} values (the size of a pixel along X, Y and Z in model units),
     * or empty}
     */
    public Optional<double[]> pixelScale() {
        return Optional.ofNullable(pixelScale).map(double[]::clone);
    }

    /**
     * {@return the {@code ModelTiepointTag} values: six per tie point, the raster coordinates I, J, K then
     * the model coordinates X, Y, Z of one point; empty when the page has none}
     */
    public double[] tiePoints() {
        return tiePoints.clone();
    }

    /**
     * {@return the {@code ModelTransformationTag} matrix, sixteen values in row-major order mapping raster
     * coordinates (I, J, K, 1) to model coordinates (X, Y, Z, 1), or empty}
     */
    public Optional<double[]> transformation() {
        return Optional.ofNullable(transformation).map(double[]::clone);
    }

    /**
     * {@return the GeoKeys by key id, in ascending order of id; unmodifiable}
     */
    public Map<Integer, KeyValue> keys() {
        return keys;
    }

    /**
     * Returns the first short value of a key.
     *
     * @param key the key id
     * @return the value, or empty when the key is absent or holds doubles or text
     */
    public OptionalInt shortValue(int key) {
        return keys.get(key) instanceof Shorts(var values) ? OptionalInt.of(values[0]) : OptionalInt.empty();
    }

    /**
     * Returns the double values of a key.
     *
     * @param key the key id
     * @return a copy of the values, or empty when the key is absent or holds shorts or text
     */
    public Optional<double[]> doubleValues(int key) {
        return keys.get(key) instanceof Doubles doubles ? Optional.of(doubles.values()) : Optional.empty();
    }

    /**
     * Returns the text of a key.
     *
     * @param key the key id
     * @return the text, or empty when the key is absent or holds numbers
     */
    public Optional<String> text(int key) {
        return keys.get(key) instanceof Text(var value) ? Optional.of(value) : Optional.empty();
    }

    /**
     * {@return the {@link #GT_MODEL_TYPE}, or empty}
     */
    public OptionalInt modelType() {
        return shortValue(GT_MODEL_TYPE);
    }

    /**
     * {@return the {@link #GT_RASTER_TYPE}, or empty}
     */
    public OptionalInt rasterType() {
        return shortValue(GT_RASTER_TYPE);
    }

    /**
     * {@return the {@link #PROJECTED_CRS} code, or empty}
     */
    public OptionalInt projectedCrs() {
        return shortValue(PROJECTED_CRS);
    }

    /**
     * {@return the {@link #GEODETIC_CRS} code, or empty}
     */
    public OptionalInt geodeticCrs() {
        return shortValue(GEODETIC_CRS);
    }

    /**
     * {@return the {@link #VERTICAL_CRS} code, or empty}
     */
    public OptionalInt verticalCrs() {
        return shortValue(VERTICAL_CRS);
    }

    /**
     * Returns the affine part of the raster-to-model transformation, in the raster space the tags define.
     *
     * <p>The six coefficients {@code [x0, a, b, y0, c, d]} map the raster position (column {@code i}, row
     * {@code j}) to {@code X = x0 + a * i + b * j} and {@code Y = y0 + c * i + d * j}, the order of GDAL's
     * geotransform. They come from the transformation matrix, or from the pixel scale and the first tie
     * point ({@code a = Sx}, {@code d = -Sy}, no rotation), as GeoTIFF 1.1 section 7.3 defines them. No
     * half-pixel shift is applied for {@link #RASTER_PIXEL_IS_POINT}.
     *
     * @return the coefficients, or empty when the page has neither a transformation nor a pixel scale with
     * a tie point
     */
    public Optional<double[]> affineTransform() {
        if (transformation != null) {
            return Optional.of(new double[]{transformation[3], transformation[0], transformation[1],
                    transformation[7], transformation[4], transformation[5]});
        }
        if (pixelScale == null || tiePoints.length < 6) {
            return Optional.empty();
        }
        var sx = pixelScale[0];
        var sy = pixelScale[1];
        return Optional.of(new double[]{tiePoints[3] - tiePoints[0] * sx, sx, 0,
                tiePoints[4] + tiePoints[1] * sy, 0, -sy});
    }

    /**
     * Reads the georeferencing of a directory.
     *
     * <p>The georeferencing is not needed to show the page, so damaged values are left out as libgeotiff
     * leaves them out: a key whose values lie outside their tag, or of an unknown location, is dropped,
     * and a model tag with too few values is ignored.
     *
     * @param directory the page directory
     * @return the georeferencing, or {@code null} when the page has none of the GeoTIFF tags
     */
    static <X extends Exception, Y extends Exception> GeoTiff read(TiffDirectory<X, Y> directory) throws X, Y {
        var scale = doubles(directory, MODEL_PIXEL_SCALE_TAG);
        var ties = doubles(directory, MODEL_TIEPOINT_TAG);
        var matrix = doubles(directory, MODEL_TRANSFORMATION_TAG);
        var keyDirectory = integers(directory, GEO_KEY_DIRECTORY_TAG);
        if (scale == null && ties == null && matrix == null && keyDirectory == null) {
            return null;
        }
        var builder = new Builder();
        if (scale != null && scale.length >= 3) {
            builder.pixelScale = Arrays.copyOf(scale, 3);
        } else if (scale != null && scale.length == 2) {
            // a two-value scale, as some writers store it, has no Z scale
            builder.pixelScale = new double[]{scale[0], scale[1], 0};
        }
        if (ties != null) {
            for (var i = 0; i + 6 <= ties.length; i += 6) {
                builder.tiePoints.add(Arrays.copyOfRange(ties, i, i + 6));
            }
        }
        if (matrix != null && matrix.length >= 16) {
            builder.transformation = Arrays.copyOf(matrix, 16);
        }
        if (keyDirectory != null && keyDirectory.length >= 4) {
            builder.version = new int[]{(int) keyDirectory[0], (int) keyDirectory[1], (int) keyDirectory[2]};
            var doubleParams = doubles(directory, GEO_DOUBLE_PARAMS_TAG);
            var asciiParams = ascii(directory);
            var count = (int) Math.min(keyDirectory[3], (keyDirectory.length - 4) / 4);
            for (var k = 0; k < count; k++) {
                var at = 4 + 4 * k;
                var id = (int) keyDirectory[at];
                var location = (int) keyDirectory[at + 1];
                var values = (int) keyDirectory[at + 2];
                var offset = (int) keyDirectory[at + 3];
                var value = keyValue(location, values, offset, keyDirectory, doubleParams, asciiParams);
                if (value != null && !builder.keys.containsKey(id)) {
                    builder.keys.put(id, value);
                }
            }
        }
        return new GeoTiff(builder);
    }

    /**
     * Reads the value of one key.
     *
     * @param location the {@code TIFFTagLocation}
     * @param count the number of values
     * @param offset the value itself (location 0) or the index of the first value
     * @param keyDirectory the key directory
     * @param doubleParams the {@code GeoDoubleParamsTag} values, or {@code null}
     * @param asciiParams the {@code GeoAsciiParamsTag} text, or {@code null}
     * @return the value, or {@code null} when it cannot be read
     */
    private static KeyValue keyValue(int location, int count, int offset, long[] keyDirectory,
                                     double[] doubleParams, String asciiParams) {
        switch (location) {
            case 0 -> {
                return offset >= 0 && offset <= 0xFFFF ? new Shorts(new int[]{offset}) : null;
            }
            case GEO_KEY_DIRECTORY_TAG -> {
                if (count <= 0 || offset < 0 || (long) offset + count > keyDirectory.length) {
                    return null;
                }
                var values = new int[count];
                for (var i = 0; i < count; i++) {
                    var value = keyDirectory[offset + i];
                    if (value < 0 || value > 0xFFFF) {
                        return null;
                    }
                    values[i] = (int) value;
                }
                return new Shorts(values);
            }
            case GEO_DOUBLE_PARAMS_TAG -> {
                if (doubleParams == null || count <= 0 || offset < 0 || (long) offset + count > doubleParams.length) {
                    return null;
                }
                return new Doubles(Arrays.copyOfRange(doubleParams, offset, offset + count));
            }
            case GEO_ASCII_PARAMS_TAG -> {
                if (asciiParams == null || offset < 0 || offset >= asciiParams.length() || count <= 0) {
                    return null;
                }
                var text = asciiParams.substring(offset, (int) Math.min((long) offset + count, asciiParams.length()));
                if (text.endsWith("|")) {
                    text = text.substring(0, text.length() - 1);
                }
                var end = text.indexOf('\0');
                return new Text(end >= 0 ? text.substring(0, end) : text);
            }
            default -> {
                return null;
            }
        }
    }

    /**
     * Reads the reals of a tag, leaving out a damaged tag.
     *
     * @param directory the directory to read from
     * @param tag the tag number
     * @return the values, or {@code null} when absent or unreadable
     */
    private static <X extends Exception, Y extends Exception> double[] doubles(TiffDirectory<X, Y> directory, int tag)
            throws X, Y {
        try {
            return directory.doubles(tag);
        } catch (MediaException.Malformed | MediaException.LimitExceeded ignored) {
            return null;
        }
    }

    /**
     * Reads the integers of a tag, leaving out a damaged tag.
     *
     * @param directory the directory to read from
     * @param tag the tag number
     * @return the values, or {@code null} when absent or unreadable
     */
    private static <X extends Exception, Y extends Exception> long[] integers(TiffDirectory<X, Y> directory, int tag)
            throws X, Y {
        try {
            return directory.longs(tag);
        } catch (MediaException.Malformed | MediaException.LimitExceeded ignored) {
            return null;
        }
    }

    /**
     * Reads the text of {@code GeoAsciiParamsTag}, NUL characters included, leaving out a damaged tag.
     *
     * @param directory the directory to read from
     * @return the text, ISO 8859-1 decoded so that indexes are byte offsets, or {@code null}
     */
    private static <X extends Exception, Y extends Exception> String ascii(TiffDirectory<X, Y> directory) throws X, Y {
        try {
            var bytes = directory.bytes(GEO_ASCII_PARAMS_TAG);
            return bytes == null ? null : new String(bytes, StandardCharsets.ISO_8859_1);
        } catch (MediaException.Malformed | MediaException.LimitExceeded ignored) {
            return null;
        }
    }

    /**
     * Returns the tags that store this georeferencing, as GeoTIFF 1.1 lays them out: keys in ascending
     * order, single shorts in the key directory entry, several shorts after the entries of the key
     * directory, doubles in {@code GeoDoubleParamsTag} and text in {@code GeoAsciiParamsTag}, each text
     * followed by {@code |}.
     *
     * @return the tags, in ascending tag order
     */
    List<TiffTag> toTags() {
        var tags = new ArrayList<TiffTag>();
        if (pixelScale != null) {
            tags.add(TiffTag.ofReals(MODEL_PIXEL_SCALE_TAG, TiffTag.Type.DOUBLE, pixelScale));
        }
        if (tiePoints.length > 0) {
            tags.add(TiffTag.ofReals(MODEL_TIEPOINT_TAG, TiffTag.Type.DOUBLE, tiePoints));
        }
        if (transformation != null) {
            tags.add(TiffTag.ofReals(MODEL_TRANSFORMATION_TAG, TiffTag.Type.DOUBLE, transformation));
        }
        if (keys.isEmpty()) {
            return tags;
        }
        var entries = new long[4 + 4 * keys.size()];
        entries[0] = version[0];
        entries[1] = version[1];
        entries[2] = version[2];
        entries[3] = keys.size();
        var extraShorts = new ArrayList<Long>();
        var doubleParams = new ArrayList<Double>();
        var ascii = new StringBuilder();
        var at = 4;
        for (var entry : keys.entrySet()) {
            entries[at] = entry.getKey();
            switch (entry.getValue()) {
                case Shorts(var values) when values.length == 1 -> {
                    entries[at + 2] = 1;
                    entries[at + 3] = values[0];
                }
                case Shorts(var values) -> {
                    entries[at + 1] = GEO_KEY_DIRECTORY_TAG;
                    entries[at + 2] = values.length;
                    entries[at + 3] = entries.length + extraShorts.size();
                    for (var value : values) {
                        extraShorts.add((long) value);
                    }
                }
                case Doubles(var values) -> {
                    entries[at + 1] = GEO_DOUBLE_PARAMS_TAG;
                    entries[at + 2] = values.length;
                    entries[at + 3] = doubleParams.size();
                    for (var value : values) {
                        doubleParams.add(value);
                    }
                }
                case Text(var value) -> {
                    entries[at + 1] = GEO_ASCII_PARAMS_TAG;
                    entries[at + 2] = value.length() + 1;
                    entries[at + 3] = ascii.length();
                    ascii.append(value).append('|');
                }
            }
            at += 4;
        }
        var directory = Arrays.copyOf(entries, entries.length + extraShorts.size());
        for (var i = 0; i < extraShorts.size(); i++) {
            directory[entries.length + i] = extraShorts.get(i);
        }
        tags.add(TiffTag.ofIntegers(GEO_KEY_DIRECTORY_TAG, TiffTag.Type.SHORT, directory));
        if (!doubleParams.isEmpty()) {
            tags.add(TiffTag.ofReals(GEO_DOUBLE_PARAMS_TAG, TiffTag.Type.DOUBLE,
                    doubleParams.stream().mapToDouble(Double::doubleValue).toArray()));
        }
        if (!ascii.isEmpty()) {
            tags.add(TiffTag.ofAscii(GEO_ASCII_PARAMS_TAG, ascii.toString()));
        }
        return tags;
    }

    /**
     * {@return whether a tag number is one of the six GeoTIFF tags}
     *
     * @param number the tag number
     */
    static boolean isGeoTiffTag(int number) {
        return number == MODEL_PIXEL_SCALE_TAG || number == MODEL_TIEPOINT_TAG || number == MODEL_TRANSFORMATION_TAG
                || number == GEO_KEY_DIRECTORY_TAG || number == GEO_DOUBLE_PARAMS_TAG
                || number == GEO_ASCII_PARAMS_TAG;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof GeoTiff that && Arrays.equals(version, that.version)
                && Arrays.equals(pixelScale, that.pixelScale) && Arrays.equals(tiePoints, that.tiePoints)
                && Arrays.equals(transformation, that.transformation) && keys.equals(that.keys);
    }

    @Override
    public int hashCode() {
        var hash = Arrays.hashCode(version);
        hash = 31 * hash + Arrays.hashCode(pixelScale);
        hash = 31 * hash + Arrays.hashCode(tiePoints);
        hash = 31 * hash + Arrays.hashCode(transformation);
        return 31 * hash + keys.hashCode();
    }

    @Override
    public String toString() {
        return "GeoTiff[version=" + Arrays.toString(version) + ", pixelScale=" + Arrays.toString(pixelScale)
                + ", tiePoints=" + Arrays.toString(tiePoints) + ", transformation=" + Arrays.toString(transformation)
                + ", keys=" + keys + "]";
    }

    /**
     * Builds {@link GeoTiff} instances. Builders are not thread-safe.
     */
    public static final class Builder {
        /** The version numbers. */
        private int[] version = {1, 1, 1};

        /** The pixel scale, or {@code null}. */
        private double[] pixelScale;

        /** The tie points. */
        private final List<double[]> tiePoints = new ArrayList<>();

        /** The transformation, or {@code null}. */
        private double[] transformation;

        /** The keys. */
        private final Map<Integer, KeyValue> keys = new TreeMap<>();

        /**
         * Constructs an empty builder.
         */
        private Builder() {
        }

        /**
         * Sets the version numbers of the key directory.
         *
         * @param keyDirectoryVersion the {@code KeyDirectoryVersion}, 1 in every GeoTIFF version
         * @param keyRevision the {@code KeyRevision}, 1 in GeoTIFF 1.0 and 1.1
         * @param minorRevision the {@code MinorRevision}: 0 for GeoTIFF 1.0, 1 for GeoTIFF 1.1
         * @return this builder
         * @throws IllegalArgumentException if a number is outside 0..65535
         */
        public Builder version(int keyDirectoryVersion, int keyRevision, int minorRevision) {
            var values = new int[]{keyDirectoryVersion, keyRevision, minorRevision};
            for (var value : values) {
                if (value < 0 || value > 0xFFFF) {
                    throw new IllegalArgumentException("GeoTIFF version number " + value + " is not in [0, 65535]");
                }
            }
            this.version = values;
            return this;
        }

        /**
         * Sets the size of a pixel in model units.
         *
         * @param x the size along X
         * @param y the size along Y, positive when Y grows upwards in model space as rows grow downwards
         * @param z the size along Z, 0 for two-dimensional data
         * @return this builder
         */
        public Builder pixelScale(double x, double y, double z) {
            this.pixelScale = new double[]{x, y, z};
            return this;
        }

        /**
         * Removes the pixel scale.
         *
         * @return this builder
         */
        public Builder noPixelScale() {
            this.pixelScale = null;
            return this;
        }

        /**
         * Adds a tie point.
         *
         * @param i the raster column
         * @param j the raster row
         * @param k the raster height, 0 for two-dimensional data
         * @param x the model X coordinate
         * @param y the model Y coordinate
         * @param z the model Z coordinate
         * @return this builder
         */
        public Builder tiePoint(double i, double j, double k, double x, double y, double z) {
            tiePoints.add(new double[]{i, j, k, x, y, z});
            return this;
        }

        /**
         * Removes every tie point.
         *
         * @return this builder
         */
        public Builder noTiePoints() {
            tiePoints.clear();
            return this;
        }

        /**
         * Sets the transformation matrix.
         *
         * @param matrix sixteen values in row-major order; copied
         * @return this builder
         * @throws IllegalArgumentException if the matrix does not have sixteen values
         */
        public Builder transformation(double[] matrix) {
            Objects.requireNonNull(matrix, "matrix");
            if (matrix.length != 16) {
                throw new IllegalArgumentException("a GeoTIFF transformation has 16 values, not " + matrix.length);
            }
            this.transformation = matrix.clone();
            return this;
        }

        /**
         * Removes the transformation matrix.
         *
         * @return this builder
         */
        public Builder noTransformation() {
            this.transformation = null;
            return this;
        }

        /**
         * Sets a key to short integer values.
         *
         * @param key the key id, from 1 to 65535
         * @param values the values, each from 0 to 65535
         * @return this builder
         * @throws IllegalArgumentException if the id or a value is out of range, or there is no value
         */
        public Builder key(int key, int... values) {
            return key(key, new Shorts(values));
        }

        /**
         * Sets a key to double values.
         *
         * @param key the key id, from 1 to 65535
         * @param values the double values, at least one
         * @return this builder
         * @throws IllegalArgumentException if the id is out of range or there is no value
         */
        public Builder key(int key, double... values) {
            return key(key, new Doubles(values));
        }

        /**
         * Sets a key to a text.
         *
         * @param key the key id, from 1 to 65535
         * @param text the text, ASCII without {@code |} or NUL characters
         * @return this builder
         * @throws IllegalArgumentException if the id is out of range or the text has a character that
         * {@code GeoAsciiParamsTag} cannot hold
         */
        public Builder key(int key, String text) {
            return key(key, new Text(text));
        }

        /**
         * Sets a key.
         *
         * @param key the key id, from 1 to 65535
         * @param value the value of the key
         * @return this builder
         * @throws IllegalArgumentException if the id is out of range or a text has a character that
         * {@code GeoAsciiParamsTag} cannot hold
         */
        public Builder key(int key, KeyValue value) {
            Objects.requireNonNull(value, "value");
            if (key < 1 || key > 0xFFFF) {
                throw new IllegalArgumentException("GeoKey id " + key + " is not in [1, 65535]");
            }
            if (value instanceof Text(var text)) {
                for (var i = 0; i < text.length(); i++) {
                    var c = text.charAt(i);
                    if (c == '|' || c == 0 || c > 0x7F) {
                        throw new IllegalArgumentException("a GeoKey text holds ASCII characters other than"
                                + " '|' and NUL, not U+" + String.format("%04X", (int) c));
                    }
                }
            }
            keys.put(key, value);
            return this;
        }

        /**
         * Removes a key.
         *
         * @param key the key id
         * @return this builder
         */
        public Builder removeKey(int key) {
            keys.remove(key);
            return this;
        }

        /**
         * Builds the georeferencing.
         *
         * @return the instance
         * @throws IllegalStateException if both a transformation and a pixel scale are set, which GeoTIFF
         * 1.1 forbids, or more keys are set than a key directory holds
         */
        public GeoTiff build() {
            if (transformation != null && pixelScale != null) {
                throw new IllegalStateException("GeoTIFF forbids a ModelTransformationTag with a ModelPixelScaleTag");
            }
            var shorts = 4L + 4L * keys.size();
            for (var value : keys.values()) {
                if (value instanceof Shorts(var values) && values.length > 1) {
                    shorts += values.length;
                }
            }
            if (shorts > 0xFFFF) {
                throw new IllegalStateException("the GeoKeys need " + shorts + " shorts, more than a key directory"
                        + " addresses");
            }
            return new GeoTiff(this);
        }
    }
}
