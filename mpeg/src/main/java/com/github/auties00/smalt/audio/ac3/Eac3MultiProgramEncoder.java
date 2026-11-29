package com.github.auties00.smalt.audio.ac3;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.ac3.internal.EncoderSession;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Encodes several programs into one Dolby Digital Plus (E-AC-3) stream, each program an independent substream, as
 * ETSI TS 102 366 clause E.1.3.1.2 allows: a main program in independent substream 0 and up to seven more, such as
 * an associated audio service (a commentary or a description of the video), which a decoder selects or mixes with
 * the main one (clause E.2.10; see {@link Ac3DecoderOptions#program()}).
 *
 * <p>Program {@code i} of the list is coded as independent substream {@code i} by an {@link Eac3Encoder} with its
 * options, so each program has its own layout, bit rate, tools, metadata (with the program and external program scale
 * factors of {@link Ac3Metadata#programScale()} and {@link Ac3Metadata#externalProgramScale()} that control the mix);
 * a program beyond 5.1 is followed by its dependent substreams. Every packet is one access unit: the
 * frames of program 0, then those of program 1 and so on, all coding the same samples. The programs share the
 * sampling rate and the number of blocks per frame, as the clause requires, and so the {@link #frameSize()} and the
 * {@link #delay()}; the bit rate of the stream is the sum of theirs. Packets carry consecutive timestamps starting at
 * zero. Instances are not thread-safe.
 */
public final class Eac3MultiProgramEncoder implements AutoCloseable {
    /**
     * The largest number of programs: the independent substreams 0 to 7.
     */
    private static final int MAX_PROGRAMS = 8;

    /**
     * The options of each program.
     */
    private final List<Eac3EncoderOptions> programs;

    /**
     * The frame buffering and coding of each program.
     */
    private final EncoderSession[] sessions;

    /**
     * The access units each program has coded and the stream has not emitted, by program.
     */
    private final List<ArrayDeque<Packet>> queues;

    /**
     * The number of samples emitted in packets.
     */
    private long emitted;

    /**
     * Constructs an encoder of programs.
     *
     * @param programs the options of each program, in substream order, 1 to 8 of them
     * @throws IllegalArgumentException if there are no programs or more than eight, or their sampling rates or
     * blocks per frame differ
     */
    public Eac3MultiProgramEncoder(List<Eac3EncoderOptions> programs) {
        this.programs = List.copyOf(programs);
        if (this.programs.isEmpty() || this.programs.size() > MAX_PROGRAMS) {
            throw new IllegalArgumentException("a stream holds 1 to " + MAX_PROGRAMS + " programs, not "
                    + this.programs.size());
        }
        var first = this.programs.getFirst();
        for (var program : this.programs) {
            if (program.sampleRate() != first.sampleRate() || program.blocksPerFrame() != first.blocksPerFrame()) {
                throw new IllegalArgumentException("the programs of a stream share their sampling rate and blocks per"
                        + " frame");
            }
        }
        this.sessions = new EncoderSession[this.programs.size()];
        this.queues = new ArrayList<>(sessions.length);
        for (var index = 0; index < sessions.length; index++) {
            sessions[index] = Eac3Encoder.session(this.programs.get(index), index);
            queues.add(new ArrayDeque<>());
        }
    }

    /**
     * {@return the options of each program, in substream order}
     */
    public List<Eac3EncoderOptions> programs() {
        return programs;
    }

    /**
     * {@return the codec of the stream, {@link Codec#EAC3}}
     */
    public Codec codec() {
        return Codec.EAC3;
    }

    /**
     * {@return the sampling rate of every program}
     */
    public int sampleRate() {
        return programs.getFirst().sampleRate();
    }

    /**
     * {@return the samples per channel of one access unit, {@code 256} times the blocks per frame}
     */
    public int frameSize() {
        return programs.getFirst().frameSize();
    }

    /**
     * {@return the delay of the decoded output behind the input, 256 samples}
     */
    public int delay() {
        return EncoderSession.DELAY;
    }

    /**
     * {@return the input layout of a program}
     *
     * @param program the index of the program
     * @throws IndexOutOfBoundsException if there is no such program
     */
    public ChannelLayout layout(int program) {
        return programs.get(program).layout();
    }

    /**
     * Encodes the samples of every program and emits the access units they complete.
     *
     * @param inputs the samples of each program, in its sampling rate and {@link #layout(int)}, all with the same
     * number of samples
     * @param output receives the packets
     * @throws IllegalArgumentException if the number of inputs is not the number of programs, an input's rate or
     * layout differs from its program's, or the inputs differ in length
     * @throws IllegalStateException if the encoder was flushed
     */
    public void encode(List<AudioBuffer> inputs, Consumer<Packet> output) {
        Objects.requireNonNull(inputs, "inputs");
        Objects.requireNonNull(output, "output");
        if (inputs.size() != sessions.length) {
            throw new IllegalArgumentException("expected " + sessions.length + " inputs, got " + inputs.size());
        }
        var frames = inputs.getFirst().frames();
        for (var input : inputs) {
            if (input.frames() != frames) {
                throw new IllegalArgumentException("the inputs of the programs differ in length");
            }
        }
        for (var index = 0; index < sessions.length; index++) {
            sessions[index].encode(inputs.get(index), queues.get(index)::add);
        }
        emit(output);
    }

    /**
     * Pads every program with silence until its frames cover every input sample plus the {@link #delay()}, and
     * emits every access unit still held; a second call emits nothing.
     *
     * @param output receives the packets
     */
    public void flush(Consumer<Packet> output) {
        Objects.requireNonNull(output, "output");
        for (var index = 0; index < sessions.length; index++) {
            sessions[index].flush(queues.get(index)::add);
        }
        emit(output);
    }

    /**
     * Emits every access unit all programs have coded.
     *
     * @param output receives the packets
     */
    private void emit(Consumer<Packet> output) {
        var frameSize = frameSize();
        while (true) {
            for (var queue : queues) {
                if (queue.isEmpty()) {
                    return;
                }
            }
            var unit = new ByteArrayOutputStream();
            for (var queue : queues) {
                unit.writeBytes(queue.poll().data());
            }
            output.accept(new Packet(0, unit.toByteArray(), emitted, emitted, frameSize, true));
            emitted += frameSize;
        }
    }

    /**
     * Releases nothing: the encoder holds no native resources.
     */
    @Override
    public void close() {
    }
}
