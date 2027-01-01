package com.github.auties00.smalt.harness.join;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioDecoder;
import com.github.auties00.smalt.audio.AudioDecoders;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketSideData;
import com.github.auties00.smalt.track.Rational;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** One audio stream: its packets, its decode from the start, and decodes that start late or lose something. */
final class AudioFaults {
    /** The most packets of a stream a case reads, several seconds of each. */
    private static final int PACKETS = 400;

    /** The unit of the packet timestamps, a second. */
    static final double RATE_UNIT = 1_000_000;

    /**
     * What a decode made of the packets.
     *
     * @param blocks the samples of each packet of the stream by channel, {@code null} for one that was not given
     * @param rejected the packets reported as corrupt
     * @param concealed the samples the decoder said it conceals, by packet, or 0
     */
    record Output(float[][][] blocks, boolean[] rejected, int[] concealed) {
        int frames(int packet) {
            return blocks[packet] == null ? 0 : blocks[packet][0].length;
        }

        boolean finite() {
            for (var block : blocks) {
                if (block != null) {
                    for (var channel : block) {
                        for (var sample : channel) {
                            if (!Float.isFinite(sample)) {
                                return false;
                            }
                        }
                    }
                }
            }
            return true;
        }
    }

    /** What happens at a packet. */
    enum Kind {
        GIVEN, MISSING, CONCEALED
    }

    final AudioStreams.Sound sound;
    final AudioTrack track;
    final List<Packet> packets;
    final Output whole;

    /**
     * The mean square of the difference between the uncut decodes of Smalt and of the outside decoder: what two right
     * decoders differ by where the format leaves them the noise.
     */
    double difference;

    /** What ffmpeg says of the untouched packets, once it was asked. */
    private String usual;

    private AudioFaults(AudioStreams.Sound sound, AudioTrack track, List<Packet> packets) throws Exception {
        this.sound = sound;
        this.track = track;
        this.packets = packets;
        this.whole = decode(packets, all(packets.size()), 0);
    }

    static AudioFaults read(AudioStreams.Sound sound, Path file) throws Exception {
        var packets = new ArrayList<Packet>();
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            var track = (AudioTrack) demuxer.tracks().stream().filter(AudioTrack.class::isInstance).findFirst()
                    .orElseThrow();
            var clock = Rational.timeBaseOf((int) RATE_UNIT);
            for (var packet = demuxer.read(); packet != null && packets.size() < PACKETS; packet = demuxer.read()) {
                if (packet.trackId() == track.id()) {
                    var pts = track.timeBase().rescale(packet.pts(), clock);
                    packets.add(new Packet(1, packet.data(), pts, pts, Packet.UNKNOWN_DURATION, true));
                }
            }
            return new AudioFaults(sound, track.toBuilder().id(1).timeBase(clock).duration(0).skipSamples(0).build(),
                    List.copyOf(packets));
        }
    }

    /** Returns the packets the outside decoder gets when one is lost: without it, or with what has it concealed. */
    List<Packet> lost(int index) {
        var left = new ArrayList<>(packets);
        if (sound.loss() == null) {
            left.remove(index);
        } else {
            left.set(index, packets.get(index).withData(sound.loss().apply(packets.get(index).data())));
        }
        return left;
    }

    static Kind[] all(int count) {
        var kinds = new Kind[count];
        Arrays.fill(kinds, Kind.GIVEN);
        return kinds;
    }

    /** Decodes packets from an index on with the decoder a caller gets from the registry. */
    Output decode(List<Packet> given, Kind[] kinds, int from) throws Exception {
        var blocks = new float[given.size()][][];
        var rejected = new boolean[given.size()];
        var concealed = new int[given.size()];
        try (var decoder = AudioDecoders.create(track)) {
            for (var i = from; i < given.size(); i++) {
                if (kinds[i] == Kind.MISSING) {
                    continue;
                }
                var out = new ArrayList<float[][]>();
                try {
                    if (kinds[i] == Kind.CONCEALED) {
                        concealed[i] = decoder.conceal(whole.frames(i));
                    } else {
                        decoder.decode(given.get(i));
                    }
                    drain(decoder, out);
                } catch (MediaException.Malformed corrupt) {
                    rejected[i] = true;
                }
                blocks[i] = join(out);
            }
            decoder.finish();
            var last = new ArrayList<float[][]>();
            last.add(blocks[given.size() - 1]);
            drain(decoder, last);
            blocks[given.size() - 1] = join(last);
        }
        return new Output(blocks, rejected, concealed);
    }

    private static void drain(AudioDecoder decoder, List<float[][]> out) throws Exception {
        for (var block = decoder.poll(); block != null; block = decoder.poll()) {
            out.add(copy(block));
        }
    }

    private static float[][] copy(AudioBuffer block) {
        return Arrays.stream(block.planes()).map(plane -> Arrays.copyOf(plane, block.frames())).toArray(float[][]::new);
    }

    /** Joins the blocks of a packet; no block is one channel without samples. */
    private static float[][] join(List<float[][]> blocks) {
        var filled = blocks.stream().filter(block -> block != null && block[0].length > 0).toList();
        if (filled.isEmpty()) {
            return new float[1][0];
        }
        var channels = new float[filled.getFirst().length][filled.stream().mapToInt(block -> block[0].length).sum()];
        var position = 0;
        for (var block : filled) {
            if (block.length != channels.length) {
                throw new IllegalStateException("the number of channels changed");
            }
            for (var channel = 0; channel < channels.length; channel++) {
                System.arraycopy(block[channel], 0, channels[channel], position, block[channel].length);
            }
            position += block[0].length;
        }
        return channels;
    }

    boolean same(Output output, int packet) {
        return output.blocks()[packet] != null && Arrays.deepEquals(output.blocks()[packet], whole.blocks()[packet]);
    }

    /** Returns the samples of the packets from an index on, one channel after the other. */
    static float[][] tail(Output output, int from) {
        return join(Arrays.asList(output.blocks()).subList(from, output.blocks().length));
    }

    /** Writes packets into a container, from time zero on. */
    private Path write(List<Packet> list) throws Exception {
        var file = Files.createTempFile(Scratch.directory("harness-join"), "sound-", "." + sound.extension());
        var start = list.getFirst().pts();
        try (var sink = MediaSink.of(file); var muxer = Containers.openMuxer(sound.extension().equals("mka")
                ? ContainerFormat.MATROSKA : ContainerFormat.MP4, sink)) {
            muxer.addTrack(track);
            for (var packet : list) {
                muxer.writePacket(packet.withTiming(packet.pts() - start, packet.dts() - start, packet.duration())
                        .withSideData(PacketSideData.NONE));
            }
            muxer.finish();
            sink.finish();
        }
        return file;
    }

    /** Returns what the outside decoder makes of packets, by channel. */
    float[][] judge(CaseRun run, List<Packet> list) throws Exception {
        var file = write(list);
        try {
            var bytes = run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-c:a", sound.decoder(), "-i", file.toString(),
                    "-max_error_rate", "1", "-f", "f32le", "-");
            var samples = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
            var channels = new float[channels()][samples.remaining() / channels()];
            for (var i = 0; i < channels[0].length; i++) {
                for (var channel : channels) {
                    channel[i] = samples.get();
                }
            }
            return channels;
        } finally {
            Files.deleteIfExists(file);
        }
    }

    /** Returns what ffmpeg complains about in packets but not in the untouched ones; empty if it sees nothing wrong. */
    String complaints(List<Packet> list) throws Exception {
        if (usual == null) {
            usual = allComplaints(packets);
        }
        return VideoJudges.without(allComplaints(list), usual);
    }

    private String allComplaints(List<Packet> list) throws Exception {
        var file = write(list);
        try {
            var result = Oracle.execute(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), null, List.of("-v", "error",
                    "-err_detect", "+crccheck+bitstream+buffer", "-c:a", sound.decoder(), "-i", file.toString(),
                    "-max_error_rate", "1", "-f", "null", "-"));
            return VideoJudges.complaints(result, sound.decoder() + "|aist#");
        } finally {
            Files.deleteIfExists(file);
        }
    }

    int channels() {
        return Arrays.stream(whole.blocks()).filter(block -> block[0].length > 0).findFirst().orElseThrow().length;
    }
}
