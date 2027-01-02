package com.github.auties00.smalt.audio;

/**
 * Places the packets of an audio track that present samples on the track's timeline, deciding where a decode from the
 * start fills a gap between two packets with silence and where it joins their samples.
 *
 * <p>The state is the end of the samples the last presenting packet presented, and whether the timestamps were seen to
 * be less precise than the container states. Positions count samples at the codec
 * rate. A {@link AudioStreamDecoder} decides with one instance, and a seek replays the decisions of a decode from the
 * start with another, fed the same packets, so that both agree on every gap.
 *
 * <p>Instances are not thread-safe.
 */
final class PacketTimeline {
    /**
     * The value of a position that is not known.
     */
    static final long UNKNOWN = Long.MIN_VALUE;

    /**
     * The small overlaps that show timestamps to be rounded; a single one may be a fault of its own.
     */
    private static final int COARSE_OVERLAPS = 2;

    /**
     * The end, on the track's timeline, of the samples the last presenting packet presented, or {@link #UNKNOWN}
     * before the first one and after one that overlapped the samples before it by more than the rounding of the
     * timestamps.
     */
    private long presentedEnd = UNKNOWN;

    /**
     * The largest difference between a packet's timestamp and the end of the samples before it that the precision the
     * container states for its timestamps explains.
     */
    private long tolerance;

    /**
     * The largest difference that timestamps of a millisecond's precision explain, at least {@link #tolerance}.
     */
    private long coarseTolerance;

    /**
     * The number of packets that started a little before the end of the samples before them, up to
     * {@value #COARSE_OVERLAPS}, which show the timestamps less precise than the container states.
     */
    private int overlaps;

    /**
     * Whether the last packet was one of {@link #overlaps}: its own timestamp is then too early, and with it the gap
     * measured from it too long.
     */
    private boolean early;

    /**
     * Whether a packet started where the one before it ended, within {@link #tolerance}, or the timestamps are known to
     * be exact: until then a small gap may be the rounding of a file that holds the times of a coarser one.
     */
    private boolean exact;

    /**
     * How far the samples joined since the last gap filled lie behind the timestamps, in samples: the sum of the small
     * differences left out. Rounding keeps it within {@link #coarseTolerance}.
     */
    private long behind;

    /**
     * The value {@link #exact} starts with.
     */
    private final boolean trusted;

    /**
     * Constructs a timeline with no packet placed.
     *
     * @param tolerance the rounding of the timestamps by their stated precision, in samples
     * @param coarseTolerance the rounding of millisecond timestamps, in samples, at least {@code tolerance}
     * @param trusted whether the timestamps count samples, so that the smallest gap is one from the start
     */
    PacketTimeline(long tolerance, long coarseTolerance, boolean trusted) {
        this.trusted = trusted;
        this.exact = trusted;
        this.tolerance = tolerance;
        this.coarseTolerance = coarseTolerance;
    }

    /**
     * Places a packet that presents samples and returns the silence that fills the gap before it.
     *
     * <p>A gap is filled when it exceeds the rounding of the timestamps, from the second packet on: by the precision
     * the container states, or by milliseconds until a packet followed the one before it exactly and once two started a
     * little early, as no exact timestamp does. Smaller gaps and overlaps leave the samples joined, but they are added
     * up: rounding cancels out, and a sum that exceeds that of millisecond timestamps, as of a recorder whose clock is
     * slow, is filled. A packet that overlaps the samples before it by more than the rounding leaves the end unknown, so the packet
     * after it follows it without a gap whatever its timestamp. Nothing else joins packets: a stream whose packets all
     * lie the same time apart, longer than they last, is a stream of pauses, as a voice message coded with
     * discontinuous transmission is.
     *
     * @param index the packet's timestamp in samples, or {@link #UNKNOWN} when it has none
     * @param skip the samples its discard start drops
     * @return the number of samples of silence before the packet's samples, 0 for none
     */
    long place(long index, long skip) {
        if (index == UNKNOWN) {
            return 0;
        }
        var start = index + skip;
        var end = presentedEnd != UNKNOWN;
        var gap = end ? start - presentedEnd : 0;
        presentedEnd = gap >= -coarseTolerance ? start : UNKNOWN;
        var afterEarly = early;
        early = gap < -tolerance && gap >= -coarseTolerance;
        if (early && overlaps < COARSE_OVERLAPS) {
            overlaps++;
        }
        var bound = overlaps == COARSE_OVERLAPS || afterEarly || !exact ? coarseTolerance : tolerance;
        exact |= end && Math.abs(gap) <= tolerance;
        if (gap > bound) {
            return gap;
        }
        behind = presentedEnd == UNKNOWN ? 0 : behind + gap;
        if (behind <= coarseTolerance) {
            return 0;
        }
        var sum = behind;
        behind = 0;
        return sum;
    }

    /**
     * Records that the packet placed last presented more samples.
     *
     * @param frames the number of samples
     */
    void presented(long frames) {
        if (presentedEnd != UNKNOWN) {
            presentedEnd += frames;
        }
    }

    /**
     * Starts the timeline afresh, as a codec configuration change does, with the tolerances of the new codec rate.
     *
     * @param tolerance the rounding of the timestamps by their stated precision, in samples
     * @param coarseTolerance the rounding of millisecond timestamps, in samples
     */
    void restart(long tolerance, long coarseTolerance) {
        presentedEnd = UNKNOWN;
        overlaps = 0;
        early = false;
        behind = 0;
        exact = trusted;
        this.tolerance = tolerance;
        this.coarseTolerance = coarseTolerance;
    }

    /**
     * Makes this timeline equal to another.
     *
     * @param other the timeline to copy
     */
    void copyFrom(PacketTimeline other) {
        presentedEnd = other.presentedEnd;
        tolerance = other.tolerance;
        coarseTolerance = other.coarseTolerance;
        overlaps = other.overlaps;
        early = other.early;
        behind = other.behind;
        exact = other.exact;
    }

    /**
     * {@return a copy of this timeline}
     */
    PacketTimeline copy() {
        var copy = new PacketTimeline(tolerance, coarseTolerance, trusted);
        copy.copyFrom(this);
        return copy;
    }

    /**
     * {@return the rounding of the timestamps by their stated precision, in samples}
     */
    long tolerance() {
        return tolerance;
    }

    /**
     * {@return the rounding of millisecond timestamps, in samples}
     */
    long coarseTolerance() {
        return coarseTolerance;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Two timelines are equal when they decide every later gap alike.
     */
    @Override
    public boolean equals(Object object) {
        return object instanceof PacketTimeline other && presentedEnd == other.presentedEnd
                && overlaps == other.overlaps && early == other.early && behind == other.behind
                && exact == other.exact && tolerance == other.tolerance
                && coarseTolerance == other.coarseTolerance;
    }

    @Override
    public int hashCode() {
        return Long.hashCode(presentedEnd);
    }

    @Override
    public String toString() {
        return "PacketTimeline[end=" + presentedEnd + ", tolerance=" + tolerance + ", overlaps=" + overlaps + "]";
    }
}
