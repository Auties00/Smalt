package com.github.auties00.smalt.harness.players;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * The web server the players read from, on this machine only: whole files, byte ranges, and files that still grow, sent
 * as they do with chunked transfer encoding.
 */
final class Origin implements AutoCloseable {
    /** What answers the requests below an address. */
    @FunctionalInterface
    interface Site {
        /**
         * Returns the file of a name.
         *
         * @param name the path below the address of the site
         * @param query the query, or {@code null}
         * @return the file, or {@code null} for a file that does not exist
         */
        Published.Body find(String name, String query) throws Exception;
    }

    /** A site at its address, with the requests it did not answer with a file. */
    record Mounted(String address, List<String> missing) {
    }

    private static final Map<String, String> TYPES = Map.ofEntries(Map.entry("m3u8", "application/vnd.apple.mpegurl"),
            Map.entry("mpd", "application/dash+xml"), Map.entry("ts", "video/mp2t"), Map.entry("mp4", "video/mp4"),
            Map.entry("m4s", "video/mp4"), Map.entry("webm", "video/webm"), Map.entry("vtt", "text/vtt"),
            Map.entry("html", "text/html; charset=utf-8"), Map.entry("js", "text/javascript"),
            Map.entry("aac", "audio/aac"), Map.entry("mp3", "audio/mpeg"), Map.entry("opus", "audio/ogg"),
            Map.entry("ogg", "audio/ogg"), Map.entry("oga", "audio/ogg"), Map.entry("flac", "audio/flac"),
            Map.entry("wav", "audio/wav"), Map.entry("m4a", "audio/mp4"), Map.entry("ttf", "font/ttf"));

    private static final Pattern RANGE = Pattern.compile("bytes=(\\d+)-(\\d*)");

    private final HttpServer server;
    private final Map<String, Site> sites = new ConcurrentHashMap<>();
    private final Map<String, List<String>> missing = new ConcurrentHashMap<>();
    private final Map<String, Published> uploads = new ConcurrentHashMap<>();
    private final AtomicInteger count = new AtomicInteger();

    Origin() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::answer);
        server.start();
    }

    /** Serves files that are sent here, as they come. */
    Mounted mount(Published uploads, Site site) {
        var mounted = mount(site);
        this.uploads.put(mounted.address().replaceFirst(".*/(s\\d+)/", "$1"), uploads);
        return mounted;
    }

    /** Serves a site at an address of its own, which ends with a slash. */
    Mounted mount(Site site) {
        var key = "s" + count.incrementAndGet();
        var log = new CopyOnWriteArrayList<String>();
        missing.put(key, log);
        sites.put(key, site);
        return new Mounted("http://127.0.0.1:" + server.getAddress().getPort() + "/" + key + "/", log);
    }

    private void answer(HttpExchange exchange) throws IOException {
        try (exchange) {
            var path = exchange.getRequestURI().getPath();
            var slash = path.indexOf('/', 1);
            var key = slash < 0 ? "" : path.substring(1, slash);
            var name = path.substring(slash + 1);
            if (uploads.containsKey(key) && exchange.getRequestMethod().equals("PUT")) {
                receive(exchange, uploads.get(key), name);
                return;
            }
            var site = sites.get(key);
            Published.Body body;
            try {
                body = site == null ? null : site.find(name, exchange.getRequestURI().getRawQuery());
            } catch (Exception exception) {
                missing.get(key).add(name + ": " + exception);
                exchange.sendResponseHeaders(500, -1);
                return;
            }
            var headers = exchange.getResponseHeaders();
            headers.set("Cache-Control", "no-store");
            headers.set("Access-Control-Allow-Origin", "*");
            if (body == null) {
                if (site != null) {
                    missing.get(key).add(name);
                }
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            headers.set("Content-Type", TYPES.getOrDefault(name.substring(name.lastIndexOf('.') + 1),
                    "application/octet-stream"));
            send(exchange, body, name, key);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private static void receive(HttpExchange exchange, Published uploads, String name) throws IOException,
            InterruptedException {
        try (var sink = uploads.open(name); var input = exchange.getRequestBody()) {
            var buffer = new byte[8192];
            for (var read = input.read(buffer); read >= 0; read = input.read(buffer)) {
                sink.write(ByteBuffer.wrap(buffer, 0, read));
            }
            sink.finish();
        }
        exchange.sendResponseHeaders(200, -1);
    }

    private void send(HttpExchange exchange, Published.Body body, String name, String key) throws IOException,
            InterruptedException {
        var range = exchange.getRequestHeaders().getFirst("Range");
        var head = exchange.getRequestMethod().equals("HEAD");
        if (range != null) {
            var matcher = RANGE.matcher(range);
            if (!matcher.matches()) {
                throw new IOException("a range the server does not know: " + range);
            }
            var from = Integer.parseInt(matcher.group(1));
            var data = body.after(from);
            if (from >= data.length) {
                missing.get(key).add(name + " " + range + " of " + data.length);
                exchange.sendResponseHeaders(416, -1);
                return;
            }
            var to = matcher.group(2).isEmpty() ? data.length - 1
                    : (int) Math.min(data.length - 1, Long.parseLong(matcher.group(2)));
            exchange.getResponseHeaders().set("Content-Range", "bytes " + from + "-" + to + "/"
                    + (body.isComplete() ? data.length : "*"));
            exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
            exchange.sendResponseHeaders(206, head ? -1 : to - from + 1);
            if (!head) {
                exchange.getResponseBody().write(data, from, to - from + 1);
            }
            return;
        }
        if (body.isComplete()) {
            var data = body.bytes();
            exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
            exchange.sendResponseHeaders(200, head || data.length == 0 ? -1 : data.length);
            if (!head && data.length > 0) {
                exchange.getResponseBody().write(data);
            }
            return;
        }
        exchange.sendResponseHeaders(200, 0);
        var sent = 0;
        while (true) {
            // read before the bytes: a file completed in between has given them all
            var complete = body.isComplete();
            var data = complete ? body.bytes() : body.after(sent);
            exchange.getResponseBody().write(data, sent, data.length - sent);
            exchange.getResponseBody().flush();
            sent = data.length;
            if (complete) {
                return;
            }
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
