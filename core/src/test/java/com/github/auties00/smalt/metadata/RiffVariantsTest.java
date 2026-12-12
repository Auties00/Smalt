package com.github.auties00.smalt.metadata;

import com.github.auties00.smalt.container.wav.WavDemuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.AudioTrack;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Edits the tags of RIFF files that an edit takes past the 4 GiB a RIFF size describes, which become RF64 files
 * (EBU Tech 3306). The files past 4 GiB are sparse sources, zeros everywhere but the headers and a few marked samples,
 * written to a sink that keeps only nonzero bytes.
 */
@DisplayName("WAV variants")
class RiffVariantsTest {

    @Nested
    @DisplayName("RF64 promotion")
    class Promotion {
        @ParameterizedTest(name = "placeholder {0}")
        @ValueSource(booleans = {true, false})
        @DisplayName("turns a RIFF file the tags take past 4 GiB into an RF64 file with a ds64 chunk")
        void promotes(boolean placeholder) throws IOException, MediaException, InterruptedException {
            var dataSize = 0xFFFFF000L;
            var input = sparseWav(placeholder, dataSize);
            var source = input.toSource();
            var tags = MediaTags.builder().set(StandardTag.TITLE, "Large").set(StandardTag.COMMENT, "c".repeat(8192))
                    .build();
            var sink = new SparseSink();
            TagEditor.write(source, sink, tags, TagWriteOptions.defaults());
            var output = sink.toSource();
            var head = read(output, 0, 12 + 36 + 24 + 8);
            assertEquals("RF64", new String(head, 0, 4, StandardCharsets.US_ASCII));
            assertEquals(0xFFFFFFFFL, u32le(head, 4));
            assertEquals("ds64", new String(head, 12, 4, StandardCharsets.US_ASCII));
            assertEquals(28, u32le(head, 16));
            assertEquals(output.size() - 8, u64le(head, 20));
            assertEquals(dataSize, u64le(head, 28));
            assertEquals(dataSize / 4, u64le(head, 36));
            assertEquals(0, u32le(head, 44));
            assertEquals("fmt ", new String(head, 48, 4, StandardCharsets.US_ASCII));
            var dataHeader = find(output, "data");
            assertEquals(0xFFFFFFFFL, u32le(read(output, dataHeader, 8), 4));
            for (var marker : input.markers().entrySet()) {
                var moved = marker.getKey() - input.dataStart() + dataHeader + 8;
                assertArrayEquals(marker.getValue(), read(output, moved, marker.getValue().length));
            }
            var read = TagEditor.read(output);
            assertEquals("Large", read.get(StandardTag.TITLE).orElseThrow());
            assertEquals("c".repeat(8192), read.get(StandardTag.COMMENT).orElseThrow());
            try (var demuxer = new WavDemuxer(output)) {
                var track = (AudioTrack) demuxer.tracks().getFirst();
                assertEquals(dataSize / 4, track.duration());
                assertEquals("Large", demuxer.metadata().get("INAM"));
                var first = demuxer.read();
                assertArrayEquals(input.markers().get(input.dataStart()), Arrays.copyOf(first.data(), 8));
            }
        }

        @Test
        @DisplayName("keeps a RIFF file that stays under 4 GiB a RIFF file")
        void staysRiff() throws IOException, MediaException, InterruptedException {
            var input = sparseWav(true, 0xFFF00000L);
            var sink = new SparseSink();
            TagEditor.write(input.toSource(), sink, MediaTags.builder().set(StandardTag.TITLE, "Small").build(),
                    TagWriteOptions.defaults());
            var output = sink.toSource();
            var head = read(output, 0, 12);
            assertEquals("RIFF", new String(head, 0, 4, StandardCharsets.US_ASCII));
            assertEquals(output.size() - 8, u32le(head, 4));
            assertEquals("Small", TagEditor.read(output).get(StandardTag.TITLE).orElseThrow());
        }

        @Test
        @DisplayName("edits the tags of an RF64 file ffmpeg wrote, which ffprobe reads back")
        void rf64(@TempDir Path directory) throws IOException, MediaException, InterruptedException {
            var file = TagFixtures.copy(TagFixtures.audio("wav", List.of("-c:a", "pcm_s16le", "-rf64", "always")),
                    directory);
            var before = TagFixtures.packetHash(file);
            TagEditor.write(file, MediaTags.builder().set(StandardTag.TITLE, "Sixty Four").set(StandardTag.LYRICIST, "L")
                    .build());
            assertEquals(before, TagFixtures.packetHash(file));
            assertEquals("Sixty Four", TagFixtures.ffprobeTags(file).get("title"));
            assertEquals("L", TagEditor.read(file).get(StandardTag.LYRICIST).orElseThrow());
        }
    }

    /** A sparse WAV file: its segments and the positions of the marked samples. */
    record SparseWav(TreeMap<Long, byte[]> segments, long size, long dataStart, Map<Long, byte[]> markers) {
        SparseSource toSource() {
            return new SparseSource(segments, size);
        }
    }

    /**
     * Builds a sparse 16-bit stereo PCM WAV file: header, an optional 28-byte JUNK placeholder, fmt, and a
     * data chunk of zeros with three marked samples.
     */
    static SparseWav sparseWav(boolean placeholder, long dataSize) {
        var header = ByteBuffer.allocate(12 + (placeholder ? 36 : 0) + 24 + 8).order(ByteOrder.LITTLE_ENDIAN);
        header.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        var total = header.capacity() + dataSize;
        header.putInt((int) (total - 8));
        header.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        if (placeholder) {
            header.put("JUNK".getBytes(StandardCharsets.US_ASCII)).putInt(28).put(new byte[28]);
        }
        header.put("fmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16);
        header.putShort((short) 1).putShort((short) 2).putInt(48000).putInt(48000 * 4).putShort((short) 4)
                .putShort((short) 16);
        header.put("data".getBytes(StandardCharsets.US_ASCII)).putInt((int) dataSize);
        var segments = new TreeMap<Long, byte[]>();
        segments.put(0L, header.array());
        var dataStart = (long) header.capacity();
        var markers = new java.util.LinkedHashMap<Long, byte[]>();
        for (var offset : new long[]{0, dataSize / 2 & ~3L, dataSize - 8}) {
            var marker = new byte[]{1, 2, 3, 4, 5, 6, 7, (byte) (offset & 0x7F | 1)};
            markers.put(dataStart + offset, marker);
            segments.put(dataStart + offset, marker);
        }
        return new SparseWav(segments, total, dataStart, markers);
    }

    /** Converts a 16-bit little-endian PCM WAV file to a RIFX file. */

    /** Walks the chunks of a RIFF file, checking that their sizes reach exactly the end of the file. */

    /** Decodes the entries of the LIST INFO chunk at an offset. */
    static Map<String, String> infoEntries(byte[] file, int list, ByteOrder order) {
        var buffer = ByteBuffer.wrap(file).order(order);
        var end = list + 8 + buffer.getInt(list + 4);
        var result = new java.util.HashMap<String, String>();
        for (var at = list + 12; at + 8 <= end; ) {
            var size = buffer.getInt(at + 4);
            var text = new String(file, at + 8, size, StandardCharsets.UTF_8);
            result.put(new String(file, at, 4, StandardCharsets.US_ASCII), text.substring(0, text.indexOf('\0')));
            at += 8 + size + (size & 1);
        }
        assertEquals(end, list + 8 + buffer.getInt(list + 4));
        return result;
    }

    static byte[] read(MediaSource source, long position, int length) throws IOException, InterruptedException {
        var bytes = new byte[length];
        source.readFully(position, bytes, 0, length);
        return bytes;
    }

    /** Finds the offset of the first top-level chunk of an identifier. */
    static long find(MediaSource source, String id) throws IOException, InterruptedException {
        var position = 12L;
        while (position + 8 <= source.size()) {
            var header = read(source, position, 8);
            if (new String(header, 0, 4, StandardCharsets.US_ASCII).equals(id)) {
                return position;
            }
            var size = u32le(header, 4);
            if (size == 0xFFFFFFFFL) {
                throw new AssertionError("no " + id + " chunk before an unsized chunk");
            }
            position += 8 + size + (size & 1);
        }
        throw new AssertionError("no " + id + " chunk");
    }

    static long u32le(byte[] data, int offset) {
        return Integer.toUnsignedLong(ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getInt(offset));
    }

    static long u64le(byte[] data, int offset) {
        return ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getLong(offset);
    }

    /** A source of zeros overlaid with segments. */
    static final class SparseSource implements MediaSource {
        private final TreeMap<Long, byte[]> segments;
        private final long size;

        SparseSource(TreeMap<Long, byte[]> segments, long size) {
            this.segments = new TreeMap<>(segments);
            this.size = size;
        }

        @Override
        public long size() {
            return size;
        }

        @Override
        public int read(long position, byte[] buffer, int offset, int length) {
            if (length == 0) {
                return 0;
            }
            if (position >= size) {
                return -1;
            }
            var count = (int) Math.min(length, size - position);
            Arrays.fill(buffer, offset, offset + count, (byte) 0);
            var floor = segments.floorKey(position);
            var from = floor != null ? floor : position;
            for (var entry : segments.subMap(from, true, position + count, false).entrySet()) {
                var start = entry.getKey();
                var data = entry.getValue();
                var overlapStart = Math.max(start, position);
                var overlapEnd = Math.min(start + data.length, position + count);
                if (overlapStart < overlapEnd) {
                    System.arraycopy(data, (int) (overlapStart - start), buffer, offset + (int) (overlapStart - position),
                            (int) (overlapEnd - overlapStart));
                }
            }
            return count;
        }

        @Override
        public void close() {
        }
    }

    /** A seekable sink that keeps only the nonzero bytes it receives. */
    static final class SparseSink implements MediaSink {
        private final TreeMap<Long, byte[]> segments = new TreeMap<>();
        private long position;
        private long size;

        @Override
        public long position() {
            return position;
        }

        @Override
        public void position(long position) {
            this.position = position;
        }

        @Override
        public boolean isSeekable() {
            return true;
        }

        @Override
        public void write(ByteBuffer data) {
            var bytes = new byte[data.remaining()];
            data.get(bytes);
            var first = 0;
            while (first < bytes.length && bytes[first] == 0) {
                first++;
            }
            var last = bytes.length;
            while (last > first && bytes[last - 1] == 0) {
                last--;
            }
            if (first < last) {
                segments.put(position + first, Arrays.copyOfRange(bytes, first, last));
            }
            position += bytes.length;
            size = Math.max(size, position);
        }

        SparseSource toSource() {
            return new SparseSource(segments, size);
        }

        @Override
        public void close() {
        }
    }
}
