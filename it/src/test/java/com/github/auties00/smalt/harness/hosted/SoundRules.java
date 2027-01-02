package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.harness.structured.Starts;
import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.harness.ways.Contents;
import com.github.auties00.smalt.harness.ways.WaysTest;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.metadata.TagWriteOptions;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.PlainSound;
import com.github.auties00.smalt.testkit.harness.Ways;
import com.github.auties00.smalt.transcode.AudioTranscodeOptions;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

/** What holds for every hosted file with a sound, whatever its codec. */
final class SoundRules {
    /** Where a file is entered: near its start, inside, and near its end. */
    /** Half a step of 16 bits, by which two decoders that count in other ways may differ however quiet the sound is. */
    private static final float NOTHING = 1f / 65536;

    private static final double[] PLACES = {0.02, 0.37, 0.71, 0.97};

    /** The containers that hold whole packets and do not say what of them counts (BUGS.md H175). */
    private static final Set<OutputContainer> UNTRIMMED = EnumSet.of(OutputContainer.WAV, OutputContainer.MPEG_TS,
            OutputContainer.ADTS, OutputContainer.AMR);

    /** The containers whose packets are not those of others to the bit, or whose tools list none: another decoder judges them. */
    private static final Set<OutputContainer> LOOSE = EnumSet.complementOf(EnumSet.of(OutputContainer.MP4, OutputContainer.MOV,
            OutputContainer.M4A, OutputContainer.FRAGMENTED_MP4, OutputContainer.MATROSKA, OutputContainer.WEBM, OutputContainer.CAF));

    /** The samples that have to be the same for a sound that is only early or late, and the farthest that is looked for. */
    private static final int WINDOW = 4096;

    private static final int FARTHEST = 12000;

    /** The samples of the longest packets, two of them: 120 ms of Opus. */
    private static final int LONGEST = 2 * 5760;

    private SoundRules() {
        throw new AssertionError();
    }

    /** Plays a file from its start, or states that it is refused. */
    static Pcm play(CaseRun run, Path file, String rule) throws Exception {
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            return Pcm.of(reader);
        } catch (MediaException refused) {
            run.expect(rule, false, "the file is refused: " + refused);
            return null;
        }
    }

    /**
     * States that a sound is that of its reference: the rate, the channels, where it begins and every sample.
     *
     * @param run the run
     * @param played what Smalt plays
     * @param reference the reference
     * @param closeness how near the samples have to be
     * @param name names the reference in the rules
     */
    static void plain(CaseRun run, Pcm played, Pcm reference, Closeness closeness, String name) {
        run.expect(name + ".rate", played.rate() == reference.rate(), played.rate() + " Hz, not " + reference.rate());
        run.expect(name + ".channels", played.channels() == reference.channels(), played.channels() + " channels, not "
                + reference.channels());
        run.measure(name + ".longer", played.frames() - reference.frames());
        for (var channel = 0; channel < Math.min(played.channels(), reference.channels()); channel++) {
            var wrong = closeness.wrong(reference.planes()[channel], played.planes()[channel], 0);
            run.expect(name + ".samples", wrong.isEmpty(), "channel " + channel + ": " + wrong.orElse(""));
        }
    }

    /**
     * States what has to hold for a file whose sound was compared with a reference: the same sound on every other way to it.
     *
     * @param run the run
     * @param file the file
     * @param played its sound
     * @param containers those that have to take a copy of it
     * @param some those that may take it or refuse it
     * @param noisy whether its decoder draws noise, which begins anew where a reader goes on
     */
    static void everywhere(CaseRun run, Path file, Pcm played, Set<OutputContainer> containers,
                           Set<OutputContainer> some, boolean noisy) throws Exception {
        seeks(run, file, played, noisy);
        var ways = Arrays.stream(Ways.Way.values()).filter(way -> way != Ways.Way.FILE).toList();
        ContainerFormat format;
        // the delay that a file states, and that in the head of Opus, which a track repeats only where an edit does
        int[] delays;
        // what one packet of such a sound holds is the choice of every writer
        boolean raw;
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            format = reader.format();
            var head = reader.track().codecConfig().orElse(new byte[0]);
            // the head of Opus states its delay, and a track repeats it only where an edit does
            delays = new int[]{(int) reader.track().skipSamples(), head.length > 11 && reader.track().codec().toString().equals("OPUS")
                    ? (head[10] & 0xFF) + 256 * (head[11] & 0xFF) : 0};
            raw = reader.track().codec().toString().matches("(PCM|S302M).*");
        }
        if (format == ContainerFormat.MPEG_AUDIO) {
            // without a length and a table the duration is an estimate from the first frame, as the documentation says
            var unknown = ways.stream().filter(way -> way.id().endsWith("no-length")).toList();
            WaysTest.agree(run, file, false, unknown, source -> {
                var parts = Contents.audio(source);
                parts.remove("duration");
                return parts;
            });
            ways = ways.stream().filter(way -> !unknown.contains(way)).toList();
        }
        // such a file says its length nowhere, or piece by piece
        var measured = Set.of(ContainerFormat.ADTS, ContainerFormat.OGG, ContainerFormat.MPEG_TS, ContainerFormat.AMR).contains(format)
                || new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.ISO_8859_1).contains("moof");
        WaysTest.agree(run, file, measured, ways, Contents::audio);
        var packets = new Packets(file, new EnumMap<>(Oracle.Tool.class));
        var directory = Files.createTempDirectory(Scratch.directory("hosted"), "sound");
        try {
            var bytes = new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.ISO_8859_1);
            // the packets of these are not split as others split them, or ffprobe takes a tag at the end for one
            var loose = raw || Set.of(ContainerFormat.WAV, ContainerFormat.AIFF, ContainerFormat.ADTS, ContainerFormat.MPEG_TS).contains(
                    format) || format == ContainerFormat.MPEG_AUDIO && bytes.contains("APETAGEX");
            strip(run, file, played, loose ? null : packets, delays, directory);
            copy(run, file, played, packets, containers, some, loose,
                    delays, directory);
        } finally {
            try (var files = Files.list(directory)) {
                for (var left : files.toList()) {
                    Files.delete(left);
                }
            }
            Files.delete(directory);
        }
    }

    /**
     * States that a sound has the length that its file states.
     *
     * @param run the run
     * @param file the file
     * @param played its sound
     * @param format its container and its codec, as {@link PlainSound#stated} takes them
     */
    static void length(CaseRun run, Path file, Pcm played, String format) throws Exception {
        var stated = PlainSound.stated(file, format, played.rate());
        run.measure("stated", stated);
        run.expect("length", stated < 0 || stated == played.frames(), played.frames() + " samples, the file states " + stated);
    }

    /**
     * {@return when the sound of a file begins, or null where nobody says so} ffprobe refuses AAC of a rate that its table does not hold, as 330 sequences
     * of USAC have: they begin at time zero, and every other rule on them stands.
     */
    private static double[] start(CaseRun run, Path file) throws Exception {
        try {
            return Starts.sound(run, file);
        } catch (IllegalStateException refused) {
            run.measure("start.unread", String.valueOf(refused.getMessage()).lines().skip(1).findFirst().orElse("ffprobe does not read the file"));
            return null;
        }
    }

    private static void seeks(CaseRun run, Path file, Pcm played, boolean noisy) throws Exception {
        // a sample whose time is a whole number of microseconds, so that there is one right place to go on
        var step = played.rate() / BigInteger.valueOf(played.rate()).gcd(BigInteger.valueOf(1_000_000)).intValueExact();
        // a place counts from time zero of the file, and the sound may begin later
        var start = start(run, file);
        var late = start == null || start[0] <= start[1] ? 0 : Math.round(1e6 * start[0]);
        // the time at which a late sound begins is rounded, to a millisecond in Matroska, and so is the sample that it stands for
        var open = late == 0 ? 0 : (int) Math.ceil(start[1] * played.rate()) + 1;
        // that is the same for every seek of a file
        Integer moved = null;
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            run.expect("seek.can", reader.isSeekable(), "the reader of a file cannot seek");
            if (!reader.isSeekable()) {
                return;
            }
            // from the back to the front and ahead again, as the reader keeps what it passed
            if (late > 0) {
                run.measure("seek.late", late);
                reader.seek(0);
                same(run, "seek", Pcm.of(reader), played, 0, "from time zero of the file");
            }
            for (var place : new double[]{PLACES[3], PLACES[1], PLACES[0], PLACES[2], 0}) {
                var sample = (int) (played.frames() * place) / step * step;
                Pcm sound;
                try {
                    reader.seek(late + sample * 1_000_000L / played.rate());
                    sound = Pcm.of(reader);
                } catch (MediaException refused) {
                    run.expect("seek.reads", false, "to sample " + sample + ": " + refused);
                    continue;
                }
                for (var apart = 0; open > 0 && apart <= open; apart++) {
                    var ahead = equal(sound, played, sample + apart);
                    if (ahead || sample >= apart && equal(sound, played, sample - apart)) {
                        var there = ahead ? apart : -apart;
                        moved = moved == null ? there : moved;
                        run.expect("seek.steady", Math.abs(there - moved) <= 1, "one seek goes on " + moved + " samples off its place, and another one " + there);
                        sample += there;
                        break;
                    }
                }
                if (reader.track().codec().toString().matches("AMR.*|OPUS") && sample > 0 && !equal(sound, played, sample)) {
                    converges(run, sound, played, sample);
                } else if (noisy && sample > 0 && !equal(sound, played, sample)) {
                    run.expect("seek.length", sound.frames() == played.frames() - sample, sound.frames() + " samples from "
                            + sample + " of " + played.frames());
                    if (sound.frames() != played.frames() - sample) {
                        // with another length there is no sample that stands for another one
                        continue;
                    }
                    // what is noise shows from two starts of it
                    var again = new float[sound.frames()];
                    reader.seek(late + (sample - step) * 1_000_000L / played.rate());
                    var before = Pcm.of(reader).planes();
                    for (var channel = 0; channel < sound.channels(); channel++) {
                        System.arraycopy(before[channel], Math.min(step, before[channel].length), again, 0, Math.clamp(before[channel].length - step, 0,
                                again.length));
                        Noise.judge(run, "seek", sound.planes()[channel], Arrays.copyOfRange(played.planes()[channel], sample, played
                                .frames()), again);
                    }
                } else {
                    same(run, "seek", sound, played, sample, "from sample " + sample);
                }
            }
            try {
                reader.seek(late + (late > 0 ? 2_000 : 0) + (played.frames() + step) / step * step * 1_000_000L / played.rate());
                run.expect("seek.end", reader.read() == null, "there is sound behind the end");
            } catch (MediaException refused) {
                run.expect("seek.reads", false, "to the end: " + refused);
            }
        }
    }

    /**
     * States that a sound comes near the one played from the start within half a second, as the documentation says of Opus and AMR, whose
     * decoders go on from what they decoded before: from then on what is apart is a tenth of each half second that is louder than a hiss.
     */
    private static void converges(CaseRun run, Pcm sound, Pcm played, int sample) {
        run.expect("seek.length", sound.frames() == played.frames() - sample, sound.frames() + " samples from " + sample + " of " + played.frames());
        var half = played.rate() / 2;
        var worst = 0.0;
        for (var channel = 0; channel < sound.channels(); channel++) {
            var ours = sound.planes()[channel];
            var theirs = played.planes()[channel];
            for (var from = half; from + half <= Math.min(ours.length, theirs.length - sample); from += half) {
                var apart = 0.0;
                var loud = 0.0;
                for (var index = from; index < from + half; index++) {
                    apart += Math.pow(ours[index] - theirs[sample + index], 2);
                    loud += Math.pow(theirs[sample + index], 2);
                }
                worst = loud / half > 1e-5 ? Math.max(worst, Math.sqrt(apart / loud)) : worst;
            }
        }
        run.measure("seek.apart", worst);
        run.expect("seek.converges", worst <= 0.1, "half a second behind the place the sound is still " + worst + " of itself apart");
    }

    /**
     * States that a sound is another one, or holds it behind the delay of its codec and before the rest of its last packets, where
     * a container has no place for either.
     */
    private static void untrimmed(CaseRun run, String rule, Pcm sound, Pcm played, int[] delays, boolean open, String where) {
        if (!open || sound.frames() <= played.frames()) {
            same(run, rule, sound, played, 0, where);
            return;
        }
        var excess = sound.frames() - played.frames();
        // one reader takes the delay off by itself, and another plays it
        var delay = IntStream.of(delays[0], delays[1], 0).filter(front -> front <= excess && equal(played, sound, front, played.frames()))
                .findFirst().orElse(delays[0]);
        run.measure(rule + ".untrimmed", excess);
        run.expect(rule + ".length", sound.frames() - played.frames() - delay >= 0 && sound.frames() - played.frames() - delay
                <= LONGEST, where + ": " + sound.frames() + " samples, of which " + delay + " lie before the " + played.frames());
        var planes = Arrays.stream(sound.planes()).map(plane -> Arrays.copyOfRange(plane, delay, delay + played.frames()))
                .toArray(float[][]::new);
        same(run, rule, new Pcm(sound.rate(), planes, sound.speakers()), played, 0, where + " behind its delay");
    }

    /** {@return whether some samples of a sound lie in another one from a place on} */
    private static boolean equal(Pcm sound, Pcm other, int from, int length) {
        for (var channel = 0; channel < sound.channels(); channel++) {
            if (Arrays.mismatch(sound.planes()[channel], 0, length, other.planes()[channel], from, from + length) >= 0) {
                return false;
            }
        }
        return sound.channels() == other.channels();
    }

    private static boolean equal(Pcm sound, Pcm played, int from) {
        for (var channel = 0; channel < sound.channels(); channel++) {
            if (sound.frames() != played.frames() - from || Arrays.mismatch(sound.planes()[channel], 0, sound.frames(), played
                    .planes()[channel], from, played.frames()) >= 0) {
                return false;
            }
        }
        return true;
    }

    /** States that a sound is another one from a sample on, to the bit. */
    private static void same(CaseRun run, String rule, Pcm sound, Pcm played, int from, String where) {
        run.expect(rule + ".format", sound.rate() == played.rate() && sound.speakers().equals(played.speakers()), where + ": "
                + sound.rate() + " Hz " + sound.speakers() + ", not " + played.rate() + " Hz " + played.speakers());
        run.expect(rule + ".length", sound.frames() == played.frames() - from, where + ": " + sound.frames() + " samples, not "
                + (played.frames() - from));
        for (var channel = 0; channel < Math.min(sound.channels(), played.channels()); channel++) {
            var ours = sound.planes()[channel];
            var theirs = played.planes()[channel];
            var at = Arrays.mismatch(ours, 0, Math.min(ours.length, theirs.length - from), theirs, from, Math.min(theirs.length,
                    from + ours.length));
            // another decoder of samples that are no numbers of its own may give nothing for next to nothing
            while (at >= 0 && at < Math.min(ours.length, theirs.length - from) && rule.endsWith(".ffmpeg") && Math.abs(ours[at] - theirs[from + at]) < NOTHING) {
                var next = Arrays.mismatch(ours, at + 1, Math.min(ours.length, theirs.length - from), theirs, from + at + 1, Math.min(theirs.length, from
                        + ours.length));
                at = next < 0 ? -1 : at + 1 + next;
            }
            run.expect(rule + ".samples", at < 0, at < 0 ? "" : where + ": channel " + channel + differs(ours, theirs, from, at));
        }
    }

    /**
     * Says how a sound goes on that is another one from a sample on: whole but early or late, if that is all, so that one fault can be told from
     * another in the same file, and else the first sample that differs.
     */
    private static String differs(float[] ours, float[] theirs, int from, int at) {
        // behind the place, as a window may reach across it
        var start = at + WINDOW;
        for (var shift = 1; shift <= FARTHEST; shift++) {
            for (var late : new int[]{shift, -shift}) {
                if (late > 0 ? follows(ours, start + late, theirs, from + start) : follows(ours, start, theirs, from + start - late)) {
                    return " plays " + shift + " samples " + (late > 0 ? "late" : "early") + " behind sample " + at;
                }
            }
        }
        return " differs from sample " + at + " on, " + ours[at] + ", not " + theirs[from + at];
    }

    /** {@return whether some thousand samples are the same, and not silent} */
    private static boolean follows(float[] ours, int place, float[] theirs, int other) {
        if (place < 0 || place + WINDOW > ours.length || other < 0 || other + WINDOW > theirs.length || ours[place] != theirs[other]) {
            return false;
        }
        var loud = false;
        for (var index = 0; index < WINDOW; index++) {
            if (ours[place + index] != theirs[other + index]) {
                return false;
            }
            loud |= ours[place + index] != 0;
        }
        return loud;
    }

    /** Takes the place or all tags out of a copy of a file; returns whether Smalt does, for there are packets it may not touch. */
    static boolean edited(CaseRun run, String rule, Path file, Path target, boolean all) throws Exception {
        try {
            if (all) {
                TagEditor.write(target, MediaTags.empty(), TagWriteOptions.builder().preserveUnknown(false).build());
            } else {
                TagEditor.stripLocation(target);
            }
            return true;
        } catch (MediaException.Unsupported refusal) {
            run.measure(rule + ".refused", refusal.toString());
            run.expect(rule + ".takes", String.valueOf(refusal.getMessage()).matches("(?s).*(carry Reed-Solomon parity|no Vorbis, Opus or FLAC stream to tag).*"),
                    "refused: " + refusal);
            run.expect(rule + ".untouched", Files.mismatch(file, target) < 0, "a refused file is another one afterwards");
            return false;
        } catch (MediaException.Malformed refusal) {
            run.expect(rule + ".takes", false, "refused: " + refusal);
            return false;
        }
    }

    /** States that what the caller cannot know of a file is refused as {@link MediaException}, and no other way. */
    static void kind(CaseRun run, String rule, Exception refusal) {
        run.expect(rule + ".kind", refusal instanceof MediaException || refusal instanceof IllegalArgumentException && String.valueOf(refusal.getMessage())
                .matches("(?s).*(files cannot|cannot carry|cannot hold).*"), "the wrong kind of refusal: " + refusal);
    }

    private static void strip(CaseRun run, Path file, Pcm played, Packets packets, int[] delays, Path directory) throws Exception {
        var name = file.getFileName().toString();
        for (var all : new boolean[]{false, true}) {
            var rule = all ? "strip-tags" : "strip-location";
            var target = directory.resolve(rule + name.substring(name.lastIndexOf('.')));
            Files.copy(file, target);
            if (!edited(run, rule, file, target, all)) {
                continue;
            }
            kept(run, rule, target, played, packets);
            if (packets == null) {
                outside(run, rule, file, target, delays);
            }
        }
    }

    private static void copy(CaseRun run, Path file, Pcm played, Packets packets, Set<OutputContainer> containers,
                             Set<OutputContainer> some, boolean loose, int[] delays, Path directory) throws Exception {
        var refused = new ArrayList<String>();
        for (var container : OutputContainer.values()) {
            var rule = "copy-" + container.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
            var target = directory.resolve(rule + "." + container.extension());
            try (var sink = MediaSink.of(target)) {
                Transcoder.transcode(MediaSource.of(file), sink, TranscodeOptions.remux(container).toBuilder().audio(
                        AudioTranscodeOptions.copy()).build());
                sink.finish();
            } catch (MediaException | RuntimeException refusal) {
                refused.add(container + ": " + refusal);
                kind(run, rule, refusal);
                run.expect(rule + ".takes", !containers.contains(container), "refused: " + refusal);
                continue;
            }
            run.expect(rule + ".refuses", containers.contains(container) || some.contains(container), "a container that has no form for the codec took it");
            if (LOOSE.contains(container) || loose) {
                // the packets have a header of their own there, and some another first element: another decoder plays both
                var heard = outside(run, rule, file, target, delays);
                var sound = play(run, target, rule + ".opens");
                if (sound != null && container == OutputContainer.MPEG_TS && sound.frames() == heard && heard < played.frames()) {
                    // a last packet that is cut off has no length of its own there, and ffmpeg plays none of it in the file either
                    run.measure(rule + ".cut", played.frames() - heard);
                    same(run, rule, sound, new Pcm(played.rate(), Arrays.stream(played.planes()).map(plane -> Arrays.copyOf(plane,
                            heard)).toArray(float[][]::new), played.speakers()), 0, "the sound before its cut packet");
                } else if (sound != null) {
                    untrimmed(run, rule, sound, played, delays, UNTRIMMED.contains(container), "the whole sound");
                }
            } else {
                kept(run, rule, target, played, packets);
            }
        }
        run.measure("refused", refused);
    }

    private static void kept(CaseRun run, String rule, Path target, Pcm played, Packets packets) throws Exception {
        if (packets != null) {
            packets.compare(run, rule, target);
        }
        var sound = play(run, target, rule + ".opens");
        if (sound != null) {
            same(run, rule, sound, played, 0, "the whole sound");
        }
    }

    /** States that ffmpeg plays from a copy what it plays from the file, and returns how many samples those are, or -1. */
    private static int outside(CaseRun run, String rule, Path file, Path target, int[] delays) throws Exception {
        var sounds = new ArrayList<Pcm>();
        for (var one : List.of(file, target)) {
            try {
                sounds.add(Outside.ffmpeg(run, one));
            } catch (IllegalStateException refused) {
                run.measure(rule + ".unread", "ffmpeg does not play " + (one == file ? "the file" : "the copy") + ": "
                        + refused.getMessage().strip());
                return -1;
            }
        }
        if (sounds.getLast().frames() == 0) {
            // it opens the copy and finds no packet in it, as for FLAC of some depths in WAV
            run.measure(rule + ".unread", "ffmpeg plays nothing of the copy");
            return -1;
        }
        untrimmed(run, rule + ".ffmpeg", sounds.getLast(), sounds.getFirst(), delays, true, "the whole sound in ffmpeg");
        return sounds.getFirst().frames();
    }

    /** What the outside tools find in the file itself, each asked once. */
    /** Whether the sound of a file is Opus with a delay in its head that is longer than a packet may be, 120 ms. */
    private static boolean opus(CaseRun run, Path file) throws Exception {
        try (var demuxer = com.github.auties00.smalt.container.Containers.openDemuxer(MediaSource.of(file))) {
            return demuxer.tracks().stream().anyMatch(track -> track instanceof com.github.auties00.smalt.track.AudioTrack sound && sound.codec()
                    .toString().equals("OPUS") && sound.codecConfig().isPresent() && sound.codecConfig().get().length > 11
                    && ((sound.codecConfig().get()[10] & 0xFF) | (sound.codecConfig().get()[11] & 0xFF) << 8) > 5760);
        }
    }

    private record Packets(Path file, Map<Oracle.Tool, Optional<Listing>> listings) {
        void compare(CaseRun run, String rule, Path target) throws Exception {
            for (var tool : List.of(Oracle.Tool.FFPROBE, Oracle.Tool.GPAC)) {
                if (!listings.containsKey(tool)) {
                    listings.put(tool, Listing.of(run, file, tool));
                }
                var before = listings.get(tool);
                var after = before.isEmpty() ? Optional.<Listing>empty() : Listing.of(run, target, tool);
                if (after.isPresent()) {
                    var expected = before.get().packets();
                    var found = after.get().packets();
                    var at = 0;
                    while (at < Math.min(found.size(), expected.size()) && found.get(at).equals(expected.get(at))) {
                        at++;
                    }
                    if (!found.equals(expected) && tool == Oracle.Tool.FFPROBE) {
                        // behind the end that an edit states ffprobe lists nothing more, and a copy that states no end holds all
                        var all = Listing.unedited(run, file);
                        if (found.equals(all)) {
                            run.measure(rule + ".behind-the-end", all.size() - expected.size());
                            expected = all;
                        } else if (found.size() < all.size() && all.subList(all.size() - found.size(), all.size()).equals(found) && opus(run, file)) {
                            // packets of Opus that lie wholly before the start may stay behind: that the sound is the same is a rule of its own
                            run.measure(rule + ".before-the-start", all.size() - found.size());
                            expected = found;
                        }
                    }
                    run.expect(rule + ".packets", found.equals(expected), tool.executable() + " finds " + found.size()
                            + " packets of " + expected.size() + ", the first other one is " + at);
                    return;
                }
            }
            // then the samples that Smalt decodes from the copy stand alone
            run.measure(rule + ".unread", "no outside tool lists the packets of both files");
        }
    }
}
