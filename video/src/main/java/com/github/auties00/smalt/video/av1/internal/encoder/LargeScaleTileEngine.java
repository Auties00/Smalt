package com.github.auties00.smalt.video.av1.internal.encoder;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.video.av1.internal.Av1Picture;
import com.github.auties00.smalt.video.av1.internal.FrameHeader;
import com.github.auties00.smalt.video.av1.internal.Obu;
import com.github.auties00.smalt.video.av1.internal.SequenceHeader;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Codes the light fields of the large scale tile use case of the AV1 specification (Annex D):
 * anchor frames, coded as ordinary key frames, and tile list OBUs (5.12) whose tiles are coded from
 * a camera picture with an anchor frame as their only reference, under one camera frame header.
 *
 * <p>The camera frame header codes an inter frame whose seven references all name slot 0, the slot
 * a decoder replaces by the anchor frame of each tile (7.3), with no reference frame motion
 * vectors, no CDF adaptation ({@code disable_cdf_update}), no primary reference frame, no in-loop
 * filters and tiles of one size. A tile is coded by coding the whole camera picture as that frame,
 * with the anchor frame's reconstruction in every reference slot and the slots' headers those of the
 * last anchor frame, which a decoder holds once it has decoded the anchor frames; the frame is then
 * discarded, so the slots never change. Every camera frame is coded with the same parameters and
 * reference headers, so its header equals the camera frame header in every field its tiles are
 * decoded with.
 *
 * <p>An instance is used by one thread at a time.
 */
public final class LargeScaleTileEngine implements AutoCloseable {
    /**
     * The largest number of anchor frames ({@code anchor_frame_idx} below 128, as libaom's decoder
     * takes them).
     */
    public static final int MAX_ANCHOR_FRAMES = 128;

    /**
     * The largest number of tiles of one tile list, as libaom's decoder takes them
     * ({@code MAX_TILES}).
     */
    public static final int MAX_TILES = 512;

    /**
     * The largest coded tile a tile list entry holds ({@code tile_data_size_minus_1} is 16 bits).
     */
    public static final int MAX_TILE_BYTES = 1 << 16;

    /**
     * The picture width.
     */
    private final int width;

    /**
     * The picture height.
     */
    private final int height;

    /**
     * The inter frame encoder of the camera frames, which holds the sequence header.
     */
    private final FrameEncoder frame;

    /**
     * The quantizer index of every frame.
     */
    private final int qindex;

    /**
     * The speed level of the anchor frames' still search, 0 to 10.
     */
    private final int stillSpeed;

    /**
     * The speed level of the camera frames' real-time search, 7 to 10.
     */
    private final int interSpeed;

    /**
     * The number of threads, 0 for the shared pool.
     */
    private final int threads;

    /**
     * The allocation limits.
     */
    private final MediaLimits limits;

    /**
     * The base-2 logarithm of the tile columns.
     */
    private final int tileColsLog2;

    /**
     * The base-2 logarithm of the tile rows.
     */
    private final int tileRowsLog2;

    /**
     * The number of tile columns of the camera frame.
     */
    private final int tileCols;

    /**
     * The number of tile rows of the camera frame.
     */
    private final int tileRows;

    /**
     * The reconstruction of each anchor frame, retained.
     */
    private final List<Av1Picture> anchors = new ArrayList<>();

    /**
     * The header of the last anchor frame, which every reference slot of a decoder holds after the
     * anchor frames, or {@code null} before the first.
     */
    private FrameHeader lastAnchor;

    /**
     * Whether the camera frame header was written since the last anchor frame.
     */
    private boolean headerWritten;

    /**
     * The parameters of every camera frame.
     */
    private final FrameParams camera = new FrameParams();

    /**
     * Creates the engine of a picture size.
     *
     * @param width the picture width
     * @param height the picture height
     * @param format the picture format and color of the stream
     * @param qindex the quantizer index, 1 to 255
     * @param stillSpeed the speed level of the anchor frames, 0 to 10
     * @param interSpeed the speed level of the camera frames, 7 to 10
     * @param tileColsLog2 the base-2 logarithm of the tile columns
     * @param tileRowsLog2 the base-2 logarithm of the tile rows
     * @param threads the number of threads, 0 for the shared pool
     * @param limits the allocation limits
     * @throws IllegalArgumentException if the tiles of the layout differ in size: the picture
     * width and height, rounded up to 8 samples, must be whole numbers of tiles
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     */
    public LargeScaleTileEngine(int width, int height, StreamFormat format, int qindex, int stillSpeed,
                                int interSpeed, int tileColsLog2, int tileRowsLog2, int threads, MediaLimits limits)
            throws MediaException.LimitExceeded {
        this.width = width;
        this.height = height;
        this.qindex = Math.clamp(qindex, 1, 255);
        this.stillSpeed = Math.clamp(stillSpeed, 0, 10);
        this.interSpeed = Math.clamp(interSpeed, 7, 10);
        this.threads = threads;
        this.limits = limits;
        var sbCols = (width + 63) >> 6;
        var sbRows = (height + 63) >> 6;
        var tiling = new FrameHeader();
        ObuWriter.uniformTiling(tiling, sbCols, sbRows, tileColsLog2, tileRowsLog2);
        this.tileColsLog2 = tiling.tilingLog2Cols;
        this.tileRowsLog2 = tiling.tilingLog2Rows;
        this.tileCols = tileCount(sbCols, this.tileColsLog2, ((width + 7) >> 3) << 3, "width");
        this.tileRows = tileCount(sbRows, this.tileRowsLog2, ((height + 7) >> 3) << 3, "height");
        var seq = Av1RtEncoder.sequenceHeader(width, height, format, 1);
        seq.refFrameMvs = false;
        this.frame = new FrameEncoder(width, height, seq, limits);
        if (StillSettings.of(this.qindex, this.stillSpeed).intrabc) {
            IntraBcHash.checkLimits(width, height, limits);
        }
        var p = camera;
        p.key = false;
        p.errorResilient = false;
        p.disableCdfUpdate = true;
        p.primaryRefFrame = FrameHeader.PRIMARY_REF_NONE;
        p.refreshFlags = 0;
        for (var i = 0; i < 7; i++) {
            p.refIdx[i] = 0;
        }
        p.refSearch = 1;
        p.refFrameMvs = false;
        p.referenceSelect = false;
        p.skipMode = false;
        p.warpedMotion = false;
        p.segmentation = false;
        p.screenContent = false;
        p.allowHighPrecisionMv = false;
        p.interpFilter = 0;
        p.txSwitchable = true;
        p.qindex = this.qindex;
        p.speed = this.interSpeed;
        p.threads = threads;
        p.tileColsLog2 = this.tileColsLog2;
        p.tileRowsLog2 = this.tileRowsLog2;
        p.temporalDelimiter = false;
        p.showFrame = true;
    }

    /**
     * Returns the number of tiles along one axis of a uniform layout, checking that they all have
     * one size, as the large scale tile decoding process needs.
     *
     * @param sbs the picture size in 64x64 superblocks
     * @param log2 the base-2 logarithm of the tiles requested along the axis
     * @param span the picture size rounded up to 8 samples ({@code MiCols * MI_SIZE})
     * @param axis the axis name, for the message
     * @return the number of tiles
     * @throws IllegalArgumentException if the last tile is smaller than the others
     */
    private static int tileCount(int sbs, int log2, int span, String axis) {
        var tileSbs = (sbs + (1 << log2) - 1) >> log2;
        var count = (sbs + tileSbs - 1) / tileSbs;
        if (span != count * tileSbs * 64) {
            throw new IllegalArgumentException("the picture " + axis + " of " + span + " samples (rounded up to 8) "
                    + "is not a whole number of " + tileSbs * 64 + "-sample tiles");
        }
        return count;
    }

    /**
     * {@return the number of tile columns of the camera frame}
     */
    public int tileColumns() {
        return tileCols;
    }

    /**
     * {@return the number of tile rows of the camera frame}
     */
    public int tileRows() {
        return tileRows;
    }

    /**
     * {@return the number of anchor frames coded}
     */
    public int anchorCount() {
        return anchors.size();
    }

    /**
     * Returns the stream's sequence header.
     *
     * @return the sequence header
     */
    public SequenceHeader sequenceHeader() {
        return frame.sequenceHeader();
    }

    /**
     * Returns the {@code av1C} codec configuration record of the stream.
     *
     * @return the record
     */
    public byte[] codecConfigurationRecord() {
        return ObuWriter.av1Config(frame.sequenceHeader(), frame.sequenceHeaderObu());
    }

    /**
     * Codes one anchor frame as a shown key frame with the still image search.
     *
     * @param planes the picture's planes at the stream's bit depth, U and V {@code null} for
     * monochrome
     * @param strides the row stride of each plane
     * @return the temporal unit: a temporal delimiter, the sequence header and the frame
     * @throws IllegalStateException if {@link #MAX_ANCHOR_FRAMES} anchor frames are coded
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    public byte[] encodeAnchor(short[][] planes, int[] strides)
            throws MediaException.CapacityExceeded, InterruptedException {
        if (anchors.size() == MAX_ANCHOR_FRAMES) {
            throw new IllegalStateException("a light field holds at most " + MAX_ANCHOR_FRAMES + " anchor frames");
        }
        var settings = StillSettings.of(qindex, stillSpeed).threads(threads);
        byte[] obu;
        Av1Picture recon;
        FrameHeader header;
        StillFrameEncoder encoder;
        try {
            encoder = new StillFrameEncoder(width, height, frame.sequenceHeader(), settings, limits);
        } catch (MediaException.LimitExceeded exception) {
            throw new AssertionError("the constructor checked this geometry and its intra block copy index against"
                    + " the same limits", exception);
        }
        try (var still = encoder) {
            obu = still.encodeKeyFrame(planes, strides, anchors.size());
            recon = still.reconstruction().retain();
            header = still.header();
        }
        anchors.add(recon);
        lastAnchor = header;
        headerWritten = false;
        var out = new ByteArrayOutputStream(obu.length + 64);
        ObuWriter.writeTemporalDelimiter(out);
        var seqObu = frame.sequenceHeaderObu();
        ObuWriter.writeObu(out, Obu.OBU_SEQ_HDR, seqObu, 0, seqObu.length);
        out.writeBytes(obu);
        return out.toByteArray();
    }

    /**
     * One tile of a tile list: the tile at a row and column of a camera picture, predicted from an
     * anchor frame.
     *
     * @param camera the camera picture, of the stream's size, chroma format and bit depth
     * @param anchor the anchor frame index
     * @param row the tile row
     * @param column the tile column
     */
    public record Tile(Picture camera, int anchor, int row, int column) {
    }

    /**
     * Codes a tile list OBU: every tile coded from its camera picture with its anchor frame as the
     * reference. The tiles of one camera picture and anchor frame are coded from one coding of the
     * camera frame.
     *
     * @param widthInTiles the width of the tile list's output frame, in tiles, 1 to 256
     * @param heightInTiles the height of the output frame, in tiles, 1 to 256
     * @param tiles the tiles, in the output frame's raster order, at most {@link #MAX_TILES} and at
     * most the output frame's tiles; their indices are checked
     * @return the temporal unit: a temporal delimiter, the camera frame header OBU when it was not
     * written since the last anchor frame, and the tile list OBU
     * @throws MediaException.CapacityExceeded if a coded tile exceeds {@link #MAX_TILE_BYTES}
     * @throws InterruptedException if the thread is interrupted
     */
    public byte[] encodeTileList(int widthInTiles, int heightInTiles, List<Tile> tiles)
            throws MediaException.CapacityExceeded, InterruptedException {
        var count = tiles.size();
        var coded = new byte[count][];
        var done = new boolean[count];
        byte[] header = null;
        for (var i = 0; i < count; i++) {
            if (done[i]) {
                continue;
            }
            var tile = tiles.get(i);
            frame.installKeyFrame(anchors.get(tile.anchor()), lastAnchor);
            frame.load(tile.camera());
            frame.analyze(Integer.MAX_VALUE);
            camera.orderHint = lastAnchor.frameOffset + 1;
            frame.code(camera);
            try {
                if (!headerWritten && header == null) {
                    header = frame.pendingFrameHeaderObu();
                }
                for (var j = i; j < count; j++) {
                    var other = tiles.get(j);
                    if (!done[j] && other.camera() == tile.camera() && other.anchor() == tile.anchor()) {
                        coded[j] = frame.pendingTile(other.row() * tileCols + other.column());
                        if (coded[j].length > MAX_TILE_BYTES) {
                            throw new MediaException.CapacityExceeded("the tile at row " + other.row() + ", column "
                                    + other.column() + " codes to " + coded[j].length + " bytes, more than the "
                                    + MAX_TILE_BYTES + " of a tile list entry: code smaller tiles or at a lower "
                                    + "quality");
                        }
                        done[j] = true;
                    }
                }
            } finally {
                frame.discard();
            }
        }
        var list = new ByteArrayOutputStream();
        list.write(widthInTiles - 1);
        list.write(heightInTiles - 1);
        list.write((count - 1) >> 8);
        list.write(count - 1);
        for (var i = 0; i < count; i++) {
            var tile = tiles.get(i);
            list.write(tile.anchor());
            list.write(tile.row());
            list.write(tile.column());
            list.write((coded[i].length - 1) >> 8);
            list.write(coded[i].length - 1);
            list.writeBytes(coded[i]);
        }
        var payload = list.toByteArray();
        var out = new ByteArrayOutputStream(payload.length + 64);
        ObuWriter.writeTemporalDelimiter(out);
        if (header != null) {
            out.writeBytes(header);
            headerWritten = true;
        }
        ObuWriter.writeObu(out, Obu.OBU_TILE_LIST, payload, 0, payload.length);
        return out.toByteArray();
    }

    @Override
    public void close() {
        for (var anchor : anchors) {
            anchor.release();
        }
        anchors.clear();
    }
}
