/* Ports Shaka Packager v3.9.3 (packager/media/crypto/subsample_generator.cc, the subsample rules of NAL-structured,
 * VP9 and AV1 video, and encryption_handler.cc, the pattern of audio). Copyright 2018 Google LLC; BSD 3-Clause
 * License. Modified for Smalt. */
package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.container.ProtectionSystem;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.cenc.Av1Tiles;
import com.github.auties00.smalt.internal.cenc.CencCipher;
import com.github.auties00.smalt.internal.cenc.CencScheme;
import com.github.auties00.smalt.internal.cenc.SliceHeaders;
import com.github.auties00.smalt.internal.cenc.Vp9Frames;
import com.github.auties00.smalt.internal.codec.NalConfigs;
import com.github.auties00.smalt.internal.io.FourCc;
import com.github.auties00.smalt.internal.nal.NalUnits;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.SampleEncryption;
import com.github.auties00.smalt.track.TrackKind;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Encrypts the samples of one track of a {@link FragmentedMp4Muxer} or an {@link Mp4Muxer} as {@link CommonEncryption}
 * describes, or stores the samples of a track whose packets are already encrypted as {@link TrackEncryption} and
 * their {@link SampleEncryption} describe, and writes the boxes that describe the encryption: the {@code sinf} of the
 * sample entry, the {@code saiz}, {@code saio} and {@code senc} boxes of
 * each track fragment or of the sample table, and the {@code sgpd} and {@code sbgp} boxes of the {@code seig} groups
 * of the samples whose key or protection differs from the track's defaults. Instances are not thread-safe.
 */
final class TrackEncryptor {
    /**
     * The largest clear byte count of one subsample entry.
     */
    private static final int MAX_CLEAR = 0xFFFF;

    /**
     * The largest size of the auxiliary information of one sample, which a {@code saiz} box stores in one byte.
     */
    private static final int MAX_INFO = 0xFF;

    /**
     * The flag of a fragment-local group description index of an {@code sbgp} box.
     */
    private static final int LOCAL_GROUP = 0x10000;

    /**
     * The encryption applied, or {@code null} for a track whose packets are already encrypted.
     */
    private final CommonEncryption options;
    private final CencScheme scheme;

    /**
     * The identifier of the track, which the key rotation is asked for.
     */
    private final int trackId;

    /**
     * Whether the samples no group overrides are protected, as the {@code tenc} box declares.
     */
    private final boolean defaultProtected;

    /**
     * The key identifier of the {@code tenc} box, all zeros under a key rotation.
     */
    private final byte[] defaultKeyId;

    /**
     * The size of the per-sample initialization vectors of the {@code tenc} box, 0 for a constant one.
     */
    private final int ivSize;

    /**
     * The constant initialization vector of the {@code tenc} box, or {@code null}.
     */
    private final byte[] constantIv;

    /**
     * The initialization vector of the next sample, or the constant one, 16 bytes with the unused tail zero.
     */
    private final byte[] iv = new byte[16];
    private final int crypt;
    private final int skip;

    /**
     * The key of every sample of a track encrypted with a fixed key, or {@code null} under a key rotation or for a
     * track whose packets are already encrypted.
     */
    private final CommonEncryption.Key fixedKey;

    /**
     * The crypto period of {@link #periodKey}, under a key rotation.
     */
    private long period;
    private CommonEncryption.Key periodKey;

    /**
     * The cipher of each key, by key identifier.
     */
    private final Map<ByteBuffer, CencCipher> ciphers = new HashMap<>();

    /**
     * The keys the samples used, by key identifier, in the order of their first use.
     */
    private final Map<ByteBuffer, CommonEncryption.Key> keysUsed = new LinkedHashMap<>();

    /**
     * The group of each distinct protection of the samples that differ from the defaults, by itself.
     */
    private final Map<Group, Group> groups = new HashMap<>();

    /**
     * The groups the samples of a progressive file use, in the order of their first use.
     */
    private final List<Group> fileGroups = new ArrayList<>();

    /**
     * The encryption of every sample of a progressive file, in order, or {@code null} in a fragmented file.
     */
    private final List<Encrypted> stored;

    /**
     * The NAL unit length size of H.264 and HEVC samples, or 0 for the other codecs.
     */
    private final int lengthSize;
    private final SliceHeaders slices;
    private final Vp9Frames vp9;
    private final Av1Tiles av1;

    /**
     * The track, whose configuration an AV1 track may only gain from its first key frame.
     */
    private final MuxTrack track;
    private boolean av1Configured;

    /**
     * Whether the samples are video of a codec without subsample rules under a pattern scheme, which carry one
     * subsample covering the whole sample so that the pattern is applied to them unambiguously.
     */
    private final boolean wholeVideoSubsample;

    /**
     * Whether the protected bytes of a subsample are cut to whole blocks.
     */
    private final boolean aligned;

    private int[] pairs = new int[64];
    private int pairCount;
    private int pendingClear;

    private TrackEncryptor(CommonEncryption options, MuxTrack track, SecureRandom random, boolean progressive)
            throws MediaException.Malformed, MediaException.Unsupported.Feature {
        this.options = options;
        this.scheme = TrackEncryption.scheme(options.scheme());
        this.trackId = track.track.id();
        this.stored = progressive ? new ArrayList<>() : null;
        var video = track.kind() == TrackKind.VIDEO;
        // audio takes every whole block: 1:0 for cens, whose 0:0 decryptors read differently, 0:0 for cbcs
        this.crypt = video && scheme.usesPattern() ? options.cryptBlocks() : scheme == CencScheme.CENS ? 1 : 0;
        this.skip = video && scheme.usesPattern() ? options.skipBlocks() : 0;
        var given = options.initializationVector().orElse(null);
        if (given == null) {
            given = new byte[scheme == CencScheme.CENC || scheme == CencScheme.CENS ? 8 : 16];
            random.nextBytes(given);
        }
        System.arraycopy(given, 0, iv, 0, given.length);
        this.ivSize = scheme == CencScheme.CBCS ? 0 : given.length;
        this.constantIv = scheme == CencScheme.CBCS ? iv.clone() : null;
        this.fixedKey = options.keyRotation().isPresent() ? null : options.fixedKey(trackId);
        this.defaultProtected = true;
        this.defaultKeyId = fixedKey != null ? fixedKey.id() : new byte[16];
        // VP9 frames are cut to whole blocks for every scheme, so that the counter of each frame of a superframe
        // can be computed (VP Codec ISO Media File Format Binding)
        this.aligned = scheme != CencScheme.CBCS || track.codec() == Codec.VP9;
        this.track = track;
        this.vp9 = track.codec() == Codec.VP9 ? new Vp9Frames() : null;
        this.av1 = track.codec() == Codec.AV1 ? new Av1Tiles() : null;
        this.wholeVideoSubsample = video && scheme.usesPattern() && vp9 == null && av1 == null
                && track.codec() != Codec.H264 && track.codec() != Codec.HEVC;
        if (video && (track.codec() == Codec.H264 || track.codec() == Codec.HEVC)) {
            var hevc = track.codec() == Codec.HEVC;
            var parsed = hevc ? NalConfigs.parseHevc(track.config) : NalConfigs.parseAvc(track.config);
            if (parsed == null) {
                throw new MediaException.Unsupported.Feature("mp4 encryption", "a " + track.codec().displayName()
                        + " track without its decoder configuration");
            }
            this.lengthSize = parsed.lengthSize();
            this.slices = new SliceHeaders(hevc);
            for (var set : parsed.parameterSets()) {
                slices.parameterSet(set, 0, set.length);
            }
        } else {
            this.lengthSize = 0;
            this.slices = null;
        }
    }

    private TrackEncryptor(TrackEncryption encryption, MuxTrack track, boolean progressive) {
        this.options = null;
        this.scheme = TrackEncryption.scheme(encryption.scheme());
        this.trackId = track.track.id();
        this.stored = progressive ? new ArrayList<>() : null;
        this.crypt = encryption.cryptBlocks();
        this.skip = encryption.skipBlocks();
        this.ivSize = encryption.perSampleIvSize();
        this.constantIv = encryption.constantIv().orElse(null);
        if (constantIv != null) {
            System.arraycopy(constantIv, 0, iv, 0, constantIv.length);
        }
        this.fixedKey = null;
        this.defaultProtected = encryption.defaultProtected();
        this.defaultKeyId = encryption.defaultKeyId();
        this.aligned = false;
        this.track = track;
        this.vp9 = null;
        this.av1 = null;
        this.wholeVideoSubsample = false;
        this.lengthSize = 0;
        this.slices = null;
    }

    /**
     * Returns the encryptor of a track, or {@code null} for a track that stays clear.
     *
     * @param options the encryption
     * @param track the track to encrypt
     * @param random the source of random initialization vectors
     * @param progressive whether the file is progressive, its encryption described by the sample table
     * @return the encryptor, or {@code null} for a text or data track
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported.Feature if the track is H.264 or HEVC video without its decoder configuration
     */
    static TrackEncryptor of(CommonEncryption options, MuxTrack track, SecureRandom random, boolean progressive)
            throws MediaException.Malformed, MediaException.Unsupported.Feature {
        return switch (track.kind()) {
            case AUDIO, VIDEO -> new TrackEncryptor(options, track, random, progressive);
            default -> null;
        };
    }

    /**
     * Returns the encryptor that stores the already encrypted samples of a track.
     *
     * @param encryption the protection of the track
     * @param track the track whose samples are already encrypted
     * @param progressive whether the file is progressive, its encryption described by the sample table
     * @return the encryptor
     * @throws IllegalArgumentException if the track is a text or data track
     */
    static TrackEncryptor storing(TrackEncryption encryption, MuxTrack track, boolean progressive) {
        if (track.kind() != TrackKind.AUDIO && track.kind() != TrackKind.VIDEO) {
            throw new IllegalArgumentException("only audio and video tracks are encrypted, not track "
                    + track.track.id());
        }
        return new TrackEncryptor(encryption, track, progressive);
    }

    /**
     * {@return whether the samples are encrypted by this encryptor rather than stored as they are}
     */
    boolean encrypts() {
        return options != null;
    }

    /**
     * Encrypts a sample into a new array and records its initialization vector, subsample map and key.
     *
     * @param data the array holding the clear sample, not modified
     * @param offset the index of the sample's first byte
     * @param length the size of the sample
     * @param micros the decoding timestamp of the sample's packet in microseconds, which chooses the key of a
     * rotation
     * @param result receives the encryption of the sample
     * @return the encrypted sample
     * @throws MediaException.Malformed if a NAL unit length runs past the sample
     * @throws MediaException.CapacityExceeded if the sample needs so many subsamples that its auxiliary information
     * exceeds the 255 bytes a {@code saiz} box describes
     */
    byte[] encrypt(byte[] data, int offset, int length, long micros, Encrypted result)
            throws MediaException.Malformed, MediaException.CapacityExceeded {
        var out = Arrays.copyOfRange(data, offset, offset + length);
        int[] map = null;
        if (lengthSize > 0) {
            map = subsamples(out);
        } else if (vp9 != null) {
            map = vp9Subsamples(out);
        } else if (av1 != null) {
            map = av1Subsamples(out);
        } else if (wholeVideoSubsample) {
            startMap();
            addSubsample(0, out.length);
            map = finishMap();
        }
        if (map != null && ivSize + 2 + 3 * map.length > MAX_INFO) {
            throw new MediaException.CapacityExceeded("a " + track.codec().displayName() + " sample of "
                    + map.length / 2 + " subsamples, whose auxiliary information exceeds the " + MAX_INFO
                    + " bytes of a saiz entry");
        }
        var key = keyAt(micros);
        cipher(key).encrypt(scheme, out, 0, out.length, iv, 0, ivSize > 0 ? ivSize : 16, map, 0,
                map == null ? 0 : map.length / 2, crypt, skip);
        result.iv = ivSize > 0 ? Arrays.copyOf(iv, ivSize) : new byte[0];
        result.subsamples = map;
        result.key = key;
        result.group = Arrays.equals(key.id(), defaultKeyId) ? null
                : group(new Group(true, ivSize, key.id(), constantIv, crypt, skip));
        if (ivSize == 8) {
            increment(iv, 0, 8, 1);
        } else if (ivSize == 16) {
            increment(iv, 8, 16, scheme.isCbc() ? 1 : (out.length + 15L) / 16);
        }
        record(result);
        return out;
    }

    /**
     * Records the encryption of an already encrypted sample, as its packet describes it.
     *
     * @param length the size of the sample
     * @param encryption the encryption of the sample, or {@code null} for a clear sample
     * @param result receives the encryption of the sample
     * @throws MediaException.Malformed if the encryption names another scheme than the track's, or its subsamples
     * do not cover the sample
     * @throws MediaException.CapacityExceeded if its auxiliary information exceeds the 255 bytes a {@code saiz} box
     * describes
     */
    void store(int length, SampleEncryption encryption, Encrypted result) throws MediaException.Malformed,
            MediaException.CapacityExceeded {
        if (encryption == null) {
            result.iv = new byte[0];
            result.subsamples = null;
            result.group = defaultProtected ? group(new Group(false, 0, new byte[16], null, 0, 0)) : null;
        } else {
            if (!encryption.scheme().equals(FourCc.printable(scheme.fourCc()))) {
                throw new MediaException.Malformed("a '" + encryption.scheme() + "' sample in a '"
                        + FourCc.printable(scheme.fourCc()) + "' track");
            }
            var sampleIv = encryption.iv();
            result.iv = encryption.constantIv() ? new byte[0] : sampleIv;
            var subsamples = encryption.subsamples();
            if (subsamples.isEmpty()) {
                result.subsamples = null;
            } else {
                var map = new int[subsamples.size() * 2];
                var covered = 0L;
                for (var index = 0; index < subsamples.size(); index++) {
                    var subsample = subsamples.get(index);
                    map[2 * index] = subsample.clearBytes();
                    map[2 * index + 1] = (int) subsample.protectedBytes();
                    covered += subsample.clearBytes() + subsample.protectedBytes();
                }
                if (covered != length) {
                    throw new MediaException.Malformed("subsamples of " + covered + " bytes for a sample of "
                            + length);
                }
                result.subsamples = map;
            }
            var keyId = encryption.keyId();
            var group = new Group(true, encryption.constantIv() ? 0 : sampleIv.length, keyId,
                    encryption.constantIv() ? sampleIv : null, encryption.cryptBlocks(), encryption.skipBlocks());
            result.group = group.equals(new Group(defaultProtected, ivSize, defaultKeyId, constantIv, crypt, skip))
                    ? null : group(group);
            if (result.iv.length + (result.subsamples == null ? 0 : 2 + 3 * result.subsamples.length) > MAX_INFO) {
                throw new MediaException.CapacityExceeded("a sample of " + subsamples.size()
                        + " subsamples, whose auxiliary information exceeds the " + MAX_INFO
                        + " bytes of a saiz entry");
            }
        }
        record(result);
    }

    /**
     * Saves the state that later samples change, for a call of a muxer that may be taken back.
     *
     * @return puts the encryptor back to its state at the time of this call
     */
    Runnable undo() {
        var iv = this.iv.clone();
        var period = this.period;
        var periodKey = this.periodKey;
        var ciphers = new HashMap<>(this.ciphers);
        var keysUsed = new LinkedHashMap<>(this.keysUsed);
        var groups = new HashMap<>(this.groups);
        var fileGroups = List.copyOf(this.fileGroups);
        var stored = this.stored == null ? null : List.copyOf(this.stored);
        var av1Configured = this.av1Configured;
        var pairs = this.pairs.clone();
        var pairCount = this.pairCount;
        var pendingClear = this.pendingClear;
        return () -> {
            System.arraycopy(iv, 0, this.iv, 0, iv.length);
            this.period = period;
            this.periodKey = periodKey;
            this.ciphers.clear();
            this.ciphers.putAll(ciphers);
            this.keysUsed.clear();
            this.keysUsed.putAll(keysUsed);
            this.groups.clear();
            this.groups.putAll(groups);
            this.fileGroups.clear();
            this.fileGroups.addAll(fileGroups);
            if (stored != null) {
                this.stored.clear();
                this.stored.addAll(stored);
            }
            this.av1Configured = av1Configured;
            this.pairs = pairs;
            this.pairCount = pairCount;
            this.pendingClear = pendingClear;
        };
    }

    /**
     * Keeps the encryption of a sample of a progressive file.
     */
    private void record(Encrypted result) {
        if (stored == null) {
            return;
        }
        stored.add(result);
        if (result.group != null && !fileGroups.contains(result.group)) {
            fileGroups.add(result.group);
        }
    }

    /**
     * Returns the key of a sample.
     *
     * @param micros the decoding time of the sample in microseconds
     * @return the key
     */
    private CommonEncryption.Key keyAt(long micros) {
        if (fixedKey != null) {
            return fixedKey;
        }
        var at = Math.floorDiv(micros, options.keyRotationMicros());
        if (periodKey == null || at != period) {
            periodKey = Objects.requireNonNull(options.keyRotation().orElseThrow().key(trackId, at),
                    "the key rotation gave no key");
            period = at;
        }
        return periodKey;
    }

    /**
     * Returns the cipher of a key, and records its use.
     */
    private CencCipher cipher(CommonEncryption.Key key) {
        var id = ByteBuffer.wrap(key.id());
        keysUsed.putIfAbsent(id, key);
        return ciphers.computeIfAbsent(id, ignored -> new CencCipher(key.secret()));
    }

    /**
     * Returns the shared instance of a group.
     */
    private Group group(Group group) {
        var known = groups.putIfAbsent(group, group);
        return known != null ? known : group;
    }

    /**
     * Divides a length-prefixed H.264 or HEVC sample into subsamples: slices are protected after their slice
     * header, every other NAL unit stays clear.
     */
    private int[] subsamples(byte[] sample) throws MediaException.Malformed {
        startMap();
        var position = 0;
        while (position < sample.length) {
            if (sample.length - position < lengthSize) {
                throw new MediaException.Malformed("a NAL unit length runs past the end of the sample");
            }
            var size = NalUnits.readLength(sample, position, lengthSize);
            var start = position + lengthSize;
            if (size < 0 || size > sample.length - start) {
                throw new MediaException.Malformed("a NAL unit of " + size + " bytes runs past the end of the sample");
            }
            var total = lengthSize + (int) size;
            var clear = total;
            if (size > 0 && slices.isSlice(sample[start])) {
                var header = slices.headerSize(sample, start, (int) size);
                if (header >= 0) {
                    clear = lengthSize + header;
                }
            } else if (size > 0) {
                slices.parameterSet(sample, start, (int) size);
            }
            addAligned(clear, total - clear);
            position = start + (int) size;
        }
        return finishMap();
    }

    /**
     * Divides a VP9 sample into subsamples: each frame is protected after its uncompressed header, and the
     * superframe index stays clear.
     */
    private int[] vp9Subsamples(byte[] sample) {
        startMap();
        var layout = vp9.divide(sample, 0, sample.length);
        for (var frame = 0; frame < layout[0]; frame++) {
            var size = layout[1 + 2 * frame];
            var header = layout[2 + 2 * frame];
            addAligned(header, size - header);
        }
        addSubsample(layout[1 + 2 * layout[0]], 0);
        return finishMap();
    }

    /**
     * Divides an AV1 sample into subsamples: the tile data is protected and every other byte stays clear, the whole
     * sample when its OBUs cannot be read.
     */
    private int[] av1Subsamples(byte[] sample) {
        if (!av1Configured && track.config != null) {
            av1.configure(track.config);
            av1Configured = true;
        }
        startMap();
        var tiles = av1.find(sample, 0, sample.length);
        var end = 0;
        if (tiles != null) {
            for (var tile = 0; tile < tiles[0]; tile++) {
                var start = tiles[1 + 2 * tile];
                var size = tiles[2 + 2 * tile];
                addAligned(start - end, size);
                end = start + size;
            }
        }
        addSubsample(sample.length - end, 0);
        return finishMap();
    }

    private void startMap() {
        pairCount = 0;
        pendingClear = 0;
    }

    private int[] finishMap() {
        if (pendingClear > 0 || pairCount == 0) {
            push(pendingClear, 0);
        }
        return Arrays.copyOf(pairs, pairCount * 2);
    }

    /**
     * Adds a subsample whose protected bytes, under a scheme that needs whole blocks, are cut to whole blocks at
     * their end, the cut bytes joining the clear ones.
     */
    private void addAligned(int clear, int protectedBytes) {
        if (aligned) {
            var misaligned = protectedBytes % 16;
            clear += misaligned;
            protectedBytes -= misaligned;
        }
        addSubsample(clear, protectedBytes);
    }

    private void addSubsample(int clear, int protectedBytes) {
        pendingClear += clear;
        if (protectedBytes == 0) {
            return;
        }
        push(pendingClear, protectedBytes);
        pendingClear = 0;
    }

    private void push(int clear, int protectedBytes) {
        while (clear > MAX_CLEAR) {
            pushPair(MAX_CLEAR, 0);
            clear -= MAX_CLEAR;
        }
        pushPair(clear, protectedBytes);
    }

    private void pushPair(int clear, int protectedBytes) {
        if (2 * pairCount + 2 > pairs.length) {
            pairs = Arrays.copyOf(pairs, pairs.length * 2);
        }
        pairs[2 * pairCount] = clear;
        pairs[2 * pairCount + 1] = protectedBytes;
        pairCount++;
    }

    /**
     * Adds to a big-endian counter held in part of an array, wrapping within it.
     */
    private static void increment(byte[] value, int from, int to, long amount) {
        var carry = amount;
        for (var index = to - 1; index >= from && carry != 0; index--) {
            var sum = (value[index] & 0xFF) + (carry & 0xFF);
            value[index] = (byte) sum;
            carry = (carry >>> 8) + (sum >>> 8);
        }
    }

    /**
     * Turns a sample entry into its encrypted form: the type becomes {@code encv} or {@code enca} and a {@code sinf}
     * box naming the original type ends the entry.
     *
     * @param entry the serialized sample entry, a box with a 32-bit size
     * @param video whether the entry is visual
     * @return the encrypted entry
     */
    byte[] protectEntry(byte[] entry, boolean video) {
        var original = (entry[4] & 0xFF) << 24 | (entry[5] & 0xFF) << 16 | (entry[6] & 0xFF) << 8 | (entry[7] & 0xFF);
        var sinf = new BoxWriter(128);
        sinf.begin(BoxTypes.SINF);
        sinf.begin(BoxTypes.FRMA);
        sinf.u32(original);
        sinf.end();
        sinf.beginFull(BoxTypes.SCHM, 0, 0);
        sinf.u32(scheme.fourCc());
        sinf.u32(0x00010000);
        sinf.end();
        sinf.begin(BoxTypes.SCHI);
        var pattern = crypt != 0 || skip != 0 || scheme.usesPattern();
        sinf.beginFull(BoxTypes.TENC, pattern ? 1 : 0, 0);
        sinf.u8(0);
        sinf.u8(pattern ? crypt << 4 | skip : 0);
        sinf.u8(defaultProtected ? 1 : 0);
        sinf.u8(defaultProtected ? ivSize : 0);
        sinf.bytes(defaultKeyId);
        if (defaultProtected && ivSize == 0) {
            sinf.u8(constantIv.length);
            sinf.bytes(constantIv);
        }
        sinf.end();
        sinf.end();
        sinf.end();
        var result = Arrays.copyOf(entry, entry.length + sinf.size());
        System.arraycopy(sinf.buffer(), 0, result, entry.length, sinf.size());
        var size = result.length;
        result[0] = (byte) (size >>> 24);
        result[1] = (byte) (size >>> 16);
        result[2] = (byte) (size >>> 8);
        result[3] = (byte) size;
        var type = video ? BoxTypes.ENCV : BoxTypes.ENCA;
        result[4] = (byte) (type >>> 24);
        result[5] = (byte) (type >>> 16);
        result[6] = (byte) (type >>> 8);
        result[7] = (byte) type;
        return result;
    }

    /**
     * Writes the protection system specific header boxes of a file into its movie box: the boxes the application
     * gave, then, under fixed keys, the Common PSSH box listing the keys of the encrypted tracks or, under a key
     * rotation in a progressive file, the boxes of every key the samples used.
     *
     * @param writer the writer, inside the {@code moov}
     * @param options the encryption, or {@code null} when no track is encrypted by the muxer
     * @param encryptors the encryptors of the tracks
     * @param systems the headers the application added to the muxer
     * @param progressive whether the samples are all written, as they are when a progressive movie box is written
     */
    static void writeProtectionSystems(BoxWriter writer, CommonEncryption options, List<TrackEncryptor> encryptors,
                                       List<ProtectionSystem> systems, boolean progressive) {
        var written = new ArrayList<ProtectionSystem>();
        for (var system : systems) {
            add(written, system);
        }
        if (options != null) {
            var keyIds = new ArrayList<byte[]>();
            if (options.keyRotation().isEmpty()) {
                for (var encryptor : encryptors) {
                    if (encryptor.encrypts()) {
                        addKeyId(keyIds, encryptor.defaultKeyId);
                    }
                }
            } else if (progressive) {
                for (var encryptor : encryptors) {
                    for (var key : encryptor.keysUsed.values()) {
                        addKeyId(keyIds, key.id());
                        for (var system : key.protectionSystems()) {
                            add(written, system);
                        }
                    }
                }
            }
            if (options.commonProtectionSystem() && !keyIds.isEmpty()) {
                add(written, ProtectionSystem.of(ProtectionSystem.COMMON, keyIds, new byte[0]));
            }
            for (var box : options.protectionSystems()) {
                writer.bytes(box);
            }
        }
        for (var system : written) {
            writer.bytes(system.toBox());
        }
    }

    /**
     * Writes the protection system specific header boxes of the keys the samples of one fragment use, under a key
     * rotation: the Common PSSH box listing them and the boxes of each key.
     *
     * @param writer the writer, inside the {@code moof}
     * @param options the encryption
     * @param keys the keys of the fragment's samples
     */
    static void writeFragmentProtectionSystems(BoxWriter writer, CommonEncryption options,
                                               List<CommonEncryption.Key> keys) {
        var written = new ArrayList<ProtectionSystem>();
        var keyIds = new ArrayList<byte[]>();
        for (var key : keys) {
            addKeyId(keyIds, key.id());
            for (var system : key.protectionSystems()) {
                add(written, system);
            }
        }
        if (options.commonProtectionSystem() && !keyIds.isEmpty()) {
            add(written, ProtectionSystem.of(ProtectionSystem.COMMON, keyIds, new byte[0]));
        }
        for (var system : written) {
            writer.bytes(system.toBox());
        }
    }

    private static void add(List<ProtectionSystem> systems, ProtectionSystem system) {
        if (!systems.contains(system)) {
            systems.add(system);
        }
    }

    private static void addKeyId(List<byte[]> keyIds, byte[] keyId) {
        for (var known : keyIds) {
            if (Arrays.equals(known, keyId)) {
                return;
            }
        }
        keyIds.add(keyId);
    }

    /**
     * Writes the encryption boxes of a track fragment: the {@code saiz}, {@code saio} and {@code senc} boxes, then
     * the {@code sbgp} and {@code sgpd} boxes of the {@code seig} groups of the samples that differ from the track's
     * defaults.
     *
     * @param moof the writer of the {@code moof}, inside the {@code traf}, whose offset 0 is the start of the
     * {@code moof}
     * @param samples the encryption of each sample of the run
     */
    void writeSampleEncryption(BoxWriter moof, Encrypted[] samples) {
        writeAuxiliaryInfo(moof, List.of(samples), 0);
        var local = new ArrayList<Group>();
        for (var sample : samples) {
            if (sample.group != null && !local.contains(sample.group)) {
                local.add(sample.group);
            }
        }
        writeGroups(moof, List.of(samples), local, LOCAL_GROUP);
    }

    /**
     * Writes the encryption boxes of the sample table of a progressive file: the {@code saiz}, {@code saio} and
     * {@code senc} boxes, then the {@code sbgp} and {@code sgpd} boxes of the {@code seig} groups.
     *
     * @param stbl the writer, inside the {@code stbl}, whose offset 0 is the start of the {@code moov}
     * @param movieStart the file offset of the {@code moov}
     */
    void writeSampleTableBoxes(BoxWriter stbl, long movieStart) {
        writeAuxiliaryInfo(stbl, stored, movieStart);
        writeGroups(stbl, stored, fileGroups, 0);
    }

    /**
     * Writes the auxiliary information of samples in a {@code senc} box that {@code saiz} and {@code saio} boxes
     * locate.
     *
     * @param writer the writer of the track or track fragment box
     * @param samples the encryption of each sample
     * @param base the file offset of the writer's offset 0, or 0 when the {@code saio} offset counts from the
     * writer's start (the {@code moof})
     */
    private void writeAuxiliaryInfo(BoxWriter writer, List<Encrypted> samples, long base) {
        var subsampled = usesSubsamples();
        for (var sample : samples) {
            subsampled |= sample.subsamples != null;
        }
        var sizes = new int[samples.size()];
        var same = true;
        for (var index = 0; index < sizes.length; index++) {
            var sample = samples.get(index);
            sizes[index] = sample.iv.length + (subsampled ? 2 + 3 * (sample.subsamples == null ? 0
                    : sample.subsamples.length) : 0);
            same &= sizes[index] == sizes[0];
        }
        if (same && (sizes.length == 0 || sizes[0] == 0)) {
            // constant initialization vectors and whole samples: the senc box only counts the samples
            writer.beginFull(BoxTypes.SENC, 0, 0);
            writer.u32(samples.size());
            writer.end();
            return;
        }
        writer.beginFull(BoxTypes.SAIZ, 0, 0);
        writer.u8(same ? sizes[0] : 0);
        writer.u32(samples.size());
        if (!same) {
            for (var size : sizes) {
                writer.u8(size);
            }
        }
        writer.end();
        // the offset is patched once the senc box places the information, a few bytes on; the movie box of a
        // progressive file may lie past 4 GiB
        var wide = base + writer.size() + 64 > 0xFFFFFFFFL;

        writer.beginFull(BoxTypes.SAIO, wide ? 1 : 0, 0);
        writer.u32(1);
        var offsetField = writer.size();
        if (wide) {
            writer.u64(0);
        } else {
            writer.u32(0);
        }
        writer.end();
        writer.beginFull(BoxTypes.SENC, 0, subsampled ? 2 : 0);
        writer.u32(samples.size());
        var offset = base + writer.size();
        if (wide) {
            writer.patch32(offsetField, offset >>> 32);
            writer.patch32(offsetField + 4, offset & 0xFFFFFFFFL);
        } else {
            writer.patch32(offsetField, offset);
        }
        writeEntries(writer, samples, subsampled);
        writer.end();
    }

    private static void writeEntries(BoxWriter writer, List<Encrypted> samples, boolean subsampled) {
        for (var sample : samples) {
            writer.bytes(sample.iv);
            if (subsampled) {
                var count = sample.subsamples == null ? 0 : sample.subsamples.length / 2;
                writer.u16(count);
                for (var pair = 0; pair < count; pair++) {
                    writer.u16(sample.subsamples[2 * pair]);
                    writer.u32(Integer.toUnsignedLong(sample.subsamples[2 * pair + 1]));
                }
            }
        }
    }

    /**
     * Writes the {@code sbgp} and {@code sgpd} boxes of the {@code seig} groups of samples, when a sample belongs
     * to one.
     *
     * @param writer the writer of the track or track fragment box
     * @param samples the encryption of each sample
     * @param described the groups the {@code sgpd} box describes, in order
     * @param indexBase the flag added to each 1-based group index: {@link #LOCAL_GROUP} in a track fragment
     */
    private static void writeGroups(BoxWriter writer, List<Encrypted> samples, List<Group> described, int indexBase) {
        if (described.isEmpty()) {
            return;
        }
        writer.beginFull(BoxTypes.SBGP, 0, 0);
        writer.u32(BoxTypes.SEIG);
        var countField = writer.size();
        writer.u32(0);
        var runs = 0;
        for (var index = 0; index < samples.size(); ) {
            var group = samples.get(index).group;
            var end = index + 1;
            while (end < samples.size() && samples.get(end).group == group) {
                end++;
            }
            writer.u32(end - index);
            writer.u32(group == null ? 0 : indexBase + described.indexOf(group) + 1);
            runs++;
            index = end;
        }
        writer.patch32(countField, runs);
        writer.end();
        var length = described.getFirst().length();
        for (var group : described) {
            if (group.length() != length) {
                length = 0;
            }
        }
        writer.beginFull(BoxTypes.SGPD, 1, 0);
        writer.u32(BoxTypes.SEIG);
        writer.u32(length);
        writer.u32(described.size());
        for (var group : described) {
            if (length == 0) {
                writer.u32(group.length());
            }
            writer.u8(0);
            writer.u8(group.crypt << 4 | group.skip);
            writer.u8(group.isProtected ? 1 : 0);
            writer.u8(group.ivSize);
            writer.bytes(group.keyId);
            if (group.isProtected && group.ivSize == 0) {
                writer.u8(group.constantIv.length);
                writer.bytes(group.constantIv);
            }
        }
        writer.end();
    }

    /**
     * {@return whether the samples carry subsample maps: those of H.264, HEVC, VP9 and AV1 video, and of the other
     * video codecs under a pattern scheme}
     */
    private boolean usesSubsamples() {
        return lengthSize > 0 || vp9 != null || av1 != null || wholeVideoSubsample;
    }

    /**
     * The protection of a sample encryption information group: whether its samples are protected, the size of their
     * initialization vectors, their key, their constant initialization vector and their pattern.
     */
    private record Group(boolean isProtected, int ivSize, byte[] keyId, byte[] constantIv, int crypt, int skip) {
        /**
         * {@return the size of the group's {@code seig} entry}
         */
        int length() {
            return 20 + (isProtected && ivSize == 0 ? 1 + constantIv.length : 0);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Group that && isProtected == that.isProtected && ivSize == that.ivSize
                    && crypt == that.crypt && skip == that.skip && Arrays.equals(keyId, that.keyId)
                    && Arrays.equals(constantIv, that.constantIv);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(keyId) * 31 + ivSize;
        }
    }

    /**
     * The encryption of one sample: its initialization vector as the {@code senc} entry stores it (empty with a
     * constant one), its subsample map, clear and protected byte counts in pairs or {@code null} when the whole
     * sample is protected, the key that encrypted it and its {@code seig} group, or {@code null} when it has the
     * track's defaults.
     */
    static final class Encrypted {
        byte[] iv;
        int[] subsamples;
        CommonEncryption.Key key;
        Group group;
    }
}
