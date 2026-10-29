package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.track.Codec;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Reads the packets of the CEA-608 extended data services (XDS, CEA-608-E section 9) from caption data.
 *
 * <p>XDS packets travel in the byte pairs of line 21 field 2 ({@code cc_type} 1 of the {@code cc_data} constructs of
 * {@link Codec#CEA_608} and {@link Codec#CEA_708} packets), between the pairs of the CC3, CC4, T3 and T4 channels. A
 * packet opens with the start code of its class and its type, carries its informational characters two to a pair
 * and closes with the end code {@code 0x0F} and a checksum that makes the seven-bit sum of all its bytes zero. A
 * caption control code interrupts the packet being sent, and the continue code of its class (the start code plus one)
 * with its type resumes it, so packets of different classes and types may be sent in pieces. A packet is returned
 * once its end code arrives with a valid checksum; one with a wrong checksum, a byte that fails its odd parity
 * check, or more than {@value XdsPacket#MAX_DATA} informational characters is dropped.
 *
 * <p>An instance is not thread-safe.
 */
public final class XdsDecoder {
    /**
     * The end code of a packet.
     */
    private static final int END = 0x0F;

    /**
     * The packets being received, by start code and type: the start code, the type and the informational
     * characters received.
     */
    private final Map<Integer, ByteArrayOutputStream> open = new HashMap<>();

    /**
     * The key of the packet receiving characters, or {@code -1} outside a packet.
     */
    private int current = -1;

    /**
     * Constructs a decoder.
     */
    public XdsDecoder() {
    }

    /**
     * Reads the XDS byte pairs of the caption data of one frame.
     *
     * @param ccData the {@code cc_data} constructs, three bytes each, as {@link Codec#CEA_608} and
     * {@link Codec#CEA_708} packets hold them; a trailing incomplete construct is ignored
     * @return the packets completed by the data, in order; empty when none
     */
    public List<XdsPacket> decode(byte[] ccData) {
        Objects.requireNonNull(ccData, "ccData");
        var packets = new ArrayList<XdsPacket>();
        for (var index = 0; index + 3 <= ccData.length; index += 3) {
            var header = ccData[index] & 0xFF;
            if ((header & 0x04) == 0 || (header & 0x03) != 1) {
                continue;
            }
            var packet = pair(ccData[index + 1] & 0xFF, ccData[index + 2] & 0xFF);
            if (packet != null) {
                packets.add(packet);
            }
        }
        return packets;
    }

    /**
     * Forgets the packets being received, as after a seek.
     */
    public void reset() {
        open.clear();
        current = -1;
    }

    /**
     * Reads one byte pair of field 2.
     *
     * @return the packet the pair completes, or {@code null}
     */
    private XdsPacket pair(int b1, int b2) {
        var valid = Integer.bitCount(b1) % 2 == 1 && Integer.bitCount(b2) % 2 == 1;
        b1 &= 0x7F;
        b2 &= 0x7F;
        if (b1 == 0 && b2 == 0) {
            return null;
        }
        if (!valid) {
            if (current >= 0) {
                open.remove(current);
                current = -1;
            }
            return null;
        }
        if (b1 >= 0x01 && b1 < END) {
            var start = b1 % 2 == 1 ? b1 : b1 - 1;
            var key = start << 8 | b2;
            if (b1 == start) {
                var bytes = new ByteArrayOutputStream();
                bytes.write(start);
                bytes.write(b2);
                open.put(key, bytes);
                current = key;
            } else {
                current = open.containsKey(key) ? key : -1;
            }
            return null;
        }
        if (b1 == END) {
            if (current < 0) {
                return null;
            }
            var bytes = open.remove(current);
            current = -1;
            bytes.write(END);
            bytes.write(b2);
            return packet(bytes.toByteArray());
        }
        if (b1 < 0x20) {
            current = -1;
            return null;
        }
        if (current >= 0) {
            var bytes = open.get(current);
            bytes.write(b1);
            bytes.write(b2);
            if (bytes.size() > XdsPacket.MAX_DATA + 2) {
                open.remove(current);
                current = -1;
            }
        }
        return null;
    }

    /**
     * Returns the packet of the bytes of a complete packet, from its start code to its checksum.
     *
     * @return the packet, or {@code null} when its checksum is wrong or its type invalid
     */
    private static XdsPacket packet(byte[] bytes) {
        var sum = 0;
        for (var value : bytes) {
            sum += value;
        }
        var type = bytes[1];
        if ((sum & 0x7F) != 0 || type == 0) {
            return null;
        }
        var end = bytes.length - 2;
        while (end > 2 && bytes[end - 1] == 0) {
            end--;
        }
        var data = Arrays.copyOfRange(bytes, 2, end);
        for (var value : data) {
            if (value < 0x20) {
                return null;
            }
        }
        return new XdsPacket(XdsPacket.Category.of(bytes[0]), type, data);
    }
}
