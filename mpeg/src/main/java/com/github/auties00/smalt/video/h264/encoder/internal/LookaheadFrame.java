package com.github.auties00.smalt.video.h264.encoder.internal;

/**
 * Holds a source picture that was analyzed but not yet encoded: the converted samples, the
 * half-resolution costs of {@link FrameAnalyzer} and the timestamps the caller gave.
 *
 * <p>Instances are recycled by {@link EncoderCore}, so every field is overwritten when a picture
 * enters the look-ahead queue.
 */
final class LookaheadFrame {
    /**
     * The converted source samples, or {@code null} when the engine keeps the source elsewhere.
     */
    final Frame source;

    /**
     * The intra cost of each macroblock, see {@link FrameAnalyzer#intraCost}.
     */
    final int[] intraCost;

    /**
     * The inter cost of each macroblock against the previous source picture, see
     * {@link FrameAnalyzer#interCost}.
     */
    final int[] interCost;

    /**
     * The half-resolution vector of each macroblock, see {@link FrameAnalyzer#vectors}.
     */
    final int[] vectors;

    /**
     * The luma activity of each macroblock, see {@link FrameAnalyzer#activity}.
     */
    final int[] activity;

    /**
     * The brightness of each macroblock, see {@link FrameAnalyzer#brightness}.
     */
    final int[] brightness;

    /**
     * The sum of {@link #intraCost}.
     */
    long intraSum;

    /**
     * The sum of the smaller of the inter and intra cost of each macroblock.
     */
    long interSum;

    /**
     * The presentation timestamp in time-base units.
     */
    long pts;

    /**
     * The duration in time-base units, or {@code 0} when unknown.
     */
    long duration;

    /**
     * Whether the timestamp was moved forward to follow the previous picture's.
     */
    boolean nominal;

    /**
     * Whether a key frame was requested at or before this picture.
     */
    boolean keyframeRequested;

    /**
     * The SEI NAL unit of the picture's side data, or {@code null} for none.
     */
    byte[] sei;

    /**
     * The picture type of an intra coded (IDR) picture.
     */
    static final int INTRA = 0;

    /**
     * The picture type of a P picture.
     */
    static final int PREDICTED = 1;

    /**
     * The picture type of a B picture that no other picture references.
     */
    static final int BIDIRECTIONAL = 2;

    /**
     * The picture type of a B picture that other B pictures reference.
     */
    static final int B_REFERENCED = 3;

    /**
     * The duration in seconds rate control assumes for the picture.
     */
    double seconds;

    /**
     * The index of the picture in display order, counted from the first picture of the stream.
     */
    long displayIndex;

    /**
     * Whether the picture is coded as an IDR picture.
     */
    boolean idr;

    /**
     * The picture type, one of {@link #INTRA}, {@link #PREDICTED}, {@link #BIDIRECTIONAL}
     * and {@link #B_REFERENCED}.
     */
    int type;

    /**
     * The picture order count of the picture, relative to the last IDR picture before it.
     */
    long poc;

    /**
     * For an anchor picture, the number of B pictures coded after it that precede it in display
     * order.
     */
    int bCount;

    /**
     * For an anchor picture, the sum of the inter costs of the pictures it covers, itself and its
     * B pictures.
     */
    long groupInter;

    /**
     * For an anchor picture, the sum of the durations in seconds of the pictures it covers.
     */
    double groupSeconds;

    /**
     * Constructs a look-ahead frame.
     *
     * @param width the coded luma width
     * @param height the coded luma height
     */
    LookaheadFrame(int width, int height) {
        this(new Frame(width, height), (width >> 4) * (height >> 4));
    }

    /**
     * Allocates the analysis results of a frame whose source picture an engine keeps elsewhere: the
     * extended engine analyzes an 8-bit copy of its source luma, and keeps only the results.
     *
     * @param mbCount the number of macroblocks of a picture
     */
    LookaheadFrame(int mbCount) {
        this(null, mbCount);
    }

    /**
     * Allocates a look-ahead frame.
     *
     * @param source the source picture, or {@code null}
     * @param count the number of macroblocks of a picture
     */
    private LookaheadFrame(Frame source, int count) {
        this.source = source;
        this.intraCost = new int[count];
        this.interCost = new int[count];
        this.vectors = new int[count];
        this.activity = new int[count];
        this.brightness = new int[count];
    }

    /**
     * Copies the results of an analysis into this frame.
     *
     * @param analyzer the analyzer that has finished a picture
     */
    void store(FrameAnalyzer analyzer) {
        System.arraycopy(analyzer.intraCost, 0, intraCost, 0, intraCost.length);
        System.arraycopy(analyzer.interCost, 0, interCost, 0, interCost.length);
        System.arraycopy(analyzer.vectors, 0, vectors, 0, vectors.length);
        System.arraycopy(analyzer.activity, 0, activity, 0, activity.length);
        System.arraycopy(analyzer.brightness, 0, brightness, 0, brightness.length);
        intraSum = analyzer.intraSum;
        interSum = analyzer.interSum;
    }

    /**
     * Records what planning and coding change of this entry, for a whole-state checkpoint of the encoder; the
     * source picture changes only when the entry is filled again.
     *
     * @return puts the object back to this time; it may be run more than once
     */
    public Runnable undo() {
        var intraCost = this.intraCost.clone();
        var interCost = this.interCost.clone();
        var vectors = this.vectors.clone();
        var activity = this.activity.clone();
        var brightness = this.brightness.clone();
        var intraSum = this.intraSum;
        var interSum = this.interSum;
        var pts = this.pts;
        var duration = this.duration;
        var nominal = this.nominal;
        var keyframeRequested = this.keyframeRequested;
        var sei = this.sei;
        var seconds = this.seconds;
        var displayIndex = this.displayIndex;
        var idr = this.idr;
        var type = this.type;
        var poc = this.poc;
        var bCount = this.bCount;
        var groupInter = this.groupInter;
        var groupSeconds = this.groupSeconds;
        return () -> {
            System.arraycopy(intraCost, 0, this.intraCost, 0, intraCost.length);
            System.arraycopy(interCost, 0, this.interCost, 0, interCost.length);
            System.arraycopy(vectors, 0, this.vectors, 0, vectors.length);
            System.arraycopy(activity, 0, this.activity, 0, activity.length);
            System.arraycopy(brightness, 0, this.brightness, 0, brightness.length);
            this.intraSum = intraSum;
            this.interSum = interSum;
            this.pts = pts;
            this.duration = duration;
            this.nominal = nominal;
            this.keyframeRequested = keyframeRequested;
            this.sei = sei;
            this.seconds = seconds;
            this.displayIndex = displayIndex;
            this.idr = idr;
            this.type = type;
            this.poc = poc;
            this.bCount = bCount;
            this.groupInter = groupInter;
            this.groupSeconds = groupSeconds;
        };
    }
}
