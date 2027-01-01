package com.github.auties00.smalt.harness.extremes;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.TrackKind;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Compares the times that were written with those Smalt and ffprobe read; MP4Box decides where they differ. */
public final class Judges {
    /** The scale of the timestamps of a Matroska file, 1 ms unless a file says otherwise (RFC 9559 section 5.1.2.9). */
    private static final BigDecimal MATROSKA = BigDecimal.valueOf(1_000_000);

    /** The clock of the time stamps of a transport stream (ISO/IEC 13818-1 section 2.4.3.7). */
    private static final BigDecimal CLOCK = Timing.nanos(1, new Rational(1, 90_000));

    /**
     * How far a track may lie from where it was written, in nanoseconds: MP4 counts its start in the time scale of the
     * movie, a millisecond.
     */
    private static final BigDecimal START = BigDecimal.valueOf(1_000_000);

    /** The same for a sound, whose priming every format places in its own way: up to 5 packets of 1024 at 48 kHz. */
    private static final BigDecimal PRIMING = BigDecimal.valueOf(107_000_000);

    /** The delay of Opus as libopus and Smalt code it: 312 samples at 48 kHz. */
    private static final BigDecimal PRESKIP = BigDecimal.valueOf(6_500_000);

    /**
     * The jump that is a splice for TsDemuxer, and the most it leaves of one: 40 ms and a packet of sound or picture.
     */
    private static final BigDecimal SPLICE = BigDecimal.valueOf(10_000_000_000L);
    private static final BigDecimal CLOSED = BigDecimal.valueOf(120_000_000);

    /** Half of the 33 bits of the clock of a transport stream. */
    private static final BigDecimal HALF = Timing.nanos(1L << 32, new Rational(1, 90_000));

    /** What the digits of {@link Timing#nanos} leave out. */
    private static final BigDecimal ROUNDED = new BigDecimal("0.002");

    private Judges() {
        throw new AssertionError();
    }

    /**
     * Returns the times of packets that were written.
     *
     * @param packets the packets
     * @param base their time base
     * @param lasting whether a file can say how long each lasts. A coded sound lasts what it lasts, whatever gap
     *        follows. Of pictures out of order, MP4 stores the distances between their decoding times, which are others
     *        than those between the times they are shown at
     */
    public static List<Reader.Time> written(List<Packet> packets, Rational base, boolean lasting) {
        return packets.stream().map(packet -> new Reader.Time(Timing.nanos(packet.pts(), base),
                lasting ? Timing.nanos(packet.duration(), base) : null, packet.dts() == Packet.NO_TIMESTAMP ? null
                : Timing.nanos(packet.dts(), base))).toList();
    }

    /** As {@link #state}, for times in the order the pictures are shown in, whatever order the file has them in. */
    static void shown(CaseRun run, ContainerFormat container, TrackKind kind, Path file, List<Reader.Time> written,
                      Rational base) throws Exception {
        state(run, container, kind, file, written, base, true, null);
    }

    /**
     * States that a file holds the times that were written.
     *
     * @param run the run
     * @param container the format of the file
     * @param kind the kind of the track
     * @param file the file
     * @param written the times, in the order of the file
     * @param base the time base they were written in
     */
    public static void state(CaseRun run, ContainerFormat container, TrackKind kind, Path file,
                             List<Reader.Time> written, Rational base) throws Exception {
        state(run, container, kind, file, written, base, false, null);
    }

    /**
     * States the same of a sound whose track says how much of its start is priming.
     *
     * @param lead the priming in seconds: the track starts where it was written, or as much earlier, and nowhere else
     */
    public static void state(CaseRun run, ContainerFormat container, TrackKind kind, Path file,
                             List<Reader.Time> written, Rational base, double lead) throws Exception {
        state(run, container, kind, file, written, base, false, BigDecimal.valueOf(Math.round(lead * 1e9)));
    }

    private static void state(CaseRun run, ContainerFormat container, TrackKind kind, Path file,
                              List<Reader.Time> written, Rational base, boolean sort, BigDecimal lead)
            throws Exception {
        var size = Files.exists(file) ? Files.size(file) : -1;
        run.expect("empty-file", size > 0, "finish() leaves a file of " + size + " bytes");
        if (size <= 0 || written.isEmpty()) {
            return;
        }
        var tick = Timing.nanos(1, base);
        var smalt = order(Reader.smalt(file, kind), sort);
        if (container == ContainerFormat.MPEG_TS && !sort) {
            // the pictures of VideoWriter come in the order they are shown in, not that of the file
            splice(run, written, smalt.times(), tick);
        }
        for (var wrong : first(wrong(container, kind, written, smalt, tick, lead))) {
            run.expect("smalt." + wrong.rule(), false, wrong.message());
        }
        run.expect("smalt.count", smalt.times().size() == written.size(), smalt.times().size() + " packets, written "
                + written.size());
        var ffprobe = order(Reader.ffprobe(run, file, kind), sort);
        if (ffprobe == null) {
            run.expect("ffprobe.track", false, "ffprobe finds no " + kind);
            return;
        }
        var disputes = new ArrayList<>(wrong(container, kind, written, ffprobe, tick, lead));
        if (ffprobe.times().size() != written.size()) {
            disputes.add(new Wrong("count", -1, ffprobe.times().size() + " packets, written " + written.size()));
        }
        if (!disputes.isEmpty() && container == ContainerFormat.MP4) {
            // a value of 32 bits that ffprobe takes for a signed one is not wrong if another reader finds it
            var box = wrong(container, kind, written, order(Reader.mp4box(run, file), sort), tick, lead);
            run.measure("mp4box.wrong", first(box).stream().map(Wrong::toString).toList());
            alone(run, disputes, box);
        }
        for (var dispute : first(disputes)) {
            run.expect("ffprobe." + dispute.rule(), false, dispute.message());
        }
    }

    /**
     * Returns where MP4Box and ffprobe read different times in an MP4 file of one track. One of the two is wrong then,
     * which says nothing about Smalt, but a judge that is wrong must not go unseen.
     */
    public static List<String> disagreements(CaseRun run, TrackKind kind, Path file) throws Exception {
        var ffprobe = Reader.ffprobe(run, file, kind);
        var box = Reader.mp4box(run, file);
        var found = new ArrayList<String>();
        if (ffprobe == null || ffprobe.times().size() != box.times().size()) {
            found.add("count: MP4Box finds " + box.times().size() + " packets, ffprobe " + (ffprobe == null ? "no track"
                    : ffprobe.times().size()));
            return found;
        }
        // MP4Box gives the times without the edit list, and ffprobe the last packet of a sound with its padding
        var times = kind == TrackKind.VIDEO ? ffprobe.times() : ffprobe.times().stream().map(time -> new Reader.Time(
                time.at(), null, time.decoded())).toList();
        for (var wrong : first(wrong(ContainerFormat.MP4, kind, times, box, ffprobe.tick(), null))) {
            if (!wrong.rule().equals("start")) {
                found.add(wrong.rule() + ": MP4Box says " + wrong.message().replace("written", "ffprobe says"));
            }
        }
        return found;
    }

    /** States that Smalt finds the times ffprobe finds in a file another tool made; MP4Box decides for MP4. */
    public static void agree(CaseRun run, ContainerFormat container, TrackKind kind, Path file) throws Exception {
        var ffprobe = Reader.ffprobe(run, file, kind);
        Skip.when(ffprobe == null || ffprobe.times().isEmpty(), "input:no-judge", "ffprobe finds no packets");
        Skip.when(ffprobe.times().stream().anyMatch(time -> time.at() == null), "input:no-judge",
                "ffprobe has no time for some packets");
        // the last packet of a sound has its padding in it for ffprobe, and not for Smalt
        var theirs = kind == TrackKind.VIDEO ? ffprobe.times() : ffprobe.times().stream().map(time -> new Reader.Time(
                time.at(), null, time.decoded())).toList();
        Reader.Times smalt;
        try {
            smalt = Reader.smalt(file, kind);
        } catch (MediaException refused) {
            run.expect("smalt.opens", false, "ffprobe reads " + ffprobe.times().size() + " packets, Smalt gives "
                    + refused);
            return;
        }
        if (container == ContainerFormat.MPEG_TS) {
            splice(run, theirs, smalt.times(), ffprobe.tick());
        }
        var disputes = new ArrayList<>(wrong(container, kind, theirs, smalt, ffprobe.tick(), null));
        if (container == ContainerFormat.MPEG_TS && kind == TrackKind.AUDIO) {
            // one time stamp stands for several frames, and ffprobe places the later ones by the length of a frame in
            // whole ticks, so that it is off by up to one more with each
            var steps = CLOCK.multiply(BigDecimal.valueOf(SHARED));
            disputes.removeIf(dispute -> dispute.off() != null && dispute.off().compareTo(steps) <= 0);
        }
        run.expect("smalt.count", smalt.times().size() == ffprobe.times().size(), smalt.times().size()
                + " packets, not " + ffprobe.times().size());
        if (!disputes.isEmpty() && container == ContainerFormat.MP4) {
            var third = Reader.mp4box(run, file);
            alone(run, disputes, wrong(container, kind, third.times(), smalt, third.tick(), null));
        }
        for (var dispute : first(disputes)) {
            // the messages of wrong() take the first list for what was written, here what ffprobe finds
            run.expect("smalt." + dispute.rule(), false, dispute.message().replace("written", "ffprobe says"));
        }
    }

    private static Reader.Times order(Reader.Times read, boolean sort) {
        if (read == null || !sort || read.times().stream().anyMatch(time -> time.at() == null)) {
            return read;
        }
        return new Reader.Times(read.tick(), read.times().stream().sorted(Comparator.comparing(Reader.Time::at))
                .toList());
    }

    /**
     * States what is left of the times around a jump that TsDemuxer takes for a splice, as it documents: the packets
     * after it follow 40 ms after the latest time before it, and keep their distances.
     */
    private static void splice(CaseRun run, List<Reader.Time> written, List<Reader.Time> read, BigDecimal tick) {
        var ordered = written.stream().map(Reader.Time::at).sorted().toList();
        BigDecimal jump = null;
        for (var index = 1; index < ordered.size(); index++) {
            if (ordered.get(index).subtract(ordered.get(index - 1)).compareTo(SPLICE) > 0) {
                jump = ordered.get(index);
            }
        }
        // past half of the clock a reader cannot tell a jump ahead from one back
        if (jump == null || read.size() != written.size()
                || ordered.getLast().subtract(ordered.getFirst()).compareTo(HALF) >= 0) {
            return;
        }
        BigDecimal before = null;
        BigDecimal after = null;
        for (var index = 0; index < read.size(); index++) {
            var at = read.get(index).at();
            if (written.get(index).at().compareTo(jump) < 0) {
                before = before == null ? at : before.max(at);
            } else {
                after = after == null ? at : after.min(at);
            }
        }
        // both ends of a distance are rounded, to the unit of the caller, to the clock, and to the samples of a sound
        var rounded = tick.multiply(BigDecimal.TWO).add(CLOCK.multiply(BigDecimal.valueOf(4)));
        // a sound counts from the end of its last packet, which is not longer than 40 ms either
        var gap = after.subtract(before);
        run.expect("smalt.splice", gap.signum() > 0 && gap.compareTo(CLOSED) <= 0 || gap.compareTo(SPLICE) > 0,
                "the first packet after the jump comes " + gap + " ns after the last one before it");
        for (var index = 0; index < read.size(); index++) {
            if (written.get(index).at().compareTo(jump) >= 0) {
                var early = early(read.get(index));
                var asked = early(written.get(index));
                if (early != null && asked != null && early.subtract(asked).abs().compareTo(rounded) > 0) {
                    run.expect("smalt.after-splice", false, "packet " + index + " is decoded " + early
                            + " ns before it is shown, written " + asked);
                    return;
                }
                var distance = read.get(index).at().subtract(after);
                var expected = written.get(index).at().subtract(jump);
                if (distance.subtract(expected).abs().compareTo(rounded) > 0) {
                    run.expect("smalt.after-splice", false, "packet " + index + " is " + distance + " ns after the"
                            + " first one behind the jump, written " + expected);
                    return;
                }
            }
        }
    }

    /** Returns how long before it is shown a packet is decoded, or {@code null} where that is not known. */
    private static BigDecimal early(Reader.Time time) {
        return time.decoded() == null ? null : time.at().subtract(time.decoded());
    }

    /** The most frames of a sound taken to share a time stamp of a transport stream. */
    private static final int SHARED = 8;

    /** Of a jump this long the message says what became of it, in ticks. */
    private static final BigDecimal JUMP = BigDecimal.valueOf(1L << 30);

    /** A rule that does not hold, at which packet or -1, why, and by how many nanoseconds a time is off. */
    record Wrong(String rule, int packet, String message, BigDecimal off) {
        Wrong(String rule, int packet, String message) {
            this(rule, packet, message, null);
        }

        @Override
        public String toString() {
            return rule + ": " + message;
        }
    }

    /** Returns the first wrong of each rule. */
    private static List<Wrong> first(List<Wrong> wrongs) {
        var rules = new java.util.HashSet<String>();
        return wrongs.stream().filter(wrong -> rules.add(wrong.rule())).toList();
    }

    /**
     * Takes out what no other reader finds wrong, and records where ffprobe stands alone. Two readers that find a rule
     * broken at different packets both say that something is wrong with the file. Where they name a common packet, that is
     * the one to report; a time that ffprobe does not give is no wrong one and counts only there.
     */
    private static void alone(CaseRun run, List<Wrong> disputes, List<Wrong> others) {
        var found = new java.util.HashSet<String>();
        others.forEach(wrong -> found.addAll(List.of(wrong.rule(), wrong.rule() + wrong.packet())));
        var common = disputes.stream().filter(dispute -> found.contains(dispute.rule() + dispute.packet())).map(Wrong::rule)
                .collect(java.util.stream.Collectors.toSet());
        var alone = disputes.stream().filter(dispute -> !dispute.rule().equals("start") && !found.contains(common
                .contains(dispute.rule()) || dispute.message().contains(" null ns") ? dispute.rule() + dispute.packet()
                : dispute.rule())).toList();
        first(alone).forEach(dispute -> run.measure("ffprobe-alone." + dispute.rule(), dispute.message()));
        disputes.removeAll(alone);
    }

    /** Says what became of a long jump before a packet, in ticks of the caller, or nothing. */
    private static String jump(BigDecimal asked, BigDecimal read, BigDecimal tick) {
        if (asked == null || read == null || asked.compareTo(tick.multiply(JUMP)) < 0) {
            return "";
        }
        var jump = asked.divide(tick, 0, java.math.RoundingMode.HALF_UP).toBigInteger();
        var became = read.divide(tick, 0, java.math.RoundingMode.HALF_UP).toBigInteger();
        // a field that is too narrow, and one that is filled to its end, tell one cause from another
        var cut = became.signum() >= 0 && became.bitLength() <= 32 && jump.subtract(became).getLowestSetBit() >= 32;
        var full = became.equals(java.math.BigInteger.ONE.shiftLeft(32).subtract(java.math.BigInteger.ONE))
                || became.equals(java.math.BigInteger.valueOf(Integer.MAX_VALUE));
        // what a picture is shown after it is decoded is counted by itself
        var more = became.subtract(jump.mod(java.math.BigInteger.ONE.shiftLeft(32)));
        return ", a jump of " + jump + " ticks read as " + became + (cut ? ", its low 32 bits" : full
                ? ", the most that 32 bits hold" : jump.getLowestSetBit() >= 32 && became.bitLength() > 1 && became.bitLength() < 20
                && became.signum() > 0 ? ", whose low 32 bits are 0" : jump.getLowestSetBit() < 32 && more.signum() > 0 && more.bitLength() < 20 && became.bitLength() <= 32
                ? ", its low 32 bits and " + more + " more" : "");
    }

    /** Says that a picture is shown as long after it is decoded as a composition offset of 31 bits can say. */
    private static String offset(Reader.Time time, BigDecimal tick) {
        var offset = distance(time.at(), time.decoded());
        return offset != null && offset.compareTo(tick.multiply(BigDecimal.valueOf(Integer.MAX_VALUE))) == 0
                ? ", the most that its offset holds" : "";
    }

    private static BigDecimal distance(BigDecimal to, BigDecimal from) {
        return to == null || from == null ? null : to.subtract(from);
    }

    private static List<Wrong> wrong(ContainerFormat container, TrackKind kind, List<Reader.Time> written,
                                     Reader.Times read, BigDecimal writtenTick, BigDecimal lead) {
        // half a tick each way at both ends where the file counts in larger ticks than the caller
        // and, of a transport stream, one of the 90 kHz clock and one of the unit the frames of a sound are counted in
        // that share a time stamp
        var tick = switch (container) {
            case MATROSKA -> MATROSKA.max(read.tick());
            case MPEG_TS -> kind == TrackKind.AUDIO ? read.tick().add(CLOCK) : read.tick();
            default -> read.tick();
        };
        var coarser = tick.compareTo(writtenTick) > 0 || container == ContainerFormat.MPEG_TS
                && kind == TrackKind.AUDIO;
        var tolerance = coarser ? tick.add(ROUNDED) : ROUNDED;
        var wrongs = new ArrayList<Wrong>();
        var count = Math.min(written.size(), read.times().size());
        if (count == 0) {
            return wrongs;
        }
        var first = read.times().getFirst().at();
        if (first == null) {
            wrongs.add(new Wrong("start", 0, "the first packet has no time"));
            return wrongs;
        }
        var shift = first.subtract(written.getFirst().at());
        // neither Matroska nor MP4 has a time before zero, so such a track is moved to zero as a whole
        var placed = kind == TrackKind.AUDIO && lead == null ? PRIMING : START;
        if (lead != null && shift.add(lead).abs().compareTo(shift.abs()) < 0) {
            // the priming that the track declares lies before the time of the first sample that is heard
            shift = shift.add(lead);
        }
        var moved = written.getFirst().at().signum() < 0 && first.abs().compareTo(PRIMING) <= 0;
        // the clock of a transport stream has no zero, and TsMuxer documents that it starts it itself
        if (container != ContainerFormat.MPEG_TS && !moved && shift.abs().compareTo(placed.add(tolerance)) > 0) {
            // Matroska places the first packet of Opus where its delay ends if the muxer counts that delay twice (H129)
            var delayed = container == ContainerFormat.MATROSKA && kind == TrackKind.AUDIO && shift.subtract(PRESKIP).abs()
                    .compareTo(tolerance) <= 0;
            wrongs.add(new Wrong("start", 0, "the first packet is at " + first + " ns, written at " + written.getFirst()
                    .at() + (delayed ? ", later by the delay of Opus" : "")));
        }
        for (var index = 0; index < count; index++) {
            var at = read.times().get(index).at();
            var expected = written.get(index).at().subtract(written.getFirst().at());
            if (at == null || at.subtract(first).subtract(expected).abs().compareTo(tolerance) > 0) {
                wrongs.add(new Wrong("pts", index, "packet " + index + " is " + (at == null ? "at no time" : at.subtract(
                        first) + " ns after the first") + ", written " + expected + " ns after it" + (index == 0 ? ""
                        : jump(distance(written.get(index).at(), written.get(index - 1).at()), distance(at, read.times()
                        .get(index - 1).at()), writtenTick) + offset(read.times().get(index), writtenTick)), at == null ? null : at.subtract(first).subtract(expected)
                        .abs()));
            }
        }
        for (var index = 0; index < count && container != ContainerFormat.MATROSKA; index++) {
            // Matroska has no decoding times
            if (written.get(index).decoded() == null) {
                continue;
            }
            var decoded = read.times().get(index).decoded();
            var expected = written.get(index).decoded().subtract(written.getFirst().at());
            if (decoded == null || decoded.subtract(first).subtract(expected).abs().compareTo(tolerance) > 0) {
                wrongs.add(new Wrong("dts", index, "packet " + index + " is decoded " + (decoded == null ? "at no time"
                        : decoded.subtract(first) + " ns after the first is shown") + ", written " + expected
                        + (index == 0 ? "" : jump(distance(written.get(index).decoded(), written.get(index - 1)
                        .decoded()), distance(decoded, read.times().get(index - 1).decoded()), writtenTick)),
                        decoded == null ? null : decoded.subtract(first).subtract(expected).abs()));
            }
        }
        for (var index = 0; index < count; index++) {
            var lasts = read.times().get(index).lasts();
            var expected = written.get(index).lasts();
            // a transport stream has no durations, and not every packet of Matroska has one: a reader then says so or,
            // for one shorter than the unit of the container, goes by the frame rate
            var stored = container == ContainerFormat.MP4 || container != ContainerFormat.MPEG_TS && lasts != null
                    && lasts.signum() != 0;
            if (stored && expected != null && expected.compareTo(tick) >= 0 && (lasts == null
                    || lasts.subtract(expected).abs().compareTo(tolerance) > 0)) {
                wrongs.add(new Wrong("duration", index, "packet " + index + " lasts " + lasts + " ns, written "
                        + expected + jump(expected, lasts, writtenTick)));
            }
        }
        return wrongs;
    }
}
