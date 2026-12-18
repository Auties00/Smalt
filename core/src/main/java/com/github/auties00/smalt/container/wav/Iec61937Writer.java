package com.github.auties00.smalt.container.wav;

import com.github.auties00.smalt.container.internal.WaveFormat;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.codec.Ac3Configs;
import com.github.auties00.smalt.internal.codec.AudioConfigs;
import com.github.auties00.smalt.internal.header.AdtsHeader;
import com.github.auties00.smalt.internal.header.MpegAudioHeader;
import com.github.auties00.smalt.internal.io.ByteWriter;
import com.github.auties00.smalt.internal.io.CallOutput;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;

import java.io.IOException;
import java.util.Arrays;

/**
 * Writes the coded audio of a {@link WavMuxer} track as IEC 61937 data bursts (IEC 61937-1, -2, -3, -4 and -6) in the
 * samples of 16-bit PCM: the {@code fmt } structure of the burst stream and the bursts of each packet.
 *
 * <p>A burst starts with the preamble words {@code Pa = 0xF872}, {@code Pb = 0x4E1F}, the burst information
 * {@code Pc} (the data type, the error flag of a packet flagged {@link PacketFlag#CORRUPT}, and data-type-dependent
 * bits) and the length code {@code Pd}; the payload follows in 16-bit words, a last odd byte padded with zero, and
 * zeros fill the rest of the repetition period. Words are stored little-endian, the byte order of the RIFF samples.
 * Every stream uses bitstream number 0.
 *
 * <table class="striped">
 * <caption>Bursts</caption>
 * <thead><tr><th scope="col">Codec</th><th scope="col">Data type</th><th scope="col">Payload</th>
 * <th scope="col">Repetition period, in IEC 61937 frames</th><th scope="col">Frame rate of the burst stream</th>
 * </tr></thead>
 * <tbody>
 * <tr><td>AC-3</td><td>1, {@code bsmod} in {@code Pc} bits 8 to 10</td><td>one sync frame</td><td>1536</td>
 * <td>the sampling rate</td></tr>
 * <tr><td>E-AC-3</td><td>21</td><td>the access units of six audio blocks</td><td>6144</td>
 * <td>four times the sampling rate</td></tr>
 * <tr><td>MP3 (MPEG-1 Layer III)</td><td>5</td><td>one frame</td><td>the frame's samples</td>
 * <td>the sampling rate</td></tr>
 * <tr><td>MP3 (MPEG-2 Layer III at half rate)</td><td>10</td><td>one frame</td>
 * <td>twice the frame's samples</td><td>twice the sampling rate</td></tr>
 * <tr><td>AAC</td><td>7</td><td>one ADTS frame of 1024 samples</td><td>1024</td><td>the ADTS sampling rate</td></tr>
 * </tbody>
 * </table>
 *
 * <p>{@code Pd} is the payload length in bits for AC-3, MP3 and AAC, and in bytes for E-AC-3. A stream ends with its
 * last E-AC-3 group, padded.
 *
 * <p>Instances are not thread-safe.
 */
final class Iec61937Writer {
    /**
     * The size of a burst preamble, in bytes.
     */
    private static final int PREAMBLE = 8;

    /**
     * The size of one IEC 61937 frame, a 16-bit sample of both channels, in bytes.
     */
    private static final int FRAME = 4;

    /**
     * The repetition period of AC-3 bursts, in frames.
     */
    private static final int AC3_PERIOD = 1536;

    /**
     * The repetition period of E-AC-3 bursts, in frames.
     */
    private static final int EAC3_PERIOD = 6144;

    /**
     * The audio blocks of an E-AC-3 burst.
     */
    private static final int EAC3_BLOCKS = 6;

    /**
     * The repetition period of AAC bursts of one raw data block, in frames.
     */
    private static final int AAC_PERIOD = 1024;

    /**
     * The codec written.
     */
    private final Codec codec;

    /**
     * The sampling rate of the coded audio.
     */
    private final int sampleRate;

    /**
     * The channel count of the coded audio.
     */
    private final int codedChannels;

    /**
     * The channel mask of the coded audio's layout.
     */
    private final long codedMask;

    /**
     * Whether the format is a {@code WAVEFORMATEXTENSIBLE_IEC61937} structure.
     */
    private final boolean extensible;

    /**
     * Whether MP3 is of the half-rate MPEG-2 extension.
     */
    private final boolean lowSampleRate;

    /**
     * The ADTS header written before each AAC packet, or {@code null} for the other codecs.
     */
    private final AdtsHeader adts;

    /**
     * The bursts of the last {@link #prepare(Packet)} or {@link #flush()}, ready for {@link #write(MediaSink)}.
     */
    private byte[] out = new byte[0];

    /**
     * The number of bytes of {@link #out} to write.
     */
    private int outLength;

    /**
     * The bitstream bytes of the payload being assembled: an E-AC-3 group or an AAC frame.
     */
    private byte[] payload = new byte[0];

    /**
     * The number of bytes of the E-AC-3 group being assembled.
     */
    private int groupLength;

    /**
     * The audio blocks of the E-AC-3 group being assembled.
     */
    private int groupBlocks;

    /**
     * Whether a packet of the E-AC-3 group being assembled is flagged corrupt.
     */
    private boolean pendingCorrupt;

    /**
     * The coded bytes of the packets written.
     */
    private long codedBytes;

    /**
     * The samples per channel of the packets written.
     */
    private long samples;

    /**
     * Constructs a writer for a track.
     *
     * @param track the track, of a codec {@link #supports(Codec)} accepts, with its sampling rate and layout
     * @param extensible whether the format is a {@code WAVEFORMATEXTENSIBLE_IEC61937} structure rather than PCM
     * @throws IllegalArgumentException if the track's sampling rate cannot be carried in bursts, or an AAC track has
     * no configuration
     * @throws MediaException.Malformed if the configuration of an AAC track is truncated
     * @throws MediaException.Unsupported if the configuration of an AAC track cannot be carried in bursts
     */
    Iec61937Writer(AudioTrack track, boolean extensible) throws MediaException.Malformed, MediaException.Unsupported {
        this.codec = track.codec();
        this.sampleRate = track.sampleRate();
        var layout = track.layout().orElseThrow();
        this.codedChannels = layout.channels();
        this.codedMask = WaveFormat.channelMask(layout);
        this.extensible = extensible;
        var lowSampleRate = false;
        AdtsHeader adts = null;
        switch (codec) {
            case MP3 -> lowSampleRate = switch (sampleRate) {
                case 32_000, 44_100, 48_000 -> false;
                case 16_000, 22_050, 24_000 -> true;
                default -> throw new IllegalArgumentException("IEC 61937 carries no MP3 at " + sampleRate + " Hz");
            };
            case AAC -> {
                var config = track.codecConfig().orElseThrow(
                        () -> new IllegalArgumentException("an AAC track needs its AudioSpecificConfig"));
                var aac = AudioConfigs.parseAac(config);
                if (aac.frameLength() != 1024) {
                    throw new MediaException.Unsupported.Feature("IEC 61937", "IEC 61937 carries AAC frames of 1024"
                            + " samples, not " + aac.frameLength());
                }
                adts = AdtsHeader.fromAudioSpecificConfig(config);
            }
            default -> {
            }
        }
        this.lowSampleRate = lowSampleRate;
        this.adts = adts;
    }

    /**
     * Returns whether IEC 61937 bursts carry a codec.
     *
     * @param codec the codec of a track
     * @return {@code true} for AC-3, E-AC-3, MP3 and AAC
     */
    static boolean supports(Codec codec) {
        return switch (codec) {
            case AC3, EAC3, MP3, AAC -> true;
            default -> false;
        };
    }

    /**
     * {@return the size of one sample frame of the burst stream, a 16-bit sample of both channels, in bytes}
     */
    int blockAlign() {
        return FRAME;
    }

    /**
     * {@return the sampling rate of the burst stream, the rate of its sample frames}
     */
    long rate() {
        return switch (codec) {
            case EAC3 -> 4L * sampleRate;
            case MP3 -> lowSampleRate ? 2L * sampleRate : sampleRate;
            case AAC -> adts.sampleRate();
            default -> sampleRate;
        };
    }

    /**
     * Returns the {@code fmt } chunk body.
     *
     * <p>The plain form is stereo {@code WAVE_FORMAT_PCM}. The extensible form names the IEC 61937 sub-format of the
     * codec and appends the coded sampling rate, channel count and average byte rate of
     * {@code WAVEFORMATEXTENSIBLE_IEC61937}; the byte rate is 0 until the stream is complete. Both forms have the same
     * size at every stage.
     *
     * @param complete whether every packet was written
     * @return the body
     */
    byte[] format(boolean complete) {
        var channels = 2;
        var rate = rate();
        var align = blockAlign();
        WaveFormat format;
        if (extensible) {
            var subFormat = WaveFormat.SubFormat.IEC61937;
            int tag;
            switch (codec) {
                case AC3 -> {
                    tag = WaveFormat.DOLBY_AC3_SPDIF;
                    subFormat = WaveFormat.SubFormat.STANDARD;
                }
                case EAC3 -> tag = 10;
                case MP3 -> tag = 4;
                case AAC -> tag = 6;
                default -> throw new IllegalStateException("not an IEC 61937 codec: " + codec);
            }
            var average = complete && samples > 0 ? Math.round((double) codedBytes * sampleRate / samples) : 0;
            var extra = new ByteWriter(12);
            extra.u32le(sampleRate);
            extra.u32le(codedChannels);
            extra.u32le(Math.min(average, 0xFFFFFFFFL));
            format = new WaveFormat(tag, channels, rate, rate * align, align, 16, 16, codedMask, subFormat,
                    extra.toByteArray());
        } else {
            format = new WaveFormat(WaveFormat.PCM, channels, rate, rate * align, align, 16, 16, 0,
                    WaveFormat.SubFormat.NONE, new byte[0]);
        }
        var bytes = new ByteWriter(format.size(false));
        format.write(bytes, false);
        return bytes.toByteArray();
    }

    /**
     * Converts a packet to the bursts it completes, which the next {@link #write(MediaSink)} writes.
     *
     * <p>E-AC-3 packets are gathered into groups, so a packet may complete no burst. A rejected packet leaves the
     * stream as it was.
     *
     * @param packet the packet, of the track
     * @return the number of bytes of the bursts, a multiple of the burst stream's sample frame
     * @throws MediaException.Malformed if the packet does not hold whole frames of the codec, or an MP3 frame's
     * sampling rate is not the track's
     * @throws MediaException.Unsupported if the packet holds a free-format MP3 frame, which IEC 61937 cannot carry
     * @throws MediaException.CapacityExceeded if the packet does not fit a burst
     */
    int prepare(Packet packet) throws MediaException.Malformed, MediaException.Unsupported,
            MediaException.CapacityExceeded {
        outLength = 0;
        var data = packet.data();
        var corrupt = packet.flags().contains(PacketFlag.CORRUPT);
        var counted = samples;
        try {
            switch (codec) {
                case AC3 -> prepareAc3(data, corrupt);
                case EAC3 -> prepareEac3(data, corrupt);
                case MP3 -> prepareMp3(data, corrupt);
                case AAC -> prepareAac(data, corrupt);
                default -> throw new IllegalStateException("not an IEC 61937 codec: " + codec);
            }
        } catch (MediaException exception) {
            samples = counted;
            outLength = 0;
            throw exception;
        }
        codedBytes += data.length;
        return outLength;
    }

    /**
     * Converts what the last packets left pending, the last E-AC-3 group, to its burst, which the next
     * {@link #write(MediaSink)} writes.
     *
     * @return the number of bytes of the burst, 0 when nothing is pending
     */
    int flush() {
        outLength = 0;
        if (codec == Codec.EAC3 && groupLength > 0) {
            emitGroup();
        }
        return outLength;
    }

    /**
     * Writes the bursts of the last {@link #prepare(Packet)} or {@link #flush()}.
     *
     * @param sink the destination
     */
    void write(CallOutput sink) throws IOException {
        if (outLength > 0) {
            sink.write(out, 0, outLength);
        }
    }

    /**
     * Splits an AC-3 packet into sync frames, one burst each.
     *
     * @param data the packet
     * @param corrupt whether the packet is flagged corrupt
     */
    private void prepareAc3(byte[] data, boolean corrupt)
            throws MediaException.Malformed, MediaException.CapacityExceeded {
        var offset = 0;
        while (offset < data.length) {
            var length = Ac3Configs.frameLength(data, offset, data.length - offset);
            if (length <= 0 || length > data.length - offset || (data[offset + 5] & 0xFF) >> 3 > 10) {
                throw new MediaException.Malformed("the packet does not hold whole AC-3 sync frames");
            }
            var info = Iec61937Demuxer.TYPE_AC3 | (data[offset + 5] & 7) << 8;
            burst(info, corrupt, data, offset, length, 8L * length, AC3_PERIOD);
            samples += AC3_PERIOD;
            offset += length;
        }
    }

    /**
     * Adds an E-AC-3 access unit to the group of six audio blocks, emitting the group when it is complete or when the
     * unit would overfill it.
     *
     * @param data the access unit
     * @param corrupt whether the packet is flagged corrupt
     */
    private void prepareEac3(byte[] data, boolean corrupt)
            throws MediaException.Malformed, MediaException.CapacityExceeded {
        var blocks = 0;
        var offset = 0;
        while (offset < data.length) {
            var length = Ac3Configs.frameLength(data, offset, data.length - offset);
            if (length <= 0 || length > data.length - offset || (data[offset + 5] & 0xFF) >> 3 <= 10) {
                throw new MediaException.Malformed("the packet does not hold whole E-AC-3 sync frames");
            }
            if (Ac3Configs.startsAccessUnit(data, offset)) {
                var info = data[offset + 4] & 0xFF;
                blocks += info >> 6 == 3 ? 6 : Ac3Configs.BLOCKS[(info >> 4) & 3];
            }
            offset += length;
        }
        if (blocks == 0) {
            throw new MediaException.Malformed("the packet holds no independent E-AC-3 frame of substream 0");
        }
        var capacity = EAC3_PERIOD * FRAME - PREAMBLE;
        if (data.length > capacity) {
            throw new MediaException.CapacityExceeded("an E-AC-3 access unit of " + data.length
                    + " bytes does not fit an IEC 61937 burst of " + capacity);
        }
        if (groupLength > 0 && (groupBlocks + blocks > EAC3_BLOCKS || groupLength + data.length > capacity)) {
            emitGroup();
        }
        if (payload.length < capacity) {
            payload = new byte[capacity];
        }
        System.arraycopy(data, 0, payload, groupLength, data.length);
        groupLength += data.length;
        groupBlocks += blocks;
        pendingCorrupt |= corrupt;
        samples += 256L * blocks;
        if (groupBlocks >= EAC3_BLOCKS) {
            emitGroup();
        }
    }

    /**
     * Saves the whole state of the writer, the bursts and the group it builds included, for a muxer whose calls
     * since may be taken back.
     *
     * @return puts the writer back to its state at this time
     */
    Runnable checkpoint() {
        var out = Arrays.copyOf(this.out, outLength);
        var payload = Arrays.copyOf(this.payload, groupLength);
        var groupBlocks = this.groupBlocks;
        var pendingCorrupt = this.pendingCorrupt;
        var codedBytes = this.codedBytes;
        var samples = this.samples;
        return () -> {
            if (this.out.length < out.length) {
                this.out = new byte[out.length];
            }
            System.arraycopy(out, 0, this.out, 0, out.length);
            this.outLength = out.length;
            if (this.payload.length < payload.length) {
                this.payload = new byte[payload.length];
            }
            System.arraycopy(payload, 0, this.payload, 0, payload.length);
            this.groupLength = payload.length;
            this.groupBlocks = groupBlocks;
            this.pendingCorrupt = pendingCorrupt;
            this.codedBytes = codedBytes;
            this.samples = samples;
        };
    }

    /**
     * Returns what takes {@link #flush()} back.
     *
     * @return puts back the state this writer has now
     */
    Runnable undoFlush() {
        var outLength = this.outLength;
        var groupLength = this.groupLength;
        var groupBlocks = this.groupBlocks;
        var pendingCorrupt = this.pendingCorrupt;
        return () -> {
            this.outLength = outLength;
            this.groupLength = groupLength;
            this.groupBlocks = groupBlocks;
            this.pendingCorrupt = pendingCorrupt;
        };
    }

    /**
     * Emits the burst of the E-AC-3 group.
     */
    private void emitGroup() {
        // a group never exceeds the capacity of its burst, which prepareEac3 checks before adding a unit
        fill(Iec61937Demuxer.TYPE_EAC3, pendingCorrupt, payload, 0, groupLength, groupLength, EAC3_PERIOD);
        groupLength = 0;
        groupBlocks = 0;
        pendingCorrupt = false;
    }

    /**
     * Splits an MP3 packet into frames, one burst each; bytes after the last frame that do not start a compatible
     * frame belong to it.
     *
     * @param data the packet
     * @param corrupt whether the packet is flagged corrupt
     */
    private void prepareMp3(byte[] data, boolean corrupt)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.CapacityExceeded {
        var offset = 0;
        while (offset < data.length) {
            var header = data.length - offset >= MpegAudioHeader.SIZE ? MpegAudioHeader.read(data, offset) : 0;
            if (!MpegAudioHeader.isValid(header) || MpegAudioHeader.layer(header) != 3) {
                throw new MediaException.Malformed("the packet does not hold whole MP3 frames");
            }
            if (MpegAudioHeader.isFreeFormat(header)) {
                throw new MediaException.Unsupported.Feature("IEC 61937", "IEC 61937 carries no free-format MP3");
            }
            if (MpegAudioHeader.sampleRate(header) != sampleRate) {
                throw new MediaException.Malformed("an MP3 frame at " + MpegAudioHeader.sampleRate(header)
                        + " Hz in a " + sampleRate + " Hz track");
            }
            var length = MpegAudioHeader.frameBytes(header, 0) + MpegAudioHeader.padding(header);
            if (length > data.length - offset) {
                throw new MediaException.Malformed("the packet cuts an MP3 frame short");
            }
            if (data.length - offset - length < MpegAudioHeader.SIZE) {
                length = data.length - offset;
            } else {
                var next = MpegAudioHeader.read(data, offset + length);
                if (!MpegAudioHeader.isValid(next) || !MpegAudioHeader.isCompatible(header, next)) {
                    length = data.length - offset;
                }
            }
            var type = lowSampleRate ? Iec61937Demuxer.TYPE_MPEG2_LAYER3_LSF : Iec61937Demuxer.TYPE_MPEG1_LAYER23;
            var frameSamples = MpegAudioHeader.samplesPerFrame(header);
            burst(type, corrupt, data, offset, length, 8L * length, lowSampleRate ? 2 * frameSamples : frameSamples);
            samples += frameSamples;
            offset += length;
        }
    }

    /**
     * Writes an AAC raw data block as one ADTS frame in one burst.
     *
     * @param data the raw data block
     * @param corrupt whether the packet is flagged corrupt
     */
    private void prepareAac(byte[] data, boolean corrupt) throws MediaException.CapacityExceeded {
        var length = AdtsHeader.SIZE + data.length;
        if (length > AdtsHeader.MAX_FRAME_LENGTH) {
            throw new MediaException.CapacityExceeded("an AAC packet of " + data.length
                    + " bytes does not fit an ADTS frame");
        }
        if (payload.length < length) {
            payload = new byte[Math.max(length, 2 * payload.length)];
        }
        adts.write(payload, 0, length);
        System.arraycopy(data, 0, payload, AdtsHeader.SIZE, data.length);
        burst(Iec61937Demuxer.TYPE_AAC, corrupt, payload, 0, length, 8L * length, AAC_PERIOD);
        samples += AAC_PERIOD;
    }

    /**
     * Appends one burst to {@link #out}.
     *
     * @param info the {@code Pc} word without the error flag
     * @param corrupt whether the error flag is set
     * @param data the bytes holding the payload, in bitstream byte order
     * @param offset the offset of the payload
     * @param length the payload length, in bytes
     * @param lengthCode the {@code Pd} word
     * @param period the repetition period, in frames
     * @throws MediaException.CapacityExceeded if the payload does not fit the repetition period
     */
    private void burst(int info, boolean corrupt, byte[] data, int offset, int length, long lengthCode, int period)
            throws MediaException.CapacityExceeded {
        var size = period * FRAME;
        if (PREAMBLE + length > size) {
            throw new MediaException.CapacityExceeded("a payload of " + length + " bytes does not fit an IEC 61937"
                    + " burst of " + size);
        }
        fill(info, corrupt, data, offset, length, lengthCode, period);
    }

    /**
     * Appends one burst whose payload fits its repetition period to {@link #out}.
     *
     * @param info the {@code Pc} word without the error flag
     * @param corrupt whether the error flag is set
     * @param data the bytes holding the payload, in bitstream byte order
     * @param offset the offset of the payload
     * @param length the payload length, in bytes, at most the period's bytes less the preamble
     * @param lengthCode the {@code Pd} word
     * @param period the repetition period, in frames
     */
    private void fill(int info, boolean corrupt, byte[] data, int offset, int length, long lengthCode, int period) {
        var size = period * FRAME;
        reserve(size);
        var at = outLength;
        word(at, 0xF872);
        word(at + 2, 0x4E1F);
        word(at + 4, info | (corrupt ? 0x80 : 0));
        word(at + 6, (int) lengthCode);
        swapInto(data, offset, length, at + PREAMBLE);
        Arrays.fill(out, at + PREAMBLE + (length + 1 & ~1), at + size, (byte) 0);
        outLength += size;
    }

    /**
     * Grows {@link #out} so that it holds {@code bytes} more after {@link #outLength}.
     *
     * @param bytes the room needed
     */
    private void reserve(int bytes) {
        if (out.length - outLength < bytes) {
            out = Arrays.copyOf(out, Math.max(outLength + bytes, 2 * out.length));
        }
    }

    /**
     * Stores a 16-bit word little-endian in {@link #out}.
     *
     * @param at the offset
     * @param value the word
     */
    private void word(int at, int value) {
        out[at] = (byte) value;
        out[at + 1] = (byte) (value >> 8);
    }

    /**
     * Copies bitstream bytes into {@link #out} as little-endian 16-bit words, a last odd byte padded with zero.
     *
     * @param data the bytes
     * @param offset the offset of the first byte
     * @param length the number of bytes
     * @param at the offset in {@link #out}
     */
    private void swapInto(byte[] data, int offset, int length, int at) {
        var pairs = length & ~1;
        for (var index = 0; index < pairs; index += 2) {
            out[at + index] = data[offset + index + 1];
            out[at + index + 1] = data[offset + index];
        }
        if ((length & 1) != 0) {
            out[at + pairs] = 0;
            out[at + pairs + 1] = data[offset + pairs];
        }
    }
}
