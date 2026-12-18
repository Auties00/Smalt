package com.github.auties00.smalt.desktop.sound;

import com.github.auties00.smalt.desktop.internal.Interruptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.FileReplacement;
import com.github.auties00.smalt.io.MediaSink;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.spi.AudioFileWriter;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Objects;

/**
 * Writes compressed audio files, and the PCM files the JDK's writers do not, for Java Sound with the encoders of
 * the codec artifacts present at run time.
 *
 * <p>The types, each offered when an encoder of its codec is present ({@code smalt-audio} for Opus,
 * Vorbis, FLAC, MP3 and ALAC, {@code smalt-mpeg} for AAC and AMR, {@code smalt-core} for PCM), are:
 * <table class="striped">
 * <caption>File types written</caption>
 * <thead><tr><th scope="col">Type</th><th scope="col">File</th></tr></thead>
 * <tbody>
 * <tr><td>{@link SmaltAudioFormats#OGG_OPUS}</td><td>Opus in Ogg ({@code .opus})</td></tr>
 * <tr><td>{@link SmaltAudioFormats#OGG}</td><td>Vorbis in Ogg ({@code .ogg})</td></tr>
 * <tr><td>{@link SmaltAudioFormats#FLAC}</td><td>native FLAC, at the input's sample size for integer
 * input, 16 bits for G.711 input and 24 bits for float input</td></tr>
 * <tr><td>{@link SmaltAudioFormats#MP3}</td><td>MPEG-1 or MPEG-2 Layer III</td></tr>
 * <tr><td>{@link SmaltAudioFormats#MPEG4}</td><td>AAC in an M4A file</td></tr>
 * <tr><td>{@link SmaltAudioFormats#AAC}</td><td>AAC in ADTS framing</td></tr>
 * <tr><td>{@link SmaltAudioFormats#AMR}</td><td>an AMR-WB file for input at 16 kHz or more, AMR-NB
 * otherwise (the other when only one encoder is present), mono, resampled to 16 or 8 kHz</td></tr>
 * <tr><td>{@link SmaltAudioFormats#CAF}</td><td>ALAC for integer input of up to 24 bits, at 16 bits for 8-bit
 * input and at the input's sample size otherwise (20 or 24 bits for sizes between); other input, and any input
 * when no ALAC encoder is present, as PCM in the input's format</td></tr>
 * <tr><td>{@link SmaltAudioFormats#RF64}</td><td>a WAVE file of PCM in the input's format with an RF64 header and
 * {@code ds64} chunk whatever its size (EBU Tech 3306)</td></tr>
 * <tr><td>{@link SmaltAudioFormats#MATROSKA}</td><td>a Matroska audio file of Opus, or of AAC or FLAC when no
 * Opus encoder is present, or of PCM in the input's format when none of them is</td></tr>
 * <tr><td>{@link SmaltAudioFormats#WEBM}</td><td>a WebM audio file of Opus, or of Vorbis when no Opus encoder is
 * present</td></tr>
 * <tr><td>{@link AudioFileFormat.Type#AIFC}</td><td>an AIFF-C file of PCM: unsigned 8-bit integers
 * ({@code raw }) for 8-bit integer input, little-endian 16-bit integers ({@code sowt}) for integer input of up to 16
 * bits, big-endian 32-bit floats ({@code fl32}) for integer input of up to 24 bits and float input of up to 32 bits,
 * big-endian 64-bit floats ({@code fl64}) for wider input, and {@code sowt} for G.711 input; the floats hold the
 * integer samples exactly</td></tr>
 * </tbody>
 * </table>
 * PCM in the input's format stores integer samples at the smallest of 8, 16, 24 and 32 bits that holds their size
 * (an 8-bit sample signed or unsigned as the input is, wider unsigned samples as signed ones), 16 and 32-bit floats
 * as 32-bit floats and 64-bit floats as they are, and G.711 codes as the 16-bit integers of their linear values,
 * so the file holds exactly the input samples; a CAF or Matroska file keeps the
 * input's byte order, and the WAVE files store little-endian samples.
 *
 * <p>The input is any stream {@link SampledAudio} reads at a positive whole sample rate, or any stream
 * Java Sound converts to {@link AudioFormat.Encoding#PCM_SIGNED} (such as a compressed stream of
 * {@link SmaltAudioFileReader}). A rate or channel layout the codec cannot code is converted to one it
 * can (48 kHz, stereo), as {@link com.github.auties00.smalt.audio.AudioWriter} does. Integer samples reach
 * FLAC unchanged, so a FLAC file, and a CAF file of ALAC, decodes to exactly the input samples. A file whose
 * container marks the encoder's priming and padding (Ogg, M4A, Matroska, WebM, CAF, and an MP3 file written to a
 * {@link File}) decodes to as many samples as were written. A stream that {@link SmaltFormatConversionProvider}
 * encoded to the codec of the type, in the container the type names, is copied byte for byte instead of being
 * encoded again. WAVE and AIFF are left to the JDK's writers.
 *
 * <p>This class is thread-safe.
 */
public final class SmaltAudioFileWriter extends AudioFileWriter {
    /**
     * Constructs the writer.
     */
    public SmaltAudioFileWriter() {
    }

    @Override
    public AudioFileFormat.Type[] getAudioFileTypes() {
        var types = new ArrayList<AudioFileFormat.Type>();
        for (var type : EncodedFiles.WRITTEN_TYPES) {
            if (EncodedFiles.forFileType(type, null).isPresent()) {
                types.add(type);
            }
        }
        return types.toArray(AudioFileFormat.Type[]::new);
    }

    @Override
    public AudioFileFormat.Type[] getAudioFileTypes(AudioInputStream stream) {
        Objects.requireNonNull(stream, "stream");
        return isWritable(stream.getFormat()) ? getAudioFileTypes() : new AudioFileFormat.Type[0];
    }

    /**
     * {@inheritDoc}
     *
     * <p>The stream is not closed. A file completed by rewriting its header (RF64, and ALAC in CAF) is written to a
     * temporary file first and then copied to {@code out}. A write that fails or is interrupted (an
     * {@link java.io.InterruptedIOException}, with the interrupt status set) leaves in {@code out} what it already
     * took, since a stream cannot give bytes back: the caller discards that output.
     * @throws IOException if writing the sink fails
     */
    @Override
    public int write(AudioInputStream stream, AudioFileFormat.Type fileType, OutputStream out) throws IOException {
        Objects.requireNonNull(out, "out");
        check(stream, fileType);
        try {
            if (isCopied(stream, fileType)) {
                try (var sink = MediaSink.of(out)) {
                    var written = copy((EncodingAudioInputStream) stream, sink);
                    finish(sink);
                    return written;
                }
            }
            var input = pcmOf(stream);
            var target = EncodedFiles.forFileType(fileType, input.getFormat()).orElseThrow();
            if (!target.needsSeekableSink()) {
                try (var sink = MediaSink.of(out)) {
                    var written = encode(input, target, sink);
                    finish(sink);
                    return written;
                }
            }
            return spool(input, target, out);
        } catch (InterruptedException exception) {
            throw Interruptions.restore(exception);
        } catch (MediaException exception) {
            throw new IOException("cannot encode the audio: " + exception.getMessage(), exception);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>The stream is not closed. The file is written beside {@code out} and replaces it only once complete: a write
     * that fails or is interrupted (an {@link java.io.InterruptedIOException}, with the interrupt status set) leaves
     * {@code out} as it was.
     * @throws IOException if writing the sink fails
     */
    @Override
    public int write(AudioInputStream stream, AudioFileFormat.Type fileType, File out) throws IOException {
        Objects.requireNonNull(out, "out");
        check(stream, fileType);
        try {
            return FileReplacement.write(out.toPath(), sink -> {
                if (isCopied(stream, fileType)) {
                    return copy((EncodingAudioInputStream) stream, sink);
                }
                var input = pcmOf(stream);
                return encode(input, EncodedFiles.forFileType(fileType, input.getFormat()).orElseThrow(), sink);
            });
        } catch (InterruptedException exception) {
            throw Interruptions.restore(exception);
        } catch (MediaException exception) {
            throw new IOException("cannot encode the audio: " + exception.getMessage(), exception);
        }
    }

    /**
     * Checks a write request.
     *
     * @param stream the input
     * @param fileType the requested type
     * @throws IllegalArgumentException if the type or the stream's format is not supported
     */
    private void check(AudioInputStream stream, AudioFileFormat.Type fileType) {
        Objects.requireNonNull(stream, "stream");
        Objects.requireNonNull(fileType, "fileType");
        if (!isFileTypeSupported(fileType, stream)) {
            throw new IllegalArgumentException("cannot write " + stream.getFormat() + " as " + fileType);
        }
    }

    /**
     * Returns whether a stream format can be written.
     *
     * @param format the stream format
     * @return {@code true} for a format {@link SampledAudio} reads at a whole sample rate, or a format
     * Java Sound converts to {@link AudioFormat.Encoding#PCM_SIGNED}
     */
    private static boolean isWritable(AudioFormat format) {
        if (SampledAudio.isSupported(format)) {
            return isWholeRate(format);
        }
        return AudioSystem.isConversionSupported(AudioFormat.Encoding.PCM_SIGNED, format);
    }

    /**
     * Returns whether a format's sample rate is a positive whole number.
     *
     * @param format the format whose rate is checked
     * @return {@code true} for a positive whole rate
     */
    static boolean isWholeRate(AudioFormat format) {
        var rate = format.getSampleRate();
        return rate > 0 && rate == Math.rint(rate);
    }

    /**
     * Returns whether a stream already holds a file of a type, which is then copied byte for byte.
     *
     * @param stream the input
     * @param fileType the type
     * @return {@code true} for a stream {@link SmaltFormatConversionProvider} encoded to the codec and container of
     * the type
     */
    private static boolean isCopied(AudioInputStream stream, AudioFileFormat.Type fileType) {
        return stream instanceof EncodingAudioInputStream encoded
                && EncodedFiles.isFileOf(fileType, encoded.target(), encoded.input());
    }

    /**
     * Copies the bytes of an encoded stream.
     *
     * @param encoded the stream
     * @param sink the output
     * @return the number of bytes written, capped at {@link Integer#MAX_VALUE}
     * @throws IOException if reading the input fails
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    private static int copy(EncodingAudioInputStream encoded, MediaSink sink) throws IOException, InterruptedException {
        var buffer = new byte[64 * 1024];
        for (var read = encoded.read(buffer); read >= 0; read = encoded.read(buffer)) {
            sink.write(ByteBuffer.wrap(buffer, 0, read));
        }
        return (int) Math.min(Integer.MAX_VALUE, sink.position());
    }

    /**
     * Returns a stream of the samples of the input in a format {@link SampledAudio} reads at a whole sample rate.
     *
     * @param stream the input
     * @return the input itself, or its conversion to {@link AudioFormat.Encoding#PCM_SIGNED}
     */
    private static AudioInputStream pcmOf(AudioInputStream stream) {
        return SampledAudio.isSupported(stream.getFormat()) && isWholeRate(stream.getFormat())
                ? stream
                : AudioSystem.getAudioInputStream(AudioFormat.Encoding.PCM_SIGNED, stream);
    }

    /**
     * Encodes samples as a file.
     *
     * @param input the samples, in a format {@link SampledAudio} reads at a whole sample rate
     * @param target the codec and container of the file
     * @param sink the output
     * @return the number of bytes written, capped at {@link Integer#MAX_VALUE}
     * @throws IOException if reading the input fails
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     */
    private static int encode(AudioInputStream input, EncodedFiles.Target target, MediaSink sink)
            throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded {
        var format = input.getFormat();
        try (var encoder = target.open(format, sink)) {
            var frameSize = SampledAudio.frameSize(format);
            var bytes = new byte[EncodedFiles.PcmEncoder.BLOCK_FRAMES * frameSize];
            while (true) {
                var read = input.readNBytes(bytes, 0, bytes.length);
                encoder.write(bytes, 0, read / frameSize);
                if (read < bytes.length) {
                    break;
                }
            }
            encoder.finish();
            return (int) Math.min(Integer.MAX_VALUE, sink.position());
        }
    }

    /**
     * Encodes samples as a file in a temporary file, which a file that rewrites earlier bytes needs, and copies it
     * to a stream.
     *
     * @param input the samples, in a format {@link SampledAudio} reads at a whole sample rate
     * @param target the codec and container of the file
     * @param out the output
     * @return the number of bytes written, capped at {@link Integer#MAX_VALUE}
     * @throws IOException if reading the input, the temporary file or writing the output fails
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    private static int spool(AudioInputStream input, EncodedFiles.Target target, OutputStream out)
            throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded, InterruptedException {
        var file = Files.createTempFile("smalt-sound-", ".tmp");
        try (var channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE,
                StandardOpenOption.DELETE_ON_CLOSE)) {
            try (var sink = MediaSink.of(channel)) {
                encode(input, target, sink);
                finish(sink);
            }
            var size = channel.size();
            var output = Channels.newChannel(out);
            for (var position = 0L; position < size; ) {
                position += channel.transferTo(position, size - position, output);
            }
            out.flush();
            return (int) Math.min(Integer.MAX_VALUE, size);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    /**
     * Commits a sink once the file is written.
     *
     * @param sink the file sink the audio was written to
     * @throws IOException if writing the sink fails
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    private static void finish(MediaSink sink) throws IOException, InterruptedException {
        sink.finish();
    }
}
