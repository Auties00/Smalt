/* Generated from tools/codegen/opus-dnn; edit the generator.
   Ports libopus 1.6.1 (dnn/bbwenet_data.c, dnn/bbwenet_data.h).
   Copyright Amazon, Mozilla and Xiph.Org Foundation; BSD 3-Clause License.
   Modified for Smalt. */
package com.github.auties00.smalt.audio.opus.internal.dnn;

/**
 * The layers of the OSCE bandwidth extension ({@code BBWENETLayers}), read from {@code bbwenet.bin.gz}.
 *
 * <p>Instances are immutable and thread-safe.
 */
final class BbwenetModel {
    static final int BBWENET_FEATURE_DIM = 114;

    static final int BBWENET_FRAME_SIZE16 = 80;

    static final int BBWENET_COND_DIM = 128;

    static final int BBWENET_FNET_CONV1_OUT_SIZE = 128;

    static final int BBWENET_FNET_CONV1_IN_SIZE = 114;

    static final int BBWENET_FNET_CONV1_STATE_SIZE = 228;

    static final int BBWENET_FNET_CONV2_OUT_SIZE = 128;

    static final int BBWENET_FNET_CONV2_IN_SIZE = 128;

    static final int BBWENET_FNET_CONV2_STATE_SIZE = 256;

    static final int BBWENET_FNET_GRU_OUT_SIZE = 128;

    static final int BBWENET_FNET_GRU_STATE_SIZE = 128;

    static final int BBWENET_FNET_TCONV_KERNEL_SIZE = 2;

    static final int BBWENET_FNET_TCONV_STRIDE = 2;

    static final int BBWENET_FNET_TCONV_IN_CHANNELS = 128;

    static final int BBWENET_FNET_TCONV_OUT_CHANNELS = 128;

    static final int BBWENET_TDSHAPE1_FEATURE_DIM = 128;

    static final int BBWENET_TDSHAPE1_FRAME_SIZE = 160;

    static final int BBWENET_TDSHAPE1_AVG_POOL_K = 8;

    static final int BBWENET_TDSHAPE1_INNOVATE = 0;

    static final int BBWENET_TDSHAPE1_POOL_AFTER = 0;

    static final int BBWENET_TDSHAPE1_INTERPOLATE_K = 2;

    static final int BBWENET_TDSHAPE1_ALPHA1_F_OUT_SIZE = 80;

    static final int BBWENET_TDSHAPE1_ALPHA1_F_IN_SIZE = 128;

    static final int BBWENET_TDSHAPE1_ALPHA1_F_STATE_SIZE = 128;

    static final int BBWENET_TDSHAPE1_ALPHA1_T_OUT_SIZE = 80;

    static final int BBWENET_TDSHAPE1_ALPHA1_T_IN_SIZE = 21;

    static final int BBWENET_TDSHAPE1_ALPHA1_T_STATE_SIZE = 21;

    static final int BBWENET_TDSHAPE1_ALPHA2_OUT_SIZE = 80;

    static final int BBWENET_TDSHAPE1_ALPHA2_IN_SIZE = 80;

    static final int BBWENET_TDSHAPE1_ALPHA2_STATE_SIZE = 80;

    static final int BBWENET_TDSHAPE2_FEATURE_DIM = 128;

    static final int BBWENET_TDSHAPE2_FRAME_SIZE = 240;

    static final int BBWENET_TDSHAPE2_AVG_POOL_K = 12;

    static final int BBWENET_TDSHAPE2_INNOVATE = 0;

    static final int BBWENET_TDSHAPE2_POOL_AFTER = 0;

    static final int BBWENET_TDSHAPE2_INTERPOLATE_K = 2;

    static final int BBWENET_TDSHAPE2_ALPHA1_F_OUT_SIZE = 120;

    static final int BBWENET_TDSHAPE2_ALPHA1_F_IN_SIZE = 128;

    static final int BBWENET_TDSHAPE2_ALPHA1_F_STATE_SIZE = 128;

    static final int BBWENET_TDSHAPE2_ALPHA1_T_OUT_SIZE = 120;

    static final int BBWENET_TDSHAPE2_ALPHA1_T_IN_SIZE = 21;

    static final int BBWENET_TDSHAPE2_ALPHA1_T_STATE_SIZE = 21;

    static final int BBWENET_TDSHAPE2_ALPHA2_OUT_SIZE = 120;

    static final int BBWENET_TDSHAPE2_ALPHA2_IN_SIZE = 120;

    static final int BBWENET_TDSHAPE2_ALPHA2_STATE_SIZE = 120;

    static final float BBWENET_AF1_FILTER_GAIN_A = 1.381551f;

    static final float BBWENET_AF1_FILTER_GAIN_B = 0.000000f;

    static final float BBWENET_AF1_SHAPE_GAIN = 1.000000f;

    static final int BBWENET_AF1_KERNEL_SIZE = 16;

    static final int BBWENET_AF1_FRAME_SIZE = 80;

    static final int BBWENET_AF1_LEFT_PADDING = 15;

    static final int BBWENET_AF1_OVERLAP_SIZE = 40;

    static final int BBWENET_AF1_IN_CHANNELS = 1;

    static final int BBWENET_AF1_OUT_CHANNELS = 3;

    static final int BBWENET_AF1_NORM_P = 2;

    static final int BBWENET_AF1_FEATURE_DIM = 128;

    static final int BBWENET_AF1_KERNEL_OUT_SIZE = 48;

    static final int BBWENET_AF1_GAIN_OUT_SIZE = 3;

    static final float BBWENET_AF2_FILTER_GAIN_A = 1.381551f;

    static final float BBWENET_AF2_FILTER_GAIN_B = 0.000000f;

    static final float BBWENET_AF2_SHAPE_GAIN = 1.000000f;

    static final int BBWENET_AF2_KERNEL_SIZE = 32;

    static final int BBWENET_AF2_FRAME_SIZE = 160;

    static final int BBWENET_AF2_LEFT_PADDING = 31;

    static final int BBWENET_AF2_OVERLAP_SIZE = 80;

    static final int BBWENET_AF2_IN_CHANNELS = 3;

    static final int BBWENET_AF2_OUT_CHANNELS = 3;

    static final int BBWENET_AF2_NORM_P = 2;

    static final int BBWENET_AF2_FEATURE_DIM = 128;

    static final int BBWENET_AF2_KERNEL_OUT_SIZE = 288;

    static final int BBWENET_AF2_GAIN_OUT_SIZE = 3;

    static final float BBWENET_AF3_FILTER_GAIN_A = 1.381551f;

    static final float BBWENET_AF3_FILTER_GAIN_B = 0.000000f;

    static final float BBWENET_AF3_SHAPE_GAIN = 1.000000f;

    static final int BBWENET_AF3_KERNEL_SIZE = 16;

    static final int BBWENET_AF3_FRAME_SIZE = 240;

    static final int BBWENET_AF3_LEFT_PADDING = 15;

    static final int BBWENET_AF3_OVERLAP_SIZE = 120;

    static final int BBWENET_AF3_IN_CHANNELS = 3;

    static final int BBWENET_AF3_OUT_CHANNELS = 1;

    static final int BBWENET_AF3_NORM_P = 2;

    static final int BBWENET_AF3_FEATURE_DIM = 128;

    static final int BBWENET_AF3_KERNEL_OUT_SIZE = 48;

    static final int BBWENET_AF3_GAIN_OUT_SIZE = 1;

    final LinearLayer bbwenet_fnet_conv1;

    final LinearLayer bbwenet_fnet_conv2;

    final LinearLayer bbwenet_fnet_gru_input;

    final LinearLayer bbwenet_fnet_gru_recurrent;

    final LinearLayer bbwenet_fnet_tconv;

    final LinearLayer bbwenet_tdshape1_alpha1_f;

    final LinearLayer bbwenet_tdshape1_alpha1_t;

    final LinearLayer bbwenet_tdshape1_alpha2;

    final LinearLayer bbwenet_tdshape2_alpha1_f;

    final LinearLayer bbwenet_tdshape2_alpha1_t;

    final LinearLayer bbwenet_tdshape2_alpha2;

    final LinearLayer bbwenet_af1_kernel;

    final LinearLayer bbwenet_af1_gain;

    final LinearLayer bbwenet_af2_kernel;

    final LinearLayer bbwenet_af2_gain;

    final LinearLayer bbwenet_af3_kernel;

    final LinearLayer bbwenet_af3_gain;

    /**
     * Initializes the layers from a weight blob ({@code init_bbwenetlayers}).
     *
     * @param blob the parsed weight blob
     * @throws InternalError if an array is missing or has the wrong size (a broken bundled model)
     */
    BbwenetModel(WeightBlob blob) {
        bbwenet_fnet_conv1 = LinearLayer.of(blob, "bbwenet_fnet_conv1_bias", null, null,
                "bbwenet_fnet_conv1_weights_float", null, null, null, 342, 128);
        bbwenet_fnet_conv2 = LinearLayer.of(blob, "bbwenet_fnet_conv2_bias", "bbwenet_fnet_conv2_subias",
                "bbwenet_fnet_conv2_weights_int8", "bbwenet_fnet_conv2_weights_float", null, null,
                "bbwenet_fnet_conv2_scale", 384, 128);
        bbwenet_fnet_gru_input = LinearLayer.of(blob, "bbwenet_fnet_gru_input_bias",
                "bbwenet_fnet_gru_input_subias", "bbwenet_fnet_gru_input_weights_int8",
                "bbwenet_fnet_gru_input_weights_float", null, null, "bbwenet_fnet_gru_input_scale", 128, 384);
        bbwenet_fnet_gru_recurrent = LinearLayer.of(blob, "bbwenet_fnet_gru_recurrent_bias",
                "bbwenet_fnet_gru_recurrent_subias", "bbwenet_fnet_gru_recurrent_weights_int8",
                "bbwenet_fnet_gru_recurrent_weights_float", null, null, "bbwenet_fnet_gru_recurrent_scale", 128,
                384);
        bbwenet_fnet_tconv = LinearLayer.of(blob, "bbwenet_fnet_tconv_bias", "bbwenet_fnet_tconv_subias",
                "bbwenet_fnet_tconv_weights_int8", "bbwenet_fnet_tconv_weights_float", null, null,
                "bbwenet_fnet_tconv_scale", 128, 256);
        bbwenet_tdshape1_alpha1_f = LinearLayer.of(blob, "bbwenet_tdshape1_alpha1_f_bias",
                "bbwenet_tdshape1_alpha1_f_subias", "bbwenet_tdshape1_alpha1_f_weights_int8",
                "bbwenet_tdshape1_alpha1_f_weights_float", null, null, "bbwenet_tdshape1_alpha1_f_scale", 256,
                80);
        bbwenet_tdshape1_alpha1_t = LinearLayer.of(blob, "bbwenet_tdshape1_alpha1_t_bias", null, null,
                "bbwenet_tdshape1_alpha1_t_weights_float", null, null, null, 42, 80);
        bbwenet_tdshape1_alpha2 = LinearLayer.of(blob, "bbwenet_tdshape1_alpha2_bias", null, null,
                "bbwenet_tdshape1_alpha2_weights_float", null, null, null, 160, 80);
        bbwenet_tdshape2_alpha1_f = LinearLayer.of(blob, "bbwenet_tdshape2_alpha1_f_bias",
                "bbwenet_tdshape2_alpha1_f_subias", "bbwenet_tdshape2_alpha1_f_weights_int8",
                "bbwenet_tdshape2_alpha1_f_weights_float", null, null, "bbwenet_tdshape2_alpha1_f_scale", 256,
                120);
        bbwenet_tdshape2_alpha1_t = LinearLayer.of(blob, "bbwenet_tdshape2_alpha1_t_bias", null, null,
                "bbwenet_tdshape2_alpha1_t_weights_float", null, null, null, 42, 120);
        bbwenet_tdshape2_alpha2 = LinearLayer.of(blob, "bbwenet_tdshape2_alpha2_bias", null, null,
                "bbwenet_tdshape2_alpha2_weights_float", null, null, null, 240, 120);
        bbwenet_af1_kernel = LinearLayer.of(blob, "bbwenet_af1_kernel_bias", "bbwenet_af1_kernel_subias",
                "bbwenet_af1_kernel_weights_int8", "bbwenet_af1_kernel_weights_float", null, null,
                "bbwenet_af1_kernel_scale", 128, 48);
        bbwenet_af1_gain = LinearLayer.of(blob, "bbwenet_af1_gain_bias", null, null,
                "bbwenet_af1_gain_weights_float", null, null, null, 128, 3);
        bbwenet_af2_kernel = LinearLayer.of(blob, "bbwenet_af2_kernel_bias", "bbwenet_af2_kernel_subias",
                "bbwenet_af2_kernel_weights_int8", "bbwenet_af2_kernel_weights_float", null, null,
                "bbwenet_af2_kernel_scale", 128, 288);
        bbwenet_af2_gain = LinearLayer.of(blob, "bbwenet_af2_gain_bias", null, null,
                "bbwenet_af2_gain_weights_float", null, null, null, 128, 3);
        bbwenet_af3_kernel = LinearLayer.of(blob, "bbwenet_af3_kernel_bias", "bbwenet_af3_kernel_subias",
                "bbwenet_af3_kernel_weights_int8", "bbwenet_af3_kernel_weights_float", null, null,
                "bbwenet_af3_kernel_scale", 128, 48);
        bbwenet_af3_gain = LinearLayer.of(blob, "bbwenet_af3_gain_bias", null, null,
                "bbwenet_af3_gain_weights_float", null, null, null, 128, 1);
    }

    /**
     * {@return the shared instance, loaded on first use}
     */
    static BbwenetModel get() {
        return Holder.INSTANCE;
    }

    /**
     * Holds the shared instance.
     */
    private static final class Holder {
        private static final BbwenetModel INSTANCE = new BbwenetModel(WeightBlob.load("bbwenet.bin.gz"));
    }
}
