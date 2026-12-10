package com.github.auties00.smalt.testkit;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioDecoder;
import com.github.auties00.smalt.audio.AudioEncoder;
import com.github.auties00.smalt.audio.DoubleAudioBuffer;
import com.github.auties00.smalt.audio.IntegerAudioBuffer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.video.VideoDecoder;
import com.github.auties00.smalt.video.VideoEncoder;
import com.github.auties00.smalt.video.VideoFrame;

import java.util.function.Consumer;

/**
 * Drives codecs for tests that look at the whole output of each call: every method makes one call on a codec, then
 * polls until {@code null}, passing what it gets to a consumer. A block or frame is valid only while the consumer runs;
 * packets belong to the consumer. What a poll throws ends the method, after the output before it was passed on.
 */
public final class Codecs {
    private Codecs() {
        throw new AssertionError();
    }

    public static void decode(VideoDecoder decoder, Packet packet, Consumer<? super VideoFrame> output)
            throws MediaException {
        decoder.decode(packet);
        drain(decoder, output);
    }

    public static void finish(VideoDecoder decoder, Consumer<? super VideoFrame> output) throws MediaException {
        decoder.finish();
        drain(decoder, output);
    }

    private static void drain(VideoDecoder decoder, Consumer<? super VideoFrame> output) throws MediaException {
        for (var frame = decoder.poll(); frame != null; frame = decoder.poll()) {
            output.accept(frame);
        }
    }

    public static void decode(AudioDecoder decoder, Packet packet, Consumer<? super AudioBuffer> output)
            throws MediaException {
        decoder.decode(packet);
        drain(decoder, output);
    }

    public static void finish(AudioDecoder decoder, Consumer<? super AudioBuffer> output) throws MediaException {
        decoder.finish();
        drain(decoder, output);
    }

    /** {@return what {@link AudioDecoder#conceal(int)} returned} */
    public static int conceal(AudioDecoder decoder, int samples, Consumer<? super AudioBuffer> output)
            throws MediaException {
        var produced = decoder.conceal(samples);
        drain(decoder, output);
        return produced;
    }

    private static void drain(AudioDecoder decoder, Consumer<? super AudioBuffer> output) throws MediaException {
        for (var block = decoder.poll(); block != null; block = decoder.poll()) {
            output.accept(block);
        }
    }

    public static void decodeIntegers(AudioDecoder decoder, Packet packet, Consumer<? super IntegerAudioBuffer> output)
            throws MediaException {
        decoder.decode(packet);
        drainIntegers(decoder, output);
    }

    public static void finishIntegers(AudioDecoder decoder, Consumer<? super IntegerAudioBuffer> output)
            throws MediaException {
        decoder.finish();
        drainIntegers(decoder, output);
    }

    private static void drainIntegers(AudioDecoder decoder, Consumer<? super IntegerAudioBuffer> output)
            throws MediaException {
        for (var block = decoder.pollIntegers(); block != null; block = decoder.pollIntegers()) {
            output.accept(block);
        }
    }

    public static void decodeDoubles(AudioDecoder decoder, Packet packet, Consumer<? super DoubleAudioBuffer> output)
            throws MediaException {
        decoder.decode(packet);
        drainDoubles(decoder, output);
    }

    public static void finishDoubles(AudioDecoder decoder, Consumer<? super DoubleAudioBuffer> output)
            throws MediaException {
        decoder.finish();
        drainDoubles(decoder, output);
    }

    private static void drainDoubles(AudioDecoder decoder, Consumer<? super DoubleAudioBuffer> output)
            throws MediaException {
        for (var block = decoder.pollDoubles(); block != null; block = decoder.pollDoubles()) {
            output.accept(block);
        }
    }

    public static void encode(VideoEncoder encoder, VideoFrame frame, Consumer<? super Packet> output) {
        encoder.encode(frame);
        drain(encoder, output);
    }

    public static void finish(VideoEncoder encoder, Consumer<? super Packet> output) {
        encoder.finish();
        drain(encoder, output);
    }

    private static void drain(VideoEncoder encoder, Consumer<? super Packet> output) {
        for (var packet = encoder.poll(); packet != null; packet = encoder.poll()) {
            output.accept(packet);
        }
    }

    public static void encode(AudioEncoder encoder, AudioBuffer input, Consumer<? super Packet> output) {
        encoder.encode(input);
        drain(encoder, output);
    }

    public static void encode(AudioEncoder encoder, IntegerAudioBuffer input, Consumer<? super Packet> output) {
        encoder.encode(input);
        drain(encoder, output);
    }

    public static void encode(AudioEncoder encoder, DoubleAudioBuffer input, Consumer<? super Packet> output) {
        encoder.encode(input);
        drain(encoder, output);
    }

    public static void finish(AudioEncoder encoder, Consumer<? super Packet> output) {
        encoder.finish();
        drain(encoder, output);
    }

    private static void drain(AudioEncoder encoder, Consumer<? super Packet> output) {
        for (var packet = encoder.poll(); packet != null; packet = encoder.poll()) {
            output.accept(packet);
        }
    }
}
