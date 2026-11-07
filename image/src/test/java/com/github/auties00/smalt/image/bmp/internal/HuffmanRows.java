package com.github.auties00.smalt.image.bmp.internal;

import java.io.ByteArrayOutputStream;

/**
 * Codes bilevel rows with the one-dimensional Modified Huffman coding of ITU-T T.4, as the {@code BCA_HUFFMAN1D}
 * bitmaps of OS/2 2.x store them: each row is an end-of-line code (preceded by the zero fill bits that end it on a
 * byte boundary, when asked) followed by alternating white and black runs, starting with white, coded with the
 * terminating and make-up codes of T.4 tables 2 and 3 that {@link BmpHuffman} decodes.
 */
public final class HuffmanRows {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private int pending;

    private int pendingBits;

    private HuffmanRows() {
    }

    /**
     * Codes rows of one bit per pixel, most significant bit first, rows padded to a byte, 1 bits being black.
     *
     * @param rows the rows
     * @param rowBytes the distance between rows
     * @param width the pixels per row
     * @param height the number of rows
     * @param fillBits whether each end-of-line code ends on a byte boundary
     * @return the coded bytes, the last byte padded with zero bits
     */
    public static byte[] encode(byte[] rows, int rowBytes, int width, int height, boolean fillBits) {
        var writer = new HuffmanRows();
        for (var row = 0; row < height; row++) {
            if (fillBits && writer.pendingBits != 4) {
                writer.put(0, writer.pendingBits < 4 ? 4 - writer.pendingBits : 12 - writer.pendingBits);
            }
            writer.put(1, 12);
            var base = row * rowBytes;
            var position = 0;
            var black = false;
            while (true) {
                var run = 0;
                while (position + run < width && pixel(rows, base, position + run) == black) {
                    run++;
                }
                writer.run(run, black);
                position += run;
                if (position >= width) {
                    break;
                }
                black = !black;
            }
        }
        if (writer.pendingBits > 0) {
            writer.out.write(writer.pending << (8 - writer.pendingBits));
        }
        return writer.out.toByteArray();
    }

    private static boolean pixel(byte[] rows, int base, int x) {
        return ((rows[base + (x >>> 3)] >>> (7 - (x & 7))) & 1) != 0;
    }

    private void run(int length, boolean black) {
        var makeup = black ? BmpHuffman.BLACK_MAKEUP : BmpHuffman.WHITE_MAKEUP;
        while (length >= 2624) {
            code(BmpHuffman.EXTENDED_MAKEUP[BmpHuffman.EXTENDED_MAKEUP.length - 1]);
            length -= 2560;
        }
        if (length >= 64) {
            var index = length / 64 - 1;
            code(index < makeup.length ? makeup[index] : BmpHuffman.EXTENDED_MAKEUP[index - makeup.length]);
            length %= 64;
        }
        code((black ? BmpHuffman.BLACK_TERMINATING : BmpHuffman.WHITE_TERMINATING)[length]);
    }

    private void code(String bits) {
        put(Integer.parseInt(bits, 2), bits.length());
    }

    private void put(int bits, int length) {
        pending = (pending << length) | (bits & ((1 << length) - 1));
        pendingBits += length;
        while (pendingBits >= 8) {
            pendingBits -= 8;
            out.write(pending >>> pendingBits);
        }
        pending &= (1 << pendingBits) - 1;
    }
}
