package com.github.auties00.smalt.video.av1;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.internal.codec.EncoderInput;
import com.github.auties00.smalt.internal.codec.RealtimeEncoderClock;
import com.github.auties00.smalt.internal.heif.EncodeImage;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.video.av1.internal.DequantTables;
import com.github.auties00.smalt.video.av1.internal.encoder.LargeScaleTileEngine;
import com.github.auties00.smalt.video.av1.internal.encoder.StreamFormat;
import com.github.auties00.smalt.video.av1.internal.encoder.StreamTiming;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;

/**
 * Encodes light fields for the large scale tile decoding of the AV1 specification (Annex D, section
 * 7.3): a camera array's views are coded as tiles predicted from a few anchor frames, and a decoder
 * decodes any selection of tiles, from any views, without decoding the views themselves.
 *
 * <p>The stream has two parts. {@link #encodeAnchor} codes the anchor frames, ordinary shown key
 * frames that any AV1 decoder decodes; a large scale tile decoder decodes them, then passes the
 * pictures to {@link Av1Decoder#setAnchorFrames}, anchor frame {@code i} being the {@code i}-th one
 * coded. {@link #encodeTileList} then codes tile list OBUs: each names, for every tile it holds, an
 * anchor frame and a tile position, and holds that tile of a camera view coded with the anchor frame
 * as its reference; the decoder outputs the tiles of each tile list side by side in one frame. The
 * first tile list after the anchor frames is preceded by the camera frame header the tiles are
 * decoded with, an inter frame header that a large scale tile decoder reads and does not decode.
 * Packets hold low-overhead OBUs: the anchor frames' packets are key frame temporal units, the
 * tile lists' packets temporal units of their own.
 *
 * <p>The options give the picture format and color ({@link Av1EncoderOptions#chromaFormat()},
 * {@link Av1EncoderOptions#bitDepth()}, {@link Av1EncoderOptions#color()}), the constant
 * {@link Av1EncoderOptions#quality()} of every frame, the {@link Av1EncoderOptions#speed()} (the
 * intra-only search of the anchor frames, the real-time search of the camera views), the tile
 * layout ({@link Av1EncoderOptions#tileColumnsLog2()}, {@link Av1EncoderOptions#tileRowsLog2()}),
 * the {@link Av1EncoderOptions#threads()}, the {@link Av1EncoderOptions#limits()} and the packets'
 * {@link Av1EncoderOptions#frameRate()} and {@link Av1EncoderOptions#timeBase()}; the other options
 * do not apply. The large scale tile decoding process needs tiles of one size: the picture width
 * and height, rounded up to a multiple of 8, must be whole numbers of tiles, which uniform tiles
 * of 64 samples times a power of two give.
 *
 * <p>Pictures are coded as they are when they are a {@link YuvPicture} (at 8 bits) or a
 * {@link Yuv16Picture} of the options' depth in the options' chroma format with the matrix and range
 * of their color, and are converted first otherwise.
 *
 * <p>An encoder is used by one thread at a time.
 *
 * @implNote This implementation codes the tiles of a camera view and anchor frame by coding the
 * whole view as an inter frame that predicts only from the anchor frame, with no CDF adaptation,
 * no reference frame motion vectors and no in-loop filters, and taking the listed tiles' data: AV1
 * tiles are coded independently, and a large scale tile decoder decodes each one alone. It follows
 * the layout of libaom's light field examples ({@code examples/lightfield_encoder.c},
 * {@code examples/lightfield_bitstream_parsing.c}), which write the tile list OBUs from the camera
 * frames of its {@code large_scale_tile} mode.
 */
public final class Av1LargeScaleTileEncoder implements AutoCloseable {
    /**
     * The most anchor frames of a stream.
     */
    public static final int MAX_ANCHOR_FRAMES = LargeScaleTileEngine.MAX_ANCHOR_FRAMES;

    /**
     * The most tiles of a tile list.
     */
    public static final int MAX_TILES_PER_LIST = LargeScaleTileEngine.MAX_TILES;

    /**
     * The options.
     */
    private final Av1EncoderOptions options;

    /**
     * The picture width.
     */
    private final int width;

    /**
     * The picture height.
     */
    private final int height;

    /**
     * The coding engine.
     */
    private final LargeScaleTileEngine engine;

    /**
     * The timestamps and counters of the packets.
     */
    private final RealtimeEncoderClock clock;

    /**
     * The pool scope of the encoder's work.
     */
    private final ParallelBands.Operation operation = new ParallelBands.Operation();

    /**
     * Whether {@link #close()} was called.
     */
    private boolean closed;

    /**
     * One tile of a tile list: the tile at a row and column of a camera view, coded with an anchor
     * frame as its reference.
     *
     * @param camera the camera view, of the encoder's picture size
     * @param anchor the index of the anchor frame, in the order {@link #encodeAnchor} coded them
     * @param row the tile row, from 0 to {@link #tileRows()} - 1
     * @param column the tile column, from 0 to {@link #tileColumns()} - 1
     */
    public record Tile(Picture camera, int anchor, int row, int column) {
        /**
         * Checks the tile's fields.
         *
         * @throws NullPointerException if {@code camera} is {@code null}
         */
        public Tile {
            Objects.requireNonNull(camera, "camera");
        }
    }

    /**
     * Constructs an encoder of light fields of a picture size.
     *
     * @param width the picture width in pixels, positive
     * @param height the picture height in pixels, positive
     * @param options the encoder settings, with a {@linkplain Av1EncoderOptions#quality() quality}
     * @throws IllegalArgumentException if a dimension is not positive, the options have no quality,
     * or the tiles of the layout would differ in size
     * @throws com.github.auties00.smalt.exception.MediaException.LimitExceeded if the picture exceeds the
     * options' limits
     */
    public Av1LargeScaleTileEncoder(int width, int height, Av1EncoderOptions options)
            throws MediaException.LimitExceeded {
        this.options = Objects.requireNonNull(options, "options");
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("invalid picture size " + width + "x" + height);
        }
        if (options.quality().isEmpty()) {
            throw new IllegalArgumentException("a light field is coded at a constant quality");
        }
        LimitChecks.checkPictureLimits(options.limits(), width, height);
        this.width = width;
        this.height = height;
        var format = new StreamFormat(options.chromaFormat(), options.bitDepth(), options.color(), false,
                Av1ScreenContent.NEVER, StreamTiming.NONE, 8);
        this.engine = new LargeScaleTileEngine(width, height, format,
                DequantTables.qualityToQindex(options.quality().getAsInt()),
                options.speed().level(Av1EncoderUsage.ALL_INTRA), options.speed().level(Av1EncoderUsage.REALTIME),
                options.tileColumnsLog2(), options.tileRowsLog2(), options.threads(), options.limits());
        this.clock = new RealtimeEncoderClock(options.frameRate(), options.timeBase());
    }

    /**
     * {@return the number of tile columns of the camera views}
     */
    public int tileColumns() {
        return engine.tileColumns();
    }

    /**
     * {@return the number of tile rows of the camera views}
     */
    public int tileRows() {
        return engine.tileRows();
    }

    /**
     * {@return the number of anchor frames coded}
     */
    public int anchorCount() {
        return engine.anchorCount();
    }

    /**
     * {@return the {@code av1C} codec configuration record of the stream: the four bytes describing
     * the sequence header, followed by the sequence header OBU}
     */
    public byte[] codecConfig() {
        return engine.codecConfigurationRecord();
    }

    /**
     * Codes an anchor frame as a shown key frame. Anchor frames may also follow tile lists: the tile
     * lists after them are preceded by a new camera frame header, and {@link Tile#anchor()} keeps
     * counting from the first anchor frame of the stream; a decoder returns to the general decoding
     * process ({@link Av1Decoder#setAnchorFrames} with no frames) to decode them, then sets every
     * anchor frame coded so far.
     *
     * @param picture the anchor picture, of the encoder's size
     * @return the packet: a key frame temporal unit with the sequence header
     * @throws IllegalArgumentException if the picture size differs from the encoder's
     * @throws IllegalStateException if the encoder is closed or {@link #MAX_ANCHOR_FRAMES} anchor
     * frames are coded
     * @throws MediaException.Unsupported if the picture has no form the encoder codes, such as ink
     * separations or Y'CbCr samples whose matrix has no fixed-point coefficients
     * @throws MediaException.CapacityExceeded if the coded frame exceeds 2 GiB
     * @throws InterruptedException if the thread is interrupted
     */
    public Packet encodeAnchor(Picture picture)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(picture, "picture");
        checkOpen();
        checkSize(picture);
        ParallelBands.checkStop();
        try (var _ = ParallelBands.operation(operation)) {
            EncodeImage image;
            try {
                image = EncodeImage.of("av1", coded(picture), options.chromaFormat(), options.bitDepth(),
                        options.color(), false, false);
            } catch (MediaException.CapacityExceeded exception) {
                throw EncoderInput.oversized(exception);
            }
            var chromaWidth = image.chromaWidth();
            var data = engine.encodeAnchor(image.planes(), new int[]{image.width(), chromaWidth, chromaWidth});
            return clock.coded(data, clock.clock().resolve(Packet.NO_TIMESTAMP, 0), true);
        }
    }

    /**
     * Codes a tile list: each tile coded from its camera view with its anchor frame as the
     * reference, laid out in raster order in an output frame of {@code widthInTiles} by
     * {@code heightInTiles} tiles. Tiles of the same camera view object and anchor frame share one
     * coding of the view.
     *
     * @param widthInTiles the width of the output frame, in tiles, 1 to 256
     * @param heightInTiles the height of the output frame, in tiles, 1 to 256
     * @param tiles the tiles, 1 to {@link #MAX_TILES_PER_LIST} and at most
     * {@code widthInTiles * heightInTiles}
     * @return the packet: a temporal unit with the camera frame header, for the first tile list after
     * anchor frames, and the tile list OBU
     * @throws IllegalArgumentException if a count is out of range, a tile names an anchor frame that
     * was not coded or a tile position outside the views, or a view's size differs from the
     * encoder's
     * @throws IllegalStateException if the encoder is closed or no anchor frame was coded
     * @throws MediaException.Unsupported if a camera view has no form the encoder codes, such as ink
     * separations or Y'CbCr samples whose matrix has no fixed-point coefficients
     * @throws MediaException.CapacityExceeded if a coded tile exceeds the 65536 bytes a tile list entry
     * holds; smaller tiles or a lower quality code it
     * @throws InterruptedException if the thread is interrupted
     */
    public Packet encodeTileList(int widthInTiles, int heightInTiles, List<Tile> tiles)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(tiles, "tiles");
        checkOpen();
        ParallelBands.checkStop();
        if (engine.anchorCount() == 0) {
            throw new IllegalStateException("a tile list needs anchor frames");
        }
        if (widthInTiles < 1 || widthInTiles > 256 || heightInTiles < 1 || heightInTiles > 256) {
            throw new IllegalArgumentException("an output frame of " + widthInTiles + "x" + heightInTiles
                    + " tiles is outside 1x1 to 256x256");
        }
        if (tiles.isEmpty() || tiles.size() > MAX_TILES_PER_LIST || tiles.size() > widthInTiles * heightInTiles) {
            throw new IllegalArgumentException(tiles.size() + " tiles do not fit a tile list of an output frame of "
                    + widthInTiles + "x" + heightInTiles + " tiles (at most " + MAX_TILES_PER_LIST + ")");
        }
        var converted = new IdentityHashMap<Picture, Picture>();
        var engineTiles = new ArrayList<LargeScaleTileEngine.Tile>(tiles.size());
        for (var tile : tiles) {
            if (tile.anchor() < 0 || tile.anchor() >= engine.anchorCount()) {
                throw new IllegalArgumentException("anchor frame " + tile.anchor() + " of " + engine.anchorCount());
            }
            if (tile.row() < 0 || tile.row() >= tileRows() || tile.column() < 0 || tile.column() >= tileColumns()) {
                throw new IllegalArgumentException("tile " + tile.row() + "," + tile.column() + " outside the "
                        + tileRows() + "x" + tileColumns() + " tiles of a view");
            }
            checkSize(tile.camera());
            var view = converted.get(tile.camera());
            if (view == null) {
                view = coded(tile.camera());
                converted.put(tile.camera(), view);
            }
            engineTiles.add(new LargeScaleTileEngine.Tile(view, tile.anchor(), tile.row(), tile.column()));
        }
        try (var _ = ParallelBands.operation(operation)) {
            var data = engine.encodeTileList(widthInTiles, heightInTiles, engineTiles);
            return clock.coded(data, clock.clock().resolve(Packet.NO_TIMESTAMP, 0), false);
        }
    }

    /**
     * Returns a picture in the coded format: the options' chroma format with the matrix and range of
     * the options' color, a {@link YuvPicture} at 8 bits and a {@link Yuv16Picture} of the options'
     * depth above.
     *
     * @param picture the picture to encode
     * @return the picture itself when it has that format, otherwise a converted copy
     * @throws MediaException.Unsupported if the picture has no form the encoder codes
     */
    private Picture coded(Picture picture) throws MediaException.Unsupported {
        var color = options.color();
        var format = options.chromaFormat();
        var depth = options.bitDepth();
        try {
            if (depth == 8) {
                return picture instanceof YuvPicture yuv && yuv.chromaFormat() == format
                        && sameSamples(yuv.color(), color) ? yuv : ImageOps.toYuv(picture, format, color);
            }
            return picture instanceof Yuv16Picture yuv && yuv.chromaFormat() == format && yuv.bitDepth() == depth
                    && sameSamples(yuv.color(), color) ? yuv : ImageOps.toYuv16(picture, format, color, depth);
        } catch (MediaException.CapacityExceeded exception) {
            throw EncoderInput.oversized(exception);
        }
    }

    /**
     * Returns whether two color descriptions give the same Y'CbCr samples for the same image.
     *
     * @param first one description
     * @param second the other description
     * @return {@code true} when the matrix and the range match
     */
    private static boolean sameSamples(ColorInfo first, ColorInfo second) {
        return first.matrix() == second.matrix() && first.range() == second.range();
    }

    /**
     * Checks that a picture has the encoder's size.
     *
     * @param picture the picture to check
     * @throws IllegalArgumentException if the size differs
     */
    private void checkSize(Picture picture) {
        if (picture.width() != width || picture.height() != height) {
            throw new IllegalArgumentException("picture is " + picture.width() + "x" + picture.height()
                    + ", encoder expects " + width + "x" + height);
        }
    }

    /**
     * Checks that the encoder is open.
     *
     * @throws IllegalStateException if the encoder is closed
     */
    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("encoder is closed");
        }
    }

    /**
     * Releases the anchor frames' reconstructions; closing twice has no effect.
     */
    @Override
    public void close() {
        if (!closed) {
            closed = true;
            engine.close();
        }
    }
}
