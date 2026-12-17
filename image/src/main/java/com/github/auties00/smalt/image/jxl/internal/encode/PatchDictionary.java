package com.github.auties00.smalt.image.jxl.internal.encode;

import com.github.auties00.smalt.image.jxl.internal.frame.Patches;

import com.github.auties00.smalt.internal.task.ParallelBands;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Finds content repeated across an image, such as the glyphs of text, and codes it once as patches (ISO/IEC
 * 18181-1 G.1.4): the distinct pieces are packed into a reference frame, and the image frame lists where each
 * piece is copied, with the {@code kReplace} blend mode in every channel, onto a frame where those areas are
 * filled with the most common color.
 *
 * <p>A piece is the bounding box of an 8-connected component of pixels that differ from the most common color
 * of the image, at most {@value #MAX_SIZE} pixels on each side, whose box content occurs at least twice. Because
 * every patch replaces its box with the box's own original samples, the image decodes to the same samples as
 * without patches wherever the patch frame is exact, whatever the order the patches are applied in.
 */
public final class PatchDictionary {
    /**
     * The reference slot the patch frame is saved in.
     */
    public static final int SLOT = 3;

    private static final int MAX_SIZE = 32;

    private static final int MIN_AREA = 4;

    private final int[][] atlas;

    private final int atlasWidth;

    private final int atlasHeight;

    private final List<Ref> refs;

    private final int[] background;

    private record Ref(int x0, int y0, int width, int height, List<int[]> targets) {
    }

    private PatchDictionary(int[][] atlas, int atlasWidth, int atlasHeight, List<Ref> refs, int[] background) {
        this.background = background;
        this.atlas = atlas;
        this.atlasWidth = atlasWidth;
        this.atlasHeight = atlasHeight;
        this.refs = refs;
    }

    /**
     * Finds the patches of a source.
     *
     * @param s the source; integer samples of at most 16 bits in at most 4 planes, color and extra
     * @return the patches, or {@code null} when the image repeats no piece or cannot have patches
     * @throws InterruptedException if the thread is interrupted
     */
    public static PatchDictionary find(JxlImageEncoder.Source s) throws InterruptedException {
        var planes = planes(s);
        if (s.depth().floatSample() || planes.size() > 4 || s.depth().bitsPerSample() > 16) {
            return null;
        }
        for (var info : s.extraInfo()) {
            if (info.bitDepth().floatSample() || info.bitDepth().bitsPerSample() > 16) {
                return null;
            }
        }
        var width = s.width();
        var height = s.height();
        var n = width * height;
        var packed = new long[n];
        for (var i = 0; i < n; i++) {
            if ((i & 0xFFFF) == 0) {
                ParallelBands.checkStop();
            }
            long v = 0;
            for (var plane : planes) {
                v = (v << 16) | (plane[i] & 0xFFFF);
            }
            packed[i] = v;
        }
        var counts = new HashMap<Long, Integer>();
        var background = 0L;
        var best = 0;
        for (var v : packed) {
            var c = counts.merge(v, 1, Integer::sum);
            if (c > best) {
                best = c;
                background = v;
            }
        }
        if (best < n / 4) {
            return null;
        }
        var groups = new LinkedHashMap<Content, List<int[]>>();
        var seen = new boolean[n];
        var queue = new ArrayDeque<Integer>();
        var visited = 0;
        for (var start = 0; start < n; start++) {
            if ((start & 0xFFFF) == 0) {
                ParallelBands.checkStop();
            }
            if (seen[start] || packed[start] == background) {
                continue;
            }
            seen[start] = true;
            queue.add(start);
            int x0 = start % width;
            int y0 = start / width;
            int x1 = x0;
            int y1 = y0;
            while (!queue.isEmpty()) {
                if ((++visited & 0xFFFF) == 0) {
                    ParallelBands.checkStop();
                }
                var p = queue.poll();
                var px = p % width;
                var py = p / width;
                x0 = Math.min(x0, px);
                y0 = Math.min(y0, py);
                x1 = Math.max(x1, px);
                y1 = Math.max(y1, py);
                for (var dy = -1; dy <= 1; dy++) {
                    for (var dx = -1; dx <= 1; dx++) {
                        var nx = px + dx;
                        var ny = py + dy;
                        if (nx < 0 || ny < 0 || nx >= width || ny >= height) {
                            continue;
                        }
                        var q = ny * width + nx;
                        if (!seen[q] && packed[q] != background) {
                            seen[q] = true;
                            queue.add(q);
                        }
                    }
                }
            }
            var w = x1 - x0 + 1;
            var h = y1 - y0 + 1;
            if (w > MAX_SIZE || h > MAX_SIZE || w * h < MIN_AREA) {
                continue;
            }
            var content = new long[w * h];
            for (var y = 0; y < h; y++) {
                System.arraycopy(packed, (y0 + y) * width + x0, content, y * w, w);
            }
            groups.computeIfAbsent(new Content(w, h, content), _ -> new ArrayList<>()).add(new int[]{x0, y0});
        }
        var pieces = new ArrayList<Content>();
        for (var entry : groups.entrySet()) {
            if (entry.getValue().size() >= 2) {
                pieces.add(entry.getKey());
            }
        }
        if (pieces.isEmpty()) {
            return null;
        }
        // Shelf packing into a frame as wide as the image and at most as tall.
        var maxRefs = (long) width * height / 16;
        var refs = new ArrayList<Ref>();
        var shelfY = 0;
        var shelfHeight = 0;
        var cursor = 0;
        var placed = new ArrayList<Content>();
        long targets = 0;
        for (var piece : pieces) {
            var positions = groups.get(piece);
            if (refs.size() + 1 > maxRefs || targets + positions.size() > 4 * maxRefs) {
                break;
            }
            if (cursor + piece.width > width) {
                shelfY += shelfHeight;
                shelfHeight = 0;
                cursor = 0;
            }
            if (shelfY + piece.height > height) {
                break;
            }
            refs.add(new Ref(cursor, shelfY, piece.width, piece.height, positions));
            placed.add(piece);
            targets += positions.size();
            cursor += piece.width;
            shelfHeight = Math.max(shelfHeight, piece.height);
        }
        if (refs.isEmpty()) {
            return null;
        }
        var atlasHeight = shelfY + shelfHeight;
        var atlas = new int[planes.size()][width * atlasHeight];
        var fill = new int[planes.size()];
        for (var c = 0; c < planes.size(); c++) {
            fill[c] = (int) ((background >>> (16 * (planes.size() - 1 - c))) & 0xFFFF);
            Arrays.fill(atlas[c], fill[c]);
        }
        for (var r = 0; r < refs.size(); r++) {
            ParallelBands.checkStop();
            var ref = refs.get(r);
            var piece = placed.get(r);
            for (var y = 0; y < ref.height; y++) {
                for (var x = 0; x < ref.width; x++) {
                    var v = piece.samples[y * ref.width + x];
                    for (var c = 0; c < planes.size(); c++) {
                        atlas[c][(ref.y0 + y) * width + ref.x0 + x] =
                                (int) ((v >>> (16 * (planes.size() - 1 - c))) & 0xFFFF);
                    }
                }
            }
        }
        return new PatchDictionary(atlas, width, atlasHeight, refs, fill);
    }

    private static List<int[]> planes(JxlImageEncoder.Source s) {
        var planes = new ArrayList<int[]>(s.color());
        planes.addAll(s.extra());
        return planes;
    }

    /**
     * Returns the reference frame content: the packed pieces, with the planes and description of a source.
     *
     * @param s the source the patches were found in
     * @return the source of the patch frame
     */
    public JxlImageEncoder.Source atlas(JxlImageEncoder.Source s) {
        var colors = s.color().size();
        var color = new ArrayList<int[]>();
        var extra = new ArrayList<int[]>();
        for (var c = 0; c < atlas.length; c++) {
            (c < colors ? color : extra).add(atlas[c]);
        }
        return new JxlImageEncoder.Source(atlasWidth, atlasHeight, color, s.depth(), extra, s.extraInfo(),
                s.colorEncoding(), s.icc(), s.orientation());
    }

    /**
     * Returns a source with every patched area filled with the most common color, the image the frame codes
     * under the patches.
     *
     * @param s the source the patches were found in
     * @return the filled source
     */
    public JxlImageEncoder.Source cleared(JxlImageEncoder.Source s) {
        var planes = planes(s);
        var filled = new ArrayList<int[]>();
        for (var c = 0; c < planes.size(); c++) {
            var plane = planes.get(c).clone();
            for (var ref : refs) {
                for (var target : ref.targets) {
                    for (var y = 0; y < ref.height; y++) {
                        Arrays.fill(plane, (target[1] + y) * s.width() + target[0],
                                (target[1] + y) * s.width() + target[0] + ref.width, background[c]);
                    }
                }
            }
            filled.add(plane);
        }
        var colors = s.color().size();
        return new JxlImageEncoder.Source(s.width(), s.height(), filled.subList(0, colors),
                s.depth(), filled.subList(colors, filled.size()), s.extraInfo(), s.colorEncoding(), s.icc(),
                s.orientation());
    }

    /**
     * Writes the patches bundle of the image frame.
     *
     * @param numExtra the number of extra channels of the image
     * @param w the output
     * @throws InterruptedException if the thread is interrupted
     */
    public void write(int numExtra, JxlBitWriter w) throws InterruptedException {
        var tokens = new Tokens(256);
        tokens.add(0, refs.size());
        for (var ref : refs) {
            tokens.add(1, SLOT);
            tokens.add(3, ref.x0);
            tokens.add(3, ref.y0);
            tokens.add(2, ref.width - 1);
            tokens.add(2, ref.height - 1);
            tokens.add(7, ref.targets.size() - 1);
            int[] previous = null;
            for (var target : ref.targets) {
                if (previous == null) {
                    tokens.add(4, target[0]);
                    tokens.add(4, target[1]);
                } else {
                    tokens.addSigned(6, target[0] - previous[0]);
                    tokens.addSigned(6, target[1] - previous[1]);
                }
                previous = target;
                for (var c = 0; c <= numExtra; c++) {
                    tokens.add(5, Patches.REPLACE);
                }
            }
        }
        var code = EntropyEncoder.build(tokens, 10, EntropyEncoder.Params.BEST);
        code.writeHeader(w);
        code.writeTokens(tokens, w);
    }

    /**
     * The samples of a piece, compared by value.
     */
    private record Content(int width, int height, long[] samples) {
        @Override
        public boolean equals(Object other) {
            return other instanceof Content c && width == c.width && height == c.height
                    && Arrays.equals(samples, c.samples);
        }

        @Override
        public int hashCode() {
            return 31 * (31 * width + height) + Arrays.hashCode(samples);
        }
    }
}
