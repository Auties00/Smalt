package com.github.auties00.smalt.internal.subtitle.bitmap;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.bits.MsbBitReader;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.subtitle.BitmapRegion;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Decodes SCTE 27 subtitles (ANSI/SCTE 27, "Subtitling Methods for Broadcast Cable"): the {@code simple_bitmap()}s of
 * the subtitle message bodies of one stream, as {@link com.github.auties00.smalt.track.Codec#SCTE27_SUBTITLE} packets
 * hold them.
 *
 * <p>A message is shown at the time of its packet, on the canvas of its display standard (720 by 480, 720 by 576,
 * 1280 by 720 or 1920 by 1080), for its display duration in frames of that standard; a message of a reserved display
 * standard or subtitle type, or of a protocol this decoder does not know, is skipped. A message with
 * {@code pre_clear_display} replaces what the screen shows; another one is added to it (cumulative display), the
 * pictures whose lines it shares erased first, as the specification erases the line a cumulative subtitle redraws.
 * Each picture leaves the screen at its own out-cue time.
 *
 * <p>A picture covers the bitmap, its frame when its background is framed, and its outline or drop shadow. The frame
 * rectangle is filled with the frame color; a drop shadow is the bitmap's set pixels moved right and down by the
 * shadow offsets, an outline every pixel within the outline thickness (in Euclidean distance) of a set pixel, both in
 * their color under the set pixels, which take the character color. A color whose components and opaque flag are all
 * zero is transparent and draws nothing; a color without the opaque flag is half transparent (blended 50/50 with the
 * video). The 5-bit components are the high bits of 8-bit limited-range Y'CbCr samples (16 being neutral chroma),
 * converted with the ITU-R BT.601 matrix for the standard-definition standards and the BT.709 one for the others.
 * A picture is cut at the right and bottom edges of its canvas. Instances are not thread-safe.
 */
public final class Scte27Stream implements BitmapStream {
    /**
     * The subtitle type of a simple bitmap.
     */
    private static final int SIMPLE_BITMAP = 1;

    private final MediaLimits limits;

    /**
     * The pictures shown, in drawing order.
     */
    private final List<Shown> shown = new ArrayList<>();

    /**
     * The canvas width of the last message.
     */
    private int canvasWidth = 720;

    /**
     * The canvas height of the last message.
     */
    private int canvasHeight = 480;

    /**
     * Constructs a decoder.
     *
     * @param limits the bounds of the pictures
     */
    public Scte27Stream(MediaLimits limits) {
        this.limits = limits;
    }

    @Override
    public void reset() {
        shown.clear();
    }

    @Override
    public void finish(Sink sink) {
        expire(Long.MAX_VALUE, sink);
    }

    @Override
    public void decode(byte[] data, long micros, Sink sink) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        expire(micros, sink);
        if (data.length < 12 || (data[8] & 0xF0) >> 4 != SIMPLE_BITMAP) {
            return;
        }
        var standard = data[3] & 0x1F;
        if (standard > 3) {
            return;
        }
        var preClear = (data[3] & 0x80) != 0;
        var frames = (data[8] & 0x07) << 8 | (data[9] & 0xFF);
        var blockLength = (data[10] & 0xFF) << 8 | (data[11] & 0xFF);
        var end = Math.min(data.length, 12 + blockLength);
        canvasWidth = standard == 0 || standard == 1 ? 720 : standard == 2 ? 1280 : 1920;
        canvasHeight = standard == 0 ? 480 : standard == 1 ? 576 : standard == 2 ? 720 : 1080;
        var duration = switch (standard) {
            case 0 -> frames * 1_001_000_000L / 30_000;
            case 1 -> frames * 40_000L;
            default -> frames * 1_001_000_000L / 60_000;
        };
        var picture = bitmap(data, 12, end, standard >= 2);
        if (preClear) {
            shown.clear();
        }
        if (picture != null) {
            shown.removeIf(other -> other.top() <= picture.bottom() && picture.top() <= other.bottom());
            shown.add(new Shown(picture.region(), picture.top(), picture.bottom(), micros + duration));
        }
        publish(micros, sink);
    }

    /**
     * Removes the pictures whose out-cue time is not later than a time, reporting each change of the screen.
     *
     * @param micros the time
     * @param sink receives the screens
     */
    private void expire(long micros, Sink sink) {
        while (!shown.isEmpty()) {
            var first = Long.MAX_VALUE;
            for (var picture : shown) {
                first = Math.min(first, picture.outMicros());
            }
            if (first > micros) {
                return;
            }
            var out = first;
            shown.removeIf(picture -> picture.outMicros() <= out);
            publish(out, sink);
        }
    }

    /**
     * Reports what the screen shows from a time on.
     *
     * @param micros the time
     * @param sink receives the screen
     */
    private void publish(long micros, Sink sink) {
        if (shown.isEmpty()) {
            sink.clear(micros);
            return;
        }
        var regions = new ArrayList<BitmapRegion>(shown.size());
        var deadline = Long.MAX_VALUE;
        for (var picture : shown) {
            regions.add(picture.region());
            deadline = Math.min(deadline, picture.outMicros());
        }
        sink.show(micros, new Screen(canvasWidth, canvasHeight, regions, false), deadline);
    }

    /**
     * Draws the simple bitmap of a message.
     *
     * @param data the message body
     * @param start the index of the {@code simple_bitmap()}
     * @param end the index after it
     * @param highDefinition whether the colors use the ITU-R BT.709 matrix
     * @return the picture, or {@code null} when it is cut short, empty or shows nothing
     */
    private Drawn bitmap(byte[] data, int start, int end, boolean highDefinition) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        if (start + 9 > end) {
            return null;
        }
        var framed = (data[start] & 0x04) != 0;
        var outlineStyle = data[start] & 0x03;
        var character = color(data, start + 1, highDefinition);
        var left = (data[start + 3] & 0xFF) << 4 | (data[start + 4] & 0xF0) >> 4;
        var top = (data[start + 4] & 0x0F) << 8 | (data[start + 5] & 0xFF);
        var right = (data[start + 6] & 0xFF) << 4 | (data[start + 7] & 0xF0) >> 4;
        var bottom = (data[start + 7] & 0x0F) << 8 | (data[start + 8] & 0xFF);
        var position = start + 9;
        int[] frame = null;
        var frameColor = Palettes.TRANSPARENT;
        if (framed) {
            if (position + 8 > end) {
                return null;
            }
            frame = new int[]{(data[position] & 0xFF) << 4 | (data[position + 1] & 0xF0) >> 4,
                    (data[position + 1] & 0x0F) << 8 | (data[position + 2] & 0xFF),
                    (data[position + 3] & 0xFF) << 4 | (data[position + 4] & 0xF0) >> 4,
                    (data[position + 4] & 0x0F) << 8 | (data[position + 5] & 0xFF)};
            frameColor = color(data, position + 6, highDefinition);
            position += 8;
        }
        var thickness = 0;
        var shadowRight = 0;
        var shadowBottom = 0;
        var edgeColor = Palettes.TRANSPARENT;
        switch (outlineStyle) {
            case 1, 2 -> {
                if (position + 3 > end) {
                    return null;
                }
                if (outlineStyle == 1) {
                    thickness = data[position] & 0x0F;
                } else {
                    shadowRight = (data[position] & 0xF0) >> 4;
                    shadowBottom = data[position] & 0x0F;
                }
                edgeColor = color(data, position + 1, highDefinition);
                position += 3;
            }
            case 3 -> position += 3;
            default -> {
            }
        }
        if (position + 2 > end) {
            return null;
        }
        var bitmapLength = (data[position] & 0xFF) << 8 | (data[position + 1] & 0xFF);
        position += 2;
        var width = right - left + 1;
        var height = bottom - top + 1;
        if (width <= 0 || height <= 0) {
            return null;
        }
        LimitChecks.checkPicture(limits, width, height);
        var runs = runs(data, position, Math.min(end, position + bitmapLength), width, height);
        var boxLeft = left - thickness;
        var boxTop = top - thickness;
        var boxRight = right + Math.max(thickness, shadowRight);
        var boxBottom = bottom + Math.max(thickness, shadowBottom);
        if (frame != null && frame[2] >= frame[0] && frame[3] >= frame[1]) {
            boxLeft = Math.min(boxLeft, frame[0]);
            boxTop = Math.min(boxTop, frame[1]);
            boxRight = Math.max(boxRight, frame[2]);
            boxBottom = Math.max(boxBottom, frame[3]);
        }
        boxLeft = Math.max(boxLeft, 0);
        boxTop = Math.max(boxTop, 0);
        boxRight = Math.min(boxRight, canvasWidth - 1);
        boxBottom = Math.min(boxBottom, canvasHeight - 1);
        if (boxRight < boxLeft || boxBottom < boxTop) {
            return null;
        }
        var boxWidth = boxRight - boxLeft + 1;
        var boxHeight = boxBottom - boxTop + 1;
        LimitChecks.checkPicture(limits, boxWidth, boxHeight);
        var indices = new byte[boxWidth * boxHeight];
        if (frame != null && frameColor != Palettes.TRANSPARENT) {
            for (var y = Math.max(frame[1], boxTop); y <= Math.min(frame[3], boxBottom); y++) {
                fill(indices, boxWidth, boxLeft, boxRight, y - boxTop, frame[0], frame[2], 1);
            }
        }
        if (edgeColor != Palettes.TRANSPARENT) {
            for (var row = 0; row < height; row++) {
                var line = runs.get(row);
                for (var index = 0; index < line.length; index += 2) {
                    var from = left + line[index];
                    var to = left + line[index + 1] - 1;
                    if (thickness > 0) {
                        for (var dy = -thickness; dy <= thickness; dy++) {
                            var y = top + row + dy;
                            if (y < boxTop || y > boxBottom) {
                                continue;
                            }
                            var reach = (int) Math.floor(Math.sqrt(thickness * thickness - dy * dy));
                            fill(indices, boxWidth, boxLeft, boxRight, y - boxTop, from - reach, to + reach, 2);
                        }
                    } else if (shadowRight > 0 || shadowBottom > 0) {
                        var y = top + row + shadowBottom;
                        if (y <= boxBottom) {
                            fill(indices, boxWidth, boxLeft, boxRight, y - boxTop, from + shadowRight,
                                    to + shadowRight, 2);
                        }
                    }
                }
            }
        }
        if (character != Palettes.TRANSPARENT) {
            for (var row = 0; row < height; row++) {
                var y = top + row;
                if (y > boxBottom) {
                    break;
                }
                var line = runs.get(row);
                for (var index = 0; index < line.length; index += 2) {
                    fill(indices, boxWidth, boxLeft, boxRight, y - boxTop, left + line[index],
                            left + line[index + 1] - 1, 3);
                }
            }
        }
        var palette = new int[]{Palettes.TRANSPARENT, frameColor, edgeColor, character};
        if (!Palettes.visible(indices, indices.length, palette)) {
            return null;
        }
        return new Drawn(new BitmapRegion(boxLeft, boxTop, Palettes.paint(indices, boxWidth, boxHeight, palette)),
                boxTop, boxBottom);
    }

    /**
     * Sets the columns of a picture row that lie in a span, clipped to the picture.
     *
     * @param indices the picture
     * @param width the picture width
     * @param boxLeft the canvas column of the picture's first column
     * @param boxRight the canvas column of its last column
     * @param row the picture row
     * @param from the first canvas column of the span
     * @param to the last canvas column of the span
     * @param value the index to set
     */
    private static void fill(byte[] indices, int width, int boxLeft, int boxRight, int row, int from, int to,
                             int value) {
        var first = Math.max(from, boxLeft);
        var last = Math.min(to, boxRight);
        for (var x = first; x <= last; x++) {
            indices[row * width + x - boxLeft] = (byte) value;
        }
    }

    /**
     * Decodes a compressed bitmap (table 5.8) into the runs of set pixels of each line.
     *
     * @param data the bytes
     * @param start the index of the first byte
     * @param end the index after the last byte
     * @param width the bitmap width; pixels past it are dropped
     * @param height the bitmap height; lines past it are dropped
     * @return for each line, the start and end (exclusive) columns of its runs of set pixels, in order
     */
    private static List<int[]> runs(byte[] data, int start, int end, int width, int height) {
        var lines = new ArrayList<int[]>(height);
        var line = new int[16];
        var count = 0;
        var x = 0;
        var y = 0;
        var reader = new MsbBitReader(data, start, Math.max(0, end - start));
        while (y < height && reader.bitsLeft() >= 5) {
            var on = 0;
            var off = 0;
            if (reader.readBit() == 1) {
                if (reader.bitsLeft() < 8) {
                    break;
                }
                on = reader.read(3);
                on = on == 0 ? 8 : on;
                off = reader.read(5);
                off = off == 0 ? 32 : off;
            } else if (reader.readBit() == 1) {
                if (reader.bitsLeft() < 6) {
                    break;
                }
                off = reader.read(6);
                off = off == 0 ? 64 : off;
            } else if (reader.readBit() == 1) {
                if (reader.bitsLeft() < 4) {
                    break;
                }
                on = reader.read(4);
                on = on == 0 ? 16 : on;
            } else {
                if (reader.read(2) == 1) {
                    lines.add(Arrays.copyOf(line, count));
                    count = 0;
                    x = 0;
                    y++;
                }
                continue;
            }
            if (on > 0 && x < width) {
                var to = Math.min(width, x + on);
                if (count > 0 && line[count - 1] == x) {
                    line[count - 1] = to;
                } else {
                    if (count == line.length) {
                        line = Arrays.copyOf(line, count * 2);
                    }
                    line[count++] = x;
                    line[count++] = to;
                }
            }
            x += on + off;
        }
        if (y < height) {
            lines.add(Arrays.copyOf(line, count));
        }
        while (lines.size() < height) {
            lines.add(new int[0]);
        }
        return lines;
    }

    /**
     * Converts a 16-bit color (table 5.6) to RGBA.
     *
     * @param data the bytes
     * @param offset the index of the color
     * @param highDefinition whether to use the ITU-R BT.709 matrix
     * @return the color, {@link Palettes#TRANSPARENT} for the all-zero color
     */
    private static int color(byte[] data, int offset, boolean highDefinition) {
        var value = (data[offset] & 0xFF) << 8 | (data[offset + 1] & 0xFF);
        if (value == 0) {
            return Palettes.TRANSPARENT;
        }
        var y = (value >> 11) & 0x1F;
        var opaque = (value >> 10) & 1;
        var cr = (value >> 5) & 0x1F;
        var cb = value & 0x1F;
        return Palettes.ycbcr(y << 3, cb << 3, cr << 3, opaque == 1 ? 255 : 128, highDefinition);
    }

    /**
     * Holds a drawn picture and the canvas lines it covers.
     *
     * @param region the picture
     * @param top its first line
     * @param bottom its last line
     */
    private record Drawn(BitmapRegion region, int top, int bottom) {
    }

    /**
     * Holds a picture on the screen.
     *
     * @param region the picture
     * @param top its first line
     * @param bottom its last line
     * @param outMicros its out-cue time
     */
    private record Shown(BitmapRegion region, int top, int bottom, long outMicros) {
    }
}
