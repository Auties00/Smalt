package com.github.auties00.smalt.image.webp.internal.anim;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.webp.internal.alpha.AlphaDecoder;
import com.github.auties00.smalt.image.webp.internal.color.YuvConverter;
import com.github.auties00.smalt.image.webp.internal.lossless.Vp8lDecoder;
import com.github.auties00.smalt.image.webp.internal.riff.WebpParser;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.internal.io.SourceReader;
import com.github.auties00.smalt.video.vp8.internal.Vp8;
import com.github.auties00.smalt.video.vp8.internal.Vp8FrameDecoder;

import java.util.List;

/**
 * Decodes the bitstream of one WebP image or animation frame.
 *
 * <p>Lossless frames decode to RGBA directly; lossy frames decode to Y'CbCr through the VP8 key
 * frame decoder, get the alpha plane of their {@code ALPH} chunk attached, and are converted to
 * RGBA with fancy upsampling when an RGBA result is needed.
 */
public final class FrameDecoder {
    /**
     * The fewest pixels for which the alpha plane is decoded concurrently with the color; below
     * it, handing the work over costs more than it saves.
     */
    private static final long PARALLEL_PIXELS = 128 * 128;

    /**
     * The fewest pixels for which a still picture decodes its alpha plane concurrently with the
     * color.
     */
    private static final long STILL_PARALLEL_PIXELS = 1024 * 1024;

    /**
     * Prevents instantiation.
     */
    private FrameDecoder() {
        throw new AssertionError();
    }

    /**
     * Reads a chunk payload into a new array.
     *
     * @param in     the reader over the file
     * @param ref    the payload location
     * @param limits the resource bounds checked before allocating
     * @return the payload bytes
     * @throws X if reading the input fails
     * @throws MediaException.Malformed     if the input ends early
     * @throws MediaException.LimitExceeded if the payload exceeds {@code limits}
     * @throws Y if the thread is interrupted while it waits for the input
     */
    public static <X extends Exception, Y extends Exception> byte[] read(SourceReader<X, Y> in, WebpParser.ChunkRef ref,
            MediaLimits limits) throws X, MediaException.Malformed, MediaException.LimitExceeded, Y {
        LimitChecks.checkAllocation(limits, ref.size());
        in.seek(ref.offset());
        return in.bytes(ref.size(), limits.maxBytes());
    }

    /**
     * Decodes a lossy bitstream and attaches the alpha plane of its {@code ALPH} payload.
     *
     * <p>A picture of at least {@link #STILL_PARALLEL_PIXELS} pixels with alpha decodes its alpha
     * plane concurrently with the color on the module's shared helpers.
     *
     * @param vp8    the {@code VP8 } payload
     * @param alph   the {@code ALPH} payload, or {@code null}
     * @param width  the width declared by the container
     * @param height the height declared by the container
     * @param limits the resource bounds
     * @return the 4:2:0 picture, with an alpha plane when {@code alph} is given
     * @throws MediaException.Malformed if the bitstream or the alpha data is corrupt, or the
     *                                  decoded size differs from the declared size
     *
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static YuvPicture decodeLossy(byte[] vp8, byte[] alph, int width, int height, MediaLimits limits)
            throws MediaException, InterruptedException {
        var parallel = alph != null && ParallelBands.enabled() && (long) width * height >= STILL_PARALLEL_PIXELS;
        return decodeLossy(vp8, alph, width, height, limits, parallel);
    }

    /**
     * Decodes a lossy still image as {@link #decodeLossy(byte[], byte[], int, int, MediaLimits)} does, with or
     * without the loop filter.
     *
     * @param vp8 the {@code VP8 } payload
     * @param alph the {@code ALPH} payload, or {@code null}
     * @param width the width declared by the container
     * @param height the height declared by the container
     * @param limits the resource bounds
     * @param loopFilter whether the loop filter runs; without it the color is the unfiltered reconstruction, as
     * libwebp's {@code bypass_filtering} gives it
     * @return the 4:2:0 picture, with an alpha plane when {@code alph} is given
     * @throws MediaException.Malformed if the bitstream or the alpha data is corrupt, or the decoded size differs
     * from the declared size
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static YuvPicture decodeLossyStill(byte[] vp8, byte[] alph, int width, int height, MediaLimits limits,
                                              boolean loopFilter) throws MediaException, InterruptedException {
        var parallel = alph != null && ParallelBands.enabled() && (long) width * height >= STILL_PARALLEL_PIXELS;
        return decodeLossy(vp8, alph, width, height, limits, parallel, height, loopFilter);
    }

    /**
     * Decodes the top rows of a lossy bitstream and of its {@code ALPH} payload, choosing the concurrency as
     * {@link #decodeLossy(byte[], byte[], int, int, MediaLimits)} does for the rows decoded.
     *
     * @param vp8    the {@code VP8 } payload
     * @param alph   the {@code ALPH} payload, or {@code null}
     * @param width  the width declared by the container
     * @param height the height declared by the container
     * @param limits the resource bounds
     * @param rows   the number of rows to decode, positive
     * @return the 4:2:0 picture of the rows, as
     * {@link #decodeLossy(byte[], byte[], int, int, MediaLimits, boolean, int)} returns it
     * @throws MediaException.Malformed if the bitstream or the alpha data is corrupt, or the
     *                                  decoded size differs from the declared size
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static YuvPicture decodeLossyRows(byte[] vp8, byte[] alph, int width, int height, MediaLimits limits,
                                             int rows) throws MediaException, InterruptedException {
        var shown = Math.min(rows, height);
        var parallel = alph != null && ParallelBands.enabled() && (long) width * shown >= STILL_PARALLEL_PIXELS;
        return decodeLossy(vp8, alph, width, height, limits, parallel, rows);
    }

    /**
     * Decodes a lossy bitstream and attaches the alpha plane of its {@code ALPH} payload, decoding
     * the alpha plane concurrently with the color on the module's shared helpers when allowed.
     *
     * @implNote This implementation decodes the two concurrently when allowed, the picture has at
     * least {@link #PARALLEL_PIXELS} pixels and a helper is free; the failures are then reported in
     * the sequential order: a color failure, then a size mismatch, then an alpha failure.
     *
     * @param vp8    the {@code VP8 } payload
     * @param alph   the {@code ALPH} payload, or {@code null}
     * @param width  the width declared by the container
     * @param height the height declared by the container
     * @param limits   the resource bounds
     * @param parallel whether the color and alpha may be decoded concurrently, and the color as
     *                 a pipeline
     * @return the 4:2:0 picture, with an alpha plane when {@code alph} is given
     * @throws MediaException.Malformed if the bitstream or the alpha data is corrupt, or the
     *                                  decoded size differs from the declared size
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static YuvPicture decodeLossy(byte[] vp8, byte[] alph, int width, int height, MediaLimits limits,
                                         boolean parallel) throws MediaException, InterruptedException {
        return decodeLossy(vp8, alph, width, height, limits, parallel, height);
    }

    /**
     * Decodes the top rows of a lossy bitstream and of the alpha plane of its {@code ALPH} payload, as
     * {@link #decodeLossy(byte[], byte[], int, int, MediaLimits, boolean)} decodes the whole image.
     *
     * <p>The picture is {@code width} by {@code min(rows, height)}; the data below those rows is not decoded, so
     * damage there goes undetected. The color rows equal those of the whole decode except the last three of the
     * last macroblock row decoded, when the image continues below it; the alpha rows equal them all.
     *
     * @param vp8 the {@code VP8 } payload
     * @param alph the {@code ALPH} payload, or {@code null}
     * @param width the width declared by the container
     * @param height the height declared by the container
     * @param limits the resource bounds, which bound the rows decoded
     * @param parallel whether the color and alpha may be decoded concurrently, and the color as a pipeline
     * @param rows the number of rows to decode, positive
     * @return the 4:2:0 picture of the rows, with an alpha plane when {@code alph} is given
     * @throws MediaException.Malformed if the bitstream or the alpha data is corrupt, or the decoded size differs
     * from the declared size
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static YuvPicture decodeLossy(byte[] vp8, byte[] alph, int width, int height, MediaLimits limits,
                                         boolean parallel, int rows) throws MediaException, InterruptedException {
        return decodeLossy(vp8, alph, width, height, limits, parallel, rows, true);
    }

    /**
     * Decodes the top rows of a lossy bitstream and of the alpha plane of its {@code ALPH} payload, with or without
     * the loop filter, as {@link #decodeLossy(byte[], byte[], int, int, MediaLimits, boolean, int)} decodes them
     * with it.
     *
     * @param vp8 the {@code VP8 } payload
     * @param alph the {@code ALPH} payload, or {@code null}
     * @param width the width declared by the container
     * @param height the height declared by the container
     * @param limits the resource bounds, which bound the rows decoded
     * @param parallel whether the color and alpha may be decoded concurrently, and the color as a pipeline
     * @param rows the number of rows to decode, positive
     * @param loopFilter whether the loop filter runs; without it the color is the unfiltered reconstruction, as
     * libwebp's {@code bypass_filtering} gives it
     * @return the 4:2:0 picture of the rows, with an alpha plane when {@code alph} is given
     * @throws MediaException.Malformed if the bitstream or the alpha data is corrupt, or the decoded size differs
     * from the declared size
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static YuvPicture decodeLossy(byte[] vp8, byte[] alph, int width, int height, MediaLimits limits,
                                         boolean parallel, int rows, boolean loopFilter) throws MediaException,
            InterruptedException {
        var shown = Math.min(rows, height);
        var colorRows = rows >= height ? Integer.MAX_VALUE : rows;
        if (alph == null) {
            return checkSize(decodeColor(vp8, limits, parallel, colorRows, loopFilter), width, shown);
        }
        YuvPicture picture;
        byte[] alpha;
        if (parallel && (long) width * shown >= PARALLEL_PIXELS && ParallelBands.available() > 0) {
            var parts = ParallelBands.<Object, MediaException>invokeAllInterruptibly(
                    List.<ParallelBands.InterruptibleTask<Object, MediaException>>of(
                    () -> decodeColor(vp8, limits, true, colorRows, loopFilter),
                    () -> AlphaDecoder.decode(alph, 0, alph.length, width, height, limits, shown)));
            picture = checkSize((YuvPicture) parts.get(0), width, shown);
            alpha = (byte[]) parts.get(1);
        } else {
            picture = checkSize(decodeColor(vp8, limits, parallel, colorRows, loopFilter), width, shown);
            alpha = AlphaDecoder.decode(alph, 0, alph.length, width, height, limits, shown);
        }
        return YuvPicture.builder().size(width, shown).chromaFormat(picture.chromaFormat()).color(picture.color())
                .luma(picture.y(), picture.yStride())
                .chroma(picture.u(), picture.v(), picture.uvStride())
                .alpha(alpha, width)
                .build();
    }

    /**
     * Decodes the color of a lossy image, pipelining parsing, reconstruction, and the loop filter
     * when allowed, and otherwise as {@link Vp8#decodeKeyFrame} chooses.
     *
     * @param vp8      the {@code VP8 } payload
     * @param limits   the resource bounds
     * @param parallel whether the color may be decoded as a pipeline
     * @param rows     the number of rows to decode, or {@link Integer#MAX_VALUE} for every row
     * @param loopFilter whether the loop filter runs
     * @return the 4:2:0 picture
     */
    private static YuvPicture decodeColor(byte[] vp8, MediaLimits limits, boolean parallel, int rows,
            boolean loopFilter)
            throws MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded,
            InterruptedException {
        if (!loopFilter) {
            return Vp8FrameDecoder.decodeKeyFrame(vp8, 0, vp8.length, limits, parallel, rows, false);
        }
        if (rows == Integer.MAX_VALUE) {
            return parallel ? Vp8FrameDecoder.decodeKeyFrame(vp8, 0, vp8.length, limits, true)
                    : Vp8.decodeKeyFrame(vp8, 0, vp8.length, limits);
        }
        return Vp8FrameDecoder.decodeKeyFrame(vp8, 0, vp8.length, limits, parallel, rows);
    }

    /**
     * Checks that a decoded picture has the size the container declares.
     *
     * @param picture the decoded picture
     * @param width   the declared width
     * @param height  the declared height
     * @return {@code picture}
     * @throws MediaException.Malformed if the sizes differ
     */
    private static YuvPicture checkSize(YuvPicture picture, int width, int height) throws MediaException.Malformed {
        if (picture.width() != width || picture.height() != height) {
            throw new MediaException.Malformed("VP8 frame is " + picture.width() + "x" + picture.height()
                    + ", its header declares " + width + "x" + height);
        }
        return picture;
    }

    /**
     * Decodes a frame into a region of an RGBA buffer, overwriting every pixel of the region.
     *
     * @param in       the reader over the file
     * @param image    the bitstream payload
     * @param lossless whether the bitstream is VP8L
     * @param alpha    the {@code ALPH} payload of a lossy frame, or {@code null}
     * @param width    the frame width
     * @param height   the frame height
     * @param limits   the resource bounds
     * @param dst      the RGBA destination
     * @param offset   the index of the first byte of the region
     * @param stride   the distance in bytes between destination rows
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the frame is corrupt
     * @throws MediaException if the content cannot be handled for another reason
     * @throws Y if the thread is interrupted while it waits for the input
     * @throws InterruptedException if the thread is interrupted
     */
    public static <X extends Exception, Y extends Exception> void decodeInto(SourceReader<X, Y> in,
            WebpParser.ChunkRef image, boolean lossless, WebpParser.ChunkRef alpha, int width, int height,
            MediaLimits limits, byte[] dst, int offset, int stride) throws X, MediaException, Y, InterruptedException {
        decodeInto(in, image, lossless, alpha, width, height, limits, dst, offset, stride, false);
    }

    /**
     * Decodes one frame's bitstream and alpha into an RGBA region, decoding a lossy frame's alpha
     * plane concurrently with its color on the module's shared helpers when allowed.
     *
     * @param in       the file reader
     * @param image    the {@code VP8 } or {@code VP8L} chunk
     * @param lossless whether the image is {@code VP8L}
     * @param alpha    the {@code ALPH} chunk of a lossy image, or {@code null}
     * @param width    the frame width
     * @param height   the frame height
     * @param limits   the resource bounds
     * @param dst      the RGBA destination
     * @param offset   the index of the region's first byte
     * @param stride   the distance in bytes between the region's rows
     * @param parallel whether a lossy frame may be decoded on several threads, and otherwise as a
     *                 still image is
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the frame is corrupt
     * @throws MediaException if the content cannot be handled for another reason
     * @throws Y if the thread is interrupted while it waits for the input
     * @throws InterruptedException if the thread is interrupted
     */
    public static <X extends Exception, Y extends Exception> void decodeInto(SourceReader<X, Y> in,
            WebpParser.ChunkRef image, boolean lossless, WebpParser.ChunkRef alpha, int width, int height,
            MediaLimits limits, byte[] dst, int offset, int stride, boolean parallel) throws X, MediaException, Y,
            InterruptedException {
        var payload = read(in, image, limits);
        if (lossless) {
            var header = Vp8lDecoder.decodeRgbaInto(payload, 0, payload.length, limits, dst, offset, stride);
            if (header[0] != width || header[1] != height) {
                throw new MediaException.Malformed("VP8L frame size changed while decoding");
            }
            return;
        }
        var alph = alpha == null ? null : read(in, alpha, limits);
        var picture = parallel ? decodeLossy(payload, alph, width, height, limits, true)
                : decodeLossy(payload, alph, width, height, limits);
        YuvConverter.toRgba(picture, dst, offset, stride);
    }
}
