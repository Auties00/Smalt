package com.github.auties00.smalt.video;

import com.github.auties00.smalt.container.Timecode;
import com.github.auties00.smalt.image.AmbientViewingEnvironment;
import com.github.auties00.smalt.image.ContentColorVolume;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.track.Rational;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Holds the display information a decoder attaches to one {@link VideoFrame}: how the frame's
 * fields are scanned and repeated, whether it packs the two views of a stereoscopic pair, how
 * to orient it for display, which layer of a multi-layer stream it shows, the closed captions it carries, the
 * viewing environment and color volume its content was made for, the shape of its samples, how an
 * omnidirectional frame maps onto a sphere, its dynamic HDR metadata (HDR10+ and the Dolby Vision reference
 * processing unit), the active format, bars and pan-scan rectangles that frame its picture for displays of another
 * aspect ratio, and its time codes.
 *
 * <p>Decoders fill the entries from the messages the stream carries (for H.264 and HEVC, the
 * picture timing, frame packing arrangement, display orientation, caption, registered user data, pan-scan
 * rectangle, time code and Rec. ITU-T H.274 SEI messages, the Dolby Vision NAL units of HEVC, the layers an
 * HEVC video parameter set describes and the views of an H.264 multiview stream) and leave the
 * others absent; a frame the stream says nothing about carries {@link #NONE}. An encoder that can carry an entry
 * in its bitstream writes it.
 *
 * <p>Instances are immutable and thread-safe.
 */
public final class FrameSideData {
    /**
     * The side data of a frame that carries none.
     */
    public static final FrameSideData NONE = new FrameSideData(null, 0, null, null, null, null, null, null, null,
            null, null, null, -1, null, null, List.of());

    /**
     * The scan of the frame, or {@code null}.
     */
    private final FieldOrder fieldOrder;

    /**
     * The extra field periods the frame is displayed for.
     */
    private final int repeatedFields;

    /**
     * The stereoscopic packing, or {@code null}.
     */
    private final FramePacking framePacking;

    /**
     * The display orientation, or {@code null}.
     */
    private final Orientation orientation;

    /**
     * The layer of the frame, or {@code null}.
     */
    private final VideoLayer layer;

    /**
     * The caption data of the frame, or {@code null}.
     */
    private final byte[] closedCaptions;

    /**
     * The ambient viewing environment, or {@code null}.
     */
    private final AmbientViewingEnvironment ambientViewing;

    /**
     * The content color volume, or {@code null}.
     */
    private final ContentColorVolume contentColorVolume;

    /**
     * The sample aspect ratio, or {@code null}.
     */
    private final Rational sampleAspectRatio;

    /**
     * The omnidirectional video description, or {@code null}.
     */
    private final OmnidirectionalVideo omnidirectional;

    /**
     * The HDR10+ message, or {@code null}.
     */
    private final byte[] hdr10Plus;

    /**
     * The Dolby Vision reference processing unit, or {@code null}.
     */
    private final byte[] dolbyVisionRpu;

    /**
     * The active format, from 0 to 15, or -1.
     */
    private final int activeFormat;

    /**
     * The bar data, or {@code null}.
     */
    private final BarData barData;

    /**
     * The pan-scan rectangles, or {@code null}.
     */
    private final PanScan panScan;

    /**
     * The time codes, empty for none.
     */
    private final List<Timecode> timecodes;

    /**
     * Constructs side data from validated components.
     *
     * @param fieldOrder the scan, or {@code null}
     * @param repeatedFields the extra field periods, from 0 to 6
     * @param framePacking the packing, or {@code null}
     * @param orientation the orientation, or {@code null}
     * @param layer the layer, or {@code null}
     * @param closedCaptions the caption data, owned by the instance, or {@code null}
     * @param ambientViewing the ambient viewing environment, or {@code null}
     * @param contentColorVolume the content color volume, or {@code null}
     * @param sampleAspectRatio the sample aspect ratio, or {@code null}
     * @param omnidirectional the omnidirectional video description, or {@code null}
     * @param hdr10Plus the HDR10+ message, owned by the instance, or {@code null}
     * @param dolbyVisionRpu the Dolby Vision reference processing unit, owned by the instance, or {@code null}
     * @param activeFormat the active format, from 0 to 15, or -1
     * @param barData the bar data, or {@code null}
     * @param panScan the pan-scan rectangles, or {@code null}
     * @param timecodes the time codes, immutable, empty for none
     */
    private FrameSideData(FieldOrder fieldOrder, int repeatedFields, FramePacking framePacking,
                          Orientation orientation, VideoLayer layer, byte[] closedCaptions,
                          AmbientViewingEnvironment ambientViewing, ContentColorVolume contentColorVolume,
                          Rational sampleAspectRatio, OmnidirectionalVideo omnidirectional, byte[] hdr10Plus,
                          byte[] dolbyVisionRpu, int activeFormat, BarData barData, PanScan panScan,
                          List<Timecode> timecodes) {
        this.fieldOrder = fieldOrder;
        this.repeatedFields = repeatedFields;
        this.framePacking = framePacking;
        this.orientation = orientation;
        this.layer = layer;
        this.closedCaptions = closedCaptions;
        this.ambientViewing = ambientViewing;
        this.contentColorVolume = contentColorVolume;
        this.sampleAspectRatio = sampleAspectRatio;
        this.omnidirectional = omnidirectional;
        this.hdr10Plus = hdr10Plus;
        this.dolbyVisionRpu = dolbyVisionRpu;
        this.activeFormat = activeFormat;
        this.barData = barData;
        this.panScan = panScan;
        this.timecodes = timecodes;
    }

    /**
     * Returns a builder of side data, initially empty.
     *
     * @return the builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns a builder initialized with the entries of this side data.
     *
     * @return the builder
     */
    public Builder toBuilder() {
        var builder = new Builder();
        builder.fieldOrder = fieldOrder;
        builder.repeatedFields = repeatedFields;
        builder.framePacking = framePacking;
        builder.orientation = orientation;
        builder.layer = layer;
        builder.closedCaptions = closedCaptions;
        builder.ambientViewing = ambientViewing;
        builder.contentColorVolume = contentColorVolume;
        builder.sampleAspectRatio = sampleAspectRatio;
        builder.omnidirectional = omnidirectional;
        builder.hdr10Plus = hdr10Plus;
        builder.dolbyVisionRpu = dolbyVisionRpu;
        builder.activeFormat = activeFormat;
        builder.barData = barData;
        builder.panScan = panScan;
        builder.timecodes = timecodes;
        return builder;
    }

    /**
     * Returns how the rows of the frame are scanned in time, as the stream signals it.
     *
     * <p>For H.264 and HEVC this comes from the {@code pic_struct} of the picture timing SEI
     * message: {@link FieldOrder#TOP_FIRST} for a frame shown top field first,
     * {@link FieldOrder#BOTTOM_FIRST} for one shown bottom field first, and
     * {@link FieldOrder#PROGRESSIVE} for a frame shown as a whole, doubled or tripled included. A
     * frame the decoder wove from two field pictures reports the parity of the field that comes
     * first.
     *
     * @return the scan, or empty when the stream does not signal it
     */
    public Optional<FieldOrder> fieldOrder() {
        return Optional.ofNullable(fieldOrder);
    }

    /**
     * Returns the number of field periods the frame is displayed for beyond its own two: 1 when
     * its first field is shown again after the second, 2 when the frame is shown twice, 4 when
     * it is shown three times and 6 when it is shown four times (a VC-1 frame with {@code RPTFRM}
     * 3).
     *
     * <p>A decoder that derives a frame's duration from the nominal frame rate already includes
     * these periods in {@link VideoFrame#duration()}.
     *
     * @return the extra field periods, from 0 to 6
     */
    public int repeatedFields() {
        return repeatedFields;
    }

    /**
     * Returns how the frame packs the two views of a stereoscopic pair.
     *
     * @return the packing, or empty when the stream does not signal one
     */
    public Optional<FramePacking> framePacking() {
        return Optional.ofNullable(framePacking);
    }

    /**
     * Returns the transform a viewer applies to the frame to display it upright.
     *
     * <p>For H.264 and HEVC this comes from the display orientation SEI message, whose flips
     * apply before its counterclockwise rotation; a rotation that is not a multiple of 90 degrees
     * is rounded to the nearest one.
     *
     * @return the orientation, or empty when the stream does not signal one
     */
    public Optional<Orientation> orientation() {
        return Optional.ofNullable(orientation);
    }

    /**
     * Returns the layer of a multi-layer stream that the frame shows.
     *
     * <p>The HEVC and H.264 decoders set it on every frame when they output more than the base
     * layer or base view of a stream with several layers or views, and leave it absent otherwise.
     *
     * @return the layer, or empty when the frame comes from a single layer stream or only its base
     * layer is output
     */
    public Optional<VideoLayer> layer() {
        return Optional.ofNullable(layer);
    }

    /**
     * Returns the closed captions the frame carries, as ATSC A/53 {@code cc_data} constructs.
     *
     * <p>The bytes are the constructs of the {@link com.github.auties00.smalt.track.Codec#CEA_708} packet form,
     * three per construct, in the order the stream carries them: for H.264 and HEVC, those of the ATSC caption SEI
     * messages of the picture's access unit, attached to the frame in output order. The H.264 encoder writes them
     * back as such a message.
     *
     * @return a copy of the caption data, or empty when the frame carries none
     */
    public Optional<byte[]> closedCaptions() {
        return closedCaptions == null ? Optional.empty() : Optional.of(closedCaptions.clone());
    }

    /**
     * Returns the nominal ambient viewing environment the content was made for.
     *
     * <p>For H.264 and HEVC this comes from the ambient viewing environment SEI message, which applies to every
     * picture of its coded video sequence.
     *
     * @return the environment, or empty when the stream does not signal one
     */
    public Optional<AmbientViewingEnvironment> ambientViewing() {
        return Optional.ofNullable(ambientViewing);
    }

    /**
     * Returns the color volume the content of the frame is expected to occupy.
     *
     * <p>For H.264 and HEVC this comes from the content colour volume SEI message, with the persistence its flags
     * give.
     *
     * @return the color volume, or empty when the stream does not signal one
     */
    public Optional<ContentColorVolume> contentColorVolume() {
        return Optional.ofNullable(contentColorVolume);
    }

    /**
     * Returns the sample aspect ratio of the frame when the stream signals it for the frame, overriding the one of
     * the track.
     *
     * <p>For H.264 and HEVC this comes from the sample aspect ratio information SEI message, with the persistence
     * its flags give; the ratio of a message whose {@code sari_aspect_ratio_idc} is reserved, or whose width or
     * height is 0, is left out.
     *
     * @return the width of a sample divided by its height, or empty when the stream does not signal it for the frame
     */
    public Optional<Rational> sampleAspectRatio() {
        return Optional.ofNullable(sampleAspectRatio);
    }

    /**
     * Returns how the frame maps onto a sphere when it is a picture of omnidirectional (360-degree) video.
     *
     * <p>For H.264 and HEVC this comes from the equirectangular projection, cubemap projection, generalized cubemap
     * projection, sphere rotation, region-wise packing and omnidirectional viewport SEI messages, each with the
     * persistence its flags give.
     *
     * @return the description, or empty when the stream signals none of those messages for the frame
     */
    public Optional<OmnidirectionalVideo> omnidirectional() {
        return Optional.ofNullable(omnidirectional);
    }

    /**
     * Returns the HDR10+ dynamic metadata of the frame (SMPTE ST 2094-40 application 4), as an ITU-T T.35 message.
     *
     * <p>The bytes start at {@code itu_t_t35_country_code} 0xB5, followed by the terminal provider code 0x003C, the
     * provider-oriented code 0x0001, the application identifier 4 and the ST 2094-40 metadata: the form of
     * {@link com.github.auties00.smalt.track.PacketSideData#hdr10Plus()}. For H.264 and HEVC this is the
     * {@code user_data_registered_itu_t_t35} SEI message of the picture's access unit that carries it, which
     * applies to that picture only; the H.264 and HEVC encoders write it back as such a message.
     *
     * @return a copy of the message, or empty when the frame carries none
     */
    public Optional<byte[]> hdr10Plus() {
        return hdr10Plus == null ? Optional.empty() : Optional.of(hdr10Plus.clone());
    }

    /**
     * Returns the Dolby Vision reference processing unit (RPU) of the frame (ETSI GS CCM 001), which maps the
     * frame to its Dolby Vision rendition and carries its display management metadata.
     *
     * <p>The bytes run from the {@code rpu_nal_prefix} 0x19 to the {@code 0x80} that ends the unit, without
     * emulation prevention bytes. For HEVC this is the NAL unit of type 62 of the picture's access unit; the HEVC
     * encoder writes it back as such a NAL unit, the last of the access unit.
     *
     * @return a copy of the unit, or empty when the frame carries none
     */
    public Optional<byte[]> dolbyVisionRpu() {
        return dolbyVisionRpu == null ? Optional.empty() : Optional.of(dolbyVisionRpu.clone());
    }

    /**
     * Returns the active format description (AFD) of the frame: the {@code active_format} code of ETSI TS 101 154
     * Annex B and SMPTE ST 2016-1 that tells which area of the frame holds the picture, for example 8 for a
     * picture that fills the frame, 9 for a 4:3 picture centred in it and 10 for a 16:9 one.
     *
     * <p>For H.264 and HEVC this comes from the {@code DTG1} active format data of a
     * {@code user_data_registered_itu_t_t35} SEI message of the picture's access unit; the H.264 and HEVC encoders
     * write it back as such a message.
     *
     * @return the code, from 0 to 15, or empty when the frame carries none
     */
    public OptionalInt activeFormat() {
        return activeFormat < 0 ? OptionalInt.empty() : OptionalInt.of(activeFormat);
    }

    /**
     * Returns the bars that letterbox or pillarbox the picture of the frame.
     *
     * <p>For H.264 and HEVC this comes from the ATSC {@code GA94} bar data of a
     * {@code user_data_registered_itu_t_t35} SEI message of the picture's access unit; the H.264 and HEVC encoders
     * write it back as such a message.
     *
     * @return the bars, or empty when the frame carries none
     */
    public Optional<BarData> barData() {
        return Optional.ofNullable(barData);
    }

    /**
     * Returns the pan-scan rectangles of the frame.
     *
     * <p>For H.264 and HEVC this comes from the pan-scan rectangle SEI message, with the persistence its
     * repetition period or persistence flag gives.
     *
     * @return the rectangles, or empty when the stream signals none for the frame
     */
    public Optional<PanScan> panScan() {
        return Optional.ofNullable(panScan);
    }

    /**
     * Returns the SMPTE ST 12-1 time codes of the frame, one for the frame or one for each of its fields, at most
     * three.
     *
     * <p>For H.264 these are the clock timestamps of the picture timing SEI message, for HEVC those of the time code
     * SEI message, of the picture's access unit. The nominal rate of each time code is the frame rate of the
     * stream's timing information rounded up to a whole number, and drop-frame counting is the
     * {@code counting_type} 4 of the clock timestamp; a timestamp whose seconds, minutes or hours are absent takes
     * those of the previous one. The timestamps of a stream without timing information, and those whose frame count
     * is not below the nominal rate, are left out. The HEVC encoder writes the time codes back as a time code SEI
     * message.
     *
     * @return the time codes in display order, empty when the frame carries none
     */
    public List<Timecode> timecodes() {
        return timecodes;
    }

    /**
     * Returns whether this side data carries nothing.
     *
     * @return whether every entry is absent or zero
     */
    public boolean isEmpty() {
        return fieldOrder == null && repeatedFields == 0 && framePacking == null && orientation == null
                && layer == null && closedCaptions == null && ambientViewing == null && contentColorVolume == null
                && sampleAspectRatio == null && omnidirectional == null && hdr10Plus == null
                && dolbyVisionRpu == null && activeFormat < 0 && barData == null && panScan == null
                && timecodes.isEmpty();
    }

    /**
     * Compares side data by every entry, the caption data, HDR10+ message and Dolby Vision unit by content.
     *
     * @param other the object to compare
     * @return {@code true} when every entry is equal
     */
    @Override
    public boolean equals(Object other) {
        return other instanceof FrameSideData that && fieldOrder == that.fieldOrder
                && repeatedFields == that.repeatedFields && Objects.equals(framePacking, that.framePacking)
                && orientation == that.orientation && Objects.equals(layer, that.layer)
                && Arrays.equals(closedCaptions, that.closedCaptions)
                && Objects.equals(ambientViewing, that.ambientViewing)
                && Objects.equals(contentColorVolume, that.contentColorVolume)
                && Objects.equals(sampleAspectRatio, that.sampleAspectRatio)
                && Objects.equals(omnidirectional, that.omnidirectional)
                && Arrays.equals(hdr10Plus, that.hdr10Plus) && Arrays.equals(dolbyVisionRpu, that.dolbyVisionRpu)
                && activeFormat == that.activeFormat && Objects.equals(barData, that.barData)
                && Objects.equals(panScan, that.panScan) && timecodes.equals(that.timecodes);
    }

    /**
     * Returns a hash code consistent with {@link #equals(Object)}.
     *
     * @return the hash code
     */
    @Override
    public int hashCode() {
        var hash = Objects.hash(fieldOrder, repeatedFields, framePacking, orientation, layer, ambientViewing,
                contentColorVolume, sampleAspectRatio, omnidirectional, activeFormat, barData, panScan, timecodes);
        hash = hash * 31 + Arrays.hashCode(closedCaptions);
        hash = hash * 31 + Arrays.hashCode(hdr10Plus);
        return hash * 31 + Arrays.hashCode(dolbyVisionRpu);
    }

    @Override
    public String toString() {
        return "FrameSideData[fieldOrder=" + fieldOrder + ", repeatedFields=" + repeatedFields
                + ", framePacking=" + framePacking + ", orientation=" + orientation + ", layer=" + layer
                + ", closedCaptions=" + (closedCaptions == null ? "none" : closedCaptions.length / 3 + " constructs")
                + ", ambientViewing=" + ambientViewing + ", contentColorVolume=" + contentColorVolume
                + ", sampleAspectRatio=" + sampleAspectRatio + ", omnidirectional=" + omnidirectional
                + ", hdr10Plus=" + (hdr10Plus == null ? "none" : hdr10Plus.length + " bytes")
                + ", dolbyVisionRpu=" + (dolbyVisionRpu == null ? "none" : dolbyVisionRpu.length + " bytes")
                + ", activeFormat=" + (activeFormat < 0 ? "none" : Integer.toString(activeFormat))
                + ", barData=" + barData + ", panScan=" + panScan + ", timecodes=" + timecodes + ']';
    }

    /**
     * Builds {@link FrameSideData} instances.
     *
     * <p>Values are validated by the setters. Instances are not thread-safe; confine a builder to
     * one thread.
     */
    public static final class Builder {
        private FieldOrder fieldOrder;

        private int repeatedFields;

        private FramePacking framePacking;

        private Orientation orientation;

        /**
         * The layer the frame was decoded from, or {@code null}.
         */
        private VideoLayer layer;

        /**
         * The caption data, or {@code null}.
         */
        private byte[] closedCaptions;

        private AmbientViewingEnvironment ambientViewing;

        private ContentColorVolume contentColorVolume;

        private Rational sampleAspectRatio;

        private OmnidirectionalVideo omnidirectional;

        /**
         * The HDR10+ message, or {@code null}.
         */
        private byte[] hdr10Plus;

        /**
         * The Dolby Vision reference processing unit, or {@code null}.
         */
        private byte[] dolbyVisionRpu;

        /**
         * The active format, or -1.
         */
        private int activeFormat = -1;

        private BarData barData;

        private PanScan panScan;

        /**
         * The time codes, immutable.
         */
        private List<Timecode> timecodes = List.of();

        /**
         * Constructs an empty builder.
         */
        private Builder() {
        }

        /**
         * Sets the scan of the frame; see {@link FrameSideData#fieldOrder()}.
         *
         * @param fieldOrder the value
         * @return this builder
         */
        public Builder fieldOrder(FieldOrder fieldOrder) {
            this.fieldOrder = Objects.requireNonNull(fieldOrder, "fieldOrder");
            return this;
        }

        /**
         * Removes the scan of the frame; see {@link FrameSideData#fieldOrder()}.
         *
         * @return this builder
         */
        public Builder noFieldOrder() {
            this.fieldOrder = null;
            return this;
        }

        /**
         * Sets the extra field periods; see {@link FrameSideData#repeatedFields()}.
         *
         * @param repeatedFields the value
         * @return this builder
         * @throws IllegalArgumentException if {@code repeatedFields} is not from 0 to 6
         */
        public Builder repeatedFields(int repeatedFields) {
            if (repeatedFields < 0 || repeatedFields > 6) {
                throw new IllegalArgumentException("repeated fields outside 0 to 6: " + repeatedFields);
            }
            this.repeatedFields = repeatedFields;
            return this;
        }

        /**
         * Sets the stereoscopic packing; see {@link FrameSideData#framePacking()}.
         *
         * @param framePacking the value
         * @return this builder
         */
        public Builder framePacking(FramePacking framePacking) {
            this.framePacking = Objects.requireNonNull(framePacking, "framePacking");
            return this;
        }

        /**
         * Removes the stereoscopic packing; see {@link FrameSideData#framePacking()}.
         *
         * @return this builder
         */
        public Builder noFramePacking() {
            this.framePacking = null;
            return this;
        }

        /**
         * Sets the display orientation; see {@link FrameSideData#orientation()}.
         *
         * @param orientation the value
         * @return this builder
         */
        public Builder orientation(Orientation orientation) {
            this.orientation = Objects.requireNonNull(orientation, "orientation");
            return this;
        }

        /**
         * Removes the display orientation; see {@link FrameSideData#orientation()}.
         *
         * @return this builder
         */
        public Builder noOrientation() {
            this.orientation = null;
            return this;
        }

        /**
         * Sets the layer of the frame; see {@link FrameSideData#layer()}.
         *
         * @param layer the value
         * @return this builder
         */
        public Builder layer(VideoLayer layer) {
            this.layer = Objects.requireNonNull(layer, "layer");
            return this;
        }

        /**
         * Removes the layer of the frame; see {@link FrameSideData#layer()}.
         *
         * @return this builder
         */
        public Builder noLayer() {
            this.layer = null;
            return this;
        }

        /**
         * Sets the closed captions of the frame; see {@link FrameSideData#closedCaptions()}.
         *
         * @param closedCaptions the value, copied
         * @return this builder
         * @throws IllegalArgumentException if the length of {@code closedCaptions} is not a positive multiple of 3
         */
        public Builder closedCaptions(byte[] closedCaptions) {
            if (closedCaptions.length == 0 || closedCaptions.length % 3 != 0) {
                throw new IllegalArgumentException("caption data of " + closedCaptions.length
                        + " bytes is not a whole number of cc_data constructs");
            }
            this.closedCaptions = closedCaptions.clone();
            return this;
        }

        /**
         * Removes the closed captions of the frame; see {@link FrameSideData#closedCaptions()}.
         *
         * @return this builder
         */
        public Builder noClosedCaptions() {
            this.closedCaptions = null;
            return this;
        }

        /**
         * Sets the ambient viewing environment; see {@link FrameSideData#ambientViewing()}.
         *
         * @param ambientViewing the value
         * @return this builder
         */
        public Builder ambientViewing(AmbientViewingEnvironment ambientViewing) {
            this.ambientViewing = Objects.requireNonNull(ambientViewing, "ambientViewing");
            return this;
        }

        /**
         * Removes the ambient viewing environment; see {@link FrameSideData#ambientViewing()}.
         *
         * @return this builder
         */
        public Builder noAmbientViewing() {
            this.ambientViewing = null;
            return this;
        }

        /**
         * Sets the content color volume; see {@link FrameSideData#contentColorVolume()}.
         *
         * @param contentColorVolume the value
         * @return this builder
         */
        public Builder contentColorVolume(ContentColorVolume contentColorVolume) {
            this.contentColorVolume = Objects.requireNonNull(contentColorVolume, "contentColorVolume");
            return this;
        }

        /**
         * Removes the content color volume; see {@link FrameSideData#contentColorVolume()}.
         *
         * @return this builder
         */
        public Builder noContentColorVolume() {
            this.contentColorVolume = null;
            return this;
        }

        /**
         * Sets the sample aspect ratio of the frame; see {@link FrameSideData#sampleAspectRatio()}.
         *
         * @param sampleAspectRatio the value
         * @return this builder
         */
        public Builder sampleAspectRatio(Rational sampleAspectRatio) {
            this.sampleAspectRatio = Objects.requireNonNull(sampleAspectRatio, "sampleAspectRatio");
            return this;
        }

        /**
         * Removes the sample aspect ratio of the frame; see {@link FrameSideData#sampleAspectRatio()}.
         *
         * @return this builder
         */
        public Builder noSampleAspectRatio() {
            this.sampleAspectRatio = null;
            return this;
        }

        /**
         * Sets the omnidirectional video description; see {@link FrameSideData#omnidirectional()}.
         *
         * @param omnidirectional the value
         * @return this builder
         */
        public Builder omnidirectional(OmnidirectionalVideo omnidirectional) {
            this.omnidirectional = Objects.requireNonNull(omnidirectional, "omnidirectional");
            return this;
        }

        /**
         * Removes the omnidirectional video description; see {@link FrameSideData#omnidirectional()}.
         *
         * @return this builder
         */
        public Builder noOmnidirectional() {
            this.omnidirectional = null;
            return this;
        }

        /**
         * Sets the HDR10+ message of the frame; see {@link FrameSideData#hdr10Plus()}.
         *
         * @param hdr10Plus the ITU-T T.35 message, copied
         * @return this builder
         * @throws IllegalArgumentException if {@code hdr10Plus} does not start with the HDR10+ header (country code
         * 0xB5, terminal provider code 0x003C, provider-oriented code 0x0001, application identifier 4) followed by
         * at least one byte
         */
        public Builder hdr10Plus(byte[] hdr10Plus) {
            if (hdr10Plus.length < 7 || (hdr10Plus[0] & 0xFF) != 0xB5 || hdr10Plus[1] != 0 || hdr10Plus[2] != 0x3C
                    || hdr10Plus[3] != 0 || hdr10Plus[4] != 1 || hdr10Plus[5] != 4) {
                throw new IllegalArgumentException("not an HDR10+ ITU-T T.35 message");
            }
            this.hdr10Plus = hdr10Plus.clone();
            return this;
        }

        /**
         * Removes the HDR10+ message of the frame; see {@link FrameSideData#hdr10Plus()}.
         *
         * @return this builder
         */
        public Builder noHdr10Plus() {
            this.hdr10Plus = null;
            return this;
        }

        /**
         * Sets the Dolby Vision reference processing unit of the frame; see {@link FrameSideData#dolbyVisionRpu()}.
         *
         * @param dolbyVisionRpu the unit, copied
         * @return this builder
         * @throws IllegalArgumentException if {@code dolbyVisionRpu} does not start with 0x19 and end with 0x80
         */
        public Builder dolbyVisionRpu(byte[] dolbyVisionRpu) {
            if (dolbyVisionRpu.length < 2 || dolbyVisionRpu[0] != 0x19
                    || (dolbyVisionRpu[dolbyVisionRpu.length - 1] & 0xFF) != 0x80) {
                throw new IllegalArgumentException("not a Dolby Vision reference processing unit");
            }
            this.dolbyVisionRpu = dolbyVisionRpu.clone();
            return this;
        }

        /**
         * Removes the Dolby Vision reference processing unit of the frame; see
         * {@link FrameSideData#dolbyVisionRpu()}.
         *
         * @return this builder
         */
        public Builder noDolbyVisionRpu() {
            this.dolbyVisionRpu = null;
            return this;
        }

        /**
         * Sets the active format of the frame; see {@link FrameSideData#activeFormat()}.
         *
         * @param activeFormat the code
         * @return this builder
         * @throws IllegalArgumentException if {@code activeFormat} is not from 0 to 15
         */
        public Builder activeFormat(int activeFormat) {
            if (activeFormat < 0 || activeFormat > 15) {
                throw new IllegalArgumentException("active format outside 0 to 15: " + activeFormat);
            }
            this.activeFormat = activeFormat;
            return this;
        }

        /**
         * Removes the active format of the frame; see {@link FrameSideData#activeFormat()}.
         *
         * @return this builder
         */
        public Builder noActiveFormat() {
            this.activeFormat = -1;
            return this;
        }

        /**
         * Sets the bar data of the frame; see {@link FrameSideData#barData()}.
         *
         * @param barData the value
         * @return this builder
         */
        public Builder barData(BarData barData) {
            this.barData = Objects.requireNonNull(barData, "barData");
            return this;
        }

        /**
         * Removes the bar data of the frame; see {@link FrameSideData#barData()}.
         *
         * @return this builder
         */
        public Builder noBarData() {
            this.barData = null;
            return this;
        }

        /**
         * Sets the pan-scan rectangles of the frame; see {@link FrameSideData#panScan()}.
         *
         * @param panScan the value
         * @return this builder
         */
        public Builder panScan(PanScan panScan) {
            this.panScan = Objects.requireNonNull(panScan, "panScan");
            return this;
        }

        /**
         * Removes the pan-scan rectangles of the frame; see {@link FrameSideData#panScan()}.
         *
         * @return this builder
         */
        public Builder noPanScan() {
            this.panScan = null;
            return this;
        }

        /**
         * Sets the time codes of the frame; see {@link FrameSideData#timecodes()}.
         *
         * @param timecodes the time codes, copied; an empty list removes them
         * @return this builder
         * @throws IllegalArgumentException if there are more than three
         */
        public Builder timecodes(List<Timecode> timecodes) {
            var copy = List.copyOf(timecodes);
            if (copy.size() > 3) {
                throw new IllegalArgumentException("more than three time codes: " + copy.size());
            }
            this.timecodes = copy;
            return this;
        }

        /**
         * Removes the time codes of the frame; see {@link FrameSideData#timecodes()}.
         *
         * @return this builder
         */
        public Builder noTimecodes() {
            this.timecodes = List.of();
            return this;
        }

        /**
         * Builds the side data, {@link FrameSideData#NONE} when every entry is absent.
         *
         * @return the side data
         */
        public FrameSideData build() {
            if (fieldOrder == null && repeatedFields == 0 && framePacking == null && orientation == null
                    && layer == null && closedCaptions == null && ambientViewing == null
                    && contentColorVolume == null && sampleAspectRatio == null && omnidirectional == null
                    && hdr10Plus == null && dolbyVisionRpu == null && activeFormat < 0 && barData == null
                    && panScan == null && timecodes.isEmpty()) {
                return NONE;
            }
            return new FrameSideData(fieldOrder, repeatedFields, framePacking, orientation, layer, closedCaptions,
                    ambientViewing, contentColorVolume, sampleAspectRatio, omnidirectional, hdr10Plus, dolbyVisionRpu,
                    activeFormat, barData, panScan, timecodes);
        }
    }
}
