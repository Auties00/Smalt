package com.github.auties00.smalt.container;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.adts.AdtsMuxer;
import com.github.auties00.smalt.container.aiff.AiffMuxer;
import com.github.auties00.smalt.container.caf.CafMuxer;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.container.matroska.MatroskaMuxerOptions;
import com.github.auties00.smalt.container.matroska.WebmEncryption;
import com.github.auties00.smalt.container.mp4.FragmentedMp4Muxer;
import com.github.auties00.smalt.container.mp4.FragmentedMp4MuxerOptions;
import com.github.auties00.smalt.container.mp4.CommonEncryption;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.container.mp4.Mp4MuxerOptions;
import com.github.auties00.smalt.container.ogg.OggMuxer;
import com.github.auties00.smalt.container.ogg.OggMuxerOptions;
import com.github.auties00.smalt.container.raw.RawMuxer;
import com.github.auties00.smalt.container.subtitle.AssMuxer;
import com.github.auties00.smalt.container.subtitle.AssScriptType;
import com.github.auties00.smalt.container.subtitle.SubRipMuxer;
import com.github.auties00.smalt.container.subtitle.TtmlMuxer;
import com.github.auties00.smalt.container.subtitle.WebVttMuxer;
import com.github.auties00.smalt.container.ts.TsMuxer;
import com.github.auties00.smalt.container.ts.TsMuxerOptions;
import com.github.auties00.smalt.container.wav.WavMuxer;
import com.github.auties00.smalt.container.wav.WavMuxerOptions;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.io.InterruptedWriters;
import com.github.auties00.smalt.testkit.io.ReaderStates;
import com.github.auties00.smalt.testkit.io.SegmentsInSink;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Interrupts every muxer at each call of its sink: an interrupted {@code addTrack}, {@code writePacket} or
 * {@code finish} had no effect, so the call made again completes the file of an uninterrupted run, and another call
 * completes the file of a run without it.
 */
class MuxerInterruptTest {
    private static final Path SAMPLES = Path.of("src", "test", "resources", "samples");

    /**
     * E-AC-3 frames of one block each, of which IEC 61937 groups six.
     */
    private static final String EAC3_BLOCKS = "E-AC-3 frames of one block";

    /**
     * The packets a sample gives a muxer, besides the one written late.
     */
    private static final int PACKETS = 12;

    /**
     * The muxers that are still to be moved to {@link com.github.auties00.smalt.internal.io.CallOutput}.
     */
    private static final Set<String> PENDING = Set.of();

    /**
     * The muxers of other packages that this test cannot open, with tests of their own.
     */
    private static final Set<String> ELSEWHERE = Set.of("PackedAudioMuxer", "WebmSegmentMuxer");

    /**
     * Muxers that only pass calls on.
     */
    private static final Set<String> PASSING = Set.of("FormatMuxer");

    /**
     * A muxer and what it writes.
     *
     * @param sample the file whose tracks and packets are written
     * @param opener opens the muxer
     * @param seekable whether the muxer takes a seekable sink
     * @param stream whether the muxer takes a sink that cannot seek
     * @param tags whether tags are written
     * @param bulk whether {@code finish} copies media data to the sink
     * @param caches the fields whose content no caller sees, as {@code Type.field}
     * @param segmented whether the muxer writes segments, laid end to end by {@link SegmentsInSink}
     */
    private record Sample(String sample, InterruptedWriters.Opener<Muxer> opener, boolean seekable, boolean stream,
                          boolean tags, boolean bulk, Set<String> caches, boolean segmented) {
        private Sample(String sample, InterruptedWriters.Opener<Muxer> opener) {
            this(sample, opener, true, true, true, false, Set.of(), false);
        }

        private Sample(String sample, InterruptedWriters.Opener<Muxer> opener, Set<String> caches) {
            this(sample, opener, true, true, true, false, caches, false);
        }

        private Sample seekableOnly() {
            return new Sample(sample, opener, true, false, tags, bulk, caches, segmented);
        }

        /**
         * {@return this sample written to segments, which are opened again after an interrupt: a sink that seeks}
         */
        private Sample segments() {
            return new Sample(sample, opener, true, false, tags, bulk, caches, true);
        }

        @Override
        public String toString() {
            return sample + (tags ? " with tags" : "");
        }
    }

    static Stream<Sample> samples() {
        var iec = WavMuxerOptions.builder().encapsulation(WavMuxerOptions.Encapsulation.IEC61937_PCM).build();
        var rf64 = WavMuxerOptions.builder().rf64Policy(WavMuxerOptions.Rf64.ALWAYS).build();
        var ogg = OggMuxerOptions.builder().serial(7).maxPacketsPerPage(3);
        var oggScratch = Set.of("OggCrc.scratch");
        var ebmlScratch = Set.of("EbmlOutput.buffer", "MatroskaMuxer.blockHeader", "MatroskaMuxer.blockTrailer",
                "CencCipher.chain", "CencCipher.counter", "CencCipher.spans", "CencCipher.stream");
        var progressive = Mp4MuxerOptions.builder().fastStart(false).interleaveMicros(40_000);
        var ts = Set.of("TsMuxer.packet");
        var cenc = Set.of("CencCipher.chain", "CencCipher.counter", "CencCipher.spans", "CencCipher.stream");
        var encryption = CommonEncryption.builder().keyId(new byte[16]).key(new byte[16]).initializationVector(new byte[8])
                .build();
        return Stream.of(
                new Sample("wav/s16.wav", WavMuxer::new),
                new Sample("adts/aac.aac", WavMuxer::new, Set.of("WavCodedWriter.scratch")),
                new Sample("ogg/opus.opus", WavMuxer::new, Set.of("WavCodedWriter.scratch")),
                new Sample("mp3/vbr-xing.mp3", WavMuxer::new),
                new Sample("wav/s16.wav", sink -> new WavMuxer(sink, rf64)).seekableOnly(),
                new Sample("mp3/vbr-xing.mp3", sink -> new WavMuxer(sink, iec), Set.of("Iec61937Writer.out")),
                new Sample(EAC3_BLOCKS, sink -> new WavMuxer(sink, iec), Set.of("Iec61937Writer.out")),
                new Sample("aiff/s24.aiff", AiffMuxer::new),
                new Sample("aiff/s24.aiff", CafMuxer::new),
                new Sample("adts/aac.aac", CafMuxer::new).seekableOnly(),
                new Sample("adts/aac.aac", AdtsMuxer::new),
                new Sample("mp3/vbr-xing.mp3", RawMuxer::new),
                new Sample("flac/flac.flac", RawMuxer::new),
                new Sample("amr/nb.amr", RawMuxer::new),
                new Sample("ogg/opus.opus", sink -> new OggMuxer(sink, ogg.build()), oggScratch),
                new Sample("ogg/vorbis.ogg", sink -> new OggMuxer(sink, ogg.build()), oggScratch),
                new Sample("flac/flac.flac", sink -> new OggMuxer(sink, ogg.build()), oggScratch),
                new Sample("matroska/vp8-alpha.webm", sink -> new OggMuxer(sink, OggMuxerOptions.builder().serial(7)
                        .maxPacketsPerPage(4).skeleton(true).build()), oggScratch),
                new Sample("matroska/h264-opus.mkv", MatroskaMuxer::new, ebmlScratch),
                new Sample("matroska/h264-opus.mkv", sink -> new MatroskaMuxer(sink, MatroskaMuxerOptions.builder()
                        .maxClusterMicros(50_000).encryption(WebmEncryption.builder().keyId(new byte[16]).key(new byte[16])
                                .initializationVector(new byte[8]).build()).build()), ebmlScratch),
                new Sample("matroska/vp9-vorbis.webm", sink -> new MatroskaMuxer(sink,
                        MatroskaMuxerOptions.liveWebm()), ebmlScratch),
                new Sample("matroska/vp8-alpha.webm", sink -> new MatroskaMuxer(sink, MatroskaMuxerOptions.webm()),
                        ebmlScratch),
                new Sample("flac/flac.flac", MatroskaMuxer::new, ebmlScratch),
                new Sample("subtitle/cues.srt", SubRipMuxer::new),
                new Sample("subtitle/cues.vtt", WebVttMuxer::new),
                new Sample("subtitle/cues.ass", AssMuxer::new),
                new Sample("subtitle/cues.ass", sink -> new AssMuxer(sink, AssScriptType.V4)),
                new Sample("subtitle/cues.ttml", TtmlMuxer::new),
                new Sample("mp4/faststart.mp4", Mp4Muxer::new, cenc),
                new Sample("mp4/faststart.mp4", sink -> new Mp4Muxer(sink, progressive.build()), cenc).seekableOnly(),
                new Sample("matroska/h264-opus.mkv", sink -> new Mp4Muxer(sink, Mp4MuxerOptions.builder()
                        .interleaveMicros(40_000).build()), cenc),
                new Sample("matroska/h264-opus.mkv", sink -> new Mp4Muxer(sink, Mp4MuxerOptions.builder()
                        .interleaveMicros(40_000).encryption(CommonEncryption.builder().keyId(new byte[16])
                                .key(new byte[16]).initializationVector(new byte[8]).build()).build()), cenc),
                new Sample("mp4/alac.m4a", sink -> new Mp4Muxer(sink, Mp4MuxerOptions.m4a()), cenc),
                new Sample("mp4/quicktime.mov", sink -> new Mp4Muxer(sink, Mp4MuxerOptions.quickTime()), cenc),
                new Sample("subtitle/cues.vtt", Mp4Muxer::new, cenc),
                new Sample("subtitle/cues.ttml", sink -> new Mp4Muxer(sink, progressive.build()), cenc)
                        .seekableOnly(),
                new Sample("subtitle/cues.vtt", sink -> new Mp4Muxer(sink, progressive.build()), cenc)
                        .seekableOnly(),
                new Sample("matroska/h264-opus.mkv", sink -> new FragmentedMp4Muxer(sink, fragments().build()), cenc),
                new Sample("matroska/h264-opus.mkv", sink -> new FragmentedMp4Muxer(sink, fragments().randomAccessIndex(true)
                        .segmentIndex(FragmentedMp4MuxerOptions.SegmentIndex.SINGLE).build()), cenc),
                new Sample("mp4/faststart.mp4", sink -> new FragmentedMp4Muxer(sink, fragments().encryption(encryption)
                        .segmentIndex(FragmentedMp4MuxerOptions.SegmentIndex.PER_FRAGMENT).build()), cenc),
                new Sample("subtitle/cues.vtt", sink -> new FragmentedMp4Muxer(sink, fragments().build()), cenc),
                new Sample("matroska/h264-opus.mkv", sink -> new FragmentedMp4Muxer(new SegmentsInSink(sink),
                        fragments().build()), cenc).segments(),
                new Sample("adts/aac.aac", sink -> new FragmentedMp4Muxer(new SegmentsInSink(sink),
                        FragmentedMp4MuxerOptions.cmaf().toBuilder().fragmentMicros(40_000).noProducerReferenceTimes()
                                .build()), cenc).segments(),
                new Sample("subtitle/cues.vtt", sink -> new FragmentedMp4Muxer(new SegmentsInSink(sink),
                        fragments().build()), cenc).segments(),
                new Sample("ts/h264-aac.ts", TsMuxer::new, ts),
                new Sample("matroska/h264-opus.mkv", sink -> new TsMuxer(sink, TsMuxerOptions.m2ts().toBuilder()
                        .muxRate(4_000_000).build()), ts),
                new Sample("ts/mpeg4-lpcm.m2ts", TsMuxer::new, ts),
                new Sample("ts/h264-aac.ts", sink -> new TsMuxer(sink, TsMuxerOptions.builder().sampleAes(new byte[16],
                        new byte[16]).build()), Set.of("TsMuxer.packet", "SampleAesEncryptor.nal",
                        "SampleAesEncryptor.subsamples", "CencCipher.block", "CencCipher.chain", "CencCipher.spanCount",
                        "CencCipher.spans")),
                new Sample("ts/h264-aac.ts", sink -> new TsMuxer(new SegmentsInSink(sink), TsMuxerOptions.builder()
                        .segmentMicros(100_000).build()), ts).segments());
    }

    private static FragmentedMp4MuxerOptions.Builder fragments() {
        return FragmentedMp4MuxerOptions.builder().fragmentMicros(40_000).noProducerReferenceTimes();
    }

    @ParameterizedTest(name = "{index} {0}")
    @MethodSource("samples")
    @DisplayName("an interrupted call has no effect: repeated, or with another one in its place")
    void atomic(Sample sample) throws Exception {
        var scenario = scenario(sample);
        if (sample.seekable) {
            InterruptedWriters.assertAtomic(sample.toString(), scenario, true);
        }
        if (sample.stream) {
            InterruptedWriters.assertAtomic(sample.toString(), scenario, false);
        }
    }

    private static InterruptedWriters.Scenario<Muxer> scenario(Sample sample) throws Exception {
        var setup = new ArrayList<Throwing.Consumer<Muxer>>();
        var packets = new ArrayList<Packet>();
        var tracks = new ArrayList<Track>();
        if (sample.sample.equals(EAC3_BLOCKS)) {
            var track = AudioTrack.builder().id(1).codec(Codec.EAC3).timeBase(Rational.timeBaseOf(48_000)).sampleRate(48_000)
                    .layout(ChannelLayout.STEREO).build();
            setup.add(muxer -> muxer.addTrack(track));
            for (var index = 0; index < 10; index++) {
                var frame = new byte[64];
                frame[0] = 0x0B;
                frame[1] = 0x77;
                frame[3] = 31;
                frame[4] = 2 << 1;
                frame[5] = (byte) (16 << 3);
                frame[6] = (byte) index;
                packets.add(new Packet(1, frame, 256L * index, 256L * index, 256, true));
            }
        } else try (var source = MediaSource.of(SAMPLES.resolve(sample.sample)); var demuxer = Containers.openDemuxer(source)) {
            for (var track : demuxer.tracks()) {
                setup.add(muxer -> muxer.addTrack(track));
                tracks.add(track);
            }
            for (var packet = demuxer.read(); packet != null && packets.size() <= PACKETS;
                    packet = demuxer.read()) {
                packets.add(packet);
            }
        }
        if (sample.tags) {
            var tags = MediaTags.builder().set(StandardTag.TITLE, "title").build();
            setup.add(muxer -> {
                if (muxer.supportsTags()) {
                    muxer.setTags(tags);
                }
            });
        }
        var calls = new ArrayList<Throwing.Consumer<Muxer>>();
        for (var packet : packets) {
            calls.add(muxer -> muxer.writePacket(packet));
        }
        var late = calls.removeLast();
        for (var track : tracks) {
            if (track.codec() == Codec.FLAC) {
                // the final configuration of an encoder, written over the first one
                calls.add(muxer -> muxer.updateCodecConfig(track.id(), track.codecConfig().orElseThrow()));
            }
        }
        return new InterruptedWriters.Scenario<>(sample.opener, setup, List.copyOf(calls), late, Muxer::finish, sample.bulk,
                sample.caches, sample.segmented);
    }

    @Test
    @DisplayName("every muxer of the module is written with interrupts")
    void complete() throws Exception {
        var tested = new TreeSet<>(PENDING);
        tested.addAll(ELSEWHERE);
        tested.addAll(PASSING);
        for (var sample : samples().toList()) {
            try (var muxer = sample.opener.open(MediaSink.memory())) {
                tested.add(muxer.getClass().getSimpleName());
            }
        }
        var muxers = new TreeSet<String>();
        for (var type : ReaderStates.implementations(Muxer.class, Muxer.class)) {
            muxers.add(type.getSimpleName());
        }
        assertEquals(muxers, tested, "add a sample for a new muxer, and take a muxer that was moved out of PENDING");
    }
}
