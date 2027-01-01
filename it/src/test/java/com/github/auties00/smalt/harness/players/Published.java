package com.github.auties00.smalt.harness.players;

import com.github.auties00.smalt.container.packaging.PackageOutput;
import com.github.auties00.smalt.io.MediaSink;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The files of a presentation as a web server has them: a manifest or playlist appears once it is complete, a segment
 * from its first byte on, so that a request for one that is still written gets the bytes as they come.
 */
final class Published implements PackageOutput {
    /** A file, complete or still growing. */
    static final class Body {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private boolean complete;

        private Body() {
        }

        static Body of(byte[] data) {
            var body = new Body();
            body.append(data, 0, data.length);
            body.complete();
            return body;
        }

        private synchronized void append(byte[] data, int offset, int length) {
            bytes.write(data, offset, length);
            notifyAll();
        }

        private synchronized void complete() {
            complete = true;
            notifyAll();
        }

        /** {@return whether the file has all its bytes} */
        synchronized boolean isComplete() {
            return complete;
        }

        /** {@return the bytes written so far} */
        synchronized byte[] bytes() {
            return bytes.toByteArray();
        }

        /** Waits for bytes past a position; returns what there is, the bytes up to the position at the end. */
        synchronized byte[] after(int position) throws InterruptedException {
            while (!complete && bytes.size() <= position) {
                wait();
            }
            return bytes.toByteArray();
        }
    }

    private final Map<String, Body> files = new ConcurrentHashMap<>();
    private final Map<String, List<String>> versions = new ConcurrentHashMap<>();
    /** Every name that was ever there, also of files that were deleted since. */
    private final java.util.Set<String> names = ConcurrentHashMap.newKeySet();

    /** {@return a presentation without files} */
    static Published of() {
        return new Published();
    }

    /** Reads the files another packager wrote into a directory. */
    static Published of(Path directory) throws IOException {
        var published = new Published();
        try (var list = Files.list(directory)) {
            for (var file : list.toList()) {
                published.files.put(file.getFileName().toString(), Body.of(Files.readAllBytes(file)));
            }
        }
        return published;
    }

    static boolean isManifest(String name) {
        return name.endsWith(".m3u8") || name.endsWith(".mpd");
    }

    @Override
    public MediaSink open(String name) {
        var body = new Body();
        if (!isManifest(name)) {
            names.add(name);
            files.put(name, body);
        }
        return new MediaSink() {
            private long position;

            @Override
            public long position() {
                return position;
            }

            @Override
            public void position(long position) {
                throw new UnsupportedOperationException("a published file grows at its end only");
            }

            @Override
            public boolean isSeekable() {
                return false;
            }

            @Override
            public void write(ByteBuffer data) {
                var bytes = new byte[data.remaining()];
                data.get(bytes);
                body.append(bytes, 0, bytes.length);
                position += bytes.length;
            }

            @Override
            public void finish() {
                body.complete();
                if (isManifest(name)) {
                    files.put(name, body);
                    versions.computeIfAbsent(name, key -> new CopyOnWriteArrayList<>()).add(new String(body.bytes(),
                            StandardCharsets.UTF_8));
                }
            }

            @Override
            public void close() {
                // a file that was given up keeps nobody waiting
                body.complete();
            }
        };
    }

    @Override
    public void delete(String name) {
        files.remove(name);
    }

    /** Adds a file, or replaces it. */
    void put(String name, byte[] data) {
        files.put(name, Body.of(data));
    }

    /** {@return a file, or {@code null} when there is none} */
    Body file(String name) {
        return files.get(name);
    }

    /** {@return whether a segment was ever there, if only for a while} */
    boolean wasThere(String name) {
        return names.contains(name) || files.containsKey(name);
    }

    /** {@return the text of a file} */
    String text(String name) {
        return new String(files.get(name).bytes(), StandardCharsets.UTF_8);
    }

    /** {@return the names of the files, sorted} */
    List<String> names() {
        return List.copyOf(new TreeMap<>(files).keySet());
    }

    /** {@return the versions a manifest went through, oldest first} */
    List<String> versions(String name) {
        return List.copyOf(versions.getOrDefault(name, List.of()));
    }

    /** Writes the files into a directory. */
    Path write(Path directory) throws IOException {
        Files.createDirectories(directory);
        for (var name : names()) {
            Files.write(directory.resolve(name), files.get(name).bytes());
        }
        return directory;
    }
}
