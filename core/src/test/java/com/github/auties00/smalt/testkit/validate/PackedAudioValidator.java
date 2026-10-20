package com.github.auties00.smalt.testkit.validate;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Validates an HLS packed audio segment (RFC 8216 clause 3.4), written here from the RFC, ISO/IEC 14496-3 clause
 * 1.A.3 (ADTS), ISO/IEC 11172-3 and 13818-3 (MPEG audio) and ATSC A/52 (AC-3 and E-AC-3): the segment must open
 * with an ID3 tag holding the {@code PRIV} frame of {@code com.apple.streaming.transportStreamTimestamp}, whose
 * payload is the 33-bit MPEG-2 timestamp of the first frame as an eight-octet big-endian number with the upper 31
 * bits zero, followed by whole frames of one codec and nothing else. The frames' headers are read only, so that
 * the frames of a SAMPLE-AES segment, whose headers stay clear, are validated too.
 */
public final class PackedAudioValidator {
    private static final byte[] OWNER = "com.apple.streaming.transportStreamTimestamp\0"
            .getBytes(StandardCharsets.ISO_8859_1);

    private static final int[] AAC_RATES = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000,
            11025, 8000, 7350};

    private static final int[][] MPEG_RATES = {{11025, 12000, 8000}, {0, 0, 0}, {22050, 24000, 16000},
            {44100, 48000, 32000}};

    private static final int[] AC3_RATES = {48000, 44100, 32000};

    private static final int[] EAC3_BLOCKS = {1, 2, 3, 6};

    private PackedAudioValidator() {
    }

    /**
     * What validation learned of a segment.
     *
     * @param timestamp the 90 kHz timestamp of its first frame, or -1 when the tag holds none
     * @param seconds the duration of its frames
     * @param codecs the codecs parameter of its codec, or empty
     */
    public record Summary(long timestamp, double seconds, String codecs) {
    }

    /**
     * {@return whether a segment opens with an ID3 tag, as packed audio does}
     *
     * @param data the segment
     */
    public static boolean isPackedAudio(byte[] data) {
        return data.length >= 10 && data[0] == 'I' && data[1] == 'D' && data[2] == '3';
    }

    /**
     * Validates a segment.
     *
     * @param data the segment, decrypted when encrypted whole
     * @param findings receives the problems
     * @return what validation learned of it
     */
    public static Summary validate(byte[] data, Findings findings) {
        if (!isPackedAudio(data)) {
            findings.add("@0", "a packed audio segment that does not open with an ID3 tag");
            return new Summary(-1, 0, "");
        }
        var version = data[3];
        findings.require(version == 3 || version == 4, "ID3", "ID3v2." + version + ", not 2.3 or 2.4");
        var size = synchsafe(data, 6);
        var end = 10L + size + ((data[5] & 0x10) != 0 ? 10 : 0);
        if (end > data.length) {
            findings.add("ID3", "a tag of " + end + " bytes in a segment of " + data.length);
            return new Summary(-1, 0, "");
        }
        var timestamp = timestamp(data, size, version == 4, findings);
        return frames(data, (int) end, timestamp, findings);
    }

    private static long timestamp(byte[] data, int size, boolean synchsafe, Findings findings) {
        for (var at = 10; at + 10 <= 10 + size; ) {
            if (data[at] == 0) {
                break;
            }
            var length = synchsafe ? synchsafe(data, at + 4) : (data[at + 4] & 0xFF) << 24 | (data[at + 5] & 0xFF) << 16
                    | (data[at + 6] & 0xFF) << 8 | data[at + 7] & 0xFF;
            var body = at + 10;
            if (length < 0 || body + length > 10 + size) {
                findings.add("ID3 @" + at, "a frame that runs past the tag");
                break;
            }
            if (data[at] == 'P' && data[at + 1] == 'R' && data[at + 2] == 'I' && data[at + 3] == 'V'
                    && length >= OWNER.length && Arrays.equals(data, body, body + OWNER.length, OWNER, 0,
                    OWNER.length)) {
                findings.require(length == OWNER.length + 8, "ID3 PRIV", "a timestamp of " + (length - OWNER.length)
                        + " octets, not eight");
                var value = 0L;
                for (var index = body + OWNER.length; index < body + length; index++) {
                    value = value << 8 | data[index] & 0xFF;
                }
                findings.require(value >>> 33 == 0, "ID3 PRIV", "a timestamp with bits above the 33 set");
                return value;
            }
            at = body + length;
        }
        findings.add("ID3", "no com.apple.streaming.transportStreamTimestamp PRIV frame");
        return -1;
    }

    private static Summary frames(byte[] data, int start, long timestamp, Findings findings) {
        var seconds = 0.0;
        String codecs = null;
        var position = start;
        while (position < data.length) {
            var where = "@" + position;
            if (data.length - position < 7) {
                findings.add(where, "trailing bytes that are no frame");
                break;
            }
            int length;
            double duration;
            String codec;
            var b1 = data[position + 1] & 0xFF;
            if ((data[position] & 0xFF) == 0xFF && (b1 & 0xF6) == 0xF0) {
                length = (data[position + 3] & 0x03) << 11 | (data[position + 4] & 0xFF) << 3
                        | (data[position + 5] & 0xFF) >>> 5;
                var index = (data[position + 2] & 0x3C) >>> 2;
                var header = (b1 & 1) != 0 ? 7 : 9;
                if (index >= AAC_RATES.length || length < header) {
                    findings.add(where, "an ADTS header of frequency index " + index + " and length " + length);
                    break;
                }
                duration = 1024.0 * ((data[position + 6] & 0x03) + 1) / AAC_RATES[index];
                codec = "mp4a.40." + (((data[position + 2] & 0xFF) >>> 6) + 1);
            } else if ((data[position] & 0xFF) == 0xFF && (b1 & 0xE0) == 0xE0) {
                var versionId = (b1 >>> 3) & 3;
                var layer = (b1 >>> 1) & 3;
                var bitrateIndex = (data[position + 2] & 0xFF) >>> 4;
                var rateIndex = (data[position + 2] >>> 2) & 3;
                if (versionId == 1 || layer != 1 || bitrateIndex == 0 || bitrateIndex == 15 || rateIndex == 3) {
                    findings.add(where, "an MPEG audio header that is not a Layer III frame of a known size");
                    break;
                }
                var rate = MPEG_RATES[versionId][rateIndex];
                var kbps = mp3Bitrate(versionId == 3, bitrateIndex);
                var samples = versionId == 3 ? 1152 : 576;
                length = samples / 8 * kbps * 1000 / rate + ((data[position + 2] >>> 1) & 1);
                duration = (double) samples / rate;
                codec = "mp4a.40.34";
            } else if (data[position] == 0x0B && (data[position + 1] & 0xFF) == 0x77) {
                var bsid = (data[position + 5] & 0xFF) >>> 3;
                if (bsid <= 10) {
                    var fscod = (data[position + 4] & 0xFF) >>> 6;
                    var frmsizecod = data[position + 4] & 0x3F;
                    if (fscod == 3 || frmsizecod >= 38) {
                        findings.add(where, "an AC-3 header of fscod " + fscod + " and frmsizecod " + frmsizecod);
                        break;
                    }
                    length = ac3Words(frmsizecod, fscod) * 2;
                    duration = 1536.0 / AC3_RATES[fscod];
                    codec = "ac-3";
                } else if (bsid <= 16) {
                    length = ((((data[position + 2] & 0x07) << 8) | (data[position + 3] & 0xFF)) + 1) * 2;
                    var fscod = (data[position + 4] & 0xFF) >>> 6;
                    var blocks = fscod == 3 ? 6 : EAC3_BLOCKS[(data[position + 4] >>> 4) & 3];
                    var rate = fscod == 3 ? AC3_RATES[(data[position + 4] >>> 4) & 3] / 2 : AC3_RATES[fscod];
                    var independentZero = ((data[position + 2] & 0xFF) >>> 6) != 1
                            && ((data[position + 2] >>> 3) & 7) == 0;
                    // a frame is an independent syncframe of substream zero and the syncframes after it
                    duration = independentZero ? 256.0 * blocks / rate : 0;
                    codec = "ec-3";
                } else {
                    findings.add(where, "an AC-3 syncframe of bsid " + bsid);
                    break;
                }
            } else {
                findings.add(where, "bytes that start no ADTS, MPEG audio, AC-3 or E-AC-3 frame");
                break;
            }
            if (codecs != null && !codecs.equals(codec) && !(codecs.equals("ec-3") && codec.equals("ac-3"))) {
                findings.add(where, "a " + codec + " frame among " + codecs + " frames");
            }
            if (codecs == null) {
                codecs = codec;
            }
            if (position + length > data.length) {
                findings.add(where, "a frame of " + length + " bytes cut by the end of the segment");
                break;
            }
            seconds += duration;
            position += length;
        }
        findings.require(codecs != null, "/", "no frame after the ID3 tag");
        return new Summary(timestamp, seconds, codecs == null ? "" : codecs);
    }

    private static int mp3Bitrate(boolean mpeg1, int index) {
        int[] mpeg1Rates = {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320};
        int[] mpeg2Rates = {0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160};
        return mpeg1 ? mpeg1Rates[index] : mpeg2Rates[index];
    }

    private static int ac3Words(int frmsizecod, int fscod) {
        int[] kbps = {32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 448, 512, 576, 640};
        var rate = kbps[frmsizecod / 2];
        return switch (fscod) {
            case 0 -> rate * 2;
            case 1 -> rate * 1000 * 1536 / 44100 / 16 + (frmsizecod & 1);
            default -> rate * 3;
        };
    }

    private static int synchsafe(byte[] data, int offset) {
        return (data[offset] & 0x7F) << 21 | (data[offset + 1] & 0x7F) << 14 | (data[offset + 2] & 0x7F) << 7
                | data[offset + 3] & 0x7F;
    }
}
