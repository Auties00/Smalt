package com.github.auties00.smalt.transcode;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.internal.check.Checks;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.TagMode;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Holds the settings of one transcode job: the output container, what happens to the video, audio
 * and subtitle streams, the time range kept, and how the caller follows progress. Instances are
 * immutable and thread-safe; create them with {@link #builder()} or a preset such as
 * {@link #defaults()}.
 *
 * <p>Timed metadata tracks of the input of the video, or else of the audio, are copied when the transcode keeps the
 * speed and cuts nothing out: ID3 (the data track handler {@code id3}) into MP4, QuickTime and fragmented MP4, and ID3,
 * SMPTE KLV ({@code klv}) and SCTE 35 ({@code scte35}) into MPEG-TS. Other data tracks are left out. The output
 * timeline starts at zero at the start of the kept range. Encoded streams are trimmed exactly (to the frame for video,
 * to the sample for audio, with the encoder's end padding marked so players stop at the last kept sample); copied
 * streams are trimmed as described by {@link StreamMode#COPY}. The output carries the input's tags, cover
 * art, chapters and track tags unless {@link #tagMode()} says otherwise.
 */
public final class TranscodeOptions {
    /**
     * The options of {@link #defaults()}.
     */
    private static final TranscodeOptions DEFAULTS = new Builder().build();

    /**
     * The slowest playback speed, {@link #speed()}.
     */
    public static final double MIN_SPEED = 0.1;

    /**
     * The fastest playback speed, {@link #speed()}.
     */
    public static final double MAX_SPEED = 10;

    private final OutputContainer container;
    private final VideoTranscodeOptions video;
    private final AudioTranscodeOptions audio;
    private final SubtitleTranscodeOptions subtitles;
    private final long startMicros;

    /**
     * The end of the kept range in microseconds, or {@code -1} for the end of the input.
     */
    private final long endMicros;

    /**
     * The longest output duration in microseconds, or {@code -1} for no limit.
     */
    private final long maxDurationMicros;

    private final boolean seeking;

    /**
     * The progress listener, or {@code null}.
     */
    private final TranscodeListener listener;

    private final MediaLimits limits;
    private final DataReferenceResolver dataReferences;
    private final TagMode tagMode;

    /**
     * The tags of {@link TagMode#REPLACE} and {@link TagMode#MERGE}, or {@code null}.
     */
    private final MediaTags tags;

    private final double speed;

    /**
     * The silence trimming, or {@code null}.
     */
    private final SilenceTrim silenceTrim;

    private TranscodeOptions(Builder builder, long startMicros, long endMicros, long maxDurationMicros) {
        this.container = builder.container;
        this.video = builder.video;
        this.audio = builder.audio;
        this.subtitles = builder.subtitles;
        this.startMicros = startMicros;
        this.endMicros = endMicros;
        this.maxDurationMicros = maxDurationMicros;
        this.seeking = builder.seeking;
        this.listener = builder.listener;
        this.limits = builder.limits;
        this.dataReferences = builder.dataReferences;
        this.tagMode = builder.tagMode;
        this.tags = builder.tags;
        // the timestamps are divided by the speed as a fraction of thousandths, exactly
        this.speed = Math.round(builder.speed * 1000) / 1000.0;
        this.silenceTrim = builder.silenceTrim;
    }

    /**
     * Returns the default options: an MP4 file with the first video and audio streams, each copied
     * when possible and encoded otherwise.
     *
     * @return the options
     */
    public static TranscodeOptions defaults() {
        return DEFAULTS;
    }

    /**
     * Returns options writing a container, with the first video and audio streams copied when
     * possible and encoded otherwise.
     *
     * @param container the file to write
     * @return the options
     */
    public static TranscodeOptions of(OutputContainer container) {
        return DEFAULTS.toBuilder().container(container).build();
    }

    /**
     * Returns options that copy the first video and audio streams into a container without
     * re-encoding, failing when the container cannot carry them.
     *
     * @param container the file to write
     * @return the options
     */
    public static TranscodeOptions remux(OutputContainer container) {
        return new Builder().container(container).video(VideoTranscodeOptions.copy()).audio(AudioTranscodeOptions.copy()).build();
    }

    /**
     * Returns a builder initialized with {@link #defaults()}.
     *
     * @return the builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns a builder initialized with these options.
     *
     * @return the builder
     */
    public Builder toBuilder() {
        return new Builder(this);
    }

    /**
     * {@return the file written; {@link OutputContainer#MP4} by default}
     */
    public OutputContainer container() {
        return container;
    }

    /**
     * {@return what happens to the video stream; {@link VideoTranscodeOptions#defaults()} by default}
     */
    public VideoTranscodeOptions video() {
        return video;
    }

    /**
     * {@return what happens to the audio streams; {@link AudioTranscodeOptions#defaults()} by default}
     */
    public AudioTranscodeOptions audio() {
        return audio;
    }

    /**
     * {@return what happens to the text subtitle streams; {@link SubtitleTranscodeOptions#defaults()} by
     * default}
     */
    public SubtitleTranscodeOptions subtitles() {
        return subtitles;
    }

    /**
     * {@return the start of the kept range, a presentation time in microseconds; zero or more; 0, the
     * start of the input, by default}
     *
     * <p>The times of the range count from time zero of the input, in every container: the zero its packets'
     * timestamps,
     * the readers' seeks and durations count from. An input whose media begins later plays nothing before, and that
     * part of the range stays empty in the output too; the zero of an MPEG transport stream, whose clock starts
     * anywhere, is its earliest presentation time. {@link com.github.auties00.smalt.container.Containers#startMicros}
     * tells when the media of a file begins, so this keeps the first three seconds of any file:
     * {@snippet :
     * options.range(Containers.startMicros(source), Containers.startMicros(source) + 3_000_000);
     * }
     * A range in which nothing of the input plays is refused with an {@link IllegalArgumentException} that names the
     * start and the end of the media, once the input was read up to it.
     */
    public long startMicros() {
        return startMicros;
    }

    /**
     * {@return the end of the kept range, a presentation time in microseconds after
     * {@link #startMicros()}, or empty for the end of the input; empty by default}
     */
    public OptionalLong endMicros() {
        return endMicros < 0 ? OptionalLong.empty() : OptionalLong.of(endMicros);
    }

    /**
     * {@return the longest output duration in microseconds, positive, or empty for no limit; empty by
     * default}
     *
     * <p>The kept range ends at the earlier of {@link #endMicros()} and {@link #startMicros()} plus
     * this duration.
     */
    public OptionalLong maxDurationMicros() {
        return maxDurationMicros < 0 ? OptionalLong.empty() : OptionalLong.of(maxDurationMicros);
    }

    /**
     * {@return whether the job seeks the input to the start of the kept range when the demuxer supports
     * it, instead of reading and discarding the media before it; {@code true} by default}
     *
     * <p>The output is the same either way. When subtitle streams are kept, the packets before the
     * start are still read (not decoded) to find the cues shown at the start, which costs reading
     * time linear in the start position; a source that reads its input once
     * ({@link com.github.auties00.smalt.io.MediaSource#of(java.io.InputStream, long)}) cannot be read
     * a second time, so such a job does not seek and decodes the media before the start.
     */
    public boolean seeking() {
        return seeking;
    }

    /**
     * {@return the listener told about progress, or empty for none; empty by default}
     */
    public Optional<TranscodeListener> listener() {
        return Optional.ofNullable(listener);
    }

    /**
     * {@return the resource bounds the demuxer and the decoders enforce; {@link MediaLimits#defaults()}
     * by default}
     */
    public MediaLimits limits() {
        return limits;
    }

    /**
     * {@return the resolver of the other files the input names, such as the linked segments a Matroska file plays and
     * the data references of an MP4 file; {@link DataReferenceResolver#none()} by default}
     *
     * <p>The demuxer of the input asks it for those files, as
     * {@link com.github.auties00.smalt.container.DemuxerOptions#dataReferences()} describes. A transcode of a file
     * on disk resolves the files of the input's directory when this resolves nothing.
     */
    public DataReferenceResolver dataReferences() {
        return dataReferences;
    }

    /**
     * {@return which tags, attached pictures, chapters and track tags the output carries; {@link TagMode#COPY}, the
     * input's, by default}
     *
     * <p>The tags are on the input's terms and mapped to the output as {@link TagMode} describes: the track tags of
     * an input track go to the output track written from it, and the chapters are cut to the kept range and moved
     * by {@link #startMicros()} to the output's timeline. An output container that stores no tags
     * ({@link OutputContainer#supportsTags()}) gets none.
     */
    public TagMode tagMode() {
        return tagMode;
    }

    /**
     * {@return the tags {@link TagMode#REPLACE} writes or {@link TagMode#MERGE} merges into the input's, on the
     * input's terms, or empty for the other modes; empty by default}
     */
    public Optional<MediaTags> tags() {
        return Optional.ofNullable(tags);
    }

    /**
     * {@return the playback speed of the output, from {@value #MIN_SPEED} to {@value #MAX_SPEED}, rounded to the
     * nearest thousandth; 1 by default}
     *
     * <p>A speed {@code s} plays the kept range {@code s} times as fast: video timestamps are divided by {@code s}
     * (the frames are kept, so the frame rate is multiplied by {@code s} unless
     * {@link VideoTranscodeOptions#frameRate()} sets one), audio is time-scaled so that it keeps its pitch unless
     * {@link AudioTranscodeOptions#preservePitch()} is off, and subtitle cues are moved and shortened. The kept
     * range is on the input's timeline; the output lasts the range divided by {@code s}. A speed other than 1
     * encodes the audio and video streams.
     */
    public double speed() {
        return speed;
    }

    /**
     * {@return the trimming of the silence at the ends of the audio and of the pauses inside it, or empty to keep
     * every silence; empty by default}
     */
    public Optional<SilenceTrim> silenceTrim() {
        return Optional.ofNullable(silenceTrim);
    }

    /**
     * Returns the end of the kept range after the duration limit.
     *
     * @return the presentation time in microseconds, or {@code -1} for the end of the input
     */
    long effectiveEndMicros() {
        var end = endMicros;
        if (maxDurationMicros >= 0) {
            var limit = startMicros + maxDurationMicros;
            end = end < 0 ? limit : Math.min(end, limit);
        }
        return end;
    }

    /**
     * Returns the state compared by {@link #equals(Object)}.
     *
     * @return the field values
     */
    private Object[] state() {
        return new Object[]{container, video, audio, subtitles, startMicros, endMicros, maxDurationMicros, seeking, listener,
                limits, dataReferences, tagMode, tags, speed, silenceTrim};
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof TranscodeOptions that && Arrays.equals(state(), that.state());
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(state());
    }

    @Override
    public String toString() {
        return "TranscodeOptions[container=" + container + ", video=" + video + ", audio=" + audio + ", subtitles="
                + subtitles + ", startMicros="
                + startMicros + ", endMicros=" + endMicros() + ", maxDurationMicros=" + maxDurationMicros()
                + ", seeking=" + seeking + ", listener=" + listener + ", limits=" + limits + ", dataReferences="
                + dataReferences + ", tagMode=" + tagMode
                + (tags == null ? "" : ", tags=" + tags) + ", speed=" + speed
                + (silenceTrim == null ? "" : ", silenceTrim=" + silenceTrim) + "]";
    }

    /**
     * Assembles {@link TranscodeOptions} setting by setting.
     *
     * <p>Setters reject {@code null} unless documented otherwise and store numbers unchecked;
     * {@link #build()} checks the time range and the duration limit. Instances are not thread-safe.
     */
    public static final class Builder {
        private OutputContainer container = OutputContainer.MP4;
        private VideoTranscodeOptions video = VideoTranscodeOptions.defaults();
        private AudioTranscodeOptions audio = AudioTranscodeOptions.defaults();
        private SubtitleTranscodeOptions subtitles = SubtitleTranscodeOptions.defaults();
        private long startMicros;
        private long endMicros;

        /**
         * Whether {@link #endMicros} ends the kept range; {@code false} for the end of the input.
         */
        private boolean bounded;

        private long maxDurationMicros;

        /**
         * Whether {@link #maxDurationMicros} limits the output.
         */
        private boolean durationLimited;

        private boolean seeking = true;
        private TranscodeListener listener;
        private MediaLimits limits = MediaLimits.DEFAULT;
        private DataReferenceResolver dataReferences = DataReferenceResolver.none();
        private TagMode tagMode = TagMode.COPY;
        private MediaTags tags;
        private double speed = 1;
        private SilenceTrim silenceTrim;

        private Builder() {
        }

        private Builder(TranscodeOptions options) {
            this.container = options.container;
            this.video = options.video;
            this.audio = options.audio;
            this.subtitles = options.subtitles;
            this.startMicros = options.startMicros;
            this.endMicros = options.endMicros;
            this.bounded = options.endMicros >= 0;
            this.maxDurationMicros = options.maxDurationMicros;
            this.durationLimited = options.maxDurationMicros >= 0;
            this.seeking = options.seeking;
            this.listener = options.listener;
            this.limits = options.limits;
            this.dataReferences = options.dataReferences;
            this.tagMode = options.tagMode;
            this.tags = options.tags;
            this.speed = options.speed;
            this.silenceTrim = options.silenceTrim;
        }

        /**
         * Sets the file written; see {@link TranscodeOptions#container()}.
         *
         * @param container the value
         * @return this builder
         */
        public Builder container(OutputContainer container) {
            this.container = Objects.requireNonNull(container, "container");
            return this;
        }

        /**
         * Sets the video options; see {@link TranscodeOptions#video()}.
         *
         * @param video the value
         * @return this builder
         */
        public Builder video(VideoTranscodeOptions video) {
            this.video = Objects.requireNonNull(video, "video");
            return this;
        }

        /**
         * Leaves video out of the output, setting the video mode to {@link StreamMode#DROP}; see
         * {@link TranscodeOptions#video()}.
         *
         * @return this builder
         */
        public Builder noVideo() {
            this.video = video.toBuilder().mode(StreamMode.DROP).build();
            return this;
        }

        /**
         * Sets the audio options; see {@link TranscodeOptions#audio()}.
         *
         * @param audio the value
         * @return this builder
         */
        public Builder audio(AudioTranscodeOptions audio) {
            this.audio = Objects.requireNonNull(audio, "audio");
            return this;
        }

        /**
         * Leaves audio out of the output, setting the audio mode to {@link StreamMode#DROP}; see
         * {@link TranscodeOptions#audio()}.
         *
         * @return this builder
         */
        public Builder noAudio() {
            this.audio = audio.toBuilder().mode(StreamMode.DROP).build();
            return this;
        }

        /**
         * Sets the subtitle options; see {@link TranscodeOptions#subtitles()}.
         *
         * @param subtitles the value
         * @return this builder
         */
        public Builder subtitles(SubtitleTranscodeOptions subtitles) {
            this.subtitles = Objects.requireNonNull(subtitles, "subtitles");
            return this;
        }

        /**
         * Leaves subtitles out of the output, setting the subtitle mode to {@link StreamMode#DROP}; see
         * {@link TranscodeOptions#subtitles()}.
         *
         * @return this builder
         */
        public Builder noSubtitles() {
            this.subtitles = subtitles.toBuilder().mode(StreamMode.DROP).build();
            return this;
        }

        /**
         * Sets the kept time range; see {@link TranscodeOptions#startMicros()} and
         * {@link TranscodeOptions#endMicros()}.
         *
         * @param startMicros the start in microseconds, zero or more
         * @param endMicros the end in microseconds, after the start
         * @return this builder
         */
        public Builder range(long startMicros, long endMicros) {
            this.startMicros = startMicros;
            this.endMicros = endMicros;
            this.bounded = true;
            return this;
        }

        /**
         * Sets the start of the kept range and keeps the rest of the input; see
         * {@link TranscodeOptions#startMicros()}.
         *
         * @param startMicros the value
         * @return this builder
         */
        public Builder start(long startMicros) {
            this.startMicros = startMicros;
            this.bounded = false;
            return this;
        }

        /**
         * Limits the output duration; see {@link TranscodeOptions#maxDurationMicros()}.
         *
         * @param maxDurationMicros the value
         * @return this builder
         */
        public Builder maxDuration(long maxDurationMicros) {
            this.maxDurationMicros = maxDurationMicros;
            this.durationLimited = true;
            return this;
        }

        /**
         * Removes the limit on the output duration; see {@link TranscodeOptions#maxDurationMicros()}.
         *
         * @return this builder
         */
        public Builder noMaxDuration() {
            this.durationLimited = false;
            return this;
        }

        /**
         * Sets whether the demuxer seeks to the start when it can; see {@link TranscodeOptions#seeking()}.
         *
         * @param seeking the value
         * @return this builder
         */
        public Builder seeking(boolean seeking) {
            this.seeking = seeking;
            return this;
        }

        /**
         * Sets the progress listener; see {@link TranscodeOptions#listener()}.
         *
         * @param listener the value, or {@code null} for none
         * @return this builder
         */
        public Builder listener(TranscodeListener listener) {
            this.listener = listener;
            return this;
        }

        /**
         * Sets the resource bounds; see {@link TranscodeOptions#limits()}.
         *
         * @param limits the value
         * @return this builder
         */
        public Builder limits(MediaLimits limits) {
            this.limits = Objects.requireNonNull(limits, "limits");
            return this;
        }

        /**
         * Sets the resolver of the other files the input names; see {@link TranscodeOptions#dataReferences()}.
         *
         * @param dataReferences the value
         * @return this builder
         */
        public Builder dataReferences(DataReferenceResolver dataReferences) {
            this.dataReferences = Objects.requireNonNull(dataReferences, "dataReferences");
            return this;
        }

        /**
         * Resolves no other file, the default; see {@link TranscodeOptions#dataReferences()}.
         *
         * @return this builder
         */
        public Builder noDataReferences() {
            this.dataReferences = DataReferenceResolver.none();
            return this;
        }

        /**
         * Writes the input's tags, pictures, chapters and track tags, setting the tag mode to {@link TagMode#COPY};
         * see {@link TranscodeOptions#tagMode()}.
         *
         * @return this builder
         */
        public Builder copyTags() {
            this.tagMode = TagMode.COPY;
            this.tags = null;
            return this;
        }

        /**
         * Writes no tag, picture, chapter or track tag, setting the tag mode to {@link TagMode#DROP}; see
         * {@link TranscodeOptions#tagMode()}.
         *
         * @return this builder
         */
        public Builder noTags() {
            this.tagMode = TagMode.DROP;
            this.tags = null;
            return this;
        }

        /**
         * Writes the given tags instead of the input's, setting the tag mode to {@link TagMode#REPLACE}; see
         * {@link TranscodeOptions#tags()}.
         *
         * @param tags the value, on the input's terms
         * @return this builder
         */
        public Builder tags(MediaTags tags) {
            this.tags = Objects.requireNonNull(tags, "tags");
            this.tagMode = TagMode.REPLACE;
            return this;
        }

        /**
         * Writes the input's tags updated with the given ones, setting the tag mode to {@link TagMode#MERGE}; see
         * {@link TranscodeOptions#tags()}.
         *
         * @param tags the value, on the input's terms
         * @return this builder
         */
        public Builder mergeTags(MediaTags tags) {
            this.tags = Objects.requireNonNull(tags, "tags");
            this.tagMode = TagMode.MERGE;
            return this;
        }

        /**
         * Sets the playback speed; see {@link TranscodeOptions#speed()}.
         *
         * @param speed the value
         * @return this builder
         */
        public Builder speed(double speed) {
            this.speed = speed;
            return this;
        }

        /**
         * Trims silence; see {@link TranscodeOptions#silenceTrim()}.
         *
         * @param silenceTrim the value
         * @return this builder
         */
        public Builder silenceTrim(SilenceTrim silenceTrim) {
            this.silenceTrim = Objects.requireNonNull(silenceTrim, "silenceTrim");
            return this;
        }

        /**
         * Keeps every silence; see {@link TranscodeOptions#silenceTrim()}.
         *
         * @return this builder
         */
        public Builder noSilenceTrim() {
            this.silenceTrim = null;
            return this;
        }

        /**
         * Builds the options.
         *
         * @return the options
         * @throws IllegalArgumentException if the start of the range is negative, the end of the range
         * is not after its start, the duration limit is not positive, or the speed is out of range
         */
        public TranscodeOptions build() {
            Checks.nonNegative("range start", startMicros);
            if (!(speed >= MIN_SPEED && speed <= MAX_SPEED)) {
                throw new IllegalArgumentException("speed " + speed + " is outside " + MIN_SPEED + " to " + MAX_SPEED);
            }
            if (bounded && endMicros <= startMicros) {
                throw new IllegalArgumentException("range end " + endMicros + " is not after the start " + startMicros);
            }
            var duration = durationLimited ? Checks.positive("duration limit", maxDurationMicros) : -1;
            return new TranscodeOptions(this, startMicros, bounded ? endMicros : -1, duration);
        }
    }
}
