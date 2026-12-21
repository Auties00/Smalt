package com.github.auties00.smalt.desktop.sound;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.audio.AudioReaderOptions;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.desktop.internal.Interruptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.tags.Id3v2Tag;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.Codec;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.UnsupportedAudioFileException;
import javax.sound.sampled.spi.AudioFileReader;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Reads compressed audio files for Java Sound through Smalt's containers and the codec artifacts
 * present at run time.
 *
 * <p>The container is recognized from the content, never from a file name: every container
 * {@link SmaltAudioFormats#fileTypeOf} names a type for (Ogg, FLAC, MPEG audio, ADTS, MPEG-4, Matroska/WebM,
 * AMR, CAF and MPEG transport streams), whenever the codec of its first audio track is decodable
 * ({@code smalt-audio} for Opus, Vorbis, FLAC, MP3 and ALAC, {@code smalt-mpeg} for AAC, AMR, AC-3 and
 * E-AC-3), so a video file is read for its audio. Of the WAVE and AIFF files, only the variants the JDK's
 * readers decline are read, and the others are left to them: RF64 files, WAVE files of compressed codings
 * (such as MP3), and AIFF-C files of a compression type other than {@code NONE} and {@code ulaw} (such as
 * {@code sowt}, {@code twos}, {@code fl32} and {@code fl64}). The {@link AudioFileFormat} reports the decoded
 * sample rate and channel count and the {@code "duration"} property in microseconds when the container declares it.
 *
 * <p>{@link #getAudioInputStream(File)} returns a stream in the codec's encoding
 * ({@link SmaltAudioFormats#encodingOf(Codec)}); convert it to PCM with
 * {@link AudioSystem#getAudioInputStream(AudioFormat.Encoding, AudioInputStream)}, which reaches
 * {@link SmaltFormatConversionProvider}:
 * {@snippet :
 * try (var encoded = AudioSystem.getAudioInputStream(new File("song.mp3"));
 *      var pcm = AudioSystem.getAudioInputStream(AudioFormat.Encoding.PCM_SIGNED, encoded)) {
 *     // pcm is 16-bit little-endian PCM at the file's rate and channel count
 * }
 * }
 * A track whose codec is PCM is returned as PCM directly: integer samples at their stored size, every bit kept
 * (8-bit unsigned samples as {@link AudioFormat.Encoding#PCM_UNSIGNED}, 64-bit ones rounded to 32 bits with
 * 24 significant bits), and float samples at 32 bits; its length is the track's declared sample count.
 *
 * <p>This class is thread-safe.
 *
 * <p>A {@link File} (and a {@code file:} {@link URL}) is read in place, an {@code http:} or {@code https:}
 * {@link URL} with range requests where the server honors them, and any other {@link InputStream} or
 * {@link URL} front to back as it is decoded, so a stream that never ends, such as an internet radio, plays. Such a
 * stream cannot seek back, and its {@link AudioFileFormat} has the {@code "duration"} property only when the
 * container declares it. Reading the encoded bytes of a stream from {@link #getAudioInputStream(InputStream)} after
 * a decoding of it has passed them fails with an {@link IOException}. An {@link InputStream} without
 * {@link InputStream#markSupported()} is declined as unsupported, so the other providers still see it unread; the
 * returned stream reads the given one, which is not reset afterwards.
 */
public final class SmaltAudioFileReader extends AudioFileReader {
    /**
     * The PCM codecs of floating-point samples.
     */
    private static final Set<Codec> FLOAT_PCM = EnumSet.of(Codec.PCM_F32LE, Codec.PCM_F32BE, Codec.PCM_F64LE,
            Codec.PCM_F64BE);

    /**
     * How many leading bytes container detection inspects after any ID3v2 tag.
     */
    private static final int HEADER_LENGTH = 4096;

    /**
     * The largest ID3v2 tag skipped while recognizing a stream, in bytes after its header, as
     * {@link Containers} skips.
     */
    private static final int MAX_ID3_LENGTH = 64 * 1024 * 1024;

    /**
     * Constructs the reader.
     */
    public SmaltAudioFileReader() {
    }

    @Override
    public AudioFileFormat getAudioFileFormat(InputStream stream) throws IOException, UnsupportedAudioFileException {
        Objects.requireNonNull(stream, "stream");
        recognize(stream);
        stream.mark(Integer.MAX_VALUE);
        try (var source = MediaSource.of(stream, -1)) {
            return describe(source, false);
        } finally {
            stream.reset();
        }
    }

    @Override
    public AudioFileFormat getAudioFileFormat(URL url) throws IOException, UnsupportedAudioFileException {
        Objects.requireNonNull(url, "url");
        var file = fileOf(url);
        if (file != null) {
            return getAudioFileFormat(file);
        }
        try (var source = open(url)) {
            return describe(source, false);
        }
    }

    @Override
    public AudioFileFormat getAudioFileFormat(File file) throws IOException, UnsupportedAudioFileException {
        Objects.requireNonNull(file, "file");
        try (var source = open(file.toPath())) {
            return describe(source, true);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>A stream this reader declines after reading it is reset to the position it was given at.
     * @throws IOException if reading the source fails
     */
    @Override
    public AudioInputStream getAudioInputStream(InputStream stream) throws IOException, UnsupportedAudioFileException {
        Objects.requireNonNull(stream, "stream");
        recognize(stream);
        stream.mark(Integer.MAX_VALUE);
        AudioInputStream audio;
        try {
            audio = stream(MediaSource.of(stream, -1));
        } catch (UnsupportedAudioFileException exception) {
            stream.reset();
            throw exception;
        }
        // the stream is never reset again: a new mark that keeps no bytes lets it drop what it buffered
        stream.mark(0);
        return audio;
    }

    @Override
    public AudioInputStream getAudioInputStream(URL url) throws IOException, UnsupportedAudioFileException {
        Objects.requireNonNull(url, "url");
        var file = fileOf(url);
        if (file != null) {
            return getAudioInputStream(file);
        }
        return stream(open(url));
    }

    @Override
    public AudioInputStream getAudioInputStream(File file) throws IOException, UnsupportedAudioFileException {
        Objects.requireNonNull(file, "file");
        return stream(open(file.toPath()));
    }

    /**
     * Opens a file as a source.
     *
     * @param path the file
     * @return the source, which the caller closes
     * @throws IOException if the file cannot be opened
     */
    private static MediaSource open(Path path) throws IOException {
        return MediaSource.of(path);
    }

    /**
     * Opens a URL other than a {@code file:} one as a source: an HTTP or HTTPS resource with range requests where
     * the server honors them, any other read front to back.
     *
     * @param url the URL
     * @return the source, which the caller closes
     * @throws IOException if the first request fails
     */
    private static MediaSource open(URL url) throws IOException {
        var protocol = url.getProtocol();
        if (("http".equalsIgnoreCase(protocol) || "https".equalsIgnoreCase(protocol)) && !url.getHost().isEmpty()) {
            try {
                return MediaSource.of(url.toURI());
            } catch (URISyntaxException exception) {
                // not a URI the HTTP source takes: read it as the URL's own handler streams it
            } catch (InterruptedException exception) {
                throw Interruptions.restore(exception);
            }
        }
        return MediaSource.of(url::openStream, -1);
    }

    /**
     * Describes a file.
     *
     * @param source the file; not closed
     * @param scan whether to read the whole file for a duration the container does not declare, which a source read
     * front to back must not do: it may never end
     * @return the file format
     * @throws IOException if reading fails
     * @throws UnsupportedAudioFileException if the file is not one this reader handles
     */
    private static AudioFileFormat describe(MediaSource source, boolean scan) throws IOException,
            UnsupportedAudioFileException {
        try (var reader = openReader(source)) {
            return fileFormat(source, reader, scan);
        }
    }

    /**
     * Opens a file as a stream, closing the source when it is not one this reader handles.
     *
     * @param source the file; owned by the returned stream
     * @return the stream
     * @throws IOException if reading fails
     * @throws UnsupportedAudioFileException if the file is not one this reader handles
     */
    private static AudioInputStream stream(MediaSource source) throws IOException, UnsupportedAudioFileException {
        AudioReader reader = null;
        try {
            reader = openReader(source);
            var fileFormat = fileFormat(source, reader, false);
            var format = fileFormat.getFormat();
            if (reader.track().codec().isPcm()) {
                var frames = DecodingInputStream.frameLength(reader);
                var decoded = new DecodingInputStream(reader, format, source::close)
                        .exactly(source, AudioReaderOptions.defaults());
                reader = null;
                return new AudioInputStream(decoded, format, frames);
            }
            var stream = new EncodedAudioInputStream(source, format, reader);
            reader = null;
            return stream;
        } catch (Throwable exception) {
            if (reader != null) {
                reader.close();
            }
            source.close();
            throw exception;
        }
    }

    /**
     * Recognizes the container of a file and opens its first audio track.
     *
     * @param source the file; not closed
     * @return the reader, positioned at the start
     * @throws IOException if reading fails
     * @throws UnsupportedAudioFileException if the container is not one this reader handles, the file is
     * one the JDK's readers read, or its audio is missing, not decodable or corrupt
     */
    private static AudioReader openReader(MediaSource source) throws IOException, UnsupportedAudioFileException {
        try {
            try {
                var container = Containers.detect(source).filter(SmaltAudioFileReader::handles);
                if (container.isEmpty()) {
                    throw new UnsupportedAudioFileException("not a file the Smalt audio reader handles");
                }
                if (JdkSampledFiles.readsNatively(source, container.get())) {
                    throw new UnsupportedAudioFileException("a file the JDK's readers read");
                }
                return AudioReader.open(source);
            } catch (MediaException exception) {
                throw unsupported(exception);
            }
        } catch (InterruptedException exception) {
            throw Interruptions.restore(exception);
        }
    }

    /**
     * Returns whether this reader handles a container.
     *
     * @param container the detected container format
     * @return {@code true} unless the container holds no audio
     */
    private static boolean handles(ContainerFormat container) {
        return SmaltAudioFormats.fileTypeOf(container, Codec.UNKNOWN_AUDIO).isPresent();
    }

    /**
     * Describes the file an open reader reads.
     *
     * @param source the file
     * @param reader the open reader, positioned at the start
     * @param scan whether to read the whole file for a duration the container does not declare
     * @return the file format, whose audio format is the codec's encoding at the decoded rate and
     * channel count, or the PCM format of a PCM track
     * @throws IOException if reading fails
     * @throws UnsupportedAudioFileException if the file is corrupt where the reader reads it to find the duration
     */
    private static AudioFileFormat fileFormat(MediaSource source, AudioReader reader, boolean scan)
            throws IOException, UnsupportedAudioFileException {
        try {
            var codec = reader.track().codec();
            var rate = reader.sampleRate();
            var layout = reader.layout();
            AudioFormat format;
            if (codec.isPcm()) {
                format = switch (codec) {
                    case PCM_U8 -> SampledAudio.format(AudioFormat.Encoding.PCM_UNSIGNED, rate, 8, layout, false);
                    default -> {
                        var floating = FLOAT_PCM.contains(codec);
                        var stored = reader.track().bitsPerSample();
                        var bits = floating ? 32 : stored >= 8 && stored <= 32 ? stored : stored > 32 ? 32 : 16;
                        yield SampledAudio.format(floating ? AudioFormat.Encoding.PCM_FLOAT
                                : AudioFormat.Encoding.PCM_SIGNED, rate, bits, layout, false);
                    }
                };
            } else {
                format = new AudioFormat(SmaltAudioFormats.encodingOf(codec), rate, AudioSystem.NOT_SPECIFIED,
                        layout.channels(), AudioSystem.NOT_SPECIFIED, AudioSystem.NOT_SPECIFIED, false);
            }
            var type = reader.format() == ContainerFormat.AIFF ? JdkSampledFiles.aiffType(source)
                    : SmaltAudioFormats.fileTypeOf(reader.format(), codec).orElseThrow();
            var track = reader.track();
            var duration = scan ? reader.durationMicros()
                    : track.duration() >= 0 ? track.timeBase().toMicros(track.duration()) : -1;
            var properties = duration > 0 ? Map.<String, Object>of("duration", duration) : Map.<String, Object>of();
            return new AudioFileFormat(type, format, AudioSystem.NOT_SPECIFIED, properties);
        } catch (MediaException exception) {
            throw unsupported(exception);
        } catch (InterruptedException exception) {
            throw Interruptions.restore(exception);
        }
    }

    /**
     * Returns the exception the Java Sound contract gives for a file whose audio is missing, not decodable or
     * corrupt.
     *
     * @param exception the failure of the file
     * @return the exception to throw, with the failure as its cause
     */
    private static UnsupportedAudioFileException unsupported(MediaException exception) {
        var failure = new UnsupportedAudioFileException(exception.getMessage());
        failure.initCause(exception);
        return failure;
    }

    /**
     * Recognizes the leading bytes of a stream and restores its position.
     *
     * @param stream the input, whose position is marked and reset
     * @throws IOException if reading fails
     * @throws UnsupportedAudioFileException if the stream does not support marks, so that the next
     * provider can try it, or the bytes are not a container
     * this reader handles
     */
    private static void recognize(InputStream stream) throws IOException, UnsupportedAudioFileException {
        try {
            if (!stream.markSupported()) {
                throw new UnsupportedAudioFileException("the Smalt audio reader recognizes only streams that support mark");
            }
            stream.mark(HEADER_LENGTH + MAX_ID3_LENGTH + Id3v2Tag.HEADER_SIZE);
            byte[] header;
            try {
                header = stream.readNBytes(Id3v2Tag.HEADER_SIZE);
                var tagSize = Id3v2Tag.size(header, 0);
                if (tagSize >= 0) {
                    var tagRest = tagSize - Id3v2Tag.HEADER_SIZE;
                    if (tagRest > MAX_ID3_LENGTH) {
                        throw new UnsupportedAudioFileException("the ID3 tag is too large to recognize the stream");
                    }
                    var rest = stream.readNBytes((int) tagRest + HEADER_LENGTH);
                    header = Arrays.copyOf(header, Id3v2Tag.HEADER_SIZE + rest.length);
                    System.arraycopy(rest, 0, header, Id3v2Tag.HEADER_SIZE, rest.length);
                } else {
                    var rest = stream.readNBytes(HEADER_LENGTH - header.length);
                    header = Arrays.copyOf(header, header.length + rest.length);
                    System.arraycopy(rest, 0, header, header.length - rest.length, rest.length);
                }
            } finally {
                stream.reset();
            }
            boolean handled;
            try {
                var leading = MediaSource.of(header);
                var container = Containers.detect(leading).filter(SmaltAudioFileReader::handles);
                handled = container.isPresent() && !JdkSampledFiles.readsNatively(leading, container.get());
            } catch (EOFException exception) {
                handled = false;
            }
            if (!handled) {
                throw new UnsupportedAudioFileException("not a stream the Smalt audio reader handles");
            }
        } catch (InterruptedException exception) {
            throw Interruptions.restore(exception);
        }
    }

    /**
     * Returns the file a {@code file:} URL names.
     *
     * @param url the URL
     * @return the file, or {@code null} for any other URL
     */
    private static File fileOf(URL url) {
        if (!"file".equalsIgnoreCase(url.getProtocol())) {
            return null;
        }
        try {
            return Path.of(url.toURI()).toFile();
        } catch (URISyntaxException | IllegalArgumentException exception) {
            return null;
        }
    }
}
