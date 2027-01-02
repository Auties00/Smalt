package com.github.auties00.smalt.container;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.container.adts.AdtsDemuxer;
import com.github.auties00.smalt.container.adts.AdtsMuxer;
import com.github.auties00.smalt.container.aiff.AiffDemuxer;
import com.github.auties00.smalt.container.aiff.AiffMuxer;
import com.github.auties00.smalt.container.amr.AmrDemuxer;
import com.github.auties00.smalt.container.caf.CafDemuxer;
import com.github.auties00.smalt.container.caf.CafMuxer;
import com.github.auties00.smalt.container.dash.DashDemuxer;
import com.github.auties00.smalt.container.flac.FlacDemuxer;
import com.github.auties00.smalt.container.hls.HlsDemuxer;
import com.github.auties00.smalt.container.internal.PresentationStart;
import com.github.auties00.smalt.container.internal.MuxerCheckpoints;
import com.github.auties00.smalt.container.matroska.MatroskaDemuxer;
import com.github.auties00.smalt.container.matroska.MatroskaDocType;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.container.matroska.MatroskaMuxerOptions;
import com.github.auties00.smalt.container.mp4.FragmentedMp4Muxer;
import com.github.auties00.smalt.container.mp4.Mp4Demuxer;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.container.mp4.Mp4MuxerOptions;
import com.github.auties00.smalt.container.mpeg.MpegAudioDemuxer;
import com.github.auties00.smalt.container.ogg.OggDemuxer;
import com.github.auties00.smalt.container.ogg.OggMuxer;
import com.github.auties00.smalt.container.raw.RawMuxer;
import com.github.auties00.smalt.container.subtitle.AssDemuxer;
import com.github.auties00.smalt.container.subtitle.AssMuxer;
import com.github.auties00.smalt.container.subtitle.AssScriptType;
import com.github.auties00.smalt.container.subtitle.SubRipDemuxer;
import com.github.auties00.smalt.container.subtitle.SubRipMuxer;
import com.github.auties00.smalt.container.subtitle.TtmlDemuxer;
import com.github.auties00.smalt.container.subtitle.TtmlMuxer;
import com.github.auties00.smalt.container.subtitle.WebVttDemuxer;
import com.github.auties00.smalt.container.subtitle.WebVttMuxer;
import com.github.auties00.smalt.container.ts.TsDemuxer;
import com.github.auties00.smalt.container.ts.TsMuxer;
import com.github.auties00.smalt.container.wav.WavDemuxer;
import com.github.auties00.smalt.container.wav.WavMuxer;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.internal.header.MpegAudioHeader;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.provider.Artifacts;
import com.github.auties00.smalt.internal.provider.Providers;
import com.github.auties00.smalt.internal.subtitle.AssFile;
import com.github.auties00.smalt.internal.subtitle.SubRipText;
import com.github.auties00.smalt.internal.subtitle.TextFiles;
import com.github.auties00.smalt.internal.subtitle.TtmlDocument;
import com.github.auties00.smalt.internal.subtitle.WebVttText;
import com.github.auties00.smalt.internal.tags.Id3v2Tag;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.spi.ContainerProvider;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.transcode.OutputContainer;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Recognizes the container of a media file from its content and opens the matching demuxer, and
 * creates the muxer that writes a container.
 *
 * <p>Recognition never trusts a file name or a declared mimetype: it inspects the leading bytes,
 * skipping an ID3v2 tag first because MP3, AAC, AMR and FLAC files often start with one. Formats with a magic number
 * (MP4 family, Matroska, Ogg, RIFF WAVE and RF64, AIFF, CAF, FLAC, AMR) are recognized exactly, MPEG transport
 * streams by the sync bytes of their first packets, and raw MP3 and ADTS streams, which have only a frame sync word,
 * by requiring two consecutive consistent frame headers. Text files are recognized last, in this order: an HLS
 * playlist by its {@code #EXTM3U} first line, a DASH manifest by its {@code MPD} root element, a WebVTT file by its
 * {@code WEBVTT} signature, a TTML document by its {@code tt} root element, an SSA or ASS script by its
 * {@code [Script Info]} section, and a SubRip file by a timing line among its first lines.
 *
 * <p>{@link #openMuxer(ContainerFormat, MediaSink)} creates muxers with each format's default options: a
 * fast-start {@link Mp4Muxer}, a Matroska (not WebM) {@link MatroskaMuxer}, an {@link OggMuxer}, and the
 * {@link WavMuxer}, {@link AiffMuxer}, {@link CafMuxer}, {@link AdtsMuxer}, {@link TsMuxer} and the subtitle muxers;
 * MP3, FLAC and AMR files are the streams a {@link RawMuxer} writes.
 * {@link #openMuxer(OutputContainer, MediaSink)} also writes WebM, M4A, QuickTime and fragmented MP4
 * ({@link FragmentedMp4Muxer}). A caller that needs other options (RF64 policies, fragment durations)
 * constructs the muxer directly.
 *
 * <p>Other artifacts and applications add containers through {@link ContainerProvider}s: the formats core names
 * but does not implement, and containers {@link ContainerFormat} does not name, which are
 * {@link ContainerFormat#OTHER} and identified by their short name ({@link #detectName(MediaSource)},
 * {@link #openMuxer(String, MediaSink)}). Core's own containers take precedence. Recognition asks the providers
 * after the formats with a magic number and before the ones recognized by heuristics, as
 * {@link ContainerProvider} describes. A container that is recognized but that neither core nor a provider on the
 * module or class path reads or writes raises {@link MediaException.Unsupported} naming it and, when a Smalt
 * artifact implements it, the artifact to add. A method that consults the providers throws
 * {@link java.util.ServiceConfigurationError} when one is misconfigured.
 */
public final class Containers {
    /**
     * The number of leading bytes inspected when no ID3v2 tag is present.
     */
    private static final int HEADER_LENGTH = 4096;


    /**
     * The largest ID3v2 tag skipped during recognition, in bytes.
     */
    private static final int MAX_ID3_SKIP = 64 * 1024 * 1024;


    /**
     * The four-character box types that may start an ISO base media file.
     */
    private static final String[] MP4_LEADING_BOXES = {"ftyp", "moov", "mdat", "free", "skip", "wide", "pnot", "uuid",
            "styp", "sidx", "moof", "junk"};
    private Containers() {
        throw new AssertionError();
    }

    /**
     * Recognizes the container format of a media file, by content only.
     *
     * <p>Recognition reads at most the leading bytes of the input (past an ID3v2 tag, when one
     * starts it); the format is never taken from a file name or a declared media type.
     *
     * @param source the input
     * @return the recognized format, or empty when the content matches no known container
     * @throws IOException if reading the source fails
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static Optional<ContainerFormat> detect(MediaSource source) throws IOException, InterruptedException {
        return Optional.ofNullable(recognize(Input.of(source))).map(Detection::format);
    }

    /**
     * Recognizes the container format of a media file in memory, by content only, as {@link #detect(MediaSource)}
     * does.
     *
     * @param data the file
     * @return the recognized format, or empty when the content matches no known container
     */
    public static Optional<ContainerFormat> detect(byte[] data) {
        return Optional.ofNullable(recognize(Input.of(MediaSource.of(data)))).map(Detection::format);
    }

    /**
     * Recognizes the container of a media file, by content only, and returns its short name.
     *
     * <p>The name is {@link ContainerFormat#shortName()} of the format {@link #detect(MediaSource)} recognizes,
     * or, for a container a {@link ContainerProvider} adds that {@link ContainerFormat} does not name, the
     * provider's {@linkplain ContainerProvider#name() name}.
     *
     * @param source the input
     * @return the name, for example {@code "mp4"}, or empty when the content matches no known container
     * @throws IOException if reading the source fails
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static Optional<String> detectName(MediaSource source) throws IOException, InterruptedException {
        return Optional.ofNullable(recognize(Input.of(source))).map(Detection::name);
    }

    /**
     * Recognizes the container of a media file in memory, by content only, and returns its short name, as
     * {@link #detectName(MediaSource)} does.
     *
     * @param data the file
     * @return the name, for example {@code "mp4"}, or empty when the content matches no known container
     */
    public static Optional<String> detectName(byte[] data) {
        return Optional.ofNullable(recognize(Input.of(MediaSource.of(data)))).map(Detection::name);
    }

    /**
     * Recognizes the container of a media file.
     *
     * @param <X> the exception of a failed read of the input
     * @param <Y> the exception of an interrupted read of the input
     * @param source the input
     * @return the recognized container, or {@code null}
     * @throws X if reading the input fails
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private static <X extends Exception, Y extends Exception> Detection recognize(Input<X, Y, ?> source)
            throws X, Y {
        var header = read(source, 0, HEADER_LENGTH);
        var magic = detectMagic(header);
        if (magic != null) {
            return new Detection(magic, null);
        }
        var providers = Providers.containers();
        var provided = detectProvided(providers, source, 0, header);
        if (provided != null) {
            return provided;
        }
        var leading = header;
        var offset = 0L;
        var tagSize = Id3v2Tag.size(header, 0);
        if (tagSize >= 0) {
            if (tagSize > MAX_ID3_SKIP) {
                return null;
            }
            offset = tagSize;
            header = read(source, offset, HEADER_LENGTH);
            if (header.length >= 4 && header[0] == 'f' && header[1] == 'L' && header[2] == 'a' && header[3] == 'C') {
                return new Detection(ContainerFormat.FLAC, null);
            }
            if (matches(header, 0, "#!AMR")) {
                return new Detection(ContainerFormat.AMR, null);
            }
            provided = detectProvided(providers, source, offset, header);
            if (provided != null) {
                return provided;
            }
        }
        var frames = detectFrameStream(header);
        if (frames != null) {
            return new Detection(frames, null);
        }
        var text = detectText(leading);
        return text != null ? new Detection(text, null) : null;
    }

    /**
     * Asks the container providers whether they recognize the bytes at an offset.
     *
     * @param <X> the exception of a failed read of the input
     * @param <Y> the exception of an interrupted read of the input
     * @param providers the container providers, in the order the service loader found them
     * @param source the input
     * @param offset the offset of {@code header}: zero, or the size of a leading ID3v2 tag
     * @param header the {@value #HEADER_LENGTH} bytes at {@code offset}, or fewer at the end of the input
     * @return the container of the first provider that recognizes the bytes, or {@code null}
     * @throws X if reading the input fails
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private static <X extends Exception, Y extends Exception> Detection detectProvided(
            List<ContainerProvider> providers, Input<X, Y, ?> source, long offset, byte[] header) throws X, Y {
        if (providers.isEmpty()) {
            return null;
        }
        var longest = 0;
        for (var provider : providers) {
            longest = Math.max(longest, probeLength(provider));
        }
        var probe = longest <= header.length || header.length < HEADER_LENGTH ? header : read(source, offset, longest);
        for (var provider : providers) {
            var view = Arrays.copyOf(probe, Math.min(probe.length, probeLength(provider)));
            boolean matched;
            try {
                matched = provider.matches(view, offset);
            } catch (RuntimeException exception) {
                // A provider that breaks the contract by throwing must not make detection fail for every input: its
                // failure is not reported as a property of the input, it only makes the provider not match
                matched = false;
            }
            if (matched) {
                return new Detection(provider.format(), provider);
            }
        }
        return null;
    }

    /**
     * Returns how many leading bytes a provider recognizes its format from.
     *
     * @param provider the container provider asked
     * @return its {@link ContainerProvider#probeLength()}, from 0 to {@link ContainerProvider#MAX_PROBE_LENGTH}
     */
    private static int probeLength(ContainerProvider provider) {
        return Math.clamp(provider.probeLength(), 0, ContainerProvider.MAX_PROBE_LENGTH);
    }

    /**
     * A recognized container.
     *
     * @param format the recognized format, {@link ContainerFormat#OTHER} for a container the enum does not name
     * @param provider the provider that recognized it, or {@code null} when core did
     */
    private record Detection(ContainerFormat format, ContainerProvider provider) {
        /**
         * {@return the short name of the container}
         */
        String name() {
            return provider != null ? provider.name() : format.shortName();
        }
    }

    /**
     * Creates the demuxer for a media file, recognized by {@link #detect(MediaSource)}, with
     * {@link DemuxerOptions#defaults()}.
     *
     * @param source the input, read by the returned demuxer and not closed by it
     * @return the demuxer, which the caller closes
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the container is corrupt
     * @throws MediaException.Unsupported if the content is not a recognized container
     * @throws MediaException.LimitExceeded if a size, count or nesting the container declares exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static Demuxer openDemuxer(MediaSource source) throws IOException, MediaException, InterruptedException {
        return openDemuxer(source, DemuxerOptions.defaults());
    }

    /**
     * Creates the demuxer for a media file, recognized by {@link #detect(MediaSource)}, that
     * enforces the limits of {@code options}.
     *
     * @param source the input, read by the returned demuxer and not closed by it
     * @param options the demuxing options
     * @return the demuxer, which the caller closes
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the container is corrupt
     * @throws MediaException.Unsupported if the content is not a recognized container
     * @throws MediaException.LimitExceeded if a size, count or nesting the container declares exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static Demuxer openDemuxer(MediaSource source, DemuxerOptions options) throws IOException, MediaException,
            InterruptedException {
        Objects.requireNonNull(options, "options");
        ParallelBands.checkStop();
        return open(source, options);
    }

    /**
     * Creates the demuxer of the container format {@link #detect(MediaSource)} recognizes.
     *
     * @param source the input
     * @param options the demuxing options
     * @return the demuxer
     * @throws IOException if reading the source fails
     * @throws MediaException.Unsupported if the content is not a recognized container
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    private static Demuxer open(MediaSource source, DemuxerOptions options) throws IOException, MediaException,
            InterruptedException {
        var input = Input.of(source);
        var detection = recognize(input);
        if (detection == null) {
            if (isTak(input)) {
                throw new MediaException.Unsupported.Feature("tak",
                        "TAK files are not supported: the format has no public"
                        + " specification");
            }
            throw new MediaException.Unsupported.Feature("unknown container",
                    "the input is not a recognized media container");
        }
        var format = detection.format();
        var demuxer = openBuiltIn(format, source, options);
        if (demuxer != null) {
            return demuxer;
        }
        var provider = detection.provider() != null && detection.provider().demuxes() ? detection.provider()
                : provider(format, detection.name(), ContainerProvider::demuxes);
        if (provider == null) {
            var name = detection.name();
            throw Artifacts.missingProvider(format, name, "demuxable", missingArtifact(format, name));
        }
        return Objects.requireNonNull(provider.openDemuxer(source, options), "the demuxer a provider opens");
    }

    /**
     * Returns whether an input is a TAK file: the magic {@code "tBaK"} at its start or after a leading ID3v2 tag.
     *
     * @param <X> the exception of a failed read of the input
     * @param <Y> the exception of an interrupted read of the input
     * @param source the input
     * @return {@code true} for a TAK file
     * @throws X if reading the input fails
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private static <X extends Exception, Y extends Exception> boolean isTak(Input<X, Y, ?> source) throws X, Y {
        var header = read(source, 0, HEADER_LENGTH);
        var tagSize = Id3v2Tag.size(header, 0);
        if (tagSize > 0 && tagSize <= MAX_ID3_SKIP) {
            header = read(source, tagSize, 4);
        }
        return matches(header, 0, "tBaK");
    }

    /**
     * Creates the demuxer core implements for a container format.
     *
     * @param format the format of the input
     * @param source the input
     * @param options the demuxing options
     * @return the demuxer, or {@code null} when core reads no file of {@code format}
     */
    private static Demuxer openBuiltIn(ContainerFormat format, MediaSource source, DemuxerOptions options)
            throws IOException, MediaException, InterruptedException {
        return switch (format) {
            case MP4 -> new Mp4Demuxer(source, options);
            case MATROSKA -> new MatroskaDemuxer(source, options);
            case OGG -> new OggDemuxer(source, options);
            case MPEG_AUDIO -> new MpegAudioDemuxer(source, options);
            case ADTS -> new AdtsDemuxer(source, options);
            case WAV -> new WavDemuxer(source, options);
            case FLAC -> new FlacDemuxer(source, options);
            case AMR -> new AmrDemuxer(source, options);
            case AIFF -> new AiffDemuxer(source, options);
            case CAF -> new CafDemuxer(source, options);
            case MPEG_TS -> new TsDemuxer(source, options);
            case SUBRIP -> new SubRipDemuxer(source, options);
            case WEBVTT -> new WebVttDemuxer(source, options);
            case ASS -> new AssDemuxer(source, options);
            case TTML -> new TtmlDemuxer(source, options);
            case HLS -> new HlsDemuxer(source, options);
            case DASH -> new DashDemuxer(source, options);
            default -> null;
        };
    }

    /**
     * Finds the provider of a container that offers an operation.
     *
     * @param format the format of the container, {@link ContainerFormat#OTHER} for one the enum does not name
     * @param name the short name of the container
     * @param offers whether a provider offers the operation
     * @return the first provider of the container that offers it, or {@code null}
     */
    private static ContainerProvider provider(ContainerFormat format, String name,
                                              Predicate<ContainerProvider> offers) {
        for (var provider : Providers.containers()) {
            if (provider.format() == format && provider.name().equals(name) && offers.test(provider)) {
                return provider;
            }
        }
        return null;
    }

    /**
     * Returns when the media of a file begins to play: the earliest presentation time of its video and audio, counted
     * from time zero of the file as the timestamps of its packets, seeks and the ranges of a transcode are. It is zero
     * in most files, and later in one whose media starts late, such as a segment of a stream.
     *
     * <p>Reads the index of an MP4 file, and the first packets of a file of any other container.
     *
     * @param source the file, read from offset zero; not closed
     * @return the time in microseconds, or {@code 0} when the file holds no media with timestamps
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported if the container is not recognized
     * @throws MediaException.LimitExceeded if the input exceeds the default limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static long startMicros(MediaSource source) throws IOException, MediaException, InterruptedException {
        try (var demuxer = openDemuxer(source)) {
            return Math.max(0, PresentationStart.micros(demuxer));
        }
    }

    /**
     * Returns whether the muxer of a container format accepts tracks of a codec.
     *
     * @param format the container format
     * @param codec the codec of the track
     * @return {@code true} when the muxer {@link #openMuxer(ContainerFormat, MediaSink)} returns for {@code format} can
     * carry {@code codec}
     */
    public static boolean isMuxable(ContainerFormat format, Codec codec) {
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(codec, "codec");
        return switch (format) {
            case MP4 -> Mp4Muxer.supports(Mp4MuxerOptions.Brand.MP4, codec);
            case MATROSKA -> MatroskaMuxer.supports(MatroskaDocType.MATROSKA, codec);
            case OGG -> OggMuxer.supports(codec);
            case WAV -> WavMuxer.supports(codec);
            case AIFF -> AiffMuxer.supports(codec);
            case CAF -> CafMuxer.supports(codec);
            case ADTS -> AdtsMuxer.supports(codec);
            case MPEG_TS -> TsMuxer.supports(codec);
            case MPEG_AUDIO, FLAC, AMR -> RawMuxer.supports(format, codec);
            case SUBRIP -> SubRipMuxer.supports(codec);
            case WEBVTT -> WebVttMuxer.supports(codec);
            case ASS -> AssMuxer.supports(codec);
            case TTML -> TtmlMuxer.supports(codec);
            case HLS, DASH, OTHER -> false;
            default -> {
                var provider = provider(format, format.shortName(), ContainerProvider::muxes);
                yield provider != null && provider.carries(codec);
            }
        };
    }

    /**
     * Returns whether the muxer of a container, named by its short name, accepts tracks of a codec.
     *
     * @param name the short name of the container: a {@link ContainerFormat#shortName()} or the
     * {@linkplain ContainerProvider#name() name} of a container a provider adds
     * @param codec the codec of the track
     * @return {@code true} when the muxer {@link #openMuxer(String, MediaSink)} returns for {@code name} can carry
     * {@code codec}; {@code false} for a name no container has
     */
    public static boolean isMuxable(String name, Codec codec) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(codec, "codec");
        var format = ContainerFormat.ofShortName(name).orElse(null);
        if (format != null) {
            return isMuxable(format, codec);
        }
        var provider = provider(ContainerFormat.OTHER, name, ContainerProvider::muxes);
        return provider != null && provider.carries(codec);
    }

    /**
     * Returns whether a file of an output container profile can carry a stream of a codec.
     *
     * <p>The answer is {@link OutputContainer#supports(Codec)}: the codecs of the muxer of the
     * profile, narrowed by the profile (for example {@link OutputContainer#M4A} carries audio only
     * and {@link OutputContainer#WEBM} the WebM codecs only).
     *
     * @param container the output container profile
     * @param codec the codec of the track
     * @return {@code true} when the muxer {@link #openMuxer(OutputContainer, MediaSink)} returns for {@code container}
     * accepts tracks of {@code codec}
     */
    public static boolean isMuxable(OutputContainer container, Codec codec) {
        return container.supports(codec);
    }

    /**
     * Creates the muxer that writes a container format with the default options of that format.
     *
     * <p>The muxers are the ones the class description lists; MP3, FLAC and AMR files are streams whose muxer
     * accepts only the codecs of the format.
     *
     * @param format the container format
     * @param output the sink, written from its position and not closed by the muxer
     * @return the muxer, which the caller finishes and closes
     * @throws IllegalArgumentException if {@code format} is {@link ContainerFormat#HLS} or
     * {@link ContainerFormat#DASH}, presentations of many files that
     * {@link com.github.auties00.smalt.container.packaging.Packager} writes, or {@link ContainerFormat#OTHER}, which
     * names no single container
     * @throws IOException if the sink position cannot be read
     * @throws MediaException.Unsupported if no provider on the module or class path writes the format
     */
    public static Muxer openMuxer(ContainerFormat format, MediaSink output) throws IOException,
            MediaException.Unsupported {
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(output, "output");
        return switch (format) {
            case MP4 -> new Mp4Muxer(output);
            case MATROSKA -> new MatroskaMuxer(output);
            case OGG -> new OggMuxer(output);
            case WAV -> new WavMuxer(output);
            case AIFF -> new AiffMuxer(output);
            case CAF -> new CafMuxer(output);
            case ADTS -> new AdtsMuxer(output);
            case MPEG_AUDIO, FLAC, AMR -> new FormatMuxer(format, new RawMuxer(output));
            case MPEG_TS -> new TsMuxer(output);
            case SUBRIP -> new SubRipMuxer(output);
            case WEBVTT -> new WebVttMuxer(output);
            case ASS -> new AssMuxer(output);
            case TTML -> new TtmlMuxer(output);
            case HLS, DASH -> throw new IllegalArgumentException("an " + format + " presentation is many files: use "
                    + "Packager");
            case OTHER -> throw new IllegalArgumentException("OTHER names no single container: name the container");
            default -> openProvided(format, format.shortName(), output);
        };
    }

    /**
     * Creates the muxer that writes a container, named by its short name, with the default options of that
     * container.
     *
     * <p>A {@link ContainerFormat#shortName()} gives the muxer {@link #openMuxer(ContainerFormat, MediaSink)}
     * returns for that format; any other name gives the muxer of the {@link ContainerProvider} of that name.
     *
     * @param name the short name of the container, for example {@code "matroska"}
     * @param output the sink, written from its position and not closed by the muxer
     * @return the muxer, which the caller finishes and closes
     * @throws IllegalArgumentException if {@code name} is {@code "hls"}, {@code "dash"} or
     * {@code "other"}, as for {@link #openMuxer(ContainerFormat, MediaSink)}
     * @throws IOException if the sink position cannot be read
     * @throws MediaException.Unsupported if no container of that name is written by core or a provider on the
     * module or class path
     */
    public static Muxer openMuxer(String name, MediaSink output) throws IOException, MediaException.Unsupported {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(output, "output");
        var format = ContainerFormat.ofShortName(name).orElse(null);
        return format != null ? openMuxer(format, output) : openProvided(ContainerFormat.OTHER, name, output);
    }

    /**
     * Returns the Smalt artifact to add for a container no provider on the module or class path handles.
     *
     * @param format the format of the container
     * @param name the short name of the container
     * @return the artifact that implements the container, or {@code null} when none does or a provider of the
     * container is present
     */
    private static String missingArtifact(ContainerFormat format, String name) {
        return provider(format, name, _ -> true) != null ? null : Artifacts.containerOf(format);
    }

    /**
     * Creates the muxer of a container a provider writes.
     *
     * @param format the format of the container, {@link ContainerFormat#OTHER} for one the enum does not name
     * @param name the short name of the container
     * @param output the sink
     * @return the muxer
     * @throws MediaException.Unsupported if no provider writes the container
     */
    private static Muxer openProvided(ContainerFormat format, String name, MediaSink output)
            throws MediaException.Unsupported {
        var provider = provider(format, name, ContainerProvider::muxes);
        if (provider == null) {
            throw Artifacts.missingProvider(format, name, "writable", missingArtifact(format, name));
        }
        return Objects.requireNonNull(provider.openMuxer(output), "the muxer a provider opens");
    }

    /**
     * Creates the muxer that writes a file of an output container profile.
     *
     * <p>The profile chooses the muxer and its options:
     * <ul>
     *   <li>{@link OutputContainer#MP4}, {@link OutputContainer#M4A} and {@link OutputContainer#MOV}
     *       get a fast-start {@link Mp4Muxer} with the {@link Mp4MuxerOptions#mp4()},
     *       {@link Mp4MuxerOptions#m4a()} and {@link Mp4MuxerOptions#quickTime()} options;</li>
     *   <li>{@link OutputContainer#FRAGMENTED_MP4} gets a {@link FragmentedMp4Muxer} with its default
     *       options;</li>
     *   <li>{@link OutputContainer#MATROSKA} and {@link OutputContainer#WEBM} get a
     *       {@link MatroskaMuxer} with the {@link MatroskaMuxerOptions#matroska()} and
     *       {@link MatroskaMuxerOptions#webm()} options;</li>
     *   <li>{@link OutputContainer#ASS} and {@link OutputContainer#SSA} get an {@link AssMuxer} that writes
     *       that version of the format;</li>
     *   <li>every other profile gets the muxer {@link #openMuxer(ContainerFormat, MediaSink)} returns
     *       for its {@linkplain OutputContainer#format() format}; for {@link OutputContainer#OGG_FLAC}
     *       it rejects a track of a codec the profile does not {@linkplain OutputContainer#supports(Codec) carry}.</li>
     * </ul>
     *
     * @param container the output container profile
     * @param output the sink, written from its position and not closed by the muxer
     * @return the muxer, which the caller finishes and closes
     * @throws IOException if the sink position cannot be read
     * @throws MediaException.Unsupported if the sink cannot hold the file
     */
    public static Muxer openMuxer(OutputContainer container, MediaSink output) throws IOException,
            MediaException.Unsupported {
        Objects.requireNonNull(container, "container");
        Objects.requireNonNull(output, "output");
        return switch (container) {
            case MP4 -> new Mp4Muxer(output, Mp4MuxerOptions.mp4());
            case M4A -> new Mp4Muxer(output, Mp4MuxerOptions.m4a());
            case MOV -> new Mp4Muxer(output, Mp4MuxerOptions.quickTime());
            case FRAGMENTED_MP4 -> new FragmentedMp4Muxer(output);
            case MATROSKA -> new MatroskaMuxer(output, MatroskaMuxerOptions.matroska());
            case WEBM -> new MatroskaMuxer(output, MatroskaMuxerOptions.webm());
            case OGG_FLAC -> new FormatMuxer(container, openMuxer(container.format(), output));
            case ASS -> new AssMuxer(output, AssScriptType.V4_PLUS);
            case SSA -> new AssMuxer(output, AssScriptType.V4);
            default -> openMuxer(container.format(), output);
        };
    }

    /**
     * Restricts a muxer to the codecs of one file format or profile.
     *
     * @param name the name of the format, for messages
     * @param accepts whether the format carries a codec
     * @param raw the muxer writing the file
     */
    private record FormatMuxer(String name, Predicate<Codec> accepts, Muxer raw) implements Muxer {
        static {
            MuxerCheckpoints.register(FormatMuxer.class, (muxer, hold) -> {
                var inner = ((FormatMuxer) muxer).raw;
                return hold ? MuxerCheckpoints.hold(inner) : MuxerCheckpoints.checkpoint(inner);
            });
        }

        /**
         * Restricts a {@link RawMuxer} to the codecs of an elementary-stream format.
         *
         * @param format the format written
         * @param raw the muxer writing the stream
         */
        private FormatMuxer(ContainerFormat format, RawMuxer raw) {
            this(format.name().toLowerCase(Locale.ROOT).replace('_', '-'), codec -> isMuxable(format, codec), raw);
        }

        /**
         * Restricts a muxer to the codecs of an output container profile.
         *
         * @param container the profile written
         * @param raw the muxer writing the file
         */
        private FormatMuxer(OutputContainer container, Muxer raw) {
            this(container.name().toLowerCase(Locale.ROOT).replace('_', '-'), container::supports, raw);
        }

        /**
         * {@inheritDoc}
         *
         * @throws IllegalArgumentException if the format cannot carry the track's codec
         * @throws IOException if writing the sink fails
         * @throws InterruptedException if the thread is interrupted while it waits for the sink
         */
        @Override
        public void addTrack(Track track) throws IOException, MediaException.Malformed, MediaException.Unsupported,
                MediaException.LimitExceeded, InterruptedException {
            Objects.requireNonNull(track, "track");
            if (!accepts.test(track.codec())) {
                throw new IllegalArgumentException(name + " cannot carry " + track.codec().displayName());
            }
            raw.addTrack(track);
        }

        @Override
        public boolean supportsTags() {
            return raw.supportsTags();
        }

        @Override
        public boolean supportsAlpha() {
            return raw.supportsAlpha();
        }

        @Override
        public boolean supportsLateTracks() {
            return raw.supportsLateTracks();
        }

        /**
         * @throws IOException if writing the sink fails
         * @throws MediaException.Unsupported {@inheritDoc}
         * @throws InterruptedException if the thread is interrupted while it waits for the sink
         */
        @Override
        public void setTags(MediaTags tags) throws IOException, MediaException.Unsupported,
                MediaException.CapacityExceeded, InterruptedException {
            raw.setTags(tags);
        }

        @Override
        public void writePacket(Packet packet) throws IOException, MediaException.Malformed, MediaException.Unsupported,
                MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
            raw.writePacket(packet);
        }

        @Override
        public void updateCodecConfig(int trackId, byte[] config) throws IOException, MediaException.Malformed,
                MediaException.CapacityExceeded, InterruptedException {
            raw.updateCodecConfig(trackId, config);
        }

        @Override
        public void finish() throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
                MediaException.CapacityExceeded, InterruptedException {
            raw.finish();
        }

        @Override
        public void close() {
            raw.close();
        }
    }

    /**
     * Recognizes the formats identified by a magic number at offset zero.
     *
     * @param header the leading bytes of the input
     * @return the recognized format, or {@code null}
     */
    private static ContainerFormat detectMagic(byte[] header) {
        if (header.length < 12) {
            return header.length >= 4 && matches(header, 0, "fLaC") ? ContainerFormat.FLAC : null;
        }
        if (matches(header, 0, "OggS")) {
            return ContainerFormat.OGG;
        }
        if ((header[0] & 0xFF) == 0x1A && (header[1] & 0xFF) == 0x45 && (header[2] & 0xFF) == 0xDF && (header[3] & 0xFF) == 0xA3) {
            return ContainerFormat.MATROSKA;
        }
        if (matches(header, 0, "fLaC")) {
            return ContainerFormat.FLAC;
        }
        if (matches(header, 0, "#!AMR")) {
            return ContainerFormat.AMR;
        }
        if (matches(header, 0, "RIFF") || matches(header, 0, "RF64")) {
            return matches(header, 8, "WAVE") ? ContainerFormat.WAV : null;
        }
        if (matches(header, 0, "FORM") && (matches(header, 8, "AIFF") || matches(header, 8, "AIFC"))) {
            return ContainerFormat.AIFF;
        }
        if (matches(header, 0, "caff") && header[4] == 0 && header[5] == 1) {
            return ContainerFormat.CAF;
        }
        for (var box : MP4_LEADING_BOXES) {
            if (matches(header, 4, box)) {
                return ContainerFormat.MP4;
            }
        }
        return TsDemuxer.matches(header) ? ContainerFormat.MPEG_TS : null;
    }

    /**
     * Recognizes a playlist, manifest or text subtitle file from its leading bytes: an HLS playlist, a DASH manifest,
     * a WebVTT, TTML, SSA or ASS file by its signature, and a SubRip file by a timing line as the first or second of
     * its first non-blank lines.
     *
     * @param header the leading bytes of the input
     * @return the text subtitle format, or {@code null}
     */
    private static ContainerFormat detectText(byte[] header) {
        if (header.length == 0) {
            return null;
        }
        var text = TextFiles.decode(header);
        if (text.startsWith("#EXTM3U") && (text.length() == 7 || text.charAt(7) == '\n' || text.charAt(7) == '\r')) {
            return ContainerFormat.HLS;
        }
        if (isManifest(text)) {
            return ContainerFormat.DASH;
        }
        if (WebVttText.isSignature(text)) {
            return ContainerFormat.WEBVTT;
        }
        if (TtmlDocument.isSignature(text)) {
            return ContainerFormat.TTML;
        }
        if (AssFile.isSignature(text)) {
            return ContainerFormat.ASS;
        }
        var times = new long[2];
        var seen = 0;
        for (var line : text.split("\n", 64)) {
            if (line.isBlank()) {
                continue;
            }
            if (SubRipText.isTimingLine(line, times)) {
                return ContainerFormat.SUBRIP;
            }
            if (++seen == 2) {
                break;
            }
        }
        return null;
    }

    /**
     * Returns whether text is an XML document whose root element is a DASH {@code MPD}: after an XML declaration,
     * comments and blanks, the first element is {@code MPD}, with or without a prefix.
     *
     * @param text the leading text
     * @return {@code true} for a DASH manifest
     */
    private static boolean isManifest(String text) {
        var position = 0;
        while (position < text.length()) {
            var c = text.charAt(position);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                position++;
            } else if (text.startsWith("<?", position) || text.startsWith("<!--", position)) {
                var end = text.indexOf(text.startsWith("<?", position) ? "?>" : "-->", position);
                if (end < 0) {
                    return false;
                }
                position = end + (text.startsWith("?>", end) ? 2 : 3);
            } else {
                break;
            }
        }
        if (!text.startsWith("<", position)) {
            return false;
        }
        var end = position + 1;
        while (end < text.length() && !Character.isWhitespace(text.charAt(end)) && text.charAt(end) != '>'
                && text.charAt(end) != '/') {
            end++;
        }
        var name = text.substring(position + 1, end);
        return end < text.length() && (name.equals("MPD") || name.endsWith(":MPD"));
    }

    /**
     * Recognizes a raw MPEG audio or ADTS stream by two consecutive consistent frame headers.
     *
     * @param header the bytes at the start of the frame stream
     * @return {@link ContainerFormat#ADTS}, {@link ContainerFormat#MPEG_AUDIO}, or {@code null}
     */
    private static ContainerFormat detectFrameStream(byte[] header) {
        if (header.length < 4 || (header[0] & 0xFF) != 0xFF) {
            return null;
        }
        var second = header[1] & 0xFF;
        if ((second & 0xF6) == 0xF0) {
            if (header.length < 7) {
                return null;
            }
            var length = ((header[3] & 0x03) << 11) | ((header[4] & 0xFF) << 3) | ((header[5] & 0xE0) >>> 5);
            if (length < 7) {
                return null;
            }
            if (length + 2 > header.length) {
                return ContainerFormat.ADTS;
            }
            return (header[length] & 0xFF) == 0xFF && (header[length + 1] & 0xF6) == 0xF0 ? ContainerFormat.ADTS : null;
        }
        if ((second & 0xE0) != 0xE0 || ((second >>> 1) & 0x03) == 0) {
            return null;
        }
        var frameLength = mpegFrameLength(header, 0);
        if (frameLength <= 0) {
            return null;
        }
        if (frameLength + 4 > header.length) {
            return ContainerFormat.MPEG_AUDIO;
        }
        return mpegFrameLength(header, frameLength) > 0 ? ContainerFormat.MPEG_AUDIO : null;
    }

    /**
     * Computes the length of the MPEG audio frame whose header starts at {@code offset}.
     *
     * @param data the bytes holding the header
     * @param offset the header offset
     * @return the frame length in bytes, or {@code -1} when the header is invalid or free-format
     */
    private static int mpegFrameLength(byte[] data, int offset) {
        if (offset + 4 > data.length) {
            return -1;
        }
        var header = MpegAudioHeader.read(data, offset);
        if (!MpegAudioHeader.isValid(header) || MpegAudioHeader.isFreeFormat(header)) {
            return -1;
        }
        return MpegAudioHeader.frameBytes(header, 0) + MpegAudioHeader.padding(header);
    }

    /**
     * Returns whether an ASCII tag appears at an offset.
     *
     * @param data the bytes
     * @param offset the offset of the tag
     * @param tag the ASCII tag
     * @return {@code true} when the bytes match
     */
    private static boolean matches(byte[] data, int offset, String tag) {
        if (offset + tag.length() > data.length) {
            return false;
        }
        for (var i = 0; i < tag.length(); i++) {
            if (data[offset + i] != tag.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Reads up to {@code length} bytes at an offset.
     *
     * @param <X> the exception of a failed read of the input
     * @param <Y> the exception of an interrupted read of the input
     * @param source the input
     * @param offset the absolute offset
     * @param length the maximum number of bytes
     * @return the bytes read, possibly fewer than requested at the end of the input
     * @throws X if reading fails or, against its contract, a source returns no bytes before its end
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private static <X extends Exception, Y extends Exception> byte[] read(Input<X, Y, ?> source, long offset,
            int length) throws X, Y {
        var size = source.size();
        var available = size < 0 ? length : (int) Math.max(0, Math.min(length, size - offset));
        var buffer = new byte[available];
        var done = source.readAvailable(offset, buffer, 0, available);
        return done == buffer.length ? buffer : Arrays.copyOf(buffer, done);
    }
}
