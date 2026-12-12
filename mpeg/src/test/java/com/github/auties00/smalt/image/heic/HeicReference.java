package com.github.auties00.smalt.image.heic;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.internal.heif.HeifFile;
import com.github.auties00.smalt.internal.heif.HeifGrid;
import com.github.auties00.smalt.internal.heif.HeifItem;
import com.github.auties00.smalt.internal.heif.HeifProperty;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Reconstructs HEIC images with ffmpeg as the HEVC decoder: every coded item (after the items it
 * is predicted from) is rewritten as an Annex B stream and decoded by the ffmpeg on {@code PATH},
 * and grids are stitched here, so the result is an independent reference for the samples of
 * {@link HeicDecoder} at the source bit depth.
 */
final class HeicReference {
    /**
     * Planes of one picture: luma, the two chroma planes (absent for monochrome) and alpha (absent
     * without alpha), each row-major without padding.
     */
    record Planes(int width, int height, ChromaFormat format, int depth, int[][] planes) {
        static Planes of(Picture picture) {
            return of(picture, 0, 0, picture.width(), picture.height(), true);
        }

        /**
         * Returns the rectangle of a picture without its alpha plane; the chroma rectangle starts at the chroma
         * sample covering the luma corner, which must be on a chroma sample. Unlike cropping {@link #of(Picture)},
         * it never holds the whole picture as ints.
         */
        static Planes region(Picture picture, int x, int y, int w, int h) {
            return of(picture, x, y, w, h, false);
        }

        private static Planes of(Picture picture, int x, int y, int w, int h, boolean alpha) {
            return switch (picture) {
                case YuvPicture yuv -> {
                    var format = yuv.chromaFormat();
                    var planes = new int[4][];
                    planes[0] = unpack(yuv.y(), yuv.yStride(), x, y, w, h);
                    if (format.hasChroma()) {
                        var cx = x >> format.shiftX();
                        var cy = y >> format.shiftY();
                        planes[1] = unpack(yuv.u(), yuv.uvStride(), cx, cy, format.chromaWidth(w),
                                format.chromaHeight(h));
                        planes[2] = unpack(yuv.v(), yuv.uvStride(), cx, cy, format.chromaWidth(w),
                                format.chromaHeight(h));
                    }
                    if (alpha && yuv.hasAlpha()) {
                        planes[3] = unpack(yuv.alpha(), yuv.alphaStride(), x, y, w, h);
                    }
                    yield new Planes(w, h, format, 8, planes);
                }
                case Yuv16Picture yuv -> {
                    var format = yuv.chromaFormat();
                    var planes = new int[4][];
                    planes[0] = unpack(yuv.y(), yuv.yStride(), x, y, w, h);
                    if (format.hasChroma()) {
                        var cx = x >> format.shiftX();
                        var cy = y >> format.shiftY();
                        planes[1] = unpack(yuv.u(), yuv.uvStride(), cx, cy, format.chromaWidth(w),
                                format.chromaHeight(h));
                        planes[2] = unpack(yuv.v(), yuv.uvStride(), cx, cy, format.chromaWidth(w),
                                format.chromaHeight(h));
                    }
                    if (alpha && yuv.hasAlpha()) {
                        planes[3] = unpack(yuv.alpha(), yuv.alphaStride(), x, y, w, h);
                    }
                    yield new Planes(w, h, format, yuv.bitDepth(), planes);
                }
                default -> throw new IllegalArgumentException("not a planar picture: " + picture);
            };
        }

        int chromaWidth() {
            return format.chromaWidth(width);
        }

        int chromaHeight() {
            return format.chromaHeight(height);
        }

        /**
         * Returns the rectangle of these planes; the chroma rectangle starts at the chroma sample
         * covering the luma corner.
         */
        Planes crop(int x, int y, int w, int h) {
            var out = new int[4][];
            out[0] = crop(planes[0], width, x, y, w, h);
            if (planes[1] != null) {
                var cx = x >> format.shiftX();
                var cy = y >> format.shiftY();
                out[1] = crop(planes[1], chromaWidth(), cx, cy, format.chromaWidth(w), format.chromaHeight(h));
                out[2] = crop(planes[2], chromaWidth(), cx, cy, format.chromaWidth(w), format.chromaHeight(h));
            }
            if (planes[3] != null) {
                out[3] = crop(planes[3], width, x, y, w, h);
            }
            return new Planes(w, h, format, depth, out);
        }

        /**
         * Returns the rectangle of these planes as the decoder crops a clean aperture: chroma is
         * cropped as it is when the rectangle starts on a chroma sample, and otherwise the result
         * is 4:4:4 with each pixel taking the chroma sample that covers it.
         */
        Planes cropExact(int x, int y, int w, int h) {
            if ((x & ((1 << format.shiftX()) - 1)) == 0 && (y & ((1 << format.shiftY()) - 1)) == 0) {
                return crop(x, y, w, h);
            }
            var out = new int[4][];
            out[0] = crop(planes[0], width, x, y, w, h);
            if (planes[1] != null) {
                out[1] = new int[w * h];
                out[2] = new int[w * h];
                for (var row = 0; row < h; row++) {
                    for (var col = 0; col < w; col++) {
                        var sample = ((y + row) >> format.shiftY()) * chromaWidth() + ((x + col) >> format.shiftX());
                        out[1][row * w + col] = planes[1][sample];
                        out[2][row * w + col] = planes[2][sample];
                    }
                }
            }
            if (planes[3] != null) {
                out[3] = crop(planes[3], width, x, y, w, h);
            }
            return new Planes(w, h, planes[1] == null ? format : ChromaFormat.YUV444, depth, out);
        }

        Planes withAlpha(int[] alpha) {
            var out = planes.clone();
            out[3] = alpha;
            return new Planes(width, height, format, depth, out);
        }

        private static int[] crop(int[] plane, int stride, int x, int y, int w, int h) {
            var out = new int[w * h];
            for (var row = 0; row < h; row++) {
                System.arraycopy(plane, (y + row) * stride + x, out, row * w, w);
            }
            return out;
        }

        private static int[] unpack(byte[] plane, int stride, int x, int y, int width, int height) {
            var out = new int[width * height];
            for (var row = 0; row < height; row++) {
                for (var col = 0; col < width; col++) {
                    out[row * width + col] = plane[(y + row) * stride + x + col] & 0xFF;
                }
            }
            return out;
        }

        private static int[] unpack(short[] plane, int stride, int x, int y, int width, int height) {
            var out = new int[width * height];
            for (var row = 0; row < height; row++) {
                for (var col = 0; col < width; col++) {
                    out[row * width + col] = plane[(y + row) * stride + x + col] & 0xFFFF;
                }
            }
            return out;
        }
    }

    /**
     * Receives the tiles of a grid one at a time.
     */
    @FunctionalInterface
    interface TileVisitor {
        /**
         * Receives the tile whose top left corner is at {@code (x, y)} of the output image, cropped to the part
         * inside the output image.
         */
        void tile(int x, int y, Planes tile);
    }

    private HeicReference() {
    }

    static String pixelFormat(ChromaFormat format, int depth) {
        var base = switch (format) {
            case MONOCHROME -> "gray";
            case YUV420 -> "yuv420p";
            case YUV422 -> "yuv422p";
            default -> "yuv444p";
        };
        return depth == 8 ? base : base + depth + "le";
    }

    /**
     * Converts an {@code hvcC} record and length-prefixed payloads into one Annex B stream.
     */
    static byte[] annexB(byte[] hvcC, List<byte[]> payloads) {
        var out = new ByteArrayOutputStream();
        var lengthSize = (hvcC[21] & 3) + 1;
        var arrays = hvcC[22] & 0xFF;
        var position = 23;
        for (var a = 0; a < arrays; a++) {
            var count = ((hvcC[position + 1] & 0xFF) << 8) | (hvcC[position + 2] & 0xFF);
            position += 3;
            for (var n = 0; n < count; n++) {
                var length = ((hvcC[position] & 0xFF) << 8) | (hvcC[position + 1] & 0xFF);
                position += 2;
                out.writeBytes(new byte[]{0, 0, 0, 1});
                out.write(hvcC, position, length);
                position += length;
            }
        }
        for (var payload : payloads) {
            var offset = 0;
            while (offset < payload.length) {
                var length = 0;
                for (var i = 0; i < lengthSize; i++) {
                    length = (length << 8) | (payload[offset + i] & 0xFF);
                }
                offset += lengthSize;
                out.writeBytes(new byte[]{0, 0, 0, 1});
                out.write(payload, offset, length);
                offset += length;
            }
        }
        return out.toByteArray();
    }

    /**
     * Decodes the last picture of an Annex B stream with ffmpeg.
     */
    static Planes decode(byte[] annexB, int frames, int width, int height, ChromaFormat format, int depth)
            throws IOException {
        return decode("hevc", annexB, frames, width, height, format, depth);
    }

    /**
     * Decodes the last picture of an Annex B stream of a codec ffmpeg demuxes as {@code demuxer}.
     */
    static Planes decode(String demuxer, byte[] annexB, int frames, int width, int height, ChromaFormat format,
                         int depth) throws IOException {
        return decode(demuxer, annexB, frames, width, height, format, depth, false);
    }

    /**
     * Decodes the last picture of an Annex B stream, cropped from its top left corner to {@code width x height}
     * when {@code crop} is set (a coded item showing its ispe size, smaller than the coded picture).
     */
    private static Planes decode(String demuxer, byte[] annexB, int frames, int width, int height, ChromaFormat format,
                                 int depth, boolean crop) throws IOException {
        var arguments = new ArrayList<>(List.of("-v", "error", "-f", demuxer, "-i", "pipe:0"));
        if (crop) {
            arguments.addAll(List.of("-vf", "crop=" + width + ":" + height + ":0:0:exact=1"));
        }
        arguments.addAll(List.of("-f", "rawvideo", "-pix_fmt", pixelFormat(format, depth), "-"));
        var raw = Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), annexB, arguments);
        var bytes = depth == 8 ? 1 : 2;
        var luma = width * height;
        var chroma = format.hasChroma() ? format.chromaWidth(width) * format.chromaHeight(height) : 0;
        var frameSize = (luma + 2L * chroma) * bytes;
        if (raw.length != frameSize * frames) {
            throw new AssertionError("ffmpeg returned " + raw.length + " bytes for " + frames + " " + width + "x" + height
                    + " " + pixelFormat(format, depth) + " pictures");
        }
        return planes(raw, (int) (frameSize * (frames - 1)), width, height, format, depth);
    }

    /**
     * Decodes every picture of an Annex B stream of a codec ffmpeg demuxes as {@code demuxer}, in output order.
     */
    static List<Planes> decodeAll(String demuxer, byte[] annexB, int frames, int width, int height,
                                  ChromaFormat format, int depth) throws IOException {
        var raw = Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), annexB, List.of("-v", "error", "-f", demuxer,
                "-i", "pipe:0", "-f", "rawvideo", "-pix_fmt", pixelFormat(format, depth), "-"));
        var bytes = depth == 8 ? 1 : 2;
        var chroma = format.hasChroma() ? format.chromaWidth(width) * format.chromaHeight(height) : 0;
        var frameSize = (int) (((long) width * height + 2L * chroma) * bytes);
        if (raw.length != (long) frameSize * frames) {
            throw new AssertionError("ffmpeg returned " + raw.length + " bytes for " + frames + " " + width + "x" + height
                    + " " + pixelFormat(format, depth) + " pictures");
        }
        var pictures = new ArrayList<Planes>(frames);
        for (var i = 0; i < frames; i++) {
            pictures.add(planes(raw, i * frameSize, width, height, format, depth));
        }
        return pictures;
    }

    /**
     * Decodes every picture of a file ffmpeg can demux (an image sequence) with ffmpeg.
     */
    static List<Planes> decodeFile(Path file, int width, int height, ChromaFormat format, int depth, boolean editList)
            throws IOException {
        // the first stream of more than one frame is the sequence track; image items come as one-frame streams
        var streams = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1),
                List.of("-v", "error", "-show_entries", "stream=index,nb_frames", "-of", "csv=p=0", file.toString())));
        var stream = "0";
        for (var line : streams.strip().split("\\R")) {
            var fields = line.strip().split(",");
            if (fields.length == 2 && fields[1].matches("[0-9]+") && Integer.parseInt(fields[1]) > 1) {
                stream = fields[0];
                break;
            }
        }
        var raw = Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2),
                List.of("-v", "error", "-ignore_editlist", editList ? "0" : "1", "-i", file.toString(), "-map", "0:" + stream, "-f",
                        "rawvideo", "-pix_fmt", pixelFormat(format, depth), "-"));
        var bytes = depth == 8 ? 1 : 2;
        var luma = width * height;
        var chroma = format.hasChroma() ? format.chromaWidth(width) * format.chromaHeight(height) : 0;
        var frameSize = (int) ((luma + 2L * chroma) * bytes);
        if (raw.length % frameSize != 0) {
            throw new AssertionError("ffmpeg returned " + raw.length + " bytes, not a multiple of " + frameSize);
        }
        var frames = new ArrayList<Planes>();
        for (var offset = 0; offset < raw.length; offset += frameSize) {
            frames.add(planes(raw, offset, width, height, format, depth));
        }
        return frames;
    }

    private static Planes planes(byte[] raw, int start, int width, int height, ChromaFormat format, int depth) {
        var bytes = depth == 8 ? 1 : 2;
        var luma = width * height;
        var chroma = format.hasChroma() ? format.chromaWidth(width) * format.chromaHeight(height) : 0;
        var planes = new int[4][];
        var offset = start;
        for (var plane = 0; plane < (format.hasChroma() ? 3 : 1); plane++) {
            var size = plane == 0 ? luma : chroma;
            var samples = new int[size];
            for (var i = 0; i < size; i++, offset += bytes) {
                samples[i] = bytes == 1 ? raw[offset] & 0xFF : (raw[offset] & 0xFF) | ((raw[offset + 1] & 0xFF) << 8);
            }
            planes[plane] = samples;
        }
        return new Planes(width, height, format, depth, planes);
    }

    /**
     * Converts an {@code avcC} record and length-prefixed payloads into one Annex B stream.
     */
    static byte[] annexBAvc(byte[] avcC, List<byte[]> payloads) {
        var out = new ByteArrayOutputStream();
        var lengthSize = (avcC[4] & 3) + 1;
        var position = 5;
        for (var kind = 0; kind < 2; kind++) {
            var count = kind == 0 ? avcC[position++] & 0x1F : avcC[position++] & 0xFF;
            for (var n = 0; n < count; n++) {
                var length = ((avcC[position] & 0xFF) << 8) | (avcC[position + 1] & 0xFF);
                position += 2;
                out.writeBytes(new byte[]{0, 0, 0, 1});
                out.write(avcC, position, length);
                position += length;
            }
        }
        for (var payload : payloads) {
            var offset = 0;
            while (offset < payload.length) {
                var length = 0;
                for (var i = 0; i < lengthSize; i++) {
                    length = (length << 8) | (payload[offset + i] & 0xFF);
                }
                offset += lengthSize;
                out.writeBytes(new byte[]{0, 0, 0, 1});
                out.write(payload, offset, length);
                offset += length;
            }
        }
        return out.toByteArray();
    }

    /**
     * Returns ffmpeg's reconstruction of an item at the depth and in the chroma format of a decoded picture: a grid's
     * tiles stitched together, or a coded item cropped as the decoder crops it, to its {@code ispe} size from the top
     * left corner of the coded picture, then to its clean aperture ({@code clap}, whose centre is the centre of the
     * image plus the aperture's offsets, ISO/IEC 14496-12 12.1.4).
     */
    static Planes reconstructed(MediaSource source, HeifFile file, HeifItem item, Planes actual) throws IOException,
            MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded,
            MediaException.Unsupported, InterruptedException {
        if (item.type().equals("grid")) {
            return grid(source, file, item, actual.format(), actual.depth());
        }
        var coded = coded(source, file, item, actual.format(), actual.depth());
        var extent = item.property(HeifProperty.SpatialExtent.class);
        var width = extent == null ? coded.width() : (int) Math.min(extent.width(), coded.width());
        var height = extent == null ? coded.height() : (int) Math.min(extent.height(), coded.height());
        var clap = item.property(HeifProperty.CleanAperture.class);
        var left = 0;
        var top = 0;
        if (clap != null) {
            var clapWidth = (double) clap.widthN() / clap.widthD();
            var clapHeight = (double) clap.heightN() / clap.heightD();
            var centreX = (double) clap.horizontalOffsetN() / clap.horizontalOffsetD() + (width - 1) / 2.0;
            var centreY = (double) clap.verticalOffsetN() / clap.verticalOffsetD() + (height - 1) / 2.0;
            left = (int) Math.round(centreX - (clapWidth - 1) / 2.0);
            top = (int) Math.round(centreY - (clapHeight - 1) / 2.0);
        }
        return coded.cropExact(left, top, actual.width(), actual.height());
    }

    /**
     * Decodes one HEVC item at the size of its coded picture, as ffprobe reports it, without the cropping of its
     * {@code ispe} property.
     */
    static Planes coded(MediaSource source, HeifFile file, HeifItem item, ChromaFormat format, int depth)
            throws IOException, MediaException.Malformed, MediaException.LimitExceeded, MediaException.Unsupported,
                   InterruptedException {
        var chain = new ArrayList<HeifItem>();
        for (var id : item.references("pred")) {
            chain.add(file.item(id));
        }
        chain.add(item);
        var payloads = new ArrayList<byte[]>();
        for (var coded : chain) {
            payloads.add(file.readItem(source, coded, MediaLimits.DEFAULT));
        }
        var hvcC = item.property(HeifProperty.HevcConfiguration.class).record();
        var stream = annexB(hvcC, payloads);
        var probe = new String(Oracle.run(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), stream, List.of("-v", "error",
                "-f", "hevc", "-i", "pipe:0", "-show_entries", "stream=width,height", "-of", "csv=p=0")),
                java.nio.charset.StandardCharsets.US_ASCII).strip().split("\\R")[0].split(",");
        return decode("hevc", stream, chain.size(), Integer.parseInt(probe[0].strip()),
                Integer.parseInt(probe[1].strip()), format, depth, false);
    }

    /**
     * Decodes one coded item, after the items it is predicted from, with ffmpeg.
     */
    static Planes item(MediaSource source, HeifFile file, HeifItem item, int width, int height, ChromaFormat format,
                       int depth) throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
            MediaException.Unsupported, InterruptedException {
        var chain = new ArrayList<HeifItem>();
        for (var id : item.references("pred")) {
            chain.add(file.item(id));
        }
        chain.add(item);
        var payloads = new ArrayList<byte[]>();
        for (var coded : chain) {
            payloads.add(file.readItem(source, coded, MediaLimits.DEFAULT));
        }
        // a coded picture larger than the ispe property shows its top left corner of that size
        var extent = item.property(HeifProperty.SpatialExtent.class);
        var crop = extent != null && extent.width() == width && extent.height() == height;
        if (item.type().equals("avc1")) {
            var avcC = item.property(HeifProperty.AvcConfiguration.class).record();
            return decode("h264", annexBAvc(avcC, payloads), chain.size(), width, height, format, depth, crop);
        }
        var hvcC = item.property(HeifProperty.HevcConfiguration.class).record();
        return decode("hevc", annexB(hvcC, payloads), chain.size(), width, height, format, depth, crop);
    }

    /**
     * Reconstructs a grid of coded tiles with ffmpeg decoding every tile.
     */
    static Planes grid(MediaSource source, HeifFile file, HeifItem gridItem, ChromaFormat format, int depth)
            throws IOException, MediaException.Malformed, MediaException.Unsupported.Feature,
                   MediaException.LimitExceeded, MediaException.Unsupported, InterruptedException {
        var grid = HeifGrid.parse(file.readItem(source, gridItem, MediaLimits.DEFAULT));
        var width = (int) grid.outputWidth();
        var height = (int) grid.outputHeight();
        var chromaWidth = format.chromaWidth(width);
        var out = new int[4][];
        out[0] = new int[width * height];
        if (format.hasChroma()) {
            out[1] = new int[chromaWidth * format.chromaHeight(height)];
            out[2] = new int[chromaWidth * format.chromaHeight(height)];
        }
        tiles(source, file, gridItem, format, depth, (x, y, tile) -> {
            paste(tile.planes()[0], tile.width(), out[0], width, x, y, tile.width(), tile.height());
            if (format.hasChroma()) {
                var cx = x >> format.shiftX();
                var cy = y >> format.shiftY();
                paste(tile.planes()[1], tile.chromaWidth(), out[1], chromaWidth, cx, cy, tile.chromaWidth(),
                        tile.chromaHeight());
                paste(tile.planes()[2], tile.chromaWidth(), out[2], chromaWidth, cx, cy, tile.chromaWidth(),
                        tile.chromaHeight());
            }
        });
        return new Planes(width, height, format, depth, out);
    }

    /**
     * Decodes the tiles of a grid with ffmpeg one at a time, in raster order, and hands each to the visitor
     * cropped to the output image, so that a grid larger than the heap as ints can be compared tile by tile.
     */
    static void tiles(MediaSource source, HeifFile file, HeifItem gridItem, ChromaFormat format, int depth,
                      TileVisitor visitor) throws IOException, MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded, MediaException.Unsupported,
            InterruptedException {
        var grid = HeifGrid.parse(file.readItem(source, gridItem, MediaLimits.DEFAULT));
        var ids = gridItem.references("dimg");
        var first = file.item(ids[0]).property(HeifProperty.SpatialExtent.class);
        var tileWidth = (int) first.width();
        var tileHeight = (int) first.height();
        var width = (int) grid.outputWidth();
        var height = (int) grid.outputHeight();
        for (var index = 0; index < ids.length; index++) {
            var x = (index % grid.columns()) * tileWidth;
            var y = (index / grid.columns()) * tileHeight;
            var tile = item(source, file, file.item(ids[index]), tileWidth, tileHeight, format, depth);
            visitor.tile(x, y, tile.crop(0, 0, Math.min(tileWidth, width - x), Math.min(tileHeight, height - y)));
        }
    }

    private static void paste(int[] src, int srcStride, int[] dst, int dstStride, int x, int y, int w, int h) {
        for (var row = 0; row < h; row++) {
            System.arraycopy(src, row * srcStride, dst, (y + row) * dstStride + x, w);
        }
    }
}
