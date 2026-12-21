package com.github.auties00.smalt.internal.sei;

import com.github.auties00.smalt.image.AmbientViewingEnvironment;
import com.github.auties00.smalt.image.ContentColorVolume;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.video.FrameSideData;
import com.github.auties00.smalt.video.OmnidirectionalVideo;
import com.github.auties00.smalt.video.h264.internal.H264BitReader;

/**
 * Collects, for the H.264 and HEVC decoders, the viewing SEI messages those standards share with Rec. ITU-T H.274,
 * and resolves which of them apply to each picture as it is output.
 *
 * <p>The messages are the ambient viewing environment (payload type 148), the content colour volume (149), the
 * equirectangular projection (150), the cubemap projection (151), the generalized cubemap projection (153), the
 * sphere rotation (154), the region-wise packing (155), the omnidirectional viewport (156) and the sample aspect ratio
 * information (204) messages of Annex D of H.264 and H.265. The three standards share the SEI payload type registry and
 * give these messages the same syntax and semantics, so {@link H274Sei} parses them, the cubemap projection message,
 * which H.274 does not define, included. Messages too short for their syntax or with values the semantics forbid are
 * skipped. When several projection messages apply to a picture, the equirectangular one is reported, else the
 * generalized cubemap one, else the cubemap one.
 *
 * <p>The ambient viewing environment applies from its picture, in decoding order, to the end of the coded video
 * sequence; the other messages follow the cancel and persistence flags of their kind in output order. An instance
 * holds the collector of one layer; {@link Output} holds the persistence state of one output stream. Neither is
 * thread-safe.
 */
public final class ViewingSei {
    /**
     * The ambient viewing environment in effect for the next picture, or {@code null}.
     */
    private AmbientViewingEnvironment ambientViewing;

    /**
     * Whether an ambient viewing environment message arrived for the next picture.
     */
    private boolean ambientPending;

    /**
     * The content colour volume message of the next picture, or {@code null}.
     */
    private H274Sei.Message<ContentColorVolume> contentColorVolume;

    /**
     * The sample aspect ratio information message of the next picture, or {@code null}.
     */
    private H274Sei.Message<Rational> sampleAspectRatio;

    /**
     * The equirectangular projection message of the next picture, or {@code null}.
     */
    private H274Sei.Message<OmnidirectionalVideo.Projection> equirectangular;

    /**
     * The generalized cubemap projection message of the next picture, or {@code null}.
     */
    private H274Sei.Message<OmnidirectionalVideo.Projection> cubemap;

    /**
     * The cubemap projection message of the next picture, or {@code null}.
     */
    private H274Sei.Message<OmnidirectionalVideo.Projection> fixedCubemap;

    /**
     * The sphere rotation message of the next picture, or {@code null}.
     */
    private H274Sei.Message<OmnidirectionalVideo.SphereRotation> sphereRotation;

    /**
     * The region-wise packing message of the next picture, or {@code null}.
     */
    private H274Sei.Message<OmnidirectionalVideo.RegionWisePacking> regionWisePacking;

    /**
     * The omnidirectional viewport message of the next picture, or {@code null}.
     */
    private H274Sei.Message<OmnidirectionalVideo.Viewports> viewports;

    /**
     * Constructs a collector with no message.
     */
    public ViewingSei() {
    }

    /**
     * The viewing messages of one picture, taken from the collector when the picture starts.
     *
     * @param ambientViewing the ambient viewing environment in effect for the picture, or {@code null}
     * @param ambientArrived whether the picture's own access unit carried an ambient viewing environment message
     * @param contentColorVolume the content colour volume message of the picture's access unit, or {@code null}
     * @param sampleAspectRatio the sample aspect ratio information message, or {@code null}
     * @param equirectangular the equirectangular projection message, or {@code null}
     * @param cubemap the generalized cubemap projection message, or {@code null}
     * @param fixedCubemap the cubemap projection message, or {@code null}
     * @param sphereRotation the sphere rotation message, or {@code null}
     * @param regionWisePacking the region-wise packing message, or {@code null}
     * @param viewports the omnidirectional viewport message, or {@code null}
     */
    public record Messages(AmbientViewingEnvironment ambientViewing, boolean ambientArrived,
                           H274Sei.Message<ContentColorVolume> contentColorVolume,
                           H274Sei.Message<Rational> sampleAspectRatio,
                           H274Sei.Message<OmnidirectionalVideo.Projection> equirectangular,
                           H274Sei.Message<OmnidirectionalVideo.Projection> cubemap,
                           H274Sei.Message<OmnidirectionalVideo.Projection> fixedCubemap,
                           H274Sei.Message<OmnidirectionalVideo.SphereRotation> sphereRotation,
                           H274Sei.Message<OmnidirectionalVideo.RegionWisePacking> regionWisePacking,
                           H274Sei.Message<OmnidirectionalVideo.Viewports> viewports) {
        /**
         * The messages of a picture that has none.
         */
        public static final Messages NONE = new Messages(null, false, null, null, null, null, null, null, null, null);

        /**
         * Returns these messages completed with those of another access unit of the same frame, for the second
         * field of a frame: each message this record lacks is taken from {@code other}.
         *
         * @param other the messages of the other access unit
         * @return the combined messages
         */
        public Messages orElse(Messages other) {
            return new Messages(ambientViewing != null ? ambientViewing : other.ambientViewing,
                    ambientArrived || other.ambientArrived,
                    contentColorVolume != null ? contentColorVolume : other.contentColorVolume,
                    sampleAspectRatio != null ? sampleAspectRatio : other.sampleAspectRatio,
                    equirectangular != null ? equirectangular : other.equirectangular,
                    cubemap != null ? cubemap : other.cubemap,
                    fixedCubemap != null ? fixedCubemap : other.fixedCubemap,
                    sphereRotation != null ? sphereRotation : other.sphereRotation,
                    regionWisePacking != null ? regionWisePacking : other.regionWisePacking,
                    viewports != null ? viewports : other.viewports);
        }
    }

    /**
     * Parses a message when it is one of the viewing messages.
     *
     * @param payloadType the SEI payload type
     * @param reader the reader positioned at the start of the payload, limited to it
     * @return whether the payload type is one of the viewing messages, parsed or ignored
     */
    public boolean parse(int payloadType, H264BitReader reader) {
        switch (payloadType) {
            case H274Sei.AMBIENT_VIEWING_ENVIRONMENT -> {
                var message = H274Sei.ambientViewing(reader);
                if (message != null) {
                    ambientViewing = message;
                    ambientPending = true;
                }
            }
            case H274Sei.CONTENT_COLOUR_VOLUME ->
                    contentColorVolume = keep(contentColorVolume, H274Sei.contentColorVolume(reader));
            case H274Sei.SAMPLE_ASPECT_RATIO_INFO ->
                    sampleAspectRatio = keep(sampleAspectRatio, H274Sei.sampleAspectRatio(reader));
            case H274Sei.EQUIRECTANGULAR_PROJECTION ->
                    equirectangular = keep(equirectangular, H274Sei.equirectangular(reader));
            case H274Sei.CUBEMAP_PROJECTION -> fixedCubemap = keep(fixedCubemap, H274Sei.cubemap(reader));
            case H274Sei.GENERALIZED_CUBEMAP_PROJECTION -> cubemap = keep(cubemap, H274Sei.generalizedCubemap(reader));
            case H274Sei.SPHERE_ROTATION -> sphereRotation = keep(sphereRotation, H274Sei.sphereRotation(reader));
            case H274Sei.REGION_WISE_PACKING ->
                    regionWisePacking = keep(regionWisePacking, H274Sei.regionWisePacking(reader));
            case H274Sei.OMNI_VIEWPORT -> viewports = keep(viewports, H274Sei.omniViewport(reader));
            default -> {
                return false;
            }
        }
        return true;
    }

    /**
     * Takes the messages of the access unit of a picture that starts, with the ambient viewing environment in
     * effect, and forgets those that apply only to it.
     *
     * <p>A decoder that knows whether the picture starts a coded video sequence only after taking its messages
     * passes them to {@link #start(Messages, boolean)} once it does.
     *
     * @return the messages of the picture
     */
    public Messages take() {
        var messages = ambientViewing == null && contentColorVolume == null && sampleAspectRatio == null
                && equirectangular == null && cubemap == null && fixedCubemap == null && sphereRotation == null
                && regionWisePacking == null && viewports == null ? Messages.NONE : new Messages(ambientViewing,
                ambientPending, contentColorVolume, sampleAspectRatio, equirectangular, cubemap, fixedCubemap,
                sphereRotation, regionWisePacking, viewports);
        clearPictureMessages();
        return messages;
    }

    /**
     * Applies the start of a coded video sequence to the messages of a picture: a picture that starts one and whose
     * access unit carries no ambient viewing environment message ends the environment of the previous sequence.
     *
     * @param messages the messages {@link #take()} gave for the picture
     * @param newSequence whether the picture starts a coded video sequence
     * @return the messages that apply to the picture
     */
    public Messages start(Messages messages, boolean newSequence) {
        if (!newSequence || messages.ambientArrived() || messages.ambientViewing() == null) {
            return messages;
        }
        ambientViewing = null;
        return new Messages(null, false, messages.contentColorVolume(), messages.sampleAspectRatio(),
                messages.equirectangular(), messages.cubemap(), messages.fixedCubemap(), messages.sphereRotation(),
                messages.regionWisePacking(), messages.viewports());
    }

    /**
     * Makes this collector hold the messages of another, for a decoder that puts a recorded state back.
     *
     * @param other the collector to copy
     */
    public void copyFrom(ViewingSei other) {
        ambientViewing = other.ambientViewing;
        ambientPending = other.ambientPending;
        contentColorVolume = other.contentColorVolume;
        sampleAspectRatio = other.sampleAspectRatio;
        equirectangular = other.equirectangular;
        cubemap = other.cubemap;
        fixedCubemap = other.fixedCubemap;
        sphereRotation = other.sphereRotation;
        regionWisePacking = other.regionWisePacking;
        viewports = other.viewports;
    }

    /**
     * Forgets the messages that apply only to the next picture, for a picture that is not decoded; the ambient
     * viewing environment stays in effect.
     */
    public void clearPictureMessages() {
        ambientPending = false;
        contentColorVolume = null;
        sampleAspectRatio = null;
        equirectangular = null;
        cubemap = null;
        fixedCubemap = null;
        sphereRotation = null;
        regionWisePacking = null;
        viewports = null;
    }

    /**
     * Adds the viewing entries {@link Output#resolve} gave to side data.
     *
     * @param sideData the side data
     * @param viewing the viewing side data
     * @return the side data with the viewing entries
     */
    public static FrameSideData merge(FrameSideData sideData, FrameSideData viewing) {
        if (viewing.isEmpty()) {
            return sideData;
        }
        if (sideData.isEmpty()) {
            return viewing;
        }
        var builder = sideData.toBuilder();
        viewing.ambientViewing().ifPresent(builder::ambientViewing);
        viewing.contentColorVolume().ifPresent(builder::contentColorVolume);
        viewing.sampleAspectRatio().ifPresent(builder::sampleAspectRatio);
        viewing.omnidirectional().ifPresent(builder::omnidirectional);
        return builder.build();
    }

    /**
     * {@return a parsed message, or the one held before when the new one is unusable}
     *
     * @param held the message held for the next picture, or {@code null}
     * @param parsed the message just parsed, or {@code null}
     * @param <T> the type of the description
     */
    private static <T> H274Sei.Message<T> keep(H274Sei.Message<T> held, H274Sei.Message<T> parsed) {
        return parsed != null ? parsed : held;
    }

    /**
     * Resolves, for one output stream, which viewing messages apply to each picture as it is output, following their
     * cancel and persistence flags.
     */
    public static final class Output {
        /**
         * The content colour volume message in effect.
         */
        private final SeiPersistence<H274Sei.Message<ContentColorVolume>> volume = new SeiPersistence<>();

        /**
         * The sample aspect ratio information message in effect.
         */
        private final SeiPersistence<H274Sei.Message<Rational>> aspect = new SeiPersistence<>();

        /**
         * The equirectangular projection message in effect.
         */
        private final SeiPersistence<H274Sei.Message<OmnidirectionalVideo.Projection>> equirectangular =
                new SeiPersistence<>();

        /**
         * The generalized cubemap projection message in effect.
         */
        private final SeiPersistence<H274Sei.Message<OmnidirectionalVideo.Projection>> cubemap =
                new SeiPersistence<>();

        /**
         * The cubemap projection message in effect.
         */
        private final SeiPersistence<H274Sei.Message<OmnidirectionalVideo.Projection>> fixedCubemap =
                new SeiPersistence<>();

        /**
         * The sphere rotation message in effect.
         */
        private final SeiPersistence<H274Sei.Message<OmnidirectionalVideo.SphereRotation>> rotation =
                new SeiPersistence<>();

        /**
         * The region-wise packing message in effect.
         */
        private final SeiPersistence<H274Sei.Message<OmnidirectionalVideo.RegionWisePacking>> region =
                new SeiPersistence<>();

        /**
         * The omnidirectional viewport message in effect.
         */
        private final SeiPersistence<H274Sei.Message<OmnidirectionalVideo.Viewports>> viewport =
                new SeiPersistence<>();

        /**
         * Constructs the state of an output stream with no message in effect.
         */
        public Output() {
        }

        /**
         * Resolves the messages that apply to a picture being output, in output order; every output picture,
         * each field of a frame included, passes here once.
         *
         * @param newSequence whether the picture starts a coded video sequence
         * @param messages the messages of the picture
         * @param packing the frame packing arrangement message that applies to the picture, or {@code null}
         * @return side data holding only the viewing entries that apply, to add with
         * {@link ViewingSei#merge(FrameSideData, FrameSideData)}
         */
        public FrameSideData resolve(boolean newSequence, Messages messages, DisplaySei.FramePackingMessage packing) {
            var volume = this.volume.resolve(newSequence, messages.contentColorVolume());
            var aspect = this.aspect.resolve(newSequence, messages.sampleAspectRatio());
            var equirectangular = this.equirectangular.resolve(newSequence, messages.equirectangular());
            var cubemap = this.cubemap.resolve(newSequence, messages.cubemap());
            var fixedCubemap = this.fixedCubemap.resolve(newSequence, messages.fixedCubemap());
            var rotation = this.rotation.resolve(newSequence, messages.sphereRotation());
            var region = this.region.resolve(newSequence, messages.regionWisePacking());
            var viewports = viewport.resolve(newSequence, messages.viewports());
            var projection = equirectangular != null ? equirectangular : cubemap != null ? cubemap : fixedCubemap;
            var omnidirectional = H274Sei.omnidirectional(projection, rotation, region, viewports,
                    packing == null ? null : packing.packing());
            var hasVolume = volume != null && volume.value() != null;
            var hasAspect = aspect != null && aspect.value() != null;
            var builder = FrameSideData.builder();
            if (messages.ambientViewing() != null) {
                builder.ambientViewing(messages.ambientViewing());
            }
            if (hasVolume) {
                builder.contentColorVolume(volume.value());
            }
            if (hasAspect) {
                builder.sampleAspectRatio(aspect.value());
            }
            if (omnidirectional != null) {
                builder.omnidirectional(omnidirectional);
            }
            return builder.build();
        }

        /**
         * Makes this resolver hold the persisting messages of another, for a decoder that puts a recorded state back.
         *
         * @param other the resolver to copy
         */
        public void copyFrom(Output other) {
            volume.copyFrom(other.volume);
            aspect.copyFrom(other.aspect);
            equirectangular.copyFrom(other.equirectangular);
            cubemap.copyFrom(other.cubemap);
            fixedCubemap.copyFrom(other.fixedCubemap);
            rotation.copyFrom(other.rotation);
            region.copyFrom(other.region);
            viewport.copyFrom(other.viewport);
        }

        /**
         * Forgets every message in effect.
         */
        public void reset() {
            volume.reset();
            aspect.reset();
            equirectangular.reset();
            cubemap.reset();
            fixedCubemap.reset();
            rotation.reset();
            region.reset();
            viewport.reset();
        }
    }
}
