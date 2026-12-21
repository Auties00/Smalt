package com.github.auties00.smalt.audio;

import com.github.auties00.smalt.audio.process.ChannelMixer;
import com.github.auties00.smalt.audio.process.Resampler;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.internal.MuxerCheckpoints;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.codec.EncoderCheckpoints;
import com.github.auties00.smalt.internal.codec.EncoderTail;
import com.github.auties00.smalt.internal.codec.ResamplerStates;
import com.github.auties00.smalt.internal.codec.WriterSupport;
import com.github.auties00.smalt.internal.task.Uninterruptible;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.transcode.OutputContainer;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Objects;

/**
 * Encodes planar samples into the audio track of a new media file, the writing counterpart of
 * {@link AudioReader}.
 *
 * <p>The writer opens the encoder and the muxer, declares the track and keeps its timing: blocks
 * of any length are passed in order through {@code write} in the input format of the
 * {@link AudioWriterOptions}, mixed and resampled to the coded format when the two differ, and
 * {@link #finish()} encodes the rest and completes the file. The file marks the encoder's priming
 * and the padding of the last frame where the container can (the MP4 edit list, the Ogg granule
 * positions, the Matroska codec delay and discard padding), so an {@link AudioReader} of it
 * returns as many samples as were coded (the samples written, resampled when the rates differ),
 * neither delayed nor padded, unless the container leaves the trim unsaid (the ADTS, AC-3 and AMR
 * elementary streams, and an MP3 file written to a sink that cannot seek back to its LAME tag).
 * An instance
 * that is closed without finishing leaves the output incomplete, so it is typically used as:
 * {@snippet :
 * try (var writer = AudioWriter.open(sink, OutputContainer.OGG, AudioWriterOptions.of(44_100, ChannelLayout.STEREO))) {
 *     for (var block = reader.read(); block != null; block = reader.read()) {
 *         writer.write(block);
 *     }
 *     writer.finish();
 * }
 * }
 *
 * <p>Integer blocks reach an encoder that codes integers ({@link AudioEncoder#supportsIntegerInput()})
 * unchanged, and 64-bit float blocks an encoder that keeps their precision, when the input needs no
 * mixing or resampling; otherwise they are converted to floats first. Integer, float and double
 * blocks may be mixed in one stream.
 *
 * <p>A call that ends with {@link InterruptedException} has had no effect: the writer and the bytes its sink finally
 * holds are as if it had not been made, so the same call may be made again, or another one, and the file is that of
 * a run without the interrupt. A {@code write} encodes its block as its one step that answers an interrupt; once
 * the block is encoded the call has its effect, and the packets that the muxer did not take before an interrupt
 * are handed over first by the next call, which returns normally with the interrupt status set. {@link #finish()}
 * saves the state of the resampler and the encoder before it flushes them and takes the flush back, with the packets
 * it made, when it is interrupted before its output's commit, under the rules of the muxer's own
 * {@link Muxer#finish()} (a sink that cannot seek and took a part of the file keeps it). An encoder of another
 * provider, or a muxer of the caller's, offers no such state: their finish cannot be taken back once begun, so an
 * interrupted {@code finish()} keeps its place, and only {@code finish()}, which goes on, or {@link #close()} can
 * follow. A call that fails otherwise leaves the writer usable only for {@link #close()}.
 *
 * <p>Instances are not thread-safe.
 */
public final class AudioWriter implements AutoCloseable {
    /**
     * The identifier of the written track.
     */
    private static final int TRACK_ID = 1;

    private final Muxer muxer;
    private final AudioEncoder encoder;
    private final AudioTrack track;

    /**
     * Holds the encoder's last packet back, so that it can end at the last sample.
     */
    private final EncoderTail tail;

    private final int sampleRate;
    private final ChannelLayout layout;

    /**
     * The mixer from the input to the coded layout, or {@code null} when they are equal.
     */
    private final ChannelMixer mixer;

    /**
     * The resampler from the input to the coded rate, or {@code null} when they are equal.
     */
    private final Resampler resampler;

    /**
     * The state of {@link #resampler} before the running call, which an interrupted call puts back, or {@code null}
     * when there is no resampler.
     */
    private final Resampler resamplerSaved;

    /**
     * Whether the mixer runs before the resampler, so the resampler filters the fewer channels.
     */
    private final boolean mixFirst;

    /**
     * The input converted to floats, grown to the largest block, or {@code null} before the first
     * integer or double block that needs it.
     */
    private float[][] converted;

    /**
     * The output of the mixer, grown to the largest block, or {@code null}.
     */
    private float[][] mixed;

    /**
     * The output of the resampler, grown to the largest block, or {@code null}.
     */
    private float[][] resampled;

    /**
     * The block handed to the encoder, wrapping one of the arrays above, or {@code null}.
     */
    private AudioBuffer block;

    /**
     * The number of input samples per channel written.
     */
    private long framesWritten;

    /**
     * The number of samples per channel passed to the encoder, at the coded rate.
     */
    private long encodedFrames;

    private boolean finished;

    /**
     * Whether a call failed after it started encoding, which leaves the output unusable.
     */
    private boolean failed;

    /**
     * A packet taken from the encoder that the muxer has not taken yet, or {@code null}.
     */
    private Packet owed;

    /**
     * Whether the encoder may still queue packets of encoded samples that the muxer has not taken.
     */
    private boolean polling;

    /**
     * The finish that cannot be taken back, after it was interrupted, or {@code null}.
     */
    private Finishing finishing;

    /**
     * Constructs a writer and declares its track.
     *
     * @param muxer the muxer, owned by the writer, to which nothing was written
     * @param encoder the encoder, owned by the writer
     * @param options the settings
     */
    private AudioWriter(Muxer muxer, AudioEncoder encoder, AudioWriterOptions options) throws IOException,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        this.muxer = muxer;
        this.encoder = encoder;
        this.sampleRate = options.sampleRate();
        this.layout = options.layout();
        var codedLayout = encoder.layout();
        this.mixer = codedLayout.equals(layout) ? null : new ChannelMixer(layout, codedLayout);
        this.mixFirst = codedLayout.channels() <= layout.channels();
        this.resampler = encoder.sampleRate() == sampleRate ? null : new Resampler(sampleRate, encoder.sampleRate(),
                mixFirst ? codedLayout.channels() : layout.channels(), Resampler.Quality.STANDARD);
        this.resamplerSaved = resampler == null ? null : new Resampler(resampler.inputRate(), resampler.outputRate(),
                resampler.channels(), Resampler.Quality.STANDARD);
        this.track = EncoderTail.track(encoder, TRACK_ID).language(options.language().orElse(null)).build();
        this.tail = new EncoderTail(TRACK_ID);
        WriterSupport.requireTags(muxer, options.tags());
        WriterSupport.addTrack(muxer, track);
        WriterSupport.writeTags(muxer, options.tags());
    }

    /**
     * Creates a writer of a file of a container profile for 48 kHz stereo input, coded with the
     * profile's default codec.
     *
     * @param output the sink, written from its position and not closed by the writer
     * @param container the file profile
     * @return the writer, which the caller finishes and closes
     * @throws IllegalArgumentException if the profile carries no audio
     * @throws MediaException.Unsupported if no encoder is available for a default codec of the
     * profile
     * @throws IOException if writing the sink fails
     * @throws MediaException.LimitExceeded if the codec configuration the muxer reads exceeds the default limits
     * @throws MediaException.CapacityExceeded if the tags exceed what the container can store
     * @throws InterruptedException if the thread is interrupted
     * @see #open(MediaSink, OutputContainer, AudioWriterOptions)
     */
    public static AudioWriter open(MediaSink output, OutputContainer container) throws IOException,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        return open(output, container, AudioWriterOptions.defaults());
    }

    /**
     * Creates a writer of a file of a container profile.
     *
     * <p>The codec is {@link AudioWriterOptions#codec()}, or else the first codec of
     * {@link OutputContainer#audioCodecs()} that an encoder is available for. The muxer is the one
     * {@link Containers#openMuxer(OutputContainer, MediaSink)} returns.
     *
     * @param output the sink, written from its position and not closed by the writer
     * @param container the file profile
     * @param options the input format, codec and coding settings
     * @return the writer, which the caller finishes and closes
     * @throws IllegalArgumentException if the profile cannot carry the codec or carries no audio,
     * or the codec cannot code the input format or bitrate in any of the formats the options allow
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if no encoder is available for the codec, or the tags are not
     * empty and the profile cannot store tags
     * @throws MediaException.LimitExceeded if the codec configuration the muxer reads exceeds the default limits
     * @throws MediaException.CapacityExceeded if the tags exceed what the container can store
     * @throws InterruptedException if the thread is interrupted
     */
    public static AudioWriter open(MediaSink output, OutputContainer container, AudioWriterOptions options)
            throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(output, "output");
        Objects.requireNonNull(container, "container");
        Objects.requireNonNull(options, "options");
        var codec = WriterSupport.codec(options.codec(), container, container.audioCodecs(), AudioEncoders::isSupported,
                "audio");
        var encoder = openEncoder(codec, options);
        Muxer muxer = null;
        AudioWriter writer = null;
        try {
            muxer = Containers.openMuxer(container, output);
            writer = new AudioWriter(muxer, encoder, options);
        } finally {
            if (writer == null) {
                encoder.close();
                if (muxer != null) {
                    muxer.close();
                }
            }
        }
        return writer;
    }

    /**
     * Creates a writer that writes its track to a caller's muxer, for muxer options the profiles of
     * {@link OutputContainer} do not choose.
     *
     * <p>The track is declared with the identifier 1. The writer owns the muxer from the moment
     * this method returns: {@link #finish()} finishes it and {@link #close()} closes it. When this
     * method fails, the muxer stays with the caller.
     *
     * @param muxer the muxer, to which nothing was written yet
     * @param options the input format, codec and coding settings; the codec is required
     * @return the writer, which the caller finishes and closes
     * @throws IllegalArgumentException if the options name no codec, the muxer cannot carry the
     * codec, or the codec cannot code the input format or bitrate in any of the formats the options
     * allow
     * @throws IllegalStateException if a packet was already written to the muxer
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if no encoder is available for the codec, or the tags are not
     * empty and the muxer cannot store tags
     * @throws MediaException.LimitExceeded if the codec configuration the muxer reads exceeds the default limits
     * @throws MediaException.CapacityExceeded if the tags exceed what the muxer can store
     * @throws InterruptedException if the thread is interrupted
     */
    public static AudioWriter open(Muxer muxer, AudioWriterOptions options) throws IOException,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        Objects.requireNonNull(muxer, "muxer");
        Objects.requireNonNull(options, "options");
        var codec = WriterSupport.codec(options.codec(), AudioEncoders::isSupported);
        var encoder = openEncoder(codec, options);
        AudioWriter writer = null;
        try {
            writer = new AudioWriter(muxer, encoder, options);
        } finally {
            if (writer == null) {
                encoder.close();
            }
        }
        return writer;
    }

    /**
     * Opens the encoder, falling back to 48 kHz, to the ACN and SN3D form of an ambisonic layout and
     * to stereo where the options leave the coded format free.
     *
     * @param codec the codec to encode
     * @param options the settings
     * @return the encoder
     * @throws IllegalArgumentException if the codec rejects every candidate format
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     */
    private static AudioEncoder openEncoder(Codec codec, AudioWriterOptions options) throws MediaException.Unsupported {
        var rate = options.outputSampleRate().orElse(options.sampleRate());
        var codedLayout = options.outputLayout().orElse(options.layout());
        return EncoderTail.open(codec, rate, codedLayout, options.outputSampleRate().isPresent(),
                options.outputLayout().isPresent(), (candidateRate, candidateLayout) -> {
                    var builder = AudioEncoderOptions.of(candidateRate, candidateLayout).toBuilder()
                            .realtime(options.realtime()).dither(options.dither());
                    options.bitrate().ifPresent(builder::bitrate);
                    options.bitsPerSample().ifPresent(builder::bitsPerSample);
                    return builder.build();
                });
    }

    /**
     * {@return the codec of the written track}
     */
    public Codec codec() {
        return encoder.codec();
    }

    /**
     * {@return the track as declared to the muxer: its codec, coded rate and layout, time base of
     * one sample and the encoder's configuration and priming}
     *
     * <p>A codec whose configuration is complete only at the end of the stream (the FLAC
     * {@code STREAMINFO}) stores its final form at {@link #finish()}, where the container allows.
     */
    public AudioTrack track() {
        return track;
    }

    /**
     * {@return the sampling rate of the input in hertz}
     */
    public int sampleRate() {
        return sampleRate;
    }

    /**
     * {@return the channel layout of the input}
     */
    public ChannelLayout layout() {
        return layout;
    }

    /**
     * {@return the number of input samples per channel written so far}
     */
    public long framesWritten() {
        return framesWritten;
    }

    /**
     * {@return the duration of the input written so far, in microseconds, rounded down}
     */
    public long durationMicros() {
        return Rational.timeBaseOf(sampleRate).toMicros(framesWritten);
    }

    /**
     * Encodes a block of float samples.
     *
     * <p>Samples outside {@code [-1, 1]} are clipped by the encoder. The block is not retained.
     *
     * @param input the samples, of any length, in the input rate and layout
     * @throws IllegalArgumentException if the block's rate or layout differs from the input format
     * @throws IllegalStateException if the writer is finished or an earlier call failed
     * @throws IOException if writing the output fails
     * @throws MediaException.Unsupported if the muxer cannot store a change of the codec configuration
     * @throws MediaException.LimitExceeded if packet data the muxer reads exceeds the default limits
     * @throws MediaException.CapacityExceeded if the output exceeds what the container can represent
     * @throws InterruptedException if the thread is interrupted
     */
    public void write(AudioBuffer input) throws IOException, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(input, "input");
        check(input.layout(), input.sampleRate());
        settleOrFail();
        var failing = true;
        try {
            if (mixer == null && resampler == null) {
                if (input.frames() > 0) {
                    encoder.encode(input);
                    encodedFrames += input.frames();
                }
            } else {
                encodeFloats(input.planes(), input.frames());
            }
            failing = false;
        } catch (InterruptedException exception) {
            failing = false;
            throw exception;
        } finally {
            if (failing) {
                failed = true;
            }
        }
        written(input.frames());
    }

    /**
     * Encodes a block of integer samples, of {@link IntegerAudioBuffer#bitsPerSample()} bits.
     *
     * <p>An encoder that codes integers receives them as {@link AudioEncoder#encode(IntegerAudioBuffer)} describes
     * when the input needs no mixing or resampling; otherwise each sample becomes the float
     * {@code sample * 2^-(bitsPerSample - 1)}. The block is not retained.
     *
     * @param input the samples, of any length, in the input rate and layout
     * @throws IllegalArgumentException if the block's rate or layout differs from the input format
     * @throws IllegalStateException if the writer is finished or an earlier call failed
     * @throws IOException if writing the output fails
     * @throws MediaException.Unsupported if the muxer cannot store a change of the codec configuration
     * @throws MediaException.LimitExceeded if packet data the muxer reads exceeds the default limits
     * @throws MediaException.CapacityExceeded if the output exceeds what the container can represent
     * @throws InterruptedException if the thread is interrupted
     */
    public void write(IntegerAudioBuffer input) throws IOException, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(input, "input");
        check(input.layout(), input.sampleRate());
        settleOrFail();
        var failing = true;
        try {
            var frames = input.frames();
            if (mixer == null && resampler == null && encoder.supportsIntegerInput()) {
                encoder.encode(input);
                encodedFrames += frames;
            } else {
                var scale = (float) Math.scalb(1.0, 1 - input.bitsPerSample());
                var target = convertedPlanes(frames);
                for (var channel = 0; channel < target.length; channel++) {
                    var source = input.plane(channel);
                    var plane = target[channel];
                    for (var index = 0; index < frames; index++) {
                        plane[index] = source[index] * scale;
                    }
                }
                encodeFloats(target, frames);
            }
            failing = false;
        } catch (InterruptedException exception) {
            failing = false;
            throw exception;
        } finally {
            if (failing) {
                failed = true;
            }
        }
        written(input.frames());
    }

    /**
     * Encodes a block of 64-bit float samples.
     *
     * <p>An encoder that keeps more than single precision receives them unchanged when the input
     * needs no mixing or resampling; otherwise they are rounded to floats. The block is not retained.
     *
     * @param input the samples, of any length, in the input rate and layout
     * @throws IllegalArgumentException if the block's rate or layout differs from the input format
     * @throws IllegalStateException if the writer is finished or an earlier call failed
     * @throws IOException if writing the output fails
     * @throws MediaException.Unsupported if the muxer cannot store a change of the codec configuration
     * @throws MediaException.LimitExceeded if packet data the muxer reads exceeds the default limits
     * @throws MediaException.CapacityExceeded if the output exceeds what the container can represent
     * @throws InterruptedException if the thread is interrupted
     */
    public void write(DoubleAudioBuffer input) throws IOException, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        Objects.requireNonNull(input, "input");
        check(input.layout(), input.sampleRate());
        settleOrFail();
        var failing = true;
        try {
            var frames = input.frames();
            if (mixer == null && resampler == null && encoder.supportsDoubleInput()) {
                encoder.encode(input);
                encodedFrames += frames;
            } else {
                var target = convertedPlanes(frames);
                for (var channel = 0; channel < target.length; channel++) {
                    var source = input.plane(channel);
                    var plane = target[channel];
                    for (var index = 0; index < frames; index++) {
                        plane[index] = (float) source[index];
                    }
                }
                encodeFloats(target, frames);
            }
            failing = false;
        } catch (InterruptedException exception) {
            failing = false;
            throw exception;
        } finally {
            if (failing) {
                failed = true;
            }
        }
        written(input.frames());
    }

    /**
     * Rejects a block in another format, or a write once the writer is finished or failed.
     *
     * @param blockLayout the layout of the block
     * @param blockRate the rate of the block
     * @throws IllegalArgumentException if the block's format differs from the input format
     * @throws IllegalStateException if the writer is finished or failed
     */
    private void check(ChannelLayout blockLayout, int blockRate) {
        requireOpen(false);
        if (blockRate != sampleRate || !blockLayout.equals(layout)) {
            throw new IllegalArgumentException("block of " + blockRate + " Hz " + blockLayout + " does not match the "
                    + "input format, " + sampleRate + " Hz " + layout);
        }
    }

    /**
     * Rejects a call once the writer is finished or failed.
     *
     * @throws IllegalStateException if the writer is finished or failed
     */
    private void requireOpen(boolean finish) {
        if (finished) {
            throw new IllegalStateException("the writer is finished");
        }
        if (failed) {
            throw new IllegalStateException("an earlier call failed; the output is incomplete");
        }
        if (finishing != null && !finish) {
            throw new IllegalStateException("finish() was interrupted after the encoder or the muxer began a finish"
                    + " that cannot be taken back: only finish(), which goes on, or close() can follow");
        }
    }

    /**
     * Ends a call whose input the encoder took: counts the input and hands the packets it completed to the muxer.
     * What the muxer did not take before an interrupt is owed to the next call, and this one returns with the
     * interrupt status set.
     *
     * @param frames the number of input samples per channel of the call
     */
    private void written(int frames) throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded {
        framesWritten += frames;
        polling = true;
        var failing = true;
        try {
            // an interrupt leaves the packets to the next call, and the status set
            Uninterruptible.<IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                    MediaException.CapacityExceeded>attemptAll(this::settle);
            failing = false;
        } finally {
            if (failing) {
                failed = true;
            }
        }
    }

    /**
     * Hands over what earlier calls owe the muxer, failing the writer on an error other than an interrupt.
     *
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if the muxer cannot store a packet
     * @throws MediaException.LimitExceeded if a packet exceeds the limits
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted; what is owed stays owed
     */
    private void settleOrFail() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        var failing = true;
        try {
            settle();
            failing = false;
        } catch (InterruptedException exception) {
            failing = false;
            throw exception;
        } finally {
            if (failing) {
                failed = true;
            }
        }
    }

    /**
     * Hands over, in order, the packet taken from the encoder and the packets the encoder still queues, each taken
     * by the muxer whole or not at all.
     *
     * @throws IOException if writing the sink fails
     * @throws MediaException.Unsupported if the muxer cannot store a packet
     * @throws MediaException.LimitExceeded if a packet exceeds the limits
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted; what is left stays owed
     */
    private void settle() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        if (owed != null) {
            WriterSupport.writePacket(muxer, owed);
            owed = null;
        }
        if (polling) {
            for (var packet = encoder.poll(); packet != null; packet = encoder.poll()) {
                owed = tail.hold(packet);
                if (owed != null) {
                    WriterSupport.writePacket(muxer, owed);
                    owed = null;
                }
            }
            polling = false;
        }
    }

    /**
     * Mixes and resamples float input as needed and encodes it.
     *
     * @param planes the input planes, in the input layout
     * @param frames the number of samples per plane
     */
    private void encodeFloats(float[][] planes, int frames) throws IOException, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        var current = planes;
        var count = frames;
        if (mixer != null && mixFirst) {
            current = mix(current, count);
        }
        if (resampler != null) {
            var capacity = resampler.maxOutputFrames(count);
            resampled = grow(resampled, current.length, capacity);
            ResamplerStates.copy(resamplerSaved, resampler);
            count = resampler.process(current, count, resampled, 0);
            current = resampled;
        }
        if (mixer != null && !mixFirst) {
            current = mix(current, count);
        }
        try {
            encode(current, count);
        } catch (InterruptedException exception) {
            // the encoder did not take the block: the call has no effect
            if (resampler != null) {
                ResamplerStates.copy(resampler, resamplerSaved);
            }
            throw exception;
        }
    }

    /**
     * Mixes planes to the coded layout.
     *
     * @param planes the planes in the input layout
     * @param frames the number of samples per plane
     * @return the mixed planes
     */
    private float[][] mix(float[][] planes, int frames) {
        mixed = grow(mixed, encoder.layout().channels(), frames);
        mixer.process(planes, mixed, frames);
        return mixed;
    }

    /**
     * Writes a packet the tail released, if any.
     *
     * @param packet the packet, or {@code null}
     */
    private void write(Packet packet) throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        if (packet != null) {
            WriterSupport.writePacket(muxer, packet);
        }
    }

    /**
     * Passes planes in the coded format to the encoder.
     *
     * @param planes the planes, one of the writer's own arrays
     * @param frames the number of samples per plane
     */
    private void encode(float[][] planes, int frames) throws IOException, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        if (frames == 0) {
            return;
        }
        if (block == null || block.planes() != planes) {
            block = new AudioBuffer(encoder.layout(), encoder.sampleRate(), planes, frames);
        } else {
            block.setFrames(frames);
        }
        encoder.encode(block);
        encodedFrames += frames;
    }

    /**
     * Returns the planes integer and double input is converted into, grown to a block size.
     *
     * @param frames the number of samples per plane
     * @return the planes, in the input layout
     */
    private float[][] convertedPlanes(int frames) {
        converted = grow(converted, layout.channels(), frames);
        return converted;
    }

    /**
     * Returns planes that hold at least a number of samples, reusing the given ones when they do.
     *
     * @param planes the current planes, or {@code null}
     * @param channels the number of planes
     * @param frames the number of samples per plane needed
     * @return the planes
     */
    private static float[][] grow(float[][] planes, int channels, int frames) {
        if (planes != null && planes[0].length >= frames) {
            return planes;
        }
        var capacity = planes == null ? frames : Math.max(frames, planes[0].length + (planes[0].length >> 1));
        return new float[channels][Math.max(capacity, 1)];
    }

    /**
     * Encodes the samples the resampler and the encoder still hold and completes the file.
     *
     * <p>The last packet is shortened to end at the last sample written, and a codec configuration
     * that the encoder completes at the end of the stream replaces the declared one where the
     * container can store it.
     *
     * @throws IllegalStateException if the writer is already finished or an earlier call failed
     * @throws IOException if writing the output fails
     * @throws MediaException.Unsupported if a last packet changes the codec configuration and the container cannot
     * store the change
     * @throws MediaException.LimitExceeded if packet data the muxer reads exceeds the default limits
     * @throws MediaException.CapacityExceeded if the completed file exceeds what the container can represent
     * @throws InterruptedException if the thread is interrupted; the call has had no effect then, or, for an encoder
     * or a muxer whose finish cannot be taken back, goes on when it is made again
     */
    public void finish() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        requireOpen(true);
        var failing = true;
        try {
            if (finishing == null) {
                var saved = EncoderCheckpoints.checkpoint(encoder);
                if (saved != null) {
                    MuxerCheckpoints.Checkpoint held;
                    var holdFailed = true;
                    try {
                        held = MuxerCheckpoints.hold(muxer);
                        holdFailed = false;
                    } finally {
                        if (holdFailed) {
                            saved.release();
                        }
                    }
                    if (held != null) {
                        // the packets earlier calls owe are handed over inside the held finish, and taken back
                        // with it
                        finishWhole(saved, held);
                        failing = false;
                        return;
                    }
                    if (owed != null || polling) {
                        // a finish in steps keeps what it hands over, so it saves the encoder after that
                        saved.release();
                        settle();
                        saved = EncoderCheckpoints.checkpoint(encoder);
                    }
                } else {
                    settle();
                }
                finishing = new Finishing(saved, saved == null ? null : undoFlush());
            }
            finishInSteps();
            failing = false;
        } catch (InterruptedException exception) {
            failing = false;
            throw exception;
        } finally {
            if (failing) {
                failed = true;
            }
        }
    }

    /**
     * Finishes with the state of the resampler, the encoder and the tail saved and the muxer's output held, so that
     * an interrupt before the commit of the output takes the whole call back.
     *
     * @param saved the state of the encoder
     * @param held the state of the muxer, whose output gathers what the calls write
     */
    private void finishWhole(EncoderCheckpoints.Checkpoint saved, MuxerCheckpoints.Checkpoint held)
            throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, InterruptedException {
        var undo = undoFlush();
        var owed = this.owed;
        var polling = this.polling;
        var failing = true;
        try {
            settle();
            flushResampler();
            encoder.finish();
            for (var packet = encoder.poll(); packet != null; packet = encoder.poll()) {
                write(tail.hold(packet));
            }
            write(tail.finish(encodedFrames + encoder.delay()));
            configure();
            WriterSupport.finish(muxer);
            failing = false;
        } catch (InterruptedException exception) {
            failing = false;
            if (held.kept()) {
                // the sink, which cannot seek, took a part of the file: only the muxer's finish is left
                saved.release();
                finishing = new Finishing(null, null);
                finishing.resampled = true;
                finishing.finished = true;
                finishing.drained = true;
                finishing.configured = true;
            } else {
                held.restore();
                saved.restore();
                saved.release();
                undo.run();
                this.owed = owed;
                this.polling = polling;
            }
            throw exception;
        } finally {
            if (failing) {
                saved.release();
            }
        }
        held.release();
        saved.release();
        finished = true;
    }

    /**
     * Saves the state of the writer that a flush changes: the resampler, the tail and the count of encoded samples.
     *
     * @return puts that state back
     */
    private Runnable undoFlush() {
        if (resampler != null) {
            ResamplerStates.copy(resamplerSaved, resampler);
        }
        var tailState = tail.undo();
        var encoded = encodedFrames;
        return () -> {
            if (resampler != null) {
                ResamplerStates.copy(resampler, resamplerSaved);
            }
            tailState.run();
            encodedFrames = encoded;
        };
    }

    /**
     * Finishes, or goes on with a finish that cannot be taken back: the encoder's finish is resumable, and every
     * packet, the configuration and the muxer's finish are each taken whole or not at all. While the muxer took
     * nothing of the flush, an interrupt takes the call back when the encoder has a checkpoint.
     */
    private void finishInSteps() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        try {
            if (!finishing.resampled) {
                if (resampler != null) {
                    ResamplerStates.copy(resamplerSaved, resampler);
                    try {
                        flushResampler();
                    } catch (InterruptedException exception) {
                        ResamplerStates.copy(resampler, resamplerSaved);
                        throw exception;
                    }
                }
                finishing.resampled = true;
            }
            if (!finishing.finished) {
                encoder.finish();
                finishing.finished = true;
            }
            if (!finishing.drained) {
                for (var packet = encoder.poll(); packet != null; packet = encoder.poll()) {
                    var ready = tail.hold(packet);
                    if (ready != null) {
                        finishing.packets.add(ready);
                    }
                }
                var last = tail.finish(encodedFrames + encoder.delay());
                if (last != null) {
                    finishing.packets.add(last);
                }
                finishing.drained = true;
            }
            while (!finishing.packets.isEmpty()) {
                WriterSupport.writePacket(muxer, finishing.packets.getFirst());
                finishing.packets.removeFirst();
                finishing.commit();
            }
            if (!finishing.configured) {
                configure();
                finishing.configured = true;
            }
            // an interrupted finish of the muxer may keep a part of the file in a sink that cannot seek
            finishing.commit();
            WriterSupport.finish(muxer);
        } catch (InterruptedException exception) {
            if (finishing.saved != null) {
                // the muxer took nothing of the flush: the call is taken back
                finishing.saved.restore();
                finishing.saved.release();
                finishing.undo.run();
                finishing = null;
            }
            throw exception;
        }
        finishing = null;
        finished = true;
    }

    /**
     * Encodes what the resampler still holds.
     */
    private void flushResampler() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        if (resampler == null) {
            return;
        }
        resampled = grow(resampled, resampler.channels(), resampler.maxOutputFrames(0));
        var count = resampler.flush(resampled, 0);
        var current = resampled;
        if (mixer != null && !mixFirst) {
            current = mix(current, count);
        }
        encode(current, count);
    }

    /**
     * Replaces the declared codec configuration with one the encoder completes at the end of the stream.
     */
    private void configure() throws IOException, MediaException.CapacityExceeded, InterruptedException {
        var config = encoder.codecConfig().orElse(null);
        if (config != null) {
            WriterSupport.updateCodecConfig(muxer, TRACK_ID, config);
        }
    }

    @Override
    public void close() {
        try {
            encoder.close();
        } finally {
            muxer.close();
        }
    }

    /**
     * A finish that cannot be taken back, kept across its interrupted calls.
     */
    private static final class Finishing {
        /**
         * The packets of the flush that the muxer has not taken, in order.
         */
        private final ArrayDeque<Packet> packets = new ArrayDeque<>();

        /**
         * The state of the encoder before the flush, while the muxer took nothing of it, or {@code null}.
         */
        private EncoderCheckpoints.Checkpoint saved;

        /**
         * Puts the writer's own state back to that before the flush, with {@link #saved}.
         */
        private final Runnable undo;

        /**
         * Whether the resampler's last samples were encoded.
         */
        private boolean resampled;

        /**
         * Whether the encoder's finish completed.
         */
        private boolean finished;

        /**
         * Whether every packet of the encoder was taken from it.
         */
        private boolean drained;

        /**
         * Whether the muxer took the configuration of the drained encoder.
         */
        private boolean configured;

        /**
         * Starts a finish.
         *
         * @param saved the state of the encoder before the flush, or {@code null} if it has none
         * @param undo puts the writer's own state back, or {@code null} without {@code saved}
         */
        private Finishing(EncoderCheckpoints.Checkpoint saved, Runnable undo) {
            this.saved = saved;
            this.undo = undo;
        }

        /**
         * Lets go of the encoder's state once the muxer may have taken a part of the flush.
         */
        private void commit() {
            if (saved != null) {
                saved.release();
                saved = null;
            }
        }
    }
}
