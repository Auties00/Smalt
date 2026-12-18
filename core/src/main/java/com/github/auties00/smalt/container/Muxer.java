package com.github.auties00.smalt.container;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;

import java.io.IOException;
import java.util.Objects;

/**
 * Writes the packets of one or more elementary streams into a container.
 *
 * <p>Every track is declared with {@link #addTrack(Track)} before the first packet, except that a
 * muxer whose {@link #supportsLateTracks()} holds also takes tracks declared later, such as those a
 * {@link Demuxer} finds while reading; the track's {@link Track#id()} is the identifier later packets
 * carry. Packets of each track arrive in decoding order through {@link #writePacket(Packet)}; the
 * muxer interleaves tracks itself.
 * {@link #finish()} completes the file (indexes, trailer); an instance that is closed without
 * finishing leaves incomplete output.
 *
 * <p>An interrupt never leaves a call half done. One that ends with {@link InterruptedException} had no effect: the
 * same call can be made again, another one can be made instead, and the finished file is the one of a run without the
 * interrupt. A call that is interrupted once its bytes are on their way completes instead and returns with the
 * interrupt status set; what the sink did not take by then goes to it before anything else when the next call is made.
 * One case cannot be taken back: a {@link #finish()} that copies much media data it held back, as a fast start MP4 file
 * needs, to a sink that is not {@linkplain com.github.auties00.smalt.io.MediaSink#isSeekable() seekable}. When it is
 * interrupted after the sink took a part of it, {@link #finish()} goes on where it stopped, and every other call but
 * {@link #close()} throws {@link IllegalStateException}. After an {@link IOException} of the sink only {@link #close()}
 * is of use.
 *
 * @implSpec Implementations must reject a packet for an undeclared track, a track added after the first packet unless
 * {@link #supportsLateTracks()} holds, and a codec the container cannot carry with {@link IllegalArgumentException} or
 * {@link IllegalStateException}, and must translate output failures into {@link IOException}. A call that throws
 * {@link InterruptedException} must have had no effect, as described above.
 */
public interface Muxer extends AutoCloseable {
    /**
     * Declares a track.
     *
     * @param track the track description; its id must be unique within this muxer
     * @throws IllegalArgumentException if the id is already used or the container cannot carry the codec
     * @throws IllegalStateException if a packet was already written and {@link #supportsLateTracks()} does not
     * hold, or the muxer is finished
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the muxer reads the track's codec configuration to write it (an AAC
     * {@code AudioSpecificConfig}, a {@code WAVEFORMATEX} structure) and that configuration is corrupt
     * @throws MediaException.Unsupported if the muxer cannot carry the track under its options, such as an
     * encrypted PCM track of a progressive MP4 file
     * @throws MediaException.LimitExceeded if the codec configuration the muxer reads exceeds the default limits
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    void addTrack(Track track) throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, InterruptedException;

    /**
     * Returns whether {@link #addTrack(Track)} takes a track after packets were written.
     *
     * <p>A late track is written as the tracks declared before the first packet are, from its own
     * first packet on; the earlier tracks are not affected.
     *
     * @implSpec The default implementation returns {@code false}. An implementation's answer does not
     * change once a packet was written.
     *
     * @return {@code true} when tracks may be declared after the first packet
     */
    default boolean supportsLateTracks() {
        return false;
    }

    /**
     * Returns whether {@link #setTags(MediaTags)} is supported.
     *
     * @implSpec The default implementation returns {@code false}.
     *
     * @return {@code true} when the container stores tags, pictures and chapters
     */
    default boolean supportsTags() {
        return false;
    }

    /**
     * Returns whether the muxer stores transparent video as a second coded stream: the
     * {@linkplain com.github.auties00.smalt.track.PacketSideData#alphaFrame() alpha frames} of a
     * track that {@linkplain com.github.auties00.smalt.track.VideoTrack#hasAlpha() carries alpha}.
     *
     * <p>A muxer that returns {@code false} drops the alpha frames of the packets it writes.
     *
     * @implSpec The default implementation returns {@code false}.
     *
     * @return {@code true} when the container stores the alpha frames
     */
    default boolean supportsAlpha() {
        return false;
    }

    /**
     * Sets the tags, attached pictures (cover art) and chapters the output carries.
     *
     * <p>The tags are written in the container's own form: an iTunes {@code ilst} and a Nero
     * {@code chpl} box for MP4 (with a QuickTime chapter track, and a timecode track for a {@code timecode}
     * tag, from {@code Mp4Muxer}), {@code Tags}, {@code Chapters} (every {@linkplain MediaTags#editions() edition},
     * nested chapters and localized titles included) and {@code Attachments} (pictures and
     * {@linkplain MediaTags#attachments() other files}) for Matroska, Vorbis comments for Ogg and FLAC (with a
     * {@code CUESHEET} block for the chapters of native FLAC), ID3v2 for MP3, ADTS and AMR, the
     * {@code LIST/INFO} and {@code id3 } chunks, the Broadcast Wave and sampler chunks and cue points for WAV,
     * the text, {@code ID3 }, {@code MARK} and {@code INST} chunks for AIFF, the {@code info} chunk for CAF. The
     * {@linkplain MediaTags#xmp() XMP packet} goes in a top-level {@code uuid} box (or a {@code udta/XMP_} atom of a
     * QuickTime movie) from the MP4 muxers, a {@code PRIV} frame of the ID3v2 tag, a WAV {@code _PMX} chunk and an
     * AIFF {@code APPL} chunk; the other containers do not store it. QuickTime keyed metadata keys (reverse-DNS names
     * such as {@code com.apple.quicktime.make}) go to a keyed metadata box and the {@code loci} key to a 3GPP location
     * box in MP4. Formats that store a single edition write the chapters of the default one, and formats
     * without nested
     * chapters or localized titles write the top-level chapters and their
     * {@linkplain Chapter#title() titles}. The {@linkplain MediaTags#tracks() track tags} of the declared tracks
     * become their names, tags and dispositions in MP4, Matroska and MPEG-TS, as
     * {@link com.github.auties00.smalt.metadata.TrackTags TrackTags} lists; track tags naming no declared track are
     * ignored. A later call replaces the tags of an earlier one. A value the container cannot hold is rejected
     * by this call, checked against the tracks declared before it, so that the tags can be reduced before the first
     * packet; a call that throws leaves the tags of an earlier call in place.
     *
     * @implSpec The default implementation throws {@link MediaException.Unsupported}. Implementations must accept the
     * call until the first packet is written.
     *
     * @param tags the tags, pictures and chapters to write
     * @throws IllegalStateException if a packet was already written
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if the container cannot store tags, or cannot store a value of the tags in
     * its form
     * @throws MediaException.CapacityExceeded if a value outgrows what the container's form holds
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    default void setTags(MediaTags tags) throws IOException, MediaException.Unsupported,
            MediaException.CapacityExceeded, InterruptedException {
        throw new MediaException.Unsupported.Feature("container", getClass().getSimpleName() + " cannot store tags");
    }

    /**
     * Writes one packet.
     *
     * <p>A packet whose side data carries a
     * {@link com.github.auties00.smalt.track.PacketSideData#newCodecConfig() new codec configuration}
     * that differs from the one in use changes the configuration of its track from that packet on:
     * a container that stores several configurations per track stores the new one, a container
     * whose packets can carry it in band (H.264 and HEVC parameter sets, an ADTS header) writes it
     * there, frames that describe themselves (VP8, VP9, AV1) are written as they are, and any other
     * container rejects the packet. Packets flagged
     * {@link com.github.auties00.smalt.track.PacketFlag#DISCARD} are written as any other packet,
     * or marked as decoded but not presented where the container can say so (Matroska).
     *
     * @param packet the next packet of its track, in decoding order
     * @throws IllegalArgumentException if the packet's track was not declared
     * @throws IllegalStateException if the muxer is finished
     * @throws IOException if writing the output fails
     * @throws MediaException.Malformed if the muxer reads the packet's data to write it (the NAL units of an
     * H.264 or HEVC packet it encrypts, a subtitle document it merges) and that data is corrupt
     * @throws MediaException.Unsupported if the packet changes its track's codec configuration and
     * the container cannot store the change
     * @throws MediaException.LimitExceeded if the packet data the muxer reads exceeds the default limits
     * @throws MediaException.CapacityExceeded if the packet makes the output exceed what the container can
     * represent
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    void writePacket(Packet packet) throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException;

    /**
     * Replaces the codec configuration of a declared track with the final form its encoder
     * reports once flushed, such as a FLAC {@code STREAMINFO} that carries the stream's length and
     * MD5 signature, and a filled seek table.
     *
     * <p>Call it after the track's last packet and before {@link #finish()}. A muxer stores the new
     * configuration where it stores the old one when it still can: before writing it, or by
     * rewriting it in place on a seekable sink when both forms have the same length. Otherwise the
     * configuration written first stays, which must therefore be valid on its own.
     *
     * @implSpec The default implementation does nothing.
     *
     * @param trackId the declared track's identifier
     * @param config the final configuration, in the form {@link Track#codecConfig()} describes
     * @throws IllegalArgumentException if the track was not declared
     * @throws IOException if rewriting the output fails
     * @throws MediaException.Malformed if the muxer reads the configuration to store it (a FLAC
     * {@code STREAMINFO} block, an ALAC magic cookie) and that configuration is corrupt
     * @throws MediaException.CapacityExceeded if the output cannot hold the new configuration where the old one
     * was written
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    default void updateCodecConfig(int trackId, byte[] config)
            throws IOException, MediaException.Malformed, MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(config, "config");
    }

    /**
     * Completes the output.
     *
     * @throws IllegalStateException if the muxer is already finished
     * @throws IOException if writing the output fails
     * @throws MediaException.Malformed if the muxer parses data it held back (the subtitle documents it merges)
     * and that data is corrupt
     * @throws MediaException.LimitExceeded if data the muxer parses exceeds the default limits
     * @throws MediaException.CapacityExceeded if the completed output exceeds what the container can represent
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    void finish() throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException;

    /**
     * Releases the muxer's resources, including temporary files; the caller's output is not
     * closed.
     */
    @Override
    void close();
}
