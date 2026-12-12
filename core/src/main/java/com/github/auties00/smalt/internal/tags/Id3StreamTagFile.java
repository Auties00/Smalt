package com.github.auties00.smalt.internal.tags;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.AttachedPicture;
import com.github.auties00.smalt.container.Attachment;
import com.github.auties00.smalt.container.Chapter;
import com.github.auties00.smalt.container.mpeg.internal.TrailingTags;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.edit.EditPlan;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.TagWriteOptions;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Edits the tags of a raw frame stream, MP3, ADTS or AC-3: ID3v2 tags at the start, and after the
 * audio any of an appended ID3v2.4 tag, an APE tag, Lyrics3 blocks and an ID3v1 tag.
 *
 * <p>Consecutive ID3v2 tags at the start are read as one region; the first tag provides the
 * pictures, chapters and opaque frames, and later tags only add text keys the first lacks. The tags
 * found after them, through the {@code SEEK} frame of a leading tag or by the footer of a tag
 * appended after the audio, follow ID3v2.4 section 5 in file order: each discards the ID3v2
 * content read before it, unless its extended header flags it as an update, in which case it
 * replaces the values of the keys it holds and, when it holds any, the pictures and the chapters.
 * The APE tag, the Lyrics3 blocks ({@link Lyrics3Tag}) and then the ID3v1 tag, its title, artist and album
 * continued and its genre replaced by an enhanced {@code TAG+} block before it, add the keys still missing, and
 * the APE cover art counts when no ID3v2 tag holds a picture.
 *
 * <p>The rewrite replaces the leading region with one tag, padded to the region's size when it
 * fits so the audio does not move, and drops the tags a {@code SEEK} frame or a footer located,
 * whose content the new tag carries. The APE and ID3v1 tags follow their
 * {@link TagWriteOptions} modes; a written ID3v1 tag is preceded by a {@code TAG+} block when
 * the file had one or a title, artist, album or genre needs it ({@link Id3v1Tag#encodeEnhanced}). Each Lyrics3
 * block is rewritten in place with the new values of its fields, as {@link Lyrics3Tag#encode} describes, and
 * dropped when it would store nothing; a Lyrics3v1 block is also dropped when no ID3v1 tag is written after it,
 * since such a block is defined only before one.
 *
 * @implNote This implementation writes the trailing tags kept or rewritten as literal bytes, so an
 * edit whose leading tag fits its region stays in place even when the trailing tags change size.
 */
final class Id3StreamTagFile implements TagFile {
    /**
     * The largest number of consecutive ID3v2 tags read at the start.
     */
    private static final int MAX_TAGS = 64;

    /**
     * The source.
     */
    private final MediaSource source;

    /**
     * The resource bounds.
     */
    private final MediaLimits limits;

    /**
     * The ID3v2 tags at the start, in file order.
     */
    private final List<Id3v2Tag> tags;

    /**
     * The offset where the audio starts, after the leading tags.
     */
    private final long audioStart;

    /**
     * The offset where the audio ends and the trailing tags start.
     */
    private final long audioEnd;

    /**
     * The tags after the leading region, located by a {@code SEEK} frame or by their footer, in
     * file order.
     */
    private final List<Located> later;

    /**
     * The trailing tags, in file order.
     */
    private final List<TrailingTags.Region> trailing;

    /**
     * The APE tag, or {@code null}.
     */
    private final ApeTag ape;

    /**
     * The ID3v1 tag, or {@code null}.
     */
    private final byte[] id3v1;

    /**
     * The enhanced {@code TAG+} block before the ID3v1 tag, or {@code null}.
     */
    private final byte[] enhanced;

    /**
     * The Lyrics3 blocks, in file order.
     */
    private final List<Lyrics3Tag> lyrics;

    /**
     * Parses the tag structure of a stream.
     *
     * @param source the MP3, ADTS or AC-3 file; not closed
     * @param limits the resource bounds
     */
    Id3StreamTagFile(MediaSource source, MediaLimits limits) throws IOException, MediaException.Malformed,
            MediaException.LimitExceeded, InterruptedException {
        this.source = source;
        this.limits = limits;
        var size = source.size();
        var parsed = new ArrayList<Id3v2Tag>();
        var ends = new ArrayList<Long>();
        var position = 0L;
        while (parsed.size() < MAX_TAGS && size - position >= Id3v2Tag.HEADER_SIZE) {
            var header = TagIo.read(source, position, Id3v2Tag.HEADER_SIZE, limits);
            var tagSize = Id3v2Tag.size(header, 0);
            if (tagSize < 0) {
                break;
            }
            var available = Math.min(tagSize, size - position);
            parsed.add(Id3v2Tag.parse(TagIo.read(source, position, available, limits), limits));
            position += available;
            ends.add(position);
        }
        this.tags = List.copyOf(parsed);
        this.audioStart = position;
        this.trailing = TrailingTags.regions(source, audioStart, size);
        this.audioEnd = trailing.isEmpty() ? size : trailing.getFirst().offset();
        var located = new ArrayList<Located>();
        ApeTag apeTag = null;
        byte[] v1 = null;
        byte[] plus = null;
        var blocks = new ArrayList<Lyrics3Tag>();
        for (var region : trailing) {
            switch (region.kind()) {
                case ID3V1 -> v1 = TagIo.read(source, region.offset(), region.length(), limits);
                case ID3V1_ENHANCED -> plus = TagIo.read(source, region.offset(), region.length(), limits);
                case LYRICS3 -> blocks.add(Lyrics3Tag.parse(TagIo.read(source, region.offset(), region.length(),
                        limits)));
                case APE -> {
                    if (apeTag == null) {
                        apeTag = ApeTag.parse(TagIo.read(source, region.offset(), region.length(), limits), limits);
                    }
                }
                case ID3V2 -> located.add(new Located(Id3v2Tag.parse(TagIo.read(source, region.offset(), region.length(),
                        limits), limits), region.offset(), region.length()));
                default -> {
                }
            }
        }
        for (var index = 0; index < tags.size(); index++) {
            if (tags.get(index).seekOffset() >= 0) {
                follow(ends.get(index) + tags.get(index).seekOffset(), located);
                break;
            }
        }
        located.sort((first, second) -> Long.compare(first.offset(), second.offset()));
        this.later = List.copyOf(located);
        this.ape = apeTag;
        this.id3v1 = v1;
        this.enhanced = plus;
        this.lyrics = List.copyOf(blocks);
    }

    /**
     * Adds the tags a chain of {@code SEEK} frames leads to inside the audio, as
     * {@link TrailingTags#seekRegions(TrailingTags.Tail, long, long, long)} finds them between the
     * leading region and the trailing tags.
     *
     * @param target the offset the first {@code SEEK} frame points at
     * @param located the located tags, which receives the new ones
     */
    private void follow(long target, List<Located> located) throws IOException, MediaException.Malformed,
            MediaException.LimitExceeded, InterruptedException {
        var regions = TrailingTags.seekRegions(new TrailingTags.Tail(source, audioStart), target, audioStart, audioEnd);
        for (var region : regions) {
            located.add(new Located(Id3v2Tag.parse(TagIo.read(source, region.offset(), region.length(), limits), limits),
                    region.offset(), region.length()));
        }
    }

    @Override
    public MediaTags read() throws MediaException.Malformed, MediaException.LimitExceeded {
        var builder = MediaTags.builder();
        var keys = new HashSet<String>();
        List<AttachedPicture> pictures = List.of();
        List<Attachment> attachments = List.of();
        List<Chapter> chapters = List.of();
        for (var index = 0; index < tags.size(); index++) {
            var content = tags.get(index).decode();
            addMissing(builder, keys, content.entries(), index == 0);
            if (index == 0) {
                pictures = content.pictures();
                attachments = content.attachments();
                chapters = content.chapters();
            }
        }
        var xmp = xmpContent();
        if (xmp != null) {
            builder.xmp(xmp.xmp());
        }
        for (var tag : later) {
            var content = tag.tag().decode();
            if (tag.tag().isUpdate()) {
                var grouped = new LinkedHashMap<String, List<String>>();
                for (var entry : content.entries()) {
                    grouped.computeIfAbsent(entry.key(), _ -> new ArrayList<>()).add(entry.value());
                }
                for (var group : grouped.entrySet()) {
                    keys.add(group.getKey().toLowerCase(Locale.ROOT));
                    builder.set(group.getKey(), group.getValue().toArray(String[]::new));
                }
                if (!content.pictures().isEmpty()) {
                    pictures = content.pictures();
                }
                if (!content.attachments().isEmpty()) {
                    attachments = content.attachments();
                }
                if (!content.chapters().isEmpty()) {
                    chapters = content.chapters();
                }
            } else {
                builder.clearEntries();
                keys.clear();
                addMissing(builder, keys, content.entries(), true);
                pictures = content.pictures();
                attachments = content.attachments();
                chapters = content.chapters();
            }
        }
        if (ape != null) {
            var content = ape.decode();
            addMissing(builder, keys, content.entries(), false);
            if (pictures.isEmpty()) {
                pictures = content.pictures();
            }
        }
        for (var block : lyrics) {
            addMissing(builder, keys, block.entries(), false);
        }
        if (id3v1 != null) {
            addMissing(builder, keys, Id3v1Tag.parse(id3v1, 0, enhanced), false);
        }
        return builder.pictures(pictures).attachments(attachments).chapters(chapters).build();
    }

    /**
     * Returns the decoded tag whose XMP packet the file presents: that of the first leading tag, replaced by the packet
     * of each later tag that replaces the tags before it or, as an update, holds one.
     *
     * @return the content holding the packet, or {@code null} when the file presents none
     */
    private Id3v2Tag.Content xmpContent() throws MediaException.Malformed, MediaException.LimitExceeded {
        Id3v2Tag.Content result = null;
        if (!tags.isEmpty() && tags.getFirst().decode().xmp() != null) {
            result = tags.getFirst().decode();
        }
        for (var tag : later) {
            var content = tag.tag().decode();
            if (content.xmp() != null || !tag.tag().isUpdate()) {
                result = content.xmp() != null ? content : null;
            }
        }
        return result;
    }

    /**
     * Adds the entries whose key was not read before, or every entry.
     *
     * @param builder the tags being read
     * @param keys the lower-case keys read so far, which receives the keys added
     * @param entries the entries of one tag
     * @param all whether every entry is added
     */
    private static void addMissing(MediaTags.Builder builder, Set<String> keys, List<MediaTags.Entry> entries,
                                   boolean all) {
        var added = new HashSet<String>();
        for (var entry : entries) {
            var key = entry.key().toLowerCase(Locale.ROOT);
            if (all || !keys.contains(key)) {
                builder.add(entry.key(), entry.value());
                added.add(key);
            }
        }
        keys.addAll(added);
    }

    @Override
    public EditPlan plan(MediaTags newTags, TagWriteOptions options)
            throws MediaException.Malformed, MediaException.LimitExceeded, MediaException.CapacityExceeded {
        var plan = EditPlan.builder();
        var major = major(options);
        var content = tags.isEmpty() ? null : tags.getFirst().decode();
        var preserved = new ArrayList<Id3v2Tag.Frame>();
        if (options.preserveUnknown()) {
            if (content != null) {
                preserved.addAll(content.opaque());
            }
            for (var tag : later) {
                if (!tag.tag().isUpdate()) {
                    preserved.clear();
                }
                for (var frame : tag.tag().decode().opaque()) {
                    if (!contains(preserved, frame)) {
                        preserved.add(frame);
                    }
                }
            }
        }
        var chapterFrames = content != null && !content.chapterFrames().isEmpty()
                && content.chapters().equals(newTags.chapters()) && tags.getFirst().major() == major
                ? content.chapterFrames() : null;
        var xmp = xmpContent();
        var xmpFrame = xmp == null ? null : xmp.xmpFrame();
        // the carried-over frames may all be replaced by the new tags, so only the encoded frames tell whether a tag
        // is left to write
        var framesSize = MuxerTags.isId3Empty(newTags) && preserved.isEmpty() ? 0
                : Id3v2Tag.framesSize(newTags, preserved, chapterFrames, xmpFrame, major);
        if (framesSize > 0) {
            var minimal = framesSize + Id3v2Tag.HEADER_SIZE;
            var exact = audioStart > 0 && minimal <= audioStart ? audioStart : 0;
            plan.bytes(Id3v2Tag.encode(newTags, preserved, chapterFrames, xmpFrame, major, exact, options.padding()));
        }
        var position = audioStart;
        for (var tag : later) {
            if (tag.offset() >= position && tag.end() <= audioEnd) {
                plan.copy(position, tag.offset() - position);
                position = tag.end();
            }
        }
        plan.copy(position, audioEnd - position);
        var apeBytes = switch (options.apeMode()) {
            case REMOVE -> null;
            case UPDATE_EXISTING -> ape != null ? apeTag(newTags, options) : null;
            case ALWAYS -> apeTag(newTags, options);
        };
        var writeV1 = switch (options.id3v1Mode()) {
            case REMOVE -> false;
            case UPDATE_EXISTING -> id3v1 != null && Id3v1Tag.hasFields(newTags);
            case ALWAYS -> Id3v1Tag.hasFields(newTags);
        };
        var apeWritten = false;
        if (ape == null && apeBytes != null) {
            plan.bytes(apeBytes);
            apeWritten = true;
        }
        var lyricsIndex = 0;
        for (var region : trailing) {
            switch (region.kind()) {
                case APE -> {
                    if (!apeWritten && apeBytes != null) {
                        plan.bytes(apeBytes);
                    }
                    apeWritten = true;
                }
                case LYRICS3 -> {
                    var block = lyrics.get(lyricsIndex++);
                    var bytes = writeV1 || !block.isV1() ? block.encode(newTags, options.preserveUnknown()) : null;
                    if (bytes != null) {
                        plan.bytes(bytes);
                    }
                }
                default -> {
                }
            }
        }
        if (writeV1) {
            var plus = Id3v1Tag.encodeEnhanced(newTags, enhanced);
            if (plus != null) {
                plan.bytes(plus);
            }
            plan.bytes(Id3v1Tag.encode(newTags));
        }
        return plan.build();
    }

    /**
     * Encodes the APE tag that mirrors the new tags.
     *
     * @param newTags the tags to write
     * @param options the write options
     * @return the tag, or {@code null} when there is nothing to store
     */
    private byte[] apeTag(MediaTags newTags, TagWriteOptions options)
            throws MediaException.Malformed, MediaException.CapacityExceeded {
        var preserved = ape != null && options.preserveUnknown() ? ape.decode().opaque() : List.<ApeTag.Item>of();
        var bytes = ApeTag.encode(newTags, preserved);
        return bytes.length == 0 ? null : bytes;
    }

    /**
     * Returns whether a list holds a frame with the same identifier, flags and content.
     *
     * @param frames the frames searched
     * @param frame the frame to look for
     * @return {@code true} when an equal frame is present
     */
    private static boolean contains(List<Id3v2Tag.Frame> frames, Id3v2Tag.Frame frame) {
        for (var candidate : frames) {
            if (candidate.id().equals(frame.id()) && candidate.flags() == frame.flags()
                    && Arrays.equals(candidate.content(), frame.content())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Chooses the ID3v2 version to write.
     *
     * @param options the write options
     * @return 3 or 4
     */
    private int major(TagWriteOptions options) {
        if (options.id3Version().isPresent()) {
            return options.id3Version().get() == TagWriteOptions.Id3Version.V2_3 ? 3 : 4;
        }
        return !tags.isEmpty() && tags.getFirst().major() == 3 ? 3 : 4;
    }

    /**
     * Holds an ID3v2 tag found after the leading region.
     *
     * @param tag the parsed tag
     * @param offset the offset of its header
     * @param length its size, footer included
     */
    private record Located(Id3v2Tag tag, long offset, long length) {
        /**
         * {@return the offset of the first byte after the tag}
         */
        long end() {
            return offset + length;
        }
    }
}
