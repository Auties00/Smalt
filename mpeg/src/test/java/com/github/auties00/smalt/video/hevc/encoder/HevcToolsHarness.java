package com.github.auties00.smalt.video.hevc.encoder;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.nal.NalUnits;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.video.VideoFrame;
import com.github.auties00.smalt.video.h264.internal.H264BitReader;
import com.github.auties00.smalt.video.hevc.internal.HevcNal;
import com.github.auties00.smalt.video.hevc.internal.HevcPps;
import com.github.auties00.smalt.video.hevc.internal.HevcSliceHeader;
import com.github.auties00.smalt.video.hevc.internal.HevcSps;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Helpers of the tests of the HEVC encoder's coding tools and stream tools: the NAL units of a byte stream, the
 * parameter sets and slice segment headers as Smalt's decoder parses them, and the three-way decode of a stream by
 * Smalt's decoder, ffmpeg and the HM reference decoder, which must agree sample for sample and verify every decoded
 * picture hash.
 */
final class HevcToolsHarness {
    private HevcToolsHarness() {
        throw new AssertionError();
    }

    /** A NAL unit of a byte stream: its bytes, the two-byte header included. */
    record Unit(byte[] data) {
        int type() {
            return (data[0] >> 1) & 0x3F;
        }

        int temporalId() {
            return (data[1] & 7) - 1;
        }

        boolean vcl() {
            return type() < 32;
        }

        /** {@return the raw byte sequence payload, without the header and the emulation prevention} */
        byte[] rbsp() {
            return NalUnits.unescape(data, 2, data.length - 2);
        }

        /** {@return a reader of the raw byte sequence payload} */
        H264BitReader reader() {
            var rbsp = rbsp();
            var reader = new H264BitReader();
            reader.init(Arrays.copyOf(rbsp, rbsp.length + H264BitReader.PADDING), 0, rbsp.length);
            return reader;
        }
    }

    /** Splits an Annex B byte stream into its NAL units. */
    static List<Unit> units(byte[] stream) {
        var units = new ArrayList<Unit>();
        var start = -1;
        for (var i = 0; i + 3 <= stream.length; i++) {
            if (stream[i] == 0 && stream[i + 1] == 0 && stream[i + 2] == 1) {
                if (start >= 0) {
                    var end = i;
                    while (end > start && stream[end - 1] == 0) {
                        end--;
                    }
                    units.add(new Unit(Arrays.copyOfRange(stream, start, end)));
                }
                start = i + 3;
                i += 2;
            }
        }
        if (start >= 0) {
            units.add(new Unit(Arrays.copyOfRange(stream, start, stream.length)));
        }
        return units;
    }

    /** Joins NAL units into an Annex B byte stream with four-byte start codes. */
    static byte[] join(List<Unit> units) {
        var out = new ByteArrayOutputStream();
        for (var unit : units) {
            out.writeBytes(new byte[]{0, 0, 0, 1});
            out.writeBytes(unit.data());
        }
        return out.toByteArray();
    }

    /** The parameter sets and slice segment headers of a stream, as Smalt's decoder parses them. */
    record Parsed(HevcSps sps, HevcPps pps, List<HevcSliceHeader> slices, List<Unit> sliceUnits) {
    }

    /** Parses the parameter sets and every slice segment header of an Annex B stream. */
    static Parsed parse(byte[] annexB) {
        var spsTable = new HevcSps[16];
        var ppsTable = new HevcPps[64];
        HevcSps sps = null;
        HevcPps pps = null;
        var slices = new ArrayList<HevcSliceHeader>();
        var sliceUnits = new ArrayList<Unit>();
        try {
            for (var unit : units(annexB)) {
                var type = unit.type();
                if (type == HevcNal.SPS) {
                    sps = HevcSps.parse(unit.reader());
                    spsTable[sps.id] = sps;
                } else if (type == HevcNal.PPS) {
                    pps = HevcPps.parse(unit.reader());
                    pps.activate(spsTable[pps.spsId]);
                    ppsTable[pps.id] = pps;
                } else if (unit.vcl()) {
                    slices.add(HevcSliceHeader.parse(unit.reader(), type, unit.temporalId(), ppsTable, spsTable, null));
                    sliceUnits.add(unit);
                }
            }
        } catch (MediaException exception) {
            fail("the stream does not parse", exception);
        }
        return new Parsed(sps, pps, slices, sliceUnits);
    }

    /**
     * Decodes a stream with Smalt's decoder on one and on four threads, ffmpeg's decoder (also in slice threading
     * mode, which starts the substreams at the entry points) and the HM reference decoder, and checks that every
     * decoder verifies the MD5 hashes of every picture and outputs the same samples.
     *
     * @param name the name of the work files
     * @param encoded the stream, whose pictures carry MD5 hashes
     * @param pixelFormat ffmpeg's name of the stream's sample format
     * @param pictures the number of pictures the stream holds
     * @return Smalt's decode
     */
    static List<VideoFrame> decodeEverywhere(String name, HevcEncoderHarness.Encoded encoded, String pixelFormat,
                                             int pictures) throws Exception {
        var decoded = HevcEncoderHarness.decode(encoded);
        assertEquals(pictures, decoded.size(), name + ": Smalt's decoded pictures");
        var raw = HevcEncoderHarness.raw(decoded);
        assertArrayEquals(raw, HevcEncoderHarness.raw(HevcEncoderHarness.decode(encoded, 4)),
                name + ": Smalt's decoder on four threads");
        var annexB = encoded.annexB();
        assertArrayEquals(raw, HevcEncoderHarness.ffmpeg(name, annexB, pixelFormat), name + ": ffmpeg");
        assertArrayEquals(raw, HevcEncoderHarness.ffmpegWavefront(name + "-threads", annexB, pixelFormat),
                name + ": ffmpeg slice threading");
        assertArrayEquals(raw, hm(name, annexB, pictures), name + ": HM");
        return decoded;
    }

    /**
     * Decodes a stream with Smalt's decoder on one and on four threads and the HM reference decoder, and checks that
     * both verify the MD5 hashes of every picture and output the same samples; for the streams ffmpeg decodes
     * wrongly.
     *
     * @param name the name of the work files
     * @param encoded the stream, whose pictures carry MD5 hashes
     * @param pictures the number of pictures the stream holds
     * @return Smalt's decode
     */
    static List<VideoFrame> decodeSmaltAndHm(String name, HevcEncoderHarness.Encoded encoded, int pictures)
            throws Exception {
        var decoded = HevcEncoderHarness.decode(encoded);
        assertEquals(pictures, decoded.size(), name + ": Smalt's decoded pictures");
        var raw = HevcEncoderHarness.raw(decoded);
        assertArrayEquals(raw, HevcEncoderHarness.raw(HevcEncoderHarness.decode(encoded, 4)),
                name + ": Smalt's decoder on four threads");
        assertArrayEquals(raw, hm(name, encoded.annexB(), pictures), name + ": HM");
        return decoded;
    }

    /**
     * Decodes a stream with the HM reference decoder, checking that it verifies the MD5 hash of every picture.
     *
     * @param name the name of the work files
     * @param annexB the stream
     * @param pictures the number of pictures whose hashes must verify
     * @return the decoded samples in output order
     */
    static byte[] hm(String name, byte[] annexB, int pictures) {
        Oracle.assume(Oracle.Tool.HMDEC);
        var stream = HevcEncoderHarness.write(name + ".hevc", annexB);
        var output = stream.resolveSibling(name + ".yuv");
        var result = Oracle.execute(Oracle.find(Oracle.Tool.HMDEC).orElseThrow(), Duration.ofMinutes(5), null,
                List.of("-b", stream.toString(), "-o", output.toString(), "-d", "0"));
        var log = new String(result.stdout(), StandardCharsets.UTF_8);
        assertEquals(0, result.exitCode(), name + ": TAppDecoder failed: " + log + result.stderr());
        assertFalse(log.contains("ERROR"), name + ": " + log);
        // TAppDecoder logs one "POC ..." line per picture, ending in "[MD5:<hashes>,(OK)]" when the hashes verify
        var verified = log.lines().filter(line -> line.startsWith("POC") && line.contains(",(OK)]")).count();
        assertEquals(pictures, verified, name + ": verified hashes in " + log);
        try {
            return Files.readAllBytes(output);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}
