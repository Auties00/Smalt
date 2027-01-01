package com.github.auties00.smalt.harness.players;

import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Json;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Chrome without a window, driven over the DevTools protocol: a process of its own with a profile of its own, which is
 * deleted with it. No browser that already runs is touched.
 *
 * <p>The executable is the one {@code smalt.harness.chrome} ({@code SMALT_HARNESS_CHROME}) names, or that of the
 * system's usual place.
 */
final class Browser implements AutoCloseable {
    private static final Duration START = Duration.ofSeconds(60);

    /** What a command that waits for nothing in the page may take. */
    private static final Duration COMMAND = Duration.ofSeconds(60);

    private static Browser shared;

    private final Process process;
    private final Path profile;
    private final WebSocket socket;
    private final AtomicInteger ids = new AtomicInteger();
    private final Map<Integer, CompletableFuture<Object>> answers = new ConcurrentHashMap<>();

    /** Returns the browser of this test JVM, starting it when it does not run; a missing Chrome skips the case. */
    static synchronized Browser shared() throws Exception {
        if (shared == null || !shared.process.isAlive()) {
            if (shared == null) {
                Runtime.getRuntime().addShutdownHook(new Thread(Browser::stop));
            }
            shared = new Browser();
        }
        return shared;
    }

    private static synchronized void stop() {
        if (shared != null) {
            shared.close();
        }
    }

    private static Path executable() {
        var configured = Skip.setting("smalt.harness.chrome", "SMALT_HARNESS_CHROME");
        var candidates = configured.isBlank() ? List.of("C:/Program Files/Google/Chrome/Application/chrome.exe",
                "/usr/bin/google-chrome", "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome")
                : List.of(configured);
        return candidates.stream().map(Path::of).filter(Files::isRegularFile).findFirst().orElseThrow(() -> {
            if (Skip.requires("smalt.test.requireOracles", "SMALT_TEST_REQUIRE_ORACLES", "chrome")) {
                throw new AssertionError("Chrome is required and in none of " + candidates);
            }
            return Skip.now("oracle:chrome", "Chrome is in none of " + candidates);
        });
    }

    private Browser() throws Exception {
        var executable = executable();
        profile = Files.createTempDirectory(Scratch.directory("chrome"), "profile-").toAbsolutePath();
        var command = new ArrayList<>(List.of(executable.toString(), "--headless=new", "--remote-debugging-port=0",
                "--user-data-dir=" + profile, "--no-first-run", "--no-default-browser-check", "--disable-extensions",
                "--disable-sync", "--disable-background-networking", "--disable-component-update",
                "--disable-breakpad", "--no-proxy-server", "--mute-audio", "--window-size=1280,900",
                "--force-device-scale-factor=1", "--autoplay-policy=no-user-gesture-required",
                // pages play at full speed though no window shows them
                "--disable-background-timer-throttling", "--disable-renderer-backgrounding",
                "--disable-backgrounding-occluded-windows"));
        // the runners of CI allow no user namespaces, which the sandbox of Linux needs
        if ("true".equals(System.getenv("GITHUB_ACTIONS")) && System.getProperty("os.name").equals("Linux")) {
            command.add("--no-sandbox");
        }
        command.add("about:blank");
        var builder = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD);
        var temporary = Files.createDirectories(profile.resolve("tmp")).toString();
        builder.environment().putAll(Map.of("TEMP", temporary, "TMP", temporary, "TMPDIR", temporary));
        process = builder.start();
        var address = new CompletableFuture<String>();
        Thread.ofVirtual().start(() -> {
            // read to its end, or Chrome would block on a full pipe
            try (var lines = new BufferedReader(new InputStreamReader(process.getErrorStream(),
                    StandardCharsets.UTF_8))) {
                for (var line = lines.readLine(); line != null; line = lines.readLine()) {
                    if (line.startsWith("DevTools listening on ")) {
                        address.complete(line.substring("DevTools listening on ".length()).strip());
                    }
                }
            } catch (IOException exception) {
                address.completeExceptionally(exception);
            }
            address.completeExceptionally(new IllegalStateException("Chrome ended before it listened"));
        });
        try {
            socket = HttpClient.newHttpClient().newWebSocketBuilder().buildAsync(
                    URI.create(address.get(START.toMillis(), TimeUnit.MILLISECONDS)), new Listener())
                    .get(START.toMillis(), TimeUnit.MILLISECONDS);
        } catch (Exception exception) {
            close();
            throw exception;
        }
    }

    /** {@return the name and version of the browser} */
    String version() throws Exception {
        return Json.at(send(null, "Browser.getVersion", Map.of(), COMMAND), "product").toString();
    }

    /** Opens a page and waits until it has loaded. */
    Page open(String url) throws Exception {
        var target = Json.at(send(null, "Target.createTarget", Map.of("url", "about:blank"), COMMAND), "targetId")
                .toString();
        var session = Json.at(send(null, "Target.attachToTarget", Map.of("targetId", target, "flatten", true), COMMAND),
                "sessionId").toString();
        var page = new Page(target, session);
        try {
            var frame = page.send("Page.navigate", Map.of("url", url));
            if (Json.at(frame, "errorText") != null) {
                throw new IllegalStateException(url + ": " + Json.at(frame, "errorText"));
            }
            page.evaluate("new Promise(done => { const poll = () => location.href !== 'about:blank' "
                    + "&& document.readyState === 'complete' ? done(true) : setTimeout(poll, 10); poll(); })", COMMAND);
            return page;
        } catch (Exception exception) {
            page.close();
            throw exception;
        }
    }

    private Object send(String session, String method, Map<String, ?> parameters, Duration limit) throws Exception {
        var id = ids.incrementAndGet();
        var message = new LinkedHashMap<String, Object>();
        message.put("id", id);
        message.put("method", method);
        message.put("params", parameters);
        if (session != null) {
            message.put("sessionId", session);
        }
        var answer = new CompletableFuture<Object>();
        answers.put(id, answer);
        synchronized (socket) {
            socket.sendText(Json.write(message), true).get(COMMAND.toMillis(), TimeUnit.MILLISECONDS);
        }
        try {
            var result = answer.get(limit.toMillis(), TimeUnit.MILLISECONDS);
            if (Json.at(result, "error") != null) {
                throw new IllegalStateException(method + ": " + Json.write(Json.at(result, "error")));
            }
            return Json.at(result, "result");
        } catch (TimeoutException exception) {
            throw new IllegalStateException(method + " had no answer within " + limit, exception);
        } catch (ExecutionException exception) {
            throw new IllegalStateException(method + ": " + exception.getCause(), exception);
        } finally {
            answers.remove(id);
        }
    }

    @Override
    public void close() {
        var children = process.descendants().toList();
        process.destroy();
        children.forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try {
            process.waitFor(20, TimeUnit.SECONDS);
            for (var child : children) {
                child.onExit().get(20, TimeUnit.SECONDS);
            }
            try (var files = Files.walk(profile)) {
                for (var file : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(file);
                }
            }
        } catch (IOException | UncheckedIOException | ExecutionException | TimeoutException exception) {
            // the profile lies in target, which the next clean removes
            System.err.println("the profile of Chrome stays: " + exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    /** A page of the browser. */
    final class Page implements AutoCloseable {
        private final String target;
        private final String session;

        private Page(String target, String session) {
            this.target = target;
            this.session = session;
        }

        private Object send(String method, Map<String, ?> parameters) throws Exception {
            return Browser.this.send(session, method, parameters, COMMAND);
        }

        /**
         * Calls a function of the page and returns what it answers, or what its promise is fulfilled with.
         *
         * @param limit how long the answer may take
         * @param function the function
         * @param arguments its arguments, values {@link Json#write} writes
         */
        Object call(Duration limit, String function, Object... arguments) throws Exception {
            var list = new ArrayList<String>();
            for (var argument : arguments) {
                list.add(Json.write(argument));
            }
            return evaluate(function + "(" + String.join(", ", list) + ")", limit);
        }

        private Object evaluate(String expression, Duration limit) throws Exception {
            var answer = Browser.this.send(session, "Runtime.evaluate", Map.of("expression", expression,
                    "awaitPromise", true, "returnByValue", true), limit);
            var thrown = Json.at(answer, "exceptionDetails");
            if (thrown != null) {
                var description = Json.at(thrown, "exception", "description");
                throw new IllegalStateException("the page failed in " + expression + ": "
                        + (description == null ? Json.write(thrown) : description));
            }
            return Json.at(answer, "result", "value");
        }

        /** Returns a part of the page as Chrome draws it, a PNG file. */
        byte[] screenshot(int x, int y, int width, int height) throws Exception {
            var answer = send("Page.captureScreenshot", Map.of("format", "png", "clip",
                    Map.of("x", x, "y", y, "width", width, "height", height, "scale", 1)));
            return Base64.getDecoder().decode(Json.at(answer, "data").toString());
        }

        @Override
        public void close() throws Exception {
            Browser.this.send(null, "Target.closeTarget", Map.of("targetId", target), COMMAND);
        }
    }

    private final class Listener implements WebSocket.Listener {
        private final StringBuilder text = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            text.append(data);
            if (last) {
                var message = Json.parse(text.toString());
                text.setLength(0);
                if (Json.at(message, "id") instanceof Json.Num id) {
                    var answer = answers.get((int) id.value());
                    if (answer != null) {
                        answer.complete(message);
                    }
                }
            }
            socket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket socket, int status, String reason) {
            fail(new IllegalStateException("Chrome closed the connection: " + status + " " + reason));
            return null;
        }

        @Override
        public void onError(WebSocket socket, Throwable error) {
            fail(error);
        }

        private void fail(Throwable error) {
            answers.values().forEach(answer -> answer.completeExceptionally(error));
        }
    }
}
