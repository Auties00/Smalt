package com.github.auties00.smalt.metadata;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.tags.Id3v2Tag;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Decodes one sample of ID3 timed metadata: the ID3v2 tags an HLS stream carries along its media (Apple's "Timed
 * Metadata for HTTP Live Streaming"), as the packets of a {@link com.github.auties00.smalt.track.DataTrack} with the
 * handler {@code "id3"} hold them. {@link com.github.auties00.smalt.container.ts.TsDemuxer} reads such a track from a
 * transport stream ({@code stream_type 0x15} with the {@code "ID3 "} metadata descriptor, or {@code 0x06} with the
 * {@code "ID3 "} registration), and {@link com.github.auties00.smalt.container.mp4.Mp4Demuxer} from a {@code urim}
 * track of the {@code https://aomedia.org/emsg/ID3} scheme; the message data of an
 * {@link com.github.auties00.smalt.container.EventMessage} of that scheme is the same tag.
 *
 * <p>A sample is one ID3v2 tag or several back to back. Their frames decode as {@link Id3v2Tag} decodes a file's
 * tag into {@link #tags()} (text frames, {@code TXXX} under their description, comments, URLs, pictures and
 * encapsulated objects), and every private frame ({@code PRIV}) is listed in {@link #privateFrames()} by owner, in
 * sample order. The private frame of owner {@value #TRANSPORT_STREAM_TIMESTAMP_OWNER}, which HLS packed audio
 * segments start with, gives {@link #transportStreamTimestamp()}.
 *
 * <p>Instances are immutable and thread-safe; the private data is copied in and out.
 */
public final class TimedId3 {
    /**
     * The owner of the private frame that holds the MPEG-2 timestamp of the first sample of an HLS packed audio
     * segment, {@code com.apple.streaming.transportStreamTimestamp} (RFC 8216 clause 3.4).
     */
    public static final String TRANSPORT_STREAM_TIMESTAMP_OWNER = "com.apple.streaming.transportStreamTimestamp";

    /**
     * The length of an ID3v2 header.
     */
    private static final int HEADER = 10;

    /**
     * The decoded tags.
     */
    private final MediaTags tags;

    /**
     * The private frames.
     */
    private final List<PrivateFrame> privateFrames;

    /**
     * The presentation time in microseconds, or {@link Packet#NO_TIMESTAMP}.
     */
    private final long presentationMicros;

    private TimedId3(MediaTags tags, List<PrivateFrame> privateFrames, long presentationMicros) {
        this.tags = tags;
        this.privateFrames = privateFrames;
        this.presentationMicros = presentationMicros;
    }

    /**
     * Decodes a sample with {@link MediaLimits#defaults()}.
     *
     * @param data the sample: one or more ID3v2 tags back to back, then possibly padding
     * @return the sample, without a presentation time
     * @throws MediaException.Malformed if the data does not start with an ID3v2 tag
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static TimedId3 parse(byte[] data) throws MediaException {
        return parse(data, MediaLimits.DEFAULT);
    }

    /**
     * Decodes a sample.
     *
     * <p>The tags are read while the bytes that follow the previous tag start with an ID3v2 header; whatever
     * follows the last one (padding) is ignored, and a tag that claims more bytes than the sample holds is read up
     * to the end of the sample.
     *
     * @param data the sample: one or more ID3v2 tags back to back, then possibly padding
     * @param limits the resource bounds of the decompression of compressed frames
     * @return the sample, without a presentation time
     * @throws MediaException.Malformed if the data does not start with an ID3v2 tag
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static TimedId3 parse(byte[] data, MediaLimits limits) throws MediaException {
        return decode(Objects.requireNonNull(data, "data"), Objects.requireNonNull(limits, "limits"),
                Packet.NO_TIMESTAMP);
    }

    /**
     * Decodes the packet of an ID3 timed metadata track, keeping its presentation time.
     *
     * @param packet a packet of the track, holding one ID3v2 tag
     * @param track the track of the packet, whose time base its timestamps count in
     * @return the sample
     * @throws IllegalArgumentException if the packet is not one of the track
     * @throws MediaException.Malformed if the packet does not start with an ID3v2 tag
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static TimedId3 of(Packet packet, Track track) throws MediaException {
        Objects.requireNonNull(packet, "packet");
        Objects.requireNonNull(track, "track");
        if (packet.trackId() != track.id()) {
            throw new IllegalArgumentException("packet of track " + packet.trackId() + ", not of track " + track.id());
        }
        var micros = packet.pts() == Packet.NO_TIMESTAMP ? Packet.NO_TIMESTAMP : track.timeBase().toMicros(packet.pts());
        return decode(packet.data(), MediaLimits.DEFAULT, micros);
    }

    /**
     * Decodes the tags of a sample.
     *
     * @param data the sample
     * @param limits the resource bounds
     * @param micros the presentation time, or {@link Packet#NO_TIMESTAMP}
     * @return the sample
     */
    private static TimedId3 decode(byte[] data, MediaLimits limits, long micros) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        if (Id3v2Tag.size(data, 0) < 0) {
            throw new MediaException.Malformed("timed metadata sample does not start with an ID3v2 tag");
        }
        var builder = MediaTags.builder();
        var privateFrames = new ArrayList<PrivateFrame>();
        var offset = 0;
        while (data.length - offset >= HEADER) {
            var size = Id3v2Tag.size(data, offset);
            if (size < 0) {
                break;
            }
            var end = (int) Math.min(data.length, offset + size);
            var tag = Id3v2Tag.parse(Arrays.copyOfRange(data, offset, end), limits);
            var decoded = tag.decode().tags();
            for (var entry : decoded.entries()) {
                builder.add(entry.key(), entry.value());
            }
            decoded.pictures().forEach(builder::addPicture);
            decoded.attachments().forEach(builder::addAttachment);
            decoded.xmp().ifPresent(builder::xmp);
            for (var frame : tag.frames()) {
                if (frame.id().equals("PRIV") && (frame.flags() & Id3v2Tag.ENCRYPTED) == 0) {
                    var content = frame.data();
                    var nul = 0;
                    while (nul < content.length && content[nul] != 0) {
                        nul++;
                    }
                    var owner = new String(content, 0, nul, StandardCharsets.ISO_8859_1);
                    var body = nul < content.length ? Arrays.copyOfRange(content, nul + 1, content.length) : new byte[0];
                    privateFrames.add(new PrivateFrame(owner, body));
                }
            }
            offset = end;
        }
        return new TimedId3(builder.build(), List.copyOf(privateFrames), micros);
    }

    /**
     * {@return the tags the frames decode to, in sample order}
     */
    public MediaTags tags() {
        return tags;
    }

    /**
     * {@return the private frames ({@code PRIV}) of the sample, in sample order; unmodifiable}
     */
    public List<PrivateFrame> privateFrames() {
        return privateFrames;
    }

    /**
     * Returns the data of the first private frame of an owner.
     *
     * @param owner the owner identifier, compared exactly
     * @return a copy of its data, or empty when no private frame has that owner
     */
    public Optional<byte[]> privateData(String owner) {
        Objects.requireNonNull(owner, "owner");
        for (var frame : privateFrames) {
            if (frame.owner().equals(owner)) {
                return Optional.of(frame.data());
            }
        }
        return Optional.empty();
    }

    /**
     * {@return the MPEG-2 timestamp of the private frame of owner {@value #TRANSPORT_STREAM_TIMESTAMP_OWNER}, in
     * 90 kHz ticks: the eight-byte big-endian number of the frame, of which the low 33 bits are the timestamp (RFC
     * 8216 clause 3.4); empty when the sample has no such frame or its data is not eight bytes long}
     */
    public OptionalLong transportStreamTimestamp() {
        var data = privateData(TRANSPORT_STREAM_TIMESTAMP_OWNER);
        if (data.isEmpty() || data.get().length != 8) {
            return OptionalLong.empty();
        }
        var value = 0L;
        for (var b : data.get()) {
            value = value << 8 | (b & 0xFF);
        }
        return OptionalLong.of(value & ((1L << 33) - 1));
    }

    /**
     * {@return the presentation time of the sample in microseconds, as its packet states it; empty for a sample
     * decoded from bytes alone or a packet without a presentation time}
     */
    public OptionalLong presentationMicros() {
        return presentationMicros == Packet.NO_TIMESTAMP ? OptionalLong.empty() : OptionalLong.of(presentationMicros);
    }

    @Override
    public String toString() {
        return "TimedId3[tags=" + tags + ", privateFrames=" + privateFrames
                + (presentationMicros == Packet.NO_TIMESTAMP ? "" : ", presentationMicros=" + presentationMicros) + "]";
    }

    /**
     * Holds an ID3v2 private frame ({@code PRIV}): an owner identifier, usually a URL or a reverse domain name, and
     * the binary data that owner defines.
     *
     * <p>Instances are immutable and thread-safe; the data is copied in and out.
     *
     * @param owner the owner identifier
     * @param data the private data
     */
    public record PrivateFrame(String owner, byte[] data) {
        /**
         * Validates the frame and copies its data.
         */
        public PrivateFrame {
            Objects.requireNonNull(owner, "owner");
            data = Objects.requireNonNull(data, "data").clone();
        }

        /**
         * {@return a copy of the private data}
         */
        @Override
        public byte[] data() {
            return data.clone();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof PrivateFrame that && owner.equals(that.owner) && Arrays.equals(data, that.data);
        }

        @Override
        public int hashCode() {
            return 31 * owner.hashCode() + Arrays.hashCode(data);
        }

        @Override
        public String toString() {
            return "PrivateFrame[owner=" + owner + ", data=" + data.length + " bytes]";
        }
    }
}
