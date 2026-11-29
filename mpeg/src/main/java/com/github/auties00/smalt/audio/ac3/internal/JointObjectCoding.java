package com.github.auties00.smalt.audio.ac3.internal;

import com.github.auties00.smalt.internal.bits.MsbBitReader;

import java.util.Arrays;

/**
 * Decodes the joint object coding (JOC) side information of an E-AC-3 frame and reconstructs the objects from the
 * channels of the downmix in the quadrature mirror filter bank domain (ETSI TS 103 420 clause 6).
 *
 * <p>{@link #parse(MsbBitReader, long)} reads the {@code joc()} payload of a frame;
 * {@link #reconstruct(float[][], float[][], int, float[][], float[][])} then interpolates the dequantized
 * reconstruction matrices over the frame's time slots (clause 6.6.5) and applies them (clause 6.6.6). A frame whose
 * side information is missing keeps the matrices of the frame before. Instances are mutable and not thread-safe.
 *
 * @implNote This implementation reads past the clip gain ({@code joc_clipgain_x_bits}, {@code joc_clipgain_y_bits}):
 * clause 6.6 does not apply it in the reconstruction. Sparse coded parameters are decoded literally as pseudocode 2
 * writes them, the channel index of a band differential to the coded index of the band before; the hosted streams
 * code every object in the generic mode.
 */
public final class JointObjectCoding {
    /**
     * The largest number of objects ({@code joc_num_objects_bits} is at most 15).
     */
    public static final int MAX_OBJECTS = 16;

    /**
     * The largest number of downmix channels.
     */
    public static final int MAX_CHANNELS = 7;

    /**
     * The number of parameter bands of each {@code joc_num_bands_idx} (table 50).
     */
    private static final int[] BANDS = {1, 3, 5, 7, 9, 12, 15, 23};

    /**
     * The number of downmix channels of each {@code joc_dmx_config_idx} (table 48).
     */
    private static final int[] CHANNELS = {5, 7, 7, 5, 7};

    /**
     * The parameter band of each subband, by band count (table 54), indexed by {@code joc_num_bands_idx}.
     */
    private static final int[][] BAND_MAP = new int[BANDS.length][ComplexQmf.BANDS];

    static {
        // the first subband of each row of table 54 and, per column (23, 15, 12, 9, 7, 5, 3, 1), its band
        int[] firstSubband = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 14, 16, 18, 20, 23, 26, 30, 35, 41, 48};
        int[][] columns = {
                {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22},
                {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13, 13, 14, 14, 14},
                {0, 1, 2, 3, 4, 4, 5, 5, 6, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 10, 11, 11, 11},
                {0, 1, 2, 3, 3, 4, 4, 5, 5, 6, 6, 6, 6, 7, 7, 7, 7, 8, 8, 8, 8, 8, 8},
                {0, 1, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 4, 5, 5, 5, 5, 6, 6, 6, 6, 6, 6},
                {0, 1, 1, 2, 2, 2, 2, 2, 2, 3, 3, 3, 3, 3, 3, 3, 3, 4, 4, 4, 4, 4, 4},
                {0, 0, 0, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2},
                {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0}};
        for (var index = 0; index < BANDS.length; index++) {
            var column = columns[BANDS.length - 1 - index];
            for (var row = 0; row < firstSubband.length; row++) {
                var last = row + 1 < firstSubband.length ? firstSubband[row + 1] : ComplexQmf.BANDS;
                for (var subband = firstSubband[row]; subband < last; subband++) {
                    BAND_MAP[index][subband] = column[row];
                }
            }
        }
    }

    /**
     * The downmix configuration {@code joc_dmx_config_idx} of the last frame parsed.
     */
    private int downmix = -1;

    /**
     * The number of downmix channels of the last frame parsed.
     */
    private int channels;

    /**
     * The number of objects of the last frame parsed.
     */
    private int objects;

    /**
     * The frame sequence counter of the last frame parsed.
     */
    private int sequence;

    /**
     * Whether the side information of each object is present.
     */
    private final boolean[] present = new boolean[MAX_OBJECTS];

    /**
     * The {@code joc_num_bands_idx} of each object.
     */
    private final int[] bandIndex = new int[MAX_OBJECTS];

    /**
     * Whether each object is coded in sparse mode.
     */
    private final boolean[] sparse = new boolean[MAX_OBJECTS];

    /**
     * The {@code joc_num_quant_idx} of each object.
     */
    private final int[] quantIndex = new int[MAX_OBJECTS];

    /**
     * Whether each object interpolates steeply ({@code joc_slope_idx} 1).
     */
    private final boolean[] steep = new boolean[MAX_OBJECTS];

    /**
     * The number of data points of each object.
     */
    private final int[] points = new int[MAX_OBJECTS];

    /**
     * The time slot offsets of the data points of each object.
     */
    private final int[][] offsets = new int[MAX_OBJECTS][2];

    /**
     * The quantized matrix {@code joc_mix_mtx_q} by object, data point, channel and parameter band.
     */
    private final int[][][][] quantized = new int[MAX_OBJECTS][2][MAX_CHANNELS][23];

    /**
     * The dequantized matrix {@code joc_mix_mtx_dq} by object, data point, channel and parameter band.
     */
    private final float[][][][] dequantized = new float[MAX_OBJECTS][2][MAX_CHANNELS][23];

    /**
     * The matrix reached at the end of the frame before, {@code joc_mix_mtx_prev}, by object, channel and subband.
     */
    private final float[][][] previous = new float[MAX_OBJECTS][MAX_CHANNELS][ComplexQmf.BANDS];

    /**
     * The sparse channel indices of one data point.
     */
    private final int[] channelIndex = new int[23];

    /**
     * Whether the side information of the frame being reconstructed was parsed, so that its data points apply.
     */
    private boolean fresh;

    /**
     * {@return the number of downmix channels the side information reconstructs from, 5 or 7, or 0 before any}
     */
    public int channels() {
        return channels;
    }

    /**
     * {@return the downmix configuration {@code joc_dmx_config_idx} (table 47): 0 for 5.X, 1 for 7.X, 2 for 5.X + 2,
     * 3 and 4 for 5.X and 5.X + 2 with a 90 degree phase shift, or -1 before any}
     */
    public int downmix() {
        return downmix;
    }

    /**
     * {@return the number of objects reconstructed, or 0 before any side information}
     */
    public int objects() {
        return objects;
    }

    /**
     * {@return the frame sequence counter {@code joc_seq_count} of the last side information parsed}
     */
    public int sequence() {
        return sequence;
    }

    /**
     * Parses a {@code joc()} payload (clause 6.2).
     *
     * <p>A payload with a reserved downmix configuration or extension, or one that runs past its end, is rejected and
     * leaves the matrices of the frame before in force.
     *
     * @param reader the reader, at the first payload bit
     * @param end the bit position just past the payload
     * @return whether the payload was valid
     */
    public boolean parse(MsbBitReader reader, long end) {
        fresh = false;
        var config = reader.read(3);
        var count = reader.read(6) + 1;
        var extension = reader.read(3);
        if (config >= CHANNELS.length || count > MAX_OBJECTS || extension != 0) {
            return false;
        }
        var numChannels = CHANNELS[config];
        if (downmix >= 0 && (numChannels != channels || count != objects)) {
            for (var matrix : previous) {
                for (var row : matrix) {
                    Arrays.fill(row, 0);
                }
            }
        }
        reader.skip(3 + 5);
        var seq = reader.read(10);
        for (var obj = 0; obj < count; obj++) {
            present[obj] = reader.readFlag();
            if (!present[obj]) {
                continue;
            }
            bandIndex[obj] = reader.read(3);
            sparse[obj] = reader.readFlag();
            quantIndex[obj] = reader.read(1);
            steep[obj] = reader.readFlag();
            points[obj] = reader.read(1) + 1;
            if (steep[obj]) {
                for (var dp = 0; dp < points[obj]; dp++) {
                    offsets[obj][dp] = reader.read(5) + 1;
                }
            }
        }
        for (var obj = 0; obj < count; obj++) {
            if (present[obj] && !parseObject(reader, obj, numChannels)) {
                return false;
            }
        }
        if (reader.overrun() || reader.bitPosition() > end) {
            return false;
        }
        downmix = config;
        channels = numChannels;
        objects = count;
        sequence = seq;
        for (var obj = 0; obj < count; obj++) {
            if (present[obj]) {
                dequantize(obj);
            }
        }
        fresh = true;
        return true;
    }

    /**
     * Reads and decodes the data points of one object (clauses 6.2.5, 6.6.2 and 6.6.3).
     *
     * @param reader the reader at the object's data points
     * @param obj the object
     * @param numChannels the number of downmix channels
     * @return whether every codeword was valid
     */
    private boolean parseObject(MsbBitReader reader, int obj, int numChannels) {
        var bands = BANDS[bandIndex[obj]];
        var fine = quantIndex[obj] == 1;
        var steps = fine ? 192 : 96;
        for (var dp = 0; dp < points[obj]; dp++) {
            var q = quantized[obj][dp];
            if (sparse[obj]) {
                var tree = numChannels == 5 ? ObjectAudioTables.INDEX_5 : ObjectAudioTables.INDEX_7;
                channelIndex[0] = reader.read(3);
                for (var pb = 1; pb < bands; pb++) {
                    channelIndex[pb] = decode(reader, tree);
                }
                var vectors = fine ? ObjectAudioTables.FINE_SPARSE : ObjectAudioTables.COARSE_SPARSE;
                var offset = fine ? 100 : 50;
                for (var pb = 0; pb < bands; pb++) {
                    var value = decode(reader, vectors);
                    if (value < 0 || channelIndex[pb] < 0) {
                        return false;
                    }
                    var selected = pb == 0 ? channelIndex[0]
                            : (channelIndex[pb - 1] + channelIndex[pb]) % numChannels;
                    for (var ch = 0; ch < numChannels; ch++) {
                        if (ch == selected) {
                            q[ch][pb] = pb == 0 ? (offset + value) % steps : (q[ch][pb - 1] + value) % steps;
                        } else {
                            q[ch][pb] = offset;
                        }
                    }
                }
            } else {
                var tree = fine ? ObjectAudioTables.FINE_GENERIC : ObjectAudioTables.COARSE_GENERIC;
                var offset = fine ? 96 : 48;
                for (var ch = 0; ch < numChannels; ch++) {
                    for (var pb = 0; pb < bands; pb++) {
                        var value = decode(reader, tree);
                        if (value < 0) {
                            return false;
                        }
                        q[ch][pb] = pb == 0 ? (offset + value) % steps : (q[ch][pb - 1] + value) % steps;
                    }
                }
            }
        }
        return !reader.overrun();
    }

    /**
     * Dequantizes the data points of one object (clause 6.6.4).
     *
     * @param obj the object
     */
    private void dequantize(int obj) {
        var bands = BANDS[bandIndex[obj]];
        var half = quantIndex[obj] == 1 ? 96 : 48;
        var step = 820.0f / (4096 * (1 + quantIndex[obj]));
        for (var dp = 0; dp < points[obj]; dp++) {
            for (var ch = 0; ch < channels; ch++) {
                for (var pb = 0; pb < bands; pb++) {
                    dequantized[obj][dp][ch][pb] = (quantized[obj][dp][ch][pb] - half) * step;
                }
            }
        }
    }

    /**
     * Decodes one Huffman codeword (clause 6.6.3).
     *
     * @param reader the reader at the start of the codeword
     * @param tree the code tree, two entries per node
     * @return the value, or {@code -1} for a codeword the tree does not hold
     */
    private static int decode(MsbBitReader reader, int[] tree) {
        var node = 0;
        do {
            var index = 2 * node + reader.read(1);
            if (index >= tree.length) {
                return -1;
            }
            node = tree[index];
        } while (node > 0);
        return -node - 1;
    }

    /**
     * Forgets the matrices, as before the first frame.
     */
    public void reset() {
        for (var matrix : previous) {
            for (var row : matrix) {
                Arrays.fill(row, 0);
            }
        }
        downmix = -1;
        channels = 0;
        objects = 0;
        fresh = false;
    }

    /**
     * Reconstructs the objects of one frame (clauses 6.6.5 and 6.6.6).
     *
     * <p>Without side information parsed for the frame, every object keeps the matrix the frame before reached.
     *
     * @param inputReal the real parts of the downmix channels in JOC channel order (table 53), by channel, time slot
     * major with 64 subbands per slot
     * @param inputImaginary the imaginary parts
     * @param slots the number of time slots of the frame
     * @param outputReal receives the real parts of each object, laid out as the input
     * @param outputImaginary receives the imaginary parts
     */
    public void reconstruct(float[][] inputReal, float[][] inputImaginary, int slots,
                            float[][] outputReal, float[][] outputImaginary) {
        var bands = ComplexQmf.BANDS;
        var half = slots / 2;
        var row = new float[bands];
        for (var obj = 0; obj < objects; obj++) {
            var zr = outputReal[obj];
            var zi = outputImaginary[obj];
            Arrays.fill(zr, 0, slots * bands, 0);
            Arrays.fill(zi, 0, slots * bands, 0);
            var active = fresh && present[obj];
            var map = BAND_MAP[bandIndex[obj]];
            for (var ch = 0; ch < channels; ch++) {
                var prev = previous[obj][ch];
                var xr = inputReal[ch];
                var xi = inputImaginary[ch];
                var first = active ? dequantized[obj][0][ch] : null;
                var last = active ? dequantized[obj][points[obj] - 1][ch] : null;
                for (var ts = 0; ts < slots; ts++) {
                    for (var sb = 0; sb < bands; sb++) {
                        float value;
                        if (!fresh) {
                            value = prev[sb];
                        } else if (!present[obj]) {
                            value = 0;
                        } else if (!steep[obj]) {
                            if (points[obj] == 1) {
                                value = prev[sb] + (ts + 1) * (first[map[sb]] - prev[sb]) / slots;
                            } else if (ts < half) {
                                value = prev[sb] + (ts + 1) * (first[map[sb]] - prev[sb]) / half;
                            } else {
                                value = first[map[sb]]
                                        + (ts - half + 1) * (last[map[sb]] - first[map[sb]]) / (slots - half);
                            }
                        } else if (ts < offsets[obj][0]) {
                            value = prev[sb];
                        } else if (points[obj] == 1 || ts < offsets[obj][1]) {
                            value = first[map[sb]];
                        } else {
                            value = last[map[sb]];
                        }
                        row[sb] = value;
                    }
                    var base = ts * bands;
                    for (var sb = 0; sb < bands; sb++) {
                        zr[base + sb] += xr[base + sb] * row[sb];
                        zi[base + sb] += xi[base + sb] * row[sb];
                    }
                }
                if (fresh) {
                    for (var sb = 0; sb < bands; sb++) {
                        prev[sb] = present[obj] ? last[map[sb]] : 0;
                    }
                }
            }
        }
        fresh = false;
    }
}
