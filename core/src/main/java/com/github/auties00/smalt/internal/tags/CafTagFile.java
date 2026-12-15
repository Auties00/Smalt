package com.github.auties00.smalt.internal.tags;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.edit.EditPlan;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.io.ByteWriter;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.metadata.TagWriteOptions;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Edits the {@code info} chunk of a Core Audio Format file.
 *
 * <p>The file is the {@code caff} header (a four-character type, a 16-bit version 1 and 16-bit flags) and chunks of
 * a four-character type and a signed 64-bit big-endian size, the {@code desc} chunk first; a {@code data} chunk of
 * size {@code -1} runs to the end of the file and is the last. The {@code info} chunk is a 32-bit count of entries
 * followed by that many pairs of NUL-terminated UTF-8 strings, a key and its value. The keys Apple's Core Audio
 * Format Specification defines for standard tags are read as those tags ({@code title}, {@code artist},
 * {@code album}, {@code track number}, {@code year} as the date, {@code composer}, {@code lyricist},
 * {@code genre}, {@code comments} as the comment, {@code copyright}, {@code encoding application} as the encoder
 * and {@code tempo} as the BPM); every other key, such as {@code recorded date}, {@code key signature} or
 * {@code source encoder}, is read under its own name. An empty key or value is skipped, and the entries of
 * every {@code info} chunk are read.
 *
 * <p>A write stores the tags as one {@code info} chunk, a key that repeats keeping its first value. When it fits
 * the space of the old {@code info} chunks and the {@code free} chunks that follow them, it is written there with a
 * {@code free} chunk filling the rest, so the audio does not move; otherwise the file is rewritten with the
 * {@code info} chunk and, when {@link TagWriteOptions#padding()} asks for it, a {@code free} chunk before the
 * {@code data} chunk. No chunk holds an absolute offset, so every other chunk is copied unchanged.
 *
 * <p>Chapters are read from the {@code regn} chunk, or without regions from the {@code mark} chunk, as
 * {@link CafMarkers} describes, timed by the sampling rate of the {@code desc} chunk; a chapter without end ends at
 * the end of the audio, whose length the valid frames of the {@code pakt} chunk give, or the size of the
 * {@code data} chunk for packets of constant size. A write that changes the chapters rewrites the file without its
 * {@code mark}, {@code regn} and {@code strg} chunks, and with a {@code regn} chunk holding one region per top-level
 * chapter and a {@code strg} chunk holding their titles, after the {@code info} chunk. The format stores no pictures,
 * attachments, XMP packet or track tags, so a write holding any is refused.
 */
final class CafTagFile implements TagFile {
    /**
     * The size of the file header, in bytes.
     */
    private static final int FILE_HEADER = 8;

    /**
     * The size of a chunk header, in bytes.
     */
    private static final int CHUNK_HEADER = 12;

    /**
     * The largest {@code free} chunk written as zeros, in bytes.
     */
    private static final int MAX_ZEROED_FREE = 1 << 24;

    /**
     * The source.
     */
    private final MediaSource source;

    /**
     * The chunks, in file order.
     */
    private final List<Chunk> chunks;

    /**
     * The tags read.
     */
    private final MediaTags tags;

    /**
     * The sampling rate of the {@code desc} chunk, in frames per second.
     */
    private final double rate;

    /**
     * Parses the chunk structure.
     *
     * @param source the CAF file; not closed
     * @param limits the resource bounds
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the header or a chunk is corrupt
     * @throws MediaException.Unsupported.Feature if the file is not CAF version 1
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    CafTagFile(MediaSource source, MediaLimits limits) throws IOException, MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded, InterruptedException {
        this.source = source;
        var size = source.size();
        if (size < FILE_HEADER + CHUNK_HEADER) {
            throw new MediaException.Malformed("CAF file of " + size + " bytes is too small");
        }
        var header = TagIo.read(source, 0, FILE_HEADER, limits);
        if (!TagIo.matches(header, 0, "caff")) {
            throw new MediaException.Malformed("not a CAF file");
        }
        var version = ByteArrays.u16be(header, 4);
        if (version != 1) {
            throw new MediaException.Unsupported.Feature("caf version " + version, "CAF version " + version
                    + " is not supported");
        }
        var parsed = new ArrayList<Chunk>();
        var builder = MediaTags.builder();
        var rate = 0.0;
        var bytesPerPacket = 0L;
        var framesPerPacket = 0L;
        var validFrames = -1L;
        var dataBytes = -1L;
        byte[] markers = null;
        byte[] regions = null;
        byte[] strings = null;
        var position = (long) FILE_HEADER;
        while (size - position >= CHUNK_HEADER) {
            LimitChecks.checkEntries(limits, parsed.size() + 1L, "CAF chunks");
            var chunkHeader = TagIo.read(source, position, CHUNK_HEADER, limits);
            var type = new String(chunkHeader, 0, 4, StandardCharsets.ISO_8859_1);
            var bodySize = ByteArrays.i64be(chunkHeader, 4);
            if (parsed.isEmpty() && !type.equals("desc")) {
                throw new MediaException.Malformed("CAF file whose first chunk is not desc");
            }
            var available = size - position - CHUNK_HEADER;
            if (bodySize == -1 && type.equals("data")) {
                dataBytes = size - position - CHUNK_HEADER - 4;
                parsed.add(new Chunk(type, position, size - position, true));
                position = size;
                break;
            }
            if (bodySize < 0 || bodySize > available) {
                throw new MediaException.Malformed("CAF " + type + " chunk of " + bodySize + " bytes at offset "
                        + position + " runs past the end of the file");
            }
            var body = position + CHUNK_HEADER;
            switch (type) {
                case "info" -> decode(TagIo.read(source, body, bodySize, limits), builder);
                case "desc" -> {
                    if (bodySize >= 32 && rate == 0) {
                        var desc = TagIo.read(source, body, 32, limits);
                        rate = Double.longBitsToDouble(ByteArrays.i64be(desc, 0));
                        bytesPerPacket = ByteArrays.u32be(desc, 16);
                        framesPerPacket = ByteArrays.u32be(desc, 20);
                    }
                }
                case "pakt" -> {
                    if (bodySize >= 24 && validFrames < 0) {
                        validFrames = ByteArrays.i64be(TagIo.read(source, body, 16, limits), 8);
                    }
                }
                case "data" -> dataBytes = bodySize - 4;
                case "mark" -> markers = markers == null ? TagIo.read(source, body, bodySize, limits) : markers;
                case "regn" -> regions = regions == null ? TagIo.read(source, body, bodySize, limits) : regions;
                case "strg" -> strings = strings == null ? TagIo.read(source, body, bodySize, limits) : strings;
                default -> {
                }
            }
            parsed.add(new Chunk(type, position, CHUNK_HEADER + bodySize, false));
            position += CHUNK_HEADER + bodySize;
        }
        if (parsed.isEmpty()) {
            throw new MediaException.Malformed("CAF file without chunks");
        }
        this.chunks = List.copyOf(parsed);
        this.rate = rate;
        var frames = validFrames >= 0 ? validFrames : bytesPerPacket > 0 && framesPerPacket > 0 && dataBytes >= 0
                ? dataBytes / bytesPerPacket * framesPerPacket : -1;
        var duration = frames >= 0 && rate > 0 ? Math.round(frames * 1_000_000 / rate) : -1;
        this.tags = builder.chapters(CafMarkers.chapters(markers, regions, strings, rate, duration)).build();
    }

    /**
     * Decodes the entries of an {@code info} chunk.
     *
     * @param body the chunk body
     * @param builder receives the entries, in order
     */
    private static void decode(byte[] body, MediaTags.Builder builder) throws MediaException.Malformed {
        if (body.length < 4) {
            return;
        }
        var count = ByteArrays.u32be(body, 0);
        var offset = 4;
        for (var index = 0L; index < count; index++) {
            var keyEnd = terminator(body, offset);
            var valueEnd = keyEnd < 0 ? -1 : terminator(body, keyEnd + 1);
            if (valueEnd < 0) {
                return;
            }
            var key = new String(body, offset, keyEnd - offset, StandardCharsets.UTF_8);
            var value = new String(body, keyEnd + 1, valueEnd - keyEnd - 1, StandardCharsets.UTF_8);
            if (!key.isEmpty() && !value.isEmpty()) {
                TagEntries.add(builder, standardKey(key), value);
            }
            offset = valueEnd + 1;
        }
    }

    /**
     * Returns the index of the NUL byte that ends a string.
     *
     * @param data the bytes
     * @param offset the index of the first byte of the string
     * @return the index of the NUL byte, or {@code -1} when the string is not terminated
     */
    private static int terminator(byte[] data, int offset) {
        for (var index = offset; index < data.length; index++) {
            if (data[index] == 0) {
                return index;
            }
        }
        return -1;
    }

    /**
     * Returns the key a CAF {@code info} key is read under.
     *
     * @param key the CAF key
     * @return the key of the standard tag the CAF key stores, or the CAF key itself
     */
    static String standardKey(String key) {
        var tag = switch (key.toLowerCase(Locale.ROOT)) {
            case "title" -> StandardTag.TITLE;
            case "artist" -> StandardTag.ARTIST;
            case "album" -> StandardTag.ALBUM;
            case "track number" -> StandardTag.TRACK;
            case "year" -> StandardTag.DATE;
            case "composer" -> StandardTag.COMPOSER;
            case "lyricist" -> StandardTag.LYRICIST;
            case "genre" -> StandardTag.GENRE;
            case "comments" -> StandardTag.COMMENT;
            case "copyright" -> StandardTag.COPYRIGHT;
            case "encoding application" -> StandardTag.ENCODER;
            case "tempo" -> StandardTag.BPM;
            default -> null;
        };
        return tag == null ? key : tag.key();
    }

    /**
     * Returns the CAF key of a standard tag.
     *
     * @param tag the standard tag to name
     * @return the key the Core Audio Format Specification defines for it, or the tag's own key
     */
    private static String cafKey(StandardTag tag) {
        return switch (tag) {
            case TITLE -> "title";
            case ARTIST -> "artist";
            case ALBUM -> "album";
            case TRACK -> "track number";
            case DATE -> "year";
            case COMPOSER -> "composer";
            case LYRICIST -> "lyricist";
            case GENRE -> "genre";
            case COMMENT -> "comments";
            case COPYRIGHT -> "copyright";
            case ENCODER -> "encoding application";
            case BPM -> "tempo";
            default -> tag.key();
        };
    }

    /**
     * Encodes tags as the body of an {@code info} chunk.
     *
     * <p>Standard tags are stored under the keys the Core Audio Format Specification defines for them, as the class
     * description lists, and other tags under their own keys; a key that repeats keeps its first value, and empty
     * keys and values are skipped.
     *
     * @param tags the tags to encode
     * @return the body, or {@code null} when there is no entry to store
     */
    static byte[] infoBody(MediaTags tags) {
        var entries = new LinkedHashMap<String, String>();
        for (var entry : tags.entries()) {
            var key = StandardTag.fromName(entry.key()).map(CafTagFile::cafKey).orElse(entry.key());
            if (!key.isEmpty() && !entry.value().isEmpty()) {
                entries.putIfAbsent(key, entry.value().replace('\0', ' '));
            }
        }
        if (entries.isEmpty()) {
            return null;
        }
        var writer = new ByteWriter(256);
        writer.u32be(entries.size());
        for (var entry : entries.entrySet()) {
            writer.bytes(entry.getKey().replace('\0', ' ').getBytes(StandardCharsets.UTF_8));
            writer.u8(0);
            writer.bytes(entry.getValue().getBytes(StandardCharsets.UTF_8));
            writer.u8(0);
        }
        return writer.toByteArray();
    }

    @Override
    public MediaTags read() {
        return tags;
    }

    @Override
    public EditPlan plan(MediaTags newTags, TagWriteOptions options)
            throws MediaException.Malformed, MediaException.Unsupported.Feature {
        if (!newTags.pictures().isEmpty() || !newTags.attachments().isEmpty() || newTags.xmp().isPresent()
                || !newTags.tracks().isEmpty()) {
            throw new MediaException.Unsupported.Feature("caf", "CAF files store no pictures, attachments, XMP or track"
                    + " tags: only the text entries of the info chunk and chapters");
        }
        var body = infoBody(newTags);
        var info = body == null ? null : chunk("info", body);
        if (newTags.chapters().equals(tags.chapters())) {
            var inSlot = planSlot(info);
            return inSlot != null ? inSlot : planRewrite(info == null ? List.of() : List.of(info), Set.of("info"),
                    options);
        }
        if (!(rate > 0)) {
            throw new MediaException.Malformed("CAF file without a valid sampling rate cannot store chapters");
        }
        var inserted = new ArrayList<byte[]>();
        if (info != null) {
            inserted.add(info);
        }
        var chapters = newTags.chapters();
        if (!chapters.isEmpty()) {
            inserted.add(chunk("regn", CafMarkers.regionsBody(chapters, rate)));
            var strings = CafMarkers.stringsBody(chapters);
            if (strings != null) {
                inserted.add(chunk("strg", strings));
            }
        }
        return planRewrite(inserted, Set.of("info", "mark", "regn", "strg"), options);
    }

    /**
     * Plans an edit that writes the new chunk into the space of the first {@code info} chunk and the {@code info}
     * and {@code free} chunks that follow it, turning any other {@code info} chunk into a {@code free} chunk.
     *
     * @param info the new chunk, or {@code null} to store none
     * @return the plan, or {@code null} when the file has no {@code info} chunk or the new one does not fit
     */
    private EditPlan planSlot(byte[] info) {
        var first = -1;
        for (var index = 0; index < chunks.size(); index++) {
            if (chunks.get(index).type().equals("info")) {
                first = index;
                break;
            }
        }
        if (first < 0) {
            return null;
        }
        var end = first + 1;
        var length = chunks.get(first).total();
        while (end < chunks.size() && (chunks.get(end).type().equals("info") || chunks.get(end).type().equals("free"))) {
            length += chunks.get(end).total();
            end++;
        }
        var needed = info == null ? 0 : info.length;
        if (needed != length && needed + CHUNK_HEADER > length) {
            return null;
        }
        var plan = EditPlan.builder();
        var slotStart = chunks.get(first).offset();
        plan.copy(0, slotStart);
        if (info != null) {
            plan.bytes(info);
        }
        if (length > needed) {
            free(plan, slotStart + needed, length - needed);
        }
        var position = slotStart + length;
        for (var index = end; index < chunks.size(); index++) {
            var chunk = chunks.get(index);
            if (chunk.type().equals("info")) {
                plan.copy(position, chunk.offset() - position);
                free(plan, chunk.offset(), chunk.total());
                position = chunk.offset() + chunk.total();
            }
        }
        plan.copy(position, source.size() - position);
        return plan.build();
    }

    /**
     * Plans a rewrite without the old chunks of some types and with new chunks, followed by the requested padding,
     * before the {@code data} chunk, or at the end when the file has none.
     *
     * @param chunks the new chunks, in order; none to store none
     * @param dropped the types of the chunks left out
     * @param options the write options
     * @return the plan
     */
    private EditPlan planRewrite(List<byte[]> chunks, Set<String> dropped, TagWriteOptions options)
            throws MediaException.Malformed {
        var plan = EditPlan.builder();
        plan.copy(0, FILE_HEADER);
        var inserted = chunks.isEmpty();
        for (var chunk : this.chunks) {
            if (!inserted && chunk.type().equals("data")) {
                insert(plan, chunks, options);
                inserted = true;
            }
            if (!dropped.contains(chunk.type())) {
                plan.copy(chunk.offset(), chunk.total());
            }
        }
        var end = this.chunks.getLast().offset() + this.chunks.getLast().total();
        if (!inserted) {
            if (this.chunks.getLast().open()) {
                throw new MediaException.Malformed("CAF data chunk of unknown size is not the last chunk");
            }
            insert(plan, chunks, options);
        }
        plan.copy(end, source.size() - end);
        return plan.build();
    }

    /**
     * Writes the new chunks and the padding after them.
     *
     * @param plan receives the bytes
     * @param chunks the new chunks, in order
     * @param options the write options
     */
    private static void insert(EditPlan.Builder plan, List<byte[]> chunks, TagWriteOptions options) {
        for (var chunk : chunks) {
            plan.bytes(chunk);
        }
        if (options.padding() >= CHUNK_HEADER) {
            plan.bytes(chunk("free", new byte[options.padding() - CHUNK_HEADER]));
        }
    }

    /**
     * Builds a chunk.
     *
     * @param type the four-character type
     * @param body the chunk payload, without the header
     * @return the chunk, header included
     */
    private static byte[] chunk(String type, byte[] body) {
        var writer = new ByteWriter(CHUNK_HEADER + body.length);
        writer.fourCc(type);
        writer.u64be(body.length);
        writer.bytes(body);
        return writer.toByteArray();
    }

    /**
     * Writes a {@code free} chunk over a range of the file, so that the bytes after it stay where they are.
     *
     * <p>The body is zeros, which clears the old tags it covers, up to {@value #MAX_ZEROED_FREE} bytes; the body of
     * a larger range keeps the original bytes, which readers ignore.
     *
     * @param plan receives the chunk
     * @param offset the offset of the range
     * @param total the size of the range, at least {@value #CHUNK_HEADER}
     */
    private static void free(EditPlan.Builder plan, long offset, long total) {
        if (total <= MAX_ZEROED_FREE) {
            plan.bytes(chunk("free", new byte[(int) (total - CHUNK_HEADER)]));
            return;
        }
        var header = new ByteWriter(CHUNK_HEADER);
        header.fourCc("free");
        header.u64be(total - CHUNK_HEADER);
        plan.bytes(header.toByteArray());
        plan.copy(offset + CHUNK_HEADER, total - CHUNK_HEADER);
    }

    /**
     * Holds one chunk.
     *
     * @param type the four-character type
     * @param offset the offset of its header
     * @param total its size, header included
     * @param open whether it is a {@code data} chunk of size {@code -1}, which runs to the end of the file
     */
    private record Chunk(String type, long offset, long total, boolean open) {
    }
}
