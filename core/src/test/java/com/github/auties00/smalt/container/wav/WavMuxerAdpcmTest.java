package com.github.auties00.smalt.container.wav;

import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.audio.AudioPipeline;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the reading of the ADPCM and telephony formats by {@link WavDemuxer}: its handling of truncated data,
 * {@code fact} counts, seeking and malformed formats, over files the test assembles itself.
 */
@DisplayName("WavDemuxer ADPCM and telephony formats")
class WavMuxerAdpcmTest {
    private static final Path SAMPLES = Path.of("src", "test", "resources", "samples", "wav");

    static Supplier<byte[]> sample(String name) {
        return () -> {
            try {
                return Files.readAllBytes(SAMPLES.resolve(name));
            } catch (IOException exception) {
                throw new UncheckedIOException(exception);
            }
        };
    }

    /** A track and its packets, as a demuxer returns them. */
    record Read(AudioTrack track, List<Packet> packets) {
    }

    static Read demux(byte[] file) throws IOException, InterruptedException {
        try (var demuxer = new WavDemuxer(MediaSource.of(file))) {
            var track = (AudioTrack) demuxer.tracks().getFirst();
            return new Read(track, AudioPipeline.packets(demuxer, track.id()));
        }
    }

    static byte[] chunk(byte[] wav, String id) {
        return WavMuxerCodedTest.chunks(wav).get(id);
    }

    static ByteBuffer le(byte[] bytes) {
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    static long fact(byte[] wav) {
        return le(chunk(wav, "fact")).getInt(0) & 0xFFFFFFFFL;
    }

    static byte[] concatenate(List<Packet> packets) {
        var out = new ByteArrayOutputStream();
        packets.forEach(packet -> out.writeBytes(packet.data()));
        return out.toByteArray();
    }

    /** Returns the average byte rate the Microsoft structures define for a format, from its other fields. */
    static long byteRate(byte[] format) {
        var fields = le(format);
        var tag = fields.getShort(0) & 0xFFFF;
        var rate = fields.getInt(4);
        var blockAlign = fields.getShort(12) & 0xFFFF;
        return switch (tag) {
            // nSamplesPerSec * nBlockAlign / wSamplesPerBlock
            case 0x0011, 0x0002, 0x0031 -> (long) rate * blockAlign / (fields.getShort(18) & 0xFFFF);
            case 0x028F -> rate / 2;
            default -> (long) rate * (fields.getShort(14) & 0xFFFF) / 8;
        };
    }

    /** Assembles a little-endian WAVE file with a plain {@code WAVEFORMATEX}, an optional {@code fact} and data. */
    static byte[] wave(int tag, int channels, int rate, long byteRate, int blockAlign, int bits, byte[] extra, long fact,
                       byte[] data, boolean streaming) {
        var format = ByteBuffer.allocate(18 + extra.length).order(ByteOrder.LITTLE_ENDIAN).putShort((short) tag)
                .putShort((short) channels).putInt(rate).putInt((int) byteRate).putShort((short) blockAlign)
                .putShort((short) bits).putShort((short) extra.length).put(extra).array();
        var body = new ByteArrayOutputStream();
        body.writeBytes("WAVE".getBytes());
        writeChunk(body, "fmt ", format, format.length);
        if (fact >= 0) {
            writeChunk(body, "fact", le(new byte[4]).putInt((int) fact).array(), 4);
        }
        writeChunk(body, "data", data, streaming ? 0xFFFFFFFFL : data.length);
        var out = new ByteArrayOutputStream();
        out.writeBytes("RIFF".getBytes());
        out.writeBytes(le(new byte[4]).putInt(streaming ? -1 : body.size()).array());
        out.writeBytes(body.toByteArray());
        return out.toByteArray();
    }

    private static void writeChunk(ByteArrayOutputStream out, String id, byte[] body, long size) {
        out.writeBytes(id.getBytes());
        out.writeBytes(le(new byte[4]).putInt((int) size).array());
        out.writeBytes(body);
        if ((body.length & 1) != 0) {
            out.write(0);
        }
    }

    static AudioTrack track(Codec codec, int rate, int channels, int bits) {
        return AudioTrack.builder().id(1).codec(codec).timeBase(Rational.timeBaseOf(rate)).sampleRate(rate)
                .layout(ChannelLayout.defaultFor(channels)).bitsPerSample(bits).build();
    }

    static Packet packet(byte[] data, long pts, long duration) {
        return new Packet(1, data, pts, pts, duration, true);
    }

    static byte[] random(long seed, int length) {
        var bytes = new byte[length];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    /** Returns IMA ADPCM blocks with valid headers (sample, step index 0 to 88, zero byte) and random codes. */
    static byte[] imaBlock(long seed, int bytes, int channels) {
        var block = random(seed, bytes);
        for (var channel = 0; channel < channels; channel++) {
            block[channel * 4 + 2] = (byte) Math.floorMod(block[channel * 4 + 2], 89);
            block[channel * 4 + 3] = 0;
        }
        return block;
    }

    @Nested
    @DisplayName("reading")
    class Reading {
        @Test
        @DisplayName("ends the stream at the fact count, cutting the last packet")
        void factCount() throws IOException, InterruptedException {
            var data = new byte[3 * 36];
            for (var block = 0; block < 3; block++) {
                System.arraycopy(imaBlock(block, 36, 1), 0, data, block * 36, 36);
            }
            var cut = demux(wave(0x11, 1, 8000, 4000, 36, 4, new byte[]{65, 0}, 100, data, false));
            assertEquals(100, cut.track().duration());
            assertEquals(List.of(65L, 35L), cut.packets().stream().map(Packet::duration).toList(),
                    "the third block lies past the fact count");
            var longer = demux(wave(0x11, 1, 8000, 4000, 36, 4, new byte[]{65, 0}, 1000, data, false));
            assertEquals(195, longer.track().duration(), "a fact count past the data is ignored");
            assertEquals(3, longer.packets().size());
            var none = demux(wave(0x11, 1, 8000, 4000, 36, 4, new byte[]{65, 0}, -1, data, false));
            assertEquals(195, none.track().duration());
        }

        @Test
        @DisplayName("keeps the decodable part of a truncated last block")
        void truncatedBlock() throws IOException, InterruptedException {
            // two 72-byte stereo blocks, then 8 header bytes, a group of each channel and 5 more bytes
            var data = new byte[72 * 2 + 8 + 8 + 5];
            System.arraycopy(imaBlock(1, 72, 2), 0, data, 0, 72);
            System.arraycopy(imaBlock(2, 72, 2), 0, data, 72, 72);
            System.arraycopy(imaBlock(3, 21, 2), 0, data, 144, 21);
            var read = demux(wave(0x11, 2, 8000, 8000, 72, 4, new byte[]{65, 0}, -1, data, false));
            assertEquals(3, read.packets().size());
            assertArrayEquals(Arrays.copyOfRange(data, 144, 160), read.packets().getLast().data());
            assertEquals(9, read.packets().getLast().duration(), "the first sample and one group of eight");
            assertEquals(65 + 65 + 9, read.track().duration());
            // a truncated block shorter than its header codes nothing
            var headerOnly = demux(wave(0x11, 2, 8000, 8000, 72, 4, new byte[]{65, 0}, -1,
                    Arrays.copyOf(data, 72 + 7), false));
            assertEquals(1, headerOnly.packets().size());
            // Microsoft ADPCM: 7 header bytes per channel, then nibbles of whole samples of the three channels, so
            // 12 of the 13 code bytes (eight samples per channel)
            var ms = random(4, 21 + 13);
            var msRead = demux(wave(0x02, 3, 8000, 8000, 63, 4, new byte[0], -1, ms, false));
            assertEquals(1, msRead.packets().size());
            assertEquals(21 + 12, msRead.packets().getFirst().size());
            assertEquals(2 + 8, msRead.packets().getFirst().duration());
        }

        @Test
        @DisplayName("seeks to the block holding the target")
        void seekBlocks() throws IOException, InterruptedException {
            var data = new byte[5 * 36];
            for (var block = 0; block < 5; block++) {
                System.arraycopy(imaBlock(block, 36, 1), 0, data, block * 36, 36);
            }
            var file = wave(0x11, 1, 8000, 4000, 36, 4, new byte[]{65, 0}, -1, data, false);
            try (var demuxer = new WavDemuxer(MediaSource.of(file))) {
                assertTrue(demuxer.isSeekable());
                demuxer.seek(140 * 125L);
                var packet = demuxer.read();
                assertEquals(130, packet.pts());
                assertArrayEquals(Arrays.copyOfRange(data, 72, 108), packet.data());
                demuxer.seek(-5);
                assertEquals(0, demuxer.read().pts());
                demuxer.seek(10_000_000);
                assertNull(demuxer.read());
            }
        }

        @Test
        @DisplayName("reads a code stream whose data size is unknown to the end of the file")
        void streamingData() throws IOException, InterruptedException {
            var data = random(5, 3000);
            var read = demux(wave(0x028F, 1, 16000, 8000, 1, 4, new byte[0], 0, data, true));
            assertEquals(Codec.ADPCM_G722, read.track().codec());
            assertEquals(6000, read.track().duration(), "the samples up to the end of the file");
            assertArrayEquals(data, concatenate(read.packets()));
            assertEquals(512, read.packets().getFirst().size(), "1024 samples, the largest power of two in 100 ms");
            assertEquals(6000, read.packets().stream().mapToLong(Packet::duration).sum());
        }

        private static int indexOf(byte[] bytes, String id) {
            var pattern = id.getBytes();
            for (var index = 0; index + pattern.length <= bytes.length; index++) {
                if (Arrays.equals(bytes, index, index + pattern.length, pattern, 0, pattern.length)) {
                    return index;
                }
            }
            throw new AssertionError(id + " not found");
        }

        @Test
        @DisplayName("bounds the packets of a code stream whose sampling rate is extreme")
        void packetBound() throws IOException, InterruptedException {
            var data = random(6, (1 << 20) + 300);
            var read = demux(wave(0x028F, 1, 2_000_000_000, 1_000_000_000, 1, 4, new byte[0], -1, data, true));
            assertEquals(1 << 20, read.packets().getFirst().size());
            assertArrayEquals(data, concatenate(read.packets()));
        }

        @Test
        @DisplayName("rejects variants it cannot read and malformed formats")
        void rejects() {
            var ima6 = wave(0x11, 1, 8000, 3000, 256, 6, new byte[]{2, 0}, -1, new byte[256], false);
            assertEquals("adpcm_ima_wav 6-bit", assertThrows(MediaException.Unsupported.Feature.class, () -> demux(ima6))
                    .feature());
            var ms3 = wave(0x02, 1, 8000, 3000, 256, 3, new byte[0], -1, new byte[256], false);
            assertEquals("adpcm_ms 3-bit", assertThrows(MediaException.Unsupported.Feature.class, () -> demux(ms3)).feature());
            var yamaha3 = wave(0x20, 3, 8000, 12000, 3, 4, new byte[0], -1, new byte[48], false);
            assertThrows(MediaException.Unsupported.class, () -> demux(yamaha3));
            var gsm33 = wave(0x31, 1, 8000, 1650, 33, 0, new byte[0], -1, new byte[66], false);
            assertThrows(MediaException.Unsupported.class, () -> demux(gsm33));
            var stereo722 = wave(0x028F, 2, 16000, 16000, 2, 4, new byte[0], -1, new byte[64], false);
            assertThrows(MediaException.Unsupported.class, () -> demux(stereo722));
            var badBlock = wave(0x11, 2, 8000, 8000, 75, 4, new byte[0], -1, new byte[150], false);
            assertThrows(MediaException.Malformed.class, () -> demux(badBlock));
            var tinyBlock = wave(0x02, 1, 8000, 8000, 6, 4, new byte[0], -1, new byte[12], false);
            assertThrows(MediaException.Malformed.class, () -> demux(tinyBlock));
            var noCodeSize = wave(0x45, 1, 8000, 0, 1, 0, new byte[0], -1, new byte[16], false);
            assertThrows(MediaException.Malformed.class, () -> demux(noCodeSize));
            var noChannels = wave(0x11, 0, 8000, 0, 36, 4, new byte[0], -1, new byte[36], false);
            assertThrows(MediaException.Malformed.class, () -> demux(noChannels));
        }
    }
}
