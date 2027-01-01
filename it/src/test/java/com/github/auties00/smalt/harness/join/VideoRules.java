package com.github.auties00.smalt.harness.join;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.track.Codec;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.stream.IntStream;

/**
 * The rules every video decoder is held to when a stream starts late or loses something. The uncut decode says what a
 * frame must look like, once ffmpeg (HM for HEVC) agreed with it; ffmpeg says which frames there are.
 */
final class VideoRules {
    /** Every how many faults the decode is repeated with several threads. */
    private static final int THREADED = 5;

    private VideoRules() {
        throw new AssertionError();
    }

    /** What the reference decoders make of a whole stream; HM takes long, and several faults are tried on one stream. */
    private record Whole(List<VideoJudges.Frame> ffmpeg, List<String> hm) {
    }

    private static final java.util.Map<CodedVideo, Whole> WHOLE = new java.util.concurrent.ConcurrentHashMap<>();

    /** States that the uncut decode is that of the reference decoder, without which nothing below means anything. */
    static void uncut(CaseRun run, CodedVideo video, VideoStreams.Stream stream) throws Exception {
        var uncut = video.uncut;
        run.measure("packets", video.packets.size());
        run.measure("frames", uncut.frames().size());
        run.expect("uncut.clean", uncut.error() == null && uncut.failures() == 0
                && uncut.frames().stream().noneMatch(Decoded.Frame::damaged), "the whole stream decodes with "
                + uncut.failures() + " failures, error " + uncut.error() + ", damaged frames "
                + uncut.frames().stream().filter(Decoded.Frame::damaged).map(Decoded.Frame::pts).toList());
        var ours = uncut.frames().stream().map(frame -> new VideoJudges.Frame(frame.pts(), frame.hash())).toList();
        var whole = WHOLE.get(video);
        if (whole == null) {
            var fields = video.codec == Codec.HEVC && !stream.fields();
            whole = new Whole(VideoJudges.ffmpeg(run, video, List.of(video.packets)).getFirst(), fields
                    ? VideoJudges.hm(run, video, video.packets, video.frameBytes()) : null);
            WHOLE.put(video, whole);
        }
        run.said(Oracle.Tool.FFMPEG);
        var theirs = whole.ffmpeg();
        if (whole.hm() != null) {
            run.said(Oracle.Tool.HMDEC);
            // ffmpeg filters the edges of refreshed slices wrongly, so its samples do not decide here
            run.measure("ffmpeg.differs", ours.equals(theirs) ? 0 : 1);
            var hashes = whole.hm();
            // all but the repeated first packet
            var expected = uncut.frames().subList(0, ours.size() - 1).stream().map(Decoded.Frame::hash).toList();
            run.expect("uncut.reference", hashes.equals(expected), "HM shows " + hashes.size() + " frames, Smalt "
                    + expected.size() + ", first difference at " + difference(hashes, expected));
            // HM lists the frames too, in their order
            // where ffmpeg leaves out frames that HM shows, the others must still have ffmpeg's times
            var known = new HashSet<>(hashes).containsAll(theirs.subList(0, theirs.size() - 1).stream()
                    .map(VideoJudges.Frame::hash).toList());
            var common = ours.stream().filter(frame -> theirs.stream().anyMatch(other -> other.pts() == frame.pts()))
                    .toList();
            run.expect("uncut.times", (ours.size() == theirs.size() || hashes.equals(expected)) && (known
                    ? common.equals(theirs) : common.stream().map(VideoJudges.Frame::pts).toList().equals(theirs
                    .stream().map(VideoJudges.Frame::pts).toList())), "ffmpeg shows " + theirs.size()
                    + " frames, Smalt " + ours.size() + ", of which " + common.size() + " at the same times");
        } else {
            run.expect("uncut.reference", ours.equals(theirs), "ffmpeg shows " + theirs.size() + " frames, Smalt "
                    + ours.size() + ", first difference at " + difference(theirs, ours));
        }
    }

    private static int difference(List<?> left, List<?> right) {
        var index = 0;
        while (index < Math.min(left.size(), right.size()) && left.get(index).equals(right.get(index))) {
            index++;
        }
        return index;
    }

    /**
     * Decodes a stream with each of some faults and states the rules.
     *
     * @param listed whether ffmpeg supports the stream with these faults, so that its list of frames counts
     */
    static void faults(CaseRun run, CodedVideo video, VideoStreams.Stream stream, List<Fault> faults, boolean listed)
            throws Exception {
        if (faults.isEmpty()) {
            throw new IllegalStateException("no fault to try");
        }
        var tally = new Tally();
        var pictures = new ArrayList<String>();
        var lists = listed ? VideoJudges.ffmpeg(run, video, faults.stream().map(Fault::packets).toList()) : null;
        for (var i = 0; i < faults.size(); i++) {
            var fault = faults.get(i);
            var packets = CodedVideo.packets(fault.packets());
            var decoded = Decoded.of(video.codec, packets, 1);
            var picture = fault.name() + " " + picture(video, decoded);
            if (i % THREADED == 0) {
                pictures.add(picture);
            }
            tally.expect("failures", decoded.error() == null, () -> fault.name() + " " + decoded.error());
            var excused = intact(tally, video, fault, decoded, picture + (lists == null || !fault.name().matches("(lost|swapped) .*") ? "" : worse(video, decoded, lists.get(i))));
            silent(tally, video, fault, decoded, picture);
            recovered(tally, video, fault, decoded, picture);
            if (lists != null) {
                times(run, tally, video, stream, fault, decoded, lists.get(i), excused);
            }
            if (i % THREADED == 0) {
                var threaded = Decoded.of(video.codec, packets, 4);
                tally.expect("threads", threaded.failures() == decoded.failures()
                        && samples(threaded).equals(samples(decoded)), () -> picture + " with one thread, "
                        + picture(video, threaded) + " with four" + unlike(video, fault, decoded, threaded));
            }
            if (video.codec == Codec.H264) {
                var tolerant = Decoded.tolerant(packets);
                tally.expect("tolerant", tolerant.failures() == 0 && tolerant.error() == null
                        && samples(tolerant).equals(samples(decoded)), () -> picture + " by default, tolerant "
                        + picture(video, tolerant) + " with " + tolerant.failures() + " failures");
                keyframe(tally, video, fault, tolerant);
            }
        }
        run.measure("faults", faults.size());
        run.measure("pictures", pictures);
        tally.state(run);
    }

    private static List<String> samples(Decoded decoded) {
        return decoded.frames().stream().map(frame -> frame.pts() + " " + frame.hash() + " " + frame.damaged())
                .toList();
    }

    static boolean exact(CodedVideo video, Decoded.Frame frame) {
        var shown = video.frames.get(frame.pts());
        return shown != null && shown.hash().equals(frame.hash());
    }

    /**
     * Names the wrong pictures that are shown as good and that ffmpeg shows right: what they need has arrived. Only where a
     * whole packet is gone or late, for of a broken one the decoders keep different parts.
     */
    private static String worse(CodedVideo video, Decoded decoded, List<VideoJudges.Frame> list) {
        var right = new HashSet<Long>();
        list.stream().filter(frame -> video.frames.containsKey(frame.pts()) && video.frames.get(frame.pts()).hash()
                .equals(frame.hash())).forEach(frame -> right.add(frame.pts()));
        var worse = decoded.frames().stream().filter(frame -> !frame.damaged() && !exact(video, frame)
                && right.contains(frame.pts())).map(Decoded.Frame::pts).toList();
        return worse.isEmpty() ? "" : ", of which ffmpeg shows right " + places(worse);
    }

    /**
     * A frame that is not marked as damaged is the frame of the uncut decode. Only a decoder that cannot know better is
     * excused: nothing was reported before the frame, and ffmpeg sees nothing wrong in the packets up to it either.
     *
     * @return whether it is excused
     */
    private static boolean intact(Tally tally, CodedVideo video, Fault fault, Decoded decoded, String picture)
            throws Exception {
        // what is decoded before the fault cannot be wrong by it, whatever is said of the rest
        // and it is shown, also where the decoder gives up later
        var shown = decoded.frames().stream().map(Decoded.Frame::pts).collect(java.util.stream.Collectors.toSet());
        var gone = fault.late() ? List.<Long>of() : video.frames.entrySet().stream().filter(entry -> entry.getValue().packet()
                < fault.packet() && !shown.contains(entry.getKey())).map(java.util.Map.Entry::getKey).sorted().toList();
        tally.expect("before", fault.late() || gone.isEmpty() && decoded.frames().stream().noneMatch(frame -> (frame.damaged() || !exact(video, frame))
                && video.frames.containsKey(frame.pts()) && video.frames.get(frame.pts()).packet() < fault.packet()), () -> picture + (gone.isEmpty() ? "" : ", missing "
                + places(gone)));
        var warned = fault.late() || fault.evident();
        // the last wrong frame shown as good before the decoder reported anything
        Decoded.Frame unaware = null;
        for (var frame : decoded.frames()) {
            warned |= frame.damaged() || frame.failures() > 0;
            if (frame.damaged() || exact(video, frame)) {
                continue;
            }
            if (warned) {
                tally.expect("intact", false, () -> picture);
                return false;
            }
            unaware = frame;
        }
        if (unaware != null && complaints(video, fault, unaware).isEmpty()) {
            tally.expect("intact.undetectable", false, () -> picture);
            return true;
        }
        tally.expect("intact", unaware == null, () -> picture);
        return false;
    }

    /**
     * A decoder that leaves out the frame of a packet it was given says so, by a failure or by the mark of another
     * frame. An H.264 or HEVC stream that starts late has nothing to report: decoding begins where the format allows
     * it. The decoders that mark nothing reject the packets before that point instead.
     */
    private static void silent(Tally tally, CodedVideo video, Fault fault, Decoded decoded, String picture)
            throws Exception {
        if (fault.late() && video.nal()) {
            return;
        }
        var shown = new HashSet<Long>();
        decoded.frames().forEach(frame -> shown.add(frame.pts()));
        if (decoded.failures() > 0 || decoded.error() != null
                || decoded.frames().stream().anyMatch(Decoded.Frame::damaged)) {
            tally.expect("reported", true, () -> "");
            return;
        }
        var missing = fault.packets().stream().map(CodedVideo.Coded::pts)
                .filter(pts -> video.frames.containsKey(pts) && !shown.contains(pts)).map(pts -> pts / 2).toList();
        // damaged bits may say that nothing is to be shown, which no decoder can doubt
        var hidden = !missing.isEmpty() && !fault.evident() && video.complaints(fault.packets()).isEmpty();
        tally.expect(hidden ? "reported.undetectable" : "reported", missing.isEmpty(), () -> picture
                + " without frames " + missing + ", which arrived, and without a word");
    }

    /** Returns what ffmpeg complains about in the packets up to the one a frame came from. */
    private static String complaints(CodedVideo video, Fault fault, Decoded.Frame frame) throws Exception {
        var packets = fault.packets();
        var end = packets.size();
        for (var i = 0; i < packets.size(); i++) {
            if (packets.get(i).pts() == frame.pts()) {
                end = i + 1;
            }
        }
        return video.complaints(packets.subList(0, end));
    }

    /** From the first point the format promises, every frame is there, exact and not marked. */
    private static void recovered(Tally tally, CodedVideo video, Fault fault, Decoded decoded, String picture) {
        var recovery = video.recovery(fault.intactFrom());
        var frames = new HashMap<Long, Decoded.Frame>();
        decoded.frames().forEach(frame -> frames.put(frame.pts(), frame));
        var missing = new ArrayList<Long>();
        var wrong = new ArrayList<Long>();
        var flagged = new ArrayList<Long>();
        for (var pts : recovery.frames()) {
            var frame = frames.get(pts);
            if (frame == null) {
                missing.add(pts / 2);
            } else if (!exact(video, frame)) {
                wrong.add(pts / 2);
            } else if (frame.damaged()) {
                flagged.add(pts / 2);
            }
        }
        var where = " (" + recovery.start() + " at " + recovery.packet() + ") ";
        tally.expect("recovered.present", missing.isEmpty(), () -> picture + where + "without frames " + missing);
        tally.expect("recovered.exact", wrong.isEmpty(), () -> picture + where + "wrong frames " + wrong);
        tally.expect("recovered.unmarked", flagged.isEmpty(), () -> picture + where + "exact but marked frames "
                + flagged);
    }

    /** The frames are those ffmpeg shows by default, in the same order. */
    private static void times(CaseRun run, Tally tally, CodedVideo video, VideoStreams.Stream stream, Fault fault,
                              Decoded decoded, List<VideoJudges.Frame> list, boolean excused)
            throws Exception {
        var ours = decoded.frames().stream().map(Decoded.Frame::pts).toList();
        var theirs = list.stream().map(VideoJudges.Frame::pts).toList();
        if (ours.equals(theirs)) {
            tally.expect("times", true, () -> "");
            return;
        }
        var more = new ArrayList<>(ours);
        theirs.forEach(more::remove);
        var fewer = new ArrayList<>(theirs);
        ours.forEach(fewer::remove);
        // frames the format promises after this fault are right to show: "recovered" asks for them, whatever ffmpeg
        // does, which does not start at the recovery points of HEVC
        var others = new ArrayList<>(ours);
        for (var promised : video.recovery(fault.intactFrom()).frames()) {
            if (!theirs.contains(promised) && more.remove(promised)) {
                others.remove(promised);
            }
        }
        if (others.equals(theirs)) {
            run.measure("ffmpeg.withholds", fault.name());
            tally.expect("times", true, () -> "");
            return;
        }
        if (video.codec == Codec.HEVC && !stream.fields() && hmAgrees(run, video, fault, decoded)) {
            tally.expect("times", true, () -> "");
            return;
        }
        var second = VideoJudges.second(video.codec);
        if (second != null && VideoJudges.ffmpeg(run, video, List.of(fault.packets()), second).getFirst().stream()
                .map(VideoJudges.Frame::pts).toList().equals(ours)) {
            run.measure("only." + second + ".agrees", fault.name());
            tally.expect("times", true, () -> "");
            return;
        }
        var marked = decoded.frames().stream().anyMatch(frame -> more.contains(frame.pts()) && frame.damaged());
        var wrong = decoded.frames().stream().filter(frame -> more.contains(frame.pts()) && !exact(video, frame)).count();
        var message = fault.name() + ": frames only Smalt shows " + places(more) + ", only ffmpeg " + places(fewer)
                + (more.isEmpty() && fewer.isEmpty() ? ", another order " + places(ours) : "")
                + (more.isEmpty() || !fewer.isEmpty() || marked ? "" : wrong == more.size() ? ", all wrong and unmarked"
                : ", " + wrong + " wrong and unmarked, the others right")
                // a stream that gives several packets one time shows them in no order of times
                + (video.packets.stream().map(CodedVideo.Coded::pts).distinct().count() < video.packets.size() ? often(fault, ours) : (fault.swapped() || ours.stream().sorted().toList().equals(ours) ? "" : ", out of order " + places(ours))
                + (new HashSet<>(ours).size() == ours.size() ? "" : ", some of them twice " + places(ours)));
        if (fewer.isEmpty() && new HashSet<>(ours).size() == ours.size()
                && ours.stream().sorted().toList().equals(ours) && decoded.frames().stream().allMatch(frame ->
                !more.contains(frame.pts()) || !frame.damaged() && exact(video, frame))) {
            // it cannot be wrong to show a frame that is the right one, at its place and as a good one
            run.measure("ffmpeg.leaves.out", message);
            tally.expect("times", true, () -> "");
            return;
        }
        // what Smalt shows more is right or marked, and it leaves out none of ffmpeg's frames
        var honest = decoded.frames().stream().allMatch(frame -> excused || frame.damaged()
                || exact(video, frame)) && !more.isEmpty() && ours.containsAll(theirs)
                && new HashSet<>(ours).size() == ours.size()
                // the times are those of packets that arrived, and in order unless the packets were not
                && fault.packets().stream().map(CodedVideo.Coded::pts).toList().containsAll(more)
                && (fault.swapped() || ordered(video, fault, ours));
        if (!fault.late() && honest) {
            // frames ffmpeg gives up
            tally.expect("times.marked", false, () -> message);
            return;
        }
        var first = fault.late() && honest
                ? video.packets.get(video.frames.get(ours.getFirst()).packet()).unit() : null;
        if (first != null && first.intra() && first.start() == AccessUnits.Start.NONE) {
            // Smalt starts at an I picture the stream promises nothing about, and marks what goes wrong after it
            tally.expect("times.intra-start", false, () -> message);
            return;
        }
        if (fault.swapped() && reordered(ours, theirs)) {
            tally.expect("times.order", false, () -> message);
            return;
        }
        var exact = list.stream().filter(frame -> video.frames.containsKey(frame.pts())
                && video.frames.get(frame.pts()).hash().equals(frame.hash())).map(VideoJudges.Frame::pts).toList();
        if (!video.nal() && more.isEmpty() && !fewer.isEmpty() && decoded.failures() > 0
                && fewer.stream().noneMatch(exact::contains)) {
            // wrong pictures that ffmpeg shows and Smalt reports as failures
            tally.expect("times.withheld", false, () -> message);
            return;
        }
        tally.expect("times", false, () -> message);
    }

    /**
     * Whether frames come in the order of their times. Where the picture that starts the picture order counts anew was
     * lost, those before it and those after it have no common order, but each has its own.
     */
    private static boolean ordered(CodedVideo video, Fault fault, List<Long> frames) {
        var restart = fault.packets().stream().noneMatch(packet -> packet.pts()
                == video.packets.get(fault.packet()).pts()) && video.packets.get(fault.packet()).unit().start()
                == AccessUnits.Start.CLOSED;
        if (!restart) {
            return frames.stream().sorted().toList().equals(frames);
        }
        for (var before : List.of(true, false)) {
            var part = frames.stream().filter(pts -> video.frames.containsKey(pts)
                    && video.frames.get(pts).packet() < fault.packet() == before).toList();
            if (!part.stream().sorted().toList().equals(part)) {
                return false;
            }
        }
        return true;
    }

    /** Whether two lists hold the same frames in another order. */
    private static boolean reordered(List<Long> ours, List<Long> theirs) {
        return ours.stream().sorted().toList().equals(theirs.stream().sorted().toList());
    }

    private static boolean hmAgrees(CaseRun run, CodedVideo video, Fault fault, Decoded decoded) throws Exception {
        List<String> hashes;
        try {
            hashes = VideoJudges.hm(run, video, fault.packets(), video.frameBytes());
        } catch (IllegalStateException refused) {
            // HM ends at many errors, and then ffmpeg's answer stands
            return false;
        }
        if (hashes.size() != decoded.frames().size() - 1) {
            return false;
        }
        // HM gives no times: they are right when every frame has that of a packet and none comes twice. Where one comes too
        // early, as behind a lost picture that the count of the reordered ones relies on, HM has to show just these samples
        var last = Long.MIN_VALUE;
        var ordered = true;
        // some streams give several packets one time
        var times = new ArrayList<>(fault.packets().stream().map(CodedVideo.Coded::pts).toList());
        for (var frame : decoded.frames()) {
            if (!times.remove((Object) frame.pts())) {
                return false;
            }
            ordered &= frame.pts() > last;
            last = frame.pts();
        }
        for (var i = 0; i < hashes.size(); i++) {
            var frame = decoded.frames().get(i);
            if ((!ordered || !video.frames.containsKey(frame.pts()) || exact(video, frame)) && !frame.hash().equals(hashes.get(i))) {
                return false;
            }
        }
        return true;
    }

    /** Says how the pictures of four threads differ from those of one in more than what the wrong ones show. */
    private static String unlike(CodedVideo video, Fault fault, Decoded one, Decoded four) {
        var first = one.frames().stream().map(Decoded.Frame::pts).toList();
        var second = four.frames().stream().map(Decoded.Frame::pts).toList();
        var last = video.frames.keySet().stream().max(Long::compare).orElseThrow();
        var early = four.frames().stream().anyMatch(frame -> !exact(video, frame) && video.frames.containsKey(frame.pts())
                && video.frames.get(frame.pts()).packet() < fault.packet());
        // where the format promises the right picture again and one thread gives it, four give it too
        var promised = video.recovery(fault.intactFrom()).frames();
        var right = new HashSet<Long>();
        one.frames().stream().filter(frame -> exact(video, frame)).forEach(frame -> right.add(frame.pts()));
        var late = four.frames().stream().filter(frame -> !exact(video, frame) && promised.contains(frame.pts())
                && right.contains(frame.pts())).map(Decoded.Frame::pts).toList();
        // pictures that are wrong with one thread too, and wrong in another way
        var hashes = new java.util.HashMap<Long, String>();
        one.frames().forEach(frame -> hashes.put(frame.pts(), frame.hash()));
        var others = four.frames().stream().filter(frame -> !exact(video, frame) && hashes.containsKey(frame.pts())
                && !right.contains(frame.pts()) && !frame.hash().equals(hashes.get(frame.pts()))).count();
        return often(fault, second) + (second.size() >= first.size() ? "" : second.size() == first.size() - 1
                && first.contains(last) && !second.contains(last) ? ", without the last picture" : ", "
                + (first.size() - second.size()) + " fewer") + (early && !fault.late() ? ", wrong before the fault" : "")
                + (late.isEmpty() ? "" : ", wrong again after the recovery " + places(late))
                + (four.failures() == one.failures() ? "" : ", other failures")
                + (second.stream().sorted().toList().equals(second) || !first.stream().sorted().toList().equals(first) ? ""
                : ", out of order " + places(IntStream.range(1, second.size()).filter(index -> second.get(index)
                < second.get(index - 1)).mapToObj(second::get).toList()))
                + (others == 0 ? "" : "; " + others + " of the wrong pictures have other samples than with one thread");
    }

    /** Says which times are shown more often than packets have them. */
    private static String often(Fault fault, List<Long> ours) {
        var left = new ArrayList<>(ours);
        fault.packets().stream().map(CodedVideo.Coded::pts).forEach(left::remove);
        return left.isEmpty() ? "" : ", more often than packets have them " + places(left);
    }

    private static List<Long> places(List<Long> times) {
        return times.stream().map(pts -> pts / 2).toList();
    }

    /**
     * A decoder that asks for a key frame stops once it shows a frame decoded after the last damaged one, from the
     * point on that it can recover at; from a damaged frame to that one it asks.
     */
    private static void keyframe(Tally tally, CodedVideo video, Fault fault, Decoded decoded) {
        var recovered = new HashSet<>(video.recovery(fault.intactFrom()).frames());
        var frames = decoded.frames();
        // the order the packets came in, which is not that of the stream when two were swapped
        var arrival = new HashMap<Long, Integer>();
        for (var i = 0; i < fault.packets().size(); i++) {
            arrival.put(fault.packets().get(i).pts(), i);
        }
        var asking = new ArrayList<Long>();
        var silent = new ArrayList<Long>();
        var last = -1;
        for (var frame : frames) {
            var packet = arrival.get(frame.pts());
            if (packet == null) {
                continue;
            }
            // the decoder may know of good frames decoded later that are due with the same call
            if (frame.damaged() && !frame.keyframeNeeded() && frames.stream().noneMatch(other -> !other.damaged()
                    && other.call() <= frame.call() && arrival.getOrDefault(other.pts(), -1) > packet)) {
                silent.add(frame.pts() / 2);
            }
            if (!exact(video, frame)) {
                last = Math.max(last, packet);
            } else if (frame.keyframeNeeded() && recovered.contains(frame.pts()) && packet > last) {
                asking.add(frame.pts() / 2);
            }
        }
        tally.expect("keyframe.asks", silent.isEmpty(), () -> fault.name() + ": asks for no key frame at the marked "
                + "frames " + silent);
        tally.expect("keyframe", asking.isEmpty(), () -> fault.name() + ": still asks for a key frame at frames "
                + asking);
    }

    /**
     * Draws a decode, one character for each frame of the uncut one: {@code .} exact, {@code d} exact and marked,
     * {@code X} wrong and marked, {@code !} wrong and not marked, {@code -} missing.
     */
    static String picture(CodedVideo video, Decoded decoded) {
        var frames = new HashMap<Long, Decoded.Frame>();
        decoded.frames().forEach(frame -> frames.put(frame.pts(), frame));
        var out = new StringBuilder();
        for (var pts : video.frames.keySet()) {
            var frame = frames.get(pts);
            out.append(frame == null ? '-' : exact(video, frame) ? frame.damaged() ? 'd' : '.'
                    : frame.damaged() ? 'X' : '!');
        }
        return out + (decoded.failures() > 0 ? " " + decoded.failures() + " failures" : "");
    }
}
