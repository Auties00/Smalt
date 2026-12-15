package com.github.auties00.smalt.audio.aac.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.bits.MsbBitWriter;
import com.github.auties00.smalt.internal.header.AacRates;

/**
 * Holds the parts of an MPEG-4 {@code AudioSpecificConfig} an AAC decoder uses.
 *
 * <p>For HE-AAC (explicit object types 5 and 29, or the backward-compatible sync extension) the
 * fields describe the Low Complexity core: {@link #sampleRate()} is the core rate and
 * {@link #sbr()}, {@link #ps()} and {@link #extensionSampleRate()} record the signaled
 * extensions. A configuration that signals neither leaves their presence to the bitstream
 * (implicit signaling); {@link #sbrSignaled()} and {@link #psSignaled()} tell an explicit
 * absence from that.
 *
 * @param objectType the core audio object type, {@link #AOT_LC}
 * @param sampleRate the core sampling frequency in hertz
 * @param tableIndex the index of the sampling tables serving {@code sampleRate}
 * @param channelConfiguration the channel configuration, 0 when a program configuration (or,
 * when {@code programConfig} is {@code null}, the bitstream)
 * defines the layout
 * @param programConfig the program configuration, or {@code null}
 * @param frameLength the number of samples per frame: 1024 or 960
 * @param sbr whether spectral band replication is signaled
 * @param ps whether parametric stereo is signaled
 * @param extensionSampleRate the output rate of the signaled extension, or 0
 * @param sbrSignaled whether the configuration signals the presence or absence of
 * spectral band replication
 * @param psSignaled whether the configuration signals the presence or absence of
 * parametric stereo
 */
public record AudioSpecificConfig(int objectType, int sampleRate, int tableIndex, int channelConfiguration,
                                  ProgramConfig programConfig, int frameLength, boolean sbr, boolean ps,
                                  int extensionSampleRate, boolean sbrSignaled, boolean psSignaled) {
    /**
     * The audio object type of AAC Low Complexity.
     */
    public static final int AOT_LC = 2;

    /**
     * The audio object type of unified speech and audio coding (USAC, ISO/IEC 23003-3), the core of xHE-AAC.
     */
    public static final int AOT_USAC = 42;

    /**
     * The audio object type of spectral band replication.
     */
    public static final int AOT_SBR = 5;

    /**
     * The audio object type of parametric stereo.
     */
    public static final int AOT_PS = 29;

    /**
     * The sync extension type that announces a backward-compatible SBR extension.
     */
    private static final int SYNC_EXTENSION_SBR = 0x2B7;

    /**
     * The sync extension type that announces a backward-compatible PS extension.
     */
    private static final int SYNC_EXTENSION_PS = 0x548;

    /**
     * Parses an {@code AudioSpecificConfig}.
     *
     * @param data the configuration bytes
     * @return the configuration
     * @throws MediaException.Malformed if the configuration is truncated or invalid
     * @throws MediaException.Unsupported.Feature if it describes an object type other than AAC Low Complexity (possibly
     * with SBR or PS)
     */
    public static AudioSpecificConfig parse(byte[] data) throws MediaException.Malformed,
            MediaException.Unsupported.Feature {
        if (data.length == 0) {
            throw new MediaException.Malformed("empty AudioSpecificConfig");
        }
        var reader = new AacBitReader(data);
        var objectType = readObjectType(reader);
        var sampleRate = readSampleRate(reader);
        var channelConfiguration = reader.read(4);
        var sbr = false;
        var ps = false;
        var sbrSignaled = false;
        var psSignaled = false;
        var extensionSampleRate = 0;
        if (objectType == AOT_SBR || objectType == AOT_PS) {
            sbr = true;
            sbrSignaled = true;
            ps = objectType == AOT_PS;
            psSignaled = ps;
            extensionSampleRate = readSampleRate(reader);
            objectType = readObjectType(reader);
        }
        checkObjectType(objectType);
        validateChannelConfiguration(channelConfiguration);
        var frameLength = reader.readFlag() ? 960 : 1024;
        if (reader.readFlag()) {
            reader.read(14);
        }
        var extensionFlag = reader.readFlag();
        ProgramConfig programConfig = null;
        if (channelConfiguration == 0 && reader.bitsLeft() > 0) {
            programConfig = ProgramConfig.parse(reader);
        }
        if (extensionFlag) {
            reader.read(1);
        }
        reader.checkNotOverrun();
        if (!sbr && reader.bitsLeft() >= 16 && reader.read(11) == SYNC_EXTENSION_SBR) {
            var extensionType = readObjectType(reader);
            if (extensionType == AOT_SBR) {
                sbrSignaled = true;
                if (reader.readFlag()) {
                    sbr = true;
                    extensionSampleRate = readSampleRate(reader);
                    if (reader.bitsLeft() >= 12 && reader.read(11) == SYNC_EXTENSION_PS) {
                        psSignaled = true;
                        ps = reader.readFlag();
                    }
                }
            }
            if (reader.overrun()) {
                sbr = false;
                ps = false;
                sbrSignaled = false;
                psSignaled = false;
                extensionSampleRate = 0;
            }
        }
        return new AudioSpecificConfig(objectType, sampleRate, SamplingTables.tableIndexFor(sampleRate),
                channelConfiguration, programConfig, frameLength, sbr, ps, extensionSampleRate, sbrSignaled,
                psSignaled);
    }

    /**
     * Returns the audio object type an {@code AudioSpecificConfig} declares, before any SBR or PS signaling
     * is resolved.
     *
     * @param data the configuration bytes
     * @return the object type, or 0 for an empty configuration
     */
    public static int objectTypeOf(byte[] data) {
        if (data.length == 0) {
            return 0;
        }
        return readObjectType(new AacBitReader(data));
    }

    /**
     * Returns the two-byte configuration of a plain AAC Low Complexity stream.
     *
     * @param sampleRate a standard sampling frequency in hertz
     * @param channelConfiguration the channel configuration, from 1 to 7
     * @return the configuration bytes
     * @throws IllegalArgumentException if the rate has no sampling frequency index
     */
    public static byte[] lowComplexity(int sampleRate, int channelConfiguration) {
        return lowComplexity(sampleRate, channelConfiguration, 1024, null);
    }

    /**
     * Returns the configuration of a plain AAC Low Complexity stream of any channel configuration and
     * frame length.
     *
     * @param sampleRate a standard sampling frequency in hertz
     * @param channelConfiguration the channel configuration, from 1 to 7 or 11 to 14, or 0 with a program
     * config element
     * @param frameLength the samples per frame, 1024 or 960
     * @param programConfig the program config element of channel configuration 0, or {@code null}
     * @return the configuration bytes
     * @throws IllegalArgumentException if the rate has no sampling frequency index, or the program config element is
     * missing for configuration 0 or given for another one
     */
    public static byte[] lowComplexity(int sampleRate, int channelConfiguration, int frameLength,
                                       ProgramConfig programConfig) {
        var index = AacRates.index(sampleRate);
        if (index < 0) {
            throw new IllegalArgumentException("no sampling frequency index for " + sampleRate + " Hz");
        }
        if ((channelConfiguration == 0) != (programConfig != null)) {
            throw new IllegalArgumentException("a program config element goes with channel configuration 0 only");
        }
        var writer = new MsbBitWriter(64);
        writer.write(AOT_LC, 5);
        writer.write(index, 4);
        writer.write(channelConfiguration, 4);
        writer.write(frameLength == 960 ? 1 : 0, 1);
        writer.write(0, 1);
        writer.write(0, 1);
        if (programConfig != null) {
            programConfig.write(writer);
        }
        writer.alignWithZeros();
        return writer.toByteArray();
    }

    /**
     * Returns the configuration of a USAC stream (object type 42) whose frames code 1024 samples per channel with
     * the frequency domain coder only: the {@code UsacConfig} of ISO/IEC 23003-3 subclause 5.2 with
     * {@code coreSbrFrameLengthIndex} 1 (no SBR), one element per channel element of the layout without the
     * time-warped MDCT, and a fill extension element ({@code ID_EXT_ELE_FILL}) after them, which constant bitrate
     * frames use to pad; and, when given, a {@code loudnessInfoSet()} in an {@code ID_CONFIG_EXT_LOUDNESS_INFO}
     * configuration extension.
     *
     * @param sampleRate a standard sampling frequency in hertz
     * @param channelConfiguration the channel configuration, from 1 to 7, which is also the USAC
     * {@code channelConfigurationIndex}
     * @param elementTypes the {@link ElementId} of each channel element: {@link ElementId#SCE}, {@link ElementId#CPE}
     * or {@link ElementId#LFE}
     * @param noiseFilling whether the single channel and channel pair elements enable noise filling
     * @param loudnessInfoSet the {@code loudnessInfoSet()} bytes, or {@code null} for none
     * @return the configuration bytes
     * @throws IllegalArgumentException if the rate has no sampling frequency index
     */
    public static byte[] usac(int sampleRate, int channelConfiguration, int[] elementTypes, boolean noiseFilling,
                              byte[] loudnessInfoSet) {
        var index = AacRates.index(sampleRate);
        if (index < 0) {
            throw new IllegalArgumentException("no sampling frequency index for " + sampleRate + " Hz");
        }
        var writer = new MsbBitWriter(64);
        writer.write(31, 5);
        writer.write(AOT_USAC - 32, 6);
        writer.write(index, 4);
        writer.write(channelConfiguration, 4);
        writer.write(index, 5);
        writer.write(1, 3);
        writer.write(channelConfiguration, 5);
        writeEscaped(writer, elementTypes.length, 4, 8, 16);
        for (var type : elementTypes) {
            switch (type) {
                case ElementId.SCE, ElementId.CPE -> {
                    writer.write(type == ElementId.SCE ? 0 : 1, 2);
                    writer.write(0, 1);
                    writer.write(noiseFilling ? 1 : 0, 1);
                }
                case ElementId.LFE -> writer.write(2, 2);
                default -> throw new IllegalArgumentException("USAC codes no element of type " + type);
            }
        }
        writer.write(3, 2);
        writer.write(0, 4);
        writer.write(0, 4);
        writer.write(0, 1);
        writer.write(0, 1);
        if (loudnessInfoSet == null) {
            writer.write(0, 1);
        } else {
            writer.write(1, 1);
            writer.write(0, 2);
            writeEscaped(writer, 2, 4, 8, 16);
            writeEscaped(writer, loudnessInfoSet.length, 4, 8, 16);
            for (var value : loudnessInfoSet) {
                writer.write(value & 0xFF, 8);
            }
        }
        writer.alignWithZeros();
        return writer.toByteArray();
    }

    /**
     * Writes an {@code escapedValue(nBits1, nBits2, nBits3)} of ISO/IEC 23003-3.
     *
     * @param writer the bit sink
     * @param value the value, below {@code 2^bits1 - 1 + 2^bits2 - 1 + 2^bits3}
     * @param bits1 the width of the first field
     * @param bits2 the width of the first escape
     * @param bits3 the width of the second escape
     */
    private static void writeEscaped(MsbBitWriter writer, int value, int bits1, int bits2, int bits3) {
        var first = (1 << bits1) - 1;
        if (value < first) {
            writer.write(value, bits1);
            return;
        }
        writer.write(first, bits1);
        var second = (1 << bits2) - 1;
        if (value - first < second) {
            writer.write(value - first, bits2);
            return;
        }
        writer.write(second, bits2);
        writer.write(value - first - second, bits3);
    }

    /**
     * Returns the configuration of an HE-AAC stream: an AAC Low Complexity core with spectral band replication
     * and, for HE-AAC v2, parametric stereo.
     *
     * <p>The signaling is one of three forms: implicit (the core's configuration alone, the extensions found in
     * the bitstream), explicit backward compatible (the core's configuration followed by the {@code 0x2B7} and,
     * with parametric stereo, {@code 0x548} sync extensions) or explicit hierarchical (object type 5, or 29 with
     * parametric stereo, the output rate and then the core's configuration).
     *
     * @param coreRate the core sampling frequency in hertz
     * @param outputRate the output sampling frequency, twice {@code coreRate}
     * @param channelConfiguration the channel configuration of the core, or 0 with a program config element
     * @param frameLength the core samples per frame, 1024 or 960
     * @param programConfig the program config element of channel configuration 0, or {@code null}
     * @param ps whether the stream carries parametric stereo
     * @param signaling 0 for implicit, 1 for explicit backward compatible, 2 for explicit hierarchical signaling
     * @return the configuration bytes
     * @throws IllegalArgumentException if a rate has no sampling frequency index, or the program config element is
     * missing for configuration 0 or given for another one
     */
    public static byte[] highEfficiency(int coreRate, int outputRate, int channelConfiguration, int frameLength,
                                        ProgramConfig programConfig, boolean ps, int signaling) {
        var coreIndex = AacRates.index(coreRate);
        var outputIndex = AacRates.index(outputRate);
        if (coreIndex < 0 || outputIndex < 0) {
            throw new IllegalArgumentException("no sampling frequency index for " + coreRate + " or " + outputRate
                    + " Hz");
        }
        if ((channelConfiguration == 0) != (programConfig != null)) {
            throw new IllegalArgumentException("a program config element goes with channel configuration 0 only");
        }
        var writer = new MsbBitWriter(64);
        if (signaling == 2) {
            writer.write(ps ? AOT_PS : AOT_SBR, 5);
            writer.write(coreIndex, 4);
            writer.write(channelConfiguration, 4);
            writer.write(outputIndex, 4);
        }
        if (signaling != 2) {
            writer.write(AOT_LC, 5);
            writer.write(coreIndex, 4);
            writer.write(channelConfiguration, 4);
        } else {
            writer.write(AOT_LC, 5);
        }
        writer.write(frameLength == 960 ? 1 : 0, 1);
        writer.write(0, 1);
        writer.write(0, 1);
        if (programConfig != null) {
            programConfig.write(writer);
        }
        if (signaling == 1) {
            writer.write(SYNC_EXTENSION_SBR, 11);
            writer.write(AOT_SBR, 5);
            writer.write(1, 1);
            writer.write(outputIndex, 4);
            if (ps) {
                writer.write(SYNC_EXTENSION_PS, 11);
                writer.write(1, 1);
            }
        }
        writer.alignWithZeros();
        return writer.toByteArray();
    }

    /**
     * Reads an audio object type, including the escape to six extra bits.
     *
     * @param reader the bit source
     * @return the audio object type
     */
    private static int readObjectType(AacBitReader reader) {
        var type = reader.read(5);
        return type == 31 ? 32 + reader.read(6) : type;
    }

    /**
     * Reads a sampling frequency index and, when escaped, the explicit frequency.
     *
     * @param reader the bit source
     * @return the sampling frequency in hertz
     * @throws MediaException.Malformed if the index is reserved or the frequency is zero
     */
    private static int readSampleRate(AacBitReader reader) throws MediaException.Malformed {
        var index = reader.read(4);
        if (index == 15) {
            var rate = reader.read(24);
            if (rate == 0) {
                throw new MediaException.Malformed("AudioSpecificConfig declares a zero sampling frequency");
            }
            return rate;
        }
        if (index > 12) {
            throw new MediaException.Malformed("reserved sampling frequency index " + index);
        }
        return AacRates.rate(index);
    }

    /**
     * Rejects every core object type other than AAC Low Complexity.
     *
     * @param objectType the core audio object type
     * @throws MediaException.Malformed if the object type is zero or nests another extension
     * @throws MediaException.Unsupported.Feature if the object type is another one
     */
    private static void checkObjectType(int objectType)
            throws MediaException.Malformed, MediaException.Unsupported.Feature {
        switch (objectType) {
            case AOT_LC -> {
            }
            case 0 -> throw new MediaException.Malformed("AudioSpecificConfig declares a null object type");
            case AOT_SBR, AOT_PS -> throw new MediaException.Malformed("nested SBR or PS object type");
            case 42 -> throw new MediaException.Unsupported.Feature("usac",
                    "USAC (object type 42) decodes only from the AudioSpecificConfig of a USAC track");
            default -> throw new MediaException.Unsupported.Feature("mpeg-4 audio object type " + objectType,
                    "MPEG-4 audio object type " + objectType + " is not supported");
        }
    }

    /**
     * Rejects reserved channel configurations.
     *
     * @param channelConfiguration the channel configuration
     * @throws MediaException.Malformed if the configuration is reserved
     */
    private static void validateChannelConfiguration(int channelConfiguration) throws MediaException.Malformed {
        switch (channelConfiguration) {
            case 0, 1, 2, 3, 4, 5, 6, 7, 11, 12, 13, 14 -> {
            }
            default -> throw new MediaException.Malformed("reserved channel configuration " + channelConfiguration);
        }
    }
}
