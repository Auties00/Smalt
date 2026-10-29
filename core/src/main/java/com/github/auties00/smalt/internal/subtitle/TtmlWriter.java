package com.github.auties00.smalt.internal.subtitle;

import com.github.auties00.smalt.internal.xml.XmlReader;
import com.github.auties00.smalt.subtitle.SubtitleCue;
import com.github.auties00.smalt.subtitle.SubtitleMarkup;
import com.github.auties00.smalt.subtitle.TtmlProfile;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Rational;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Writes cues as a TTML document in one of the {@link TtmlProfile}s, the IMSC 1.0.1 text profile by default.
 *
 * <p>The document has a media time base, the default 32 by 15 cell grid and one region per placement the
 * cues use: for an alignment, a region over the middle 94 percent of the frame with the matching {@code
 * tts:displayAlign} and {@code tts:textAlign}; for an anchored cue, the largest region whose anchor point for that
 * alignment is the cue's anchor. Each cue is a {@code p} in its region, its line breaks {@code br} elements and its
 * runs {@code span} elements with {@code tts:fontWeight}, {@code tts:fontStyle}, {@code tts:textDecoration}, {@code
 * tts:color}, {@code tts:backgroundColor}, {@code tts:fontFamily}, {@code tts:fontSize} (a percentage of the default
 * size), {@code tts:textOutline} (in cells) and {@code tts:textShadow} (in {@code rh}), as far as the profile has them.
 * The speaker of a cue is the {@code ttm:agent} of its paragraph, a character agent of the head metadata with the
 * speaker as its full name. A karaoke syllable is shown from its karaoke time on: under the IMSC and SMPTE-TT profiles
 * it is hidden by {@code tts:visibility} until a {@code set} element shows it, so that the line keeps its layout, and
 * under EBU-TT-D, which has no animation, it is a span that begins then. Under EBU-TT-D the styles are {@code style}
 * elements of the head that the paragraphs and spans reference, the text alignment one of a paragraph rather than of
 * its region, and every paragraph has an identifier.
 */
public final class TtmlWriter {
    /**
     * The EBU-TT metadata namespace.
     */
    private static final String EBUTTM = "urn:ebu:tt:metadata";

    /**
     * The value of {@code ebuttm:conformsToStandard} for EBU-TT-D (Tech 3380 section 2.9).
     */
    private static final String EBU_TT_D_STANDARD = "urn:ebu:tt:distribution:2018-04";

    /**
     * The namespaces the documents declare, the TTML namespace first.
     */
    private static final List<String> NAMESPACES = List.of(TtmlDocument.TT, TtmlDocument.TTS, TtmlDocument.TTP,
            TtmlDocument.TTM);

    /**
     * The namespaces the EBU-TT-D documents declare, the TTML namespace first.
     */
    private static final List<String> EBU_NAMESPACES = List.of(TtmlDocument.TT, TtmlDocument.TTS, TtmlDocument.TTP,
            TtmlDocument.TTM, EBUTTM);

    /**
     * The font size of the document's default, one cell, in reference pixels.
     */
    private static final double DEFAULT_SIZE = StyledText.REFERENCE_HEIGHT / 15.0;

    /**
     * The largest outline thickness the IMSC text profiles permit, as a fraction of the font size.
     */
    private static final double IMSC_OUTLINE_LIMIT = 0.1;

    private TtmlWriter() {
        throw new AssertionError();
    }

    /**
     * Returns a TTML track for documents of the IMSC 1.0.1 text profile: a millisecond time base and the
     * namespaces of the documents.
     *
     * @param id the track identifier
     * @return the track
     */
    public static DataTrack track(int id) {
        return track(id, TtmlProfile.IMSC1_TEXT);
    }

    /**
     * Returns a TTML track: a millisecond time base and the namespaces of the documents this class writes in a
     * profile.
     *
     * @param id the track identifier
     * @param profile the profile of the documents
     * @return the track
     */
    public static DataTrack track(int id, TtmlProfile profile) {
        return DataTrack.builder().id(id).codec(Codec.TTML).timeBase(Rational.MILLISECONDS)
                .codecConfig(config(profile == TtmlProfile.EBU_TT_D ? EBU_NAMESPACES : NAMESPACES)).build();
    }

    /**
     * Returns the {@code stpp} configuration of documents that use some namespaces.
     *
     * @param namespaces the namespaces, the TTML namespace first
     * @return the namespace list, an empty schema location and an empty auxiliary MIME type list, each
     * null-terminated
     */
    public static byte[] config(List<String> namespaces) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(String.join(" ", namespaces.isEmpty() ? List.of(TtmlDocument.TT) : namespaces)
                .getBytes(StandardCharsets.UTF_8));
        out.write(0);
        out.write(0);
        out.write(0);
        return out.toByteArray();
    }

    /**
     * Writes cues as a document of the IMSC 1.0.1 text profile.
     *
     * @param cues the cues, in start order
     * @param markup the markup of the cue texts
     * @return the document in UTF-8
     */
    public static byte[] write(List<SubtitleCue> cues, SubtitleMarkup markup) {
        return write(cues, markup, TtmlProfile.IMSC1_TEXT);
    }

    /**
     * Writes cues as a document.
     *
     * @param cues the cues, in start order
     * @param markup the markup of the cue texts
     * @param profile the profile of the document
     * @return the document in UTF-8
     */
    public static byte[] write(List<SubtitleCue> cues, SubtitleMarkup markup, TtmlProfile profile) {
        var styled = new ArrayList<TtmlDocument.Cue>(cues.size());
        for (var cue : cues) {
            styled.add(new TtmlDocument.Cue(cue.startMicros(), cue.endMicros(),
                    Markup.parseCue(cue, markup, Markup.Context.of(cue))));
        }
        return writeStyled(styled, profile);
    }

    /**
     * Writes styled cues as a document of the IMSC 1.0.1 text profile.
     *
     * @param cues the cues, in start order
     * @return the document in UTF-8
     */
    public static byte[] writeStyled(List<TtmlDocument.Cue> cues) {
        return writeStyled(cues, TtmlProfile.IMSC1_TEXT);
    }

    /**
     * Writes styled cues as a document.
     *
     * @param cues the cues, in start order
     * @param profile the profile of the document
     * @return the document in UTF-8
     */
    public static byte[] writeStyled(List<TtmlDocument.Cue> cues, TtmlProfile profile) {
        return new Document(profile).write(cues);
    }

    /**
     * Writes one document.
     */
    private static final class Document {
        /**
         * The profile written.
         */
        private final TtmlProfile profile;

        /**
         * Whether the styles are referenced rather than inline, as EBU-TT-D requires.
         */
        private final boolean referenced;

        /**
         * The region elements by identifier.
         */
        private final Map<String, String> regions = new LinkedHashMap<>();

        /**
         * The identifiers of the referenced styles, by their attributes.
         */
        private final Map<String, String> styles = new LinkedHashMap<>();

        /**
         * The identifiers of the agents, by speaker.
         */
        private final Map<String, String> agents = new LinkedHashMap<>();

        /**
         * Constructs the writer of a document.
         *
         * @param profile the profile whose features the document uses
         */
        Document(TtmlProfile profile) {
            this.profile = profile;
            this.referenced = profile == TtmlProfile.EBU_TT_D;
        }

        /**
         * Writes the document.
         *
         * @param cues the cues, in start order
         * @return the document in UTF-8
         */
        byte[] write(List<TtmlDocument.Cue> cues) {
            var body = new StringBuilder();
            var paragraph = 0;
            for (var cue : cues) {
                var styled = cue.text();
                var alignment = styled.alignment() == 0 ? 2 : styled.alignment();
                body.append("      <p");
                if (referenced) {
                    body.append(" xml:id=\"p").append(++paragraph).append('"');
                }
                body.append(" begin=\"").append(clock(cue.startMicros())).append("\" end=\"")
                        .append(clock(cue.endMicros())).append("\" region=\"").append(region(styled)).append('"');
                if (referenced) {
                    body.append(" style=\"").append(style(" tts:textAlign=\"" + textAlign(alignment) + '"'))
                            .append('"');
                }
                if (!styled.voice().isEmpty()) {
                    var agent = agents.computeIfAbsent(styled.voice(), ignored -> "speaker" + (agents.size() + 1));
                    body.append(" ttm:agent=\"").append(agent).append('"');
                }
                body.append('>');
                var karaoke = styled.hasKaraoke();
                for (var run : styled.runs()) {
                    span(body, run, karaoke && run.karaoke() > 0 ? run.karaoke() : -1);
                }
                body.append("</p>\n");
            }
            if (regions.isEmpty()) {
                regions.put(regionName(2), regionElement(regionName(2), 2, Double.NaN, Double.NaN));
            }
            if (referenced && styles.isEmpty()) {
                style(" tts:textAlign=\"center\"");
            }
            var out = new StringBuilder(body.length() + 1024);
            out.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
            out.append("<tt xmlns=\"").append(TtmlDocument.TT).append("\" xmlns:tts=\"").append(TtmlDocument.TTS)
                    .append("\" xmlns:ttp=\"").append(TtmlDocument.TTP).append("\" xmlns:ttm=\"")
                    .append(TtmlDocument.TTM).append('"');
            if (referenced) {
                out.append(" xmlns:ebuttm=\"").append(EBUTTM).append('"');
            }
            switch (profile) {
                case IMSC1_TEXT -> out.append(" ttp:profile=\"http://www.w3.org/ns/ttml/profile/imsc1/text\"");
                case IMSC1_1_TEXT ->
                        out.append(" ttp:contentProfiles=\"http://www.w3.org/ns/ttml/profile/imsc1.1/text\"");
                case SMPTE_TT ->
                        out.append(" ttp:profile=\"http://www.smpte-ra.org/schemas/2052-1/2013/profiles/smpte-tt-full\"");
                case EBU_TT_D -> {
                }
            }
            out.append(" ttp:timeBase=\"media\" ttp:cellResolution=\"32 15\" xml:lang=\"\">\n");
            out.append("  <head>\n");
            if (referenced || !agents.isEmpty()) {
                out.append("    <metadata>\n");
                if (referenced) {
                    out.append("      <ebuttm:conformsToStandard>").append(EBU_TT_D_STANDARD)
                            .append("</ebuttm:conformsToStandard>\n");
                }
                for (var agent : agents.entrySet()) {
                    out.append("      <ttm:agent xml:id=\"").append(agent.getValue())
                            .append("\" type=\"character\"><ttm:name type=\"full\">")
                            .append(XmlReader.escape(agent.getKey())).append("</ttm:name></ttm:agent>\n");
                }
                out.append("    </metadata>\n");
            }
            if (referenced) {
                out.append("    <styling>\n");
                for (var style : styles.entrySet()) {
                    out.append("      <style xml:id=\"").append(style.getValue()).append('"').append(style.getKey())
                            .append("/>\n");
                }
                out.append("    </styling>\n");
            }
            out.append("    <layout>\n");
            for (var element : regions.values()) {
                out.append("      ").append(element).append('\n');
            }
            out.append("    </layout>\n  </head>\n");
            if (!referenced || !body.isEmpty()) {
                out.append("  <body>\n    <div>\n").append(body).append("    </div>\n  </body>\n");
            }
            out.append("</tt>\n");
            return out.toString().getBytes(StandardCharsets.UTF_8);
        }

        /**
         * Writes one run.
         *
         * @param body receives the content
         * @param run the styled text to write
         * @param karaoke the time the run is sung, in microseconds from the cue start, or {@code -1} when it is
         * shown from the start
         */
        private void span(StringBuilder body, StyledText.Run run, long karaoke) {
            var attributes = attributes(run);
            var timed = karaoke > 0;
            var element = !attributes.isEmpty() || timed;
            if (element) {
                body.append("<span");
                if (timed && referenced) {
                    body.append(" begin=\"").append(clock(karaoke)).append('"');
                } else if (timed) {
                    attributes += " tts:visibility=\"hidden\"";
                }
                if (!attributes.isEmpty()) {
                    if (referenced) {
                        body.append(" style=\"").append(style(attributes)).append('"');
                    } else {
                        body.append(attributes);
                    }
                }
                body.append('>');
                if (timed && !referenced) {
                    body.append("<set begin=\"").append(clock(karaoke)).append("\" tts:visibility=\"visible\"/>");
                }
            }
            var lines = run.text().split("\n", -1);
            for (var index = 0; index < lines.length; index++) {
                if (index > 0) {
                    body.append("<br/>");
                }
                body.append(XmlReader.escape(lines[index]));
            }
            if (element) {
                body.append("</span>");
            }
        }

        /**
         * Returns the identifier of a referenced style, adding it when it is new.
         *
         * @param attributes the style attributes, each with a leading space
         * @return the identifier
         */
        private String style(String attributes) {
            return styles.computeIfAbsent(attributes, ignored -> "s" + (styles.size() + 1));
        }

        /**
         * Returns the region of a cue, adding it to the regions written when it is new.
         *
         * @param styled the cue text
         * @return the identifier
         */
        private String region(StyledText styled) {
            var alignment = styled.alignment() == 0 ? 2 : styled.alignment();
            String name;
            if (styled.hasPosition()) {
                name = String.format(Locale.ROOT, "a%d_%d_%d", alignment, Math.round(styled.x() * 10000),
                        Math.round(styled.y() * 10000));
            } else {
                name = regionName(alignment);
            }
            if (!regions.containsKey(name)) {
                regions.put(name, regionElement(name, alignment, styled.x(), styled.y()));
            }
            return name;
        }

        /**
         * Writes a region element.
         *
         * @param name the identifier
         * @param alignment the numpad alignment
         * @param x the anchor position, or {@code NaN} for the middle of the frame
         * @param y the anchor position, or {@code NaN} for the middle of the frame
         * @return the element
         */
        private String regionElement(String name, int alignment, double x, double y) {
            var column = (alignment - 1) % 3;
            var row = (alignment - 1) / 3;
            double width;
            double height;
            double left;
            double top;
            if (Double.isNaN(x) || Double.isNaN(y)) {
                width = 0.94;
                height = 0.94;
                left = 0.03;
                top = 0.03;
            } else {
                width = Math.max(0.01, column == 0 ? 1 - x : column == 2 ? x : 2 * Math.min(x, 1 - x));
                height = Math.max(0.01, row == 2 ? 1 - y : row == 0 ? y : 2 * Math.min(y, 1 - y));
                left = Math.clamp(x - width * column / 2.0, 0, 1 - width);
                top = Math.clamp(y - height * (2 - row) / 2.0, 0, 1 - height);
            }
            var display = row == 0 ? "after" : row == 1 ? "center" : "before";
            var element = "<region xml:id=\"" + name + "\" tts:origin=\"" + percent(left) + " " + percent(top)
                    + "\" tts:extent=\"" + percent(width) + " " + percent(height) + "\" tts:displayAlign=\"" + display
                    + '"';
            return referenced ? element + "/>" : element + " tts:textAlign=\"" + textAlign(alignment) + "\"/>";
        }

        /**
         * Returns the inline style attributes of a run that the profile has.
         *
         * @param run the styled run
         * @return the attributes with a leading space each, empty for a plain run
         */
        private String attributes(StyledText.Run run) {
            var builder = new StringBuilder();
            if ((run.style() & StyledText.BOLD) != 0) {
                builder.append(" tts:fontWeight=\"bold\"");
            }
            if ((run.style() & StyledText.ITALIC) != 0) {
                builder.append(" tts:fontStyle=\"italic\"");
            }
            var underline = (run.style() & StyledText.UNDERLINE) != 0;
            var strikeout = (run.style() & StyledText.STRIKEOUT) != 0 && !referenced;
            if (underline || strikeout) {
                builder.append(" tts:textDecoration=\"").append(underline && strikeout ? "underline lineThrough"
                        : underline ? "underline" : "lineThrough").append('"');
            }
            if (run.color() != StyledText.NO_COLOR) {
                builder.append(" tts:color=\"").append(SubtitleColors.css(run.color())).append('"');
            }
            if (run.background() != StyledText.NO_COLOR) {
                builder.append(" tts:backgroundColor=\"").append(SubtitleColors.css(run.background())).append('"');
            }
            if (!run.font().isEmpty()) {
                builder.append(" tts:fontFamily=\"").append(XmlReader.escape(run.font())).append('"');
            }
            if (!Double.isNaN(run.size())) {
                builder.append(" tts:fontSize=\"").append(percentNumber(run.size() / DEFAULT_SIZE)).append("%\"");
            }
            if (run.outline().present() && !referenced) {
                var thickness = run.outline().thickness();
                if (profile == TtmlProfile.IMSC1_TEXT || profile == TtmlProfile.IMSC1_1_TEXT) {
                    var size = Double.isNaN(run.size()) ? DEFAULT_SIZE : run.size();
                    thickness = Math.min(thickness, size * IMSC_OUTLINE_LIMIT);
                }
                var cells = Math.floor(thickness / DEFAULT_SIZE * 1000) / 1000;
                if (cells > 0) {
                    builder.append(" tts:textOutline=\"");
                    if (run.outline().color() != StyledText.NO_COLOR) {
                        builder.append(SubtitleColors.css(run.outline().color())).append(' ');
                    }
                    builder.append(decimal(cells)).append("c\"");
                }
            }
            if (run.shadow().present() && profile == TtmlProfile.IMSC1_1_TEXT) {
                var shadow = run.shadow();
                builder.append(" tts:textShadow=\"").append(rootHeights(shadow.x())).append(' ')
                        .append(rootHeights(shadow.y()));
                if (shadow.blur() > 0) {
                    builder.append(' ').append(rootHeights(shadow.blur()));
                }
                if (shadow.color() != StyledText.NO_COLOR) {
                    builder.append(' ').append(SubtitleColors.css(shadow.color()));
                }
                builder.append('"');
            }
            return builder.toString();
        }
    }

    /**
     * Returns the identifier of the region of an alignment.
     *
     * @param alignment the numpad alignment
     * @return the identifier
     */
    private static String regionName(int alignment) {
        return switch (alignment) {
            case 1 -> "bottomLeft";
            case 3 -> "bottomRight";
            case 4 -> "middleLeft";
            case 5 -> "middle";
            case 6 -> "middleRight";
            case 7 -> "topLeft";
            case 8 -> "top";
            case 9 -> "topRight";
            default -> "bottom";
        };
    }

    /**
     * Returns the {@code tts:textAlign} of an alignment.
     *
     * @param alignment the numpad alignment
     * @return {@code start}, {@code center} or {@code end}
     */
    private static String textAlign(int alignment) {
        var column = (alignment - 1) % 3;
        return column == 0 ? "start" : column == 1 ? "center" : "end";
    }

    /**
     * Formats a fraction as a percentage with at most two decimals.
     *
     * @param fraction the share of the frame, from 0 to 1
     * @return the percentage with its sign
     */
    private static String percent(double fraction) {
        return percentNumber(fraction) + "%";
    }

    /**
     * Formats a fraction as a percentage number with at most two decimals.
     *
     * @param fraction the share of the frame, from 0 to 1
     * @return the number
     */
    private static String percentNumber(double fraction) {
        var value = Math.round(fraction * 10000) / 100.0;
        return value == Math.rint(value) ? Long.toString((long) value) : Double.toString(value);
    }

    /**
     * Formats a length as a percentage of the root container height ({@code rh}), the unit IMSC 1.1 readers take
     * for every length of a text shadow.
     *
     * @param length the length in reference pixels
     * @return the length with its unit
     */
    private static String rootHeights(double length) {
        return decimal(length * 100 / StyledText.REFERENCE_HEIGHT) + "rh";
    }

    /**
     * Formats a number with at most three decimals.
     *
     * @param value the number
     * @return the text, without an exponent
     */
    private static String decimal(double value) {
        var rounded = Math.round(value * 1000) / 1000.0;
        return rounded == Math.rint(rounded) ? Long.toString((long) rounded)
                : BigDecimal.valueOf(rounded).stripTrailingZeros().toPlainString();
    }

    /**
     * Formats a media time as {@code HH:MM:SS.mmm}, rounding to the millisecond.
     *
     * @param micros the time in microseconds; negative values format as zero
     * @return the clock time
     */
    private static String clock(long micros) {
        var millis = Math.max(0, Math.floorDiv(micros + 500, 1000));
        return String.format(Locale.ROOT, "%02d:%02d:%02d.%03d", millis / 3_600_000, millis / 60_000 % 60,
                millis / 1000 % 60, millis % 1000);
    }
}
