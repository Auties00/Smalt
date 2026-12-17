/* Ports libjxl 0.11.2 (lib/extras/gain_map.cc: JxlGainMapWriteBundle). Copyright the JPEG XL Project Authors;
   BSD 3-Clause License. Modified for Smalt. */
package com.github.auties00.smalt.image.jxl.internal.encode;

import java.io.ByteArrayOutputStream;

/**
 * Writes the content of a {@code jhgm} (gain map) box, the layout
 * {@link com.github.auties00.smalt.image.jxl.internal.bitstream.GainMapBundle} reads.
 */
public final class GainMapWriter {
    private GainMapWriter() {
        throw new AssertionError();
    }

    /**
     * Writes a gain map bundle of version 0 without a color encoding.
     *
     * @param metadata the ISO 21496-1 binary gain map metadata, at most 65535 bytes
     * @param alternateIcc the ICC profile of the alternate rendition, or {@code null} for none
     * @param codestream the gain map image, a bare codestream
     * @return the box content
     * @throws IllegalArgumentException if the metadata exceeds 65535 bytes
     * @throws InterruptedException if the thread is interrupted
     */
    public static byte[] write(byte[] metadata, byte[] alternateIcc, byte[] codestream) throws InterruptedException {
        if (metadata.length > 0xFFFF) {
            throw new IllegalArgumentException("gain map metadata of " + metadata.length
                    + " bytes exceeds the 65535 a jhgm box holds");
        }
        var out = new ByteArrayOutputStream(codestream.length + metadata.length + 64);
        out.write(0);
        out.write(metadata.length >>> 8);
        out.write(metadata.length);
        out.writeBytes(metadata);
        out.write(0);
        byte[] icc = new byte[0];
        if (alternateIcc != null) {
            var w = new JxlBitWriter(alternateIcc.length + 64);
            IccWriter.write(w, alternateIcc);
            w.zeroPadToByte();
            icc = w.toByteArray();
        }
        out.write(icc.length >>> 24);
        out.write(icc.length >>> 16);
        out.write(icc.length >>> 8);
        out.write(icc.length);
        out.writeBytes(icc);
        out.writeBytes(codestream);
        return out.toByteArray();
    }
}
