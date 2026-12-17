/* Ports libaom 3.12.1 (av1/encoder/svc_layercontext.c: the spatial layer resolutions of
   av1_get_layer_resolution; av1/encoder/encoder.c: the operating points of av1_init_seq_coding_tools).
   Copyright (c) 2016, Alliance for Open Media; BSD 2-Clause License. Modified for Smalt. */
package com.github.auties00.smalt.video.av1.internal.encoder;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.ResizeFilter;
import com.github.auties00.smalt.video.av1.Av1FilmGrain;
import com.github.auties00.smalt.video.av1.internal.SequenceHeader;

import java.io.ByteArrayOutputStream;

/**
 * Runs the real-time encoding loop of a stream of spatial layers: every picture is coded as one
 * temporal unit holding one frame per spatial layer, from the lowest resolution to the picture's,
 * each layer a {@link Av1RtEncoder} of its own size and rate control predicting from its own
 * previous frames and from the layer below in the same temporal unit.
 *
 * <p>Spatial layer {@code s} of {@code n} codes the picture downscaled by {@code 2^(n - 1 - s)} in
 * both dimensions, rounded down and then up to an even size (libaom's
 * {@code av1_get_layer_resolution}). Its frames carry {@code spatial_id = s} in their OBU extension
 * headers and are all shown; a decoder of an operating point shows the highest spatial layer it
 * decodes. The sequence header declares one operating point per subset of the spatial and temporal
 * layers ({@link FrameEncoder#operatingPoints}), operating point 0 decoding them all, and has the
 * size of the top layer. Only the base layer codes key and switch frames: the upper layers of such
 * a temporal unit are inter frames predicting from it. The frames of a temporal unit share its
 * order hint. When the base layer's frame is dropped the whole temporal unit is dropped; an upper
 * layer may also drop its frame alone, and the layer above it then predicts from its own frames
 * only.
 *
 * <p>The target bitrate is divided between the spatial layers in proportion to their width, so
 * each layer doubles the bitrate of the one below.
 *
 * <p>An instance is used by one thread at a time.
 */
public final class Av1SvcEncoder implements Av1Engine {
    /**
     * The loop of each spatial layer, from the base layer up.
     */
    private final Av1RtEncoder[] layers;

    /**
     * The sequence header the layers share.
     */
    private final SequenceHeader seq;

    /**
     * The loop that coded the stream's last frame, whose reference slots the next frame's loop
     * takes over, or {@code null} before the first frame.
     */
    private Av1RtEncoder last;

    /**
     * The order hint of the next temporal unit.
     */
    private int orderHint;

    /**
     * The spatial layer of the highest frame of the last coded temporal unit.
     */
    private int lastSpatialId;

    private Av1RtEncoder savedLast;

    private int savedOrderHint;

    private int savedLastSpatialId;

    /**
     * Creates the loop of a picture size.
     *
     * @param width the picture width, the top layer's
     * @param height the picture height, the top layer's
     * @param format the format of the coded pictures and the sequence-level tools, without timing
     * information or super-resolution
     * @param spatialLayers the number of spatial layers, 2 to 3
     * @param temporalLayers the number of temporal layers, 1 to 3
     * @param limits the allocation limits
     */
    public Av1SvcEncoder(int width, int height, StreamFormat format, int spatialLayers, int temporalLayers,
                         MediaLimits limits) throws MediaException.LimitExceeded {
        temporalLayers = Math.clamp(temporalLayers, 1, 3);
        var widths = new int[spatialLayers];
        var heights = new int[spatialLayers];
        var levels = new int[spatialLayers];
        for (var s = 0; s < spatialLayers; s++) {
            var shift = spatialLayers - 1 - s;
            widths[s] = layerSize(width, shift);
            heights[s] = layerSize(height, shift);
            levels[s] = ObuWriter.level(widths[s], heights[s]);
        }
        this.seq = Av1RtEncoder.sequenceHeader(width, height, format, temporalLayers);
        FrameEncoder.operatingPoints(seq, spatialLayers, temporalLayers, levels);
        this.layers = new Av1RtEncoder[spatialLayers];
        for (var s = 0; s < spatialLayers; s++) {
            layers[s] = new Av1RtEncoder(widths[s], heights[s], seq, format, temporalLayers, s, spatialLayers,
                    limits);
        }
    }

    /**
     * Returns the size of a spatial layer ({@code av1_get_layer_resolution} with the scaling factor
     * {@code 1 / 2^shift}): the size scaled down, rounded down, then made even.
     *
     * @param size the picture size
     * @param shift the base-2 logarithm of the downscaling, 0 for the top layer
     * @return the layer size, at least 1
     */
    static int layerSize(int size, int shift) {
        if (shift == 0) {
            return size;
        }
        var scaled = size >> shift;
        return Math.max(1, scaled + (scaled & 1));
    }

    /**
     * Returns the width of a spatial layer.
     *
     * @param spatialId the layer
     * @return the width
     */
    public int layerWidth(int spatialId) {
        return layers[spatialId].frameEncoder().upscaledWidth;
    }

    /**
     * Returns the height of a spatial layer.
     *
     * @param spatialId the layer
     * @return the height
     */
    public int layerHeight(int spatialId) {
        return layers[spatialId].frameEncoder().height;
    }

    /**
     * Configures the rate control and the coding tools of every layer, dividing the bitrate between
     * them in proportion to their width; a running stream keeps its state.
     *
     * @param settings the rate control and coding settings of the stream
     */
    public void configure(Av1RtEncoder.Settings settings) {
        var weights = 0;
        for (var s = 0; s < layers.length; s++) {
            weights += 1 << s;
        }
        for (var s = 0; s < layers.length; s++) {
            var bitrate = Math.max(1, settings.bitrate() * (1L << s) / weights);
            layers[s].configure(settings.withBitrate(bitrate));
        }
    }

    /**
     * Scales a picture down to the size of a lower spatial layer.
     *
     * @param picture the picture of the top layer's size
     * @param layer the index of the layer, below the top one
     * @return the picture of the layer
     */
    private Picture layerSource(Picture picture, int layer) {
        try {
            return ImageOps.resize(picture, layerWidth(layer), layerHeight(layer), ResizeFilter.LANCZOS3);
        } catch (MediaException.Unsupported | MediaException.LimitExceeded
                 | MediaException.CapacityExceeded exception) {
            throw new AssertionError("a smaller copy of a YUV picture is resampled plane by plane, without a"
                    + " conversion or a limit", exception);
        }
    }

    /**
     * Keeps the state before a call that codes one picture, for {@link #restore()}.
     */
    public void save() {
        for (var layer : layers) {
            layer.save();
        }
        savedLast = last;
        savedOrderHint = orderHint;
        savedLastSpatialId = lastSpatialId;
    }

    /**
     * Goes back to the state {@link #save()} kept, when the call fails or is interrupted.
     */
    public void restore() {
        for (var layer : layers) {
            layer.restore();
        }
        last = savedLast;
        orderHint = savedOrderHint;
        lastSpatialId = savedLastSpatialId;
    }

    /**
     * Lets go of what {@link #save()} kept of the references, once the call is complete.
     */
    public void release() {
        for (var layer : layers) {
            layer.release();
        }
    }

    /**
     * Encodes one picture into a temporal unit holding a frame of each spatial layer.
     *
     * @param picture the picture of the top layer's size, chroma format and bit depth, a
     * {@code YuvPicture} at 8 bits and a {@code Yuv16Picture} above
     * @param forceKey whether the base layer's frame must be a key frame
     * @param grain the film grain of the frames, or {@code null} for none; ignored unless the
     * stream signals film grain
     * @param pts the timestamp of the picture, in time base units
     * @return the temporal unit, or {@code null} when the rate control dropped the whole unit
     * @throws MediaException.CapacityExceeded if the coded frame exceeds a size the format can hold
     * @throws InterruptedException if the thread is interrupted
     */
    public byte[] encode(Picture picture, boolean forceKey, Av1FilmGrain grain, long pts)
            throws MediaException.CapacityExceeded, InterruptedException {
        var out = new ByteArrayOutputStream();
        var base = layers[0];
        var interLayerSlot = -1;
        var restart = false;
        for (var s = 0; s < layers.length; s++) {
            var layer = layers[s];
            var source = s == layers.length - 1 ? picture : layerSource(picture, s);
            if (s > 0 && out.size() == 0) {
                layer.skip(source, restart);
                continue;
            }
            if (last != null && last != layer) {
                layer.frameEncoder().adopt(last.frameEncoder());
            }
            layer.orderHint(orderHint);
            byte[] data;
            if (s == 0) {
                data = base.encode(source, forceKey, grain, pts);
                restart = data != null && (base.lastKeyFrame() || base.lastSwitchFrame());
            } else {
                data = layer.code(source, false, false, restart, interLayerSlot, false, grain, pts);
            }
            if (data == null) {
                interLayerSlot = -1;
                continue;
            }
            out.writeBytes(data);
            interLayerSlot = layer.lastInterLayerSlot();
            last = layer;
            lastSpatialId = s;
        }
        if (out.size() == 0) {
            return null;
        }
        orderHint++;
        return out.toByteArray();
    }

    /**
     * Returns whether the base layer's frame of the last coded temporal unit was a key frame.
     *
     * @return {@code true} for a key frame
     */
    public boolean lastKeyFrame() {
        return layers[0].lastKeyFrame();
    }

    /**
     * Returns whether the base layer's frame of the last coded temporal unit was a switch frame.
     *
     * @return {@code true} for a switch frame
     */
    public boolean lastSwitchFrame() {
        return layers[0].lastSwitchFrame();
    }

    /**
     * Returns the quantizer index of the highest frame of the last coded temporal unit.
     *
     * @return the index
     */
    public int lastQindex() {
        return layers[lastSpatialId].lastQindex();
    }

    /**
     * Returns the temporal layer of the last coded temporal unit.
     *
     * @return the layer, 0 for the base layer
     */
    public int lastTemporalId() {
        return layers[0].lastTemporalId();
    }

    /**
     * Returns the spatial layer of the highest frame of the last coded temporal unit.
     *
     * @return the layer, 0 for the base layer
     */
    public int lastSpatialId() {
        return lastSpatialId;
    }

    /**
     * Returns the buffer level of the top spatial layer's rate control.
     *
     * @return the level in bits
     */
    public long bufferLevel() {
        return layers[layers.length - 1].bufferLevel();
    }

    @Override
    public byte[] codecConfigurationRecord() {
        return ObuWriter.av1Config(seq, layers[0].sequenceHeaderObu());
    }

    @Override
    public void close() {
        for (var layer : layers) {
            layer.close();
        }
    }
}
