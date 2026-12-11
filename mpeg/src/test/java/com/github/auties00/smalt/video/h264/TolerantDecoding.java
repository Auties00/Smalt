package com.github.auties00.smalt.video.h264;

import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.video.VideoFrame;

/**
 * Drives the tolerant calls of {@link H264Decoder} for tests that look at the whole output of each call with its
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

    public static void decode(H264Decoder decoder, Packet packet, Sink sink) throws Exception {
        decoder.decodeTolerant(packet);
        drain(decoder, sink);
    }

    public static void decodeIncomplete(H264Decoder decoder, Packet packet, Sink sink) throws Exception {
        decoder.decodeIncomplete(packet);
        drain(decoder, sink);
    }

    public static void finish(H264Decoder decoder, Sink sink) throws Exception {
        decoder.finishTolerant();
        drain(decoder, sink);
    }

    private static void drain(H264Decoder decoder, Sink sink) throws Exception {
        Codecs.drain(decoder, frame -> sink.accept(frame, frame.damaged()));
    }
}
