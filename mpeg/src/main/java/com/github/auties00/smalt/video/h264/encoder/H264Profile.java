package com.github.auties00.smalt.video.h264.encoder;

/**
 * Enumerates the H.264 profiles an {@link H264Encoder} produces.
 *
 * <p>The profile selects the entropy coder (CABAC, unless {@link H264EncoderOptions#cavlc()} asks for CAVLC
 * or the profile has CAVLC only: {@link #CONSTRAINED_BASELINE}, {@link #EXTENDED} and {@link #CAVLC_444_INTRA})
 * and the coding tools, and bounds the chroma format, the bit depth and lossless coding of the stream
 * ({@link H264EncoderOptions#chromaFormat()}, {@link H264EncoderOptions#bitDepth()},
 * {@link H264EncoderOptions#lossless()}):
 * <table class="striped">
 * <caption>Formats each profile codes</caption>
 * <thead>
 * <tr><th scope="col">Profile</th><th scope="col">Chroma formats</th><th scope="col">Bit depths</th>
 * <th scope="col">Lossless</th><th scope="col">Interlaced</th><th scope="col">Pictures</th></tr>
 * </thead>
 * <tbody>
 * <tr><td>{@link #CONSTRAINED_BASELINE}</td><td>4:2:0</td><td>8</td><td>no</td><td>no</td><td>I, P</td></tr>
 * <tr><td>{@link #EXTENDED}</td><td>4:2:0</td><td>8</td><td>no</td><td>yes</td><td>I, P, B</td></tr>
 * <tr><td>{@link #MAIN}</td><td>4:2:0</td><td>8</td><td>no</td><td>yes</td><td>I, P, B</td></tr>
 * <tr><td>{@link #HIGH}</td><td>4:0:0, 4:2:0</td><td>8</td><td>no</td><td>yes</td><td>I, P, B</td></tr>
 * <tr><td>{@link #HIGH_10}</td><td>4:0:0, 4:2:0</td><td>8 to 10</td><td>no</td><td>yes</td><td>I, P, B</td></tr>
 * <tr><td>{@link #HIGH_422}</td><td>4:0:0, 4:2:0, 4:2:2</td><td>8 to 10</td><td>no</td><td>yes</td>
 * <td>I, P, B</td></tr>
 * <tr><td>{@link #HIGH_444_PREDICTIVE}</td><td>4:0:0, 4:2:0, 4:2:2, 4:4:4</td><td>8 to 14</td><td>yes</td>
 * <td>yes</td><td>I, P, B</td></tr>
 * <tr><td>{@link #HIGH_10_INTRA}</td><td>4:0:0, 4:2:0</td><td>8 to 10</td><td>no</td><td>yes</td>
 * <td>IDR</td></tr>
 * <tr><td>{@link #HIGH_422_INTRA}</td><td>4:0:0, 4:2:0, 4:2:2</td><td>8 to 10</td><td>no</td><td>yes</td>
 * <td>IDR</td></tr>
 * <tr><td>{@link #HIGH_444_INTRA}</td><td>4:0:0, 4:2:0, 4:2:2, 4:4:4</td><td>8 to 14</td><td>yes</td>
 * <td>yes</td><td>IDR</td></tr>
 * <tr><td>{@link #CAVLC_444_INTRA}</td><td>4:0:0, 4:2:0, 4:2:2, 4:4:4</td><td>8 to 14</td><td>yes</td>
 * <td>yes</td><td>IDR</td></tr>
 * </tbody>
 * </table>
 * {@link #CONSTRAINED_BASELINE} codes I and P pictures only; the profiles of I, P and B pictures also code B
 * pictures when the options ask for them ({@link H264EncoderOptions#bFrames()}), with CABAC or CAVLC. The Intra
 * profiles code every picture as an IDR picture that no other picture references, so every packet is a key
 * frame and decodes on its own; their streams code interlaced video as macroblock pairs
 * ({@link H264FieldCoding#MBAFF}), not as field pictures.
 */
public enum H264Profile {
    /**
     * Constrained Baseline ({@code profile_idc} 66 with {@code constraint_set0_flag} and
     * {@code constraint_set1_flag}): CAVLC, I and P slices; decodable by every H.264 decoder.
     */
    CONSTRAINED_BASELINE(66, false),

    /**
     * Extended ({@code profile_idc} 88): CAVLC, I, P and B slices, frame and field coding, without the 8x8
     * transform. The encoder codes neither slice data partitioning nor SP and SI slices, the tools only
     * this profile has, so its streams are Extended streams that use the tools Extended shares with Main.
     */
    EXTENDED(88, false),

    /**
     * Main ({@code profile_idc} 77 with {@code constraint_set1_flag}): CABAC or CAVLC, I, P and B slices,
     * frame and field coding.
     */
    MAIN(77, false),

    /**
     * High ({@code profile_idc} 100): Main plus the 8x8 transform, 8x8 intra prediction and
     * monochrome (4:0:0) streams.
     */
    HIGH(100, false),

    /**
     * High 10 ({@code profile_idc} 110): High with samples of up to 10 bits.
     */
    HIGH_10(110, false),

    /**
     * High 4:2:2 ({@code profile_idc} 122): High 10 plus 4:2:2 chroma.
     */
    HIGH_422(122, false),

    /**
     * High 4:4:4 Predictive ({@code profile_idc} 244): High 4:2:2 plus 4:4:4 chroma, coded together or as
     * separate color planes, samples of up to 14 bits and lossless coding.
     */
    HIGH_444_PREDICTIVE(244, false),

    /**
     * High 10 Intra ({@code profile_idc} 110 with {@code constraint_set3_flag}): High 10 with IDR pictures
     * only.
     */
    HIGH_10_INTRA(110, true),

    /**
     * High 4:2:2 Intra ({@code profile_idc} 122 with {@code constraint_set3_flag}): High 4:2:2 with IDR
     * pictures only.
     */
    HIGH_422_INTRA(122, true),

    /**
     * High 4:4:4 Intra ({@code profile_idc} 244 with {@code constraint_set3_flag}): High 4:4:4 Predictive
     * with IDR pictures only, lossless coding and separate color planes included.
     */
    HIGH_444_INTRA(244, true),

    /**
     * CAVLC 4:4:4 Intra ({@code profile_idc} 44): High 4:4:4 Intra entropy coded with CAVLC.
     */
    CAVLC_444_INTRA(44, true);

    private final int profileIdc;

    private final boolean intra;

    H264Profile(int profileIdc, boolean intra) {
        this.profileIdc = profileIdc;
        this.intra = intra;
    }

    /**
     * {@return the {@code profile_idc} written to the sequence parameter set}
     */
    public int profileIdc() {
        return profileIdc;
    }

    /**
     * {@return whether the profile is an Intra profile, whose streams code IDR pictures only}
     */
    public boolean intraOnly() {
        return intra;
    }

    /**
     * {@return whether the profile entropy codes with CAVLC only}
     */
    boolean cavlcOnly() {
        return this == CONSTRAINED_BASELINE || this == EXTENDED || this == CAVLC_444_INTRA;
    }

    /**
     * {@return whether the profile codes 4:2:2 chroma}
     */
    boolean chroma422() {
        return this == HIGH_422 || this == HIGH_422_INTRA || chroma444();
    }

    /**
     * {@return whether the profile codes 4:4:4 chroma, separate color planes and lossless macroblocks}
     */
    boolean chroma444() {
        return this == HIGH_444_PREDICTIVE || this == HIGH_444_INTRA || this == CAVLC_444_INTRA;
    }

    /**
     * {@return whether the profile has the 8x8 transform, 8x8 intra prediction and the
     * {@code profile_idc} 100 and later syntax of the sequence parameter set}
     */
    boolean high() {
        return profileIdc >= 100 || profileIdc == 44;
    }

    /**
     * {@return the largest sample bit depth of the profile}
     */
    int maxBitDepth() {
        return switch (this) {
            case CONSTRAINED_BASELINE, EXTENDED, MAIN, HIGH -> 8;
            case HIGH_10, HIGH_422, HIGH_10_INTRA, HIGH_422_INTRA -> 10;
            case HIGH_444_PREDICTIVE, HIGH_444_INTRA, CAVLC_444_INTRA -> 14;
        };
    }
}
