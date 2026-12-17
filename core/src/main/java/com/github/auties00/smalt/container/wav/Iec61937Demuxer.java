package com.github.auties00.smalt.container.wav;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.internal.AacExtensions;
import com.github.auties00.smalt.container.internal.AacRawBlocks;
import com.github.auties00.smalt.container.internal.Latm;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.bits.MsbBitReader;
import com.github.auties00.smalt.internal.bits.MsbBitWriter;
import com.github.auties00.smalt.internal.codec.Ac3Configs;
import com.github.auties00.smalt.internal.codec.AudioConfigs;
import com.github.auties00.smalt.internal.header.AdtsHeader;
import com.github.auties00.smalt.internal.header.MpegAudioHeader;
import com.github.auties00.smalt.internal.io.Backlog;
import com.github.auties00.smalt.internal.io.ReadAheadCache;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.PacketSideData;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads the data bursts of an IEC 61937 stream (IEC 61937-1 to -5, -9 and -11) carried in the 16-bit samples of a
 * WAVE {@code data} chunk, stereo or the 8 channels of the high bit rate formats, which hold the same sequence of
 * 16-bit words: AC-3, E-AC-3, MPEG-1 and MPEG-2 audio, MPEG-2 AAC in ADTS framing and MPEG-4 AAC in LOAS
 * framing.
 *
 * <p>A burst starts on a 16-bit boundary with the preamble words {@code Pa = 0xF872} and {@code Pb = 0x4E1F}, the
 * burst information {@code Pc} (the data type in bits 0 to 4, the error flag in bit 7, data-type-dependent
 * information in bits 5, 6 and 8 to 12, the bitstream number in bits 13 to 15) and the length code {@code Pd} (the
 * payload length in bytes for E-AC-3, in bits for the other data types). The words are stored
 * in the byte order of the samples, little-endian in RIFF, and either order is accepted. The
 * stream follows the codec family and bitstream number of its first burst of a supported data type; null, pause and
 * other bursts are skipped, as are the bytes between bursts.
 *
 * <table class="striped">
 * <caption>Data types</caption>
 * <thead><tr><th scope="col">Data type</th><th scope="col">Payload</th><th scope="col">Packets</th>
 * <th scope="col">Repetition period, in frames</th></tr></thead>
 * <tbody>
 * <tr><td>1 (AC-3), 21 (E-AC-3)</td><td>sync frames</td><td>one per access unit (an AC-3 frame, or an independent
 * E-AC-3 frame with the dependent frames that follow it)</td><td>1536, 6144</td></tr>
 * <tr><td>4, 5, 6, 8, 9, 10 (MPEG audio)</td><td>MPEG audio frames</td><td>one per frame; the MPEG-2 extension
 * bitstream that follows the base frame in data type 6 stays with it</td><td>384, 1152, 1152, 768, 2304, 1152</td></tr>
 * <tr><td>7, 19 (MPEG-2 AAC)</td><td>ADTS frames</td><td>one per frame's raw data blocks, as the ADTS demuxer
 * splits them</td><td>the frame's samples</td></tr>
 * <tr><td>20 (MPEG-4 AAC)</td><td>LOAS frames</td><td>one per subframe, a raw data block of 1024 samples; the
 * track takes the first {@code StreamMuxConfig}</td><td>the frame's samples</td></tr>
 * </tbody>
 * </table>
 *
 * <p>Timestamps are in samples of the coded stream. The first packet of a burst is stamped with the burst's position
 * on the IEC 61937 timeline, a repetition period lasting the samples one burst carries (for example 1536 for AC-3
 * and 576 for an MPEG-2 Layer III frame at half rate); the packets after it follow at their durations. Every packet
 * is a key frame. A burst whose error flag is set yields packets flagged {@link PacketFlag#CORRUPT}, and a burst cut
 * short by the end of the data is dropped. The track's duration is the length of the data on the timeline.
 *
 * <p>Instances are not thread-safe.
 */
final class Iec61937Demuxer implements Demuxer {
    /**
     * The data type of AC-3 bursts.
     */
    static final int TYPE_AC3 = 1;

    /**
     * The data type of MPEG-1 Layer I bursts.
     */
    static final int TYPE_MPEG1_LAYER1 = 4;

    /**
     * The data type of MPEG-1 Layer II and III bursts and MPEG-2 bursts without extension.
     */
    static final int TYPE_MPEG1_LAYER23 = 5;

    /**
     * The data type of MPEG-2 bursts with extension.
     */
    static final int TYPE_MPEG2_EXTENSION = 6;

    /**
     * The data type of MPEG-2 AAC bursts of 1024 samples.
     */
    static final int TYPE_AAC = 7;

    /**
     * The data type of MPEG-2 Layer I bursts at half the sampling rate.
     */
    static final int TYPE_MPEG2_LAYER1_LSF = 8;

    /**
     * The data type of MPEG-2 Layer II bursts at half the sampling rate.
     */
    static final int TYPE_MPEG2_LAYER2_LSF = 9;

    /**
     * The data type of MPEG-2 Layer III bursts at half the sampling rate.
     */
    static final int TYPE_MPEG2_LAYER3_LSF = 10;

    /**
     * The data type of MPEG-2 AAC bursts of 2048 or 4096 samples.
     */
    static final int TYPE_AAC_LONG = 19;

    /**
     * The data type of MPEG-4 AAC bursts in LOAS framing (IEC 61937-11).
     */
    static final int TYPE_MPEG4_AAC = 20;

    /**
     * The data type of E-AC-3 bursts.
     */
    static final int TYPE_EAC3 = 21;

    /**
     * The size of a burst preamble ({@code Pa}, {@code Pb}, {@code Pc}, {@code Pd}), in bytes.
     */
    private static final int PREAMBLE = 8;

    /**
     * The number of payload bytes the search for the first burst checks.
     */
    private static final int PROBE = 16;

    /**
     * The size of one IEC 61937 frame, a 16-bit sample of both channels, in bytes.
     */
    private static final int FRAME = 4;

    /**
     * The size of the window the data is read through, in bytes.
     */
    private static final int WINDOW = 128 * 1024;

    /**
     * The size of the blocks the search for the next preamble reads, in bytes.
     */
    private static final int SCAN_BLOCK = 4096;

    /**
     * The largest number of samples of an AAC burst, four raw data blocks.
     */
    private static final int MAX_AAC_SAMPLES = 4096;

    /**
     * The flags of an intact access unit.
     */
    private static final Set<PacketFlag> KEY = Set.of(PacketFlag.KEY);

    /**
     * The flags of an access unit of a burst whose error flag is set.
     */
    private static final Set<PacketFlag> KEY_CORRUPT = Set.of(PacketFlag.KEY, PacketFlag.CORRUPT);

    /**
     * The codec families of the supported data types.
     */
    enum Family {
        /**
         * AC-3 and E-AC-3.
         */
        AC3,

        /**
         * MPEG-1 and MPEG-2 audio.
         */
        MPEG,

        /**
         * MPEG-2 AAC in ADTS framing.
         */
        AAC,

        /**
         * MPEG-4 AAC in LOAS framing.
         */
        LOAS
    }

    /**
     * Holds where the stream starts and how its bursts are stored.
     *
     * @param offset the source offset of the first burst's preamble
     * @param littleEndian whether the 16-bit words are stored little-endian
     * @param burstInfo the {@code Pc} word of the first burst
     */
    record Start(long offset, boolean littleEndian, int burstInfo) {
        /**
         * {@return the data type of the first burst}
         */
        int type() {
            return burstInfo & 0x1F;
        }

        /**
         * {@return the bitstream number of the first burst, from 0 to 7}
         */
        int bitstream() {
            return burstInfo >>> 13;
        }
    }

    private final MediaSource source;
    private final MediaLimits limits;

    /**
     * The offset of the first sample byte.
     */
    private final long dataStart;

    /**
     * The offset of the end of the samples, or {@link Long#MAX_VALUE} when unknown.
     */
    private final long dataEnd;

    /**
     * The window over the samples.
     */
    private final ReadAheadCache cache;

    /**
     * Whether the 16-bit words are stored little-endian.
     */
    private final boolean littleEndian;

    /**
     * The codec family followed.
     */
    private final Family family;

    /**
     * The bitstream number followed.
     */
    private final int bitstream;

    /**
     * The first burst.
     */
    private final Start start;

    /**
     * The repetition period of the first burst, in frames.
     */
    private final long periodFrames;

    /**
     * The number of samples a repetition period carries, or 0 while the first burst is read to describe the stream.
     */
    private final long periodSamples;

    /**
     * What changes while the demuxer reads.
     */
    private static final class State implements ReaderState<State> {
        /**
         * The packets of the last burst that are not returned yet.
         */
        private final Backlog<Packet> queued = new Backlog<>();

        /**
         * The offset from which the next preamble is searched.
         */
        private long searchFrom;

        /**
         * The offset where the next burst is expected, one repetition period after the last, or {@code -1}.
         */
        private long expected;

        /**
         * The sample before which access units are dropped after a seek.
         */
        private long skipBefore;

        /**
         * The {@code Pc} word of the burst being split.
         */
        private int lastBurstInfo;

        /**
         * Whether the end of the bursts was reached.
         */
        private boolean finished;

        /**
         * The first {@code StreamMuxConfig} of an MPEG-4 AAC stream, once read.
         */
        private Latm.Config loasConfig;

        /**
         * The header of the first ADTS frame, kept while describing an AAC stream.
         */
        private AdtsHeader adtsHeader;

        @Override
        public void copyFrom(State from) {
            queued.copyFrom(from.queued);
            searchFrom = from.searchFrom;
            expected = from.expected;
            skipBefore = from.skipBefore;
            lastBurstInfo = from.lastBurstInfo;
            finished = from.finished;
            loasConfig = from.loasConfig;
            adtsHeader = from.adtsHeader;
        }
    }

    /**
     * Runs the calls of this demuxer, which an interrupt leaves as it was.
     */
    private final ReaderCalls<State> calls = new ReaderCalls<>(State::new);

    /**
     * The state {@link #calls} saves.
     */
    private final State state = calls.state();

    /**
     * The single audio track.
     */
    private final AudioTrack track;

    /**
     * The track list exposed by {@link #tracks()}.
     */
    private final List<Track> tracks;

    /**
     * The bytes of one search block.
     */
    private final byte[] scan = new byte[SCAN_BLOCK];

    /**
     * The preamble of the burst being read.
     */
    private final byte[] preamble = new byte[PREAMBLE];

    /**
     * The payload of the current burst, in bitstream byte order.
     */
    private byte[] payload = new byte[0];

    /**
     * The bytes the access units of the current burst are taken from: {@link #payload}, or {@link #unpacked} for
     * LOAS.
     */
    private byte[] units = payload;

    /**
     * The raw data blocks of the LOAS frames of the current burst.
     */
    private byte[] unpacked = new byte[0];

    /**
     * The reader of the LOAS frame being split.
     */
    private final MsbBitReader loasReader = new MsbBitReader(new byte[0], 0, 0);

    /**
     * The offsets of the access units of the current burst in {@link #units}.
     */
    private int[] unitStarts = new int[8];

    /**
     * The offsets of the ends of the access units of the current burst in {@link #units}.
     */
    private int[] unitEnds = new int[8];

    /**
     * The timestamps of the access units of the current burst.
     */
    private long[] unitTimes = new long[8];

    /**
     * The durations of the access units of the current burst, in samples.
     */
    private int[] unitSamples = new int[8];

    /**
     * Whether each access unit of the current burst comes from a burst whose error flag is set.
     */
    private boolean[] unitCorrupt = new boolean[8];

    /**
     * The number of access units of the current burst.
     */
    private int unitCount;

    /**
     * Constructs a demuxer over the bursts of a data chunk.
     *
     * @param source the input, not closed by this demuxer
     * @param dataStart the offset of the first sample byte
     * @param dataEnd the offset of the end of the samples, or {@code -1} when unknown
     * @param limits the resource bounds
     * @param start the first burst, as {@link #locate} found it
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the first bursts do not carry a valid access unit
     * @throws MediaException.LimitExceeded if the channel count exceeds the limits
     * @throws InterruptedException if the thread is interrupted
     */
    Iec61937Demuxer(MediaSource source, long dataStart, long dataEnd, MediaLimits limits, Start start)
            throws IOException, MediaException.Malformed, MediaException.LimitExceeded, InterruptedException {
        this.source = source;
        this.limits = limits;
        this.dataStart = dataStart;
        this.dataEnd = dataEnd < 0 ? Long.MAX_VALUE : dataEnd;
        this.cache = new ReadAheadCache(source, WINDOW, PREAMBLE, this.dataEnd);
        this.littleEndian = start.littleEndian();
        this.family = family(start.type());
        this.bitstream = start.bitstream();
        this.start = start;
        state.searchFrom = start.offset();
        state.expected = -1;
        this.periodFrames = family == Family.AAC || family == Family.LOAS ? 1 : period(start.burstInfo(), 0);
        var description = describe();
        this.periodSamples = description.periodSamples;
        if (description.layout != null) {
            LimitChecks.checkChannels(limits, description.layout.channels());
        }
        restart(start.offset());
        var frames = dataEnd < 0 ? -1 : (dataEnd - dataStart) / FRAME * periodSamples / periodFrames;
        var builder = AudioTrack.builder()
                .codec(description.codec)
                .timeBase(Rational.timeBaseOf(description.sampleRate))
                .duration(frames)
                .sampleRate(description.sampleRate)
                .layout(description.layout);
        if (description.config != null) {
            builder.codecConfig(description.config);
        }
        this.track = description.refine(builder.build());
        this.tracks = List.of(track);
    }

    /**
     * Describes the stream from its first access unit.
     *
     * @param codec the coding format of the track
     * @param sampleRate the sampling rate
     * @param layout the channel layout
     * @param config the codec configuration, or {@code null}
     * @param periodSamples the number of samples a repetition period carries
     * @param firstUnit the first access unit, for refining an AAC description, or {@code null}
     */
    private record Description(Codec codec, int sampleRate, ChannelLayout layout, byte[] config, long periodSamples,
                               byte[] firstUnit) {
        /**
         * Refines an AAC track for the extensions its first access unit may carry.
         *
         * @param track the track as described
         * @return the refined track
         */
        AudioTrack refine(AudioTrack track) throws InterruptedException {
            return codec == Codec.AAC && AacExtensions.mayRefine(track) ? AacExtensions.refine(track, firstUnit) : track;
        }
    }

    /**
     * Reads the first bursts and describes the stream.
     *
     * @return the description
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the first bursts do not carry a valid access unit
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws InterruptedException if the thread is interrupted
     */
    private Description describe() throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
            InterruptedException {
        var invalid = "IEC 61937 burst without a valid " + family.name() + " access unit";
        if (!nextBurst() || unitCount == 0) {
            throw new MediaException.Malformed(invalid);
        }
        var data = units;
        var offset = unitStarts[0];
        var length = unitEnds[0] - offset;
        return switch (family) {
            case AC3 -> {
                var stream = Ac3Configs.describe(data, offset, length);
                if (stream == null || stream.sampleRate() <= 0) {
                    throw new MediaException.Malformed(invalid);
                }
                yield new Description(stream.codec(), stream.sampleRate(), stream.layout(), null, 1536, null);
            }
            case MPEG -> {
                var header = MpegAudioHeader.read(data, offset);
                var layout = MpegAudioHeader.isMono(header) ? ChannelLayout.MONO : ChannelLayout.STEREO;
                yield new Description(MpegAudioHeader.layer(header) == 3 ? Codec.MP3 : Codec.MP2,
                        MpegAudioHeader.sampleRate(header), layout, null, MpegAudioHeader.samplesPerFrame(header), null);
            }
            case AAC -> {
                var header = state.adtsHeader;
                var config = header.channelConfiguration() == 0 ? programConfig(header, data, offset, length)
                        : header.audioSpecificConfig();
                var layout = AudioConfigs.aacLayout(header.channelConfiguration());
                yield new Description(Codec.AAC, header.sampleRate(), layout,
                        config, 1, Arrays.copyOfRange(data, offset, offset + length));
            }
            case LOAS -> {
                var config = state.loasConfig;
                var layout = AudioConfigs.aacLayout(config.channels());
                yield new Description(Codec.AAC, config.coreRate(), layout, config.audioSpecificConfig(), 1,
                        Arrays.copyOfRange(data, offset, offset + length));
            }
        };
    }

    /**
     * Builds the {@code AudioSpecificConfig} of an ADTS stream of channel configuration 0 from the program
     * configuration element that opens its first raw data block.
     *
     * @param header the ADTS header
     * @param data the bytes holding the block
     * @param offset the offset of the block
     * @param length the length of the block
     * @return the configuration, of channel configuration 0 without a program configuration when the block does not
     * open with one
     */
    private static byte[] programConfig(AdtsHeader header, byte[] data, int offset, int length)
            throws MediaException.Malformed {
        var writer = new MsbBitWriter(64);
        writer.write(header.profile() + 1, 5);
        writer.write(header.frequencyIndex(), 4);
        writer.write(0, 4);
        writer.write(0, 3);
        var reader = new MsbBitReader(data, offset, length);
        if (reader.read(3) == 5) {
            writer.write(reader.read(10), 10);
            AacRawBlocks.copyProgramConfig(reader, writer);
        }
        writer.alignWithZeros();
        return writer.toByteArray();
    }

    /**
     * Returns the codec family of a data type.
     *
     * @param type the data type
     * @return the family, or {@code null} for a data type this demuxer does not read
     */
    static Family family(int type) {
        return switch (type) {
            case TYPE_AC3, TYPE_EAC3 -> Family.AC3;
            case TYPE_MPEG1_LAYER1, TYPE_MPEG1_LAYER23, TYPE_MPEG2_EXTENSION, TYPE_MPEG2_LAYER1_LSF,
                 TYPE_MPEG2_LAYER2_LSF, TYPE_MPEG2_LAYER3_LSF -> Family.MPEG;
            case TYPE_AAC, TYPE_AAC_LONG -> Family.AAC;
            case TYPE_MPEG4_AAC -> Family.LOAS;
            default -> null;
        };
    }

    /**
     * Returns the repetition period of a burst, in frames.
     *
     * @param burstInfo the {@code Pc} word
     * @param samples the number of samples of the burst's payload, used for the AAC data types
     * @return the period
     */
    private static int period(int burstInfo, int samples) {
        return switch (burstInfo & 0x1F) {
            case TYPE_AC3 -> 1536;
            case TYPE_EAC3 -> 6144;
            case TYPE_MPEG1_LAYER1 -> 384;
            case TYPE_MPEG2_LAYER1_LSF -> 768;
            case TYPE_MPEG2_LAYER2_LSF -> 2304;
            case TYPE_MPEG1_LAYER23, TYPE_MPEG2_EXTENSION, TYPE_MPEG2_LAYER3_LSF -> 1152;
            default -> samples;
        };
    }

    /**
     * Returns the payload length of a burst.
     *
     * @param type the data type
     * @param lengthCode the {@code Pd} word
     * @return the length in bytes
     */
    private static int payloadLength(int type, int lengthCode) {
        return type == TYPE_EAC3 ? lengthCode : (lengthCode + 7) >>> 3;
    }

    /**
     * Searches the start of a data chunk for a burst of a supported data type whose payload starts with a valid
     * access unit.
     *
     * @param source the input
     * @param dataStart the offset of the first sample byte
     * @param dataEnd the offset of the end of the samples, or {@code -1} when unknown
     * @param searchBytes the number of bytes from {@code dataStart} in which the preamble may start
     * @return the first burst, or {@code null} when none starts in the searched range
     */
    static Start locate(MediaSource source, long dataStart, long dataEnd, long searchBytes) throws IOException,
            InterruptedException {
        var end = dataEnd < 0 ? Long.MAX_VALUE : dataEnd;
        var cache = new ReadAheadCache(source, WINDOW, PREAMBLE, end);
        var limit = dataStart + searchBytes > end - PREAMBLE ? end - PREAMBLE : dataStart + searchBytes;
        var block = new byte[SCAN_BLOCK + PREAMBLE + PROBE];
        var probe = new byte[PROBE];
        for (var position = dataStart; position <= limit; position += SCAN_BLOCK) {
            var read = cache.readUpTo(position, block, 0, block.length);
            var last = (int) Math.min(Math.min(read - PREAMBLE, SCAN_BLOCK - 2), limit - position);
            for (var index = 0; index <= last; index += 2) {
                boolean little;
                if ((block[index] & 0xFF) == 0x72 && (block[index + 1] & 0xFF) == 0xF8 && block[index + 2] == 0x1F
                        && block[index + 3] == 0x4E) {
                    little = true;
                } else if ((block[index] & 0xFF) == 0xF8 && block[index + 1] == 0x72 && block[index + 2] == 0x4E
                        && block[index + 3] == 0x1F) {
                    little = false;
                } else {
                    continue;
                }
                var pc = word(block, index + 4, little);
                var burstType = pc & 0x1F;
                var length = payloadLength(burstType, word(block, index + 6, little));
                var burstFamily = family(burstType);
                if (burstFamily == null || index + PREAMBLE + PROBE > read) {
                    continue;
                }
                System.arraycopy(block, index + PREAMBLE, probe, 0, PROBE);
                if (little) {
                    swap(probe, PROBE);
                }
                if (startsUnit(burstFamily, burstType, probe, length)) {
                    return new Start(position + index, little, pc);
                }
            }
            if (read < block.length) {
                return null;
            }
        }
        return null;
    }

    /**
     * Returns whether a payload starts with a valid access unit of its family.
     *
     * @param family the codec family of the burst
     * @param type the data type
     * @param probe the first {@value #PROBE} payload bytes, in bitstream byte order
     * @param length the payload length
     * @return {@code true} when the payload starts with an access unit that fits it
     */
    private static boolean startsUnit(Family family, int type, byte[] probe, int length) {
        return switch (family) {
            case AC3 -> {
                var frame = Ac3Configs.frameLength(probe, 0, probe.length);
                yield length >= 6 && frame > 0 && frame <= length && Ac3Configs.startsAccessUnit(probe, 0)
                        && (type == TYPE_EAC3) == ((probe[5] & 0xFF) >> 3 > 10);
            }
            case MPEG -> {
                var header = MpegAudioHeader.read(probe, 0);
                yield MpegAudioHeader.isValid(header) && !MpegAudioHeader.isFreeFormat(header)
                        && MpegAudioHeader.frameBytes(header, 0) + MpegAudioHeader.padding(header) <= length;
            }
            case AAC -> {
                var header = AdtsHeader.parse(probe, 0);
                yield header != null && header.frameLength() <= length;
            }
            case LOAS -> {
                var frame = Latm.frameLength(probe, 0, probe.length);
                yield frame > 0 && frame <= length;
            }
        };
    }

    /**
     * Returns a 16-bit word.
     *
     * @param data the bytes
     * @param offset the index of the word
     * @param little whether the word is little-endian
     * @return the word, from 0 to 65535
     */
    private static int word(byte[] data, int offset, boolean little) {
        var first = data[offset] & 0xFF;
        var second = data[offset + 1] & 0xFF;
        return little ? second << 8 | first : first << 8 | second;
    }

    /**
     * Swaps the bytes of every 16-bit word.
     *
     * @param data the bytes
     * @param length the number of bytes swapped, rounded down to a whole number of words
     */
    private static void swap(byte[] data, int length) {
        for (var index = 0; index + 1 < length; index += 2) {
            var first = data[index];
            data[index] = data[index + 1];
            data[index + 1] = first;
        }
    }

    /**
     * Returns whether a preamble of this stream's byte order starts at an offset, reading it into
     * {@link #preamble}.
     *
     * @param position the offset
     * @return {@code true} when {@code Pa} and {@code Pb} start there
     */
    private boolean preambleAt(long position) throws IOException, InterruptedException {
        if (position < dataStart || position > dataEnd - PREAMBLE
                || cache.readUpTo(position, preamble, 0, PREAMBLE) < PREAMBLE) {
            return false;
        }
        return word(preamble, 0, littleEndian) == 0xF872 && word(preamble, 2, littleEndian) == 0x4E1F;
    }

    /**
     * Searches for the next preamble of this stream's byte order.
     *
     * @param from the first offset searched
     * @return the offset of the preamble, read into {@link #preamble}, or {@code -1} at the end of the data
     */
    private long findPreamble(long from) throws IOException, InterruptedException {
        var position = from + ((from - dataStart) & 1);
        var first = littleEndian ? (byte) 0x72 : (byte) 0xF8;
        var second = littleEndian ? (byte) 0xF8 : (byte) 0x72;
        var third = littleEndian ? (byte) 0x1F : (byte) 0x4E;
        var fourth = littleEndian ? (byte) 0x4E : (byte) 0x1F;
        while (position <= dataEnd - PREAMBLE) {
            var read = cache.readUpTo(position, scan, 0, SCAN_BLOCK);
            if (read < 4) {
                return -1;
            }
            for (var index = 0; index + 4 <= read; index += 2) {
                if (scan[index] == first && scan[index + 1] == second && scan[index + 2] == third
                        && scan[index + 3] == fourth) {
                    return preambleAt(position + index) ? position + index : -1;
                }
            }
            position += (read - 2) & ~1;
        }
        return -1;
    }

    /**
     * Positions the reader at a burst, with no access unit pending.
     *
     * @param at the offset from which the next preamble is searched
     */
    private void restart(long at) {
        state.searchFrom = at;
        state.expected = -1;
        state.queued.clear();
        state.finished = false;
    }

    /**
     * Reads the next burst of the followed family and bitstream into the access unit buffers.
     *
     * @return {@code false} at the end of the bursts
     */
    private boolean nextBurst() throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
            InterruptedException {
        unitCount = 0;
        while (true) {
            var at = state.expected >= state.searchFrom && preambleAt(state.expected) ? state.expected
                    : findPreamble(state.searchFrom);
            if (at < 0) {
                return false;
            }
            var pc = word(preamble, 4, littleEndian);
            var burstType = pc & 0x1F;
            var length = payloadLength(burstType, word(preamble, 6, littleEndian));
            var payloadStart = at + PREAMBLE;
            var stored = length + (length & 1);
            if (stored > dataEnd - payloadStart) {
                return false;
            }
            state.searchFrom = payloadStart + stored;
            state.expected = -1;
            if (family(burstType) != family || pc >>> 13 != bitstream || length == 0
                    || family == Family.AC3 && burstType != start.type()) {
                continue;
            }
            if (payload.length < stored) {
                LimitChecks.checkAllocation(limits, stored);
                payload = new byte[stored];
            }
            if (cache.readUpTo(payloadStart, payload, 0, stored) < stored) {
                return false;
            }
            calls.release(source, state.searchFrom);
            if (littleEndian) {
                swap(payload, stored);
            }
            var corrupt = (pc & 0x80) != 0;
            state.lastBurstInfo = pc;
            var samples = split(length, timeAt(at), corrupt);
            state.expected = at + (long) period(pc, samples) * FRAME;
            if (unitCount > 0) {
                return true;
            }
        }
    }

    /**
     * Returns the position of a burst on the IEC 61937 timeline.
     *
     * @param at the offset of the burst's preamble
     * @return the timestamp, in samples
     */
    private long timeAt(long at) {
        return periodSamples == 0 ? 0 : (at - dataStart) / FRAME * periodSamples / periodFrames;
    }

    /**
     * Splits the payload of a burst into access units.
     *
     * @param length the payload length
     * @param time the position of the burst on the IEC 61937 timeline
     * @param corrupt whether the burst's error flag is set
     * @return the number of samples the payload carries
     */
    private int split(int length, long time, boolean corrupt) throws MediaException.Malformed {
        units = payload;
        return switch (family) {
            case AC3 -> splitAc3(length, time, corrupt);
            case MPEG -> splitMpeg(length, time, corrupt, (state.lastBurstInfo & 0x1F) == TYPE_MPEG2_EXTENSION);
            case AAC -> splitAac(length, time, corrupt);
            case LOAS -> splitLoas(length, time, corrupt);
        };
    }

    /**
     * Appends an access unit.
     *
     * @param from the offset of its first byte in {@link #units}
     * @param to the offset after its last byte
     * @param time its timestamp
     * @param samples its duration
     * @param corrupt whether its burst's error flag is set
     */
    private void addUnit(int from, int to, long time, int samples, boolean corrupt) {
        if (unitStarts.length == unitCount) {
            var grown = unitCount * 2;
            unitStarts = Arrays.copyOf(unitStarts, grown);
            unitEnds = Arrays.copyOf(unitEnds, grown);
            unitTimes = Arrays.copyOf(unitTimes, grown);
            unitSamples = Arrays.copyOf(unitSamples, grown);
            unitCorrupt = Arrays.copyOf(unitCorrupt, grown);
        }
        unitStarts[unitCount] = from;
        unitEnds[unitCount] = to;
        unitTimes[unitCount] = time;
        unitSamples[unitCount] = samples;
        unitCorrupt[unitCount] = corrupt;
        unitCount++;
    }

    /**
     * Splits an AC-3 or E-AC-3 payload into access units.
     *
     * @param length the payload length
     * @param time the timestamp of the first access unit
     * @param corrupt whether the burst's error flag is set
     * @return the number of samples the payload carries
     */
    private int splitAc3(int length, long time, boolean corrupt) {
        var position = 0;
        var unitStart = -1;
        var samples = 0;
        var total = 0;
        while (position + 6 <= length) {
            var frame = Ac3Configs.frameLength(payload, position, length - position);
            if (frame <= 0 || frame > length - position) {
                break;
            }
            if (Ac3Configs.startsAccessUnit(payload, position)) {
                if (unitStart >= 0) {
                    addUnit(unitStart, position, time, samples, corrupt);
                    time += samples;
                }
                unitStart = position;
                samples = 256 * blocks(payload, position);
                total += samples;
            }
            position += frame;
        }
        if (unitStart >= 0) {
            addUnit(unitStart, position, time, samples, corrupt);
        }
        return total;
    }

    /**
     * Returns the number of audio blocks of a sync frame.
     *
     * @param data the bytes
     * @param offset the offset of the sync word
     * @return 6 for AC-3, the {@code numblkscod} blocks for E-AC-3
     */
    private static int blocks(byte[] data, int offset) {
        if ((data[offset + 5] & 0xFF) >> 3 <= 10) {
            return 6;
        }
        var fscod = (data[offset + 4] & 0xFF) >> 6;
        return fscod == 3 ? 6 : Ac3Configs.BLOCKS[(data[offset + 4] >> 4) & 0x03];
    }

    /**
     * Splits an MPEG audio payload into frames; the MPEG-2 extension bitstream that follows the base frame in a
     * burst of data type 6 stays with the last frame, where a decoder of the base frames skips it.
     *
     * @param length the payload length
     * @param time the timestamp of the first frame
     * @param corrupt whether the burst's error flag is set
     * @param extension whether the burst is of data type 6
     * @return the number of samples the payload carries
     */
    private int splitMpeg(int length, long time, boolean corrupt, boolean extension) {
        var position = 0;
        var total = 0;
        while (position + MpegAudioHeader.SIZE <= length) {
            var header = MpegAudioHeader.read(payload, position);
            if (!MpegAudioHeader.isValid(header) || MpegAudioHeader.isFreeFormat(header)) {
                break;
            }
            var size = MpegAudioHeader.frameBytes(header, 0) + MpegAudioHeader.padding(header);
            if (size > length - position) {
                break;
            }
            var samples = MpegAudioHeader.samplesPerFrame(header);
            addUnit(position, position + size, time + total, samples, corrupt);
            total += samples;
            position += size;
        }
        if (extension && unitCount > 0) {
            unitEnds[unitCount - 1] = length;
        }
        return total;
    }

    /**
     * Splits an AAC payload into the raw data blocks of its ADTS frames, as the ADTS demuxer does: one packet per
     * frame, or per block when a frame of several blocks carries their positions.
     *
     * @param length the payload length
     * @param time the timestamp of the first block
     * @param corrupt whether the burst's error flag is set
     * @return the number of samples the payload carries
     */
    private int splitAac(int length, long time, boolean corrupt) throws MediaException.Malformed {
        var position = 0;
        var total = 0;
        while (position + AdtsHeader.SIZE <= length) {
            var header = AdtsHeader.parse(payload, position);
            if (header == null || header.frameLength() > length - position) {
                break;
            }
            if (state.adtsHeader == null) {
                state.adtsHeader = header;
            }
            var frameEnd = position + header.frameLength();
            var blocks = header.blocks();
            if (blocks == 1 || header.protectionAbsent()) {
                addUnit(position + header.headerSize(), frameEnd, time + total, 1024 * blocks, corrupt);
                total += 1024 * blocks;
            } else {
                var from = position + header.headerSize();
                for (var block = 0; block < blocks; block++) {
                    var to = block + 1 < blocks ? position + ((payload[position + 7 + 2 * block] & 0xFF) << 8
                            | payload[position + 8 + 2 * block] & 0xFF) : frameEnd;
                    if (to - 2 <= from || to > frameEnd) {
                        throw new MediaException.Malformed("invalid ADTS raw data block position");
                    }
                    addUnit(from, to - 2, time + total, 1024, corrupt);
                    total += 1024;
                    from = to;
                }
            }
            position = frameEnd;
        }
        return total;
    }

    /**
     * Splits an AAC payload in LOAS framing into the payloads of the subframes of its {@code AudioMuxElement}s, one
     * raw data block of 1024 samples each; the track takes the first {@code StreamMuxConfig}.
     *
     * @param length the payload length
     * @param time the timestamp of the first block
     * @param corrupt whether the burst's error flag is set
     * @return the number of samples the payload carries
     */
    private int splitLoas(int length, long time, boolean corrupt) {
        var position = 0;
        var total = 0;
        var copied = 0;
        while (position + 3 <= length) {
            var frame = Latm.frameLength(payload, position, length - position);
            if (frame <= 0 || frame > length - position) {
                break;
            }
            loasReader.reset(payload, position + 3, frame - 3);
            byte[][] payloads = null;
            if (!loasReader.readFlag()) {
                var parsed = Latm.readStreamMuxConfig(loasReader);
                if (parsed != null && parsed.codec() != Codec.AAC) {
                    parsed = null;
                }
                if (parsed != null && state.loasConfig == null) {
                    state.loasConfig = parsed;
                }
                if (parsed != null) {
                    payloads = Latm.readPayloads(loasReader, parsed, frame);
                }
            } else if (state.loasConfig != null) {
                payloads = Latm.readPayloads(loasReader, state.loasConfig, frame);
            }
            if (payloads != null) {
                for (var block : payloads) {
                    if (unpacked.length < copied + block.length) {
                        unpacked = Arrays.copyOf(unpacked, Math.max(copied + block.length, 2 * unpacked.length));
                    }
                    System.arraycopy(block, 0, unpacked, copied, block.length);
                    addUnit(copied, copied + block.length, time + total, 1024, corrupt);
                    copied += block.length;
                    total += 1024;
                }
            }
            position += frame;
        }
        units = unpacked;
        return total;
    }

    @Override
    public ContainerFormat format() {
        return ContainerFormat.WAV;
    }

    @Override
    public List<Track> tracks() {
        return tracks;
    }

    @Override
    public Map<String, String> metadata() {
        return Map.of();
    }

    @Override
    public long durationMicros() {
        return track.duration() < 0 ? -1 : track.timeBase().toMicros(track.duration());
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code true}
     */
    @Override
    public boolean isSeekable() {
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The next packet is the access unit that holds the sample presented at {@code micros}, found from the IEC
     * 61937 timeline.
     */
    @Override
    public void seek(long micros) {
        calls.move(() -> seekTo(micros));
    }

    private void seekTo(long micros) {
        // the time base counts samples of the coded rate, which an HE-AAC refinement does not change
        var rate = track.timeBase().denominator();
        var target = micros <= 0 ? 0 : micros / 1_000_000 * rate + micros % 1_000_000 * rate / 1_000_000;
        var back = family == Family.AAC || family == Family.LOAS ? MAX_AAC_SAMPLES : periodSamples;
        var frame = Math.max(0, target - back) * periodFrames / periodSamples;
        var from = frame > (dataEnd - dataStart) / FRAME ? dataEnd : dataStart + frame * FRAME;
        restart(Math.max(dataStart, from));
        state.skipBefore = target;
    }

    @Override
    public Packet read() throws IOException, MediaException, InterruptedException {
        return calls.call(this::nextPacket);
    }

    private Packet nextPacket() throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
            InterruptedException {
        while (true) {
            var packet = nextUnit();
            if (packet == null || packet.pts() + packet.duration() > state.skipBefore) {
                return packet;
            }
        }
    }

    /**
     * Returns the next access unit.
     *
     * @return the packet, or {@code null} at the end of the bursts
     */
    private Packet nextUnit() throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
            InterruptedException {
        while (!state.finished) {
            var packet = state.queued.poll();
            if (packet != null) {
                return packet;
            }
            if (nextBurst()) {
                queueUnits();
            } else {
                state.finished = true;
            }
        }
        return null;
    }

    /**
     * Queues the packets of the units the last burst was split into.
     */
    private void queueUnits() {
        for (var index = 0; index < unitCount; index++) {
            var data = Arrays.copyOfRange(units, unitStarts[index], unitEnds[index]);
            var flags = unitCorrupt[index] ? KEY_CORRUPT : KEY;
            state.queued.add(new Packet(track.id(), data, unitTimes[index], unitTimes[index], unitSamples[index], flags,
                    PacketSideData.NONE));
        }
    }
}
