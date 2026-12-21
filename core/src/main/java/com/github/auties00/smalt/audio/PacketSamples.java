package com.github.auties00.smalt.audio;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.codec.AudioConfigs;
import com.github.auties00.smalt.internal.codec.VorbisSetup;
import com.github.auties00.smalt.internal.header.MpegAudioHeader;
import com.github.auties00.smalt.internal.header.XiphLacing;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Packet;

/**
 * Counts the samples a codec decodes each packet of a track to from the packet's header, without decoding it, for
 * the codecs whose headers tell it exactly, including whether the codec rejects the packet: MP3, whose decoder
 * rejects a packet only when it does not start with a Layer III frame header and decodes every frame it finds to the
 * frame's full length; and Vorbis, whose decoder rejects a packet only when its header is truncated or selects a
 * missing mode, ignores empty and header packets, and decodes every other packet to a quarter of the previous block
 * plus a quarter of its own, nothing for the first.
 *
 * <p>PCM packets decode to their whole samples. For AAC Low Complexity the count is the frame length, which a packet
 * decodes to unless the codec rejects it, holds a second raw data block or starts dynamic range control; the counter
 * cannot tell a rejection
 * ({@link #predictsRejection()} is {@code false}); for FLAC it is the block size of the frame header, the codec
 * rejecting a frame whose checksum fails.
 *
 * <p>The count is that of the codec in a decode from the start of the track; it may differ in the first packets
 * after a restart. A counter keeps the state the next count depends on (the last Vorbis block), which
 * {@link #state()} and {@link #restore(long)} save and put back.
 *
 * <p>Instances are not thread-safe.
 */
final class PacketSamples {
    /**
     * The count of a packet whose samples the header does not tell.
     */
    static final long UNKNOWN = -1;

    /**
     * The count of a packet the codec rejects as corrupt, which presents nothing.
     */
    static final long REJECTED = -2;

    /**
     * The codec rate the counts are at.
     */
    private final int rate;

    /**
     * The block size of each mode of a Vorbis stream, or {@code null} for MP3.
     */
    private final int[] modeBlocks;

    /**
     * Whether each mode of a Vorbis stream uses the long block, whose packets carry two window flags.
     */
    private final boolean[] modeLong;

    /**
     * The number of bits of a Vorbis mode number.
     */
    private final int modeBits;

    /**
     * The block size of the last Vorbis packet the codec decoded, 0 before the first.
     */
    private int previousBlock;

    /**
     * The samples of every AAC packet, or 0 for the other codecs.
     */
    private final int frameLength;

    /**
     * The bytes of one sample of every channel of a PCM track, or 0 for the other codecs.
     */
    private final int frameBytes;

    /**
     * Whether the track is FLAC, whose frame headers give the counts.
     */
    private final boolean flac;

    private PacketSamples(int rate, int[] modeBlocks, boolean[] modeLong, int modeBits, int frameLength) {
        this(rate, modeBlocks, modeLong, modeBits, frameLength, 0, false);
    }

    private PacketSamples(int rate, int[] modeBlocks, boolean[] modeLong, int modeBits, int frameLength,
                          int frameBytes, boolean flac) {
        this.rate = rate;
        this.frameLength = frameLength;
        this.frameBytes = frameBytes;
        this.flac = flac;
        this.modeBlocks = modeBlocks;
        this.modeLong = modeLong;
        this.modeBits = modeBits;
    }

    /**
     * Returns a counter for a track, or {@code null} when the headers of its codec do not tell the counts.
     *
     * @param track the audio track whose packets are counted
     * @param rate the rate the codec decodes the track at, in hertz
     * @return the counter, or {@code null}
     */
    static PacketSamples of(AudioTrack track, int rate) {
        return switch (track.codec()) {
            case MP3 -> new PacketSamples(rate, null, null, 0, 0);
            case AAC -> aac(track, rate);
            case VORBIS -> vorbis(track, rate);
            case FLAC -> new PacketSamples(rate, null, null, 0, 0, 0, true);
            default -> pcm(track, rate);
        };
    }

    /**
     * Returns a Vorbis counter from the header packets of the track's configuration.
     *
     * @param track the audio track whose packets are counted
     * @param rate the codec rate
     * @return the counter, or {@code null} when the configuration cannot be read
     */
    private static PacketSamples vorbis(AudioTrack track, int rate) {
        var config = track.codecConfig().orElse(null);
        if (config == null) {
            return null;
        }
        try {
            var headers = XiphLacing.unlace(config);
            if (headers == null || headers.length != 3 || headers[0].length < 30 || headers[0][0] != 1) {
                return null;
            }
            var identification = headers[0];
            var channels = identification[11] & 0xFF;
            var sizes = identification[28] & 0xFF;
            var shortBlock = 1 << (sizes & 0x0F);
            var longBlock = 1 << (sizes >> 4);
            if (channels == 0 || shortBlock < 64 || longBlock > 8192 || shortBlock > longBlock) {
                return null;
            }
            var modeLong = VorbisSetup.modeBlockFlags(headers[2], channels);
            var blocks = new int[modeLong.length];
            for (var mode = 0; mode < blocks.length; mode++) {
                blocks[mode] = modeLong[mode] ? longBlock : shortBlock;
            }
            return new PacketSamples(rate, blocks, modeLong, VorbisSetup.ilog(modeLong.length - 1), 0);
        } catch (MediaException.Malformed exception) {
            return null;
        }
    }

    /**
     * Returns an AAC Low Complexity counter.
     *
     * @param track the audio track whose packets are counted
     * @param rate the codec rate
     * @return the counter, or {@code null} for another object type, spectral band replication or a rate other than
     * the core's
     */
    private static PacketSamples aac(AudioTrack track, int rate) {
        var config = track.codecConfig().orElse(null);
        if (config == null) {
            return null;
        }
        try {
            var aac = AudioConfigs.parseAac(config);
            return aac.objectType() == 2 && !aac.sbr() && aac.sampleRate() == rate
                    ? new PacketSamples(rate, null, null, 0, aac.frameLength()) : null;
        } catch (MediaException.Malformed exception) {
            return null;
        }
    }

    /**
     * Returns a PCM counter.
     *
     * @param track the audio track whose packets are counted
     * @param rate the codec rate
     * @return the counter, or {@code null} when the track is not PCM of a known sample size and layout
     */
    private static PacketSamples pcm(AudioTrack track, int rate) {
        var codec = track.codec();
        if (!codec.isPcm() || codec.pcmBitsPerSample().isEmpty() || track.layout().isEmpty()
                || track.sampleRate() != rate) {
            return null;
        }
        var bytes = track.layout().get().channels() * (codec.pcmBitsPerSample().getAsInt() / 8);
        return bytes <= 0 ? null : new PacketSamples(rate, null, null, 0, 0, bytes, false);
    }

    /**
     * {@return whether the counter tells when the codec rejects a packet}
     */
    boolean predictsRejection() {
        return frameLength == 0 && !flac;
    }

    /**
     * Returns the number of samples the codec decodes a packet to, and moves past it.
     *
     * @param packet the packet, in decoding order
     * @return the number of samples per channel at the codec rate, 0 when the codec takes the packet and decodes it
     * to nothing, {@link #REJECTED} when the codec rejects it, or {@link #UNKNOWN} when the header does not tell
     */
    long count(Packet packet) {
        if (frameLength > 0) {
            return frameLength;
        }
        if (frameBytes > 0) {
            var data = packet.data();
            return data.length % frameBytes == 0 ? data.length / frameBytes : UNKNOWN;
        }
        if (flac) {
            var samples = AudioConfigs.flacFrameSamples(packet.data());
            return samples > 0 ? samples : UNKNOWN;
        }
        return modeBlocks != null ? vorbisCount(packet.data()) : mp3Count(packet.data());
    }

    private long vorbisCount(byte[] data) {
        if (data.length == 0 || (data[0] & 1) != 0) {
            return 0;
        }
        // the packet type bit, the mode number and, for a long block, the two window flags, least significant first
        var bits = (data[0] & 0xFF) | (data.length > 1 ? (data[1] & 0xFF) << 8 : 0);
        var available = Math.min(data.length, 2) * 8;
        if (1 + modeBits > available) {
            return REJECTED;
        }
        var mode = (bits >>> 1) & ((1 << modeBits) - 1);
        if (mode >= modeBlocks.length) {
            return REJECTED;
        }
        var block = modeBlocks[mode];
        if (modeLong[mode] && 1 + modeBits + 2 > available) {
            return REJECTED;
        }
        var count = previousBlock == 0 ? 0 : previousBlock / 4 + block / 4;
        previousBlock = block;
        return count;
    }

    private long mp3Count(byte[] data) {
        var total = 0L;
        for (var offset = 0; data.length - offset >= MpegAudioHeader.SIZE; ) {
            var header = MpegAudioHeader.read(data, offset);
            if (!MpegAudioHeader.isValid(header) || MpegAudioHeader.layer(header) != 3) {
                if (offset == 0) {
                    return MpegAudioHeader.isValid(header) ? UNKNOWN : REJECTED;
                }
                break;
            }
            if (MpegAudioHeader.sampleRate(header) != rate || MpegAudioHeader.isFreeFormat(header)) {
                return UNKNOWN;
            }
            total += MpegAudioHeader.samplesPerFrame(header);
            offset += MpegAudioHeader.frameBytes(header, 0) + MpegAudioHeader.padding(header);
        }
        return data.length < MpegAudioHeader.SIZE ? REJECTED : total;
    }

    /**
     * The most bytes of main data before a Layer III frame its bit reservoir reaches back to: 511 for MPEG-1, which
     * covers the 255 of MPEG-2 and 2.5 (ISO/IEC 11172-3 clause 2.4.1.7, {@code main_data_begin}).
     */
    static final int MP3_RESERVOIR = 511;

    /**
     * Returns the number of Layer III frames an MP3 packet holds, as its decoder walks them.
     *
     * @param data the packet bytes
     * @return the number of frames
     */
    static int mp3Frames(byte[] data) {
        var frames = 0;
        for (var offset = 0; data.length - offset >= MpegAudioHeader.SIZE; frames++) {
            var header = MpegAudioHeader.read(data, offset);
            if (!MpegAudioHeader.isValid(header) || MpegAudioHeader.layer(header) != 3
                    || MpegAudioHeader.isFreeFormat(header)) {
                break;
            }
            offset += MpegAudioHeader.frameBytes(header, 0) + MpegAudioHeader.padding(header);
        }
        return frames;
    }

    /**
     * Returns the bytes of main data the Layer III frames of an MP3 packet carry: each frame's bytes after its
     * header, CRC and side information.
     *
     * @param data the packet bytes
     * @return the number of bytes
     */
    static long mp3MainData(byte[] data) {
        var total = 0L;
        for (var offset = 0; data.length - offset >= MpegAudioHeader.SIZE; ) {
            var header = MpegAudioHeader.read(data, offset);
            if (!MpegAudioHeader.isValid(header) || MpegAudioHeader.layer(header) != 3
                    || MpegAudioHeader.isFreeFormat(header)) {
                break;
            }
            var size = MpegAudioHeader.frameBytes(header, 0) + MpegAudioHeader.padding(header);
            var overhead = MpegAudioHeader.SIZE + (MpegAudioHeader.hasCrc(header) ? 2 : 0)
                    + MpegAudioHeader.sideInfoBytes(header);
            total += Math.max(0, Math.min(size, data.length - offset) - overhead);
            offset += size;
        }
        return total;
    }

    /**
     * {@return the state the next count depends on}
     */
    long state() {
        return previousBlock;
    }

    /**
     * Puts back a state {@link #state()} returned.
     *
     * @param state a value {@link #state()} returned
     */
    void restore(long state) {
        previousBlock = (int) state;
    }
}
