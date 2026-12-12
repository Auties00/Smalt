package com.github.auties00.smalt.container.ts;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.PacketSideData;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * Turns the {@code subtitle_message()}s of an SCTE 27 subtitle stream ({@code stream_type 0x82} outside Blu-ray
 * programs, carried in sections, ANSI/SCTE 27 clause 5) into the packets of a {@link Codec#SCTE27_SUBTITLE} track.
 *
 * <p>Every message whose {@code table_ID} is {@code 0xC6}, whose {@code CRC_32} holds and whose
 * {@code protocol_version} is zero becomes one packet holding its {@code message_body()}; the segments of a
 * segmented message (clause 5.6) are joined first, by their {@code table_extension}, and a message whose segments do
 * not all arrive in order is dropped, as the specification asks. A packet is stamped with the message's in-cue time,
 * its 32-bit {@code display_in_PTS} placed on the timeline of the program's other streams with wraparound arithmetic
 * (clause 5.11), or, for a message marked {@code immediate}, with the latest decoding time of the program's other
 * streams when it arrives (held back, as SCTE 35 sections are, until a stream has one; at the end of an input
 * without any it has no timestamp). Its duration is the {@code display_duration} in frames of its display standard
 * (29.97 frames per second for 720 by 480, 25 for 720 by 576, 59.94 for 1280 by 720 and 1920 by 1080); a message of
 * a reserved display standard has no duration. Every packet is a key frame. Instances are not thread-safe.
 */
final class Scte27Parser extends ElementaryParser {
    /**
     * The {@code table_ID} of a subtitle message.
     */
    static final int SUBTITLE_MESSAGE = 0xC6;

    /**
     * The largest number of immediate messages held back while the timeline has no time.
     */
    private static final int MAX_HELD = 64;

    /**
     * The largest joined message body, the 4 megabytes of clause 5.6.1.
     */
    private static final int MAX_BODY = 4 << 20;

    /**
     * The flags of every packet.
     */
    private static final Set<PacketFlag> KEY = Set.of(PacketFlag.KEY);

    /**
     * The message body being joined from its segments, or {@code null}.
     */
    private ByteArrayOutputStream joined;

    /**
     * The {@code table_extension} of the segmented message being joined.
     */
    private int extension;

    /**
     * The number of the next segment expected.
     */
    private int nextSegment;

    /**
     * The file offset of the first segment of the message being joined.
     */
    private long joinedOffset;

    /**
     * The immediate messages held back until the timeline has a time.
     */
    private final List<Held> held = new ArrayList<>();

    /**
     * Holds an immediate message that arrived before the timeline had a time.
     *
     * @param body the message body
     * @param fileOffset the offset of the transport packet in which it started
     */
    private record Held(byte[] body, long fileOffset) {
    }

    /**
     * Constructs a parser.
     *
     * @param entry the program map entry of the stream
     * @param limits the resource bounds
     */
    Scte27Parser(Psi.StreamEntry entry, MediaLimits limits) {
        super(entry, limits);
        this.track = DataTrack.builder()
                .id(entry.trackId())
                .codec(Codec.SCTE27_SUBTITLE)
                .timeBase(NalParser.TIME_BASE)
                .language(entry.language())
                .build();
    }

    /**
     * Returns whether the payload of a transport stream unit starts like the sections of an SCTE 27 stream: a
     * {@code pointer_field} followed by a subtitle message.
     *
     * @param data the bytes of the unit
     * @param length the number of bytes
     * @return {@code true} when the unit holds subtitle messages
     */
    static boolean startsMessage(byte[] data, int length) {
        if (length < 2) {
            return false;
        }
        var pointer = data[0] & 0xFF;
        return 1 + pointer < length && (data[1 + pointer] & 0xFF) == SUBTITLE_MESSAGE;
    }

    @Override
    ElementaryParser fresh() {
        return new Scte27Parser(entry, limits);
    }

    @Override
    boolean sectionCarried() {
        return true;
    }

    @Override
    void accept(Pes pes, TsClock clock, UnitSink sink) {
    }

    @Override
    void section(byte[] section, long fileOffset, TsClock clock, UnitSink sink) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        if ((section[0] & 0xFF) != SUBTITLE_MESSAGE || section.length < 8 || (section[3] & 0x3F) != 0) {
            return;
        }
        var segmented = (section[3] & 0x40) != 0;
        var start = segmented ? 9 : 4;
        var end = section.length - 4;
        if (start > end) {
            return;
        }
        if (!segmented) {
            joined = null;
            message(Arrays.copyOfRange(section, start, end), fileOffset, clock, sink);
            return;
        }
        var tableExtension = (section[4] & 0xFF) << 8 | (section[5] & 0xFF);
        var last = (section[6] & 0xFF) << 4 | (section[7] & 0xF0) >> 4;
        var number = (section[7] & 0x0F) << 8 | (section[8] & 0xFF);
        if (number == 0) {
            joined = new ByteArrayOutputStream();
            extension = tableExtension;
            nextSegment = 0;
            joinedOffset = fileOffset;
        }
        if (joined == null || tableExtension != extension || number != nextSegment || number > last) {
            joined = null;
            return;
        }
        if (joined.size() + (end - start) > MAX_BODY) {
            joined = null;
            return;
        }
        LimitChecks.checkAllocation(limits, joined.size() + (long) (end - start));
        joined.write(section, start, end - start);
        nextSegment++;
        if (number == last) {
            var body = joined.toByteArray();
            joined = null;
            message(body, joinedOffset, clock, sink);
        }
    }

    @Override
    void tick(TsClock clock, UnitSink sink) {
        if (held.isEmpty()) {
            return;
        }
        var time = clock.latestDecoding();
        if (time == TsClock.NONE) {
            return;
        }
        for (var message : held) {
            emit(message.body(), message.fileOffset(), time, sink);
        }
        held.clear();
    }

    @Override
    void flush(TsClock clock, UnitSink sink) {
        var time = clock.latestDecoding();
        for (var message : held) {
            emit(message.body(), message.fileOffset(), time == TsClock.NONE ? Packet.NO_TIMESTAMP : time, sink);
        }
        held.clear();
        joined = null;
    }

    /**
     * Passes one whole message body on as a packet.
     *
     * @param body the message body
     * @param fileOffset the offset of the transport packet in which the message started
     * @param clock the timeline
     * @param sink receives the packet
     */
    private void message(byte[] body, long fileOffset, TsClock clock, UnitSink sink) {
        if (body.length < 10) {
            return;
        }
        var immediate = (body[3] & 0x40) != 0;
        if (!immediate) {
            var raw = (body[4] & 0xFFL) << 24 | (body[5] & 0xFFL) << 16 | (body[6] & 0xFFL) << 8 | (body[7] & 0xFFL);
            emit(body, fileOffset, clock.ticks32(trackId(), raw), sink);
            return;
        }
        var time = clock.latestDecoding();
        if (time == TsClock.NONE) {
            if (held.size() < MAX_HELD) {
                held.add(new Held(body, fileOffset));
            }
            return;
        }
        tick(clock, sink);
        emit(body, fileOffset, time, sink);
    }

    /**
     * Passes one message body on as a packet, timed.
     *
     * @param body the message body
     * @param fileOffset the offset of the transport packet in which the message started
     * @param time the timestamp in 90 kHz ticks, or {@link Packet#NO_TIMESTAMP}
     * @param sink receives the packet
     */
    private void emit(byte[] body, long fileOffset, long time, UnitSink sink) {
        sink.accept(new Packet(trackId(), body, time, time, durationTicks(body), KEY, PacketSideData.NONE),
                fileOffset);
    }

    /**
     * Returns the display duration of a message body in 90 kHz ticks.
     *
     * @param body the message body, at least 10 bytes long
     * @return the duration, or {@link Packet#UNKNOWN_DURATION} for a reserved display standard
     */
    static long durationTicks(byte[] body) {
        var frames = (body[8] & 0x07) << 8 | (body[9] & 0xFF);
        return switch (body[3] & 0x1F) {
            case 0 -> frames * 3003L;
            case 1 -> frames * 3600L;
            case 2, 3 -> (frames * 3003L + 1) / 2;
            default -> Packet.UNKNOWN_DURATION;
        };
    }
}
