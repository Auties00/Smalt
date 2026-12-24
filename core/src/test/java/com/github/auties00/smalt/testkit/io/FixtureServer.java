package com.github.auties00.smalt.testkit.io;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A local HTTP/1.1 server of in-memory resources for the HTTP source tests, which counts every request and the body
 * bytes it sends, honors single byte ranges and {@code If-Range} unless told not to, and injects transient statuses,
 * truncated, stalled and endless bodies, capped parts, redirects and header checks on demand. It counts the bytes
 * before it sends them, those of a body without a range in pieces of 64 KiB: a client that has its body may go on to
 * read or reset the counts before the handler runs again.
 */
public final class FixtureServer implements AutoCloseable {
    /** One resource and how the server misbehaves when serving it. */
    public static final class Resource {
        public volatile byte[] data;
        public volatile String etag;
        public volatile String lastModified;
        public volatile boolean ranges = true;
        public volatile boolean chunked;
        public volatile String encoding;
        public volatile String redirect;
        public volatile String requiredHeader;
        public volatile String requiredValue;
        public volatile String retryAfter = "0";
        public volatile boolean unknownTotal;
        public volatile boolean encodeRanges;
        public volatile boolean overDeliver;
        public volatile long rangeShift;
        public volatile int maxPart = Integer.MAX_VALUE;
        /** What a body without a range goes on with after the data, over and over, or {@code null} for the end. */
        public volatile byte[] tail;
        /** The bytes of tails sent before the server gives up on a client that never has enough. */
        public volatile long tailLimit = 64L << 20;
        /** The bodies whose client took the whole limit. */
        public final AtomicInteger exhausted = new AtomicInteger();
        final Deque<Integer> failures = new ArrayDeque<>();
        public final AtomicInteger truncations = new AtomicInteger();
        public final AtomicInteger stalls = new AtomicInteger();

        Resource(byte[] data) {
            this.data = data;
        }

        public synchronized Resource fail(int... statuses) {
            for (var status : statuses) {
                failures.add(status);
            }
            return this;
        }

        synchronized Integer nextFailure() {
            return failures.poll();
        }
    }

    /** The bytes of a whole body sent, and counted, at a time. */
    private static final int PIECE = 1 << 16;

    private final HttpServer server;
    private final ExecutorService executor;
    private final Map<String, Resource> resources = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicLong bodyBytes = new AtomicLong();
    private final List<String> ranges = new ArrayList<>();
    private final List<String> ifRanges = new ArrayList<>();

    public FixtureServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 64);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    public Resource put(String path, byte[] data) {
        var resource = new Resource(data);
        resources.put(path, resource);
        return resource;
    }

    public URI uri(String path) {
        return URI.create("http://localhost:" + server.getAddress().getPort() + path);
    }

    public URI loopbackUri(String path) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
    }

    public int requests() {
        return requests.get();
    }

    public int hits(String path) {
        var count = hits.get(path);
        return count == null ? 0 : count.get();
    }

    public long bodyBytes() {
        return bodyBytes.get();
    }

    public List<String> ranges() {
        synchronized (ranges) {
            return List.copyOf(ranges);
        }
    }

    public List<String> ifRanges() {
        synchronized (ranges) {
            return List.copyOf(ifRanges);
        }
    }

    public void reset() {
        requests.set(0);
        bodyBytes.set(0);
        hits.clear();
        synchronized (ranges) {
            ranges.clear();
            ifRanges.clear();
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            requests.incrementAndGet();
            var path = exchange.getRequestURI().getPath();
            hits.computeIfAbsent(path, ignored -> new AtomicInteger()).incrementAndGet();
            var requestHeaders = exchange.getRequestHeaders();
            var range = requestHeaders.getFirst("Range");
            synchronized (ranges) {
                ranges.add(path + " " + range);
                if (range != null) {
                    ifRanges.add(path + " " + requestHeaders.getFirst("If-Range"));
                }
            }
            var resource = resources.get(path);
            var headers = exchange.getResponseHeaders();
            if (resource == null) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            if (resource.redirect != null) {
                headers.set("Location", resource.redirect);
                exchange.sendResponseHeaders(302, -1);
                return;
            }
            if (resource.requiredHeader != null
                    && !resource.requiredValue.equals(requestHeaders.getFirst(resource.requiredHeader))) {
                exchange.sendResponseHeaders(401, -1);
                return;
            }
            var failure = resource.nextFailure();
            if (failure != null) {
                if (resource.retryAfter != null) {
                    headers.set("Retry-After", resource.retryAfter);
                }
                exchange.sendResponseHeaders(failure, -1);
                return;
            }
            var data = resource.data;
            var etag = resource.etag;
            if (etag != null) {
                headers.set("ETag", etag);
            }
            if (resource.lastModified != null) {
                headers.set("Last-Modified", resource.lastModified);
            }
            var ifRange = requestHeaders.getFirst("If-Range");
            var validatorMatches = ifRange == null || ifRange.equals(etag) || ifRange.equals(resource.lastModified);
            if (resource.ranges && range != null && range.startsWith("bytes=") && validatorMatches) {
                headers.set("Accept-Ranges", "bytes");
                var spec = range.substring(6);
                var dash = spec.indexOf('-');
                var first = Long.parseLong(spec.substring(0, dash));
                var last = dash == spec.length() - 1 ? data.length - 1 : Long.parseLong(spec.substring(dash + 1));
                if (first >= data.length) {
                    headers.set("Content-Range", "bytes */" + data.length);
                    exchange.sendResponseHeaders(416, -1);
                    return;
                }
                last = resource.overDeliver ? data.length - 1 : Math.min(last, data.length - 1);
                last = Math.min(last, first + resource.maxPart - 1);
                first += resource.rangeShift;
                var length = (int) (last - first + 1);
                headers.set("Content-Range", "bytes " + first + "-" + last + "/"
                        + (resource.unknownTotal ? "*" : data.length));
                if (resource.encodeRanges) {
                    headers.set("Content-Encoding", "gzip");
                }
                exchange.sendResponseHeaders(206, length);
                if (stall(resource, exchange, data, (int) first, length)) {
                    return;
                }
                var sent = length;
                if (resource.truncations.getAndUpdate(count -> Math.max(0, count - 1)) > 0) {
                    sent = length / 2;
                }
                bodyBytes.addAndGet(sent);
                exchange.getResponseBody().write(data, (int) first, sent);
                // a cut body is flushed, since closing a short fixed-length body drops what is buffered
                exchange.getResponseBody().flush();
                return;
            }
            if (resource.encoding != null) {
                headers.set("Content-Encoding", resource.encoding);
                if (resource.encoding.equals("gzip")) {
                    var compressed = new java.io.ByteArrayOutputStream();
                    try (var gzip = new java.util.zip.GZIPOutputStream(compressed)) {
                        gzip.write(data);
                    }
                    data = compressed.toByteArray();
                } else if (resource.encoding.equals("deflate")) {
                    var compressed = new java.io.ByteArrayOutputStream();
                    try (var deflate = new java.util.zip.DeflaterOutputStream(compressed)) {
                        deflate.write(data);
                    }
                    data = compressed.toByteArray();
                }
            }
            var unsized = resource.chunked || resource.tail != null;
            exchange.sendResponseHeaders(200, unsized ? 0 : data.length == 0 ? -1 : data.length);
            if (stall(resource, exchange, data, 0, data.length)) {
                return;
            }
            // counted in pieces: a client may close the connection long before the end
            for (var offset = 0; offset < data.length; offset += PIECE) {
                var length = Math.min(PIECE, data.length - offset);
                bodyBytes.addAndGet(length);
                exchange.getResponseBody().write(data, offset, length);
            }
            var tail = resource.tail;
            if (tail != null) {
                for (var sent = 0L; sent < resource.tailLimit; sent += tail.length) {
                    bodyBytes.addAndGet(tail.length);
                    exchange.getResponseBody().write(tail);
                }
                resource.exhausted.incrementAndGet();
            }
        } catch (IOException exception) {
            // the client closed the connection before the body was sent: expected for dropped responses
        }
    }

    /**
     * Sends the first half of a body and then nothing for three seconds, while the resource has stalls left.
     */
    private boolean stall(Resource resource, HttpExchange exchange, byte[] data, int offset, int length)
            throws IOException {
        if (resource.stalls.getAndUpdate(count -> Math.max(0, count - 1)) <= 0) {
            return false;
        }
        bodyBytes.addAndGet(length / 2);
        exchange.getResponseBody().write(data, offset, length / 2);
        exchange.getResponseBody().flush();
        try {
            Thread.sleep(3000);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
        return true;
    }

    @Override
    public void close() {
        server.stop(0);
        executor.close();
    }
}
