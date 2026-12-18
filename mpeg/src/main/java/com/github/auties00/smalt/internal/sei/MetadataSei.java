package com.github.auties00.smalt.internal.sei;

import com.github.auties00.smalt.container.Timecode;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.bits.MsbBitReader;
import com.github.auties00.smalt.internal.bits.MsbBitWriter;
import com.github.auties00.smalt.video.BarData;
import com.github.auties00.smalt.video.FrameSideData;
import com.github.auties00.smalt.video.PanScan;
import com.github.auties00.smalt.video.h264.internal.H264BitReader;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalInt;

/**
 * Collects, for the H.264 and HEVC decoders, the SEI messages that describe a picture for distribution, and resolves
 * which of them apply to each picture as it is output: the HDR10+ dynamic metadata (SMPTE ST 2094-40), the active
 * format description (ETSI TS 101 154 Annex B, {@code DTG1}) and the bar data (ATSC A/53 Part 4 6.2.3.1,
 * {@code GA94} user data type 6) of {@code user_data_registered_itu_t_t35} messages (payload type 4), the pan-scan
 * rectangle message (payload type 2), and the clock timestamps of the H.264 picture timing message (D.1.3) and of
 * the HEVC time code message (payload type 136, D.2.27).
 *
 * <p>Every message but the pan-scan rectangle applies to the picture of its access unit only; the pan-scan rectangle
 * follows its cancel flag and repetition period (H.264) or persistence flag (HEVC) in output order. A message too
 * short for its syntax, or whose values the semantics forbid, is ignored. An instance holds the collector of one
 * layer; {@link Output} holds the persistence state of one output stream. Neither is thread-safe.
 *
 * <p>{@link #payloads(FrameSideData, boolean)} writes the same messages from a frame's side data for the encoders.
 */
public final class MetadataSei {
    /**
     * The {@code itu_t_t35_country_code} of the United States.
     */
    private static final int COUNTRY_US = 0xB5;

    /**
     * The {@code itu_t_t35_terminal_provider_code} of ATSC.
     */
    private static final int PROVIDER_ATSC = 0x0031;

    /**
     * The {@code itu_t_t35_terminal_provider_code} of SMPTE, under which HDR10+ is registered.
     */
    private static final int PROVIDER_SMPTE = 0x003C;

    /**
     * The {@code user_identifier} of active format data, {@code "DTG1"}.
     */
    private static final int DTG1 = 0x44544731;

    /**
     * The ATSC {@code user_identifier}, {@code "GA94"}.
     */
    private static final int GA94 = 0x47413934;

    /**
     * The ATSC {@code user_data_type_code} of bar data.
     */
    private static final int BAR_DATA = 0x06;

    /**
     * The HDR10+ message of the next picture, or {@code null}.
     */
    private byte[] hdr10Plus;

    /**
     * The active format of the next picture, or -1.
     */
    private int activeFormat = -1;

    /**
     * The bar data of the next picture, or {@code null}.
     */
    private BarData barData;

    /**
     * The pan-scan rectangle message of the next picture, or {@code null}.
     */
    private PanScanMessage panScan;

    /**
     * The payload of the HEVC time code message of the next picture, or {@code null}.
     */
    private byte[] timeCode;

    /**
     * The time codes of the next picture set by the H.264 picture timing message.
     */
    private List<Timecode> timecodes = List.of();

    /**
     * The {@code seconds_value} of the previous clock timestamp in decoding order, which a timestamp without one
     * takes.
     */
    private int lastSeconds;

    /**
     * The {@code minutes_value} of the previous clock timestamp in decoding order.
     */
    private int lastMinutes;

    /**
     * The {@code hours_value} of the previous clock timestamp in decoding order.
     */
    private int lastHours;

    /**
     * Constructs a collector with no message.
     */
    public MetadataSei() {
    }

    /**
     * A pan-scan rectangle message.
     *
     * @param cancel whether the message cancels the persistence of the previous one
     * @param persists whether the message applies to the pictures output after its own
     * @param panScan the rectangles, or {@code null} for a cancel message
     */
    public record PanScanMessage(boolean cancel, boolean persists, PanScan panScan) implements SeiPersistence.Message {
    }

    /**
     * The messages of one picture, taken from the collector when the picture starts.
     *
     * @param hdr10Plus the HDR10+ message, or {@code null}
     * @param activeFormat the active format, or -1
     * @param barData the bar data, or {@code null}
     * @param panScan the pan-scan rectangle message, or {@code null}
     * @param timecodes the time codes
     */
    public record Messages(byte[] hdr10Plus, int activeFormat, BarData barData, PanScanMessage panScan,
                           List<Timecode> timecodes) {
        /**
         * The messages of a picture whose access unit carries none.
         */
        public static final Messages NONE = new Messages(null, -1, null, null, List.of());

        /**
         * Returns these messages completed with those of the access unit of the second field of a frame: each
         * message this record lacks is taken from {@code other}.
         *
         * @param other the messages of the second field
         * @return the merged messages
         */
        public Messages orElse(Messages other) {
            return new Messages(hdr10Plus != null ? hdr10Plus : other.hdr10Plus,
                    activeFormat >= 0 ? activeFormat : other.activeFormat,
                    barData != null ? barData : other.barData, panScan != null ? panScan : other.panScan,
                    !timecodes.isEmpty() ? timecodes : other.timecodes);
        }
    }

    /**
     * Parses a {@code user_data_registered_itu_t_t35} message, keeping an HDR10+ message whose syntax is valid, an
     * active format and bar data; captions and other registered data are left to their own parsers.
     *
     * @param data the payload buffer, without emulation prevention
     * @param offset the index of {@code itu_t_t35_country_code}
     * @param end the index after the payload
     */
    public void parseT35(byte[] data, int offset, int end) {
        if (end - offset < 3 || (data[offset] & 0xFF) != COUNTRY_US) {
            return;
        }
        var provider = (data[offset + 1] & 0xFF) << 8 | (data[offset + 2] & 0xFF);
        if (provider == PROVIDER_SMPTE) {
            if (isHdr10Plus(data, offset, end)) {
                hdr10Plus = Arrays.copyOfRange(data, offset, end);
            }
            return;
        }
        if (provider != PROVIDER_ATSC || end - offset < 8) {
            return;
        }
        var identifier = (data[offset + 3] & 0xFF) << 24 | (data[offset + 4] & 0xFF) << 16
                | (data[offset + 5] & 0xFF) << 8 | (data[offset + 6] & 0xFF);
        var position = offset + 7;
        if (identifier == DTG1) {
            // afd_data: '0', active_format_flag, reserved '000001'; then reserved '1111' and active_format
            if ((data[position] & 0x40) != 0 && position + 1 < end) {
                activeFormat = data[position + 1] & 0x0F;
            }
        } else if (identifier == GA94 && (data[position] & 0xFF) == BAR_DATA) {
            var bars = parseBarData(data, position + 1, end);
            if (bars != null) {
                barData = bars;
            }
        }
    }

    /**
     * Parses the {@code bar_data()} structure of ATSC A/53 Part 4 (6.2.3.1): four flags, four reserved bits, then
     * each signalled position as two marker bits and 14 bits.
     *
     * @param data the buffer
     * @param offset the index of the flags
     * @param end the index after the structure
     * @return the bars, or {@code null} when the structure is truncated or signals no bar
     */
    private static BarData parseBarData(byte[] data, int offset, int end) {
        if (offset >= end) {
            return null;
        }
        var reader = new MsbBitReader(data, offset, end - offset);
        var flags = reader.read(4);
        reader.read(4);
        var positions = new OptionalInt[4];
        for (var i = 0; i < 4; i++) {
            if ((flags & (8 >> i)) != 0) {
                reader.read(2);
                positions[i] = OptionalInt.of(reader.read(14));
            } else {
                positions[i] = OptionalInt.empty();
            }
        }
        if (flags == 0 || reader.overrun()) {
            return null;
        }
        return new BarData(positions[0], positions[1], positions[2], positions[3]);
    }

    /**
     * Returns whether an ITU-T T.35 message is an HDR10+ message whose ST 2094-40 syntax is complete: the HDR10+
     * header (terminal provider code 0x003C, provider-oriented code 0x0001, application identifier 4), an
     * {@code application_version} of 0 or 1, one to three processing windows, actual peak luminance matrices of 2 to
     * 25 rows and columns, and every loop within the payload.
     *
     * @param data the buffer
     * @param offset the index of {@code itu_t_t35_country_code}
     * @param end the index after the message
     * @return whether the message is a valid HDR10+ message
     */
    static boolean isHdr10Plus(byte[] data, int offset, int end) {
        if (end - offset < 7) {
            return false;
        }
        var reader = new MsbBitReader(data, offset, end - offset);
        if (reader.read(8) != COUNTRY_US || reader.read(16) != PROVIDER_SMPTE || reader.read(16) != 1
                || reader.read(8) != 4 || reader.read(8) > 1) {
            return false;
        }
        var windows = reader.read(2);
        if (windows == 0) {
            return false;
        }
        for (var w = 1; w < windows; w++) {
            // the window corners, the ellipse centre, its rotation and axes, and overlap_process_option
            reader.skip(4 * 16 + 2 * 16 + 8 + 3 * 16 + 1);
        }
        reader.skip(27);
        if (reader.readFlag() && !skipLuminanceMatrix(reader)) {
            return false;
        }
        for (var w = 0; w < windows; w++) {
            reader.skip(3 * 17 + 17);
            var percentiles = reader.read(4);
            reader.skip(percentiles * (7 + 17L) + 10);
        }
        if (reader.readFlag() && !skipLuminanceMatrix(reader)) {
            return false;
        }
        for (var w = 0; w < windows; w++) {
            if (reader.readFlag()) {
                reader.skip(12 + 12);
                reader.skip(reader.read(4) * 10L);
            }
            if (reader.readFlag()) {
                reader.skip(6);
            }
        }
        return !reader.overrun();
    }

    /**
     * Skips an actual peak luminance matrix: {@code num_rows} and {@code num_cols} of 5 bits, each from 2 to 25,
     * then 4 bits per entry.
     *
     * @param reader the reader at {@code num_rows}
     * @return whether the numbers of rows and columns are in range
     */
    private static boolean skipLuminanceMatrix(MsbBitReader reader) {
        var rows = reader.read(5);
        var columns = reader.read(5);
        reader.skip(rows * columns * 4L);
        return rows >= 2 && rows <= 25 && columns >= 2 && columns <= 25;
    }

    /**
     * Parses a pan-scan rectangle message (H.264 D.1.4, H.265 D.2.4).
     *
     * <p>H.264 ends the message with {@code pan_scan_rect_repetition_period}, a message with a period above 0
     * persisting; H.265 with {@code pan_scan_rect_persistence_flag}.
     *
     * @param reader the reader over the message payload
     * @param hevc whether the message is an H.265 one
     */
    public void parsePanScan(H264BitReader reader, boolean hevc) {
        try {
            reader.readUe();
            if (reader.readFlag()) {
                if (!reader.overrun()) {
                    panScan = new PanScanMessage(true, false, null);
                }
                return;
            }
            var count = reader.readUe() + 1;
            if (count > 3) {
                return;
            }
            var rectangles = new ArrayList<PanScan.Rectangle>(count);
            for (var i = 0; i < count; i++) {
                rectangles.add(new PanScan.Rectangle(reader.readSe(), reader.readSe(), reader.readSe(),
                        reader.readSe()));
            }
            var persists = hevc ? reader.readFlag() : reader.readUe(16384, "pan_scan_rect_repetition_period") > 0;
            if (!reader.overrun()) {
                panScan = new PanScanMessage(false, persists, new PanScan(rectangles));
            }
        } catch (MediaException ignored) {
            // an invalid Exp-Golomb code makes the message unusable, not the stream
        }
    }

    /**
     * Keeps the payload of an HEVC time code message, which is read when its picture starts and its sequence's
     * frame rate is known.
     *
     * @param data the payload buffer
     * @param offset the index of the payload
     * @param size the payload size
     */
    public void parseTimeCode(byte[] data, int offset, int size) {
        if (size >= 1) {
            timeCode = Arrays.copyOfRange(data, offset, offset + size);
        }
    }

    /**
     * Sets the time codes of the next picture, read from its H.264 picture timing message.
     *
     * @param timecodes the time codes
     */
    public void timecodes(List<Timecode> timecodes) {
        this.timecodes = timecodes;
    }

    /**
     * Reads the clock timestamps of an H.264 picture timing message (D.1.3), which follow its {@code pic_struct}.
     *
     * @param reader the reader after {@code pic_struct}
     * @param picStruct the {@code pic_struct}, from 0 to 8, which gives the number of timestamps (Table D-1)
     * @param timeOffsetLength the {@code time_offset_length} of the sequence's HRD parameters, 24 without them
     * @param framesPerSecond the nominal frame rate of the sequence, or 0 when it has no timing information
     * @return the time codes
     */
    public List<Timecode> clockTimestamps(H264BitReader reader, int picStruct, int timeOffsetLength,
                                          int framesPerSecond) {
        var count = switch (picStruct) {
            case 3, 4, 7 -> 2;
            case 5, 6, 8 -> 3;
            default -> 1;
        };
        var result = new ArrayList<Timecode>(count);
        for (var i = 0; i < count && !reader.overrun(); i++) {
            if (!reader.readFlag()) {
                continue;
            }
            reader.readBits(2);
            reader.readFlag();
            var countingType = reader.readBits(5);
            var full = reader.readFlag();
            reader.readFlag();
            reader.readFlag();
            var frames = reader.readBits(8);
            readTime(full, reader::readFlag, reader::readBits);
            if (timeOffsetLength > 0) {
                reader.readBits(timeOffsetLength);
            }
            if (!reader.overrun()) {
                add(result, frames, countingType, framesPerSecond);
            }
        }
        return result;
    }

    /**
     * Reads the clock timestamps of an HEVC time code message (D.2.27).
     *
     * @param payload the message payload
     * @param framesPerSecond the nominal frame rate of the sequence, or 0 when it has no timing information
     * @return the time codes
     */
    private List<Timecode> timeCode(byte[] payload, int framesPerSecond) {
        var reader = new MsbBitReader(payload);
        var count = reader.read(2);
        var result = new ArrayList<Timecode>(count);
        for (var i = 0; i < count && !reader.overrun(); i++) {
            if (!reader.readFlag()) {
                continue;
            }
            reader.readFlag();
            var countingType = reader.read(5);
            var full = reader.readFlag();
            reader.readFlag();
            reader.readFlag();
            var frames = reader.read(9);
            readTime(full, reader::readFlag, reader::read);
            var offsetLength = reader.read(5);
            reader.skip(offsetLength);
            if (!reader.overrun()) {
                add(result, frames, countingType, framesPerSecond);
            }
        }
        return result;
    }

    /**
     * A source of flags.
     */
    @FunctionalInterface
    private interface Flags {
        /**
         * {@return the next flag}
         */
        boolean next();
    }

    /**
     * A source of unsigned fields.
     */
    @FunctionalInterface
    private interface Fields {
        /**
         * Reads a field.
         *
         * @param bits the width
         * @return the value
         */
        int next(int bits);
    }

    /**
     * Reads the seconds, minutes and hours of a clock timestamp, all three when {@code full_timestamp_flag} is set,
     * otherwise each behind its flag, the minutes only after the seconds and the hours only after the minutes; a
     * value left out keeps the one of the previous timestamp.
     *
     * @param full the {@code full_timestamp_flag}
     * @param flags reads a flag
     * @param fields reads a field
     */
    private void readTime(boolean full, Flags flags, Fields fields) {
        if (full) {
            lastSeconds = fields.next(6);
            lastMinutes = fields.next(6);
            lastHours = fields.next(5);
            return;
        }
        if (flags.next()) {
            lastSeconds = fields.next(6);
            if (flags.next()) {
                lastMinutes = fields.next(6);
                if (flags.next()) {
                    lastHours = fields.next(5);
                }
            }
        }
    }

    /**
     * Adds the time code of a clock timestamp, unless the stream's rate is unknown or the timestamp's values are
     * outside the ranges of a time address.
     *
     * @param result receives the time code
     * @param frames the {@code n_frames}
     * @param countingType the {@code counting_type}, 4 for drop-frame counting
     * @param framesPerSecond the nominal frame rate, or 0
     */
    private void add(List<Timecode> result, int frames, int countingType, int framesPerSecond) {
        if (framesPerSecond <= 0 || frames >= framesPerSecond || lastSeconds > 59 || lastMinutes > 59
                || lastHours > 23) {
            return;
        }
        var drop = countingType == 4 && framesPerSecond % 30 == 0;
        try {
            result.add(new Timecode(lastHours, lastMinutes, lastSeconds, frames, framesPerSecond, drop));
        } catch (IllegalArgumentException skipped) {
            // a frame number drop-frame counting skips: the address itself is still meaningful without dropping
            result.add(new Timecode(lastHours, lastMinutes, lastSeconds, frames, framesPerSecond, false));
        }
    }

    /**
     * Returns the nominal frame rate of a sequence's timing information, the rate rounded up to a whole number of
     * frames per second, as the time codes count frames.
     *
     * @param timeScale the {@code time_scale}
     * @param ticksPerFrame the clock ticks of one frame: {@code num_units_in_tick}, times two for H.264 and for an
     * HEVC field sequence, whose ticks are field periods
     * @return the rate, from 1 to 255, or 0 when the timing information is absent or out of that range
     */
    public static int nominalRate(long timeScale, long ticksPerFrame) {
        if (timeScale <= 0 || ticksPerFrame <= 0) {
            return 0;
        }
        var rate = (timeScale + ticksPerFrame - 1) / ticksPerFrame;
        return rate > 255 ? 0 : (int) rate;
    }

    /**
     * Takes the messages of the next picture and clears them from the collector.
     *
     * @param framesPerSecond the nominal frame rate of the picture's sequence, or 0 when it has no timing
     * information
     * @return the messages
     */
    public Messages take(int framesPerSecond) {
        var times = timeCode != null ? timeCode(timeCode, framesPerSecond) : timecodes;
        var messages = hdr10Plus == null && activeFormat < 0 && barData == null && panScan == null && times.isEmpty()
                ? Messages.NONE : new Messages(hdr10Plus, activeFormat, barData, panScan, List.copyOf(times));
        clearPictureMessages();
        return messages;
    }

    /**
     * Makes this collector hold the messages and the time code state of another, for a decoder that puts a recorded
     * state back.
     *
     * @param other the collector to copy
     */
    public void copyFrom(MetadataSei other) {
        hdr10Plus = other.hdr10Plus;
        activeFormat = other.activeFormat;
        barData = other.barData;
        panScan = other.panScan;
        timeCode = other.timeCode;
        timecodes = other.timecodes;
        lastSeconds = other.lastSeconds;
        lastMinutes = other.lastMinutes;
        lastHours = other.lastHours;
    }

    /**
     * Forgets the messages of the next picture, for a picture that is not decoded.
     */
    public void clearPictureMessages() {
        hdr10Plus = null;
        activeFormat = -1;
        barData = null;
        panScan = null;
        timeCode = null;
        timecodes = List.of();
    }

    /**
     * Adds the entries {@link Output#resolve} gave to side data, keeping those it already holds (the entries of the
     * first field of a woven frame).
     *
     * @param sideData the side data
     * @param metadata the metadata side data
     * @return the side data with the metadata entries it lacked
     */
    public static FrameSideData merge(FrameSideData sideData, FrameSideData metadata) {
        if (metadata.isEmpty()) {
            return sideData;
        }
        if (sideData.isEmpty()) {
            return metadata;
        }
        var builder = sideData.toBuilder();
        if (sideData.hdr10Plus().isEmpty()) {
            metadata.hdr10Plus().ifPresent(builder::hdr10Plus);
        }
        if (sideData.dolbyVisionRpu().isEmpty()) {
            metadata.dolbyVisionRpu().ifPresent(builder::dolbyVisionRpu);
        }
        if (sideData.activeFormat().isEmpty()) {
            metadata.activeFormat().ifPresent(builder::activeFormat);
        }
        if (sideData.barData().isEmpty()) {
            metadata.barData().ifPresent(builder::barData);
        }
        if (sideData.panScan().isEmpty()) {
            metadata.panScan().ifPresent(builder::panScan);
        }
        if (sideData.timecodes().isEmpty()) {
            builder.timecodes(metadata.timecodes());
        }
        return builder.build();
    }

    /**
     * One SEI message an encoder writes.
     *
     * @param type the {@code payloadType}
     * @param payload the payload bytes
     */
    public record Payload(int type, byte[] payload) {
    }

    /**
     * Returns the SEI messages that carry the distribution metadata of a frame, in the order an encoder writes
     * them: the HDR10+ message, the active format data and the bar data as {@code user_data_registered_itu_t_t35}
     * messages (payload type 4), then, when asked, the time codes as an HEVC time code message (payload type 136,
     * H.265 D.2.27). The Dolby Vision reference processing unit is not an SEI message and is left to the encoder.
     *
     * <p>A time code is written with {@code counting_type} 4 under drop-frame counting and 0 otherwise, a full
     * timestamp, no time offset, and {@code cnt_dropped_flag} set on the first frame number after the ones
     * drop-frame counting skips.
     *
     * @param side the side data of the frame
     * @param timeCode whether to write the time codes
     * @return the messages, empty when the frame carries no such entry
     */
    public static List<Payload> payloads(FrameSideData side, boolean timeCode) {
        var result = new ArrayList<Payload>(4);
        side.hdr10Plus().ifPresent(message -> result.add(new Payload(4, message)));
        side.activeFormat().ifPresent(code -> result.add(new Payload(4, new byte[]{(byte) COUNTRY_US, 0,
                PROVIDER_ATSC, 'D', 'T', 'G', '1', 0x41, (byte) (0xF0 | code)})));
        side.barData().ifPresent(bars -> result.add(new Payload(4, barData(bars))));
        if (timeCode && !side.timecodes().isEmpty()) {
            result.add(new Payload(136, timeCode(side.timecodes())));
        }
        return result;
    }

    /**
     * Writes the ATSC {@code GA94} bar data structure of a T.35 message: user data type 6, the four flags with the
     * reserved bits set, then each bar's position behind two marker bits.
     *
     * @param bars the letterbox or pillarbox bar positions to write
     * @return the payload from {@code itu_t_t35_country_code} on
     */
    private static byte[] barData(BarData bars) {
        var positions = new OptionalInt[]{bars.topBarEnd(), bars.bottomBarStart(), bars.leftBarEnd(),
                bars.rightBarStart()};
        var out = new ByteArrayOutputStream(16);
        out.writeBytes(new byte[]{(byte) COUNTRY_US, 0, PROVIDER_ATSC, 'G', 'A', '9', '4', BAR_DATA});
        var flags = 0x0F;
        for (var i = 0; i < 4; i++) {
            if (positions[i].isPresent()) {
                flags |= 0x80 >> i;
            }
        }
        out.write(flags);
        for (var position : positions) {
            if (position.isPresent()) {
                out.write(0xC0 | position.getAsInt() >> 8);
                out.write(position.getAsInt());
            }
        }
        return out.toByteArray();
    }

    /**
     * Writes an HEVC time code message (H.265 D.2.27).
     *
     * @param timecodes the time codes, one to three
     * @return the payload
     */
    private static byte[] timeCode(List<Timecode> timecodes) {
        var bits = new MsbBitWriter(8 * timecodes.size() + 1);
        bits.write(timecodes.size(), 2);
        for (var timecode : timecodes) {
            var dropped = timecode.dropFrame() && timecode.seconds() == 0 && timecode.minutes() % 10 != 0
                    && timecode.frames() == timecode.framesPerSecond() / 15;
            // clock_timestamp_flag, units_field_based_flag 0, counting_type, full_timestamp_flag 1,
            // discontinuity_flag 0, cnt_dropped_flag
            bits.writeBit(1);
            bits.writeBit(0);
            bits.write(timecode.dropFrame() ? 4 : 0, 5);
            bits.writeBit(1);
            bits.writeBit(0);
            bits.writeBit(dropped ? 1 : 0);
            bits.write(timecode.frames(), 9);
            bits.write(timecode.seconds(), 6);
            bits.write(timecode.minutes(), 6);
            bits.write(timecode.hours(), 5);
            // time_offset_length 0
            bits.write(0, 5);
        }
        // payload_bit_equal_to_one and the zero bits up to the byte boundary (D.2.1)
        if (!bits.isByteAligned()) {
            bits.writeTrailingBits();
        }
        return bits.toByteArray();
    }

    /**
     * Resolves, for one output stream, which messages apply to each picture as it is output.
     */
    public static final class Output {
        /**
         * The pan-scan rectangle message in effect.
         */
        private final SeiPersistence<PanScanMessage> panScan = new SeiPersistence<>();

        /**
         * Constructs the state of an output stream with no message in effect.
         */
        public Output() {
        }

        /**
         * Resolves the messages that apply to a picture being output, in output order; every output picture,
         * each field of a frame included, passes here once.
         *
         * @param newSequence whether the picture starts a coded video sequence
         * @param messages the messages of the picture
         * @param dolbyVisionRpu the Dolby Vision reference processing unit of the picture, or {@code null}
         * @return side data holding only the entries that apply, to add with
         * {@link MetadataSei#merge(FrameSideData, FrameSideData)}
         */
        public FrameSideData resolve(boolean newSequence, Messages messages, byte[] dolbyVisionRpu) {
            var rectangles = panScan.resolve(newSequence, messages.panScan());
            if (messages == Messages.NONE && rectangles == null && dolbyVisionRpu == null) {
                return FrameSideData.NONE;
            }
            var builder = FrameSideData.builder();
            if (messages.hdr10Plus() != null) {
                builder.hdr10Plus(messages.hdr10Plus());
            }
            if (dolbyVisionRpu != null) {
                builder.dolbyVisionRpu(dolbyVisionRpu);
            }
            if (messages.activeFormat() >= 0) {
                builder.activeFormat(messages.activeFormat());
            }
            if (messages.barData() != null) {
                builder.barData(messages.barData());
            }
            if (rectangles != null) {
                builder.panScan(rectangles.panScan());
            }
            return builder.timecodes(messages.timecodes()).build();
        }

        /**
         * Forgets the message in effect.
         */
        /**
         * Makes this resolver hold the persisting messages of another, for a decoder that puts a recorded state back.
         *
         * @param other the resolver to copy
         */
        public void copyFrom(Output other) {
            panScan.copyFrom(other.panScan);
        }

        public void reset() {
            panScan.reset();
        }
    }
}
