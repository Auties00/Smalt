package com.github.auties00.smalt.container.dash;

import com.github.auties00.smalt.internal.check.Checks;

import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Holds the settings of a {@link DashDemuxer} that only DASH has: which representations and adaptation sets of the
 * manifest are read, and how a dynamic manifest is followed. Instances are immutable and thread-safe; create them
 * with {@link #builder()} or start from {@link #defaults()}.
 */
public final class DashDemuxerOptions {
    /**
     * The options of {@link #defaults()}.
     */
    private static final DashDemuxerOptions DEFAULTS = new DashDemuxerOptions(null, List.of(), false, false, null,
            Sleeper.system(), InstantSource.system());

    private final RepresentationSelector representationSelector;
    private final List<String> preferredLanguages;
    private final boolean live;
    private final boolean liveFromFirstSegment;
    private final Duration liveStallTimeout;
    private final Sleeper sleeper;
    private final InstantSource clock;

    private DashDemuxerOptions(RepresentationSelector representationSelector, List<String> preferredLanguages,
                               boolean live, boolean liveFromFirstSegment, Duration liveStallTimeout,
                               Sleeper sleeper, InstantSource clock) {
        this.representationSelector = representationSelector;
        this.preferredLanguages = preferredLanguages;
        this.live = live;
        this.liveFromFirstSegment = liveFromFirstSegment;
        this.liveStallTimeout = liveStallTimeout;
        this.sleeper = sleeper;
        this.clock = clock;
    }

    /**
     * Returns options that read every representation of every adaptation set, and a dynamic manifest as far as it
     * lists.
     *
     * @return the default options
     */
    public static DashDemuxerOptions defaults() {
        return DEFAULTS;
    }

    /**
     * Returns a builder initialized with {@link #defaults()}.
     *
     * @return the builder
     */
    public static Builder builder() {
        return new Builder(DEFAULTS);
    }

    /**
     * {@return a builder initialized with these options}
     */
    public Builder toBuilder() {
        return new Builder(this);
    }

    /**
     * {@return the selector of the one representation read of each adaptation set, or empty to read every
     * representation; empty by default}
     *
     * <p>The selector chooses among the representations of an adaptation set, or of the adaptation sets of one
     * period that an {@code urn:mpeg:dash:adaptation-set-switching:2016} supplemental property links (ISO/IEC 23009-1
     * clause 5.3.3.5), which are chosen from as one; the representations of adaptation sets left out by
     * {@link #preferredLanguages()} are not offered.
     */
    public Optional<RepresentationSelector> representationSelector() {
        return Optional.ofNullable(representationSelector);
    }

    /**
     * {@return the languages of the audio and text adaptation sets to read, most preferred first, as RFC 5646
     * language tags; empty, the default, to read every adaptation set}
     *
     * <p>With languages, the demuxer reads, in each period, one adaptation set (or set of linked adaptation sets) of
     * each of the content types {@code audio} and {@code text}: the first whose {@code lang} matches the most
     * preferred language that any of them matches (a tag matches a language that is it or starts with it followed by
     * a hyphen, ignoring case), or else the first with the {@code main} role, or else the first. Adaptation sets of
     * other content types are all read.
     */
    public List<String> preferredLanguages() {
        return preferredLanguages;
    }

    /**
     * {@return whether a dynamic manifest ({@code type="dynamic"}) is followed as its segments become available;
     * {@code false} by default, which reads it as far as it lists at its {@code publishTime}}
     *
     * <p>A followed manifest starts near its live edge (see {@link #liveFromFirstSegment()}) and its segments are read
     * as they become available on the {@link #clock()}, at {@code availabilityStartTime} plus the end of the segment
     * on the presentation timeline less its {@code availabilityTimeOffset} (ISO/IEC 23009-1 clause 5.3.9.5.3). The
     * manifest is reloaded through the resolver of the demuxer options, from its {@code Location} or else the location
     * it was opened from, once its {@code minimumUpdatePeriod} has passed since it was last loaded when the segments
     * it lists have been read, and at once when a segment carries an MPD validity expiration event
     * ({@code urn:mpeg:dash:event:2012}, clause 5.10.4); a manifest without {@code minimumUpdatePeriod} does not
     * change and is not reloaded. {@link DashDemuxer#read()} blocks while it waits. A representation continues
     * into the next period in the representation of the same {@code id} in an adaptation set of the same content
     * type, or else in a representation of the adaptation set of the same {@code id}, or else of the first
     * adaptation set of the same content type, chosen as {@link #representationSelector()} chooses; its tracks
     * continue the tracks of the same kind and codec, a track of another kind or codec being left out. A followed
     * presentation ends once the manifest has become static, or its last period has an end, and its segments are
     * read, or when no segment has become available for {@link #liveStallTimeout()}. It cannot seek and its
     * duration is unknown.
     */
    public boolean followsLive() {
        return live;
    }

    /**
     * {@return whether a followed dynamic manifest is read from the first segment still in its time-shift buffer
     * rather than near its live edge; {@code false} by default}
     *
     * <p>Near the live edge means from the segment that holds the presentation time its
     * {@code suggestedPresentationDelay} before the {@link #clock() current time}, or three times its
     * {@code maxSegmentDuration} (or else its first representation's segment duration) when it suggests none, every
     * representation starting at the same time.
     */
    public boolean liveFromFirstSegment() {
        return liveFromFirstSegment;
    }

    /**
     * {@return how long a followed dynamic manifest may make no segment available before it is read as ended, or
     * empty for six times the longest of its {@code maxSegmentDuration}, its {@code minimumUpdatePeriod} and the
     * last segment's duration; empty by default}
     *
     * <p>The time counted is the time waited since the last segment of the stream became available.
     */
    public Optional<Duration> liveStallTimeout() {
        return Optional.ofNullable(liveStallTimeout);
    }

    /**
     * {@return how the demuxer waits for the segments and reloads of a followed dynamic manifest;
     * {@link Sleeper#system()} by default}
     */
    public Sleeper sleeper() {
        return sleeper;
    }

    /**
     * {@return the wall clock against which a followed dynamic manifest's segments become available;
     * {@link InstantSource#system()} by default}
     *
     * <p>A manifest's {@code UTCTiming} element (ISO/IEC 23009-1 clause 5.8.4.11) corrects this clock by how far the
     * server's clock is ahead of it: the first element of the {@code urn:mpeg:dash:utc:direct} scheme, whose time
     * every version of the manifest gives again, or of the {@code http-xsdate} or {@code http-iso} scheme, whose
     * first URL is read once through the resolver of the demuxer options when the demuxer opens. The other schemes,
     * and an element whose time cannot be read, leave the clock as it is.
     */
    public InstantSource clock() {
        return clock;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof DashDemuxerOptions that
                && Objects.equals(representationSelector, that.representationSelector)
                && preferredLanguages.equals(that.preferredLanguages) && live == that.live
                && liveFromFirstSegment == that.liveFromFirstSegment
                && Objects.equals(liveStallTimeout, that.liveStallTimeout) && sleeper.equals(that.sleeper)
                && clock.equals(that.clock);
    }

    @Override
    public int hashCode() {
        return Objects.hash(representationSelector, preferredLanguages, live, liveFromFirstSegment, liveStallTimeout,
                sleeper, clock);
    }

    @Override
    public String toString() {
        return "DashDemuxerOptions[representation=" + (representationSelector == null ? "all" : representationSelector)
                + ", languages=" + preferredLanguages + ", live=" + live + ", liveFromFirstSegment="
                + liveFromFirstSegment + ", liveStallTimeout="
                + (liveStallTimeout == null ? "automatic" : liveStallTimeout) + "]";
    }

    /**
     * Chooses the representation of an adaptation set to read.
     */
    @FunctionalInterface
    public interface RepresentationSelector {
        /**
         * Chooses a representation.
         *
         * @param representations the representations of an adaptation set, or of linked adaptation sets, in
         * document order, at least one
         * @return one of {@code representations}
         */
        DashRepresentation select(List<DashRepresentation> representations);

        /**
         * Returns the selector of the representation of the highest {@code bandwidth}, the first of them on a tie.
         *
         * @return the selector
         */
        static RepresentationSelector highestBandwidth() {
            return representations -> representations.stream()
                    .max(Comparator.comparingLong(DashRepresentation::bandwidth)
                            .thenComparing(representation -> -representations.indexOf(representation)))
                    .orElseThrow();
        }

        /**
         * Returns the selector of the representation of the lowest {@code bandwidth}, the first of them on a tie.
         *
         * @return the selector
         */
        static RepresentationSelector lowestBandwidth() {
            return representations -> representations.stream()
                    .min(Comparator.comparingLong(DashRepresentation::bandwidth)).orElseThrow();
        }

        /**
         * Returns the selector of the representation of the highest {@code bandwidth} at most a limit, the first of
         * them on a tie, or of the lowest when every representation exceeds it.
         *
         * @param bitsPerSecond the limit, in bits per second
         * @return the selector
         * @throws IllegalArgumentException if the limit is negative
         */
        static RepresentationSelector bandwidthAtMost(long bitsPerSecond) {
            Checks.nonNegative("bandwidth limit", bitsPerSecond);
            return representations -> {
                var fitting = representations.stream()
                        .filter(representation -> representation.bandwidth() <= bitsPerSecond).toList();
                return fitting.isEmpty() ? lowestBandwidth().select(representations)
                        : highestBandwidth().select(fitting);
            };
        }
    }

    /**
     * Waits for the segments and reloads of a followed dynamic manifest.
     */
    @FunctionalInterface
    public interface Sleeper {
        /**
         * Waits.
         *
         * @param duration how long, positive
         * @throws InterruptedException if the thread is interrupted while it waits
         */
        void sleep(Duration duration) throws InterruptedException;

        /**
         * {@return the sleeper that suspends the calling thread with {@link Thread#sleep(Duration)}}
         */
        static Sleeper system() {
            return SystemSleeper.INSTANCE;
        }
    }

    /**
     * The sleeper of {@link Sleeper#system()}.
     */
    private enum SystemSleeper implements Sleeper {
        /**
         * The sleeper.
         */
        INSTANCE;

        @Override
        public void sleep(Duration duration) throws InterruptedException {
            Thread.sleep(duration);
        }
    }

    /**
     * Assembles {@link DashDemuxerOptions} setting by setting.
     *
     * <p>Setters reject {@code null}; {@link #build()} checks the values. Instances are not thread-safe.
     */
    public static final class Builder {
        private RepresentationSelector representationSelector;
        private List<String> preferredLanguages;
        private boolean live;
        private boolean liveFromFirstSegment;
        private Duration liveStallTimeout;
        private Sleeper sleeper;
        private InstantSource clock;

        private Builder(DashDemuxerOptions options) {
            this.representationSelector = options.representationSelector;
            this.preferredLanguages = options.preferredLanguages;
            this.live = options.live;
            this.liveFromFirstSegment = options.liveFromFirstSegment;
            this.liveStallTimeout = options.liveStallTimeout;
            this.sleeper = options.sleeper;
            this.clock = options.clock;
        }

        /**
         * Reads the one representation of each adaptation set a selector chooses; see
         * {@link DashDemuxerOptions#representationSelector()}.
         *
         * @param selector the selector that picks one representation of each adaptation set
         * @return this builder
         */
        public Builder representationSelector(RepresentationSelector selector) {
            this.representationSelector = Objects.requireNonNull(selector, "selector");
            return this;
        }

        /**
         * Reads every representation, the default; see {@link DashDemuxerOptions#representationSelector()}.
         *
         * @return this builder
         */
        public Builder allRepresentations() {
            this.representationSelector = null;
            return this;
        }

        /**
         * Reads one audio and one text adaptation set of each period, chosen by language; see
         * {@link DashDemuxerOptions#preferredLanguages()}.
         *
         * @param languages the RFC 5646 language tags, most preferred first; empty to read every adaptation set
         * @return this builder
         */
        public Builder preferredLanguages(List<String> languages) {
            this.preferredLanguages = List.copyOf(languages);
            return this;
        }

        /**
         * Sets whether a dynamic manifest is followed; see {@link DashDemuxerOptions#followsLive()}.
         *
         * @param follow the value
         * @return this builder
         */
        public Builder followLive(boolean follow) {
            this.live = follow;
            return this;
        }

        /**
         * Sets whether a followed dynamic manifest is read from the start of its time-shift buffer; see
         * {@link DashDemuxerOptions#liveFromFirstSegment()}.
         *
         * @param fromFirst the value
         * @return this builder
         */
        public Builder liveFromFirstSegment(boolean fromFirst) {
            this.liveFromFirstSegment = fromFirst;
            return this;
        }

        /**
         * Sets how long a followed dynamic manifest may make no segment available; see
         * {@link DashDemuxerOptions#liveStallTimeout()}.
         *
         * @param timeout the time, positive
         * @return this builder
         */
        public Builder liveStallTimeout(Duration timeout) {
            this.liveStallTimeout = Objects.requireNonNull(timeout, "timeout");
            return this;
        }

        /**
         * Ends a followed dynamic manifest after the automatic stall timeout, the default; see
         * {@link DashDemuxerOptions#liveStallTimeout()}.
         *
         * @return this builder
         */
        public Builder automaticLiveStallTimeout() {
            this.liveStallTimeout = null;
            return this;
        }

        /**
         * Sets how the demuxer waits; see {@link DashDemuxerOptions#sleeper()}.
         *
         * @param sleeper the waits for segments and reloads, which tests replace to run without delay
         * @return this builder
         */
        public Builder sleeper(Sleeper sleeper) {
            this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
            return this;
        }

        /**
         * Sets the wall clock; see {@link DashDemuxerOptions#clock()}.
         *
         * @param clock the current time, which tests replace with a clock the sleeper advances
         * @return this builder
         */
        public Builder clock(InstantSource clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        /**
         * Builds the options.
         *
         * @return the options
         * @throws IllegalArgumentException if a preferred language is blank or the stall timeout is not positive
         */
        public DashDemuxerOptions build() {
            var languages = new ArrayList<String>();
            for (var language : preferredLanguages) {
                languages.add(Checks.notEmpty("preferred language", language.strip()).toLowerCase(Locale.ROOT));
            }
            return new DashDemuxerOptions(representationSelector, List.copyOf(languages), live, liveFromFirstSegment,
                    liveStallTimeout == null ? null : Checks.positive("live stall timeout", liveStallTimeout),
                    sleeper, clock);
        }
    }
}
