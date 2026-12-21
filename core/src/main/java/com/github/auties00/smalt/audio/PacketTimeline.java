package com.github.auties00.smalt.audio;

/**
 * Places the packets of an audio track that present samples on the track's timeline, deciding where a decode from the
 * start fills a gap between two packets with silence and where it joins their samples.
 *
 * <p>The state is what a later decision depends on: the end of the samples the last presenting packet presented, its
 * timestamp and declared duration, and whether the timestamps were seen to follow the codec's samples exactly or
 * within the rounding of millisecond timestamps. Positions count samples at the codec rate. A
 * {@link AudioStreamDecoder} decides with one instance, and a seek replays the decisions of a decode from the start
 * with another, fed the same packets, so that both agree on every gap.
 *
 * <p>Instances are not thread-safe.
 */
final class PacketTimeline {
    /**
     * The value of a position that is not known.
     */
    static final long UNKNOWN = Long.MIN_VALUE;

    /**
     * The end, on the track's timeline, of the samples the last presenting packet presented, or {@link #UNKNOWN}
     * before the first one and after one that overlapped the samples before it by more than the rounding of the
     * timestamps.
     */
    private long presentedEnd = UNKNOWN;

    /**
     * The timestamp of the last presenting packet, or {@link #UNKNOWN} when it had none.
     */
    private long presentedIndex = UNKNOWN;

    /**
     * The declared duration of the last presenting packet, or -1 when it declared none.
     */
    private long presentedDeclared = -1;

    /**
     * Whether a presenting packet started where the one before it ended, give or take {@link #jitterTolerance}.
     */
    private boolean contiguous;

    /**
     * Whether a presenting packet started exactly where the one before it ended, within {@link #gapTolerance}.
     */
    private boolean exactTransition;

    /**
     * Whether a presenting packet started a little before or after the end of the one before it, or overlapped it.
     */
    private boolean inexact;

    /**
     * The index of the last placed packet after which the timeline treats gaps differently than before it,
     * {@link #UNKNOWN} when none did, or {@link Long#MAX_VALUE} once a restart lost it.
     */
    private long changedAt = UNKNOWN;

    /**
     * The largest difference between a packet's timestamp and the end of the samples before it that the rounding of
     * the track's time base explains.
     */
    private long gapTolerance;

    /**
     * The largest difference that timestamps of a millisecond's precision explain, at least {@link #gapTolerance}.
     */
    private long jitterTolerance;

    /**
     * Constructs a timeline with no packet placed.
     *
     * @param gapTolerance the rounding of the track's time base, in samples
     * @param jitterTolerance the rounding of millisecond timestamps, in samples, at least {@code gapTolerance}
     */
    PacketTimeline(long gapTolerance, long jitterTolerance) {
        this.gapTolerance = gapTolerance;
        this.jitterTolerance = jitterTolerance;
    }

    /**
     * Places a packet that presents samples and returns the silence that fills the gap before it.
     *
     * <p>A gap is filled only when it exceeds the rounding of the timestamps, {@link #gapTolerance} once packets were
     * seen to follow each other exactly and none missed, {@link #jitterTolerance} otherwise, and the timestamps were
     * shown to follow the codec's samples: an earlier packet started where the one before it ended, or the last
     * presenting packet presented its declared duration. Smaller differences and overlaps mark the timestamps
     * inexact and leave the samples joined. A packet that overlaps the samples before it by more than the rounding
     * leaves the end unknown, so the packet after it follows it without a gap whatever its timestamp.
     *
     * @param index the packet's timestamp in samples, or {@link #UNKNOWN} when it has none
     * @param skip the samples its discard start drops
     * @param declared its declared duration in samples, or -1 when it declares none
     * @return the number of samples of silence before the packet's samples, 0 for none
     */
    long place(long index, long skip, long declared) {
        if (index == UNKNOWN) {
            presentedIndex = UNKNOWN;
            presentedDeclared = declared;
            return 0;
        }
        var start = index + skip;
        var before = flags();
        var anchored = true;
        var fill = 0L;
        if (presentedEnd != UNKNOWN) {
            var gap = start - presentedEnd;
            if (Math.abs(gap) <= gapTolerance) {
                exactTransition = true;
                contiguous = true;
            } else if (gap > (exactTransition && !inexact ? gapTolerance : jitterTolerance)) {
                if (contiguous || presentedAsDeclared()) {
                    fill = gap;
                }
            } else {
                inexact = true;
                contiguous |= Math.abs(gap) <= jitterTolerance;
                anchored = gap >= -jitterTolerance;
            }
        }
        presentedEnd = anchored ? start : UNKNOWN;
        presentedIndex = index;
        presentedDeclared = declared;
        if (flags() != before && changedAt != Long.MAX_VALUE) {
            changedAt = index;
        }
        return fill;
    }

    /**
     * {@return the flags that decide how gaps are treated, as bits}
     */
    private int flags() {
        return (contiguous ? 1 : 0) | (exactTransition ? 2 : 0) | (inexact ? 4 : 0);
    }

    /**
     * Returns the index of the last placed packet after which the timeline treats gaps differently than before it.
     * The flags only ever change one way until a restart, so a timeline that reached a later packet treats gaps as
     * this one did after any packet past the returned index.
     *
     * @return the index, {@link #UNKNOWN} when no packet changed them, or {@link Long#MAX_VALUE} when a restart lost
     * track of them
     */
    long changedAt() {
        return changedAt;
    }

    /**
     * Takes how another timeline treats gaps, for a timeline that has placed no packet yet and continues the track at
     * a packet past {@link #changedAt()} of the other.
     *
     * @param other the timeline of a decode from the start of the track at or after that packet
     */
    void treatGapsAs(PacketTimeline other) {
        contiguous = other.contiguous;
        exactTransition = other.exactTransition;
        inexact = other.inexact;
        changedAt = other.changedAt;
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
     * Returns whether the last presenting packet presented its declared duration, give or take the rounding of the
     * timestamps.
     *
     * @return {@code true} when the packet had a timestamp and a duration and its samples filled it
     */
    private boolean presentedAsDeclared() {
        return presentedIndex != UNKNOWN && presentedDeclared > 0
                && Math.abs(presentedEnd - presentedIndex - presentedDeclared) <= jitterTolerance;
    }

    /**
     * Starts the timeline afresh, as a codec configuration change does, with the tolerances of the new codec rate.
     *
     * @param gapTolerance the rounding of the track's time base, in samples
     * @param jitterTolerance the rounding of millisecond timestamps, in samples
     */
    void restart(long gapTolerance, long jitterTolerance) {
        presentedEnd = UNKNOWN;
        presentedIndex = UNKNOWN;
        presentedDeclared = -1;
        contiguous = false;
        exactTransition = false;
        inexact = false;
        changedAt = Long.MAX_VALUE;
        this.gapTolerance = gapTolerance;
        this.jitterTolerance = jitterTolerance;
    }

    /**
     * Makes this timeline equal to another.
     *
     * @param other the timeline to copy
     */
    void copyFrom(PacketTimeline other) {
        presentedEnd = other.presentedEnd;
        presentedIndex = other.presentedIndex;
        presentedDeclared = other.presentedDeclared;
        contiguous = other.contiguous;
        exactTransition = other.exactTransition;
        inexact = other.inexact;
        changedAt = other.changedAt;
        gapTolerance = other.gapTolerance;
        jitterTolerance = other.jitterTolerance;
    }

    /**
     * {@return a copy of this timeline}
     */
    PacketTimeline copy() {
        var copy = new PacketTimeline(gapTolerance, jitterTolerance);
        copy.copyFrom(this);
        return copy;
    }

    /**
     * {@return the rounding of the track's time base, in samples}
     */
    long gapTolerance() {
        return gapTolerance;
    }

    /**
     * {@return the rounding of millisecond timestamps, in samples}
     */
    long jitterTolerance() {
        return jitterTolerance;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Two timelines are equal when they decide every later gap alike; {@link #changedAt()}, which records their
     * history, is not compared.
     */
    @Override
    public boolean equals(Object object) {
        return object instanceof PacketTimeline other && presentedEnd == other.presentedEnd
                && presentedIndex == other.presentedIndex && presentedDeclared == other.presentedDeclared
                && contiguous == other.contiguous && exactTransition == other.exactTransition
                && inexact == other.inexact && gapTolerance == other.gapTolerance
                && jitterTolerance == other.jitterTolerance;
    }

    @Override
    public int hashCode() {
        return Long.hashCode(presentedEnd) * 31 + Long.hashCode(presentedIndex);
    }

    @Override
    public String toString() {
        return "PacketTimeline[end=" + presentedEnd + ", index=" + presentedIndex + ", declared=" + presentedDeclared
                + ", contiguous=" + contiguous + ", exact=" + exactTransition + ", inexact=" + inexact + "]";
    }
}
