package com.github.auties00.smalt.video.h264;

import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.video.VideoFrame;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives a {@linkplain H264DecoderOptions#tolerant() tolerant} {@link H264Decoder} for tests that look at the whole output of each call with its
 * integrity: every method makes one call, then polls until {@code null}. A frame is valid only while the sink runs.
 */
public final class TolerantDecoding {
    private TolerantDecoding() {
        throw new AssertionError();
    }

    /** Receives the frames with {@link VideoFrame#damaged()}. */
    @FunctionalInterface
    public interface Sink {
        void accept(VideoFrame frame, boolean damaged);
    }

    /** Returns options whose decoder reports corrupt data only as damage. */
    public static H264DecoderOptions tolerant(H264DecoderOptions options) {
        return options.toBuilder().tolerant(true).build();
    }

    public static void decode(H264Decoder decoder, Packet packet, Sink sink) throws Exception {
        assertTrue(decoder.options().tolerant(), "a decoder of TolerantDecoding.tolerant(options)");
        decoder.decode(packet);
        drain(decoder, sink);
    }

    public static void decodeIncomplete(H264Decoder decoder, Packet packet, Sink sink) throws Exception {
        decoder.decodeIncomplete(packet);
        drain(decoder, sink);
    }

    public static void finish(H264Decoder decoder, Sink sink) throws Exception {
        assertTrue(decoder.options().tolerant(), "a decoder of TolerantDecoding.tolerant(options)");
        decoder.finish();
        drain(decoder, sink);
    }

    private static void drain(H264Decoder decoder, Sink sink) throws Exception {
        Codecs.drain(decoder, frame -> sink.accept(frame, frame.damaged()));
    }
}
