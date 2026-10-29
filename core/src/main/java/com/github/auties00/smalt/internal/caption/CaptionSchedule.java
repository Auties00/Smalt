package com.github.auties00.smalt.internal.caption;

import com.github.auties00.smalt.track.Rational;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Places caption data on the frames of a video: the CEA-608 byte pairs of the two line 21 fields and the DTVCC
 * caption channel packets of CEA-708, and turns each frame into its ATSC A/53 {@code cc_data} constructs.
 *
 * <p>Each field carries its byte pairs at the line 21 rate, 30000/1001 pairs a second for a frame rate of the 1001
 * family, 25 for 25 and 50 Hz, 30 otherwise; a frame holds the pairs whose slots fall in it (one a frame at 29.97 Hz,
 * one or two at 23.976 Hz, one every other frame at 59.94 Hz), the slots of both fields alike. A run of pairs is
 * placed on consecutive free slots of its field, so that the pairs of two channels, or of a channel and the extended
 * data services, never interleave; a deferred run (extended data services) waits until the frames it would take are
 * about to be returned, so that it takes only the slots the other runs leave. With DTVCC data a frame has {@code
 * cc_count} constructs, 600 a second (CEA-708-E and ATSC A/53 Part 4): its CEA-608 constructs first, then the caption
 * channel packets that fit in the rest, each packet in one frame, then padding. A frame is final once it is returned;
 * data is only placed on later frames.
 */
public final class CaptionSchedule {
    /**
     * The pair of a free slot.
     */
    private static final int FREE = -1;

    /**
     * The null pair of a slot without data: two zero bytes with their odd parity bits.
     */
    private static final int NULL = 0x8080;

    /**
     * The largest caption channel packet, in bytes.
     */
    private static final int MAX_PACKET = 128;

    /**
     * The largest service block payload, in bytes.
     */
    private static final int MAX_BLOCK = 31;

    private final long frameNumerator;
    private final long frameDenominator;

    /**
     * The slots per frame as a fraction, {@code slotNumerator / slotDenominator}.
     */
    private final long slotNumerator;
    private final long slotDenominator;
    private final boolean dtvcc;
    private final int ccCount;

    private int[][] fields = {new int[256], new int[256]};
    private int[] used = new int[64];
    private final Map<Integer, List<byte[]>> packets = new HashMap<>();
    private int sequence;
    private int finalFrames;
    private int lastFrame = -1;

    /**
     * The runs of pairs waiting for free slots of field 2, with the first slot each may take.
     */
    private final List<int[]> deferred = new ArrayList<>();
    private final List<Integer> deferredFrom = new ArrayList<>();

    /**
     * Constructs a schedule.
     *
     * @param frameRate the frame rate of the video, from 1 to 120 frames a second
     * @param dtvcc whether the frames carry DTVCC data, with {@code cc_count} constructs each; without it a frame
     * holds only its CEA-608 constructs
     * @throws IllegalArgumentException if the frame rate is out of range
     */
    public CaptionSchedule(Rational frameRate, boolean dtvcc) {
        var rate = frameRate.reduce();
        if (rate.toDouble() < 1 || rate.toDouble() > 120) {
            throw new IllegalArgumentException("unsupported caption frame rate " + frameRate);
        }
        this.frameNumerator = rate.numerator();
        this.frameDenominator = rate.denominator();
        long pairNumerator;
        long pairDenominator;
        if (rate.denominator() == 1001) {
            pairNumerator = 30000;
            pairDenominator = 1001;
        } else if (rate.denominator() == 1 && (rate.numerator() == 25 || rate.numerator() == 50)) {
            pairNumerator = 25;
            pairDenominator = 1;
        } else {
            pairNumerator = 30;
            pairDenominator = 1;
        }
        var slots = new Rational(pairNumerator * frameDenominator, pairDenominator * frameNumerator).reduce();
        this.slotNumerator = slots.numerator();
        this.slotDenominator = slots.denominator();
        this.dtvcc = dtvcc;
        this.ccCount = (int) (600 * frameDenominator / frameNumerator);
        for (var field : fields) {
            Arrays.fill(field, FREE);
        }
    }

    /**
     * Returns the frame nearest to a time.
     *
     * @param micros the time in microseconds, not negative
     * @return the index of the frame
     */
    public int frameAt(long micros) {
        var frame = Rational.MICROSECONDS.rescale(Math.max(0, micros), new Rational(frameDenominator, frameNumerator));
        return (int) Math.min(Integer.MAX_VALUE / 4, frame);
    }

    /**
     * Returns the first slot of a frame.
     *
     * @param frame the index of the frame
     * @return the slot index, in either field
     */
    public int slot(int frame) {
        return (int) (frame * slotNumerator / slotDenominator);
    }

    /**
     * Returns the frame of a slot.
     *
     * @param slot the slot index
     * @return the index of the frame holding it
     */
    public int frameOf(int slot) {
        // the smallest frame k with slot(k + 1) > slot
        var frame = (int) (((slot + 1) * slotDenominator + slotNumerator - 1) / slotNumerator) - 1;
        while (slot(frame + 1) <= slot) {
            frame++;
        }
        while (frame > 0 && slot(frame) > slot) {
            frame--;
        }
        return frame;
    }

    /**
     * {@return the number of frames returned}
     */
    public int finalFrames() {
        return finalFrames;
    }

    /**
     * Places a run of pairs on the first free consecutive slots of a field at or after a slot.
     *
     * @param field the field, 0 or 1
     * @param pairs the pairs, {@code b1 << 8 | b2} without parity bits
     * @param from the first slot the run may take
     * @return the slot of the first pair
     */
    public int placeAfter(int field, int[] pairs, int from) {
        var start = firstRun(field, pairs.length, Math.max(from, slot(finalFrames)));
        put(field, pairs, start);
        return start;
    }

    /**
     * Places a run of pairs on the last free consecutive slots of a field in a span, if it fits there.
     *
     * @param field the field, 0 or 1
     * @param pairs the pairs, {@code b1 << 8 | b2} without parity bits
     * @param from the first slot the run may take
     * @param before the slot after the last one the run may take
     * @return the slot of the first pair, or {@code -1} when no run of free slots in the span is long enough
     */
    public int placeBefore(int field, int[] pairs, int from, int before) {
        var start = lastRun(field, pairs.length, Math.max(from, slot(finalFrames)), before);
        if (start >= 0) {
            put(field, pairs, start);
        }
        return start;
    }

    /**
     * Returns the first slot of a run of free consecutive slots of a field.
     *
     * @param field the field, 0 or 1
     * @param length the length of the run
     * @param from the first slot the run may take
     * @return the slot
     */
    public int firstRun(int field, int length, int from) {
        var start = Math.max(from, slot(finalFrames));
        if (length == 0) {
            return start;
        }
        var count = 0;
        for (var slot = start; ; slot++) {
            if (pair(field, slot) == FREE) {
                if (++count == length) {
                    return slot - length + 1;
                }
            } else {
                count = 0;
            }
        }
    }

    private int lastRun(int field, int length, int from, int before) {
        var count = 0;
        for (var slot = before - 1; slot >= from; slot--) {
            if (pair(field, slot) == FREE) {
                if (++count == length) {
                    return slot;
                }
            } else {
                count = 0;
            }
        }
        return -1;
    }

    private int pair(int field, int slot) {
        var slots = fields[field];
        return slot < slots.length ? slots[slot] : FREE;
    }

    private void put(int field, int[] pairs, int start) {
        var end = start + pairs.length;
        if (end > fields[field].length) {
            var grown = Arrays.copyOf(fields[field], Math.max(end, fields[field].length * 2));
            Arrays.fill(grown, fields[field].length, grown.length, FREE);
            fields[field] = grown;
        }
        System.arraycopy(pairs, 0, fields[field], start, pairs.length);
        if (pairs.length > 0) {
            lastFrame = Math.max(lastFrame, frameOf(end - 1));
        }
    }

    /**
     * Places the commands of a caption service as caption channel packets on the frames from a frame on, as early as
     * they fit, in order.
     *
     * @param service the service number, 1 to 63
     * @param commands the commands, each kept whole in one service block
     * @param from the first frame the packets may take
     * @return the frame of the last packet, or {@code from - 1} when there are no commands
     */
    public int dtvccAfter(int service, List<byte[]> commands, int from) {
        var frame = Math.max(from, finalFrames);
        var next = 0;
        var last = from - 1;
        while (next < commands.size()) {
            var taken = fit(service, commands, next, commands.size(), capacity(frame), true);
            if (taken > 0) {
                addPacket(frame, service, commands.subList(next, next + taken));
                next += taken;
                last = frame;
            }
            frame++;
        }
        return last;
    }

    /**
     * Places the commands of a caption service as caption channel packets on the frames of a span, as late as they
     * fit, in order, if they fit there.
     *
     * @param service the service number, 1 to 63
     * @param commands the commands, each kept whole in one service block
     * @param from the first frame the packets may take
     * @param before the frame after the last one the packets may take
     * @return whether the commands fit, and were placed
     */
    public boolean dtvccBefore(int service, List<byte[]> commands, int from, int before) {
        var first = Math.max(from, finalFrames);
        var end = commands.size();
        var plan = new ArrayList<int[]>();
        for (var frame = before - 1; end > 0 && frame >= first; frame--) {
            var start = end;
            var capacity = capacity(frame);
            while (start > 0 && fit(service, commands, start - 1, end, capacity, false) == end - start + 1) {
                start--;
            }
            if (start < end) {
                plan.add(new int[]{frame, start, end});
                end = start;
            }
        }
        if (end > 0) {
            return false;
        }
        for (var index = plan.size() - 1; index >= 0; index--) {
            var entry = plan.get(index);
            addPacket(entry[0], service, commands.subList(entry[1], entry[2]));
        }
        return true;
    }

    /**
     * Returns whether the commands of a caption service fit in one packet on a frame not returned yet.
     *
     * @param service the service number, 1 to 63
     * @param commands the encoded commands of the service
     * @param frame the index of the frame among the frames held
     * @return {@code true} when they fit
     */
    public boolean fits(int service, List<byte[]> commands, int frame) {
        return frame >= finalFrames
                && fit(service, commands, 0, commands.size(), capacity(frame), false) == commands.size();
    }

    /**
     * Returns the free bytes of a frame for caption channel packets.
     */
    private int capacity(int frame) {
        var pairs = slot(frame + 1) - slot(frame);
        var free = ccCount - 2 * pairs - (frame < used.length ? used[frame] : 0);
        return Math.min(Math.max(0, free) * 2, MAX_PACKET);
    }

    /**
     * Counts the commands from a position that one packet of a capacity holds.
     *
     * @param forward whether to count from {@code start} on; otherwise the commands from {@code start} to
     * {@code end} are measured together and all or none counted
     * @return the number of commands
     */
    private static int fit(int service, List<byte[]> commands, int start, int end, int capacity, boolean forward) {
        var header = service < 7 ? 1 : 2;
        var size = 1;
        var block = MAX_BLOCK;
        var count = 0;
        for (var index = start; index < end; index++) {
            var length = commands.get(index).length;
            if (block + length > MAX_BLOCK) {
                size += header;
                block = 0;
            }
            size += length;
            block += length;
            if (size + (size & 1) > capacity) {
                return forward ? count : 0;
            }
            count++;
        }
        return count;
    }

    private void addPacket(int frame, int service, List<byte[]> commands) {
        var out = new ByteArrayOutputStream();
        out.write(0);
        var block = new ByteArrayOutputStream();
        for (var command : commands) {
            if (block.size() + command.length > MAX_BLOCK) {
                writeBlock(out, service, block.toByteArray());
                block.reset();
            }
            block.writeBytes(command);
        }
        writeBlock(out, service, block.toByteArray());
        if (out.size() % 2 != 0) {
            out.write(0);
        }
        var packet = out.toByteArray();
        packets.computeIfAbsent(frame, _ -> new ArrayList<>()).add(packet);
        if (frame >= used.length) {
            used = Arrays.copyOf(used, Math.max(frame + 1, used.length * 2));
        }
        used[frame] += packet.length / 2;
        lastFrame = Math.max(lastFrame, frame);
    }

    private static void writeBlock(ByteArrayOutputStream out, int service, byte[] block) {
        if (service < 7) {
            out.write(service << 5 | block.length);
        } else {
            out.write(7 << 5 | block.length);
            out.write(service);
        }
        out.writeBytes(block);
    }

    /**
     * {@return the index after the last frame that holds data, queued runs aside}
     */
    public int end() {
        return lastFrame + 1;
    }

    /**
     * Queues a run of pairs of field 2 that gives way to the runs placed directly: it takes the first free
     * consecutive slots at or after a slot once the frames that hold them are about to be returned, in the order of
     * the queue.
     *
     * @param pairs the pairs, {@code b1 << 8 | b2} without parity bits
     * @param from the first slot the run may take
     */
    public void defer(int[] pairs, int from) {
        deferred.add(pairs);
        deferredFrom.add(from);
    }

    /**
     * Places every queued run, wherever the frames are.
     */
    public void placeDeferred() {
        placeDeferred(Integer.MAX_VALUE);
    }

    /**
     * Places the queued runs that fit before a slot, in order.
     */
    private void placeDeferred(int before) {
        var from = 0;
        while (!deferred.isEmpty()) {
            var pairs = deferred.getFirst();
            var start = firstRun(1, pairs.length, Math.max(deferredFrom.getFirst(), from));
            if ((long) start + pairs.length > before) {
                return;
            }
            put(1, pairs, start);
            from = start + pairs.length;
            deferred.removeFirst();
            deferredFrom.removeFirst();
        }
    }

    /**
     * Returns the constructs of the frames up to a frame, which become final.
     *
     * @param before the frame after the last one returned
     * @return the constructs of each frame from the first one not returned yet, three bytes each
     */
    public List<byte[]> take(int before) {
        placeDeferred(slot(before));
        var frames = new ArrayList<byte[]>();
        for (; finalFrames < before; finalFrames++) {
            frames.add(constructs(finalFrames));
        }
        return frames;
    }

    private byte[] constructs(int frame) {
        var out = new ByteArrayOutputStream();
        for (var slot = slot(frame); slot < slot(frame + 1); slot++) {
            for (var field = 0; field < 2; field++) {
                var pair = pair(field, slot);
                var value = pair == FREE ? NULL : parity(pair >> 8) << 8 | parity(pair & 0xFF);
                out.write(0xFC | field);
                out.write(value >> 8);
                out.write(value & 0xFF);
            }
        }
        if (!dtvcc) {
            return out.toByteArray();
        }
        var count = out.size() / 3;
        var held = packets.remove(frame);
        if (held != null) {
            for (var packet : held) {
                packet[0] = (byte) (sequence << 6 | (packet.length == MAX_PACKET ? 0 : packet.length / 2));
                sequence = (sequence + 1) & 3;
                for (var index = 0; index < packet.length; index += 2) {
                    out.write(index == 0 ? 0xFF : 0xFE);
                    out.write(packet[index]);
                    out.write(packet[index + 1]);
                    count++;
                }
            }
        }
        for (; count < ccCount; count++) {
            out.write(0xFA);
            out.write(0);
            out.write(0);
        }
        return out.toByteArray();
    }

    /**
     * Returns a byte with its odd parity bit.
     *
     * @param value the seven-bit value
     * @return the byte
     */
    private static int parity(int value) {
        value &= 0x7F;
        return Integer.bitCount(value) % 2 == 1 ? value : value | 0x80;
    }
}
