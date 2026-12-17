/* Follows libvpx 1.15.1 (vp9/encoder/vp9_svc_layercontext.c, examples/svc_encodeframe.c: the reference
   structure, layer sizes and bitrate shares of spatial layers). Copyright (c) 2010, The WebM Project authors;
   BSD 3-Clause License. Modified for Smalt. */
package com.github.auties00.smalt.video.vp9.internal;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.video.vp9.Vp9EncoderOptions;

/**
 * Codes a spatially scalable real-time VP9 stream: every picture becomes a superframe of one
 * frame per spatial layer, from the lowest resolution up, each layer twice the size of the one
 * below.
 *
 * <p>Each layer has its own frame encoder and rate control. Layer {@code k} predicts from slot
 * {@code k}, its previous frame, which it refreshes, and from slot {@code k - 1}, the frame the
 * layer below coded just before in the same superframe, which the decoder scales up; only the
 * base layer codes key frames, and in a key superframe the upper layers predict from the layer
 * below alone. Every frame is error resilient and shown, so a decoder shows the top frame of a
 * superframe and a receiver that keeps the frames of the lower layers only still decodes them.
 * When frame dropping is enabled and any layer's buffer is empty, the whole superframe is
 * dropped ({@code FULL_SUPERFRAME_DROP}).
 *
 * <p>The lower layers' pictures are the top picture downscaled by averaging 2x2 blocks.
 * Instances are used by one thread at a time.
 */
public final class Vp9SvcEncoder {
    /**
     * The layers' frame encoders, from the base.
     */
    private final Vp9RtEncoder[] layers;

    /**
     * The pictures of the layers below the top, from the base.
     */
    private final YuvPicture[] scaled;

    /**
     * The coded frames of the superframe in progress.
     */
    private final byte[][] frames;

    /**
     * The sizes of {@link #frames}.
     */
    private final int[] sizes;

    /**
     * The most frames between two key superframes, 0 for none.
     */
    private int keyframeInterval;

    /**
     * The number of superframes since the last key superframe, dropped ones included.
     */
    private long sinceKey;

    /**
     * The number of superframes coded.
     */
    private long coded;

    private long savedSinceKey;

    private long savedCoded;

    /**
     * Creates the encoder of a picture size.
     *
     * @param width the top layer's width, a multiple of {@code 2^(layers - 1)}
     * @param height the top layer's height, a multiple of {@code 2^(layers - 1)}
     * @param layers the number of spatial layers, from 2 to 3
     * @param tileColumnsLog2 the requested log2 of the tile column count of every layer
     * @param tileRowsLog2 the requested log2 of the tile row count of every layer
     * @param threads the number of threads
     * @param limits the limits of the frame allocations
     */
    public Vp9SvcEncoder(int width, int height, int layers, int tileColumnsLog2, int tileRowsLog2, int threads,
                         MediaLimits limits) throws MediaException.LimitExceeded {
        this.layers = new Vp9RtEncoder[layers];
        this.scaled = new YuvPicture[layers - 1];
        this.frames = new byte[layers][];
        this.sizes = new int[layers];
        var slotWidths = new int[8];
        var slotHeights = new int[8];
        for (var k = 0; k < layers; k++) {
            var shift = layers - 1 - k;
            var w = width >> shift;
            var h = height >> shift;
            var encoder = new Vp9RtEncoder(w, h, 1, 1, 8, 1, tileColumnsLog2, tileRowsLog2, threads, limits);
            encoder.joinSpatialLayers(k, layers, slotWidths, slotHeights);
            this.layers[k] = encoder;
            if (k < layers - 1) {
                scaled[k] = YuvPicture.allocate(w, h, ChromaFormat.YUV420, false, ColorInfo.BT601_LIMITED);
            }
        }
    }

    /**
     * Sets the color description of the key frame headers.
     *
     * @param colorSpace the {@code color_space} code
     * @param fullRange whether the samples use the full range
     */
    public void setColor(int colorSpace, boolean fullRange) {
        for (var layer : layers) {
            layer.setColor(colorSpace, fullRange);
        }
    }

    /**
     * Applies a configuration, before the first frame or between frames: the bitrate is split
     * between the layers in proportion to their areas, 1, 4 and 16 from the base up, as libvpx's
     * {@code svc_encodeframe.c} splits it by default, and every other setting applies to every
     * layer.
     *
     * @param options the settings
     */
    public void configure(Vp9EncoderOptions options) {
        var total = 0L;
        for (var k = 0; k < layers.length; k++) {
            total += 1L << (2 * k);
        }
        for (var k = 0; k < layers.length; k++) {
            var share = Math.max(1, options.bitrate() * (1L << (2 * k)) / total);
            layers[k].configure(options.toBuilder().bitrate(share).build());
        }
        keyframeInterval = options.keyframeInterval().orElse(0);
    }

    /**
     * Keeps the state before a call that codes one picture, for {@link #restore()}.
     */
    public void save() {
        for (var layer : layers) {
            layer.save();
        }
        savedSinceKey = sinceKey;
        savedCoded = coded;
    }

    /**
     * Goes back to the state {@link #save()} kept, when the call fails or is interrupted.
     */
    public void restore() {
        for (var layer : layers) {
            layer.restore();
        }
        sinceKey = savedSinceKey;
        coded = savedCoded;
    }

    /**
     * Codes a picture as a superframe.
     *
     * @param picture the top layer's 8-bit 4:2:0 picture
     * @param start the start timestamp in {@link Vp9RtEncoder#TICKS_PER_SECOND} ticks
     * @param end the end timestamp in ticks
     * @param forceKey whether to start with a key frame
     * @return the superframe, or {@code null} if it was dropped
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    public byte[] encode(YuvPicture picture, long start, long end, boolean forceKey)
            throws MediaException.CapacityExceeded, InterruptedException {
        var top = layers.length - 1;
        for (var k = top - 1; k >= 0; k--) {
            downscale(k == top - 1 ? picture : scaled[k + 1], scaled[k]);
        }
        var key = coded == 0 || forceKey || (keyframeInterval > 0 && sinceKey >= keyframeInterval);
        var drop = false;
        for (var k = 0; k <= top; k++) {
            drop |= layers[k].beginLayer(k == top ? picture : scaled[k], start, end, key);
        }
        if (drop) {
            for (var layer : layers) {
                layer.dropLayer();
            }
            sinceKey++;
            return null;
        }
        for (var k = 0; k <= top; k++) {
            frames[k] = layers[k].codeLayer(k == 0 ? null : layers[k - 1].layerReconstruction());
            sizes[k] = frames[k].length;
        }
        sinceKey = key ? 1 : sinceKey + 1;
        coded++;
        return Vp9Superframe.pack(frames, sizes, layers.length);
    }

    /**
     * Downscales a picture to half its size in each direction by averaging 2x2 blocks, the
     * samples past an odd chroma edge repeating the edge.
     *
     * @param src the picture
     * @param dst the picture of half the size
     */
    private static void downscale(YuvPicture src, YuvPicture dst) {
        for (var plane = 0; plane < 3; plane++) {
            var s = plane == 0 ? src.y() : plane == 1 ? src.u() : src.v();
            var d = plane == 0 ? dst.y() : plane == 1 ? dst.u() : dst.v();
            var sStride = plane == 0 ? src.yStride() : src.uvStride();
            var dStride = plane == 0 ? dst.yStride() : dst.uvStride();
            var sw = plane == 0 ? src.width() : src.chromaWidth();
            var sh = plane == 0 ? src.height() : src.chromaHeight();
            var dw = plane == 0 ? dst.width() : dst.chromaWidth();
            var dh = plane == 0 ? dst.height() : dst.chromaHeight();
            for (var y = 0; y < dh; y++) {
                var r0 = Math.min(2 * y, sh - 1) * sStride;
                var r1 = Math.min(2 * y + 1, sh - 1) * sStride;
                for (var x = 0; x < dw; x++) {
                    var c0 = Math.min(2 * x, sw - 1);
                    var c1 = Math.min(2 * x + 1, sw - 1);
                    d[y * dStride + x] = (byte) (((s[r0 + c0] & 0xFF) + (s[r0 + c1] & 0xFF) + (s[r1 + c0] & 0xFF)
                            + (s[r1 + c1] & 0xFF) + 2) >> 2);
                }
            }
        }
    }

    /**
     * Returns whether the last superframe started with a key frame.
     *
     * @return whether it did
     */
    public boolean lastKeyFrame() {
        return layers[0].lastKeyFrame();
    }

    /**
     * Returns the quantizer index of the top layer's last frame.
     *
     * @return the quantizer index, 0 to 255
     */
    public int lastQuantizer() {
        return layers[layers.length - 1].lastQuantizer();
    }

    /**
     * Returns the rate control buffer level of the top layer.
     *
     * @return the buffer level in bits, negative when underflowing
     */
    public long bufferLevel() {
        return layers[layers.length - 1].bufferLevel();
    }

    /**
     * Returns the frame encoder of a layer, for the module's tests.
     *
     * @param layer the layer, from 0
     * @return the frame encoder
     */
    public Vp9RtEncoder layer(int layer) {
        return layers[layer];
    }
}
