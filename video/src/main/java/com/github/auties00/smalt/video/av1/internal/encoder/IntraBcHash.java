/* Ports libaom 3.13.1 (av1/encoder/hash_motion.c: the flatness tests of av1_hash_is_horizontal_perfect and
   av1_hash_is_vertical_perfect, which keep flat blocks out of the hash table). Copyright (c) 2016, Alliance for
   Open Media; BSD 2-Clause License. Modified for Smalt. */
package com.github.auties00.smalt.video.av1.internal.encoder;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.limits.LimitChecks;

/**
 * Indexes the 8x8 luma blocks of a source picture at every sample position by a hash of their
 * samples, so the intra block copy search finds the earlier positions whose samples equal a
 * block's in constant time per candidate.
 *
 * <p>Blocks whose rows are each constant, or whose columns are each constant, are left out: flat
 * areas match everywhere, and intra prediction codes them well. The positions of a hash bucket are
 * kept in raster order, so a search walks them from the nearest earlier position backwards.
 *
 * <p>An index is built by one thread and then read by any number of threads.
 *
 * @implNote This implementation hashes each 8x8 block as a polynomial of its rows' polynomials,
 * rolled along each row, where libaom hashes with CRCs of 2x2 blocks combined level by level
 * ({@code av1_generate_block_2x2_hash_value} and {@code av1_generate_block_hash_value}); both
 * only pre-select candidates, which the search compares sample by sample.
 */
final class IntraBcHash {
    /**
     * The block size of the index, in samples.
     */
    static final int SIZE = 8;

    /**
     * The multiplier of the samples of a row.
     */
    private static final int ROW_MULTIPLIER = 0x9E3779B1;

    /**
     * The multiplier of the rows of a block.
     */
    private static final int COLUMN_MULTIPLIER = 0x85EBCA77;

    /**
     * The width of the indexed picture.
     */
    private int width;

    /**
     * The base-2 logarithm of the number of buckets.
     */
    private int bucketBits;

    /**
     * The first entry of each bucket in {@link #positions}, plus the end of the last bucket.
     */
    private int[] starts = new int[0];

    /**
     * The indexed positions, {@code y * width + x}, grouped by bucket in raster order.
     */
    private int[] positions = new int[0];

    /**
     * Creates an empty index.
     */
    IntraBcHash() {
    }

    /**
     * Checks against limits the memory {@link #build} allocates for a picture of the given size, so that an
     * encoder that may code with intra block copy rejects the size at construction.
     *
     * @param width the picture width
     * @param height the picture height
     * @param limits the allocation limits
     * @throws MediaException.LimitExceeded if the index of such a picture exceeds the limits
     */
    static void checkLimits(int width, int height, MediaLimits limits) throws MediaException.LimitExceeded {
        var cols = width - SIZE + 1;
        var rows = height - SIZE + 1;
        if (cols > 0 && rows > 0) {
            var count = (long) cols * rows;
            LimitChecks.checkAllocationLimits(limits, count * 8 + (8L << bucketBits(count)));
        }
    }

    /**
     * {@return the number of hash bits that address the buckets of an index of {@code count} positions}
     *
     * @param count the number of block positions, positive
     */
    private static int bucketBits(long count) {
        return Math.clamp(63 - Long.numberOfLeadingZeros(count), 10, 22);
    }

    /**
     * Indexes the 8x8 blocks of a luma plane at every position where they lie inside the picture.
     *
     * @param plane the luma samples
     * @param stride the plane stride
     * @param width the picture width
     * @param height the picture height
     */
    void build(short[] plane, int stride, int width, int height) {
        this.width = width;
        var cols = width - SIZE + 1;
        var rows = height - SIZE + 1;
        if (cols <= 0 || rows <= 0) {
            bucketBits = 0;
            starts = new int[2];
            positions = new int[0];
            return;
        }
        var count = (long) cols * rows;
        bucketBits = bucketBits(count);
        var buckets = 1 << bucketBits;
        var hashes = new int[(int) count];
        var counts = new int[buckets + 1];
        var rowHash = new int[SIZE][cols];
        var rowFlat = new boolean[SIZE][cols];
        var flatRows = new int[cols];
        var columnRun = new int[width];
        var runs = new int[width];
        var rowPower = 1;
        for (var i = 1; i < SIZE; i++) {
            rowPower *= ROW_MULTIPLIER;
        }
        for (var r = 0; r < height; r++) {
            var row = r * stride;
            var slot = r % SIZE;
            for (var x = 0; x < width; x++) {
                columnRun[x] = r > 0 && plane[row + x] == plane[row - stride + x] ? columnRun[x] + 1 : 1;
            }
            if (r >= SIZE) {
                for (var x = 0; x < cols; x++) {
                    if (rowFlat[slot][x]) {
                        flatRows[x]--;
                    }
                }
            }
            runs[width - 1] = 1;
            for (var x = width - 2; x >= 0; x--) {
                runs[x] = plane[row + x] == plane[row + x + 1] ? runs[x + 1] + 1 : 1;
            }
            var hash = 0;
            for (var i = 0; i < SIZE - 1; i++) {
                hash = hash * ROW_MULTIPLIER + plane[row + i];
            }
            for (var x = 0; x < cols; x++) {
                hash = hash * ROW_MULTIPLIER + plane[row + x + SIZE - 1];
                rowHash[slot][x] = hash;
                hash -= plane[row + x] * rowPower;
                var flat = runs[x] >= SIZE;
                rowFlat[slot][x] = flat;
                if (flat) {
                    flatRows[x]++;
                }
            }
            if (r < SIZE - 1) {
                continue;
            }
            var y = r - SIZE + 1;
            var constantColumns = 0;
            for (var x = 0; x < SIZE - 1; x++) {
                if (columnRun[x] >= SIZE) {
                    constantColumns++;
                }
            }
            for (var x = 0; x < cols; x++) {
                if (columnRun[x + SIZE - 1] >= SIZE) {
                    constantColumns++;
                }
                var flat = flatRows[x] == SIZE || constantColumns == SIZE;
                if (columnRun[x] >= SIZE) {
                    constantColumns--;
                }
                var index = y * cols + x;
                if (flat) {
                    hashes[index] = -1;
                    continue;
                }
                var h = 0;
                for (var j = 0; j < SIZE; j++) {
                    h = h * COLUMN_MULTIPLIER + rowHash[(y + j) % SIZE][x];
                }
                var bucket = bucket(h);
                hashes[index] = bucket;
                counts[bucket + 1]++;
            }
        }
        for (var i = 0; i < buckets; i++) {
            counts[i + 1] += counts[i];
        }
        var total = counts[buckets];
        if (positions.length < total) {
            positions = new int[total];
        }
        starts = counts.clone();
        for (var index = 0; index < hashes.length; index++) {
            var bucket = hashes[index];
            if (bucket >= 0) {
                positions[counts[bucket]++] = (index / cols) * width + index % cols;
            }
        }
    }

    /**
     * Returns the hash bucket of the 8x8 block of a plane at a position, or -1 when the block is
     * flat and indexed nowhere.
     *
     * @param plane the luma samples
     * @param stride the plane stride
     * @param x the block's first column
     * @param y the block's first row
     * @return the bucket, or -1
     */
    int bucketOf(short[] plane, int stride, int x, int y) {
        var flatRows = true;
        var flatColumns = true;
        var h = 0;
        for (var j = 0; j < SIZE; j++) {
            var row = (y + j) * stride + x;
            var rowHash = 0;
            for (var i = 0; i < SIZE; i++) {
                var v = plane[row + i];
                rowHash = rowHash * ROW_MULTIPLIER + v;
                flatRows &= v == plane[row];
                flatColumns &= v == plane[y * stride + x + i];
            }
            h = h * COLUMN_MULTIPLIER + rowHash;
        }
        return flatRows || flatColumns ? -1 : bucket(h);
    }

    /**
     * Returns the first entry of a bucket in {@link #position}.
     *
     * @param bucket the hash bucket
     * @return the entry index
     */
    int start(int bucket) {
        return starts[bucket];
    }

    /**
     * Returns the entry after the last one of a bucket in {@link #position}.
     *
     * @param bucket the hash bucket
     * @return the entry index
     */
    int end(int bucket) {
        return starts[bucket + 1];
    }

    /**
     * Returns an indexed position, {@code y * width + x}.
     *
     * @param entry the entry index
     * @return the position
     */
    int position(int entry) {
        return positions[entry];
    }

    /**
     * Returns the width of the indexed picture, the row length of the positions.
     *
     * @return the width
     */
    int width() {
        return width;
    }

    /**
     * Maps a block hash to its bucket.
     *
     * @param h the hash
     * @return the bucket
     */
    private int bucket(int h) {
        h ^= h >>> 15;
        h *= 0x2C1B3C6D;
        h ^= h >>> 12;
        return h & ((1 << bucketBits) - 1);
    }
}
