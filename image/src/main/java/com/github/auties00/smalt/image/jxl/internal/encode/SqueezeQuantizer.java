/* Ports libjxl 0.11.2 (lib/jxl/enc_modular.cc: the squeeze quantization tables, the XYB modular scale factors, the
   lossy quantizer of ModularFrameEncoder::ComputeEncodingData and QuantizeChannel). Copyright the JPEG XL Project
   Authors; BSD 3-Clause License. Modified for Smalt. */
package com.github.auties00.smalt.image.jxl.internal.encode;

import com.github.auties00.smalt.image.jxl.internal.modular.ModularChannel;
import com.github.auties00.smalt.image.jxl.internal.modular.ModularEncoder;
import com.github.auties00.smalt.internal.task.ParallelBands;

/**
 * Quantizes the squeezed channels of a lossy modular image, and converts XYB planes to the integer channels a
 * modular XYB frame codes.
 */
final class SqueezeQuantizer {
    /**
     * The LF dequantization weights of a lossy modular XYB frame: 128 over libjxl's scale factors 65536, 4096 and
     * 4096 of X, Y and B.
     */
    static final float[] XYB_DEQUANT = {128.0f / 65536.0f, 128.0f / 4096.0f, 128.0f / 4096.0f};

    private static final float QUALITY_FACTOR = 0.35f;

    private static final float LUMA_FACTOR = 1.1f;

    private static final float QUALITY_FACTOR_XYB = 4.8f;

    /**
     * The quantization step per unit of distance of the Y, X and B minus Y channels, by squeeze level.
     */
    private static final float[][] XYB_TABLE = {
            {163.84f, 81.92f, 40.96f, 20.48f, 10.24f, 5.12f, 2.56f, 1.28f, 0.64f, 0.32f, 0.16f, 0.08f, 0.04f, 0.02f,
                    0.01f, 0.005f},
            {1024, 512, 256, 128, 64, 32, 16, 8, 4, 2, 1, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f},
            {2048, 1024, 512, 256, 128, 64, 32, 16, 8, 4, 2, 1, 0.5f, 0.5f, 0.5f, 0.5f}};

    /**
     * The quantization step per unit of distance of a channel that is not chroma, by squeeze level.
     */
    private static final float[] LUMA_TABLE = {163.84f, 81.92f, 40.96f, 20.48f, 10.24f, 5.12f, 2.56f, 1.28f, 0.64f,
            0.32f, 0.16f, 0.08f, 0.04f, 0.02f, 0.01f, 0.005f};

    private SqueezeQuantizer() {
        throw new AssertionError();
    }

    /**
     * Converts XYB planes to the Y, X and B minus Y channels of a modular XYB frame.
     *
     * @param xyb the X, Y and B planes
     * @param stride the plane stride
     * @param width the frame width
     * @param height the frame height
     * @return the Y, X and B minus Y samples, scaled by the inverse of {@link #XYB_DEQUANT} over 128
     * @throws InterruptedException if the thread is interrupted
     */
    static int[][] xybChannels(float[][] xyb, int stride, int width, int height) throws InterruptedException {
        var out = new int[3][width * height];
        var fx = 128.0f / XYB_DEQUANT[0];
        var fy = 128.0f / XYB_DEQUANT[1];
        var fb = 128.0f / XYB_DEQUANT[2];
        for (var y = 0; y < height; y++) {
            ParallelBands.checkStop();
            for (var x = 0; x < width; x++) {
                var i = y * stride + x;
                var o = y * width + x;
                var luma = round(xyb[1][i] * fy);
                out[0][o] = luma;
                out[1][o] = round(xyb[0][i] * fx);
                out[2][o] = round(xyb[2][i] * fb) - luma;
            }
        }
        return out;
    }

    private static int round(float v) {
        return (int) (v + (v < 0 ? -0.5f : 0.5f));
    }

    /**
     * Quantizes the channels of a squeezed stream and records the steps as the multipliers of its channels.
     *
     * @param stream the squeezed stream
     * @param origin the source channel each channel of the stream comes from
     * @param xybChannels the number of leading source channels that are Y, X and B minus Y of an XYB image, 0 or
     * 3
     * @param distance the distance of each source channel, 0 for a lossless one
     * @param maxValue the largest sample value of each source channel that is not XYB
     * @throws InterruptedException if the thread is interrupted
     */
    static void quantize(ModularEncoder.Stream stream, int[] origin, int xybChannels, float[] distance,
                         int[] maxValue) throws InterruptedException {
        var channels = stream.channels();
        for (var i = stream.nbMeta(); i < channels.size(); i++) {
            var source = origin[i];
            if (distance[source] <= 0) {
                continue;
            }
            var channel = channels.get(i);
            var shift = Math.min(channel.hshift + channel.vshift, 16);
            if (shift > 0) {
                shift--;
            }
            float q;
            if (source < xybChannels) {
                q = 0.25f * distance[source] * QUALITY_FACTOR_XYB * XYB_TABLE[source][shift];
            } else {
                q = 0.25f * distance[source] * (maxValue[source] / 255.0f) * QUALITY_FACTOR * LUMA_FACTOR
                        * LUMA_TABLE[shift];
            }
            var step = Math.max(1, (int) q);
            if (step > 1) {
                quantize(channel, step);
                stream.multiplier(i, step);
            }
        }
    }

    private static void quantize(ModularChannel channel, int q) throws InterruptedException {
        var data = channel.data;
        for (var i = 0; i < data.length; i++) {
            if ((i & 0xFFFF) == 0) {
                ParallelBands.checkStop();
            }
            var v = data[i];
            data[i] = v < 0 ? -((-v + q / 2) / q) * q : ((v + q / 2) / q) * q;
        }
    }
}
