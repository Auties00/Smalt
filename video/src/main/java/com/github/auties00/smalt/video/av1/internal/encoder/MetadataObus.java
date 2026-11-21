package com.github.auties00.smalt.video.av1.internal.encoder;

import com.github.auties00.smalt.image.Chromaticity;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ContentLightLevel;
import com.github.auties00.smalt.image.MasteringDisplay;
import com.github.auties00.smalt.video.av1.internal.Obu;

import java.io.ByteArrayOutputStream;

/**
 * Writes AV1 metadata OBUs (AV1 specification section 5.8): the high-dynamic-range static metadata
 * of a stream ({@code METADATA_TYPE_HDR_CLL} and {@code METADATA_TYPE_HDR_MDCV}) and closed captions
 * as ITU-T T.35 metadata ({@code METADATA_TYPE_ITUT_T35}) holding ATSC A/53 {@code GA94} caption data,
 * and places them in a temporal unit.
 *
 * <p>The OBUs carry no extension header, so they apply to every layer of a scalable stream, and are
 * placed after the temporal delimiter and the sequence header and before the first frame, where
 * libaom's {@code av1_write_metadata_array} puts them.
 */
public final class MetadataObus {
    /**
     * The {@code metadata_type} of the content light level.
     */
    private static final int HDR_CLL = 1;

    /**
     * The {@code metadata_type} of the mastering display color volume.
     */
    private static final int HDR_MDCV = 2;

    /**
     * The {@code metadata_type} of ITU-T T.35 data.
     */
    private static final int ITUT_T35 = 4;

    /**
     * The most {@code cc_data} constructs one ATSC caption structure holds ({@code cc_count} is 5 bits).
     */
    private static final int MAX_CONSTRUCTS = 31;

    private MetadataObus() {
        throw new AssertionError();
    }

    /**
     * Appends the high-dynamic-range metadata OBUs of a color description: a content light level OBU
     * when it has a {@linkplain ColorInfo#contentLightLevel() light level} and a mastering display OBU
     * when it has a {@linkplain ColorInfo#masteringDisplay() mastering display}.
     *
     * @param out the output
     * @param color the color description
     */
    public static void writeHdr(ByteArrayOutputStream out, ColorInfo color) {
        color.contentLightLevel().ifPresent(level -> writeContentLightLevel(out, level));
        color.masteringDisplay().ifPresent(display -> writeMasteringDisplay(out, display));
    }

    /**
     * Appends a content light level OBU ({@code metadata_hdr_cll()}).
     *
     * @param out the output
     * @param level the light level
     */
    static void writeContentLightLevel(ByteArrayOutputStream out, ContentLightLevel level) {
        var payload = new ByteArrayOutputStream(6);
        payload.write(HDR_CLL);
        writeBe(payload, level.maxContentLightLevel(), 2);
        writeBe(payload, level.maxFrameAverageLightLevel(), 2);
        payload.write(0x80);
        writeObu(out, payload);
    }

    /**
     * Appends a mastering display color volume OBU ({@code metadata_hdr_mdcv()}): the red, green and
     * blue primaries and the white point in 0.16 fixed point, the largest luminance in 24.8 and the
     * smallest in 18.14 fixed point, each rounded and clamped to its field.
     *
     * @param out the output
     * @param display the mastering display
     */
    static void writeMasteringDisplay(ByteArrayOutputStream out, MasteringDisplay display) {
        var payload = new ByteArrayOutputStream(26);
        payload.write(HDR_MDCV);
        for (var primary : new Chromaticity[]{display.red(), display.green(), display.blue(),
                display.whitePoint()}) {
            writeBe(payload, fixed(primary.x(), 16, 0xFFFF), 2);
            writeBe(payload, fixed(primary.y(), 16, 0xFFFF), 2);
        }
        writeBe(payload, fixed(display.maxLuminance(), 8, 0xFFFFFFFFL), 4);
        writeBe(payload, fixed(display.minLuminance(), 14, 0xFFFFFFFFL), 4);
        payload.write(0x80);
        writeObu(out, payload);
    }

    /**
     * Appends the ITU-T T.35 metadata OBUs of closed captions: ATSC A/53 {@code GA94} caption data
     * structures (country code {@code 0xB5}, provider code {@code 0x0031}, {@code user_data_type_code}
     * 3) of at most 31 {@code cc_data} constructs each.
     *
     * @param out the output
     * @param ccData the three-byte {@code cc_data} constructs; a trailing partial construct is ignored
     */
    public static void writeCaptions(ByteArrayOutputStream out, byte[] ccData) {
        var count = ccData.length / 3;
        for (var first = 0; first < count; first += MAX_CONSTRUCTS) {
            var chunk = Math.min(MAX_CONSTRUCTS, count - first);
            var payload = new ByteArrayOutputStream(13 + chunk * 3);
            payload.write(ITUT_T35);
            // itu_t_t35_country_code, terminal provider code, GA94, cc_data with process_cc_data_flag
            payload.writeBytes(new byte[]{(byte) 0xB5, 0x00, 0x31, 'G', 'A', '9', '4', 0x03,
                    (byte) (0xC0 | chunk), (byte) 0xFF});
            payload.write(ccData, first * 3, chunk * 3);
            payload.write(0xFF);
            payload.write(0x80);
            writeObu(out, payload);
        }
    }

    /**
     * Returns a temporal unit with metadata OBUs inserted after its temporal delimiter and sequence
     * header OBUs.
     *
     * @param unit the temporal unit, OBUs with size fields
     * @param metadata the metadata OBUs, or an empty array
     * @return the unit itself when there is no metadata, otherwise a new unit
     */
    public static byte[] insert(byte[] unit, byte[] metadata) {
        if (metadata.length == 0) {
            return unit;
        }
        var position = 0;
        while (position < unit.length) {
            var type = (unit[position] >> 3) & 0xF;
            if (type != Obu.OBU_TD && type != Obu.OBU_SEQ_HDR) {
                break;
            }
            var at = position + 1 + ((unit[position] & 0x04) != 0 ? 1 : 0);
            long size = 0;
            for (var shift = 0; ; shift += 7) {
                var value = unit[at++] & 0xFF;
                size |= (long) (value & 0x7F) << shift;
                if ((value & 0x80) == 0) {
                    break;
                }
            }
            position = at + (int) size;
        }
        var out = new byte[unit.length + metadata.length];
        System.arraycopy(unit, 0, out, 0, position);
        System.arraycopy(metadata, 0, out, position, metadata.length);
        System.arraycopy(unit, position, out, position + metadata.length, unit.length - position);
        return out;
    }

    /**
     * Appends a metadata OBU with its size field.
     *
     * @param out the output
     * @param payload the payload: the {@code metadata_type}, the metadata and the trailing bits
     */
    private static void writeObu(ByteArrayOutputStream out, ByteArrayOutputStream payload) {
        var bytes = payload.toByteArray();
        ObuWriter.writeObu(out, Obu.OBU_METADATA, bytes, 0, bytes.length);
    }

    /**
     * Returns a value in unsigned fixed point, rounded and clamped.
     *
     * @param value the real number to convert
     * @param fractionBits the number of fraction bits
     * @param max the largest field value
     * @return the field value
     */
    private static long fixed(double value, int fractionBits, long max) {
        return Math.clamp(Math.round(value * (1L << fractionBits)), 0, max);
    }

    /**
     * Appends a value as big-endian bytes.
     *
     * @param out the output
     * @param value the number to write
     * @param bytes the number of bytes
     */
    private static void writeBe(ByteArrayOutputStream out, long value, int bytes) {
        for (var i = bytes - 1; i >= 0; i--) {
            out.write((int) (value >>> (8 * i)));
        }
    }
}
