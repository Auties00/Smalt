package com.github.auties00.smalt.desktop.imageio;

import com.github.auties00.smalt.desktop.internal.Interruptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;

import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * Reads the tile grid of each image file directory of a TIFF or BigTIFF file, for
 * {@link SmaltImageReader#isImageTiled(int)} and the tile size accessors.
 *
 * <p>The walk follows the main chain of directories (TIFF 6.0 section 2, "Image File Directory", and the
 * BigTIFF header and directory layout of the BigTIFF design note: an 8-byte offset size, 8-byte entry counts
 * and 20-byte entries), the chain the pages of the codec registry's TIFF reader follow, and reads
 * {@code ImageWidth} (256), {@code ImageLength} (257), {@code TileWidth} (322) and {@code TileLength} (323)
 * of each directory. A malformed or truncated file ends the walk where it stops making sense: the directories
 * read so far are returned and the reader then reports no tile grid unless they match its pages.
 */
final class TiffTiles {
    /**
     * The most directories walked, a bound on hostile chains.
     */
    private static final int MAX_DIRECTORIES = 1 << 16;

    /**
     * The most entries a directory may declare.
     */
    private static final long MAX_ENTRIES = 1 << 16;

    private static final int IMAGE_WIDTH = 256;
    private static final int IMAGE_LENGTH = 257;
    private static final int TILE_WIDTH = 322;
    private static final int TILE_LENGTH = 323;

    private static final int SHORT = 3;
    private static final int LONG = 4;
    private static final int LONG8 = 16;

    /**
     * One directory's size and tile size.
     *
     * @param width      the {@code ImageWidth}, or 0 when absent
     * @param height     the {@code ImageLength}, or 0 when absent
     * @param tileWidth  the {@code TileWidth}, or 0 for an image stored in strips
     * @param tileHeight the {@code TileLength}, or 0 for an image stored in strips
     */
    record Directory(long width, long height, long tileWidth, long tileHeight) {
        /**
         * {@return whether the directory stores its image in tiles}
         */
        boolean tiled() {
            return tileWidth > 0 && tileHeight > 0;
        }
    }

    private TiffTiles() {
        throw new UnsupportedOperationException("utility class");
    }

    /**
     * Reads the directories of the main chain.
     *
     * @param source the file
     * @return the directories in chain order; empty when the file is no TIFF
     */
    static List<Directory> read(MediaSource source) throws IOException {
        var result = new ArrayList<Directory>();
        try {
            var header = new byte[16];
            if (readFully(source, 0, header, 8) < 8) {
                return result;
            }
            boolean little;
            if (header[0] == 'I' && header[1] == 'I') {
                little = true;
            } else if (header[0] == 'M' && header[1] == 'M') {
                little = false;
            } else {
                return result;
            }
            var version = (int) value(header, 2, 2, little);
            boolean big;
            long next;
            if (version == 42) {
                big = false;
                next = value(header, 4, 4, little);
            } else if (version == 43) {
                if (readFully(source, 0, header, 16) < 16 || value(header, 4, 2, little) != 8
                        || value(header, 6, 2, little) != 0) {
                    return result;
                }
                big = true;
                next = value(header, 8, 8, little);
            } else {
                return result;
            }
            var seen = new HashSet<Long>();
            var countSize = big ? 8 : 2;
            var entrySize = big ? 20 : 12;
            var offsetSize = big ? 8 : 4;
            var buffer = new byte[entrySize];
            while (next != 0 && result.size() < MAX_DIRECTORIES && seen.add(next)) {
                if (next < 0 || next >= source.size()) {
                    break;
                }
                if (readFully(source, next, buffer, countSize) < countSize) {
                    break;
                }
                var entries = value(buffer, 0, countSize, little);
                if (entries <= 0 || entries > MAX_ENTRIES) {
                    break;
                }
                long width = 0;
                long height = 0;
                long tileWidth = 0;
                long tileHeight = 0;
                var position = next + countSize;
                var complete = true;
                for (var i = 0; i < entries; i++) {
                    if (readFully(source, position + (long) i * entrySize, buffer, entrySize) < entrySize) {
                        complete = false;
                        break;
                    }
                    var tag = (int) value(buffer, 0, 2, little);
                    if (tag != IMAGE_WIDTH && tag != IMAGE_LENGTH && tag != TILE_WIDTH && tag != TILE_LENGTH) {
                        continue;
                    }
                    var type = (int) value(buffer, 2, 2, little);
                    var count = value(buffer, 4, big ? 8 : 4, little);
                    var field = big ? 12 : 8;
                    var number = switch (type) {
                        case SHORT -> count == 1 ? value(buffer, field, 2, little) : 0;
                        case LONG -> count == 1 ? value(buffer, field, 4, little) : 0;
                        case LONG8 -> big && count == 1 ? value(buffer, field, 8, little) : 0;
                        default -> 0;
                    };
                    switch (tag) {
                        case IMAGE_WIDTH -> width = number;
                        case IMAGE_LENGTH -> height = number;
                        case TILE_WIDTH -> tileWidth = number;
                        default -> tileHeight = number;
                    }
                }
                if (!complete) {
                    break;
                }
                result.add(new Directory(width, height, tileWidth, tileHeight));
                var link = position + entries * entrySize;
                if (readFully(source, link, buffer, offsetSize) < offsetSize) {
                    break;
                }
                next = value(buffer, 0, offsetSize, little);
            }
        } catch (MediaException | EOFException exception) {
            // an unreadable tail ends the walk; what was read is kept
        }
        return result;
    }

    /**
     * Reads up to {@code length} bytes at a position.
     *
     * @return the number of bytes read
     */
    private static int readFully(MediaSource source, long position, byte[] buffer, int length) throws IOException {
        try {
            var done = 0;
            while (done < length) {
                var read = source.read(position + done, buffer, done, length - done);
                if (read <= 0) {
                    break;
                }
                done += read;
            }
            return done;
        } catch (InterruptedException exception) {
            throw Interruptions.restore(exception);
        }
    }

    /**
     * Decodes an unsigned integer of 1 to 8 bytes; an 8-byte value past {@link Long#MAX_VALUE} reads negative.
     */
    private static long value(byte[] buffer, int offset, int size, boolean little) {
        long result = 0;
        for (var i = 0; i < size; i++) {
            var b = buffer[offset + (little ? size - 1 - i : i)] & 0xFFL;
            result = result << 8 | b;
        }
        return result;
    }
}
