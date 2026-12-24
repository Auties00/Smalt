package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.io.FixtureServer;
import com.github.auties00.smalt.testkit.io.SimulatedSource;
import com.github.auties00.smalt.testkit.io.SimulatedStream;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Every way an application hands a file to Smalt, each over the same bytes: a file, a channel, memory, an HTTP address
 * behind servers of every kind, and streams that are read once.
 */
public final class Ways implements AutoCloseable {
    /** A way to open a file. */
    public enum Way {
        /** The path: the way the others are compared with. */
        FILE(false),
        /** An array. */
        MEMORY(false),
        /** A channel the caller opened. */
        CHANNEL(false),
        /** A source of the caller's own whose reads are short. */
        SHORT_READS(false),
        /** A source of the caller's own that does not know its length. */
        SHORT_READS_NO_LENGTH(true),
        /** A server that honors ranges. */
        HTTP_RANGES(false),
        /** A server that sends no more than 64 KiB for a range, which RFC 9110 section 15.3.7 allows. */
        HTTP_SHORT_PARTS(false),
        /** An address that sends the client on to another one, whose server honors ranges. */
        HTTP_REDIRECT(false),
        /** A server that ignores ranges and says how long the file is. */
        HTTP_NO_RANGES(true),
        /** A server that ignores ranges and does not say how long the file is. */
        HTTP_NO_LENGTH(true),
        /** A stream with short reads, its length given. */
        STREAM(true),
        /** A stream with short reads of which nothing is known. */
        STREAM_NO_LENGTH(true);

        private final boolean once;

        Way(boolean once) {
            this.once = once;
        }

        /** {@return whether the end of the file can be reached only by reading up to it} */
        public boolean once() {
            return once;
        }

        /** {@return whether the bytes come over HTTP} */
        public boolean http() {
            return name().startsWith("HTTP");
        }

        /** {@return the name, as the rules of a report spell it} */
        public String id() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }
    }

    private static final int SHORT_PART = 1 << 16;

    private final Path file;
    private final byte[] data;
    private final String name;
    private final FixtureServer server;
    private FileChannel channel;
    private FixtureServer.Resource endless;

    /**
     * Prepares the ways of a file.
     *
     * @param file the file
     */
    public Ways(Path file) throws IOException {
        this.file = file;
        this.data = Files.readAllBytes(file);
        this.name = "/" + file.getFileName();
        this.server = new FixtureServer();
        for (var way : List.of(Way.HTTP_RANGES, Way.HTTP_SHORT_PARTS, Way.HTTP_NO_RANGES, Way.HTTP_NO_LENGTH)) {
            var resource = server.put(path(way), data);
            resource.etag = "\"1\"";
            resource.ranges = way == Way.HTTP_RANGES || way == Way.HTTP_SHORT_PARTS;
            resource.chunked = way == Way.HTTP_NO_LENGTH;
            if (way == Way.HTTP_SHORT_PARTS) {
                resource.maxPart = SHORT_PART;
            }
        }
        server.put(path(Way.HTTP_REDIRECT), data).redirect = path(Way.HTTP_RANGES);
    }

    /** {@return the bytes of the file} */
    public byte[] data() {
        return data;
    }

    /** {@return the server of the HTTP ways} */
    public FixtureServer server() {
        return server;
    }

    private String path(Way way) {
        return "/" + way.id() + name;
    }

    /**
     * Returns the address of the file behind a server.
     *
     * @param way an HTTP way
     * @return the address
     */
    public URI uri(Way way) {
        return server.uri(path(way));
    }

    /**
     * Returns the address of a stream that begins with the file and never ends.
     *
     * @param tail what follows the file, over and over
     * @param limit the bytes of it the server sends before it gives up
     * @return the address
     */
    public URI endless(byte[] tail, long limit) {
        endless = server.put("/endless" + name, data);
        endless.ranges = false;
        endless.tail = tail;
        endless.tailLimit = limit;
        return server.uri("/endless" + name);
    }

    /** {@return how many clients of the endless stream read on until the server gave up} */
    public int exhausted() {
        return endless.exhausted.get();
    }

    /**
     * Opens the file.
     *
     * @param way the way
     * @return the source, which the caller closes
     */
    public MediaSource open(Way way) throws Exception {
        return switch (way) {
            case FILE -> MediaSource.of(file);
            case MEMORY -> MediaSource.of(data);
            case CHANNEL -> {
                if (channel == null) {
                    channel = FileChannel.open(file);
                }
                yield MediaSource.of(channel);
            }
            case SHORT_READS -> SimulatedSource.of(data, true, SimulatedSource.Chunking.RANDOM, 1);
            case SHORT_READS_NO_LENGTH -> SimulatedSource.of(data, false, SimulatedSource.Chunking.RANDOM, 2);
            case HTTP_RANGES, HTTP_SHORT_PARTS, HTTP_REDIRECT, HTTP_NO_RANGES, HTTP_NO_LENGTH ->
                    MediaSource.of(uri(way));
            case STREAM -> MediaSource.of(SimulatedStream.of(data), data.length);
            case STREAM_NO_LENGTH -> MediaSource.of(SimulatedStream.of(data), -1);
        };
    }

    /** {@return a stream over the file as {@code Files.newInputStream} and a buffer give it} */
    public InputStream buffered() throws IOException {
        return new BufferedInputStream(Files.newInputStream(file));
    }

    /** {@return a stream over the file whose reads are short and which never says that bytes are ready} */
    public InputStream reluctant() {
        return reluctant(SimulatedStream.of(data));
    }

    /**
     * Returns a stream that supports marks, as Java Sound asks of it, and never says that bytes are ready.
     *
     * @param stream the bytes
     * @return the stream
     */
    public static InputStream reluctant(InputStream stream) {
        return new BufferedInputStream(stream) {
            @Override
            public synchronized int read(byte[] buffer, int offset, int length) throws IOException {
                // the buffer fills a request by several reads unless the stream says that no byte is ready
                return super.read(buffer, offset, Math.min(length, 1 + (length + offset) % 777));
            }

            @Override
            public synchronized int available() {
                return 0;
            }
        };
    }

    /** Closes the server. */
    @Override
    public void close() throws IOException {
        server.close();
        if (channel != null) {
            channel.close();
        }
    }
}
