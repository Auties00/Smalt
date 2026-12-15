package com.github.auties00.smalt;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.probe.ProbeAccess;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.probe.MediaInfo;
import com.github.auties00.smalt.probe.ProbeOptions;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Describes media files from their headers: the facade of the {@code probe} package.
 *
 * <p>{@link #probe(MediaSource)} recognizes the content (never the file name), then describes an
 * image (format, size, bit depth, transparency, orientation, animation frame count and loops) or
 * a container (format, duration, overall bit rate, metadata tags, chapters, cover art, and per
 * track the codec with its profile and level, the picture size, orientation, frame rate, sample
 * aspect ratio, scan, color description with HDR metadata and chroma siting, bit depth, the sampling
 * rate, channels and bits per sample, the language and the track's tags). No pixel or sample is
 * decoded; the demuxer reads the container headers, as opening it for playback does, and the
 * codec configuration records are parsed in core, so a probe needs no codec artifact.
 *
 * <p>{@link #probe(byte[])} describes a file in memory without declaring the {@link IOException} and
 * {@link InterruptedException} of reading a source.
 *
 * <p>The class is stateless and thread-safe.
 *
 * @apiNote This is the in-process replacement for running {@code ffprobe}: the field names and
 * the spelling of profiles and normalized tag names follow ffprobe's where both describe the same
 * thing.
 */
public final class Media {
    /**
     * Prevents instantiation.
     */
    private Media() {
        throw new AssertionError();
    }

    /**
     * Describes a media file with {@link ProbeOptions#defaults()}.
     *
     * @param source the input, read from offset zero; not closed
     * @return the description
     * @throws NullPointerException         if {@code source} is {@code null}
     * @throws IOException            if reading the source fails
     * @throws MediaException.Malformed     if the headers are corrupt
     * @throws MediaException.Unsupported   if the input is neither a recognized image nor a
     *                                      recognized container
     * @throws MediaException.LimitExceeded if a declared size exceeds the default limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static MediaInfo probe(MediaSource source) throws IOException, MediaException, InterruptedException {
        return probe(source, ProbeOptions.defaults());
    }

    /**
     * Describes a media file.
     *
     * @param source  the input, read from offset zero; not closed
     * @param options the limits and what to read beyond the headers
     * @return the description
     * @throws NullPointerException         if an argument is {@code null}
     * @throws IOException            if reading the source fails
     * @throws MediaException.Malformed     if the headers are corrupt
     * @throws MediaException.Unsupported   if the input is neither a recognized image nor a
     *                                      recognized container
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits of
     *                                      {@code options}
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static MediaInfo probe(MediaSource source, ProbeOptions options) throws IOException, MediaException,
            InterruptedException {
        return ProbeAccess.probe(source, options);
    }

    /**
     * Describes a media file in memory with {@link ProbeOptions#defaults()}, as {@link #probe(MediaSource)} does.
     *
     * @param data the file; not copied, and not modified
     * @return the description
     * @throws MediaException.Malformed if the headers are corrupt or end early
     * @throws MediaException.Unsupported if the input is neither a recognized image nor a recognized container, or
     * is an HLS playlist or a DASH manifest
     * @throws MediaException.LimitExceeded if a declared size exceeds the default limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see #probe(byte[], ProbeOptions)
     */
    public static MediaInfo probe(byte[] data) throws MediaException, InterruptedException {
        return probe(data, ProbeOptions.defaults());
    }

    /**
     * Describes a media file in memory, as {@link #probe(MediaSource, ProbeOptions)} does.
     *
     * <p>Only the given bytes are read. An HLS playlist or a DASH manifest, a presentation whose media are other
     * files, is {@link MediaException.Unsupported}; probe it through a {@link MediaSource} instead.
     *
     * @param data the file; not copied, and not modified
     * @param options the limits and what to read beyond the headers
     * @return the description
     * @throws MediaException.Malformed if the headers are corrupt or end early
     * @throws MediaException.Unsupported if the input is neither a recognized image nor a recognized container, or
     * is an HLS playlist or a DASH manifest
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits of {@code options}
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static MediaInfo probe(byte[] data, ProbeOptions options) throws MediaException, InterruptedException {
        return ProbeAccess.probe(data, options);
    }

    /**
     * Describes a media file on disk with {@link ProbeOptions#defaults()}; the file is opened and
     * closed by this method.
     *
     * @param file the file, opened and closed by this method
     * @return the description
     * @throws IOException if the file cannot be read
     * @throws MediaException.Malformed if the headers are corrupt
     * @throws MediaException.Unsupported if the file is neither a recognized image nor a recognized
     *     container
     * @throws MediaException.LimitExceeded if a declared size exceeds the default limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static MediaInfo probe(Path file) throws IOException, MediaException, InterruptedException {
        return probe(file, ProbeOptions.defaults());
    }

    /**
     * Describes a media file on disk; the file is opened and closed by this method.
     *
     * @param file the file, opened and closed by this method
     * @param options the limits and what to read beyond the headers
     * @return the description
     * @throws IOException if the file cannot be read
     * @throws MediaException.Malformed if the headers are corrupt
     * @throws MediaException.Unsupported if the file is neither a recognized image nor a recognized
     *     container
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits of {@code options}
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public static MediaInfo probe(Path file, ProbeOptions options) throws IOException, MediaException,
            InterruptedException {
        Objects.requireNonNull(options, "options");
        try (var source = MediaSource.of(file)) {
            return probe(source, options);
        }
    }
}
