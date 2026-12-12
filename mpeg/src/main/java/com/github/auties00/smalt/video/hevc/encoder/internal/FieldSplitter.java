package com.github.auties00.smalt.video.hevc.encoder.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChannelPicture;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Rgba16Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.internal.codec.EncoderInput;

/**
 * Splits an interlaced frame into its two fields: the top field holds the frame's rows 0, 2, 4 and so on, the
 * bottom field rows 1, 3, 5 and so on, in every plane.
 *
 * <p>The chroma rows of a 4:2:0 frame alternate between the fields as its luma rows do, the convention of
 * interlaced 4:2:0 video: chroma row {@code 2k} belongs to the top field and row {@code 2k + 1} to the bottom
 * field. A field whose chroma plane needs one row more than its share of the frame's (a field of an odd height)
 * repeats its last chroma row. Every picture keeps its representation, except channel pictures, which are first
 * converted to 16-bit RGB; the alpha plane of a Y'CbCr frame is dropped, as the encoder ignores alpha. Instances
 * are not thread-safe.
 */
final class FieldSplitter {
    /**
     * Constructs a splitter.
     */
    FieldSplitter() {
    }

    /**
     * Splits a frame of an even height into its fields.
     *
     * @param frame the interlaced frame to split
     * @return the top field and the bottom field, each half the frame's height
     */
    Picture[] split(Picture frame) {
        var width = frame.width();
        var height = frame.height() / 2;
        return switch (frame) {
            case YuvPicture yuv -> {
                var fields = new Picture[2];
                for (var parity = 0; parity < 2; parity++) {
                    var field = YuvPicture.allocate(width, height, yuv.chromaFormat(), false, yuv.color());
                    rows(yuv.y(), yuv.yStride(), yuv.height(), field.y(), field.yStride(), width, height, parity);
                    if (field.chromaHeight() > 0) {
                        rows(yuv.u(), yuv.uvStride(), yuv.chromaHeight(), field.u(), field.uvStride(),
                                field.chromaWidth(), field.chromaHeight(), parity);
                        rows(yuv.v(), yuv.uvStride(), yuv.chromaHeight(), field.v(), field.uvStride(),
                                field.chromaWidth(), field.chromaHeight(), parity);
                    }
                    fields[parity] = field;
                }
                yield fields;
            }
            case Yuv16Picture yuv -> {
                var fields = new Picture[2];
                for (var parity = 0; parity < 2; parity++) {
                    var field = Yuv16Picture.allocate(width, height, yuv.chromaFormat(), yuv.bitDepth(), false,
                            yuv.color());
                    rows(yuv.y(), yuv.yStride(), yuv.height(), field.y(), field.yStride(), width, height, parity);
                    if (field.chromaHeight() > 0) {
                        rows(yuv.u(), yuv.uvStride(), yuv.chromaHeight(), field.u(), field.uvStride(),
                                field.chromaWidth(), field.chromaHeight(), parity);
                        rows(yuv.v(), yuv.uvStride(), yuv.chromaHeight(), field.v(), field.uvStride(),
                                field.chromaWidth(), field.chromaHeight(), parity);
                    }
                    fields[parity] = field;
                }
                yield fields;
            }
            case RgbaPicture rgba -> {
                var fields = new Picture[2];
                for (var parity = 0; parity < 2; parity++) {
                    var field = RgbaPicture.allocate(width, height, rgba.hasAlpha());
                    rows(rgba.pixels(), rgba.stride(), rgba.height(), field.pixels(), field.stride(), 4 * width,
                            height, parity);
                    fields[parity] = field;
                }
                yield fields;
            }
            case Rgba16Picture rgba -> {
                var fields = new Picture[2];
                for (var parity = 0; parity < 2; parity++) {
                    var field = Rgba16Picture.allocate(width, height, rgba.hasAlpha());
                    rows(rgba.pixels(), rgba.stride(), rgba.height(), field.pixels(), field.stride(), 4 * width,
                            height, parity);
                    fields[parity] = field;
                }
                yield fields;
            }
            case ChannelPicture channels -> {
                try {
                    yield split(ImageOps.toRgba16(channels));
                } catch (MediaException.Unsupported exception) {
                    throw EncoderInput.unconvertible(exception);
                } catch (MediaException.CapacityExceeded exception) {
                    throw EncoderInput.oversized(exception);
                }
            }
        };
    }

    /**
     * Returns the row of a frame plane that a row of a field plane takes.
     *
     * @param row the field row
     * @param parity 0 for the top field, 1 for the bottom field
     * @param rows the number of rows of the frame plane
     * @return the frame row: {@code 2 * row + parity}, or the field's last row of the frame when the frame plane
     * has fewer rows
     */
    private static int source(int row, int parity, int rows) {
        var last = rows - 1;
        if ((last & 1) != parity) {
            last--;
        }
        return Math.max(0, Math.min(2 * row + parity, last));
    }

    /**
     * Copies the rows of one field of an 8-bit plane.
     *
     * @param from the frame plane
     * @param fromStride the row stride of the frame plane
     * @param fromRows the number of rows of the frame plane
     * @param to the field plane
     * @param toStride the row stride of the field plane
     * @param width the samples per row
     * @param rows the number of rows of the field plane
     * @param parity 0 for the top field, 1 for the bottom field
     */
    private static void rows(byte[] from, int fromStride, int fromRows, byte[] to, int toStride, int width, int rows,
                             int parity) {
        for (var row = 0; row < rows; row++) {
            System.arraycopy(from, source(row, parity, fromRows) * fromStride, to, row * toStride, width);
        }
    }

    /**
     * Copies the rows of one field of a 16-bit plane.
     *
     * @param from the frame plane
     * @param fromStride the row stride of the frame plane
     * @param fromRows the number of rows of the frame plane
     * @param to the field plane
     * @param toStride the row stride of the field plane
     * @param width the samples per row
     * @param rows the number of rows of the field plane
     * @param parity 0 for the top field, 1 for the bottom field
     */
    private static void rows(short[] from, int fromStride, int fromRows, short[] to, int toStride, int width,
                             int rows, int parity) {
        for (var row = 0; row < rows; row++) {
            System.arraycopy(from, source(row, parity, fromRows) * fromStride, to, row * toStride, width);
        }
    }
}
