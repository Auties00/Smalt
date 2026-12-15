package com.github.auties00.smalt.internal.tags;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.AttachedPicture;
import com.github.auties00.smalt.container.Chapter;
import com.github.auties00.smalt.container.mpeg.internal.TrailingTags;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.io.ByteWriter;
import com.github.auties00.smalt.internal.edit.EditPlan;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.TagWriteOptions;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Edits the metadata blocks of a native FLAC file.
 *
 * <p>The file is an optional ID3v2 prefix, the {@code fLaC} marker, metadata blocks (each a
 * four-byte header: a last-block flag, a seven-bit type and a 24-bit length) and the audio
 * frames. The rewrite keeps {@code STREAMINFO} and {@code SEEKTABLE} (whose offsets are relative
 * to the first frame and so survive any metadata change), keeps {@code APPLICATION} and unknown
 * blocks when unknown items are preserved, and replaces {@code VORBIS_COMMENT}, {@code PICTURE}
 * and {@code PADDING}. The chapters are the {@code CHAPTERxxx} comments or, without any, the
 * tracks of the {@code CUESHEET} block ({@link FlacCuesheet}); the {@code CUESHEET} is kept while
 * the chapters do not change, and is otherwise replaced by one built from the new chapters
 * (removed without chapters), which are also written as comments. When the new blocks fit the space
 * of the old ones, a padding block fills the rest and the frames do not move.
 *
 * <p>The other tags are read after the metadata blocks and add the keys the Vorbis comments lack: the ID3v2
 * tags before the marker and those appended after the frames, in file order, then an APE tag, the Lyrics3 blocks
 * ({@link Lyrics3Tag}) and an ID3v1 tag (with the enhanced {@code TAG+} block before it); the pictures of the
 * first ID3v2 tag holding any, and else the APE cover art, count when there is no {@code PICTURE} block. A rewrite
 * drops the ID3v2 tags, which FLAC does not define and whose fields and pictures the new metadata blocks carry; the
 * APE and ID3v1 tags follow their {@link TagWriteOptions} modes, a written ID3v1 tag being preceded by a
 * {@code TAG+} block when the file had one or a field needs it, and each Lyrics3 block is rewritten with the new
 * values of its fields, dropped when it would store nothing (a Lyrics3v1 block also when no ID3v1 tag follows it).
 */
final class FlacTagFile implements TagFile {
    /**
     * The {@code STREAMINFO} block type.
     */
    private static final int STREAMINFO = 0;

    /**
     * The {@code PADDING} block type.
     */
    private static final int PADDING = 1;

    /**
     * The {@code SEEKTABLE} block type.
     */
    private static final int SEEKTABLE = 3;

    /**
     * The {@code VORBIS_COMMENT} block type.
     */
    private static final int VORBIS_COMMENT = 4;

    /**
     * The {@code CUESHEET} block type.
     */
    private static final int CUESHEET = 5;

    /**
     * The {@code PICTURE} block type.
     */
    private static final int PICTURE = 6;

    /**
     * The largest block body, bounded by its 24-bit length field.
     */
    private static final int MAX_BLOCK = (1 << 24) - 1;

    /**
     * The offset of the {@code fLaC} marker.
     */
    private final long markerOffset;

    /**
     * The offset of the first audio frame.
     */
    private final long audioStart;

    /**
     * The metadata blocks in file order.
     */
    private final List<Block> blocks;

    /**
     * The source.
     */
    private final MediaSource source;

    /**
     * The resource bounds.
     */
    private final MediaLimits limits;

    /**
     * The offset where the frames end and the trailing tags start.
     */
    private final long audioEnd;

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
     * The ID3v2 tags before the marker and those appended after the frames, in file order.
     */
    private final List<Id3v2Tag> id3v2;

    /**
     * Parses the metadata blocks.
     *
     * @param source the FLAC file; not closed
     * @param limits the resource bounds
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the marker or the first block is missing, or a block runs past the end of the
     * file
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    FlacTagFile(MediaSource source, MediaLimits limits) throws IOException, MediaException.Malformed,
            MediaException.LimitExceeded, InterruptedException {
        var size = source.size();
        this.source = source;
        this.limits = limits;
        var position = 0L;
        var leading = new ArrayList<Id3v2Tag>();
        for (var count = 0; count < 64 && size - position >= Id3v2Tag.HEADER_SIZE; count++) {
            var header = TagIo.read(source, position, Id3v2Tag.HEADER_SIZE, limits);
            var tagSize = Id3v2Tag.size(header, 0);
            if (tagSize < 0) {
                break;
            }
            if (tagSize <= size - position) {
                addId3v2(leading, TagIo.read(source, position, tagSize, limits), limits);
            }
            position += tagSize;
        }
        if (position + 8 > size || !TagIo.matches(TagIo.read(source, position, 4, limits), 0, "fLaC")) {
            throw new MediaException.Malformed("FLAC marker missing at offset " + position);
        }
        this.markerOffset = position;
        position += 4;
        var parsed = new ArrayList<Block>();
        var last = false;
        while (!last) {
            LimitChecks.checkEntries(limits, parsed.size() + 1L, "FLAC metadata blocks");
            if (size - position < 4) {
                throw new MediaException.Malformed("FLAC metadata block header truncated at offset " + position);
            }
            var header = TagIo.read(source, position, 4, limits);
            last = (header[0] & 0x80) != 0;
            var type = header[0] & 0x7F;
            var length = ByteArrays.u24be(header, 1);
            if (type == 127) {
                throw new MediaException.Malformed("invalid FLAC metadata block type 127");
            }
            if (length > size - position - 4) {
                throw new MediaException.Malformed("FLAC metadata block of " + length + " bytes runs past the file");
            }
            var body = type == PADDING ? null : TagIo.read(source, position + 4, length, limits);
            parsed.add(new Block(type, length, body));
            position += 4L + length;
        }
        if (parsed.isEmpty() || parsed.getFirst().type() != STREAMINFO || parsed.getFirst().length() < 34) {
            throw new MediaException.Malformed("FLAC file does not start with a STREAMINFO block");
        }
        this.blocks = List.copyOf(parsed);
        this.audioStart = position;
        this.trailing = TrailingTags.regions(source, audioStart, size);
        this.audioEnd = trailing.isEmpty() ? size : trailing.getFirst().offset();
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
                case ID3V2 -> addId3v2(leading, TagIo.read(source, region.offset(), region.length(), limits), limits);
                case APE -> {
                    if (apeTag == null) {
                        apeTag = ApeTag.parse(TagIo.read(source, region.offset(), region.length(), limits), limits);
                    }
                }
            }
        }
        this.ape = apeTag;
        this.id3v1 = v1;
        this.enhanced = plus;
        this.lyrics = List.copyOf(blocks);
        this.id3v2 = List.copyOf(leading);
    }

    /**
     * Parses an ID3v2 tag, skipping one whose frames are corrupt: FLAC does not define the tag, so its damage
     * leaves the native metadata readable.
     *
     * @param tags receives the parsed tag
     * @param bytes the whole tag
     * @param limits the resource bounds
     */
    private static void addId3v2(List<Id3v2Tag> tags, byte[] bytes, MediaLimits limits)
            throws MediaException.LimitExceeded {
        try {
            tags.add(Id3v2Tag.parse(bytes, limits));
        } catch (MediaException.Malformed ignored) {
            // the tag is dropped by a rewrite like any other ID3v2 tag of the file
        }
    }

    @Override
    public MediaTags read() throws MediaException.Malformed, MediaException.LimitExceeded {
        var duration = durationMicros();
        MediaTags comments = MediaTags.empty();
        for (var block : blocks) {
            if (block.type() == VORBIS_COMMENT) {
                var parsed = VorbisComment.parse(block.body(), 0, block.body().length);
                comments = VorbisComment.decode(parsed.fields(), duration);
                break;
            }
        }
        var builder = comments.toBuilder();
        if (comments.chapters().isEmpty()) {
            builder.chapters(cuesheetChapters());
        }
        var pictures = new ArrayList<AttachedPicture>();
        for (var block : blocks) {
            if (block.type() == PICTURE) {
                var picture = FlacPicture.decode(block.body(), 0, block.body().length);
                if (picture != null) {
                    pictures.add(picture);
                }
            }
        }
        pictures.addAll(comments.pictures());
        var keys = new HashSet<String>();
        for (var entry : comments.entries()) {
            keys.add(entry.key().toLowerCase(Locale.ROOT));
        }
        for (var tag : id3v2) {
            var content = tag.decode();
            addMissing(builder, keys, content.entries());
            if (pictures.isEmpty()) {
                pictures.addAll(content.pictures());
            }
        }
        if (ape != null) {
            var content = ape.decode();
            addMissing(builder, keys, content.entries());
            if (pictures.isEmpty()) {
                pictures.addAll(content.pictures());
            }
        }
        for (var block : lyrics) {
            addMissing(builder, keys, block.entries());
        }
        if (id3v1 != null) {
            addMissing(builder, keys, Id3v1Tag.parse(id3v1, 0, enhanced));
        }
        return builder.pictures(pictures).build();
    }

    /**
     * Adds the entries whose key was not read before.
     *
     * @param builder the tags being read
     * @param keys the lower-case keys read so far, which receives the keys added
     * @param entries the entries of one tag
     */
    private static void addMissing(MediaTags.Builder builder, Set<String> keys, List<MediaTags.Entry> entries) {
        var added = new HashSet<String>();
        for (var entry : entries) {
            var key = entry.key().toLowerCase(Locale.ROOT);
            if (!keys.contains(key)) {
                builder.add(entry.key(), entry.value());
                added.add(key);
            }
        }
        keys.addAll(added);
    }

    /**
     * {@return the chapters of the first {@code CUESHEET} block, empty without one or when it is damaged}
     */
    private List<Chapter> cuesheetChapters() {
        for (var block : blocks) {
            if (block.type() == CUESHEET) {
                try {
                    return FlacCuesheet.decode(block.body(), 0, block.body().length, sampleRate());
                } catch (MediaException.Malformed ignored) {
                    // a damaged cue sheet gives no chapters; the block is kept as it is
                    return List.of();
                }
            }
        }
        return List.of();
    }

    /**
     * {@return whether the {@code VORBIS_COMMENT} block holds chapters}
     */
    private boolean commentHasChapters() throws MediaException.Malformed {
        for (var block : blocks) {
            if (block.type() == VORBIS_COMMENT) {
                var parsed = VorbisComment.parse(block.body(), 0, block.body().length);
                return !VorbisComment.decode(parsed.fields(), durationMicros()).chapters().isEmpty();
            }
        }
        return false;
    }

    /**
     * {@return the sampling rate recorded in {@code STREAMINFO}, in hertz}
     */
    private int sampleRate() {
        return (ByteArrays.u24be(blocks.getFirst().body(), 10) >>> 4) & 0xFFFFF;
    }

    /**
     * {@return the number of samples recorded in {@code STREAMINFO}, 0 when unknown}
     */
    private long totalSamples() {
        var info = blocks.getFirst().body();
        return ((info[13] & 0x0FL) << 32) | ByteArrays.u32be(info, 14);
    }

    /**
     * {@return the duration recorded in {@code STREAMINFO}, in microseconds, or {@code -1} when the total is unknown}
     */
    private long durationMicros() {
        var info = blocks.getFirst().body();
        var rate = (ByteArrays.u24be(info, 10) >>> 4) & 0xFFFFF;
        var samples = ((info[13] & 0x0FL) << 32) | ByteArrays.u32be(info, 14);
        if (rate == 0 || samples == 0) {
            return -1;
        }
        return samples * 1_000_000L / rate;
    }

    @Override
    public EditPlan plan(MediaTags tags, TagWriteOptions options) throws IOException, MediaException.Malformed,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        var current = blockPictures();
        var vendor = VorbisComment.DEFAULT_VENDOR;
        var hadComment = false;
        for (var block : blocks) {
            if (block.type() == VORBIS_COMMENT) {
                vendor = VorbisComment.parse(block.body(), 0, block.body().length).vendor();
                hadComment = true;
                break;
            }
        }
        var commentTags = tags.toBuilder().pictures(List.of()).tracks(List.of()).build();
        // the comment is written without pictures, so the pictures it held move to PICTURE blocks
        var keepPictures = current.equals(tags.pictures()) && commentPictures().isEmpty();
        var read = read();
        var keepChapters = read.chapters().equals(tags.chapters());
        if (keepChapters && !commentHasChapters()) {
            commentTags = commentTags.toBuilder().chapters(List.of()).build();
        }
        var cuesheet = keepChapters ? null : FlacCuesheet.encode(tags.chapters(), sampleRate(), totalSamples());
        var out = new ByteWriter(4096);
        var pending = new ArrayList<Block>();
        for (var block : blocks) {
            switch (block.type()) {
                case STREAMINFO, SEEKTABLE -> pending.add(block);
                case VORBIS_COMMENT, PADDING -> {
                }
                case PICTURE -> {
                    if (keepPictures) {
                        pending.add(block);
                    }
                }
                case CUESHEET -> {
                    if (keepChapters) {
                        pending.add(block);
                    }
                }
                default -> {
                    if (options.preserveUnknown()) {
                        pending.add(block);
                    }
                }
            }
        }
        var insertAt = 1;
        while (insertAt < pending.size() && pending.get(insertAt).type() == SEEKTABLE) {
            insertAt++;
        }
        if (cuesheet != null) {
            pending.add(insertAt, new Block(CUESHEET, cuesheet.length, cuesheet));
        }
        if (hadComment || !commentTags.isEmpty()) {
            var comment = VorbisComment.encode(vendor, commentTags, false);
            pending.add(insertAt, new Block(VORBIS_COMMENT, comment.length, comment));
        }
        if (!keepPictures) {
            for (var picture : tags.pictures()) {
                var body = FlacPicture.encode(picture);
                pending.add(new Block(PICTURE, body.length, body));
            }
        }
        for (var block : pending) {
            if (block.length() > MAX_BLOCK) {
                throw new MediaException.CapacityExceeded("FLAC metadata block of " + block.length()
                        + " bytes exceeds the 16 MiB a block can hold");
            }
        }
        var size = 0L;
        for (var block : pending) {
            size += 4L + block.length();
        }
        var available = audioStart - markerOffset - 4;
        long padding;
        if (size == available) {
            padding = -1;
        } else if (size + 4 <= available) {
            padding = available - size - 4;
        } else {
            padding = options.padding() > 0 ? Math.min(MAX_BLOCK, options.padding()) : -1;
        }
        for (var index = 0; index < pending.size(); index++) {
            var block = pending.get(index);
            var last = index == pending.size() - 1 && padding < 0;
            writeHeader(out, block.type(), block.length(), last);
            out.bytes(block.body());
        }
        if (padding >= 0) {
            var remaining = padding + 4;
            while (remaining > 0) {
                var body = Math.min(MAX_BLOCK, remaining - 4);
                var leftover = remaining - 4 - body;
                if (leftover > 0 && leftover < 4) {
                    body -= 4;
                    leftover += 4;
                }
                writeHeader(out, PADDING, (int) body, leftover == 0);
                out.zeros((int) body);
                remaining = leftover;
            }
        }
        var plan = EditPlan.builder()
                .copy(markerOffset, 4)
                .bytes(out.toByteArray())
                .copy(audioStart, audioEnd - audioStart);
        writeTrailing(plan, tags, options);
        return plan.build();
    }

    /**
     * {@return the pictures the Vorbis comment holds, as {@code METADATA_BLOCK_PICTURE} or legacy {@code COVERART}
     * fields}
     */
    private List<AttachedPicture> commentPictures() throws MediaException.Malformed {
        for (var block : blocks) {
            if (block.type() == VORBIS_COMMENT) {
                return VorbisComment.decode(VorbisComment.parse(block.body(), 0, block.body().length).fields(), -1)
                        .pictures();
            }
        }
        return List.of();
    }

    /**
     * {@return the pictures of the {@code PICTURE} blocks and the Vorbis comments, whose blocks a rewrite keeps
     * unchanged when the new tags hold the same pictures and the comment none}
     */
    private List<AttachedPicture> blockPictures() throws MediaException.Malformed {
        var pictures = new ArrayList<AttachedPicture>();
        for (var block : blocks) {
            if (block.type() == PICTURE) {
                var picture = FlacPicture.decode(block.body(), 0, block.body().length);
                if (picture != null) {
                    pictures.add(picture);
                }
            }
        }
        pictures.addAll(commentPictures());
        return pictures;
    }

    /**
     * Plans the tags after the frames: the APE and ID3v1 tags by their modes, the ID3v1 tag after a {@code TAG+}
     * block when one is needed, the Lyrics3 blocks rewritten (a Lyrics3v1 block dropped when no ID3v1 tag follows
     * it), and no appended ID3v2 tag.
     *
     * @param plan the plan, positioned after the frames
     * @param tags the tags to write
     * @param options the write options
     */
    private void writeTrailing(EditPlan.Builder plan, MediaTags tags, TagWriteOptions options)
            throws MediaException.Malformed, MediaException.CapacityExceeded {
        var preserved = ape != null && options.preserveUnknown() ? ape.decode().opaque() : List.<ApeTag.Item>of();
        var apeBytes = switch (options.apeMode()) {
            case REMOVE -> null;
            case UPDATE_EXISTING -> ape != null ? ApeTag.encode(tags, preserved) : null;
            case ALWAYS -> ApeTag.encode(tags, preserved);
        };
        if (apeBytes != null && apeBytes.length == 0) {
            apeBytes = null;
        }
        var writeV1 = switch (options.id3v1Mode()) {
            case REMOVE -> false;
            case UPDATE_EXISTING -> id3v1 != null && Id3v1Tag.hasFields(tags);
            case ALWAYS -> Id3v1Tag.hasFields(tags);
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
                    var bytes = writeV1 || !block.isV1() ? block.encode(tags, options.preserveUnknown()) : null;
                    if (bytes != null) {
                        plan.bytes(bytes);
                    }
                }
                default -> {
                }
            }
        }
        if (writeV1) {
            var plus = Id3v1Tag.encodeEnhanced(tags, enhanced);
            if (plus != null) {
                plan.bytes(plus);
            }
            plan.bytes(Id3v1Tag.encode(tags));
        }
    }

    /**
     * Writes a metadata block header.
     *
     * @param out the destination
     * @param type the block type
     * @param length the body length
     * @param last whether the block is the last metadata block
     */
    private static void writeHeader(ByteWriter out, int type, int length, boolean last) {
        out.u8((last ? 0x80 : 0) | type);
        out.u24be(length);
    }

    /**
     * Holds one metadata block.
     *
     * @param type the block type
     * @param length the body length
     * @param body the body, or {@code null} for padding
     */
    private record Block(int type, int length, byte[] body) {
    }
}
