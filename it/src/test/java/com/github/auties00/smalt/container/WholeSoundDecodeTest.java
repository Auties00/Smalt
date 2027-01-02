package com.github.auties00.smalt.container;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Plays sound whose container states a length that leaves some of it out, and copies of it: a length that was rounded or
 * is out of date cuts nothing, and only an edit that ends inside the media does.
 */
@DisplayName("sound behind the length a container states")
class WholeSoundDecodeTest {
    private static byte[] rounded(String codec, int rate, int samples) throws Exception {
        var coded = Fixtures.ffmpeg("mkv", List.of("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=" + rate),
                List.of("-af", "atrim=end_sample=" + samples, "-c:a", codec));
        // Matroska tells milliseconds, which the copy takes over as the length of every sample
        return Files.readAllBytes(Fixtures.ffmpeg("mp4", List.of("-i", coded.toString()),
                List.of("-c", "copy", "-strict", "-2")));
    }

    private static long played(byte[] file) throws Exception {
        var samples = 0L;
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            for (var block = reader.read(); block != null; block = reader.read()) {
                samples += block.frames();
            }
        }
        return samples;
    }

    private static byte[] copy(byte[] file, OutputContainer container) throws Exception {
        var sink = MediaSink.memory();
        Transcoder.transcode(MediaSource.of(file), sink, TranscodeOptions.remux(container));
        return sink.toByteArray();
    }

    @ParameterizedTest(name = "{1} samples at {0} Hz")
    @CsvSource({"48000, 50001", "48000, 70007", "48000, 90050", "44100, 50001"})
    @DisplayName("lossless sound copied from Matroska to MP4 keeps its last samples")
    void lossless(int rate, int samples) throws Exception {
        var file = rounded("flac", rate, samples);
        assertEquals(samples, played(file));
        for (var container : List.of(OutputContainer.MP4, OutputContainer.MATROSKA)) {
            assertEquals(samples, played(copy(file, container)), "copy to " + container);
        }
    }

    private static long checksum(byte[] file) throws Exception {
        var checksum = new java.util.zip.CRC32();
        var value = java.nio.ByteBuffer.allocate(4);
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            for (var block = reader.read(); block != null; block = reader.read()) {
                for (var index = 0; index < block.frames(); index++) {
                    checksum.update(value.clear().putFloat(block.plane(0)[index]).array());
                }
            }
        }
        return checksum.getValue();
    }

    @ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"aac", "ac3", "libmp3lame", "flac", "libopus"})
    @DisplayName("ten copies in turn to Matroska and MP4 keep the sound to the sample")
    void tenCopies(String codec) throws Exception {
        var rate = codec.equals("libopus") ? 48_000 : 44_100;
        var first = rounded(codec, rate, 2 * rate + 123);
        var file = first;
        for (var copy = 1; copy <= 10; copy++) {
            file = copy(file, copy % 2 == 1 ? OutputContainer.MATROSKA : OutputContainer.MP4);
            assertEquals(played(first), played(file), "samples of copy " + copy);
            assertEquals(checksum(first), checksum(file), "sound of copy " + copy);
        }
    }

    @Test
    @DisplayName("an edit that ends inside the last block of lossless sound cuts it there, however little it leaves out")
    void realEdit() throws Exception {
        var file = Files.readAllBytes(Fixtures.ffmpeg("mp4", List.of("-f", "lavfi", "-i",
                "sine=frequency=440:sample_rate=48000"), List.of("-af", "atrim=end_sample=48000", "-c:a", "flac",
                "-strict", "-2", "-movie_timescale", "48000")));
        assertEquals(47_952, played(EditListDecodeTest.withEdits(file, 47_952, 0, 1)));
    }

    @Test
    @DisplayName("two MP3 files joined byte by byte play to the end of the second")
    void joined() throws Exception {
        var one = Files.readAllBytes(Fixtures.ffmpeg("mp3", List.of("-f", "lavfi", "-i",
                "sine=frequency=440:sample_rate=44100"), List.of("-t", "3", "-c:a", "libmp3lame")));
        var both = new byte[2 * one.length];
        System.arraycopy(one, 0, both, 0, one.length);
        System.arraycopy(one, 0, both, one.length, one.length);
        var alone = played(one);
        var together = played(both);
        assertTrue(together >= 2 * alone, together + " samples of two files of " + alone);
        for (var container : List.of(OutputContainer.MP4, OutputContainer.MATROSKA)) {
            assertEquals(together, played(copy(both, container)), "copy to " + container);
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = ';', value = {"every packet; mod(n\\,20); 192000", "the first ones alone; mod(n\\,20)*lt(n\\,100); 192000"})
    @DisplayName("speech sent with pauses of one length keeps every pause")
    void evenPauses(String spaced, String dropped, long expected) throws Exception {
        var coded = Fixtures.ffmpeg("webm", List.of("-f", "lavfi", "-i", "anoisesrc=duration=4:sample_rate=48000:seed=3"),
                List.of("-c:a", "libopus", "-frame_duration", "20"));
        for (var container : List.of("webm", "mp4", "mkv")) {
            // one packet of 20 ms is left of every 400 ms
            var file = Files.readAllBytes(Fixtures.ffmpeg(container, List.of("-i", coded.toString()),
                    List.of("-c", "copy", "-bsf:a", "noise=drop='" + dropped + "'", "-strict", "-2")));
            var lengths = new ArrayList<Long>();
            lengths.add(played(file));
            lengths.add(played(copy(file, OutputContainer.MP4)));
            lengths.add(played(copy(file, OutputContainer.MATROSKA)));
            for (var length : lengths) {
                assertEquals(expected, length, 1000, container + ": " + lengths);
            }
        }
    }

    private static float[] left(byte[] file) throws Exception {
        var samples = new float[(int) played(file)];
        var length = 0;
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            for (var block = reader.read(); block != null; block = reader.read()) {
                System.arraycopy(block.plane(0), 0, samples, length, block.frames());
                length += block.frames();
            }
        }
        return samples;
    }

    /** {@return how alike two stretches of sound are whatever their levels: 1 for the same shape} */
    private static double alike(float[] one, float[] other, int from, int to) {
        var both = 0.0;
        var first = 0.0;
        var second = 0.0;
        for (var index = from; index < to; index++) {
            both += (double) one[index] * other[index];
            first += (double) one[index] * one[index];
            second += (double) other[index] * other[index];
        }
        return both / Math.sqrt(first * second + 1e-30);
    }

    private static void assertReference(Conformance.Archive streams, Conformance.Archive references, String name)
            throws Exception {
        var sound = left(Files.readAllBytes(streams.member("compressedMp4/" + name + ".mp4")));
        var member = references.members().stream().filter(each -> each.startsWith("referencesWav/" + name + "__"))
                .findFirst().orElseThrow();
        var reference = left(Files.readAllBytes(references.member(member)));
        assertEquals(reference.length, sound.length, name + ": samples");
        assertTrue(alike(sound, reference, 0, 2048) > 0.98, name + ": the start");
        assertTrue(alike(sound, reference, sound.length - 240, sound.length) > 0.999, name + ": the last samples");
    }

    @ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"Ext_2_c1_LnDrc1_0x03", "Ext_2_c1_Ln_0x03"})
    @DisplayName("sound that the decoder holds back for its dynamic range control is neither a pause nor lost at the end")
    void heldBack(String name) throws Exception {
        var archive = Conformance.archive("iso-23003-3-usac-smoke");
        assertReference(archive, archive, name);
    }

    @ParameterizedTest(name = "{0}")
    @org.junit.jupiter.api.Tag("slow")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"Ext_2_c1_LnDrc1_0x03", "Ext_2_c1_LnDrc2_0x03",
            "Ext_2_c1_Ln_0x03", "Ext_2_c1_I-foo-0LnDrc1_0x03", "Ext_2_c1_I-foo-0LnDrc2_0x03", "Ext_2_c1_I-foo-0Ln_0x03"})
    @DisplayName("every stream of the conformance suite with dynamic range control plays to its end")
    void heldBackInAll(String name) throws Exception {
        assertReference(Conformance.archive("iso-23003-3-usac-streams"),
                Conformance.archive("iso-23003-3-usac-references"), name);
    }

    @Test
    @org.junit.jupiter.api.Tag("slow")
    @DisplayName("a packet behind the end, said to last no time, does not hide which one is the last in a copy")
    void packetBehindTheEnd() throws Exception {
        var file = Files.readAllBytes(Conformance.archive("iso-23003-3-usac-streams")
                .member("compressedMp4/Mps_2_c3_fr1_Sc2_Rm_0x03.mp4"));
        assertEquals(1_440_001, played(file));
        assertEquals(1_440_001, played(copy(file, OutputContainer.MATROSKA)));
    }

    @Test
    @DisplayName("an xHE-AAC file has no silence behind its first packet")
    void noSilenceBehindTheFirstPacket() throws Exception {
        var sound = left(Files.readAllBytes(Conformance.vector("aac-usac-xhe_target_level.m4a")));
        var run = 0;
        for (var index = 512; index < 4096; index++) {
            run = sound[index] == 0 ? run + 1 : 0;
            assertTrue(run < 32, "silence at " + index);
        }
    }
}
