package com.github.auties00.smalt.desktop.sound;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioEncoders;
import com.github.auties00.smalt.audio.AudioWriter;
import com.github.auties00.smalt.audio.AudioWriterOptions;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.DoubleAudioBuffer;
import com.github.auties00.smalt.audio.IntegerAudioBuffer;
import com.github.auties00.smalt.container.wav.WavMuxer;
import com.github.auties00.smalt.container.wav.WavMuxerOptions;
import com.github.auties00.smalt.desktop.internal.Interruptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.transcode.OutputContainer;

import java.io.IOException;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Chooses the codec and container a file type or encoding is written in, and encodes interleaved sample bytes into
 * it.
 */
final class EncodedFiles {
    /**
     * The file types {@link SmaltAudioFileWriter} writes, in the order it lists them.
     */
    static final List<AudioFileFormat.Type> WRITTEN_TYPES = List.of(SmaltAudioFormats.OGG_OPUS, SmaltAudioFormats.OGG,
            SmaltAudioFormats.FLAC, SmaltAudioFormats.MP3, SmaltAudioFormats.MPEG4, SmaltAudioFormats.AAC,
            SmaltAudioFormats.AMR, SmaltAudioFormats.CAF, SmaltAudioFormats.RF64, SmaltAudioFormats.MATROSKA,
            SmaltAudioFormats.WEBM, AudioFileFormat.Type.AIFC);

    /**
     * The largest integer sample size ALAC codes exactly from the floats {@link AudioWriter} hands it integers as.
     */
    private static final int ALAC_EXACT_BITS = 24;

    /**
     * Prevents instantiation.
     */
    private EncodedFiles() {
        throw new AssertionError();
    }

    /**
     * Returns the encoding of a written file type, with its container.
     *
     * @param type the file type
     * @param input the format of the samples to write, one {@link SampledAudio} supports, or {@code null} to ask
     * only whether the type is written
     * @return the target, or empty when the type is not written or no encoder of its codec is present
     */
    static Optional<Target> forFileType(AudioFileFormat.Type type, AudioFormat input) {
        Objects.requireNonNull(type, "type");
        if (type.equals(SmaltAudioFormats.OGG_OPUS)) {
            return target(OutputContainer.OGG, Codec.OPUS);
        }
        if (type.equals(SmaltAudioFormats.OGG)) {
            return target(OutputContainer.OGG, Codec.VORBIS);
        }
        if (type.equals(SmaltAudioFormats.FLAC)) {
            return target(OutputContainer.FLAC, Codec.FLAC);
        }
        if (type.equals(SmaltAudioFormats.MP3)) {
            return target(OutputContainer.MP3, Codec.MP3);
        }
        if (type.equals(SmaltAudioFormats.MPEG4)) {
            return target(OutputContainer.M4A, Codec.AAC);
        }
        if (type.equals(SmaltAudioFormats.AAC)) {
            return target(OutputContainer.ADTS, Codec.AAC);
        }
        if (type.equals(SmaltAudioFormats.AMR)) {
            var wide = input == null || input.getSampleRate() == -1 || input.getSampleRate() >= 16_000;
            var preferred = target(OutputContainer.AMR, wide ? Codec.AMR_WB : Codec.AMR_NB);
            return preferred.isPresent() ? preferred : target(OutputContainer.AMR, wide ? Codec.AMR_NB : Codec.AMR_WB);
        }
        if (type.equals(SmaltAudioFormats.CAF)) {
            var exact = input == null
                    || PcmEncoder.isInteger(input) && input.getSampleSizeInBits() <= ALAC_EXACT_BITS;
            var alac = exact ? target(OutputContainer.CAF, Codec.ALAC) : Optional.<Target>empty();
            return alac.isPresent() ? alac
                    : target(OutputContainer.CAF, pcmCodecOf(input, input == null || input.isBigEndian()));
        }
        if (type.equals(SmaltAudioFormats.RF64)) {
            return Optional.of(new Target(OutputContainer.WAV, pcmCodecOf(input, false), true));
        }
        if (type.equals(SmaltAudioFormats.MATROSKA)) {
            for (var codec : List.of(Codec.OPUS, Codec.AAC, Codec.FLAC)) {
                var coded = target(OutputContainer.MATROSKA, codec);
                if (coded.isPresent()) {
                    return coded;
                }
            }
            return target(OutputContainer.MATROSKA, pcmCodecOf(input, input != null && input.isBigEndian()));
        }
        if (type.equals(SmaltAudioFormats.WEBM)) {
            var opus = target(OutputContainer.WEBM, Codec.OPUS);
            return opus.isPresent() ? opus : target(OutputContainer.WEBM, Codec.VORBIS);
        }
        if (type.equals(AudioFileFormat.Type.AIFC)) {
            return target(OutputContainer.AIFF, aifcCodecOf(input));
        }
        return Optional.empty();
    }

    /**
     * Returns the PCM codec that stores the samples of a format exactly.
     *
     * @param input a format {@link SampledAudio} supports, or {@code null} for 16-bit integers
     * @param bigEndian whether multi-byte samples are stored big-endian
     * @return signed or unsigned 8-bit integers for 8-bit integer input, as the input is signed or not; signed 16, 24
     * or 32-bit integers for wider integer input, the smallest that holds the sample size; 32-bit floats for 16 and
     * 32-bit float input, 64-bit floats for 64-bit float input, and signed 16-bit integers for G.711 input, which
     * hold its linear values exactly
     */
    private static Codec pcmCodecOf(AudioFormat input, boolean bigEndian) {
        if (input == null) {
            return bigEndian ? Codec.PCM_S16BE : Codec.PCM_S16LE;
        }
        var encoding = input.getEncoding();
        var bits = input.getSampleSizeInBits();
        if (AudioFormat.Encoding.ULAW.equals(encoding) || AudioFormat.Encoding.ALAW.equals(encoding)) {
            return bigEndian ? Codec.PCM_S16BE : Codec.PCM_S16LE;
        }
        if (AudioFormat.Encoding.PCM_FLOAT.equals(encoding)) {
            if (bits == 64) {
                return bigEndian ? Codec.PCM_F64BE : Codec.PCM_F64LE;
            }
            return bigEndian ? Codec.PCM_F32BE : Codec.PCM_F32LE;
        }
        if (bits <= 8) {
            return AudioFormat.Encoding.PCM_UNSIGNED.equals(encoding) ? Codec.PCM_U8 : Codec.PCM_S8;
        }
        if (bits <= 16) {
            return bigEndian ? Codec.PCM_S16BE : Codec.PCM_S16LE;
        }
        if (bits <= 24) {
            return bigEndian ? Codec.PCM_S24BE : Codec.PCM_S24LE;
        }
        return bigEndian ? Codec.PCM_S32BE : Codec.PCM_S32LE;
    }

    /**
     * Returns the PCM codec an AIFF-C file stores the samples of a format in: one that names an AIFF-C compression
     * type rather than the {@code NONE} samples of a plain AIFF file, so that the file is AIFF-C, and that keeps every
     * sample value.
     *
     * @param input a format {@link SampledAudio} supports, or {@code null} for 16-bit integers
     * @return unsigned 8-bit integers ({@code raw }) for 8-bit integer input, little-endian 16-bit integers
     * ({@code sowt}) for integer input of 9 to 16 bits, big-endian 32-bit floats ({@code fl32}) for integer input of
     * 17 to 24 bits and float input of up to 32 bits, big-endian 64-bit floats ({@code fl64}) for wider integer and
     * float input, and little-endian 16-bit integers ({@code sowt}) for G.711 input, which hold its linear values
     * exactly
     * @implNote This implementation stores integers wider than 16 bits as floats, which hold them exactly, because
     * {@code sowt} is defined for 16-bit samples only and readers such as FFmpeg's read a wider {@code sowt} file as
     * 16-bit samples.
     */
    private static Codec aifcCodecOf(AudioFormat input) {
        if (input == null) {
            return Codec.PCM_S16LE;
        }
        var bits = input.getSampleSizeInBits();
        var encoding = input.getEncoding();
        if (AudioFormat.Encoding.ULAW.equals(encoding) || AudioFormat.Encoding.ALAW.equals(encoding)) {
            return Codec.PCM_S16LE;
        }
        if (PcmEncoder.isInteger(input)) {
            return bits <= 8 ? Codec.PCM_U8 : bits <= 16 ? Codec.PCM_S16LE : bits <= 24 ? Codec.PCM_F32BE
                    : Codec.PCM_F64BE;
        }
        return pcmCodecOf(input, true);
    }

    /**
     * Returns whether a file of a target is a file of a written type.
     *
     * @param type the file type
     * @param target the codec and container of the file
     * @param input the format of the samples the file was encoded from
     * @return {@code true} when {@link #forFileType} gives the target for the input, or the type is
     * {@link SmaltAudioFormats#AMR} and the target an AMR-NB or AMR-WB file
     */
    static boolean isFileOf(AudioFileFormat.Type type, Target target, AudioFormat input) {
        if (type.equals(SmaltAudioFormats.AMR)) {
            return target.container() == OutputContainer.AMR;
        }
        return forFileType(type, input).filter(target::equals).isPresent();
    }

    /**
     * Returns the container a stream of an encoding is written in.
     *
     * @param codec the compressed codec
     * @return the elementary or Ogg container of the codec, or empty when PCM cannot be encoded to it
     */
    static Optional<OutputContainer> streamContainerOf(Codec codec) {
        return Optional.ofNullable(switch (codec) {
            case OPUS, VORBIS -> OutputContainer.OGG;
            case FLAC -> OutputContainer.FLAC;
            case MP3 -> OutputContainer.MP3;
            case AAC -> OutputContainer.ADTS;
            case AMR_NB, AMR_WB -> OutputContainer.AMR;
            default -> null;
        });
    }

    /**
     * Returns the target of a codec in a container, when an encoder of the codec is present.
     *
     * @param container the file container
     * @param codec the codec of the audio track
     * @return the target, or empty without an encoder
     */
    static Optional<Target> target(OutputContainer container, Codec codec) {
        return AudioEncoders.isSupported(codec) ? Optional.of(new Target(container, codec, false)) : Optional.empty();
    }

    /**
     * Returns the sample rate and channel layout a codec codes an input format in, when the codec has a
     * fixed format.
     *
     * @param codec the codec of the audio track
     * @param builder the options to complete
     */
    private static void fixedFormat(Codec codec, AudioWriterOptions.Builder builder) {
        switch (codec) {
            case AMR_NB -> builder.outputSampleRate(8_000).outputLayout(ChannelLayout.MONO);
            case AMR_WB -> builder.outputSampleRate(16_000).outputLayout(ChannelLayout.MONO);
            default -> {
            }
        }
    }

    /**
     * Describes the codec and container of an encoded file.
     *
     * @param container the file container
     * @param codec the codec of its audio track
     * @param rf64 whether the file is a {@link OutputContainer#WAV} file written with an RF64 header whatever its
     * size
     */
    record Target(OutputContainer container, Codec codec, boolean rf64) {
        /**
         * Returns whether the file is completed by rewriting bytes written earlier.
         *
         * @return {@code true} for an RF64 file, whose {@code ds64} sizes follow the samples, and for a CAF file of
         * compressed audio, whose packet table follows them
         */
        boolean needsSeekableSink() {
            return rf64 || container == OutputContainer.CAF && !codec.isPcm();
        }

        /**
         * Opens an encoder of samples of a format into a sink.
         *
         * @param input the format of the sample bytes, one {@link SampledAudio} supports at a positive whole
         * rate
         * @param sink the output, not closed by the encoder
         * @return the encoder, which the caller finishes and closes
         */
        PcmEncoder open(AudioFormat input, MediaSink sink) throws IOException, MediaException.Unsupported,
                MediaException.LimitExceeded, MediaException.CapacityExceeded {
            return open(input, AudioSystem.NOT_SPECIFIED, AudioSystem.NOT_SPECIFIED, sink);
        }

        /**
         * Opens an encoder of samples of a format into a sink, coding a given sample rate and channel count.
         *
         * @param input the format of the sample bytes, one {@link SampledAudio} supports at a positive whole
         * rate
         * @param outputRate the coded sample rate, or {@link AudioSystem#NOT_SPECIFIED} for the one the codec
         * picks
         * @param outputChannels the coded channel count, or {@link AudioSystem#NOT_SPECIFIED} for the one the
         * codec picks
         * @param sink the output, not closed by the encoder
         * @return the encoder, which the caller finishes and closes
         * @throws IllegalArgumentException if the codec cannot code the input, or the coded format asked for
         * @throws IOException if writing the sink fails
         * @throws MediaException.Unsupported if the input uses a feature that is not supported
         * @throws MediaException.LimitExceeded if a declared size exceeds the limits
         * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
         */
        PcmEncoder open(AudioFormat input, int outputRate, int outputChannels, MediaSink sink) throws IOException,
                MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded {
            try {
                var rate = Math.round(input.getSampleRate());
                var layout = SampledAudio.layoutOf(input);
                var builder = AudioWriterOptions.of(rate, layout).toBuilder().codec(codec);
                var integer = PcmEncoder.isInteger(input);
                if (codec == Codec.FLAC || codec == Codec.ALAC) {
                    builder.bitsPerSample(integer ? input.getSampleSizeInBits()
                            : AudioFormat.Encoding.PCM_FLOAT.equals(input.getEncoding()) ? 24 : 16);
                }
                fixedFormat(codec, builder);
                if (outputRate != AudioSystem.NOT_SPECIFIED) {
                    builder.outputSampleRate(outputRate);
                }
                if (outputChannels != AudioSystem.NOT_SPECIFIED) {
                    builder.outputLayout(ChannelLayout.defaultFor(outputChannels));
                }
                var options = builder.build();
                if (!rf64) {
                    return new PcmEncoder(AudioWriter.open(sink, container, options), input);
                }
                var muxer = new WavMuxer(sink, WavMuxerOptions.rf64());
                try {
                    return new PcmEncoder(AudioWriter.open(muxer, options), input);
                } catch (Throwable exception) {
                    muxer.close();
                    throw exception;
                }
            } catch (InterruptedException exception) {
                throw Interruptions.restore(exception);
            }
        }
    }

    /**
     * Encodes interleaved sample bytes through an {@link AudioWriter}, integer samples as integers and 64-bit float
     * samples as doubles so that a lossless codec or PCM keeps them exactly.
     *
     * <p>Instances are not thread-safe.
     */
    static final class PcmEncoder implements AutoCloseable {
        /**
         * The frames converted per block.
         */
        static final int BLOCK_FRAMES = 4096;

        /**
         * The writer.
         */
        private final AudioWriter writer;

        /**
         * The format of the bytes.
         */
        private final AudioFormat format;

        /**
         * The integer block, or {@code null} for other input.
         */
        private final IntegerAudioBuffer integers;

        /**
         * The double block, or {@code null} for other input than 64-bit floats.
         */
        private final DoubleAudioBuffer doubles;

        /**
         * The float block, or {@code null} for integer and 64-bit float input.
         */
        private final AudioBuffer floats;

        /**
         * Constructs the encoder.
         *
         * @param writer the open writer, owned by the encoder
         * @param format the format of the bytes
         */
        private PcmEncoder(AudioWriter writer, AudioFormat format) {
            this.writer = writer;
            this.format = format;
            var rate = Math.round(format.getSampleRate());
            var layout = SampledAudio.layoutOf(format);
            var integer = isInteger(format);
            var wide = AudioFormat.Encoding.PCM_FLOAT.equals(format.getEncoding())
                    && format.getSampleSizeInBits() == Double.SIZE;
            this.integers = integer
                    ? new IntegerAudioBuffer(layout, rate, format.getSampleSizeInBits(), BLOCK_FRAMES)
                    : null;
            this.doubles = wide ? new DoubleAudioBuffer(layout, rate, BLOCK_FRAMES) : null;
            this.floats = integer || wide ? null : new AudioBuffer(layout, rate, BLOCK_FRAMES);
        }

        /**
         * Returns whether a format holds integer samples.
         *
         * @param format a format {@link SampledAudio} supports
         * @return {@code true} for signed and unsigned PCM
         */
        static boolean isInteger(AudioFormat format) {
            var encoding = format.getEncoding();
            return AudioFormat.Encoding.PCM_SIGNED.equals(encoding) || AudioFormat.Encoding.PCM_UNSIGNED.equals(encoding);
        }

        /**
         * {@return the writer}
         */
        AudioWriter writer() {
            return writer;
        }

        /**
         * Encodes whole frames of sample bytes.
         *
         * @param data the bytes
         * @param offset the index of the first byte
         * @param frames the number of frames, at most {@link #BLOCK_FRAMES}
         */
        void write(byte[] data, int offset, int frames) throws IOException, MediaException.Unsupported,
                MediaException.LimitExceeded, MediaException.CapacityExceeded {
            try {
                if (frames == 0) {
                    return;
                }
                if (integers != null) {
                    SampledAudio.readIntegers(data, offset, frames, format, integers.planes(), 0);
                    integers.setFrames(frames);
                    writer.write(integers);
                } else if (doubles != null) {
                    SampledAudio.readDoubles(data, offset, frames, format, doubles.planes(), 0);
                    doubles.setFrames(frames);
                    writer.write(doubles);
                } else {
                    SampledAudio.read(data, offset, frames, format, floats.planes(), 0);
                    floats.setFrames(frames);
                    writer.write(floats);
                }
            } catch (InterruptedException exception) {
                throw Interruptions.restore(exception);
            }
        }

        /**
         * Encodes the rest and completes the file.
         */
        void finish() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                MediaException.CapacityExceeded {
            try {
                writer.finish();
            } catch (InterruptedException exception) {
                throw Interruptions.restore(exception);
            }
        }

        @Override
        public void close() {
            writer.close();
        }
    }
}
