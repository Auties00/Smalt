package com.github.auties00.smalt.metadata;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Holds a Matroska {@code Tag} element that {@link MediaTags} does not fold into its entries or track tags: the
 * tags of a level other than the album (50) or track (30) of the whole file, such as those of a collection (70), a
 * season (60) or a scene (20), the tags of editions, chapters, attachments or several tracks, and the tags in a
 * language other than the default one or holding binary data (RFC 9559 section 5.1.8).
 *
 * <p>{@link TagEditor} reads them from Matroska and WebM files and writes them back, and the Matroska muxer writes
 * them; the other formats store none. The unique identifiers of the {@linkplain #targets() targets} are those of
 * the file the tag belongs to ({@code TrackUID}, {@code EditionUID}, {@code ChapterUID}, {@code FileUID}); a tag
 * meant for another file must name that file's identifiers.
 *
 * <p>Instances are immutable and thread-safe.
 *
 * @param targets what the tag describes
 * @param simpleTags the {@code SimpleTag} elements, in order
 */
public record MatroskaTag(Targets targets, List<SimpleTag> simpleTags) {
    /**
     * Validates and copies the tag.
     *
     * @throws NullPointerException if an argument or a simple tag is {@code null}
     * @throws IllegalArgumentException if {@code simpleTags} is empty
     */
    public MatroskaTag {
        Objects.requireNonNull(targets, "targets");
        simpleTags = List.copyOf(simpleTags);
        if (simpleTags.isEmpty()) {
            throw new IllegalArgumentException("a Matroska tag holds at least one simple tag");
        }
    }

    /**
     * Returns a tag of a level of the whole file.
     *
     * @param typeValue the {@code TargetTypeValue}, such as 70 for a collection or 60 for a season
     * @param simpleTags the simple tags, in order
     * @return the tag
     * @throws IllegalArgumentException if {@code typeValue} is not between 1 and 70 or there is no simple tag
     */
    public static MatroskaTag of(long typeValue, SimpleTag... simpleTags) {
        return new MatroskaTag(Targets.of(typeValue), List.of(simpleTags));
    }

    /**
     * Names what a Matroska tag describes: a level of the hierarchy (the {@code TargetTypeValue}, 50 by default) and,
     * when the tag does not describe the whole file, the tracks, editions, chapters and attachments it applies to.
     *
     * <p>Instances are immutable and thread-safe.
     *
     * @param typeValue the {@code TargetTypeValue}: 70 collection, 60 season or sequel, 50 album or movie, 40 part
     * or session, 30 track or chapter, 20 subtrack or scene, 10 shot
     * @param type the {@code TargetType}, an informational name of the level such as {@code SEASON}, when the tag
     * states one
     * @param trackUids the {@code TagTrackUID} values, in order
     * @param editionUids the {@code TagEditionUID} values, in order
     * @param chapterUids the {@code TagChapterUID} values, in order
     * @param attachmentUids the {@code TagAttachmentUID} values, in order
     */
    public record Targets(long typeValue, Optional<String> type, List<Long> trackUids, List<Long> editionUids,
                          List<Long> chapterUids, List<Long> attachmentUids) {
        /**
         * The default target type value, an album, movie or episode.
         */
        public static final long DEFAULT_TYPE_VALUE = 50;

        /**
         * Validates and copies the targets.
         *
         * @throws NullPointerException if an argument or an identifier is {@code null}
         * @throws IllegalArgumentException if {@code typeValue} is not between 1 and 70, {@code type} is empty, or an
         * identifier is 0, the value that means every element
         */
        public Targets {
            Objects.requireNonNull(type, "type");
            trackUids = List.copyOf(trackUids);
            editionUids = List.copyOf(editionUids);
            chapterUids = List.copyOf(chapterUids);
            attachmentUids = List.copyOf(attachmentUids);
            if (typeValue < 1 || typeValue > 70) {
                throw new IllegalArgumentException("target type value " + typeValue + " is not between 1 and 70");
            }
            if (type.isPresent() && type.get().isEmpty()) {
                throw new IllegalArgumentException("empty target type");
            }
            for (var uids : List.of(trackUids, editionUids, chapterUids, attachmentUids)) {
                if (uids.contains(0L)) {
                    throw new IllegalArgumentException("a target unique identifier of 0 means every element: leave"
                            + " it out instead");
                }
            }
        }

        /**
         * Returns the targets of a level of the whole file, without a target type.
         *
         * @param typeValue the {@code TargetTypeValue}
         * @return the targets
         * @throws IllegalArgumentException if {@code typeValue} is not between 1 and 70
         */
        public static Targets of(long typeValue) {
            return new Targets(typeValue, Optional.empty(), List.of(), List.of(), List.of(), List.of());
        }

        /**
         * {@return whether the targets name no track, edition, chapter or attachment, so the tag describes the whole
         * file at its level}
         */
        public boolean global() {
            return trackUids.isEmpty() && editionUids.isEmpty() && chapterUids.isEmpty() && attachmentUids.isEmpty();
        }
    }

    /**
     * Holds a Matroska {@code SimpleTag}: a name, a language, whether it is the default language version of the
     * name, a string or binary value, and nested tags that describe it.
     *
     * <p>Two simple tags are equal when all their parts are equal, the binary values by content. Instances are
     * immutable and thread-safe; {@link #binary()} returns a copy.
     */
    public static final class SimpleTag {
        /**
         * The {@code TagName}.
         */
        private final String name;

        /**
         * The language, an ISO 639-2 code or an IETF BCP 47 tag.
         */
        private final String language;

        /**
         * The {@code TagDefault} flag.
         */
        private final boolean defaultLanguage;

        /**
         * The {@code TagString}, or {@code null}.
         */
        private final String string;

        /**
         * The {@code TagBinary}, owned by this instance, or {@code null}.
         */
        private final byte[] binary;

        /**
         * The nested tags.
         */
        private final List<SimpleTag> children;

        private SimpleTag(String name, String language, boolean defaultLanguage, String string, byte[] binary,
                          List<SimpleTag> children) {
            this.name = Objects.requireNonNull(name, "name");
            this.language = Objects.requireNonNull(language, "language");
            if (name.isEmpty()) {
                throw new IllegalArgumentException("empty simple tag name");
            }
            if (language.isBlank()) {
                throw new IllegalArgumentException("blank simple tag language");
            }
            this.defaultLanguage = defaultLanguage;
            this.string = string;
            this.binary = binary;
            this.children = List.copyOf(children);
        }

        /**
         * Returns a simple tag holding a string, in the undetermined language and the default one for its name.
         *
         * @param name the {@code TagName}, such as {@code TITLE}
         * @param value the {@code TagString}
         * @return the simple tag
         * @throws IllegalArgumentException if {@code name} is empty
         */
        public static SimpleTag text(String name, String value) {
            return new SimpleTag(name, "und", true, Objects.requireNonNull(value, "value"), null, List.of());
        }

        /**
         * Returns a simple tag holding binary data, in the undetermined language and the default one for its name.
         *
         * @param name the {@code TagName}
         * @param value the {@code TagBinary}, copied
         * @return the simple tag
         * @throws IllegalArgumentException if {@code name} is empty
         */
        public static SimpleTag binary(String name, byte[] value) {
            return new SimpleTag(name, "und", true, null, value.clone(), List.of());
        }

        /**
         * Returns a simple tag without a value, which only holds nested tags.
         *
         * @param name the {@code TagName}
         * @param children the nested tags, in order
         * @return the simple tag
         * @throws IllegalArgumentException if {@code name} is empty
         */
        public static SimpleTag group(String name, List<SimpleTag> children) {
            return new SimpleTag(name, "und", true, null, null, children);
        }

        /**
         * {@return the {@code TagName}}
         */
        public String name() {
            return name;
        }

        /**
         * {@return the language: an ISO 639-2 code such as {@code fre}, {@code und} when undetermined, or an IETF
         * BCP 47 tag such as {@code fr-CA}, from {@code TagLanguageBCP47} when the tag has one}
         */
        public String language() {
            return language;
        }

        /**
         * {@return whether this is the default language version of its name, the {@code TagDefault} flag}
         */
        public boolean defaultLanguage() {
            return defaultLanguage;
        }

        /**
         * {@return the {@code TagString}, or empty when the tag holds binary data or no value}
         */
        public Optional<String> string() {
            return Optional.ofNullable(string);
        }

        /**
         * {@return a copy of the {@code TagBinary}, or empty when the tag holds a string or no value}
         */
        public Optional<byte[]> binary() {
            return binary == null ? Optional.empty() : Optional.of(binary.clone());
        }

        /**
         * {@return the nested tags, in order}
         */
        public List<SimpleTag> children() {
            return children;
        }

        /**
         * Returns a copy in another language.
         *
         * @param language an ISO 639-2 code, {@code und}, or an IETF BCP 47 tag
         * @return the simple tag
         * @throws IllegalArgumentException if {@code language} is blank
         */
        public SimpleTag withLanguage(String language) {
            return new SimpleTag(name, language, defaultLanguage, string, binary, children);
        }

        /**
         * Returns a copy with another {@code TagDefault} flag.
         *
         * @param defaultLanguage whether this is the default language version of its name
         * @return the simple tag
         */
        public SimpleTag withDefaultLanguage(boolean defaultLanguage) {
            return new SimpleTag(name, language, defaultLanguage, string, binary, children);
        }

        /**
         * Returns a copy with other nested tags.
         *
         * @param children the nested tags, in order
         * @return the simple tag
         * @throws NullPointerException if a nested tag is {@code null}
         */
        public SimpleTag withChildren(List<SimpleTag> children) {
            return new SimpleTag(name, language, defaultLanguage, string, binary, children);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof SimpleTag that && name.equals(that.name) && language.equals(that.language)
                    && defaultLanguage == that.defaultLanguage && Objects.equals(string, that.string)
                    && Arrays.equals(binary, that.binary) && children.equals(that.children);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, language, defaultLanguage, string, Arrays.hashCode(binary), children);
        }

        @Override
        public String toString() {
            return "SimpleTag[name=" + name + ", language=" + language + ", default=" + defaultLanguage
                    + (string != null ? ", string=" + string : "")
                    + (binary != null ? ", binary=" + binary.length + " bytes" : "")
                    + (children.isEmpty() ? "" : ", children=" + children) + "]";
        }
    }
}
