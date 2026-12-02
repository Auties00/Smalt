package com.github.auties00.smalt.capture;

import com.github.auties00.smalt.track.Codec;

/**
 * The kind of samples a camera sends for a {@link CaptureMode}: a family of uncompressed layouts or a
 * compressed bitstream.
 *
 * <p>Each constant groups the operating systems' pixel formats that carry the same information, so a choice
 * means the same on every platform: {@link #YUV422} is YUY2 or UYVY on Windows, {@code yuvs} or {@code 2vuy}
 * on macOS and any packed, planar or semi-planar 4:2:2 layout on Linux. When a camera offers several layouts
 * of one family at a size and rate, the session picks the cheapest to convert. Choosing a family trades USB
 * bandwidth against quality and work: an uncompressed 4:2:2 stream needs about twice the bandwidth of a
 * 4:2:0 one, and a compressed stream reaches sizes and rates the uncompressed ones cannot at the cost of a
 * decode.
 *
 * <p>A picture session ({@link VideoDevices#openCapture(CaptureDevice.Camera, CaptureMode)}) converts every
 * uncompressed family and {@link #MJPEG} to 8-bit 4:2:0 pictures; {@link #H264} and {@link #HEVC} streams are
 * delivered undecoded by a {@link CompressedCaptureSession} only, which also passes {@link #MJPEG} through.
 *
 * <p>When a mode leaves the format to the session, the session picks the family that is cheapest to convert
 * at the mode's size and rate, 4:2:0 first, and never {@link #H264} or {@link #HEVC}. Listed modes of one
 * size and rate follow the declaration order of the constants.
 *
 * <p>This enum may gain constants in later releases; a {@code switch} over it needs a {@code default}
 * branch.
 */
public enum CameraPixelFormat {
    /**
     * 8-bit Y'CbCr 4:2:0, planar or semi-planar (NV12, NV21, I420, YV12 and their variants).
     */
    YUV420(Codec.RAW_VIDEO),

    /**
     * 8-bit Y'CbCr 4:2:2, packed (YUY2, UYVY, YVYU, VYUY), planar or semi-planar (NV16, NV61, 422P).
     */
    YUV422(Codec.RAW_VIDEO),

    /**
     * 8-bit Y'CbCr 4:4:4, semi-planar (NV24, NV42).
     */
    YUV444(Codec.RAW_VIDEO),

    /**
     * Y'CbCr 4:2:0 with 10 to 16 significant bits per sample in 16-bit words, semi-planar (P010, P016),
     * delivered to a picture session rounded to 8 bits.
     */
    YUV420_HIGH_DEPTH(Codec.RAW_VIDEO),

    /**
     * 8-bit grayscale, such as the image of an infrared camera (GREY, Y800, L8).
     */
    GRAY(Codec.RAW_VIDEO),

    /**
     * Grayscale with 10 to 16 significant bits per sample (Y10, Y12, Y16, L16), delivered to a picture
     * session rounded to 8 bits.
     */
    GRAY_HIGH_DEPTH(Codec.RAW_VIDEO),

    /**
     * R'G'B' pixels of 16, 24 or 32 bits.
     */
    RGB(Codec.RAW_VIDEO),

    /**
     * 8-bit raw sensor samples behind a Bayer color filter (BGGR, GBRG, GRBG or RGGB), demosaiced by a
     * picture session with bilinear interpolation.
     */
    BAYER(Codec.RAW_VIDEO),

    /**
     * Raw sensor samples behind a Bayer color filter with 10 to 16 significant bits in 16-bit words,
     * demosaiced by a picture session with bilinear interpolation and rounded to 8 bits.
     */
    BAYER_HIGH_DEPTH(Codec.RAW_VIDEO),

    /**
     * Motion-JPEG: every frame is a complete JPEG image.
     */
    MJPEG(Codec.MJPEG),

    /**
     * An H.264 (AVC) elementary stream, as UVC 1.5 cameras send it.
     */
    H264(Codec.H264),

    /**
     * An H.265 (HEVC) elementary stream, as UVC 1.5 cameras send it.
     */
    HEVC(Codec.HEVC);

    /**
     * The codec of the samples.
     */
    private final Codec codec;

    /**
     * Describes a family.
     *
     * @param codec the codec of the samples
     */
    CameraPixelFormat(Codec codec) {
        this.codec = codec;
    }

    /**
     * Returns the codec of the samples.
     *
     * @return {@link Codec#RAW_VIDEO} for the uncompressed families, else {@link Codec#MJPEG},
     * {@link Codec#H264} or {@link Codec#HEVC}
     */
    public Codec codec() {
        return codec;
    }

    /**
     * Returns whether the camera sends a compressed bitstream, which a {@link CompressedCaptureSession}
     * delivers undecoded.
     *
     * @return whether the family is {@link #MJPEG}, {@link #H264} or {@link #HEVC}
     */
    public boolean compressed() {
        return codec != Codec.RAW_VIDEO;
    }

    /**
     * Returns whether a picture session can deliver this family as pictures.
     *
     * @return {@code false} for {@link #H264} and {@link #HEVC}, which only a
     * {@link CompressedCaptureSession} delivers
     */
    public boolean decodable() {
        return this != H264 && this != HEVC;
    }
}
