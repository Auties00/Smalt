package com.github.auties00.smalt.container.wav;

import com.github.auties00.smalt.container.internal.AacRawBlocks;
import com.github.auties00.smalt.container.internal.WaveFormat;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.codec.Ac3Configs;
import com.github.auties00.smalt.internal.codec.AmrConfigs;
import com.github.auties00.smalt.internal.codec.AudioConfigs;
import com.github.auties00.smalt.internal.header.AdtsHeader;
import com.github.auties00.smalt.internal.header.FlacStreamInfo;
import com.github.auties00.smalt.internal.header.MpegAudioHeader;
import com.github.auties00.smalt.internal.io.ByteWriter;
import com.github.auties00.smalt.internal.io.CallOutput;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Writes the coded audio of a {@link WavMuxer} track: the {@code fmt } structure of its codec, the sample count of the
 * {@code fact} chunk, and the packets in the framing the {@code data} chunk stores.
 *
 * <p>The structures come in two forms: the provisional one written with the header, which depends only on the first
 * packet and states nothing it has not seen (variable frame sizes, an unknown bit rate), and the
 * final one {@link WavMuxer#finish()} writes over it, from every packet. Both have the same size.
 *
 * <p>Instances are not thread-safe.
 */
final class WavCodedWriter {
    /**
     * The size of the {@code MPEGLAYER3WAVEFORMAT} fields after {@code cbSize}.
     */
    private static final int MPEG_LAYER3_EXTRA = 12;

    /**
     * The largest Opus frame, in bytes (RFC 6716 rule R2).
     */
    private static final int MAX_OPUS_FRAME = 1275;

    /**
     * The codec written.
     */
    private final Codec codec;

    /**
     * The channel count of the format.
     */
    private final int channels;

    /**
     * The sampling rate of the format, which the {@code fact} count is expressed in.
     */
    private final int sampleRate;

    /**
     * The rate the sample counts of {@link Stats} are kept at.
     */
    private final int countRate;

    /**
     * The channel mask of an E-AC-3 format.
     */
    private final long channelMask;

    /**
     * The bits per sample the format declares: the depth of FLAC, zero otherwise.
     */
    private final int bitsPerSample;

    /**
     * The codec-specific bytes of the format that do not depend on the packets.
     */
    private final byte[] extra;

    /**
     * The ADTS header written before each AAC packet, or {@code null} for raw data blocks and the other codecs.
     */
    private final AdtsHeader adts;

    /**
     * The samples one AAC packet codes, at {@link #countRate}.
     */
    private final int aacFrameLength;

    /**
     * The channel count of an AMR stream, which is the number of frames in each packet.
     */
    private final int amrChannels;

    /**
     * The encoder delay an MP3 format declares, in samples.
     */
    private final int codecDelay;

    /**
     * The statistics of every packet written.
     */
    private final Stats stats = new Stats();

    /**
     * The bytes of an ADTS header.
     */
    private final byte[] adtsBytes = new byte[AdtsHeader.SIZE];

    /**
     * The last packet {@link #prepare(Packet)} converted to the self-delimiting Opus framing.
     */
    private byte[] scratch = new byte[0];

    /**
     * Constructs a writer for a track.
     *
     * @param track the track, of a codec {@link #supports(Codec)} accepts, with its sampling rate and layout
     * @throws IllegalArgumentException if the track lacks the configuration its codec needs, or its rate or channel
     * count does not fit the codec
     * @throws MediaException.Malformed if the configuration is corrupt
     * @throws MediaException.Unsupported if the configuration is of an AAC object type WAV does not carry
     */
    WavCodedWriter(AudioTrack track) throws MediaException.Malformed, MediaException.Unsupported {
        this.codec = track.codec();
        var layout = track.layout().orElseThrow();
        var channels = layout.channels();
        var sampleRate = track.sampleRate();
        this.channelMask = codec == Codec.EAC3 ? WaveFormat.channelMask(layout) : 0;
        var config = track.codecConfig().orElse(null);
        var rate = sampleRate;
        var bits = 0;
        var extra = new byte[0];
        AdtsHeader adts = null;
        var aacFrameLength = 0;
        var amrChannels = 0;
        var codecDelay = 0;
        switch (codec) {
            case AAC -> {
                if (config == null) {
                    throw new IllegalArgumentException("a WAV AAC track needs its AudioSpecificConfig");
                }
                var aac = AudioConfigs.parseAac(config);
                if (!AacRawBlocks.supports(aac.objectType())) {
                    throw new MediaException.Unsupported.Feature("WAV AAC", "WAV carries AAC Main, LC, SSR and LTP,"
                            + " alone or under SBR and PS, in ADTS frames or raw data blocks, not object type "
                            + aac.objectType());
                }
                try {
                    adts = AdtsHeader.fromAudioSpecificConfig(config);
                } catch (MediaException.Unsupported exception) {
                    // HEAACWAVEINFO: raw payload, no profile and level indication, AudioSpecificConfig follows; the
                    // format describes the core stream, without SBR or PS
                    sampleRate = aac.sampleRate();
                    channels = aac.channels() > 0 ? aac.channels() : channels;
                    var info = new ByteWriter(12 + config.length);
                    info.u16le(0);
                    info.u16le(0xFE);
                    info.u16le(0);
                    info.u16le(0);
                    info.u32le(0);
                    info.bytes(config);
                    extra = info.toByteArray();
                }
                rate = aac.sampleRate();
                aacFrameLength = aac.frameLength();
            }
            case FLAC -> {
                if (config == null) {
                    throw new IllegalArgumentException("a WAV FLAC track needs its STREAMINFO configuration");
                }
                AudioConfigs.parseFlac(config);
                extra = Arrays.copyOfRange(config, 8, 8 + FlacStreamInfo.SIZE);
                bits = FlacStreamInfo.read(config, 8).bitsPerSample();
            }
            case OPUS -> {
                rate = 48_000;
                if (config != null && config.length >= 19 && new String(config, 0, 8, StandardCharsets.ISO_8859_1)
                        .equals("OpusHead")) {
                    extra = config.clone();
                } else if (channels <= 2) {
                    extra = AudioConfigs.opusHead(channels, (int) Math.min(0xFFFF, Math.max(0, track.skipSamples())),
                            sampleRate, false);
                } else {
                    throw new IllegalArgumentException("a WAV Opus track of " + channels + " channels needs its OpusHead");
                }
            }
            case AMR_NB, AMR_WB -> {
                var wanted = codec == Codec.AMR_NB ? 8000 : 16_000;
                if (sampleRate != wanted || channels > 15) {
                    throw new IllegalArgumentException("a WAV " + codec.displayName() + " track must have 1 to 15 channels"
                            + " at " + wanted + " Hz");
                }
                amrChannels = channels;
            }
            case MP3 -> codecDelay = (int) Math.min(0xFFFF, Math.max(0, track.skipSamples()));
            default -> {
            }
        }
        this.channels = channels;
        this.sampleRate = sampleRate;
        this.countRate = rate;
        this.bitsPerSample = bits;
        this.extra = extra;
        this.adts = adts;
        this.aacFrameLength = aacFrameLength;
        this.amrChannels = amrChannels;
        this.codecDelay = codecDelay;
    }

    /**
     * Returns whether this writer handles a codec.
     *
     * @param codec the codec of a track
     * @return {@code true} for MP3, AC-3, E-AC-3, AAC, FLAC, Opus and AMR
     */
    static boolean supports(Codec codec) {
        return switch (codec) {
            case MP3, AC3, EAC3, AAC, FLAC, OPUS, AMR_NB, AMR_WB -> true;
            default -> false;
        };
    }

    /**
     * Returns the bytes the {@code data} chunk starts with before the first packet: the multichannel magic and channel
     * description of AMR with more than one channel.
     *
     * @return the bytes, empty for the other streams
     */
    byte[] prefix() {
        if (amrChannels <= 1) {
            return new byte[0];
        }
        var magic = (codec == Codec.AMR_WB ? "#!AMR-WB_MC1.0\n" : "#!AMR_MC1.0\n").getBytes(StandardCharsets.ISO_8859_1);
        var header = Arrays.copyOf(magic, magic.length + 4);
        header[header.length - 1] = (byte) amrChannels;
        return header;
    }

    /**
     * Checks a packet and returns the number of bytes it takes in the {@code data} chunk.
     *
     * <p>An Opus packet is converted to the self-delimiting framing, which the next {@link #write} writes.
     *
     * @param packet the packet to store, of the track
     * @return the stored size, in bytes
     * @throws MediaException.Malformed if the packet does not start with a frame of the codec, or is not a whole
     * number of frames where the codec's frames carry their own size
     * @throws MediaException.CapacityExceeded if an AAC packet does not fit an ADTS frame
     */
    int prepare(Packet packet) throws MediaException.Malformed, MediaException.CapacityExceeded {
        var data = packet.data();
        var size = data.length;
        return switch (codec) {
            case MP3 -> {
                if (size < MpegAudioHeader.SIZE || !MpegAudioHeader.isValid(MpegAudioHeader.read(data, 0))) {
                    throw new MediaException.Malformed("the packet does not start with an MPEG audio frame header");
                }
                var layer = MpegAudioHeader.layer(MpegAudioHeader.read(data, 0));
                if (layer != 3) {
                    throw new MediaException.Malformed("a Layer " + layer + " frame in an MP3 track");
                }
                yield size;
            }
            case AC3, EAC3 -> {
                if (Ac3Configs.frameLength(data, 0, size) <= 0) {
                    throw new MediaException.Malformed("the packet does not start with an AC-3 or E-AC-3 sync frame");
                }
                yield size;
            }
            case AMR_NB, AMR_WB -> {
                amrFrames(data);
                yield size;
            }
            case FLAC -> {
                if (AudioConfigs.flacFrameSamples(data) == 0) {
                    throw new MediaException.Malformed("the packet does not start with a FLAC frame header");
                }
                yield size;
            }
            case OPUS -> selfDelimit(data);
            case AAC -> {
                if (adts == null) {
                    yield size;
                }
                if (size + AdtsHeader.SIZE > AdtsHeader.MAX_FRAME_LENGTH) {
                    throw new MediaException.CapacityExceeded("an AAC packet of " + size + " bytes does not fit an ADTS frame");
                }
                yield size + AdtsHeader.SIZE;
            }
            default -> throw new IllegalStateException("not a coded payload: " + codec);
        };
    }

    /**
     * Writes a packet {@link #prepare(Packet)} accepted and adds it to the statistics.
     *
     * @param packet the packet to store, which {@code prepare} accepted
     * @param stored the size {@code prepare} returned for it
     * @param sink the destination
     */
    void write(Packet packet, int stored, CallOutput sink) throws IOException {
        var data = packet.data();
        stats.add(data, stored);
        switch (codec) {
            case OPUS -> sink.write(scratch, 0, stored);
            case AAC -> {
                if (adts != null) {
                    adts.write(adtsBytes, 0, stored);
                    sink.write(adtsBytes);
                }
                sink.write(data);
            }
            default -> sink.write(data);
        }
    }

    /**
     * Returns the {@code fact} sample count of the packets written.
     *
     * @return the samples per channel, at the format's sampling rate
     */
    long samples() {
        return countRate == sampleRate ? stats.samples : Math.multiplyExact(stats.samples, (long) sampleRate) / countRate;
    }

    /**
     * Returns the provisional {@code fmt } chunk body, which depends only on the first packet.
     *
     * @param first the first packet, accepted by {@link #prepare(Packet)}, or {@code null} for a stream without packets
     * @param stored the stored size of {@code first}
     * @return the body
     */
    byte[] format(Packet first, int stored) {
        return format(provisional(first, stored), false);
    }

    /**
     * {@return the final {@code fmt } chunk body, from every packet written}
     */
    byte[] format() {
        return format(stats, true);
    }

    /**
     * Returns the statistics of one packet.
     *
     * @param first the packet, or {@code null}
     * @param stored its stored size
     * @return the statistics
     */
    private Stats provisional(Packet first, int stored) {
        var provisional = new Stats();
        if (first != null) {
            provisional.add(first.data(), stored);
        }
        return provisional;
    }

    /**
     * Builds a {@code fmt } chunk body.
     *
     * @param stats the packets described
     * @param complete whether {@code stats} covers the whole stream
     * @return the body
     */
    private byte[] format(Stats stats, boolean complete) {
        var blockAlign = complete && stats.constant && stats.units > 0 && stats.first <= 0xFFFF ? stats.first : 1;
        var byteRate = stats.samples > 0 ? Math.round((double) stats.bytes * countRate / stats.samples) : 0;
        var tag = 0;
        var formatExtra = extra;
        var subFormat = WaveFormat.SubFormat.NONE;
        switch (codec) {
            case MP3 -> {
                var header = stats.frames > 0 ? stats.header : 0;
                var bitrate = complete && stats.frames > 0 && stats.constantBitrate
                        ? MpegAudioHeader.bitrateKbps(header) * 1000L : 0;
                if (bitrate > 0) {
                    byteRate = bitrate / 8;
                }
                tag = WaveFormat.MPEG_LAYER3;
                var padding = !complete || stats.padded > 0 && stats.padded < stats.frames ? 0
                        : stats.padded == 0 ? 2 : 1;
                var blockSize = complete && stats.frames > 0 && stats.constantBitrate
                        ? MpegAudioHeader.frameBytes(header, 0) : stats.largest;
                var out = new ByteWriter(MPEG_LAYER3_EXTRA);
                out.u16le(1);
                out.u32le(padding);
                out.u16le(Math.min(blockSize, 0xFFFF));
                out.u16le(1);
                out.u16le(codecDelay);
                formatExtra = out.toByteArray();
            }
            case AC3 -> tag = WaveFormat.DOLBY_AC3;
            case EAC3 -> {
                tag = WaveFormat.DOLBY_AC3;
                subFormat = WaveFormat.SubFormat.DOLBY_DIGITAL_PLUS;
            }
            case AAC -> {
                tag = adts != null ? WaveFormat.MPEG_ADTS_AAC : WaveFormat.MPEG_HEAAC;
                if (adts == null) {
                    blockAlign = 1;
                }
            }
            case FLAC -> tag = WaveFormat.FLAC;
            case OPUS -> tag = WaveFormat.OPUS;
            case AMR_NB -> tag = WaveFormat.AMR_NB;
            case AMR_WB -> tag = WaveFormat.AMR_WB;
            default -> throw new IllegalStateException("not a coded payload: " + codec);
        }
        var format = new WaveFormat(tag, channels, sampleRate, Math.min(byteRate, 0xFFFFFFFFL), blockAlign, bitsPerSample,
                bitsPerSample, channelMask, subFormat, formatExtra);
        var out = new ByteWriter(format.size(true));
        format.write(out, true);
        return out.toByteArray();
    }

    /**
     * Counts the frames of an AMR packet, one per channel.
     *
     * @param data the packet
     * @return the frame count
     * @throws MediaException.Malformed if the packet is not a whole number of frame-blocks
     */
    private int amrFrames(byte[] data) throws MediaException.Malformed {
        var frames = 0;
        var offset = 0;
        while (offset < data.length) {
            offset += 1 + AmrConfigs.payloadSize(codec == Codec.AMR_WB, (data[offset] >> 3) & 0x0F);
            frames++;
        }
        if (frames == 0 || offset != data.length || frames % amrChannels != 0) {
            throw new MediaException.Malformed("an AMR packet must hold whole frame-blocks of " + amrChannels
                    + " frames");
        }
        return frames;
    }

    /**
     * Counts the frames of an AMR packet that {@link #amrFrames(byte[])} accepted.
     *
     * @param data the packet
     * @return the frame count
     */
    private int countedAmrFrames(byte[] data) {
        var frames = 0;
        for (var offset = 0; offset < data.length; frames++) {
            offset += 1 + AmrConfigs.payloadSize(codec == Codec.AMR_WB, (data[offset] >> 3) & 0x0F);
        }
        return frames;
    }

    /**
     * Converts an Opus packet from the standard framing of RFC 6716 section 3 to the self-delimiting framing of its
     * Appendix B into {@link #scratch}, adding the length of the frame the standard framing leaves implicit.
     *
     * @param packet the packet in the standard framing
     * @return the converted length
     * @throws MediaException.Malformed if the packet breaks the framing rules
     */
    private int selfDelimit(byte[] packet) throws MediaException.Malformed {
        var size = packet.length;
        if (size == 0) {
            throw new MediaException.Malformed("an empty Opus packet");
        }
        var samples = AudioConfigs.opusPacketSamples(packet);
        if (samples == 0) {
            throw new MediaException.Malformed("an Opus packet of zero frames or longer than 120 ms");
        }
        int insertAt;
        long length;
        switch (packet[0] & 3) {
            case 0 -> {
                insertAt = 1;
                length = size - 1;
            }
            case 1 -> {
                if (((size - 1) & 1) != 0) {
                    throw new MediaException.Malformed("a code 1 Opus packet of an odd payload size");
                }
                insertAt = 1;
                length = (size - 1) / 2;
            }
            case 2 -> {
                var first = opusLength(packet, 1);
                insertAt = 1 + (first >>> 16);
                length = size - insertAt - (long) (first & 0xFFFF);
                checkOpusFrame(first & 0xFFFF);
            }
            default -> {
                if (size < 2) {
                    throw new MediaException.Malformed("a code 3 Opus packet without its frame count");
                }
                var count = packet[1] & 0xFF;
                var frames = count & 0x3F;
                var position = 2;
                long padding = 0;
                if ((count & 0x40) != 0) {
                    int value;
                    do {
                        if (position >= size) {
                            throw new MediaException.Malformed("a truncated Opus padding length");
                        }
                        value = packet[position++] & 0xFF;
                        padding += value == 255 ? 254 : value;
                    } while (value == 255);
                }
                if ((count & 0x80) == 0) {
                    var body = size - position - padding;
                    if (body < 0 || body % frames != 0) {
                        throw new MediaException.Malformed("a constant-bitrate Opus packet of unequal frames");
                    }
                    insertAt = position;
                    length = body / frames;
                } else {
                    long sum = 0;
                    for (var frame = 0; frame < frames - 1; frame++) {
                        var field = opusLength(packet, position);
                        checkOpusFrame(field & 0xFFFF);
                        sum += field & 0xFFFF;
                        position += field >>> 16;
                    }
                    insertAt = position;
                    length = size - position - padding - sum;
                }
            }
        }
        if (length < 0) {
            throw new MediaException.Malformed("an Opus packet shorter than its frame lengths");
        }
        checkOpusFrame(length);
        var field = length < 252 ? 1 : 2;
        var stored = size + field;
        if (scratch.length < stored) {
            scratch = new byte[Math.max(stored, scratch.length * 2)];
        }
        System.arraycopy(packet, 0, scratch, 0, insertAt);
        if (field == 1) {
            scratch[insertAt] = (byte) length;
        } else {
            var low = 252 + (int) (length & 3);
            scratch[insertAt] = (byte) low;
            scratch[insertAt + 1] = (byte) ((length - low) >> 2);
        }
        System.arraycopy(packet, insertAt, scratch, insertAt + field, size - insertAt);
        return stored;
    }

    /**
     * Reads a frame length field of an Opus packet (RFC 6716 section 3.1).
     *
     * @param packet the packet as the track carries it
     * @param offset the index of the field
     * @return the length in the low 16 bits and the field size above them
     * @throws MediaException.Malformed if the field is cut short
     */
    private static int opusLength(byte[] packet, int offset) throws MediaException.Malformed {
        if (offset >= packet.length) {
            throw new MediaException.Malformed("a truncated Opus frame length");
        }
        var first = packet[offset] & 0xFF;
        if (first < 252) {
            return 1 << 16 | first;
        }
        if (offset + 1 >= packet.length) {
            throw new MediaException.Malformed("a truncated Opus frame length");
        }
        return 2 << 16 | (first + 4 * (packet[offset + 1] & 0xFF));
    }

    /**
     * Checks an Opus frame length against RFC 6716 rule R2.
     *
     * @param length the frame length
     * @throws MediaException.Malformed if the frame is longer than 1275 bytes
     */
    private static void checkOpusFrame(long length) throws MediaException.Malformed {
        if (length > MAX_OPUS_FRAME) {
            throw new MediaException.Malformed("an Opus frame of " + length + " bytes");
        }
    }

    /**
     * Returns the samples an AC-3 or E-AC-3 access unit codes: those of its AC-3 frames and of the independent frames
     * of its substream 0.
     *
     * @param data the access unit
     * @return the samples per channel
     */
    private static int ac3Samples(byte[] data) {
        var samples = 0;
        var offset = 0;
        while (data.length - offset >= 6) {
            var length = Ac3Configs.frameLength(data, offset, data.length - offset);
            if (length <= 0) {
                break;
            }
            if (Ac3Configs.startsAccessUnit(data, offset)) {
                var info = data[offset + 4] & 0xFF;
                var blocks = (data[offset + 5] & 0xFF) >> 3 <= 10 || info >> 6 == 3 ? 6
                        : Ac3Configs.BLOCKS[(info >> 4) & 3];
                samples += 256 * blocks;
            }
            offset += length;
        }
        return samples;
    }

    /**
     * Saves the counts of the packets written, for a muxer whose calls since may be taken back.
     *
     * @return puts the counts back to those of this time
     */
    Runnable checkpoint() {
        var saved = new Stats();
        saved.copyFrom(stats);
        return () -> stats.copyFrom(saved);
    }

    /**
     * Accumulates what the format structures describe about the packets.
     */
    private final class Stats {
        /**
         * The number of units: MP3 frames, or packets for the other codecs.
         */
        private long units;

        /**
         * The stored size of the first unit.
         */
        private int first;

        /**
         * The stored size of the largest unit.
         */
        private int largest;

        /**
         * Whether every unit has the stored size of the first.
         */
        private boolean constant = true;

        /**
         * The bytes stored.
         */
        private long bytes;

        /**
         * The samples per channel, at {@link #countRate}.
         */
        private long samples;

        /**
         * The number of MP3 frames.
         */
        private long frames;

        /**
         * The header of the first MP3 frame.
         */
        private int header;

        /**
         * The number of MP3 frames with the padding bit set.
         */
        private long padded;

        /**
         * Whether every MP3 frame has the bit rate of the first, which is not free format.
         */
        private boolean constantBitrate = true;

        /**
         * Makes these counts those of another tally.
         *
         * @param source the tally copied
         */
        private void copyFrom(Stats source) {
            units = source.units;
            first = source.first;
            largest = source.largest;
            constant = source.constant;
            bytes = source.bytes;
            samples = source.samples;
            frames = source.frames;
            header = source.header;
            padded = source.padded;
            constantBitrate = source.constantBitrate;
        }

        /**
         * Adds a packet.
         *
         * @param data the packet as given
         * @param stored the bytes it takes in the {@code data} chunk
         */
        private void add(byte[] data, int stored) {
            bytes += stored;
            switch (codec) {
                case MP3 -> addMpeg(data);
                case AC3, EAC3 -> samples += ac3Samples(data);
                case AMR_NB, AMR_WB ->
                        samples += (long) countedAmrFrames(data) / amrChannels * (codec == Codec.AMR_WB ? 320 : 160);
                case FLAC -> samples += AudioConfigs.flacFrameSamples(data);
                case OPUS -> samples += AudioConfigs.opusPacketSamples(data);
                case AAC -> samples += aacFrameLength;
                default -> {
                }
            }
            if (codec != Codec.MP3) {
                unit(stored);
            }
        }

        /**
         * Adds the frames of an MP3 packet; bytes after the last frame that do not start a compatible frame belong to
         * it.
         *
         * @param data the packet
         */
        private void addMpeg(byte[] data) {
            var offset = 0;
            while (offset < data.length) {
                var current = MpegAudioHeader.read(data, offset);
                var nominal = MpegAudioHeader.frameBytes(current, 0);
                var length = nominal + MpegAudioHeader.padding(current);
                if (nominal == 0 || length > data.length - offset - MpegAudioHeader.SIZE) {
                    length = data.length - offset;
                } else {
                    var next = MpegAudioHeader.read(data, offset + length);
                    if (!MpegAudioHeader.isValid(next) || !MpegAudioHeader.isCompatible(current, next)) {
                        length = data.length - offset;
                    }
                }
                addFrame(current, length);
                offset += length;
            }
        }

        /**
         * Adds one MP3 frame.
         *
         * @param current the frame header
         * @param length the frame size in bytes
         */
        private void addFrame(int current, int length) {
            samples += MpegAudioHeader.samplesPerFrame(current);
            unit(length);
            if (frames == 0) {
                header = current;
                constantBitrate = !MpegAudioHeader.isFreeFormat(current);
            } else if (MpegAudioHeader.bitrateIndex(current) != MpegAudioHeader.bitrateIndex(header)) {
                constantBitrate = false;
            }
            frames++;
            if (MpegAudioHeader.isPadded(current)) {
                padded++;
            }
        }

        /**
         * Adds a unit size.
         *
         * @param size the stored size
         */
        private void unit(int size) {
            if (units == 0) {
                first = size;
            } else if (size != first) {
                constant = false;
            }
            largest = Math.max(largest, size);
            units++;
        }
    }
}
