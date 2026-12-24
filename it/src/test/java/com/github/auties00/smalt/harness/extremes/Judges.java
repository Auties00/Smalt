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
final class Judges {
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
    static List<Reader.Time> written(List<Packet> packets, Rational base, boolean lasting) {
        return packets.stream().map(packet -> new Reader.Time(Timing.nanos(packet.pts(), base),
                lasting ? Timing.nanos(packet.duration(), base) : null, packet.dts() == Packet.NO_TIMESTAMP ? null
                : Timing.nanos(packet.dts(), base))).toList();
    }

    /** As {@link #state}, for times in the order the pictures are shown in, whatever order the file has them in. */
    static void shown(CaseRun run, ContainerFormat container, TrackKind kind, Path file, List<Reader.Time> written,
                      Rational base) throws Exception {
        state(run, container, kind, file, written, base, true);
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
    static void state(CaseRun run, ContainerFormat container, TrackKind kind, Path file, List<Reader.Time> written,
                      Rational base) throws Exception {
        state(run, container, kind, file, written, base, false);
    }

    private static void state(CaseRun run, ContainerFormat container, TrackKind kind, Path file,
                              List<Reader.Time> written, Rational base, boolean sort) throws Exception {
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
        for (var wrong : wrong(container, kind, written, smalt, tick)) {
            run.expect("smalt." + wrong.rule(), false, wrong.message());
        }
        run.expect("smalt.count", smalt.times().size() == written.size(), smalt.times().size() + " packets, written "
                + written.size());
        var ffprobe = order(Reader.ffprobe(run, file, kind), sort);
        if (ffprobe == null) {
            run.expect("ffprobe.track", false, "ffprobe finds no " + kind);
            return;
        }
        var disputes = new ArrayList<>(wrong(container, kind, written, ffprobe, tick));
        if (ffprobe.times().size() != written.size()) {
            disputes.add(new Wrong("count", ffprobe.times().size() + " packets, written " + written.size()));
        }
        if (!disputes.isEmpty() && container == ContainerFormat.MP4) {
            // a value of 32 bits that ffprobe takes for a signed one is not wrong if another reader finds it
            var box = wrong(container, kind, written, order(Reader.mp4box(run, file), sort), tick);
            run.measure("mp4box.wrong", box.stream().map(Wrong::toString).toList());
            var third = box.stream().map(Wrong::rule).toList();
            for (var dispute : List.copyOf(disputes)) {
                if (!dispute.rule().equals("start") && !third.contains(dispute.rule())) {
                    run.measure("ffprobe-alone." + dispute.rule(), dispute.message());
                    disputes.remove(dispute);
                }
            }
        }
        for (var dispute : disputes) {
            run.expect("ffprobe." + dispute.rule(), false, dispute.message());
        }
    }

    /** States that Smalt finds the times ffprobe finds in a file another tool made; MP4Box decides for MP4. */
    static void agree(CaseRun run, ContainerFormat container, TrackKind kind, Path file) throws Exception {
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
        var disputes = new ArrayList<>(wrong(container, kind, theirs, smalt, ffprobe.tick()));
        run.expect("smalt.count", smalt.times().size() == ffprobe.times().size(), smalt.times().size()
                + " packets, not " + ffprobe.times().size());
        if (!disputes.isEmpty() && container == ContainerFormat.MP4) {
            var third = Reader.mp4box(run, file);
            var alone = wrong(container, kind, third.times(), smalt, third.tick()).stream().map(Wrong::rule).toList();
            for (var dispute : List.copyOf(disputes)) {
                if (!dispute.rule().equals("start") && !alone.contains(dispute.rule())) {
                    run.measure("ffprobe-alone." + dispute.rule(), dispute.message());
                    disputes.remove(dispute);
                }
            }
        }
        for (var dispute : disputes) {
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

    /** A rule that does not hold, and why. */
    record Wrong(String rule, String message) {
    }

    private static List<Wrong> wrong(ContainerFormat container, TrackKind kind, List<Reader.Time> written,
                                     Reader.Times read, BigDecimal writtenTick) {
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
            wrongs.add(new Wrong("start", "the first packet has no time"));
            return wrongs;
        }
        var shift = first.subtract(written.getFirst().at());
        // neither Matroska nor MP4 has a time before zero, so such a track is moved to zero as a whole
        var placed = kind == TrackKind.AUDIO ? PRIMING : START;
        var moved = written.getFirst().at().signum() < 0 && first.abs().compareTo(PRIMING) <= 0;
        // the clock of a transport stream has no zero, and TsMuxer documents that it starts it itself
        if (container != ContainerFormat.MPEG_TS && !moved && shift.abs().compareTo(placed.add(tolerance)) > 0) {
            wrongs.add(new Wrong("start", "the first packet is at " + first + " ns, written at " + written.getFirst()
                    .at()));
        }
        for (var index = 0; index < count; index++) {
            var at = read.times().get(index).at();
            var expected = written.get(index).at().subtract(written.getFirst().at());
            if (at == null || at.subtract(first).subtract(expected).abs().compareTo(tolerance) > 0) {
                wrongs.add(new Wrong("pts", "packet " + index + " is " + (at == null ? "at no time" : at.subtract(first)
                        + " ns after the first") + ", written " + expected + " ns after it"));
                break;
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
                wrongs.add(new Wrong("dts", "packet " + index + " is decoded " + (decoded == null ? "at no time"
                        : decoded.subtract(first) + " ns after the first is shown") + ", written " + expected));
                break;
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
                wrongs.add(new Wrong("duration", "packet " + index + " lasts " + lasts + " ns, written " + expected));
                break;
            }
        }
        return wrongs;
    }
}
