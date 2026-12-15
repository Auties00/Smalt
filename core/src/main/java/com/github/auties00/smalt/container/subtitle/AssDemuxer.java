package com.github.auties00.smalt.container.subtitle;

import com.github.auties00.smalt.container.Attachment;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.subtitle.AssFile;
import com.github.auties00.smalt.internal.subtitle.AssScript;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.subtitle.SubtitleCue;
import com.github.auties00.smalt.subtitle.SubtitleEncoder;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.PacketSideData;
import com.github.auties00.smalt.track.Rational;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Demuxes a SubStation Alpha ({@code .ssa}, v4.00) or Advanced SubStation Alpha ({@code .ass}, v4.00+)
 * script into one {@link Codec#ASS} track.
 *
 * <p>The file is read whole and decoded like a SubRip file (a byte order mark, then the encoding of
 * {@link DemuxerOptions#charset()} or the one detected), and must start with a {@code [Script Info]}
 * section. The track configuration is the script header: every line but the {@code Dialogue} lines, so
 * the info fields, the styles, the event format, {@code Comment} events and any other section are kept
 * for a muxer to write back. Each {@code Dialogue} line becomes one packet in the Matroska block form,
 * {@code ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text}, its read order the
 * position of the event in the file and its layer 0 for an SSA event; the packets are returned in start
 * order, in a millisecond time base, as Matroska stores them. The script's {@code Title} is the
 * {@code title} tag, and its other descriptive fields ({@code Original Script}, {@code Original Translation},
 * {@code Original Editing}, {@code Original Timing}, {@code Script Updated By} and {@code Update Details}) are tags
 * of those names. The fonts the {@code [Fonts]} section embeds are decoded into {@link #attachments()}, the
 * form Matroska stores the fonts of an ASS track in; the section also stays in the header.
 *
 * <p>Instances are not thread-safe. The source is not closed by the demuxer.
 */
public final class AssDemuxer extends CueFileDemuxer {
    /**
     * The flags of every packet.
     */
    private static final Set<PacketFlag> KEY = Set.of(PacketFlag.KEY);

    /**
     * The fonts of the {@code [Fonts]} section.
     */
    private final List<Attachment> attachments;

    /**
     * Opens a script with the default options.
     *
     * @param source the input
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the file does not start with a {@code [Script Info]} section
     * @throws MediaException.LimitExceeded if the file is larger than the limits allow
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public AssDemuxer(MediaSource source) throws IOException, MediaException, InterruptedException {
        this(source, DemuxerOptions.defaults());
    }

    /**
     * Opens a script.
     *
     * @param source the input, not closed by this demuxer
     * @param options the limits and the text encoding
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the file does not start with a {@code [Script Info]} section
     * @throws MediaException.LimitExceeded if the file is larger than the limits allow
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public AssDemuxer(MediaSource source, DemuxerOptions options) throws IOException, MediaException,
            InterruptedException {
        this(parse(readText(source, options)));
    }

    /**
     * Constructs a demuxer from a parsed script.
     *
     * @param parsed the script
     */
    private AssDemuxer(AssFile.Parsed parsed) {
        super(track(parsed), packets(parsed), cues(parsed), tags(parsed), end(parsed));
        this.attachments = fonts(parsed);
    }

    /**
     * Returns the fonts a script embeds.
     *
     * @param parsed the script
     * @return the fonts as attachments, their media type from the file extension
     */
    private static List<Attachment> fonts(AssFile.Parsed parsed) {
        var result = new ArrayList<Attachment>();
        for (var font : parsed.script().fonts()) {
            result.add(Attachment.of(font.name(), fontType(font.name()), "", font.data()));
        }
        return List.copyOf(result);
    }

    /**
     * Returns the media type of a font file (RFC 8081).
     *
     * @param name the file name
     * @return {@code font/ttf}, {@code font/otf}, {@code font/collection}, {@code font/woff} or
     * {@code font/woff2} by extension, {@code application/octet-stream} for another one
     */
    private static String fontType(String name) {
        var dot = name.lastIndexOf('.');
        return switch (dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT)) {
            case "ttf" -> "font/ttf";
            case "otf" -> "font/otf";
            case "ttc" -> "font/collection";
            case "woff" -> "font/woff";
            case "woff2" -> "font/woff2";
            default -> "application/octet-stream";
        };
    }

    /**
     * Parses a script, checking its signature.
     *
     * @param text the file text
     * @return the parsed script
     * @throws MediaException.Malformed if the text does not start with a {@code [Script Info]} section
     */
    private static AssFile.Parsed parse(String text) throws MediaException.Malformed {
        if (!AssFile.isSignature(text)) {
            throw new MediaException.Malformed("not an SSA or ASS script: it does not start with [Script Info]");
        }
        return AssFile.parse(text);
    }

    /**
     * Returns the track of a script.
     *
     * @param parsed the script
     * @return the track, its configuration the header
     */
    private static DataTrack track(AssFile.Parsed parsed) {
        var end = end(parsed);
        return SubtitleEncoder.track(Codec.ASS, 1).toBuilder()
                .codecConfig(parsed.header().getBytes(StandardCharsets.UTF_8))
                .duration(parsed.events().isEmpty() ? 0 : (end + 500) / 1000).build();
    }

    /**
     * Returns the events of a script in start order.
     *
     * @param parsed the script
     * @return the events, a stable sort keeping the file order of events that start together
     */
    private static List<AssFile.Timed> sorted(AssFile.Parsed parsed) {
        var events = new ArrayList<>(parsed.events());
        events.sort(Comparator.comparingLong(AssFile.Timed::startMicros));
        return events;
    }

    /**
     * Returns the packets of a script.
     *
     * @param parsed the script
     * @return the packets in start order
     */
    private static List<Packet> packets(AssFile.Parsed parsed) {
        var timeBase = Rational.MILLISECONDS;
        var result = new ArrayList<Packet>();
        for (var timed : sorted(parsed)) {
            var pts = Rational.MICROSECONDS.rescale(timed.startMicros(), timeBase);
            var duration = Math.max(0, Rational.MICROSECONDS.rescale(timed.endMicros(), timeBase) - pts);
            result.add(new Packet(1, timed.event().block().getBytes(StandardCharsets.UTF_8), pts, pts, duration, KEY,
                    PacketSideData.NONE));
        }
        return result;
    }

    /**
     * Returns the cues of a script.
     *
     * @param parsed the script
     * @return the cues in start order, their settings the event fields
     */
    private static List<SubtitleCue> cues(AssFile.Parsed parsed) {
        var result = new ArrayList<SubtitleCue>();
        for (var timed : sorted(parsed)) {
            result.add(new SubtitleCue(timed.startMicros(), timed.endMicros(), timed.event().text(), "",
                    timed.event().fields()));
        }
        return result;
    }

    /**
     * Returns the container-level tags of a script.
     *
     * @param parsed the script
     * @return the {@code title} tag and the other descriptive fields the script has, in
     * {@link AssScript#DESCRIPTIVE_INFO} order
     */
    private static Map<String, String> tags(AssFile.Parsed parsed) {
        var tags = new LinkedHashMap<String, String>();
        for (var name : AssScript.DESCRIPTIVE_INFO) {
            var value = parsed.script().info(name);
            if (value != null && !value.isBlank()) {
                tags.put(name.equals("Title") ? "title" : name, value);
            }
        }
        return Collections.unmodifiableMap(tags);
    }

    /**
     * Returns the end of the last event.
     *
     * @param parsed the script
     * @return the end in microseconds
     */
    private static long end(AssFile.Parsed parsed) {
        var end = 0L;
        for (var timed : parsed.events()) {
            end = Math.max(end, timed.endMicros());
        }
        return end;
    }

    /**
     * {@inheritDoc}
     *
     * <p>These are the fonts the {@code [Fonts]} section embeds, decoded, named as the script names them, in
     * script order; a font whose encoding is damaged is left out.
     */
    @Override
    public List<Attachment> attachments() {
        return attachments;
    }

    @Override
    public ContainerFormat format() {
        return ContainerFormat.ASS;
    }
}
