package com.github.auties00.smalt.audio;

import com.github.auties00.smalt.internal.codec.PacketSamples;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.PacketSideData;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks, on 16-bit PCM packets whose timestamps are rounded to milliseconds as Matroska rounds them, with gaps,
 * overlaps within and beyond the rounding, packets without timestamps, discarded packets and discard starts, that a
 * replay of the packet headers records the states a decode from the start records, and that a decoder restarted in a
 * recorded state outputs exactly the samples of that decode from its target on.
 */
@DisplayName("Seek points")
class SeekPointsTest {
    private static final int RATE = 44_100;

    private static AudioTrack track() {
        return AudioTrack.builder().id(1).codec(Codec.PCM_S16LE).timeBase(Rational.timeBaseOf(RATE)).sampleRate(RATE)
                .layout(ChannelLayout.MONO).bitsPerSample(16).build();
    }

    /**
     * Returns packets of varying lengths, timestamped in samples rounded to milliseconds, with gaps, overlaps,
     * untimed packets, discarded packets and discard starts placed by the seed.
     */
    private static List<Packet> packets(long seed) {
        var random = new Random(seed);
        var packets = new ArrayList<Packet>();
        var exact = 0L;
        var value = 0;
        for (var index = 0; index < 1500; index++) {
            var frames = switch (random.nextInt(4)) {
                case 0 -> 1024;
                case 1 -> 1152;
                case 2 -> 576;
                default -> 64 + random.nextInt(2000);
            };
            var data = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN);
            for (var i = 0; i < frames; i++) {
                data.putShort((short) (value++ % 30_000));
            }
            var event = random.nextInt(100);
            if (event < 3) {
                exact += 200 + random.nextInt(20_000);
            } else if (event < 5) {
                exact -= random.nextInt(60);
            } else if (event < 6) {
                exact -= 200 + random.nextInt(3000);
            }
            var millis = Math.round(exact * 1000.0 / RATE);
            var pts = event >= 6 && event < 9 ? Packet.NO_TIMESTAMP : Math.round(millis * RATE / 1000.0);
            var duration = event == 9 ? Packet.UNKNOWN_DURATION : frames;
            var packet = new Packet(1, data.array(), pts, pts, duration, true);
            if (event == 10) {
                packet = packet.withFlags(Set.of(PacketFlag.KEY, PacketFlag.DISCARD));
            } else if (event == 11) {
                packet = packet.withSideData(PacketSideData.builder().discard(random.nextInt(frames), 0).build());
            }
            packets.add(packet);
            exact += frames;
        }
        return packets;
    }

    private static float[] decodeAll(AudioStreamDecoder decoder, List<Packet> packets)
            throws MediaException, InterruptedException {
        for (var packet : packets) {
            decoder.decode(packet);
        }
        decoder.finish();
        var planes = new float[1][decoder.available()];
        decoder.read(planes, 0, planes[0].length);
        return planes[0];
    }

    @ParameterizedTest(name = "seed {0}")
    @ValueSource(longs = {1, 2, 3, 4, 5, 6})
    @DisplayName("a replay of the headers records the states a decode from the start records")
    void replayAgrees(long seed) throws Exception {
        var track = track();
        var packets = packets(seed);
        var decoded = new SeekPoints(1);
        try (var decoder = AudioStreamDecoder.create(track)) {
            decoder.recordInto(decoded, PacketSamples.of(track, RATE));
            decodeAll(decoder, packets);
            assertFalse(decoder.countMismatch());
        }
        assertTrue(decoded.size() > 1000, "points recorded: " + decoded.size());
        var replayed = new SeekPoints(1);
        var replay = new TimelineReplay(track, decoded.get(0), PacketSamples.of(track, RATE), replayed,
                Long.MAX_VALUE);
        for (var packet : packets) {
            assertTrue(replay.advance(packet));
        }
        // the replay, which does not know which packet is the last, records a point before it too
        assertTrue(replayed.size() >= decoded.size() && replayed.size() <= decoded.size() + 1,
                replayed.size() + " points replayed, " + decoded.size() + " decoded");
        for (var index = 0; index < decoded.size(); index++) {
            var expected = decoded.get(index);
            var actual = replayed.get(index);
            assertEquals(expected.timestamp(), actual.timestamp(), "timestamp of point " + index);
            assertEquals(expected.position(), actual.position(), "position of point " + index);
            assertEquals(expected.timeline(), actual.timeline(), "gap decisions of point " + index);
        }
    }

    @ParameterizedTest(name = "seed {0}")
    @ValueSource(longs = {1, 2, 3})
    @DisplayName("a decoder restarted at a point outputs the samples of the decode from the start")
    void restartAgrees(long seed) throws Exception {
        var track = track();
        var packets = packets(seed);
        var points = new SeekPoints(RATE / 4);
        float[] linear;
        try (var decoder = AudioStreamDecoder.create(track)) {
            decoder.recordInto(points, PacketSamples.of(track, RATE));
            linear = decodeAll(decoder, packets);
        }
        var timing = AudioStreamDecoder.calibrate(track, AudioStreamDecoderOptions.defaults(),
                packets.subList(0, AudioStreamDecoder.CALIBRATION_PACKETS), false, null, true);
        assertEquals(AudioStreamDecoder.Timing.COUNTED, timing.points());
        var random = new Random(seed);
        for (var trial = 0; trial < 40; trial++) {
            var index = random.nextInt(points.size());
            var point = points.get(index);
            var target = point.position() + random.nextInt(RATE);
            var micros = Rational.timeBaseOf(RATE).rescale(target, Rational.MICROSECONDS);
            var start = (int) Rational.MICROSECONDS.rescale(micros, Rational.timeBaseOf(RATE));
            var first = 0;
            while (first < packets.size() && !point.matches(packets.get(first), packets.get(first).pts())) {
                first++;
            }
            try (var decoder = AudioStreamDecoder.create(track)) {
                decoder.restartAt(micros, timing, point);
                var tail = decodeAll(decoder, packets.subList(Math.max(0, first - 3), packets.size()));
                assertFalse(decoder.adoptFailed(), "adopted point " + index);
                assertArrayEquals(Arrays.copyOfRange(linear, Math.min(start, linear.length), linear.length), tail,
                        "restart at point " + index + " for sample " + start);
            }
        }
    }
}
