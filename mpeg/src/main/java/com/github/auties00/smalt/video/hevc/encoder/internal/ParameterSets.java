package com.github.auties00.smalt.video.hevc.encoder.internal;

import com.github.auties00.smalt.image.Chromaticity;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.internal.bits.MsbBitWriter;
import com.github.auties00.smalt.internal.codec.SampleAspects;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.internal.sei.MetadataSei;
import com.github.auties00.smalt.video.FramePacking;
import com.github.auties00.smalt.video.FrameSideData;
import com.github.auties00.smalt.video.hevc.encoder.HevcProfile;
import com.github.auties00.smalt.video.hevc.encoder.HevcScalingLists;
import com.github.auties00.smalt.video.hevc.internal.HevcNal;
import com.github.auties00.smalt.video.hevc.internal.ScanTables;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/**
 * Writes the raw byte sequence payloads of the video, sequence and picture parameter sets (ITU-T H.265
 * 7.3.2.1 to 7.3.2.3), of the SEI messages the encoder emits (Annex D) and the
 * {@code HEVCDecoderConfigurationRecord} of ISO/IEC 14496-15 8.3.3.
 *
 * <p>The streams have one layer and up to four temporal sub-layers ({@code sps_temporal_id_nesting_flag} 1),
 * 64x64 coding tree blocks, coding blocks from 8x8 and transform blocks from 4x4 to 32x32, wavefront parallel
 * processing or uniformly spaced tiles, and every short-term reference picture set in the slice headers. The
 * pictures of interlaced input are fields of a field sequence ({@code field_seq_flag}), each with a picture timing
 * SEI message.
 */
final class ParameterSets {
    /**
     * {@code log2_max_pic_order_cnt_lsb_minus4 + 4}.
     */
    static final int LOG2_MAX_POC_LSB = 8;

    /**
     * The {@code payloadType} of the decoded picture hash.
     */
    private static final int SEI_PICTURE_HASH = 132;

    /**
     * The {@code payloadType} of the picture timing.
     */
    static final int SEI_PICTURE_TIMING = 1;

    /**
     * The {@code payloadType} of the recovery point.
     */
    private static final int SEI_RECOVERY_POINT = 6;

    /**
     * The {@code payloadType} of the registered user data that carries closed captions.
     */
    private static final int SEI_USER_DATA_REGISTERED = 4;

    /**
     * The {@code payloadType} of the frame packing arrangement.
     */
    private static final int SEI_FRAME_PACKING = 45;

    /**
     * The {@code payloadType} of the display orientation.
     */
    private static final int SEI_DISPLAY_ORIENTATION = 47;

    /**
     * The {@code pic_struct} of a top field (ITU-T H.265 Table D.2).
     */
    static final int PIC_STRUCT_TOP = 1;

    /**
     * The {@code pic_struct} of a bottom field.
     */
    static final int PIC_STRUCT_BOTTOM = 2;

    /**
     * The most {@code cc_data} constructs one caption data structure holds ({@code cc_count} has five bits).
     */
    private static final int MAX_CAPTION_CONSTRUCTS = 31;

    /**
     * The {@code payloadType} of the mastering display colour volume.
     */
    private static final int SEI_MASTERING_DISPLAY = 137;

    /**
     * The {@code payloadType} of the content light level information.
     */
    private static final int SEI_CONTENT_LIGHT_LEVEL = 144;

    /**
     * The sample aspect ratios of {@code aspect_ratio_idc} 1 to 16 (ITU-T H.265 Table E.1), as numerator and
     * denominator.
     */
    private static final int[][] ASPECT_RATIOS = {
            {1, 1}, {12, 11}, {10, 11}, {16, 11}, {40, 33}, {24, 11}, {20, 11}, {32, 11}, {80, 33},
            {18, 11}, {15, 11}, {64, 33}, {160, 99}, {4, 3}, {3, 2}, {2, 1}
    };

    /**
     * The {@code aspect_ratio_idc} of an explicit ratio.
     */
    private static final int EXTENDED_SAR = 255;

    /**
     * Prevents instantiation.
     */
    private ParameterSets() {
        throw new AssertionError();
    }

    /**
     * Writes the video parameter set.
     *
     * @param s the settings
     * @return the raw byte sequence payload
     */
    static byte[] vps(EncoderSettings s) {
        var w = new MsbBitWriter(64);
        w.write(0, 4);
        w.writeBit(1);
        w.writeBit(1);
        w.write(0, 6);
        // vps_max_sub_layers_minus1 and vps_temporal_id_nesting_flag
        w.write(s.temporalLayers - 1, 3);
        w.writeBit(1);
        w.write(0xFFFF, 16);
        profileTierLevel(w, s);
        subLayerOrdering(w, s);
        w.write(0, 6);
        w.writeUe(0);
        w.writeBit(0);
        w.writeBit(0);
        w.writeTrailingBits();
        return w.toByteArray();
    }

    /**
     * Writes the sequence parameter set.
     *
     * @param s the settings
     * @param sao whether sample adaptive offset is enabled
     * @return the raw byte sequence payload
     */
    static byte[] sps(EncoderSettings s, boolean sao) {
        var w = new MsbBitWriter(128);
        w.write(0, 4);
        // sps_max_sub_layers_minus1 and sps_temporal_id_nesting_flag
        w.write(s.temporalLayers - 1, 3);
        w.writeBit(1);
        profileTierLevel(w, s);
        w.writeUe(0);
        w.writeUe(s.chromaFormatIdc);
        if (s.chromaFormatIdc == 3) {
            w.writeBit(0);
        }
        w.writeUe(s.codedWidth);
        w.writeUe(s.codedHeight);
        var cropRight = (s.codedWidth - s.width) >> s.chromaShiftX;
        var cropBottom = (s.codedHeight - s.height) >> s.chromaShiftY;
        if (cropRight != 0 || cropBottom != 0) {
            w.writeBit(1);
            w.writeUe(0);
            w.writeUe(cropRight);
            w.writeUe(0);
            w.writeUe(cropBottom);
        } else {
            w.writeBit(0);
        }
        w.writeUe(s.bitDepth - 8);
        w.writeUe(s.bitDepth - 8);
        w.writeUe(LOG2_MAX_POC_LSB - 4);
        subLayerOrdering(w, s);
        w.writeUe(0);
        w.writeUe(s.log2CtbSize - 3);
        w.writeUe(0);
        w.writeUe(3);
        w.writeUe(s.maxTransformDepthInter);
        w.writeUe(s.maxTransformDepthIntra);
        // scaling_list_enabled_flag, sps_scaling_list_data_present_flag and the lists unless they are the defaults
        w.writeBit(s.scalingLists != null ? 1 : 0);
        if (s.scalingLists != null) {
            var custom = !s.scalingLists.equals(HevcScalingLists.defaults());
            w.writeBit(custom ? 1 : 0);
            if (custom) {
                scalingListData(w, s.scalingLists);
            }
        }
        w.writeBit(s.amp ? 1 : 0);
        w.writeBit(sao ? 1 : 0);
        w.writeBit(0);
        w.writeUe(0);
        w.writeBit(0);
        w.writeBit(s.stillPicture ? 0 : 1);
        w.writeBit(1);
        w.writeBit(1);
        vui(w, s);
        w.writeBit(0);
        w.writeTrailingBits();
        return w.toByteArray();
    }

    /**
     * Writes the sub-layer ordering information of a video or sequence parameter set: one set of values, those of
     * the highest sub-layer, which apply to every sub-layer ({@code sub_layer_ordering_info_present_flag} 0) when
     * there are several.
     *
     * @param w the destination
     * @param s the settings
     */
    private static void subLayerOrdering(MsbBitWriter w, EncoderSettings s) {
        w.writeBit(s.temporalLayers == 1 ? 1 : 0);
        w.writeUe(s.maxDecPicBuffering - 1);
        w.writeUe(s.maxNumReorder);
        w.writeUe(0);
    }

    /**
     * Writes {@code scaling_list_data()} (7.3.4): each list predicted from the default list or from an equal
     * earlier list of its size when there is one, otherwise coded as differences in up-right diagonal scan order.
     *
     * @param w the destination
     * @param lists the scaling lists
     */
    private static void scalingListData(MsbBitWriter w, HevcScalingLists lists) {
        var defaults = HevcScalingLists.defaults();
        for (var sizeId = 0; sizeId < 4; sizeId++) {
            var size = 4 << sizeId;
            var step = sizeId == 3 ? 3 : 1;
            for (var matrixId = 0; matrixId < 6; matrixId += step) {
                var intra = matrixId < 3;
                var component = matrixId % 3;
                var list = lists.list(size, intra, component);
                var dc = lists.dcWeight(size, intra, component);
                var reference = -1;
                if (Arrays.equals(list, defaults.list(size, intra, component))
                        && dc == defaults.dcWeight(size, intra, component)) {
                    reference = matrixId;
                } else {
                    for (var other = matrixId - step; other >= 0 && reference < 0; other -= step) {
                        if (Arrays.equals(list, lists.list(size, other < 3, other % 3))
                                && dc == lists.dcWeight(size, other < 3, other % 3)) {
                            reference = other;
                        }
                    }
                }
                // scaling_list_pred_mode_flag, then scaling_list_pred_matrix_id_delta, 0 for the default list
                w.writeBit(reference < 0 ? 1 : 0);
                if (reference >= 0) {
                    w.writeUe((matrixId - reference) / step);
                    continue;
                }
                var next = 8;
                if (sizeId > 1) {
                    w.writeSe(dc - 8);
                    next = dc;
                }
                var side = sizeId == 0 ? 4 : 8;
                var scan = ScanTables.DIAGONAL[sizeId == 0 ? 2 : 3];
                for (var i = 0; i < side * side; i++) {
                    var position = scan[i];
                    var value = list[(position >> 8) * side + (position & 0xFF)];
                    var delta = value - next;
                    if (delta > 127) {
                        delta -= 256;
                    } else if (delta < -128) {
                        delta += 256;
                    }
                    w.writeSe(delta);
                    next = value;
                }
            }
        }
    }

    /**
     * Returns whether the loop filters of a slice may be disabled across its upper boundary: with more than one
     * slice per picture ({@code pps_loop_filter_across_slices_enabled_flag}, which slices then turn off one by one).
     *
     * @param s the settings
     * @return {@code true} when slice headers carry {@code slice_loop_filter_across_slices_enabled_flag}
     */
    static boolean loopFilterAcrossSlices(EncoderSettings s) {
        return s.sliceStarts.length > 2 || s.refreshRows > 0;
    }

    /**
     * Writes the picture parameter set.
     *
     * <p>A lossless stream sets {@code transquant_bypass_enabled_flag} and {@code pps_deblocking_filter_disabled_flag}.
     *
     * @param s the settings
     * @param signHiding {@code sign_data_hiding_enabled_flag}
     * @param cuQpDelta {@code cu_qp_delta_enabled_flag}, with {@code diff_cu_qp_delta_depth} 0: one quantization
     * group per coding tree block
     * @return the raw byte sequence payload
     */
    static byte[] pps(EncoderSettings s, boolean signHiding, boolean cuQpDelta) {
        var w = new MsbBitWriter(32);
        w.writeUe(0);
        w.writeUe(0);
        w.writeBit(0);
        w.writeBit(0);
        w.write(0, 3);
        w.writeBit(signHiding ? 1 : 0);
        w.writeBit(0);
        w.writeUe(0);
        w.writeUe(0);
        w.writeSe(0);
        w.writeBit(0);
        w.writeBit(0);
        w.writeBit(cuQpDelta ? 1 : 0);
        if (cuQpDelta) {
            w.writeUe(0);
        }
        w.writeSe(0);
        w.writeSe(0);
        w.writeBit(0);
        // weighted_pred_flag and weighted_bipred_flag
        w.writeBit(s.weighted ? 1 : 0);
        w.writeBit(s.weighted ? 1 : 0);
        w.writeBit(s.lossless ? 1 : 0);
        // tiles_enabled_flag and entropy_coding_sync_enabled_flag: tiles replace the wavefront substreams
        w.writeBit(s.tiles ? 1 : 0);
        w.writeBit(s.tiles ? 0 : 1);
        if (s.tiles) {
            // uniformly spaced tiles whose boundaries the loop filters cross
            w.writeUe(s.columnBoundaries.length - 2);
            w.writeUe(s.rowBoundaries.length - 2);
            w.writeBit(1);
            w.writeBit(1);
        }
        w.writeBit(loopFilterAcrossSlices(s) ? 1 : 0);
        // deblocking_filter_control_present_flag, then deblocking_filter_override_enabled_flag 0 and
        // pps_deblocking_filter_disabled_flag 1 for a lossless stream
        w.writeBit(s.lossless ? 1 : 0);
        if (s.lossless) {
            w.writeBit(0);
            w.writeBit(1);
        }
        w.writeBit(0);
        w.writeBit(0);
        w.writeUe(0);
        w.writeBit(0);
        w.writeBit(0);
        w.writeTrailingBits();
        return w.toByteArray();
    }

    /**
     * Writes {@code profile_tier_level(1, 0)} (7.3.3).
     *
     * @param w the destination
     * @param s the settings
     */
    private static void profileTierLevel(MsbBitWriter w, EncoderSettings s) {
        var profile = s.profile();
        w.write(0, 2);
        w.writeBit(s.highTier ? 1 : 0);
        w.write(profile.profileIdc(), 5);
        var compatibility = compatibility(profile);
        for (var j = 0; j < 32; j++) {
            w.writeBit((compatibility >>> j) & 1);
        }
        w.writeLong(constraints(profile, s.interlaced), 48);
        w.write(s.levelIdc, 8);
        // no sub-layer signals a profile or a level of its own: sub_layer_profile_present_flag and
        // sub_layer_level_present_flag of each lower sub-layer, then the reserved alignment bits
        var subLayers = s.temporalLayers - 1;
        for (var i = 0; i < subLayers; i++) {
            w.write(0, 2);
        }
        if (subLayers > 0) {
            w.write(0, 2 * (8 - subLayers));
        }
    }

    /**
     * Returns the {@code general_profile_compatibility_flag} values of a profile, flag {@code j} at bit {@code j}.
     *
     * @param profile the profile the stream signals
     * @return the flags
     */
    private static int compatibility(HevcProfile profile) {
        return switch (profile) {
            case MAIN -> (1 << 1) | (1 << 2);
            case MAIN_10, MAIN_10_STILL_PICTURE -> 1 << 2;
            case MAIN_STILL_PICTURE -> (1 << 1) | (1 << 2) | (1 << 3);
            case MAIN_422_10, MAIN_444, MAIN_444_10, MAIN_444_STILL_PICTURE, MAIN_12, MAIN_422_12, MAIN_444_12,
                 MONOCHROME, MONOCHROME_10, MONOCHROME_12 -> 1 << 4;
        };
    }

    /**
     * Returns the 48 bits of {@code profile_tier_level} from {@code general_progressive_source_flag} to
     * {@code general_inbld_flag}, the first in the most significant bit: a progressive, frame-only source or an
     * interlaced one coded as fields, and the constraint flags of the profile (Table A.2 for the format range
     * extensions profiles).
     *
     * @param profile the profile the stream signals
     * @param interlaced whether the pictures are fields of interlaced frames
     * @return the bits
     */
    static long constraints(HevcProfile profile, boolean interlaced) {
        // general_max_12bit, max_10bit, max_8bit, max_422chroma, max_420chroma, max_monochrome, intra,
        // one_picture_only and lower_bit_rate constraint flags, in that order from bit 8 down to bit 0
        var flags = switch (profile) {
            case MAIN, MAIN_10, MAIN_STILL_PICTURE -> 0;
            case MAIN_10_STILL_PICTURE -> 0b000000010;
            case MAIN_422_10 -> 0b110100001;
            case MAIN_444 -> 0b111000001;
            case MAIN_444_10 -> 0b110000001;
            case MAIN_444_STILL_PICTURE -> 0b111000111;
            case MAIN_12 -> 0b100110001;
            case MAIN_422_12 -> 0b100100001;
            case MAIN_444_12 -> 0b100000001;
            case MONOCHROME -> 0b111111001;
            case MONOCHROME_10 -> 0b110111001;
            case MONOCHROME_12 -> 0b100111001;
        };
        // general_progressive_source_flag, general_interlaced_source_flag, general_non_packed_constraint_flag and
        // general_frame_only_constraint_flag
        var source = interlaced ? 0b0100L : 0b1001L;
        return (source << 44) | ((long) flags << 35);
    }

    /**
     * Writes {@code vui_parameters()} (E.2.1): the sample aspect ratio, the color description, the chroma
     * siting and the timing.
     *
     * @param w the destination
     * @param s the settings
     */
    private static void vui(MsbBitWriter w, EncoderSettings s) {
        var sar = s.options.sampleAspectRatio().reduce();
        var square = sar.numerator() == sar.denominator();
        w.writeBit(square ? 0 : 1);
        if (!square) {
            var index = SampleAspects.indexOf(sar, ASPECT_RATIOS);
            w.write(index >= 0 ? index + 1 : EXTENDED_SAR, 8);
            if (index < 0) {
                w.write((int) sar.numerator(), 16);
                w.write((int) sar.denominator(), 16);
            }
        }
        w.writeBit(0);
        ColorInfo color = s.color;
        w.writeBit(1);
        w.write(5, 3);
        w.writeBit(color.range() == ColorRange.FULL ? 1 : 0);
        w.writeBit(1);
        w.write(color.primaries().code(), 8);
        w.write(color.transfer().code(), 8);
        w.write(color.matrix().code(), 8);
        var siting = color.chromaSiting().chromaSampleLocType().orElse(-1);
        w.writeBit(siting >= 0 ? 1 : 0);
        if (siting >= 0) {
            w.writeUe(siting);
            w.writeUe(siting);
        }
        // neutral_chroma_indication_flag, field_seq_flag, frame_field_info_present_flag and
        // default_display_window_flag
        w.writeBit(0);
        w.writeBit(s.interlaced ? 1 : 0);
        w.writeBit(s.interlaced ? 1 : 0);
        w.writeBit(0);
        var timing = !s.stillPicture;
        w.writeBit(timing ? 1 : 0);
        if (timing) {
            Rational rate = s.frameRate();
            w.writeLong(rate.denominator(), 32);
            w.writeLong(rate.numerator(), 32);
            // vui_poc_proportional_to_timing_flag, then vui_hrd_parameters_present_flag
            w.writeBit(0);
            w.writeBit(s.hrd ? 1 : 0);
            if (s.hrd) {
                HrdModel.writeParameters(w, s);
            }
        }
        w.writeBit(0);
    }

    /**
     * Returns the payload of a prefix SEI NAL unit carrying the static high-dynamic-range metadata of the
     * color description: the mastering display colour volume (D.2.28) and the content light level
     * information (D.2.35).
     *
     * @param color the color description
     * @return the raw byte sequence payload, or {@code null} when the description carries neither
     */
    static byte[] staticSei(ColorInfo color) {
        if (color.masteringDisplay().isEmpty() && color.contentLightLevel().isEmpty()) {
            return null;
        }
        var writer = new MsbBitWriter(64);
        color.masteringDisplay().ifPresent(display -> {
            var payload = new MsbBitWriter(24);
            // D.3.28 orders the primaries green, blue, red, in increments of 0.00002, and the luminances in
            // increments of 0.0001 candelas per square meter.
            for (var point : new Chromaticity[]{display.green(), display.blue(), display.red(), display.whitePoint()}) {
                payload.write(chromaticityCode(point.x()), 16);
                payload.write(chromaticityCode(point.y()), 16);
            }
            payload.writeLong(luminanceCode(display.maxLuminance()), 32);
            payload.writeLong(luminanceCode(display.minLuminance()), 32);
            message(writer, SEI_MASTERING_DISPLAY, payload);
        });
        color.contentLightLevel().ifPresent(level -> {
            var payload = new MsbBitWriter(4);
            payload.write(level.maxContentLightLevel(), 16);
            payload.write(level.maxFrameAverageLightLevel(), 16);
            message(writer, SEI_CONTENT_LIGHT_LEVEL, payload);
        });
        writer.writeTrailingBits();
        return writer.toByteArray();
    }

    /**
     * Returns the payload of the prefix SEI NAL unit of one picture: the picture timing of a field (D.2.3), the
     * closed captions of its frame as ATSC A/53 caption data in registered user data (D.2.5), the frame packing
     * arrangement (D.2.16) and display orientation (D.2.17) of its frame, each of which applies to that picture
     * only, or a message that cancels them, and the HDR10+ metadata, active format and bar data (registered user
     * data) and time codes (D.2.27) of its frame.
     *
     * <p>A message that applies to its picture only ends with that picture, so a cancel message is redundant for
     * a conforming decoder; it keeps a decoder that lets such messages persist from applying them to the pictures
     * that follow.
     *
     * @param picStruct {@link #PIC_STRUCT_TOP} or {@link #PIC_STRUCT_BOTTOM} for a field, -1 for a frame, which
     * carries no picture timing here, nor does the picture of a stream that signals a hypothetical reference
     * decoder, whose picture timing {@link HrdModel} writes
     * @param recovery the {@code recovery_poc_cnt} of a recovery point message, or -1 for none
     * @param captions the {@code cc_data} constructs, three bytes each, or {@code null} for none
     * @param packing the frame packing arrangement, or {@code null} for none
     * @param cancelPacking whether to write a frame packing arrangement cancel message when {@code packing} is
     * {@code null}
     * @param orientation the display orientation, or {@code null} for none
     * @param cancelOrientation whether to write a display orientation cancel message when {@code orientation} is
     * {@code null}
     * @param metadata the side data whose distribution metadata the picture carries
     * @return the raw byte sequence payload, or {@code null} when the picture carries no message
     */
    static byte[] pictureSei(int picStruct, int recovery, byte[] captions, FramePacking packing, boolean cancelPacking,
                             Orientation orientation, boolean cancelOrientation, FrameSideData metadata) {
        var count = captions == null ? 0 : captions.length / 3;
        var writesPacking = packing != null || cancelPacking;
        var writesOrientation = orientation != null || cancelOrientation;
        var payloads = MetadataSei.payloads(metadata, true);
        if (picStruct < 0 && recovery < 0 && count == 0 && !writesPacking && !writesOrientation
                && payloads.isEmpty()) {
            return null;
        }
        var writer = new MsbBitWriter(32 + 3 * count);
        if (recovery >= 0) {
            // recovery_poc_cnt, exact_match_flag 1 and broken_link_flag 0
            var payload = new MsbBitWriter(4);
            payload.writeSe(recovery);
            payload.writeBit(1);
            payload.writeBit(0);
            message(writer, SEI_RECOVERY_POINT, align(payload));
        }
        if (picStruct >= 0) {
            // pic_struct, source_scan_type 0 (interlaced) and duplicate_flag 0; the stream has no HRD parameters
            var payload = new MsbBitWriter(1);
            payload.write(picStruct, 4);
            payload.write(0, 2);
            payload.writeBit(0);
            message(writer, SEI_PICTURE_TIMING, align(payload));
        }
        for (var first = 0; first < count; first += MAX_CAPTION_CONSTRUCTS) {
            var chunk = Math.min(MAX_CAPTION_CONSTRUCTS, count - first);
            var payload = new MsbBitWriter(11 + 3 * chunk);
            // itu_t_t35_country_code (United States), itu_t_t35_provider_code (ATSC), the GA94 user_identifier and
            // user_data_type_code 3 of cc_data (ATSC A/53 Part 4 6.2.3)
            payload.write(0xB5, 8);
            payload.write(0x0031, 16);
            payload.writeBytes(new byte[]{'G', 'A', '9', '4'}, 0, 4);
            payload.write(0x03, 8);
            // process_em_data_flag 1, process_cc_data_flag 1, additional_data_flag 0, cc_count, then em_data
            payload.write(0xC0 | chunk, 8);
            payload.write(0xFF, 8);
            payload.writeBytes(captions, 3 * first, 3 * chunk);
            payload.write(0xFF, 8);
            message(writer, SEI_USER_DATA_REGISTERED, payload);
        }
        if (writesPacking) {
            message(writer, SEI_FRAME_PACKING, align(framePacking(packing)));
        }
        if (writesOrientation) {
            message(writer, SEI_DISPLAY_ORIENTATION, align(displayOrientation(orientation)));
        }
        for (var payload : payloads) {
            var bytes = new MsbBitWriter(payload.payload().length);
            bytes.writeBytes(payload.payload(), 0, payload.payload().length);
            message(writer, payload.type(), bytes);
        }
        writer.writeTrailingBits();
        return writer.toByteArray();
    }

    /**
     * Writes a frame packing arrangement message (D.2.16) that applies to the current frame only, or one that
     * cancels the persistence of the previous one.
     *
     * @param packing the arrangement, or {@code null} for a cancel message
     * @return the payload, not yet byte aligned
     */
    private static MsbBitWriter framePacking(FramePacking packing) {
        var payload = new MsbBitWriter(8);
        payload.writeUe(0);
        payload.writeBit(packing == null ? 1 : 0);
        if (packing == null) {
            return payload;
        }
        var type = packing.arrangement().code();
        payload.write(type, 7);
        payload.writeBit(packing.quincunxSampling() ? 1 : 0);
        payload.write(packing.interpretation().code(), 6);
        payload.writeBit(packing.spatialFlipping() ? 1 : 0);
        payload.writeBit(packing.frame0Flipped() ? 1 : 0);
        payload.writeBit(packing.fieldViews() ? 1 : 0);
        payload.writeBit(packing.currentFrameIsFrame0() ? 1 : 0);
        payload.writeBit(packing.frame0SelfContained() ? 1 : 0);
        payload.writeBit(packing.frame1SelfContained() ? 1 : 0);
        if (!packing.quincunxSampling() && type != FramePacking.Arrangement.FRAME_ALTERNATION.code()) {
            payload.write(packing.frame0GridX(), 4);
            payload.write(packing.frame0GridY(), 4);
            payload.write(packing.frame1GridX(), 4);
            payload.write(packing.frame1GridY(), 4);
        }
        // frame_packing_arrangement_reserved_byte, then frame_packing_arrangement_persistence_flag 0
        payload.write(0, 8);
        payload.writeBit(0);
        payload.writeBit(packing.upsampledAspectRatio() ? 1 : 0);
        return payload;
    }

    /**
     * Writes a display orientation message (D.2.17) that applies to the current picture only, or one that
     * cancels the persistence of the previous one.
     *
     * <p>A mirrored orientation is a horizontal flip ({@code hor_flip}) followed by the clockwise rotation of the
     * orientation, which the message gives as a counterclockwise one in units of 2^-16 of a turn.
     *
     * @param orientation the orientation, or {@code null} for a cancel message
     * @return the payload, not yet byte aligned
     */
    private static MsbBitWriter displayOrientation(Orientation orientation) {
        if (orientation == null) {
            var cancel = new MsbBitWriter(1);
            cancel.writeBit(1);
            return cancel;
        }
        // the mirror and the clockwise quarter turns of Orientation.ofRotation that give the orientation
        var mirror = switch (orientation) {
            case FLIP_HORIZONTAL, TRANSVERSE, FLIP_VERTICAL, TRANSPOSE -> true;
            default -> false;
        };
        var clockwise = switch (orientation) {
            case ROTATE_90, TRANSVERSE -> 1;
            case ROTATE_180, FLIP_VERTICAL -> 2;
            case ROTATE_270, TRANSPOSE -> 3;
            default -> 0;
        };
        var payload = new MsbBitWriter(4);
        payload.writeBit(0);
        payload.writeBit(mirror ? 1 : 0);
        payload.writeBit(0);
        payload.write(((4 - clockwise) & 3) << 14, 16);
        payload.writeBit(0);
        return payload;
    }

    /**
     * Ends a message payload whose syntax may stop inside a byte with {@code payload_bit_equal_to_one} and the
     * {@code payload_bit_equal_to_zero} bits up to the byte boundary (D.2.1).
     *
     * @param payload the payload bits to end
     * @return the payload
     */
    static MsbBitWriter align(MsbBitWriter payload) {
        if (!payload.isByteAligned()) {
            payload.writeTrailingBits();
        }
        return payload;
    }

    /**
     * Returns the payload of a suffix SEI NAL unit carrying a decoded picture hash (D.2.20).
     *
     * @param type the {@code hash_type}
     * @param hashes the hash of each color component, as {@code PictureHash.compute} returns them
     * @return the raw byte sequence payload
     */
    static byte[] pictureHashSei(int type, byte[][] hashes) {
        var payload = new MsbBitWriter(64);
        payload.write(type, 8);
        for (var hash : hashes) {
            payload.writeBytes(hash, 0, hash.length);
        }
        var writer = new MsbBitWriter(72);
        message(writer, SEI_PICTURE_HASH, payload);
        writer.writeTrailingBits();
        return writer.toByteArray();
    }

    /**
     * Appends one {@code sei_message()} (7.3.5).
     *
     * @param writer the SEI payload being written
     * @param type the {@code payloadType}
     * @param payload the byte-aligned message payload
     */
    static void message(MsbBitWriter writer, int type, MsbBitWriter payload) {
        var bytes = payload.toByteArray();
        for (var t = type; ; t -= 255) {
            if (t < 255) {
                writer.write(t, 8);
                break;
            }
            writer.write(255, 8);
        }
        for (var size = bytes.length; ; size -= 255) {
            if (size < 255) {
                writer.write(size, 8);
                break;
            }
            writer.write(255, 8);
        }
        writer.writeBytes(bytes, 0, bytes.length);
    }

    /**
     * Returns the 16-bit code of a chromaticity coordinate in increments of 0.00002.
     *
     * @param value the coordinate
     * @return the code, clipped to 50000 as D.3.28 requires
     */
    private static int chromaticityCode(double value) {
        return (int) Math.clamp(Math.round(value / 0.00002), 0, 50_000);
    }

    /**
     * Returns the 32-bit code of a luminance in increments of 0.0001 candelas per square meter.
     *
     * @param value the luminance
     * @return the code, clipped to the 32-bit range
     */
    private static long luminanceCode(double value) {
        return Math.clamp(Math.round(value / 0.0001), 0, 0xFFFF_FFFFL);
    }

    /**
     * Returns the {@code HEVCDecoderConfigurationRecord} of a stream (ISO/IEC 14496-15 8.3.3.1).
     *
     * @param s the settings
     * @param vps the video parameter set payload
     * @param sps the sequence parameter set payload
     * @param pps the picture parameter set payload
     * @param sei the payload of the prefix SEI message every IDR access unit carries, or {@code null}
     * @return the record
     */
    static byte[] configurationRecord(EncoderSettings s, byte[] vps, byte[] sps, byte[] pps, byte[] sei) {
        var out = new ByteArrayOutputStream(64 + vps.length + sps.length + pps.length);
        var profile = s.profile();
        out.write(1);
        out.write((s.highTier ? 0x20 : 0) | profile.profileIdc());
        var flags = Integer.reverse(compatibility(profile));
        out.write(flags >>> 24);
        out.write(flags >>> 16);
        out.write(flags >>> 8);
        out.write(flags);
        var constraints = constraints(profile, s.interlaced);
        for (var shift = 40; shift >= 0; shift -= 8) {
            out.write((int) (constraints >>> shift) & 0xFF);
        }
        out.write(s.levelIdc);
        out.write(0xF0);
        out.write(0x00);
        out.write(0xFC);
        out.write(0xFC | s.chromaFormatIdc);
        out.write(0xF8 | (s.bitDepth - 8));
        out.write(0xF8 | (s.bitDepth - 8));
        out.write(0);
        out.write(0);
        // constantFrameRate 0, numTemporalLayers, temporalIdNested 1, lengthSizeMinusOne 3
        out.write((s.temporalLayers << 3) | (1 << 2) | 3);
        var arrays = sei == null ? 3 : 4;
        out.write(arrays);
        // a stream that signals a hypothetical reference decoder repeats the parameter sets in its samples
        var complete = !s.hrd;
        array(out, HevcNal.VPS, vps, complete);
        array(out, HevcNal.SPS, sps, complete);
        array(out, HevcNal.PPS, pps, complete);
        if (sei != null) {
            array(out, HevcNal.PREFIX_SEI, sei, true);
        }
        return out.toByteArray();
    }

    /**
     * Appends an array of one NAL unit to a configuration record.
     *
     * @param out the record
     * @param type the NAL unit type
     * @param payload the raw byte sequence payload
     * @param complete {@code array_completeness}: whether no NAL unit of the type is in the samples
     */
    private static void array(ByteArrayOutputStream out, int type, byte[] payload, boolean complete) {
        var unit = NalWriter.unit(type, payload);
        out.write((complete ? 0x80 : 0) | type);
        out.write(0);
        out.write(1);
        out.write(unit.length >>> 8);
        out.write(unit.length);
        out.write(unit, 0, unit.length);
    }
}
