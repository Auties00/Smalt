package com.github.auties00.smalt.desktop.sound;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Codec;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the CAF, RF64, AIFF-C, Matroska and WebM files {@link SmaltAudioFileWriter} writes: FFmpeg decodes
 * each lossless file to exactly the input samples (compared as raw sample bytes in FFmpeg's canonical form of the
 * input's sample kind), Smalt's reader finds the expected container and codec, and the lossy files decode in FFmpeg
 * and to the input's length within a waveform SNR.
 */
@DisplayName("Java Sound writing of CAF, RF64, AIFF-C, Matroska and WebM")
class JavaSoundContainerWriteTest {
    private static final int RATE = 44_100;
    private static final int CHANNELS = 2;
    private static final int FRAMES = 30_000;

    /**
     * A Java Sound sample format of the test, with the FFmpeg raw format the samples decode to.
     *
     * @param name the case name
     * @param format the input format
     * @param ffmpeg the FFmpeg raw format of the canonical form of the samples
     */
    record Input(String name, AudioFormat format, String ffmpeg) {
        static Input integer(String name, int bits, boolean signed, boolean bigEndian) {
            var bytes = (bits + 7) / 8;
            var format = new AudioFormat(signed ? AudioFormat.Encoding.PCM_SIGNED : AudioFormat.Encoding.PCM_UNSIGNED,
                    RATE, bits, CHANNELS, CHANNELS * bytes, RATE, bigEndian);
            var ffmpeg = bits <= 8 ? signed ? "s8" : "u8" : bits <= 16 ? "s16le" : bits <= 24 ? "s24le" : "s32le";
            return new Input(name, format, ffmpeg);
        }

        static Input floating(String name, int bits, boolean bigEndian) {
            var format = new AudioFormat(AudioFormat.Encoding.PCM_FLOAT, RATE, bits, CHANNELS, CHANNELS * bits / 8,
                    RATE, bigEndian);
            return new Input(name, format, bits == 64 ? "f64le" : "f32le");
        }

        @Override
        public String toString() {
            return name;
        }
    }

    static final List<Input> INPUTS = List.of(
            Input.integer("s8", 8, true, false),
            Input.integer("u8", 8, false, false),
            Input.integer("s12le", 12, true, false),
            Input.integer("s16le", 16, true, false),
            Input.integer("s16be", 16, true, true),
            Input.integer("u16le", 16, false, false),
            Input.integer("s20be", 20, true, true),
            Input.integer("s24le", 24, true, false),
            Input.integer("s24be", 24, true, true),
            Input.integer("s32le", 32, true, false),
            Input.integer("s32be", 32, true, true),
            Input.floating("f16le", 16, false),
            Input.floating("f32le", 32, false),
            Input.floating("f32be", 32, true),
            Input.floating("f64le", 64, false),
            Input.floating("f64be", 64, true));

    /**
     * A lossless written type, with the container Smalt's reader reports for its files.
     */
    enum Lossless {
        CAF(SmaltAudioFormats.CAF, ContainerFormat.CAF, "caf"),
        RF64(SmaltAudioFormats.RF64, ContainerFormat.WAV, "wav"),
        AIFC(AudioFileFormat.Type.AIFC, ContainerFormat.AIFF, "aiff");

        final AudioFileFormat.Type type;
        final ContainerFormat container;
        final String ffprobe;

        Lossless(AudioFileFormat.Type type, ContainerFormat container, String ffprobe) {
            this.type = type;
            this.container = container;
            this.ffprobe = ffprobe;
        }
    }

    static Stream<Arguments> losslessCases() {
        var cases = new ArrayList<Arguments>();
        for (var type : Lossless.values()) {
            for (var input : INPUTS) {
                cases.add(Arguments.of(type, input));
            }
        }
        return cases.stream();
    }

    /**
     * Returns the code of each sample of a tone with a little noise, as the signed integer or float bits the format
     * stores, interleaved.
     */
    static long[] codes(AudioFormat format) {
        var random = new Random(format.toString().hashCode());
        var bits = format.getSampleSizeInBits();
        var encoding = format.getEncoding();
        var codes = new long[FRAMES * CHANNELS];
        for (var i = 0; i < FRAMES; i++) {
            for (var c = 0; c < CHANNELS; c++) {
                var value = 0.6 * Math.sin(2 * Math.PI * (440 + 110 * c) * i / RATE) + 0.01 * random.nextGaussian();
                long code;
                if (AudioFormat.Encoding.PCM_FLOAT.equals(encoding)) {
                    code = switch (bits) {
                        case 16 -> Float.floatToFloat16((float) value) & 0xFFFFL;
                        case 32 -> Float.floatToRawIntBits((float) value) & 0xFFFFFFFFL;
                        default -> Double.doubleToRawLongBits(value);
                    };
                } else {
                    code = Math.round(value * ((1L << (bits - 1)) - 1));
                }
                codes[i * CHANNELS + c] = code;
            }
        }
        return codes;
    }

    /** Packs codes as the bytes of a format. */
    static byte[] pack(long[] codes, AudioFormat format) {
        var bits = format.getSampleSizeInBits();
        var bytes = (bits + 7) / 8;
        var padding = bytes * 8 - bits;
        var unsigned = AudioFormat.Encoding.PCM_UNSIGNED.equals(format.getEncoding());
        var integer = unsigned || AudioFormat.Encoding.PCM_SIGNED.equals(format.getEncoding());
        var data = new byte[codes.length * bytes];
        for (var i = 0; i < codes.length; i++) {
            var raw = codes[i];
            if (integer) {
                raw = (unsigned ? raw + (1L << (bits - 1)) : raw) << padding;
            }
            for (var b = 0; b < bytes; b++) {
                var shift = format.isBigEndian() ? (bytes - 1 - b) * 8 : b * 8;
                data[i * bytes + b] = (byte) (raw >>> shift);
            }
        }
        return data;
    }

    /** Returns the bytes FFmpeg's raw format of the input holds for its codes. */
    static byte[] canonical(long[] codes, Input input) {
        var format = input.format();
        var bits = format.getSampleSizeInBits();
        var encoding = format.getEncoding();
        if (AudioFormat.Encoding.PCM_FLOAT.equals(encoding)) {
            if (bits == 16) {
                var floats = new long[codes.length];
                for (var i = 0; i < codes.length; i++) {
                    floats[i] = Float.floatToRawIntBits(Float.float16ToFloat((short) codes[i])) & 0xFFFFFFFFL;
                }
                return pack(floats, new AudioFormat(encoding, RATE, 32, CHANNELS, CHANNELS * 4, RATE, false));
            }
            return pack(codes, new AudioFormat(encoding, RATE, bits, CHANNELS, CHANNELS * bits / 8, RATE, false));
        }
        // integers decode at the smallest of 8, 16, 24 and 32 bits that holds them, left-justified
        var stored = bits <= 8 ? 8 : bits <= 16 ? 16 : bits <= 24 ? 24 : 32;
        var widened = new long[codes.length];
        for (var i = 0; i < codes.length; i++) {
            widened[i] = codes[i] << (stored - bits);
        }
        var signed = stored > 8 || AudioFormat.Encoding.PCM_SIGNED.equals(encoding);
        return pack(widened, new AudioFormat(signed ? AudioFormat.Encoding.PCM_SIGNED : AudioFormat.Encoding.PCM_UNSIGNED,
                RATE, stored, CHANNELS, CHANNELS * stored / 8, RATE, false));
    }

    static AudioInputStream stream(byte[] data, AudioFormat format) {
        return new AudioInputStream(new ByteArrayInputStream(data), format, data.length / format.getFrameSize());
    }

    static Codec codecOf(Path file) throws IOException, MediaException, InterruptedException {
        try (var source = MediaSource.of(file); var reader = AudioReader.open(source)) {
            return reader.track().codec();
        }
    }

    static float[][] planesOf(Path file) throws IOException, MediaException, InterruptedException {
        try (var source = MediaSource.of(file); var reader = AudioReader.open(source)) {
            var channels = reader.layout().channels();
            var planes = new float[channels][0];
            var count = 0;
            for (var block = reader.read(); block != null; block = reader.read()) {
                for (var c = 0; c < channels; c++) {
                    planes[c] = Arrays.copyOf(planes[c], count + block.frames());
                    System.arraycopy(block.plane(c), 0, planes[c], count, block.frames());
                }
                count += block.frames();
            }
            return planes;
        }
    }

    static long framesOf(Path file, ContainerFormat container) throws IOException, MediaException,
            InterruptedException {
        try (var source = MediaSource.of(file); var reader = AudioReader.open(source)) {
            assertEquals(container, reader.format(), "container");
            var count = 0L;
            for (var block = reader.read(); block != null; block = reader.read()) {
                count += block.frames();
            }
            return count;
        }
    }

    @Test
    @DisplayName("the types are offered, and AIFF-C is written by Smalt where the JDK writes only AIFF")
    void offered() {
        var types = Arrays.asList(AudioSystem.getAudioFileTypes());
        var pcm = stream(new byte[4], new AudioFormat(RATE, 16, 2, true, false));
        for (var type : List.of(SmaltAudioFormats.CAF, SmaltAudioFormats.RF64,
                SmaltAudioFormats.MATROSKA, SmaltAudioFormats.WEBM, AudioFileFormat.Type.AIFC)) {
            assertTrue(types.contains(type), type.toString());
            assertTrue(AudioSystem.isFileTypeSupported(type, pcm), type.toString());
            assertTrue(Arrays.asList(new SmaltAudioFileWriter().getAudioFileTypes(pcm)).contains(type), type.toString());
        }
    }

    @ParameterizedTest(name = "{0} from {1}")
    @MethodSource("losslessCases")
    @DisplayName("a lossless file decodes in FFmpeg to exactly the input samples")
    void lossless(Lossless kind, Input input, @TempDir Path directory) throws Exception {
        var codes = codes(input.format());
        var data = pack(codes, input.format());
        var file = directory.resolve("out." + kind.type.getExtension());
        var written = AudioSystem.write(stream(data, input.format()), kind.type, file.toFile());
        assertEquals(Files.size(file), written);
        assertEquals(FRAMES, framesOf(file, kind.container));
        var integer = AudioFormat.Encoding.PCM_SIGNED.equals(input.format().getEncoding())
                || AudioFormat.Encoding.PCM_UNSIGNED.equals(input.format().getEncoding());
        var alac = kind == Lossless.CAF && integer && input.format().getSampleSizeInBits() <= 24;
        assertEquals(alac, codecOf(file) == Codec.ALAC, "ALAC in CAF exactly for integers of up to 24 bits");
        var header = new String(Files.readAllBytes(file), 0, 12, StandardCharsets.ISO_8859_1);
        switch (kind) {
            case RF64 -> assertTrue(header.startsWith("RF64") && header.endsWith("WAVE"), header);
            case AIFC -> assertTrue(header.startsWith("FORM") && header.endsWith("AIFC"), header);
            case CAF -> assertTrue(header.startsWith("caff"), header);
        }
        Oracle.assume(Oracle.Tool.FFMPEG);
        var probe = Oracle.probe(file);
        assertTrue(probe.contains("\"format_name\": \"" + kind.ffprobe), probe);
        var arguments = new ArrayList<>(List.of("-v", "error", "-i", file.toString()));
        arguments.addAll(List.of("-f", input.ffmpeg(), "-"));
        var decoded = Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), arguments);
        assertArrayEquals(canonical(codes, input), decoded);
    }

    @Test
    @DisplayName("an AIFF-C file of 16-bit input stores little-endian samples under the sowt compression type")
    void aifcCompression(@TempDir Path directory) throws Exception {
        var format = new AudioFormat(RATE, 16, CHANNELS, true, true);
        var file = directory.resolve("out.aifc");
        AudioSystem.write(stream(pack(codes(format), format), format), AudioFileFormat.Type.AIFC, file.toFile());
        var bytes = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
        assertTrue(bytes.contains("FVER") && bytes.contains("sowt"), "FVER chunk and sowt compression type");
        try (var reread = AudioSystem.getAudioInputStream(file.toFile())) {
            assertEquals(AudioFileFormat.Type.AIFC, AudioSystem.getAudioFileFormat(file.toFile()).getType());
            assertEquals(FRAMES, reread.readAllBytes().length / reread.getFormat().getFrameSize());
        }
    }

    @Test
    @DisplayName("RF64 and ALAC in CAF written to a stream are the bytes of the file")
    void seekingTypesToStream(@TempDir Path directory) throws Exception {
        var format = new AudioFormat(RATE, 16, CHANNELS, true, false);
        var data = pack(codes(format), format);
        for (var type : List.of(SmaltAudioFormats.RF64, SmaltAudioFormats.CAF)) {
            var file = directory.resolve("out." + type.getExtension());
            AudioSystem.write(stream(data, format), type, file.toFile());
            var out = new ByteArrayOutputStream();
            var written = AudioSystem.write(stream(data, format), type, out);
            assertEquals(out.size(), written);
            assertArrayEquals(Files.readAllBytes(file), out.toByteArray(), type.toString());
        }
    }

    @Test
    @DisplayName("AIFF-C, PCM CAF and Matroska written to a stream read back to the input's length")
    void streamingTypes(@TempDir Path directory) throws Exception {
        var format = new AudioFormat(AudioFormat.Encoding.PCM_FLOAT, RATE, 32, CHANNELS, CHANNELS * 4, RATE, false);
        var data = pack(codes(format), format);
        for (var kind : List.of(Lossless.AIFC, Lossless.CAF)) {
            var out = new ByteArrayOutputStream();
            var written = AudioSystem.write(stream(data, format), kind.type, out);
            assertEquals(out.size(), written);
            var file = directory.resolve("stream." + kind.type.getExtension());
            Files.write(file, out.toByteArray());
            assertEquals(FRAMES, framesOf(file, kind.container), kind.toString());
        }
        var out = new ByteArrayOutputStream();
        AudioSystem.write(stream(data, format), SmaltAudioFormats.MATROSKA, out);
        var file = directory.resolve("stream.mka");
        Files.write(file, out.toByteArray());
        // Opus codes 48 kHz
        assertEquals(Math.round(FRAMES * 48_000.0 / RATE), framesOf(file, ContainerFormat.MATROSKA));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("lossyCases")
    @DisplayName("a Matroska or WebM file holds Opus that decodes to the input's length and in FFmpeg")
    void lossy(AudioFileFormat.Type type, String docType, @TempDir Path directory) throws Exception {
        var rate = 48_000;
        var pcm = JavaSoundEncodeTest.tone(rate, 2, rate * 2, 16);
        var file = directory.resolve("out." + type.getExtension());
        var written = AudioSystem.write(JavaSoundEncodeTest.stream(pcm, rate, 2, 16), type, file.toFile());
        assertEquals(Files.size(file), written);
        assertEquals(Codec.OPUS, codecOf(file));
        assertEquals(rate * 2L, framesOf(file, ContainerFormat.MATROSKA));
        var header = new String(Files.readAllBytes(file), 0, 64, StandardCharsets.ISO_8859_1);
        assertTrue(header.contains(docType), "DocType " + docType);
        var input = JavaSoundEncodeTest.planes(pcm, JavaSoundEncodeTest.stream(pcm, rate, 2, 16).getFormat());
        var decoded = planesOf(file);
        for (var c = 0; c < 2; c++) {
            assertTrue(JavaSoundEncodeTest.alignedSnr(input[c], decoded[c], 4096) > 15, "channel " + c);
        }
        try (var reread = AudioSystem.getAudioInputStream(file.toFile())) {
            assertEquals("OPUS", reread.getFormat().getEncoding().toString());
        }
        Oracle.assume(Oracle.Tool.FFMPEG);
        Oracle.assertDecodesCleanly(file);
    }

    static Stream<Arguments> lossyCases() {
        return Stream.of(Arguments.of(SmaltAudioFormats.MATROSKA, "matroska"), Arguments.of(SmaltAudioFormats.WEBM,
                "webm"));
    }
}
