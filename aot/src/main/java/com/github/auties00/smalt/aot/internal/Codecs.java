package com.github.auties00.smalt.aot.internal;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioDecoder;
import com.github.auties00.smalt.audio.AudioEncoder;
import com.github.auties00.smalt.audio.IntegerAudioBuffer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.function.CheckedConsumer;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.video.VideoDecoder;
import com.github.auties00.smalt.video.VideoEncoder;
import com.github.auties00.smalt.video.VideoFrame;

import java.util.function.Consumer;

/**
 * Drives codecs for workloads: every method makes one call on a codec, then polls until {@code null}, passing what it
 * gets to a consumer. A block or frame is valid only while the consumer runs; packets belong to the consumer.
 */
final class Codecs {
    private Codecs() {
        throw new AssertionError();
    }

    static void decode(VideoDecoder decoder, Packet packet, Consumer<? super VideoFrame> output)
            throws MediaException, InterruptedException {
        decoder.decode(packet);
        drain(decoder, output);
    }

    static void finish(VideoDecoder decoder, Consumer<? super VideoFrame> output)
            throws MediaException, InterruptedException {
        decoder.finish();
        drain(decoder, output);
    }

    private static void drain(VideoDecoder decoder, Consumer<? super VideoFrame> output)
            throws MediaException, InterruptedException {
        for (var frame = decoder.poll(); frame != null; frame = decoder.poll()) {
            output.accept(frame);
        }
    }

    static void decode(AudioDecoder decoder, Packet packet, Consumer<? super AudioBuffer> output)
            throws MediaException, InterruptedException {
        decoder.decode(packet);
        drain(decoder, output);
    }

    static void finish(AudioDecoder decoder, Consumer<? super AudioBuffer> output)
            throws MediaException, InterruptedException {
        decoder.finish();
        drain(decoder, output);
    }

    /** {@return what {@link AudioDecoder#conceal(int)} returned} */
    static int conceal(AudioDecoder decoder, int samples, Consumer<? super AudioBuffer> output)
            throws MediaException, InterruptedException {
        var produced = decoder.conceal(samples);
        drain(decoder, output);
        return produced;
    }

    private static void drain(AudioDecoder decoder, Consumer<? super AudioBuffer> output)
            throws MediaException, InterruptedException {
        for (var block = decoder.poll(); block != null; block = decoder.poll()) {
            output.accept(block);
        }
    }

    static void decodeIntegers(AudioDecoder decoder, Packet packet, Consumer<? super IntegerAudioBuffer> output)
            throws MediaException, InterruptedException {
        decoder.decode(packet);
        drainIntegers(decoder, output);
    }

    static void finishIntegers(AudioDecoder decoder, Consumer<? super IntegerAudioBuffer> output)
            throws MediaException, InterruptedException {
        decoder.finish();
        drainIntegers(decoder, output);
    }

    private static void drainIntegers(AudioDecoder decoder, Consumer<? super IntegerAudioBuffer> output)
            throws MediaException, InterruptedException {
        for (var block = decoder.pollIntegers(); block != null; block = decoder.pollIntegers()) {
            output.accept(block);
        }
    }

    static <X extends Exception> void encode(VideoEncoder encoder, VideoFrame frame,
                                             CheckedConsumer<? super Packet, X> output)
            throws X, MediaException, InterruptedException {
        encoder.encode(frame);
        drain(encoder, output);
    }

    static <X extends Exception> void finish(VideoEncoder encoder, CheckedConsumer<? super Packet, X> output)
            throws X, MediaException, InterruptedException {
        encoder.finish();
        drain(encoder, output);
    }

    private static <X extends Exception> void drain(VideoEncoder encoder, CheckedConsumer<? super Packet, X> output)
            throws X, MediaException, InterruptedException {
        for (var packet = encoder.poll(); packet != null; packet = encoder.poll()) {
            output.accept(packet);
        }
    }

    static <X extends Exception> void encode(AudioEncoder encoder, AudioBuffer input,
                                             CheckedConsumer<? super Packet, X> output) throws X, InterruptedException {
        encoder.encode(input);
        drain(encoder, output);
    }

    static <X extends Exception> void encode(AudioEncoder encoder, IntegerAudioBuffer input,
                                             CheckedConsumer<? super Packet, X> output) throws X, InterruptedException {
        encoder.encode(input);
        drain(encoder, output);
    }

    static <X extends Exception> void finish(AudioEncoder encoder, CheckedConsumer<? super Packet, X> output)
            throws X, InterruptedException {
        encoder.finish();
        drain(encoder, output);
    }

    private static <X extends Exception> void drain(AudioEncoder encoder, CheckedConsumer<? super Packet, X> output)
            throws X, InterruptedException {
        for (var packet = encoder.poll(); packet != null; packet = encoder.poll()) {
            output.accept(packet);
        }
    }
}
