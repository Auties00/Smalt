package com.github.auties00.smalt.audio.aac;

import com.github.auties00.smalt.audio.AudioDecoders;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.track.AudioTrack;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Decodes the ADTS transport conformance streams of ISO/IEC 14496-26 2nd edition ({@code compressedAdts}) of the
 * object types the decoder decodes, through {@link Containers} and the registered decoders: each must decode to
 * exactly the samples of the MP4 file of the same stream in {@code compressedMp4}, its transport aside the same access
 * units.
 */
@DisplayName("ISO/IEC 14496-26 transport streams")
class Mpeg4AudioTransportTest {
    record Member(String set, String path) {
        String name() {
            return path.substring(path.lastIndexOf('/') + 1);
        }

        /** The MP4 file of the same stream: the name without its {@code _amv} suffix. */
        String twin() {
            var base = name().substring(0, name().lastIndexOf('.'));
            return base.replaceFirst("_amv[01]$", "") + ".mp4";
        }

        @Override
        public String toString() {
            return name();
        }
    }

    static Stream<Member> members() throws IOException, MediaException, InterruptedException {
        var result = new ArrayList<Member>();
        var set = "mpeg4audio-ed2-adts";
        for (var member : Conformance.archive(set).members()) {
            var candidate = new Member(set, member);
            // the curation keeps the transport file of a few streams whose MP4 file it leaves out
            if (Mpeg4AudioVectors.exists(candidate.twin()) && decodable(candidate.twin())) {
                result.add(candidate);
            }
        }
        return result.stream();
    }

    /**
     * Returns whether the decoder decodes the object type of the MP4 file of a stream: AAC Low Complexity, with or
     * without SBR and PS.
     */
    static boolean decodable(String twin) throws IOException, MediaException, MediaException.Malformed,
            InterruptedException {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(Mpeg4AudioVectors.file(twin)))) {
            var config = demuxer.tracks().stream().filter(AudioTrack.class::isInstance).map(AudioTrack.class::cast)
                    .findFirst().orElseThrow().codecConfig();
            if (config.isEmpty()) {
                return false;
            }
            com.github.auties00.smalt.audio.aac.internal.AudioSpecificConfig.parse(config.get());
            return true;
        } catch (MediaException.Unsupported exception) {
            return false;
        }
    }

    /** Decodes the first audio track of a file to one plane per channel. */
    static float[][] decode(Path file) throws Exception {
        var chunks = new ArrayList<float[][]>();
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            var track = (AudioTrack) demuxer.tracks().stream().filter(candidate -> candidate instanceof AudioTrack)
                    .findFirst().orElseThrow();
            try (var decoder = AudioDecoders.create(track)) {
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    if (packet.trackId() == track.id()) {
                        Codecs.decode(decoder, packet, buffer -> {
                            var copy = new float[buffer.channels()][];
                            for (var c = 0; c < copy.length; c++) {
                                copy[c] = Arrays.copyOf(buffer.plane(c), buffer.frames());
                            }
                            chunks.add(copy);
                        });
                    }
                }
            }
        }
        assertFalse(chunks.isEmpty(), file + " decoded nothing");
        var channels = chunks.getLast().length;
        var length = chunks.stream().mapToInt(chunk -> chunk[0].length).sum();
        var planes = new float[channels][length];
        var position = 0;
        for (var chunk : chunks) {
            assertEquals(channels, chunk.length, file + " channel count changes");
            for (var c = 0; c < channels; c++) {
                System.arraycopy(chunk[c], 0, planes[c], position, chunk[c].length);
            }
            position += chunk[0].length;
        }
        return planes;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("members")
    @DisplayName("decodes to the samples of the stream's MP4 file")
    void matchesMp4(Member member) throws Exception {
        var transported = decode(Conformance.archive(member.set()).member(member.path()));
        float[][] reference;
        try {
            reference = decode(Mpeg4AudioVectors.file(member.twin()));
        } catch (MediaException exception) {
            throw new AssertionError(member + ": the MP4 twin " + member.twin() + " fails: " + exception, exception);
        }
        assertEquals(reference.length, transported.length, member + " channels");
        for (var c = 0; c < reference.length; c++) {
            assertArrayEquals(reference[c], transported[c], member + " channel " + c);
        }
    }
}
