package com.github.auties00.smalt.container;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Describes the protection system specific header of a protected file: the {@code pssh} box of ISO/IEC 23001-7
 * clause 8.1, which a file, a movie fragment or a DASH {@code ContentProtection} element ({@code cenc:pssh}) carries
 * for one digital rights management system. It names the system by its identifier, may list the key identifiers the
 * system's data covers (a version 1 box), and holds data only that system interprets, such as a Widevine
 * {@code WidevinePsshData} message or a PlayReady object; a player hands the whole box to the system as its
 * initialization data.
 *
 * <p>Instances are immutable and thread-safe; arrays are copied in and out.
 */
public final class ProtectionSystem {
    /**
     * The identifier of the W3C Common PSSH box ({@code 1077efec-c0b2-4d02-ace3-3c1e52e2fb4b}), a version 1 box without
     * data that lists the key identifiers of a file for the Clear Key system of Encrypted Media Extensions.
     */
    public static final UUID COMMON = UUID.fromString("1077efec-c0b2-4d02-ace3-3c1e52e2fb4b");

    /**
     * The identifier of the Widevine system ({@code edef8ba9-79d6-4ace-a3c8-27dcd51d21ed}).
     */
    public static final UUID WIDEVINE = UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed");

    /**
     * The identifier of the PlayReady system ({@code 9a04f079-9840-4286-ab92-e65be0885f95}).
     */
    public static final UUID PLAYREADY = UUID.fromString("9a04f079-9840-4286-ab92-e65be0885f95");

    /**
     * The identifier of the FairPlay system ({@code 94ce86fb-07ff-4f43-adb8-93d2fa968ca2}).
     */
    public static final UUID FAIRPLAY = UUID.fromString("94ce86fb-07ff-4f43-adb8-93d2fa968ca2");

    /**
     * The four-character type of the box, {@code pssh}.
     */
    private static final int PSSH = 0x70737368;

    /**
     * The size of the header of a version 0 box: size, type, version and flags, system identifier and data size.
     */
    private static final int HEADER = 32;

    private final UUID systemId;
    private final List<byte[]> keyIds;
    private final byte[] data;
    private final int version;

    private ProtectionSystem(UUID systemId, List<byte[]> keyIds, byte[] data, int version) {
        this.systemId = systemId;
        this.keyIds = keyIds;
        this.data = data;
        this.version = version;
    }

    /**
     * Returns the header of a system: a version 1 box when it lists key identifiers, a version 0 box otherwise.
     *
     * @param systemId the identifier of the system
     * @param keyIds the 16-byte key identifiers the data covers, each copied; empty for none
     * @param data the data of the system, copied; empty for none
     * @return the header
     * @throws IllegalArgumentException if a key identifier is not 16 bytes long
     */
    public static ProtectionSystem of(UUID systemId, List<byte[]> keyIds, byte[] data) {
        Objects.requireNonNull(systemId, "systemId");
        var copies = new ArrayList<byte[]>(keyIds.size());
        for (var keyId : keyIds) {
            if (Objects.requireNonNull(keyId, "keyId").length != 16) {
                throw new IllegalArgumentException("a key identifier must be 16 bytes, not " + keyId.length);
            }
            copies.add(keyId.clone());
        }
        return new ProtectionSystem(systemId, List.copyOf(copies), data.clone(), copies.isEmpty() ? 0 : 1);
    }

    /**
     * Parses a whole {@code pssh} box, with its 32-bit size and type.
     *
     * @param box the box bytes, not modified
     * @return the header
     * @throws IllegalArgumentException if the bytes are not one whole {@code pssh} box of version 0 or 1
     */
    public static ProtectionSystem parse(byte[] box) {
        if (box.length < HEADER || readInt(box, 0) != box.length || readInt(box, 4) != PSSH) {
            throw new IllegalArgumentException("not a whole pssh box");
        }
        return parsePayload(box, 8, box.length);
    }

    /**
     * Parses the payload of a {@code pssh} box, from its version and flags.
     *
     * @param bytes the array holding the payload, not modified
     * @param from the index of the version byte
     * @param to the index just past the payload
     * @return the header
     * @throws IllegalArgumentException if the payload is truncated, has bytes after the data or a version other
     * than 0 and 1
     */
    private static ProtectionSystem parsePayload(byte[] bytes, int from, int to) {
        if (to - from < HEADER - 8) {
            throw new IllegalArgumentException("a truncated pssh box");
        }
        var version = bytes[from] & 0xFF;
        if (version > 1) {
            throw new IllegalArgumentException("pssh version " + version);
        }
        var buffer = ByteBuffer.wrap(bytes, from + 4, to - from - 4);
        var systemId = new UUID(buffer.getLong(), buffer.getLong());
        var keyIds = new ArrayList<byte[]>();
        if (version == 1) {
            if (buffer.remaining() < 4) {
                throw new IllegalArgumentException("a truncated pssh box");
            }
            var count = Integer.toUnsignedLong(buffer.getInt());
            if (count * 16 > buffer.remaining()) {
                throw new IllegalArgumentException(count + " key identifiers in a pssh box of " + (to - from)
                        + " bytes");
            }
            for (var index = 0; index < count; index++) {
                var keyId = new byte[16];
                buffer.get(keyId);
                keyIds.add(keyId);
            }
        }
        if (buffer.remaining() < 4) {
            throw new IllegalArgumentException("a truncated pssh box");
        }
        var size = Integer.toUnsignedLong(buffer.getInt());
        if (size != buffer.remaining()) {
            throw new IllegalArgumentException("pssh data of " + size + " bytes in " + buffer.remaining());
        }
        var data = new byte[(int) size];
        buffer.get(data);
        return new ProtectionSystem(systemId, List.copyOf(keyIds), data, version);
    }

    /**
     * {@return the identifier of the system}
     */
    public UUID systemId() {
        return systemId;
    }

    /**
     * {@return the version of the box: 1 when it lists key identifiers, 0 otherwise}
     */
    public int version() {
        return version;
    }

    /**
     * {@return the 16-byte key identifiers the data covers, copies; empty in a version 0 box}
     */
    public List<byte[]> keyIds() {
        var copies = new ArrayList<byte[]>(keyIds.size());
        for (var keyId : keyIds) {
            copies.add(keyId.clone());
        }
        return List.copyOf(copies);
    }

    /**
     * {@return the data of the system, a copy; empty when the box holds none}
     */
    public byte[] data() {
        return data.clone();
    }

    /**
     * {@return the whole {@code pssh} box, with its 32-bit size and type}
     */
    public byte[] toBox() {
        var size = HEADER + (version == 1 ? 4 + 16 * keyIds.size() : 0) + data.length;
        var buffer = ByteBuffer.allocate(size);
        buffer.putInt(size);
        buffer.putInt(PSSH);
        buffer.putInt(version << 24);
        buffer.putLong(systemId.getMostSignificantBits());
        buffer.putLong(systemId.getLeastSignificantBits());
        if (version == 1) {
            buffer.putInt(keyIds.size());
            for (var keyId : keyIds) {
                buffer.put(keyId);
            }
        }
        buffer.putInt(data.length);
        buffer.put(data);
        return buffer.array();
    }

    private static int readInt(byte[] bytes, int at) {
        return (bytes[at] & 0xFF) << 24 | (bytes[at + 1] & 0xFF) << 16 | (bytes[at + 2] & 0xFF) << 8
                | bytes[at + 3] & 0xFF;
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof ProtectionSystem that) || version != that.version || !systemId.equals(that.systemId)
                || !Arrays.equals(data, that.data) || keyIds.size() != that.keyIds.size()) {
            return false;
        }
        for (var index = 0; index < keyIds.size(); index++) {
            if (!Arrays.equals(keyIds.get(index), that.keyIds.get(index))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int hashCode() {
        return Objects.hash(systemId, version, Arrays.hashCode(data), keyIds.size());
    }

    @Override
    public String toString() {
        var ids = new ArrayList<String>(keyIds.size());
        for (var keyId : keyIds) {
            ids.add(HexFormat.of().formatHex(keyId));
        }
        return "ProtectionSystem[systemId=" + systemId + ", version=" + version + ", keyIds=" + ids + ", data="
                + data.length + " bytes]";
    }
}
