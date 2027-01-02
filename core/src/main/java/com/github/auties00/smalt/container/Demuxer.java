package com.github.auties00.smalt.container;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Splits a container into the packets of its elementary streams.
 *
 * <p>{@link #read()} returns the packets of every track interleaved in file order until the end of
 * the input; callers ignore the tracks they do not need. Every packet belongs to a track that
 * {@link #tracks()} lists by the time the packet is returned. The track list is usually complete once
 * the demuxer is constructed. A demuxer that can only find some tracks by reading (the later links of
 * a chained Ogg stream read once, for example) appends each such track to {@link #tracks()} before
 * {@link #read()} returns the track's first packet, with an identifier no other track has; the tracks
 * listed before keep their place and description, so a list returned earlier is a prefix of a later
 * one. A caller that meets a packet of a track it has not seen looks the track up in a fresh
 * {@link #tracks()}.
 *
 * <p>Seeking follows the contract shared by every Smalt reader. {@link #seek(long)} positions the
 * demuxer on key frames: afterwards {@link #read()} returns, for every track, packets starting at
 * the last packet at or before the requested time that a decoder can start from (a key frame, or
 * any packet of a track whose packets are all independent), so a decoder reset at that point
 * decodes correctly and a caller that wants sample-accurate output discards what precedes the
 * requested time. Demuxers that cannot seek report {@code false} from {@link #isSeekable()}.
 *
 * <p>A call that ends with {@link InterruptedException} had no effect: the same call made again returns what it would
 * have returned without the interrupt, and any other call works as if the interrupted one had never been made. The same
 * holds for a {@link #seek(long)} that fails in any other way. A {@link #read()} that ends with {@link IOException} or
 * {@link MediaException} is not taken back; where the demuxer goes on then depends on the container.
 *
 * @implSpec
 * Implementations must raise {@link MediaException.Malformed} for a corrupt container rather than
 * any unchecked runtime exception, must bound every size they read from the input before
 * allocating, and must terminate on every input, including cyclic or self-referencing structures. A call
 * that ends with {@link InterruptedException} must leave the demuxer as it was: an implementation waits before it
 * changes anything, or takes its changes back. A read of the source that an interrupt ended may be made again with the
 * same arguments.
 */
public interface Demuxer extends AutoCloseable {
    /**
     * Returns the recognized container format.
     *
     * @return the format
     */
    ContainerFormat format();

    /**
     * Returns the short name of the recognized container, which identifies a container that
     * {@link ContainerFormat} does not name.
     *
     * <p>A demuxer of a {@link com.github.auties00.smalt.spi.ContainerProvider} of {@link ContainerFormat#OTHER}
     * returns the provider's {@linkplain com.github.auties00.smalt.spi.ContainerProvider#name() name}.
     *
     * @implSpec The default implementation returns {@link ContainerFormat#shortName()} of {@link #format()}.
     *
     * @return the name, for example {@code "matroska"}
     */
    default String formatName() {
        return format().shortName();
    }

    /**
     * Returns every elementary stream of the container found so far, in container order.
     *
     * <p>The list is a snapshot: it does not change after it is returned. It holds every track of the
     * container except those the demuxer finds while reading, which a later call lists after them,
     * as the class description explains.
     *
     * @return the tracks; unmodifiable
     */
    List<Track> tracks();

    /**
     * Returns the container-level metadata tags, such as title or creation time.
     *
     * @return the tags keyed by their container-specific name; unmodifiable
     */
    Map<String, String> metadata();

    /**
     * Returns the metadata tags that describe one track, such as its title or the encoder that
     * produced it.
     *
     * @implSpec The default implementation returns an empty map.
     *
     * @param trackId the identifier of the track
     * @return the tags keyed by their container-specific name; unmodifiable, empty for an unknown
     *         track
     */
    default Map<String, String> trackMetadata(int trackId) {
        return Map.of();
    }

    /**
     * Returns the dispositions the container flags one track with, such as the default track or forced subtitles.
     *
     * @implSpec The default implementation returns an empty set.
     *
     * @param trackId the identifier of the track
     * @return the dispositions; unmodifiable, empty for an unknown track or a container that stores none
     */
    default Set<TrackDisposition> trackDisposition(int trackId) {
        return Set.of();
    }

    /**
     * Returns the chapters of the presentation, in start order.
     *
     * @implSpec The default implementation returns an empty list.
     *
     * @return the chapters; unmodifiable
     * @throws IOException if reading the source fails
     * @throws InterruptedException if the thread is interrupted
     */
    default List<Chapter> chapters() throws IOException, InterruptedException {
        return List.of();
    }

    /**
     * Returns every chapter edition of the presentation, in container order.
     *
     * <p>Only Matroska stores several editions; the chapters of every other container form one edition.
     * {@link #chapters()} returns the chapters of the {@linkplain ChapterEdition#defaultIndex default} one.
     *
     * @implSpec The default implementation returns one edition holding {@link #chapters()}, or none when there are
     * no chapters.
     *
     * @return the editions; unmodifiable
     * @throws IOException if reading the source fails
     * @throws InterruptedException if the thread is interrupted
     */
    default List<ChapterEdition> chapterEditions() throws IOException, InterruptedException {
        var chapters = chapters();
        return chapters.isEmpty() ? List.of() : List.of(ChapterEdition.of(chapters));
    }

    /**
     * Returns the files embedded in the container that are not pictures, such as the fonts of
     * subtitle tracks, in container order.
     *
     * @implSpec The default implementation returns an empty list.
     *
     * @return the attachments; unmodifiable
     */
    default List<Attachment> attachments() {
        return List.of();
    }

    /**
     * Returns the time address the container gives the first frame of the presentation, from a
     * timecode track or tag.
     *
     * @implSpec The default implementation returns an empty optional.
     *
     * @return the timecode, or empty when the container declares none
     */
    default Optional<Timecode> timecode() {
        return Optional.empty();
    }

    /**
     * Returns the pictures embedded in the container, such as cover art, in container order.
     *
     * @implSpec The default implementation returns an empty list.
     *
     * @return the pictures; unmodifiable
     */
    default List<AttachedPicture> attachedPictures() {
        return List.of();
    }

    /**
     * Returns the duration of the whole presentation: the time its last track ends, counted from time zero, which a
     * track that starts late does not move.
     *
     * <p>A duration unknown when the demuxer was created may become known once every packet was read; the tracks, which
     * never change, keep an unknown one.
     *
     * @return the duration in microseconds, or {@code -1} when unknown
     * @throws IOException if reading the source fails
     * @throws MediaException if the demuxer reads the input to find the duration and it is damaged, unsupported or
     * above the limits
     * @throws InterruptedException if the thread is interrupted
     */
    long durationMicros() throws IOException, MediaException, InterruptedException;

    /**
     * Reads the next packet in file order.
     *
     * @return the packet, or {@code null} at the end of the input
     * @throws IOException        if reading the source fails
     * @throws MediaException.Malformed if the container is corrupt
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    Packet read() throws IOException, MediaException, InterruptedException;

    /**
     * Returns whether {@link #seek(long)} is supported.
     *
     * @implSpec The default implementation returns {@code false}.
     *
     * @return {@code true} when the demuxer can seek
     */
    default boolean isSeekable() {
        return false;
    }

    /**
     * Positions the demuxer at the key frame at or before a presentation time.
     *
     * <p>After the call, {@link #read()} returns, for each track, packets starting at the last
     * packet whose presentation time is at or before {@code micros} and from which decoding can
     * start; packets of all tracks stay interleaved in file order. A time before the first packet
     * positions at the start of the input, and a time at or past the end of every track makes the
     * next {@link #read()} return {@code null}. Seeking resets nothing in the caller's decoders:
     * a caller that decodes resets or recreates them.
     *
     * @implSpec The default implementation throws {@link UnsupportedOperationException}.
     * Implementations must leave the demuxer usable after a failed seek, positioned where it was.
     *
     * @param micros the presentation time in microseconds
     * @throws UnsupportedOperationException if the demuxer cannot seek ({@link #isSeekable()} is {@code false}),
     * except for the targets an implementation documents that it reaches without being seekable
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the index needed to seek is corrupt
     * @throws MediaException.Unsupported if seeking to this target needs data the demuxer can no longer read
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    default void seek(long micros) throws IOException, MediaException, InterruptedException {
        throw new UnsupportedOperationException(format().name().toLowerCase(Locale.ROOT)
                + " demuxing cannot seek");
    }

    /**
     * Releases the demuxer's resources; the underlying source is not closed.
     *
     * <p>The default implementation holds none and does nothing.
     */
    @Override
    default void close() {
    }
}
