package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.io.MediaSink;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Answers the blocking playlist reloads of Low-Latency HLS (rfc8216bis clause 6.2.5.2) from the playlists a
 * {@link Packager} writes: a {@link PackageOutput} that passes every file to another output, and keeps the latest
 * version of each playlist, so that an HTTP server serves the playlists with their delivery directives through
 * {@link #request(String, Duration)} and every other file from the output it wraps.
 *
 * <p>A request whose query holds {@code _HLS_msn=M} is held until the playlist holds media segment {@code M}, and
 * one that also holds {@code _HLS_part=N} until it holds part {@code N} of segment {@code M} or a later part or
 * segment (or until the playlist ends); a request of a sequence number more than two segments past the last one of
 * the playlist, or of a part without a sequence number, is answered with status 400, a playlist never written with
 * 404, and a request still held after its timeout with 503. The packager's low-latency playlists declare
 * {@code CAN-BLOCK-RELOAD=YES} (see {@link PackagingOptions#partMicros()}), which commits their server to answer
 * this way. Delta updates ({@code _HLS_skip}) are not offered, so that directive is ignored.
 *
 * <p>A playlist is served from the moment its sink finishes, and no longer once it is deleted, when held requests on
 * it are answered with 404. When an interrupt takes a {@link PackageWriter#finish()} back, the playlists that call
 * created are deleted again, so they are no longer served; a request answered in the meantime saw a version that the
 * packager may write differently later, as a reader of a directory sees a file that is created and deleted.
 *
 * <p>Instances are thread-safe: the packager writes through it on one thread while server threads wait on
 * requests.
 */
public final class LowLatencyPlaylists implements PackageOutput {
    /**
     * Describes the answer to a playlist request.
     *
     * @param status the HTTP status code: 200, or 400, 404 or 503 as the class describes
     * @param playlist the playlist text of a 200 answer, or empty
     */
    public record Response(int status, Optional<String> playlist) {
        /**
         * Validates the response.
         *
         * @throws IllegalArgumentException if a 200 answer has no playlist, or another answer has one
         */
        public Response {
            Objects.requireNonNull(playlist, "playlist");
            if (playlist.isPresent() != (status == 200)) {
                throw new IllegalArgumentException("status " + status + (playlist.isPresent() ? " with" : " without")
                        + " a playlist");
            }
        }
    }

    /**
     * What a version of a media playlist holds.
     *
     * @param text the playlist
     * @param lastSegment the media sequence number of its last complete segment, or -1
     * @param lastSegmentParts the number of parts it lists of its last complete segment
     * @param lastPartSegment the media sequence number of the segment of its last part, or -1
     * @param lastPart the index of its last part in that segment, or -1
     * @param ended whether the playlist ends ({@code EXT-X-ENDLIST})
     * @param targetMicros the target duration, in microseconds
     */
    private record Version(String text, long lastSegment, int lastSegmentParts, long lastPartSegment, int lastPart,
                           boolean ended, long targetMicros) {
        /**
         * Reads what a playlist holds.
         *
         * @param text the playlist
         * @return the version
         */
        static Version of(String text) {
            var sequence = 0L;
            var segments = 0L;
            var parts = 0;
            var lastSegmentParts = 0;
            var ended = false;
            var target = 0L;
            for (var line : text.split("\r?\n")) {
                if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                    sequence = number(line.substring("#EXT-X-MEDIA-SEQUENCE:".length()));
                } else if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                    target = Math.min(number(line.substring("#EXT-X-TARGETDURATION:".length())), MAX_SECONDS)
                            * 1_000_000;
                } else if (line.startsWith("#EXTINF:")) {
                    segments++;
                    lastSegmentParts = parts;
                    parts = 0;
                } else if (line.startsWith("#EXT-X-PART:")) {
                    parts++;
                } else if (line.equals("#EXT-X-ENDLIST")) {
                    ended = true;
                }
            }
            // the parts after the last segment belong to the segment being written; otherwise to the last segment
            var lastSegment = sequence + segments - 1;
            var partSegment = parts > 0 ? lastSegment + 1 : -1;
            return new Version(text, lastSegment, lastSegmentParts, partSegment, parts - 1, ended, target);
        }

        /**
         * {@return the decimal integer of a tag value, at most {@code 2^62} so that sums of two stay exact, or 0
         * when it is not one}
         *
         * @param value the text of the attribute
         */
        private static long number(String value) {
            try {
                return Math.min(1L << 62, Math.max(0, Long.parseLong(value.trim())));
            } catch (NumberFormatException exception) {
                return 0;
            }
        }

        /**
         * {@return whether this version answers a request}
         *
         * @param sequence the requested media sequence number
         * @param part the requested part, or -1
         */
        boolean holds(long sequence, int part) {
            if (ended || lastSegment > sequence || part < 0 && lastSegment >= sequence) {
                return true;
            }
            return part >= 0 && (lastSegment == sequence && part < lastSegmentParts || lastPartSegment > sequence
                    || lastPartSegment == sequence && lastPart >= part);
        }
    }

    /**
     * The longest target duration a held request waits three times, in seconds: a day.
     */
    private static final long MAX_SECONDS = 86_400;

    /**
     * The longest a request is held: three of the longest target durations.
     */
    private static final Duration LONGEST_WAIT = Duration.ofSeconds(3 * MAX_SECONDS);

    /**
     * The output the files are passed to.
     */
    private final PackageOutput output;

    /**
     * The latest version of each playlist, by name.
     */
    private final Map<String, Version> playlists = new HashMap<>();

    private LowLatencyPlaylists(PackageOutput output) {
        this.output = output;
    }

    /**
     * Returns an output that passes every file to another output and answers the playlist requests.
     *
     * @param output the output the files are written to
     * @return the output
     */
    public static LowLatencyPlaylists of(PackageOutput output) {
        return new LowLatencyPlaylists(Objects.requireNonNull(output, "output"));
    }

    /**
     * {@inheritDoc}
     *
     * <p>A playlist ({@code .m3u8}) is written to the wrapped output when finished, and becomes the version requests
     * are answered from.
     * @throws IOException if writing the sink fails
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public MediaSink open(String name) throws IOException, InterruptedException {
        Objects.requireNonNull(name, "name");
        if (!name.endsWith(".m3u8")) {
            return output.open(name);
        }
        return new PlaylistSink(name);
    }

    @Override
    public void delete(String name) throws IOException, InterruptedException {
        output.delete(name);
        if (name.endsWith(".m3u8")) {
            // a playlist deleted (as a packager finish that an interrupt takes back deletes the files it created) is
            // no longer served: requests are answered as for a playlist never written
            withdraw(name);
        }
    }

    /**
     * {@return the latest version of a playlist, or empty when it was never written}
     *
     * @param name the playlist name
     */
    public synchronized Optional<String> playlist(String name) {
        Objects.requireNonNull(name, "name");
        var version = playlists.get(name);
        return version == null ? Optional.empty() : Optional.of(version.text());
    }

    /**
     * Answers a request of a playlist, holding a blocking request for three target durations of the playlist, the
     * time after which rfc8216bis clause 6.2.5.2 has the server answer 503.
     *
     * @param target the requested playlist name with its query, such as {@code r0_video.m3u8?_HLS_msn=12&_HLS_part=3}
     * @return the response
     * @throws InterruptedException if the thread is interrupted while the request is held
     */
    public Response request(String target) throws InterruptedException {
        return request(target, null);
    }

    /**
     * Answers a request of a playlist, holding a blocking request at most for a time.
     *
     * @param target the requested playlist name with its query, such as {@code r0_video.m3u8?_HLS_msn=12&_HLS_part=3}
     * @param timeout how long a blocking request is held before it is answered with 503, at most three days
     * @return the response
     * @throws InterruptedException if the thread is interrupted while the request is held
     */
    public Response request(String target, Duration timeout) throws InterruptedException {
        Objects.requireNonNull(target, "target");
        var question = target.indexOf('?');
        var name = question < 0 ? target : target.substring(0, question);
        var sequence = -1L;
        var part = -1;
        if (question >= 0) {
            for (var parameter : target.substring(question + 1).split("&")) {
                var equals = parameter.indexOf('=');
                var key = equals < 0 ? parameter : parameter.substring(0, equals);
                var value = equals < 0 ? "" : parameter.substring(equals + 1);
                if (key.equals("_HLS_msn") || key.equals("_HLS_part")) {
                    // a directive is a decimal integer (rfc8216bis clause 6.2.5)
                    if (!value.matches("[0-9]{1,18}")) {
                        return new Response(400, Optional.empty());
                    }
                    if (key.equals("_HLS_msn")) {
                        sequence = Long.parseLong(value);
                    } else {
                        part = (int) Math.min(Integer.MAX_VALUE, Long.parseLong(value));
                    }
                }
            }
        }
        synchronized (this) {
            var version = playlists.get(name);
            if (version == null) {
                return new Response(404, Optional.empty());
            }
            if (part >= 0 && sequence < 0) {
                return new Response(400, Optional.empty());
            }
            if (sequence < 0) {
                return new Response(200, Optional.of(version.text()));
            }
            if (!version.ended() && sequence > Math.max(-1, version.lastSegment()) + 2) {
                return new Response(400, Optional.empty());
            }
            var wait = timeout == null ? 3 * version.targetMicros() * 1000
                    : timeout.isNegative() ? 0 : timeout.compareTo(LONGEST_WAIT) > 0 ? LONGEST_WAIT.toNanos()
                    : timeout.toNanos();
            var deadline = System.nanoTime() + wait;
            while (!version.holds(sequence, part)) {
                var left = deadline - System.nanoTime();
                if (left <= 0) {
                    return new Response(503, Optional.empty());
                }
                wait(left / 1_000_000, (int) (left % 1_000_000));
                version = playlists.get(name);
                if (version == null) {
                    return new Response(404, Optional.empty());
                }
            }
            return new Response(200, Optional.of(version.text()));
        }
    }

    /**
     * Records a version of a playlist and wakes the requests waiting on it.
     *
     * @param name the playlist name
     * @param text the playlist
     */
    private synchronized void publish(String name, String text) {
        playlists.put(name, Version.of(text));
        notifyAll();
    }

    /**
     * Stops serving a playlist that was deleted, and wakes the requests held on it.
     *
     * @param name the playlist name
     */
    private synchronized void withdraw(String name) {
        if (playlists.remove(name) != null) {
            notifyAll();
        }
    }

    /**
     * Collects a playlist, and when finished writes it to the wrapped output and publishes it.
     */
    private final class PlaylistSink implements MediaSink {
        /**
         * The playlist name.
         */
        private final String name;

        /**
         * The bytes written.
         */
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        /**
         * Whether the sink was finished.
         */
        private boolean finished;

        /**
         * Constructs a sink.
         *
         * @param name the playlist name
         */
        PlaylistSink(String name) {
            this.name = name;
        }

        @Override
        public long position() {
            return bytes.size();
        }

        /**
         * {@inheritDoc}
         *
         * @throws UnsupportedOperationException if {@code position} is not the current position: a playlist is
         * written in order
         */
        @Override
        public void position(long position) {
            if (position != bytes.size()) {
                throw new UnsupportedOperationException("a playlist is written in order");
            }
        }

        @Override
        public boolean isSeekable() {
            return false;
        }

        @Override
        public void write(ByteBuffer data) {
            var copy = new byte[data.remaining()];
            data.get(copy);
            bytes.writeBytes(copy);
        }

        /**
         * Writes the playlist to the wrapped output and publishes it.
         *
         * @throws InterruptedException if the thread is interrupted
         */
        @Override
        public void finish() throws IOException, InterruptedException {
            if (finished) {
                return;
            }
            var content = bytes.toByteArray();
            // the whole file is written again when an interrupt ends this call, which then had no effect
            var sink = output.open(name);
            try {
                sink.write(ByteBuffer.wrap(content));
                sink.finish();
            } finally {
                sink.close();
            }
            finished = true;
            publish(name, new String(content, StandardCharsets.UTF_8));
        }

        /**
         * Releases nothing: a playlist that is not finished is dropped.
         */
        @Override
        public void close() {
        }    }
}
