package com.github.auties00.smalt.container;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Marks a named section of a presentation, such as a chapter of an audiobook or a scene of a
 * film.
 *
 * <p>Chapters come from the container: MP4 Nero {@code chpl} boxes and QuickTime chapter text
 * tracks, Matroska {@code Chapters}, Vorbis comment {@code CHAPTERxxx} fields (Ogg and FLAC), FLAC
 * {@code CUESHEET} tracks, ID3v2 {@code CHAP} frames, WAV cue points, AIFF markers and CAF regions and markers. A
 * format that stores only start times ends each chapter where the next starts, and the last one at the end of
 * the presentation (or of its parent chapter).
 *
 * <p>A chapter may hold {@linkplain #titles() titles in several languages} and
 * {@linkplain #children() nested chapters}, as Matroska stores them; the other formats store
 * neither, and their writers keep only the top-level chapters and their {@link #title()}. A chapter may also link
 * to a {@linkplain #url() web page} and hold an {@linkplain #image() image}, as the ID3v2 {@code CHAP} frame stores
 * them in its embedded {@code WXXX} and {@code APIC} frames (and a QuickTime chapter text sample stores a URL in its
 * {@code href} box), and name the {@linkplain #skipType() kind of content a player may skip}, as Matroska's
 * {@code ChapterSkipType} does; the formats that store none of them drop them.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param startMicros the start of the chapter, in microseconds from the start of the presentation
 * @param endMicros the end of the chapter, in microseconds, at or after {@code startMicros}
 * @param title the chapter title, when the container names it; the text of the first of
 * {@code titles} when there are any
 * @param titles the title in each language the container stores, in container order; empty when
 * the container stores no language
 * @param children the nested chapters, in container order
 * @param url the address of a web page about the chapter, when the container stores one
 * @param image the image of the chapter, when the container stores one
 * @param skipType the kind of content the chapter holds that a player may skip, when the container states it
 */
public record Chapter(long startMicros, long endMicros, Optional<String> title, List<Title> titles,
                      List<Chapter> children, Optional<String> url, Optional<AttachedPicture> image,
                      Optional<SkipType> skipType) {
    /**
     * Validates the chapter.
     *
     * @throws NullPointerException if an element of {@code titles} or {@code children} is {@code null}
     * @throws IllegalArgumentException if {@code startMicros} is negative, {@code endMicros} is before it,
     * {@code titles} is not empty and {@code title} is not the text of its first element, or {@code url} is empty
     */
    public Chapter {
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(url, "url");
        Objects.requireNonNull(image, "image");
        Objects.requireNonNull(skipType, "skipType");
        titles = List.copyOf(titles);
        children = List.copyOf(children);
        if (startMicros < 0 || endMicros < startMicros) {
            throw new IllegalArgumentException("invalid chapter span " + startMicros + ".." + endMicros);
        }
        if (!titles.isEmpty() && !title.equals(Optional.of(titles.getFirst().text()))) {
            throw new IllegalArgumentException("the title must be the text of the first localized title");
        }
        if (url.isPresent() && url.get().isEmpty()) {
            throw new IllegalArgumentException("empty chapter URL");
        }
    }

    /**
     * Constructs a chapter with no URL, image or skip type.
     *
     * @param startMicros the start in microseconds
     * @param endMicros the end in microseconds
     * @param title the title, or empty when the chapter has none
     * @param titles the localized titles, in order
     * @param children the nested chapters, in order
     * @throws IllegalArgumentException if the span is invalid, or {@code title} is not the text of the first of
     * {@code titles}
     */
    public Chapter(long startMicros, long endMicros, Optional<String> title, List<Title> titles,
                   List<Chapter> children) {
        this(startMicros, endMicros, title, titles, children, Optional.empty(), Optional.empty(), Optional.empty());
    }

    /**
     * Constructs a chapter with no localized title, nested chapter, URL, image or skip type.
     *
     * @param startMicros the start in microseconds
     * @param endMicros the end in microseconds
     * @param title the title, or empty when the chapter has none
     * @throws IllegalArgumentException if the span is invalid
     */
    public Chapter(long startMicros, long endMicros, Optional<String> title) {
        this(startMicros, endMicros, title, List.of(), List.of());
    }

    /**
     * Creates a chapter with a title.
     *
     * @param startMicros the start in microseconds
     * @param endMicros the end in microseconds
     * @param title the title, or {@code null} when the chapter has none
     * @return the chapter
     * @throws IllegalArgumentException if the span is invalid
     */
    public static Chapter of(long startMicros, long endMicros, String title) {
        return new Chapter(startMicros, endMicros, Optional.ofNullable(title));
    }

    /**
     * Returns a copy of this chapter with other localized titles; the {@link #title()} becomes the
     * text of the first, or stays as it is when the list is empty.
     *
     * @param titles the titles, in order
     * @return the chapter
     * @throws NullPointerException if an element is {@code null}
     */
    public Chapter withTitles(List<Title> titles) {
        var copy = List.copyOf(titles);
        return new Chapter(startMicros, endMicros, copy.isEmpty() ? title : Optional.of(copy.getFirst().text()), copy,
                children, url, image, skipType);
    }

    /**
     * Returns a copy of this chapter with other nested chapters.
     *
     * @param children the nested chapters, in order
     * @return the chapter
     * @throws NullPointerException if an element is {@code null}
     */
    public Chapter withChildren(List<Chapter> children) {
        return new Chapter(startMicros, endMicros, title, titles, children, url, image, skipType);
    }

    /**
     * Returns a copy of this chapter with another span, its nested chapters unchanged.
     *
     * @param startMicros the start in microseconds
     * @param endMicros the end in microseconds
     * @return the chapter
     * @throws IllegalArgumentException if the span is invalid
     */
    public Chapter withSpan(long startMicros, long endMicros) {
        return new Chapter(startMicros, endMicros, title, titles, children, url, image, skipType);
    }

    /**
     * Returns a copy of this chapter with another URL.
     *
     * @param url the address of a web page about the chapter, or {@code null} for none
     * @return the chapter
     * @throws IllegalArgumentException if {@code url} is empty
     */
    public Chapter withUrl(String url) {
        return new Chapter(startMicros, endMicros, title, titles, children, Optional.ofNullable(url), image,
                skipType);
    }

    /**
     * Returns a copy of this chapter with another image.
     *
     * @param image the image, or {@code null} for none
     * @return the chapter
     */
    public Chapter withImage(AttachedPicture image) {
        return new Chapter(startMicros, endMicros, title, titles, children, url, Optional.ofNullable(image),
                skipType);
    }

    /**
     * Returns a copy of this chapter with another skip type.
     *
     * @param skipType the kind of content a player may skip, or {@code null} for none stated
     * @return the chapter
     */
    public Chapter withSkipType(SkipType skipType) {
        return new Chapter(startMicros, endMicros, title, titles, children, url, image,
                Optional.ofNullable(skipType));
    }

    /**
     * Holds a title in one language.
     *
     * <p>Instances are immutable and thread-safe.
     *
     * @param text the title, not empty
     * @param language the language: an ISO 639-2 code such as {@code fre}, {@code und} when undetermined, or an
     * IETF BCP 47 tag such as {@code fr-CA}
     */
    public record Title(String text, String language) {
        /**
         * Validates the title.
         *
         * @throws IllegalArgumentException if {@code text} or {@code language} is empty
         */
        public Title {
            Objects.requireNonNull(text, "text");
            Objects.requireNonNull(language, "language");
            if (text.isEmpty() || language.isBlank()) {
                throw new IllegalArgumentException("empty title or language");
            }
        }
    }

    /**
     * Names the kind of content of a chapter that a player may skip, the values of Matroska's
     * {@code ChapterSkipType} (RFC 9559 section 5.1.7.1.4.6).
     */
    public enum SkipType {
        /**
         * Content that is not to be skipped (value 0).
         */
        NO_SKIPPING(0),

        /**
         * Opening credits (value 1).
         */
        OPENING_CREDITS(1),

        /**
         * End credits (value 2).
         */
        END_CREDITS(2),

        /**
         * A recap of previous episodes (value 3).
         */
        RECAP(3),

        /**
         * A preview of the next episode (value 4).
         */
        NEXT_PREVIEW(4),

        /**
         * A preview of the current episode (value 5).
         */
        PREVIEW(5),

        /**
         * An advertisement (value 6).
         */
        ADVERTISEMENT(6),

        /**
         * An intermission (value 7).
         */
        INTERMISSION(7);

        /**
         * The {@code ChapterSkipType} value.
         */
        private final int value;

        SkipType(int value) {
            this.value = value;
        }

        /**
         * {@return the {@code ChapterSkipType} value}
         */
        public int value() {
            return value;
        }

        /**
         * Returns the skip type of a {@code ChapterSkipType} value.
         *
         * @param value the {@code ChapterSkipType} element value
         * @return the skip type, or empty for a value RFC 9559 does not define
         */
        public static Optional<SkipType> of(long value) {
            for (var type : values()) {
                if (type.value == value) {
                    return Optional.of(type);
                }
            }
            return Optional.empty();
        }
    }
}
