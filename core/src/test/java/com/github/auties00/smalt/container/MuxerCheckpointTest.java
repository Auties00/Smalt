package com.github.auties00.smalt.container;

import com.github.auties00.smalt.container.adts.AdtsMuxer;
import com.github.auties00.smalt.container.aiff.AiffMuxer;
import com.github.auties00.smalt.container.caf.CafMuxer;
import com.github.auties00.smalt.container.internal.MuxerCheckpoints;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.container.mp4.FragmentedMp4Muxer;
import com.github.auties00.smalt.container.mp4.FragmentedMp4MuxerOptions;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.container.mp4.Mp4MuxerOptions;
import com.github.auties00.smalt.container.ogg.OggMuxer;
import com.github.auties00.smalt.container.ogg.OggMuxerOptions;
import com.github.auties00.smalt.container.raw.RawMuxer;
import com.github.auties00.smalt.container.ts.TsMuxer;
import com.github.auties00.smalt.container.wav.WavMuxer;
import com.github.auties00.smalt.container.wav.WavMuxerOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.ByteArrayMediaSink;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.testkit.io.InterruptedWriters;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.transcode.OutputContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The internal checkpoints of the muxers a writer drives ({@link MuxerCheckpoints}): a writer whose call is taken
 * back puts the muxer back with it, so packets written after a checkpoint and then taken back leave no trace in the
 * file, and a held checkpoint keeps what follows it from the sink until the muxer's finish commits it.
 */
@DisplayName("muxer checkpoints")
final class MuxerCheckpointTest {
    private static final Path SAMPLES = Path.of("src", "test", "resources", "samples");

    /**
     * The packets of a sample that are written, half before the checkpoint and half after it.
     */
    private static final int PACKETS = 12;

    /**
     * A muxer and the sample whose tracks and packets it writes.
     *
     * @param sample the sample file, under {@link #SAMPLES}
     * @param opener opens the muxer
     * @param name a label for the muxer
     */
    private record Sample(String sample, InterruptedWriters.Opener<Muxer> opener, String name) {
        @Override
        public String toString() {
            return name + " of " + sample;
        }
    }

    static Stream<Sample> samples() {
        var iec = WavMuxerOptions.builder().encapsulation(WavMuxerOptions.Encapsulation.IEC61937_PCM).build();
        var rf64 = WavMuxerOptions.builder().rf64Policy(WavMuxerOptions.Rf64.ALWAYS).build();
        var ogg = OggMuxerOptions.builder().serial(7).maxPacketsPerPage(3).build();
        return Stream.of(
                new Sample("wav/s16.wav", WavMuxer::new, "WAV"),
                new Sample("wav/s16.wav", sink -> new WavMuxer(sink, rf64), "RF64"),
                new Sample("adts/aac.aac", WavMuxer::new, "WAV of coded AAC"),
                new Sample("mp3/vbr-xing.mp3", WavMuxer::new, "WAV of MP3"),
                new Sample("mp3/vbr-xing.mp3", sink -> new WavMuxer(sink, iec), "WAV of IEC 61937 bursts"),
                new Sample("wav/s16.wav", sink -> Containers.openMuxer(OutputContainer.WAV, sink), "WAV profile"),
                new Sample("aiff/s24.aiff", AiffMuxer::new, "AIFF"),
                new Sample("aiff/s24.aiff", CafMuxer::new, "CAF"),
                new Sample("adts/aac.aac", CafMuxer::new, "CAF of AAC"),
                new Sample("adts/aac.aac", AdtsMuxer::new, "ADTS"),
                new Sample("mp3/vbr-xing.mp3", RawMuxer::new, "MP3"),
                new Sample("flac/flac.flac", RawMuxer::new, "FLAC"),
                new Sample("amr/nb.amr", RawMuxer::new, "AMR"),
                new Sample("ogg/opus.opus", sink -> new OggMuxer(sink, ogg), "Ogg"),
                new Sample("ogg/vorbis.ogg", sink -> new OggMuxer(sink, ogg), "Ogg"),
                new Sample("matroska/h264-opus.mkv", MatroskaMuxer::new, "Matroska"),
                new Sample("flac/flac.flac", MatroskaMuxer::new, "Matroska"),
                new Sample("mp4/faststart.mp4", Mp4Muxer::new, "MP4"),
                new Sample("mp4/alac.m4a", sink -> new Mp4Muxer(sink, Mp4MuxerOptions.m4a()), "M4A"),
                new Sample("matroska/h264-opus.mkv", sink -> new FragmentedMp4Muxer(sink,
                        FragmentedMp4MuxerOptions.builder().fragmentMicros(40_000).noProducerReferenceTimes().build()),
                        "fragmented MP4"),
                new Sample("ts/h264-aac.ts", TsMuxer::new, "MPEG-TS"));
    }

    /**
     * The tracks and the packets of a sample.
     */
    private record Content(List<Track> tracks, List<Packet> packets) {
        private static Content of(Sample sample) throws Exception {
            var tracks = new ArrayList<Track>();
            var packets = new ArrayList<Packet>();
            try (var source = MediaSource.of(SAMPLES.resolve(sample.sample()));
                 var demuxer = Containers.openDemuxer(source)) {
                tracks.addAll(demuxer.tracks());
                for (var packet = demuxer.read(); packet != null && packets.size() < PACKETS; packet = demuxer.read()) {
                    packets.add(packet);
                }
            }
            return new Content(tracks, packets);
        }

        private void begin(Muxer muxer) throws Exception {
            for (var track : tracks) {
                muxer.addTrack(track);
            }
            if (muxer.supportsTags()) {
                muxer.setTags(MediaTags.builder().set(StandardTag.TITLE, "title").build());
            }
        }

        private void write(Muxer muxer, int from, int to) throws Exception {
            for (var index = from; index < to; index++) {
                muxer.writePacket(packets.get(index));
            }
        }

        private int half() {
            return packets.size() / 2;
        }
    }

    /**
     * {@return the file of the sample written without a checkpoint}
     */
    private static byte[] plain(Sample sample, Content content) throws Exception {
        var memory = MediaSink.memory();
        try (var muxer = sample.opener().open(memory)) {
            content.begin(muxer);
            content.write(muxer, 0, content.packets().size());
            muxer.finish();
        }
        return memory.toByteArray();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("samples")
    @DisplayName("a held checkpoint keeps the packets after it from the sink, and its restore takes them back")
    void heldAndRestored(Sample sample) throws Exception {
        var content = Content.of(sample);
        var expected = plain(sample, content);
        var memory = MediaSink.memory();
        try (var muxer = sample.opener().open(memory)) {
            content.begin(muxer);
            content.write(muxer, 0, content.half());
            var size = memory.size();
            var held = MuxerCheckpoints.hold(muxer);
            assertNotNull(held, sample + ": a writer's muxer holds its output");
            content.write(muxer, content.half(), content.packets().size());
            assertEquals(size, memory.size(), sample + ": the packets after a held checkpoint reach no sink");
            assertFalse(held.kept(), sample + ": nothing of a finish was taken");
            held.restore();
            held.release();
            content.write(muxer, content.half(), content.packets().size());
            muxer.finish();
        }
        assertArrayEquals(expected, memory.toByteArray(), sample + ": the file after the restore");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("samples")
    @DisplayName("a held checkpoint whose writer goes on lets the finish commit the file of a plain run")
    void heldAndCommitted(Sample sample) throws Exception {
        var content = Content.of(sample);
        var expected = plain(sample, content);
        var memory = MediaSink.memory();
        try (var muxer = sample.opener().open(memory)) {
            content.begin(muxer);
            content.write(muxer, 0, content.half());
            var held = MuxerCheckpoints.hold(muxer);
            content.write(muxer, content.half(), content.packets().size());
            muxer.finish();
            held.release();
        }
        assertArrayEquals(expected, memory.toByteArray(), sample + ": the committed file");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("samples")
    @DisplayName("a checkpoint over a sink in memory that its owner cuts back takes packets back more than once")
    void restoredTwice(Sample sample) throws Exception {
        var content = Content.of(sample);
        var expected = plain(sample, content);
        var memory = MediaSink.memory();
        try (var muxer = sample.opener().open(memory)) {
            content.begin(muxer);
            content.write(muxer, 0, content.half());
            var size = memory.size();
            var checkpoint = MuxerCheckpoints.checkpoint(muxer);
            for (var round = 0; round < 2; round++) {
                content.write(muxer, content.half(), content.packets().size());
                checkpoint.restore();
                cut(memory, size);
            }
            content.write(muxer, content.half(), content.packets().size());
            muxer.finish();
        }
        assertArrayEquals(expected, memory.toByteArray(), sample + ": the file after two restores");
    }

    private static void cut(ByteArrayMediaSink memory, long size) {
        memory.truncate(size);
        memory.position(size);
    }

    @Test
    @DisplayName("a muxer without a registered checkpoint has none to hold, and asking for one is refused")
    void unregistered() throws Exception {
        try (var muxer = new Passing(new WavMuxer(MediaSink.memory()))) {
            assertNull(MuxerCheckpoints.hold(muxer));
            assertThrows(UnsupportedOperationException.class, () -> MuxerCheckpoints.checkpoint(muxer));
        }
    }

    /**
     * Passes the calls a muxer must implement on to another muxer, of a type no checkpoint is registered for.
     */
    private record Passing(Muxer muxer) implements Muxer {
        @Override
        public void addTrack(Track track) throws IOException, MediaException.Malformed, MediaException.Unsupported,
                MediaException.LimitExceeded, InterruptedException {
            muxer.addTrack(track);
        }

        @Override
        public void writePacket(Packet packet) throws IOException, MediaException.Malformed,
                MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                InterruptedException {
            muxer.writePacket(packet);
        }

        @Override
        public void finish() throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
                MediaException.CapacityExceeded, InterruptedException {
            muxer.finish();
        }

        @Override
        public void close() {
            muxer.close();
        }
    }
}
