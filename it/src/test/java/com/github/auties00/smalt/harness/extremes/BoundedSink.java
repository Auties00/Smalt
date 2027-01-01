package com.github.auties00.smalt.harness.extremes;

import com.github.auties00.smalt.io.MediaSink;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;

/** A file that takes no more than a short stream can need: a writer that fills a long time with bytes never ends. */
public final class BoundedSink implements MediaSink {
    /**
     * The most bytes of a file. The streams here are some kilobytes, and what a format repeats while nothing is shown
     * comes on top: the clock of a transport stream every 40 ms (ETSI TR 101 290 section 5.2.2) in a packet of 188
     * bytes makes 450 MB in the 26.5 hours of its 33 bits, the longest time it can tell.
     */
    private static final long MOST = 512L << 20;

    /** The failure of a write past {@link #MOST}. */
    public static final class Overflow extends IOException {
        Overflow() {
            super("the writer has written " + (MOST >> 20) + " MB for a stream of a few kilobytes");
        }
    }

    private final MediaSink file;

    /**
     * Constructs the sink of a file.
     *
     * @param file the file
     */
    public BoundedSink(Path file) throws IOException {
        this.file = MediaSink.of(file);
    }

    @Override
    public long position() throws IOException {
        return file.position();
    }

    @Override
    public void position(long position) throws IOException, InterruptedException {
        file.position(position);
    }

    @Override
    public boolean isSeekable() {
        return file.isSeekable();
    }

    @Override
    public void write(ByteBuffer data) throws IOException, InterruptedException {
        if (file.position() + data.remaining() > MOST) {
            throw new Overflow();
        }
        file.write(data);
    }

    @Override
    public void truncate(long size) throws IOException, InterruptedException {
        file.truncate(size);
    }

    @Override
    public void finish() throws IOException, InterruptedException {
        file.finish();
    }

    @Override
    public void close() throws IOException {
        file.close();
    }
}
