package com.github.auties00.smalt.container.hls;

import com.github.auties00.smalt.internal.check.Checks;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Holds the settings of an {@link HlsDemuxer} that only HLS has: which variant and renditions of a master playlist
 * are read, whether the playlist's {@code EXT-X-START} is honored, and how a live playlist is followed. Instances
 * are immutable and thread-safe; create them with {@link #builder()} or start from {@link #defaults()}.
 */
public final class HlsDemuxerOptions {
    /**
     * The options of {@link #defaults()}.
     */
    private static final HlsDemuxerOptions DEFAULTS = new HlsDemuxerOptions(null, List.of(), false, false, false,
            true, null, Sleeper.system());

    private final VariantSelector variantSelector;
    private final List<String> preferredLanguages;
    private final boolean honorStart;
    private final boolean live;
    private final boolean liveFromFirstSegment;
    private final boolean partialSegments;
    private final Duration liveStallTimeout;
    private final Sleeper sleeper;

    private HlsDemuxerOptions(VariantSelector variantSelector, List<String> preferredLanguages, boolean honorStart,
                              boolean live, boolean liveFromFirstSegment, boolean partialSegments,
                              Duration liveStallTimeout, Sleeper sleeper) {
        this.variantSelector = variantSelector;
        this.preferredLanguages = preferredLanguages;
        this.honorStart = honorStart;
        this.live = live;
        this.liveFromFirstSegment = liveFromFirstSegment;
        this.partialSegments = partialSegments;
        this.liveStallTimeout = liveStallTimeout;
        this.sleeper = sleeper;
    }

    /**
     * Returns options that read every variant and rendition of a master playlist from the first segment, and a
     * live playlist as far as it lists.
     *
     * @return the default options
     */
    public static HlsDemuxerOptions defaults() {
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
     * {@return the selector of the one variant of a master playlist that is read, or empty to read every variant;
     * empty by default}
     *
     * <p>With a selector, the demuxer reads the media playlist of the variant it chooses among the
     * {@code EXT-X-STREAM-INF} variants and the renditions of the groups that variant names ({@code AUDIO},
     * {@code VIDEO} and {@code SUBTITLES}); without one, every variant and every rendition is a stream. A media
     * playlist read alone has no variant to choose.
     */
    public Optional<VariantSelector> variantSelector() {
        return Optional.ofNullable(variantSelector);
    }

    /**
     * {@return the languages of the renditions to read, most preferred first, as RFC 5646 language tags; empty, the
     * default, to read every rendition}
     *
     * <p>With languages, the demuxer reads one rendition of each group (RFC 8216 clause 4.3.4.1.1): the first whose
     * {@code LANGUAGE} matches the most preferred language that any of them matches (a tag matches a language that
     * is it or starts with it followed by a hyphen, ignoring case), or else the group's {@code DEFAULT=YES}
     * rendition, or else its first; a rendition without a URI is carried by the variants and adds no stream.
     */
    public List<String> preferredLanguages() {
        return preferredLanguages;
    }

    /**
     * {@return whether reading starts where the {@code EXT-X-START} of the master playlist, or else of the first
     * media playlist, asks; {@code false} by default}
     *
     * <p>A presentation that ends is then {@linkplain HlsDemuxer#seek(long) sought} when the demuxer opens: to the
     * {@code TIME-OFFSET} itself for {@code PRECISE=YES}, or else to the start of the segment that holds it; an
     * offset beyond the playlist is clamped to its start or end (RFC 8216 clause 4.3.5.2). A followed live playlist
     * starts at the segment that holds the offset. A playlist without the tag starts as it would otherwise.
     */
    public boolean honorsStart() {
        return honorStart;
    }

    /**
     * {@return whether a live media playlist, one without {@code EXT-X-ENDLIST} that is not of
     * {@code EXT-X-PLAYLIST-TYPE:VOD}, is followed as the server adds to it; {@code false} by default, which reads
     * it as far as it lists}
     *
     * <p>A followed playlist starts near its end (see {@link #liveFromFirstSegment()}) and is reloaded through the
     * resolver of the demuxer options whenever its segments have been read (RFC 8216 clause 6.3.4): after the target
     * duration, or the part target duration of a playlist with partial segments, when it changed since it was last
     * loaded, and after half that time when it did not; at once, with the delivery directives {@code _HLS_msn} and
     * {@code _HLS_part} in the query of its URI, when its {@code EXT-X-SERVER-CONTROL} says
     * {@code CAN-BLOCK-RELOAD=YES} (rfc8216bis clause 6.2.5.2), the server then holding the request until the
     * playlist holds what they name. {@link HlsDemuxer#read()} blocks while it waits. The segments a reload adds are
     * read after those read before, by their media sequence numbers, so that segments that left the window
     * unread are skipped; their tracks continue the tracks of the same kind and codec, a track of another kind or
     * codec being left out. The playlist ends at its {@code EXT-X-ENDLIST}, or when it has not changed for
     * {@link #liveStallTimeout()}. A followed presentation cannot seek and its duration is unknown.
     */
    public boolean followsLive() {
        return live;
    }

    /**
     * {@return whether a followed live playlist is read from the first segment it lists rather than near its end;
     * {@code false} by default}
     *
     * <p>Near its end means from the last segment that starts at least the {@code HOLD-BACK} of its
     * {@code EXT-X-SERVER-CONTROL} (three target durations by default) before the end of the playlist (RFC 8216
     * clause 6.3.3), or, when {@link #readsPartialSegments() partial segments are read}, from the last segment or
     * {@code INDEPENDENT=YES} part that starts at least its {@code PART-HOLD-BACK} before the end; an
     * {@code EXT-X-START} that {@link #honorsStart() is honored} chooses instead.
     */
    public boolean liveFromFirstSegment() {
        return liveFromFirstSegment;
    }

    /**
     * {@return whether the partial segments of a live playlist ({@code EXT-X-PART}, Low-Latency HLS) are read where
     * their segment is not listed yet; {@code true} by default}
     *
     * <p>The parts of the segment being made, after the last segment the playlist lists, are read as they are
     * listed, and when the playlist is followed the part its {@code EXT-X-PRELOAD-HINT} announces is requested
     * before the playlist is reloaded (rfc8216bis clause 6.3.7); when that segment is later listed, its parts read
     * so far are not read again. Parts are read for fragmented MP4 segments, those of a playlist with
     * {@code EXT-X-MAP} that are not encrypted with {@code METHOD=AES-128}; the segments of a transport stream
     * playlist are read whole.
     */
    public boolean readsPartialSegments() {
        return partialSegments;
    }

    /**
     * {@return how long a followed live playlist may stay unchanged before it is read as ended, or empty for six
     * target durations; empty by default}
     *
     * <p>The time counted is the time waited between reloads that found the playlist unchanged.
     */
    public Optional<Duration> liveStallTimeout() {
        return Optional.ofNullable(liveStallTimeout);
    }

    /**
     * {@return how the demuxer waits between reloads of a followed live playlist; {@link Sleeper#system()} by
     * default}
     */
    public Sleeper sleeper() {
        return sleeper;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof HlsDemuxerOptions that && Objects.equals(variantSelector, that.variantSelector)
                && preferredLanguages.equals(that.preferredLanguages) && honorStart == that.honorStart
                && live == that.live && liveFromFirstSegment == that.liveFromFirstSegment
                && partialSegments == that.partialSegments && Objects.equals(liveStallTimeout, that.liveStallTimeout)
                && sleeper.equals(that.sleeper);
    }

    @Override
    public int hashCode() {
        return Objects.hash(variantSelector, preferredLanguages, honorStart, live, liveFromFirstSegment,
                partialSegments, liveStallTimeout, sleeper);
    }

    @Override
    public String toString() {
        return "HlsDemuxerOptions[variant=" + (variantSelector == null ? "all" : variantSelector)
                + ", languages=" + preferredLanguages + ", honorStart=" + honorStart + ", live=" + live
                + ", liveFromFirstSegment=" + liveFromFirstSegment + ", partialSegments=" + partialSegments
                + ", liveStallTimeout=" + (liveStallTimeout == null ? "automatic" : liveStallTimeout) + "]";
    }

    /**
     * Chooses the variant of a master playlist to read.
     */
    @FunctionalInterface
    public interface VariantSelector {
        /**
         * Chooses a variant.
         *
         * @param variants the variants of the master playlist, in playlist order, at least one
         * @return one of {@code variants}
         */
        HlsVariant select(List<HlsVariant> variants);

        /**
         * Returns the selector of the variant of the highest {@code BANDWIDTH}, the first of them on a tie.
         *
         * @return the selector
         */
        static VariantSelector highestBandwidth() {
            return variants -> variants.stream().max(Comparator.comparingLong(HlsVariant::bandwidth)
                    .thenComparing(variant -> -variants.indexOf(variant))).orElseThrow();
        }

        /**
         * Returns the selector of the variant of the lowest {@code BANDWIDTH}, the first of them on a tie.
         *
         * @return the selector
         */
        static VariantSelector lowestBandwidth() {
            return variants -> variants.stream().min(Comparator.comparingLong(HlsVariant::bandwidth)).orElseThrow();
        }

        /**
         * Returns the selector of the variant of the highest {@code BANDWIDTH} at most a limit, the first of them on
         * a tie, or of the lowest when every variant exceeds it.
         *
         * @param bitsPerSecond the limit, in bits per second
         * @return the selector
         * @throws IllegalArgumentException if the limit is negative
         */
        static VariantSelector bandwidthAtMost(long bitsPerSecond) {
            Checks.nonNegative("bandwidth limit", bitsPerSecond);
            return variants -> {
                var fitting = variants.stream().filter(variant -> variant.bandwidth() <= bitsPerSecond).toList();
                return fitting.isEmpty() ? lowestBandwidth().select(variants) : highestBandwidth().select(fitting);
            };
        }
    }

    /**
     * Waits between the reloads of a followed live playlist.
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
     * Assembles {@link HlsDemuxerOptions} setting by setting.
     *
     * <p>Setters reject {@code null}; {@link #build()} checks the values. Instances are not thread-safe.
     */
    public static final class Builder {
        private VariantSelector variantSelector;
        private List<String> preferredLanguages;
        private boolean honorStart;
        private boolean live;
        private boolean liveFromFirstSegment;
        private boolean partialSegments;
        private Duration liveStallTimeout;
        private Sleeper sleeper;

        private Builder(HlsDemuxerOptions options) {
            this.variantSelector = options.variantSelector;
            this.preferredLanguages = options.preferredLanguages;
            this.honorStart = options.honorStart;
            this.live = options.live;
            this.liveFromFirstSegment = options.liveFromFirstSegment;
            this.partialSegments = options.partialSegments;
            this.liveStallTimeout = options.liveStallTimeout;
            this.sleeper = options.sleeper;
        }

        /**
         * Reads the one variant a selector chooses; see {@link HlsDemuxerOptions#variantSelector()}.
         *
         * @param selector the selector that picks one variant of the multivariant playlist
         * @return this builder
         */
        public Builder variantSelector(VariantSelector selector) {
            this.variantSelector = Objects.requireNonNull(selector, "selector");
            return this;
        }

        /**
         * Reads every variant, the default; see {@link HlsDemuxerOptions#variantSelector()}.
         *
         * @return this builder
         */
        public Builder allVariants() {
            this.variantSelector = null;
            return this;
        }

        /**
         * Reads one rendition of each group, chosen by language; see {@link HlsDemuxerOptions#preferredLanguages()}.
         *
         * @param languages the RFC 5646 language tags, most preferred first; empty to read every rendition
         * @return this builder
         */
        public Builder preferredLanguages(List<String> languages) {
            this.preferredLanguages = List.copyOf(languages);
            return this;
        }

        /**
         * Sets whether the {@code EXT-X-START} is honored; see {@link HlsDemuxerOptions#honorsStart()}.
         *
         * @param honor the value
         * @return this builder
         */
        public Builder honorStart(boolean honor) {
            this.honorStart = honor;
            return this;
        }

        /**
         * Sets whether a live playlist is followed; see {@link HlsDemuxerOptions#followsLive()}.
         *
         * @param follow the value
         * @return this builder
         */
        public Builder followLive(boolean follow) {
            this.live = follow;
            return this;
        }

        /**
         * Sets whether a followed live playlist is read from its first segment; see
         * {@link HlsDemuxerOptions#liveFromFirstSegment()}.
         *
         * @param fromFirst the value
         * @return this builder
         */
        public Builder liveFromFirstSegment(boolean fromFirst) {
            this.liveFromFirstSegment = fromFirst;
            return this;
        }

        /**
         * Sets whether partial segments are read; see {@link HlsDemuxerOptions#readsPartialSegments()}.
         *
         * @param read the value
         * @return this builder
         */
        public Builder partialSegments(boolean read) {
            this.partialSegments = read;
            return this;
        }

        /**
         * Sets how long a followed live playlist may stay unchanged; see
         * {@link HlsDemuxerOptions#liveStallTimeout()}.
         *
         * @param timeout the time, positive
         * @return this builder
         */
        public Builder liveStallTimeout(Duration timeout) {
            this.liveStallTimeout = Objects.requireNonNull(timeout, "timeout");
            return this;
        }

        /**
         * Ends a followed live playlist after six unchanged target durations, the default; see
         * {@link HlsDemuxerOptions#liveStallTimeout()}.
         *
         * @return this builder
         */
        public Builder automaticLiveStallTimeout() {
            this.liveStallTimeout = null;
            return this;
        }

        /**
         * Sets how the demuxer waits between reloads; see {@link HlsDemuxerOptions#sleeper()}.
         *
         * @param sleeper the waits between reloads, which tests replace to run without delay
         * @return this builder
         */
        public Builder sleeper(Sleeper sleeper) {
            this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
            return this;
        }

        /**
         * Builds the options.
         *
         * @return the options
         * @throws IllegalArgumentException if a preferred language is blank or the stall timeout is not positive
         */
        public HlsDemuxerOptions build() {
            var languages = new ArrayList<String>();
            for (var language : preferredLanguages) {
                languages.add(Checks.notEmpty("preferred language", language.strip()).toLowerCase(Locale.ROOT));
            }
            return new HlsDemuxerOptions(variantSelector, List.copyOf(languages), honorStart, live,
                    liveFromFirstSegment, partialSegments,
                    liveStallTimeout == null ? null : Checks.positive("live stall timeout", liveStallTimeout),
                    sleeper);
        }
    }
}
