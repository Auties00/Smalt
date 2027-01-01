package com.github.auties00.smalt.harness.reader;

import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.transcode.OutputContainer;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The payload of a CAF whose format ffprobe does not know, as a file of its own that it does: the data chunk of Apple's
 * Core Audio Format holds the frames one after the other, as the elementary stream does.
 *
 * @param tag the format id of the description chunk
 * @param payload the file
 * @param valid the samples the packet table says are played
 * @param priming the samples before them
 * @param frame the samples of a packet, by the description chunk
 */
record Carved(String tag, Path payload, long valid, int priming, int frame) {
    /** {@return the payload, or {@code null} for the other containers and codecs} */
    static Carved of(OutputContainer container, Codec codec, Path file) throws Exception {
        if (container != OutputContainer.CAF || codec != Codec.EAC3 && codec != Codec.AMR_WB) {
            return null;
        }
        var data = ByteBuffer.wrap(Files.readAllBytes(file));
        var stream = new ByteArrayOutputStream();
        if (codec == Codec.AMR_WB) {
            // RFC 4867 section 5.1
            stream.writeBytes("#!AMR-WB\n".getBytes(StandardCharsets.US_ASCII));
        }
        var tag = "";
        var valid = -1L;
        var priming = 0;
        var frame = 0;
        for (var position = 8; position + 12 <= data.capacity(); ) {
            var name = data.getInt(position);
            var size = (int) data.getLong(position + 4);
            var body = position + 12;
            switch (name) {
                case 0x64657363 -> {
                    tag = new String(data.array(), body + 8, 4, StandardCharsets.US_ASCII);
                    frame = data.getInt(body + 20);
                }
                // an edit count comes first
                case 0x64617461 -> stream.write(data.array(), body + 4, size - 4);
                case 0x70616B74 -> {
                    valid = data.getLong(body + 8);
                    priming = data.getInt(body + 16);
                }
                default -> {
                }
            }
            position = body + size;
        }
        var payload = Scratch.directory("reader").resolve("carved." + (codec == Codec.EAC3 ? "eac3" : "amr"));
        Files.write(payload, stream.toByteArray());
        return new Carved(tag, payload, valid, priming, frame);
    }

    /** States that a packet is as long as the codec says: 1536 samples (ETSI TS 102 366), or 20 ms at 16 kHz. */
    void state(com.github.auties00.smalt.testkit.harness.CaseRun run) {
        var samples = tag.equals("ec-3") ? 1536 : 320;
        run.expect("frame", frame == samples, "a packet has " + frame + " samples by the description, " + samples
                + " by the codec");
    }

    /**
     * States what the packet table says of the start and the end.
     *
     * @param lead the samples of priming
     * @param length the samples to play after them
     * @param tolerance the samples the input leaves open
     */
    void played(com.github.auties00.smalt.testkit.harness.CaseRun run, long lead, long length, double tolerance) {
        run.expect("priming", Math.abs(priming - lead) <= tolerance, "the table has " + priming + " samples of priming,"
                + " the stream " + lead);
        run.expect("valid", Math.abs(valid - length) <= tolerance, "the table has " + valid + " samples to play, the"
                + " stream " + length);
    }

    /** {@return the samples of a decode that the packet table says are played} */
    double[][] trimmed(double[][] decoded) {
        return java.util.Arrays.stream(decoded).map(plane -> java.util.Arrays.copyOfRange(plane, Math.min(priming,
                plane.length), (int) Math.min(plane.length, priming + valid))).toArray(double[][]::new);
    }

    /**
     * {@return the Opus packets of a CAF as an Ogg file (RFC 7845), which ffmpeg reads with any number of channels: the
     * magic cookie is its first packet, and the packet table cuts the others apart and says where they end}
     */
    static Path opus(Path file) throws Exception {
        var data = ByteBuffer.wrap(Files.readAllBytes(file));
        byte[] head = null;
        var table = 0;
        var sound = 0;
        var frames = 0;
        for (var position = 8; position + 12 <= data.capacity(); ) {
            var body = position + 12;
            var size = (int) data.getLong(position + 4);
            switch (data.getInt(position)) {
                case 0x64657363 -> frames = data.getInt(body + 20);
                case 0x6B756B69 -> head = java.util.Arrays.copyOfRange(data.array(), body, body + size);
                case 0x64617461 -> sound = body + 4;
                case 0x70616B74 -> table = body;
                default -> {
                }
            }
            position = body + size;
        }
        if (head == null || head.length < 19 || !new String(head, 0, 8, StandardCharsets.US_ASCII).equals("OpusHead")) {
            throw new IllegalStateException("the magic cookie is no OpusHead");
        }
        var count = (int) data.getLong(table);
        var end = data.getLong(table + 8) + data.getInt(table + 16);
        var out = new ByteArrayOutputStream();
        page(out, 2, 0, 0, head);
        page(out, 0, 0, 1, ByteBuffer.allocate(16).put("OpusTags".getBytes(StandardCharsets.US_ASCII)).array());
        data.position(table + 24);
        var granule = 0L;
        for (var packet = 0; packet < count; packet++) {
            var size = variable(data);
            granule += frames == 0 ? variable(data) : frames;
            var last = packet + 1 == count;
            page(out, last ? 4 : 0, last ? end : granule, packet + 2, java.util.Arrays.copyOfRange(data.array(), sound,
                    sound + size));
            sound += size;
        }
        var payload = Scratch.directory("reader").resolve("carved.opus");
        return Files.write(payload, out.toByteArray());
    }

    /** {@return an integer of the packet table, seven bits a byte from the highest} */
    private static int variable(ByteBuffer data) {
        var value = 0;
        int next;
        do {
            next = data.get();
            value = value << 7 | next & 0x7F;
        } while (next < 0);
        return value;
    }

    /** Writes a page of one packet (RFC 3533 section 6). */
    private static void page(ByteArrayOutputStream out, int flags, long granule, int number, byte[] packet) {
        var segments = packet.length / 255 + 1;
        var page = ByteBuffer.allocate(27 + segments + packet.length).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        page.put("OggS".getBytes(StandardCharsets.US_ASCII)).put((byte) 0).put((byte) flags).putLong(granule).putInt(1)
                .putInt(number).putInt(0).put((byte) segments);
        for (var segment = 0; segment < segments; segment++) {
            page.put((byte) (segment + 1 < segments ? 255 : packet.length % 255));
        }
        page.put(packet);
        var crc = 0;
        for (var value : page.array()) {
            crc ^= value << 24;
            for (var bit = 0; bit < 8; bit++) {
                crc = crc < 0 ? crc << 1 ^ 0x04C11DB7 : crc << 1;
            }
        }
        page.putInt(22, crc);
        out.writeBytes(page.array());
    }
}
