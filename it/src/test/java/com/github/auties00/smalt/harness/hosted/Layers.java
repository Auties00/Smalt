package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.video.av1.internal.Av1Context;
import com.github.auties00.smalt.video.av1.internal.Av1Picture;
import com.github.auties00.smalt.video.av1.internal.SequenceHeader;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/**
 * The pictures of every layer of an AV1 stream, as the checksums of Argon Design cover them ({@code aomdec --rawvideo --all-layers}). A reader shows
 * the highest layer of a moment alone, so the decoder is asked itself, as {@code Av1ArgonTest} asks it.
 *
 * @param whole the checksum of all of them
 * @param pictures the checksum of each
 */
record Layers(String whole, List<String> pictures) {
    /** The type of a temporal delimiter. */
    private static final int DELIMITER = 2;

    static Layers of(byte[] stream, boolean annexB) throws MediaException, InterruptedException {
        var context = new Av1Context(MediaLimits.builder().maxDimension(1 << 16).maxPixels(1L << 32).build());
        context.annexB(annexB);
        context.operatingPoint(0);
        context.allLayers(true);
        context.filmGrain(true);
        var whole = Film.md5();
        var pictures = new ArrayList<String>();
        var shown = new ArrayList<Av1Picture>();
        for (var unit : units(stream, annexB)) {
            context.decode(unit, 0, unit.length, 0, 0, shown);
            add(shown, whole, pictures);
        }
        context.flush(shown);
        add(shown, whole, pictures);
        return new Layers(HexFormat.of().formatHex(whole.digest()), pictures);
    }

    /** {@return the temporal units of a stream: each with its size before it in Annex B, and else from one delimiter to the next} */
    private static List<byte[]> units(byte[] stream, boolean annexB) {
        var units = new ArrayList<byte[]>();
        var start = 0;
        for (var at = 0; at < stream.length; ) {
            if (annexB) {
                var size = size(stream, at);
                at = Math.toIntExact(size[0] + size[1]);
                units.add(Arrays.copyOfRange(stream, start, at));
                start = at;
                continue;
            }
            var header = stream[at] & 0xFF;
            if ((header >> 3 & 0xF) == DELIMITER && at > start) {
                units.add(Arrays.copyOfRange(stream, start, at));
                start = at;
            }
            // every unit of these streams states its size
            var size = size(stream, at + 1 + ((header & 4) >> 2));
            at = Math.toIntExact(size[0] + size[1]);
        }
        if (start < stream.length) {
            units.add(Arrays.copyOfRange(stream, start, stream.length));
        }
        return units;
    }

    /** {@return the size that stands at a place, and the place behind it} */
    private static long[] size(byte[] stream, int at) {
        var size = 0L;
        var shift = 0;
        int next;
        do {
            next = stream[at++] & 0xFF;
            size |= (long) (next & 0x7F) << shift;
            shift += 7;
        } while (next > 0x7F);
        return new long[]{size, at};
    }

    private static void add(List<Av1Picture> shown, java.security.MessageDigest whole, List<String> pictures) {
        for (var picture : shown) {
            var bytes = bytes(picture);
            whole.update(bytes);
            pictures.add(HexFormat.of().formatHex(Film.md5().digest(bytes)));
            picture.release();
        }
        shown.clear();
    }

    private static byte[] bytes(Av1Picture picture) {
        var wide = picture.bpc > 8 ? 2 : 1;
        var gray = picture.layout == SequenceHeader.LAYOUT_I400;
        var half = picture.layout == SequenceHeader.LAYOUT_I420 || picture.layout == SequenceHeader.LAYOUT_I422 ? 1 : 0;
        var low = picture.layout == SequenceHeader.LAYOUT_I420 ? 1 : 0;
        var width = (picture.w + half) >> half;
        var height = (picture.h + low) >> low;
        var bytes = new byte[wide * (picture.w * picture.h + (gray ? 0 : 2 * width * height))];
        var at = 0;
        for (var plane = 0; plane < (gray ? 1 : 3); plane++) {
            for (var y = 0; y < (plane == 0 ? picture.h : height); y++) {
                for (var x = 0; x < (plane == 0 ? picture.w : width); x++) {
                    var sample = picture.data[plane][y * (int) picture.stride[plane == 0 ? 0 : 1] + x];
                    bytes[at++] = (byte) sample;
                    if (wide == 2) {
                        bytes[at++] = (byte) (sample >> 8);
                    }
                }
            }
        }
        return bytes;
    }
}
