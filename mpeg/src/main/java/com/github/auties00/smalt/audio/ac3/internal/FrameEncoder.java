package com.github.auties00.smalt.audio.ac3.internal;

import com.github.auties00.smalt.internal.bits.MsbBitWriter;
import com.github.auties00.smalt.internal.codec.Ac3Configs;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * Encodes AC-3 sync frames of six blocks, or E-AC-3 independent or dependent substream frames of
 * one, two, three or six blocks, following the encoder of ATSC A/52 section 8 and the syntax of
 * Annex E (ETSI TS 102 366 Annex E).
 *
 * <p>Each block of each full-bandwidth channel is transformed with one 512-sample transform, or
 * with two 256-sample transforms when the transient detector of A/52 section 8.2.2 fires; from
 * 64 kbit/s per full-bandwidth channel the detector requires twice the peak ratios of section
 * 8.2.2. Above the coupling begin frequency, the channels of a block that use long transforms share one
 * coupling channel (A/52 sections 7.4 and 8.2.5): their average, with the right channel of a 2/0
 * program sign-flipped in the bands where the two channels are out of phase (phase flags), and one
 * coupling coordinate per channel and coupling band that restores each channel's band energy. A
 * channel whose high band the coupling channel would rebuild with an error above half its energy
 * over the frame, or with an error above the quantization error of its previous frame, stays
 * uncoupled. Coordinates are sent when the coupling strategy changes and
 * whenever a band's energy ratio drifts from the one in effect by more than a factor of four. In
 * 2/0 mode each rematrixing band codes the sum and difference when that lowers the smaller channel
 * energy.
 *
 * <p>The exponent strategy of every exponent set (each full-bandwidth channel, the coupling
 * channel and the LFE) is chosen by dynamic programming over the blocks of the frame: every run of
 * blocks that may share exponents is costed with each of D15, D25 and D45 as the exponent bits plus
 * the mantissa bits the shared exponents cost at the SNR offset of the previous frame, and the
 * cheapest partition wins; six-block E-AC-3 frames use the frame-based strategy syntax when the
 * strategies it can express cost less. The bit allocation runs the parametric model of the
 * decoder, and one coarse and fine SNR offset for the whole frame is searched so that the
 * mantissas use as many bits as the frame holds. A frame whose side information would not fit is
 * analyzed again with long transforms only. Instances are not thread-safe.
 *
 * <p>One-block E-AC-3 frames, the frames of a low-latency stream, take a faster search, and so do
 * the frames of an encoder created with it (the real-time AC-3 preset): every eighth one-block
 * frame, or every fourth frame of more blocks, is coded under each dB per bit code and the code of
 * the smaller quantization error is kept for the frames up to the next such frame, which are coded
 * under that code alone, and the strategy search stops at the first strategy that costs no less
 * than the finer one before it.
 *
 * <p>The two short transforms of a switched block leak energy into every coefficient, including
 * those above the coded bandwidth, and dropping those breaks the time-domain alias cancellation
 * with the neighboring blocks; the resulting error lies above the bandwidth, so it is inaudible,
 * but it bounds a full-band SNR measurement of a transient block to about 60 dB.
 *
 * <p>E-AC-3 frames may use the tools {@link EncoderTools} selects. With spectral extension
 * ({@link SpxAnalysis}) every full-bandwidth channel codes its coefficients up to the extension
 * region, coupling (when used) ends where the region begins, and the coordinates of each channel are
 * computed after the final bit allocation from the coefficients the decoder reconstructs below the
 * region. With the adaptive hybrid transform, an exponent set of a six-block frame whose exponents
 * are sent once and whose channel uses long transforms throughout is coded through
 * {@link AhtEncoder} when the error it adds, weighed against the bits it saves at the exchange rate
 * of about 6 dB per bit spread over every coded mantissa of the frame, lowers the frame's
 * quantization error at the SNR offset of the previous frame; such a channel is coded without
 * dither, because decoders dither its zero-bit mantissas in the transform domain, six times the
 * power of AC-3 dither. With transient pre-noise processing, {@link PreNoiseAnalysis} chooses the
 * data from the time-domain quantization error of the frame at its final bit allocation, and the
 * SNR offset is lowered until the data fits. A dependent substream frame carries its custom channel
 * map and leaves out the converter fields of independent substreams.
 *
 * <p>The input of {@link #encode(float[][], int)} is in coded channel order: the full-bandwidth
 * channels in the order of A/52 table 5.8, then the LFE.
 *
 * @implNote This implementation sets the coupling thresholds, the leak initialization codes, the dB
 * per bit codes searched and how often, and the relaxed transient ratios by measuring round-trip SNR
 * on music, film sound and synthetic signals. In E-AC-3 a frame that cannot couple in block 0 does
 * not couple at all, and coupled channels use D15 or D25 exponents, because widely deployed decoders
 * reject the other cases Annex E allows.
 */
public final class FrameEncoder {
    /**
     * The slow decay code of the bit allocation.
     */
    private static final int SLOW_DECAY_CODE = 2;

    /**
     * The fast decay code of the bit allocation.
     */
    private static final int FAST_DECAY_CODE = 1;

    /**
     * The slow gain code of the bit allocation.
     */
    private static final int SLOW_GAIN_CODE = 1;

    /**
     * The dB per bit codes the encoder chooses from, frame by frame: 3, which spends fewer bits on
     * the quiet bands of dense spectra, and 2, the default of A/52 section 8.2.12, which serves
     * sparse, tonal spectra better.
     */
    private static final int[] DB_PER_BIT_CODES = {3, 2};

    /**
     * The number of one-block frames of the fast search between two frames that cost every dB per
     * bit code and choose the code of the frames that follow.
     */
    private static final int PROBE_INTERVAL = 8;

    /**
     * The number of frames of more than one block of the fast search between two frames that cost
     * every dB per bit code and choose the code of the frames that follow.
     */
    private static final int LONG_FRAME_PROBE_INTERVAL = 4;

    /**
     * The floor code of the bit allocation.
     */
    private static final int FLOOR_CODE = 4;

    /**
     * The fast gain code of every exponent set.
     */
    private static final int FAST_GAIN_CODE = 4;

    /**
     * The coupling fast leak initialization code {@code cplfleak}.
     */
    private static final int FAST_LEAK_CODE = 3;

    /**
     * The coupling slow leak initialization code {@code cplsleak}.
     */
    private static final int SLOW_LEAK_CODE = 3;


    /**
     * The bit allocation parameter codes E-AC-3 implies when {@code bamode} is 0: {@code sdcycod},
     * {@code fdcycod}, {@code sgaincod}, {@code dbpbcod}, {@code floorcod} (A/52 Annex E table E1.4).
     */
    private static final int[] ENHANCED_DEFAULT_CODES = {2, 1, 1, 2, 7};

    /**
     * The silence threshold of the transient detector, 100 / 32768 (A/52 section 8.2.2).
     */
    private static final float SILENCE = 100.0f / 32768;

    /**
     * The peak ratio thresholds of the three levels of the transient detector.
     */
    private static final float[] THRESHOLDS = {0.1f, 0.075f, 0.05f};

    /**
     * The bit rate per full-bandwidth channel from which the transient detector requires twice
     * the peak ratios of A/52 section 8.2.2 before it switches a block to short transforms.
     */
    private static final int RELAXED_TRANSIENTS = 64_000;

    /**
     * The largest coefficient magnitude, which keeps every normalized mantissa below one.
     */
    private static final float MAX_COEFFICIENT = 0.99999f;

    /**
     * The largest change of a coupling band's energy ratio, as a factor of power, tolerated before
     * new coupling coordinates are sent: 4, about 6 dB.
     */
    private static final float COORDINATE_DRIFT = 4.0f;

    /**
     * The largest coupling error a coupled channel may have, as a fraction of its energy in the
     * coupling region over the frame.
     */
    private static final double MEMBER_QUALITY = 0.5;

    /**
     * The largest coupling error a coupled channel may have, as a multiple of the quantization
     * error energy of the channel in the previous frame.
     */
    private static final double NOISE_RATIO = 1;

    /**
     * The error the quantization of the coupling coordinates adds, as a fraction of a coupled
     * channel's energy in the coupling region: 2^-12, about -36 dB, the power of the rounding of
     * a coordinate with a 4-bit mantissa and an implied leading one.
     */
    private static final double COORDINATE_ERROR = 0x1p-12;

    /**
     * The SNR offset the exponent strategies of the first frame are costed at.
     */
    private static final int INITIAL_OFFSET = 15 << 4;

    /**
     * The mantissa bits, in sixths of a bit, of each address into {@link Ac3Tables#BAP}: grouped
     * quantizers count their share of a group, 5/3, 7/3 and 7/2 bits for pointers 1, 2 and 4.
     */
    private static final long[] MANTISSA_COST = mantissaCost();

    /**
     * {@link #MANTISSA_COST} padded for {@link ExponentRuns#tallyPair}.
     */
    private static final long[] MANTISSA_PADDED = ExponentRuns.padCost(MANTISSA_COST);

    /**
     * The tally of each address into {@link Ac3Tables#BAP}, four 16-bit fields that
     * {@link ExponentRuns#tally(int[], int, int, long[])} sums over the mantissas of a block: the
     * bits of the mantissas that are not grouped (pointers 3 and 5 and above) in bits 0 to 15, and
     * the number of mantissas of pointers 1, 2 and 4, whose bits depend on how many share a group,
     * in bits 16, 32 and 48.
     *
     * @implNote This implementation sums the tally instead of counting each pointer, which leaves
     * a plain reduction in the loop instead of a read-modify-write of a counter per mantissa. No
     * field overflows: a block holds at most 1792 mantissas of at most 16 bits.
     */
    private static final long[] MANTISSA_TALLY = mantissaTally();

    /**
     * {@link #MANTISSA_TALLY} padded for {@link ExponentRuns#tally}.
     */
    private static final long[] TALLY_PADDED = ExponentRuns.padCost(MANTISSA_TALLY);

    /**
     * The levels of the symmetric quantizers of bit allocation pointers 1 to 5 (A/52 table 7.18).
     */
    private static final int[] LEVELS = {0, 3, 5, 7, 11, 15};

    /**
     * The value the decoder reconstructs for each code of the symmetric quantizers of bit
     * allocation pointers 1 to 5: {@code RECONSTRUCTION[pointer][code]}.
     */
    private static final float[][] RECONSTRUCTION = reconstruction();

    /**
     * The window of the transform in reverse order, which weighs the new samples of a block.
     */
    private static final float[] WINDOW_REVERSED = reversedWindow();

    /**
     * The reciprocal of the quantizer limit {@code 2^(bits - 1)} of each bit allocation pointer
     * from 6 to 15, exactly.
     */
    private static final float[] RECIPROCAL_LIMIT = reciprocalLimits();

    /**
     * Whether the frames use the E-AC-3 syntax.
     */
    private final boolean enhanced;

    /**
     * The number of blocks per frame.
     */
    private final int blocks;

    /**
     * The audio coding mode.
     */
    private final int acmod;

    /**
     * Whether the LFE channel is coded.
     */
    private final boolean lfe;

    /**
     * The number of full-bandwidth channels.
     */
    private final int channels;

    /**
     * The number of coded channels, LFE included.
     */
    private final int coded;

    /**
     * The slot of the coupling channel in the per-slot arrays.
     */
    private final int cpl;

    /**
     * The sample rate code {@code fscod}: 3 for the reduced rates of E-AC-3.
     */
    private final int fscod;

    /**
     * The reduced sample rate code {@code fscod2}, used when {@link #fscod} is 3.
     */
    private final int fscod2;

    /**
     * The index of the bit rate in {@link Ac3Configs#BITRATES}, for AC-3.
     */
    private final int bitrateIndex;

    /**
     * The dialogue normalization code, from 1 to 31.
     */
    private final int dialnorm;

    /**
     * Whether short transforms are used on transients.
     */
    private final boolean blockSwitching;

    /**
     * The factor by which a segment peak must exceed the peak ratio thresholds of the transient
     * detector over the previous peak: 1, or 2 from {@link #RELAXED_TRANSIENTS}.
     */
    private final float transientRatio;

    /**
     * The bandwidth code of the uncoupled full-bandwidth channels.
     */
    private final int bandwidthCode;

    /**
     * The end mantissa of the uncoupled full-bandwidth channels: the first coefficient of the
     * extension region with spectral extension, the end of the coded bandwidth without.
     */
    private final int channelEnd;

    /**
     * The spectral extension analysis, or {@code null} without spectral extension.
     */
    private final SpxAnalysis spx;

    /**
     * The transient pre-noise processing analysis, or {@code null} without transient pre-noise
     * processing data.
     */
    private final PreNoiseAnalysis preNoise;

    /**
     * The most coupling bands: the 22 sub-bands of enhanced coupling.
     */
    private static final int MAX_BANDS = 22;

    /**
     * Whether coupling is coded as enhanced coupling (ETSI TS 102 366 clause E.2.5).
     */
    private final boolean ecpl;

    /**
     * The enhanced coupling begin code {@code ecplbegf}.
     */
    private final int ecplBeginCode;

    /**
     * The enhanced coupling end code {@code ecplendf}, written without spectral extension.
     */
    private final int ecplEndCode;

    /**
     * The value of {@link #dynamicRange} and {@link #compression} when the frame carries no word.
     */
    public static final int NO_WORD = Integer.MIN_VALUE;

    /**
     * The metadata codes the frames carry.
     */
    private final StreamMetadata metadata;

    /**
     * The dynamic range word {@code dynrng} of each block of the next frame, or {@link #NO_WORD}.
     */
    private final int[] dynamicRange;

    /**
     * The heavy compression word {@code compr} of the next frame, or {@code -1} without one.
     */
    private int compression = -1;

    /**
     * The bits a frame reserves per full-bandwidth channel for the transient pre-noise processing
     * data spliced in later: {@code chintransproc}, {@code transprocloc} and {@code transproclen}.
     */
    private static final int PRE_NOISE_BITS = 1 + 10 + 8;

    /**
     * The frames coded but not yet returned, waiting for the transient pre-noise processing data
     * the frames after them decide, oldest first; empty without transient pre-noise processing.
     */
    private final ArrayDeque<HeldFrame> heldFrames = new ArrayDeque<>();

    /**
     * The bit position of {@code transproce} in the frame written last.
     */
    private int preNoiseFlagBit;

    /**
     * The bit position, in the frame written last, where the per-channel transient pre-noise
     * processing data goes: after the frame SNR offsets.
     */
    private int preNoiseDataBit;

    /**
     * The coefficients of the left (or only) and right channel of a block as the decoder
     * reconstructs them, scratch of {@link #measurePreNoise()}.
     */
    private final float[][] preNoiseDecoded;

    /**
     * The original coefficients of the left (or only) and right channel of a block, scratch of
     * {@link #measurePreNoise()}.
     */
    private final float[][] preNoiseOriginal;

    /**
     * The custom channel map of the dependent substream the frames belong to, or {@code -1} for an
     * independent substream.
     */
    private final int channelMap;

    /**
     * The substream identification {@code substreamid} of the frames.
     */
    private final int substreamId;

    /**
     * The coefficients of a channel below the extension region as the decoder reconstructs them,
     * without dither, scratch of {@link #codeSpectralExtension()}.
     */
    private final float[][] reconstructed;

    /**
     * The expected power of the dither the decoder adds to each coefficient of
     * {@link #reconstructed}, scratch.
     */
    private final float[][] ditherPower;

    /**
     * The expected power of the dither of a coefficient with a zero-bit mantissa, relative to the
     * square of its exponent's scale: the decoder draws uniform noise in {@code [-0.707, 0.707)}.
     */
    private static final float DITHER_POWER = 0.707f * 0.707f / 3;

    /**
     * Whether coupling is used.
     */
    private final boolean coupling;

    /**
     * The coupling begin frequency code {@code cplbegf}: the first coupling sub-band.
     */
    private final int couplingBegin;

    /**
     * The coupling end frequency code {@code cplendf}: the last coupling sub-band minus 2.
     */
    private final int couplingEndCode;

    /**
     * The number of coupling sub-bands.
     */
    private final int couplingSubbands;

    /**
     * The first coupling channel mantissa.
     */
    private final int couplingStart;

    /**
     * One past the last coupling channel mantissa.
     */
    private final int couplingEnd;

    /**
     * The coupling band structure by absolute sub-band: whether the sub-band joins the band below.
     */
    private final boolean[] couplingStructure = new boolean[18];

    /**
     * Whether {@link #couplingStructure} equals the E-AC-3 default over the coupled sub-bands.
     */
    private final boolean defaultStructure;

    /**
     * The number of coupling bands.
     */
    private final int couplingBands;

    /**
     * The first mantissa of each coupling band, and one past the last band at index
     * {@link #couplingBands}.
     */
    private final int[] couplingBandStart = new int[MAX_BANDS + 1];

    /**
     * The exact number of 16-bit words a frame averages.
     */
    private final double exactWords;

    /**
     * The accumulated fraction of a word owed by the frame size alternation.
     */
    private double paddingDebt;

    /**
     * The number of blocks encoded before the current frame, which places the E-AC-3 converter
     * synchronization points every six blocks.
     */
    private long blockCount;

    /**
     * The combined SNR offset of the previous frame, at which the exponent strategies are costed.
     */
    private int referenceOffset = INITIAL_OFFSET;

    /**
     * The quantized mantissas of the sets of the frame at the offset of each candidate dB per bit
     * code: {@code quantizedCodes[code][block][slot][mantissa]}, the code of a symmetric quantizer
     * or the two's complement value of a plain one.
     */
    private final short[][][][] quantizedCodes;

    /**
     * The combined SNR offset the quantized mantissas of each candidate dB per bit code are for,
     * or {@code -1}.
     */
    private final int[] quantizedOffset = new int[DB_PER_BIT_CODES.length];

    /**
     * The index of the dB per bit code whose {@link #quantizedCodes} the mantissa writer and the
     * spectral extension analysis use, or {@code -1} when they quantize the coefficients themselves.
     */
    private int reuseCode = -1;

    /**
     * The index of the dB per bit code whose exponent strategies the exponents of the frame being
     * coded were coded with, or {@code -1} when the search of the frame ran after the last coding.
     */
    private int appliedCode = -1;

    /**
     * The cheapest cover of each exponent set under each candidate dB per bit code, the first block
     * and the strategy of its runs packed in six bits each: {@code chainKeys[code][slot]}.
     */
    private final long[][] chainKeys;

    /**
     * The transforms.
     */
    private final Transform transform;

    /**
     * The bit allocation routine.
     */
    private final BitAllocation allocation = new BitAllocation();

    /**
     * The bit allocation parameters.
     */
    private final BitAllocation.Parameters parameters = new BitAllocation.Parameters();

    /**
     * Whether the frames are analyzed with the faster search: one dB per bit code per frame,
     * re-chosen every {@link #probeInterval} frames.
     */
    private final boolean fastSearch;

    /**
     * The number of frames between two frames of the fast search that cost every dB per bit code:
     * {@link #PROBE_INTERVAL} for one-block frames, {@link #LONG_FRAME_PROBE_INTERVAL} otherwise.
     */
    private final int probeInterval;

    /**
     * The index in {@link #DB_PER_BIT_CODES} of the first code the frame being coded is costed
     * under.
     */
    private int codeFrom;

    /**
     * One past the index in {@link #DB_PER_BIT_CODES} of the last code the frame being coded is
     * costed under.
     */
    private int codeTo = DB_PER_BIT_CODES.length;

    /**
     * The index in {@link #DB_PER_BIT_CODES} of the code the last probing frame of the fast search
     * chose.
     */
    private int preferredCode;

    /**
     * The dB per bit code of the frame being coded.
     */
    private int dbPerBitCode = DB_PER_BIT_CODES[0];


    /**
     * The masking floor of {@link #parameters}.
     */
    private final int floor;

    /**
     * The fast gain of every exponent set.
     */
    private final int fastGain;

    /**
     * The initial fast leak of the coupling channel's bit allocation.
     */
    private final int fastLeak;

    /**
     * The initial slow leak of the coupling channel's bit allocation.
     */
    private final int slowLeak;

    /**
     * The last 256 input samples of every coded channel, the first half of the next window.
     */
    private final float[][] history;

    /**
     * The high-pass filter state of every full-bandwidth channel: x1, x2, y1, y2.
     */
    private final float[][] filterState;

    /**
     * The last segment peak of each level of every channel's transient detector.
     */
    private final float[][] lastPeaks;

    /**
     * Whether the block before the current one was short, by channel.
     */
    private final boolean[] previousShort;

    /**
     * The coefficients of each block and slot; the coupling slot holds the coupling channel.
     */
    private final float[][][] coefficients;

    /**
     * The overlap history saved before the analysis of the frame.
     */
    private final float[][] savedHistory;

    /**
     * The transient detector filter state saved before the analysis of the frame.
     */
    private final float[][] savedFilterState;

    /**
     * The transient detector peaks saved before the analysis of the frame.
     */
    private final float[][] savedPeaks;

    /**
     * The transform length of the last block saved before the analysis of the frame.
     */
    private final boolean[] savedPreviousShort;

    /**
     * Whether each block of each coded channel uses short transforms.
     */
    private final boolean[][] shortBlocks;

    /**
     * Whether each block of each coded channel flags dither.
     */
    private final boolean[][] ditherFlags;

    /**
     * Whether coupling is in use in each block.
     */
    private final boolean[] couplingInUse = new boolean[6];

    /**
     * Whether each block carries a new coupling strategy ({@code cplstre}).
     */
    private final boolean[] couplingStrategy = new boolean[6];

    /**
     * Whether each full-bandwidth channel is coupled in each block.
     */
    private final boolean[][] coupled;

    /**
     * Whether new coupling coordinates of each channel are sent in each block ({@code cplcoe}).
     */
    private final boolean[][] coordinatesSent;

    /**
     * The master coupling coordinate of each block and channel.
     */
    private final int[][] coordinateMaster;

    /**
     * The coupling coordinate exponent of each block, channel and band.
     */
    private final int[][][] coordinateExponents;

    /**
     * The coupling coordinate mantissa of each block, channel and band.
     */
    private final int[][][] coordinateMantissas;

    /**
     * The phase flags in effect in each block, by band.
     */
    private final boolean[][] phaseFlags = new boolean[6][MAX_BANDS];

    /**
     * The phase flags in effect, carried from block to block.
     */
    private final boolean[] currentPhase = new boolean[MAX_BANDS];

    /**
     * The phase flags the current block's correlations call for, scratch.
     */
    private final boolean[] candidatePhase = new boolean[MAX_BANDS];

    /**
     * The coordinates in effect of each channel and band, as the decoder holds them.
     */
    private final float[][] currentCoordinates;

    /**
     * The coordinates in effect in each block, by channel and band.
     */
    private final float[][][] blockCoordinates;

    /**
     * Whether each full-bandwidth channel may be coupled in the frame.
     */
    private final boolean[] eligible;

    /**
     * The coupling region energy of each channel over the frame, scratch of
     * {@link #selectMembers()}.
     */
    private final double[] memberEnergy;

    /**
     * The energy of the coupling error of each channel over the frame, scratch of
     * {@link #selectMembers()}.
     */
    private final double[] memberError;

    /**
     * The quantization error energy of each slot at the SNR offset being evaluated, scratch of
     * {@link #quantizationNoise(int, int, double)}.
     */
    private final double[] slotNoise;

    /**
     * The quantization error energy of each full-bandwidth channel in the previous frame, which
     * bounds the coupling error a channel may take on.
     */
    private final double[] previousNoise;

    /**
     * The band energies of each channel and of the coupling channel, scratch.
     */
    private final double[][] bandEnergy;

    /**
     * The quantized candidate coordinates of each channel and band, scratch.
     */
    private final float[][] candidates;

    /**
     * The end mantissa of each block and slot.
     */
    private final int[][] endMantissa;

    /**
     * The raw exponents of each block and slot.
     */
    private final int[][][] rawExponents;

    /**
     * The exponents the decoder reconstructs, by block and slot.
     */
    private final int[][][] exponents;

    /**
     * The exponent strategy of each block and slot: 0 reuse, 1 D15, 2 D25, 3 D45.
     */
    private final int[][] strategies;

    /**
     * The differential exponent groups to code, by block and slot: the absolute exponent first,
     * then the grouped 7-bit codes.
     */
    private final int[][][] exponentCodes;

    /**
     * The number of entries of {@link #exponentCodes}, by block and slot.
     */
    private final int[][] exponentCodeCount;

    /**
     * The masking curve of each block and slot.
     */
    private final int[][][] masks;

    /**
     * The bit allocation pointers of each block and slot.
     */
    private final int[][][] pointers;

    /**
     * The exponents of each block and slot as runs, which {@link #mantissaBits(int)} tallies.
     */
    private final ExponentRuns[][] runs;

    /**
     * The block whose masking curve, exponent runs and pointers each exponent set of each block
     * shares, filled by {@link #computeMasks()}: the block itself when it carries new exponents,
     * otherwise the origin of the block before it, whose exponents it reuses.
     */
    private final int[][] maskOrigin;

    /**
     * The tally of the exponent set of each slot in the block {@link #mantissaBits(int)} visited
     * last, which the blocks that reuse its exponents add again.
     */
    private final long[] slotTally;

    /**
     * The rematrixing flags of each block.
     */
    private final boolean[][] rematrix = new boolean[6][4];

    /**
     * The number of rematrixing bands of each block.
     */
    private final int[] rematrixBands = new int[6];

    /**
     * Whether the frame uses the frame-based exponent strategies of E-AC-3 ({@code expstre} 0).
     */
    private boolean frameStrategies;

    /**
     * The frame exponent strategy code of each full-bandwidth channel and, at slot
     * {@link #cpl}, of the coupling channel, by candidate dB per bit code.
     */
    private final int[][] frameStrategyCodes;

    /**
     * The frame exponent strategy codes of the strategies applied last, written when
     * {@link #frameStrategies} holds.
     */
    private final int[] appliedFrameStrategyCodes;

    /**
     * The pending mantissa codes of a block, in bit stream order.
     */
    private final int[] tokenValues;

    /**
     * The bit width of each pending mantissa code.
     */
    private final int[] tokenBits;

    /**
     * Whether the exponent sets of six-block frames may use the adaptive hybrid transform.
     */
    private final boolean hybrid;

    /**
     * Whether each slot uses the adaptive hybrid transform in the frame being coded.
     */
    private final boolean[] hybridSlots;

    /**
     * Whether any slot uses the adaptive hybrid transform in the frame being coded ({@code ahte}).
     */
    private boolean hybridFrame;

    /**
     * The quantizers of the adaptive hybrid transform, or {@code null} without it.
     */
    private final AhtEncoder ahtEncoder;

    /**
     * The transform-domain mantissas of each slot, six per bin, normalized by the bin's exponent.
     */
    private final float[][] hybridValues;

    /**
     * The gain-adaptive quantization mode {@code gaqmod} of each slot.
     */
    private final int[] gaqMode;

    /**
     * The gain index of each slot and bin: 0 for gain 1, 1 for gain 2, 2 for gain 4.
     */
    private final int[][] gaqGain;

    /**
     * The dither flag of each full-bandwidth channel in the first block as the analysis set it,
     * before {@link #chooseHybrid()} clears it for the channels coded with the adaptive hybrid
     * transform.
     */
    private final boolean[] firstDither = new boolean[5];

    /**
     * The quantization error energy of each slot coded without the adaptive hybrid transform at
     * the reference SNR offset, scratch of {@link #chooseHybrid()}.
     */
    private final double[] hybridPlainNoise = new double[8];

    /**
     * The high-efficiency bit allocation pointers of a slot at an SNR offset being costed,
     * scratch.
     */
    private final int[] hybridPointers = new int[256];

    /**
     * The six mantissas of one bin, scratch.
     */
    private final float[] hybridIn = new float[6];

    /**
     * The six reconstructed mantissas of one bin, scratch.
     */
    private final float[] hybridOut = new float[6];

    /**
     * The six transform-domain values of one bin, scratch.
     */
    private final float[] hybridBin = new float[6];

    /**
     * The codewords of one gain-adaptive mantissa, scratch.
     */
    private final int[] gaqCodes = new int[2];

    /**
     * The widths of the codewords of one gain-adaptive mantissa, scratch.
     */
    private final int[] gaqWidths = new int[2];

    /**
     * The windowed samples of one block.
     */
    private final float[] windowed = new float[512];

    /**
     * The high-pass filtered samples of one block of up to three channels filtered together.
     */
    private final float[][] filteredGroup = new float[3][256];

    /**
     * The filter state of the padding lanes of a group of fewer than three channels.
     */
    private final float[] paddingState = new float[4];

    /**
     * Whether the transient detector found a transient, by block and channel.
     */
    private final boolean[][] transients;

    /**
     * The segment peaks of a block of filtered samples for the transient detector, laid out as a binary
     * tree: index 1 holds the peak of the whole block, 2 and 3 those of its halves, 4 to 7 those
     * of its quarters.
     */
    private final float[] segmentPeaks = new float[8];

    /**
     * The writer the frames are assembled in, reused from frame to frame.
     */
    private final MsbBitWriter frameWriter = new MsbBitWriter(4096);

    /**
     * The shared exponents of the run being coded, the absolute exponent first.
     */
    private final int[] groupShared = new int[257];

    /**
     * Receives the limit of {@link #limitDifferences(int[], int, int)} coming from the lower indices.
     */
    private final int[] limitUp = new int[257];

    /**
     * Receives the limit of {@link #limitDifferences(int[], int, int)} coming from the higher indices.
     */
    private final int[] limitDown = new int[257];

    /**
     * The smallest raw exponent of each bin over the run being coded.
     */
    private final int[] groupMinimum = new int[256];

    /**
     * The smallest raw exponent of each mantissa over the run the exponent strategy search is
     * costing, grown block by block.
     */
    private final int[] runMinimum = new int[256];

    /**
     * The exponents of a candidate run, as the decoder would reconstruct them.
     */
    private final int[] candidateExponents = new int[256];

    /**
     * The mantissa cost of a candidate run under the first and the last candidate dB per bit code.
     */
    private final long[] pairSums = new long[2];

    /**
     * The masking curve of a candidate run under each candidate dB per bit code.
     */
    private final int[][] candidateMasks = new int[DB_PER_BIT_CODES.length][51];

    /**
     * The bit allocation parameters of each candidate dB per bit code.
     */
    private final BitAllocation.Parameters[] candidateParameters = new BitAllocation.Parameters[DB_PER_BIT_CODES.length];

    /**
     * The cost of each run of blocks and strategy, scratch of the exponent strategy search:
     * {@code runCost[code][first][last][strategy]}, in sixths of a bit.
     */
    private final long[][][][] runCost = new long[DB_PER_BIT_CODES.length][6][7][4];

    /**
     * The cheapest cost of coding the blocks before each block under each candidate dB per bit
     * code, scratch of the exponent strategy search.
     */
    private final long[][] bestCost = new long[DB_PER_BIT_CODES.length][7];

    /**
     * The first block of the last run of the cheapest coding of the blocks before each block, by
     * candidate dB per bit code and slot, or {@code -1} when the set is absent from the block
     * before.
     */
    private final int[][][] bestFirst;

    /**
     * The strategy of the last run of the cheapest coding of the blocks before each block, by
     * candidate dB per bit code and slot.
     */
    private final int[][][] bestStrategy;

    /**
     * The number of strategies costed for each run of blocks of the exponent set being searched,
     * {@code 0} for a run not costed yet: {@code costedStrategies[first][last]}.
     */
    private final int[][] costedStrategies = new int[6][7];

    /**
     * The mantissa cost of the first half of each screened split of a run, by split block.
     */
    private final long[][] splitFirstCost = new long[2][7];

    /**
     * The mantissa cost of the second half of each screened split of a run, by split block.
     */
    private final long[][] splitLastCost = new long[2][7];

    /**
     * The runs of the cheapest cover under each candidate dB per bit code, one bit per run.
     */
    private final long[] chainRuns = new long[DB_PER_BIT_CODES.length];

    /**
     * The smallest raw exponents of a half of a screened split.
     */
    private final int[] splitMinimum = new int[256];

    /**
     * The mantissa cost a coarser strategy adds to a block of the run being screened, per strategy,
     * in sixths of a bit.
     */
    private final double[] splitPenalty = new double[4];

    /**
     * The exponent bits of the run being screened under each strategy.
     */
    private final int[] splitBits = new int[4];

    /**
     * The cost of the frame's exponents under each candidate dB per bit code with the per-block
     * strategy syntax (row 0) and with the frame-based one (row 1), scratch of the search.
     */
    private final long[][] strategySyntaxCost = new long[2][DB_PER_BIT_CODES.length];

    /**
     * Whether the frame-based strategy syntax codes the frame under each candidate dB per bit code.
     */
    private final boolean[] useFrameStrategies = new boolean[DB_PER_BIT_CODES.length];

    /**
     * The open grouped mantissa words of the block being written: the code index and fill of the
     * 3-, 5- and 11-level groups.
     */
    private final int[] grouping = new int[6];

    /**
     * The syntax state of the frame being written.
     */
    private final SyntaxState syntax;

    /**
     * The sink that counts the side information.
     */
    private final BitSink counter = new BitSink(null);

    /**
     * The sink that writes the frame.
     */
    private final BitSink sink = new BitSink(frameWriter);

    /**
     * The biquad coefficients of the 8 kHz high-pass filter: b0, b1, b2, a1, a2.
     */
    private final float[] highPass;

    /**
     * Creates a frame encoder.
     *
     * <p>With spectral extension, the full-bandwidth channels code their coefficients up to the
     * extension region and coupling, when used, ends where the extension region begins; coupling is
     * dropped when the extension region begins at or below the coupling begin frequency. Coupling is
     * used only when the bit rate per channel is low enough to profit and the mode has two or more
     * full-bandwidth channels.
     *
     * @param acmod the audio coding mode, from 1 to 7
     * @param lfe whether an LFE channel is coded
     * @param sampleRate the sampling rate: 32000, 44100 or 48000, or for E-AC-3 also 16000,
     * 22050 or 24000 with six blocks per frame
     * @param bitrate the bit rate of this substream in bits per second: one of A/52 table
     * 5.18 for AC-3, any rate whose frames fit 2048 words for E-AC-3
     * @param dialogueLevel the dialogue level in dBFS, from -31 to -1
     * @param blockSwitching whether short transforms are used on transients
     * @param coupling whether channel coupling may be used
     * @param enhanced whether to write E-AC-3 frames
     * @param blocks the blocks per frame: 6 for AC-3; 1, 2, 3 or 6 for E-AC-3
     * @param tools the E-AC-3 tools; ignored for AC-3
     * @param fastSearch whether frames of more than one block take the faster search too;
     * one-block E-AC-3 frames always take it
     * @param kernel the DSP kernels
     */
    public FrameEncoder(int acmod, boolean lfe, int sampleRate, int bitrate, int dialogueLevel, boolean blockSwitching,
                        boolean coupling, boolean enhanced, int blocks, EncoderTools tools, boolean fastSearch,
                        Ac3Kernel kernel) {
        this(acmod, lfe, sampleRate, bitrate, dialogueLevel, blockSwitching, coupling, enhanced, blocks, tools,
                fastSearch, StreamMetadata.DEFAULTS, kernel);
    }

    /**
     * Creates a frame encoder writing metadata.
     *
     * @param acmod the audio coding mode, from 1 to 7
     * @param lfe whether an LFE channel is coded
     * @param sampleRate the sampling rate: 32000, 44100 or 48000, or for E-AC-3 also 16000,
     * 22050 or 24000 with six blocks per frame
     * @param bitrate the bit rate of this substream in bits per second: one of A/52 table
     * 5.18 for AC-3, any rate whose frames fit 2048 words for E-AC-3
     * @param dialogueLevel the dialogue level in dBFS, from -31 to -1
     * @param blockSwitching whether short transforms are used on transients
     * @param coupling whether channel coupling may be used
     * @param enhanced whether to write E-AC-3 frames
     * @param blocks the blocks per frame: 6 for AC-3; 1, 2, 3 or 6 for E-AC-3
     * @param tools the E-AC-3 tools; ignored for AC-3
     * @param fastSearch whether frames of more than one block take the faster search too;
     * one-block E-AC-3 frames always take it
     * @param metadata the metadata codes the frames carry
     * @param kernel the DSP kernels
     */
    public FrameEncoder(int acmod, boolean lfe, int sampleRate, int bitrate, int dialogueLevel, boolean blockSwitching,
                        boolean coupling, boolean enhanced, int blocks, EncoderTools tools, boolean fastSearch,
                        StreamMetadata metadata, Ac3Kernel kernel) {
        this.metadata = metadata;
        this.dynamicRange = new int[blocks];
        Arrays.fill(dynamicRange, NO_WORD);
        this.enhanced = enhanced;
        this.blocks = blocks;
        this.acmod = acmod;
        this.lfe = lfe;
        this.channels = Ac3Tables.CHANNELS[acmod];
        this.coded = channels + (lfe ? 1 : 0);
        this.cpl = coded;
        var reduced = sampleRate == 24000 || sampleRate == 22050 || sampleRate == 16000;
        this.fscod = reduced ? 3 : sampleRate == 48000 ? 0 : sampleRate == 44100 ? 1 : 2;
        this.fscod2 = reduced ? (sampleRate == 24000 ? 0 : sampleRate == 22050 ? 1 : 2) : 0;
        if (enhanced) {
            this.bitrateIndex = -1;
        } else {
            var index = 0;
            while (Ac3Configs.BITRATES[index] * 1000 != bitrate) {
                index++;
            }
            this.bitrateIndex = index;
        }
        this.dialnorm = -dialogueLevel;
        this.blockSwitching = blockSwitching;
        this.fastSearch = fastSearch || enhanced && blocks == 1;
        this.probeInterval = blocks == 1 ? PROBE_INTERVAL : LONG_FRAME_PROBE_INTERVAL;
        this.exactWords = bitrate * 256.0 * blocks / sampleRate / 16;
        this.transform = new Transform(kernel);
        var perChannel = bitrate / channels;
        this.transientRatio = perChannel >= RELAXED_TRANSIENTS ? 2 : 1;
        var cutoff = cutoff(perChannel, sampleRate);
        var useCoupling = coupling && acmod >= 2 && perChannel < 80_000;
        var bandwidthBin = (int) Math.round(cutoff * 512.0 / sampleRate);
        this.channelMap = enhanced ? tools.channelMap() : -1;
        this.substreamId = enhanced ? tools.substreamId() : 0;
        this.hybrid = enhanced && blocks == 6 && tools.hybridTransform();
        this.preNoise = enhanced && blocks >= 3 && tools.preNoise()
                ? new PreNoiseAnalysis(channels, 256 * blocks) : null;
        this.preNoiseDecoded = preNoise != null ? new float[2][256] : null;
        this.preNoiseOriginal = preNoise != null ? new float[2][256] : null;
        this.spx = enhanced && tools.spectralExtension()
                ? new SpxAnalysis(tools.spxStartCode(), tools.spxBeginCode(), tools.spxEndCode(), channels) : null;
        var beginBand = 0;
        var endBand = 0;
        if (useCoupling) {
            beginBand = Math.clamp(Math.round((couplingFrequency(perChannel, channels) * 512.0 / sampleRate - 37) / 12), 0, 15);
            if (spx != null) {
                endBand = SpxAnalysis.beginSubband(spx.beginCode) - 2;
                useCoupling = endBand >= beginBand;
            } else {
                endBand = Math.clamp(Math.round((cutoff * 512.0 / sampleRate - 37) / 12) - 1, 0, 17);
                useCoupling = endBand >= 2 && endBand > beginBand;
            }
        }
        this.coupling = useCoupling;
        if (useCoupling) {
            if (spx == null) {
                bandwidthBin = 37 + 12 * (endBand + 1);
            }
            this.couplingBegin = beginBand;
            this.couplingEndCode = endBand - 2;
            this.couplingSubbands = endBand + 1 - beginBand;
        } else {
            this.couplingBegin = 0;
            this.couplingEndCode = 0;
            this.couplingSubbands = 0;
        }
        this.bandwidthCode = Math.max(0, Math.min(60, (bandwidthBin - 37) / 3 - 12));
        var bandwidthEnd = 37 + 3 * (bandwidthCode + 12);
        this.channelEnd = spx != null ? spx.begin : bandwidthEnd;
        this.reconstructed = spx != null ? new float[2][256] : null;
        this.ditherPower = spx != null ? new float[2][256] : null;
        this.couplingStart = 37 + 12 * couplingBegin;
        this.couplingEnd = 37 + 12 * (couplingBegin + couplingSubbands);
        var isDefault = true;
        var bands = 0;
        var ecplBegin = couplingBegin + 4;
        var ecplEnd = couplingBegin + couplingSubbands + 4;
        var beginCode = ecplBegin == 4 ? 2 : ecplBegin <= 14 ? ecplBegin - 2 : ecplBegin % 2 == 0 ? (ecplBegin + 10) / 2 : -1;
        var endCode = spx != null ? (spx.beginCode < 6 ? spx.beginCode + 5 : spx.beginCode * 2) == ecplEnd ? 0 : -1
                : ecplEnd - 7;
        this.ecpl = useCoupling && enhanced && tools.enhancedCoupling() && beginCode >= 0 && beginCode < 16
                && endCode >= 0 && endCode < 16;
        this.ecplBeginCode = ecpl ? beginCode : 0;
        this.ecplEndCode = ecpl ? endCode : 0;
        if (ecpl) {
            // the default enhanced coupling band structure: a band per sub-band up to sub-band 8 or
            // the first, then the bands of Ac3Tables.DEFAULT_ECPL_BANDS
            var limit = Math.max(8, ecplBegin);
            for (var subband = ecplBegin; subband < ecplEnd; subband++) {
                if (subband <= limit || !Ac3Tables.DEFAULT_ECPL_BANDS[subband]) {
                    couplingBandStart[bands++] = Ac3Tables.ECPL_SUBBAND_START[subband];
                }
            }
        } else {
            for (var subband = couplingBegin; subband < couplingBegin + couplingSubbands; subband++) {
                var join = subband > couplingBegin && Ac3Tables.DEFAULT_COUPLING_BANDS[subband];
                couplingStructure[subband] = join;
                isDefault &= subband == couplingBegin || join == Ac3Tables.DEFAULT_COUPLING_BANDS[subband];
                if (!join) {
                    couplingBandStart[bands++] = 37 + 12 * subband;
                }
            }
        }
        couplingBandStart[bands] = couplingEnd;
        this.couplingBands = bands;
        this.defaultStructure = isDefault;
        var slots = coded + 1;
        this.history = new float[coded][256];
        this.quantizedCodes = new short[DB_PER_BIT_CODES.length][blocks][coded + 1][256];
        this.chainKeys = new long[DB_PER_BIT_CODES.length][coded + 1];
        this.filterState = new float[channels][4];
        this.transients = new boolean[blocks][channels];
        this.lastPeaks = new float[channels][3];
        this.previousShort = new boolean[channels];
        this.savedHistory = new float[coded][256];
        this.savedFilterState = new float[channels][4];
        this.savedPeaks = new float[channels][3];
        this.savedPreviousShort = new boolean[channels];
        this.coefficients = new float[6][slots][256];
        this.shortBlocks = new boolean[6][coded];
        this.ditherFlags = new boolean[6][coded];
        this.coupled = new boolean[6][channels];
        this.coordinatesSent = new boolean[6][channels];
        this.coordinateMaster = new int[6][channels];
        this.coordinateExponents = new int[6][channels][MAX_BANDS];
        this.coordinateMantissas = new int[6][channels][MAX_BANDS];
        this.currentCoordinates = new float[channels][MAX_BANDS];
        this.blockCoordinates = new float[6][channels][MAX_BANDS];
        this.eligible = new boolean[channels];
        this.memberEnergy = new double[channels];
        this.memberError = new double[channels];
        this.slotNoise = new double[slots];
        this.previousNoise = new double[channels];
        Arrays.fill(previousNoise, Double.MAX_VALUE);

        this.bandEnergy = new double[channels + 1][MAX_BANDS];
        this.candidates = new float[channels][MAX_BANDS];
        this.endMantissa = new int[6][slots];
        this.rawExponents = new int[6][slots][256];
        this.exponents = new int[6][slots][256];
        this.strategies = new int[6][slots];
        this.exponentCodes = new int[6][slots][128];
        this.exponentCodeCount = new int[6][slots];
        this.masks = new int[6][slots][51];
        this.pointers = new int[6][slots][256];
        this.runs = new ExponentRuns[6][slots];
        this.maskOrigin = new int[6][slots];
        this.slotTally = new long[slots];
        for (var b = 0; b < 6; b++) {
            for (var slot = 0; slot < slots; slot++) {
                runs[b][slot] = new ExponentRuns();
            }
        }
        this.hybridSlots = new boolean[slots];
        this.ahtEncoder = hybrid ? new AhtEncoder() : null;
        this.hybridValues = hybrid ? new float[slots][6 * 256] : null;
        this.gaqMode = new int[slots];
        this.gaqGain = hybrid ? new int[slots][256] : null;
        this.tokenValues = new int[hybrid ? 7 * 256 * 13 + 64 : 7 * 256];
        this.tokenBits = new int[tokenValues.length];
        this.frameStrategyCodes = new int[DB_PER_BIT_CODES.length][slots];
        this.appliedFrameStrategyCodes = new int[slots];
        this.bestFirst = new int[DB_PER_BIT_CODES.length][slots][7];
        this.bestStrategy = new int[DB_PER_BIT_CODES.length][slots][7];
        this.syntax = new SyntaxState(channels);
        this.highPass = highPass(sampleRate);
        parameters.set(fscod == 3 ? fscod2 : fscod, SLOW_DECAY_CODE, FAST_DECAY_CODE, SLOW_GAIN_CODE,
                DB_PER_BIT_CODES[0], FLOOR_CODE);
        for (var c = 0; c < DB_PER_BIT_CODES.length; c++) {
            candidateParameters[c] = new BitAllocation.Parameters();
            candidateParameters[c].set(fscod == 3 ? fscod2 : fscod, SLOW_DECAY_CODE, FAST_DECAY_CODE, SLOW_GAIN_CODE,
                    DB_PER_BIT_CODES[c], FLOOR_CODE);
        }
        this.floor = Ac3Tables.FLOOR[FLOOR_CODE];
        this.fastGain = Ac3Tables.FAST_GAIN[FAST_GAIN_CODE];
        this.fastLeak = (FAST_LEAK_CODE << 8) + 768;
        this.slowLeak = (SLOW_LEAK_CODE << 8) + 768;
    }

    /**
     * Builds {@link #RECONSTRUCTION}.
     *
     * @return the reconstructed values, indexed by pointer and code
     */
    private static float[][] reconstruction() {
        var table = new float[LEVELS.length][];
        for (var pointer = 1; pointer < LEVELS.length; pointer++) {
            var levels = LEVELS[pointer];
            table[pointer] = new float[levels];
            for (var code = 0; code < levels; code++) {
                table[pointer][code] = (2 * code - (levels - 1)) / (float) levels;
            }
        }
        return table;
    }

    /**
     * Builds {@link #WINDOW_REVERSED}.
     *
     * @return the reversed window
     */
    private static float[] reversedWindow() {
        var reversed = new float[256];
        for (var n = 0; n < 256; n++) {
            reversed[n] = Ac3Tables.WINDOW[255 - n];
        }
        return reversed;
    }

    /**
     * Builds {@link #RECIPROCAL_LIMIT}.
     *
     * @return the reciprocals, indexed by pointer
     */
    private static float[] reciprocalLimits() {
        var table = new float[16];
        for (var pointer = 6; pointer < 16; pointer++) {
            table[pointer] = 1.0f / (1 << Ac3Tables.MANTISSA_BITS[pointer] - 1);
        }
        return table;
    }

    /**
     * Builds {@link #MANTISSA_TALLY}.
     *
     * @return the tally of each address
     */
    private static long[] mantissaTally() {
        var tally = new long[64];
        for (var address = 0; address < 64; address++) {
            var pointer = Ac3Tables.BAP[address];
            tally[address] = switch (pointer) {
                case 0 -> 0;
                case 1 -> 1L << 16;
                case 2 -> 1L << 32;
                case 4 -> 1L << 48;
                default -> Ac3Tables.MANTISSA_BITS[pointer];
            };
        }
        return tally;
    }

    /**
     * Builds {@link #MANTISSA_COST}.
     *
     * @return the cost of each address
     */
    private static long[] mantissaCost() {
        var sixths = new long[16];
        sixths[1] = 10;
        sixths[2] = 14;
        sixths[3] = 18;
        sixths[4] = 21;
        sixths[5] = 24;
        for (var bap = 6; bap < 16; bap++) {
            sixths[bap] = 6L * Ac3Tables.MANTISSA_BITS[bap];
        }
        var cost = new long[64];
        for (var address = 0; address < 64; address++) {
            cost[address] = sixths[Ac3Tables.BAP[address]];
        }
        return cost;
    }

    /**
     * Returns the audio cutoff for a bit rate per full-bandwidth channel.
     *
     * @param perChannel the bit rate per full-bandwidth channel
     * @param sampleRate the sampling rate
     * @return the cutoff in hertz
     */
    private static double cutoff(int perChannel, int sampleRate) {
        int cutoff;
        if (perChannel >= 96_000) {
            cutoff = 20_000;
        } else if (perChannel >= 80_000) {
            cutoff = 18_000;
        } else if (perChannel >= 64_000) {
            cutoff = 15_500;
        } else if (perChannel >= 48_000) {
            cutoff = 13_000;
        } else if (perChannel >= 40_000) {
            cutoff = 10_000;
        } else {
            cutoff = 7_000;
        }
        return Math.min(cutoff, sampleRate * 0.45);
    }

    /**
     * Returns the coupling begin frequency for a bit rate per full-bandwidth channel.
     *
     * @param perChannel the bit rate per full-bandwidth channel
     * @param channels the number of full-bandwidth channels
     * @return the frequency in hertz
     */
    private static double couplingFrequency(int perChannel, int channels) {
        if (perChannel < 56_000) {
            return 3_500;
        }
        return channels >= 3 ? 9_000 : 4_500;
    }

    /**
     * Designs the second-order Butterworth high-pass filter at 8 kHz of the transient detector.
     *
     * @param sampleRate the sampling rate
     * @return b0, b1, b2, a1, a2
     */
    private static float[] highPass(int sampleRate) {
        var omega = 2 * Math.PI * Math.min(8000, sampleRate * 0.4) / sampleRate;
        var alpha = StrictMath.sin(omega) / (2 * Math.sqrt(0.5));
        var cos = StrictMath.cos(omega);
        var a0 = 1 + alpha;
        return new float[]{(float) ((1 + cos) / 2 / a0), (float) (-(1 + cos) / a0), (float) ((1 + cos) / 2 / a0),
                (float) (-2 * cos / a0), (float) ((1 - alpha) / a0)};
    }

    /**
     * Returns whether the encoder uses channel coupling; a test hook.
     *
     * @return {@code true} when coupling is on
     */
    public boolean coupling() {
        return coupling;
    }

    /**
     * Returns the first coupled mantissa, the coupling begin frequency; a test hook.
     *
     * @return the first mantissa of the coupling channel, or {@code 0} without coupling
     */
    public int couplingStart() {
        return coupling ? couplingStart : 0;
    }

    /**
     * Sets the dynamic range control words of the next frame.
     *
     * @param words the dynamic range word {@code dynrng} of each block, a signed 8-bit value, or
     * {@link #NO_WORD} for every block to leave them out
     * @param compression the heavy compression word {@code compr}, an unsigned 8-bit value, or
     * {@link #NO_WORD} to leave it out
     */
    public void setDynamicRange(int[] words, int compression) {
        System.arraycopy(words, 0, dynamicRange, 0, blocks);
        this.compression = compression == NO_WORD ? -1 : compression;
    }

    /**
     * Encodes one frame.
     *
     * <p>With transient pre-noise processing, the frame is held until the {@link #lookahead()}
     * frames after it are coded, since its processing data concerns their decoded samples: the call
     * returns the frame coded that many calls earlier, or {@code null} while fewer frames are coded,
     * and {@link #finish()} returns the held frames at the end.
     *
     * @param input the {@code 256 * blocks} samples of each coded channel, in coded order
     * @param offset the index of the first sample in each plane
     * @return the frame, or {@code null} while frames are held for transient pre-noise processing
     */
    public byte[] encode(float[][] input, int offset) {
        var frameWords = frameWords();
        var frmsizecod = enhanced ? 0 : 2 * bitrateIndex
                + (frameWords != Ac3Configs.FRAME_WORDS[2 * bitrateIndex][fscod] ? 1 : 0);
        var frameBits = frameWords * 16;
        if (blockSwitching) {
            saveAnalysis();
        }
        if (preNoise != null) {
            for (var ch = 0; ch < channels; ch++) {
                preNoise.push(ch, input[ch], offset);
            }
        }
        appliedCode = -1;
        var probe = !fastSearch || blockCount / blocks % probeInterval == 0;
        codeFrom = probe ? 0 : preferredCode;
        codeTo = probe ? DB_PER_BIT_CODES.length : preferredCode + 1;
        analyzeFrame(input, offset, false);
        var bestCode = codeFrom;
        var bestOffset = 0;
        var bestNoise = Double.MAX_VALUE;
        var applied = -1;
        Arrays.fill(quantizedOffset, -1);
        reuseCode = -1;
        for (var c = codeFrom; c < codeTo; c++) {
            var sideBits = allocate(c, frameWords, frmsizecod);
            applied = c;
            // the auxiliary data exists flag, crcrsv (or encinfo) and crc2 close the frame
            if (sideBits + 18 > frameBits) {
                if (c == codeFrom && blockSwitching) {
                    restoreAnalysis();
                    analyzeFrame(input, offset, true);
                    appliedCode = -1;
                    sideBits = allocate(c, frameWords, frmsizecod);
                } else {
                    continue;
                }
            }
            var candidate = searchOffset(frameBits - sideBits - 18);
            // the noise compares the codes and feeds the coupling decisions of the next frame
            var noise = codeTo - codeFrom > 1 || coupling ? quantizationNoise(candidate, c, bestNoise) : 0;
            if (noise < bestNoise) {
                bestNoise = noise;
                bestOffset = candidate;
                bestCode = c;
                System.arraycopy(slotNoise, 0, previousNoise, 0, channels);
            }
        }
        if (bestCode != applied) {
            allocate(bestCode, frameWords, frmsizecod);
        }
        if (probe) {
            preferredCode = bestCode;
        }
        var low = bestOffset;
        if (low > 0) {
            referenceOffset = low;
        }
        computePointers(low);
        reuseCode = low > 0 && quantizedOffset[bestCode] == low ? bestCode : -1;
        if (spx != null) {
            codeSpectralExtension();
        }
        if (preNoise != null) {
            // the processing data spliced in later must fit the bits the offset search left over
            var reserve = PRE_NOISE_BITS * channels;
            while (low > 0 && writeFrame(null, low, frameWords, frmsizecod, true) + 18 + reserve > frameBits) {
                low--;
                computePointers(low);
                reuseCode = low > 0 && quantizedOffset[bestCode] == low ? bestCode : -1;
                if (spx != null) {
                    codeSpectralExtension();
                }
            }
            measurePreNoise();
        }
        var writer = frameWriter;
        writer.reset();
        writeFrame(writer, low, frameWords, frmsizecod, true);
        reuseCode = -1;
        var used = (int) writer.bitCount();
        var padding = frameBits - 18 - used;
        if (padding < 0) {
            throw new IllegalStateException("AC-3 frame overflow by " + -padding + " bits");
        }
        while (padding > 0) {
            var chunk = Math.min(31, padding);
            writer.write(0, chunk);
            padding -= chunk;
        }
        writer.write(0, 2);
        writer.write(0, 16);
        var frame = writer.toByteArray();
        if (enhanced) {
            var crc = Ac3Crc.compute(frame, 2, frame.length - 4);
            if (crc == 0x0B77) {
                frame[frame.length - 3] ^= 1;
                crc = Ac3Crc.compute(frame, 2, frame.length - 4);
            }
            frame[frame.length - 2] = (byte) (crc >> 8);
            frame[frame.length - 1] = (byte) crc;
        } else {
            var fiveEighths = ((frameWords >> 1) + (frameWords >> 3)) * 2;
            var residue = Ac3Crc.compute(frame, 2, fiveEighths - 2);
            var crc1 = Ac3Crc.prefix(residue, fiveEighths - 2);
            frame[2] = (byte) (crc1 >> 8);
            frame[3] = (byte) crc1;
            var crc2 = Ac3Crc.compute(frame, fiveEighths, frame.length - fiveEighths - 2);
            if (crc2 == 0x0B77) {
                frame[frame.length - 3] ^= 1;
                crc2 = Ac3Crc.compute(frame, fiveEighths, frame.length - fiveEighths - 2);
            }
            frame[frame.length - 2] = (byte) (crc2 >> 8);
            frame[frame.length - 1] = (byte) crc2;
        }
        blockCount += blocks;
        if (preNoise == null) {
            return frame;
        }
        heldFrames.add(new HeldFrame(frame, preNoiseFlagBit, preNoiseDataBit, used));
        return preNoise.held() > preNoise.lookahead() ? release() : null;
    }

    /**
     * Returns the next frame held for its transient pre-noise processing data, after the last call
     * of {@link #encode(float[][], int)}, choosing the data from the frames coded after it.
     *
     * <p>Without transient pre-noise processing no frame is held.
     *
     * @return the frame, or {@code null} when no frame is held
     */
    public byte[] finish() {
        return heldFrames.isEmpty() ? null : release();
    }

    /**
     * Returns the number of frames {@link #encode(float[][], int)} holds before it returns the
     * first: the frames after a frame whose decoded samples its transient pre-noise processing data
     * may correct, or 0 without the tool.
     *
     * @return the frames held
     */
    public int lookahead() {
        return preNoise == null ? 0 : preNoise.lookahead();
    }

    /**
     * Chooses the transient pre-noise processing data of the oldest held frame from the frames
     * coded after it, splices it into the frame and returns the frame.
     *
     * @return the frame
     */
    private byte[] release() {
        var held = heldFrames.poll();
        var any = false;
        for (var ch = 0; ch < channels; ch++) {
            preNoise.choose(ch, highPass);
            any |= preNoise.location[ch] >= 0;
        }
        preNoise.drop();
        return any ? splice(held, preNoise.location, preNoise.length) : held.frame();
    }

    /**
     * Returns a frame with transient pre-noise processing data: {@code transproce} set and the
     * per-channel fields inserted after the frame SNR offsets, taking the bits from the frame's
     * padding, and the CRC recomputed.
     *
     * @param held the frame as written, without the data
     * @param locations the location {@code 4 * transprocloc} of each channel, or {@code -1}
     * @param lengths the time scaling length of each channel
     * @return the frame, of the same size; the frame as written when its padding is too short
     */
    private byte[] splice(HeldFrame held, int[] locations, int[] lengths) {
        var source = held.frame();
        var frameBits = source.length * 8;
        var writer = frameWriter;
        writer.reset();
        copyBits(source, 0, held.flagBit(), writer);
        writer.write(1, 1);
        copyBits(source, held.flagBit() + 1, held.dataBit(), writer);
        for (var ch = 0; ch < channels; ch++) {
            var location = locations[ch];
            writer.write(location >= 0 ? 1 : 0, 1);
            if (location >= 0) {
                writer.write(location >> 2, 10);
                writer.write(lengths[ch], 8);
            }
        }
        copyBits(source, held.dataBit(), held.contentBits(), writer);
        var padding = frameBits - 18 - (int) writer.bitCount();
        if (padding < 0) {
            return source;
        }
        while (padding > 0) {
            var chunk = Math.min(31, padding);
            writer.write(0, chunk);
            padding -= chunk;
        }
        writer.write(0, 2);
        writer.write(0, 16);
        var frame = writer.toByteArray();
        var crc = Ac3Crc.compute(frame, 2, frame.length - 4);
        if (crc == 0x0B77) {
            frame[frame.length - 3] ^= 1;
            crc = Ac3Crc.compute(frame, 2, frame.length - 4);
        }
        frame[frame.length - 2] = (byte) (crc >> 8);
        frame[frame.length - 1] = (byte) crc;
        return frame;
    }

    /**
     * Appends a range of the bits of a frame to a writer.
     *
     * @param source the frame
     * @param from the first bit
     * @param to the end of the bits, exclusive
     * @param writer receives the bits
     */
    private static void copyBits(byte[] source, int from, int to, MsbBitWriter writer) {
        var bit = from;
        while (bit < to && (bit & 7) != 0) {
            writer.write((source[bit >> 3] >> (7 - (bit & 7))) & 1, 1);
            bit++;
        }
        while (bit + 8 <= to) {
            writer.write(source[bit >> 3] & 0xFF, 8);
            bit += 8;
        }
        while (bit < to) {
            writer.write((source[bit >> 3] >> (7 - (bit & 7))) & 1, 1);
            bit++;
        }
    }

    /**
     * A frame held for its transient pre-noise processing data.
     *
     * @param frame the frame as written, without the data
     * @param flagBit the bit position of {@code transproce}
     * @param dataBit the bit position where the per-channel data goes
     * @param contentBits the bits of the frame before its padding
     */
    private record HeldFrame(byte[] frame, int flagBit, int dataBit, int contentBits) {
    }

    /**
     * Computes the spectral extension coordinates of every block and channel that sends them, from
     * the coefficients the decoder reconstructs below the extension region at the frame's final bit
     * allocation.
     */
    private void codeSpectralExtension() {
        var pair = acmod == 2 ? 2 : 1;
        for (var b = 0; b < blocks; b++) {
            for (var ch = 0; ch < channels; ch++) {
                if (!spx.sent[b][ch]) {
                    continue;
                }
                if (pair == 2 && ch < 2) {
                    if (ch == 1 && spx.sent[b][0]) {
                        spx.code(b, 1, coefficients[b][1], reconstructed[1], ditherPower[1]);
                        continue;
                    }
                    reconstruct(b, 0, reconstructed[0], ditherPower[0]);
                    reconstruct(b, 1, reconstructed[1], ditherPower[1]);
                    unmatrix(b, reconstructed[0], reconstructed[1], ditherPower[0], ditherPower[1]);
                    spx.code(b, ch, coefficients[b][ch], reconstructed[ch], ditherPower[ch]);
                    continue;
                }
                reconstruct(b, ch, reconstructed[0], ditherPower[0]);
                spx.code(b, ch, coefficients[b][ch], reconstructed[0], ditherPower[0]);
            }
        }
    }

    /**
     * Computes the coefficients of a full-bandwidth channel below the extension region as the
     * decoder reconstructs them, before rematrixing: the dequantized mantissas of the channel, and
     * in its coupled range the dequantized coupling channel scaled by the coordinates in effect.
     *
     * @param b the block
     * @param ch the channel
     * @param values receives the coefficients without dither
     * @param variance receives the expected power of the dither of each coefficient
     */
    private void reconstruct(int b, int ch, float[] values, float[] variance) {
        var end = endMantissa[b][ch];
        dequantizeSet(b, ch, spx.copyStart, Math.min(end, spx.begin), ditherFlags[b][ch], values, variance);
        if (end >= spx.begin) {
            return;
        }
        dequantizeSet(b, cpl, end, spx.begin, ditherFlags[b][ch], values, variance);
        var coordinates = blockCoordinates[b][ch];
        var factor = ecpl ? 1 : 8;
        for (var band = 0; band < couplingBands; band++) {
            var coordinate = coordinates[band] * factor;
            var power = coordinate * coordinate;
            for (var bin = couplingBandStart[band]; bin < couplingBandStart[band + 1]; bin++) {
                values[bin] *= coordinate;
                variance[bin] *= power;
            }
        }
    }

    /**
     * Dequantizes a range of mantissas of an exponent set at the pointers of the final bit
     * allocation.
     *
     * @param b the block
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @param from the first mantissa
     * @param to one past the last mantissa
     * @param dither whether zero-bit mantissas receive dither
     * @param values receives the dequantized coefficients, zero for zero-bit mantissas
     * @param variance receives the expected dither power of each coefficient
     */
    private void dequantizeSet(int b, int slot, int from, int to, boolean dither, float[] values, float[] variance) {
        var pow = Ac3Tables.POW2_NEG;
        var bap = pointers[b][slot];
        var exps = exponents[b][slot];
        var source = coefficients[b][slot];
        if (hybridSlots[slot]) {
            System.arraycopy(source, from, values, from, Math.max(0, to - from));
            Arrays.fill(variance, from, Math.max(from, to), 0);
            return;
        }
        var cached = reuseCode >= 0 ? quantizedCodes[reuseCode][b][slot] : null;
        var cachedFrom = slot == cpl ? couplingStart : 0;
        var cachedTo = endMantissa[b][slot];
        for (var bin = from; bin < to; bin++) {
            var scale = pow[exps[bin]];
            var pointer = bap[bin];
            if (pointer == 0) {
                values[bin] = 0;
                variance[bin] = dither ? DITHER_POWER * scale * scale : 0;
            } else if (cached != null && bin >= cachedFrom && bin < cachedTo) {
                values[bin] = (pointer <= 5 ? RECONSTRUCTION[pointer][cached[bin]] : cached[bin] * RECIPROCAL_LIMIT[pointer])
                        * scale;
                variance[bin] = 0;
            } else {
                values[bin] = dequantize(source[bin] * Ac3Tables.POW2_POS[exps[bin]], pointer) * scale;
                variance[bin] = 0;
            }
        }
    }

    /**
     * Undoes the rematrixing of a 2/0 block on reconstructed coefficients below the extension
     * region, as the decoder does before spectral extension.
     *
     * @param b the block
     * @param left the left channel, or the sum where rematrixed, rebuilt in place
     * @param right the right channel, or the difference where rematrixed, rebuilt in place
     * @param leftVariance the dither power of the left channel, rebuilt in place
     * @param rightVariance the dither power of the right channel, rebuilt in place
     */
    private void unmatrix(int b, float[] left, float[] right, float[] leftVariance, float[] rightVariance) {
        var limit = Math.min(endMantissa[b][0], endMantissa[b][1]);
        if (couplingInUse[b]) {
            limit = Math.min(limit, couplingStart);
        }
        for (var band = 0; band < rematrixBands[b]; band++) {
            if (!rematrix[b][band]) {
                continue;
            }
            var from = Math.max(spx.copyStart, band == 0 ? 13 : band == 1 ? 25 : band == 2 ? 37 : 61);
            var to = Math.min(band == 0 ? 25 : band == 1 ? 37 : band == 2 ? 61 : 253, limit);
            for (var bin = from; bin < to; bin++) {
                var sum = left[bin];
                var difference = right[bin];
                left[bin] = sum + difference;
                right[bin] = sum - difference;
                var power = leftVariance[bin] + rightVariance[bin];
                leftVariance[bin] = power;
                rightVariance[bin] = power;
            }
        }
    }

    /**
     * Measures the time-domain quantization error of every full-bandwidth channel over the frame
     * at the final bit allocation and chooses the transient pre-noise processing data.
     */
    private void measurePreNoise() {
        var decoded = preNoiseDecoded;
        var original = preNoiseOriginal;
        for (var b = 0; b < blocks; b++) {
            for (var ch = 0; ch < channels; ch++) {
                if (acmod == 2 && ch == 1) {
                    continue;
                }
                decodeChannel(b, ch, decoded[0], original[0]);
                if (acmod == 2) {
                    decodeChannel(b, 1, decoded[1], original[1]);
                    unmatrixAll(b, decoded[0], decoded[1]);
                    unmatrixAll(b, original[0], original[1]);
                }
                for (var c = 0; c < (acmod == 2 ? 2 : 1); c++) {
                    var difference = original[c];
                    var rebuilt = decoded[c];
                    for (var bin = 0; bin < 256; bin++) {
                        difference[bin] -= rebuilt[bin];
                    }
                    preNoise.addBlock(ch + c, b, difference, shortBlocks[b][ch + c], transform);
                }
            }
        }
    }

    /**
     * Computes the coefficients of a full-bandwidth channel of a block as the decoder reconstructs
     * them before rematrixing, without dither, and copies its coded coefficients: the dequantized
     * mantissas, the coupled range from the dequantized coupling channel, and the extension region
     * taken as reproduced exactly.
     *
     * @param b the block
     * @param ch the channel
     * @param decoded receives the reconstructed coefficients
     * @param original receives the coded coefficients
     */
    private void decodeChannel(int b, int ch, float[] decoded, float[] original) {
        var source = coefficients[b][ch];
        System.arraycopy(source, 0, original, 0, 256);
        Arrays.fill(decoded, 0);
        dequantizeInto(b, ch, 0, endMantissa[b][ch], decoded);
        if (couplingInUse[b] && coupled[b][ch]) {
            dequantizeInto(b, cpl, couplingStart, couplingEnd, decoded);
            var coordinates = blockCoordinates[b][ch];
            var factor = ecpl ? 1 : 8;
            for (var band = 0; band < couplingBands; band++) {
                var coordinate = coordinates[band] * factor;
                if (acmod == 2 && ch == 1 && phaseFlags[b][band]) {
                    coordinate = -coordinate;
                }
                for (var bin = couplingBandStart[band]; bin < couplingBandStart[band + 1]; bin++) {
                    decoded[bin] *= coordinate;
                }
            }
        }
        if (spx != null) {
            System.arraycopy(source, spx.begin, decoded, spx.begin, spx.end - spx.begin);
        }
    }

    /**
     * Dequantizes a range of mantissas of an exponent set at the pointers of the final bit
     * allocation, zero-bit mantissas as zero; a set coded with the adaptive hybrid transform is
     * taken as reproduced exactly.
     *
     * @param b the block
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @param from the first mantissa
     * @param to one past the last mantissa
     * @param out receives the coefficients
     */
    private void dequantizeInto(int b, int slot, int from, int to, float[] out) {
        var source = coefficients[b][slot];
        if (hybridSlots[slot]) {
            System.arraycopy(source, from, out, from, Math.max(0, to - from));
            return;
        }
        var pow = Ac3Tables.POW2_NEG;
        var inverse = Ac3Tables.POW2_POS;
        var bap = pointers[b][slot];
        var exps = exponents[b][slot];
        for (var bin = from; bin < to; bin++) {
            var pointer = bap[bin];
            var scale = pow[exps[bin]];
            out[bin] = pointer == 0 ? 0 : dequantize(source[bin] * inverse[exps[bin]], pointer) * scale;
        }
    }

    /**
     * Turns the sum and difference of the rematrixed bands of a 2/0 block back into the left and
     * right channel, as the decoder does.
     *
     * @param b the block
     * @param left the left channel, or the sum where rematrixed, rebuilt in place
     * @param right the right channel, or the difference where rematrixed, rebuilt in place
     */
    private void unmatrixAll(int b, float[] left, float[] right) {
        var limit = Math.min(endMantissa[b][0], endMantissa[b][1]);
        if (couplingInUse[b]) {
            limit = Math.min(limit, couplingStart);
        }
        for (var band = 0; band < rematrixBands[b]; band++) {
            if (!rematrix[b][band]) {
                continue;
            }
            var from = band == 0 ? 13 : band == 1 ? 25 : band == 2 ? 37 : 61;
            var to = Math.min(band == 0 ? 25 : band == 1 ? 37 : band == 2 ? 61 : 253, limit);
            for (var bin = from; bin < to; bin++) {
                var sum = left[bin];
                var difference = right[bin];
                left[bin] = sum + difference;
                right[bin] = sum - difference;
            }
        }
    }

    /**
     * Analyzes a frame and decides everything that does not depend on the dB per bit code:
     * transforms, coupling, rematrixing, and the exponent strategies under every candidate code.
     *
     * @param input the samples in coded order
     * @param offset the index of the first sample
     * @param longOnly whether every block uses one long transform, the fallback of a frame whose
     * side information would not fit otherwise
     */
    private void analyzeFrame(float[][] input, int offset, boolean longOnly) {
        analyze(input, offset, longOnly);
        if (coupling) {
            couple();
        } else {
            Arrays.fill(couplingInUse, false);
            Arrays.fill(couplingStrategy, false);
            couplingStrategy[0] = true;
        }
        if (spx != null) {
            spx.analyze(coefficients, blocks);
        }
        if (acmod == 2) {
            chooseRematrixing();
        }
        extractExponents();
        searchStrategies();
    }

    /**
     * Switches the frame to a candidate dB per bit code: codes the exponents the search chose
     * under it and computes the masking curves.
     *
     * @param c the index of the code in {@link #DB_PER_BIT_CODES}
     * @param frameWords the frame size in 16-bit words
     * @param frmsizecod the frame size code of AC-3
     * @return the number of bits before the mantissas
     */
    private int allocate(int c, int frameWords, int frmsizecod) {
        dbPerBitCode = DB_PER_BIT_CODES[c];
        parameters.set(fscod == 3 ? fscod2 : fscod, SLOW_DECAY_CODE, FAST_DECAY_CODE, SLOW_GAIN_CODE, dbPerBitCode,
                FLOOR_CODE);
        if (appliedCode < 0 || !sameStrategies(c, appliedCode)) {
            applyStrategies(c);
        }
        appliedCode = c;
        computeMasks();
        var modes = 0;
        if (hybrid) {
            chooseHybrid();
            for (var slot = 0; slot <= coded; slot++) {
                modes += hybridSlots[slot] ? 2 : 0;
            }
        }
        return writeFrame(null, 0, frameWords, frmsizecod, false) + modes;
    }

    /**
     * Decides which exponent sets of a six-block frame use the adaptive hybrid transform: every
     * set whose exponents are sent once for the six blocks, with long transforms in every block,
     * and whose mantissas cost fewer bits through the transform than without it at the SNR offset
     * of the previous frame.
     */
    private void chooseHybrid() {
        hybridFrame = false;
        Arrays.fill(hybridSlots, false);
        System.arraycopy(firstDither, 0, ditherFlags[0], 0, channels);
        var any = false;
        for (var slot = 0; slot <= coded && !any; slot++) {
            any = hybridEligible(slot);
        }
        if (!any) {
            return;
        }
        var snr = offsetValue(referenceOffset);
        var total = quantizationNoise(referenceOffset, -1, Double.MAX_VALUE);
        var codedCount = 0;
        for (var b = 0; b < 6; b++) {
            for (var slot = 0; slot <= coded; slot++) {
                if (!present(b, slot)) {
                    continue;
                }
                var bap = pointers[b][slot];
                for (var bin = slot == cpl ? couplingStart : 0; bin < endMantissa[b][slot]; bin++) {
                    codedCount += bap[bin] != 0 ? 1 : 0;
                }
            }
        }
        System.arraycopy(slotNoise, 0, hybridPlainNoise, 0, coded + 1);
        for (var slot = 0; slot <= coded; slot++) {
            if (!hybridEligible(slot)) {
                continue;
            }
            prepareHybrid(slot);
            var plain = 0L;
            for (var b = 0; b < 6; b++) {
                var origin = maskOrigin[b][slot];
                plain += runs[origin][slot].tally(masks[origin][slot], snr, floor, MANTISSA_PADDED);
            }
            hybridSlots[slot] = true;
            var saved = plain / 6.0 - 2 - hybridBits(slot, referenceOffset);
            var start = slot == cpl ? couplingStart : 0;
            BitAllocation.pointers(exponents[0][slot], start, endMantissa[0][slot], masks[0][slot], snr, floor,
                    Ac3Tables.HEBAP, pointers[0][slot]);
            var noise = hybridNoise(slot);
            var exchange = StrictMath.pow(10, -0.602 * saved / Math.max(1, codedCount));
            var after = (total - hybridPlainNoise[slot] + noise) * exchange;
            if (after < total) {
                hybridFrame = true;
                if (slot < channels) {
                    ditherFlags[0][slot] = false;
                }
            } else {
                hybridSlots[slot] = false;
            }
        }
    }

    /**
     * Returns whether an exponent set may use the adaptive hybrid transform in the frame: it is
     * present in every block with exponents sent in the first block only, its channel uses long
     * transforms in every block, and for the coupling channel the coupling strategy is sent in the
     * first block only.
     *
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @return whether the set is eligible
     */
    private boolean hybridEligible(int slot) {
        for (var b = 0; b < 6; b++) {
            if (!present(b, slot) || (strategies[b][slot] != 0) != (b == 0)) {
                return false;
            }
            if (slot < channels && shortBlocks[b][slot] || slot == cpl && b > 0 && couplingStrategy[b]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns the number of blocks of the frame in which an exponent set starts a new region: new
     * exponents, and for the coupling channel a new coupling strategy ({@code ncplregs},
     * {@code nchregs}, {@code nlferegs}).
     *
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @return the number of regions
     */
    private int regions(int slot) {
        var count = 0;
        for (var b = 0; b < 6; b++) {
            if (strategies[b][slot] != 0 || slot == cpl && couplingStrategy[b]) {
                count++;
            }
        }
        return count;
    }

    /**
     * Transforms the mantissas of an exponent set over the six blocks into the hybrid transform
     * domain, normalized by the exponents of the first block.
     *
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     */
    private void prepareHybrid(int slot) {
        var start = slot == cpl ? couplingStart : 0;
        var end = endMantissa[0][slot];
        var exps = exponents[0][slot];
        var values = hybridValues[slot];
        for (var bin = start; bin < end; bin++) {
            var scale = Ac3Tables.POW2_NEG[exps[bin]];
            for (var m = 0; m < 6; m++) {
                hybridIn[m] = coefficients[m][slot][bin] / scale;
            }
            AhtEncoder.forward(hybridIn, hybridBin);
            System.arraycopy(hybridBin, 0, values, 6 * bin, 6);
        }
    }

    /**
     * Returns the mantissa bits of an exponent set coded with the adaptive hybrid transform at a
     * combined SNR offset, gain words included and the two-bit mode excluded, with the cheapest
     * gain-adaptive quantization mode.
     *
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @param offset the combined offset {@code 16 * csnroffst + fsnroffst}
     * @return the number of bits
     */
    private int hybridBits(int slot, int offset) {
        if (offset == 0) {
            return 0;
        }
        var start = slot == cpl ? couplingStart : 0;
        BitAllocation.pointers(exponents[0][slot], start, endMantissa[0][slot], masks[0][slot], offsetValue(offset),
                floor, Ac3Tables.HEBAP, hybridPointers);
        return chooseGains(slot, hybridPointers, false);
    }

    /**
     * Chooses the gain-adaptive quantization mode of an exponent set coded with the adaptive
     * hybrid transform and the gain of each bin: the combination that codes the mantissas in the
     * fewest bits, the lower mode and the lower gain on ties.
     *
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @param hebap the high-efficiency bit allocation pointers of the set
     * @param store whether to record the mode and the gains in {@link #gaqMode} and
     * {@link #gaqGain}
     * @return the mantissa bits with the gain words, the two-bit mode excluded
     */
    private int chooseGains(int slot, int[] hebap, boolean store) {
        var start = slot == cpl ? couplingStart : 0;
        var end = endMantissa[0][slot];
        var values = hybridValues[slot];
        var vectors = 0;
        var plain = 0;
        var mode1 = 0;
        var mode2 = 0;
        var mode3 = 0;
        var active = 0;
        for (var bin = start; bin < end; bin++) {
            var pointer = hebap[bin];
            if (pointer == 0) {
                continue;
            }
            if (pointer < 8) {
                vectors += Ac3Tables.VQ_BITS[pointer];
                continue;
            }
            System.arraycopy(values, 6 * bin, hybridBin, 0, 6);
            var bits0 = AhtEncoder.bits(pointer, 0, hybridBin);
            plain += bits0;
            if (pointer < 17) {
                var bits1 = AhtEncoder.bits(pointer, 1, hybridBin);
                var bits2 = AhtEncoder.bits(pointer, 2, hybridBin);
                mode1 += pointer < 12 ? 1 + Math.min(bits0, bits1) : bits0;
                mode2 += 1 + Math.min(bits0, bits2);
                mode3 += Math.min(bits0, Math.min(bits1, bits2));
                active++;
            } else {
                mode1 += bits0;
                mode2 += bits0;
                mode3 += bits0;
            }
        }
        mode3 += 5 * ((active + 2) / 3);
        var mode = 0;
        var best = plain;
        if (mode1 < best) {
            mode = 1;
            best = mode1;
        }
        if (mode2 < best) {
            mode = 2;
            best = mode2;
        }
        if (mode3 < best) {
            mode = 3;
            best = mode3;
        }
        if (store) {
            gaqMode[slot] = mode;
            var gains = gaqGain[slot];
            for (var bin = start; bin < end; bin++) {
                var pointer = hebap[bin];
                gains[bin] = 0;
                if (mode == 0 || pointer < 8 || pointer >= (mode == 1 ? 12 : 17)) {
                    continue;
                }
                System.arraycopy(values, 6 * bin, hybridBin, 0, 6);
                var bits0 = AhtEncoder.bits(pointer, 0, hybridBin);
                var bits1 = mode == 2 ? Integer.MAX_VALUE : AhtEncoder.bits(pointer, 1, hybridBin);
                var bits2 = mode == 1 ? Integer.MAX_VALUE : AhtEncoder.bits(pointer, 2, hybridBin);
                if (bits1 < bits0 && bits1 <= bits2) {
                    gains[bin] = 1;
                } else if (bits2 < bits0 && bits2 < bits1) {
                    gains[bin] = 2;
                }
            }
        }
        return vectors + best;
    }

    /**
     * Returns the energy of the quantization error of an exponent set coded with the adaptive
     * hybrid transform over the six blocks, at the pointers in the first block of
     * {@link #pointers}.
     *
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @return the error energy
     */
    private double hybridNoise(int slot) {
        var hebap = pointers[0][slot];
        chooseGains(slot, hebap, true);
        var start = slot == cpl ? couplingStart : 0;
        var end = endMantissa[0][slot];
        var exps = exponents[0][slot];
        var energy = 0.0;
        for (var bin = start; bin < end; bin++) {
            var scale = Ac3Tables.POW2_NEG[exps[bin]];
            hybridReconstruct(slot, bin, hebap[bin], -1);
            for (var m = 0; m < 6; m++) {
                var error = coefficients[m][slot][bin] - hybridOut[m] * scale;
                energy += (double) error * error;
            }
        }
        return energy;
    }

    /**
     * Quantizes the six mantissas of one bin of an exponent set coded with the adaptive hybrid
     * transform into {@link #hybridOut}, as the decoder reconstructs them before the exponent
     * scaling, and optionally queues their codes.
     *
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @param bin the coefficient index
     * @param pointer the high-efficiency bit allocation pointer of the bin
     * @param tokens the number of pending codes to append the bin's codes to, or {@code -1} to
     * queue nothing
     * @return the new number of pending codes, or {@code -1}
     */
    private int hybridReconstruct(int slot, int bin, int pointer, int tokens) {
        if (pointer == 0) {
            Arrays.fill(hybridOut, 0);
            return tokens;
        }
        System.arraycopy(hybridValues[slot], 6 * bin, hybridBin, 0, 6);
        if (pointer < 8) {
            var index = ahtEncoder.nearest(pointer, hybridBin);
            Aht.vector(pointer, index, hybridIn);
            if (tokens >= 0) {
                tokenValues[tokens] = index;
                tokenBits[tokens++] = Ac3Tables.VQ_BITS[pointer];
            }
        } else {
            var gain = gaqGain[slot][bin];
            for (var n = 0; n < 6; n++) {
                hybridIn[n] = AhtEncoder.quantize(pointer, gain, hybridBin[n], gaqCodes, gaqWidths);
                if (tokens >= 0) {
                    tokenValues[tokens] = gaqCodes[0];
                    tokenBits[tokens++] = gaqWidths[0];
                    if (gaqWidths[1] > 0) {
                        tokenValues[tokens] = gaqCodes[1];
                        tokenBits[tokens++] = gaqWidths[1];
                    }
                }
            }
        }
        Aht.inverse(hybridIn, hybridOut);
        return tokens;
    }

    /**
     * Queues the codes of an exponent set coded with the adaptive hybrid transform, all six
     * blocks of it in the first block (A/52 Annex E section 3.4): the gain-adaptive quantization
     * mode, the gains of the active bins, then the codes of every bin.
     *
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @param tokens the number of pending codes
     * @return the new number of pending codes
     */
    private int quantizeHybrid(int slot, int tokens) {
        var hebap = pointers[0][slot];
        chooseGains(slot, hebap, true);
        var mode = gaqMode[slot];
        tokenValues[tokens] = mode;
        tokenBits[tokens++] = 2;
        var start = slot == cpl ? couplingStart : 0;
        var end = endMantissa[0][slot];
        var gains = gaqGain[slot];
        if (mode != 0) {
            var top = mode == 1 ? 12 : 17;
            var group = 0;
            var filled = 0;
            for (var bin = start; bin < end; bin++) {
                if (hebap[bin] < 8 || hebap[bin] >= top) {
                    continue;
                }
                if (mode < 3) {
                    tokenValues[tokens] = gains[bin] != 0 ? 1 : 0;
                    tokenBits[tokens++] = 1;
                    continue;
                }
                group = group * 3 + gains[bin];
                if (++filled == 3) {
                    tokenValues[tokens] = group;
                    tokenBits[tokens++] = 5;
                    group = 0;
                    filled = 0;
                }
            }
            if (filled > 0) {
                while (filled++ < 3) {
                    group *= 3;
                }
                tokenValues[tokens] = group;
                tokenBits[tokens++] = 5;
            }
        }
        for (var bin = start; bin < end; bin++) {
            tokens = hybridReconstruct(slot, bin, hebap[bin], tokens);
        }
        return tokens;
    }

    /**
     * Saves the analysis state that {@link #analyze(float[][], int, boolean)} advances: the
     * overlap history, the transient detector and the last block's transform length.
     */
    private void saveAnalysis() {
        for (var ch = 0; ch < coded; ch++) {
            System.arraycopy(history[ch], 0, savedHistory[ch], 0, 256);
        }
        for (var ch = 0; ch < channels; ch++) {
            System.arraycopy(filterState[ch], 0, savedFilterState[ch], 0, 4);
            System.arraycopy(lastPeaks[ch], 0, savedPeaks[ch], 0, 3);
        }
        System.arraycopy(previousShort, 0, savedPreviousShort, 0, channels);
    }

    /**
     * Restores the analysis state {@link #saveAnalysis()} saved.
     */
    private void restoreAnalysis() {
        for (var ch = 0; ch < coded; ch++) {
            System.arraycopy(savedHistory[ch], 0, history[ch], 0, 256);
        }
        for (var ch = 0; ch < channels; ch++) {
            System.arraycopy(savedFilterState[ch], 0, filterState[ch], 0, 4);
            System.arraycopy(savedPeaks[ch], 0, lastPeaks[ch], 0, 3);
        }
        System.arraycopy(savedPreviousShort, 0, previousShort, 0, channels);
    }

    /**
     * Returns the largest combined SNR offset whose mantissas fit a budget.
     *
     * @param budget the bits left for the mantissas
     * @return the combined offset {@code 16 * csnroffst + fsnroffst}
     */
    private int searchOffset(int budget) {
        var low = 0;
        var high = 63 * 16 + 15;
        while (low < high) {
            var mid = (low + high + 1) >>> 1;
            if (mantissaBits(mid) <= budget) {
                low = mid;
            } else {
                high = mid - 1;
            }
        }
        return low;
    }

    /**
     * Returns the energy of the quantization error of every exponent set of the frame at a
     * combined SNR offset: the error of every coded mantissa plus the energy of every mantissa
     * that receives no bits.
     *
     * <p>When {@code code} is not negative, the quantized mantissas of the non-hybrid sets are kept
     * in {@link #quantizedCodes} for {@link #quantize(int, int, int, int, int[])}.
     *
     * @param offset the combined offset {@code 16 * csnroffst + fsnroffst}
     * @param code the index of the dB per bit code whose cache receives the quantized mantissas,
     * or {@code -1} for none
     * @param bound the error energy beyond which the caller does not need the exact value
     * @return the error energy, or the partial energy of the blocks costed so far when it exceeds
     * {@code bound}; the quantized mantissas are then incomplete
     */
    private double quantizationNoise(int offset, int code, double bound) {
        computePointers(offset);
        var pow = Ac3Tables.POW2_NEG;
        var inverse = Ac3Tables.POW2_POS;
        var noise = 0.0;
        Arrays.fill(slotNoise, 0);
        for (var b = 0; b < blocks; b++) {
            for (var slot = 0; slot <= coded; slot++) {
                if (!present(b, slot)) {
                    continue;
                }
                if (hybridSlots[slot]) {
                    if (b == 0) {
                        var energy = hybridNoise(slot);
                        slotNoise[slot] += energy;
                        noise += energy;
                    }
                    continue;
                }
                var start = slot == cpl ? couplingStart : 0;
                var end = endMantissa[b][slot];
                var bap = pointers[b][slot];
                var exps = exponents[b][slot];
                var values = coefficients[b][slot];
                var cache = code >= 0 ? quantizedCodes[code][b][slot] : null;
                var energy = 0.0;
                for (var bin = start; bin < end; bin++) {
                    var value = values[bin];
                    var pointer = bap[bin];
                    if (pointer == 0) {
                        energy += (double) value * value;
                        continue;
                    }
                    var scale = pow[exps[bin]];
                    var mantissa = value * inverse[exps[bin]];
                    int quantized;
                    float reconstructed;
                    if (pointer <= 5) {
                        quantized = symmetric(mantissa, LEVELS[pointer]);
                        reconstructed = RECONSTRUCTION[pointer][quantized];
                    } else {
                        var limit = 1 << Ac3Tables.MANTISSA_BITS[pointer] - 1;
                        quantized = (int) Math.floor(mantissa * limit + 0.5f);
                        quantized = Math.max(-limit, Math.min(limit - 1, quantized));
                        reconstructed = quantized * RECIPROCAL_LIMIT[pointer];
                    }
                    if (cache != null) {
                        cache[bin] = (short) quantized;
                    }
                    var error = value - reconstructed * scale;
                    energy += (double) error * error;
                }
                slotNoise[slot] += energy;
                noise += energy;
            }
            if (noise > bound) {
                return noise;
            }
        }
        if (code >= 0) {
            quantizedOffset[code] = offset;
        }
        return noise;
    }

    /**
     * Quantizes a normalized mantissa with the quantizer of a bit allocation pointer and returns
     * the value the decoder reconstructs (A/52 section 7.3).
     *
     * @param mantissa the normalized mantissa
     * @param pointer the bit allocation pointer, from 1 to 15
     * @return the reconstructed mantissa
     */
    private static float dequantize(float mantissa, int pointer) {
        if (pointer <= 5) {
            return RECONSTRUCTION[pointer][symmetric(mantissa, LEVELS[pointer])];
        }
        var bits = Ac3Tables.MANTISSA_BITS[pointer];
        var limit = 1 << (bits - 1);
        var quantized = (int) Math.floor(mantissa * limit + 0.5f);
        quantized = Math.max(-limit, Math.min(limit - 1, quantized));
        return quantized * RECIPROCAL_LIMIT[pointer];
    }

    /**
     * Returns the size of the next frame, alternating two sizes when the bit rate does not divide
     * into whole words so that the average bit rate is exact.
     *
     * @return the frame size in 16-bit words
     */
    private int frameWords() {
        if (enhanced) {
            var base = (int) exactWords;
            paddingDebt += exactWords - base;
            if (paddingDebt >= 1) {
                paddingDebt -= 1;
                return base + 1;
            }
            return base;
        }
        var base = Ac3Configs.FRAME_WORDS[2 * bitrateIndex][fscod];
        if (fscod != 1) {
            return base;
        }
        paddingDebt += exactWords - base;
        if (paddingDebt >= 1) {
            paddingDebt -= 1;
            return base + 1;
        }
        return base;
    }

    /**
     * Windows and transforms every block of every channel, detecting transients.
     *
     * @param input the samples in coded order
     * @param offset the index of the first sample
     * @param longOnly whether to use long transforms only; the transient detector still runs
     */
    private void analyze(float[][] input, int offset, boolean longOnly) {
        var w = Ac3Tables.WINDOW;
        var reversed = WINDOW_REVERSED;
        if (blockSwitching) {
            detectTransients(input, offset);
        }
        for (var ch = 0; ch < coded; ch++) {
            var isLfe = lfe && ch == coded - 1;
            var past = history[ch];
            var plane = input[ch];
            for (var b = 0; b < blocks; b++) {
                var start = offset + 256 * b;
                for (var n = 0; n < 256; n++) {
                    windowed[n] = past[n] * w[n];
                    windowed[256 + n] = plane[start + n] * reversed[n];
                }
                var shortBlock = !isLfe && blockSwitching && transients[b][ch] && !longOnly;
                shortBlocks[b][ch] = shortBlock;
                ditherFlags[b][ch] = !isLfe && !shortBlock && !(b == 0 ? ch < channels && previousShort[ch]
                        : shortBlocks[b - 1][ch]);
                var out = coefficients[b][ch];
                transform.forward(windowed, shortBlock, out);
                for (var bin = 0; bin < 256; bin++) {
                    out[bin] = Math.max(-MAX_COEFFICIENT, Math.min(MAX_COEFFICIENT, out[bin]));
                }
                System.arraycopy(plane, start, past, 0, 256);
            }
            if (ch < channels) {
                previousShort[ch] = shortBlocks[blocks - 1][ch];
                firstDither[ch] = ditherFlags[0][ch];
            }
        }
    }

    /**
     * Returns the exponent of a coefficient: its number of leading zeros, at most 24.
     *
     * @param value the coefficient, below one in magnitude
     * @return the exponent
     */
    private static int exponentOf(float value) {
        return Math.min(24, 126 - (Float.floatToRawIntBits(value) >>> 23 & 0xFF));
    }

    /**
     * Runs the transient detector of A/52 section 8.2.2 on the 256 new samples of a block, with
     * the peak ratios scaled by {@link #transientRatio}.
     *
     * @param ch the channel
     * @param filtered the high-pass filtered samples of the block
     * @return whether the block has a transient
     */
    private boolean detectTransient(int ch, float[] filtered) {
        var quarters = segmentPeaks;
        for (var segment = 0; segment < 4; segment++) {
            quarters[4 + segment] = peak(filtered, 64 * segment, 64);
        }
        quarters[2] = Math.max(quarters[4], quarters[5]);
        quarters[3] = Math.max(quarters[6], quarters[7]);
        quarters[1] = Math.max(quarters[2], quarters[3]);
        var peaks = lastPeaks[ch];
        var detected = false;
        var overall = quarters[1];
        for (var level = 0; level < 3; level++) {
            var segments = 1 << level;
            var previous = peaks[level];
            for (var segment = 0; segment < segments; segment++) {
                var current = quarters[segments + segment];
                if (overall >= SILENCE && current * THRESHOLDS[level] > previous * transientRatio) {
                    detected = true;
                }
                previous = current;
            }
            peaks[level] = previous;
        }
        return detected;
    }

    /**
     * Returns the largest magnitude of a segment of a block of filtered samples.
     *
     * @param filtered the filtered samples of a block
     * @param from the first sample
     * @param length the number of samples
     * @return the peak
     */
    private static float peak(float[] filtered, int from, int length) {
        var peak = 0.0f;
        for (var n = from; n < from + length; n++) {
            peak = Math.max(peak, Math.abs(filtered[n]));
        }
        return peak;
    }

    /**
     * Runs the transient detector on every block of the frame for every full-bandwidth channel
     * that has one, filtering up to three channels at once so that their independent filter
     * recurrences overlap, and records the results in {@link #transients}.
     *
     * @param input the samples in coded order
     * @param offset the index of the first sample
     */
    private void detectTransients(float[][] input, int offset) {
        var detected = lfe ? coded - 1 : coded;
        for (var b = 0; b < blocks; b++) {
            var start = offset + 256 * b;
            for (var first = 0; first < detected; first += 3) {
                var second = Math.min(first + 1, detected - 1);
                var third = Math.min(first + 2, detected - 1);
                filterGroup(input[first], input[second], input[third], start,
                        filterState[first], second == first ? paddingState : filterState[second],
                        third == second ? paddingState : filterState[third]);
                for (var ch = first; ch <= third && ch < first + 3 && ch < detected; ch++) {
                    transients[b][ch] = detectTransient(ch, filteredGroup[ch - first]);
                }
            }
        }
    }

    /**
     * Filters 256 samples of three channels with the high-pass filter of the transient detector,
     * into {@link #filteredGroup}, advancing their filter states.
     *
     * @param planeA the samples of the first channel
     * @param planeB the samples of the second channel
     * @param planeC the samples of the third channel
     * @param start the index of the first sample
     * @param stateA the filter state of the first channel
     * @param stateB the filter state of the second channel
     * @param stateC the filter state of the third channel
     */
    private void filterGroup(float[] planeA, float[] planeB, float[] planeC, int start, float[] stateA, float[] stateB,
                             float[] stateC) {
        var b0 = highPass[0];
        var b1 = highPass[1];
        var b2 = highPass[2];
        var a1 = highPass[3];
        var a2 = highPass[4];
        var outA = filteredGroup[0];
        var outB = filteredGroup[1];
        var outC = filteredGroup[2];
        var xa1 = stateA[0];
        var xa2 = stateA[1];
        var ya1 = stateA[2];
        var ya2 = stateA[3];
        var xb1 = stateB[0];
        var xb2 = stateB[1];
        var yb1 = stateB[2];
        var yb2 = stateB[3];
        var xc1 = stateC[0];
        var xc2 = stateC[1];
        var yc1 = stateC[2];
        var yc2 = stateC[3];
        for (var n = 0; n < 256; n++) {
            var xa = planeA[start + n];
            var xb = planeB[start + n];
            var xc = planeC[start + n];
            var ya = b0 * xa + b1 * xa1 + b2 * xa2 - a1 * ya1 - a2 * ya2;
            var yb = b0 * xb + b1 * xb1 + b2 * xb2 - a1 * yb1 - a2 * yb2;
            var yc = b0 * xc + b1 * xc1 + b2 * xc2 - a1 * yc1 - a2 * yc2;
            xa2 = xa1;
            xa1 = xa;
            ya2 = ya1;
            ya1 = ya;
            xb2 = xb1;
            xb1 = xb;
            yb2 = yb1;
            yb1 = yb;
            xc2 = xc1;
            xc1 = xc;
            yc2 = yc1;
            yc1 = yc;
            outA[n] = ya;
            outB[n] = yb;
            outC[n] = yc;
        }
        stateA[0] = xa1;
        stateA[1] = xa2;
        stateA[2] = ya1;
        stateA[3] = ya2;
        stateB[0] = xb1;
        stateB[1] = xb2;
        stateB[2] = yb1;
        stateB[3] = yb2;
        stateC[0] = xc1;
        stateC[1] = xc2;
        stateC[2] = yc1;
        stateC[3] = yc2;
    }

    /**
     * Decides the coupling of every block and forms the coupling channel and the coordinates.
     *
     * <p>A block couples the full-bandwidth channels that use long transforms and that
     * {@link #selectMembers()} allows, when there are at least two of them; in E-AC-3 a frame
     * that cannot couple in block 0 does not couple at all. A block that couples another set of
     * channels than the block before it
     * carries a new coupling strategy and new coordinates for every coupled channel; otherwise the
     * coordinates of a channel are sent again when its band energy ratio drifts from the ratio in
     * effect by more than {@link #COORDINATE_DRIFT}, or when the phase flags change.
     */
    private void couple() {
        selectMembers();
        for (var b = 0; b < blocks; b++) {
            var count = 0;
            for (var ch = 0; ch < channels; ch++) {
                if (!shortBlocks[b][ch] && eligible[ch]) {
                    count++;
                }
            }
            var inUse = count >= 2 && (!enhanced || b == 0 || couplingInUse[0]);
            couplingInUse[b] = inUse;
            var changed = b == 0 || inUse != couplingInUse[b - 1];
            for (var ch = 0; ch < channels; ch++) {
                var member = inUse && !shortBlocks[b][ch] && eligible[ch];
                changed |= b > 0 && member != coupled[b - 1][ch];
                coupled[b][ch] = member;
                coordinatesSent[b][ch] = false;
            }
            couplingStrategy[b] = changed;
            if (!inUse) {
                continue;
            }
            var phaseChanged = false;
            if (acmod == 2 && !ecpl) {
                var left = coefficients[b][0];
                var right = coefficients[b][1];
                for (var band = 0; band < couplingBands; band++) {
                    var correlation = 0.0;
                    for (var bin = couplingBandStart[band]; bin < couplingBandStart[band + 1]; bin++) {
                        correlation += (double) left[bin] * right[bin];
                    }
                    candidatePhase[band] = correlation < 0;
                    phaseChanged |= !changed && candidatePhase[band] != currentPhase[band];
                }
                if (changed || phaseChanged) {
                    System.arraycopy(candidatePhase, 0, currentPhase, 0, MAX_BANDS);
                }
            }
            System.arraycopy(currentPhase, 0, phaseFlags[b], 0, MAX_BANDS);
            formCouplingChannel(b, count);
            measureBands(b);
            for (var ch = 0; ch < channels; ch++) {
                if (!coupled[b][ch]) {
                    continue;
                }
                var send = changed || phaseChanged;
                if (!send) {
                    var current = currentCoordinates[ch];
                    var candidate = candidates[ch];
                    for (var band = 0; band < couplingBands && !send; band++) {
                        var a = candidate[band];
                        var c = current[band];
                        var ratio = (a * a + 1e-12f) / (c * c + 1e-12f);
                        send = ratio > COORDINATE_DRIFT || ratio < 1 / COORDINATE_DRIFT;
                    }
                }
                if (send) {
                    coordinatesSent[b][ch] = true;
                    quantizeCoordinates(b, ch);
                }
                System.arraycopy(currentCoordinates[ch], 0, blockCoordinates[b][ch], 0, couplingBands);
            }
        }
    }

    /**
     * Decides which full-bandwidth channels may be coupled in the frame.
     *
     * <p>For every block with two or more long-transform channels, the coupling channel of all of
     * them is formed and each channel is rebuilt from it with energy-preserving coordinates, as
     * the decoder would. A channel is kept out of coupling when its rebuilt coupling region, summed
     * over the frame, misses its own by more than {@link #MEMBER_QUALITY} of its energy, which
     * means it carries content the others lack, or when that error plus the
     * {@link #COORDINATE_ERROR} of its coordinates exceeds the quantization error the channel had
     * in the previous frame, which means coupling would add more noise than the bits it saves can
     * remove.
     */
    private void selectMembers() {
        Arrays.fill(memberEnergy, 0);
        Arrays.fill(memberError, 0);
        for (var b = 0; b < blocks; b++) {
            var count = 0;
            for (var ch = 0; ch < channels; ch++) {
                coupled[b][ch] = !shortBlocks[b][ch];
                count += coupled[b][ch] ? 1 : 0;
            }
            if (count < 2) {
                continue;
            }
            if (acmod == 2 && !ecpl) {
                var left = coefficients[b][0];
                var right = coefficients[b][1];
                for (var band = 0; band < couplingBands; band++) {
                    var correlation = 0.0;
                    for (var bin = couplingBandStart[band]; bin < couplingBandStart[band + 1]; bin++) {
                        correlation += (double) left[bin] * right[bin];
                    }
                    phaseFlags[b][band] = correlation < 0;
                }
            }
            formCouplingChannel(b, count);
            var couplingChannel = coefficients[b][cpl];
            for (var band = 0; band < couplingBands; band++) {
                var couplingPower = 0.0;
                for (var bin = couplingBandStart[band]; bin < couplingBandStart[band + 1]; bin++) {
                    couplingPower += (double) couplingChannel[bin] * couplingChannel[bin];
                }
                for (var ch = 0; ch < channels; ch++) {
                    if (!coupled[b][ch]) {
                        continue;
                    }
                    var source = coefficients[b][ch];
                    var sign = acmod == 2 && ch == 1 && phaseFlags[b][band] ? -1.0 : 1.0;
                    var power = 0.0;
                    var cross = 0.0;
                    for (var bin = couplingBandStart[band]; bin < couplingBandStart[band + 1]; bin++) {
                        power += (double) source[bin] * source[bin];
                        cross += (double) source[bin] * couplingChannel[bin] * sign;
                    }
                    memberEnergy[ch] += power;
                    if (couplingPower > 0) {
                        memberError[ch] += 2 * (power - Math.sqrt(power / couplingPower) * cross);
                    } else {
                        memberError[ch] += power;
                    }
                }
            }
        }
        for (var ch = 0; ch < channels; ch++) {
            eligible[ch] = memberError[ch] <= memberEnergy[ch] * MEMBER_QUALITY
                    && memberError[ch] + memberEnergy[ch] * COORDINATE_ERROR <= previousNoise[ch] * NOISE_RATIO;
        }
    }

    /**
     * Forms the coupling channel of a block: the average of the coupled channels, with the right
     * channel of a 2/0 program sign-flipped in the bands whose phase flag is set.
     *
     * @param b the block
     * @param count the number of coupled channels
     */
    private void formCouplingChannel(int b, int count) {
        var target = coefficients[b][cpl];
        Arrays.fill(target, 0);
        var scale = 1.0f / count;
        for (var ch = 0; ch < channels; ch++) {
            if (!coupled[b][ch]) {
                continue;
            }
            var source = coefficients[b][ch];
            for (var band = 0; band < couplingBands; band++) {
                var sign = acmod == 2 && ch == 1 && phaseFlags[b][band] ? -scale : scale;
                for (var bin = couplingBandStart[band]; bin < couplingBandStart[band + 1]; bin++) {
                    target[bin] += source[bin] * sign;
                }
            }
        }
        if (ecpl) {
            fitAmplitudes(b);
        }
    }

    /**
     * Scales each band of the enhanced coupling channel of a block so that no coupled channel
     * needs an amplitude above one, the largest an enhanced coupling amplitude code carries.
     *
     * @param b the block
     */
    private void fitAmplitudes(int b) {
        var target = coefficients[b][cpl];
        for (var band = 0; band < couplingBands; band++) {
            var couplingPower = 0.0;
            for (var bin = couplingBandStart[band]; bin < couplingBandStart[band + 1]; bin++) {
                couplingPower += (double) target[bin] * target[bin];
            }
            var largest = 0.0;
            for (var ch = 0; ch < channels; ch++) {
                if (!coupled[b][ch]) {
                    continue;
                }
                var source = coefficients[b][ch];
                var power = 0.0;
                for (var bin = couplingBandStart[band]; bin < couplingBandStart[band + 1]; bin++) {
                    power += (double) source[bin] * source[bin];
                }
                largest = Math.max(largest, power);
            }
            if (couplingPower > 0 && largest > couplingPower) {
                var gain = (float) Math.sqrt(largest / couplingPower);
                for (var bin = couplingBandStart[band]; bin < couplingBandStart[band + 1]; bin++) {
                    target[bin] *= gain;
                }
            }
        }
    }

    /**
     * Computes the band energies of the coupled channels and the coupling channel of a block, and
     * the quantized coordinate each coupled channel would get from them.
     *
     * @param b the block
     */
    private void measureBands(int b) {
        var couplingChannel = coefficients[b][cpl];
        var couplingPower = bandEnergy[channels];
        for (var band = 0; band < couplingBands; band++) {
            var sum = 0.0;
            for (var bin = couplingBandStart[band]; bin < couplingBandStart[band + 1]; bin++) {
                sum += (double) couplingChannel[bin] * couplingChannel[bin];
            }
            couplingPower[band] = sum;
        }
        for (var ch = 0; ch < channels; ch++) {
            if (!coupled[b][ch]) {
                continue;
            }
            var source = coefficients[b][ch];
            var power = bandEnergy[ch];
            var candidate = candidates[ch];
            for (var band = 0; band < couplingBands; band++) {
                var sum = 0.0;
                for (var bin = couplingBandStart[band]; bin < couplingBandStart[band + 1]; bin++) {
                    sum += (double) source[bin] * source[bin];
                }
                power[band] = sum;
                if (ecpl) {
                    var value = couplingPower[band] > 0 ? (float) Math.sqrt(sum / couplingPower[band]) : 0;
                    candidate[band] = Math.min(value, 1);
                } else {
                    var value = couplingPower[band] > 0 ? (float) (Math.sqrt(sum / couplingPower[band]) / 8) : 0;
                    candidate[band] = Math.min(value, 0.96875f);
                }
            }
        }
    }

    /**
     * Quantizes the candidate coordinates of a channel into the coordinate codes of a block
     * (A/52 section 7.4.3) and makes them the coordinates in effect.
     *
     * @param b the block
     * @param ch the channel
     */
    private void quantizeCoordinates(int b, int ch) {
        if (ecpl) {
            quantizeAmplitudes(b, ch);
            return;
        }
        var candidate = candidates[ch];
        var smallest = 24;
        for (var band = 0; band < couplingBands; band++) {
            smallest = Math.min(smallest, leadingZeros(candidate[band]));
        }
        var master = Math.min(3, smallest / 3);
        coordinateMaster[b][ch] = master;
        var exps = coordinateExponents[b][ch];
        var mants = coordinateMantissas[b][ch];
        var current = currentCoordinates[ch];
        var pow = Ac3Tables.POW2_NEG;
        for (var band = 0; band < couplingBands; band++) {
            var value = candidate[band];
            var exponent = leadingZeros(value) - 3 * master;
            int mantissa;
            if (exponent >= 15) {
                exponent = 15;
                mantissa = Math.min(15, Math.round(value * (1 << (15 + 3 * master)) * 16));
            } else {
                mantissa = Math.round(value * (1 << (exponent + 3 * master)) * 32) - 16;
                if (mantissa >= 16) {
                    if (exponent > 0) {
                        exponent--;
                        mantissa = 0;
                    } else {
                        mantissa = 15;
                    }
                }
                mantissa = Math.max(0, mantissa);
            }
            exps[band] = exponent;
            mants[band] = mantissa;
            var fraction = exponent == 15 ? mantissa / 16.0f : (mantissa + 16) / 32.0f;
            current[band] = fraction * pow[exponent + 3 * master];
        }
    }

    /**
     * Quantizes the candidate amplitudes of a channel into the enhanced coupling amplitude codes of
     * a block (ETSI TS 102 366 table E.3.10), each to the code nearest on a logarithmic scale, and
     * makes them the amplitudes in effect.
     *
     * @param b the block
     * @param ch the channel
     */
    private void quantizeAmplitudes(int b, int ch) {
        var candidate = candidates[ch];
        var codes = coordinateMantissas[b][ch];
        var current = currentCoordinates[ch];
        for (var band = 0; band < couplingBands; band++) {
            var value = candidate[band];
            var best = 31;
            if (value > 0) {
                best = 0;
                var bestDistance = Double.MAX_VALUE;
                for (var code = 0; code < 31; code++) {
                    var distance = Math.abs(StrictMath.log(value / AMPLITUDES[code]));
                    if (distance < bestDistance) {
                        bestDistance = distance;
                        best = code;
                    }
                }
                // silence is nearer than the smallest amplitude below half of it
                if (value < AMPLITUDES[30] / 2) {
                    best = 31;
                }
            }
            codes[band] = best;
            current[band] = AMPLITUDES[best];
        }
    }

    /**
     * The amplitude of each enhanced coupling amplitude code, the mantissa of
     * {@code ecplampmanttab[]} over 32 times 2 to the minus exponent of {@code ecplampexptab[]}, and
     * zero for code 31.
     */
    private static final float[] AMPLITUDES = amplitudes();

    /**
     * Builds {@link #AMPLITUDES}.
     *
     * @return the amplitudes
     */
    private static float[] amplitudes() {
        var values = new float[32];
        for (var code = 0; code < 31; code++) {
            values[code] = Ac3Tables.ECPL_AMP_MANTISSA[code] / 32.0f * Ac3Tables.POW2_NEG[Ac3Tables.ECPL_AMP_EXPONENT[code]];
        }
        return values;
    }

    /**
     * Returns the number of leading zeros of a coordinate: the smallest {@code e} with
     * {@code value * 2^e >= 0.5}, at most 24.
     *
     * @param value the coordinate, from 0 to below 1
     * @return the count
     */
    private static int leadingZeros(float value) {
        if (value < 0x1p-25f) {
            return 24;
        }
        return Math.min(24, -Math.getExponent(value) - 1);
    }

    /**
     * Returns the number of rematrixing bands of a block (A/52 table 5.15).
     *
     * @param b the block
     * @return the band count
     */
    private int rematrixBandCount(int b) {
        if (!couplingInUse[b]) {
            return spx == null || spx.beginCode >= 2 ? 4 : 3;
        }
        if (couplingBegin == 0) {
            return 2;
        }
        return couplingBegin <= 2 ? 3 : 4;
    }

    /**
     * Chooses the rematrixing flags of each 2/0 block (A/52 section 7.5.3): a band codes the sum
     * and difference when the smaller of their energies is below the smaller channel energy.
     */
    private void chooseRematrixing() {
        for (var b = 0; b < blocks; b++) {
            var flags = rematrix[b];
            Arrays.fill(flags, false);
            var bands = rematrixBandCount(b);
            rematrixBands[b] = bands;
            if (shortBlocks[b][0] != shortBlocks[b][1]) {
                continue;
            }
            var limit = couplingInUse[b] ? Math.min(channelEnd, couplingStart) : channelEnd;
            var left = coefficients[b][0];
            var right = coefficients[b][1];
            for (var band = 0; band < bands; band++) {
                var from = band == 0 ? 13 : band == 1 ? 25 : band == 2 ? 37 : 61;
                var to = Math.min(band == 0 ? 25 : band == 1 ? 37 : band == 2 ? 61 : 253, limit);
                double l = 0;
                double r = 0;
                double sum = 0;
                double difference = 0;
                for (var bin = from; bin < to; bin++) {
                    var a = left[bin];
                    var c = right[bin];
                    l += a * a;
                    r += c * c;
                    var s = 0.5 * (a + c);
                    var d = 0.5 * (a - c);
                    sum += s * s;
                    difference += d * d;
                }
                if (Math.min(sum, difference) < Math.min(l, r)) {
                    flags[band] = true;
                    for (var bin = from; bin < to; bin++) {
                        var a = left[bin];
                        var c = right[bin];
                        left[bin] = 0.5f * (a + c);
                        right[bin] = 0.5f * (a - c);
                    }
                }
            }
        }
    }

    /**
     * Records the coded range of every exponent set and extracts the raw exponents.
     */
    private void extractExponents() {
        for (var b = 0; b < blocks; b++) {
            for (var ch = 0; ch < coded; ch++) {
                var isLfe = lfe && ch == coded - 1;
                var end = isLfe ? 7 : ch < channels && coupled[b][ch] && couplingInUse[b] ? couplingStart : channelEnd;
                endMantissa[b][ch] = end;
                var raw = rawExponents[b][ch];
                var values = coefficients[b][ch];
                for (var bin = 0; bin < end; bin++) {
                    raw[bin] = exponentOf(values[bin]);
                }
            }
            endMantissa[b][cpl] = couplingInUse[b] ? couplingEnd : 0;
            if (couplingInUse[b]) {
                var raw = rawExponents[b][cpl];
                var values = coefficients[b][cpl];
                for (var bin = couplingStart; bin < couplingEnd; bin++) {
                    raw[bin] = exponentOf(values[bin]);
                }
            }
        }
    }

    /**
     * Returns whether an exponent set is coded in a block.
     *
     * @param b the block
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @return whether the set is present
     */
    private boolean present(int b, int slot) {
        return slot != cpl || couplingInUse[b];
    }

    /**
     * Returns whether an exponent set must carry new exponents in a block: the first block of the
     * frame, a change of transform length or coded range, and for the coupling channel the first
     * block of a coupling strategy.
     *
     * @param b the block
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @return whether the exponents must be new
     */
    private boolean forcedNew(int b, int slot) {
        if (b == 0) {
            return true;
        }
        if (slot == cpl) {
            return couplingStrategy[b] || !couplingInUse[b - 1];
        }
        if (endMantissa[b][slot] != endMantissa[b - 1][slot]) {
            return true;
        }
        return slot < channels && shortBlocks[b][slot] != shortBlocks[b - 1][slot];
    }

    /**
     * Searches the exponent strategies of the frame by dynamic programming over the blocks, under
     * each candidate dB per bit code at once, and for six-block E-AC-3 frames decides between the
     * per-block and the frame-based strategy syntax; {@link #applyStrategies(int)} then codes the
     * exponents of one code's choice.
     */
    private void searchStrategies() {
        var slots = coded + 1;
        var freeCost = strategySyntaxCost[0];
        var tableCost = strategySyntaxCost[1];
        Arrays.fill(freeCost, 0);
        Arrays.fill(tableCost, 0);
        var tableValid = enhanced && blocks == 6;
        for (var slot = 0; slot < slots; slot++) {
            if (slot == cpl && !coupling) {
                continue;
            }
            var isLfe = lfe && slot == coded - 1;
            for (var c = codeFrom; c < codeTo; c++) {
                for (var first = 0; first < blocks; first++) {
                    for (var last = first + 1; last <= blocks; last++) {
                        Arrays.fill(runCost[c][first][last], Long.MAX_VALUE);
                    }
                }
            }
            for (var first = 0; first < blocks; first++) {
                Arrays.fill(costedStrategies[first], 0);
            }
            var cuts = isLfe ? allCuts() : initialCuts(slot);
            solveRuns(slot, isLfe, cuts);
            while (!isLfe) {
                var grown = screenSplits(slot, cuts);
                if (grown == cuts) {
                    break;
                }
                cuts = grown;
                solveRuns(slot, isLfe, cuts);
            }
            for (var c = codeFrom; c < codeTo; c++) {
                var key = 0L;
                var last = blocks;
                while (last > 0) {
                    var first = bestFirst[c][slot][last];
                    if (first < 0) {
                        last--;
                        continue;
                    }
                    key = key << 6 | first << 3 | bestStrategy[c][slot][last];
                    last = first;
                }
                chainKeys[c][slot] = key;
            }
            if (tableValid && !isLfe) {
                for (var c = codeFrom; c < codeTo; c++) {
                    var bestTable = Long.MAX_VALUE;
                    var bestPattern = -1;
                    for (var code = 0; code < 32; code++) {
                        var total = patternCost(c, slot, Ac3Tables.FRAME_EXPONENT_STRATEGIES[code]);
                        if (total < bestTable) {
                            bestTable = total;
                            bestPattern = code;
                        }
                    }
                    if (bestPattern < 0) {
                        tableValid = false;
                        break;
                    }
                    frameStrategyCodes[c][slot] = bestPattern;
                    tableCost[c] += bestTable + 5 * 6;
                    var blocksPresent = 0;
                    for (var b = 0; b < 6; b++) {
                        blocksPresent += present(b, slot) ? 1 : 0;
                    }
                    freeCost[c] += bestCost[c][blocks] + 2 * 6 * blocksPresent;
                }
            }
        }
        for (var c = codeFrom; c < codeTo; c++) {
            useFrameStrategies[c] = tableValid && tableCost[c] < freeCost[c];
        }
    }

    /**
     * Returns the set of run boundaries that includes every block boundary.
     *
     * @return the boundaries, one bit per block boundary from 0 to {@link #blocks}
     */
    private int allCuts() {
        return (1 << blocks + 1) - 1;
    }

    /**
     * Returns the run boundaries an exponent set always has: the frame's first and last boundary,
     * the boundaries no run may cross, and the boundaries next to an absent set.
     *
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @return the boundaries, one bit per block boundary from 0 to {@link #blocks}
     */
    private int initialCuts(int slot) {
        var cuts = 1 | 1 << blocks;
        for (var b = 1; b < blocks; b++) {
            if (forcedNew(b, slot) || !present(b - 1, slot) || !present(b, slot)) {
                cuts |= 1 << b;
            }
        }
        return cuts;
    }

    /**
     * Finds the cheapest cover of the blocks of an exponent set by runs of shared exponents that
     * start and end at the given boundaries, under each candidate dB per bit code, costing the
     * runs not costed yet.
     *
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @param isLfe whether the slot is the LFE channel
     * @param cuts the allowed run boundaries, one bit per block boundary
     */
    private void solveRuns(int slot, boolean isLfe, int cuts) {
        for (var c = codeFrom; c < codeTo; c++) {
            bestCost[c][0] = 0;
        }
        for (var last = 1; last <= blocks; last++) {
            if (!present(last - 1, slot)) {
                for (var c = codeFrom; c < codeTo; c++) {
                    bestCost[c][last] = bestCost[c][last - 1];
                    bestFirst[c][slot][last] = -1;
                }
                continue;
            }
            for (var c = codeFrom; c < codeTo; c++) {
                bestCost[c][last] = Long.MAX_VALUE;
            }
            if ((cuts >> last & 1) == 0) {
                continue;
            }
            var start = slot == cpl ? couplingStart : 0;
            var end = endMantissa[last - 1][slot];
            System.arraycopy(rawExponents[last - 1][slot], start, runMinimum, start, end - start);
            for (var first = last - 1; first >= 0; first--) {
                if (!present(first, slot)) {
                    break;
                }
                if (first < last - 1 && forcedNew(first + 1, slot)) {
                    break;
                }
                if (first < last - 1) {
                    var raw = rawExponents[first][slot];
                    for (var bin = start; bin < end; bin++) {
                        runMinimum[bin] = Math.min(runMinimum[bin], raw[bin]);
                    }
                }
                if ((cuts >> first & 1) == 0) {
                    continue;
                }
                var costed = costedStrategies[first][last];
                if (costed == 0) {
                    var strategies = isLfe ? 1 : enhanced && slot < channels && coupled[first][slot] && couplingInUse[first] ? 2 : 3;
                    costed = costRuns(slot, first, last, strategies);
                    costedStrategies[first][last] = costed;
                }
                for (var c = codeFrom; c < codeTo; c++) {
                    for (var strategy = 1; strategy <= costed; strategy++) {
                        var total = bestCost[c][first] + runCost[c][first][last][strategy];
                        if (total < bestCost[c][last]) {
                            bestCost[c][last] = total;
                            bestFirst[c][slot][last] = first;
                            bestStrategy[c][slot][last] = strategy;
                        }
                    }
                }
            }
        }
    }

    /**
     * Screens the runs of the cheapest cover under each candidate dB per bit code for splits that
     * could lower the cost, and adds the split blocks to the run boundaries.
     *
     * <p>A run splits at a block when the cost of its two halves, with the exponents each half
     * would carry under the same strategy as the run and the mantissas costed under the half's own
     * masking curve, is below the cost of the run: the halves can then cost less than the run.
     *
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @param cuts the current run boundaries
     * @return the run boundaries with the blocks worth a split
     */
    private int screenSplits(int slot, int cuts) {
        var grown = cuts;
        var screened = 0L;
        for (var c = codeFrom; c < codeTo; c++) {
            var runs = 0L;
            var last = blocks;
            while (last > 0) {
                var first = bestFirst[c][slot][last];
                if (first < 0) {
                    last--;
                    continue;
                }
                runs |= 1L << first * 7 + last;
                last = first;
            }
            chainRuns[c] = runs;
            screened |= runs;
        }
        for (var first = 0; first < blocks; first++) {
            for (var last = first + 2; last <= blocks; last++) {
                if ((screened >> first * 7 + last & 1) != 0) {
                    grown |= splitBlocks(slot, first, last, cuts);
                }
            }
        }
        return grown;
    }

    /**
     * Returns the blocks at which a run could split to lower its cost under the candidate dB per
     * bit codes whose cheapest cover contains it.
     *
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @param first the first block of the run
     * @param last one past the last block of the run
     * @param cuts the current run boundaries
     * @return the split blocks, one bit per block boundary
     */
    private int splitBlocks(int slot, int first, int last, int cuts) {
        var start = slot == cpl ? couplingStart : 0;
        var end = endMantissa[first][slot];
        var snr = offsetValue(referenceOffset);
        var minimum = splitMinimum;
        System.arraycopy(rawExponents[first][slot], start, minimum, start, end - start);
        for (var m = first + 1; m < last; m++) {
            if ((cuts >> m & 1) == 0) {
                splitMantissa(slot, start, end, minimum, snr, splitFirstCost, m);
            }
            if (m < last - 1) {
                var raw = rawExponents[m][slot];
                for (var bin = start; bin < end; bin++) {
                    minimum[bin] = Math.min(minimum[bin], raw[bin]);
                }
            }
        }
        System.arraycopy(rawExponents[last - 1][slot], start, minimum, start, end - start);
        for (var m = last - 1; m > first; m--) {
            if ((cuts >> m & 1) == 0) {
                splitMantissa(slot, start, end, minimum, snr, splitLastCost, m);
            }
            if (m > first + 1) {
                var raw = rawExponents[m - 1][slot];
                for (var bin = start; bin < end; bin++) {
                    minimum[bin] = Math.min(minimum[bin], raw[bin]);
                }
            }
        }
        var costed = costedStrategies[first][last];
        var length = last - first;
        var syntax = slot < channels ? 2 + (coupled[first][slot] && couplingInUse[first] ? 0 : 6) : 0;
        var bits = splitBits;
        for (var strategy = 1; strategy <= costed; strategy++) {
            bits[strategy] = 4 + 7 * groupCount(slot, start, end, strategy) + syntax;
        }
        var found = 0;
        for (var c = codeFrom; c < codeTo; c++) {
            if ((chainRuns[c] >> first * 7 + last & 1) == 0) {
                continue;
            }
            var cost = runCost[c][first][last];
            var base = cost[1] - 6L * bits[1];
            var penalty = splitPenalty;
            for (var strategy = 1; strategy <= costed; strategy++) {
                penalty[strategy] = (cost[strategy] - 6L * bits[strategy] - base) / (double) length;
            }
            var parent = cost[bestStrategy[c][slot][last]];
            var firstCost = splitFirstCost[c - codeFrom];
            var lastCost = splitLastCost[c - codeFrom];
            for (var m = first + 1; m < last; m++) {
                if ((cuts >> m & 1) != 0) {
                    continue;
                }
                var a = Double.MAX_VALUE;
                var z = Double.MAX_VALUE;
                for (var strategy = 1; strategy <= costed; strategy++) {
                    a = Math.min(a, 6.0 * bits[strategy] + (m - first) * (firstCost[m] + penalty[strategy]));
                    z = Math.min(z, 6.0 * bits[strategy] + (last - m) * (lastCost[m] + penalty[strategy]));
                }
                if (a + z < parent) {
                    found |= 1 << m;
                }
            }
        }
        return found;
    }

    /**
     * Costs the D15 exponents of a half of a split under the masking curve of the half, for the
     * first and the last candidate dB per bit code.
     *
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @param start the first mantissa of the set
     * @param end one past the last mantissa of the set
     * @param minimum the smallest raw exponents of the half
     * @param snr the SNR offset in the units of the masking curve
     * @param costs receives, at index {@code m}, the cost of the mantissas of one block in sixths of
     * a bit under the first costed code in row 0 and under the last in row 1
     * @param m the split block
     */
    private void splitMantissa(int slot, int start, int end, int[] minimum, int snr, long[][] costs, int m) {
        shareMinimum(slot, end, 1, minimum, candidateExponents);
        allocation.spread(candidateExponents, start, end, candidateParameters[0], fastGain,
                slot == cpl ? fastLeak : 0, slot == cpl ? slowLeak : 0);
        for (var c = codeFrom; c < codeTo; c++) {
            allocation.finish(candidateParameters[c], candidateMasks[c]);
        }
        ExponentRuns.tallyPair(candidateExponents, start, end, candidateMasks[codeFrom],
                candidateMasks[codeTo - 1], snr, floor, MANTISSA_PADDED, pairSums);
        costs[0][m] = pairSums[0];
        costs[1][m] = pairSums[1];
    }

    /**
     * Returns the number of 7-bit exponent groups of a set under a strategy.
     *
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @param start the first mantissa of the set
     * @param end one past the last mantissa of the set
     * @param strategy the strategy: 1 D15, 2 D25, 3 D45
     * @return the number of groups
     */
    private int groupCount(int slot, int start, int end, int strategy) {
        var groupSize = 1 << (strategy - 1);
        if (slot == cpl) {
            return (end - start) / (3 * groupSize);
        }
        if (end == 7) {
            return 2;
        }
        return (end - 1 + 3 * groupSize - 3) / (3 * groupSize);
    }

    /**
     * Returns the cost, in sixths of a bit, of coding an exponent set with the strategies of a
     * frame exponent strategy code, or {@link Long#MAX_VALUE} when the pattern reuses exponents
     * where new ones are required.
     *
     * @param c the index of the dB per bit code in {@link #DB_PER_BIT_CODES}
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @param pattern the strategy of each block (A/52 Annex E table E2.10)
     * @return the cost
     */
    private long patternCost(int c, int slot, int[] pattern) {
        var total = 0L;
        var b = 0;
        while (b < 6) {
            if (!present(b, slot)) {
                b++;
                continue;
            }
            if (pattern[b] == 0) {
                return Long.MAX_VALUE;
            }
            var end = b + 1;
            while (end < 6 && present(end, slot) && pattern[end] == 0) {
                end++;
            }
            var cost = runCost[c][b][end][pattern[b]];
            if (cost == Long.MAX_VALUE) {
                return Long.MAX_VALUE;
            }
            total += cost;
            b = end;
        }
        return total;
    }

    /**
     * Returns whether the search chose the same exponent strategies under two candidate dB per bit
     * codes, so that the exponents coded under one are the exponents of the other.
     *
     * @param a the index of the first code in {@link #DB_PER_BIT_CODES}
     * @param b the index of the second code
     * @return whether the strategies are the same
     */
    private boolean sameStrategies(int a, int b) {
        if (a == b) {
            return true;
        }
        if (useFrameStrategies[a] != useFrameStrategies[b]) {
            return false;
        }
        for (var slot = 0; slot <= coded; slot++) {
            if (slot == cpl && !coupling) {
                continue;
            }
            var frameBased = useFrameStrategies[a] && !(lfe && slot == coded - 1);
            if (frameBased ? frameStrategyCodes[a][slot] != frameStrategyCodes[b][slot]
                    : chainKeys[a][slot] != chainKeys[b][slot]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Codes the exponents of every exponent set with the strategies the search chose under one dB
     * per bit code.
     *
     * @param c the index of the code in {@link #DB_PER_BIT_CODES}
     */
    private void applyStrategies(int c) {
        frameStrategies = useFrameStrategies[c];
        System.arraycopy(frameStrategyCodes[c], 0, appliedFrameStrategyCodes, 0, coded + 1);
        for (var slot = 0; slot <= coded; slot++) {
            if (slot == cpl && !coupling) {
                continue;
            }
            if (frameStrategies && !(lfe && slot == coded - 1)) {
                var pattern = Ac3Tables.FRAME_EXPONENT_STRATEGIES[frameStrategyCodes[c][slot]];
                var b = 0;
                while (b < 6) {
                    if (!present(b, slot)) {
                        strategies[b][slot] = 0;
                        b++;
                        continue;
                    }
                    var end = b + 1;
                    while (end < 6 && present(end, slot) && pattern[end] == 0) {
                        end++;
                    }
                    codeGroup(slot, b, end, pattern[b]);
                    b = end;
                }
                continue;
            }
            var last = blocks;
            while (last > 0) {
                var first = bestFirst[c][slot][last];
                if (first < 0) {
                    strategies[last - 1][slot] = 0;
                    last--;
                    continue;
                }
                codeGroup(slot, first, last, bestStrategy[c][slot][last]);
                last = first;
            }
        }
    }

    /**
     * Costs a run of blocks with shared exponents under each strategy and each candidate dB per
     * bit code, in sixths of a bit, into {@link #runCost}: the exponent bits plus the mantissa bits
     * the shared exponents cost at the reference SNR offset in every block of the run.
     *
     * <p>The run's smallest raw exponents are in {@link #runMinimum}. The masking curve of the D15
     * exponents prices the mantissas of every strategy: the coarser strategies raise a few
     * exponents' power and so their own masking slightly, which the estimate leaves out. The fast
     * search stops at the first strategy that costs no less than the finer one before it under
     * every code.
     *
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @param first the first block of the run
     * @param last one past the last block of the run
     * @param strategies the strategies to cost, from D15: 1, 2 or 3
     * @return the number of strategies costed, from D15
     */
    private int costRuns(int slot, int first, int last, int strategies) {
        var start = slot == cpl ? couplingStart : 0;
        var end = endMantissa[first][slot];
        var snr = offsetValue(referenceOffset);
        for (var strategy = 1; strategy <= strategies; strategy++) {
            var groups = shareMinimum(slot, end, strategy, runMinimum, candidateExponents);
            var exponentBits = 4 + 7 * groups;
            if (slot < channels) {
                exponentBits += 2 + (coupled[first][slot] && couplingInUse[first] ? 0 : 6);
            }
            if (strategy == 1) {
                allocation.spread(candidateExponents, start, end, candidateParameters[0], fastGain,
                        slot == cpl ? fastLeak : 0, slot == cpl ? slowLeak : 0);
                for (var c = codeFrom; c < codeTo; c++) {
                    allocation.finish(candidateParameters[c], candidateMasks[c]);
                }
            }
            var coarserPays = false;
            ExponentRuns.tallyPair(candidateExponents, start, end, candidateMasks[codeFrom],
                    candidateMasks[codeTo - 1], snr, floor, MANTISSA_PADDED, pairSums);
            for (var c = codeFrom; c < codeTo; c++) {
                var mantissa = pairSums[c - codeFrom];
                var cost = 6L * exponentBits + (long) (last - first) * mantissa;
                runCost[c][first][last][strategy] = cost;
                coarserPays |= strategy == 1 || cost < runCost[c][first][last][strategy - 1];
            }
            if (fastSearch && !coarserPays) {
                return strategy;
            }
        }
        return strategies;
    }

    /**
     * Computes the exponents a run of blocks shares: the smallest raw exponent of each mantissa
     * over the run, shared within the groups of the strategy and limited to the differences the
     * code can carry.
     *
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @param first the first block of the run
     * @param last one past the last block of the run
     * @param strategy the strategy: 1 D15, 2 D25, 3 D45
     * @param decoded receives the exponents the decoder reconstructs, by mantissa
     * @return the number of 7-bit groups
     */
    private int shareExponents(int slot, int first, int last, int strategy, int[] decoded) {
        var start = slot == cpl ? couplingStart : 0;
        var end = endMantissa[first][slot];
        var minimum = groupMinimum;
        Arrays.fill(minimum, 24);
        for (var b = first; b < last; b++) {
            var raw = rawExponents[b][slot];
            for (var bin = start; bin < end; bin++) {
                minimum[bin] = Math.min(minimum[bin], raw[bin]);
            }
        }
        return shareMinimum(slot, end, strategy, minimum, decoded);
    }

    /**
     * Shares the smallest exponents of a run within the groups of a strategy and limits them to
     * the differences the code can carry, leaving the coded values in {@link #groupShared}.
     *
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @param end one past the last mantissa of the set
     * @param strategy the strategy: 1 D15, 2 D25, 3 D45
     * @param minimum the smallest raw exponent of each mantissa over the run
     * @param decoded receives the exponents the decoder reconstructs, by mantissa
     * @return the number of 7-bit groups
     */
    private int shareMinimum(int slot, int end, int strategy, int[] minimum, int[] decoded) {
        var groupSize = 1 << (strategy - 1);
        var start = slot == cpl ? couplingStart : 0;
        int groups;
        if (slot == cpl) {
            groups = (end - start) / (3 * groupSize);
        } else if (end == 7) {
            groups = 2;
        } else {
            groups = (end - 1 + 3 * groupSize - 3) / (3 * groupSize);
        }
        var values = groups * 3;
        var shared = groupShared;
        var base = slot == cpl ? start : 1;
        var full = Math.min(values, (end - base) / groupSize);
        if (groupSize == 1) {
            for (var v = 0; v < full; v++) {
                shared[v + 1] = minimum[base + v];
            }
        } else if (groupSize == 2) {
            for (var v = 0; v < full; v++) {
                var bin = base + 2 * v;
                shared[v + 1] = Math.min(minimum[bin], minimum[bin + 1]);
            }
        } else {
            for (var v = 0; v < full; v++) {
                var bin = base + 4 * v;
                shared[v + 1] = Math.min(Math.min(minimum[bin], minimum[bin + 1]),
                        Math.min(minimum[bin + 2], minimum[bin + 3]));
            }
        }
        for (var v = full; v < values; v++) {
            var smallest = 24;
            for (var j = 0; j < groupSize; j++) {
                var bin = base + v * groupSize + j;
                if (bin < end) {
                    smallest = Math.min(smallest, minimum[bin]);
                }
            }
            shared[v + 1] = smallest;
        }
        if (slot == cpl) {
            limitDifferences(shared, 1, values);
            shared[0] = Math.min(30, shared[1] & ~1);
        } else {
            shared[0] = Math.min(15, minimum[0]);
            limitDifferences(shared, 0, values);
        }
        if (slot != cpl) {
            decoded[0] = shared[0];
        }
        var top = Math.min(256, base + values * groupSize);
        if (groupSize == 1) {
            System.arraycopy(shared, 1, decoded, base, top - base);
        } else {
            var shift = strategy - 1;
            for (var offset = 0; offset < top - base; offset++) {
                decoded[base + offset] = shared[1 + (offset >> shift)];
            }
        }
        return groups;
    }

    /**
     * Lowers a run of exponents until neighbors differ by at most 2: after the call,
     * {@code values[v]} is the smallest {@code values[u] + 2 * |u - v|} over the run, the largest
     * exponents that do not exceed the input and that differential coding with the deltas -2 to 2
     * can carry.
     *
     * @implNote This implementation computes the limit coming from the lower indices as a running
     * minimum of {@code values[u] - 2u}, plus {@code 2v}, and the limit coming from the higher
     * indices as a running minimum of {@code values[u] + 2u}, minus {@code 2v}, and takes the smaller:
     * the same values as relaxing each exponent against its lowered neighbor in two passes. The two
     * running minima do not depend on each other, so one loop advances both and the processor
     * overlaps their serial chains.
     *
     * @param values the exponents, lowered in place
     * @param first the first index of the run
     * @param last the last index of the run, inclusive
     */
    private void limitDifferences(int[] values, int first, int last) {
        var up = limitUp;
        var down = limitDown;
        var low = Integer.MAX_VALUE;
        var high = Integer.MAX_VALUE;
        for (var i = 0; first + i <= last; i++) {
            var v = first + i;
            var w = last - i;
            low = Math.min(low, values[v] - 2 * v);
            high = Math.min(high, values[w] + 2 * w);
            up[v] = low + 2 * v;
            down[w] = high - 2 * w;
        }
        for (var v = first; v <= last; v++) {
            values[v] = Math.min(up[v], down[v]);
        }
    }

    /**
     * Codes the exponents a run of blocks shares and gives every block of the run the exponents
     * the decoder reconstructs.
     *
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @param first the first block of the run
     * @param last one past the last block of the run
     * @param strategy the strategy: 1 D15, 2 D25, 3 D45
     */
    private void codeGroup(int slot, int first, int last, int strategy) {
        var decoded = exponents[first][slot];
        var groups = shareExponents(slot, first, last, strategy, decoded);
        var shared = groupShared;
        var codes = exponentCodes[first][slot];
        codes[0] = slot == cpl ? shared[0] >> 1 : shared[0];
        for (var group = 0; group < groups; group++) {
            var m1 = shared[3 * group + 1] - shared[3 * group] + 2;
            var m2 = shared[3 * group + 2] - shared[3 * group + 1] + 2;
            var m3 = shared[3 * group + 3] - shared[3 * group + 2] + 2;
            codes[group + 1] = 25 * m1 + 5 * m2 + m3;
        }
        exponentCodeCount[first][slot] = groups + 1;
        strategies[first][slot] = strategy;
        for (var b = first + 1; b < last; b++) {
            strategies[b][slot] = 0;
            System.arraycopy(decoded, 0, exponents[b][slot], 0, 256);
        }
    }

    /**
     * Computes the masking curve of every exponent set of the frame and collects the exponent runs
     * {@link #mantissaBits(int)} tallies into {@link #runs}. A set that reuses the exponents of the
     * block before it has the same curve and runs, which the block copies or shares instead of
     * computing again.
     */
    private void computeMasks() {
        for (var b = 0; b < blocks; b++) {
            for (var slot = 0; slot <= coded; slot++) {
                if (!present(b, slot)) {
                    continue;
                }
                var isCoupling = slot == cpl;
                var start = isCoupling ? couplingStart : 0;
                var origin = b;
                if (b > 0 && strategies[b][slot] == 0 && present(b - 1, slot)
                        && endMantissa[b][slot] == endMantissa[b - 1][slot]) {
                    origin = maskOrigin[b - 1][slot];
                }
                maskOrigin[b][slot] = origin;
                if (origin != b) {
                    System.arraycopy(masks[origin][slot], 0, masks[b][slot], 0, 51);
                    continue;
                }
                allocation.mask(exponents[b][slot], start, endMantissa[b][slot], parameters,
                        fastGain, isCoupling ? fastLeak : 0, isCoupling ? slowLeak : 0, masks[b][slot]);
                runs[b][slot].collect(exponents[b][slot], start, endMantissa[b][slot]);
            }
        }
    }

    /**
     * Returns the {@code snroffset} of a combined SNR offset (A/52 section 7.2.2.7).
     *
     * @param offset the combined offset {@code 16 * csnroffst + fsnroffst}
     * @return the offset in the units of the masking curve
     */
    private static int offsetValue(int offset) {
        return (((offset >> 4) - 15 << 4) + (offset & 15)) << 2;
    }

    /**
     * Returns the mantissa bits of the frame at a combined SNR offset.
     *
     * @param offset the combined offset {@code 16 * csnroffst + fsnroffst}
     * @return the number of mantissa bits
     */
    private int mantissaBits(int offset) {
        if (offset == 0) {
            return 0;
        }
        var snr = offsetValue(offset);
        var total = 0;
        for (var b = 0; b < blocks; b++) {
            var tally = 0L;
            for (var slot = 0; slot <= coded; slot++) {
                if (!present(b, slot)) {
                    continue;
                }
                if (hybridSlots[slot]) {
                    if (b == 0) {
                        total += hybridBits(slot, offset);
                    }
                    continue;
                }
                if (maskOrigin[b][slot] == b) {
                    slotTally[slot] = runs[b][slot].tally(masks[b][slot], snr, floor, TALLY_PADDED);
                }
                tally += slotTally[slot];
            }
            var ungrouped = (int) (tally & 0xFFFF);
            var threes = (int) (tally >>> 16 & 0xFFFF);
            var fives = (int) (tally >>> 32 & 0xFFFF);
            var elevens = (int) (tally >>> 48);
            total += (threes + 2) / 3 * 5 + (fives + 2) / 3 * 7 + (elevens + 1) / 2 * 7 + ungrouped;
        }
        return total;
    }

    /**
     * Computes the bit allocation pointers of every exponent set at a combined SNR offset.
     *
     * @param offset the combined offset {@code 16 * csnroffst + fsnroffst}
     */
    private void computePointers(int offset) {
        var snr = offsetValue(offset);
        for (var b = 0; b < blocks; b++) {
            for (var slot = 0; slot <= coded; slot++) {
                if (!present(b, slot)) {
                    continue;
                }
                var start = slot == cpl ? couplingStart : 0;
                if (offset == 0) {
                    Arrays.fill(pointers[b][slot], start, endMantissa[b][slot], 0);
                } else if (!hybridSlots[slot] || b == 0) {
                    var origin = maskOrigin[b][slot];
                    if (origin != b) {
                        System.arraycopy(pointers[origin][slot], start, pointers[b][slot], start,
                                endMantissa[b][slot] - start);
                        continue;
                    }
                    BitAllocation.pointers(exponents[b][slot], start, endMantissa[b][slot], masks[b][slot], snr, floor,
                            hybridSlots[slot] ? Ac3Tables.HEBAP : Ac3Tables.BAP, pointers[b][slot]);
                }
            }
        }
    }

    /**
     * Writes the frame, or counts its side information.
     *
     * @param writer the writer, or {@code null} to count the bits before the mantissas only
     * @param offset the combined SNR offset
     * @param frameWords the frame size in 16-bit words
     * @param frmsizecod the frame size code of AC-3
     * @param mantissas whether to write the mantissas
     * @return the number of bits written or counted
     */
    private int writeFrame(MsbBitWriter writer, int offset, int frameWords, int frmsizecod, boolean mantissas) {
        var out = writer == null ? counter : sink;
        out.bits = 0;
        out.put(0x0B77, 16);
        if (enhanced) {
            writeEnhancedHeader(out, offset, frameWords);
        } else {
            out.put(0, 16);
            out.put(fscod, 2);
            out.put(frmsizecod, 6);
            writeBitStreamInformation(out);
        }
        var state = syntax;
        state.reset();
        for (var b = 0; b < blocks; b++) {
            writeBlock(out, state, b, offset, mantissas);
        }
        return out.bits;
    }

    /**
     * Writes the AC-3 bit stream information from {@code bsid} on (A/52 section 5.3.2), in the
     * alternate syntax of Annex D when the metadata needs it.
     *
     * @param out the sink
     */
    private void writeBitStreamInformation(BitSink out) {
        var alternate = metadata.alternateSyntax();
        out.put(alternate ? 6 : 8, 5);
        out.put(metadata.bsmod(), 3);
        out.put(acmod, 3);
        if ((acmod & 1) != 0 && acmod != 1) {
            out.put(metadata.cmixlev(), 2);
        }
        if ((acmod & 4) != 0) {
            out.put(metadata.surmixlev(), 2);
        }
        if (acmod == 2) {
            out.put(metadata.dsurmod(), 2);
        }
        out.put(lfe ? 1 : 0, 1);
        out.put(dialnorm, 5);
        writeCompression(out);
        out.put(0, 1);
        out.put(metadata.mixlevel() >= 0 ? 1 : 0, 1);
        if (metadata.mixlevel() >= 0) {
            out.put(metadata.mixlevel(), 5);
            out.put(metadata.roomtyp(), 2);
        }
        out.put(metadata.copyrightb(), 1);
        out.put(metadata.origbs(), 1);
        if (alternate) {
            out.put(metadata.extraMixing() ? 1 : 0, 1);
            if (metadata.extraMixing()) {
                out.put(metadata.dmixmod(), 2);
                out.put(metadata.ltrtcmixlev(), 3);
                out.put(metadata.ltrtsurmixlev(), 3);
                out.put(metadata.lorocmixlev(), 3);
                out.put(metadata.lorosurmixlev(), 3);
            }
            out.put(metadata.extraModes() ? 1 : 0, 1);
            if (metadata.extraModes()) {
                out.put(metadata.dsurexmod(), 2);
                out.put(metadata.dheadphonmod(), 2);
                out.put(metadata.adconvtyp(), 1);
                out.put(0, 8);
                out.put(0, 1);
            }
        } else {
            out.put(0, 1);
            out.put(0, 1);
        }
        out.put(0, 1);
    }

    /**
     * Writes {@code compre} and the heavy compression word of the frame.
     *
     * @param out the sink
     */
    private void writeCompression(BitSink out) {
        out.put(compression >= 0 ? 1 : 0, 1);
        if (compression >= 0) {
            out.put(compression, 8);
        }
    }

    /**
     * Writes the mixing and informational metadata of an E-AC-3 frame, {@code mixmdate} and
     * {@code infomdate} with their fields (A/52 Annex E section 2.2.2); a dependent substream
     * carries neither.
     *
     * @param out the sink
     * @param independent whether the frame belongs to an independent substream
     */
    private void writeEnhancedMetadata(BitSink out, boolean independent) {
        var mixing = independent && metadata.mixing();
        out.put(mixing ? 1 : 0, 1);
        if (mixing) {
            if (acmod > 2) {
                out.put(metadata.dmixmod(), 2);
            }
            if ((acmod & 1) != 0 && acmod > 2) {
                out.put(metadata.ltrtcmixlev(), 3);
                out.put(metadata.lorocmixlev(), 3);
            }
            if ((acmod & 4) != 0) {
                out.put(metadata.ltrtsurmixlev(), 3);
                out.put(metadata.lorosurmixlev(), 3);
            }
            if (lfe) {
                out.put(metadata.lfemixlevcod() >= 0 ? 1 : 0, 1);
                if (metadata.lfemixlevcod() >= 0) {
                    out.put(metadata.lfemixlevcod(), 5);
                }
            }
            out.put(metadata.pgmscl() >= 0 ? 1 : 0, 1);
            if (metadata.pgmscl() >= 0) {
                out.put(metadata.pgmscl(), 6);
            }
            out.put(metadata.extpgmscl() >= 0 ? 1 : 0, 1);
            if (metadata.extpgmscl() >= 0) {
                out.put(metadata.extpgmscl(), 6);
            }
            out.put(0, 2);
            if (acmod < 2) {
                out.put(0, 1);
            }
            out.put(0, 1);
        }
        var informational = independent && metadata.informational();
        out.put(informational ? 1 : 0, 1);
        if (informational) {
            out.put(metadata.bsmod(), 3);
            out.put(metadata.copyrightb(), 1);
            out.put(metadata.origbs(), 1);
            if (acmod == 2) {
                out.put(metadata.dsurmod(), 2);
                out.put(metadata.dheadphonmod(), 2);
            }
            if (acmod >= 6) {
                out.put(metadata.dsurexmod(), 2);
            }
            out.put(metadata.mixlevel() >= 0 ? 1 : 0, 1);
            if (metadata.mixlevel() >= 0) {
                out.put(metadata.mixlevel(), 5);
                out.put(metadata.roomtyp(), 2);
                out.put(metadata.adconvtyp(), 1);
            }
            if (fscod < 3) {
                out.put(metadata.sourcefscod(), 1);
            }
        }
    }

    /**
     * Writes the enhanced coupling parameters of a block (ETSI TS 102 366 clause E.1.2.4): the
     * amplitudes of every coupled channel whose amplitudes are new, and for the first parameters of
     * every coupled channel after the first the angle and chaos fields, which are written as zero
     * since decoders ignore them, without angle interpolation or transient flags.
     *
     * @param out the sink
     * @param state the syntax state of the frame
     * @param b the block
     */
    private void writeAmplitudes(BitSink out, SyntaxState state, int b) {
        out.put(0, 1);
        var first = -1;
        for (var ch = 0; ch < channels; ch++) {
            if (!coupled[b][ch]) {
                state.firstCoordinates[ch] = true;
                continue;
            }
            if (first < 0) {
                first = ch;
            }
            var sent = coordinatesSent[b][ch];
            boolean reserved;
            if (state.firstCoordinates[ch]) {
                state.firstCoordinates[ch] = false;
                reserved = ch > first;
            } else {
                out.put(sent ? 1 : 0, 1);
                if (ch > first) {
                    out.put(0, 1);
                }
                reserved = false;
            }
            if (sent) {
                for (var band = 0; band < couplingBands; band++) {
                    out.put(coordinateMantissas[b][ch][band], 5);
                }
            }
            if (reserved) {
                for (var band = 0; band < couplingBands; band++) {
                    out.put(0, 9);
                }
            }
            if (ch > first) {
                out.put(0, 1);
            }
        }
    }

    /**
     * Returns whether the frame flags dither in every block of every full-bandwidth channel, so
     * that E-AC-3 may leave the dither flags out.
     *
     * @return whether dither is on everywhere
     */
    private boolean ditherEverywhere() {
        for (var b = 0; b < blocks; b++) {
            for (var ch = 0; ch < channels; ch++) {
                if (!ditherFlags[b][ch]) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Returns whether any block of the frame uses short transforms.
     *
     * @return whether block switch flags are needed
     */
    private boolean anyShortBlock() {
        for (var b = 0; b < blocks; b++) {
            for (var ch = 0; ch < channels; ch++) {
                if (shortBlocks[b][ch]) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns whether the bit allocation parameters differ from the ones E-AC-3 implies without
     * {@code bamode}.
     *
     * @return whether the parameters must be sent
     */
    private boolean customAllocation() {
        return SLOW_DECAY_CODE != ENHANCED_DEFAULT_CODES[0] || FAST_DECAY_CODE != ENHANCED_DEFAULT_CODES[1]
                || SLOW_GAIN_CODE != ENHANCED_DEFAULT_CODES[2] || dbPerBitCode != ENHANCED_DEFAULT_CODES[3]
                || FLOOR_CODE != ENHANCED_DEFAULT_CODES[4];
    }

    /**
     * Writes the bit stream information and the audio frame header of an E-AC-3 independent
     * substream frame (A/52 Annex E sections 2.2.2 and 2.2.3).
     *
     * @param out the sink
     * @param offset the combined SNR offset
     * @param frameWords the frame size in 16-bit words
     */
    private void writeEnhancedHeader(BitSink out, int offset, int frameWords) {
        var numblkscod = blocks == 1 ? 0 : blocks == 2 ? 1 : blocks == 3 ? 2 : 3;
        var independent = channelMap < 0;
        out.put(independent ? 0 : 1, 2);
        out.put(substreamId, 3);
        out.put(frameWords - 1, 11);
        out.put(fscod, 2);
        out.put(fscod == 3 ? fscod2 : numblkscod, 2);
        out.put(acmod, 3);
        out.put(lfe ? 1 : 0, 1);
        out.put(16, 5);
        out.put(dialnorm, 5);
        writeCompression(out);
        if (!independent) {
            out.put(1, 1);
            out.put(channelMap, 16);
        }
        writeEnhancedMetadata(out, independent);
        var syncPoint = blockCount % 6 == 0;
        if (independent && numblkscod != 3) {
            out.put(syncPoint ? 1 : 0, 1);
        }
        out.put(0, 1);
        if (numblkscod == 3) {
            out.put(frameStrategies ? 0 : 1, 1);
            out.put(hybridFrame ? 1 : 0, 1);
        }
        out.put(0, 2);
        preNoiseFlagBit = out.bits;
        out.put(0, 1);
        out.put(anyShortBlock() ? 1 : 0, 1);
        out.put(ditherEverywhere() ? 0 : 1, 1);
        out.put(customAllocation() ? 1 : 0, 1);
        out.put(0, 1);
        out.put(0, 1);
        out.put(0, 1);
        out.put(0, 1);
        if (acmod > 1) {
            out.put(couplingInUse[0] ? 1 : 0, 1);
            for (var b = 1; b < blocks; b++) {
                out.put(couplingStrategy[b] ? 1 : 0, 1);
                if (couplingStrategy[b]) {
                    out.put(couplingInUse[b] ? 1 : 0, 1);
                }
            }
        }
        if (frameStrategies) {
            var couplingBlocks = 0;
            for (var b = 0; b < blocks; b++) {
                couplingBlocks += couplingInUse[b] ? 1 : 0;
            }
            if (acmod > 1 && couplingBlocks > 0) {
                out.put(appliedFrameStrategyCodes[cpl], 5);
            }
            for (var ch = 0; ch < channels; ch++) {
                out.put(appliedFrameStrategyCodes[ch], 5);
            }
        } else {
            for (var b = 0; b < blocks; b++) {
                if (couplingInUse[b]) {
                    out.put(strategies[b][cpl], 2);
                }
                for (var ch = 0; ch < channels; ch++) {
                    out.put(strategies[b][ch], 2);
                }
            }
        }
        if (lfe) {
            for (var b = 0; b < blocks; b++) {
                out.put(strategies[b][coded - 1] != 0 ? 1 : 0, 1);
            }
        }
        var converter = independent && (numblkscod == 3 || syncPoint);
        if (independent && numblkscod != 3) {
            out.put(converter ? 1 : 0, 1);
        }
        if (converter) {
            for (var ch = 0; ch < channels; ch++) {
                out.put(converterStrategy(ch), 5);
            }
        }
        if (hybridFrame) {
            var couplingBlocks = 0;
            for (var b = 0; b < 6; b++) {
                couplingBlocks += couplingInUse[b] ? 1 : 0;
            }
            if (couplingBlocks == 6 && regions(cpl) == 1) {
                out.put(hybridSlots[cpl] ? 1 : 0, 1);
            }
            for (var ch = 0; ch < channels; ch++) {
                if (regions(ch) == 1) {
                    out.put(hybridSlots[ch] ? 1 : 0, 1);
                }
            }
            if (lfe && regions(coded - 1) == 1) {
                out.put(hybridSlots[coded - 1] ? 1 : 0, 1);
            }
        }
        out.put(offset >> 4, 6);
        out.put(offset & 15, 4);
        preNoiseDataBit = out.bits;
        if (numblkscod != 0) {
            out.put(0, 1);
        }
    }

    /**
     * Returns the converter exponent strategy of a channel ({@code convexpstr}): the frame
     * strategy code matching the channel's strategies in a six-block frame, and the code of new
     * D45 exponents in every block otherwise, which a converter can always honor.
     *
     * @param ch the channel
     * @return the code of A/52 Annex E table E2.10
     */
    private int converterStrategy(int ch) {
        if (blocks != 6) {
            return 31;
        }
        for (var code = 0; code < 32; code++) {
            var pattern = Ac3Tables.FRAME_EXPONENT_STRATEGIES[code];
            var match = true;
            for (var b = 0; b < 6 && match; b++) {
                match = pattern[b] == strategies[b][ch];
            }
            if (match) {
                return code;
            }
        }
        return 31;
    }

    /**
     * Writes one audio block.
     *
     * @param out the sink
     * @param state the syntax state carried from block to block
     * @param b the block
     * @param offset the combined SNR offset
     * @param mantissas whether to write the mantissas
     */
    private void writeBlock(BitSink out, SyntaxState state, int b, int offset, boolean mantissas) {
        if (!enhanced || anyShortBlock()) {
            for (var ch = 0; ch < channels; ch++) {
                out.put(shortBlocks[b][ch] ? 1 : 0, 1);
            }
        }
        if (!enhanced || !ditherEverywhere()) {
            for (var ch = 0; ch < channels; ch++) {
                out.put(ditherFlags[b][ch] ? 1 : 0, 1);
            }
        }
        var word = dynamicRange[b];
        var sendRange = word != NO_WORD && (b == 0 || word != dynamicRange[b - 1]);
        out.put(sendRange ? 1 : 0, 1);
        if (sendRange) {
            out.put(word & 0xFF, 8);
        }
        if (enhanced) {
            writeSpectralExtension(out, b);
        }
        var inUse = couplingInUse[b];
        if (!enhanced) {
            out.put(couplingStrategy[b] ? 1 : 0, 1);
            if (couplingStrategy[b]) {
                out.put(inUse ? 1 : 0, 1);
            }
        }
        if (couplingStrategy[b]) {
            if (inUse && ecpl) {
                out.put(1, 1);
                if (acmod != 2) {
                    for (var ch = 0; ch < channels; ch++) {
                        out.put(coupled[b][ch] ? 1 : 0, 1);
                    }
                }
                out.put(ecplBeginCode, 4);
                if (spx == null) {
                    out.put(ecplEndCode, 4);
                }
                out.put(0, 1);
            } else if (inUse) {
                if (enhanced) {
                    out.put(0, 1);
                }
                if (!enhanced || acmod != 2) {
                    for (var ch = 0; ch < channels; ch++) {
                        out.put(coupled[b][ch] ? 1 : 0, 1);
                    }
                }
                if (acmod == 2) {
                    out.put(1, 1);
                }
                out.put(couplingBegin, 4);
                if (spx == null) {
                    out.put(couplingEndCode, 4);
                }
                if (enhanced) {
                    out.put(defaultStructure ? 0 : 1, 1);
                }
                if (!enhanced || !defaultStructure) {
                    for (var subband = couplingBegin + 1; subband < couplingBegin + couplingSubbands; subband++) {
                        out.put(couplingStructure[subband] ? 1 : 0, 1);
                    }
                }
            } else {
                Arrays.fill(state.firstCoordinates, true);
                state.firstLeak = true;
            }
        }
        if (inUse && ecpl) {
            writeAmplitudes(out, state, b);
        } else if (inUse) {
            var anySent = false;
            for (var ch = 0; ch < channels; ch++) {
                if (!coupled[b][ch]) {
                    state.firstCoordinates[ch] = true;
                    continue;
                }
                var sent = coordinatesSent[b][ch];
                if (enhanced && state.firstCoordinates[ch]) {
                    state.firstCoordinates[ch] = false;
                } else {
                    out.put(sent ? 1 : 0, 1);
                }
                if (sent) {
                    anySent |= ch < 2;
                    out.put(coordinateMaster[b][ch], 2);
                    for (var band = 0; band < couplingBands; band++) {
                        out.put(coordinateExponents[b][ch][band], 4);
                        out.put(coordinateMantissas[b][ch][band], 4);
                    }
                }
            }
            if (acmod == 2 && anySent) {
                for (var band = 0; band < couplingBands; band++) {
                    out.put(phaseFlags[b][band] ? 1 : 0, 1);
                }
            }
        }
        if (acmod == 2) {
            if (!enhanced || b > 0) {
                out.put(1, 1);
            }
            for (var band = 0; band < rematrixBands[b]; band++) {
                out.put(rematrix[b][band] ? 1 : 0, 1);
            }
        }
        if (!enhanced) {
            if (inUse) {
                out.put(strategies[b][cpl], 2);
            }
            for (var ch = 0; ch < channels; ch++) {
                out.put(strategies[b][ch], 2);
            }
            if (lfe) {
                out.put(strategies[b][coded - 1] != 0 ? 1 : 0, 1);
            }
        }
        for (var ch = 0; ch < channels; ch++) {
            if (strategies[b][ch] != 0 && !(inUse && coupled[b][ch]) && spx == null) {
                out.put(bandwidthCode, 6);
            }
        }
        if (inUse && strategies[b][cpl] != 0) {
            var codes = exponentCodes[b][cpl];
            out.put(codes[0], 4);
            for (var i = 1; i < exponentCodeCount[b][cpl]; i++) {
                out.put(codes[i], 7);
            }
        }
        for (var ch = 0; ch < coded; ch++) {
            if (strategies[b][ch] == 0) {
                continue;
            }
            var codes = exponentCodes[b][ch];
            out.put(codes[0], 4);
            for (var i = 1; i < exponentCodeCount[b][ch]; i++) {
                out.put(codes[i], 7);
            }
            if (ch < channels) {
                out.put(0, 2);
            }
        }
        var firstCouplingBlock = inUse && (b == 0 || !couplingInUse[b - 1]);
        if (!enhanced || customAllocation()) {
            out.put(b == 0 ? 1 : 0, 1);
            if (b == 0) {
                out.put(SLOW_DECAY_CODE, 2);
                out.put(FAST_DECAY_CODE, 2);
                out.put(SLOW_GAIN_CODE, 2);
                out.put(dbPerBitCode, 2);
                out.put(FLOOR_CODE, 3);
            }
        }
        if (enhanced) {
            if (channelMap < 0) {
                out.put(0, 1);
            }
        } else {
            var snr = b == 0 || (firstCouplingBlock && !state.couplingSnrSent);
            out.put(snr ? 1 : 0, 1);
            if (snr) {
                out.put(offset >> 4, 6);
                if (inUse) {
                    out.put(offset & 15, 4);
                    out.put(FAST_GAIN_CODE, 3);
                    state.couplingSnrSent = true;
                }
                for (var ch = 0; ch < coded; ch++) {
                    out.put(offset & 15, 4);
                    out.put(FAST_GAIN_CODE, 3);
                }
            }
        }
        if (inUse) {
            if (enhanced && state.firstLeak) {
                state.firstLeak = false;
                out.put(FAST_LEAK_CODE, 3);
                out.put(SLOW_LEAK_CODE, 3);
            } else {
                out.put(firstCouplingBlock ? 1 : 0, 1);
                if (firstCouplingBlock) {
                    out.put(FAST_LEAK_CODE, 3);
                    out.put(SLOW_LEAK_CODE, 3);
                }
            }
        }
        if (!enhanced) {
            out.put(0, 1);
            out.put(0, 1);
        }
        if (mantissas) {
            writeMantissas(out, b);
        }
    }

    /**
     * Writes the spectral extension strategy and coordinates of an E-AC-3 block (A/52 Annex E
     * section 2.2.4): the strategy in the first block only, with every full-bandwidth channel in
     * spectral extension and the default band structure, then the coordinates of every channel,
     * implied present in the first block.
     *
     * @param out the sink
     * @param b the block
     */
    private void writeSpectralExtension(BitSink out, int b) {
        if (b > 0) {
            out.put(0, 1);
        } else {
            out.put(spx != null ? 1 : 0, 1);
            if (spx != null) {
                if (acmod != 1) {
                    for (var ch = 0; ch < channels; ch++) {
                        out.put(1, 1);
                    }
                }
                out.put(spx.startCode, 2);
                out.put(spx.beginCode, 3);
                out.put(spx.endCode, 3);
                out.put(0, 1);
            }
        }
        if (spx == null) {
            return;
        }
        for (var ch = 0; ch < channels; ch++) {
            var sent = spx.sent[b][ch];
            if (b > 0) {
                out.put(sent ? 1 : 0, 1);
            }
            if (sent) {
                out.put(spx.blend[ch], 5);
                out.put(spx.master[b][ch], 2);
                var exps = spx.exponents[b][ch];
                var mants = spx.mantissas[b][ch];
                for (var band = 0; band < spx.bands; band++) {
                    out.put(exps[band], 4);
                    out.put(mants[band], 2);
                }
            }
        }
    }

    /**
     * Quantizes and writes the mantissas of one block, grouping the 3-, 5- and 11-level codes; the
     * coupling channel follows the first coupled channel.
     *
     * @param out the sink
     * @param b the block
     */
    private void writeMantissas(BitSink out, int b) {
        var grouping = this.grouping;
        Arrays.fill(grouping, -1);
        var tokens = 0;
        var gotCoupling = false;
        for (var ch = 0; ch < coded; ch++) {
            if (!hybridSlots[ch]) {
                tokens = quantize(b, ch, 0, tokens, grouping);
            } else if (b == 0) {
                tokens = quantizeHybrid(ch, tokens);
            }
            if (couplingInUse[b] && ch < channels && coupled[b][ch] && !gotCoupling) {
                if (!hybridSlots[cpl]) {
                    tokens = quantize(b, cpl, couplingStart, tokens, grouping);
                } else if (b == 0) {
                    tokens = quantizeHybrid(cpl, tokens);
                }
                gotCoupling = true;
            }
        }
        for (var i = 0; i < tokens; i++) {
            out.put(tokenValues[i], tokenBits[i]);
        }
    }

    /**
     * Quantizes the mantissas of one exponent set into pending codes.
     *
     * @param b the block
     * @param slot the exponent set: a coded channel, or {@link #cpl} for the coupling channel
     * @param start the first mantissa
     * @param tokens the number of pending codes
     * @param grouping the open groups: the code index and fill of the 3-, 5- and 11-level groups
     * @return the new number of pending codes
     */
    private int quantize(int b, int slot, int start, int tokens, int[] grouping) {
        var inverse = Ac3Tables.POW2_POS;
        var end = endMantissa[b][slot];
        var bap = pointers[b][slot];
        var exps = exponents[b][slot];
        var values = coefficients[b][slot];
        if (reuseCode >= 0) {
            var cached = quantizedCodes[reuseCode][b][slot];
            for (var bin = start; bin < end; bin++) {
                var pointer = bap[bin];
                switch (pointer) {
                    case 0 -> {
                    }
                    case 1 -> tokens = group(tokens, grouping, 0, cached[bin], 3, 5, 3);
                    case 2 -> tokens = group(tokens, grouping, 2, cached[bin], 5, 7, 3);
                    case 3 -> {
                        tokenValues[tokens] = cached[bin];
                        tokenBits[tokens++] = 3;
                    }
                    case 4 -> tokens = group(tokens, grouping, 4, cached[bin], 11, 7, 2);
                    case 5 -> {
                        tokenValues[tokens] = cached[bin];
                        tokenBits[tokens++] = 4;
                    }
                    default -> {
                        var bits = Ac3Tables.MANTISSA_BITS[pointer];
                        tokenValues[tokens] = cached[bin] & ((1 << bits) - 1);
                        tokenBits[tokens++] = bits;
                    }
                }
            }
            return tokens;
        }
        for (var bin = start; bin < end; bin++) {
            var pointer = bap[bin];
            if (pointer == 0) {
                continue;
            }
            var mantissa = values[bin] * inverse[exps[bin]];
            switch (pointer) {
                case 1 -> tokens = group(tokens, grouping, 0, symmetric(mantissa, 3), 3, 5, 3);
                case 2 -> tokens = group(tokens, grouping, 2, symmetric(mantissa, 5), 5, 7, 3);
                case 3 -> {
                    tokenValues[tokens] = symmetric(mantissa, 7);
                    tokenBits[tokens++] = 3;
                }
                case 4 -> tokens = group(tokens, grouping, 4, symmetric(mantissa, 11), 11, 7, 2);
                case 5 -> {
                    tokenValues[tokens] = symmetric(mantissa, 15);
                    tokenBits[tokens++] = 4;
                }
                default -> {
                    var bits = Ac3Tables.MANTISSA_BITS[pointer];
                    var limit = 1 << (bits - 1);
                    var quantized = (int) Math.floor(mantissa * limit + 0.5f);
                    quantized = Math.max(-limit, Math.min(limit - 1, quantized));
                    tokenValues[tokens] = quantized & ((1 << bits) - 1);
                    tokenBits[tokens++] = bits;
                }
            }
        }
        return tokens;
    }

    /**
     * Adds a code to a grouped mantissa word, opening a new word when none is open.
     *
     * @param tokens the number of pending codes
     * @param grouping the open groups
     * @param index the index of the group's word in {@code grouping}, its fill follows
     * @param code the mantissa code to add, below {@code levels}
     * @param levels the number of levels
     * @param bits the width of the grouped word
     * @param size the codes per word
     * @return the new number of pending codes
     */
    private int group(int tokens, int[] grouping, int index, int code, int levels, int bits, int size) {
        if (grouping[index] < 0) {
            grouping[index] = tokens;
            grouping[index + 1] = 0;
            tokenValues[tokens] = 0;
            tokenBits[tokens++] = bits;
        }
        var fill = grouping[index + 1];
        var weight = 1;
        for (var k = fill + 1; k < size; k++) {
            weight *= levels;
        }
        tokenValues[grouping[index]] += code * weight;
        if (++grouping[index + 1] == size) {
            grouping[index] = -1;
        }
        return tokens;
    }

    /**
     * Quantizes a mantissa with a symmetric quantizer of A/52 tables 7.19 to 7.23.
     *
     * @param mantissa the normalized mantissa, in {@code [-1, 1]}
     * @param levels the number of levels
     * @return the code, from 0 to {@code levels - 1}
     */
    private static int symmetric(float mantissa, int levels) {
        var code = (int) Math.floor((mantissa * levels + (levels - 1)) / 2 + 0.5f);
        return Math.max(0, Math.min(levels - 1, code));
    }

    /**
     * Holds the syntax state a frame carries from block to block while it is written: the
     * implied first coupling coordinates and leak values of E-AC-3, and whether the coupling SNR
     * offset of AC-3 was sent.
     */
    private static final class SyntaxState {
        /**
         * Whether the next coordinates of each channel are implied present ({@code firstcplcos}).
         */
        final boolean[] firstCoordinates;

        /**
         * Whether the next coupling leak values are implied present ({@code firstcplleak}).
         */
        boolean firstLeak = true;

        /**
         * Whether the coupling fine SNR offset was sent in the frame.
         */
        boolean couplingSnrSent;

        /**
         * Creates the state.
         *
         * @param channels the number of full-bandwidth channels
         */
        SyntaxState(int channels) {
            this.firstCoordinates = new boolean[channels];
        }

        /**
         * Resets the state to the one of a frame's first block.
         */
        void reset() {
            Arrays.fill(firstCoordinates, true);
            firstLeak = true;
            couplingSnrSent = false;
        }

        Runnable undo() {
            var firstCoordinates = this.firstCoordinates.clone();
            var firstLeak = this.firstLeak;
            var couplingSnrSent = this.couplingSnrSent;
            return () -> {
                System.arraycopy(firstCoordinates, 0, this.firstCoordinates, 0, firstCoordinates.length);
                this.firstLeak = firstLeak;
                this.couplingSnrSent = couplingSnrSent;
            };
        }
    }

    /**
     * Writes bits to a writer, or only counts them.
     */
    private static final class BitSink {
        /**
         * The writer, or {@code null} when only counting.
         */
        private final MsbBitWriter writer;

        /**
         * The number of bits written or counted.
         */
        private int bits;

        /**
         * Creates a sink.
         *
         * @param writer the writer, or {@code null} to count only
         */
        BitSink(MsbBitWriter writer) {
            this.writer = writer;
        }

        /**
         * Writes a field.
         *
         * @param value the field value, in its low {@code width} bits
         * @param width the width in bits
         */
        void put(int value, int width) {
            if (writer != null) {
                writer.write(value, width);
            }
            bits += width;
        }
    }

    /**
     * Records the whole state the object carries between calls, for an encoder checkpoint.
     *
     * @return puts the object back to this time; it may be run more than once
     */
    public Runnable undo() {
        var spx = this.spx == null ? null : this.spx.undo();
        var preNoise = this.preNoise == null ? null : this.preNoise.undo();
        var dynamicRange = this.dynamicRange == null ? null : this.dynamicRange.clone();
        var compression = this.compression;
        var preNoiseFlagBit = this.preNoiseFlagBit;
        var preNoiseDataBit = this.preNoiseDataBit;
        var preNoiseDecoded = this.preNoiseDecoded == null ? null : new float[this.preNoiseDecoded.length][];
        if (preNoiseDecoded != null) {
            for (var i = 0; i < preNoiseDecoded.length; i++) {
                preNoiseDecoded[i] = this.preNoiseDecoded[i].clone();
            }
        }
        var preNoiseOriginal = this.preNoiseOriginal == null ? null : new float[this.preNoiseOriginal.length][];
        if (preNoiseOriginal != null) {
            for (var i = 0; i < preNoiseOriginal.length; i++) {
                preNoiseOriginal[i] = this.preNoiseOriginal[i].clone();
            }
        }
        var reconstructed = this.reconstructed == null ? null : new float[this.reconstructed.length][];
        if (reconstructed != null) {
            for (var i = 0; i < reconstructed.length; i++) {
                reconstructed[i] = this.reconstructed[i].clone();
            }
        }
        var ditherPower = this.ditherPower == null ? null : new float[this.ditherPower.length][];
        if (ditherPower != null) {
            for (var i = 0; i < ditherPower.length; i++) {
                ditherPower[i] = this.ditherPower[i].clone();
            }
        }
        var couplingStructure = this.couplingStructure == null ? null : this.couplingStructure.clone();
        var couplingBandStart = this.couplingBandStart == null ? null : this.couplingBandStart.clone();
        var paddingDebt = this.paddingDebt;
        var blockCount = this.blockCount;
        var referenceOffset = this.referenceOffset;
        var quantizedCodes = this.quantizedCodes == null ? null : new short[this.quantizedCodes.length][][][];
        if (quantizedCodes != null) {
            for (var i = 0; i < this.quantizedCodes.length; i++) {
                quantizedCodes[i] = new short[this.quantizedCodes[i].length][][];
                for (var j = 0; j < this.quantizedCodes[i].length; j++) {
                    quantizedCodes[i][j] = new short[this.quantizedCodes[i][j].length][];
                    for (var k = 0; k < this.quantizedCodes[i][j].length; k++) {
                        quantizedCodes[i][j][k] = this.quantizedCodes[i][j][k].clone();
                    }
                }
            }
        }
        var quantizedOffset = this.quantizedOffset == null ? null : this.quantizedOffset.clone();
        var reuseCode = this.reuseCode;
        var appliedCode = this.appliedCode;
        var chainKeys = this.chainKeys == null ? null : new long[this.chainKeys.length][];
        if (chainKeys != null) {
            for (var i = 0; i < chainKeys.length; i++) {
                chainKeys[i] = this.chainKeys[i].clone();
            }
        }
        var transform = this.transform == null ? null : this.transform.undo();
        var allocation = this.allocation == null ? null : this.allocation.undo();
        var parameters = new BitAllocation.Parameters();
        parameters.copyFrom(this.parameters);
        var codeFrom = this.codeFrom;
        var codeTo = this.codeTo;
        var preferredCode = this.preferredCode;
        var dbPerBitCode = this.dbPerBitCode;
        var history = this.history == null ? null : new float[this.history.length][];
        if (history != null) {
            for (var i = 0; i < history.length; i++) {
                history[i] = this.history[i].clone();
            }
        }
        var filterState = this.filterState == null ? null : new float[this.filterState.length][];
        if (filterState != null) {
            for (var i = 0; i < filterState.length; i++) {
                filterState[i] = this.filterState[i].clone();
            }
        }
        var lastPeaks = this.lastPeaks == null ? null : new float[this.lastPeaks.length][];
        if (lastPeaks != null) {
            for (var i = 0; i < lastPeaks.length; i++) {
                lastPeaks[i] = this.lastPeaks[i].clone();
            }
        }
        var previousShort = this.previousShort == null ? null : this.previousShort.clone();
        var coefficients = this.coefficients == null ? null : new float[this.coefficients.length][][];
        if (coefficients != null) {
            for (var i = 0; i < coefficients.length; i++) {
                coefficients[i] = new float[this.coefficients[i].length][];
                for (var j = 0; j < coefficients[i].length; j++) {
                    coefficients[i][j] = this.coefficients[i][j].clone();
                }
            }
        }
        var savedHistory = this.savedHistory == null ? null : new float[this.savedHistory.length][];
        if (savedHistory != null) {
            for (var i = 0; i < savedHistory.length; i++) {
                savedHistory[i] = this.savedHistory[i].clone();
            }
        }
        var savedFilterState = this.savedFilterState == null ? null : new float[this.savedFilterState.length][];
        if (savedFilterState != null) {
            for (var i = 0; i < savedFilterState.length; i++) {
                savedFilterState[i] = this.savedFilterState[i].clone();
            }
        }
        var savedPeaks = this.savedPeaks == null ? null : new float[this.savedPeaks.length][];
        if (savedPeaks != null) {
            for (var i = 0; i < savedPeaks.length; i++) {
                savedPeaks[i] = this.savedPeaks[i].clone();
            }
        }
        var savedPreviousShort = this.savedPreviousShort == null ? null : this.savedPreviousShort.clone();
        var shortBlocks = this.shortBlocks == null ? null : new boolean[this.shortBlocks.length][];
        if (shortBlocks != null) {
            for (var i = 0; i < shortBlocks.length; i++) {
                shortBlocks[i] = this.shortBlocks[i].clone();
            }
        }
        var ditherFlags = this.ditherFlags == null ? null : new boolean[this.ditherFlags.length][];
        if (ditherFlags != null) {
            for (var i = 0; i < ditherFlags.length; i++) {
                ditherFlags[i] = this.ditherFlags[i].clone();
            }
        }
        var couplingInUse = this.couplingInUse == null ? null : this.couplingInUse.clone();
        var couplingStrategy = this.couplingStrategy == null ? null : this.couplingStrategy.clone();
        var coupled = this.coupled == null ? null : new boolean[this.coupled.length][];
        if (coupled != null) {
            for (var i = 0; i < coupled.length; i++) {
                coupled[i] = this.coupled[i].clone();
            }
        }
        var coordinatesSent = this.coordinatesSent == null ? null : new boolean[this.coordinatesSent.length][];
        if (coordinatesSent != null) {
            for (var i = 0; i < coordinatesSent.length; i++) {
                coordinatesSent[i] = this.coordinatesSent[i].clone();
            }
        }
        var coordinateMaster = this.coordinateMaster == null ? null : new int[this.coordinateMaster.length][];
        if (coordinateMaster != null) {
            for (var i = 0; i < coordinateMaster.length; i++) {
                coordinateMaster[i] = this.coordinateMaster[i].clone();
            }
        }
        var coordinateExponents = this.coordinateExponents == null ? null : new int[this.coordinateExponents.length][][];
        if (coordinateExponents != null) {
            for (var i = 0; i < coordinateExponents.length; i++) {
                coordinateExponents[i] = new int[this.coordinateExponents[i].length][];
                for (var j = 0; j < coordinateExponents[i].length; j++) {
                    coordinateExponents[i][j] = this.coordinateExponents[i][j].clone();
                }
            }
        }
        var coordinateMantissas = this.coordinateMantissas == null ? null : new int[this.coordinateMantissas.length][][];
        if (coordinateMantissas != null) {
            for (var i = 0; i < coordinateMantissas.length; i++) {
                coordinateMantissas[i] = new int[this.coordinateMantissas[i].length][];
                for (var j = 0; j < coordinateMantissas[i].length; j++) {
                    coordinateMantissas[i][j] = this.coordinateMantissas[i][j].clone();
                }
            }
        }
        var phaseFlags = this.phaseFlags == null ? null : new boolean[this.phaseFlags.length][];
        if (phaseFlags != null) {
            for (var i = 0; i < phaseFlags.length; i++) {
                phaseFlags[i] = this.phaseFlags[i].clone();
            }
        }
        var currentPhase = this.currentPhase == null ? null : this.currentPhase.clone();
        var candidatePhase = this.candidatePhase == null ? null : this.candidatePhase.clone();
        var currentCoordinates = this.currentCoordinates == null ? null : new float[this.currentCoordinates.length][];
        if (currentCoordinates != null) {
            for (var i = 0; i < currentCoordinates.length; i++) {
                currentCoordinates[i] = this.currentCoordinates[i].clone();
            }
        }
        var blockCoordinates = this.blockCoordinates == null ? null : new float[this.blockCoordinates.length][][];
        if (blockCoordinates != null) {
            for (var i = 0; i < blockCoordinates.length; i++) {
                blockCoordinates[i] = new float[this.blockCoordinates[i].length][];
                for (var j = 0; j < blockCoordinates[i].length; j++) {
                    blockCoordinates[i][j] = this.blockCoordinates[i][j].clone();
                }
            }
        }
        var eligible = this.eligible == null ? null : this.eligible.clone();
        var memberEnergy = this.memberEnergy == null ? null : this.memberEnergy.clone();
        var memberError = this.memberError == null ? null : this.memberError.clone();
        var slotNoise = this.slotNoise == null ? null : this.slotNoise.clone();
        var previousNoise = this.previousNoise == null ? null : this.previousNoise.clone();
        var bandEnergy = this.bandEnergy == null ? null : new double[this.bandEnergy.length][];
        if (bandEnergy != null) {
            for (var i = 0; i < bandEnergy.length; i++) {
                bandEnergy[i] = this.bandEnergy[i].clone();
            }
        }
        var candidates = this.candidates == null ? null : new float[this.candidates.length][];
        if (candidates != null) {
            for (var i = 0; i < candidates.length; i++) {
                candidates[i] = this.candidates[i].clone();
            }
        }
        var endMantissa = this.endMantissa == null ? null : new int[this.endMantissa.length][];
        if (endMantissa != null) {
            for (var i = 0; i < endMantissa.length; i++) {
                endMantissa[i] = this.endMantissa[i].clone();
            }
        }
        var rawExponents = this.rawExponents == null ? null : new int[this.rawExponents.length][][];
        if (rawExponents != null) {
            for (var i = 0; i < rawExponents.length; i++) {
                rawExponents[i] = new int[this.rawExponents[i].length][];
                for (var j = 0; j < rawExponents[i].length; j++) {
                    rawExponents[i][j] = this.rawExponents[i][j].clone();
                }
            }
        }
        var exponents = this.exponents == null ? null : new int[this.exponents.length][][];
        if (exponents != null) {
            for (var i = 0; i < exponents.length; i++) {
                exponents[i] = new int[this.exponents[i].length][];
                for (var j = 0; j < exponents[i].length; j++) {
                    exponents[i][j] = this.exponents[i][j].clone();
                }
            }
        }
        var strategies = this.strategies == null ? null : new int[this.strategies.length][];
        if (strategies != null) {
            for (var i = 0; i < strategies.length; i++) {
                strategies[i] = this.strategies[i].clone();
            }
        }
        var exponentCodes = this.exponentCodes == null ? null : new int[this.exponentCodes.length][][];
        if (exponentCodes != null) {
            for (var i = 0; i < exponentCodes.length; i++) {
                exponentCodes[i] = new int[this.exponentCodes[i].length][];
                for (var j = 0; j < exponentCodes[i].length; j++) {
                    exponentCodes[i][j] = this.exponentCodes[i][j].clone();
                }
            }
        }
        var exponentCodeCount = this.exponentCodeCount == null ? null : new int[this.exponentCodeCount.length][];
        if (exponentCodeCount != null) {
            for (var i = 0; i < exponentCodeCount.length; i++) {
                exponentCodeCount[i] = this.exponentCodeCount[i].clone();
            }
        }
        var masks = this.masks == null ? null : new int[this.masks.length][][];
        if (masks != null) {
            for (var i = 0; i < masks.length; i++) {
                masks[i] = new int[this.masks[i].length][];
                for (var j = 0; j < masks[i].length; j++) {
                    masks[i][j] = this.masks[i][j].clone();
                }
            }
        }
        var pointers = this.pointers == null ? null : new int[this.pointers.length][][];
        if (pointers != null) {
            for (var i = 0; i < pointers.length; i++) {
                pointers[i] = new int[this.pointers[i].length][];
                for (var j = 0; j < pointers[i].length; j++) {
                    pointers[i][j] = this.pointers[i][j].clone();
                }
            }
        }
        var maskOrigin = this.maskOrigin == null ? null : new int[this.maskOrigin.length][];
        if (maskOrigin != null) {
            for (var i = 0; i < maskOrigin.length; i++) {
                maskOrigin[i] = this.maskOrigin[i].clone();
            }
        }
        var slotTally = this.slotTally == null ? null : this.slotTally.clone();
        var rematrix = this.rematrix == null ? null : new boolean[this.rematrix.length][];
        if (rematrix != null) {
            for (var i = 0; i < rematrix.length; i++) {
                rematrix[i] = this.rematrix[i].clone();
            }
        }
        var rematrixBands = this.rematrixBands == null ? null : this.rematrixBands.clone();
        var frameStrategies = this.frameStrategies;
        var frameStrategyCodes = this.frameStrategyCodes == null ? null : new int[this.frameStrategyCodes.length][];
        if (frameStrategyCodes != null) {
            for (var i = 0; i < frameStrategyCodes.length; i++) {
                frameStrategyCodes[i] = this.frameStrategyCodes[i].clone();
            }
        }
        var appliedFrameStrategyCodes = this.appliedFrameStrategyCodes == null ? null : this.appliedFrameStrategyCodes.clone();
        var tokenValues = this.tokenValues == null ? null : this.tokenValues.clone();
        var tokenBits = this.tokenBits == null ? null : this.tokenBits.clone();
        var hybridSlots = this.hybridSlots == null ? null : this.hybridSlots.clone();
        var hybridFrame = this.hybridFrame;
        var ahtEncoder = this.ahtEncoder == null ? null : this.ahtEncoder.undo();
        var hybridValues = this.hybridValues == null ? null : new float[this.hybridValues.length][];
        if (hybridValues != null) {
            for (var i = 0; i < hybridValues.length; i++) {
                hybridValues[i] = this.hybridValues[i].clone();
            }
        }
        var gaqMode = this.gaqMode == null ? null : this.gaqMode.clone();
        var gaqGain = this.gaqGain == null ? null : new int[this.gaqGain.length][];
        if (gaqGain != null) {
            for (var i = 0; i < gaqGain.length; i++) {
                gaqGain[i] = this.gaqGain[i].clone();
            }
        }
        var firstDither = this.firstDither == null ? null : this.firstDither.clone();
        var hybridPlainNoise = this.hybridPlainNoise == null ? null : this.hybridPlainNoise.clone();
        var hybridPointers = this.hybridPointers == null ? null : this.hybridPointers.clone();
        var hybridIn = this.hybridIn == null ? null : this.hybridIn.clone();
        var hybridOut = this.hybridOut == null ? null : this.hybridOut.clone();
        var hybridBin = this.hybridBin == null ? null : this.hybridBin.clone();
        var gaqCodes = this.gaqCodes == null ? null : this.gaqCodes.clone();
        var gaqWidths = this.gaqWidths == null ? null : this.gaqWidths.clone();
        var windowed = this.windowed == null ? null : this.windowed.clone();
        var filteredGroup = this.filteredGroup == null ? null : new float[this.filteredGroup.length][];
        if (filteredGroup != null) {
            for (var i = 0; i < filteredGroup.length; i++) {
                filteredGroup[i] = this.filteredGroup[i].clone();
            }
        }
        var paddingState = this.paddingState == null ? null : this.paddingState.clone();
        var transients = this.transients == null ? null : new boolean[this.transients.length][];
        if (transients != null) {
            for (var i = 0; i < transients.length; i++) {
                transients[i] = this.transients[i].clone();
            }
        }
        var segmentPeaks = this.segmentPeaks == null ? null : this.segmentPeaks.clone();
        var groupShared = this.groupShared == null ? null : this.groupShared.clone();
        var limitUp = this.limitUp == null ? null : this.limitUp.clone();
        var limitDown = this.limitDown == null ? null : this.limitDown.clone();
        var groupMinimum = this.groupMinimum == null ? null : this.groupMinimum.clone();
        var runMinimum = this.runMinimum == null ? null : this.runMinimum.clone();
        var candidateExponents = this.candidateExponents == null ? null : this.candidateExponents.clone();
        var pairSums = this.pairSums == null ? null : this.pairSums.clone();
        var candidateMasks = this.candidateMasks == null ? null : new int[this.candidateMasks.length][];
        if (candidateMasks != null) {
            for (var i = 0; i < candidateMasks.length; i++) {
                candidateMasks[i] = this.candidateMasks[i].clone();
            }
        }
        var candidateParameters = new BitAllocation.Parameters[this.candidateParameters.length];
        for (var i = 0; i < candidateParameters.length; i++) {
            candidateParameters[i] = new BitAllocation.Parameters();
            candidateParameters[i].copyFrom(this.candidateParameters[i]);
        }
        var runCost = this.runCost == null ? null : new long[this.runCost.length][][][];
        if (runCost != null) {
            for (var i = 0; i < this.runCost.length; i++) {
                runCost[i] = new long[this.runCost[i].length][][];
                for (var j = 0; j < this.runCost[i].length; j++) {
                    runCost[i][j] = new long[this.runCost[i][j].length][];
                    for (var k = 0; k < this.runCost[i][j].length; k++) {
                        runCost[i][j][k] = this.runCost[i][j][k].clone();
                    }
                }
            }
        }
        var bestCost = this.bestCost == null ? null : new long[this.bestCost.length][];
        if (bestCost != null) {
            for (var i = 0; i < bestCost.length; i++) {
                bestCost[i] = this.bestCost[i].clone();
            }
        }
        var bestFirst = this.bestFirst == null ? null : new int[this.bestFirst.length][][];
        if (bestFirst != null) {
            for (var i = 0; i < bestFirst.length; i++) {
                bestFirst[i] = new int[this.bestFirst[i].length][];
                for (var j = 0; j < bestFirst[i].length; j++) {
                    bestFirst[i][j] = this.bestFirst[i][j].clone();
                }
            }
        }
        var bestStrategy = this.bestStrategy == null ? null : new int[this.bestStrategy.length][][];
        if (bestStrategy != null) {
            for (var i = 0; i < bestStrategy.length; i++) {
                bestStrategy[i] = new int[this.bestStrategy[i].length][];
                for (var j = 0; j < bestStrategy[i].length; j++) {
                    bestStrategy[i][j] = this.bestStrategy[i][j].clone();
                }
            }
        }
        var costedStrategies = this.costedStrategies == null ? null : new int[this.costedStrategies.length][];
        if (costedStrategies != null) {
            for (var i = 0; i < costedStrategies.length; i++) {
                costedStrategies[i] = this.costedStrategies[i].clone();
            }
        }
        var splitFirstCost = this.splitFirstCost == null ? null : new long[this.splitFirstCost.length][];
        if (splitFirstCost != null) {
            for (var i = 0; i < splitFirstCost.length; i++) {
                splitFirstCost[i] = this.splitFirstCost[i].clone();
            }
        }
        var splitLastCost = this.splitLastCost == null ? null : new long[this.splitLastCost.length][];
        if (splitLastCost != null) {
            for (var i = 0; i < splitLastCost.length; i++) {
                splitLastCost[i] = this.splitLastCost[i].clone();
            }
        }
        var chainRuns = this.chainRuns == null ? null : this.chainRuns.clone();
        var splitMinimum = this.splitMinimum == null ? null : this.splitMinimum.clone();
        var splitPenalty = this.splitPenalty == null ? null : this.splitPenalty.clone();
        var splitBits = this.splitBits == null ? null : this.splitBits.clone();
        var strategySyntaxCost = this.strategySyntaxCost == null ? null : new long[this.strategySyntaxCost.length][];
        if (strategySyntaxCost != null) {
            for (var i = 0; i < strategySyntaxCost.length; i++) {
                strategySyntaxCost[i] = this.strategySyntaxCost[i].clone();
            }
        }
        var useFrameStrategies = this.useFrameStrategies == null ? null : this.useFrameStrategies.clone();
        var grouping = this.grouping == null ? null : this.grouping.clone();
        var syntax = this.syntax == null ? null : this.syntax.undo();
        var highPass = this.highPass == null ? null : this.highPass.clone();
        var heldFrames = new ArrayList<>(this.heldFrames);
        var runs = new Runnable[this.runs.length][];
        for (var i = 0; i < runs.length; i++) {
            runs[i] = new Runnable[this.runs[i].length];
            for (var j = 0; j < runs[i].length; j++) {
                runs[i][j] = this.runs[i][j] == null ? null : this.runs[i][j].undo();
            }
        }
        return () -> {
            if (spx != null) {
                spx.run();
            }
            if (preNoise != null) {
                preNoise.run();
            }
            if (dynamicRange != null) {
                System.arraycopy(dynamicRange, 0, this.dynamicRange, 0, dynamicRange.length);
            }
            this.compression = compression;
            this.preNoiseFlagBit = preNoiseFlagBit;
            this.preNoiseDataBit = preNoiseDataBit;
            if (preNoiseDecoded != null) {
                for (var i = 0; i < preNoiseDecoded.length; i++) {
                    System.arraycopy(preNoiseDecoded[i], 0, this.preNoiseDecoded[i], 0, preNoiseDecoded[i].length);
                }
            }
            if (preNoiseOriginal != null) {
                for (var i = 0; i < preNoiseOriginal.length; i++) {
                    System.arraycopy(preNoiseOriginal[i], 0, this.preNoiseOriginal[i], 0, preNoiseOriginal[i].length);
                }
            }
            if (reconstructed != null) {
                for (var i = 0; i < reconstructed.length; i++) {
                    System.arraycopy(reconstructed[i], 0, this.reconstructed[i], 0, reconstructed[i].length);
                }
            }
            if (ditherPower != null) {
                for (var i = 0; i < ditherPower.length; i++) {
                    System.arraycopy(ditherPower[i], 0, this.ditherPower[i], 0, ditherPower[i].length);
                }
            }
            if (couplingStructure != null) {
                System.arraycopy(couplingStructure, 0, this.couplingStructure, 0, couplingStructure.length);
            }
            if (couplingBandStart != null) {
                System.arraycopy(couplingBandStart, 0, this.couplingBandStart, 0, couplingBandStart.length);
            }
            this.paddingDebt = paddingDebt;
            this.blockCount = blockCount;
            this.referenceOffset = referenceOffset;
            if (quantizedCodes != null) {
                for (var i = 0; i < quantizedCodes.length; i++) {
                    for (var j = 0; j < quantizedCodes[i].length; j++) {
                        for (var k = 0; k < quantizedCodes[i][j].length; k++) {
                            System.arraycopy(quantizedCodes[i][j][k], 0, this.quantizedCodes[i][j][k], 0, quantizedCodes[i][j][k].length);
                        }
                    }
                }
            }
            if (quantizedOffset != null) {
                System.arraycopy(quantizedOffset, 0, this.quantizedOffset, 0, quantizedOffset.length);
            }
            this.reuseCode = reuseCode;
            this.appliedCode = appliedCode;
            if (chainKeys != null) {
                for (var i = 0; i < chainKeys.length; i++) {
                    System.arraycopy(chainKeys[i], 0, this.chainKeys[i], 0, chainKeys[i].length);
                }
            }
            if (transform != null) {
                transform.run();
            }
            if (allocation != null) {
                allocation.run();
            }
            this.parameters.copyFrom(parameters);
            this.codeFrom = codeFrom;
            this.codeTo = codeTo;
            this.preferredCode = preferredCode;
            this.dbPerBitCode = dbPerBitCode;
            if (history != null) {
                for (var i = 0; i < history.length; i++) {
                    System.arraycopy(history[i], 0, this.history[i], 0, history[i].length);
                }
            }
            if (filterState != null) {
                for (var i = 0; i < filterState.length; i++) {
                    System.arraycopy(filterState[i], 0, this.filterState[i], 0, filterState[i].length);
                }
            }
            if (lastPeaks != null) {
                for (var i = 0; i < lastPeaks.length; i++) {
                    System.arraycopy(lastPeaks[i], 0, this.lastPeaks[i], 0, lastPeaks[i].length);
                }
            }
            if (previousShort != null) {
                System.arraycopy(previousShort, 0, this.previousShort, 0, previousShort.length);
            }
            if (coefficients != null) {
                for (var i = 0; i < coefficients.length; i++) {
                    for (var j = 0; j < coefficients[i].length; j++) {
                        System.arraycopy(coefficients[i][j], 0, this.coefficients[i][j], 0, coefficients[i][j].length);
                    }
                }
            }
            if (savedHistory != null) {
                for (var i = 0; i < savedHistory.length; i++) {
                    System.arraycopy(savedHistory[i], 0, this.savedHistory[i], 0, savedHistory[i].length);
                }
            }
            if (savedFilterState != null) {
                for (var i = 0; i < savedFilterState.length; i++) {
                    System.arraycopy(savedFilterState[i], 0, this.savedFilterState[i], 0, savedFilterState[i].length);
                }
            }
            if (savedPeaks != null) {
                for (var i = 0; i < savedPeaks.length; i++) {
                    System.arraycopy(savedPeaks[i], 0, this.savedPeaks[i], 0, savedPeaks[i].length);
                }
            }
            if (savedPreviousShort != null) {
                System.arraycopy(savedPreviousShort, 0, this.savedPreviousShort, 0, savedPreviousShort.length);
            }
            if (shortBlocks != null) {
                for (var i = 0; i < shortBlocks.length; i++) {
                    System.arraycopy(shortBlocks[i], 0, this.shortBlocks[i], 0, shortBlocks[i].length);
                }
            }
            if (ditherFlags != null) {
                for (var i = 0; i < ditherFlags.length; i++) {
                    System.arraycopy(ditherFlags[i], 0, this.ditherFlags[i], 0, ditherFlags[i].length);
                }
            }
            if (couplingInUse != null) {
                System.arraycopy(couplingInUse, 0, this.couplingInUse, 0, couplingInUse.length);
            }
            if (couplingStrategy != null) {
                System.arraycopy(couplingStrategy, 0, this.couplingStrategy, 0, couplingStrategy.length);
            }
            if (coupled != null) {
                for (var i = 0; i < coupled.length; i++) {
                    System.arraycopy(coupled[i], 0, this.coupled[i], 0, coupled[i].length);
                }
            }
            if (coordinatesSent != null) {
                for (var i = 0; i < coordinatesSent.length; i++) {
                    System.arraycopy(coordinatesSent[i], 0, this.coordinatesSent[i], 0, coordinatesSent[i].length);
                }
            }
            if (coordinateMaster != null) {
                for (var i = 0; i < coordinateMaster.length; i++) {
                    System.arraycopy(coordinateMaster[i], 0, this.coordinateMaster[i], 0, coordinateMaster[i].length);
                }
            }
            if (coordinateExponents != null) {
                for (var i = 0; i < coordinateExponents.length; i++) {
                    for (var j = 0; j < coordinateExponents[i].length; j++) {
                        System.arraycopy(coordinateExponents[i][j], 0, this.coordinateExponents[i][j], 0, coordinateExponents[i][j].length);
                    }
                }
            }
            if (coordinateMantissas != null) {
                for (var i = 0; i < coordinateMantissas.length; i++) {
                    for (var j = 0; j < coordinateMantissas[i].length; j++) {
                        System.arraycopy(coordinateMantissas[i][j], 0, this.coordinateMantissas[i][j], 0, coordinateMantissas[i][j].length);
                    }
                }
            }
            if (phaseFlags != null) {
                for (var i = 0; i < phaseFlags.length; i++) {
                    System.arraycopy(phaseFlags[i], 0, this.phaseFlags[i], 0, phaseFlags[i].length);
                }
            }
            if (currentPhase != null) {
                System.arraycopy(currentPhase, 0, this.currentPhase, 0, currentPhase.length);
            }
            if (candidatePhase != null) {
                System.arraycopy(candidatePhase, 0, this.candidatePhase, 0, candidatePhase.length);
            }
            if (currentCoordinates != null) {
                for (var i = 0; i < currentCoordinates.length; i++) {
                    System.arraycopy(currentCoordinates[i], 0, this.currentCoordinates[i], 0, currentCoordinates[i].length);
                }
            }
            if (blockCoordinates != null) {
                for (var i = 0; i < blockCoordinates.length; i++) {
                    for (var j = 0; j < blockCoordinates[i].length; j++) {
                        System.arraycopy(blockCoordinates[i][j], 0, this.blockCoordinates[i][j], 0, blockCoordinates[i][j].length);
                    }
                }
            }
            if (eligible != null) {
                System.arraycopy(eligible, 0, this.eligible, 0, eligible.length);
            }
            if (memberEnergy != null) {
                System.arraycopy(memberEnergy, 0, this.memberEnergy, 0, memberEnergy.length);
            }
            if (memberError != null) {
                System.arraycopy(memberError, 0, this.memberError, 0, memberError.length);
            }
            if (slotNoise != null) {
                System.arraycopy(slotNoise, 0, this.slotNoise, 0, slotNoise.length);
            }
            if (previousNoise != null) {
                System.arraycopy(previousNoise, 0, this.previousNoise, 0, previousNoise.length);
            }
            if (bandEnergy != null) {
                for (var i = 0; i < bandEnergy.length; i++) {
                    System.arraycopy(bandEnergy[i], 0, this.bandEnergy[i], 0, bandEnergy[i].length);
                }
            }
            if (candidates != null) {
                for (var i = 0; i < candidates.length; i++) {
                    System.arraycopy(candidates[i], 0, this.candidates[i], 0, candidates[i].length);
                }
            }
            if (endMantissa != null) {
                for (var i = 0; i < endMantissa.length; i++) {
                    System.arraycopy(endMantissa[i], 0, this.endMantissa[i], 0, endMantissa[i].length);
                }
            }
            if (rawExponents != null) {
                for (var i = 0; i < rawExponents.length; i++) {
                    for (var j = 0; j < rawExponents[i].length; j++) {
                        System.arraycopy(rawExponents[i][j], 0, this.rawExponents[i][j], 0, rawExponents[i][j].length);
                    }
                }
            }
            if (exponents != null) {
                for (var i = 0; i < exponents.length; i++) {
                    for (var j = 0; j < exponents[i].length; j++) {
                        System.arraycopy(exponents[i][j], 0, this.exponents[i][j], 0, exponents[i][j].length);
                    }
                }
            }
            if (strategies != null) {
                for (var i = 0; i < strategies.length; i++) {
                    System.arraycopy(strategies[i], 0, this.strategies[i], 0, strategies[i].length);
                }
            }
            if (exponentCodes != null) {
                for (var i = 0; i < exponentCodes.length; i++) {
                    for (var j = 0; j < exponentCodes[i].length; j++) {
                        System.arraycopy(exponentCodes[i][j], 0, this.exponentCodes[i][j], 0, exponentCodes[i][j].length);
                    }
                }
            }
            if (exponentCodeCount != null) {
                for (var i = 0; i < exponentCodeCount.length; i++) {
                    System.arraycopy(exponentCodeCount[i], 0, this.exponentCodeCount[i], 0, exponentCodeCount[i].length);
                }
            }
            if (masks != null) {
                for (var i = 0; i < masks.length; i++) {
                    for (var j = 0; j < masks[i].length; j++) {
                        System.arraycopy(masks[i][j], 0, this.masks[i][j], 0, masks[i][j].length);
                    }
                }
            }
            if (pointers != null) {
                for (var i = 0; i < pointers.length; i++) {
                    for (var j = 0; j < pointers[i].length; j++) {
                        System.arraycopy(pointers[i][j], 0, this.pointers[i][j], 0, pointers[i][j].length);
                    }
                }
            }
            if (maskOrigin != null) {
                for (var i = 0; i < maskOrigin.length; i++) {
                    System.arraycopy(maskOrigin[i], 0, this.maskOrigin[i], 0, maskOrigin[i].length);
                }
            }
            if (slotTally != null) {
                System.arraycopy(slotTally, 0, this.slotTally, 0, slotTally.length);
            }
            if (rematrix != null) {
                for (var i = 0; i < rematrix.length; i++) {
                    System.arraycopy(rematrix[i], 0, this.rematrix[i], 0, rematrix[i].length);
                }
            }
            if (rematrixBands != null) {
                System.arraycopy(rematrixBands, 0, this.rematrixBands, 0, rematrixBands.length);
            }
            this.frameStrategies = frameStrategies;
            if (frameStrategyCodes != null) {
                for (var i = 0; i < frameStrategyCodes.length; i++) {
                    System.arraycopy(frameStrategyCodes[i], 0, this.frameStrategyCodes[i], 0, frameStrategyCodes[i].length);
                }
            }
            if (appliedFrameStrategyCodes != null) {
                System.arraycopy(appliedFrameStrategyCodes, 0, this.appliedFrameStrategyCodes, 0, appliedFrameStrategyCodes.length);
            }
            if (tokenValues != null) {
                System.arraycopy(tokenValues, 0, this.tokenValues, 0, tokenValues.length);
            }
            if (tokenBits != null) {
                System.arraycopy(tokenBits, 0, this.tokenBits, 0, tokenBits.length);
            }
            if (hybridSlots != null) {
                System.arraycopy(hybridSlots, 0, this.hybridSlots, 0, hybridSlots.length);
            }
            this.hybridFrame = hybridFrame;
            if (ahtEncoder != null) {
                ahtEncoder.run();
            }
            if (hybridValues != null) {
                for (var i = 0; i < hybridValues.length; i++) {
                    System.arraycopy(hybridValues[i], 0, this.hybridValues[i], 0, hybridValues[i].length);
                }
            }
            if (gaqMode != null) {
                System.arraycopy(gaqMode, 0, this.gaqMode, 0, gaqMode.length);
            }
            if (gaqGain != null) {
                for (var i = 0; i < gaqGain.length; i++) {
                    System.arraycopy(gaqGain[i], 0, this.gaqGain[i], 0, gaqGain[i].length);
                }
            }
            if (firstDither != null) {
                System.arraycopy(firstDither, 0, this.firstDither, 0, firstDither.length);
            }
            if (hybridPlainNoise != null) {
                System.arraycopy(hybridPlainNoise, 0, this.hybridPlainNoise, 0, hybridPlainNoise.length);
            }
            if (hybridPointers != null) {
                System.arraycopy(hybridPointers, 0, this.hybridPointers, 0, hybridPointers.length);
            }
            if (hybridIn != null) {
                System.arraycopy(hybridIn, 0, this.hybridIn, 0, hybridIn.length);
            }
            if (hybridOut != null) {
                System.arraycopy(hybridOut, 0, this.hybridOut, 0, hybridOut.length);
            }
            if (hybridBin != null) {
                System.arraycopy(hybridBin, 0, this.hybridBin, 0, hybridBin.length);
            }
            if (gaqCodes != null) {
                System.arraycopy(gaqCodes, 0, this.gaqCodes, 0, gaqCodes.length);
            }
            if (gaqWidths != null) {
                System.arraycopy(gaqWidths, 0, this.gaqWidths, 0, gaqWidths.length);
            }
            if (windowed != null) {
                System.arraycopy(windowed, 0, this.windowed, 0, windowed.length);
            }
            if (filteredGroup != null) {
                for (var i = 0; i < filteredGroup.length; i++) {
                    System.arraycopy(filteredGroup[i], 0, this.filteredGroup[i], 0, filteredGroup[i].length);
                }
            }
            if (paddingState != null) {
                System.arraycopy(paddingState, 0, this.paddingState, 0, paddingState.length);
            }
            if (transients != null) {
                for (var i = 0; i < transients.length; i++) {
                    System.arraycopy(transients[i], 0, this.transients[i], 0, transients[i].length);
                }
            }
            if (segmentPeaks != null) {
                System.arraycopy(segmentPeaks, 0, this.segmentPeaks, 0, segmentPeaks.length);
            }
            if (groupShared != null) {
                System.arraycopy(groupShared, 0, this.groupShared, 0, groupShared.length);
            }
            if (limitUp != null) {
                System.arraycopy(limitUp, 0, this.limitUp, 0, limitUp.length);
            }
            if (limitDown != null) {
                System.arraycopy(limitDown, 0, this.limitDown, 0, limitDown.length);
            }
            if (groupMinimum != null) {
                System.arraycopy(groupMinimum, 0, this.groupMinimum, 0, groupMinimum.length);
            }
            if (runMinimum != null) {
                System.arraycopy(runMinimum, 0, this.runMinimum, 0, runMinimum.length);
            }
            if (candidateExponents != null) {
                System.arraycopy(candidateExponents, 0, this.candidateExponents, 0, candidateExponents.length);
            }
            if (pairSums != null) {
                System.arraycopy(pairSums, 0, this.pairSums, 0, pairSums.length);
            }
            if (candidateMasks != null) {
                for (var i = 0; i < candidateMasks.length; i++) {
                    System.arraycopy(candidateMasks[i], 0, this.candidateMasks[i], 0, candidateMasks[i].length);
                }
            }
            for (var i = 0; i < candidateParameters.length; i++) {
                this.candidateParameters[i].copyFrom(candidateParameters[i]);
            }
            if (runCost != null) {
                for (var i = 0; i < runCost.length; i++) {
                    for (var j = 0; j < runCost[i].length; j++) {
                        for (var k = 0; k < runCost[i][j].length; k++) {
                            System.arraycopy(runCost[i][j][k], 0, this.runCost[i][j][k], 0, runCost[i][j][k].length);
                        }
                    }
                }
            }
            if (bestCost != null) {
                for (var i = 0; i < bestCost.length; i++) {
                    System.arraycopy(bestCost[i], 0, this.bestCost[i], 0, bestCost[i].length);
                }
            }
            if (bestFirst != null) {
                for (var i = 0; i < bestFirst.length; i++) {
                    for (var j = 0; j < bestFirst[i].length; j++) {
                        System.arraycopy(bestFirst[i][j], 0, this.bestFirst[i][j], 0, bestFirst[i][j].length);
                    }
                }
            }
            if (bestStrategy != null) {
                for (var i = 0; i < bestStrategy.length; i++) {
                    for (var j = 0; j < bestStrategy[i].length; j++) {
                        System.arraycopy(bestStrategy[i][j], 0, this.bestStrategy[i][j], 0, bestStrategy[i][j].length);
                    }
                }
            }
            if (costedStrategies != null) {
                for (var i = 0; i < costedStrategies.length; i++) {
                    System.arraycopy(costedStrategies[i], 0, this.costedStrategies[i], 0, costedStrategies[i].length);
                }
            }
            if (splitFirstCost != null) {
                for (var i = 0; i < splitFirstCost.length; i++) {
                    System.arraycopy(splitFirstCost[i], 0, this.splitFirstCost[i], 0, splitFirstCost[i].length);
                }
            }
            if (splitLastCost != null) {
                for (var i = 0; i < splitLastCost.length; i++) {
                    System.arraycopy(splitLastCost[i], 0, this.splitLastCost[i], 0, splitLastCost[i].length);
                }
            }
            if (chainRuns != null) {
                System.arraycopy(chainRuns, 0, this.chainRuns, 0, chainRuns.length);
            }
            if (splitMinimum != null) {
                System.arraycopy(splitMinimum, 0, this.splitMinimum, 0, splitMinimum.length);
            }
            if (splitPenalty != null) {
                System.arraycopy(splitPenalty, 0, this.splitPenalty, 0, splitPenalty.length);
            }
            if (splitBits != null) {
                System.arraycopy(splitBits, 0, this.splitBits, 0, splitBits.length);
            }
            if (strategySyntaxCost != null) {
                for (var i = 0; i < strategySyntaxCost.length; i++) {
                    System.arraycopy(strategySyntaxCost[i], 0, this.strategySyntaxCost[i], 0, strategySyntaxCost[i].length);
                }
            }
            if (useFrameStrategies != null) {
                System.arraycopy(useFrameStrategies, 0, this.useFrameStrategies, 0, useFrameStrategies.length);
            }
            if (grouping != null) {
                System.arraycopy(grouping, 0, this.grouping, 0, grouping.length);
            }
            if (syntax != null) {
                syntax.run();
            }
            if (highPass != null) {
                System.arraycopy(highPass, 0, this.highPass, 0, highPass.length);
            }
            this.heldFrames.clear();
            this.heldFrames.addAll(heldFrames);
            for (var row : runs) {
                for (var undo : row) {
                    if (undo != null) {
                        undo.run();
                    }
                }
            }
        };
    }
}
