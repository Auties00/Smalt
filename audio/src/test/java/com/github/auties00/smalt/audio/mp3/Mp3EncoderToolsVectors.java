package com.github.auties00.smalt.audio.mp3;

import com.github.auties00.smalt.audio.ChannelLayout;

/**
 * The hosted vectors of the MP3 encoder's optional coding tools: streams Smalt's encoder wrote, each with the decode
 * of LAME 3.100 ({@code lame --decode -t}, 16-bit little-endian PCM without the 529 samples of decoder delay LAME
 * trims, gzip-compressed) as the independent reference.
 *
 * <p>The free-format streams are regression goldens by design: {@link Mp3EncoderToolsTest} checks that the encoder
 * still writes them byte for byte, so that LAME's decode of them stays a reference for the encoder (FFmpeg does not
 * decode free format). The mixed-block streams check the decoder. To regenerate, encode {@link #signal()} with
 * {@link #options()}, decode the stream with {@code lame --decode -t} and gzip the PCM.
 */
enum Mp3EncoderToolsVectors {
    /**
     * Free format at 200 kbit/s, 44.1 kHz stereo music, one second.
     */
    FREE_FORMAT_MPEG1("smalt-mp3-free-200k-44k.mp3", 44_100, 2, Mp3Encoding.Shape.MUSIC,
            Mp3EncoderOptions.builder().cbr(200_000).freeFormat(true).build()),

    /**
     * Free format at 44 kbit/s, 22.05 kHz mono music, one second.
     */
    FREE_FORMAT_MPEG2("smalt-mp3-free-44k-22k.mp3", 22_050, 1, Mp3Encoding.Shape.MUSIC,
            Mp3EncoderOptions.builder().format(22_050, ChannelLayout.MONO).cbr(44_000).freeFormat(true).build()),

    /**
     * Mixed blocks at 128 kbit/s, 44.1 kHz stereo transients, one second.
     */
    MIXED_MPEG1("smalt-mp3-mixed-44k.mp3", 44_100, 2, Mp3Encoding.Shape.TRANSIENTS,
            Mp3EncoderOptions.builder().cbr(128_000).mixedBlocks(true).build()),

    /**
     * Mixed blocks at 64 kbit/s, 22.05 kHz stereo transients, one second.
     */
    MIXED_MPEG2("smalt-mp3-mixed-22k.mp3", 22_050, 2, Mp3Encoding.Shape.TRANSIENTS,
            Mp3EncoderOptions.builder().format(22_050, ChannelLayout.STEREO).cbr(64_000).mixedBlocks(true).build());

    /**
     * The decoder delay LAME trims from the start of its decode.
     */
    static final int LAME_DELAY = 529;

    private final String file;

    private final int rate;

    private final int channels;

    private final Mp3Encoding.Shape shape;

    private final Mp3EncoderOptions options;

    Mp3EncoderToolsVectors(String file, int rate, int channels, Mp3Encoding.Shape shape, Mp3EncoderOptions options) {
        this.file = file;
        this.rate = rate;
        this.channels = channels;
        this.shape = shape;
        this.options = options;
    }

    /** The hosted stream. */
    String file() {
        return file;
    }

    /** The hosted LAME decode of the stream. */
    String reference() {
        return file.replace(".mp3", ".lame.pcm.gz");
    }

    /** The options the stream was encoded with. */
    Mp3EncoderOptions options() {
        return options;
    }

    /** The number of channels. */
    int channels() {
        return channels;
    }

    /** The encoded signal. */
    float[][] signal() {
        return Mp3Encoding.signal(shape, channels, rate, rate, 86);
    }
}
