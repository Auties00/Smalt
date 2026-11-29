package com.github.auties00.smalt.audio.ac3.internal;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;

import java.util.Arrays;

/**
 * Renders E-AC-3 audio objects onto a loudspeaker layout: converts the properties of each object to the Audio
 * Definition Model as ETSI TS 103 420 Annex B describes, and pans it with the object-based renderer of
 * Recommendation ITU-R BS.2127 for Cartesian metadata ({@link AllocentricPanner}).
 *
 * <p>The loudspeakers take the allocentric positions BS.2127 gives the layouts of Recommendation ITU-R BS.2051:
 * the front pair at the front corners, a single surround pair (5.1) at the back corners, the side and back pairs of
 * a 7.1 layout at the sides and the back corners, the height loudspeakers above them. A speaker-anchored object (a
 * bed channel) plays from the loudspeaker of its label when the layout has it, or from the layout's only surround
 * pair for a side or back surround; otherwise it is panned from the position of its label (table B.10). The LFE
 * objects feed the LFE channel, and are dropped by a layout without one. Instances are not thread-safe.
 *
 * @implNote This implementation reads the conversions of table B.3 as clamping x and y to [0, 1] before scaling
 * them to [-1, 1], and z to [0, 1]: the table prints {@code min(0; max(1; x))}, which would be constant, for the
 * clamp {@code max(0; min(1; x))}. A speaker-anchored object goes straight to the loudspeaker of its label, or of
 * the other surround pair of a layout with one surround pair, where BS.2127 would pan a label it does not know from
 * its table B.10 position (and so split the side surround of a 5.1 bed between the front and surround loudspeakers
 * of a 5.1 layout). The divergence has no conversion in Annex B and so does not alter the gains,
 * nor do the trim metadata; a screen-anchored position renders as a room-anchored one, the reference screen and the
 * playback screen being the same.
 */
public final class ObjectRenderer {
    /**
     * The zone {@code ZM1} of table B.19 (the back zone), {@code minX, maxX, minY, maxY, minZ, maxZ}.
     */
    private static final double[] ZM1 = {-1, 1, -1, -0.41934, -0.49900, 0.49900};

    /**
     * The zone {@code ZM2_Left} of table B.19 (the left side zone), {@code minX, maxX, minY, maxY, minZ, maxZ}.
     */
    private static final double[] ZM2_LEFT = {-1, -0.75806, -0.41934, 0.83871, -0.49900, 0.49900};

    /**
     * The zone {@code ZM2_Right} of table B.19 (the right side zone), {@code minX, maxX, minY, maxY, minZ, maxZ}.
     */
    private static final double[] ZM2_RIGHT = {0.75806, 1, -0.41934, 0.83871, -0.49900, 0.49900};

    /**
     * The zone {@code ZM3_Screen_Left} of table B.19 (the left screen zone),
     * {@code minX, maxX, minY, maxY, minZ, maxZ}.
     */
    private static final double[] ZM3_SCREEN_LEFT = {-1, -0.16129, 0.5, 1, -0.49900, 0.49900};

    /**
     * The zone {@code ZM3_Side_Left} of table B.19 (the left side zone excluded with the screen zone),
     * {@code minX, maxX, minY, maxY, minZ, maxZ}.
     */
    private static final double[] ZM3_SIDE_LEFT = {-1, -0.51611, -0.70700, 0.49999, -0.49900, 0.49900};

    /**
     * The zone {@code ZM3_Screen_Right} of table B.19 (the right screen zone),
     * {@code minX, maxX, minY, maxY, minZ, maxZ}.
     */
    private static final double[] ZM3_SCREEN_RIGHT = {0.16129, 1, 0.5, 1, -0.49900, 0.49900};

    /**
     * The zone {@code ZM3_Side_Right} of table B.19 (the right side zone excluded with the screen zone),
     * {@code minX, maxX, minY, maxY, minZ, maxZ}.
     */
    private static final double[] ZM3_SIDE_RIGHT = {0.5611, 1, -0.70700, 0.49999, -0.49900, 0.49900};

    /**
     * The zone {@code ZM4} of table B.19 (the zone outside the screen), {@code minX, maxX, minY, maxY, minZ, maxZ}.
     */
    private static final double[] ZM4 = {-1, 1, -1, 0.83871, -0.49900, 0.49900};

    /**
     * The zone {@code ZM5} of table B.19 (the zone outside the surrounds), {@code minX, maxX, minY, maxY, minZ, maxZ}.
     */
    private static final double[] ZM5 = {-1, 1, 0.5, 1, -0.49900, 0.49900};

    /**
     * The zone {@code ZU} of table B.19 (the upper zone), {@code minX, maxX, minY, maxY, minZ, maxZ}.
     */
    private static final double[] ZU = {-1, 1, -1, 1, 0.49950, 1};

    /**
     * The zone {@code ZB} of table B.19 (the lower zone), {@code minX, maxX, minY, maxY, minZ, maxZ}.
     */
    private static final double[] ZB = {-1, 1, -1, 1, -1, -0.49950};

    /**
     * The excluded zones of each zone constraints index (table B.18), without the top-bottom zones.
     */
    private static final double[][][] ZONES = {
            {}, {ZM1}, {ZM2_LEFT, ZM2_RIGHT}, {ZM3_SCREEN_LEFT, ZM3_SIDE_LEFT, ZM3_SCREEN_RIGHT, ZM3_SIDE_RIGHT},
            {ZM4}, {ZM5}, {}, {}};

    /**
     * The tolerance of the position comparisons of a speaker-anchored object.
     */
    private static final double TOLERANCE = 1e-5;

    /**
     * The target layout.
     */
    private final ChannelLayout layout;

    /**
     * The panner over the layout's loudspeakers other than the LFE.
     */
    private final AllocentricPanner panner;

    /**
     * The output channel of each loudspeaker of the panner.
     */
    private final int[] channels;

    /**
     * The output channel of the LFE, or -1.
     */
    private final int lfe;

    /**
     * The gains of the panner's loudspeakers.
     */
    private final double[] scratch;

    /**
     * Whether the layout has both a side and a back surround pair, as a 7.1 layout does.
     */
    private final boolean sevenOne;

    /**
     * Constructs a renderer for a layout.
     *
     * @param layout the layout, which {@link #supports(ChannelLayout)}
     * @throws IllegalArgumentException if the layout is not supported
     */
    public ObjectRenderer(ChannelLayout layout) {
        if (!supports(layout)) {
            throw new IllegalArgumentException("objects cannot be rendered onto " + layout.speakers());
        }
        this.layout = layout;
        var speakers = layout.speakers();
        var count = 0;
        for (var speaker : speakers) {
            count += speaker == Speaker.LOW_FREQUENCY || speaker == Speaker.LOW_FREQUENCY_2 ? 0 : 1;
        }
        var lfeChannel = speakers.indexOf(Speaker.LOW_FREQUENCY);
        this.lfe = lfeChannel >= 0 ? lfeChannel : speakers.indexOf(Speaker.LOW_FREQUENCY_2);
        var positions = new double[count][];
        var azimuths = new double[count];
        var elevations = new double[count];
        this.channels = new int[count];
        this.sevenOne = (speakers.contains(Speaker.SIDE_LEFT) || speakers.contains(Speaker.SIDE_RIGHT))
                && (speakers.contains(Speaker.BACK_LEFT) || speakers.contains(Speaker.BACK_RIGHT));
        var k = 0;
        for (var i = 0; i < speakers.size(); i++) {
            var speaker = speakers.get(i);
            if (speaker == Speaker.LOW_FREQUENCY || speaker == Speaker.LOW_FREQUENCY_2) {
                continue;
            }
            var nominal = nominal(speaker, sevenOne);
            positions[k] = allocentric(speaker, sevenOne);
            azimuths[k] = nominal[0];
            elevations[k] = nominal[1];
            channels[k++] = i;
        }
        if (count == 0) {
            this.panner = null;
            this.scratch = new double[0];
        } else {
            this.panner = new AllocentricPanner(positions, azimuths, elevations);
            this.scratch = new double[count];
        }
    }

    /**
     * Returns whether objects can be rendered onto a layout: every channel feeds a loudspeaker of Recommendation
     * ITU-R BS.2051 or an LFE, no loudspeaker repeats, and at least one channel is not an LFE.
     *
     * @param layout the output channel layout
     * @return whether the layout is supported
     */
    public static boolean supports(ChannelLayout layout) {
        if (layout.ambisonics().isPresent()) {
            return false;
        }
        var speakers = layout.speakers();
        var full = 0;
        for (var i = 0; i < speakers.size(); i++) {
            var speaker = speakers.get(i);
            if (speakers.indexOf(speaker) != i) {
                return false;
            }
            if (speaker == Speaker.LOW_FREQUENCY || speaker == Speaker.LOW_FREQUENCY_2) {
                continue;
            }
            if (allocentric(speaker, false) == null) {
                return false;
            }
            full++;
        }
        return full > 0;
    }

    /**
     * {@return the target layout}
     */
    public ChannelLayout layout() {
        return layout;
    }

    /**
     * Computes the gains of a room- or screen-anchored object.
     *
     * @param state the object's properties
     * @param gains receives the gain of each output channel, the object's gain included
     */
    public void objectGains(ObjectAudioMetadata.State state, float[] gains) {
        Arrays.fill(gains, 0, layout.channels(), 0);
        var level = level(state.gain);
        if (level == 0 || panner == null) {
            return;
        }
        double px = state.x();
        double py = state.y();
        double pz = state.z();
        if (state.distanceSpecified) {
            var dx = px - 0.5;
            var dy = py - 0.5;
            double dz = pz;
            var t = Double.POSITIVE_INFINITY;
            t = Math.min(t, boundary(0.5, dx, 0, 1));
            t = Math.min(t, boundary(0.5, dy, 0, 1));
            t = Math.min(t, boundary(0, dz, -1, 1));
            if (Double.isFinite(t)) {
                var factor = Double.isInfinite(state.distanceFactor) ? 1 : state.distanceFactor;
                px = 0.5 + factor * t * dx;
                py = 0.5 + factor * t * dy;
                pz = factor * t * dz;
            }
        }
        var x = 2 * (Math.clamp(px, 0, 1) - 0.5);
        var y = 2 * (0.5 - Math.clamp(py, 0, 1));
        var z = Math.clamp(pz, 0, 1);
        var zoneList = ZONES[state.zone];
        var zones = zoneList;
        if (!state.elevation) {
            zones = new double[zoneList.length + 2][];
            System.arraycopy(zoneList, 0, zones, 0, zoneList.length);
            zones[zoneList.length] = ZU;
            zones[zoneList.length + 1] = ZB;
        }
        panner.gains(x, y, z, state.width, state.depth, state.height, state.snap, zones, scratch);
        for (var k = 0; k < channels.length; k++) {
            gains[channels[k]] = (float) (scratch[k] * level);
        }
    }

    /**
     * Returns the ray parameter at which a ray from {@code origin} with slope {@code delta} leaves {@code [low, high]}.
     *
     * @param origin the coordinate of the ray's origin
     * @param delta the coordinate of the ray's direction
     * @param low the lower bound
     * @param high the upper bound
     * @return the parameter, or positive infinity for a ray parallel to the bounds
     */
    private static double boundary(double origin, double delta, double low, double high) {
        if (delta > 0) {
            return (high - origin) / delta;
        }
        if (delta < 0) {
            return (low - origin) / delta;
        }
        return Double.POSITIVE_INFINITY;
    }

    /**
     * Computes the gains of a speaker-anchored object or of a channel of a bed without objects.
     *
     * @param speaker the loudspeaker the channel feeds
     * @param gain the gain in dB
     * @param gains receives the gain of each output channel
     */
    public void speakerGains(Speaker speaker, float gain, float[] gains) {
        Arrays.fill(gains, 0, layout.channels(), 0);
        var level = (float) level(gain);
        if (level == 0) {
            return;
        }
        if (speaker == Speaker.LOW_FREQUENCY || speaker == Speaker.LOW_FREQUENCY_2) {
            if (lfe >= 0) {
                gains[lfe] = level;
            }
            return;
        }
        var speakers = layout.speakers();
        var direct = speakers.indexOf(speaker);
        if (direct < 0 && !sevenOne) {
            direct = speakers.indexOf(twin(speaker));
        }
        if (direct >= 0) {
            gains[direct] = level;
            return;
        }
        if (panner == null) {
            return;
        }
        var position = source(speaker);
        var closest = -1;
        var matches = 0;
        for (var k = 0; k < panner.speakers(); k++) {
            var p = panner.position(k);
            if (Math.abs(p[0] - position[0]) <= TOLERANCE && Math.abs(p[1] - position[1]) <= TOLERANCE
                    && Math.abs(p[2] - position[2]) <= TOLERANCE) {
                closest = k;
                matches++;
            }
        }
        if (matches == 1) {
            gains[channels[closest]] = level;
            return;
        }
        var partial = AllocentricPanner.point(positionsOf(), position);
        for (var k = 0; k < channels.length; k++) {
            gains[channels[k]] = (float) (partial[k] * level);
        }
    }

    /**
     * {@return the allocentric positions of the panner's loudspeakers}
     */
    private double[][] positionsOf() {
        var positions = new double[panner.speakers()][];
        for (var k = 0; k < positions.length; k++) {
            positions[k] = panner.position(k);
        }
        return positions;
    }

    /**
     * Returns the other surround pair of a 5.1 layout: the back loudspeaker of a side one and the reverse.
     *
     * @param speaker the loudspeaker
     * @return the twin, or the loudspeaker itself
     */
    private static Speaker twin(Speaker speaker) {
        return switch (speaker) {
            case SIDE_LEFT -> Speaker.BACK_LEFT;
            case SIDE_RIGHT -> Speaker.BACK_RIGHT;
            case BACK_LEFT -> Speaker.SIDE_LEFT;
            case BACK_RIGHT -> Speaker.SIDE_RIGHT;
            default -> speaker;
        };
    }

    /**
     * Returns the loudspeaker of a bed label (clause 4.4).
     *
     * @param label the bed label
     * @return the loudspeaker
     */
    public static Speaker speaker(ObjectAudioMetadata.Label label) {
        return switch (label) {
            case L -> Speaker.FRONT_LEFT;
            case R -> Speaker.FRONT_RIGHT;
            case C -> Speaker.FRONT_CENTER;
            case LFE -> Speaker.LOW_FREQUENCY;
            case LS -> Speaker.SIDE_LEFT;
            case RS -> Speaker.SIDE_RIGHT;
            case LB -> Speaker.BACK_LEFT;
            case RB -> Speaker.BACK_RIGHT;
            case TFL -> Speaker.TOP_FRONT_LEFT;
            case TFR -> Speaker.TOP_FRONT_RIGHT;
            case TSL -> Speaker.TOP_SIDE_LEFT;
            case TSR -> Speaker.TOP_SIDE_RIGHT;
            case TBL -> Speaker.TOP_BACK_LEFT;
            case TBR -> Speaker.TOP_BACK_RIGHT;
            case LW -> Speaker.WIDE_LEFT;
            case RW -> Speaker.WIDE_RIGHT;
            case LFE2 -> Speaker.LOW_FREQUENCY_2;
        };
    }

    /**
     * Returns the position a channel feeding a loudspeaker is panned from: the room-centric position of table B.10
     * for the loudspeakers of the bed labels, and the BS.2051 allocentric position for the others.
     *
     * @param speaker the loudspeaker
     * @return its X, Y and Z coordinates
     */
    private static double[] source(Speaker speaker) {
        return switch (speaker) {
            case SIDE_LEFT -> new double[]{-1, 0, 0};
            case SIDE_RIGHT -> new double[]{1, 0, 0};
            case WIDE_LEFT -> new double[]{-1, 0.677419, 0};
            case WIDE_RIGHT -> new double[]{1, 0.677419, 0};
            case SURROUND_DIRECT_LEFT -> new double[]{-1, -0.5, 0};
            case SURROUND_DIRECT_RIGHT -> new double[]{1, -0.5, 0};
            default -> {
                var position = allocentric(speaker, true);
                yield position != null ? position : new double[]{0, 1, 0};
            }
        };
    }

    /**
     * Returns the allocentric position of a loudspeaker of a target layout (BS.2127 table of allocentric
     * positions).
     *
     * @param speaker the loudspeaker
     * @param sevenOne whether the layout has both side and back surround pairs
     * @return its X, Y and Z coordinates, or {@code null} for a loudspeaker without one
     */
    private static double[] allocentric(Speaker speaker, boolean sevenOne) {
        return switch (speaker) {
            case FRONT_LEFT -> new double[]{-1, 1, 0};
            case FRONT_RIGHT -> new double[]{1, 1, 0};
            case FRONT_CENTER -> new double[]{0, 1, 0};
            case SIDE_LEFT -> sevenOne ? new double[]{-1, 0, 0} : new double[]{-1, -1, 0};
            case SIDE_RIGHT -> sevenOne ? new double[]{1, 0, 0} : new double[]{1, -1, 0};
            case BACK_LEFT -> new double[]{-1, -1, 0};
            case BACK_RIGHT -> new double[]{1, -1, 0};
            case BACK_CENTER -> new double[]{0, -1, 0};
            case WIDE_LEFT -> new double[]{-1, 0.414214, 0};
            case WIDE_RIGHT -> new double[]{1, 0.414214, 0};
            case TOP_FRONT_LEFT -> new double[]{-1, 1, 1};
            case TOP_FRONT_RIGHT -> new double[]{1, 1, 1};
            case TOP_FRONT_CENTER -> new double[]{0, 1, 1};
            case TOP_SIDE_LEFT -> new double[]{-1, 0, 1};
            case TOP_SIDE_RIGHT -> new double[]{1, 0, 1};
            case TOP_CENTER -> new double[]{0, 0, 1};
            case TOP_BACK_LEFT -> new double[]{-1, -1, 1};
            case TOP_BACK_RIGHT -> new double[]{1, -1, 1};
            case TOP_BACK_CENTER -> new double[]{0, -1, 1};
            case BOTTOM_FRONT_LEFT -> new double[]{-1, 1, -1};
            case BOTTOM_FRONT_RIGHT -> new double[]{1, 1, -1};
            case BOTTOM_FRONT_CENTER -> new double[]{0, 1, -1};
            default -> null;
        };
    }

    /**
     * Returns the nominal polar position of a loudspeaker of a target layout (BS.2051), used for zone exclusion and
     * the channel lock tie break.
     *
     * @param speaker the loudspeaker
     * @param sevenOne whether the layout has both side and back surround pairs
     * @return its azimuth and elevation in degrees
     */
    private static double[] nominal(Speaker speaker, boolean sevenOne) {
        return switch (speaker) {
            case FRONT_LEFT -> new double[]{30, 0};
            case FRONT_RIGHT -> new double[]{-30, 0};
            case SIDE_LEFT -> new double[]{sevenOne ? 90 : 110, 0};
            case SIDE_RIGHT -> new double[]{sevenOne ? -90 : -110, 0};
            case BACK_LEFT -> new double[]{sevenOne ? 135 : 110, 0};
            case BACK_RIGHT -> new double[]{sevenOne ? -135 : -110, 0};
            case BACK_CENTER -> new double[]{180, 0};
            case WIDE_LEFT -> new double[]{60, 0};
            case WIDE_RIGHT -> new double[]{-60, 0};
            case TOP_FRONT_LEFT -> new double[]{sevenOne ? 45 : 30, 30};
            case TOP_FRONT_RIGHT -> new double[]{sevenOne ? -45 : -30, 30};
            case TOP_FRONT_CENTER -> new double[]{0, 30};
            case TOP_SIDE_LEFT -> new double[]{90, 30};
            case TOP_SIDE_RIGHT -> new double[]{-90, 30};
            case TOP_CENTER -> new double[]{0, 90};
            case TOP_BACK_LEFT -> new double[]{sevenOne ? 135 : 110, 30};
            case TOP_BACK_RIGHT -> new double[]{sevenOne ? -135 : -110, 30};
            case TOP_BACK_CENTER -> new double[]{180, 30};
            case BOTTOM_FRONT_LEFT -> new double[]{45, -30};
            case BOTTOM_FRONT_RIGHT -> new double[]{-45, -30};
            case BOTTOM_FRONT_CENTER -> new double[]{0, -30};
            default -> new double[]{0, 0};
        };
    }

    /**
     * Converts a gain in dB to a linear factor.
     *
     * @param decibels the gain, possibly negative infinity
     * @return the factor
     */
    private static double level(float decibels) {
        return decibels == Float.NEGATIVE_INFINITY ? 0 : StrictMath.pow(10, decibels / 20.0);
    }
}
