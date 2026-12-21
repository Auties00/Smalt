package com.github.auties00.smalt.internal.tags;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.AttachedPicture;
import com.github.auties00.smalt.container.Attachment;
import com.github.auties00.smalt.container.Chapter;
import com.github.auties00.smalt.container.ChapterEdition;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.ByteWriter;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.metadata.MatroskaTag;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Encodes and decodes the Matroska {@code Tags}, {@code Chapters} and {@code Attachments}
 * elements that carry tags, chapters and cover art.
 *
 * <p>Global tags are the {@code Tag} elements whose {@code Targets} name no track, edition,
 * chapter or attachment and whose target type value is absent or 50 (album, movie); a nested
 * {@code SimpleTag} is read under its parent's name and its own, separated by {@code /}
 * ({@code TITLE/SORT_WITH}), and the album tag's {@code REPLAYGAIN_GAIN} and {@code REPLAYGAIN_PEAK}
 * as the album ReplayGain values. A global {@code Tag} of target type value 30 (track) gives the
 * track ReplayGain values. A {@code SimpleTag} of those two levels holding a {@code TagBinary} (RFC 9559 section
 * 5.1.8.1.2.6) or a {@code TagDefault} of 0, itself or in a nested tag, the other {@code SimpleTag} elements of
 * level 30, and every {@code Tag} element that targets something else than the whole file or a single track,
 * become {@link MatroskaTag Matroska tags}; the {@code Tag} elements of a single track are read as track tags, and a
 * {@code Tag} without a {@code SimpleTag} that has a name is opaque. Chapters come from the first edition, or the
 * default one.
 * Pictures are the attachments with an image media type; one named {@code cover.*} is the front
 * cover, as the Matroska cover art convention says.
 */
public final class MatroskaTags {
    /**
     * The tag name of the total number of tracks, folded into {@link StandardTag#TRACK}.
     */
    private static final String TOTAL_PARTS = "TOTAL_PARTS";

    /**
     * The target type value of a track.
     */
    private static final long TRACK_TYPE_VALUE = 30;

    /**
     * The name of nested tags in messages.
     */
    private static final String SIMPLE_TAGS = "Matroska simple tags";

    /**
     * The language of a {@code SimpleTag}, kept for an entry that a rewrite writes back unchanged.
     *
     * @param iso the {@code TagLanguage}, {@code und} when the tag has none
     * @param bcp47 the {@code TagLanguageBCP47}, or {@code null} when the tag has none
     */
    public record Language(String iso, String bcp47) {
        /**
         * The undetermined language, the one of a new or changed entry.
         */
        public static final Language UNDETERMINED = new Language("und", null);
    }

    private MatroskaTags() {
        throw new AssertionError();
    }

    /**
     * Decodes the global tags of a {@code Tags} element.
     *
     * @param data the bytes
     * @param tags the {@code Tags} element
     * @param global receives the global tag entries
     * @param opaque receives the {@code Tag} elements of a single track and those without a named
     * {@code SimpleTag}, each complete
     * @param structured receives the other {@code Tag} elements and the {@code SimpleTag} elements of the global album
     * and track tags the entries do not hold, as the class description lists
     * @param languages receives the language of the {@code SimpleTag} of each global entry, the first one for an entry
     * met twice
     * @param limits the bounds of the elements
     */
    public static void decodeTags(byte[] data, Ebml.Element tags, MediaTags.Builder global, List<byte[]> opaque,
                                  List<MatroskaTag> structured, Map<MediaTags.Entry, Language> languages,
                                  MediaLimits limits)
            throws MediaException.LimitExceeded {
        String total = null;
        var totalLanguage = Language.UNDETERMINED;
        var current = MediaTags.builder();
        for (var tag : Ebml.children(data, tags.data(), tags.end(), limits)) {
            if (tag.id() != EbmlIds.TAG) {
                continue;
            }
            var children = Ebml.children(data, tag.data(), tag.end(), limits);
            var targetsElement = Ebml.find(children, EbmlIds.TARGETS);
            var targets = targets(data, targetsElement, limits);
            var album = targets.global() && targets.typeValue() == Targets.DEFAULT_TYPE_VALUE;
            var track = targets.global() && targets.typeValue() == TRACK_TYPE_VALUE;
            if (!album && !track) {
                var decoded = targets.singleTrack() ? null : matroskaTag(data, targetsElement, children, limits);
                if (decoded != null) {
                    structured.add(decoded);
                } else {
                    opaque.add(Arrays.copyOfRange(data, tag.offset(), tag.end()));
                }
                continue;
            }
            var kept = new ArrayList<MatroskaTag.SimpleTag>();
            for (var simple : children) {
                if (simple.id() != EbmlIds.SIMPLE_TAG) {
                    continue;
                }
                if (!flat(data, simple, 0, limits)) {
                    addSimple(data, simple, kept, 0, limits);
                    continue;
                }
                var fields = Ebml.children(data, simple.data(), simple.end(), limits);
                var name = Ebml.find(fields, EbmlIds.TAG_NAME);
                var key = name != null ? Ebml.string(data, name) : null;
                if (track) {
                    var standard = key == null ? null : levelTag(key, TRACK_TYPE_VALUE);
                    var value = Ebml.find(fields, EbmlIds.TAG_STRING);
                    if (standard == null || value == null) {
                        addSimple(data, simple, kept, 0, limits);
                    } else {
                        add(current, standard.key(), Ebml.string(data, value), language(data, fields), languages);
                    }
                    continue;
                }
                if (key != null && key.equalsIgnoreCase(TOTAL_PARTS)) {
                    var value = Ebml.find(fields, EbmlIds.TAG_STRING);
                    if (value != null) {
                        total = Ebml.string(data, value).trim();
                        totalLanguage = language(data, fields);
                    }
                    continue;
                }
                decodeSimple(data, fields, "", current, languages, 0, limits);
            }
            if (!kept.isEmpty()) {
                structured.add(new MatroskaTag(publicTargets(data, targetsElement, limits), kept));
            }
        }
        var decoded = current.build();
        for (var entry : decoded.entries()) {
            if (entry.key().equals(StandardTag.TRACK.key()) && total != null && !entry.value().contains("/")) {
                global.add(entry.key(), entry.value().trim() + "/" + total);
                // a rewrite splits the joined value again, into the entries the languages are kept for
                languages.putIfAbsent(new MediaTags.Entry(entry.key(), entry.value().trim()),
                        languages.getOrDefault(entry, Language.UNDETERMINED));
                languages.putIfAbsent(new MediaTags.Entry(TOTAL_PARTS, total), totalLanguage);
                total = null;
            } else {
                global.add(entry.key(), entry.value());
            }
        }
        if (total != null) {
            global.add(TOTAL_PARTS, total);
            languages.putIfAbsent(new MediaTags.Entry(TOTAL_PARTS, total), totalLanguage);
        }
    }

    /**
     * Returns whether a {@code SimpleTag} or a tag nested in it holds a {@code TagBinary}.
     *
     * @param data the bytes
     * @param simple the {@code SimpleTag} element
     * @param depth the nesting of the tag
     * @param limits the bounds of the elements
     * @return {@code true} when one does
     */
    private static boolean holdsBinary(byte[] data, Ebml.Element simple, int depth, MediaLimits limits)
            throws MediaException.LimitExceeded {
        LimitChecks.checkDepth(limits, depth + 1, SIMPLE_TAGS);
        for (var field : Ebml.children(data, simple.data(), simple.end(), limits)) {
            if (field.id() == EbmlIds.TAG_BINARY
                    || field.id() == EbmlIds.SIMPLE_TAG && holdsBinary(data, field, depth + 1, limits)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns whether a {@code SimpleTag} and the tags nested in it can be read as entries: none holds a
     * {@code TagBinary} or a {@code TagDefault} of 0.
     *
     * @param data the bytes
     * @param simple the {@code SimpleTag} element
     * @param depth the nesting of the tag
     * @param limits the bounds of the elements
     * @return {@code true} when they can
     */
    private static boolean flat(byte[] data, Ebml.Element simple, int depth, MediaLimits limits)
            throws MediaException.LimitExceeded {
        LimitChecks.checkDepth(limits, depth + 1, SIMPLE_TAGS);
        for (var field : Ebml.children(data, simple.data(), simple.end(), limits)) {
            if (field.id() == EbmlIds.TAG_BINARY || field.id() == EbmlIds.TAG_DEFAULT && Ebml.unsigned(data, field) == 0
                    || field.id() == EbmlIds.SIMPLE_TAG && !flat(data, field, depth + 1, limits)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Decodes a {@code Tag} element as a Matroska tag.
     *
     * @param data the bytes
     * @param targets the {@code Targets} element, or {@code null}
     * @param children the children of the {@code Tag}
     * @param limits the bounds of the elements
     * @return the tag, or {@code null} when it has no {@code SimpleTag} with a name
     */
    private static MatroskaTag matroskaTag(byte[] data, Ebml.Element targets, List<Ebml.Element> children,
                                           MediaLimits limits) throws MediaException.LimitExceeded {
        var simpleTags = new ArrayList<MatroskaTag.SimpleTag>();
        for (var child : children) {
            if (child.id() == EbmlIds.SIMPLE_TAG) {
                addSimple(data, child, simpleTags, 0, limits);
            }
        }
        return simpleTags.isEmpty() ? null : new MatroskaTag(publicTargets(data, targets, limits), simpleTags);
    }

    /**
     * Decodes a {@code SimpleTag} element and the tags nested in it; one without a name is
     * skipped.
     *
     * @param data the bytes
     * @param simple the {@code SimpleTag} element
     * @param result receives the tag
     * @param depth the nesting of the tag
     * @param limits the bounds of the elements
     */
    private static void addSimple(byte[] data, Ebml.Element simple, List<MatroskaTag.SimpleTag> result, int depth,
                                  MediaLimits limits) throws MediaException.LimitExceeded {
        LimitChecks.checkDepth(limits, depth + 1, SIMPLE_TAGS);
        String name = null;
        String text = null;
        byte[] binary = null;
        var language = "und";
        String bcp47 = null;
        var defaultLanguage = true;
        var nested = new ArrayList<MatroskaTag.SimpleTag>();
        for (var field : Ebml.children(data, simple.data(), simple.end(), limits)) {
            switch (field.id()) {
                case EbmlIds.TAG_NAME -> name = name == null ? Ebml.string(data, field) : name;
                case EbmlIds.TAG_STRING -> text = text == null ? Ebml.string(data, field) : text;
                case EbmlIds.TAG_BINARY -> binary = binary == null
                        ? Arrays.copyOfRange(data, field.data(), field.end()) : binary;
                case EbmlIds.TAG_LANGUAGE -> {
                    var value = Ebml.string(data, field).strip();
                    language = value.isEmpty() ? language : value;
                }
                case EbmlIds.TAG_LANGUAGE_BCP47 -> {
                    var value = Ebml.string(data, field).strip();
                    bcp47 = value.isEmpty() ? bcp47 : value;
                }
                case EbmlIds.TAG_DEFAULT -> defaultLanguage = Ebml.unsigned(data, field) != 0;
                case EbmlIds.SIMPLE_TAG -> addSimple(data, field, nested, depth + 1, limits);
                default -> {
                }
            }
        }
        if (name == null || name.isEmpty()) {
            return;
        }
        var decoded = binary != null ? MatroskaTag.SimpleTag.binary(name, binary)
                : text != null ? MatroskaTag.SimpleTag.text(name, text)
                : MatroskaTag.SimpleTag.group(name, List.of());
        result.add(decoded.withLanguage(bcp47 != null ? bcp47 : language).withDefaultLanguage(defaultLanguage)
                .withChildren(nested));
    }

    /**
     * Reads the {@code Targets} element of a {@code Tag} as the targets of a Matroska tag.
     *
     * @param data the bytes
     * @param targets the element, or {@code null} when the tag has none
     * @param limits the bounds of the elements
     * @return the targets; a target type value out of range is read as the default, and identifiers of 0, which
     * mean every element, are left out
     */
    private static MatroskaTag.Targets publicTargets(byte[] data, Ebml.Element targets, MediaLimits limits)
            throws MediaException.LimitExceeded {
        var typeValue = MatroskaTag.Targets.DEFAULT_TYPE_VALUE;
        String type = null;
        var tracks = new ArrayList<Long>();
        var editions = new ArrayList<Long>();
        var chapters = new ArrayList<Long>();
        var attachments = new ArrayList<Long>();
        if (targets != null) {
            for (var child : Ebml.children(data, targets.data(), targets.end(), limits)) {
                var list = switch (child.id()) {
                    case EbmlIds.TAG_TRACK_UID -> tracks;
                    case EbmlIds.TAG_EDITION_UID -> editions;
                    case EbmlIds.TAG_CHAPTER_UID -> chapters;
                    case EbmlIds.TAG_ATTACHMENT_UID -> attachments;
                    default -> null;
                };
                if (list != null) {
                    var uid = Ebml.unsigned(data, child);
                    if (uid != 0) {
                        list.add(uid);
                    }
                } else if (child.id() == EbmlIds.TARGET_TYPE_VALUE) {
                    var value = Ebml.unsigned(data, child);
                    typeValue = value >= 1 && value <= 70 ? value : typeValue;
                } else if (child.id() == EbmlIds.TARGET_TYPE) {
                    var value = Ebml.string(data, child);
                    type = value.isEmpty() ? type : value;
                }
            }
        }
        return new MatroskaTag.Targets(typeValue, Optional.ofNullable(type), tracks, editions, chapters, attachments);
    }

    /**
     * Encodes a Matroska tag as a {@code Tag} element.
     *
     * @param tag the tag to encode
     * @return the complete element
     */
    static byte[] encodeTag(MatroskaTag tag) {
        var targets = tag.targets();
        var targetsBody = new ByteWriter(32);
        if (targets.typeValue() != MatroskaTag.Targets.DEFAULT_TYPE_VALUE) {
            Ebml.unsigned(targetsBody, EbmlIds.TARGET_TYPE_VALUE, targets.typeValue());
        }
        if (targets.type().isPresent()) {
            Ebml.string(targetsBody, EbmlIds.TARGET_TYPE, targets.type().get());
        }
        for (var uid : targets.trackUids()) {
            Ebml.unsigned(targetsBody, EbmlIds.TAG_TRACK_UID, uid);
        }
        for (var uid : targets.editionUids()) {
            Ebml.unsigned(targetsBody, EbmlIds.TAG_EDITION_UID, uid);
        }
        for (var uid : targets.chapterUids()) {
            Ebml.unsigned(targetsBody, EbmlIds.TAG_CHAPTER_UID, uid);
        }
        for (var uid : targets.attachmentUids()) {
            Ebml.unsigned(targetsBody, EbmlIds.TAG_ATTACHMENT_UID, uid);
        }
        var body = new ByteWriter(256);
        Ebml.element(body, EbmlIds.TARGETS, targetsBody.toByteArray());
        for (var simple : tag.simpleTags()) {
            encodeSimple(body, simple);
        }
        return Ebml.element(EbmlIds.TAG, body.toByteArray());
    }

    /**
     * Encodes a simple tag and the tags nested in it: its language as
     * {@code TagLanguage} when it is an ISO 639-2 code, otherwise as {@code TagLanguageBCP47} after a
     * {@code TagLanguage} of {@code und}, and a {@code TagDefault} of 0 when it is not the default version.
     *
     * @param out the destination
     * @param simple the tag
     */
    private static void encodeSimple(ByteWriter out, MatroskaTag.SimpleTag simple) {
        var body = new ByteWriter(64);
        Ebml.string(body, EbmlIds.TAG_NAME, simple.name());
        if (isIso639(simple.language())) {
            Ebml.string(body, EbmlIds.TAG_LANGUAGE, simple.language());
        } else {
            Ebml.string(body, EbmlIds.TAG_LANGUAGE, "und");
            Ebml.string(body, EbmlIds.TAG_LANGUAGE_BCP47, simple.language());
        }
        if (!simple.defaultLanguage()) {
            Ebml.unsigned(body, EbmlIds.TAG_DEFAULT, 0);
        }
        if (simple.string().isPresent()) {
            Ebml.string(body, EbmlIds.TAG_STRING, simple.string().get());
        } else if (simple.binary().isPresent()) {
            Ebml.element(body, EbmlIds.TAG_BINARY, simple.binary().get());
        }
        for (var child : simple.children()) {
            encodeSimple(body, child);
        }
        Ebml.element(out, EbmlIds.SIMPLE_TAG, body.toByteArray());
    }

    /**
     * Returns the {@code SimpleTag} elements of {@code Tag} elements that hold a {@code TagBinary}, themselves or in
     * a nested tag, which {@link #decodeSimpleTags(byte[], Ebml.Element, Map, MediaLimits)} leaves out, so that a
     * rewrite of the tags keeps them.
     *
     * @param tags the complete {@code Tag} elements
     * @param limits the bounds of the elements
     * @return the concatenated {@code SimpleTag} elements, unchanged; empty when there are none
     */
    public static byte[] binarySimpleTags(List<byte[]> tags, MediaLimits limits) throws MediaException.LimitExceeded {
        var out = new ByteWriter(64);
        for (var tag : tags) {
            var root = Ebml.children(tag, 0, tag.length, limits);
            if (root.isEmpty()) {
                continue;
            }
            var element = root.getFirst();
            for (var simple : Ebml.children(tag, element.data(), element.end(), limits)) {
                if (simple.id() == EbmlIds.SIMPLE_TAG && holdsBinary(tag, simple, 0, limits)) {
                    out.bytes(Arrays.copyOfRange(tag, simple.offset(), simple.end()));
                }
            }
        }
        return out.toByteArray();
    }

    /**
     * Decodes one {@code SimpleTag} of the album tag and the tags nested in it.
     *
     * @param data the bytes
     * @param fields the children of the {@code SimpleTag}
     * @param prefix the names of the enclosing tags joined with {@code /}, or empty
     * @param current receives the entries
     * @param depth the nesting of the tag
     * @param limits the bounds of the elements
     */
    private static void decodeSimple(byte[] data, List<Ebml.Element> fields, String prefix, MediaTags.Builder current,
                                     Map<MediaTags.Entry, Language> languages, int depth, MediaLimits limits)
            throws MediaException.LimitExceeded {
        LimitChecks.checkDepth(limits, depth + 1, SIMPLE_TAGS);
        var name = Ebml.find(fields, EbmlIds.TAG_NAME);
        if (name == null) {
            return;
        }
        var own = Ebml.string(data, name);
        if (own.isBlank() || own.indexOf('/') >= 0) {
            return;
        }
        var key = prefix.isEmpty() ? own : prefix + "/" + own;
        var value = Ebml.find(fields, EbmlIds.TAG_STRING);
        if (value != null) {
            var standard = prefix.isEmpty() ? levelTag(own, Targets.DEFAULT_TYPE_VALUE) : null;
            add(current, standard != null ? standard.key() : key, Ebml.string(data, value), language(data, fields),
                    languages);
        }
        for (var child : fields) {
            if (child.id() == EbmlIds.SIMPLE_TAG) {
                decodeSimple(data, Ebml.children(data, child.data(), child.end(), limits), key, current, languages,
                        depth + 1, limits);
            }
        }
    }

    /**
     * Returns the tag a {@code SimpleTag} name whose meaning depends on its level denotes.
     *
     * @param name the {@code SimpleTag} name
     * @param typeValue the target type value of the {@code Tag} holding it
     * @return the ReplayGain tag of the track (level 30) or of the album (level 50), or {@code null} for another
     * name
     */
    public static StandardTag levelTag(String name, long typeValue) {
        var album = typeValue >= Targets.DEFAULT_TYPE_VALUE;
        if (name.equalsIgnoreCase("REPLAYGAIN_GAIN")) {
            return album ? StandardTag.REPLAYGAIN_ALBUM_GAIN : StandardTag.REPLAYGAIN_TRACK_GAIN;
        }
        if (name.equalsIgnoreCase("REPLAYGAIN_PEAK")) {
            return album ? StandardTag.REPLAYGAIN_ALBUM_PEAK : StandardTag.REPLAYGAIN_TRACK_PEAK;
        }
        return null;
    }

    /**
     * Adds a non-empty entry, dropping a name no format can store.
     *
     * @param current the target
     * @param key the normalized key or the flattened {@code SimpleTag} name
     * @param text the value
     * @param language the language of the {@code SimpleTag}
     * @param languages receives the language of the entry, or {@code null} when it is not kept
     */
    private static void add(MediaTags.Builder current, String key, String text, Language language,
                            Map<MediaTags.Entry, Language> languages) {
        if (key.isBlank() || text.isEmpty()) {
            return;
        }
        MediaTags.Entry entry;
        try {
            entry = new MediaTags.Entry(key, text);
        } catch (IllegalArgumentException ignored) {
            // a name no format can store is dropped
            return;
        }
        current.add(entry.key(), entry.value());
        if (languages != null) {
            languages.putIfAbsent(entry, language);
        }
    }

    /**
     * Reads the language of a {@code SimpleTag}.
     *
     * @param data the bytes
     * @param fields the children of the {@code SimpleTag}
     * @return the language
     */
    private static Language language(byte[] data, List<Ebml.Element> fields) {
        var iso = "und";
        String bcp47 = null;
        for (var field : fields) {
            if (field.id() == EbmlIds.TAG_LANGUAGE) {
                var value = Ebml.string(data, field).strip();
                iso = value.isEmpty() ? iso : value;
            } else if (field.id() == EbmlIds.TAG_LANGUAGE_BCP47) {
                var value = Ebml.string(data, field).strip();
                bcp47 = value.isEmpty() ? bcp47 : value;
            }
        }
        return bcp47 == null && iso.equals("und") ? Language.UNDETERMINED : new Language(iso, bcp47);
    }

    /**
     * Reads the {@code Targets} element of a {@code Tag}.
     *
     * @param data the bytes
     * @param targets the element, or {@code null} when the tag has none
     * @param limits the bounds of the elements
     * @return the targets
     */
    public static Targets targets(byte[] data, Ebml.Element targets, MediaLimits limits)
            throws MediaException.LimitExceeded {
        if (targets == null) {
            return new Targets(0, 0, false, Targets.DEFAULT_TYPE_VALUE);
        }
        var trackUid = 0L;
        var trackCount = 0;
        var otherUid = false;
        var typeValue = Targets.DEFAULT_TYPE_VALUE;
        for (var child : Ebml.children(data, targets.data(), targets.end(), limits)) {
            switch (child.id()) {
                case EbmlIds.TAG_TRACK_UID -> {
                    var uid = Ebml.unsigned(data, child);
                    if (uid != 0) {
                        trackCount++;
                    }
                    if (trackUid == 0) {
                        trackUid = uid;
                    }
                }
                case EbmlIds.TAG_EDITION_UID, EbmlIds.TAG_CHAPTER_UID, EbmlIds.TAG_ATTACHMENT_UID ->
                        otherUid |= Ebml.unsigned(data, child) != 0;
                case EbmlIds.TARGET_TYPE_VALUE -> typeValue = Ebml.unsigned(data, child);
                default -> {
                }
            }
        }
        return new Targets(trackUid, trackCount, otherUid, typeValue);
    }

    /**
     * Encodes a {@code Tags} element: the opaque tags, the {@linkplain MediaTags#matroskaTags() Matroska tags}, then
     * one global tag and, when the tags hold track ReplayGain values, a global tag of target type value 30 holding
     * them.
     *
     * @param tags the global tags to write
     * @param opaque the opaque {@code Tag} elements to keep
     * @return the element, or an empty array when there is nothing to write
     */
    public static byte[] encodeTags(MediaTags tags, List<byte[]> opaque) {
        return encodeTags(tags, opaque, Map.of());
    }

    /**
     * Encodes a {@code Tags} element as {@link #encodeTags(MediaTags, List)} does, writing each entry with the
     * language a file gave it.
     *
     * @param tags the global tags to write
     * @param opaque the opaque {@code Tag} elements to keep
     * @param languages the language of each entry, {@link Language#UNDETERMINED} for one it does not hold
     * @return the element, or an empty array when there is nothing to write
     */
    public static byte[] encodeTags(MediaTags tags, List<byte[]> opaque, Map<MediaTags.Entry, Language> languages) {
        if (tags.entries().isEmpty() && opaque.isEmpty() && tags.matroskaTags().isEmpty()) {
            return new byte[0];
        }
        var out = new ByteWriter(1024);
        for (var tag : opaque) {
            out.bytes(tag);
        }
        for (var tag : tags.matroskaTags()) {
            out.bytes(encodeTag(tag));
        }
        var album = new ArrayList<Node>();
        var track = new ArrayList<Node>();
        for (var entry : tags.entries()) {
            var standard = StandardTag.fromName(entry.key());
            var value = entry.value();
            if (standard.isPresent() && (standard.get() == StandardTag.REPLAYGAIN_TRACK_GAIN
                    || standard.get() == StandardTag.REPLAYGAIN_TRACK_PEAK)) {
                track.add(new Node(standard.get().matroskaName(), value, languageOf(languages, entry)));
                continue;
            }
            var name = standard.isPresent() ? standard.get().matroskaName() : entry.key().toUpperCase(Locale.ROOT);
            if (standard.isPresent() && standard.get() == StandardTag.TRACK && value.contains("/")
                    && !tags.contains(TOTAL_PARTS)) {
                var slash = value.indexOf('/');
                var number = value.substring(0, slash).trim();
                place(album, name, number, languageOf(languages, entry.key(), number));
                var total = value.substring(slash + 1).trim();
                if (!total.isEmpty()) {
                    place(album, TOTAL_PARTS, total, languageOf(languages, TOTAL_PARTS, total));
                }
                continue;
            }
            place(album, name, value, languageOf(languages, entry));
        }
        if (!album.isEmpty()) {
            var tag = new ByteWriter(1024);
            Ebml.element(tag, EbmlIds.TARGETS, new byte[0]);
            for (var node : album) {
                node.write(tag);
            }
            Ebml.element(out, EbmlIds.TAG, tag.toByteArray());
        }
        if (!track.isEmpty()) {
            var tag = new ByteWriter(256);
            var targets = new ByteWriter(16);
            Ebml.unsigned(targets, EbmlIds.TARGET_TYPE_VALUE, TRACK_TYPE_VALUE);
            Ebml.string(targets, EbmlIds.TARGET_TYPE, "TRACK");
            Ebml.element(tag, EbmlIds.TARGETS, targets.toByteArray());
            for (var node : track) {
                node.write(tag);
            }
            Ebml.element(out, EbmlIds.TAG, tag.toByteArray());
        }
        return Ebml.element(EbmlIds.TAGS, out.toByteArray());
    }

    /**
     * Decodes the {@code SimpleTag} elements of a {@code Tag}, a nested tag named by its parent's name and its own
     * separated by {@code /}. A {@code SimpleTag} holding a {@code TagBinary}, itself or in a nested tag, is left
     * out; {@link #binarySimpleTags(List, MediaLimits)} keeps it.
     *
     * @param data the bytes
     * @param tag the {@code Tag} element
     * @param languages receives the language of the {@code SimpleTag} of each entry, the first one for an entry met
     * twice
     * @param limits the bounds of the elements
     * @return the entries, in order
     */
    public static List<MediaTags.Entry> decodeSimpleTags(byte[] data, Ebml.Element tag,
                                                         Map<MediaTags.Entry, Language> languages, MediaLimits limits)
            throws MediaException.LimitExceeded {
        var current = MediaTags.builder();
        for (var simple : Ebml.children(data, tag.data(), tag.end(), limits)) {
            if (simple.id() == EbmlIds.SIMPLE_TAG && !holdsBinary(data, simple, 0, limits)) {
                decodeSimple(data, Ebml.children(data, simple.data(), simple.end(), limits), "", current, languages, 0,
                        limits);
            }
        }
        return current.build().entries();
    }

    /**
     * Encodes a {@code Tag} element whose {@code Targets} name one track.
     *
     * @param trackUid the {@code TrackUID} of the track
     * @param entries the tags of the track
     * @param kept complete {@code SimpleTag} elements written after the entries unchanged, such as those of
     * {@link #binarySimpleTags(List, MediaLimits)}; may be empty
     * @return the complete element
     */
    public static byte[] encodeTrackTag(long trackUid, List<MediaTags.Entry> entries, byte[] kept) {
        return encodeTrackTag(trackUid, entries, kept, Map.of());
    }

    /**
     * Encodes a {@code Tag} element whose {@code Targets} name one track, writing each entry with the language a file
     * gave it.
     *
     * @param trackUid the {@code TrackUID} of the track
     * @param entries the tags of the track
     * @param kept complete {@code SimpleTag} elements written after the entries unchanged, such as those of
     * {@link #binarySimpleTags(List, MediaLimits)}; may be empty
     * @param languages the language of each entry, {@link Language#UNDETERMINED} for one it does not hold
     * @return the complete element
     */
    public static byte[] encodeTrackTag(long trackUid, List<MediaTags.Entry> entries, byte[] kept,
                                        Map<MediaTags.Entry, Language> languages) {
        var targets = new ByteWriter(16);
        Ebml.unsigned(targets, EbmlIds.TAG_TRACK_UID, trackUid);
        var tag = new ByteWriter(256);
        Ebml.element(tag, EbmlIds.TARGETS, targets.toByteArray());
        tag.bytes(encodeSimpleTags(entries, languages));
        tag.bytes(kept);
        return Ebml.element(EbmlIds.TAG, tag.toByteArray());
    }

    /**
     * Encodes the {@code SimpleTag} elements of a list of entries, nesting a name holding {@code /} in its parent.
     *
     * @param tags the entries
     * @param languages the language of each entry, {@link Language#UNDETERMINED} for one it does not hold
     * @return the concatenated {@code SimpleTag} elements
     */
    static byte[] encodeSimpleTags(List<MediaTags.Entry> tags, Map<MediaTags.Entry, Language> languages) {
        var nodes = new ArrayList<Node>();
        for (var entry : tags) {
            var standard = StandardTag.fromName(entry.key());
            place(nodes, standard.isPresent() ? standard.get().matroskaName() : entry.key().toUpperCase(Locale.ROOT),
                    entry.value(), languageOf(languages, entry));
        }
        var out = new ByteWriter(256);
        for (var node : nodes) {
            node.write(out);
        }
        return out.toByteArray();
    }

    /**
     * Places a value in a tree of {@code SimpleTag} elements: a name holding {@code /} in the first tag of its
     * parent's name, created without a value when there is none.
     *
     * @param nodes the tags of one level
     * @param name the name, parent and child names separated by {@code /}
     * @param value the {@code TagString}
     * @param language the language of the value
     */
    private static void place(List<Node> nodes, String name, String value, Language language) {
        var slash = name.indexOf('/');
        if (slash <= 0 || slash == name.length() - 1) {
            for (var node : nodes) {
                if (node.value == null && node.name.equalsIgnoreCase(name)) {
                    node.value = value;
                    node.language = language;
                    return;
                }
            }
            nodes.add(new Node(name, value, language));
            return;
        }
        var parentName = name.substring(0, slash);
        Node parent = null;
        for (var node : nodes) {
            if (node.name.equalsIgnoreCase(parentName)) {
                parent = node;
                break;
            }
        }
        if (parent == null) {
            parent = new Node(parentName, null, Language.UNDETERMINED);
            nodes.add(parent);
        }
        place(parent.children, name.substring(slash + 1), value, language);
    }

    /**
     * Returns the language of an entry.
     *
     * @param languages the languages of the entries a file held
     * @param entry the entry whose language is wanted
     * @return its language, {@link Language#UNDETERMINED} for an entry the file did not hold
     */
    private static Language languageOf(Map<MediaTags.Entry, Language> languages, MediaTags.Entry entry) {
        return languages.getOrDefault(entry, Language.UNDETERMINED);
    }

    /**
     * Returns the language of an entry given by its key and value.
     *
     * @param languages the languages of the entries a file held
     * @param key the key of the entry
     * @param value the value of the entry
     * @return its language, {@link Language#UNDETERMINED} for an entry the file did not hold
     */
    private static Language languageOf(Map<MediaTags.Entry, Language> languages, String key, String value) {
        return languages.isEmpty() ? Language.UNDETERMINED : languageOf(languages, new MediaTags.Entry(key, value));
    }

    /**
     * A {@code SimpleTag} being encoded.
     */
    private static final class Node {
        /**
         * The tag name.
         */
        private final String name;

        /**
         * The value, or {@code null} for a tag that only holds nested tags.
         */
        private String value;

        /**
         * The language of the value.
         */
        private Language language;

        /**
         * The nested tags.
         */
        private final List<Node> children = new ArrayList<>();

        /**
         * Constructs a tag.
         *
         * @param name the {@code TagName}
         * @param value the value, or {@code null}
         * @param language the language of the value
         */
        Node(String name, String value, Language language) {
            this.name = name;
            this.value = value;
            this.language = language;
        }

        /**
         * Writes the tag and its nested tags.
         *
         * @param out the destination
         */
        void write(ByteWriter out) {
            var simple = new ByteWriter(32 + (value != null ? value.length() : 0));
            Ebml.string(simple, EbmlIds.TAG_NAME, name);
            Ebml.string(simple, EbmlIds.TAG_LANGUAGE, language.iso());
            if (language.bcp47() != null) {
                Ebml.string(simple, EbmlIds.TAG_LANGUAGE_BCP47, language.bcp47());
            }
            if (value != null) {
                Ebml.string(simple, EbmlIds.TAG_STRING, value);
            }
            for (var child : children) {
                child.write(simple);
            }
            Ebml.element(out, EbmlIds.SIMPLE_TAG, simple.toByteArray());
        }
    }

    /**
     * Decodes the visible editions of a {@code Chapters} element, with every missing end resolved.
     *
     * <p>An edition flagged hidden is skipped with everything it holds, and so is a chapter without start time. A
     * chapter flagged hidden is skipped, and its nested chapters that are not take its place (RFC 9559 section
     * 20.2.5). A title is the {@code ChapString} of a {@code ChapterDisplay}, once per language the display
     * names: its {@code ChapLanguageBCP47} elements when it has any, otherwise its {@code ChapLanguage} elements
     * ({@code eng} when it has none); a chapter whose only title is in the undetermined language {@code und} has
     * that title and no localized titles. Editions without visible chapters are skipped. A chapter without valid
     * end time ends where the next chapter of the same
     * level starts, or at the end of its parent (of the segment for a top-level chapter).
     *
     * @param data the bytes
     * @param chapters the {@code Chapters} element
     * @param durationMicros the segment duration that ends a last chapter without end time, or {@code -1}
     * @param limits the bounds of the elements
     * @return the editions, in file order
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     */
    public static List<ChapterEdition> decodeEditions(byte[] data, Ebml.Element chapters, long durationMicros,
                                                      MediaLimits limits) throws MediaException.LimitExceeded {
        var editions = new ArrayList<ChapterEdition>();
        var count = new int[1];
        for (var child : Ebml.children(data, chapters.data(), chapters.end(), limits)) {
            if (child.id() != EbmlIds.EDITION_ENTRY) {
                continue;
            }
            var fields = Ebml.children(data, child.data(), child.end(), limits);
            if (flag(data, fields, EbmlIds.EDITION_FLAG_HIDDEN)) {
                continue;
            }
            var names = new ArrayList<Chapter.Title>();
            for (var field : fields) {
                if (field.id() == EbmlIds.EDITION_DISPLAY) {
                    editionName(data, field, names, limits);
                }
            }
            var atoms = decodeAtoms(data, fields, durationMicros, 0, count, limits);
            if (atoms.isEmpty()) {
                continue;
            }
            editions.add(new ChapterEdition(atoms, flag(data, fields, EbmlIds.EDITION_FLAG_DEFAULT),
                    flag(data, fields, EbmlIds.EDITION_FLAG_ORDERED), names));
        }
        return editions;
    }

    /**
     * Decodes the visible chapters of one level.
     *
     * @param data the bytes
     * @param fields the children of the edition or the parent chapter
     * @param parentEndMicros the end of the parent, or {@code -1} when unknown
     * @param depth the nesting level, 0 for the top-level chapters
     * @param count the number of chapters decoded so far, in its first element, updated
     * @param limits the bounds of the elements
     * @return the chapters, in file order
     */
    private static List<Chapter> decodeAtoms(byte[] data, List<Ebml.Element> fields, long parentEndMicros,
                                             int depth, int[] count, MediaLimits limits)
            throws MediaException.LimitExceeded {
        LimitChecks.checkDepth(limits, depth + 1, "Matroska chapters");
        var atoms = new ArrayList<List<Ebml.Element>>();
        var hidden = new ArrayList<Boolean>();
        var atomStarts = new ArrayList<Long>();
        var starts = new ArrayList<Long>();
        for (var atom : fields) {
            if (atom.id() != EbmlIds.CHAPTER_ATOM) {
                continue;
            }
            var children = Ebml.children(data, atom.data(), atom.end(), limits);
            var start = Ebml.find(children, EbmlIds.CHAPTER_TIME_START);
            var startMicros = start == null ? -1 : Ebml.unsigned(data, start) / 1000;
            if (startMicros < 0) {
                continue;
            }
            if (flag(data, children, EbmlIds.CHAPTER_FLAG_HIDDEN)) {
                atoms.add(children);
                hidden.add(true);
                atomStarts.add(startMicros);
                continue;
            }
            LimitChecks.checkEntries(limits, ++count[0], "Matroska chapters");
            atoms.add(children);
            hidden.add(false);
            atomStarts.add(startMicros);
            starts.add(startMicros);
        }
        var result = new ArrayList<Chapter>(atoms.size());
        for (var index = 0; index < atoms.size(); index++) {
            var children = atoms.get(index);
            var start = atomStarts.get(index);
            var endElement = Ebml.find(children, EbmlIds.CHAPTER_TIME_END);
            var end = endElement != null ? Ebml.unsigned(data, endElement) / 1000 : -1;
            if (hidden.get(index)) {
                result.addAll(decodeAtoms(data, children, end >= start ? end : parentEndMicros, depth + 1, count,
                        limits));
                continue;
            }
            if (end < start) {
                var next = Long.MAX_VALUE;
                for (var other : starts) {
                    if (other > start) {
                        next = Math.min(next, other);
                    }
                }
                end = next != Long.MAX_VALUE ? next : Math.max(start, parentEndMicros);
            }
            var titles = new ArrayList<Chapter.Title>();
            for (var child : children) {
                if (child.id() == EbmlIds.CHAPTER_DISPLAY) {
                    chapterTitles(data, child, titles, limits);
                }
            }
            var title = titles.isEmpty() ? Optional.<String>empty() : Optional.of(titles.getFirst().text());
            if (titles.size() == 1 && titles.getFirst().language().equals("und")) {
                titles.clear();
            }
            var nested = decodeAtoms(data, children, end, depth + 1, count, limits);
            result.add(new Chapter(start, end, title, titles, nested, Optional.empty(), Optional.empty(),
                    skipType(data, children)));
        }
        return result;
    }

    /**
     * Holds an {@code EditionEntry} as playback reads it, hidden or not.
     *
     * @param uid the {@code EditionUID}, or {@code 0} when absent
     * @param hidden whether {@code EditionFlagHidden} is set
     * @param defaultEdition whether {@code EditionFlagDefault} is set
     * @param ordered whether {@code EditionFlagOrdered} is set
     * @param visible whether {@link #decodeEditions} reports the edition: it is not hidden and has a chapter it
     * reports
     * @param names the names of the edition
     * @param atoms the top-level chapters, in file order
     */
    public record EditionEntry(long uid, boolean hidden, boolean defaultEdition, boolean ordered, boolean visible,
                               List<Chapter.Title> names, List<AtomEntry> atoms) {
    }

    /**
     * Holds a {@code ChapterAtom} as playback reads it.
     *
     * @param startNanos the {@code ChapterTimeStart} in nanoseconds, or {@code -1} when absent or out of range
     * @param endNanos the {@code ChapterTimeEnd} in nanoseconds, or {@code -1} when absent or out of range
     * @param hidden whether {@code ChapterFlagHidden} is set
     * @param enabled whether the chapter plays: {@code ChapterFlagEnabled} is absent or not zero
     * @param segmentUuid the 16 bytes of {@code ChapterSegmentUUID}, or {@code null} when absent or not 16 bytes long
     * @param segmentEditionUid the {@code ChapterSegmentEditionUID}, or {@code 0} when absent
     * @param title the first title, as {@link Chapter#title()}
     * @param titles the localized titles, as {@link Chapter#titles()}
     * @param skipType the {@code ChapterSkipType}, as {@link Chapter#skipType()}
     * @param children the nested chapters, in file order
     */
    public record AtomEntry(long startNanos, long endNanos, boolean hidden, boolean enabled, byte[] segmentUuid,
                            long segmentEditionUid, Optional<String> title, List<Chapter.Title> titles,
                            Optional<Chapter.SkipType> skipType, List<AtomEntry> children) {
    }

    /**
     * Decodes every edition of a {@code Chapters} element, hidden editions and chapters included, with the elements
     * that ordered editions and segment linking use (RFC 9559 sections 17 and 20).
     *
     * <p>Titles follow {@link #decodeEditions}.
     *
     * @param data the bytes
     * @param chapters the {@code Chapters} element
     * @param limits the bounds of the elements
     * @return the editions, in file order
     */
    public static List<EditionEntry> decodeEditionEntries(byte[] data, Ebml.Element chapters, MediaLimits limits)
            throws MediaException.LimitExceeded {
        var editions = new ArrayList<EditionEntry>();
        var count = new int[1];
        for (var child : Ebml.children(data, chapters.data(), chapters.end(), limits)) {
            if (child.id() != EbmlIds.EDITION_ENTRY) {
                continue;
            }
            var fields = Ebml.children(data, child.data(), child.end(), limits);
            var names = new ArrayList<Chapter.Title>();
            for (var field : fields) {
                if (field.id() == EbmlIds.EDITION_DISPLAY) {
                    editionName(data, field, names, limits);
                }
            }
            var uidElement = Ebml.find(fields, EbmlIds.EDITION_UID);
            var hidden = flag(data, fields, EbmlIds.EDITION_FLAG_HIDDEN);
            var atoms = atomEntries(data, fields, 0, count, limits);
            var visible = !hidden && reported(atoms);
            editions.add(new EditionEntry(uidElement == null ? 0 : Ebml.unsigned(data, uidElement), hidden,
                    flag(data, fields, EbmlIds.EDITION_FLAG_DEFAULT), flag(data, fields, EbmlIds.EDITION_FLAG_ORDERED),
                    visible, names, atoms));
        }
        return editions;
    }

    /**
     * Returns whether {@link #decodeEditions} reports a chapter of a level: one with a start time that is not
     * hidden, or a nested chapter it reports in place of a hidden one.
     *
     * @param atoms the chapters of the level
     * @return {@code true} when one of them is reported
     */
    private static boolean reported(List<AtomEntry> atoms) {
        for (var atom : atoms) {
            if (atom.startNanos() >= 0 && (!atom.hidden() || reported(atom.children()))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Decodes the chapters of one level for {@link #decodeEditionEntries}.
     *
     * @param data the bytes
     * @param fields the children of the edition or the parent chapter
     * @param depth the nesting level, 0 for the top-level chapters
     * @param count the number of chapters decoded so far, in its first element, updated
     * @param limits the bounds of the elements
     * @return the chapters, in file order
     */
    private static List<AtomEntry> atomEntries(byte[] data, List<Ebml.Element> fields, int depth, int[] count,
                                               MediaLimits limits) throws MediaException.LimitExceeded {
        LimitChecks.checkDepth(limits, depth + 1, "Matroska chapters");
        var result = new ArrayList<AtomEntry>();
        for (var atom : fields) {
            if (atom.id() != EbmlIds.CHAPTER_ATOM) {
                continue;
            }
            LimitChecks.checkEntries(limits, ++count[0], "Matroska chapters");
            var children = Ebml.children(data, atom.data(), atom.end(), limits);
            var start = Ebml.find(children, EbmlIds.CHAPTER_TIME_START);
            var end = Ebml.find(children, EbmlIds.CHAPTER_TIME_END);
            var enabled = Ebml.find(children, EbmlIds.CHAPTER_FLAG_ENABLED);
            var segment = Ebml.find(children, EbmlIds.CHAPTER_SEGMENT_UUID);
            var edition = Ebml.find(children, EbmlIds.CHAPTER_SEGMENT_EDITION_UID);
            var titles = new ArrayList<Chapter.Title>();
            for (var child : children) {
                if (child.id() == EbmlIds.CHAPTER_DISPLAY) {
                    chapterTitles(data, child, titles, limits);
                }
            }
            var title = titles.isEmpty() ? Optional.<String>empty() : Optional.of(titles.getFirst().text());
            if (titles.size() == 1 && titles.getFirst().language().equals("und")) {
                titles.clear();
            }
            result.add(new AtomEntry(start == null ? -1 : Math.max(-1, Ebml.unsigned(data, start)),
                    end == null ? -1 : Math.max(-1, Ebml.unsigned(data, end)),
                    flag(data, children, EbmlIds.CHAPTER_FLAG_HIDDEN),
                    enabled == null || Ebml.unsigned(data, enabled) != 0,
                    segment != null && segment.size() == 16 ? Arrays.copyOfRange(data, segment.data(), segment.end())
                            : null,
                    edition == null ? 0 : Ebml.unsigned(data, edition), title, List.copyOf(titles),
                    skipType(data, children), atomEntries(data, children, depth + 1, count, limits)));
        }
        return result;
    }

    /**
     * Decodes the titles of a {@code ChapterDisplay}: its string once per language it names.
     *
     * @param data the bytes
     * @param display the element
     * @param titles receives the titles
     * @param limits the bounds of the elements
     */
    private static void chapterTitles(byte[] data, Ebml.Element display, List<Chapter.Title> titles,
                                      MediaLimits limits) throws MediaException.LimitExceeded {
        String text = null;
        var legacy = new ArrayList<String>();
        var tags = new ArrayList<String>();
        for (var child : Ebml.children(data, display.data(), display.end(), limits)) {
            switch (child.id()) {
                case EbmlIds.CHAP_STRING -> text = text == null ? Ebml.string(data, child) : text;
                case EbmlIds.CHAP_LANGUAGE -> legacy.add(Ebml.string(data, child));
                case EbmlIds.CHAP_LANGUAGE_BCP47 -> tags.add(Ebml.string(data, child));
                default -> {
                }
            }
        }
        if (text == null || text.isEmpty()) {
            return;
        }
        var languages = !tags.isEmpty() ? tags : !legacy.isEmpty() ? legacy : List.of("eng");
        for (var language : languages) {
            titles.add(new Chapter.Title(text, language.isBlank() ? "und" : language.strip()));
        }
    }

    /**
     * Decodes the name of an {@code EditionDisplay}.
     *
     * @param data the bytes
     * @param display the element
     * @param names receives the name once per language the display names, {@code und} when it names none
     * @param limits the bounds of the elements
     */
    private static void editionName(byte[] data, Ebml.Element display, List<Chapter.Title> names, MediaLimits limits)
            throws MediaException.LimitExceeded {
        String text = null;
        var languages = new ArrayList<String>();
        for (var child : Ebml.children(data, display.data(), display.end(), limits)) {
            if (child.id() == EbmlIds.EDITION_STRING && text == null) {
                text = Ebml.string(data, child);
            } else if (child.id() == EbmlIds.EDITION_LANGUAGE_IETF) {
                languages.add(Ebml.string(data, child));
            }
        }
        if (text == null || text.isEmpty()) {
            return;
        }
        for (var language : languages.isEmpty() ? List.of("und") : languages) {
            names.add(new Chapter.Title(text, language.isBlank() ? "und" : language.strip()));
        }
    }

    /**
     * Reads the {@code ChapterSkipType} of a chapter.
     *
     * @param data the bytes
     * @param fields the children of the {@code ChapterAtom}
     * @return the skip type, or empty when the chapter states none or a value RFC 9559 does not define
     */
    private static Optional<Chapter.SkipType> skipType(byte[] data, List<Ebml.Element> fields) {
        var element = Ebml.find(fields, EbmlIds.CHAPTER_SKIP_TYPE);
        return element == null ? Optional.empty() : Chapter.SkipType.of(Ebml.unsigned(data, element));
    }

    /**
     * {@return whether a flag element is present and set}
     *
     * @param data the bytes
     * @param fields the elements holding the flag
     * @param id the flag's identifier
     */
    private static boolean flag(byte[] data, List<Ebml.Element> fields, int id) {
        var element = Ebml.find(fields, id);
        return element != null && Ebml.unsigned(data, element) == 1;
    }

    /**
     * Returns the {@code DocTypeVersion} a Matroska file needs for the {@code Chapters} element
     * {@link #encodeEditions(List, boolean)} writes.
     *
     * @param editions the editions, in order
     * @return 5 when an edition with chapters has names, which become the {@code EditionDisplay} elements RFC 9559
     * introduces in version 5, or a chapter has a skip type, which becomes the {@code ChapterSkipType} element of
     * version 5, else 4
     */
    public static int docTypeVersion(List<ChapterEdition> editions) {
        for (var edition : editions) {
            if (!edition.chapters().isEmpty() && (!edition.names().isEmpty() || skips(edition.chapters()))) {
                return 5;
            }
        }
        return 4;
    }

    /**
     * Returns whether a chapter of a level, or a chapter nested in one, has a skip type.
     *
     * @param chapters the chapters of the level
     * @return {@code true} when one has
     */
    private static boolean skips(List<Chapter> chapters) {
        for (var chapter : chapters) {
            if (chapter.skipType().isPresent() || skips(chapter.children())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the editions in the form a WebM file stores, whose {@code Chapters} have none of the edition flags,
     * no {@code EditionDisplay}, no {@code ChapLanguageBCP47} and no {@code ChapterSkipType}: the default edition
     * alone, without its flags and names, its chapters keeping only the titles in ISO 639-2 languages (and their
     * {@link Chapter#title()} when none is left) and no skip type.
     *
     * @param editions the editions, in order
     * @return the WebM editions; empty without editions
     */
    public static List<ChapterEdition> webmEditions(List<ChapterEdition> editions) {
        var index = ChapterEdition.defaultIndex(editions);
        if (index < 0) {
            return List.of();
        }
        return List.of(ChapterEdition.of(webmChapters(editions.get(index).chapters())));
    }

    /**
     * Returns chapters keeping only the titles in ISO 639-2 languages, nested chapters included.
     *
     * @param chapters the chapters to filter
     * @return the filtered chapters
     */
    private static List<Chapter> webmChapters(List<Chapter> chapters) {
        var result = new ArrayList<Chapter>(chapters.size());
        for (var chapter : chapters) {
            var titles = new ArrayList<Chapter.Title>();
            for (var title : chapter.titles()) {
                if (isIso639(title.language())) {
                    titles.add(title);
                }
            }
            result.add(new Chapter(chapter.startMicros(), chapter.endMicros(),
                    titles.isEmpty() ? chapter.title() : Optional.of(titles.getFirst().text()), titles,
                    webmChapters(chapter.children())));
        }
        return result;
    }

    /**
     * Encodes a {@code Chapters} element holding editions.
     *
     * <p>Edition and chapter identifiers count from 1 in file order. Every chapter stores its start and end, and its
     * skip type as {@code ChapterSkipType}; its titles become one {@code ChapterDisplay} each, an ISO 639-2 code as
     * {@code ChapLanguage} and any other language as {@code ChapLanguageBCP47} after a {@code ChapLanguage} of {@code
     * und}, and a chapter with a title but no localized titles gets a display in the undetermined language. An
     * edition's names become {@code EditionDisplay} elements. A WebM file stores the {@linkplain #webmEditions WebM
     * form} of the editions, without {@code EditionUID}.
     *
     * @param editions the editions, in order
     * @param webm whether the element is for a WebM file
     * @return the element, or an empty array without chapters
     */
    public static byte[] encodeEditions(List<ChapterEdition> editions, boolean webm) {
        if (webm) {
            editions = webmEditions(editions);
        }
        var any = false;
        for (var edition : editions) {
            any |= !edition.chapters().isEmpty();
        }
        if (!any) {
            return new byte[0];
        }
        var out = new ByteWriter(256);
        var chapterUid = new long[]{1};
        for (var index = 0; index < editions.size(); index++) {
            var edition = editions.get(index);
            if (edition.chapters().isEmpty()) {
                continue;
            }
            var entry = new ByteWriter(64 + edition.chapters().size() * 64);
            if (!webm) {
                Ebml.unsigned(entry, EbmlIds.EDITION_UID, index + 1L);
            }
            if (edition.defaultEdition()) {
                Ebml.unsigned(entry, EbmlIds.EDITION_FLAG_DEFAULT, 1);
            }
            if (edition.ordered()) {
                Ebml.unsigned(entry, EbmlIds.EDITION_FLAG_ORDERED, 1);
            }
            for (var name : edition.names()) {
                var display = new ByteWriter(32);
                Ebml.string(display, EbmlIds.EDITION_STRING, name.text());
                Ebml.string(display, EbmlIds.EDITION_LANGUAGE_IETF, name.language());
                Ebml.element(entry, EbmlIds.EDITION_DISPLAY, display.toByteArray());
            }
            for (var chapter : edition.chapters()) {
                encodeAtom(entry, chapter, chapterUid);
            }
            Ebml.element(out, EbmlIds.EDITION_ENTRY, entry.toByteArray());
        }
        return Ebml.element(EbmlIds.CHAPTERS, out.toByteArray());
    }

    /**
     * Encodes a {@code ChapterAtom} and its nested chapters.
     *
     * @param out the destination
     * @param chapter the chapter to encode
     * @param uid the next chapter identifier, in its first element
     */
    private static void encodeAtom(ByteWriter out, Chapter chapter, long[] uid) {
        var atom = new ByteWriter(64);
        Ebml.unsigned(atom, EbmlIds.CHAPTER_UID, uid[0]++);
        Ebml.unsigned(atom, EbmlIds.CHAPTER_TIME_START, chapter.startMicros() * 1000);
        Ebml.unsigned(atom, EbmlIds.CHAPTER_TIME_END, chapter.endMicros() * 1000);
        if (chapter.skipType().isPresent()) {
            Ebml.unsigned(atom, EbmlIds.CHAPTER_SKIP_TYPE, chapter.skipType().get().value());
        }
        var titles = chapter.titles();
        if (titles.isEmpty() && chapter.title().isPresent()) {
            titles = List.of(new Chapter.Title(chapter.title().get(), "und"));
        }
        for (var title : titles) {
            var display = new ByteWriter(32);
            Ebml.string(display, EbmlIds.CHAP_STRING, title.text());
            var language = title.language();
            if (isIso639(language)) {
                Ebml.string(display, EbmlIds.CHAP_LANGUAGE, language);
            } else {
                Ebml.string(display, EbmlIds.CHAP_LANGUAGE, "und");
                Ebml.string(display, EbmlIds.CHAP_LANGUAGE_BCP47, language);
            }
            Ebml.element(atom, EbmlIds.CHAPTER_DISPLAY, display.toByteArray());
        }
        for (var child : chapter.children()) {
            encodeAtom(atom, child, uid);
        }
        Ebml.element(out, EbmlIds.CHAPTER_ATOM, atom.toByteArray());
    }

    /**
     * {@return whether a text is not blank and printable ASCII, the form of a media type}
     *
     * @param text the text to test
     */
    private static boolean isPrintableAscii(String text) {
        if (text.isBlank()) {
            return false;
        }
        for (var index = 0; index < text.length(); index++) {
            var c = text.charAt(index);
            if (c < 0x20 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }

    /**
     * {@return whether a language is three lower-case ASCII letters, the form of an ISO 639-2 code}
     *
     * @param language the language to test
     */
    private static boolean isIso639(String language) {
        if (language.length() != 3) {
            return false;
        }
        for (var index = 0; index < 3; index++) {
            var c = language.charAt(index);
            if (c < 'a' || c > 'z') {
                return false;
            }
        }
        return true;
    }

    /**
     * Decodes the attachments: those whose media type is an image as pictures, the others as attachments.
     *
     * @param data the bytes
     * @param attachments the {@code Attachments} element
     * @param pictures receives the pictures
     * @param files receives the other attachments
     * @param opaque receives the {@code AttachedFile} elements without a file name, data or a printable ASCII
     * media type, each
     * complete, or {@code null} to skip them
     * @param limits the bounds of the elements
     */
    public static void decodeAttachments(byte[] data, Ebml.Element attachments, List<AttachedPicture> pictures,
                                         List<Attachment> files, List<byte[]> opaque, MediaLimits limits)
            throws MediaException.LimitExceeded {
        for (var file : Ebml.children(data, attachments.data(), attachments.end(), limits)) {
            if (file.id() != EbmlIds.ATTACHED_FILE) {
                continue;
            }
            var fields = Ebml.children(data, file.data(), file.end(), limits);
            var mediaType = Ebml.find(fields, EbmlIds.FILE_MEDIA_TYPE);
            var content = Ebml.find(fields, EbmlIds.FILE_DATA);
            var name = Ebml.find(fields, EbmlIds.FILE_NAME);
            var description = Ebml.find(fields, EbmlIds.FILE_DESCRIPTION);
            var type = mediaType != null ? Ebml.string(data, mediaType) : "";
            var fileName = name != null ? Ebml.string(data, name) : "";
            var text = description != null ? Ebml.string(data, description) : "";
            if (content != null && type.toLowerCase(Locale.ROOT).startsWith("image/")) {
                var lowerName = fileName.toLowerCase(Locale.ROOT);
                var kind = lowerName.startsWith("cover") || lowerName.startsWith("small_cover")
                        ? AttachedPicture.Type.FRONT_COVER : typeOf(lowerName);
                pictures.add(AttachedPicture.of(kind, type.toLowerCase(Locale.ROOT), text,
                        Arrays.copyOfRange(data, content.data(), content.end())));
            } else if (content != null && !fileName.isBlank() && isPrintableAscii(type)) {
                files.add(Attachment.of(fileName, type, text, Arrays.copyOfRange(data, content.data(), content.end())));
            } else if (opaque != null) {
                opaque.add(Arrays.copyOfRange(data, file.offset(), file.end()));
            }
        }
    }

    /**
     * Recognizes the picture type a file name written by {@link #encodeAttachments} encodes.
     *
     * @param fileName the lower-case file name
     * @return the type, {@link AttachedPicture.Type#OTHER} by default
     */
    private static AttachedPicture.Type typeOf(String fileName) {
        for (var type : AttachedPicture.Type.values()) {
            if (fileName.startsWith(type.name().toLowerCase(Locale.ROOT) + ".")
                    || fileName.startsWith(type.name().toLowerCase(Locale.ROOT) + "_")) {
                return type;
            }
        }
        return AttachedPicture.Type.OTHER;
    }

    /**
     * Encodes an {@code Attachments} element: the opaque attachments, the pictures, then the other attachments.
     *
     * <p>The first front cover is named {@code cover.<ext>}; other pictures are named after their
     * type and position, such as {@code back_cover_2.png}. File identifiers are derived from the
     * position and content, so encoding the same files twice gives the same bytes.
     *
     * @param pictures the pictures to attach
     * @param files the other attachments
     * @param opaque the opaque {@code AttachedFile} elements to keep
     * @return the element, or an empty array when there is nothing to write
     */
    public static byte[] encodeAttachments(List<AttachedPicture> pictures, List<Attachment> files,
                                           List<byte[]> opaque) {
        if (pictures.isEmpty() && files.isEmpty() && opaque.isEmpty()) {
            return new byte[0];
        }
        var out = new ByteWriter(4096);
        for (var file : opaque) {
            out.bytes(file);
        }
        var coverWritten = false;
        for (var index = 0; index < pictures.size(); index++) {
            var picture = pictures.get(index);
            var extension = TagIo.extension(picture);
            String name;
            if (picture.type() == AttachedPicture.Type.FRONT_COVER && !coverWritten) {
                name = "cover." + extension;
                coverWritten = true;
            } else {
                name = picture.type().name().toLowerCase(Locale.ROOT) + "_" + (index + 1) + "." + extension;
            }
            var mediaType = TagIo.mediaType(picture);
            if (mediaType.isEmpty()) {
                mediaType = picture.format().map(ImageFormat::mimeType).orElse("application/octet-stream");
            }
            attachedFile(out, name, mediaType, picture.description(), picture.data(), index);
        }
        for (var index = 0; index < files.size(); index++) {
            var file = files.get(index);
            attachedFile(out, file.fileName(), file.mediaType(), file.description(), file.data(),
                    pictures.size() + index);
        }
        return Ebml.element(EbmlIds.ATTACHMENTS, out.toByteArray());
    }

    /**
     * Encodes one {@code AttachedFile} element.
     *
     * @param out the destination
     * @param name the file name
     * @param mediaType the media type
     * @param description the description, empty for none
     * @param data the file bytes
     * @param index the position of the file among those written, which its identifier derives from
     */
    private static void attachedFile(ByteWriter out, String name, String mediaType, String description, byte[] data,
                                     int index) {
        var file = new ByteWriter(64 + data.length);
        if (!description.isEmpty()) {
            Ebml.string(file, EbmlIds.FILE_DESCRIPTION, description);
        }
        Ebml.string(file, EbmlIds.FILE_NAME, name);
        Ebml.element(file, EbmlIds.FILE_MEDIA_TYPE, mediaType.getBytes(StandardCharsets.US_ASCII));
        Ebml.element(file, EbmlIds.FILE_DATA, data);
        Ebml.unsigned(file, EbmlIds.FILE_UID, uid(index, data));
        Ebml.element(out, EbmlIds.ATTACHED_FILE, file.toByteArray());
    }

    /**
     * Derives a non-zero unique identifier for an attachment.
     *
     * @param index the position of the picture
     * @param data the picture data
     * @return the identifier
     */
    private static long uid(int index, byte[] data) {
        var hash = 0x9E3779B97F4A7C15L * (index + 1) ^ Arrays.hashCode(data);
        hash ^= hash >>> 31;
        hash *= 0xBF58476D1CE4E5B9L;
        hash ^= hash >>> 29;
        return hash == 0 ? index + 1L : hash;
    }

    /**
     * The targets of a {@code Tag} element.
     *
     * @param trackUid the first {@code TagTrackUID}, or 0 when the tag names no track
     * @param trackCount the number of tracks the tag names
     * @param otherUid whether the tag names an edition, a chapter or an attachment
     * @param typeValue the {@code TargetTypeValue}, {@value #DEFAULT_TYPE_VALUE} unless declared
     */
    public record Targets(long trackUid, int trackCount, boolean otherUid, long typeValue) {
        /**
         * The target type value of an album, movie or episode, the default level.
         */
        public static final long DEFAULT_TYPE_VALUE = 50;

        /**
         * {@return whether the tag applies to the whole segment: it names no track, edition, chapter
         * or attachment, a unique identifier of 0 meaning all of them}
         */
        public boolean global() {
            return trackUid == 0 && !otherUid;
        }

        /**
         * {@return whether the tag applies to one track only: it names exactly one track and no edition, chapter or
         * attachment}
         */
        public boolean singleTrack() {
            return trackCount == 1 && !otherUid;
        }
    }
}
