package com.github.auties00.smalt.fuzz;

import com.code_intelligence.jazzer.junit.FuzzTest;
import com.github.auties00.smalt.container.packaging.LowLatencyPlaylists;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.testkit.fuzz.Fuzz;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

/**
 * Fuzz targets of the streaming protocols: the blocking playlist reloads of Low-Latency HLS
 * ({@link LowLatencyPlaylists#request(String, Duration)}).
 */
class StreamingFuzzTest {
    /**
     * Writes a playlist (the data after its first line, which is the request's query) through
     * {@link LowLatencyPlaylists} and requests it with the query, never waiting: every request is answered with a
     * status, and a playlist only with 200.
     */
    @FuzzTest
    void lowLatencyPlaylists(byte[] data) throws Exception {
        var run = Fuzz.start("LL-HLS playlists");
        var text = new String(data, StandardCharsets.UTF_8);
        var newline = text.indexOf('\n');
        var query = newline < 0 ? "" : text.substring(0, newline);
        var playlists = LowLatencyPlaylists.of(name -> MediaSink.memory());
        var sink = playlists.open("p.m3u8");
        sink.write(newline < 0 ? data : text.substring(newline + 1).getBytes(StandardCharsets.UTF_8));
        sink.finish();
        sink.close();
        var answered = false;
        for (var target : List.of("p.m3u8", "p.m3u8?" + query)) {
            var response = run.value("request " + target, () -> request(playlists, target)).orElseThrow();
            if (!List.of(200, 400, 503).contains(response.status())) {
                throw new AssertionError("status " + response.status() + " for " + target);
            }
            if (response.status() == 200 && !response.playlist().orElseThrow().equals(playlists.playlist("p.m3u8")
                    .orElseThrow())) {
                throw new AssertionError("a request answered with another playlist");
            }
            answered = response.status() == 200;
        }
        // a malformed query is refused before the playlist is looked up
        if (!List.of(400, 404).contains(request(playlists, "q.m3u8?" + query).status())) {
            throw new AssertionError("a playlist never written was answered");
        }
        if (answered) {
            run.output();
        }
    }

    /** Requests a playlist without waiting. */
    private static LowLatencyPlaylists.Response request(LowLatencyPlaylists playlists, String target) {
        try {
            return playlists.request(target, Duration.ZERO);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    static byte[] text(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
