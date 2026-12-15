package com.github.auties00.smalt.internal.codec;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.bits.MsbBitReader;

import java.util.ArrayList;
import java.util.List;

/**
 * Describes a DTS or DTS-HD access unit from its headers (ETSI TS 102 114): the header of its core frame (clause
 * 5.4.1) and the header and asset descriptors of its extension substream frames (clauses 7.4 and 7.5), as the stream
 * descriptions of the containers need them: the {@code StreamConstruction} of the {@code ddts} box of ISO base media
 * files (Annex E, Table E-2) and the {@code asset_construction} of the DVB DTS-HD descriptor (ETSI EN 300 468 Table
 * G.10), which list the same 21 combinations of coding components.
 *
 * <p>Instances are immutable.
 *
 * @param core the core frame that opens the unit, or {@code null}
 * @param substreams the extension substream frames that carry static fields, in order
 */
public record DtsAccessUnit(Core core, List<Substream> substreams) {
    /**
     * The core of the core substream ({@code nuCoreExtensionMask}, ETSI TS 102 114 Table 7-15).
     */
    public static final int CORE = 0x001;

    /**
     * The XXCH extension of the core substream.
     */
    public static final int CORE_XXCH = 0x002;

    /**
     * The X96 extension of the core substream.
     */
    public static final int CORE_X96 = 0x004;

    /**
     * The XCh extension of the core substream.
     */
    public static final int CORE_XCH = 0x008;

    /**
     * The core of an extension substream.
     */
    public static final int EXSS_CORE = 0x010;

    /**
     * The XBR extension.
     */
    public static final int XBR = 0x020;

    /**
     * The XXCH extension of an extension substream.
     */
    public static final int EXSS_XXCH = 0x040;

    /**
     * The X96 extension of an extension substream.
     */
    public static final int EXSS_X96 = 0x080;

    /**
     * The LBR coding.
     */
    public static final int LBR = 0x100;

    /**
     * The XLL coding.
     */
    public static final int XLL = 0x200;

    /**
     * The coding components of each stream construction code from 1 (ETSI TS 102 114 Table E-2, ETSI EN 300 468
     * Table G.10).
     */
    private static final int[] CONSTRUCTIONS = {
            CORE, CORE | CORE_XCH, CORE | CORE_XXCH, CORE | CORE_X96, CORE | EXSS_XXCH, CORE | XBR,
            CORE | CORE_XCH | XBR, CORE | CORE_XXCH | XBR, CORE | EXSS_XXCH | XBR, CORE | EXSS_X96,
            CORE | CORE_XCH | EXSS_X96, CORE | CORE_XXCH | EXSS_X96, CORE | EXSS_XXCH | EXSS_X96, CORE | XLL,
            CORE | CORE_XCH | XLL, CORE | CORE_X96 | XLL, XLL, LBR, EXSS_CORE, EXSS_CORE | EXSS_XXCH, EXSS_CORE | XLL
    };

    /**
     * The asset sample rates by {@code nuMaxSampleRate} (ETSI TS 102 114 Table 7-9).
     */
    private static final int[] ASSET_RATES = {8000, 16000, 32000, 64000, 128000, 22050, 44100, 88200, 176400, 352800,
            12000, 24000, 48000, 96000, 192000, 384000};

    /**
     * The extension substream reference clock rates by {@code nuRefClockCode}.
     */
    private static final int[] CLOCK_RATES = {32000, 44100, 48000, 0};

    /**
     * The speaker mask bits that stand for a pair of speakers (ETSI TS 102 114 Table 7-10).
     */
    private static final int PAIRS = 0xAE66;

    /**
     * Creates a description.
     *
     * @param core the core frame that opens the unit, or {@code null}
     * @param substreams the extension substream frames that carry static fields, in order
     */
    public DtsAccessUnit {
        substreams = List.copyOf(substreams);
    }

    /**
     * Describes an access unit: a core frame, extension substream frames, or a core frame followed by extension
     * substream frames.
     *
     * @param unit the access unit, or its leading bytes holding the headers
     * @return the description
     * @throws MediaException.Malformed if the unit does not start with a DTS core or extension substream sync word,
     * or a header it holds is truncated
     */
    public static DtsAccessUnit of(byte[] unit) throws MediaException.Malformed {
        var position = 0;
        Core core = null;
        if (unit.length >= DtsConfigs.HEADER_SIZE + 2 && DtsConfigs.isSync(unit, 0)) {
            core = Core.read(unit);
            position = Math.min(core.frameSize, unit.length);
        }
        var substreams = new ArrayList<Substream>();
        while (position + DtsConfigs.EXTENSION_HEADER_SIZE <= unit.length && DtsConfigs.isSubstreamSync(unit, position)) {
            var size = DtsConfigs.extensionSize(unit, position);
            var substream = Substream.read(unit, position, Math.min(size, unit.length - position));
            if (substream == null) {
                break;
            }
            substreams.add(substream);
            position += size;
        }
        if (core == null && substreams.isEmpty()) {
            throw new MediaException.Malformed("the DTS access unit starts with no DTS sync word");
        }
        return new DtsAccessUnit(core, substreams);
    }

    /**
     * {@return the first asset of the first extension substream, or {@code null} when the unit has none}
     */
    public Asset firstAsset() {
        return substreams.isEmpty() ? null : substreams.getFirst().assets().getFirst();
    }

    /**
     * {@return the coding components of the core frame and of the first asset of the first extension substream, which
     * the stream descriptions declare ({@code nuCoreExtensionMask} bits)}
     */
    public int components() {
        var asset = firstAsset();
        return (core != null ? core.components() : 0) | (asset != null ? asset.components() : 0);
    }

    /**
     * {@return the stream construction code of the unit's components (ETSI TS 102 114 Table E-2), or {@code 0} when
     * the table lists none of them}
     */
    public int construction() {
        return construction(components());
    }

    /**
     * {@return the coding name of the ISO base media sample entry of the stream (ETSI TS 102 114 Table E-2):
     * {@code dtsc}, {@code dtsh}, {@code dtsl} or {@code dtse}}
     */
    public String codingName() {
        return codingName(construction());
    }

    /**
     * Returns the coding name of a stream construction (ETSI TS 102 114 Table E-2): {@code dtsc} for the core alone
     * or with the XCh or X96 extension of the core substream, {@code dtsl} for lossless coding without a core,
     * {@code dtse} for LBR coding, and {@code dtsh} for the other constructions and for an undefined one.
     *
     * @param construction the stream construction code
     * @return the coding name
     */
    public static String codingName(int construction) {
        return switch (construction) {
            case 1, 2, 4 -> "dtsc";
            case 17 -> "dtsl";
            case 18 -> "dtse";
            default -> "dtsh";
        };
    }

    /**
     * Returns the stream construction code of a set of coding components.
     *
     * @param components the components ({@code nuCoreExtensionMask} bits)
     * @return the code of ETSI TS 102 114 Table E-2 holding exactly those components, from 1 to 21, or {@code 0}
     * when none does
     */
    public static int construction(int components) {
        for (var code = 0; code < CONSTRUCTIONS.length; code++) {
            if (CONSTRUCTIONS[code] == components) {
                return code + 1;
            }
        }
        return 0;
    }

    /**
     * Returns the sample rate of an {@code nuMaxSampleRate} code.
     *
     * @param code the code, from 0 to 15
     * @return the rate in hertz
     */
    public static int assetRate(int code) {
        return ASSET_RATES[code];
    }

    /**
     * Returns the {@code nuMaxSampleRate} code of a sample rate.
     *
     * @param rate the rate in hertz
     * @return the code, or {@code 12} (48 kHz) for a rate the table lacks
     */
    public static int assetRateCode(int rate) {
        for (var code = 0; code < ASSET_RATES.length; code++) {
            if (ASSET_RATES[code] == rate) {
                return code;
            }
        }
        return 12;
    }

    /**
     * Returns the number of speakers of a speaker mask (ETSI TS 102 114 Table 7-10), a pair bit counting two.
     *
     * @param mask the DTS-HD speaker mask
     * @return the speaker count
     */
    public static int speakers(int mask) {
        return Integer.bitCount(mask) + Integer.bitCount(mask & PAIRS);
    }

    /**
     * The header fields of a core frame (ETSI TS 102 114 clause 5.4.1).
     *
     * @param frameSize the frame size in bytes ({@code FSIZE + 1})
     * @param blocks the number of 32-sample blocks ({@code NBLKS + 1})
     * @param amode the channel arrangement ({@code AMODE})
     * @param sfreq the sampling frequency code ({@code SFREQ})
     * @param sampleRate the sampling rate in hertz
     * @param rate the transmission bit rate code ({@code RATE})
     * @param extension the extension type when one is signaled ({@code EXT_AUDIO_ID}), or {@code -1}
     * @param lfe the low frequency effects flag ({@code LFF})
     * @param resolution the source PCM resolution code ({@code PCMR})
     */
    public record Core(int frameSize, int blocks, int amode, int sfreq, int sampleRate, int rate, int extension,
                       int lfe, int resolution) {
        /**
         * The channel count of each {@code AMODE} up to 15.
         */
        private static final int[] CHANNELS = {1, 2, 2, 2, 2, 3, 3, 4, 4, 5, 6, 6, 6, 7, 8, 8};

        /**
         * The loudspeaker mask (ETSI TS 102 114 Table 7-10) of each {@code AMODE} up to 9: centre {@code 0x1},
         * the front pair {@code 0x2}, the surround pair {@code 0x4} and the centre surround {@code 0x10}.
         */
        private static final int[] MASKS = {0x1, 0x2, 0x2, 0x2, 0x2, 0x3, 0x12, 0x13, 0x6, 0x7};

        /**
         * Reads the header of the core frame at the start of an access unit.
         *
         * @param unit the access unit
         * @return the header fields
         * @throws MediaException.Malformed if the header is truncated
         */
        static Core read(byte[] unit) throws MediaException.Malformed {
            var reader = new MsbBitReader(unit, 0, unit.length);
            reader.skip(32 + 1 + 5);
            var crc = reader.readFlag();
            var blocks = reader.read(7) + 1;
            var frameSize = reader.read(14) + 1;
            var amode = reader.read(6);
            var sfreq = reader.read(4);
            var rate = reader.read(5);
            reader.skip(5);
            var extensionType = reader.read(3);
            var extension = reader.readFlag();
            reader.skip(1);
            var lfe = reader.read(2);
            reader.skip(1);
            if (crc) {
                reader.skip(16);
            }
            reader.skip(1 + 4 + 2);
            var resolution = reader.read(3);
            if (reader.overrun()) {
                throw new MediaException.Malformed("truncated DTS core header");
            }
            return new Core(frameSize, blocks, amode, sfreq, DtsConfigs.sampleRate(unit, 0), rate,
                    extension ? extensionType : -1, lfe, resolution);
        }

        /**
         * {@return the core substream components ({@code nuCoreExtensionMask} bits) the header signals}
         */
        public int components() {
            return CORE | switch (extension) {
                case 0 -> CORE_XCH;
                case 2 -> CORE_X96;
                case 6 -> CORE_XXCH;
                default -> 0;
            };
        }

        /**
         * {@return the channel count, low frequency effects channel included}
         */
        public int channels() {
            return (amode < CHANNELS.length ? CHANNELS[amode] : 2) + (lfe != 0 ? 1 : 0);
        }

        /**
         * {@return the loudspeaker mask of the arrangement, its low frequency effects channel and the centre surround
         * the XCh extension adds, or {@code 0} for an arrangement above 9}
         */
        public int speakerMask() {
            if (amode >= MASKS.length) {
                return 0;
            }
            return MASKS[amode] | (lfe != 0 ? 0x8 : 0) | (extension == 0 ? 0x10 : 0);
        }

        /**
         * {@return whether the source resolution is above 16 bits}
         */
        public boolean wideSamples() {
            return resolution >= 2;
        }

        /**
         * {@return the number of samples per channel of the frame}
         */
        public int samples() {
            return blocks * 32;
        }

        /**
         * {@return the bit rate in kbit/s from the frame size and duration}
         */
        public int bitRate() {
            return sampleRate == 0 ? 0 : (int) Math.round(frameSize * 8.0 * sampleRate / (blocks * 32) / 1000);
        }

        /**
         * {@return the {@code extended_surround_flag}: discrete when the XCh extension is present, none otherwise}
         */
        public int extendedSurround() {
            return extension == 0 ? 2 : 0;
        }
    }

    /**
     * An asset of an extension substream.
     *
     * @param size the asset size in the frame, in bytes
     * @param channels the total channel count ({@code nuTotalNumChs + 1})
     * @param rateCode the maximum sample rate code ({@code nuMaxSampleRate})
     * @param bitResolution the bit resolution ({@code nuBitResolution + 1})
     * @param speakerMask the speaker activity mask, or {@code 0}
     * @param embeddedStereo whether the asset carries an embedded stereo downmix ({@code bEmbeddedStereoFlag})
     * @param representationType the representation type ({@code nuRepresentationType}) of an asset whose channels
     * are not mapped to speakers one to one, or {@code 0}
     * @param components the coding components ({@code nuCoreExtensionMask} bits)
     */
    public record Asset(int size, int channels, int rateCode, int bitResolution, int speakerMask,
                        boolean embeddedStereo, int representationType, int components) {
        /**
         * {@return the maximum sample rate in hertz}
         */
        public int sampleRate() {
            return ASSET_RATES[rateCode];
        }
    }

    /**
     * An extension substream frame with static fields.
     *
     * @param index the substream index ({@code nuExtSSIndex})
     * @param clockRate the reference clock rate in hertz
     * @param duration the frame duration in reference clock periods
     * @param assets the assets of the frame, in descriptor order
     */
    public record Substream(int index, int clockRate, int duration, List<Asset> assets) {
        /**
         * Creates a substream description.
         *
         * @param index the substream index ({@code nuExtSSIndex})
         * @param clockRate the reference clock rate in hertz
         * @param duration the frame duration in reference clock periods
         * @param assets the assets of the frame, in descriptor order
         */
        public Substream {
            assets = List.copyOf(assets);
        }

        /**
         * Reads an extension substream frame (ETSI TS 102 114 Tables 7-2 to 7-7).
         *
         * @return the frame, or {@code null} when it carries no static fields
         */
        static Substream read(byte[] data, int offset, int length) {
            var reader = new MsbBitReader(data, offset, length);
            reader.skip(32 + 8);
            var index = reader.read(2);
            var wide = reader.readFlag();
            var sizeBits = wide ? 20 : 16;
            reader.skip(wide ? 12 : 8);
            reader.skip(sizeBits);
            if (!reader.readFlag()) {
                return null;
            }
            var clockRate = CLOCK_RATES[reader.read(2)];
            var duration = 512 * (reader.read(3) + 1);
            if (reader.readFlag()) {
                reader.skip(36);
            }
            var presentations = reader.read(3) + 1;
            var assetCount = reader.read(3) + 1;
            var active = new int[presentations];
            for (var p = 0; p < presentations; p++) {
                active[p] = reader.read(index + 1);
            }
            for (var p = 0; p < presentations; p++) {
                for (var s = 0; s <= index; s++) {
                    if ((active[p] >> s & 1) != 0) {
                        reader.skip(8);
                    }
                }
            }
            var mixMetadata = reader.readFlag();
            var mixOutChannels = new int[4];
            var mixOutConfigs = 0;
            if (mixMetadata) {
                reader.skip(2);
                var maskBits = (reader.read(2) + 1) << 2;
                mixOutConfigs = reader.read(2) + 1;
                for (var c = 0; c < mixOutConfigs; c++) {
                    mixOutChannels[c] = speakers(reader.read(maskBits));
                }
            }
            var sizes = new int[assetCount];
            for (var a = 0; a < assetCount; a++) {
                sizes[a] = reader.read(sizeBits) + 1;
            }
            var assets = new ArrayList<Asset>();
            for (var a = 0; a < assetCount; a++) {
                var asset = readAsset(reader, sizes[a], mixMetadata, mixOutChannels, mixOutConfigs);
                if (asset == null) {
                    break;
                }
                assets.add(asset);
            }
            if (reader.overrun() || clockRate == 0 || assets.isEmpty()) {
                return null;
            }
            return new Substream(index, clockRate, duration, assets);
        }

        /**
         * Reads an asset descriptor up to its coding components and moves past it.
         *
         * @return the asset, or {@code null} when the descriptor is malformed
         */
        private static Asset readAsset(MsbBitReader reader, int size, boolean mixMetadataEnabled, int[] mixOutChannels,
                                       int mixOutConfigs) {
            var start = reader.bitPosition();
            var descriptorSize = reader.read(9) + 1;
            reader.skip(3);
            if (reader.readFlag()) {
                reader.skip(4);
            }
            if (reader.readFlag()) {
                reader.skip(24);
            }
            if (reader.readFlag()) {
                reader.skip((reader.read(10) + 1) * 8L);
            }
            var bitResolution = reader.read(5) + 1;
            var rateCode = reader.read(4);
            var channels = reader.read(8) + 1;
            var speakerMask = 0;
            var embeddedStereo = false;
            var embeddedSix = false;
            var representationType = 0;
            if (reader.readFlag()) {
                embeddedStereo = channels > 2 && reader.readFlag();
                embeddedSix = channels > 6 && reader.readFlag();
                var maskBits = 0;
                if (reader.readFlag()) {
                    maskBits = (reader.read(2) + 1) << 2;
                    speakerMask = reader.read(maskBits);
                }
                var remapSets = reader.read(3);
                var remapSpeakers = new int[remapSets];
                for (var s = 0; s < remapSets; s++) {
                    remapSpeakers[s] = speakers(reader.read(maskBits));
                }
                for (var s = 0; s < remapSets; s++) {
                    var decoded = reader.read(5) + 1;
                    for (var ch = 0; ch < remapSpeakers[s]; ch++) {
                        reader.skip(5L * Integer.bitCount(reader.read(decoded)));
                    }
                }
            } else {
                representationType = reader.read(3);
            }
            var drc = reader.readFlag();
            if (drc) {
                reader.skip(8);
            }
            if (reader.readFlag()) {
                reader.skip(5);
            }
            if (drc && embeddedStereo) {
                reader.skip(8);
            }
            if (mixMetadataEnabled && reader.readFlag()) {
                reader.skip(1 + 6);
                var control = reader.read(2);
                reader.skip(control < 3 ? 3 : 8);
                var perChannel = reader.readFlag();
                for (var c = 0; c < mixOutConfigs; c++) {
                    reader.skip(6L * (perChannel ? mixOutChannels[c] : 1));
                }
                var decodedChannels = new int[3];
                var embedded = 0;
                decodedChannels[embedded++] = channels;
                if (embeddedSix) {
                    decodedChannels[embedded++] = 6;
                }
                if (embeddedStereo) {
                    decodedChannels[embedded++] = 2;
                }
                for (var c = 0; c < mixOutConfigs; c++) {
                    for (var e = 0; e < embedded; e++) {
                        for (var ch = 0; ch < decodedChannels[e]; ch++) {
                            reader.skip(6L * Integer.bitCount(reader.read(mixOutChannels[c])));
                        }
                    }
                }
            }
            var components = switch (reader.read(2)) {
                case 0 -> reader.read(12);
                case 1 -> XLL;
                case 2 -> LBR;
                default -> 0;
            };
            if (reader.overrun() || reader.bitPosition() - start > descriptorSize * 8L) {
                return null;
            }
            reader.seek(start + descriptorSize * 8L);
            return new Asset(size, channels, rateCode, bitResolution, speakerMask, embeddedStereo, representationType,
                    components);
        }
    }
}
