package com.github.auties00.smalt.harness.join;

import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.VideoTrack;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A coded video stream as a list of packets that can be cut and damaged, with the frames of its decode from the start.
 * H.264 and HEVC packets are Annex B with their parameter sets in band, so that Smalt and the outside decoders read the
 * same bytes.
 *
 * <p>Every timestamp is twice the place of the frame in the output, which names a frame without doubt. The packet the
 * stream starts with is repeated at its end: whatever happened before, decoding has a key frame to recover at, and
 * every cut has at least one frame to show.
 */
final class CodedVideo {
    /** The most packets of a stream a case reads: three groups of pictures of the generated streams. */
    private static final int PACKETS = 40;

    private static final byte[] START_CODE = {0, 0, 0, 1};

    /**
     * One packet.
     *
     * @param data the packet as the decoders get it
     * @param unit its headers, those of {@link AccessUnits} for every codec
     * @param pts its timestamp
     */
    record Coded(byte[] data, AccessUnits.Unit unit, long pts) {
    }

    /** A frame of the uncut decode: the packet it was coded in and a hash of its samples. */
    record Shown(int packet, String hash) {
    }

    final Codec codec;
    final int width;
    final int height;
    final List<Coded> packets;

    /** The frames of the uncut decode by timestamp, in output order. */
    final Map<Long, Shown> frames;

    /** The uncut decode. */
    final Decoded uncut;

    private final int modulus;

    /** What ffmpeg says of the whole stream, once it was asked. */
    private String usual;

    private CodedVideo(Codec codec, int width, int height, List<Coded> packets, Map<Long, Shown> frames, Decoded uncut,
                       int modulus) {
        this.codec = codec;
        this.width = width;
        this.height = height;
        this.packets = packets;
        this.frames = frames;
        this.uncut = uncut;
        this.modulus = modulus;
    }

    /** {@return the bytes of a 4:2:0 frame at the bit depth of the stream} */
    int frameBytes() {
        return width * height * 3 / 2 * (uncut.deep() ? 2 : 1);
    }

    /** Returns what ffmpeg complains about in packets of this stream but not in the whole of it. */
    String complaints(List<Coded> coded) throws Exception {
        if (usual == null) {
            usual = VideoJudges.complaints(this, packets);
        }
        return VideoJudges.without(VideoJudges.complaints(this, coded), usual);
    }

    boolean nal() {
        return codec == Codec.H264 || codec == Codec.HEVC;
    }

    /**
     * Reads a stream: Annex B for H.264 and HEVC, IVF for the others.
     *
     * @throws IllegalStateException if it does not start with a key frame
     */
    static CodedVideo read(Codec codec, Path file) throws Exception {
        var bytes = Files.readAllBytes(file);
        List<AccessUnits.Unit> units;
        var modulus = 1;
        if (codec == Codec.H264 || codec == Codec.HEVC) {
            var split = AccessUnits.split(bytes, codec == Codec.HEVC);
            units = split.units();
            modulus = split.modulus();
        } else {
            units = ivf(codec, bytes);
        }
        units = new ArrayList<>(units.subList(0, Math.min(PACKETS, units.size())));
        var first = units.getFirst();
        if (first.start() != AccessUnits.Start.CLOSED) {
            throw new IllegalStateException(file + " does not start with a key frame");
        }
        var sentinel = new ArrayList<>(first.units());
        if (codec == Codec.HEVC) {
            // no_output_of_prior_pics_flag, the second bit of the slice header of an IDR picture, would drop the frames
            // before it that are still to be shown
            sentinel.replaceAll(unit -> {
                var copy = unit.clone();
                if (AccessUnits.coded(copy, true)) {
                    copy[2] &= (byte) ~0x40;
                }
                return copy;
            });
        }
        units.add(new AccessUnits.Unit(sentinel, AccessUnits.Start.CLOSED, 0, true, 0, first.slices(), false,
                true));
        var packets = new ArrayList<Coded>();
        for (var i = 0; i < units.size(); i++) {
            packets.add(new Coded(join(codec, units.get(i).units()), units.get(i), i));
        }
        // the first decode tells which packet each frame came from, and so the order
        var order = Decoded.of(codec, packets(packets), 1);
        var places = new int[packets.size()];
        Arrays.fill(places, -1);
        for (var place = 0; place < order.frames().size(); place++) {
            places[(int) order.frames().get(place).pts()] = place;
        }
        var last = 0;
        for (var i = 0; i < packets.size(); i++) {
            last = places[i] < 0 ? last : 2 * places[i];
            // a packet that shows nothing gets a time no frame has
            var pts = places[i] < 0 ? last + 1 : last;
            packets.set(i, new Coded(packets.get(i).data(), packets.get(i).unit(), pts));
        }
        var uncut = Decoded.of(codec, packets(packets), 1);
        var frames = new LinkedHashMap<Long, Shown>();
        for (var place = 0; place < uncut.frames().size(); place++) {
            var id = (int) order.frames().get(place).pts();
            frames.put(uncut.frames().get(place).pts(), new Shown(id, uncut.frames().get(place).hash()));
        }
        return new CodedVideo(codec, uncut.width(), uncut.height(), List.copyOf(packets), frames, uncut, modulus);
    }

    /** The track every decoder is created from: nothing but the codec, since the packets hold the rest. */
    static VideoTrack track(Codec codec, int width, int height) {
        return VideoTrack.builder().id(1).codec(codec).timeBase(new Rational(1, 50)).width(width).height(height)
                .build();
    }

    static List<Packet> packets(List<Coded> coded) {
        return coded.stream().map(packet -> new Packet(1, packet.data(), packet.pts(), Packet.NO_TIMESTAMP, 2,
                packet.unit().start() == AccessUnits.Start.CLOSED)).toList();
    }

    private static List<AccessUnits.Unit> ivf(Codec codec, byte[] file) {
        var buffer = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN);
        var units = new ArrayList<AccessUnits.Unit>();
        for (var position = (int) buffer.getShort(6); position + 12 <= file.length; ) {
            var size = buffer.getInt(position);
            var data = Arrays.copyOfRange(file, position + 12, position + 12 + size);
            position += 12 + size;
            var start = key(codec, data) ? AccessUnits.Start.CLOSED : AccessUnits.Start.NONE;
            units.add(new AccessUnits.Unit(List.of(data), start, 0, true, 0, 1, temporalLayer(codec, data) > 0, false));
        }
        return units;
    }

    /** Whether a packet holds a key frame that is shown, which renews every reference. */
    private static boolean key(Codec codec, byte[] data) {
        if (data.length == 0) {
            return false;
        }
        var bits = new Bits(data, 0);
        return switch (codec) {
            // RFC 6386, 9.1: the frame type is the lowest bit, 0 for a key frame
            case VP8 -> (data[0] & 1) == 0;
            case VP9 -> {
                // frame_marker, the profile bits, show_existing_frame, frame_type (0 for a key frame)
                bits.read(2);
                var profile = bits.read(1) | bits.read(1) << 1;
                if (profile == 3) {
                    bits.read(1);
                }
                yield !bits.flag() && !bits.flag();
            }
            case AV1 -> {
                for (var position = 0; position < data.length; ) {
                    var header = data[position] & 0xFF;
                    var type = header >> 3 & 15;
                    position += (header & 4) != 0 ? 2 : 1;
                    var size = 0;
                    for (var shift = 0; (header & 2) != 0; shift += 7) {
                        var next = data[position++];
                        size |= (next & 0x7F) << shift;
                        if (next >= 0) {
                            break;
                        }
                    }
                    if (type == 3 || type == 6) {
                        // show_existing_frame, frame_type (0 for a key frame), show_frame
                        var frame = new Bits(data, position);
                        yield !frame.flag() && frame.read(2) == 0 && frame.flag();
                    }
                    position += size;
                }
                yield false;
            }
            default -> throw new IllegalArgumentException(codec.toString());
        };
    }

    /** {@return the temporal layer of a packet, which only the extension header of an AV1 frame tells} */
    private static int temporalLayer(Codec codec, byte[] data) {
        if (codec != Codec.AV1) {
            return 0;
        }
        for (var position = 0; position < data.length; ) {
            var header = data[position] & 0xFF;
            var type = header >> 3 & 15;
            if ((type == 3 || type == 6) && (header & 4) != 0) {
                return data[position + 1] >> 5 & 7;
            }
            position += (header & 4) != 0 ? 2 : 1;
            var size = 0;
            for (var shift = 0; (header & 2) != 0; shift += 7) {
                var next = data[position++];
                size |= (next & 0x7F) << shift;
                if (next >= 0) {
                    break;
                }
            }
            position += size;
        }
        return 0;
    }

    static byte[] join(Codec codec, List<byte[]> units) {
        if (codec != Codec.H264 && codec != Codec.HEVC) {
            return units.getFirst();
        }
        var out = new ByteArrayOutputStream();
        for (var unit : units) {
            out.writeBytes(START_CODE);
            out.writeBytes(unit);
        }
        return out.toByteArray();
    }

    /** Returns a packet with other units. */
    Coded with(Coded packet, List<byte[]> units) {
        return new Coded(join(codec, units), new AccessUnits.Unit(units, packet.unit().start(),
                packet.unit().recovery(), packet.unit().exact(), packet.unit().frameNumber(), packet.unit().slices(),
                packet.unit().droppable(), packet.unit().intra()), packet.pts());
    }

    /** Returns the packets from an index on, the first with the parameter sets that came before it. */
    List<Coded> from(int index) {
        var tail = new ArrayList<>(packets.subList(index, packets.size()));
        if (nal() && index > 0) {
            var sets = new LinkedHashMap<String, byte[]>();
            for (var packet : packets.subList(0, index)) {
                for (var unit : packet.unit().units()) {
                    if (AccessUnits.parameters(unit, codec == Codec.HEVC)) {
                        // the last one of an identifier wins
                        var key = HexFormat.of().formatHex(unit);
                        sets.remove(key);
                        sets.put(key, unit);
                    }
                }
            }
            var units = new ArrayList<>(sets.values());
            units.addAll(tail.getFirst().unit().units());
            tail.set(0, with(tail.getFirst(), units));
        }
        return tail;
    }

    /**
     * The frames a decoder gives exactly once every packet from an index on has arrived whole, as the format defines
     * it for the first point after the loss that decoding can start from.
     *
     * @param packet the index of the packet decoding can start from
     * @param start what it is
     * @param frames the timestamps of the frames that are exact
     */
    record Recovery(int packet, AccessUnits.Start start, List<Long> frames) {
    }

    Recovery recovery(int from) {
        for (var index = from; index < packets.size(); index++) {
            var packet = packets.get(index);
            var unit = packet.unit();
            var first = index;
            var pts = Long.MIN_VALUE;
            switch (unit.start()) {
                case NONE -> {
                    continue;
                }
                case CLOSED -> {
                }
                // H.265 3.1, trailing picture: what follows the random access point in output order needs nothing
                // from before it
                case OPEN -> pts = packet.pts();
                case RECOVERY -> {
                    if (!unit.exact()) {
                        continue;
                    }
                    if (codec == Codec.HEVC) {
                        // H.265 D.3.8: recovery_poc_cnt; these streams count one per picture
                        pts = packet.pts() + 2L * unit.recovery();
                    } else {
                        // H.264 D.2.8: the reference picture whose frame_num is recovery_frame_cnt further
                        var target = (unit.frameNumber() + unit.recovery()) % modulus;
                        while (first < packets.size() && (packets.get(first).unit().droppable()
                                || packets.get(first).unit().frameNumber() != target)
                                && (first == index || packets.get(first).unit().start()
                                != AccessUnits.Start.CLOSED)) {
                            first++;
                        }
                        pts = packets.get(first).pts();
                    }
                }
            }
            var threshold = pts;
            var start = first;
            var exact = frames.entrySet().stream().filter(entry -> entry.getValue().packet() >= start
                    && entry.getKey() >= threshold || entry.getValue().packet() == packets.size() - 1)
                    .map(Map.Entry::getKey).toList();
            return new Recovery(index, unit.start(), exact);
        }
        throw new IllegalStateException("no key frame from packet " + from + " on");
    }

    /** Returns an IVF file of packets, which ffmpeg reads for every codec once it is told the decoder. */
    byte[] ivf(List<Coded> coded) {
        var out = new ByteArrayOutputStream();
        var fourcc = switch (codec) {
            case H264 -> "H264";
            case HEVC -> "HEVC";
            case VP8 -> "VP80";
            case VP9 -> "VP90";
            case AV1 -> "AV01";
            default -> throw new IllegalStateException(codec.toString());
        };
        out.writeBytes(ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).put("DKIF".getBytes()).putShort((short) 0)
                .putShort((short) 32).put(fourcc.getBytes()).putShort((short) width).putShort((short) height)
                .putInt(50).putInt(1).putInt(coded.size()).putInt(0).array());
        for (var packet : coded) {
            out.writeBytes(ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(packet.data().length)
                    .putLong(packet.pts()).array());
            out.writeBytes(packet.data());
        }
        return out.toByteArray();
    }
}
