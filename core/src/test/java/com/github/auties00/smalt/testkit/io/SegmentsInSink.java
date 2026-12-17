package com.github.auties00.smalt.testkit.io;

import com.github.auties00.smalt.container.Segment;
import com.github.auties00.smalt.container.SegmentSink;
import com.github.auties00.smalt.io.MediaSink;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Lays the segments of a segmented output end to end in one seekable sink, each after a line that describes it, so that
 * the whole output can be compared as one file. A segment opened again replaces what the sink holds of it and of every
 * segment after it, as a sink of files would replace the file.
 */
public final class SegmentsInSink implements SegmentSink {
    private final MediaSink sink;

    /**
     * The offset of each segment, by kind and sequence number, in the order they were opened.
     */
    private final Map<String, Long> offsets = new LinkedHashMap<>();

    /**
     * The end of what the sink holds.
     */
    private long end;

    /**
     * Constructs the segment sink.
     *
     * @param sink the sink that receives every segment, seekable when a segment may be opened again
     * @throws IOException if the position of the sink cannot be read
     */
    public SegmentsInSink(MediaSink sink) throws IOException {
        this.sink = sink;
        this.end = sink.position();
    }

    @Override
    public MediaSink open(Segment segment) throws IOException, InterruptedException {
        var key = segment.kind() + " " + segment.sequenceNumber();
        var offset = offsets.get(key);
        if (offset == null) {
            offset = end;
            offsets.put(key, offset);
        } else {
            var at = offset;
            offsets.values().removeIf(other -> other > at);
        }
        if (offset < end) {
            sink.truncate(offset);
            end = offset;
        }
        if (sink.position() != offset) {
            sink.position(offset);
        }
        var header = (segment + "\n").getBytes(StandardCharsets.UTF_8);
        sink.write(ByteBuffer.wrap(header));
        end = sink.position();
        var start = end;
        return new MediaSink() {
            @Override
            public long position() throws IOException {
                return sink.position() - start;
            }

            @Override
            public void position(long position) throws IOException {
                if (position != position()) {
                    throw new UnsupportedOperationException("a segment is written in order");
                }
            }

            @Override
            public boolean isSeekable() {
                return false;
            }

            @Override
            public void write(ByteBuffer data) throws IOException, InterruptedException {
                sink.write(data);
                end = Math.max(end, sink.position());
            }

            @Override
            public void close() {
                // the sink stays open for the next segment
            }
        };
    }
}
