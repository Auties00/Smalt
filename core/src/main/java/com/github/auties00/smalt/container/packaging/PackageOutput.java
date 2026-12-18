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
 * <p>A file whose writing an interrupt ends is written again: the packager closes it unfinished, {@linkplain
 * #delete(String) deletes} it, and opens it again by the same name, before any later file, when the call is made
 * again; a call that was taken back may also open again files it had completed, each replacing the previous content.
 * The single file of a byte-range stream stays open: what an interrupted segment wrote to it is cut off with {@link
 * MediaSink#position(long)} and {@link MediaSink#truncate(long)} when its sink is seekable, and its sink otherwise
 * gets each segment or part in one write, which an interrupt does not split.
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
