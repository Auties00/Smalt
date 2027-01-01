package com.github.auties00.smalt.harness.join;

import java.io.ByteArrayOutputStream;

/** Reads the bits of a NAL unit or another header, past the end as zeros. */
final class Bits {
    private final byte[] data;
    private int position;

    /** Reads bytes as they are, from an offset on. */
    Bits(byte[] data, int offset) {
        this.data = data;
        this.position = offset * 8;
    }

    /** Reads the payload of a NAL unit without its emulation prevention bytes, from an offset on. */
    static Bits payload(byte[] unit, int offset) {
        return new Bits(unescape(unit, offset), 0);
    }

    /** {@return the bytes of a NAL unit from an offset on, without the emulation prevention bytes} */
    static byte[] unescape(byte[] unit, int offset) {
        var out = new ByteArrayOutputStream(unit.length);
        var zeros = 0;
        for (var i = offset; i < unit.length; i++) {
            if (zeros >= 2 && unit[i] == 3) {
                zeros = 0;
                continue;
            }
            zeros = unit[i] == 0 ? zeros + 1 : 0;
            out.write(unit[i]);
        }
        return out.toByteArray();
    }

    int read(int count) {
        var value = 0;
        for (var i = 0; i < count; i++) {
            var index = position >> 3;
            value = value << 1 | (index < data.length ? data[index] >> 7 - (position & 7) & 1 : 0);
            position++;
        }
        return value;
    }

    boolean flag() {
        return read(1) == 1;
    }

    /** Reads an unsigned Exp-Golomb code. */
    int unsigned() {
        var zeros = 0;
        while (zeros < 31 && !flag()) {
            zeros++;
        }
        return (1 << zeros) - 1 + read(zeros);
    }

    /** Reads a signed Exp-Golomb code. */
    int signed() {
        var code = unsigned();
        return (code & 1) == 1 ? code + 1 >> 1 : -(code >> 1);
    }
}
