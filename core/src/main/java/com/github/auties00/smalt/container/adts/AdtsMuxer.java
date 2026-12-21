package com.github.auties00.smalt.container.adts;

import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.internal.ConfigChanges;
import com.github.auties00.smalt.container.internal.MuxerCheckpoints;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.header.AdtsHeader;
import com.github.auties00.smalt.internal.io.CallOutput;
import com.github.auties00.smalt.internal.tags.MuxerTags;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;

import java.io.IOException;
import java.util.Objects;

/**
 * Writes AAC elementary streams in ADTS framing (ISO/IEC 14496-3 clause 1.A.3) from the packets of
 * one AAC track.
 *
 * <p>The track's {@code AudioSpecificConfig} supplies the fields every 7-byte ADTS header repeats:
 * the profile (the object type minus one, so only object types 1 to 4, AAC Main, LC, SSR and LTP,
 * are representable), the sampling frequency index and the channel configuration. A configuration
 * that signals SBR or PS explicitly (object type 5 or 29) is written as its core object type at the
 * core sampling rate, the implicit signaling decoders recognize. Channel configuration 0 is written
 * as such, with the program config element of the configuration as the first syntactic element of
 * every frame (ISO/IEC 14496-3 clause 1.A.3.2), unless the packet already starts with one. A sampling
 * rate without an index (index 15), channel configurations above 7 and 960-sample frames cannot be
 * expressed and are rejected.
 *
 * <p>Each packet must be one raw AAC access unit (a {@code raw_data_block}), as the MP4, Matroska
 * and ADTS demuxers produce, of at most 8184 bytes with its program config element; it becomes one
 * ADTS frame without CRC, with the
 * buffer fullness set to {@code 0x7FF} (variable bitrate). Timestamps are ignored. The output is
 * written strictly in order, so any {@link MediaSink} works, a streaming one included; the sink is
 * written from its position and is never closed by the muxer. A packet that changes the
 * {@code AudioSpecificConfig} gets, as every packet after it, the header of the new
 * configuration.
 *
 * <p>Instances are not thread-safe.
 */
public final class AdtsMuxer implements Muxer {
    static {
        MuxerCheckpoints.register(AdtsMuxer.class, (muxer, hold) -> ((AdtsMuxer) muxer).checkpoint(hold));
    }

    private final CallOutput output;

    /**
     * The declared track, or {@code null}.
     */
    private Track track;

    /**
     * The header fields the track's configuration implies, written before every frame.
     */
    private AdtsHeader header;

    /**
     * The configuration {@link #header} comes from.
     */
    private byte[] config;

    /**
     * The program config element each frame of channel configuration 0 opens with, or {@code null}.
     */
    private byte[] programConfig;

    /**
     * The ID3v2 tag written before the first frame; empty without tags.
     */
    private byte[] id3 = new byte[0];

    private boolean started;

    /**
     * Whether {@link #finish()} or {@link #close()} ran.
     */
    private boolean finished;

    /**
     * Constructs a muxer writing to a sink from its position.
     *
     * @param output the sink, not closed by this muxer
     */
    public AdtsMuxer(MediaSink output) {
        this.output = new CallOutput(output);
    }

    /**
     * Returns whether ADTS can carry a codec.
     *
     * @param codec the codec to look up
     * @return {@code true} for {@link Codec#AAC} only
     */
    public static boolean supports(Codec codec) {
        return Objects.requireNonNull(codec, "codec") == Codec.AAC;
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if the track is not AAC or has no {@code AudioSpecificConfig}
     * @throws IllegalStateException if a track was already declared, a packet was already written or
     * the muxer is finished
     * @throws MediaException.Malformed if the {@code AudioSpecificConfig} is truncated or uses a reserved frequency
     * index
     * @throws MediaException.Unsupported if the {@code AudioSpecificConfig} cannot be expressed in an ADTS header
     */
    @Override
    public void addTrack(Track track) throws MediaException.Malformed, MediaException.Unsupported {
        Objects.requireNonNull(track, "track");
        if (finished || started) {
            throw new IllegalStateException("tracks must be declared before the first packet");
        }
        if (this.track != null) {
            throw new IllegalStateException("an ADTS stream carries one track");
        }
        if (!(track instanceof AudioTrack) || track.codec() != Codec.AAC) {
            throw new IllegalArgumentException("ADTS cannot carry " + track.codec().displayName());
        }
        var config = track.codecConfig()
                .orElseThrow(() -> new IllegalArgumentException("an ADTS track needs its AudioSpecificConfig"));
        var header = AdtsHeader.fromAudioSpecificConfig(config, true);
        var programConfig = AdtsHeader.programConfigElement(config);
        this.header = header;
        this.programConfig = programConfig;
        this.config = config;
        this.track = track;
    }

    @Override
    public boolean supportsTags() {
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The tags become an ID3v2.4 tag before the first frame.
     *
     * @throws IllegalStateException {@inheritDoc}
     */
    @Override
    public void setTags(MediaTags tags) throws MediaException.Unsupported, MediaException.CapacityExceeded {
        Objects.requireNonNull(tags, "tags");
        if (started || finished) {
            throw new IllegalStateException("tags must be set before the first packet");
        }
        this.id3 = MuxerTags.id3v2(tags);
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if the packet belongs to another track
     * @throws IllegalStateException if no track was declared or the muxer is finished
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if the packet changes to an {@code AudioSpecificConfig} that is truncated
     * @throws MediaException.Unsupported if the packet changes to a configuration ADTS cannot express
     * @throws MediaException.CapacityExceeded if the packet is larger than an ADTS frame can hold
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public void writePacket(Packet packet)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.CapacityExceeded,
                   InterruptedException {
        output.begin();
        try {
            put(packet);
        } finally {
            output.end();
        }
    }

    private void put(Packet packet)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.CapacityExceeded {
        Objects.requireNonNull(packet, "packet");
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        if (track == null) {
            throw new IllegalStateException("no track was declared");
        }
        if (packet.trackId() != track.id()) {
            throw new IllegalArgumentException("packet for undeclared track " + packet.trackId());
        }
        var newConfig = ConfigChanges.changed(packet, config);
        if (newConfig != null) {
            var newHeader = AdtsHeader.fromAudioSpecificConfig(newConfig, true);
            var newProgramConfig = AdtsHeader.programConfigElement(newConfig);
            header = newHeader;
            programConfig = newProgramConfig;
            config = newConfig;
        }
        var data = packet.data();
        // a raw data block that opens with a program config element (element identifier 5) already carries it
        var element = programConfig != null && (data.length == 0 || (data[0] & 0xFF) >>> 5 != 5)
                ? programConfig : null;
        var length = AdtsHeader.SIZE + (element != null ? element.length : 0) + packet.size();
        if (length > AdtsHeader.MAX_FRAME_LENGTH) {
            throw new MediaException.CapacityExceeded("an AAC frame of " + packet.size()
                    + " bytes does not fit an ADTS frame");
        }
        if (!started && id3.length > 0) {
            output.write(id3);
        }
        started = true;
        var bytes = new byte[AdtsHeader.SIZE];
        header.write(bytes, 0, length);
        output.write(bytes);
        if (element != null) {
            output.write(element);
        }
        output.write(data);
    }

    /**
     * Saves the whole state of the muxer and the position of its output between two calls, for a writer that takes
     * its calls back (see {@link MuxerCheckpoints}).
     *
     * @param hold whether the output gathers what the next calls write until the muxer's finish
     * @return the checkpoint
     * @throws IOException if writing the sink fails
     * @throws InterruptedException if the thread is interrupted while the output writes what earlier calls owe
     */
    private MuxerCheckpoints.Checkpoint checkpoint(boolean hold) throws IOException, InterruptedException {
        var track = this.track;
        var header = this.header;
        var config = this.config;
        var programConfig = this.programConfig;
        var id3 = this.id3;
        var started = this.started;
        var finished = this.finished;
        return MuxerCheckpoints.of(() -> {
            this.track = track;
            this.header = header;
            this.config = config;
            this.programConfig = programConfig;
            this.id3 = id3;
            this.started = started;
            this.finished = finished;
        }, output, hold);
    }

    /**
     * {@inheritDoc}
     *
     * <p>ADTS has no trailer, so this only marks the muxer finished.
     *
     * @throws IllegalStateException {@inheritDoc}
     */
    @Override
    public void finish()
            throws IOException, MediaException.Malformed, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                   InterruptedException {
        output.finish(() -> {
            if (finished) {
                throw new IllegalStateException("the muxer is already finished");
            }
            finished = true;
        }, () -> finished = false);
    }

    @Override
    public void close() {
        finished = true;
        output.close();
    }
}
