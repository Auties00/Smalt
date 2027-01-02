package com.github.auties00.smalt.transcode;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.IoSupplier;
import com.github.auties00.smalt.internal.tags.TagCarry;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.TagMode;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Objects;

/**
 * Declares the output tracks of a transcode to its muxer once all of them are known, holding the
 * packets that arrive before that.
 *
 * <p>A muxer takes every track before the first packet, but an encoded video track is only known
 * once the first frame is decoded (its size and the encoder's configuration follow from it), while
 * other streams may already produce packets. Track identifiers are reserved up front, in output
 * order; each stream declares its track when it knows it, and once every reserved track is
 * declared the muxer is created, the tracks are added to it in identifier order and the held
 * packets are written. Nothing reaches the output before that, so a transcode that fails while it
 * prepares its streams leaves the output untouched. The tags set by {@link #tags} are given to the muxer
 * once its tracks are added, before the held packets. A stream found while the input is read reserves its
 * track with {@link #reserveLate()}: before the muxer exists it joins the tracks the muxer is created with,
 * and afterwards its declaration adds it to a muxer that {@linkplain Muxer#supportsLateTracks() takes late
 * tracks}.
 *
 * <p>An instance is not thread-safe.
 */
final class OutputMuxer implements AutoCloseable {
    /**
     * Creates the muxer once every track is declared.
     */
    private final IoSupplier<Muxer, MediaException> factory;

    /**
     * The muxer receiving the tracks and packets, or {@code null} before every track is declared.
     */
    private Muxer muxer;

    /**
     * The declared tracks, indexed by identifier minus one; grown by {@link #reserveLate()}.
     */
    private Track[] tracks;

    /**
     * The packets written before every track was declared, in arrival order.
     */
    private final ArrayDeque<Packet> held;

    /**
     * The payload bytes of {@link #held}.
     */
    private long heldBytes;

    private int reserved;
    private int declared;

    /**
     * Whether no packet was written.
     */
    private boolean empty = true;

    /**
     * Whether the tracks were added to the muxer.
     */
    private boolean started;

    /**
     * The tags of the output, on its terms, or {@code null} to set none.
     */
    private MediaTags tags;

    /**
     * What the output carries, set with {@link #tags}.
     */
    private TagMode tagMode;

    /**
     * The limits, whose byte bound caps the payload held.
     */
    private final MediaLimits limits;

    /**
     * The tags of the options, or {@code null}.
     */
    private MediaTags givenTags;

    /**
     * Constructs an instance.
     *
     * @param factory creates the muxer, which this instance then owns
     * @param capacity the number of output tracks
     * @param limits the limits, whose {@link MediaLimits#maxBytes()} bounds the payload held before every track is
     * declared
     */
    OutputMuxer(IoSupplier<Muxer, MediaException> factory, int capacity, MediaLimits limits) {
        this.factory = Objects.requireNonNull(factory, "factory");
        this.limits = Objects.requireNonNull(limits, "limits");
        this.tracks = new Track[capacity];
        this.held = new ArrayDeque<>();
    }

    /**
     * Reserves the identifier of the next output track.
     *
     * @return the identifier, counted from one
     * @throws IllegalStateException if every identifier is reserved
     */
    int reserve() {
        if (reserved == tracks.length) {
            throw new IllegalStateException("every output track is reserved");
        }
        return ++reserved;
    }

    /**
     * Reserves the identifier of an output track for a stream found while the input is read.
     *
     * @return the identifier, counted from one, after every identifier reserved before
     * @throws IllegalStateException if the muxer exists and does not take tracks after packets
     */
    int reserveLate() {
        if (started && !muxer.supportsLateTracks()) {
            throw new IllegalStateException("the muxer takes no track after its first packet");
        }
        if (reserved == tracks.length) {
            tracks = Arrays.copyOf(tracks, tracks.length + 1);
        }
        return ++reserved;
    }

    /**
     * {@return whether a stream found while the input is read can still get an output track: before the muxer
     * exists, or when it takes tracks after packets}
     */
    boolean acceptsLate() {
        return !started || muxer.supportsLateTracks();
    }

    /**
     * Declares a reserved track; the last declaration adds every track to the muxer and writes the
     * held packets, and a track reserved late after that is added to the muxer at once.
     *
     * @param track the track, whose identifier was reserved
     * @throws IllegalArgumentException if the muxer rejects a track
     * @throws IllegalStateException if the track was already declared
     * @throws IOException if writing the sink fails
     * @throws MediaException if the content cannot be handled
     * @throws InterruptedException if the thread is interrupted
     */
    void declare(Track track) throws IOException, MediaException, InterruptedException {
        var index = track.id() - 1;
        if (index < 0 || index >= reserved || tracks[index] != null) {
            throw new IllegalStateException("output track " + track.id() + " is not reserved or already declared");
        }
        tracks[index] = track;
        if (started) {
            muxer.addTrack(track);
            declared++;
        } else if (++declared == reserved) {
            start();
        }
    }

    /**
     * Sets the tags the muxer receives, as {@link TagCarry#apply} gives them.
     *
     * @param tags the tags on the output's terms
     * @param mode what the output carries
     * @param given the tags of the options, or {@code null}
     * @throws IllegalStateException if the muxer was already created
     */
    void tags(MediaTags tags, TagMode mode, MediaTags given) {
        if (started) {
            throw new IllegalStateException("the tags must be set before the muxer is created");
        }
        this.tags = tags;
        this.tagMode = mode;
        this.givenTags = given;
    }

    /**
     * Creates the muxer, adds every declared track to it, sets the tags and writes the held packets.
     */
    private void start() throws IOException, MediaException, InterruptedException {
        muxer = factory.get();
        started = true;
        for (var index = 0; index < reserved; index++) {
            muxer.addTrack(tracks[index]);
        }
        if (tags != null) {
            TagCarry.apply(muxer, tags, tagMode, givenTags);
        }
        while (!held.isEmpty()) {
            muxer.writePacket(held.removeFirst());
        }
        heldBytes = 0;
    }

    /**
     * {@return whether the finished file holds a track}
     *
     * @param trackId the identifier of a declared track
     */
    boolean holds(int trackId) {
        return !(muxer instanceof Mp4Muxer mp4) || mp4.holds(trackId);
    }

    /**
     * {@return whether no packet was written}
     */
    boolean isEmpty() {
        return empty;
    }

    /**
     * Writes a packet of a declared or reserved track.
     *
     * @param packet the packet, addressed to its output track
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if more than {@link MediaLimits#maxBytes()} bytes are held
     * before every track is declared
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted
     */
    void write(Packet packet) throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        empty = false;
        if (started) {
            muxer.writePacket(packet);
            return;
        }
        heldBytes += packet.size();
        if (heldBytes > limits.maxBytes()) {
            throw new MediaException.LimitExceeded(MediaException.LimitExceeded.Limit.BYTES, heldBytes,
                    limits.maxBytes(), "more than " + limits.maxBytes() + " bytes of media precede the first "
                    + "decodable video frame");
        }
        held.addLast(packet);
    }

    /**
     * Passes the final codec configuration of a declared track to the muxer, as
     * {@link Muxer#updateCodecConfig(int, byte[])} describes; before the muxer exists, the
     * configuration replaces the declared one.
     *
     * @param id the track identifier
     * @param config the final configuration
     */
    void updateCodecConfig(int id, byte[] config) throws IOException, MediaException.Malformed,
            MediaException.CapacityExceeded, InterruptedException {
        if (started) {
            muxer.updateCodecConfig(id, config);
        } else if (tracks[id - 1] instanceof AudioTrack audio) {
            tracks[id - 1] = audio.toBuilder().codecConfig(config).build();
        }
    }

    /**
     * Completes the output.
     *
     * @throws IllegalStateException if a reserved track was never declared
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted
     */
    void finish() throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        if (!started) {
            throw new IllegalStateException("an output track was never declared");
        }
        muxer.finish();
    }

    /**
     * Releases the muxer, if it was created.
     */
    @Override
    public void close() {
        if (muxer != null) {
            muxer.close();
        }
    }
}
