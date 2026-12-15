package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.InMemory;
import com.github.auties00.smalt.internal.io.IoSupplier;
import com.github.auties00.smalt.internal.subtitle.Markup;
import com.github.auties00.smalt.internal.subtitle.TtmlWriter;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.PacketSideData;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Reads, writes and converts text subtitles, and reads bitmap subtitles.
 *
 * <p>Five codecs carry text subtitles, each a {@link Codec} whose cues use a {@link SubtitleMarkup}:
 * <ul>
 *   <li>{@link Codec#SUBRIP}: SubRip, in {@code .srt} files and Matroska {@code S_TEXT/UTF8}
 *       tracks;</li>
 *   <li>{@link Codec#WEBVTT}: WebVTT, in {@code .vtt} files, Matroska and WebM tracks and MP4
 *       {@code wvtt} tracks;</li>
 *   <li>{@link Codec#MOV_TEXT}: 3GPP timed text, in MP4 {@code tx3g} and QuickTime {@code text} tracks;
 *       its cues use SubRip markup;</li>
 *   <li>{@link Codec#ASS}: SubStation Alpha and Advanced SubStation Alpha, in {@code .ssa} and
 *       {@code .ass} files and Matroska tracks;</li>
 *   <li>{@link Codec#TTML}: TTML and its IMSC profiles, in TTML files and MP4 {@code stpp} tracks, whose
 *       packets are documents of several cues
 *       ({@link SubtitleDecoder#decodeAll(com.github.auties00.smalt.track.Packet)});
 *       its cues use SubRip markup, and the images of its documents of the IMSC image profile are bitmap cues
 *       ({@link BitmapSubtitleDecoder}).</li>
 * </ul>
 * Converting between them keeps the text and line breaks; the bold, italic, underline and strikeout
 * styles, text colors, fonts and font sizes as far as the target markup has them (WebVTT has no fonts,
 * sizes or strikeout, and only its default color classes); the placement (a numpad alignment such as the
 * {@code {\an8}} of SubRip and ASS, the WebVTT {@code line}, {@code position} and {@code align} settings,
 * an ASS {@code \pos}); karaoke times (ASS {@code \k} tags, WebVTT timestamp tags); and the speaker (a
 * WebVTT voice span, the {@code Name} of an ASS event). Other markup (WebVTT classes, regions and ruby,
 * ASS animations, borders and shadows) has no counterpart in every format and is dropped.
 *
 * <p>This class is thread-safe.
 */
public final class Subtitles {
    /**
     * The flags of the packet of a TTML file.
     */
    private static final Set<PacketFlag> KEY = Set.of(PacketFlag.KEY);

    /**
     * Prevents instantiation.
     */
    private Subtitles() {
        throw new AssertionError();
    }

    /**
     * Returns the markup convention of the cue text a subtitle codec's packets decode to.
     *
     * @param codec the subtitle codec
     * @return {@link SubtitleMarkup#SUBRIP} for SubRip, 3GPP timed text, TTML and the caption codecs,
     * {@link SubtitleMarkup#WEBVTT} and {@link SubtitleMarkup#ASS} for WebVTT and ASS
     * @throws IllegalArgumentException if {@code codec} is neither a text subtitle codec, TTML nor a caption codec
     */
    public static SubtitleMarkup markupOf(Codec codec) {
        return Markup.of(Objects.requireNonNull(codec, "codec"));
    }

    /**
     * Converts the markup of a cue text.
     *
     * <p>The styles, colors, fonts, sizes and placements the target markup can hold survive (see the class
     * description); WebVTT character references are decoded when leaving WebVTT and the reserved characters
     * escaped when entering it; ASS line breaks ({@code \N}) become line feeds and back. Karaoke times,
     * which need the cue start, are dropped; {@link #convert(SubtitleCue, SubtitleMarkup, SubtitleMarkup)}
     * keeps them.
     *
     * @param text the cue text in the {@code from} markup
     * @param from the markup of {@code text}
     * @param to the markup of the result
     * @return the converted text, {@code text} itself when both use the same markup
     */
    public static String convertText(String text, SubtitleMarkup from, SubtitleMarkup to) {
        Objects.requireNonNull(text, "text");
        return Markup.convert(text, Objects.requireNonNull(from, "from"), Objects.requireNonNull(to, "to"));
    }

    /**
     * Returns the characters a cue text shows, without markup.
     *
     * @param text the cue text in {@code markup}
     * @param markup the markup of {@code text}
     * @return the plain text, lines separated by line feeds
     */
    public static String plainText(String text, SubtitleMarkup markup) {
        Objects.requireNonNull(text, "text");
        return Markup.plain(text, Objects.requireNonNull(markup, "markup"));
    }

    /**
     * Converts a cue from one format's markup to another's.
     *
     * <p>The text is converted as {@link #convertText(String, SubtitleMarkup, SubtitleMarkup)} does, keeping
     * its karaoke times. The placement moves between the text and the settings: a WebVTT cue's settings
     * become an alignment or position in the text of the other formats, and an alignment or position becomes
     * the settings of a WebVTT cue. A cue converted to ASS gets the settings of an event in the
     * {@code Default} style, its speaker as the {@code Name} (empty settings when it has no speaker), and its
     * position in the 384x288 space of a script without a resolution; a cue converted from ASS takes the
     * speaker of its {@code Name} field but not the look of its style, which only a decoder with the script
     * header knows ({@link SubtitleDecoder#decode(com.github.auties00.smalt.track.Packet, SubtitleMarkup)}). A
     * cue converted to another format loses its WebVTT identifier.
     *
     * @param cue the cue to convert
     * @param from the markup of the cue text
     * @param to the markup of the result
     * @return the converted cue, {@code cue} itself when both use the same markup
     */
    public static SubtitleCue convert(SubtitleCue cue, SubtitleMarkup from, SubtitleMarkup to) {
        Objects.requireNonNull(cue, "cue");
        var source = Objects.requireNonNull(from, "from");
        var target = Objects.requireNonNull(to, "to");
        if (source == target) {
            return cue;
        }
        var context = Markup.Context.of(cue);
        var styled = Markup.parseCue(cue, source, context);
        return Markup.toCue(styled, cue.startMicros(), cue.endMicros(), target, context);
    }

    /**
     * Reads every cue of the first subtitle track of a file.
     *
     * @param source the input: a SubRip, WebVTT, SSA, ASS or TTML file, or an MP4, Matroska or MPEG transport stream
     * file with a text subtitle or caption track
     * @return the cues in start order, their text in the track's markup
     * ({@link SubtitleReader#markup()})
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported if the input is not a recognized container or has no
     * subtitle track
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static List<SubtitleCue> read(MediaSource source) throws IOException, MediaException, InterruptedException {
        return read(source, SubtitleReaderOptions.defaults());
    }

    /**
     * Reads every cue of a subtitle track of a file.
     *
     * @param source the input
     * @param options the track to read, the markup to convert to, the text encoding and the limits
     * @return the cues in start order
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported if the input is not a recognized container or lacks the
     * selected subtitle track
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static List<SubtitleCue> read(MediaSource source, SubtitleReaderOptions options) throws IOException,
            MediaException, InterruptedException {
        var cues = new ArrayList<SubtitleCue>();
        try (var reader = SubtitleReader.open(source, options)) {
            for (var cue = reader.read(); cue != null; cue = reader.read()) {
                cues.add(cue);
            }
        }
        return cues;
    }

    /**
     * Reads every cue of the first subtitle track of a file in memory.
     *
     * @param data the file: a SubRip, WebVTT, SSA, ASS or TTML file, or an MP4, Matroska or MPEG transport stream
     * file with a text subtitle or caption track; not copied, and not modified
     * @return the cues in start order, their text in the track's markup ({@link SubtitleReader#markup()})
     * @throws MediaException.Malformed if the input is corrupt or ends early
     * @throws MediaException.Unsupported if the input is not a recognized container or has no subtitle track, or is
     * an HLS playlist or a DASH manifest
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see #read(MediaSource)
     */
    public static List<SubtitleCue> read(byte[] data) throws MediaException, InterruptedException {
        return read(data, SubtitleReaderOptions.defaults());
    }

    /**
     * Reads every cue of a subtitle track of a file in memory, as
     * {@link #read(MediaSource, SubtitleReaderOptions)} does; the data reference resolver of the options is never
     * asked.
     *
     * @param data the file; not copied, and not modified
     * @param options the track to read, the markup to convert to, the text encoding and the limits
     * @return the cues in start order
     * @throws MediaException.Malformed if the input is corrupt or ends early
     * @throws MediaException.Unsupported if the input is not a recognized container or lacks the selected subtitle
     * track, or is an HLS playlist or a DASH manifest
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static List<SubtitleCue> read(byte[] data, SubtitleReaderOptions options)
            throws MediaException, InterruptedException {
        Objects.requireNonNull(data, "data");
        Objects.requireNonNull(options, "options");
        var local = options.toBuilder().dataReferences(DataReferenceResolver.none()).build();
        InMemory.requireSelfContained(data, "a subtitle read");
        return InMemory.run(() -> read(MediaSource.of(data), local));
    }

    /**
     * Reads every cue of the first bitmap subtitle track of a file.
     *
     * @param source the input: an MPEG transport stream file with an SCTE 27 subtitle track, or a TTML file or MP4
     * file with a TTML track of the IMSC image profile whose images are embedded or follow the documents in their
     * samples
     * @return the cues in start order
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported if the input is not a recognized container or has no bitmap subtitle track
     * @throws MediaException.LimitExceeded if a picture exceeds the default limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static List<BitmapCue> readBitmaps(MediaSource source) throws IOException, MediaException,
            InterruptedException {
        return readBitmaps(source, SubtitleReaderOptions.defaults());
    }

    /**
     * Reads every cue of a bitmap subtitle track of a file.
     *
     * <p>Of the options, the track identifier selects the track (the first SCTE 27 subtitle track by default, else
     * the first TTML track, whose documents of the IMSC image profile give the cues as
     * {@link BitmapSubtitleDecoder} describes), the limits bound the demuxer and the pictures, and the data
     * reference resolver supplies the files the input references, such as the images of a TTML document stored
     * beside it ({@link com.github.auties00.smalt.io.DataReferenceResolver#directory(java.nio.file.Path)} over the
     * directory of the document); the markup, text and caption settings do not apply.
     *
     * @param source the input
     * @param options the track to read and the limits
     * @return the cues in start order
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported if the input is not a recognized container or lacks the selected bitmap
     * subtitle track, or a TTML image is neither in the input nor supplied by the resolver, or is not a PNG image
     * @throws MediaException.LimitExceeded if a picture exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static List<BitmapCue> readBitmaps(MediaSource source, SubtitleReaderOptions options) throws IOException,
            MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        try (var demuxer = Containers.openDemuxer(source, DemuxerOptions.builder().limits(options.limits())
                .dataReferences(options.dataReferences()).build())) {
            Track selected = null;
            Track ttml = null;
            for (var track : demuxer.tracks()) {
                if (options.trackId().isPresent() && options.trackId().getAsInt() != track.id()) {
                    continue;
                }
                if (track.codec() == Codec.SCTE27_SUBTITLE) {
                    selected = track;
                    break;
                }
                if (track.codec() == Codec.TTML && ttml == null) {
                    ttml = track;
                }
            }
            if (selected == null) {
                selected = ttml;
            }
            if (selected == null) {
                throw new MediaException.Unsupported.Feature("subtitles", options.trackId().isPresent()
                        ? "the input has no bitmap subtitle track " + options.trackId().getAsInt()
                        : "the input has no bitmap subtitle track");
            }
            var decoder = new BitmapSubtitleDecoder(selected, options.limits(), options.dataReferences());
            var cues = new ArrayList<BitmapCue>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                if (packet.trackId() == selected.id()) {
                    cues.addAll(decoder.decode(packet));
                }
            }
            cues.addAll(decoder.flush());
            return cues;
        }
    }

    /**
     * Reads every cue of the first bitmap subtitle track of a file in memory.
     *
     * @param data the file: an MPEG transport stream file with an SCTE 27 subtitle track, or a TTML file or MP4 file
     * with a TTML track of the IMSC image profile whose images are embedded or follow the documents in their
     * samples; not copied, and not modified
     * @return the cues in start order
     * @throws MediaException.Malformed if the input is corrupt or ends early
     * @throws MediaException.Unsupported if the input is not a recognized container or has no bitmap subtitle track,
     * a TTML image is not in the input, or the input is an HLS playlist or a DASH manifest
     * @throws MediaException.LimitExceeded if a picture exceeds the default limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see #readBitmaps(MediaSource)
     */
    public static List<BitmapCue> readBitmaps(byte[] data) throws MediaException, InterruptedException {
        return readBitmaps(data, SubtitleReaderOptions.defaults());
    }

    /**
     * Reads every cue of a bitmap subtitle track of a file in memory, as
     * {@link #readBitmaps(MediaSource, SubtitleReaderOptions)} does, except that the data reference resolver of the
     * options is never asked: a TTML image stored beside the document is {@link MediaException.Unsupported}.
     *
     * @param data the file; not copied, and not modified
     * @param options the track to read and the limits
     * @return the cues in start order
     * @throws MediaException.Malformed if the input is corrupt or ends early
     * @throws MediaException.Unsupported if the input is not a recognized container or lacks the selected bitmap
     * subtitle track, a TTML image is not in the input or is not a PNG image, or the input is an HLS playlist or a
     * DASH manifest
     * @throws MediaException.LimitExceeded if a picture exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static List<BitmapCue> readBitmaps(byte[] data, SubtitleReaderOptions options)
            throws MediaException, InterruptedException {
        Objects.requireNonNull(data, "data");
        Objects.requireNonNull(options, "options");
        var local = options.toBuilder().dataReferences(DataReferenceResolver.none()).build();
        InMemory.requireSelfContained(data, "a subtitle read");
        return InMemory.run(() -> readBitmaps(MediaSource.of(data), local));
    }

    /**
     * Writes cues as a text subtitle file.
     *
     * <p>The cues are written in start order (a stable sort keeps the given order of cues that
     * start together), converted from {@code markup} to the file's: SubRip markup for SubRip files, WebVTT for WebVTT
     * files, ASS events for ASS files and a TTML document of the IMSC 1.0.1 text profile for TTML files
     * ({@link #writeTtml} writes the other {@link TtmlProfile}s). An ASS cue keeps its event fields; every file is
     * written in UTF-8. A format that core does not write but a {@link
     * com.github.auties00.smalt.spi.ContainerProvider} does is written by the provider's muxer, as one track of the
     * first of SubRip, WebVTT, ASS and TTML that the muxer {@linkplain Containers#isMuxable(ContainerFormat, Codec)
     * carries}.
     *
     * @param cues the cues to write, in presentation order
     * @param markup the markup of the cue texts
     * @param format {@link ContainerFormat#SUBRIP}, {@link ContainerFormat#WEBVTT}, {@link ContainerFormat#ASS},
     * {@link ContainerFormat#TTML}, or a format whose provider writes text subtitle tracks
     * @param sink the output, written from its position; not closed
     * @throws NullPointerException if a cue is {@code null}
     * @throws IllegalArgumentException if {@code format} is not a text subtitle file format that core or a provider
     * writes
     * @throws IOException if writing fails
     * @throws MediaException.Unsupported if the muxer of the format cannot carry the track
     * @throws MediaException.LimitExceeded if the muxer parses what it writes, as the TTML muxer does, and the cues
     * exceed its default limits
     * @throws MediaException.CapacityExceeded if the file would exceed what the format can represent
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    public static void write(List<SubtitleCue> cues, SubtitleMarkup markup, ContainerFormat format, MediaSink sink)
            throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(format, "format");
        var codec = switch (format) {
            case SUBRIP -> Codec.SUBRIP;
            case WEBVTT -> Codec.WEBVTT;
            case ASS -> Codec.ASS;
            case TTML -> Codec.TTML;
            case MP4, MATROSKA, OGG, MPEG_AUDIO, ADTS, WAV, FLAC, AMR, AIFF, CAF, MPEG_TS, HLS, DASH, OTHER -> null;
            default -> textCodec(candidate -> Containers.isMuxable(format, candidate));
        };
        if (codec == null) {
            throw new IllegalArgumentException(format + " is not a text subtitle file format Smalt writes");
        }
        write(cues, markup, codec, () -> Containers.openMuxer(format, sink), sink);
    }

    /**
     * Writes cues as a text subtitle file of a container named by its short name.
     *
     * <p>A {@link ContainerFormat#shortName()} writes the file
     * {@link #write(List, SubtitleMarkup, ContainerFormat, MediaSink)} writes for that format; the name of a
     * container a {@link com.github.auties00.smalt.spi.ContainerProvider} adds writes the cues, in start order, as
     * one track of the first of SubRip, WebVTT, ASS and TTML that the provider's muxer
     * {@linkplain Containers#isMuxable(String, Codec) carries}.
     *
     * @param cues the cues to write, in presentation order
     * @param markup the markup of the cue texts
     * @param container the short name of the container, for example {@code "subrip"}
     * @param sink the output, written from its position; not closed
     * @throws NullPointerException if a cue is {@code null}
     * @throws IllegalArgumentException if the container is not a text subtitle file format that core or a provider
     * on the module or class path writes
     * @throws IOException if writing fails
     * @throws MediaException.Unsupported if the muxer of the container cannot carry the track
     * @throws MediaException.LimitExceeded if the muxer parses what it writes, as the TTML muxer does, and the cues
     * exceed its default limits
     * @throws MediaException.CapacityExceeded if the file would exceed what the container can represent
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    public static void write(List<SubtitleCue> cues, SubtitleMarkup markup, String container, MediaSink sink)
            throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(container, "container");
        var format = ContainerFormat.ofShortName(container);
        if (format.isPresent()) {
            write(cues, markup, format.get(), sink);
            return;
        }
        var codec = textCodec(candidate -> Containers.isMuxable(container, candidate));
        if (codec == null) {
            throw new IllegalArgumentException(container + " is not a text subtitle file format Smalt writes");
        }
        write(cues, markup, codec, () -> Containers.openMuxer(container, sink), sink);
    }

    /**
     * Writes cues as a TTML document of a profile.
     *
     * <p>The cues are written in start order (a stable sort keeps the given order of cues that start together),
     * converted from {@code markup}, in UTF-8; {@link TtmlProfile} says what each profile carries.
     * {@link #write(List, SubtitleMarkup, ContainerFormat, MediaSink)} writes a {@link ContainerFormat#TTML} file
     * in the {@link TtmlProfile#IMSC1_TEXT} profile.
     *
     * @param cues the cues to write, in presentation order
     * @param markup the markup of the cue texts
     * @param profile the profile of the document
     * @param sink the output, written from its position; not closed
     * @throws NullPointerException if a cue is {@code null}
     * @throws IOException if writing fails
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    public static void writeTtml(List<SubtitleCue> cues, SubtitleMarkup markup, TtmlProfile profile, MediaSink sink)
            throws IOException, InterruptedException {
        Objects.requireNonNull(cues, "cues");
        Objects.requireNonNull(markup, "markup");
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(sink, "sink");
        var sorted = new ArrayList<>(cues);
        for (var cue : sorted) {
            Objects.requireNonNull(cue, "cue");
        }
        sorted.sort(Comparator.comparingLong(SubtitleCue::startMicros));
        sink.write(ByteBuffer.wrap(TtmlWriter.write(sorted, markup, profile)));
    }

    /**
     * Returns the first text subtitle codec a muxer carries.
     *
     * @param carries whether the muxer carries a codec
     * @return the first of SubRip, WebVTT, ASS and TTML it carries, or {@code null}
     */
    private static Codec textCodec(Predicate<Codec> carries) {
        for (var codec : List.of(Codec.SUBRIP, Codec.WEBVTT, Codec.ASS, Codec.TTML)) {
            if (carries.test(codec)) {
                return codec;
            }
        }
        return null;
    }

    /**
     * Writes cues as one text subtitle track, or as the captions of one closed caption track.
     *
     * @param cues the cues to write
     * @param markup the markup of the cue texts
     * @param codec the codec of the track
     * @param muxer creates the muxer of the file
     * @param sink the output
     * @throws NullPointerException if a cue is {@code null}
     * @throws IOException if writing fails
     * @throws MediaException.Unsupported if the muxer cannot carry the track
     * @throws MediaException.LimitExceeded if the muxer parses what it writes and the cues exceed its default limits
     * @throws MediaException.CapacityExceeded if the file would exceed what the container can represent
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    private static void write(List<SubtitleCue> cues, SubtitleMarkup markup, Codec codec,
                              IoSupplier<Muxer, MediaException.Unsupported> muxer, MediaSink sink)
            throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(cues, "cues");
        Objects.requireNonNull(markup, "markup");
        Objects.requireNonNull(sink, "sink");
        var sorted = new ArrayList<>(cues);
        for (var cue : sorted) {
            Objects.requireNonNull(cue, "cue");
        }
        sorted.sort(Comparator.comparingLong(SubtitleCue::startMicros));
        try {
            mux(sorted, markup, codec, muxer);
        } catch (MediaException.Malformed exception) {
            throw new AssertionError("a muxer reads the packets of cues it is given as valid", exception);
        }
    }

    /**
     * Writes sorted cues as one track of the muxer a supplier creates.
     *
     * @param sorted the cues, in start order
     * @param markup the markup of the cue texts
     * @param codec the codec of the track
     * @param muxer creates the muxer of the file
     * @throws IOException if writing fails
     * @throws MediaException.Malformed if the muxer finds a packet corrupt
     * @throws MediaException.Unsupported if the muxer cannot carry the track
     * @throws MediaException.LimitExceeded if the muxer parses what it writes and the cues exceed its default limits
     * @throws MediaException.CapacityExceeded if the file would exceed what the container can represent
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    private static void mux(List<SubtitleCue> sorted, SubtitleMarkup markup, Codec codec,
                            IoSupplier<Muxer, MediaException.Unsupported> muxer)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, InterruptedException {
        if (codec == Codec.TTML) {
            var document = TtmlWriter.write(sorted, markup);
            var track = TtmlWriter.track(1);
            var end = 0L;
            for (var cue : sorted) {
                end = Math.max(end, cue.endMicros());
            }
            try (var output = muxer.get()) {
                output.addTrack(track);
                output.writePacket(new Packet(1, document, 0, 0, Rational.MICROSECONDS.rescale(end, track.timeBase()),
                        KEY, PacketSideData.NONE));
                output.finish();
            }
            return;
        }
        var track = SubtitleEncoder.track(codec, 1);
        var encoder = new SubtitleEncoder(track);
        try (var output = muxer.get()) {
            output.addTrack(track);
            for (var cue : sorted) {
                output.writePacket(encoder.encode(cue, markup));
            }
            output.finish();
        }
    }
}
