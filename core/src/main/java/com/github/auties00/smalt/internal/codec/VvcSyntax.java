package com.github.auties00.smalt.internal.codec;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ChromaSiting;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.internal.bits.MsbBitReader;
import com.github.auties00.smalt.internal.nal.NalUnits;
import com.github.auties00.smalt.track.Rational;

import java.util.Arrays;

/**
 * Reads the fields of VVC video and sequence parameter sets that describe and time the pictures of a stream without
 * decoding it (ITU-T H.266 clauses 7.3.2.4, 7.3.3, 7.3.10 and Rec. ITU-T H.274 clause 7.2): the profile, tier and
 * level, the picture size, color and sample aspect ratio, the frame rate and the reorder bounds.
 *
 * <p>Every method returns {@code null} for a unit it cannot read. Units are whole NAL units, two-byte header
 * included, with their emulation prevention bytes.
 */
public final class VvcSyntax {
    /**
     * The NAL unit type of an IDR picture with leading pictures.
     */
    public static final int IDR_W_RADL = 7;

    /**
     * The NAL unit type of an IDR picture without leading pictures.
     */
    public static final int IDR_N_LP = 8;

    /**
     * The NAL unit type of a clean random access picture.
     */
    public static final int CRA = 9;

    /**
     * The NAL unit type of a gradual decoding refresh picture.
     */
    public static final int GDR = 10;

    /**
     * The NAL unit type of operating point information.
     */
    public static final int OPI = 12;

    /**
     * The NAL unit type of decoding capability information.
     */
    public static final int DCI = 13;

    /**
     * The NAL unit type of a video parameter set.
     */
    public static final int VPS = 14;

    /**
     * The NAL unit type of a sequence parameter set.
     */
    public static final int SPS = 15;

    /**
     * The NAL unit type of a picture parameter set.
     */
    public static final int PPS = 16;

    /**
     * The NAL unit type of a prefix adaptation parameter set.
     */
    public static final int PREFIX_APS = 17;

    /**
     * The NAL unit type of a picture header.
     */
    public static final int PH = 19;

    /**
     * The NAL unit type of an access unit delimiter.
     */
    public static final int AUD = 20;

    /**
     * The NAL unit type of an end of sequence.
     */
    public static final int EOS = 21;

    /**
     * The NAL unit type of an end of bitstream.
     */
    public static final int EOB = 22;

    /**
     * The NAL unit type of a prefix SEI message.
     */
    public static final int PREFIX_SEI = 23;

    /**
     * The NAL unit type of a suffix SEI message.
     */
    public static final int SUFFIX_SEI = 24;

    /**
     * The largest number of subpictures of a sequence (Table A.8 bounds it at 600).
     */
    private static final int MAX_SUBPICS = 600;

    /**
     * The largest number of entries of a reference picture list structure.
     */
    private static final int MAX_REF_ENTRIES = 29;

    /**
     * The most bytes of a NAL unit read for its picture and slice headers.
     */
    private static final int HEADER_BYTES = 4096;

    /**
     * The aspect ratios of {@code vui_aspect_ratio_idc} 1 to 16 (Rec. ITU-T H.273 Table 7).
     */
    private static final int[][] SAR_TABLE = {{1, 1}, {12, 11}, {10, 11}, {16, 11}, {40, 33}, {24, 11}, {20, 11},
            {32, 11}, {80, 33}, {18, 11}, {15, 11}, {64, 33}, {160, 99}, {4, 3}, {3, 2}, {2, 1}};

    private VvcSyntax() {
        throw new AssertionError();
    }

    /**
     * The fields of a sequence parameter set this library needs without decoding the stream.
     *
     * @param id {@code sps_seq_parameter_set_id}
     * @param vpsId {@code sps_video_parameter_set_id}
     * @param maxSubLayers {@code sps_max_sublayers_minus1 + 1}
     * @param chromaFormatIdc {@code sps_chroma_format_idc}
     * @param bitDepth {@code sps_bitdepth_minus8 + 8}
     * @param profileTierLevel the bytes of the {@code profile_tier_level( 1, sps_max_sublayers_minus1 )} structure,
     * from {@code general_profile_idc} to its end, or {@code null} when the set carries none
     * @param constraintBytes the number of bytes of the structure, from {@code ptl_frame_only_constraint_flag} to the
     * end of {@code general_constraints_info( )}, or 0 without the structure
     * @param profileIdc {@code general_profile_idc}, or 0 without the structure
     * @param tier {@code general_tier_flag}
     * @param levelIdc {@code general_level_idc}, or 0 without the structure
     * @param maxWidth {@code sps_pic_width_max_in_luma_samples}
     * @param maxHeight {@code sps_pic_height_max_in_luma_samples}
     * @param width the maximum width less the conformance window
     * @param height the maximum height less the conformance window
     * @param log2MaxPocLsb {@code sps_log2_max_pic_order_cnt_lsb_minus4 + 4}
     * @param pocMsbCycleLen {@code sps_poc_msb_cycle_len_minus1 + 1}, or 0 when {@code sps_poc_msb_cycle_flag} is
     * zero
     * @param extraPhBits {@code NumExtraPhBits}
     * @param alf {@code sps_alf_enabled_flag}
     * @param ccalf {@code sps_ccalf_enabled_flag}
     * @param lmcs {@code sps_lmcs_enabled_flag}
     * @param explicitScalingList {@code sps_explicit_scaling_list_enabled_flag}
     * @param virtualBoundariesInPh whether {@code sps_virtual_boundaries_enabled_flag} is set and
     * {@code sps_virtual_boundaries_present_flag} is not
     * @param reorderPictures {@code dpb_max_num_reorder_pics} of the highest sublayer, or -1 without DPB parameters
     * @param latencyIncreasePlus1 {@code dpb_max_latency_increase_plus1} of the highest sublayer
     * @param maxDecPicBuffering {@code dpb_max_dec_pic_buffering_minus1 + 1} of the highest sublayer, or 0
     * @param timingUnits {@code num_units_in_tick} times the {@code elemental_duration_in_tc_minus1 + 1} of the
     * highest sublayer when its picture rate is fixed, or 0 without timing information
     * @param timingScale {@code time_scale}, or 0 without timing information
     * @param constantRate whether the timing information fixes the picture rate
     * @param fieldSeq {@code sps_field_seq_flag}: every picture is a field
     * @param color the color description of the VUI, or {@code null} when it signals none
     * @param sampleAspect the sample aspect ratio of the VUI, or {@code null} when it signals none
     * @param tools the fields the picture and slice headers depend on
     */
    public record Sps(int id, int vpsId, int maxSubLayers, int chromaFormatIdc, int bitDepth, byte[] profileTierLevel,
                      int constraintBytes, int profileIdc, int tier, int levelIdc, int maxWidth, int maxHeight,
                      int width, int height, int log2MaxPocLsb, int pocMsbCycleLen, int extraPhBits, boolean alf,
                      boolean ccalf, boolean lmcs, boolean explicitScalingList, boolean virtualBoundariesInPh,
                      int reorderPictures, int latencyIncreasePlus1, int maxDecPicBuffering, long timingUnits,
                      long timingScale, boolean constantRate, boolean fieldSeq, ColorInfo color,
                      Rational sampleAspect, SliceTools tools) {
        /**
         * {@return the chroma format}
         */
        public ChromaFormat chroma() {
            return switch (chromaFormatIdc) {
                case 0 -> ChromaFormat.MONOCHROME;
                case 2 -> ChromaFormat.YUV422;
                case 3 -> ChromaFormat.YUV444;
                default -> ChromaFormat.YUV420;
            };
        }

        /**
         * {@return the picture rate of the timing information, or {@code null} without one}
         */
        public Rational pictureRate() {
            return timingUnits > 0 && timingScale > 0 ? new Rational(timingScale, timingUnits).reduce() : null;
        }
    }

    /**
     * The subpicture layout of a sequence parameter set, in CTUs.
     *
     * @param present {@code sps_subpic_info_present_flag}
     * @param idLength {@code sps_subpic_id_len_minus1 + 1}, or 0 without subpicture information
     * @param ids {@code sps_subpic_id} by subpicture index (-1 where the picture parameter set signals it) when
     * {@code sps_subpic_id_mapping_explicitly_signalled_flag} is set, or {@code null} when the identifiers are the
     * indexes
     * @param x the left CTU column of each subpicture
     * @param y the top CTU row of each subpicture
     * @param width the width in CTUs of each subpicture
     * @param height the height in CTUs of each subpicture
     */
    public record Subpictures(boolean present, int idLength, int[] ids, int[] x, int[] y, int[] width, int[] height) {
        /**
         * {@return the number of subpictures}
         */
        public int count() {
            return x.length;
        }

        /**
         * {@return the index of the subpicture holding a CTU, or -1}
         *
         * @param column the CTU column
         * @param row the CTU row
         */
        public int indexOf(int column, int row) {
            for (var i = 0; i < x.length; i++) {
                if (column >= x[i] && column < x[i] + width[i] && row >= y[i] && row < y[i] + height[i]) {
                    return i;
                }
            }
            return -1;
        }
    }

    /**
     * A {@code ref_pic_list_struct} of a sequence parameter set, picture header or slice header.
     *
     * @param ltrpInHeader {@code ltrp_in_header_flag}: the long-term entries' order count bits follow in the
     * header that selects the structure
     * @param kinds {@link #SHORT_TERM}, {@link #LONG_TERM} or {@link #INTER_LAYER} for each entry
     * @param values for a short-term entry the sum of the signed order count deltas through it (the reference's
     * order count less the picture's); for a long-term entry its {@code rpls_poc_lsb_lt}, or -1 when the header
     * carries it; for an inter-layer entry its {@code ilrp_idx}
     */
    public record RefList(boolean ltrpInHeader, byte[] kinds, int[] values) {
        /**
         * The kind of a short-term reference entry.
         */
        public static final byte SHORT_TERM = 0;

        /**
         * The kind of a long-term reference entry.
         */
        public static final byte LONG_TERM = 1;

        /**
         * The kind of an inter-layer reference entry.
         */
        public static final byte INTER_LAYER = 2;

        /**
         * {@return the number of long-term entries}
         */
        int longTermCount() {
            var count = 0;
            for (var kind : kinds) {
                count += kind == LONG_TERM ? 1 : 0;
            }
            return count;
        }
    }

    /**
     * The fields of a sequence parameter set its picture and slice headers depend on.
     *
     * @param log2Ctu {@code CtbLog2SizeY}
     * @param log2MinCb {@code MinCbLog2SizeY}
     * @param subpictures the subpicture layout; one subpicture covering the picture without subpicture
     * information
     * @param extraShBits {@code NumExtraShBits}
     * @param partitionOverride {@code sps_partition_constraints_override_enabled_flag}
     * @param dualTree {@code sps_qtbtt_dual_tree_intra_flag}
     * @param jointCbCr {@code sps_joint_cbcr_enabled_flag}
     * @param sao {@code sps_sao_enabled_flag}
     * @param longTermRefs {@code sps_long_term_ref_pics_flag}
     * @param interLayer {@code sps_inter_layer_prediction_enabled_flag}
     * @param idrRplPresent {@code sps_idr_rpl_present_flag}
     * @param weighted whether {@code sps_weighted_pred_flag} or {@code sps_weighted_bipred_flag} is set
     * @param rplLists the candidate reference picture list structures of each list
     * @param temporalMvp {@code sps_temporal_mvp_enabled_flag}
     * @param mmvdFullpel {@code sps_mmvd_fullpel_only_enabled_flag}
     * @param bdofControl {@code sps_bdof_control_present_in_ph_flag}
     * @param dmvrControl {@code sps_dmvr_control_present_in_ph_flag}
     * @param profControl {@code sps_prof_control_present_in_ph_flag}
     */
    public record SliceTools(int log2Ctu, int log2MinCb, Subpictures subpictures, int extraShBits,
                             boolean partitionOverride, boolean dualTree, boolean jointCbCr, boolean sao,
                             boolean longTermRefs, boolean interLayer, boolean idrRplPresent, boolean weighted,
                             RefList[][] rplLists, boolean temporalMvp, boolean mmvdFullpel, boolean bdofControl,
                             boolean dmvrControl, boolean profControl) {
    }

    /**
     * The fields of a video parameter set that describe one of its output layer sets.
     *
     * @param id {@code vps_video_parameter_set_id}
     * @param maxLayers {@code vps_max_layers_minus1 + 1}
     * @param olsIndex the index of the output layer set
     * @param layerIds the {@code nuh_layer_id} of every layer of the set, in increasing layer index
     * @param profileTierLevel the profile, tier and level structure of the set in the layout of a
     * {@code VvcPTLRecord} after its {@code num_bytes_constraint_info} byte, profile and tier inferred from the
     * previous structure when the VPS does not repeat them
     * @param constraintBytes {@code num_bytes_constraint_info}: the bytes from {@code ptl_frame_only_constraint_flag}
     * through the general constraint information
     * @param maxSubLayers {@code vps_ptl_max_tid + 1} of the structure
     * @param width {@code vps_ols_dpb_pic_width} of a set of several layers, 0 for a single-layer set
     * @param height {@code vps_ols_dpb_pic_height} of a set of several layers, 0 for a single-layer set
     * @param chromaFormatIdc {@code vps_ols_dpb_chroma_format} of a set of several layers, -1 for a single-layer set
     * @param bitDepth {@code vps_ols_dpb_bitdepth_minus8 + 8} of a set of several layers, 0 for a single-layer set
     */
    public record Vps(int id, int maxLayers, int olsIndex, int[] layerIds, byte[] profileTierLevel,
                      int constraintBytes, int maxSubLayers, int width, int height, int chromaFormatIdc,
                      int bitDepth) {
    }

    /**
     * {@return the {@code nal_unit_type} of a NAL unit}
     *
     * @param data the bytes
     * @param offset the index of the two-byte NAL unit header
     */
    public static int type(byte[] data, int offset) {
        return (data[offset + 1] & 0xFF) >> 3;
    }

    /**
     * {@return the {@code nuh_layer_id} of a NAL unit}
     *
     * @param data the bytes
     * @param offset the index of the two-byte NAL unit header
     */
    public static int layer(byte[] data, int offset) {
        return data[offset] & 0x3F;
    }

    /**
     * {@return the {@code TemporalId} of a NAL unit, -1 for an invalid {@code nuh_temporal_id_plus1} of zero}
     *
     * @param data the bytes
     * @param offset the index of the two-byte NAL unit header
     */
    public static int temporalId(byte[] data, int offset) {
        return (data[offset + 1] & 7) - 1;
    }

    /**
     * {@return whether a NAL unit type holds a coded slice, reserved VCL types included}
     *
     * @param type the NAL unit type
     */
    public static boolean isSlice(int type) {
        return type <= 11;
    }

    /**
     * {@return whether a NAL unit type is an IRAP picture: IDR or CRA}
     *
     * @param type the NAL unit type
     */
    public static boolean isIrap(int type) {
        return type >= IDR_W_RADL && type <= CRA;
    }

    /**
     * {@return the identifier of a parameter set, or -1 for another unit}
     *
     * <p>{@code vps_video_parameter_set_id} and {@code sps_seq_parameter_set_id} are four bits, and
     * {@code pps_pic_parameter_set_id} six bits, at the start of the payload.
     *
     * @param data the bytes
     * @param offset the index of the NAL unit header
     * @param length the NAL unit length
     */
    public static int parameterSetId(byte[] data, int offset, int length) {
        if (length < 3) {
            return -1;
        }
        var first = data[offset + 2] & 0xFF;
        return switch (type(data, offset)) {
            case VPS, SPS -> first >> 4;
            case PPS -> first >> 2;
            default -> -1;
        };
    }

    /**
     * Reads a video parameter set through the decoded picture buffer sizes of its multi-layer output layer sets
     * (clause 7.3.2.3), and picks the output layer set a track carrying every layer of the stream represents: the
     * one with the most layers, the lowest index among equals.
     *
     * @param data the bytes
     * @param offset the index of the NAL unit header
     * @param length the NAL unit length
     * @return the fields, or {@code null}
     */
    public static Vps vps(byte[] data, int offset, int length) {
        if (length < 4) {
            return null;
        }
        try {
            var bits = new MsbBitReader(NalUnits.unescape(data, offset + 2, length - 2));
            var id = bits.read(4);
            var maxLayers = bits.read(6) + 1;
            var maxSubLayersMinus1 = bits.read(3);
            if (maxSubLayersMinus1 > 6) {
                return null;
            }
            var defaultMaxTid = maxLayers <= 1 || maxSubLayersMinus1 <= 0 || bits.readFlag();
            var allIndependent = maxLayers <= 1 || bits.readFlag();
            var layerIds = new int[maxLayers];
            var direct = new boolean[maxLayers][maxLayers];
            for (var i = 0; i < maxLayers; i++) {
                layerIds[i] = bits.read(6);
                if (i > 0 && !allIndependent && !bits.readFlag()) {
                    var maxTidPresent = bits.readFlag();
                    for (var j = 0; j < i; j++) {
                        direct[i][j] = bits.readFlag();
                        if (maxTidPresent && direct[i][j]) {
                            bits.skip(3);
                        }
                    }
                }
            }
            var eachLayerIsOls = maxLayers == 1;
            var mode = 2;
            var olsCount = maxLayers;
            boolean[][] outputFlags = null;
            if (maxLayers > 1) {
                eachLayerIsOls = allIndependent && bits.readFlag();
                if (!eachLayerIsOls) {
                    if (!allIndependent) {
                        mode = bits.read(2);
                    }
                    if (mode == 2) {
                        olsCount = bits.read(8) + 2;
                        outputFlags = new boolean[olsCount][maxLayers];
                        for (var i = 1; i < olsCount; i++) {
                            for (var j = 0; j < maxLayers; j++) {
                                outputFlags[i][j] = bits.readFlag();
                            }
                        }
                    } else if (mode == 3) {
                        return null;
                    }
                }
            }
            var olsLayers = olsLayers(maxLayers, eachLayerIsOls, mode, olsCount, direct, outputFlags);
            var ptlCount = bits.read(8) + 1;
            var ptPresent = new boolean[ptlCount];
            var ptlMaxTid = new int[ptlCount];
            for (var i = 0; i < ptlCount; i++) {
                ptPresent[i] = i == 0 || bits.readFlag();
                ptlMaxTid[i] = defaultMaxTid ? maxSubLayersMinus1 : bits.read(3);
                if (ptlMaxTid[i] > maxSubLayersMinus1) {
                    return null;
                }
            }
            bits.alignToByte();
            var ptls = new byte[ptlCount][];
            var constraintBytes = new int[ptlCount];
            for (var i = 0; i < ptlCount; i++) {
                var profileTier = ptPresent[i] ? bits.read(8) : ptls[i - 1][0] & 0xFF;
                var level = bits.read(8);
                var flags = bits.read(2);
                var record = new java.io.ByteArrayOutputStream();
                record.write(profileTier);
                record.write(level);
                if (ptPresent[i]) {
                    var start = bits.bitPosition();
                    if (bits.readFlag()) {
                        bits.skip(71);
                        bits.skip(bits.read(8));
                    }
                    bits.alignToByte();
                    var gciBits = (int) (bits.bitPosition() - start);
                    bits.seek(start);
                    var first = bits.read(Math.min(6, gciBits));
                    record.write((flags << 6) | (first << (6 - Math.min(6, gciBits))));
                    for (var remaining = gciBits - 6; remaining > 0; remaining -= 8) {
                        record.write(bits.read(8));
                    }
                    constraintBytes[i] = (gciBits + 2) >> 3;
                } else {
                    var previous = ptls[i - 1];
                    var gci = Arrays.copyOfRange(previous, 2, 2 + constraintBytes[i - 1]);
                    gci[0] = (byte) ((flags << 6) | (gci[0] & 0x3F));
                    record.writeBytes(gci);
                    constraintBytes[i] = constraintBytes[i - 1];
                }
                var levelPresent = new boolean[ptlMaxTid[i]];
                var presentBits = 0;
                for (var k = ptlMaxTid[i] - 1; k >= 0; k--) {
                    levelPresent[k] = bits.readFlag();
                    presentBits = (presentBits << 1) | (levelPresent[k] ? 1 : 0);
                }
                bits.alignToByte();
                if (ptlMaxTid[i] > 0) {
                    record.write(presentBits << (8 - ptlMaxTid[i]));
                }
                for (var k = ptlMaxTid[i] - 1; k >= 0; k--) {
                    if (levelPresent[k]) {
                        record.write(bits.read(8));
                    }
                }
                if (ptPresent[i]) {
                    var subProfiles = bits.read(8);
                    record.write(subProfiles);
                    for (var k = 0; k < 4 * subProfiles; k++) {
                        record.write(bits.read(8));
                    }
                } else {
                    record.writeBytes(subProfiles(ptls[i - 1], constraintBytes[i - 1], ptlMaxTid[i - 1]));
                }
                if (bits.overrun()) {
                    return null;
                }
                ptls[i] = record.toByteArray();
            }
            var olsPtl = new int[olsCount];
            if (ptlCount > 1 && ptlCount != olsCount) {
                for (var i = 0; i < olsCount; i++) {
                    olsPtl[i] = bits.read(8);
                    if (olsPtl[i] >= ptlCount) {
                        return null;
                    }
                }
            } else if (ptlCount > 1) {
                for (var i = 0; i < olsCount; i++) {
                    olsPtl[i] = i;
                }
            }
            var chosen = 0;
            for (var i = 1; i < olsCount; i++) {
                if (olsLayers[i].length > olsLayers[chosen].length) {
                    chosen = i;
                }
            }
            var width = 0;
            var height = 0;
            var chroma = -1;
            var bitDepth = 0;
            if (!eachLayerIsOls) {
                var dpbCount = bits.readUe() + 1;
                var multiLayerOlss = 0;
                var chosenMulti = -1;
                for (var i = 0; i < olsCount; i++) {
                    if (olsLayers[i].length > 1) {
                        if (i == chosen) {
                            chosenMulti = multiLayerOlss;
                        }
                        multiLayerOlss++;
                    }
                }
                if (dpbCount > 64) {
                    return null;
                }
                var subLayerInfo = maxSubLayersMinus1 > 0 && bits.readFlag();
                for (var i = 0; i < dpbCount; i++) {
                    var maxTid = defaultMaxTid ? maxSubLayersMinus1 : bits.read(3);
                    for (var k = subLayerInfo ? 0 : maxTid; k <= maxTid; k++) {
                        bits.readUe();
                        bits.readUe();
                        bits.readUe();
                    }
                }
                for (var i = 0; i < multiLayerOlss; i++) {
                    var olsWidth = bits.readUe();
                    var olsHeight = bits.readUe();
                    var olsChroma = bits.read(2);
                    var olsBitDepth = bits.readUe() + 8;
                    if (dpbCount > 1 && dpbCount != multiLayerOlss) {
                        bits.readUe();
                    }
                    if (i == chosenMulti) {
                        width = olsWidth;
                        height = olsHeight;
                        chroma = olsChroma;
                        bitDepth = olsBitDepth;
                    }
                }
            }
            if (bits.overrun()) {
                return null;
            }
            var ptlIndex = olsPtl[chosen];
            var layers = new int[olsLayers[chosen].length];
            for (var i = 0; i < layers.length; i++) {
                layers[i] = layerIds[olsLayers[chosen][i]];
            }
            return new Vps(id, maxLayers, chosen, layers, ptls[ptlIndex], constraintBytes[ptlIndex],
                    ptlMaxTid[ptlIndex] + 1, width, height, chroma, bitDepth);
        } catch (MediaException exception) {
            return null;
        }
    }

    /**
     * Reads a sequence parameter set through its VUI.
     *
     * @param data the bytes
     * @param offset the index of the NAL unit header
     * @param length the NAL unit length
     * @return the fields, or {@code null}
     */
    public static Sps sps(byte[] data, int offset, int length) {
        if (length < 4) {
            return null;
        }
        try {
            var rbsp = NalUnits.unescape(data, offset + 2, length - 2);
            var bits = new MsbBitReader(rbsp);
            var id = bits.read(4);
            var vpsId = bits.read(4);
            var maxSubLayers = bits.read(3) + 1;
            var chromaFormatIdc = bits.read(2);
            var log2Ctu = bits.read(2) + 5;
            if (maxSubLayers > 7 || log2Ctu > 7) {
                return null;
            }
            var ptlPresent = bits.readFlag();
            byte[] ptl = null;
            var constraintBytes = 0;
            var profileIdc = 0;
            var tier = 0;
            var levelIdc = 0;
            if (ptlPresent) {
                var start = (int) (bits.bitPosition() >> 3);
                profileIdc = bits.read(7);
                tier = bits.read(1);
                levelIdc = bits.read(8);
                bits.skip(2);
                if (bits.readFlag()) {
                    bits.skip(71);
                    bits.skip(bits.read(8));
                }
                bits.alignToByte();
                constraintBytes = (int) (bits.bitPosition() >> 3) - start - 2;
                var levelPresent = new boolean[maxSubLayers];
                for (var i = maxSubLayers - 2; i >= 0; i--) {
                    levelPresent[i] = bits.readFlag();
                }
                bits.alignToByte();
                for (var i = maxSubLayers - 2; i >= 0; i--) {
                    if (levelPresent[i]) {
                        bits.skip(8);
                    }
                }
                bits.skip(32L * bits.read(8));
                if (bits.overrun()) {
                    return null;
                }
                ptl = Arrays.copyOfRange(rbsp, start, (int) (bits.bitPosition() >> 3));
            }
            bits.readFlag();
            if (bits.readFlag()) {
                bits.readFlag();
            }
            var maxWidth = bits.readUe();
            var maxHeight = bits.readUe();
            var subWidth = chromaFormatIdc == 1 || chromaFormatIdc == 2 ? 2 : 1;
            var subHeight = chromaFormatIdc == 1 ? 2 : 1;
            var width = maxWidth;
            var height = maxHeight;
            if (bits.readFlag()) {
                var left = bits.readUe();
                var right = bits.readUe();
                var top = bits.readUe();
                var bottom = bits.readUe();
                width -= subWidth * (left + right);
                height -= subHeight * (top + bottom);
            }
            var ctu = 1 << log2Ctu;
            var widthInCtus = (maxWidth + ctu - 1) >> log2Ctu;
            var heightInCtus = (maxHeight + ctu - 1) >> log2Ctu;
            var subpictures = bits.readFlag()
                    ? readSubpictures(bits, maxWidth, maxHeight, ctu, widthInCtus, heightInCtus)
                    : new Subpictures(false, 0, null, new int[]{0}, new int[]{0}, new int[]{widthInCtus},
                    new int[]{heightInCtus});
            if (subpictures == null) {
                return null;
            }
            var bitDepth = bits.readUe() + 8;
            bits.skip(2);
            var log2MaxPocLsb = bits.read(4) + 4;
            var pocMsbCycleLen = bits.readFlag() ? bits.readUe() + 1 : 0;
            var extraPhBits = 0;
            var extraPhBytes = bits.read(2);
            for (var i = 0; i < 8 * extraPhBytes; i++) {
                extraPhBits += bits.read(1);
            }
            var extraShBits = 0;
            var extraShBytes = bits.read(2);
            for (var i = 0; i < 8 * extraShBytes; i++) {
                extraShBits += bits.read(1);
            }
            var reorder = -1;
            var latency = 0;
            var buffering = 0;
            if (ptlPresent) {
                var subLayerInfo = maxSubLayers > 1 && bits.readFlag();
                for (var i = subLayerInfo ? 0 : maxSubLayers - 1; i < maxSubLayers; i++) {
                    buffering = bits.readUe() + 1;
                    reorder = bits.readUe();
                    latency = bits.readUe();
                }
            }
            var log2MinCb = bits.readUe() + 2;
            var partitionOverride = bits.readFlag();
            var minQtIntra = bits.readUe() + log2MinCb;
            if (bits.readUe() != 0) {
                bits.readUe();
                bits.readUe();
            }
            var dualTree = chromaFormatIdc != 0 && bits.readFlag();
            if (dualTree) {
                bits.readUe();
                if (bits.readUe() != 0) {
                    bits.readUe();
                    bits.readUe();
                }
            }
            bits.readUe();
            if (bits.readUe() != 0) {
                bits.readUe();
                bits.readUe();
            }
            if (minQtIntra < 0) {
                return null;
            }
            var maxTransform64 = ctu > 32 && bits.readFlag();
            var transformSkip = bits.readFlag();
            if (transformSkip) {
                bits.readUe();
                bits.readFlag();
            }
            if (bits.readFlag()) {
                bits.skip(2);
            }
            var lfnst = bits.readFlag();
            var jointCbCr = false;
            if (chromaFormatIdc != 0) {
                jointCbCr = bits.readFlag();
                var tables = bits.readFlag() ? 1 : jointCbCr ? 3 : 2;
                for (var i = 0; i < tables; i++) {
                    bits.readSe();
                    var points = bits.readUe() + 1;
                    if (points > 64) {
                        return null;
                    }
                    for (var j = 0; j < points; j++) {
                        bits.readUe();
                        bits.readUe();
                    }
                }
            }
            var sao = bits.readFlag();
            var alf = bits.readFlag();
            var ccalf = alf && chromaFormatIdc != 0 && bits.readFlag();
            var lmcs = bits.readFlag();
            var weightedPred = bits.readFlag();
            var weightedBipred = bits.readFlag();
            var longTermRefs = bits.readFlag();
            var interLayer = vpsId > 0 && bits.readFlag();
            var idrRplPresent = bits.readFlag();
            var rpl1SameAsRpl0 = bits.readFlag();
            var weighted = weightedPred || weightedBipred;
            var rplLists = new RefList[2][];
            for (var list = 0; list < (rpl1SameAsRpl0 ? 1 : 2); list++) {
                var count = bits.readUe();
                if (count > 64) {
                    return null;
                }
                rplLists[list] = new RefList[count];
                for (var j = 0; j < count; j++) {
                    rplLists[list][j] = readRefPicList(bits, longTermRefs, interLayer, weighted, log2MaxPocLsb, true);
                    if (rplLists[list][j] == null) {
                        return null;
                    }
                }
            }
            if (rpl1SameAsRpl0) {
                rplLists[1] = rplLists[0];
            }
            bits.readFlag();
            var temporalMvp = bits.readFlag();
            if (temporalMvp) {
                bits.readFlag();
            }
            var amvr = bits.readFlag();
            var bdofControl = bits.readFlag() && bits.readFlag();
            bits.readFlag();
            var dmvrControl = bits.readFlag() && bits.readFlag();
            var mmvdFullpel = bits.readFlag() && bits.readFlag();
            var maxMergeCand = 6 - bits.readUe();
            bits.readFlag();
            var profControl = false;
            if (bits.readFlag()) {
                bits.readUe();
                bits.readFlag();
                if (amvr) {
                    bits.readFlag();
                }
                profControl = bits.readFlag() && bits.readFlag();
            }
            bits.readFlag();
            bits.readFlag();
            if (maxMergeCand >= 2 && bits.readFlag() && maxMergeCand >= 3) {
                bits.readUe();
            }
            bits.readUe();
            bits.skip(3);
            if (chromaFormatIdc != 0) {
                bits.readFlag();
            }
            if (chromaFormatIdc == 1) {
                bits.skip(2);
            }
            var palette = bits.readFlag();
            var act = chromaFormatIdc == 3 && !maxTransform64 && bits.readFlag();
            if (transformSkip || palette) {
                bits.readUe();
            }
            if (bits.readFlag()) {
                bits.readUe();
            }
            if (bits.readFlag()) {
                var intervals = bits.read(2) + 2;
                bits.readSe();
                for (var i = 0; i < intervals - 1; i++) {
                    bits.readSe();
                    bits.readUe();
                }
            }
            var explicitScaling = bits.readFlag();
            if (lfnst && explicitScaling) {
                bits.readFlag();
            }
            if (act && explicitScaling && bits.readFlag()) {
                bits.readFlag();
            }
            bits.skip(2);
            var virtualBoundariesInPh = false;
            if (bits.readFlag()) {
                if (bits.readFlag()) {
                    var vertical = bits.readUe();
                    if (vertical > 3) {
                        return null;
                    }
                    for (var i = 0; i < vertical; i++) {
                        bits.readUe();
                    }
                    var horizontal = bits.readUe();
                    if (horizontal > 3) {
                        return null;
                    }
                    for (var i = 0; i < horizontal; i++) {
                        bits.readUe();
                    }
                } else {
                    virtualBoundariesInPh = true;
                }
            }
            long timingUnits = 0;
            long timingScale = 0;
            var constant = false;
            if (ptlPresent && bits.readFlag()) {
                var timing = readTiming(bits, maxSubLayers);
                if (timing == null) {
                    return null;
                }
                timingUnits = timing[0];
                timingScale = timing[1];
                constant = timing[2] != 0;
            }
            var fieldSeq = bits.readFlag();
            ColorInfo color = null;
            Rational sar = null;
            if (bits.readFlag()) {
                var payloadSize = bits.readUe() + 1;
                bits.alignToByte();
                var start = (int) (bits.bitPosition() >> 3);
                if (start + payloadSize > rbsp.length) {
                    return null;
                }
                var vui = new MsbBitReader(rbsp, start, payloadSize);
                var progressive = vui.readFlag();
                var interlaced = vui.readFlag();
                vui.skip(2);
                if (vui.readFlag()) {
                    vui.readFlag();
                    var idc = vui.read(8);
                    if (idc == 255) {
                        var w = vui.read(16);
                        var h = vui.read(16);
                        sar = w > 0 && h > 0 ? new Rational(w, h).reduce() : null;
                    } else if (idc >= 1 && idc <= SAR_TABLE.length) {
                        sar = new Rational(SAR_TABLE[idc - 1][0], SAR_TABLE[idc - 1][1]);
                    }
                }
                if (vui.readFlag()) {
                    vui.readFlag();
                }
                var signaled = false;
                var primaries = 2;
                var transfer = 2;
                var matrix = 2;
                var fullRange = false;
                if (vui.readFlag()) {
                    primaries = vui.read(8);
                    transfer = vui.read(8);
                    matrix = vui.read(8);
                    fullRange = vui.readFlag();
                    signaled = true;
                }
                var siting = ChromaSiting.UNSPECIFIED;
                if (vui.readFlag()) {
                    siting = ChromaSiting.of(vui.readUe());
                    if (!progressive || interlaced) {
                        vui.readUe();
                    }
                    signaled = true;
                }
                if (vui.overrun()) {
                    sar = null;
                } else if (signaled) {
                    color = new ColorInfo(MatrixCoefficients.of(matrix), fullRange ? ColorRange.FULL
                            : ColorRange.LIMITED, ColorPrimaries.of(primaries), TransferCharacteristics.of(transfer))
                            .withChromaSiting(siting);
                }
            }
            if (bits.overrun() || bitDepth > 16 || log2MaxPocLsb > 16 || maxWidth <= 0 || maxHeight <= 0
                    || width <= 0 || height <= 0) {
                return null;
            }
            var tools = new SliceTools(log2Ctu, log2MinCb, subpictures, extraShBits, partitionOverride, dualTree,
                    jointCbCr, sao, longTermRefs, interLayer, idrRplPresent, weighted, rplLists, temporalMvp,
                    mmvdFullpel, bdofControl, dmvrControl, profControl);
            return new Sps(id, vpsId, maxSubLayers, chromaFormatIdc, bitDepth, ptl, constraintBytes, profileIdc, tier,
                    levelIdc, maxWidth, maxHeight, width, height, log2MaxPocLsb, pocMsbCycleLen, extraPhBits, alf,
                    ccalf, lmcs, explicitScaling, virtualBoundariesInPh, reorder, latency, buffering, timingUnits,
                    timingScale, constant, fieldSeq, color, sar, tools);
        } catch (MediaException exception) {
            return null;
        }
    }

    /**
     * Derives the layers of every output layer set of a video parameter set (clause 7.4.3.3).
     *
     * @param maxLayers the number of layers
     * @param eachLayerIsOls {@code vps_each_layer_is_an_ols_flag}
     * @param mode {@code vps_ols_mode_idc}
     * @param olsCount {@code TotalNumOlss}
     * @param direct {@code vps_direct_ref_layer_flag}
     * @param outputFlags {@code vps_ols_output_layer_flag} for mode 2, else {@code null}
     * @return the layer indexes of each set, increasing
     */
    private static int[][] olsLayers(int maxLayers, boolean eachLayerIsOls, int mode, int olsCount,
                                     boolean[][] direct, boolean[][] outputFlags) {
        var dependency = new boolean[maxLayers][maxLayers];
        for (var i = 0; i < maxLayers; i++) {
            for (var j = 0; j < i; j++) {
                if (direct[i][j]) {
                    dependency[i][j] = true;
                    for (var k = 0; k < j; k++) {
                        dependency[i][k] |= dependency[j][k];
                    }
                }
            }
        }
        var result = new int[olsCount][];
        for (var i = 0; i < olsCount; i++) {
            var included = new boolean[maxLayers];
            if (eachLayerIsOls) {
                included[i] = true;
            } else if (mode != 2) {
                Arrays.fill(included, 0, i + 1, true);
            } else if (i == 0) {
                included[0] = true;
            } else {
                for (var j = 0; j < maxLayers; j++) {
                    if (outputFlags[i][j]) {
                        included[j] = true;
                        for (var k = 0; k < j; k++) {
                            included[k] |= dependency[j][k];
                        }
                    }
                }
            }
            var count = 0;
            for (var flag : included) {
                count += flag ? 1 : 0;
            }
            var layers = new int[count];
            for (int j = 0, n = 0; j < maxLayers; j++) {
                if (included[j]) {
                    layers[n++] = j;
                }
            }
            result[i] = layers;
        }
        return result;
    }

    /**
     * {@return the trailing {@code ptl_num_sub_profiles} byte and sub-profile identifiers of a structure built by
     * {@link #vps(byte[], int, int)}}
     *
     * @param ptl the structure
     * @param constraintBytes its {@code num_bytes_constraint_info}
     * @param maxTid its {@code vps_ptl_max_tid}
     */
    private static byte[] subProfiles(byte[] ptl, int constraintBytes, int maxTid) {
        var position = 2 + constraintBytes;
        if (maxTid > 0) {
            position += 1 + Integer.bitCount(ptl[position] & 0xFF);
        }
        return Arrays.copyOfRange(ptl, position, ptl.length);
    }

    /**
     * Reads the subpicture layout and identifier mapping of a sequence parameter set.
     *
     * @param bits the reader, after {@code sps_subpic_info_present_flag}
     * @param maxWidth the maximum picture width
     * @param maxHeight the maximum picture height
     * @param ctu the CTU size
     * @param widthInCtus the maximum width in CTUs
     * @param heightInCtus the maximum height in CTUs
     * @return the layout, or {@code null} when a count is out of range
     */
    private static Subpictures readSubpictures(MsbBitReader bits, int maxWidth, int maxHeight, int ctu,
                                               int widthInCtus, int heightInCtus) throws MediaException.Malformed {
        var count = bits.readUe() + 1;
        if (count > MAX_SUBPICS) {
            return null;
        }
        var x = new int[count];
        var y = new int[count];
        var w = new int[count];
        var h = new int[count];
        if (count > 1) {
            var independent = bits.readFlag();
            var sameSize = bits.readFlag();
            var bitsX = ceilLog2(widthInCtus);
            var bitsY = ceilLog2(heightInCtus);
            for (var i = 0; i < count; i++) {
                if (!sameSize || i == 0) {
                    if (i > 0 && maxWidth > ctu) {
                        x[i] = bits.read(bitsX);
                    }
                    if (i > 0 && maxHeight > ctu) {
                        y[i] = bits.read(bitsY);
                    }
                    w[i] = i < count - 1 && maxWidth > ctu ? bits.read(bitsX) + 1 : widthInCtus - x[i];
                    h[i] = i < count - 1 && maxHeight > ctu ? bits.read(bitsY) + 1 : heightInCtus - y[i];
                } else {
                    var columns = Math.max(1, widthInCtus / w[0]);
                    x[i] = (i % columns) * w[0];
                    y[i] = (i / columns) * h[0];
                    w[i] = w[0];
                    h[i] = h[0];
                }
                if (!independent) {
                    bits.skip(2);
                }
            }
        } else {
            w[0] = widthInCtus;
            h[0] = heightInCtus;
        }
        var idLength = bits.readUe() + 1;
        if (idLength > 16) {
            return null;
        }
        int[] ids = null;
        if (bits.readFlag()) {
            ids = new int[count];
            Arrays.fill(ids, -1);
            if (bits.readFlag()) {
                for (var i = 0; i < count; i++) {
                    ids[i] = bits.read(idLength);
                }
            }
        }
        return new Subpictures(true, idLength, ids, x, y, w, h);
    }

    /**
     * Reads one {@code ref_pic_list_struct( listIdx, rplsIdx )} (clause 7.3.10).
     *
     * @param bits the reader
     * @param longTermRefs {@code sps_long_term_ref_pics_flag}
     * @param interLayer {@code sps_inter_layer_prediction_enabled_flag}
     * @param weighted whether weighted prediction or weighted bi-prediction is enabled
     * @param log2MaxPocLsb {@code sps_log2_max_pic_order_cnt_lsb_minus4 + 4}
     * @param inSps whether the structure is one of the sequence parameter set's candidates, which may signal
     * {@code ltrp_in_header_flag}
     * @return the structure, or {@code null} when it has too many entries
     */
    private static RefList readRefPicList(MsbBitReader bits, boolean longTermRefs, boolean interLayer,
                                          boolean weighted, int log2MaxPocLsb, boolean inSps)
            throws MediaException.Malformed {
        var entries = bits.readUe();
        if (entries > MAX_REF_ENTRIES) {
            return null;
        }
        var inHeader = longTermRefs;
        if (longTermRefs && entries > 0 && inSps) {
            inHeader = bits.readFlag();
        }
        var kinds = new byte[entries];
        var values = new int[entries];
        var cumulative = 0;
        for (var i = 0; i < entries; i++) {
            if (interLayer && bits.readFlag()) {
                kinds[i] = RefList.INTER_LAYER;
                values[i] = bits.readUe();
                continue;
            }
            var longTerm = longTermRefs && !bits.readFlag();
            if (!longTerm) {
                var delta = bits.readUe();
                if (!weighted || i == 0) {
                    delta++;
                }
                if (delta > 0 && bits.readFlag()) {
                    delta = -delta;
                }
                cumulative += delta;
                kinds[i] = RefList.SHORT_TERM;
                values[i] = cumulative;
            } else {
                kinds[i] = RefList.LONG_TERM;
                values[i] = inHeader ? -1 : bits.read(log2MaxPocLsb);
            }
        }
        return new RefList(inHeader, kinds, values);
    }

    /**
     * Reads {@code general_timing_hrd_parameters( )} and skips {@code ols_timing_hrd_parameters( )}.
     *
     * @param bits the reader, after {@code sps_timing_hrd_params_present_flag}
     * @param maxSubLayers the number of sublayers
     * @return {@code {units, scale, constant}}: the picture period of the highest sublayer as {@code units / scale}
     * seconds and 1 when the rate is fixed, or {@code null} when a count is out of range
     */
    private static long[] readTiming(MsbBitReader bits, int maxSubLayers) throws MediaException.Malformed {
        var units = bits.readLong(32);
        var scale = bits.readLong(32);
        var nal = bits.readFlag();
        var vcl = bits.readFlag();
        var du = false;
        var cpbCount = 0;
        if (nal || vcl) {
            bits.readFlag();
            du = bits.readFlag();
            if (du) {
                bits.skip(8);
            }
            bits.skip(8);
            if (du) {
                bits.skip(4);
            }
            cpbCount = bits.readUe();
            if (cpbCount > 31) {
                return null;
            }
        }
        var subLayerCpb = maxSubLayers > 1 && bits.readFlag();
        var elemental = 0;
        for (var i = subLayerCpb ? 0 : maxSubLayers - 1; i < maxSubLayers; i++) {
            var fixed = bits.readFlag() || bits.readFlag();
            elemental = 0;
            if (fixed) {
                elemental = bits.readUe() + 1;
            } else if ((nal || vcl) && cpbCount == 0) {
                bits.readFlag();
            }
            for (var k = 0; k < 2; k++) {
                if (k == 0 ? nal : vcl) {
                    for (var j = 0; j <= cpbCount; j++) {
                        bits.readUe();
                        bits.readUe();
                        if (du) {
                            bits.readUe();
                            bits.readUe();
                        }
                        bits.readFlag();
                    }
                }
            }
        }
        if (units <= 0 || scale <= 0) {
            return new long[]{0, 0, 0};
        }
        return new long[]{units * Math.max(1, elemental), scale, elemental > 0 ? 1 : 0};
    }

    /**
     * {@return {@code Ceil( Log2( value ) )} for a positive value}
     *
     * @param value the positive value
     */
    private static int ceilLog2(int value) {
        return value <= 1 ? 0 : 32 - Integer.numberOfLeadingZeros(value - 1);
    }
}
