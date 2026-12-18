package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.io.MediaSink;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Opens the files a {@link Packager} writes: playlists, manifests and segments.
 *
 * <p>Names are plain file names without directories, such as {@code master.m3u8} or
 * {@code r0_00001.ts}; manifests refer to the segments by those names, so the files must end up
 * side by side wherever they are served from. The packager writes each file in order, never
 * repositions it, and once it is written {@linkplain MediaSink#finish() finishes} and closes it;
 * a file the packager closes without finishing it, because packaging failed, is abandoned. The
 * playlists and the manifest of an event or live presentation are opened again for every update,
 * and each update replaces the previous content.
 *
 * <p>Interrupts: an {@link #open(String)}, a {@link #delete(String)} or a call of a file's sink that ends with
 * {@link InterruptedException} must have had no effect (the contract of {@link MediaSink}). The packager then makes the
 * same operation again, and every later one in their order, at the start of its next call, so the files end up as those
 * of a run that was never interrupted; a file is never left half written because of an interrupt. A finish that is
 * interrupted is taken back: the files it created are deleted and the files it appended to are cut back with
 * {@link MediaSink#truncate(long)}, which the sinks of a seekable output must therefore implement.
 */
@FunctionalInterface
public interface PackageOutput {
    /**
     * Opens a file for writing.
     *
     * @param name the file name
     * @return the sink, which the packager finishes and closes
     * @throws IOException if the file cannot be created
     * @throws InterruptedException if the thread is interrupted while it waits for the file
     */
    MediaSink open(String name) throws IOException, InterruptedException;

    /**
     * Deletes a file the packager wrote and no longer lists: a segment that left a live window (see
     * {@link PackagingOptions#removeExpiredSegments()}).
     *
     * @implSpec The default implementation keeps the file.
     * @param name the file name
     * @throws IOException if the file cannot be deleted
     * @throws InterruptedException if the thread is interrupted while it waits for the deletion
     */
    default void delete(String name) throws IOException, InterruptedException {
        Objects.requireNonNull(name, "name");
    }

    /**
     * Returns an output that writes the files into a directory, creating it when needed, replacing files of the
     * same names and deleting the files {@link #delete(String)} names.
     *
     * @param directory the directory to write into
     * @return the output
     */
    static PackageOutput directory(Path directory) {
        Objects.requireNonNull(directory, "directory");
        return new PackageOutput() {
            @Override
            public MediaSink open(String name) throws IOException {
                Files.createDirectories(directory);
                return MediaSink.of(directory.resolve(name));
            }

            @Override
            public void delete(String name) throws IOException {
                Files.deleteIfExists(directory.resolve(name));
            }
        };
    }
}
