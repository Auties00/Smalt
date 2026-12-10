package com.github.auties00.smalt.video.hevc.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Chromaticity;
import com.github.auties00.smalt.image.ContentLightLevel;
import com.github.auties00.smalt.image.MasteringDisplay;
import com.github.auties00.smalt.internal.caption.CcData;
import com.github.auties00.smalt.internal.sei.DisplaySei;
import com.github.auties00.smalt.internal.sei.FilmGrainParameters;
import com.github.auties00.smalt.internal.sei.MetadataSei;
import com.github.auties00.smalt.internal.sei.ViewingSei;
import com.github.auties00.smalt.video.h264.internal.H264BitReader;

import java.io.ByteArrayOutputStream;

/**
 * Collects the supplemental enhancement information messages the decoder uses (ITU-T H.265 D.2):
 * the picture timing (D.3.3), the recovery point (D.3.8), the film grain characteristics (D.3.13),
 * the frame packing arrangement (D.3.16), the display orientation (D.3.17), the decoded picture
 * hash (D.3.20), the mastering display color volume (D.3.28), the content light level information
 * (D.3.35), the alternative transfer characteristics (D.3.38), the alpha channel
 * information (F.14.2.8), the viewing messages {@link ViewingSei} collects (the ambient viewing environment,
 * content colour volume, sample aspect ratio information and omnidirectional video messages), and the messages
 * {@link MetadataSei} collects: the HDR10+, active format and bar data of the registered user data messages
 * (D.3.6), the pan-scan rectangle (D.3.4) and the time code (D.3.27).
 *
 * <p>A message too short for its syntax, or whose values are out of range, is ignored; every other
 * message is skipped.
 */
public final class HevcSei {
    /**
     * The decoded picture hash type of an MD5 hash.
     */
    public static final int HASH_MD5 = 0;

    /**
     * The decoded picture hash type of a CRC.
     */
    public static final int HASH_CRC = 1;

    /**
     * The decoded picture hash type of a checksum.
     */
    public static final int HASH_CHECKSUM = 2;

    /**
     * The mastering display of the last message that carried one, or {@code null}.
     */
    public MasteringDisplay masteringDisplay;

    /**
     * The content light level of the last message that carried one, or {@code null}.
     */
    public ContentLightLevel contentLightLevel;

    /**
     * The {@code preferred_transfer_characteristics} of the alternative transfer characteristics
     * message in effect for the coded layer-wise video sequence, or -1.
     */
    public int preferredTransfer = -1;

    /**
     * Whether an alternative transfer characteristics message arrived for the next picture.
     */
    public boolean transferPending;

    /**
     * The film grain characteristics message of the next picture, or {@code null}.
     */
    public FilmGrainParameters filmGrain;

    /**
     * The frame packing arrangement message of the next picture, or {@code null}.
     */
    public DisplaySei.FramePackingMessage framePacking;

    /**
     * The display orientation message of the next picture, or {@code null}.
     */
    public DisplaySei.OrientationMessage orientation;

    /**
     * The viewing messages of the next picture, with the ambient viewing environment in effect.
     */
    public final ViewingSei viewing = new ViewingSei();

    /**
     * The distribution metadata messages of the next picture.
     */
    public final MetadataSei metadata = new MetadataSei();

    /**
     * The {@code cc_data} constructs of the ATSC caption messages of the next picture.
     */
    public final ByteArrayOutputStream captions = new ByteArrayOutputStream();

    /**
     * The hash type of the last decoded picture hash message, or -1 when none is pending.
     */
    public int hashType = -1;

    /**
     * The hash of each color component of the last decoded picture hash message: 16 bytes for
     * MD5, the value in the first 2 (CRC) or 4 (checksum) bytes big-endian otherwise.
     */
    public final byte[][] hash = new byte[3][16];

    /**
     * Whether a recovery point message arrived for the next picture.
     */
    public boolean recoveryPoint;

    /**
     * {@code recovery_poc_cnt} of the last recovery point message, from -32768 to 32767.
     */
    public int recoveryPocCount;

    /**
     * {@code exact_match_flag} of the last recovery point message.
     */
    public boolean recoveryExactMatch;

    /**
     * The first payload byte of the last picture timing message for the next picture, whose high
     * four bits are {@code pic_struct} when the sequence's {@code frame_field_info_present_flag}
     * is set, or -1 when none arrived.
     */
    public int pictureTiming = -1;

    /**
     * The alpha channel information message in effect for the layer (F.14.2.8), or {@code null}
     * when none arrived or the last one was a cancel.
     */
    public AlphaChannel alphaChannel;

    /**
     * Whether an alpha channel information message arrived for the next picture.
     */
    public boolean alphaChannelPending;

    /**
     * The interpretation of the samples of an alpha auxiliary picture that an alpha channel
     * information message gives (F.14.3.8).
     *
     * @param useIdc {@code alpha_channel_use_idc}: 0 when the primary samples are to be multiplied
     * by the alpha, 1 when they already are (premultiplied), 2 when unspecified
     * @param bitDepth {@code alpha_channel_bit_depth_minus8 + 8}
     * @param transparent {@code alpha_transparent_value}
     * @param opaque {@code alpha_opaque_value}
     * @param increment {@code alpha_channel_incr_flag}
     * @param clip {@code alpha_channel_clip_flag}
     * @param clipType {@code alpha_channel_clip_type_flag}
     */
    public record AlphaChannel(int useIdc, int bitDepth, int transparent, int opaque, boolean increment, boolean clip,
                               boolean clipType) {
        /**
         * Returns the interpretation sample value of a decoded alpha sample, after the increment
         * and the clipping the message asks for.
         *
         * @param sample the decoded sample
         * @return the interpretation value
         */
        public int interpret(int sample) {
            var low = Math.min(transparent, opaque);
            var high = Math.max(transparent, opaque);
            var value = sample;
            if (increment && value > low) {
                value++;
            }
            if (clip) {
                if (!clipType) {
                    value = value > (opaque + transparent) / 2 ? high : low;
                } else if (value > high) {
                    value = high;
                } else if (value <= low) {
                    value = low;
                }
            }
            return value;
        }
    }

    /**
     * The reader of message payloads coded with Exp-Golomb codes.
     */
    private final H264BitReader payloadReader = new H264BitReader();

    /**
     * Constructs an empty collector.
     */
    public HevcSei() {
    }

    /**
     * Parses the messages of an SEI RBSP.
     *
     * @param rbsp the unescaped payload buffer
     * @param offset the index of the first byte after the NAL unit header
     * @param end the index one past the last payload byte
     * @param suffix whether the NAL unit is a suffix SEI NAL unit
     * @param components the number of color components of the active sequence, 1 or 3, which sizes
     * the decoded picture hash
     */
    public void parse(byte[] rbsp, int offset, int end, boolean suffix, int components) {
        var position = offset;
        while (position < end - 1) {
            var payloadType = 0;
            while (position < end && (rbsp[position] & 0xFF) == 0xFF) {
                payloadType += 255;
                position++;
            }
            if (position >= end) {
                return;
            }
            payloadType += rbsp[position++] & 0xFF;
            var payloadSize = 0;
            while (position < end && (rbsp[position] & 0xFF) == 0xFF) {
                payloadSize += 255;
                position++;
            }
            if (position >= end) {
                return;
            }
            payloadSize += rbsp[position++] & 0xFF;
            if (payloadSize > end - position) {
                return;
            }
            if (suffix) {
                if (payloadType == 132) {
                    parseHash(rbsp, position, payloadSize, components);
                }
            } else {
                switch (payloadType) {
                    case 1 -> {
                        if (payloadSize >= 1) {
                            pictureTiming = rbsp[position] & 0xFF;
                        }
                    }
                    case 2 -> {
                        payloadReader.init(rbsp, position, payloadSize);
                        metadata.parsePanScan(payloadReader, true);
                    }
                    case 4 -> {
                        CcData.t35(rbsp, position, position + payloadSize, captions);
                        metadata.parseT35(rbsp, position, position + payloadSize);
                    }
                    case 6 -> parseRecoveryPoint(rbsp, position, payloadSize);
                    case 19 -> {
                        payloadReader.init(rbsp, position, payloadSize);
                        var message = FilmGrainParameters.parse(payloadReader, true);
                        if (message != null) {
                            filmGrain = message;
                        }
                    }
                    case 45 -> {
                        payloadReader.init(rbsp, position, payloadSize);
                        var message = DisplaySei.framePacking(payloadReader, true);
                        if (message != null) {
                            framePacking = message;
                        }
                    }
                    case 47 -> {
                        payloadReader.init(rbsp, position, payloadSize);
                        var message = DisplaySei.displayOrientation(payloadReader, true);
                        if (message != null) {
                            orientation = message;
                        }
                    }
                    case 132 -> parseHash(rbsp, position, payloadSize, components);
                    case 137 -> {
                        if (payloadSize >= 24) {
                            masteringDisplay = parseMasteringDisplay(rbsp, position);
                        }
                    }
                    case 144 -> {
                        if (payloadSize >= 4) {
                            contentLightLevel = new ContentLightLevel(u16(rbsp, position), u16(rbsp, position + 2));
                        }
                    }
                    case 147 -> {
                        if (payloadSize >= 1) {
                            preferredTransfer = rbsp[position] & 0xFF;
                            transferPending = true;
                        }
                    }
                    case 136 -> metadata.parseTimeCode(rbsp, position, payloadSize);
                    case 165 -> parseAlphaChannel(rbsp, position, payloadSize);
                    default -> {
                        payloadReader.init(rbsp, position, payloadSize);
                        viewing.parse(payloadType, payloadReader);
                    }
                }
            }
            position += payloadSize;
        }
    }

    /**
     * Parses a recovery point message: {@code recovery_poc_cnt se(v)}, {@code exact_match_flag}
     * and {@code broken_link_flag}.
     *
     * @param rbsp the payload buffer, followed by at least {@link H264BitReader#PADDING} bytes
     * @param position the index of the message payload
     * @param size the message payload size
     */
    private void parseRecoveryPoint(byte[] rbsp, int position, int size) {
        if (size < 1) {
            return;
        }
        payloadReader.init(rbsp, position, size);
        try {
            var count = payloadReader.readSe();
            var exact = payloadReader.readFlag();
            payloadReader.readFlag();
            if (payloadReader.overrun() || count < -32768 || count > 32767) {
                return;
            }
            recoveryPocCount = count;
            recoveryExactMatch = exact;
            recoveryPoint = true;
        } catch (MediaException ignored) {
            // an invalid Exp-Golomb code makes the message unusable, not the stream
        }
    }

    /**
     * Parses an alpha channel information message (F.14.2.8).
     *
     * @param rbsp the payload buffer, followed by at least {@link H264BitReader#PADDING} bytes
     * @param position the index of the message payload
     * @param size the message payload size
     */
    private void parseAlphaChannel(byte[] rbsp, int position, int size) {
        if (size < 1) {
            return;
        }
        payloadReader.init(rbsp, position, size);
        if (payloadReader.readFlag()) {
            alphaChannel = null;
            alphaChannelPending = true;
            return;
        }
        var use = payloadReader.readBits(3);
        var depth = payloadReader.readBits(3) + 8;
        var transparent = payloadReader.readBits(depth + 1);
        var opaque = payloadReader.readBits(depth + 1);
        var increment = payloadReader.readFlag();
        var clip = payloadReader.readFlag();
        var clipType = clip && payloadReader.readFlag();
        if (payloadReader.overrun() || depth > 15) {
            return;
        }
        alphaChannel = new AlphaChannel(use, depth, transparent, opaque, increment, clip, clipType);
        alphaChannelPending = true;
    }

    /**
     * Forgets the messages that apply only to the next picture: the recovery point, the picture
     * timing, the film grain characteristics, the frame packing arrangement, the display
     * orientation, the caption data, the viewing messages other than the ambient viewing
     * environment and the distribution metadata messages.
     */
    public void clearPictureMessages() {
        captions.reset();
        viewing.clearPictureMessages();
        metadata.clearPictureMessages();
        recoveryPoint = false;
        alphaChannelPending = false;
        pictureTiming = -1;
        transferPending = false;
        filmGrain = null;
        framePacking = null;
        orientation = null;
    }

    /**
     * Parses a decoded picture hash message.
     *
     * @param rbsp the payload buffer
     * @param position the index of the message payload
     * @param size the message payload size
     * @param components the number of color components
     */
    private void parseHash(byte[] rbsp, int position, int size, int components) {
        var type = rbsp[position] & 0xFF;
        var length = switch (type) {
            case HASH_MD5 -> 16;
            case HASH_CRC -> 2;
            case HASH_CHECKSUM -> 4;
            default -> -1;
        };
        if (length < 0 || size < 1 + length * components) {
            return;
        }
        for (var c = 0; c < components; c++) {
            System.arraycopy(rbsp, position + 1 + c * length, hash[c], 0, length);
        }
        hashType = type;
    }

    /**
     * Parses the payload of a mastering display color volume message, whose primaries are stored
     * in the order green, blue, red, in units of 0.00002, and whose luminances are in units of
     * 0.0001 candelas per square meter.
     *
     * @param rbsp the payload buffer
     * @param position the index of the message payload
     * @return the mastering display
     */
    private static MasteringDisplay parseMasteringDisplay(byte[] rbsp, int position) {
        var green = new Chromaticity(u16(rbsp, position) * 0.00002, u16(rbsp, position + 2) * 0.00002);
        var blue = new Chromaticity(u16(rbsp, position + 4) * 0.00002, u16(rbsp, position + 6) * 0.00002);
        var red = new Chromaticity(u16(rbsp, position + 8) * 0.00002, u16(rbsp, position + 10) * 0.00002);
        var white = new Chromaticity(u16(rbsp, position + 12) * 0.00002, u16(rbsp, position + 14) * 0.00002);
        var max = u32(rbsp, position + 16) * 0.0001;
        var min = u32(rbsp, position + 20) * 0.0001;
        return new MasteringDisplay(red, green, blue, white, max, min);
    }

    /**
     * Reads a big-endian unsigned 16-bit value.
     *
     * @param data the buffer
     * @param position the index of the first byte
     * @return the value
     */
    private static int u16(byte[] data, int position) {
        return ((data[position] & 0xFF) << 8) | (data[position + 1] & 0xFF);
    }

    /**
     * Reads a big-endian unsigned 32-bit value.
     *
     * @param data the buffer
     * @param position the index of the first byte
     * @return the value
     */
    private static long u32(byte[] data, int position) {
        return ((long) u16(data, position) << 16) | u16(data, position + 2);
    }
}
