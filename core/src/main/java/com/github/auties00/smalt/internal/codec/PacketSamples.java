package com.github.auties00.smalt.internal.codec;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.header.MpegAudioHeader;
import com.github.auties00.smalt.internal.header.XiphLacing;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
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
 * <p>A nominal counter ({@link #nominal(AudioTrack, int)}) tells the count of a packet the codec decodes for more
 * codecs (Opus, AC-3 and E-AC-3, MP2, AMR, ALAC, the ADPCM and GSM framings, AAC of any rate), never whether the codec
 * rejects it: it serves to check timestamps against the samples, where a rejected packet's time is filled anyway.
 *
 * <p>The count is that of the codec in a decode from the start of the track; it may differ in the first packets
 * after a restart. A counter keeps the state the next count depends on (the last Vorbis block), which
 * {@link #state()} and {@link #restore(long)} save and put back.
 *
 * <p>Instances are not thread-safe.
 */
public final class PacketSamples {
    /**
     * The count of a packet whose samples the header does not tell.
     */
    public static final long UNKNOWN = -1;

    /**
     * The count of a packet the codec rejects as corrupt, which presents nothing.
     */
    public static final long REJECTED = -2;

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

    /**
     * The codec a nominal counter counts by its own framing ({@link #NOMINAL_OPUS} and the other constants), or 0.
     */
    private int nominal;

    /**
     * The samples of a unit of a framing counted by units of {@link #unitBytes} bytes, at the track's rate.
     */
    private int unitSamples;

    /**
     * The bytes of a unit of {@link #unitSamples} samples, or 0.
     */
    private int unitBytes;

    /**
     * The track's own rate, which a nominal count is rescaled from.
     */
    private int trackRate;

    private static final int NOMINAL_OPUS = 1;

    private static final int NOMINAL_DOLBY = 2;

    private static final int NOMINAL_MPEG = 3;

    private static final int NOMINAL_AMR_NB = 4;

    private static final int NOMINAL_AMR_WB = 5;

    private static final int NOMINAL_UNITS = 6;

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
    public static PacketSamples of(AudioTrack track, int rate) {
        return switch (track.codec()) {
            case MP3 -> new PacketSamples(rate, null, null, 0, 0);
            case AAC -> aac(track, rate);
            case VORBIS -> vorbis(track, rate);
            case FLAC -> new PacketSamples(rate, null, null, 0, 0, 0, true);
            default -> pcm(track, rate);
        };
    }

    /**
     * Returns a counter of the samples a codec decodes each packet of a track to when it takes the packet, for
     * checking timestamps: {@link #of(AudioTrack, int)} where it applies, else a count from the codec's framing.
     *
     * @param track the audio track whose packets are counted
     * @param rate the rate the codec decodes the track at, in hertz
     * @return the counter, or {@code null} when the codec's framing does not tell the counts
     */
    public static PacketSamples nominal(AudioTrack track, int rate) {
        var exact = of(track, rate);
        if (exact != null) {
            return exact;
        }
        var counter = new PacketSamples(rate, null, null, 0, 0);
        counter.trackRate = track.sampleRate() > 0 ? track.sampleRate() : rate;
        switch (track.codec()) {
            case OPUS -> counter.nominal = NOMINAL_OPUS;
            case AC3, EAC3 -> counter.nominal = NOMINAL_DOLBY;
            case MP2 -> counter.nominal = NOMINAL_MPEG;
            case AMR_NB -> counter.nominal = NOMINAL_AMR_NB;
            case AMR_WB -> counter.nominal = NOMINAL_AMR_WB;
            case AAC -> {
                var config = track.codecConfig().orElse(null);
                try {
                    var aac = config == null ? null : AudioConfigs.parseAac(config);
                    if (aac == null || aac.objectType() == 42 || aac.sampleRate() <= 0
                            || (long) aac.frameLength() * rate % aac.sampleRate() != 0) {
                        return null;
                    }
                    return new PacketSamples(rate, null, null, 0, (int) ((long) aac.frameLength() * rate
                            / aac.sampleRate()));
                } catch (MediaException.Malformed exception) {
                    return null;
                }
            }
            case ALAC -> {
                var config = track.codecConfig().orElse(null);
                try {
                    var length = config == null ? 0
                            : AudioConfigs.parseAlac(AudioConfigs.alacConfig(config)).frameLength();
                    return length > 0 && counter.trackRate == rate ? new PacketSamples(rate, null, null, 0, length)
                            : null;
                } catch (MediaException.Malformed exception) {
                    return null;
                }
            }
            case ADPCM_IMA_QT, GSM, MACE3, MACE6 -> {
                var channels = track.layout().map(ChannelLayout::channels).orElse(1);
                counter.nominal = NOMINAL_UNITS;
                counter.unitBytes = switch (track.codec()) {
                    case ADPCM_IMA_QT -> 34 * channels;
                    case GSM -> 33;
                    case MACE3 -> 2 * channels;
                    default -> channels;
                };
                counter.unitSamples = track.codec() == Codec.ADPCM_IMA_QT ? 64 : track.codec() == Codec.GSM ? 160 : 6;
            }
            default -> {
                return null;
            }
        }
        return counter;
    }

    /**
     * Returns how many samples a packet lasts by the configuration and the framing of its codec, which the first
     * packet a decoder takes may fall short of: a decoder that looks ahead, as the dynamic range control of xHE-AAC
     * does, gives the rest when its stream ends.
     *
     * @param track the audio track of the packet
     * @param rate the rate the codec decodes the track at, in hertz
     * @param packet a packet of it, whose framing is read where the configuration does not tell
     * @return the samples per channel at {@code rate}, or {@link #UNKNOWN}
     */
    public static long lasting(AudioTrack track, int rate, Packet packet) {
        if (track.codec() == Codec.AAC && track.codecConfig().isPresent()) {
            try {
                var aac = AudioConfigs.parseAac(track.codecConfig().get());
                if (aac.objectType() == 42) {
                    return aac.outputRate() == rate && aac.sampleRate() > 0
                            ? (long) aac.frameLength() * aac.outputRate() / aac.sampleRate() : UNKNOWN;
                }
            } catch (MediaException.Malformed exception) {
                return UNKNOWN;
            }
        }
        if (track.codec() == Codec.VORBIS) {
            // the first packet decodes to nothing
            return UNKNOWN;
        }
        var counter = nominal(track, rate);
        return counter == null ? UNKNOWN : counter.count(packet);
    }

    /**
     * Returns the count of a nominal counter's framing.
     *
     * @param data the packet bytes
     * @return the samples at the codec rate, or {@link #UNKNOWN}
     */
    private long nominalCount(byte[] data) {
        long samples;
        long from;
        switch (nominal) {
            case NOMINAL_OPUS -> {
                samples = AudioConfigs.opusPacketSamples(data);
                from = 48_000;
            }
            case NOMINAL_DOLBY -> {
                samples = 0;
                from = 0;
                for (var position = 0; position < data.length; ) {
                    var frame = Ac3Configs.parse(data, position, data.length - position);
                    if (frame == null) {
                        break;
                    }
                    if (frame.independent() && frame.substreamId() == 0 && frame.sampleRate() > 0) {
                        samples += frame.blocks() * 256L;
                        from = frame.sampleRate();
                    }
                    position += frame.length();
                }
            }
            case NOMINAL_MPEG -> {
                samples = 0;
                from = 0;
                for (var offset = 0; data.length - offset >= MpegAudioHeader.SIZE; ) {
                    var header = MpegAudioHeader.read(data, offset);
                    if (!MpegAudioHeader.isValid(header) || MpegAudioHeader.isFreeFormat(header)) {
                        break;
                    }
                    samples += MpegAudioHeader.samplesPerFrame(header);
                    from = MpegAudioHeader.sampleRate(header);
                    offset += MpegAudioHeader.frameBytes(header, 0) + MpegAudioHeader.padding(header);
                }
            }
            case NOMINAL_AMR_NB, NOMINAL_AMR_WB -> {
                var wideband = nominal == NOMINAL_AMR_WB;
                var frames = 0L;
                for (var position = 0; position < data.length; frames++) {
                    var size = AmrConfigs.payloadSize(wideband, (data[position] >> 3) & 0x0F);
                    if (size < 0) {
                        return UNKNOWN;
                    }
                    position += 1 + size;
                }
                samples = frames * (wideband ? 320 : 160);
                from = wideband ? 16_000 : 8_000;
            }
            default -> {
                samples = (long) (data.length / unitBytes) * unitSamples;
                from = trackRate;
            }
        }
        if (samples <= 0 || from <= 0 || samples * rate % from != 0) {
            return UNKNOWN;
        }
        return samples * rate / from;
    }

    /**
     * {@return whether the counts depend on the packets' bytes, rather than being the same for every packet}
     */
    public boolean readsData() {
        return frameLength == 0;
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
    public boolean predictsRejection() {
        return frameLength == 0 && !flac && nominal == 0;
    }

    /**
     * Returns the number of samples the codec decodes a packet to, and moves past it.
     *
     * @param packet the packet, in decoding order
     * @return the number of samples per channel at the codec rate, 0 when the codec takes the packet and decodes it
     * to nothing, {@link #REJECTED} when the codec rejects it, or {@link #UNKNOWN} when the header does not tell
     */
    public long count(Packet packet) {
        if (frameLength > 0) {
            return frameLength;
        }
        if (nominal != 0) {
            return nominalCount(packet.data());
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
    public static final int MP3_RESERVOIR = 511;

    /**
     * Returns the number of Layer III frames an MP3 packet holds, as its decoder walks them.
     *
     * @param data the packet bytes
     * @return the number of frames
     */
    public static int mp3Frames(byte[] data) {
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
    public static long mp3MainData(byte[] data) {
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
    public long state() {
        return previousBlock;
    }

    /**
     * Puts back a state {@link #state()} returned.
     *
     * @param state a value {@link #state()} returned
     */
    public void restore(long state) {
        previousBlock = (int) state;
    }
}
