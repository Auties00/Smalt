package com.github.auties00.smalt.image.jxl.internal.encode;

import com.github.auties00.smalt.image.jxl.internal.modular.ModularChannel;
import com.github.auties00.smalt.image.jxl.internal.modular.ModularEncoder;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits the channels of a frame's global modular image, after its transforms, into the streams of the sections
 * that code them (ISO/IEC 18181-1 G.1.3, G.2.2 and G.4.2): the leading channels no larger than a group stay in
 * the global stream, the channels downsampled at least 8 times in both directions go to the LF groups, and the
 * others to the groups of the pass whose shift range holds the smaller of their two shifts.
 */
final class ModularSections {
    private final ModularEncoder.Stream global;

    private final ModularEncoder.Stream[] lfGroups;

    private final ModularEncoder.Stream[][] passGroups;

    private ModularSections(ModularEncoder.Stream global, ModularEncoder.Stream[] lfGroups,
                            ModularEncoder.Stream[][] passGroups) {
        this.global = global;
        this.lfGroups = lfGroups;
        this.passGroups = passGroups;
    }

    /**
     * Splits a global stream.
     *
     * @param global the global stream after its transforms; it is limited to its leading channels
     * @param width the frame width
     * @param height the frame height
     * @param groupDim the group size in samples
     * @param passes the passes of the frame
     * @param bitDepth the sample bit depth, for the cost estimates of the transforms
     * @return the streams
     */
    static ModularSections split(ModularEncoder.Stream global, int width, int height, int groupDim,
                                 FramePasses passes, int bitDepth) {
        var all = global.channels();
        var start = 0;
        while (start < all.size()) {
            var c = all.get(start);
            if (start >= global.nbMeta() && (c.width > groupDim || c.height > groupDim)) {
                break;
            }
            start++;
        }
        global.codeOnly(start);
        var groupsX = ceilDiv(width, groupDim);
        var numGroups = groupsX * ceilDiv(height, groupDim);
        var lfDim = groupDim * 8;
        var lfGroupsX = ceilDiv(width, lfDim);
        var numLf = lfGroupsX * ceilDiv(height, lfDim);
        var lfGroups = new ModularEncoder.Stream[numLf];
        for (var g = 0; g < numLf; g++) {
            lfGroups[g] = region(global, start, -1, passes, g % lfGroupsX, g / lfGroupsX, groupDim, 3,
                    1 + numLf + g, bitDepth);
        }
        var passGroups = new ModularEncoder.Stream[passes.count()][numGroups];
        for (var p = 0; p < passes.count(); p++) {
            for (var g = 0; g < numGroups; g++) {
                passGroups[p][g] = region(global, start, p, passes, g % groupsX, g / groupsX, groupDim, 0,
                        1 + 3 * numLf + 17 + p * numGroups + g, bitDepth);
            }
        }
        return new ModularSections(global, lfGroups, passGroups);
    }

    private static ModularEncoder.Stream region(ModularEncoder.Stream global, int start, int pass, FramePasses passes,
                                                int gx, int gy, int groupDim, int extraShift, int id, int bitDepth) {
        var all = global.channels();
        var sub = new ArrayList<ModularChannel>();
        var multipliers = new ArrayList<Integer>();
        for (var i = start; i < all.size(); i++) {
            var c = all.get(i);
            var lf = c.hshift >= 3 && c.vshift >= 3;
            if (pass < 0 ? !lf : lf || passes.passOf(Math.min(c.hshift, c.vshift)) != pass) {
                continue;
            }
            var gw = groupDim >> (c.hshift - extraShift);
            var gh = groupDim >> (c.vshift - extraShift);
            var x0 = (long) gx * gw;
            var y0 = (long) gy * gh;
            if (x0 >= c.width || y0 >= c.height) {
                continue;
            }
            var w = (int) Math.min(gw, c.width - x0);
            var h = (int) Math.min(gh, c.height - y0);
            if (w == 0 || h == 0) {
                continue;
            }
            var crop = new ModularChannel(w, h, c.hshift, c.vshift);
            crop.residual = c.residual;
            crop.data = new int[w * h];
            for (var y = 0; y < h; y++) {
                System.arraycopy(c.data, (int) ((y0 + y) * c.width + x0), crop.data, y * w, w);
            }
            sub.add(crop);
            multipliers.add(global.multiplierOf(i));
        }
        if (sub.isEmpty()) {
            return null;
        }
        var stream = new ModularEncoder.Stream(id, sub);
        stream.bitDepth(bitDepth);
        for (var k = 0; k < multipliers.size(); k++) {
            stream.multiplier(k, multipliers.get(k));
        }
        return stream;
    }

    /**
     * {@return the global stream}
     */
    ModularEncoder.Stream global() {
        return global;
    }

    /**
     * {@return every stream, in stream index order}
     */
    List<ModularEncoder.Stream> streams() {
        var list = new ArrayList<ModularEncoder.Stream>();
        list.add(global);
        for (var s : lfGroups) {
            if (s != null) {
                list.add(s);
            }
        }
        for (var pass : passGroups) {
            for (var s : pass) {
                if (s != null) {
                    list.add(s);
                }
            }
        }
        return list;
    }

    /**
     * {@return every stream but the global one, in stream index order}
     */
    List<ModularEncoder.Stream> groupStreams() {
        var list = streams();
        list.removeFirst();
        return list;
    }

    /**
     * Writes the stream of an LF group, if it has one.
     *
     * @param encoder the encoder built from these streams
     * @param lfGroup the LF group index
     * @param w the output
     * @throws InterruptedException if the thread is interrupted
     */
    void writeLfGroup(ModularEncoder encoder, int lfGroup, JxlBitWriter w) throws InterruptedException {
        if (lfGroups[lfGroup] != null) {
            encoder.writeStream(lfGroups[lfGroup], w);
        }
    }

    /**
     * Writes the stream of a pass group, if it has one.
     *
     * @param encoder the encoder built from these streams
     * @param pass the pass index
     * @param group the group index
     * @param w the output
     * @throws InterruptedException if the thread is interrupted
     */
    void writePassGroup(ModularEncoder encoder, int pass, int group, JxlBitWriter w) throws InterruptedException {
        if (passGroups[pass][group] != null) {
            encoder.writeStream(passGroups[pass][group], w);
        }
    }

    private static int ceilDiv(int a, int b) {
        return (a + b - 1) / b;
    }
}
