package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.heif.BoxCursor;
import com.github.auties00.smalt.track.SphericalVideo;
import com.github.auties00.smalt.track.StereoMode;
import com.github.auties00.smalt.track.StereoVideo;

/**
 * Reads and writes Apple's video extended usage box ({@code vexu}) of a visual sample entry and the horizontal field
 * of view box ({@code hfov}) beside it, as "ISO Base Media File Format and Apple HEVC Stereo Video" defines them:
 * <ul>
 *   <li>the stereo view box {@code eyes}, a plain box holding the full boxes {@code stri} (one byte whose bits 0 to
 *       3 are has-left-eye, has-right-eye, has-additional-views and eye-views-reversed), {@code hero} (the hero eye:
 *       0 none, 1 left, 2 right), {@code cams} with {@code blin} (the camera baseline in micrometers, 32 bits) and
 *       {@code cmfy} with {@code dadj} (the horizontal disparity adjustment in ten-thousandths of the picture width,
 *       signed 32 bits);</li>
 *   <li>the projection box {@code proj} with {@code prji}, whose four-character projection kind {@code equi} is an
 *       equirectangular projection ({@code rect}, the flat picture, and the half-equirectangular and fisheye kinds
 *       have no {@link SphericalVideo.Projection});</li>
 *   <li>the view packing box {@code pack} with {@code pkin}, whose packing kind {@code side} is side by side and
 *       {@code over} top and bottom;</li>
 *   <li>{@code hfov}, a plain box holding the horizontal field of view in thousandths of a degree, 32 bits.</li>
 * </ul>
 * A child box that is truncated or of an unknown version is ignored.
 */
final class VexuBoxes {
    /**
     * The {@code stri} bit of a view for the left eye.
     */
    private static final int LEFT_EYE = 1;

    /**
     * The {@code stri} bit of a view for the right eye.
     */
    private static final int RIGHT_EYE = 2;

    /**
     * The {@code stri} bit of views beyond the two eyes.
     */
    private static final int ADDITIONAL_VIEWS = 4;

    /**
     * The {@code stri} bit of swapped eye views.
     */
    private static final int VIEWS_REVERSED = 8;

    /**
     * The {@code stri} flags, or {@code -1} without an {@code eyes} box holding one.
     */
    private int views = -1;

    /**
     * The hero eye.
     */
    private StereoVideo.Eye hero = StereoVideo.Eye.NONE;

    /**
     * The camera baseline in micrometers, or {@code 0}.
     */
    private long baseline;

    /**
     * The horizontal disparity adjustment, or {@code 0}.
     */
    private int disparity;

    /**
     * The {@code prji} projection kind, or {@code 0}.
     */
    private int projection;

    /**
     * The {@code pkin} packing kind, or {@code 0}.
     */
    private int packing;

    private VexuBoxes() {
    }

    /**
     * Parses the payload of a {@code vexu} box.
     *
     * @param vexu the payload
     * @return the boxes it holds
     */
    static VexuBoxes parse(BoxCursor vexu) {
        var boxes = new VexuBoxes();
        try {
            while (vexu.hasBox()) {
                var box = vexu.nextBox();
                switch (box.type()) {
                    case BoxTypes.EYES -> boxes.parseEyes(box);
                    case BoxTypes.PROJ -> boxes.projection = kind(box, BoxTypes.PRJI);
                    case BoxTypes.PACK -> boxes.packing = kind(box, BoxTypes.PKIN);
                    default -> {
                    }
                }
            }
        } catch (MediaException.Malformed ignored) {
            // the boxes read before the damage are kept, as the metadata is descriptive
        }
        return boxes;
    }

    /**
     * Parses the payload of an {@code eyes} box.
     *
     * @param eyes the payload
     */
    private void parseEyes(BoxCursor eyes) throws MediaException.Malformed {
        while (eyes.hasBox()) {
            var box = eyes.nextBox();
            switch (box.type()) {
                case BoxTypes.STRI -> {
                    if (box.remaining() >= 5 && box.fullBoxHeader() >>> 24 == 0) {
                        views = box.u8() & 0xF;
                    }
                }
                case BoxTypes.HERO -> {
                    if (box.remaining() >= 5 && box.fullBoxHeader() >>> 24 == 0) {
                        hero = switch (box.u8()) {
                            case 1 -> StereoVideo.Eye.LEFT;
                            case 2 -> StereoVideo.Eye.RIGHT;
                            default -> StereoVideo.Eye.NONE;
                        };
                    }
                }
                case BoxTypes.CAMS -> {
                    var blin = child(box, BoxTypes.BLIN);
                    if (blin != null && blin.remaining() >= 4) {
                        baseline = blin.u32();
                    }
                }
                case BoxTypes.CMFY -> {
                    var dadj = child(box, BoxTypes.DADJ);
                    if (dadj != null && dadj.remaining() >= 4) {
                        var value = dadj.s32();
                        disparity = Math.clamp(value, -10000, 10000);
                    }
                }
                default -> {
                }
            }
        }
    }

    /**
     * Returns the payload of the first child of a type, past the header of its version 0 full box.
     *
     * @param parent the payload of the parent box
     * @param type the type of the child
     * @return the payload, or {@code null} without such a child of version 0
     */
    private static BoxCursor child(BoxCursor parent, int type) throws MediaException.Malformed {
        while (parent.hasBox()) {
            var box = parent.nextBox();
            if (box.type() == type && box.remaining() >= 4 && box.fullBoxHeader() >>> 24 == 0) {
                return box;
            }
        }
        return null;
    }

    /**
     * Returns the four-character kind of the {@code prji} or {@code pkin} box of a {@code proj} or {@code pack} box.
     *
     * @param parent the payload of the parent box
     * @param type {@link BoxTypes#PRJI} or {@link BoxTypes#PKIN}
     * @return the kind, or {@code 0} without one
     */
    private static int kind(BoxCursor parent, int type) throws MediaException.Malformed {
        var box = child(parent, type);
        return box != null && box.remaining() >= 4 ? box.s32() : 0;
    }

    /**
     * Returns the spherical projection the {@code proj} box declares.
     *
     * @return the full equirectangular projection for {@code equi}, or {@code null} for no projection box or another
     * kind
     */
    SphericalVideo spherical() {
        return projection == BoxTypes.EQUI ? SphericalVideo.of(SphericalVideo.Equirectangular.FULL) : null;
    }

    /**
     * Returns the stereo mode the {@code pack} box declares, its eye order from the {@code stri} box.
     *
     * @return the mode, or {@code null} for no packing box or another kind
     */
    StereoMode packing() {
        var reversed = views >= 0 && (views & VIEWS_REVERSED) != 0;
        return switch (packing) {
            case 0x73696465 -> reversed ? StereoMode.SIDE_BY_SIDE_RIGHT_FIRST : StereoMode.SIDE_BY_SIDE_LEFT_FIRST;
            case 0x6F766572 -> reversed ? StereoMode.TOP_BOTTOM_RIGHT_FIRST : StereoMode.TOP_BOTTOM_LEFT_FIRST;
            default -> null;
        };
    }

    /**
     * Returns the eye views and camera geometry of the boxes.
     *
     * @param fieldOfView the horizontal field of view of the {@code hfov} box, or {@code 0}
     * @return the description, or {@code null} when the {@code vexu} box has no {@code eyes} box and there is no
     * field of view
     */
    StereoVideo stereoVideo(long fieldOfView) {
        if (views < 0 && fieldOfView <= 0) {
            return null;
        }
        var flags = Math.max(views, 0);
        return new StereoVideo((flags & LEFT_EYE) != 0, (flags & RIGHT_EYE) != 0, (flags & ADDITIONAL_VIEWS) != 0,
                (flags & VIEWS_REVERSED) != 0, hero, baseline, disparity, Math.max(fieldOfView, 0));
    }

    /**
     * Writes a description as a {@code vexu} box holding an {@code eyes} box, then the {@code hfov} box of its
     * field of view. A description that declares neither eye nor any other view writes no {@code vexu} box, and one
     * without a field of view no {@code hfov} box; the baseline, hero eye and disparity are written only when
     * declared.
     *
     * @param writer the box writer
     * @param stereo the description
     */
    static void write(BoxWriter writer, StereoVideo stereo) {
        var views = (stereo.leftEye() ? LEFT_EYE : 0) | (stereo.rightEye() ? RIGHT_EYE : 0)
                | (stereo.additionalViews() ? ADDITIONAL_VIEWS : 0) | (stereo.viewsReversed() ? VIEWS_REVERSED : 0);
        if (views != 0) {
            writer.begin(BoxTypes.VEXU);
            writer.begin(BoxTypes.EYES);
            writer.beginFull(BoxTypes.STRI, 0, 0);
            writer.u8(views);
            writer.end();
            if (stereo.heroEye() != StereoVideo.Eye.NONE) {
                writer.beginFull(BoxTypes.HERO, 0, 0);
                writer.u8(stereo.heroEye() == StereoVideo.Eye.LEFT ? 1 : 2);
                writer.end();
            }
            if (stereo.baseline() > 0) {
                writer.begin(BoxTypes.CAMS);
                writer.beginFull(BoxTypes.BLIN, 0, 0);
                writer.u32(stereo.baseline());
                writer.end();
                writer.end();
            }
            if (stereo.disparityAdjustment() != 0) {
                writer.begin(BoxTypes.CMFY);
                writer.beginFull(BoxTypes.DADJ, 0, 0);
                writer.u32(stereo.disparityAdjustment() & 0xFFFFFFFFL);
                writer.end();
                writer.end();
            }
            writer.end();
            writer.end();
        }
        if (stereo.horizontalFieldOfView() > 0) {
            writer.begin(BoxTypes.HFOV);
            writer.u32(stereo.horizontalFieldOfView());
            writer.end();
        }
    }
}
