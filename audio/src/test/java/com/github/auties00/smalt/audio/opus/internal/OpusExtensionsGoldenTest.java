package com.github.auties00.smalt.audio.opus.internal;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks the padding extensions of libopus 1.6.1 (the extension writer with its "Repeat These Extensions" coding, the
 * parser, the counter, the iterator on damaged areas) and the repacketizer that carries them through a merge against
 * libopus itself. Each case draws its extensions, padding, damage and packets from a seeded xorshift32 generator as
 * {@code tools/testdata/opus-oracle/ext.c} does, and must print the line that harness printed ({@code ext 500} of the
 * plain 1.6.1 build of {@code build.py}, stored in {@code ext-goldens.txt}).
 */
class OpusExtensionsGoldenTest {
    private static final int MAX_EXT = 400;
    private static final long FNV_OFFSET = 0xcbf29ce484222325L;
    private static final long FNV_PRIME = 0x100000001b3L;

    static Stream<String> goldens() {
        try (var in = OpusExtensionsGoldenTest.class.getResourceAsStream("ext-goldens.txt")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .filter(line -> !line.isBlank())
                    .toList().stream();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("goldens")
    @DisplayName("writes, parses, iterates and merges padding extensions as libopus 1.6.1 does")
    void matchesLibopus(String golden) {
        var c = Integer.parseInt(golden.substring(0, golden.indexOf(' ')));
        assertEquals(golden, new Case(c).run());
    }

    /** One case of {@code ext.c}, with its generator and the extension lists it draws. */
    private static final class Case {
        private final int index;
        private int state;
        private final byte[][] buffers = new byte[MAX_EXT][];
        private final int[] ids = new int[MAX_EXT];
        private final int[] frames = new int[MAX_EXT];
        private final int[] offsets = new int[MAX_EXT];
        private final int[] lengths = new int[MAX_EXT];
        private final byte[][] buffers2 = new byte[MAX_EXT][];
        private final int[] ids2 = new int[MAX_EXT];
        private final int[] frames2 = new int[MAX_EXT];
        private final int[] offsets2 = new int[MAX_EXT];
        private final int[] lengths2 = new int[MAX_EXT];

        Case(int index) {
            this.index = index;
            this.state = index + 1;
        }

        private int next() {
            state ^= state << 13;
            state ^= state >>> 17;
            state ^= state << 5;
            return state;
        }

        private int below(int n) {
            return Integer.remainderUnsigned(next(), n);
        }

        private int randomId() {
            return below(2) != 0 ? 3 + below(29) : 32 + below(96);
        }

        private void draw(byte[][] bufs, int[] idArray, int[] frameArray, int[] lengthArray, int n, int id, int frame,
                          int len) {
            if (len < 0) {
                len = id < 32 ? below(2) : below(below(4) == 0 ? 700 : 40);
            }
            var payload = new byte[len];
            for (var i = 0; i < len; i++) {
                payload[i] = (byte) next();
            }
            bufs[n] = payload;
            idArray[n] = id;
            frameArray[n] = frame;
            lengthArray[n] = len;
        }

        private int drawList(byte[][] bufs, int[] idArray, int[] frameArray, int[] lengthArray, int nbFrames) {
            var mode = below(3);
            var n = 0;
            if (mode == 0) {
                var count = below(12);
                var drawn = new int[count];
                for (var i = 0; i < count; i++) {
                    drawn[i] = below(nbFrames);
                }
                Arrays.sort(drawn);
                for (var i = 0; i < count; i++) {
                    draw(bufs, idArray, frameArray, lengthArray, n, randomId(), drawn[i], -1);
                    n++;
                }
            } else {
                var k = 1 + below(4);
                var templateIds = new int[4];
                var templateLengths = new int[4];
                var extraEvery = mode == 2 ? 2 + below(4) : 0;
                var skipFrom = below(4) == 0 ? below(nbFrames) : nbFrames;
                for (var i = 0; i < k; i++) {
                    templateIds[i] = randomId();
                    templateLengths[i] = templateIds[i] < 32 ? below(2) : -1;
                }
                for (var f = 0; f < nbFrames && n + k + 1 < MAX_EXT; f++) {
                    var kept = f >= skipFrom ? below(k + 1) : k;
                    for (var i = 0; i < kept; i++) {
                        draw(bufs, idArray, frameArray, lengthArray, n, templateIds[i], f, templateLengths[i]);
                        n++;
                    }
                    if (extraEvery != 0 && f % extraEvery == 0) {
                        draw(bufs, idArray, frameArray, lengthArray, n, randomId(), f, -1);
                        n++;
                    }
                }
            }
            return n;
        }

        private byte[] packet(int nbFrames, byte[] area, int areaLen) {
            var size = 1 + below(9);
            var out = new byte[2 + areaLen / 254 + 1 + nbFrames * size + areaLen];
            var pos = 0;
            out[pos++] = (byte) ((16 << 3) | 3);
            out[pos++] = (byte) (nbFrames | (areaLen > 0 ? 0x40 : 0));
            if (areaLen > 0) {
                var left = areaLen;
                while (left >= 255) {
                    out[pos++] = (byte) 255;
                    left -= 254;
                }
                out[pos++] = (byte) left;
            }
            for (var i = 0; i < nbFrames * size; i++) {
                out[pos++] = (byte) next();
            }
            System.arraycopy(area, 0, out, pos, areaLen);
            return Arrays.copyOf(out, pos + areaLen);
        }

        private static long hashBytes(long h, byte[] data, int offset, int len) {
            for (var i = 0; i < len; i++) {
                h ^= data[offset + i] & 0xFF;
                h *= FNV_PRIME;
            }
            return h;
        }

        private static long hashInt(long h, int v) {
            for (var shift = 0; shift < 32; shift += 8) {
                h ^= (v >>> shift) & 0xFF;
                h *= FNV_PRIME;
            }
            return h;
        }

        private static long hashExt(long h, int id, int frame, int offset, int length) {
            return hashInt(hashInt(hashInt(hashInt(h, id), frame), offset), length);
        }

        String run() {
            var nbFrames = 1 + below(48);
            var n = drawList(buffers, ids, frames, lengths, nbFrames);
            var len = OpusExtensions.generate(null, 0, 1 << 17, buffers, ids, frames, offsets, lengths, n, nbFrames,
                    false);
            var padded = len < 0 ? len : len + below(20);
            var area = new byte[Math.max(padded, 0)];
            var areaHash = FNV_OFFSET;
            if (len >= 0) {
                OpusExtensions.generate(area, 0, padded, buffers, ids, frames, offsets, lengths, n, nbFrames, true);
                areaHash = hashBytes(areaHash, area, 0, padded);
            }
            var parseHash = FNV_OFFSET;
            var parseRet = 0;
            var nbParsed = 0;
            var parsedIds = new int[MAX_EXT];
            var parsedFrames = new int[MAX_EXT];
            var parsedOffsets = new int[MAX_EXT];
            var parsedLengths = new int[MAX_EXT];
            if (len >= 0) {
                var ret = OpusExtensions.parse(area, 0, padded, nbFrames, parsedIds, parsedFrames, parsedOffsets,
                        parsedLengths, 0, MAX_EXT);
                if (ret < 0) {
                    parseRet = ret;
                } else {
                    nbParsed = ret;
                }
            }
            parseHash = hashInt(parseHash, nbParsed);
            for (var i = 0; i < nbParsed; i++) {
                parseHash = hashExt(parseHash, parsedIds[i], parsedFrames[i], parsedOffsets[i], parsedLengths[i]);
            }
            var count = len < 0 ? 0 : OpusExtensions.count(area, 0, padded, nbFrames);
            if (len < 0) {
                padded = 0;
            }
            var mutated = area.clone();
            var flips = padded > 0 ? below(3) : 0;
            for (var i = 0; i < flips; i++) {
                var at = below(padded);
                mutated[at] = (byte) next();
            }
            var iterator = new OpusExtensions.Iterator();
            iterator.init(mutated, 0, padded, nbFrames);
            var ext = new OpusExtensions.Extension();
            var returned = 0;
            var iterHash = FNV_OFFSET;
            int last;
            while ((last = iterator.next(ext)) > 0) {
                iterHash = hashExt(iterHash, ext.id, ext.frame, ext.offset, ext.length);
                returned++;
            }
            var nbFrames2 = 1 + below(4);
            var n2 = drawList(buffers2, ids2, frames2, lengths2, nbFrames2);
            var area2 = new byte[1 << 17];
            var len2 = OpusExtensions.generate(area2, 0, area2.length, buffers2, ids2, frames2, offsets2, lengths2,
                    n2, nbFrames2, false);
            var mergeRet = 0;
            var mergeHash = FNV_OFFSET;
            if (len >= 0 && len2 >= 0 && nbFrames + nbFrames2 <= 48) {
                var packet1 = packet(nbFrames, area, padded);
                var packet2 = packet(nbFrames2, area2, len2);
                var repacketizer = new Repacketizer();
                mergeRet = repacketizer.cat(packet1, 0, packet1.length);
                if (mergeRet == OpusDefines.OPUS_OK) {
                    mergeRet = repacketizer.cat(packet2, 0, packet2.length);
                }
                if (mergeRet == OpusDefines.OPUS_OK) {
                    var merged = new byte[1 << 19];
                    mergeRet = repacketizer.outRange(0, repacketizer.nbFrames(), merged, 0, merged.length, false);
                    if (mergeRet > 0) {
                        mergeHash = hashBytes(mergeHash, merged, 0, mergeRet);
                    }
                }
            }
            return String.format("%d %d %d %d %016x %d %016x %d %d %d %016x %d %016x", index, nbFrames, n, len,
                    areaHash, parseRet, parseHash, count, last, returned, iterHash, mergeRet, mergeHash);
        }
    }
}
