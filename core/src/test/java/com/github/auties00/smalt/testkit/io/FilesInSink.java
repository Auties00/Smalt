package com.github.auties00.smalt.testkit.io;

import com.github.auties00.smalt.container.packaging.PackageOutput;
import com.github.auties00.smalt.io.MediaSink;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Lays the files of a package end to end in one seekable sink, each after a line that names it, so that the whole
 * output can be compared as one file. A file opened again replaces what the sink holds of it and of every file after
 * it, as a directory would replace the file; the last file can be deleted. The sink of a file is seekable when asked
 * for, so that a writer can cut back a file it keeps open, such as the single file of a byte-range stream.
 */
public final class FilesInSink implements PackageOutput {
    private final MediaSink sink;

    private final boolean seekable;

    /**
     * The offset of each file, by name, in the order they were opened.
     */
    private final Map<String, Long> offsets = new LinkedHashMap<>();

    /**
     * The end of what the sink holds.
     */
    private long end;

    /**
     * Constructs the output.
     *
     * @param sink the seekable sink that receives every file
     * @param seekable whether the sinks of the files are seekable
     * @throws IOException if the position of the sink cannot be read
     */
    public FilesInSink(MediaSink sink, boolean seekable) throws IOException {
        this.sink = sink;
        this.seekable = seekable;
        this.end = sink.position();
    }

    /**
     * {@inheritDoc}
     *
     * <p>A file that is the last one in the sink is cut off; an earlier one stays, as a later file cannot move.
     */
    @Override
    public void delete(String name) throws IOException, InterruptedException {
        var offset = offsets.get(name);
        if (offset == null) {
            return;
        }
        for (var other : offsets.values()) {
            if (other > offset) {
                return;
            }
        }
        sink.truncate(offset);
        if (sink.position() != offset) {
            sink.position(offset);
        }
        offsets.remove(name);
        end = offset;
    }

    @Override
    public MediaSink open(String name) throws IOException, InterruptedException {
        var known = offsets.get(name);
        long offset = known == null ? end : known;
        if (offset < end) {
            sink.truncate(offset);
            end = offset;
        }
        if (known != null) {
            offsets.values().removeIf(other -> other > offset);
        }
        if (sink.position() != offset) {
            sink.position(offset);
        }
        var header = (name + "\n").getBytes(StandardCharsets.UTF_8);
        sink.write(ByteBuffer.wrap(header));
        // known only once its header is written, so that an interrupted open leaves nothing
        offsets.put(name, offset);
        end = sink.position();
        var start = end;
        return new MediaSink() {
            @Override
            public long position() throws IOException {
                return sink.position() - start;
            }

            @Override
            public void position(long position) throws IOException, InterruptedException {
                if (position != position()) {
                    if (!seekable) {
                        throw new UnsupportedOperationException("the file is written in order");
                    }
                    sink.position(start + position);
                }
            }

            @Override
            public boolean isSeekable() {
                return seekable;
            }

            @Override
            public void write(ByteBuffer data) throws IOException, InterruptedException {
                sink.write(data);
                end = Math.max(end, sink.position());
            }

            @Override
            public void truncate(long size) throws IOException, InterruptedException {
                if (!seekable) {
                    return;
                }
                if (start + size < end) {
                    sink.truncate(start + size);
                    end = start + size;
                }
            }

            @Override
            public void close() {
                // the sink stays open for the next file
            }
        };
    }
}
