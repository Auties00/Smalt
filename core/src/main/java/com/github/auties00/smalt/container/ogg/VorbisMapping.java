package com.github.auties00.smalt.container.ogg;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.container.internal.Annotations;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.codec.VorbisSetup;
import com.github.auties00.smalt.internal.header.XiphLacing;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Implements the Ogg Vorbis mapping of the Vorbis I specification.
 *
 * <p>The stream opens with the identification, comment and setup headers; the three are
 * Xiph-laced into the track's codec configuration. Granule positions count samples at the
 * stream's rate. A packet's duration is a quarter of the previous block size plus a quarter of
 * its own, the block size being selected by the packet's mode; the first audio packet, which
 * decodes to no output, is given a duration as if it followed a block of its own size, so it ends
 * where the second packet's output begins.
 *
 * <p>Knowing the block size of each mode requires walking the whole setup header (codebooks,
 * floors, residues and mappings precede the modes), which also validates it.
 */
final class VorbisMapping extends OggMapping {
    /**
     * The three header packets.
     */
    private final byte[][] headers = new byte[3][];

    /**
     * The channel count.
     */
    private int channels;

    /**
     * The sampling rate.
     */
    private int sampleRate;

    /**
     * The short block size.
     */
    private int shortBlock;

    /**
     * The long block size.
     */
    private int longBlock;

    /**
     * Whether each mode uses the long block.
     */
    private boolean[] modeLong;

    /**
     * The number of bits of the mode number in an audio packet.
     */
    private int modeBits;

    /**
     * The block size of the previous audio packet, or {@code 0} before the first.
     */
    private int previousBlock;

    /**
     * The duration of the first audio packet, which the decoder turns into no output.
     */
    private long firstDuration = -1;

    @Override
    int headerCount() {
        return 3;
    }

    @Override
    void header(int index, byte[] packet, MediaLimits limits, Map<String, String> metadata)
            throws MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        var type = index * 2 + 1;
        if (packet.length < 7 || (packet[0] & 0xFF) != type || !startsWith(packet, 1, "vorbis")) {
            throw new MediaException.Malformed("Vorbis header " + (index + 1) + " is invalid");
        }
        headers[index] = packet;
        switch (index) {
            case 0 -> parseIdentification(packet, limits);
            case 1 -> {
                if (metadata != null) {
                    try {
                        Annotations.readVorbisComments(packet, 7, packet.length - 7, metadata, annotations);
                    } catch (MediaException.Malformed ignored) {
                        // comments are optional; a damaged comment header does not prevent decoding
                    }
                }
            }
            default -> parseSetup(packet);
        }
    }

    /**
     * Parses the identification header.
     *
     * @param packet the header
     * @param limits the resource bounds
     */
    private void parseIdentification(byte[] packet, MediaLimits limits)
            throws MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        if (packet.length < 30) {
            throw new MediaException.Malformed("Vorbis identification header truncated");
        }
        if (ByteArrays.i32le(packet, 7) != 0) {
            throw new MediaException.Unsupported.Feature("vorbis version " + ByteArrays.i32le(packet, 7), "unsupported Vorbis version");
        }
        channels = packet[11] & 0xFF;
        LimitChecks.checkChannels(limits, channels);
        sampleRate = ByteArrays.i32le(packet, 12);
        if (sampleRate <= 0) {
            throw new MediaException.Malformed("invalid Vorbis sample rate " + sampleRate);
        }
        var sizes = packet[28] & 0xFF;
        shortBlock = 1 << (sizes & 0x0F);
        longBlock = 1 << (sizes >> 4);
        if (shortBlock < 64 || longBlock > 8192 || shortBlock > longBlock || (packet[29] & 1) == 0) {
            throw new MediaException.Malformed("invalid Vorbis block sizes or framing");
        }
    }

    /**
     * Walks the setup header and records the block flag of every mode.
     *
     * @param packet the setup header
     */
    private void parseSetup(byte[] packet) throws MediaException.Malformed {
        if (channels == 0) {
            throw new MediaException.Malformed("Vorbis setup header before the identification header");
        }
        modeLong = VorbisSetup.modeBlockFlags(packet, channels);
        modeBits = VorbisSetup.ilog(modeLong.length - 1);
    }

    /**
     * Returns the speaker layout of the Vorbis channel order (Vorbis I section 4.3.9).
     *
     * @param channels the channel count
     * @return the layout; channels beyond eight have unknown positions
     */
    static ChannelLayout layout(int channels) {
        var fl = Speaker.FRONT_LEFT;
        var fr = Speaker.FRONT_RIGHT;
        var fc = Speaker.FRONT_CENTER;
        var lfe = Speaker.LOW_FREQUENCY;
        var bl = Speaker.BACK_LEFT;
        var br = Speaker.BACK_RIGHT;
        var sl = Speaker.SIDE_LEFT;
        var sr = Speaker.SIDE_RIGHT;
        return switch (channels) {
            case 1 -> ChannelLayout.MONO;
            case 2 -> ChannelLayout.STEREO;
            case 3 -> new ChannelLayout(List.of(fl, fc, fr));
            case 4 -> new ChannelLayout(List.of(fl, fr, bl, br));
            case 5 -> new ChannelLayout(List.of(fl, fc, fr, bl, br));
            case 6 -> new ChannelLayout(List.of(fl, fc, fr, bl, br, lfe));
            case 7 -> new ChannelLayout(List.of(fl, fc, fr, sl, sr, Speaker.BACK_CENTER, lfe));
            case 8 -> new ChannelLayout(List.of(fl, fc, fr, sl, sr, bl, br, lfe));
            default -> new ChannelLayout(Collections.nCopies(channels, Speaker.UNKNOWN));
        };
    }

    @Override
    Track track(int id, long duration, long skipSamples) {
        return AudioTrack.builder().id(id).codec(Codec.VORBIS).timeBase(Rational.timeBaseOf(sampleRate))
                .duration(duration)
                .codecConfig(XiphLacing.lace(headers))
                .sampleRate(sampleRate)
                .layout(layout(channels))
                .skipSamples(skipSamples)
                .build();
    }

    @Override
    Rational timeBase() {
        return Rational.timeBaseOf(sampleRate);
    }

    @Override
    boolean timestamped() {
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The size of the block before the next packet is unknown, so that packet's duration is
     * computed as if that block were long: its start is then never later than its true start, which
     * keeps it a candidate for the seek filter whenever its true start is at or before the target.
     */
    @Override
    void reset() {
        previousBlock = longBlock;
    }

    @Override
    long packetDuration(byte[] packet) {
        if (packet.length == 0 || (packet[0] & 1) != 0 || modeLong == null) {
            return 0;
        }
        // at most 64 modes, so the mode number always fits in the 7 bits after the packet type bit
        var mode = ((packet[0] & 0xFF) >> 1) & ((1 << modeBits) - 1);
        if (mode >= modeLong.length) {
            return 0;
        }
        var block = modeLong[mode] ? longBlock : shortBlock;
        var duration = previousBlock == 0 ? block / 2 : previousBlock / 4 + block / 4;
        previousBlock = block;
        if (firstDuration < 0) {
            firstDuration = duration;
        }
        return duration;
    }

    /**
     * Returns what takes the block sizes back to this time, for a muxer that takes calls back.
     *
     * @return what restores the previous block size and the duration of the first packet
     */
    Runnable undo() {
        var previousBlock = this.previousBlock;
        var firstDuration = this.firstDuration;
        return () -> {
            this.previousBlock = previousBlock;
            this.firstDuration = firstDuration;
        };
    }

    @Override
    long defaultStart() {
        return -Math.max(0, firstDuration);
    }

    @Override
    long decoderDelay() {
        return Math.max(0, firstDuration);
    }
}
