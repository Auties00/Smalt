/* Ports vo-aacenc 0.1.3 (aacenc/src/psy_main.c, adj_thr.c, pre_echo_control.c).
   Copyright 2003-2010 VisualOn, Inc.; Apache License 2.0.
   Modified for Smalt. */
package com.github.auties00.smalt.audio.aac.internal;

import com.github.auties00.smalt.audio.aac.internal.usac.ArithmeticEncoder;
import com.github.auties00.smalt.internal.bits.MsbBitWriter;

import java.util.Arrays;

/**
 * Encodes one channel of an AAC Low Complexity stream, frame after frame.
 *
 * <p>For each frame the engine calls {@link #analyze} (forward MDCT, low-pass, psychoacoustic
 * thresholds, TNS, window grouping), optionally lets M/S stereo rewrite the grouped spectra of a
 * channel pair, calls {@link #prepare()}, then evaluates {@link #quantize} at several rate
 * control parameters and finally {@link #write writes} the chosen one. Band arrays
 * are indexed {@code group * MAX_BANDS + band}; the grouped spectrum stores each group band by
 * band and, within a band, window by window, which is the order of the spectral data syntax.
 *
 * @implNote This implementation's psychoacoustic model and rate control follow 3GPP TS 26.403:
 * thresholds are
 * the band energies lowered by a signal-to-mask ratio, spread across bands, floored by the
 * threshold in quiet and limited by pre-echo control; the rate control raises them uniformly in the fourth-root
 * (loudness) domain while avoiding spectral holes, and the scalefactor of each band starts from
 * the estimate {@code 8/3 log2(6.75 T / sum sqrt|x|)} and is refined by measuring the actual
 * quantization error. Unlike that encoder, long windows estimate each band's tonality from its
 * spectral flatness and, at low and medium bitrates, mask noise-like bands up to 7 dB closer to
 * their energy than tonal ones, the rate control searches
 * on exact bit counts, and sections are planned optimally by dynamic programming.
 */
public final class EncoderChannel {
    /**
     * The stride of band-indexed arrays.
     */
    public static final int MAX_BANDS = ChannelStream.MAX_BANDS;

    /**
     * The masking ratio of tonal bands and of short windows: thresholds sit 29 dB below band
     * energies.
     */
    private static final float MASKING_RATIO = (float) StrictMath.pow(10, -2.9);

    /**
     * The signal-to-mask ratio of a tonal band, in decibels.
     */
    private static final float TONAL_SMR = 29;

    /**
     * The largest reduction of the signal-to-mask ratio of a noise-like band, in decibels.
     */
    private static final float NOISE_RELIEF = 7;

    /**
     * The spectral flatness, in decibels, at and below which a band counts as fully tonal.
     */
    private static final float TONAL_FLATNESS = -30;

    /**
     * The fewest lines over which a band's spectral flatness is measured; narrower bands borrow
     * lines from their neighbors.
     */
    private static final int FLATNESS_LINES = 16;

    /**
     * The factor by which a threshold may exceed the previous frame's (pre-echo control).
     */
    private static final float PRE_ECHO_INCREASE = 2;

    /**
     * The fraction of the original threshold pre-echo control always keeps.
     */
    private static final float PRE_ECHO_FLOOR = 0.01f;

    /**
     * The bitrate per channel at and below which perceptual noise substitution and intensity stereo start at their
     * lowest frequency.
     */
    private static final float TOOL_LOW_RATE = 16000;

    /**
     * The bitrate per channel at and above which perceptual noise substitution and intensity stereo start at their
     * highest frequency.
     */
    private static final float TOOL_HIGH_RATE = 64000;

    /**
     * The lowest frequency, in hertz, perceptual noise substitution starts at.
     */
    private static final float NOISE_START_LOW = 4000;

    /**
     * The highest frequency, in hertz, perceptual noise substitution starts at.
     */
    private static final float NOISE_START_HIGH = 12000;

    /**
     * The bitrate per channel above which perceptual noise substitution is not used: there are enough bits to code
     * noise-like bands as they are.
     */
    private static final int NOISE_MAX_RATE = 80000;

    /**
     * The lowest frequency, in hertz, intensity stereo starts at.
     */
    private static final float INTENSITY_START_LOW = 6000;

    /**
     * The highest frequency, in hertz, intensity stereo starts at.
     */
    private static final float INTENSITY_START_HIGH = 15000;

    /**
     * The bitrate per channel above which intensity stereo is not used.
     */
    private static final int INTENSITY_MAX_RATE = 96000;

    /**
     * The spectral flatness, in decibels, at and above which a band counts as noise-like for perceptual noise
     * substitution; the lines of white noise, real MDCT coefficients, have an expected flatness of -5.5 dB.
     */
    private static final double NOISE_FLATNESS = -8;

    /**
     * The fewest lines of a band coded by perceptual noise substitution, below which its flatness says little.
     */
    private static final int NOISE_MIN_LINES = 8;

    /**
     * The first line USAC noise filling fills in long windows of 1024 lines ({@code noiseFillingStartOffset}).
     */
    private static final int NOISE_START_LONG = 160;

    /**
     * The first line USAC noise filling fills in short windows of 128 lines.
     */
    private static final int NOISE_START_SHORT = 20;

    /**
     * The window grouping used for each attack position (3GPP TS 26.403).
     */
    private static final int[][] GROUPING = {
            {1, 3, 3, 1}, {1, 1, 3, 3}, {2, 1, 3, 2}, {3, 1, 3, 1}, {3, 1, 1, 3}, {3, 2, 1, 2}, {3, 3, 1, 1}, {3, 3, 1, 1}
    };

    /**
     * The DSP kernel.
     */
    private final AacKernel kernel;

    /**
     * The number of spectral lines of a frame, 1024 or 960.
     */
    private final int length;

    /**
     * The number of spectral lines of a short window.
     */
    private final int shortLength;

    /**
     * The signal-to-mask ratio of a noise-like band at this channel's bitrate, in decibels.
     */
    private float noiseSmr;

    /**
     * The long-window band layout.
     */
    private BandLayout longLayout;

    /**
     * The short-window band layout.
     */
    private BandLayout shortLayout;

    /**
     * The long-window TNS encoder, or {@code null} when TNS is disabled.
     */
    private TnsEncoder longTns;

    /**
     * The short-window TNS encoder, or {@code null} when TNS is disabled.
     */
    private TnsEncoder shortTns;

    /**
     * The forward transform.
     */
    private final ForwardMdct mdct;

    /**
     * The attack detector.
     */
    private final TransientDetector detector;

    /**
     * The window sequence of the current frame.
     */
    private int sequence;

    /**
     * The window shape of the current frame.
     */
    private int shape;

    /**
     * The window shape of the previous frame.
     */
    private int previousShape;

    /**
     * Whether a frame was analyzed: the first takes the sine window shape, whose left half decoders agree on, as
     * they take either the sine shape or the first frame's own one before it.
     */
    private boolean started;

    /**
     * The number of window groups.
     */
    private int groupCount;

    /**
     * The number of windows in each group.
     */
    private final int[] groupLengths = new int[8];

    /**
     * The band layout of the current frame.
     */
    private BandLayout layout;

    /**
     * The spectrum in window order.
     */
    private final float[] spectrum;

    /**
     * The spectrum in grouped order.
     */
    private final float[] grouped;

    /**
     * The magnitudes of the grouped spectrum.
     */
    private final float[] magnitude;

    /**
     * The 3/4 powers of the magnitudes.
     */
    private final float[] power34;

    /**
     * The quantized magnitudes, then the signed quantized values.
     */
    private final int[] quant;

    /**
     * The scratch quantized magnitudes of distortion measurements.
     */
    private final int[] scratch;

    /**
     * The first grouped line of each band.
     */
    private final int[] bandStart = new int[8 * MAX_BANDS];

    /**
     * The grouped line after the last of each band.
     */
    private final int[] bandEnd = new int[8 * MAX_BANDS];

    /**
     * The energy of each band.
     */
    private final float[] energy = new float[8 * MAX_BANDS];

    /**
     * The psychoacoustic threshold of each band.
     */
    private final float[] threshold = new float[8 * MAX_BANDS];

    /**
     * The minimum threshold-to-energy ratio of each band.
     */
    private final float[] minSnr = new float[8 * MAX_BANDS];

    /**
     * The fourth root of the psychoacoustic threshold of each band.
     */
    private final float[] thresholdRoot = new float[8 * MAX_BANDS];

    /**
     * The sum of the square roots of the magnitudes of each band.
     */
    private final float[] formFactor = new float[8 * MAX_BANDS];

    /**
     * The smallest scalefactor that keeps each band's quantized magnitudes in range.
     */
    private final int[] minScalefactor = new int[8 * MAX_BANDS];

    /**
     * The scalefactor of each band.
     */
    private final int[] scalefactors = new int[8 * MAX_BANDS];

    /**
     * The largest quantized magnitude of each band.
     */
    private final int[] maxQuant = new int[8 * MAX_BANDS];

    /**
     * The codebook of each band.
     */
    private final int[] books = new int[8 * MAX_BANDS];

    /**
     * The codebook costs of the bands of one group.
     */
    private final int[] costs = new int[MAX_BANDS * SpectralCoder.BOOKS];

    /**
     * The scratch per-window band energies and thresholds of short windows.
     */
    private final float[] windowEnergy = new float[8 * 16];

    /**
     * The scratch per-window thresholds of short windows.
     */
    private final float[] windowThreshold = new float[8 * 16];

    /**
     * The long-window thresholds of the previous frame, for pre-echo control.
     */
    private final float[] previousLong = new float[MAX_BANDS];

    /**
     * Whether {@link #previousLong} holds usable thresholds.
     */
    private boolean previousLongValid;

    /**
     * The thresholds of the last short window analyzed, for pre-echo control.
     */
    private final float[] previousShort = new float[16];

    /**
     * Whether {@link #previousShort} holds usable thresholds.
     */
    private boolean previousShortValid;

    /**
     * The TNS filter order of each window, 0 when off.
     */
    private final int[] tnsOrders = new int[8];

    /**
     * The quantized TNS coefficients of each window, 12 per window.
     */
    private final int[] tnsIndexes = new int[8 * 12];

    /**
     * Whether any window of the frame uses TNS.
     */
    private boolean tnsActive;

    /**
     * The number of bands transmitted per group.
     */
    private int maxBands;

    /**
     * The global gain.
     */
    private int globalGain;

    /**
     * The number of scalefactors per band whose distortion is memoized.
     */
    private static final int MEMO_SPAN = 64;

    /**
     * The memoized distortion of each band at each scalefactor from the band's bound upwards,
     * {@link #MEMO_SPAN} per band.
     */
    private final float[] distortionMemo = new float[8 * MAX_BANDS * MEMO_SPAN];

    /**
     * The frame stamp of each memoized distortion.
     */
    private final int[] memoStamp = new int[8 * MAX_BANDS * MEMO_SPAN];

    /**
     * The stamp of the current frame's memoized distortions.
     */
    private int frameStamp;

    /**
     * The scalefactor each band's lines in {@link #quant} were last quantized with, or {@code -1}
     * when they were cleared; valid when {@link #quantStamp} holds the current frame's stamp.
     */
    private final int[] quantScalefactor = new int[8 * MAX_BANDS];

    /**
     * The frame stamp of each band's {@link #quantScalefactor}.
     */
    private final int[] quantStamp = new int[8 * MAX_BANDS];

    /**
     * The largest quantized magnitude of each band's last quantization.
     */
    private final int[] quantPeak = new int[8 * MAX_BANDS];

    /**
     * The codebook costs of each band's last counting, {@link SpectralCoder#BOOKS} per band.
     */
    private final int[] costMemo = new int[8 * MAX_BANDS * SpectralCoder.BOOKS];

    /**
     * The frame stamp of each band's {@link #costMemo} entry.
     */
    private final int[] costStamp = new int[8 * MAX_BANDS];

    /**
     * The quantization scalefactor each band's {@link #costMemo} entry was counted from.
     */
    private final int[] costScalefactor = new int[8 * MAX_BANDS];

    /**
     * Whether each band's {@link #costMemo} entry was counted exhaustively.
     */
    private final boolean[] costExhaustive = new boolean[8 * MAX_BANDS];

    /**
     * The quantized TNS coefficients of the window being analyzed.
     */
    private final int[] tnsScratch = new int[12];

    /**
     * The codebook scratch of section planning and writing.
     */
    private final int[] bookScratch = new int[MAX_BANDS];

    /**
     * The section planner of this channel.
     */
    private final SpectralCoder coder = new SpectralCoder();

    /**
     * The codebook costs of a run of bands that does not start at band 0, for section planning.
     */
    private final int[] segmentCosts = new int[MAX_BANDS * SpectralCoder.BOOKS];

    /**
     * The sampling rate in hertz.
     */
    private int sampleRate;

    /**
     * The bitrate per channel in bits per second.
     */
    private int channelBitrate;

    /**
     * Whether perceptual noise substitution may code noise-like bands.
     */
    private boolean noiseSubstitution;

    /**
     * Whether intensity stereo may code the bands of a channel pair's second channel.
     */
    private boolean intensityStereo;

    /**
     * The codebook forced on each band of the current frame: {@link Codebooks#NOISE_HCB},
     * {@link Codebooks#INTENSITY_HCB}, {@link Codebooks#INTENSITY_HCB2}, or {@link Codebooks#ZERO_HCB} for a band
     * whose spectrum is quantized.
     */
    private final int[] specialBooks = new int[8 * MAX_BANDS];

    /**
     * The noise energy or intensity position wanted for each band with a forced codebook.
     */
    private final int[] specialValues = new int[8 * MAX_BANDS];

    /**
     * The noise energy or intensity position coded for each band with a forced codebook, after the limits of the
     * differential coding.
     */
    private final int[] codedValues = new int[8 * MAX_BANDS];

    /**
     * Whether each long-window band of the current frame is noise-like, measured before TNS.
     */
    private final boolean[] noiseLike = new boolean[MAX_BANDS];

    /**
     * The arithmetic coder of the USAC spectral data, created on the first USAC frame.
     */
    private ArithmeticEncoder arithmetic;

    /**
     * The quantized lines of the frame window by window, the order of the USAC spectral data.
     */
    private int[] windowLines;

    /**
     * The USAC {@code noise_level} of the frame, 0 when noise filling adds nothing.
     */
    private int noiseLevel;

    /**
     * The root mean square of the zero lines of each coded band relative to its quantizer step, for the noise level.
     */
    private final double[] noiseRatios = new double[8 * MAX_BANDS];

    /**
     * Whether the frame's arithmetic coder starts from a reset context, as the last {@link #usacCost} chose.
     */
    private boolean arithmeticReset;

    /**
     * Creates a channel encoder.
     *
     * @param sampleRate the sampling rate in hertz
     * @param frameLength the frame length, 1024 or 960
     * @param bandwidth the audio bandwidth in hertz
     * @param channelBitrate the bitrate per channel in bits per second
     * @param tns whether temporal noise shaping may be used
     * @param kernel the DSP kernel
     */
    public EncoderChannel(int sampleRate, int frameLength, int bandwidth, int channelBitrate, boolean tns,
                          AacKernel kernel) {
        this.kernel = kernel;
        this.sampleRate = sampleRate;
        this.channelBitrate = channelBitrate;
        this.length = frameLength;
        this.shortLength = frameLength / 8;
        this.spectrum = new float[frameLength];
        this.grouped = new float[frameLength];
        this.magnitude = new float[frameLength];
        this.power34 = new float[frameLength];
        this.quant = new int[frameLength];
        this.scratch = new int[frameLength];
        this.noiseSmr = TONAL_SMR - NOISE_RELIEF * Math.clamp((128000 - channelBitrate) / 64000f, 0, 1);
        this.longLayout = new BandLayout(sampleRate, frameLength, false, bandwidth, channelBitrate);
        this.shortLayout = new BandLayout(sampleRate, frameLength, true, bandwidth, channelBitrate);
        this.longTns = tns ? new TnsEncoder(longLayout, sampleRate, false, kernel) : null;
        this.shortTns = tns ? new TnsEncoder(shortLayout, sampleRate, true, kernel) : null;
        this.mdct = new ForwardMdct(frameLength, kernel);
        this.detector = new TransientDetector(channelBitrate, frameLength);
        this.layout = longLayout;
    }

    /**
     * Adapts the channel to a new bandwidth and bitrate from the next frame on, keeping the transform overlap and
     * the attack detector's history; the previous frame's thresholds stop limiting pre-echo when the number of
     * bands changes, since they do not cover the new bands.
     *
     * @param sampleRate the sampling rate in hertz
     * @param bandwidth the audio bandwidth in hertz
     * @param channelBitrate the bitrate per channel in bits per second
     */
    public void retune(int sampleRate, int bandwidth, int channelBitrate) {
        this.sampleRate = sampleRate;
        this.channelBitrate = channelBitrate;
        this.noiseSmr = TONAL_SMR - NOISE_RELIEF * Math.clamp((128000 - channelBitrate) / 64000f, 0, 1);
        var longBands = longLayout.count();
        var shortBands = shortLayout.count();
        this.longLayout = new BandLayout(sampleRate, length, false, bandwidth, channelBitrate);
        this.shortLayout = new BandLayout(sampleRate, length, true, bandwidth, channelBitrate);
        if (longLayout.count() != longBands) {
            previousLongValid = false;
        }
        if (shortLayout.count() != shortBands) {
            previousShortValid = false;
        }
        if (longTns != null) {
            this.longTns = new TnsEncoder(longLayout, sampleRate, false, kernel);
            if (shortTns != null) {
                this.shortTns = new TnsEncoder(shortLayout, sampleRate, true, kernel);
            }
        }
        this.layout = longLayout;
        detector.retune(channelBitrate);
    }

    /**
     * Returns the attack detector of the channel.
     *
     * @return the detector
     */
    public TransientDetector detector() {
        return detector;
    }

    /**
     * Lets perceptual noise substitution and intensity stereo code the bands they suit from the next frame on.
     *
     * <p>Noise substitution codes the noise-like bands of long-window frames, from a start frequency that rises with
     * the bitrate (4 kHz at 16 kbit/s per channel, 12 kHz at 64 kbit/s), as the energy of noise the decoder
     * generates; it is not used above 80 kbit/s per channel. Intensity stereo, which a channel pair decides with
     * {@link #intensityCandidate} and {@link #setIntensity}, starts at 6 kHz at 16 kbit/s per channel and at 15 kHz
     * at 64 kbit/s, and is not used above 96 kbit/s per channel.
     *
     * @param noise whether perceptual noise substitution may be used
     * @param intensity whether intensity stereo may be used
     */
    public void setCodingTools(boolean noise, boolean intensity) {
        this.noiseSubstitution = noise;
        this.intensityStereo = intensity;
    }

    /**
     * Returns the frequency a coding tool starts at for the channel's bitrate.
     *
     * @param low the start frequency at {@link #TOOL_LOW_RATE} and below
     * @param high the start frequency at {@link #TOOL_HIGH_RATE} and above
     * @return the start frequency in hertz
     */
    private float toolStart(float low, float high) {
        var position = Math.clamp((channelBitrate - TOOL_LOW_RATE) / (TOOL_HIGH_RATE - TOOL_LOW_RATE), 0, 1);
        return low + (high - low) * position;
    }

    /**
     * Returns the frequency at which a band of the current window size starts.
     *
     * @param band the band within its window
     * @return the frequency in hertz
     */
    private float bandFrequency(int band) {
        var windowLength = sequence == ChannelStream.EIGHT_SHORT_SEQUENCE ? shortLength : length;
        return layout.offsets()[band] * (float) sampleRate / (2 * windowLength);
    }

    /**
     * Returns whether TNS filters the current frame.
     *
     * @return {@code true} when a window of the frame uses TNS
     */
    public boolean tnsActive() {
        return tnsActive;
    }

    /**
     * Returns the window shape of the current frame.
     *
     * @return the shape
     */
    public int shape() {
        return shape;
    }

    /**
     * Returns whether this channel's TNS data in the current frame equal another channel's: both without TNS, or
     * with the same filters in every window.
     *
     * @param other the other channel, of the same window sequence
     * @return {@code true} when the decoder filters both channels alike
     */
    public boolean sameTns(EncoderChannel other) {
        if (tnsActive != other.tnsActive) {
            return false;
        }
        if (!tnsActive) {
            return true;
        }
        var windows = sequence == ChannelStream.EIGHT_SHORT_SEQUENCE ? 8 : 1;
        for (var window = 0; window < windows; window++) {
            var order = tnsOrders[window];
            if (order != other.tnsOrders[window] || !Arrays.equals(tnsIndexes, window * 12, window * 12 + order,
                    other.tnsIndexes, window * 12, window * 12 + order)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns the codebook forced on a band of the current frame.
     *
     * @param index the band index
     * @return {@link Codebooks#NOISE_HCB}, {@link Codebooks#INTENSITY_HCB}, {@link Codebooks#INTENSITY_HCB2}, or
     * {@link Codebooks#ZERO_HCB} for a band whose spectrum is quantized
     */
    public int specialBook(int index) {
        return specialBooks[index];
    }

    /**
     * Returns whether intensity stereo may code a band of this channel, the second of a pair: the tool is enabled
     * and allowed at the bitrate, the band lies below the low-pass line and above the tool's start frequency, and
     * the band has no forced codebook.
     *
     * @param group the window group
     * @param band the band within the group
     * @return {@code true} when the band may be coded by intensity stereo
     */
    public boolean intensityCandidate(int group, int band) {
        return intensityStereo && channelBitrate <= INTENSITY_MAX_RATE && band < layout.active()
                && specialBooks[group * MAX_BANDS + band] == Codebooks.ZERO_HCB
                && bandFrequency(band) >= toolStart(INTENSITY_START_LOW, INTENSITY_START_HIGH);
    }

    /**
     * Codes a band of this channel, the second of a pair, by intensity stereo: the decoder scales the first
     * channel's band by {@code 2^(-position / 4)}, negated out of phase. The band's spectrum and energy are cleared,
     * so the rate control spends nothing on it.
     *
     * @param index the band index
     * @param position the intensity position
     * @param inPhase whether the band is in phase with the first channel's
     */
    public void setIntensity(int index, int position, boolean inPhase) {
        specialBooks[index] = inPhase ? Codebooks.INTENSITY_HCB : Codebooks.INTENSITY_HCB2;
        specialValues[index] = position;
        energy[index] = 0;
        Arrays.fill(grouped, bandStart[index], bandEnd[index], 0);
    }

    /**
     * Transforms and analyzes one frame.
     *
     * @param input the input samples
     * @param offset the index of the first of the frame's {@code 2 * frameLength} samples
     * @param sequence the window sequence
     * @param attackIndex the short window holding the attack, or {@code -1} when the frame has
     * none
     */
    public void analyze(float[] input, int offset, int sequence, int attackIndex) {
        Arrays.fill(specialBooks, Codebooks.ZERO_HCB);
        this.sequence = sequence;
        this.shape = !started || sequence == ChannelStream.EIGHT_SHORT_SEQUENCE
                || sequence == ChannelStream.LONG_START_SEQUENCE ? Windows.SINE : Windows.KBD;
        started = true;
        mdct.transform(input, offset, sequence, previousShape, shape, spectrum);
        previousShape = shape;
        tnsActive = false;
        Arrays.fill(tnsOrders, 0);
        if (sequence == ChannelStream.EIGHT_SHORT_SEQUENCE) {
            analyzeShort(attackIndex);
        } else {
            analyzeLong();
        }
    }

    /**
     * Analyzes a long-window frame.
     */
    private void analyzeLong() {
        layout = longLayout;
        groupCount = 1;
        groupLengths[0] = 1;
        var offsets = layout.offsets();
        var count = layout.count();
        Arrays.fill(spectrum, layout.lowpassLine(), length, 0);
        for (var band = 0; band < count; band++) {
            energy[band] = kernel.energy(spectrum, offsets[band], offsets[band + 1]);
            threshold[band] = energy[band] * maskingRatio(offsets[band], offsets[band + 1], layout.lowpassLine());
        }
        markNoiseLike();
        spread(threshold, 0, layout);
        for (var band = 0; band < count; band++) {
            threshold[band] = Math.max(threshold[band], layout.quiet(band));
        }
        if (sequence == ChannelStream.ONLY_LONG_SEQUENCE && previousLongValid) {
            for (var band = 0; band < count; band++) {
                var original = threshold[band];
                var limited = Math.min(original, PRE_ECHO_INCREASE * previousLong[band]);
                previousLong[band] = original;
                threshold[band] = Math.max(limited, PRE_ECHO_FLOOR * original);
            }
        } else {
            System.arraycopy(threshold, 0, previousLong, 0, count);
        }
        previousLongValid = sequence != ChannelStream.LONG_START_SEQUENCE;
        previousShortValid = false;
        if (longTns != null) {
            var order = longTns.apply(spectrum, 0, tnsIndexes);
            if (order > 0) {
                tnsOrders[0] = order;
                tnsActive = true;
                for (var band = longTns.startBand(); band < count; band++) {
                    energy[band] = kernel.energy(spectrum, offsets[band], offsets[band + 1]);
                }
            }
        }
        for (var band = 0; band < count; band++) {
            bandStart[band] = offsets[band];
            bandEnd[band] = offsets[band + 1];
            minSnr[band] = layout.minSnr(band);
        }
        System.arraycopy(spectrum, 0, grouped, 0, length);
        substituteNoise();
    }

    /**
     * Marks the long-window bands perceptual noise substitution may code: with the tool enabled and allowed at the
     * bitrate, the bands from its start frequency to the low-pass line, at least {@link #NOISE_MIN_LINES} wide,
     * whose spectral flatness reaches {@link #NOISE_FLATNESS}.
     */
    private void markNoiseLike() {
        var count = layout.count();
        Arrays.fill(noiseLike, 0, count, false);
        if (!noiseSubstitution || channelBitrate > NOISE_MAX_RATE) {
            return;
        }
        var offsets = layout.offsets();
        var start = toolStart(NOISE_START_LOW, NOISE_START_HIGH);
        for (var band = 0; band < layout.active(); band++) {
            var first = offsets[band];
            var end = Math.min(offsets[band + 1], layout.lowpassLine());
            if (end - first < NOISE_MIN_LINES || energy[band] <= 0 || bandFrequency(band) < start) {
                continue;
            }
            var mean = (double) energy[band] / (end - first);
            var logSum = 0.0;
            for (var k = first; k < end; k++) {
                logSum += StrictMath.log((double) spectrum[k] * spectrum[k] + mean * 1e-9);
            }
            var flatness = 10 / StrictMath.log(10) * (logSum / (end - first) - StrictMath.log(mean));
            noiseLike[band] = flatness >= NOISE_FLATNESS;
        }
    }

    /**
     * Codes the noise-like bands of a long-window frame by perceptual noise substitution: each takes the noise
     * energy {@code round(2 log2(E))} of its (TNS-filtered) energy {@code E}, which the decoder's noise reproduces,
     * and its spectrum and energy are cleared, so the rate control spends nothing on it.
     */
    private void substituteNoise() {
        for (var band = 0; band < layout.count(); band++) {
            if (!noiseLike[band] || energy[band] <= 0) {
                continue;
            }
            specialBooks[band] = Codebooks.NOISE_HCB;
            specialValues[band] = (int) Math.round(2 * StrictMath.log(energy[band]) / StrictMath.log(2));
            energy[band] = 0;
            Arrays.fill(grouped, bandStart[band], bandEnd[band], 0);
        }
    }

    /**
     * Analyzes an eight-short-window frame and groups its windows.
     *
     * @param attackIndex the window holding the attack, or {@code -1}
     */
    private void analyzeShort(int attackIndex) {
        layout = shortLayout;
        var offsets = layout.offsets();
        var count = layout.count();
        if (attackIndex >= 0) {
            groupCount = 4;
            System.arraycopy(GROUPING[attackIndex], 0, groupLengths, 0, 4);
        } else {
            groupCount = 2;
            groupLengths[0] = 4;
            groupLengths[1] = 4;
        }
        for (var window = 0; window < 8; window++) {
            var base = window * shortLength;
            Arrays.fill(spectrum, base + layout.lowpassLine(), base + shortLength, 0);
            var row = window * 16;
            for (var band = 0; band < count; band++) {
                windowEnergy[row + band] = kernel.energy(spectrum, base + offsets[band], base + offsets[band + 1]);
                windowThreshold[row + band] = windowEnergy[row + band] * MASKING_RATIO;
            }
            spread(windowThreshold, row, layout);
            for (var band = 0; band < count; band++) {
                var value = Math.max(windowThreshold[row + band], layout.quiet(band));
                if (previousShortValid) {
                    var limited = Math.min(value, PRE_ECHO_INCREASE * previousShort[band]);
                    previousShort[band] = value;
                    value = Math.max(limited, PRE_ECHO_FLOOR * value);
                } else {
                    previousShort[band] = value;
                }
                windowThreshold[row + band] = value;
            }
            previousShortValid = true;
            if (shortTns != null) {
                var order = shortTns.apply(spectrum, base, tnsScratch);
                if (order > 0) {
                    System.arraycopy(tnsScratch, 0, tnsIndexes, window * 12, order);
                    tnsOrders[window] = order;
                    tnsActive = true;
                    for (var band = shortTns.startBand(); band < count; band++) {
                        windowEnergy[row + band] = kernel.energy(spectrum, base + offsets[band], base + offsets[band + 1]);
                    }
                }
            }
        }
        previousLongValid = false;
        var line = 0;
        var firstWindow = 0;
        for (var group = 0; group < groupCount; group++) {
            var windows = groupLengths[group];
            for (var band = 0; band < count; band++) {
                var index = group * MAX_BANDS + band;
                bandStart[index] = line;
                var groupEnergy = 0.0f;
                var groupThreshold = 0.0f;
                for (var window = firstWindow; window < firstWindow + windows; window++) {
                    var base = window * shortLength;
                    for (var k = offsets[band]; k < offsets[band + 1]; k++) {
                        grouped[line++] = spectrum[base + k];
                    }
                    groupEnergy += windowEnergy[window * 16 + band];
                    groupThreshold += windowThreshold[window * 16 + band];
                }
                bandEnd[index] = line;
                energy[index] = groupEnergy;
                threshold[index] = groupThreshold;
                minSnr[index] = layout.minSnr(band);
            }
            firstWindow += windows;
        }
    }

    /**
     * Returns the masking ratio of a long-window band from its tonality.
     *
     * <p>The tonality is the band's spectral flatness (the ratio of the geometric to the
     * arithmetic mean of the line powers), measured over at least {@link #FLATNESS_LINES}
     * lines: a flatness of {@link #TONAL_FLATNESS} or less is fully tonal and asks for a
     * {@link #TONAL_SMR} signal-to-mask ratio, a flat spectrum is noise-like and asks for up to
     * {@link #NOISE_RELIEF} decibels less, and flatness in between interpolates.
     *
     * @implNote This implementation grants the full relief up to 64 kbps per channel and fades
     * it out towards 128 kbps per channel, where the allocation approaches a plain SNR
     * criterion and noise-like bands keep their share of the bits.
     *
     * @param start the first line of the band
     * @param end the line after the last
     * @param limit the first line removed by the low-pass filter
     * @return the ratio of threshold to energy
     */
    private float maskingRatio(int start, int end, int limit) {
        var width = end - start;
        if (width < FLATNESS_LINES) {
            var pad = (FLATNESS_LINES - width) / 2;
            start = Math.max(0, start - pad);
            end = Math.min(length, start + FLATNESS_LINES);
        }
        end = Math.min(end, limit);
        if (end - start < 2) {
            return MASKING_RATIO;
        }
        var logSum = 0.0f;
        var sum = 0.0f;
        for (var k = start; k < end; k++) {
            var power = spectrum[k] * spectrum[k] + 1e-3f;
            sum += power;
            logSum += fastLog2(power);
        }
        var lines = end - start;
        var flatness = 3.0103f * (logSum / lines - fastLog2(sum / lines));
        var tonality = Math.clamp(flatness / TONAL_FLATNESS, 0, 1);
        var smr = noiseSmr + tonality * (TONAL_SMR - noiseSmr);
        return (float) StrictMath.pow(10, -smr / 10);
    }

    /**
     * Returns an approximation of {@code log2(x)} from the float's exponent and mantissa bits.
     *
     * @implNote This implementation reads the IEEE 754 bits as a fixed-point logarithm with a
     * linear mantissa, whose error stays below 0.09; spectral flatness needs no more.
     *
     * @param x a positive finite value
     * @return the approximate binary logarithm
     */
    private static float fastLog2(float x) {
        return (Float.floatToRawIntBits(x) - 0x3F800000) * (1.0f / (1 << 23));
    }

    /**
     * Spreads thresholds across bands with the layout's masking slopes.
     *
     * @param values the thresholds
     * @param offset the index of band 0
     * @param bands the band layout
     */
    private static void spread(float[] values, int offset, BandLayout bands) {
        var count = bands.count();
        for (var band = 1; band < count; band++) {
            values[offset + band] = Math.max(values[offset + band], values[offset + band - 1] * bands.spreadUp(band));
        }
        for (var band = count - 2; band >= 0; band--) {
            values[offset + band] = Math.max(values[offset + band], values[offset + band + 1] * bands.spreadDown(band));
        }
    }

    /**
     * Returns the window sequence of the current frame.
     *
     * @return the sequence
     */
    public int sequence() {
        return sequence;
    }

    /**
     * Returns the number of window groups of the current frame.
     *
     * @return the group count
     */
    public int groupCount() {
        return groupCount;
    }

    /**
     * Returns the number of bands of the current window size.
     *
     * @return the band count
     */
    public int bandCount() {
        return layout.count();
    }

    /**
     * Returns the number of bands below the low-pass line.
     *
     * @return the active band count
     */
    public int activeBands() {
        return layout.active();
    }

    /**
     * Returns the grouped spectrum, which M/S stereo may rewrite before {@link #prepare()}.
     *
     * @return the spectrum in grouped order
     */
    public float[] grouped() {
        return grouped;
    }

    /**
     * Returns the energy array, which M/S stereo may rewrite before {@link #prepare()}.
     *
     * @return the band energies
     */
    public float[] energies() {
        return energy;
    }

    /**
     * Returns the threshold array, which M/S stereo may rewrite before {@link #prepare()}.
     *
     * @return the band thresholds
     */
    public float[] thresholds() {
        return threshold;
    }

    /**
     * Returns the first grouped line of a band.
     *
     * @param index the band index
     * @return the line
     */
    public int bandStart(int index) {
        return bandStart[index];
    }

    /**
     * Returns the grouped line after the last of a band.
     *
     * @param index the band index
     * @return the line
     */
    public int bandEnd(int index) {
        return bandEnd[index];
    }

    /**
     * Returns the fewest bands the channel may transmit: the end of its TNS range when TNS is on.
     *
     * @return the band count
     */
    public int requiredBands() {
        if (!tnsActive) {
            return 0;
        }
        return sequence == ChannelStream.EIGHT_SHORT_SEQUENCE ? shortTns.stopBand() : longTns.stopBand();
    }

    /**
     * Computes the quantization inputs of the final spectrum: magnitudes, their 3/4 powers,
     * form factors and scalefactor bounds.
     */
    public void prepare() {
        frameStamp++;
        kernel.powerLaw(grouped, magnitude, power34, 0, length);
        var count = layout.count();
        for (var group = 0; group < groupCount; group++) {
            for (var band = 0; band < count; band++) {
                var index = group * MAX_BANDS + band;
                var form = 0.0f;
                var peak = 0.0f;
                for (var k = bandStart[index]; k < bandEnd[index]; k++) {
                    var value = magnitude[k];
                    form += (float) Math.sqrt(value);
                    peak = Math.max(peak, value);
                }
                formFactor[index] = form;
                minScalefactor[index] = Quantization.minimumScalefactor(peak);
                if (peak == 0) {
                    energy[index] = 0;
                }
                thresholdRoot[index] = (float) Math.sqrt(Math.sqrt(threshold[index]));
            }
        }
    }

    /**
     * Returns the largest fourth root of a band energy, the scale of the rate control's loudness
     * reduction.
     *
     * @return the largest {@code energy^(1/4)}
     */
    public float loudnessReach() {
        var reach = 0.0f;
        var count = layout.count();
        for (var group = 0; group < groupCount; group++) {
            for (var band = 0; band < count; band++) {
                reach = Math.max(reach, (float) Math.sqrt(Math.sqrt(energy[group * MAX_BANDS + band])));
            }
        }
        return reach;
    }

    /**
     * Returns the perceptual entropy of the psychoacoustic thresholds, an estimate of the bits
     * the frame needs.
     *
     * @return the perceptual entropy
     */
    public float perceptualEntropy() {
        var pe = 0.0f;
        var count = layout.count();
        for (var group = 0; group < groupCount; group++) {
            for (var band = 0; band < count; band++) {
                var index = group * MAX_BANDS + band;
                var e = energy[index];
                var t = threshold[index];
                if (e <= t || e <= 0) {
                    continue;
                }
                var width = bandEnd[index] - bandStart[index];
                var lines = formFactor[index] / (float) Math.sqrt(Math.sqrt(e / width));
                var ratio = Quantization.log2(e / t);
                pe += (float) (ratio >= 3 ? lines * ratio : lines * (1.3219281 + 0.5593573 * ratio));
            }
        }
        return pe;
    }

    /**
     * Returns the rate-controlled threshold of a band.
     *
     * <p>The parameter runs from -1 to 2 in three regimes. Below 0 the psychoacoustic threshold
     * is lowered by up to 30 dB. From 0 to 1 it is raised in the loudness (fourth-root) domain
     * by up to {@code reach} while holes are avoided: no band's threshold exceeds its energy
     * times its minimum SNR unless the psychoacoustic threshold already does. From 1 to 2 the
     * raise restarts from 0 without hole avoidance, so the weakest bands empty first; the rate
     * control enters this regime only when the hole-avoiding plateau at 1 exceeds the budget.
     * Within each regime fewer bits are needed as the parameter grows.
     *
     * @param index the band index
     * @param parameter the rate control parameter
     * @param reach the loudness reach of the frame
     * @param lowering the threshold factor {@code 10^(3 parameter)} of negative parameters
     * @return the allowed distortion
     */
    private float allowedDistortion(int index, float parameter, float reach, float lowering) {
        var t0 = threshold[index];
        var e = energy[index];
        if (parameter < 0) {
            return t0 * lowering;
        }
        var protect = parameter <= 1;
        var root = thresholdRoot[index] + (protect ? parameter : parameter - 1) * reach;
        var raised = root * root * root * root;
        if (!protect) {
            return raised;
        }
        var floor = e * minSnr[index];
        return raised > floor ? Math.max(floor, t0) : raised;
    }

    /**
     * Chooses scalefactors for a rate control parameter, quantizes the spectrum and returns its
     * cost.
     *
     * <p>Afterwards {@link #maxBands()} is the number of bands the channel needs; a channel pair
     * may raise it with {@link #setMaxBands(int)} before calling {@link #cost(boolean)}.
     *
     * @param parameter the rate control parameter, from -1 to 2
     * @param reach the loudness reach of the frame
     * @param minBands the fewest bands to transmit per group
     */
    public void quantize(float parameter, float reach, int minBands) {
        var count = layout.count();
        var lowest = Integer.MAX_VALUE;
        var highestBound = 0;
        var lowering = parameter < 0 ? (float) StrictMath.pow(10, 3 * parameter) : 1;
        for (var group = 0; group < groupCount; group++) {
            for (var band = 0; band < count; band++) {
                var index = group * MAX_BANDS + band;
                var e = energy[index];
                var allowed = e > 0 ? allowedDistortion(index, parameter, reach, lowering) : 0;
                if (e <= 0 || allowed >= e) {
                    scalefactors[index] = -1;
                    continue;
                }
                var scalefactor = chooseScalefactor(index, allowed);
                scalefactors[index] = scalefactor;
                lowest = Math.min(lowest, scalefactor);
                highestBound = Math.max(highestBound, minScalefactor[index]);
            }
        }
        if (lowest != Integer.MAX_VALUE) {
            var low = Math.max(lowest, highestBound - 60);
            var high = low + 60;
            for (var group = 0; group < groupCount; group++) {
                for (var band = 0; band < count; band++) {
                    var index = group * MAX_BANDS + band;
                    if (scalefactors[index] >= 0) {
                        scalefactors[index] = Math.clamp(scalefactors[index], low, high);
                    }
                }
            }
        }
        maxBands = minBands;
        for (var group = 0; group < groupCount; group++) {
            for (var band = 0; band < count; band++) {
                var index = group * MAX_BANDS + band;
                var start = bandStart[index];
                var end = bandEnd[index];
                var scalefactor = scalefactors[index];
                var current = quantStamp[index] == frameStamp && quantScalefactor[index] == scalefactor;
                if (scalefactor < 0) {
                    maxQuant[index] = 0;
                    if (!current) {
                        Arrays.fill(quant, start, end, 0);
                        quantStamp[index] = frameStamp;
                        quantScalefactor[index] = -1;
                    }
                    if (specialBooks[index] != Codebooks.ZERO_HCB) {
                        maxBands = Math.max(maxBands, band + 1);
                    }
                    continue;
                }
                int peak;
                if (current) {
                    peak = quantPeak[index];
                } else {
                    peak = kernel.quantize(power34, quant, start, end, Quantization.inverseStep(scalefactor));
                    if (peak != 0) {
                        // The sign bit selects negation without a branch; a negative zero or NaN line
                        // quantizes to zero, so negating it changes nothing.
                        for (var k = start; k < end; k++) {
                            var negative = Float.floatToRawIntBits(grouped[k]) >> 31;
                            quant[k] = (quant[k] ^ negative) - negative;
                        }
                    }
                    quantStamp[index] = frameStamp;
                    quantScalefactor[index] = scalefactor;
                    quantPeak[index] = peak;
                }
                maxQuant[index] = peak;
                if (peak == 0) {
                    scalefactors[index] = -1;
                    continue;
                }
                maxBands = Math.max(maxBands, band + 1);
            }
        }
    }

    /**
     * Sets the number of bands transmitted per group, for channel pairs sharing one.
     *
     * @param bands the band count, at least the channel's own
     */
    public void setMaxBands(int bands) {
        this.maxBands = bands;
    }

    /**
     * Returns the number of bands transmitted per group.
     *
     * @return {@code max_sfb}
     */
    public int maxBands() {
        return maxBands;
    }

    /**
     * Picks the coarsest scalefactor whose quantization error stays within the allowed
     * distortion.
     *
     * @param index the band index
     * @param allowed the allowed distortion
     * @return the scalefactor, from the band's bound to 255
     */
    private int chooseScalefactor(int index, float allowed) {
        var form = Math.max(formFactor[index], 1e-9f);
        var estimate = (int) Math.floor(8.0 / 3.0 * Quantization.log2(6.75 * allowed / form)) + 100;
        var bound = minScalefactor[index];
        var scalefactor = Math.clamp(estimate, bound, 255);
        var distortion = measure(index, scalefactor);
        if (distortion > allowed) {
            for (var step = 0; step < 4 && distortion > allowed && scalefactor > bound; step++) {
                scalefactor--;
                distortion = measure(index, scalefactor);
            }
        } else {
            for (var step = 0; step < 4 && scalefactor < 255; step++) {
                var coarser = measure(index, scalefactor + 1);
                if (coarser > allowed) {
                    break;
                }
                scalefactor++;
            }
        }
        return scalefactor;
    }

    /**
     * Measures the quantization error of a band at a scalefactor, memoizing it for the frame.
     *
     * @param index the band index
     * @param scalefactor the scalefactor, at least the band's bound
     * @return the squared error
     */
    private float measure(int index, int scalefactor) {
        var slot = scalefactor - minScalefactor[index];
        var memo = index * MEMO_SPAN + slot;
        if (slot >= 0 && slot < MEMO_SPAN && memoStamp[memo] == frameStamp) {
            return distortionMemo[memo];
        }
        var distortion = kernel.distortion(magnitude, power34, scratch, bandStart[index], bandEnd[index],
                Quantization.inverseStep(scalefactor), Quantization.step(scalefactor));
        if (slot >= 0 && slot < MEMO_SPAN) {
            memoStamp[memo] = frameStamp;
            distortionMemo[memo] = distortion;
        }
        return distortion;
    }

    /**
     * Returns the bits of the current quantization: sections, scalefactors and spectral data.
     *
     * <p>An exhaustive call plans the sections optimally and must precede {@link #write}; a
     * quick call returns an upper bound from a greedy partition over the two cheapest-looking
     * codebook pairs of each band.
     *
     * @param exhaustive whether to plan the sections exactly
     * @return the bits
     */
    public int cost(boolean exhaustive) {
        var total = 0;
        var shortWindow = sequence == ChannelStream.EIGHT_SHORT_SEQUENCE;
        for (var group = 0; group < groupCount; group++) {
            for (var band = 0; band < maxBands; band++) {
                var index = group * MAX_BANDS + band;
                var memo = index * SpectralCoder.BOOKS;
                var offset = band * SpectralCoder.BOOKS;
                if (costStamp[index] == frameStamp && costScalefactor[index] == quantScalefactor[index]
                        && costExhaustive[index] == exhaustive) {
                    System.arraycopy(costMemo, memo, costs, offset, SpectralCoder.BOOKS);
                } else {
                    SpectralCoder.countBand(quant, bandStart[index], bandEnd[index], maxQuant[index], costs, offset,
                            exhaustive);
                    System.arraycopy(costs, offset, costMemo, memo, SpectralCoder.BOOKS);
                    costStamp[index] = frameStamp;
                    costScalefactor[index] = quantScalefactor[index];
                    costExhaustive[index] = exhaustive;
                }
            }
            total += section(group, shortWindow, exhaustive);
        }
        return total + scalefactorBits();
    }

    /**
     * Chooses the codebooks of one window group and returns the bits of its section and spectral data.
     *
     * <p>Bands with a forced codebook form sections of their own, which carry no spectral data; the bands between
     * them are partitioned optimally (exhaustive) or greedily.
     *
     * @param group the window group index
     * @param shortWindow whether the window sequence is eight short
     * @param exhaustive whether to plan the sections exactly
     * @return the section and spectral bits
     */
    private int section(int group, boolean shortWindow, boolean exhaustive) {
        var base = group * MAX_BANDS;
        var total = 0;
        var band = 0;
        while (band < maxBands) {
            var special = specialBooks[base + band];
            var end = band + 1;
            while (end < maxBands && specialBooks[base + end] == special) {
                end++;
            }
            if (special != Codebooks.ZERO_HCB) {
                Arrays.fill(books, base + band, base + end, special);
                total += SpectralCoder.sectionHeaderBits(end - band, shortWindow);
            } else if (exhaustive) {
                var segment = costs;
                if (band > 0) {
                    System.arraycopy(costs, band * SpectralCoder.BOOKS, segmentCosts, 0,
                            (end - band) * SpectralCoder.BOOKS);
                    segment = segmentCosts;
                }
                total += coder.plan(segment, end - band, shortWindow, bookScratch);
                System.arraycopy(bookScratch, 0, books, base + band, end - band);
            } else {
                total += greedy(group, band, end, shortWindow);
            }
            band = end;
        }
        return total;
    }

    /**
     * Returns the cost of the partition of a run of bands that gives each band its cheapest counted codebook and
     * opens a section wherever the codebook changes.
     *
     * @param group the window group index
     * @param from the first band
     * @param to the band after the last
     * @param shortWindow whether the window sequence is eight short
     * @return the section and spectral bits
     */
    private int greedy(int group, int from, int to, boolean shortWindow) {
        var total = 0;
        var runBook = -1;
        var runLength = 0;
        for (var band = from; band < to; band++) {
            var base = band * SpectralCoder.BOOKS;
            var book = 0;
            var cheapest = SpectralCoder.FORBIDDEN;
            for (var candidate = 0; candidate < SpectralCoder.BOOKS; candidate++) {
                if (costs[base + candidate] < cheapest) {
                    cheapest = costs[base + candidate];
                    book = candidate;
                }
            }
            total += cheapest;
            books[group * MAX_BANDS + band] = book;
            if (book != runBook) {
                if (runLength > 0) {
                    total += SpectralCoder.sectionHeaderBits(runLength, shortWindow);
                }
                runBook = book;
                runLength = 0;
            }
            runLength++;
        }
        if (runLength > 0) {
            total += SpectralCoder.sectionHeaderBits(runLength, shortWindow);
        }
        return total;
    }

    /**
     * Assigns scalefactors to bands coded with a spectrum codebook although all zero, and
     * returns the bits of the scalefactor data.
     *
     * @return the bits
     */
    private int scalefactorBits() {
        var bits = 0;
        var previous = -1;
        for (var group = 0; group < groupCount; group++) {
            for (var band = 0; band < maxBands; band++) {
                var index = group * MAX_BANDS + band;
                if (books[index] == Codebooks.ZERO_HCB || books[index] >= Codebooks.NOISE_HCB) {
                    continue;
                }
                if (scalefactors[index] < 0) {
                    scalefactors[index] = previous < 0 ? firstScalefactor() : previous;
                }
                if (previous < 0) {
                    globalGain = scalefactors[index];
                    previous = globalGain;
                }
                bits += HuffmanTables.SCALEFACTOR_LENGTHS[scalefactors[index] - previous + 60];
                previous = scalefactors[index];
            }
        }
        if (previous < 0) {
            globalGain = 0;
        }
        return bits + specialValueBits();
    }

    /**
     * Fixes the noise energies and intensity positions coded for the bands with a forced codebook and returns their
     * bits.
     *
     * <p>Each is coded as a difference from the previous one of its kind: the first noise energy as a 9-bit offset
     * from {@code global_gain - 90}, the others, and every intensity position (from 0), with the scalefactor
     * codebook, whose differences span -60 to 60. A wanted value beyond the reach of its difference is clamped.
     *
     * @return the bits
     */
    private int specialValueBits() {
        var bits = 0;
        var position = 0;
        var noise = globalGain - 90;
        var firstNoise = true;
        for (var group = 0; group < groupCount; group++) {
            for (var band = 0; band < maxBands; band++) {
                var index = group * MAX_BANDS + band;
                var book = books[index];
                if (book == Codebooks.NOISE_HCB) {
                    if (firstNoise) {
                        firstNoise = false;
                        noise = Math.clamp(specialValues[index], noise - 256, noise + 255);
                        bits += 9;
                    } else {
                        var value = Math.clamp(specialValues[index], noise - 60, noise + 60);
                        bits += HuffmanTables.SCALEFACTOR_LENGTHS[value - noise + 60];
                        noise = value;
                    }
                    codedValues[index] = noise;
                } else if (book == Codebooks.INTENSITY_HCB || book == Codebooks.INTENSITY_HCB2) {
                    var value = Math.clamp(specialValues[index], position - 60, position + 60);
                    bits += HuffmanTables.SCALEFACTOR_LENGTHS[value - position + 60];
                    position = value;
                    codedValues[index] = position;
                }
            }
        }
        return bits;
    }

    /**
     * Returns the scalefactor of the first coded band, or 100 when no band is coded.
     *
     * @return the scalefactor
     */
    private int firstScalefactor() {
        var count = layout.count();
        for (var group = 0; group < groupCount; group++) {
            for (var band = 0; band < count; band++) {
                var index = group * MAX_BANDS + band;
                if (scalefactors[index] >= 0) {
                    return scalefactors[index];
                }
            }
        }
        return 100;
    }

    /**
     * Returns the bits of the channel's fixed side information: global gain, the pulse, TNS and
     * gain control flags, the TNS data and, outside a common window, the {@code ics_info}.
     *
     * @param commonWindow whether the channel shares its {@code ics_info} with a pair
     * @return the bits
     */
    public int sideBits(boolean commonWindow) {
        var bits = 8 + 3 + tnsBits();
        if (!commonWindow) {
            bits += infoBits();
        }
        return bits;
    }

    /**
     * Returns the bits of the {@code ics_info} element.
     *
     * @return the bits
     */
    public int infoBits() {
        if (sequence == ChannelStream.EIGHT_SHORT_SEQUENCE) {
            return 1 + 2 + 1 + 4 + 7;
        }
        return 1 + 2 + 1 + 6 + 1;
    }

    /**
     * Returns the bits of the TNS data.
     *
     * @return the bits, 0 when TNS is off
     */
    private int tnsBits() {
        if (!tnsActive) {
            return 0;
        }
        var shortWindow = sequence == ChannelStream.EIGHT_SHORT_SEQUENCE;
        var windows = shortWindow ? 8 : 1;
        var bits = 0;
        for (var window = 0; window < windows; window++) {
            bits += shortWindow ? 1 : 2;
            var order = tnsOrders[window];
            if (order == 0) {
                continue;
            }
            bits += 1 + (shortWindow ? 4 + 3 : 6 + 5) + 1 + 1;
            bits += order * tnsCoefficientBits(window);
        }
        return bits;
    }

    /**
     * Returns the bits per coefficient of a window's TNS filter, using coefficient compression
     * when every index fits.
     *
     * @param window the short window index, or 0 for a long window
     * @return the coefficient width
     */
    private int tnsCoefficientBits(int window) {
        var resolution = sequence == ChannelStream.EIGHT_SHORT_SEQUENCE ? shortTns.resolution() : longTns.resolution();
        var half = 1 << (resolution - 2);
        for (var i = 0; i < tnsOrders[window]; i++) {
            var index = tnsIndexes[window * 12 + i];
            if (index < -half || index >= half) {
                return resolution;
            }
        }
        return resolution - 1;
    }

    /**
     * Writes the {@code ics_info} element.
     *
     * @param writer the bit sink
     */
    public void writeInfo(MsbBitWriter writer) {
        writer.write(0, 1);
        writer.write(sequence, 2);
        writer.write(shape, 1);
        if (sequence == ChannelStream.EIGHT_SHORT_SEQUENCE) {
            writer.write(maxBands, 4);
            var grouping = 0;
            var window = 0;
            for (var group = 0; group < groupCount; group++) {
                for (var i = 0; i < groupLengths[group]; i++) {
                    if (window > 0) {
                        grouping = grouping << 1 | (i > 0 ? 1 : 0);
                    }
                    window++;
                }
            }
            writer.write(grouping, 7);
        } else {
            writer.write(maxBands, 6);
            writer.write(0, 1);
        }
    }

    /**
     * Writes the channel's {@code individual_channel_stream}; the sections must have been
     * planned by an exhaustive {@link #quantize} call.
     *
     * @param writer the bit sink
     * @param commonWindow whether the {@code ics_info} was written for the pair
     */
    public void write(MsbBitWriter writer, boolean commonWindow) {
        writer.write(globalGain, 8);
        if (!commonWindow) {
            writeInfo(writer);
        }
        var shortWindow = sequence == ChannelStream.EIGHT_SHORT_SEQUENCE;
        for (var group = 0; group < groupCount; group++) {
            System.arraycopy(books, group * MAX_BANDS, bookScratch, 0, maxBands);
            SpectralCoder.writeSections(writer, bookScratch, maxBands, shortWindow);
        }
        var previous = globalGain;
        var position = 0;
        var noise = globalGain - 90;
        var firstNoise = true;
        for (var group = 0; group < groupCount; group++) {
            for (var band = 0; band < maxBands; band++) {
                var index = group * MAX_BANDS + band;
                var book = books[index];
                if (book == Codebooks.ZERO_HCB) {
                    continue;
                }
                if (book == Codebooks.NOISE_HCB) {
                    if (firstNoise) {
                        firstNoise = false;
                        writer.write(codedValues[index] - noise + 256, 9);
                    } else {
                        var delta = codedValues[index] - noise + 60;
                        writer.write(HuffmanTables.SCALEFACTOR_CODES[delta], HuffmanTables.SCALEFACTOR_LENGTHS[delta]);
                    }
                    noise = codedValues[index];
                    continue;
                }
                if (book == Codebooks.INTENSITY_HCB || book == Codebooks.INTENSITY_HCB2) {
                    var delta = codedValues[index] - position + 60;
                    writer.write(HuffmanTables.SCALEFACTOR_CODES[delta], HuffmanTables.SCALEFACTOR_LENGTHS[delta]);
                    position = codedValues[index];
                    continue;
                }
                var delta = scalefactors[index] - previous + 60;
                writer.write(HuffmanTables.SCALEFACTOR_CODES[delta], HuffmanTables.SCALEFACTOR_LENGTHS[delta]);
                previous = scalefactors[index];
            }
        }
        writer.write(0, 1);
        writer.write(tnsActive ? 1 : 0, 1);
        if (tnsActive) {
            writeTns(writer);
        }
        writer.write(0, 1);
        for (var group = 0; group < groupCount; group++) {
            for (var band = 0; band < maxBands; band++) {
                var index = group * MAX_BANDS + band;
                var book = books[index];
                if (book != Codebooks.ZERO_HCB && book < Codebooks.NOISE_HCB) {
                    SpectralCoder.writeBand(writer, quant, bandStart[index], bandEnd[index], book);
                }
            }
        }
    }

    /**
     * Writes the TNS data.
     *
     * @param writer the bit sink
     */
    private void writeTns(MsbBitWriter writer) {
        var shortWindow = sequence == ChannelStream.EIGHT_SHORT_SEQUENCE;
        var tns = shortWindow ? shortTns : longTns;
        var windows = shortWindow ? 8 : 1;
        for (var window = 0; window < windows; window++) {
            var order = tnsOrders[window];
            writer.write(order > 0 ? 1 : 0, shortWindow ? 1 : 2);
            if (order == 0) {
                continue;
            }
            writer.write(tns.resolution() - 3, 1);
            writer.write(tns.length(), shortWindow ? 4 : 6);
            writer.write(order, shortWindow ? 3 : 5);
            writer.write(0, 1);
            var bits = tnsCoefficientBits(window);
            writer.write(bits < tns.resolution() ? 1 : 0, 1);
            for (var i = 0; i < order; i++) {
                writer.write(tnsIndexes[window * 12 + i], bits);
            }
        }
    }

    /**
     * Returns the bits of the current quantization in the USAC frequency domain channel stream ({@code
     * fd_channel_stream}, ISO/IEC 23003-3 subclause 5.3.2): the global gain, the noise filling data, the
     * scalefactors, the TNS data, the arithmetic coded spectrum (with {@code arith_reset_flag} 0 in a dependent
     * frame, the context continuing from the previous frame's) and the {@code fac_data_present} flag, without the
     * {@code ics_info}.
     *
     * <p>Every band below {@code max_sfb} carries a scalefactor in USAC. A band quantized to zero takes the
     * scalefactor of the band before it, which costs one bit, unless noise filling fills it: then its scalefactor
     * sets the level of the noise the decoder generates to the band's energy. With noise filling, the {@code
     * noise_level} of the frame matches the root mean square of the lines quantized to zero in the coded bands from
     * the noise filling start line on. The call fixes the scalefactors {@link #writeUsac} writes.
     *
     * @param noiseFilling whether the element's configuration enables noise filling
     * @param independent whether the frame is independent ({@code usacIndependencyFlag}), which resets the context
     * of the arithmetic coder
     * @return the bits
     */
    public int usacCost(boolean noiseFilling, boolean independent) {
        assignUsacScalefactors(noiseFilling);
        var bits = 8 + (noiseFilling ? 8 : 0) + usacTnsBits() + (independent ? 0 : 1) + 1;
        var previous = globalGain;
        for (var group = 0; group < groupCount; group++) {
            for (var band = 0; band < maxBands; band++) {
                if (group == 0 && band == 0) {
                    continue;
                }
                var factor = scalefactors[group * MAX_BANDS + band];
                bits += HuffmanTables.SCALEFACTOR_LENGTHS[factor - previous + 60];
                previous = factor;
            }
        }
        return bits + usacSpectrum(null, independent);
    }

    /**
     * Returns the bits of the USAC {@code ics_info} of the frame.
     *
     * @return the bits
     */
    public int usacInfoBits() {
        return 2 + 1 + (sequence == ChannelStream.EIGHT_SHORT_SEQUENCE ? 4 + 7 : 6);
    }

    /**
     * Writes the USAC {@code ics_info} of the frame: the window sequence and shape, {@code max_sfb} and, for short
     * windows, the window grouping.
     *
     * @param writer the bit sink
     */
    public void writeUsacInfo(MsbBitWriter writer) {
        writer.write(sequence, 2);
        writer.write(shape, 1);
        if (sequence == ChannelStream.EIGHT_SHORT_SEQUENCE) {
            writer.write(maxBands, 4);
            writer.write(grouping(), 7);
        } else {
            writer.write(maxBands, 6);
        }
    }

    /**
     * Returns the {@code scale_factor_grouping} bits of the frame's short windows.
     *
     * @return the 7 grouping bits, one per window after the first, set when the window continues a group
     */
    private int grouping() {
        var grouping = 0;
        var window = 0;
        for (var group = 0; group < groupCount; group++) {
            for (var i = 0; i < groupLengths[group]; i++) {
                if (window > 0) {
                    grouping = grouping << 1 | (i > 0 ? 1 : 0);
                }
                window++;
            }
        }
        return grouping;
    }

    /**
     * Writes the USAC {@code fd_channel_stream}, as the last {@link #usacCost} call counted it, and keeps the context
     * of the arithmetic coder it leaves for the next frame.
     *
     * @param writer the bit sink
     * @param commonWindow whether the channel pair wrote the {@code ics_info} for both channels
     * @param noiseFilling whether the element's configuration enables noise filling
     * @param independent whether the frame is independent
     */
    public void writeUsac(MsbBitWriter writer, boolean commonWindow, boolean noiseFilling, boolean independent) {
        writer.write(globalGain, 8);
        if (noiseFilling) {
            writer.write(noiseLevel, 3);
            writer.write(16, 5);
        }
        if (!commonWindow) {
            writeUsacInfo(writer);
        }
        var previous = globalGain;
        for (var group = 0; group < groupCount; group++) {
            for (var band = 0; band < maxBands; band++) {
                if (group == 0 && band == 0) {
                    continue;
                }
                var factor = scalefactors[group * MAX_BANDS + band];
                var delta = factor - previous + 60;
                writer.write(HuffmanTables.SCALEFACTOR_CODES[delta], HuffmanTables.SCALEFACTOR_LENGTHS[delta]);
                previous = factor;
            }
        }
        if (tnsActive) {
            writeUsacTns(writer);
        }
        if (!independent) {
            writer.write(arithmeticReset ? 1 : 0, 1);
        }
        usacSpectrum(writer, independent);
        writer.write(0, 1);
    }

    /**
     * Gives every band below {@code max_sfb} its USAC scalefactor and sets the global gain and the noise level.
     *
     * <p>The coded bands keep the scalefactors the quantization chose, which lie within 60 of each other. A band
     * quantized to zero takes the scalefactor before it (the first coded one for the leading bands), or, when noise
     * filling fills it, the scalefactor whose noise has the band's energy, kept within 60 of the band before it and
     * within the 60-step span of the coded ones, so that every difference, to the coded band after it too, stays
     * codable.
     *
     * @param noiseFilling whether noise filling is enabled
     */
    private void assignUsacScalefactors(boolean noiseFilling) {
        var lowest = 255;
        var highest = 0;
        var first = -1;
        for (var group = 0; group < groupCount; group++) {
            for (var band = 0; band < maxBands; band++) {
                var index = group * MAX_BANDS + band;
                if (maxQuant[index] > 0) {
                    lowest = Math.min(lowest, scalefactors[index]);
                    highest = Math.max(highest, scalefactors[index]);
                    if (first < 0) {
                        first = scalefactors[index];
                    }
                }
            }
        }
        noiseLevel = noiseFilling ? noiseLevel() : 0;
        var noise = noiseLevel > 0 ? StrictMath.pow(2, (noiseLevel - 14) / 3.0) : 0;
        var offsets = layout.offsets();
        var start = sequence == ChannelStream.EIGHT_SHORT_SEQUENCE ? NOISE_START_SHORT : NOISE_START_LONG;
        var coded = first >= 0;
        var floor = coded ? Math.max(0, highest - 60) : 0;
        var ceiling = coded ? Math.min(255, lowest + 60) : 255;
        var previous = coded ? first : 100;
        for (var group = 0; group < groupCount; group++) {
            for (var band = 0; band < maxBands; band++) {
                var index = group * MAX_BANDS + band;
                if (maxQuant[index] > 0) {
                    previous = scalefactors[index];
                    continue;
                }
                var factor = previous;
                if (noise > 0 && offsets[band] >= start) {
                    var sum = 0.0;
                    for (var k = bandStart[index]; k < bandEnd[index]; k++) {
                        sum += (double) grouped[k] * grouped[k];
                    }
                    var rms = Math.sqrt(sum / (bandEnd[index] - bandStart[index]));
                    var wanted = rms > 0 ? (int) Math.round(100 + 4 * Quantization.log2(rms / noise)) : 0;
                    factor = Math.clamp(wanted, Math.max(floor, previous - 60), Math.min(ceiling, previous + 60));
                }
                scalefactors[index] = factor;
                previous = factor;
            }
        }
        globalGain = maxBands > 0 ? scalefactors[0] : 100;
    }

    /**
     * Returns the noise level of the lines quantized to zero in the coded bands from the noise filling start line on:
     * the median over those bands of the root mean square of their zero lines relative to the band's quantizer step;
     * 3 when no such line exists.
     *
     * <p>One level serves every band of the frame, so a mean would let the noise-like bands, whose zero lines lie
     * just below the step, fill the tonal bands, whose zero lines lie far below their coarse step, with loud noise;
     * the median follows the typical band.
     *
     * @return the {@code noise_level}, from 0 (no noise) to 7
     */
    private int noiseLevel() {
        var offsets = layout.offsets();
        var start = sequence == ChannelStream.EIGHT_SHORT_SEQUENCE ? NOISE_START_SHORT : NOISE_START_LONG;
        var bands = 0;
        for (var group = 0; group < groupCount; group++) {
            for (var band = 0; band < maxBands; band++) {
                var index = group * MAX_BANDS + band;
                if (maxQuant[index] == 0 || offsets[band] < start) {
                    continue;
                }
                var step = Quantization.step(scalefactors[index]);
                var sum = 0.0;
                var count = 0;
                for (var k = bandStart[index]; k < bandEnd[index]; k++) {
                    if (quant[k] == 0) {
                        var value = grouped[k] / step;
                        sum += (double) value * value;
                        count++;
                    }
                }
                if (count > 0) {
                    noiseRatios[bands++] = Math.sqrt(sum / count);
                }
            }
        }
        if (bands == 0) {
            return 3;
        }
        Arrays.sort(noiseRatios, 0, bands);
        var median = noiseRatios[(bands - 1) / 2];
        return median > 0 ? Math.clamp((int) Math.round(14 + 3 * Quantization.log2(median)), 0, 7) : 0;
    }

    /**
     * Codes or counts the arithmetic coded spectrum of the frame ({@code ac_spectral_data} after its
     * {@code arith_reset_flag}): each window's lines up to {@code max_sfb}, from the context of the previous frame or
     * a reset one. Counting a dependent frame codes it both ways and keeps the cheaper as the frame's
     * {@code arith_reset_flag}; an independent frame always resets. Writing codes the kept way and commits the context
     * it leaves.
     *
     * @param writer the bit sink, or {@code null} to count the bits only
     * @param independent whether the frame is independent
     * @return the bits
     */
    private int usacSpectrum(MsbBitWriter writer, boolean independent) {
        if (arithmetic == null) {
            arithmetic = new ArithmeticEncoder();
            windowLines = new int[length];
        }
        var lines = maxBands > 0 ? layout.offsets()[maxBands] : 0;
        if (sequence == ChannelStream.EIGHT_SHORT_SEQUENCE && lines > 0) {
            var offsets = layout.offsets();
            var firstWindow = 0;
            for (var group = 0; group < groupCount; group++) {
                for (var band = 0; band < maxBands; band++) {
                    var k = bandStart[group * MAX_BANDS + band];
                    for (var w = firstWindow; w < firstWindow + groupLengths[group]; w++) {
                        for (var i = offsets[band]; i < offsets[band + 1]; i++) {
                            windowLines[w * shortLength + i] = quant[k++];
                        }
                    }
                }
                firstWindow += groupLengths[group];
            }
        } else if (lines > 0) {
            System.arraycopy(quant, 0, windowLines, 0, lines);
        }
        if (writer != null) {
            var bits = codeSpectrum(writer, independent || arithmeticReset, lines);
            arithmetic.commit();
            return bits;
        }
        arithmeticReset = independent;
        var bits = codeSpectrum(null, independent, lines);
        if (!independent && bits > 0) {
            var reset = codeSpectrum(null, true, lines);
            if (reset < bits) {
                arithmeticReset = true;
                bits = reset;
            }
        }
        return bits;
    }

    /**
     * Codes or counts the windows of the frame's spectrum from the committed context.
     *
     * @param writer the bit sink, or {@code null} to count the bits only
     * @param reset whether the context is reset
     * @param lines the number of coded lines of each window
     * @return the bits
     */
    private int codeSpectrum(MsbBitWriter writer, boolean reset, int lines) {
        var shortWindow = sequence == ChannelStream.EIGHT_SHORT_SEQUENCE;
        var window = shortWindow ? shortLength : length;
        arithmetic.begin(window, reset);
        if (lines == 0) {
            arithmetic.markEmpty(window);
            return 0;
        }
        var bits = 0;
        for (var w = 0; w < (shortWindow ? 8 : 1); w++) {
            bits += arithmetic.encode(windowLines, w * window, lines / 2, window / 2, writer);
        }
        return bits;
    }

    /**
     * Returns the bits of the USAC TNS data, whose long-window filter order takes 4 bits.
     *
     * @return the bits, 0 when TNS is off
     */
    private int usacTnsBits() {
        if (!tnsActive) {
            return 0;
        }
        var shortWindow = sequence == ChannelStream.EIGHT_SHORT_SEQUENCE;
        var windows = shortWindow ? 8 : 1;
        var bits = 0;
        for (var window = 0; window < windows; window++) {
            bits += shortWindow ? 1 : 2;
            var order = tnsOrders[window];
            if (order == 0) {
                continue;
            }
            bits += 1 + (shortWindow ? 4 + 3 : 6 + 4) + 1 + 1;
            bits += order * tnsCoefficientBits(window);
        }
        return bits;
    }

    /**
     * Writes the USAC TNS data ({@code tns_data}, ISO/IEC 23003-3 subclause 5.3.2).
     *
     * @param writer the bit sink
     */
    private void writeUsacTns(MsbBitWriter writer) {
        var shortWindow = sequence == ChannelStream.EIGHT_SHORT_SEQUENCE;
        var tns = shortWindow ? shortTns : longTns;
        var windows = shortWindow ? 8 : 1;
        for (var window = 0; window < windows; window++) {
            var order = tnsOrders[window];
            writer.write(order > 0 ? 1 : 0, shortWindow ? 1 : 2);
            if (order == 0) {
                continue;
            }
            writer.write(tns.resolution() - 3, 1);
            writer.write(tns.length(), shortWindow ? 4 : 6);
            writer.write(order, shortWindow ? 3 : 4);
            writer.write(0, 1);
            var bits = tnsCoefficientBits(window);
            writer.write(bits < tns.resolution() ? 1 : 0, 1);
            for (var i = 0; i < order; i++) {
                writer.write(tnsIndexes[window * 12 + i], bits);
            }
        }
    }

    /**
     * Records the whole state the object carries between calls, for an encoder checkpoint.
     *
     * @return puts the object back to this time; it may be run more than once
     */
    public Runnable undo() {
        var noiseSmr = this.noiseSmr;
        var longLayout = this.longLayout;
        var shortLayout = this.shortLayout;
        var longTns = this.longTns;
        var shortTns = this.shortTns;
        var detector = this.detector == null ? null : this.detector.undo();
        var sequence = this.sequence;
        var shape = this.shape;
        var previousShape = this.previousShape;
        var started = this.started;
        var groupCount = this.groupCount;
        var groupLengths = this.groupLengths == null ? null : this.groupLengths.clone();
        var layout = this.layout;
        var spectrum = this.spectrum == null ? null : this.spectrum.clone();
        var grouped = this.grouped == null ? null : this.grouped.clone();
        var magnitude = this.magnitude == null ? null : this.magnitude.clone();
        var power34 = this.power34 == null ? null : this.power34.clone();
        var quant = this.quant == null ? null : this.quant.clone();
        var scratch = this.scratch == null ? null : this.scratch.clone();
        var bandStart = this.bandStart == null ? null : this.bandStart.clone();
        var bandEnd = this.bandEnd == null ? null : this.bandEnd.clone();
        var energy = this.energy == null ? null : this.energy.clone();
        var threshold = this.threshold == null ? null : this.threshold.clone();
        var minSnr = this.minSnr == null ? null : this.minSnr.clone();
        var thresholdRoot = this.thresholdRoot == null ? null : this.thresholdRoot.clone();
        var formFactor = this.formFactor == null ? null : this.formFactor.clone();
        var minScalefactor = this.minScalefactor == null ? null : this.minScalefactor.clone();
        var scalefactors = this.scalefactors == null ? null : this.scalefactors.clone();
        var maxQuant = this.maxQuant == null ? null : this.maxQuant.clone();
        var books = this.books == null ? null : this.books.clone();
        var costs = this.costs == null ? null : this.costs.clone();
        var windowEnergy = this.windowEnergy == null ? null : this.windowEnergy.clone();
        var windowThreshold = this.windowThreshold == null ? null : this.windowThreshold.clone();
        var previousLong = this.previousLong == null ? null : this.previousLong.clone();
        var previousLongValid = this.previousLongValid;
        var previousShort = this.previousShort == null ? null : this.previousShort.clone();
        var previousShortValid = this.previousShortValid;
        var tnsOrders = this.tnsOrders == null ? null : this.tnsOrders.clone();
        var tnsIndexes = this.tnsIndexes == null ? null : this.tnsIndexes.clone();
        var tnsActive = this.tnsActive;
        var maxBands = this.maxBands;
        var globalGain = this.globalGain;
        var distortionMemo = this.distortionMemo == null ? null : this.distortionMemo.clone();
        var memoStamp = this.memoStamp == null ? null : this.memoStamp.clone();
        var frameStamp = this.frameStamp;
        var quantScalefactor = this.quantScalefactor == null ? null : this.quantScalefactor.clone();
        var quantStamp = this.quantStamp == null ? null : this.quantStamp.clone();
        var quantPeak = this.quantPeak == null ? null : this.quantPeak.clone();
        var costMemo = this.costMemo == null ? null : this.costMemo.clone();
        var costStamp = this.costStamp == null ? null : this.costStamp.clone();
        var costScalefactor = this.costScalefactor == null ? null : this.costScalefactor.clone();
        var costExhaustive = this.costExhaustive == null ? null : this.costExhaustive.clone();
        var tnsScratch = this.tnsScratch == null ? null : this.tnsScratch.clone();
        var bookScratch = this.bookScratch == null ? null : this.bookScratch.clone();
        var segmentCosts = this.segmentCosts == null ? null : this.segmentCosts.clone();
        var sampleRate = this.sampleRate;
        var channelBitrate = this.channelBitrate;
        var noiseSubstitution = this.noiseSubstitution;
        var intensityStereo = this.intensityStereo;
        var specialBooks = this.specialBooks == null ? null : this.specialBooks.clone();
        var specialValues = this.specialValues == null ? null : this.specialValues.clone();
        var codedValues = this.codedValues == null ? null : this.codedValues.clone();
        var noiseLike = this.noiseLike == null ? null : this.noiseLike.clone();
        var windowLines = this.windowLines == null ? null : this.windowLines.clone();
        var noiseLevel = this.noiseLevel;
        var noiseRatios = this.noiseRatios == null ? null : this.noiseRatios.clone();
        var arithmeticReset = this.arithmeticReset;
        var arithmetic = this.arithmetic;
        var arithmeticUndo = arithmetic == null ? null : arithmetic.undo();
        return () -> {
            this.noiseSmr = noiseSmr;
            this.longLayout = longLayout;
            this.shortLayout = shortLayout;
            this.longTns = longTns;
            this.shortTns = shortTns;
            if (detector != null) {
                detector.run();
            }
            this.sequence = sequence;
            this.shape = shape;
            this.previousShape = previousShape;
            this.started = started;
            this.groupCount = groupCount;
            if (groupLengths != null) {
                System.arraycopy(groupLengths, 0, this.groupLengths, 0, groupLengths.length);
            }
            this.layout = layout;
            if (spectrum != null) {
                System.arraycopy(spectrum, 0, this.spectrum, 0, spectrum.length);
            }
            if (grouped != null) {
                System.arraycopy(grouped, 0, this.grouped, 0, grouped.length);
            }
            if (magnitude != null) {
                System.arraycopy(magnitude, 0, this.magnitude, 0, magnitude.length);
            }
            if (power34 != null) {
                System.arraycopy(power34, 0, this.power34, 0, power34.length);
            }
            if (quant != null) {
                System.arraycopy(quant, 0, this.quant, 0, quant.length);
            }
            if (scratch != null) {
                System.arraycopy(scratch, 0, this.scratch, 0, scratch.length);
            }
            if (bandStart != null) {
                System.arraycopy(bandStart, 0, this.bandStart, 0, bandStart.length);
            }
            if (bandEnd != null) {
                System.arraycopy(bandEnd, 0, this.bandEnd, 0, bandEnd.length);
            }
            if (energy != null) {
                System.arraycopy(energy, 0, this.energy, 0, energy.length);
            }
            if (threshold != null) {
                System.arraycopy(threshold, 0, this.threshold, 0, threshold.length);
            }
            if (minSnr != null) {
                System.arraycopy(minSnr, 0, this.minSnr, 0, minSnr.length);
            }
            if (thresholdRoot != null) {
                System.arraycopy(thresholdRoot, 0, this.thresholdRoot, 0, thresholdRoot.length);
            }
            if (formFactor != null) {
                System.arraycopy(formFactor, 0, this.formFactor, 0, formFactor.length);
            }
            if (minScalefactor != null) {
                System.arraycopy(minScalefactor, 0, this.minScalefactor, 0, minScalefactor.length);
            }
            if (scalefactors != null) {
                System.arraycopy(scalefactors, 0, this.scalefactors, 0, scalefactors.length);
            }
            if (maxQuant != null) {
                System.arraycopy(maxQuant, 0, this.maxQuant, 0, maxQuant.length);
            }
            if (books != null) {
                System.arraycopy(books, 0, this.books, 0, books.length);
            }
            if (costs != null) {
                System.arraycopy(costs, 0, this.costs, 0, costs.length);
            }
            if (windowEnergy != null) {
                System.arraycopy(windowEnergy, 0, this.windowEnergy, 0, windowEnergy.length);
            }
            if (windowThreshold != null) {
                System.arraycopy(windowThreshold, 0, this.windowThreshold, 0, windowThreshold.length);
            }
            if (previousLong != null) {
                System.arraycopy(previousLong, 0, this.previousLong, 0, previousLong.length);
            }
            this.previousLongValid = previousLongValid;
            if (previousShort != null) {
                System.arraycopy(previousShort, 0, this.previousShort, 0, previousShort.length);
            }
            this.previousShortValid = previousShortValid;
            if (tnsOrders != null) {
                System.arraycopy(tnsOrders, 0, this.tnsOrders, 0, tnsOrders.length);
            }
            if (tnsIndexes != null) {
                System.arraycopy(tnsIndexes, 0, this.tnsIndexes, 0, tnsIndexes.length);
            }
            this.tnsActive = tnsActive;
            this.maxBands = maxBands;
            this.globalGain = globalGain;
            if (distortionMemo != null) {
                System.arraycopy(distortionMemo, 0, this.distortionMemo, 0, distortionMemo.length);
            }
            if (memoStamp != null) {
                System.arraycopy(memoStamp, 0, this.memoStamp, 0, memoStamp.length);
            }
            this.frameStamp = frameStamp;
            if (quantScalefactor != null) {
                System.arraycopy(quantScalefactor, 0, this.quantScalefactor, 0, quantScalefactor.length);
            }
            if (quantStamp != null) {
                System.arraycopy(quantStamp, 0, this.quantStamp, 0, quantStamp.length);
            }
            if (quantPeak != null) {
                System.arraycopy(quantPeak, 0, this.quantPeak, 0, quantPeak.length);
            }
            if (costMemo != null) {
                System.arraycopy(costMemo, 0, this.costMemo, 0, costMemo.length);
            }
            if (costStamp != null) {
                System.arraycopy(costStamp, 0, this.costStamp, 0, costStamp.length);
            }
            if (costScalefactor != null) {
                System.arraycopy(costScalefactor, 0, this.costScalefactor, 0, costScalefactor.length);
            }
            if (costExhaustive != null) {
                System.arraycopy(costExhaustive, 0, this.costExhaustive, 0, costExhaustive.length);
            }
            if (tnsScratch != null) {
                System.arraycopy(tnsScratch, 0, this.tnsScratch, 0, tnsScratch.length);
            }
            if (bookScratch != null) {
                System.arraycopy(bookScratch, 0, this.bookScratch, 0, bookScratch.length);
            }
            if (segmentCosts != null) {
                System.arraycopy(segmentCosts, 0, this.segmentCosts, 0, segmentCosts.length);
            }
            this.sampleRate = sampleRate;
            this.channelBitrate = channelBitrate;
            this.noiseSubstitution = noiseSubstitution;
            this.intensityStereo = intensityStereo;
            if (specialBooks != null) {
                System.arraycopy(specialBooks, 0, this.specialBooks, 0, specialBooks.length);
            }
            if (specialValues != null) {
                System.arraycopy(specialValues, 0, this.specialValues, 0, specialValues.length);
            }
            if (codedValues != null) {
                System.arraycopy(codedValues, 0, this.codedValues, 0, codedValues.length);
            }
            if (noiseLike != null) {
                System.arraycopy(noiseLike, 0, this.noiseLike, 0, noiseLike.length);
            }
            this.windowLines = windowLines == null ? null : windowLines.clone();
            this.noiseLevel = noiseLevel;
            if (noiseRatios != null) {
                System.arraycopy(noiseRatios, 0, this.noiseRatios, 0, noiseRatios.length);
            }
            this.arithmeticReset = arithmeticReset;
            this.arithmetic = arithmetic;
            if (arithmeticUndo != null) {
                arithmeticUndo.run();
            }
        };
    }
}
