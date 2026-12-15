package com.github.auties00.smalt.image.color;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaSiting;
import com.github.auties00.smalt.image.Chromaticity;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.internal.check.Checks;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Describes how the values of a picture map to color: an ICC profile, or the CICP description
 * of a video frame.
 *
 * <p>Profiles come from four places:
 * <ul>
 *   <li>{@link #parse(byte[])} reads an ICC profile of version 2 or 4, as embedded in JPEG
 *       {@code APP2}, PNG {@code iCCP}, WebP {@code ICCP}, TIFF or HEIF and AVIF {@code colr} data;</li>
 *   <li>the built-in profiles {@link #srgb()}, {@link #displayP3()}, {@link #adobeRgb()},
 *       {@link #proPhotoRgb()}, {@link #rec709()}, {@link #rec2020()} and
 *       {@link #grayGamma22()};</li>
 *   <li>{@link #of(ColorInfo)} maps the color primaries and transfer characteristics of a video
 *       frame or an AVIF/HEIF {@code nclx} box (ITU-T H.273);</li>
 *   <li>{@link #rgb} and {@link #gray} build a display profile from primaries and a gamma, as PNG
 *       {@code cHRM} and {@code gAMA} chunks describe them, or from {@link ProfileCurve} tone curves;</li>
 *   <li>{@link #lab()} and {@link #xyz()} are the identities of the connection spaces, and
 *       {@link #linearization}, {@link #inkLimiting(double)}, {@link #labAdjustment(LabAdjustments)} and
 *       {@link #deviceLink(ColorTransform)} build device links and abstract profiles.</li>
 * </ul>
 * {@link #withDescription(String)} and {@link #withCopyright(String)} change the text tags of any profile.
 * Every profile is an ICC profile whose bytes {@link #toByteArray()} returns, ready to embed in a
 * file.
 *
 * <p>Parsed profiles may be of any {@linkplain #deviceClass() device class}: input, display, output
 * and color space profiles convert between device values and the connection space; device links,
 * abstract and named color profiles join a {@link ColorTransform} chain as its documentation
 * describes, and a named color profile lists its colors ({@link #namedColors()},
 * {@link #namedColor(String)}).
 *
 * <p>A high-dynamic-range profile ({@link #isHighDynamicRange()}) describes a PQ or HLG signal. It
 * comes from {@link #of(ColorInfo)}, or from {@link #parse(byte[])} when an RGB profile that is not
 * a device link, abstract or named color profile has a {@code cicp} tag (ICC.1:2022, version 4.4)
 * with PQ or HLG transfer characteristics, defined primaries, the identity matrix and full range.
 * Its ICC form is a version 4.4 matrix/TRC profile with that {@code cicp} tag; its tone curves
 * serve readers that ignore the tag, rendering neutral colors as the default tone mapping of a
 * {@link ColorTransform} does. A {@code ColorTransform} reads such a profile through its code
 * points, never through its tone curves.
 *
 * <p>Parsing validates the header and the tag directory; the tags a transform needs are decoded
 * when a {@link ColorTransform} is first created, which reports a damaged tag as
 * {@link MediaException.Malformed}.
 *
 * <p>Instances are immutable and thread-safe. Two profiles are equal when their ICC bytes are and,
 * for high-dynamic-range profiles, their {@link #colorInfo()} descriptions are.
 */
public final class ColorProfile {
    /**
     * The ICC forms of the high-dynamic-range profiles created so far, by primaries and transfer
     * characteristics; at most one per pair of constants, shared because neither part is ever
     * modified.
     */
    private static final Map<List<Object>, HdrForm> HDR_FORMS = new ConcurrentHashMap<>();

    /**
     * The limits under which the profiles Smalt writes are parsed: any number of tags.
     */
    private static final MediaLimits WRITTEN_LIMITS = MediaLimits.builder().maxEntries(Integer.MAX_VALUE).build();

    /**
     * The parsed ICC profile.
     */
    private final IccReader icc;

    /**
     * The ICC bytes.
     */
    private final byte[] bytes;

    /**
     * The high-dynamic-range description, or {@code null} for a standard-dynamic-range profile.
     */
    private final HdrSpec hdr;

    /**
     * The hash code, computed on first use; zero until then.
     */
    private int hash;

    /**
     * The colors of a named color profile, decoded on first use.
     */
    private volatile List<NamedColor> namedColors;

    /**
     * Describes a high-dynamic-range profile.
     *
     * @param red the red chromaticity
     * @param green the green chromaticity
     * @param blue the blue chromaticity
     * @param white the white chromaticity
     * @param transfer {@link TransferCharacteristics#PQ} or {@link TransferCharacteristics#HLG}
     * @param peak the peak luminance of the content in candelas per square meter
     * @param color the description the profile was created from, with the identity matrix, full range and
     * unspecified chroma siting
     */
    record HdrSpec(double[] red, double[] green, double[] blue, double[] white, TransferCharacteristics transfer,
                   double peak, ColorInfo color) {
        @Override
        public boolean equals(Object other) {
            return other instanceof HdrSpec that && Arrays.equals(red, that.red) && Arrays.equals(green, that.green)
                    && Arrays.equals(blue, that.blue) && Arrays.equals(white, that.white) && transfer == that.transfer
                    && Double.compare(peak, that.peak) == 0 && color.equals(that.color);
        }

        @Override
        public int hashCode() {
            return Objects.hash(Arrays.hashCode(red), Arrays.hashCode(green), Arrays.hashCode(blue),
                    Arrays.hashCode(white), transfer, peak, color);
        }
    }

    /**
     * Creates an ICC profile from bytes parsed elsewhere.
     *
     * @param bytes the profile bytes, owned by the new instance
     * @param icc the parsed profile
     * @param hdr the high-dynamic-range description, or {@code null}
     */
    private ColorProfile(byte[] bytes, IccReader icc, HdrSpec hdr) {
        this.icc = icc;
        this.bytes = bytes;
        this.hdr = hdr;
    }

    /**
     * Parses an ICC profile, high-dynamic-range when its {@code cicp} tag declares PQ or HLG.
     *
     * @param bytes the profile bytes, owned by the new instance
     * @return the profile
     * @throws MediaException.Malformed if the header or the tag directory is invalid
     * @throws MediaException.LimitExceeded if the directory holds more tags than the
     * {@link MediaLimits#maxEntries()} of the default limits
     */
    private static ColorProfile read(byte[] bytes) throws MediaException.Malformed, MediaException.LimitExceeded {
        var icc = new IccReader(bytes);
        return new ColorProfile(bytes, icc, cicp(icc));
    }

    /**
     * Creates a profile from bytes Smalt wrote itself, or rewrote from a profile that parsed, which are valid and
     * are parsed without the limit on the number of tags (a rewritten profile may hold one tag more than its
     * original).
     *
     * @param bytes the profile bytes, owned by the new instance
     * @param hdr the high-dynamic-range description, or {@code null} to read it from the {@code cicp} tag
     * @return the profile
     */
    private static ColorProfile written(byte[] bytes, HdrSpec hdr) {
        try {
            var icc = new IccReader(bytes, WRITTEN_LIMITS);
            return new ColorProfile(bytes, icc, hdr != null ? hdr : cicp(icc));
        } catch (MediaException.Malformed | MediaException.LimitExceeded exception) {
            throw new AssertionError("a profile Smalt writes is valid", exception);
        }
    }

    /**
     * Creates a high-dynamic-range profile and its ICC form.
     *
     * @param hdr the description
     * @param description the profile description
     * @return the profile
     */
    private static ColorProfile written(HdrSpec hdr, String description) {
        var key = List.<Object>of(hdr.color().primaries(), hdr.transfer());
        var form = HDR_FORMS.get(key);
        if (form == null) {
            var written = IccWriter.hdr(description, hdr.red(), hdr.green(), hdr.blue(), hdr.white(),
                    hdr.color().primaries().code(), hdr.transfer());
            form = new HdrForm(written, written(written, hdr).icc);
            HDR_FORMS.putIfAbsent(key, form);
        }
        return new ColorProfile(form.bytes(), form.icc(), hdr);
    }

    /**
     * Holds the ICC form of a high-dynamic-range profile.
     *
     * @param bytes the profile bytes, never modified
     * @param icc the parsed profile
     */
    private record HdrForm(byte[] bytes, IccReader icc) {
    }

    /**
     * Returns the high-dynamic-range description a profile's {@code cicp} tag declares.
     *
     * @param icc the parsed profile
     * @return the description, or {@code null} unless the profile is an RGB device profile (not a device link, abstract
     * or named color profile) and the tag declares defined primaries, PQ or HLG transfer characteristics, the identity
     * matrix and full range
     */
    private static HdrSpec cicp(IccReader icc) {
        var deviceClass = icc.deviceClass;
        if (icc.colorSpace != IccReader.signature("RGB ") || deviceClass == IccReader.signature("link")
                || deviceClass == IccReader.signature("abst") || deviceClass == IccReader.signature("nmcl")) {
            return null;
        }
        var codes = icc.cicp();
        if (codes == null || codes[2] != 0 || codes[3] != 1) {
            return null;
        }
        var primaries = ColorPrimaries.of(codes[0]);
        var transfer = TransferCharacteristics.of(codes[1]);
        if (primaries.code() != codes[0] || primaries == ColorPrimaries.UNSPECIFIED || primaries.white().isEmpty()
                || transfer.code() != codes[1]
                || (transfer != TransferCharacteristics.PQ && transfer != TransferCharacteristics.HLG)) {
            return null;
        }
        return spec(new ColorInfo(MatrixCoefficients.IDENTITY, ColorRange.FULL, primaries, transfer));
    }

    /**
     * Returns the high-dynamic-range description of a PQ or HLG color description.
     *
     * @param color the color description, with PQ or HLG transfer characteristics
     * @return the description
     */
    private static HdrSpec spec(ColorInfo color) {
        var c = Hdr.chromaticities(color.primaries());
        var peak = color.transfer() == TransferCharacteristics.PQ ? pqPeak(color) : Hdr.HLG_PEAK;
        return new HdrSpec(c[0], c[1], c[2], c[3], color.transfer(), peak, signal(color));
    }

    /**
     * Parses an ICC profile.
     *
     * @param data the profile bytes; copied
     * @return the profile
     * @throws MediaException.Malformed if the header or the tag directory is invalid
     * @throws MediaException.LimitExceeded if the directory holds more tags than the
     * {@link com.github.auties00.smalt.MediaLimits#maxEntries()} of the default limits
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static ColorProfile parse(byte[] data) throws MediaException {
        Objects.requireNonNull(data, "data");
        return read(data.clone());
    }

    /**
     * Returns the sRGB profile (IEC 61966-2-1): BT.709 primaries, D65 white and the sRGB tone
     * curve.
     *
     * @return the profile
     */
    public static ColorProfile srgb() {
        return BuiltIn.SRGB;
    }

    /**
     * Returns the Display P3 profile: DCI-P3 primaries with a D65 white and the sRGB tone curve,
     * the color space of photographs taken by recent phones.
     *
     * @return the profile
     */
    public static ColorProfile displayP3() {
        return BuiltIn.DISPLAY_P3;
    }

    /**
     * Returns a profile compatible with Adobe RGB (1998): its primaries, a D65 white and a gamma of
     * {@code 563 / 256}.
     *
     * @return the profile
     */
    public static ColorProfile adobeRgb() {
        return BuiltIn.ADOBE_RGB;
    }

    /**
     * Returns the ProPhoto RGB (ROMM RGB) profile: its primaries, a D50 white and a gamma of 1.8.
     *
     * @return the profile
     */
    public static ColorProfile proPhotoRgb() {
        return BuiltIn.PRO_PHOTO;
    }

    /**
     * Returns the ITU-R BT.709 profile: BT.709 primaries, a D65 white and the inverse of the BT.709
     * opto-electronic transfer function.
     *
     * @return the profile
     */
    public static ColorProfile rec709() {
        return BuiltIn.REC_709;
    }

    /**
     * Returns the ITU-R BT.2020 standard-dynamic-range profile: BT.2020 primaries, a D65 white and
     * the inverse of the BT.709 opto-electronic transfer function.
     *
     * @return the profile
     */
    public static ColorProfile rec2020() {
        return BuiltIn.REC_2020;
    }

    /**
     * Returns a gray profile with a gamma of 2.2.
     *
     * @return the profile
     */
    public static ColorProfile grayGamma22() {
        return BuiltIn.GRAY_22;
    }

    /**
     * Builds an RGB profile from primaries, a white point and a pure power tone curve, as a PNG
     * {@code cHRM} and {@code gAMA} chunk pair describes one.
     *
     * @param red the red primary
     * @param green the green primary
     * @param blue the blue primary
     * @param white the white point
     * @param gamma the exponent that decodes values to linear light, for example {@code 2.2} for a PNG {@code gAMA} of
     * {@code 45455}
     * @return the profile
     * @throws IllegalArgumentException if the gamma is not positive and finite, or the primaries do not span a color
     * space
     */
    public static ColorProfile rgb(Chromaticity red, Chromaticity green, Chromaticity blue, Chromaticity white,
                                   double gamma) {
        Objects.requireNonNull(red, "red");
        Objects.requireNonNull(green, "green");
        Objects.requireNonNull(blue, "blue");
        Objects.requireNonNull(white, "white");
        checkGamma(gamma);
        if (white.y() == 0) {
            throw new IllegalArgumentException("white point with y = 0");
        }
        return written(IccWriter.rgb("RGB, gamma " + gamma, xy(red), xy(green), xy(blue), xy(white),
                IccWriter.Curve.gamma(gamma)), null);
    }

    /**
     * Builds an RGB profile from primaries, a white point and a pure power tone curve per channel, as the
     * calibrated color space of a BMP {@code BITMAPV4HEADER} describes one.
     *
     * <p>With three equal exponents the profile is the one {@link #rgb(Chromaticity, Chromaticity, Chromaticity,
     * Chromaticity, double)} builds, except for its description.
     *
     * @param red the red primary
     * @param green the green primary
     * @param blue the blue primary
     * @param white the white point
     * @param redGamma the exponent that decodes red values to linear light
     * @param greenGamma the exponent that decodes green values to linear light
     * @param blueGamma the exponent that decodes blue values to linear light
     * @return the profile
     * @throws IllegalArgumentException if a gamma is not positive and finite, or the primaries do not span a color
     * space
     */
    public static ColorProfile rgb(Chromaticity red, Chromaticity green, Chromaticity blue, Chromaticity white,
                                   double redGamma, double greenGamma, double blueGamma) {
        Objects.requireNonNull(red, "red");
        Objects.requireNonNull(green, "green");
        Objects.requireNonNull(blue, "blue");
        Objects.requireNonNull(white, "white");
        checkGamma(redGamma);
        checkGamma(greenGamma);
        checkGamma(blueGamma);
        if (white.y() == 0) {
            throw new IllegalArgumentException("white point with y = 0");
        }
        return written(IccWriter.rgb("RGB, gamma " + redGamma + "/" + greenGamma + "/" + blueGamma, xy(red),
                xy(green), xy(blue), xy(white), IccWriter.Curve.gamma(redGamma), IccWriter.Curve.gamma(greenGamma),
                IccWriter.Curve.gamma(blueGamma)), null);
    }

    /**
     * Builds a gray profile with a pure power tone curve and a D65 white.
     *
     * @param gamma the exponent that decodes values to linear light
     * @return the profile
     * @throws IllegalArgumentException if the gamma is not positive and finite
     */
    public static ColorProfile gray(double gamma) {
        checkGamma(gamma);
        return written(IccWriter.gray("Gray, gamma " + gamma, new double[]{0.3127, 0.3290},
                IccWriter.Curve.gamma(gamma)), null);
    }

    /**
     * Builds an RGB display profile from primaries, a white point and one tone curve shared by the three channels.
     *
     * <p>The profile is a version 4.3 matrix/TRC profile whose colorants are the primaries adapted to D50 with the
     * Bradford transform.
     *
     * @param red the red primary
     * @param green the green primary
     * @param blue the blue primary
     * @param white the white point
     * @param curve the curve that decodes the three channels to linear light
     * @return the profile
     * @throws IllegalArgumentException if the white point has {@code y = 0}, or the primaries do not span a color
     * space
     */
    public static ColorProfile rgb(Chromaticity red, Chromaticity green, Chromaticity blue, Chromaticity white,
                                   ProfileCurve curve) {
        Objects.requireNonNull(curve, "curve");
        return rgb(red, green, blue, white, curve, curve, curve);
    }

    /**
     * Builds an RGB display profile from primaries, a white point and a tone curve per channel.
     *
     * <p>The profile is the one {@link #rgb(Chromaticity, Chromaticity, Chromaticity, Chromaticity, ProfileCurve)}
     * describes; equal curves are stored once.
     *
     * @param red the red primary
     * @param green the green primary
     * @param blue the blue primary
     * @param white the white point
     * @param redCurve the curve that decodes red values to linear light
     * @param greenCurve the curve that decodes green values to linear light
     * @param blueCurve the curve that decodes blue values to linear light
     * @return the profile
     * @throws IllegalArgumentException if the white point has {@code y = 0}, or the primaries do not span a color
     * space
     */
    public static ColorProfile rgb(Chromaticity red, Chromaticity green, Chromaticity blue, Chromaticity white,
                                   ProfileCurve redCurve, ProfileCurve greenCurve, ProfileCurve blueCurve) {
        Objects.requireNonNull(red, "red");
        Objects.requireNonNull(green, "green");
        Objects.requireNonNull(blue, "blue");
        Objects.requireNonNull(white, "white");
        Objects.requireNonNull(redCurve, "redCurve");
        Objects.requireNonNull(greenCurve, "greenCurve");
        Objects.requireNonNull(blueCurve, "blueCurve");
        if (white.y() == 0) {
            throw new IllegalArgumentException("white point with y = 0");
        }
        return written(IccWriter.rgb("RGB", xy(red), xy(green), xy(blue), xy(white), redCurve.curve(),
                greenCurve.curve(), blueCurve.curve()), null);
    }

    /**
     * Builds a gray display profile from a white point and a tone curve.
     *
     * @param white the white point
     * @param curve the curve that decodes values to linear light
     * @return the profile
     * @throws IllegalArgumentException if the white point has {@code y = 0}
     */
    public static ColorProfile gray(Chromaticity white, ProfileCurve curve) {
        Objects.requireNonNull(white, "white");
        Objects.requireNonNull(curve, "curve");
        if (white.y() == 0) {
            throw new IllegalArgumentException("white point with y = 0");
        }
        return written(IccWriter.gray("Gray", xy(white), curve.curve()), null);
    }

    /**
     * Returns the L*a*b* identity: an abstract profile from L*a*b* to L*a*b* that leaves colors unchanged.
     *
     * @apiNote A chain that starts with it reads L*a*b* values, for example
     * {@code ColorTransform.create(List.of(ColorProfile.lab(), ColorProfile.srgb()))} converts L*a*b* to sRGB.
     * @return the profile
     */
    public static ColorProfile lab() {
        return BuiltIn.LAB;
    }

    /**
     * Returns the XYZ identity: an abstract profile from D50 XYZ to D50 XYZ that leaves colors unchanged.
     *
     * @return the profile
     */
    public static ColorProfile xyz() {
        return BuiltIn.XYZ;
    }

    /**
     * Builds a device link that applies one curve to each channel of a color space, as linearization and
     * calibration curves do.
     *
     * <p>For {@link ProfileColorSpace#INK} the number of curves sets the number of inks, from 2 to 15 (an
     * {@code nCLR} space); the link has no colorant table, so it names no inks.
     *
     * @param space the color space the link reads and writes
     * @param curves the curves, one per channel of the space, in channel order
     * @return the profile
     * @throws NullPointerException if {@code curves} holds a {@code null} element
     * @throws IllegalArgumentException if the space is {@link ProfileColorSpace#OTHER}, or the number of curves is
     * not its channel count or, for {@link ProfileColorSpace#INK}, not 2 to 15
     */
    public static ColorProfile linearization(ProfileColorSpace space, List<ProfileCurve> curves) {
        Objects.requireNonNull(space, "space");
        var list = List.copyOf(curves);
        if (space == ProfileColorSpace.INK ? list.size() < 2 || list.size() > 15
                : space == ProfileColorSpace.OTHER || list.size() != space.channels()) {
            throw new IllegalArgumentException("a " + space + " linearization needs "
                    + (space == ProfileColorSpace.INK ? "2 to 15" : space.channels()) + " curves, got " + list.size());
        }
        var encoded = new IccWriter.Curve[list.size()];
        for (var i = 0; i < encoded.length; i++) {
            encoded[i] = list.get(i).curve();
        }
        return written(IccWriter.linearization("Linearization", signature(space, list.size()), encoded), null);
    }

    /**
     * Builds a CMYK device link that limits the total amount of ink.
     *
     * <p>A color whose four inks sum to more than the limit has its cyan, magenta and yellow scaled down, black
     * unchanged, so that the sum meets the limit; cyan, magenta and yellow become zero when black alone exceeds it.
     * The link samples this on 17 points per channel.
     *
     * @param limit the largest sum of the four inks, in percent, from 1 to 400
     * @return the profile
     * @throws IllegalArgumentException if the limit is NaN or outside 1 to 400
     */
    public static ColorProfile inkLimiting(double limit) {
        Checks.inRange("ink limit", limit, 1.0, 400.0);
        return written(VirtualProfiles.inkLimiting(limit), null);
    }

    /**
     * Builds an abstract profile that adjusts colors in L*a*b*: lightness and contrast, hue rotation, chroma and a
     * white balance between two color temperatures.
     *
     * <p>Each color is converted to L*, C* and h, has {@code L* = L* * contrast + brightness},
     * {@code C* = C* + saturation} and {@code h = h + hue} applied, and, with a white balance, is read relative to
     * the source white and written relative to the target white; results are clamped to the L*a*b* encoding. The
     * profile samples this on {@link LabAdjustments#gridPoints()} points per channel.
     *
     * @apiNote Put the profile between the source and the target of a chain:
     * {@code ColorTransform.create(List.of(source, ColorProfile.labAdjustment(adjustments), target))}.
     * @param adjustments the lightness, hue, chroma and white balance changes
     * @return the profile
     */
    public static ColorProfile labAdjustment(LabAdjustments adjustments) {
        Objects.requireNonNull(adjustments, "adjustments");
        return written(VirtualProfiles.labAdjustment(adjustments), null);
    }

    /**
     * Builds a device link that holds a transform.
     *
     * <p>The link converts from the transform's source color space to its target color space with a lookup table
     * sampled from the transform's 16-bit conversion, 33 points per channel for up to three source channels, 17
     * for four and 7 for more (fewer for eight or more channels, so that the table holds at most 4194304 samples);
     * on the grid points it gives the transform's 16-bit values. Its rendering intent is the one of the transform's
     * last link, and its media white the target's; the {@linkplain ColorTransform#inputColorants() colorants of
     * the source channels} and of the {@linkplain ColorTransform#outputColorants() target channels} become its
     * {@linkplain #colorants() colorant table} and its {@linkplain #outputColorants() output colorant table}, with
     * L*a*b* values. The link of a proofing transform holds the simulation of the
     * proofing device without the {@linkplain ProofingOptions#gamutCheck() gamut check}: the alarm values are not
     * part of it. A transform from a named color profile becomes a named color profile instead, whose colors keep
     * their names and connection space values and get the transform's outputs as device coordinates.
     *
     * @param transform the transform the link holds
     * @return the profile
     * @throws MediaException.Malformed if a colorant table or the media white point of a profile of the transform,
     * which the link copies, is damaged
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static ColorProfile deviceLink(ColorTransform transform) throws MediaException {
        Objects.requireNonNull(transform, "transform");
        return written(VirtualProfiles.deviceLink(transform), null);
    }

    /**
     * Returns this profile with another description.
     *
     * <p>The description tag ({@code desc}) is replaced, or added when the profile has none; every other tag and
     * header field is kept, and the MD5 profile identifier is computed again when the profile has one. A
     * high-dynamic-range profile keeps its {@link #colorInfo()}.
     *
     * @param description the description, ASCII for a version 2 profile
     * @return the profile
     * @throws IllegalArgumentException if the profile is version 2 and the description is not ASCII
     */
    public ColorProfile withDescription(String description) {
        return withText("desc", Objects.requireNonNull(description, "description"));
    }

    /**
     * Returns this profile with another copyright notice, as {@link #withDescription(String)} replaces the
     * description.
     *
     * @param copyright the copyright notice ({@code cprt}), ASCII for a version 2 profile
     * @return the profile
     * @throws IllegalArgumentException if the profile is version 2 and the notice is not ASCII
     */
    public ColorProfile withCopyright(String copyright) {
        return withText("cprt", Objects.requireNonNull(copyright, "copyright"));
    }

    /**
     * Returns this profile with a text tag replaced.
     *
     * @param signature the tag signature
     * @param text the new text of the tag
     * @return the profile
     * @throws IllegalArgumentException if the profile is version 2 and the text is not ASCII
     */
    private ColorProfile withText(String signature, String text) {
        if (!icc.isVersion4() && !StandardCharsets.US_ASCII.newEncoder().canEncode(text)) {
            throw new IllegalArgumentException("a version 2 profile holds ASCII text only");
        }
        var written = IccWriter.retag(bytes, signature, text);
        return written(written, hdr);
    }

    /**
     * Returns the ICC signature of a color space.
     *
     * @param space the color space, not {@link ProfileColorSpace#OTHER}
     * @param channels the number of channels, read for {@link ProfileColorSpace#INK} only
     * @return the four characters
     */
    private static String signature(ProfileColorSpace space, int channels) {
        return switch (space) {
            case INK -> Character.toUpperCase(Character.forDigit(channels, 16)) + "CLR";
            case GRAY -> "GRAY";
            case RGB -> "RGB ";
            case CMYK -> "CMYK";
            case CMY -> "CMY ";
            case LAB -> "Lab ";
            case XYZ -> "XYZ ";
            case YCBCR -> "YCbr";
            case OTHER -> throw new IllegalArgumentException("no signature for " + space);
        };
    }

    /**
     * Maps the color description of a video frame, or of an AVIF/HEIF {@code nclx} box, to a
     * profile.
     *
     * <p>The primaries map to their ITU-T H.273 chromaticities ({@code UNSPECIFIED} meaning
     * BT.709; the CIE XYZ axes of {@code SMPTE428} with their equal-energy white). The transfer
     * characteristics map as follows:
     * <ul>
     *   <li>{@code SRGB}, {@code BT709}, {@code SMPTE170M}, {@code BT2020_10},
     *       {@code BT2020_12}, {@code IEC61966_2_4}, {@code BT1361} and {@code UNSPECIFIED}: the sRGB
     *       tone curve, as web browsers display standard-dynamic-range video; the extended-gamut
     *       values that {@code IEC61966_2_4} and {@code BT1361} code below 0 and above 1 clip;</li>
     *   <li>{@code GAMMA22}, {@code GAMMA28} and {@code LINEAR}: the power curves 2.2, 2.8 and
     *       1.0; {@code SMPTE240M}: its own curve;</li>
     *   <li>{@code LOG100} and {@code LOG316}: the inverse of the logarithmic function, sampled
     *       into a 4096-entry table, so signal 0 is black and every positive signal is at least the
     *       bottom of the 100:1 or 316.22777:1 range;</li>
     *   <li>{@code SMPTE428}: the SMPTE ST 428-1 display function
     *       {@code L = 52.37 / 48 * V^2.6}, with the 48 candelas per square meter reference white
     *       at 1, so signals above that white clip;</li>
     *   <li>{@code PQ} and {@code HLG}: a high-dynamic-range profile, whose content peak is the
     *       mastering display's maximum luminance, else the maximum content light level, else
     *       1000 candelas per square meter (always 1000 for HLG). Its ICC form carries a
     *       {@code cicp} tag with the primaries and transfer characteristics; the mastering display
     *       and content light level stay in {@link #colorInfo()} only.</li>
     * </ul>
     * The matrix coefficients and range are not part of the profile: they convert Y'CbCr to
     * R'G'B' before the profile applies.
     *
     * @param color the color description
     * @return the profile
     */
    public static ColorProfile of(ColorInfo color) {
        Objects.requireNonNull(color, "color");
        var c = Hdr.chromaticities(color.primaries());
        var description = "CICP " + color.primaries() + " / " + color.transfer();
        return switch (color.transfer()) {
            case SRGB, BT709, SMPTE170M, BT2020_10, BT2020_12, IEC61966_2_4, BT1361, UNSPECIFIED ->
                    written(IccWriter.rgb(description, c[0], c[1], c[2], c[3], IccWriter.Curve.SRGB), null);
            case GAMMA22 -> written(IccWriter.rgb(description, c[0], c[1], c[2], c[3], IccWriter.Curve.gamma(2.2)),
                    null);
            case GAMMA28 -> written(IccWriter.rgb(description, c[0], c[1], c[2], c[3], IccWriter.Curve.gamma(2.8)),
                    null);
            case LINEAR -> written(IccWriter.rgb(description, c[0], c[1], c[2], c[3], IccWriter.Curve.gamma(1.0)),
                    null);
            case SMPTE240M -> written(IccWriter.rgb(description, c[0], c[1], c[2], c[3],
                    new IccWriter.Curve(3, 1 / 0.45, 1 / 1.1115, 0.1115 / 1.1115, 1 / 4.0, 0.0913)), null);
            case LOG100, LOG316 -> written(IccWriter.rgb(description, c[0], c[1], c[2], c[3],
                    IccWriter.Curve.sampled(color.transfer())), null);
            case SMPTE428 -> written(IccWriter.rgb(description, c[0], c[1], c[2], c[3],
                    new IccWriter.Curve(1, 2.6, StrictMath.pow(52.37 / 48, 1 / 2.6), 0)), null);
            case PQ, HLG -> {
                var spec = spec(color);
                yield written(spec, "CICP " + spec.color().primaries() + " / " + color.transfer());
            }
        };
    }

    /**
     * Returns the R'G'B' signal a high-dynamic-range profile describes.
     *
     * @param color the color description
     * @return the description with the identity matrix, full range, unspecified chroma siting and unspecified
     * primaries replaced by BT.709
     */
    private static ColorInfo signal(ColorInfo color) {
        var primaries = color.primaries() == ColorPrimaries.UNSPECIFIED ? ColorPrimaries.BT709 : color.primaries();
        return new ColorInfo(MatrixCoefficients.IDENTITY, ColorRange.FULL, primaries, color.transfer(),
                ChromaSiting.UNSPECIFIED, color.masteringDisplay(), color.contentLightLevel());
    }

    /**
     * Returns the content peak of a PQ description.
     *
     * @param color the color description
     * @return the peak luminance in candelas per square meter, within {@code 100..10000}
     */
    private static double pqPeak(ColorInfo color) {
        var peak = color.masteringDisplay().map(display -> display.maxLuminance()).filter(value -> value > 0)
                .or(() -> color.contentLightLevel().map(level -> (double) level.maxContentLightLevel())
                        .filter(value -> value > 0))
                .orElse(Hdr.HLG_PEAK);
        return Math.min(Math.max(peak, 100.0), Hdr.PQ_PEAK);
    }

    /**
     * Checks a gamma.
     *
     * @param gamma the exponent to check
     * @throws IllegalArgumentException if it is not positive and finite, or exceeds 64
     */
    private static void checkGamma(double gamma) {
        if (!(gamma > 0 && gamma <= 64)) {
            throw new IllegalArgumentException("invalid gamma " + gamma);
        }
    }

    /**
     * Converts a chromaticity to an array.
     *
     * @param chromaticity the CIE 1931 chromaticity
     * @return {@code {x, y}}
     */
    private static double[] xy(Chromaticity chromaticity) {
        return new double[]{chromaticity.x(), chromaticity.y()};
    }

    /**
     * {@return the color space of the data; {@link ProfileColorSpace#RGB} for a high-dynamic-range profile}
     */
    public ProfileColorSpace colorSpace() {
        return ProfileColorSpace.of(icc.colorSpace);
    }

    /**
     * {@return the number of channels of the data, 3 for a high-dynamic-range profile}
     */
    public int channels() {
        return IccReader.channels(icc.colorSpace);
    }

    /**
     * {@return the profile connection space, {@link ProfileColorSpace#XYZ} or {@link ProfileColorSpace#LAB}; a device
     * link reports its output space}
     */
    public ProfileColorSpace connectionSpace() {
        return ProfileColorSpace.of(icc.pcs);
    }

    /**
     * {@return the device class; {@link ProfileClass#DISPLAY} for a high-dynamic-range profile made by
     * {@link #of(ColorInfo)}}
     */
    public ProfileClass deviceClass() {
        return ProfileClass.of(icc.deviceClass);
    }

    /**
     * Returns the ICC version of the profile.
     *
     * @return the version as {@code "major.minor.bugfix"}, for example {@code "4.3.0"}; {@code "4.4.0"} for a
     * high-dynamic-range profile made by {@link #of(ColorInfo)}
     */
    public String version() {
        var version = icc.version;
        return ((version >>> 24) & 0xFF) + "." + ((version >>> 20) & 0x0F) + "." + ((version >>> 16) & 0x0F);
    }

    /**
     * Returns the rendering intent the header recommends.
     *
     * @return the intent; {@link RenderingIntent#PERCEPTUAL} when the header holds an invalid code
     */
    public RenderingIntent renderingIntent() {
        if (icc.intent < 0 || icc.intent > 3) {
            return RenderingIntent.PERCEPTUAL;
        }
        return RenderingIntent.values()[icc.intent];
    }

    /**
     * Returns the description of the profile ({@code desc} tag).
     *
     * @return the description, preferring English, or empty when the profile has none
     */
    public Optional<String> description() {
        return icc.text(IccReader.signature("desc"));
    }

    /**
     * {@return the copyright notice of the profile ({@code cprt} tag), or empty when the profile has none}
     */
    public Optional<String> copyright() {
        return icc.text(IccReader.signature("cprt"));
    }

    /**
     * Returns whether the profile is a matrix/TRC profile: an RGB profile with three colorants and
     * three tone curves, or a gray profile with a tone curve.
     *
     * @return {@code true} for a matrix/TRC profile, which the ICC form of a high-dynamic-range profile made by
     * {@link #of(ColorInfo)} is
     */
    public boolean isMatrixShaper() {
        return ProfileLuts.isMatrixShaper(icc);
    }

    /**
     * Returns the color description of a high-dynamic-range profile.
     *
     * <p>The description holds the primaries ({@link ColorPrimaries#BT709} for {@link ColorPrimaries#UNSPECIFIED},
     * which the profile takes as BT.709), the transfer characteristics and the mastering display and content
     * light level metadata given to {@link #of(ColorInfo)}; its matrix is {@link MatrixCoefficients#IDENTITY}, its
     * range {@link ColorRange#FULL} and its siting {@link ChromaSiting#UNSPECIFIED}, because the profile applies to
     * R'G'B' values. A profile parsed from ICC bytes has no mastering display or content light level, which the ICC
     * form does not hold. Writers use it to store the profile as code points, for example in a PNG {@code cICP}
     * chunk.
     *
     * @return the description, or empty for a standard-dynamic-range profile
     */
    public Optional<ColorInfo> colorInfo() {
        return hdr == null ? Optional.empty() : Optional.of(hdr.color());
    }

    /**
     * Returns whether the profile describes a high-dynamic-range signal (PQ or HLG): one that
     * {@link #of(ColorInfo)} creates, or an ICC profile whose {@code cicp} tag declares PQ or HLG.
     *
     * @return {@code true} for a high-dynamic-range profile
     */
    public boolean isHighDynamicRange() {
        return hdr != null;
    }

    /**
     * Returns the colors of a named color profile ({@code ncl2} tag), in index order.
     *
     * @return the colors, an unmodifiable list; empty unless the profile is a {@link ProfileClass#NAMED_COLOR}
     * profile
     * @throws MediaException.Malformed if the profile is a named color profile whose {@code ncl2} tag is missing or
     * damaged
     * @throws MediaException if the content cannot be handled for another reason
     */
    public List<NamedColor> namedColors() throws MediaException {
        var colors = namedColors;
        if (colors == null) {
            if (icc.deviceClass != IccReader.signature("nmcl")) {
                colors = List.of();
            } else {
                var tag = icc.namedColors();
                if (tag == null) {
                    throw new MediaException.Malformed("ICC named color profile lacks the ncl2 tag");
                }
                var xyz = icc.pcs == IccReader.signature("XYZ ");
                var list = new NamedColor[tag.count()];
                for (var i = 0; i < list.length; i++) {
                    list[i] = NamedColor.of(tag, i, xyz);
                }
                colors = List.of(list);
            }
            namedColors = colors;
        }
        return colors;
    }

    /**
     * Returns the colorants of the profile's device channels ({@code clrt} tag), in channel order.
     *
     * <p>A multi-ink ({@link ProfileColorSpace#INK}) profile names its inks this way, as ICC.1:2022 requires of
     * {@code xCLR} profiles; other profiles may also list their colorants. The values are in the
     * {@linkplain #connectionSpace() connection space} of the profile, L*a*b* for a device link.
     *
     * @return the colorants, an unmodifiable list; empty when the profile has no colorant table
     * @throws MediaException.Malformed if the {@code clrt} tag is damaged
     * @throws MediaException if the content cannot be handled for another reason
     */
    public List<Colorant> colorants() throws MediaException {
        return colorants(IccReader.signature("clrt"), icc.pcs == IccReader.signature("XYZ ")
                && icc.deviceClass != IccReader.signature("link"));
    }

    /**
     * Returns the colorants of a device link's output channels ({@code clot} tag), in channel order.
     *
     * <p>A device link whose output space is multi-ink names its inks this way; its {@link #colorants()} name its
     * input channels.
     *
     * @return the colorants, with L*a*b* values, an unmodifiable list; empty unless the profile is a
     * {@link ProfileClass#DEVICE_LINK} with a colorant table for its output
     * @throws MediaException.Malformed if the {@code clot} tag is damaged
     * @throws MediaException if the content cannot be handled for another reason
     */
    public List<Colorant> outputColorants() throws MediaException {
        if (icc.deviceClass != IccReader.signature("link")) {
            return List.of();
        }
        return colorants(IccReader.signature("clot"), false);
    }

    /**
     * Decodes a colorant table.
     *
     * @param tag the tag signature
     * @param xyz whether the values are XYZ rather than L*a*b*
     * @return the colorants, empty when the tag is absent
     */
    private List<Colorant> colorants(int tag, boolean xyz) throws MediaException.Malformed {
        var table = icc.colorants(tag);
        if (table == null) {
            return List.of();
        }
        var list = new Colorant[table.count()];
        for (var i = 0; i < list.length; i++) {
            list[i] = Colorant.of(table, i, xyz);
        }
        return List.of(list);
    }

    /**
     * Finds a color of a named color profile by name.
     *
     * <p>A color matches when its {@linkplain NamedColor#rootName() root name} or its
     * {@linkplain NamedColor#name() full name} equals {@code name}, ignoring case as
     * {@link String#equalsIgnoreCase(String)} does; the first match in index order is returned.
     *
     * @param name the root or full name of the color
     * @return the color, or empty when no color matches or the profile is not a named color profile
     * @throws MediaException.Malformed if the profile is a named color profile whose {@code ncl2} tag is missing or
     * damaged
     * @throws MediaException if the content cannot be handled for another reason
     */
    public Optional<NamedColor> namedColor(String name) throws MediaException {
        Objects.requireNonNull(name, "name");
        for (var color : namedColors()) {
            if (color.rootName().equalsIgnoreCase(name) || color.name().equalsIgnoreCase(name)) {
                return Optional.of(color);
            }
        }
        return Optional.empty();
    }

    /**
     * Holds the sRGB tone curve {@link #isSrgb()} compares against, built on first use.
     */
    private static final class SrgbReference {
        /**
         * The sRGB tone curve at the precision profiles encode it.
         */
        private static final ToneCurve CURVE = IccWriter.Curve.SRGB.toToneCurve();

        /**
         * Prevents instantiation.
         */
        private SrgbReference() {
            throw new AssertionError();
        }
    }

    /**
     * Returns whether the profile describes sRGB: an RGB matrix/TRC profile whose D50 colorants are
     * within {@code 0.002} of sRGB's and whose tone curves are within half an 8-bit code value of
     * the sRGB curve.
     *
     * @apiNote Decoders use it to skip converting images whose embedded profile is sRGB, which is the case for most of
     * them.
     *
     * @return {@code true} if converting from this profile to {@link #srgb()} would leave 8-bit values unchanged within
     * rounding
     */
    public boolean isSrgb() {
        if (this == BuiltIn.SRGB) {
            return true;
        }
        if (hdr != null || icc.colorSpace != IccReader.signature("RGB ") || !ProfileLuts.isMatrixShaper(icc)
                || hasLookupTables(icc)) {
            return false;
        }
        try {
            var colorants = ProfileLuts.colorants(icc);
            var reference = ProfileLuts.colorants(BuiltIn.SRGB.icc);
            for (var i = 0; i < 9; i++) {
                if (Math.abs(colorants[i] - reference[i]) > 0.002) {
                    return false;
                }
            }
            var curve = SrgbReference.CURVE;
            for (var tag : new String[]{"rTRC", "gTRC", "bTRC"}) {
                var trc = icc.curve(IccReader.signature(tag));
                for (var i = 0; i <= 64; i++) {
                    var x = i / 64.0f;
                    if (Math.abs(trc.evaluate(x) - curve.evaluate(x)) > 0.5f / 255.0f) {
                        return false;
                    }
                }
            }
            return true;
        } catch (MediaException exception) {
            return false;
        }
    }

    /**
     * Returns whether a profile has lookup-table tags, which take precedence over its matrix and
     * curves.
     *
     * @param icc the profile
     * @return {@code true} if an {@code A2Bn}, {@code B2An}, {@code D2Bn} or {@code B2Dn} tag is present
     */
    private static boolean hasLookupTables(IccReader icc) {
        for (var tag : new String[]{"A2B0", "A2B1", "A2B2", "B2A0", "B2A1", "B2A2", "D2B0", "D2B1", "D2B2", "D2B3",
                "B2D0", "B2D1", "B2D2", "B2D3"}) {
            if (icc.has(IccReader.signature(tag))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the ICC bytes of the profile: the bytes it was parsed from, or the profile that a
     * built-in or built profile writes.
     *
     * @return a copy of the bytes
     */
    public byte[] toByteArray() {
        return bytes.clone();
    }

    /**
     * {@return the parsed ICC profile}
     */
    IccReader icc() {
        return icc;
    }

    /**
     * {@return the high-dynamic-range description, or {@code null} for a standard-dynamic-range profile}
     */
    HdrSpec hdr() {
        return hdr;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ColorProfile that)) {
            return false;
        }
        return Arrays.equals(bytes, that.bytes) && Objects.equals(hdr, that.hdr);
    }

    @Override
    public int hashCode() {
        var h = hash;
        if (h == 0) {
            h = Arrays.hashCode(bytes);
            hash = h;
        }
        return h;
    }

    @Override
    public String toString() {
        return "ColorProfile[" + description().orElse("unnamed") + ", " + colorSpace() + ", " + deviceClass() + ", v"
                + version() + "]";
    }

    /**
     * Holds the built-in profiles, created on first use.
     */
    private static final class BuiltIn {
        /**
         * The D65 white chromaticity.
         */
        private static final double[] D65 = {0.3127, 0.3290};

        /**
         * The L*a*b* identity profile.
         */
        static final ColorProfile LAB = written(IccWriter.identity("L*a*b* identity", "Lab "), null);

        /**
         * The XYZ identity profile.
         */
        static final ColorProfile XYZ = written(IccWriter.identity("XYZ identity", "XYZ "), null);

        /**
         * The sRGB profile.
         */
        static final ColorProfile SRGB = cicp("sRGB", ColorPrimaries.BT709, IccWriter.Curve.SRGB);

        /**
         * The Display P3 profile.
         */
        static final ColorProfile DISPLAY_P3 = cicp("Display P3", ColorPrimaries.SMPTE432, IccWriter.Curve.SRGB);

        /**
         * The Adobe RGB (1998) compatible profile.
         */
        static final ColorProfile ADOBE_RGB = written(IccWriter.rgb("Adobe RGB (1998) compatible",
                new double[]{0.64, 0.33}, new double[]{0.21, 0.71}, new double[]{0.15, 0.06}, D65,
                new IccWriter.Curve(-1, 563.0 / 256.0)), null);

        /**
         * The ProPhoto RGB profile.
         */
        static final ColorProfile PRO_PHOTO = written(IccWriter.rgb("ProPhoto RGB",
                new double[]{0.7347, 0.2653}, new double[]{0.1596, 0.8404}, new double[]{0.0366, 0.0001},
                new double[]{0.3457, 0.3585}, IccWriter.Curve.gamma(1.8)), null);

        /**
         * The BT.709 profile.
         */
        static final ColorProfile REC_709 = cicp("Rec. ITU-R BT.709", ColorPrimaries.BT709, IccWriter.Curve.BT709);

        /**
         * The BT.2020 profile.
         */
        static final ColorProfile REC_2020 = cicp("Rec. ITU-R BT.2020", ColorPrimaries.BT2020, IccWriter.Curve.BT709);

        /**
         * The gray gamma 2.2 profile.
         */
        static final ColorProfile GRAY_22 = written(IccWriter.gray("Gray gamma 2.2", D65,
                IccWriter.Curve.gamma(2.2)), null);

        /**
         * Prevents instantiation.
         */
        private BuiltIn() {
            throw new AssertionError();
        }

        /**
         * Builds a matrix-shaper RGB profile from the chromaticities of CICP primaries.
         *
         * @param description the profile description
         * @param primaries the primaries, which define chromaticities
         * @param curve the transfer curve of every channel
         * @return the profile
         */
        private static ColorProfile cicp(String description, ColorPrimaries primaries, IccWriter.Curve curve) {
            var c = Hdr.chromaticities(primaries);
            return written(IccWriter.rgb(description, c[0], c[1], c[2], c[3], curve), null);
        }
    }
}
