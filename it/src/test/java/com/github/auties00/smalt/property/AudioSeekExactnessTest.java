package com.github.auties00.smalt.property;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.audio.AudioReaderOptions;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.aac.AacEncoder;
import com.github.auties00.smalt.audio.aac.AacEncoderOptions;
import com.github.auties00.smalt.audio.aac.AacProfile;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.TrackKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Checks that {@link AudioReader#seek(long)} returns exactly the samples a decode from the start returns from the
 * target on, sample for sample, for audio whose container timestamps are coarser than a sample (Matroska and WebM at
 * the default millisecond scale, laced blocks included), across gaps, overlaps and corrupt packets, after earlier
 * seeks and reads, and from a stream read once; and for the tracks that restart at the start of the track (HE-AAC,
 * AAC with noise substitution, USAC).
 */
@DisplayName("Audio seeking against a linear decode")
class AudioSeekExactnessTest {
    /**
     * Music-like content with transients, so that Vorbis and AAC switch to short blocks.
     */
    private static final String SIGNAL = "aevalsrc=0.25*sin(2*PI*440*t)+0.15*sin(2*PI*3100*t)*gt(mod(t\\,0.37)\\,0.3)"
            + "+0.05*random(1):s=44100:d=12";

    static Stream<Arguments> files() throws Exception {
        var aac = Fixtures.ffmpeg("mka", List.of("-f", "lavfi", "-i", SIGNAL), List.of("-ac", "2", "-c:a", "aac",
                "-aac_pns", "0", "-b:a", "128k"));
        var mp3 = Fixtures.ffmpeg("mka", List.of("-f", "lavfi", "-i", SIGNAL), List.of("-ac", "2", "-c:a",
                "libmp3lame", "-b:a", "96k"));
        var vorbis = Fixtures.ffmpeg("webm", List.of("-f", "lavfi", "-i", SIGNAL), List.of("-ac", "2", "-c:a",
                "libvorbis", "-q:a", "3"));
        var mp3Bytes = Files.readAllBytes(mp3);
        var aacBytes = Files.readAllBytes(aac);
        var vorbisBytes = Files.readAllBytes(vorbis);
        return Stream.of(
                Arguments.of("aac mka", aacBytes),
                Arguments.of("mp3 mka", mp3Bytes),
                Arguments.of("vorbis webm", vorbisBytes),
                // low bitrates, whose bit reservoir reaches back many frames
                Arguments.of("mp3 mka at 8 kbit/s and 8 kHz", Files.readAllBytes(Fixtures.ffmpeg("mka", List.of("-f",
                        "lavfi", "-i", SIGNAL), List.of("-ac", "1", "-ar", "8000", "-c:a", "libmp3lame", "-b:a",
                        "8k")))),
                Arguments.of("mp3 mka at 8 kbit/s and 24 kHz", Files.readAllBytes(Fixtures.ffmpeg("mka", List.of("-f",
                        "lavfi", "-i", SIGNAL), List.of("-ac", "1", "-ar", "24000", "-c:a", "libmp3lame", "-b:a",
                        "8k")))),
                // a gap after packet 150 that the decode fills with silence, as the reverted snapping got wrong
                Arguments.of("mp3 mka with a gap", remux(mp3Bytes, shift(150, 1234))),
                Arguments.of("aac mka with a gap", remux(aacBytes, shift(150, 2500))),
                Arguments.of("vorbis webm with a gap", remux(vorbisBytes, shift(200, 3001))),
                // an overlap within the rounding of the timestamps, then one beyond it
                Arguments.of("mp3 mka with overlaps", remux(remux(mp3Bytes, shift(100, -60)), shift(250, -700))),
                Arguments.of("vorbis webm with overlaps", remux(remux(vorbisBytes, shift(120, -70)), shift(300,
                        -900))),
                // corrupt packets, which the decode fills with silence measured by the timestamps
                Arguments.of("mp3 mka with corrupt packets", remux(mp3Bytes, corrupt(90, 91, 200))),
                Arguments.of("vorbis webm with corrupt packets", remux(vorbisBytes, corrupt(90, 200))),
                Arguments.of("aac mka with corrupt packets", remux(aacBytes, corrupt(90, 200))),
                Arguments.of("flac mka", Files.readAllBytes(Fixtures.ffmpeg("mka", List.of("-f", "lavfi", "-i",
                        SIGNAL), List.of("-ac", "2", "-c:a", "flac")))),
                Arguments.of("pcm mka with a gap", remux(Files.readAllBytes(Fixtures.ffmpeg("mka", List.of("-f",
                        "lavfi", "-i", SIGNAL), List.of("-ac", "2", "-c:a", "pcm_s16le"))), shift(40, 777))),
                Arguments.of("he-aac mka", heAacMatroska()),
                // spectral band replication and parametric stereo keep state from the start of the stream
                Arguments.of("he-aac mp4", heAacMp4(AacProfile.HE)),
                Arguments.of("he-aac v2 mp4", heAacMp4(AacProfile.HE_V2)),
                // a timestamp that the first packets do not show off: one sample's duration 24 short of its samples
                Arguments.of("aac mp4 with a late irregular delta", remux(Files.readAllBytes(Fixtures.ffmpeg("m4a",
                        List.of("-f", "lavfi", "-i", SIGNAL), List.of("-ac", "2", "-c:a", "aac", "-aac_pns", "0",
                                "-b:a", "128k"))), shift(200, -24), ContainerFormat.MP4)),
                // gaps of one sample, which a decode from the start fills once packets were seen to join exactly
                Arguments.of("aac mp4 with one-sample gaps", remux(Files.readAllBytes(Fixtures.ffmpeg("m4a",
                        List.of("-f", "lavfi", "-i", SIGNAL), List.of("-ac", "2", "-c:a", "aac", "-aac_pns", "0",
                                "-b:a", "128k"))), gaps(100, 3), ContainerFormat.MP4)),
                Arguments.of("aac ts at 48 kHz with a late irregular timestamp", remux(Files.readAllBytes(
                        Fixtures.ffmpeg("m4a", List.of("-f", "lavfi", "-i", SIGNAL), List.of("-ac", "2", "-ar",
                                "48000", "-c:a", "aac", "-aac_pns", "0", "-b:a", "128k"))), shift(300, -24),
                        ContainerFormat.MPEG_TS)),
                Arguments.of("opus mp4 with a late irregular delta", remux(Files.readAllBytes(Fixtures.ffmpeg("mp4",
                        List.of("-f", "lavfi", "-i", SIGNAL), List.of("-ac", "2", "-c:a", "libopus"))),
                        shift(200, -24), ContainerFormat.MP4)),
                Arguments.of("aac mka with noise substitution", Files.readAllBytes(Fixtures.ffmpeg("mka", List.of("-f",
                        "lavfi", "-i", SIGNAL), List.of("-ac", "2", "-c:a", "aac", "-aac_pns", "1", "-b:a", "64k")))),
                Arguments.of("usac mp4", usacMp4()));
    }

    static Stream<Arguments> laced() throws Exception {
        Oracle.assume(Oracle.Tool.MKVMERGE);
        var out = new ArrayList<Arguments>();
        for (var codec : List.of(List.of("libmp3lame", "mp3"), List.of("aac", "m4a"), List.of("libvorbis", "ogg"))) {
            var input = Fixtures.ffmpeg(codec.get(1), List.of("-f", "lavfi", "-i", SIGNAL), List.of("-ac", "2",
                    "-c:a", codec.get(0)));
            var output = Scratch.directory("audio-seek").resolve("laced-" + codec.get(1) + ".mka");
            Oracle.run(Oracle.Tool.MKVMERGE, Duration.ofMinutes(1), List.of("-q", "--timestamp-scale", "1000000",
                    "-o", output.toString(), input.toString()));
            out.add(Arguments.of("laced " + codec.get(0), Files.readAllBytes(output)));
        }
        return out.stream();
    }

    /**
     * The tracks whose seeks decode from the start of the track.
     */
    private static final List<String> RESTARTS_AT_START = List.of("he-aac", "aac mka with noise", "usac",
            // a later seek checks the timestamps from where the first one stopped, behind what the stream holds
            "opus mp4 with a late");

    private static final long[] TARGETS = {0, 21, 333_333, 1_000_000, 2_718_281, 3_300_000, 3_455_000, 3_480_000,
            4_500_000, 5_990_000, 7_001_000, 9_000_000, 11_500_000};

    @ParameterizedTest(name = "{0}")
    @MethodSource("files")
    @DisplayName("seeks of fresh readers return the samples of a linear decode")
    void fresh(String name, byte[] bytes) throws Exception {
        var linear = decodeAll(bytes, AudioReaderOptions.defaults());
        for (var micros : TARGETS) {
            try (var reader = AudioReader.open(MediaSource.of(bytes))) {
                reader.seek(micros);
                assertTail(name + " at " + micros, linear, micros, reader);
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("laced")
    @DisplayName("seeks in laced blocks return the samples of a linear decode")
    void lacedBlocks(String name, byte[] bytes) throws Exception {
        fresh(name, bytes);
        reused(name, bytes);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("files")
    @DisplayName("seeks of one reader, back and forth with reads between, return the samples of a linear decode")
    void reused(String name, byte[] bytes) throws Exception {
        var linear = decodeAll(bytes, AudioReaderOptions.defaults());
        var random = new Random(name.hashCode());
        try (var reader = AudioReader.open(MediaSource.of(bytes))) {
            // a linear read first records the states a restart takes
            for (var i = 0; i < 40; i++) {
                reader.read();
            }
            for (var round = 0; round < 24; round++) {
                var micros = TARGETS[random.nextInt(TARGETS.length)] + random.nextInt(200_000);
                reader.seek(micros);
                var rate = reader.sampleRate();
                var start = (int) Math.min(linear[0].length, Rational.MICROSECONDS.rescale(micros,
                        Rational.timeBaseOf(rate)));
                var frames = 0;
                for (var reads = random.nextInt(30); reads >= 0; reads--) {
                    var block = reader.read();
                    if (block == null) {
                        break;
                    }
                    for (var channel = 0; channel < linear.length; channel++) {
                        for (var i = 0; i < block.frames(); i++) {
                            if (start + frames + i >= linear[channel].length
                                    || Float.floatToRawIntBits(block.plane(channel)[i])
                                    != Float.floatToRawIntBits(linear[channel][start + frames + i])) {
                                fail(name + ": sample " + (start + frames + i) + " of channel " + channel
                                        + " after a seek to " + micros + " in round " + round);
                            }
                        }
                    }
                    frames += block.frames();
                }
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("files")
    @DisplayName("seeks with a resampled output return the samples of a linear decode")
    void resampled(String name, byte[] bytes) throws Exception {
        var options = AudioReaderOptions.builder().sampleRate(48_000).build();
        var linear = decodeAll(bytes, options);
        for (var micros : new long[]{1_000_000, 3_455_000, 9_000_000}) {
            try (var reader = AudioReader.open(MediaSource.of(bytes), options)) {
                reader.seek(micros);
                assertTail(name + " resampled at " + micros, linear, micros, reader);
            }
        }
    }

    @Nested
    @DisplayName("from a stream read once")
    class Streamed {
        @ParameterizedTest(name = "{0}")
        @MethodSource("com.github.auties00.smalt.property.AudioSeekExactnessTest#files")
        @DisplayName("seeks forward exactly and refuses what it cannot reach, never returning other samples")
        void forward(String name, byte[] bytes) throws Exception {
            var linear = decodeAll(bytes, AudioReaderOptions.defaults());
            try (var reader = AudioReader.open(MediaSource.of(new ByteArrayInputStream(bytes), -1))) {
                for (var i = 0; i < 30; i++) {
                    reader.read();
                }
                if (!reader.isSeekable()) {
                    // a transport stream of unknown size cannot seek
                    assertThrows(UnsupportedOperationException.class, () -> reader.seek(3_455_000));
                    return;
                }
                for (var micros : new long[]{3_455_000, 7_001_000, 9_000_000}) {
                    try {
                        reader.seek(micros);
                    } catch (MediaException.Unsupported refused) {
                        // only a track that restarts at its start needs bytes the stream released for a forward seek
                        assertTrue(RESTARTS_AT_START.stream().anyMatch(name::startsWith), name + ": forward seek to "
                                + micros + " refused");
                        assertThrows(IllegalStateException.class, reader::read);
                        return;
                    }
                    assertPrefix(name + " streamed at " + micros, linear, micros, reader);
                }
                try {
                    reader.seek(1_000_000);
                    assertPrefix(name + " streamed back to 1000000", linear, 1_000_000, reader);
                } catch (MediaException.Unsupported refused) {
                    assertThrows(IllegalStateException.class, reader::read);
                }
            }
        }
    }

    private static void assertTail(String what, float[][] linear, long micros, AudioReader reader) throws Exception {
        var rate = reader.sampleRate();
        var start = (int) Math.min(linear[0].length, Rational.MICROSECONDS.rescale(micros, Rational.timeBaseOf(rate)));
        var tail = drain(reader);
        assertEquals(linear[0].length - start, tail[0].length, what + ": sample count");
        for (var channel = 0; channel < linear.length; channel++) {
            for (var i = 0; i < tail[channel].length; i++) {
                if (Float.floatToRawIntBits(tail[channel][i]) != Float.floatToRawIntBits(linear[channel][start + i])) {
                    fail(what + ": first difference at sample " + (start + i) + " of channel " + channel
                            + lag(linear[channel], start + i, tail[channel], i));
                }
            }
        }
    }

    /**
     * Describes the shift that best aligns the output after a seek with the linear decode, for a failure message.
     */
    private static String lag(float[] linear, int at, float[] tail, int from) {
        var best = 0;
        var bestError = Double.MAX_VALUE;
        var length = Math.min(4096, tail.length - from);
        for (var shift = -3000; shift <= 3000; shift++) {
            var error = 0.0;
            for (var i = 0; i < length; i += 7) {
                var index = at + shift + i;
                var expected = index >= 0 && index < linear.length ? linear[index] : 0;
                error += Math.abs(expected - tail[from + i]);
            }
            if (error < bestError) {
                bestError = error;
                best = shift;
            }
        }
        var max = 0.0;
        for (var i = 0; i < length && at + i < linear.length; i++) {
            max = Math.max(max, Math.abs(linear[at + i] - tail[from + i]));
        }
        return " (best alignment at a shift of " + best + " samples, error " + bestError + "; max difference unshifted "
                + max + ")";
    }

    private static void assertPrefix(String what, float[][] linear, long micros, AudioReader reader)
            throws Exception {
        var rate = reader.sampleRate();
        var start = (int) Math.min(linear[0].length, Rational.MICROSECONDS.rescale(micros, Rational.timeBaseOf(rate)));
        var frames = 0;
        for (var reads = 0; reads < 20; reads++) {
            var block = reader.read();
            if (block == null) {
                assertEquals(linear[0].length, start + frames, what + ": end");
                return;
            }
            for (var channel = 0; channel < linear.length; channel++) {
                for (var i = 0; i < block.frames(); i++) {
                    if (Float.floatToRawIntBits(block.plane(channel)[i])
                            != Float.floatToRawIntBits(linear[channel][start + frames + i])) {
                        fail(what + ": first difference at sample " + (start + frames + i));
                    }
                }
            }
            frames += block.frames();
        }
    }

    private static float[][] decodeAll(byte[] bytes, AudioReaderOptions options) throws Exception {
        try (var reader = AudioReader.open(MediaSource.of(bytes), options)) {
            return drain(reader);
        }
    }

    private static float[][] drain(AudioReader reader) throws Exception {
        var planes = new float[reader.layout().channels()][1 << 16];
        var count = 0;
        for (var block = reader.read(); block != null; block = reader.read()) {
            if (count + block.frames() > planes[0].length) {
                for (var channel = 0; channel < planes.length; channel++) {
                    planes[channel] = Arrays.copyOf(planes[channel], Math.max(2 * planes[channel].length,
                            count + block.frames()));
                }
            }
            for (var channel = 0; channel < planes.length; channel++) {
                System.arraycopy(block.plane(channel), 0, planes[channel], count, block.frames());
            }
            count += block.frames();
        }
        for (var channel = 0; channel < planes.length; channel++) {
            planes[channel] = Arrays.copyOf(planes[channel], count);
        }
        return planes;
    }

    /**
     * Returns a rewrite that opens a gap of one sample before every so many packets from an index on.
     */
    private static Rewrite gaps(int from, int every) {
        return (index, packet, track) -> index < from ? packet : shift(from, (index - from) / every + 1)
                .apply(index, packet, track);
    }

    /**
     * Returns a rewrite that moves the timestamps of the packets from an index on by a number of samples.
     */
    private static Rewrite shift(int from, long samples) {
        return (index, packet, track) -> {
            if (index < from || packet.pts() == Packet.NO_TIMESTAMP) {
                return packet;
            }
            var offset = Rational.timeBaseOf(track.sampleRate()).rescale(samples, track.timeBase());
            return packet.withTiming(packet.pts() + offset, packet.dts() == Packet.NO_TIMESTAMP ? Packet.NO_TIMESTAMP
                    : packet.dts() + offset, packet.duration());
        };
    }

    /**
     * Returns a rewrite that corrupts the packets of some indexes: the first bytes of an MP3 or Vorbis packet, which
     * its decoder rejects, and the body of any other.
     */
    private static Rewrite corrupt(int... indexes) {
        return (index, packet, track) -> {
            if (Arrays.stream(indexes).noneMatch(candidate -> candidate == index)) {
                return packet;
            }
            var data = packet.data().clone();
            switch (track.codec()) {
                case MP3 -> {
                    data[0] = 0;
                    data[1] = 0;
                }
                case VORBIS -> data[0] = (byte) 0xFE;
                default -> {
                    for (var i = 0; i < data.length; i++) {
                        data[i] = (byte) (0xA5 ^ i * 31);
                    }
                }
            }
            return packet.withData(data);
        };
    }

    @FunctionalInterface
    private interface Rewrite {
        Packet apply(int index, Packet packet, AudioTrack track);
    }

    /**
     * Rewrites the audio track of a file into Matroska, through Smalt's muxer, at the default millisecond scale.
     */
    private static byte[] remux(byte[] bytes, Rewrite rewrite) throws Exception {
        return remux(bytes, rewrite, ContainerFormat.MATROSKA);
    }

    /**
     * Rewrites the audio track of a file into a container through Smalt's muxer.
     */
    private static byte[] remux(byte[] bytes, Rewrite rewrite, ContainerFormat format) throws Exception {
        var sink = MediaSink.memory();
        try (var demuxer = Containers.openDemuxer(MediaSource.of(bytes))) {
            var track = (AudioTrack) demuxer.tracks().stream().filter(t -> t.kind() == TrackKind.AUDIO).findFirst()
                    .orElseThrow();
            try (var muxer = Containers.openMuxer(format, sink)) {
                muxer.addTrack(track);
                var index = 0;
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    if (packet.trackId() == track.id()) {
                        muxer.writePacket(rewrite.apply(index++, packet, track));
                    }
                }
                muxer.finish();
            }
        }
        return sink.toByteArray();
    }

    private record Encoded(byte[] config, List<Packet> packets) {
    }

    private static Encoded encode(AacEncoderOptions options, int rate, double seconds) throws Exception {
        var packets = new ArrayList<Packet>();
        try (var encoder = new AacEncoder(options)) {
            var random = new Random(5);
            var block = 4800;
            for (var start = 0; start < rate * seconds; start += block) {
                var left = new float[block];
                var right = new float[block];
                for (var i = 0; i < block; i++) {
                    var t = (double) (start + i) / rate;
                    left[i] = (float) (0.3 * Math.sin(2 * Math.PI * 440 * t) + 0.04 * random.nextGaussian());
                    right[i] = (float) (0.3 * Math.sin(2 * Math.PI * 1500 * t) + 0.04 * random.nextGaussian());
                }
                Codecs.encode(encoder, new AudioBuffer(ChannelLayout.STEREO, rate, new float[][]{left, right}, block),
                        packets::add);
            }
            Codecs.finish(encoder, packets::add);
            return new Encoded(encoder.codecConfig().orElseThrow(), packets);
        }
    }

    private static byte[] heAacMatroska() throws Exception {
        var rate = 44_100;
        var encoded = encode(AacEncoderOptions.builder().profile(AacProfile.HE).format(rate, ChannelLayout.STEREO)
                .bitrate(48_000).build(), rate, 12);
        var track = AudioTrack.builder().id(1).codec(Codec.AAC).timeBase(Rational.timeBaseOf(rate)).sampleRate(rate)
                .layout(ChannelLayout.STEREO).codecConfig(encoded.config()).build();
        var sink = MediaSink.memory();
        try (var muxer = new MatroskaMuxer(sink)) {
            muxer.addTrack(track);
            for (var packet : encoded.packets()) {
                muxer.writePacket(packet.withTrackId(1));
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }

    private static byte[] heAacMp4(AacProfile profile) throws Exception {
        var rate = 44_100;
        var encoded = encode(AacEncoderOptions.builder().profile(profile).format(rate, ChannelLayout.STEREO)
                .bitrate(48_000).build(), rate, 12);
        var track = AudioTrack.builder().id(1).codec(Codec.AAC).timeBase(Rational.timeBaseOf(rate)).sampleRate(rate)
                .layout(ChannelLayout.STEREO).codecConfig(encoded.config()).build();
        var sink = MediaSink.memory();
        try (var muxer = new Mp4Muxer(sink)) {
            muxer.addTrack(track);
            for (var packet : encoded.packets()) {
                muxer.writePacket(packet.withTrackId(1));
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }

    private static byte[] usacMp4() throws Exception {
        var rate = 48_000;
        var encoded = encode(AacEncoderOptions.builder().profile(AacProfile.USAC).format(rate, ChannelLayout.STEREO)
                .bitrate(64_000).noiseSubstitution(true).build(), rate, 12);
        var track = AudioTrack.builder().id(1).codec(Codec.AAC).timeBase(Rational.timeBaseOf(rate)).sampleRate(rate)
                .layout(ChannelLayout.STEREO).codecConfig(encoded.config()).build();
        var sink = MediaSink.memory();
        try (var muxer = new Mp4Muxer(sink)) {
            muxer.addTrack(track);
            for (var packet : encoded.packets()) {
                muxer.writePacket(packet.withTrackId(1));
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }
}
