package com.github.auties00.smalt.harness.structured;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.PlainSound;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.video.VideoReader;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import com.github.auties00.smalt.track.Packet;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.OptionalDouble;

/**
 * What ffmpeg plays of a file and of what Smalt made of it, and what Smalt plays after a seek at the times that ffprobe
 * reads. Neither side trusts Smalt's own reading of the file, which would be wrong in the same way twice.
 */
final class Outside {
    /** The most samples that one container plays before the sound and another leaves out: two frames of HE-AAC, and Opus. */
    private static final int PRIMING = 4096 + 960;

    /** The stretch that a shift is found by, in samples. */
    private static final int STRETCH = 8192;

    /** The samples of the longest packet. */
    private static final int PACKET = 1536;

    /** What rounding to 16 bits and between two decoders of one standard adds, as a share of the energy. */
    private static final double ROUNDING = 1e-5;

    /** What the numbers of a sample add, with a third of a step of 16 bits as the quietest sound. */
    private static final double NOTHING = 1e-9;

    /** What a decoder that has not settled, or draws noise of its own, may add where only the place is asked for. */
    private static final double PLACE = 0.05;

    private Outside() {
        throw new AssertionError();
    }

    /** States that an edit left every picture, every sample and every packet at its place: ffmpeg gives the same lines. */
    static void untouched(CaseRun run, Path before, Path after) throws IOException {
        for (var copies : List.of(false, true)) {
            var was = lines(run, before, copies);
            var is = lines(run, after, copies);
            var at = 0;
            while (at < Math.min(was.size(), is.size()) && was.get(at).equals(is.get(at))) {
                at++;
            }
            run.expect(copies ? "ffmpeg.packets" : "ffmpeg.played", was.equals(is), "ffmpeg gives " + is.size()
                    + " lines, before the edit " + was.size() + ", the first " + at + " the same" + (at > 0 && at == was.size() - 1
                    ? ", so all but the last" : at == was.size() ? ", so all, and more" : ""));
        }
    }

    /** States that ffprobe finds the packets in a track that were written into it, byte for byte and in their order. */
    static void held(CaseRun run, Path file, Starts.Which which, List<Packet> written) throws Exception {
        var found = packets(run, file, which);
        var digest = MessageDigest.getInstance("MD5");
        var given = written.stream().map(packet -> {
            digest.update(packet.data());
            return HexFormat.of().formatHex(digest.digest());
        }).toList();
        run.expect("ffprobe." + which.id(), given.equals(found), "ffprobe finds " + found.size() + " packets, " + given.size()
                + " were written, the first " + same(given, found) + " the same");
    }

    /** States that ffmpeg plays as much of a sound as of the same packets alone, but for a tick of a clock at both ends. */
    static void ends(CaseRun run, Path file, Starts.Which track, Path alone, int rate) throws IOException {
        var channels = channels(run, file, track.rank());
        var here = sound(run, file, track.rank(), channels);
        var there = sound(run, alone, 0, channels);
        Skip.when(here == null || there == null, "input:no-judge", "ffmpeg plays nothing of a second sound");
        run.expect("ffmpeg." + track.id() + "-ends", Math.abs(here.length - there.length) / channels <= 2 * rate / 1000 + 2,
                "ffmpeg plays " + here.length / channels + " samples of the " + track.text() + ", " + there.length / channels
                        + " of the same sound alone");
    }

    private static List<String> lines(CaseRun run, Path file, boolean copies) throws IOException {
        var arguments = new ArrayList<>(List.of("-v", "error", "-i", file.toString(), "-map", "0:v?", "-map", "0:a?",
                "-fps_mode", "passthrough"));
        if (copies) {
            arguments.addAll(List.of("-c", "copy"));
        }
        arguments.addAll(List.of("-f", "framemd5", "-"));
        return new String(run.judge(Oracle.Tool.FFMPEG, arguments.toArray(String[]::new)), StandardCharsets.UTF_8).lines()
                .filter(line -> !line.startsWith("#"))
                // the first packet of an Ogg file carries its tags, which an edit changes
                .map(line -> line.replaceFirst(", S=.*", "")).toList();
    }

    /**
     * States that ffmpeg plays the same of a file and of a copy in another container, whose start and end are the business
     * of other rules: containers differ in what they say about the priming, so one shift is looked for.
     *
     * @param tracks the tracks, by their kind and rank in the file, in the order of the copy
     */
    static void alike(CaseRun run, Path before, Path after, List<Starts.Which> tracks) throws Exception {
        for (var track : tracks) {
            if (track.kind() == TrackKind.VIDEO) {
                var was = pictures(run, before, track.rank());
                var is = pictures(run, after, track.rank());
                Skip.when(was.isEmpty(), "input:no-judge", "ffmpeg decodes no picture of the original");
                run.expect("ffmpeg." + track.id(), was.equals(is), "ffmpeg shows " + is.size() + " pictures of the copy, "
                        + was.size() + " of the original" + (was.size() == is.size() ? ", others" : ""));
            } else {
                // the steps that compare copies in detail look at the first of a kind
                sounds(run, before, before, after, track, ROUNDING, track.rank() > 0 ? rate(run, before, track.rank()) : 0, List.of("alac", "flac",
                        "pcm").contains(name(run, before, track.rank()).toString().replaceFirst("_.*", "")), -1);
            }
            if (track.rank() > 0) {
                second(run, before, after, track);
            }
        }
    }

    /** States that a second track is copied packet for packet, and as far from the first of its kind as it was. */
    private static void second(CaseRun run, Path before, Path after, Starts.Which track) throws Exception {
        // a transport stream has its own form of some packets, and a clock that ffprobe reads from its first one
        if (Stream.of(before, after).anyMatch(file -> file.toString().endsWith(".ts"))) {
            return;
        }
        var was = packets(run, before, track);
        var is = packets(run, after, track);
        run.expect("ffprobe." + track.id(), was.equals(is), "ffprobe finds " + is.size() + " packets, " + was.size()
                + " in the original, the first " + same(was, is) + " the same");
        var first = new Starts.Which(track.kind(), 0);
        var starts = new double[2];
        var ticks = 2e-6;
        for (var file : List.of(before, after)) {
            var one = Starts.theirs(run, file, first);
            var other = Starts.theirs(run, file, track);
            Skip.when(one == null || other == null, "input:no-judge", "ffprobe finds no time of the first packet of a sound");
            starts[file.equals(before) ? 0 : 1] = other[0] - one[0];
            ticks += one[1] + other[1];
        }
        run.expect("start." + track.id() + "-kept", Math.abs(starts[1] - starts[0]) <= ticks, "the " + track.id().replace('-',
                ' ') + " began " + Math.round(starts[0] * 1e6) + " us after the first and begins " + Math.round(starts[1] * 1e6)
                + " us after it");
    }

    /** The MD5 of each packet that ffprobe finds in a track. */
    private static List<String> packets(CaseRun run, Path file, Starts.Which which) throws Exception {
        return Json.list(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_data_hash", "MD5",
                "-select_streams", (which.kind() == TrackKind.AUDIO ? "a:" : "v:") + which.rank(), "-show_entries",
                "packet=data_hash", file.toString()), "packets").stream().map(packet -> String.valueOf((Object) Json.at(packet,
                "data_hash")).replaceFirst("MD5:", "")).toList();
    }

    private static long same(List<String> some, List<String> others) {
        return IntStream.range(0, Math.min(some.size(), others.size())).takeWhile(index -> some.get(index).equals(others.get(
                index))).count();
    }

    /**
     * States that ffmpeg plays the same of a sound and of what Smalt decoded of it and coded without loss.
     *
     * @param before what ffmpeg is given of the original
     * @param stating the original, which says what is left out at its start
     * @param settled whether the codec defines its samples, but for rounding
     * @param coded the samples that were coded, or -1; of some files ffmpeg plays more
     */
    static void decoded(CaseRun run, Path before, Path stating, Path after, Starts.Which track, boolean settled, long coded)
            throws Exception {
        sounds(run, before, stating, after, track, settled ? ROUNDING : PLACE, rate(run, before, track.rank()), true, coded);
    }

    private static void sounds(CaseRun run, Path before, Path stating, Path after, Starts.Which track, double most, int rate, boolean exact,
                               long coded)
            throws Exception {
        var channels = channels(run, before, track.rank());
        // an edit that ffmpeg misreads would take off more than the file says
        var edits = exact && rate > 0 && track.rank() == 0 && Stream.of(".mp4", ".mov", ".m4a").anyMatch(before.toString()
                ::endsWith) ? PlainSound.edit(before, rate).toArray(String[]::new) : new String[0];
        var was = sound(run, before, track.rank(), channels, 0, 0, edits);
        Skip.when(was == null, "input:no-judge", "ffmpeg plays nothing of the original");
        var is = sound(run, after, track.rank(), channels);
        Skip.when(is == null, "input:no-judge", "ffmpeg plays nothing of the copy");
        // nothing is rounded between two codecs that keep every bit, unless a sound of more bits becomes one of 16
        var codec = name(run, before, track.rank()).toString().replaceFirst("_.*", "");
        var kept = exact && List.of("alac", "flac", "pcm").contains(codec);
        var fewer = kept && fine(was) && !fine(is);
        var limit = kept && !fewer ? NOTHING : most;
        var shift = shift(was, is, channels, limit);
        var worst = worst(was, is, channels, shift);
        if (fewer && worst <= limit && !rounded(was, is, channels, shift)) {
            // each sample is the nearest of 16 bits, however loud the sound is
            limit = NOTHING;
        } else if (exact && most == PLACE && worst <= limit && shift == 0) {
            // each decoder of AC-3 draws the coefficients that were not coded, the others are the same in all
            var bare = Files.createTempFile(Scratch.directory("structured"), "bare-", "." + codec);
            try {
                Files.write(bare, run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", before.toString(), "-map", "0:a:"
                        + track.rank(), "-c", "copy", "-f", codec, "-"));
                PlainSound.coded(run, bare, codec, is, channels, rate(run, before, track.rank()), was);
            } finally {
                Files.delete(bare);
            }
        }
        // of a sound of a few samples ffmpeg plays the priming of one file and the end of the last packet of the other
        Skip.when(worst > limit && !exact && Math.min(was.length, is.length) / channels - 1024 < 128 && packets(run, before,
                track).equals(packets(run, after, track)), "input:no-judge",
                "the packets are the same, and of less than 128 samples ffmpeg plays other ends");
        var silent = worst <= limit || rate == 0 ? "" : PlainSound.silence(run, before, track.rank(), is, is.length
                / channels, was, channels, rate);
        run.expect("ffmpeg." + track.id(), worst <= limit, "what ffmpeg plays of the copy differs by " + Math.round(
                -10 * Math.log10(worst)) + " dB from what it plays of the original, shifted by " + shift + " samples" + silent);
        if (exact && rate > 0 && worst <= limit) {
            // the length says nothing of a start that is lost where silence fills the end
            run.expect("ffmpeg." + track.id() + "-shift", shift == 0 || -shift == left(stating, track.rank(), rate) && whole(run,
                    before, track.rank(), channels, was, edits), "what ffmpeg plays of the copy lies " + shift
                    + " samples later than in the original");
        }
        if (rate > 0) {
            // what is coded without loss has every sample, or those that the file states where ffmpeg plays whole packets; of
            // a coded sound two containers play the priming or not
            // the coder's own length is right only if the priming went, or never was played: else as much is missing at the end
            var kind = (Stream.of(".mp4", ".mov", ".m4a").anyMatch(before.toString()::endsWith) ? "mp4/" : Stream.of(".mkv",
                    ".webm").anyMatch(before.toString()::endsWith) ? "matroska/" : "/") + name(run, before, track.rank());
            var frames = is.length / channels;
            var stated = exact && track.rank() == 0 ? PlainSound.stated(before, kind, rate) : -1;
            var rounded = !silent.isEmpty() ? "" : exact && frames == (track.rank() == 0 ? PlainSound.rounded(before, kind, rate) : kind.startsWith(
                    "matroska/") ? PlainSound.rounded(before, track.rank(), rate) : -1)
                    ? ", which is the rounded length of the original" : exact && frames < was.length / channels && begins(run, before,
                    track.rank(), rate, frames) ? ", which is where its last packet begins" : exact && track.rank() == 0 && kind.equals(
                    "matroska/opus") ? PlainSound.twice(before, rate, frames) : exact && track.rank() > 0 && kind.equals("matroska/opus")
                    && was.length / channels - frames == padding(run, before, track.rank()) ? ", less the padding of its last block once more" : "";
            run.expect("ffmpeg." + track.id() + "-length", Math.abs(is.length - was.length) / channels <= (exact ? 0
                    : PRIMING) || (track.rank() == 0 || kind.endsWith("/opus") || kind.equals("mp4/aac")) && frames == coded
                    && is.length < was.length && (shift < 0 || codec.equals("vorbis") || !whole(run, before, track.rank(), channels,
                    was, edits)) || stated > 0 && frames == stated, "ffmpeg plays " + frames
                    + " samples, of the original " + was.length / channels + silent + rounded);
        }
    }

    /**
     * The samples that a file says to leave out at the start of a sound. Of a second one only Smalt reads it here, but what
     * it says counts only where ffmpeg is seen to leave out nothing.
     */
    private static long left(Path file, int rank, int rate) throws Exception {
        if (rank == 0) {
            var name = file.toString();
            var stated = name.endsWith(".ts") ? PlainSound.trimmed(file) : name.endsWith(".caf") ? PlainSound.primed(file)
                    : Stream.of(".mp4", ".mov", ".m4a").anyMatch(name::endsWith) ? PlainSound.edited(file, rate) : Stream
                    .of(".mkv", ".webm").anyMatch(name::endsWith) ? PlainSound.delay(file, rate) : 0;
            if (stated > 0) {
                return stated;
            }
        }
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            var track = demuxer.tracks().stream().filter(AudioTrack.class::isInstance).map(AudioTrack.class::cast).skip(rank)
                    .findFirst().orElseThrow();
            return skipped(track);
        }
    }

    private static long skipped(AudioTrack track) {
        var config = track.codecConfig().orElse(new byte[0]);
        // the head of Opus states it where the track does not (RFC 7845 section 5.1)
        return track.skipSamples() == 0 && track.codec() == Codec.OPUS && config.length > 11 ? config[10] & 0xFF
                | (config[11] & 0xFF) << 8 : track.skipSamples();
    }

    /** Whether ffmpeg plays a sound from the first sample of its first packet on, whatever the file says to leave out. */
    private static boolean whole(CaseRun run, Path file, int rank, int channels, float[] played, String... edits)
            throws IOException {
        var all = sound(run, file, rank, channels, 0, 0, Stream.concat(Stream.of("-flags2", "+skip_manual"), Stream.of(edits))
                .toArray(String[]::new));
        return all != null && all.length >= played.length && IntStream.range(0, Math.min(played.length, 4096 * channels)).allMatch(
                index -> all[index] == played[index]);
    }

    /** Whether the last packet of a sound begins at a sample, by the time that ffprobe gives it. */
    private static boolean begins(CaseRun run, Path file, int rank, int rate, int sample) throws IOException {
        var packets = Json.list(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-select_streams", "a:" + rank,
                "-show_entries", "packet=pts_time", file.toString()), "packets");
        var time = packets.isEmpty() ? null : Json.at(packets.getLast(), "pts_time");
        return time != null && Math.round(Double.parseDouble(time.toString()) * rate) == sample;
    }

    /** The containers of which ffprobe guesses the length, or counts the packets of a CAF file whole. */
    static final List<OutputContainer> GUESSED = List.of(OutputContainer.ADTS, OutputContainer.AMR, OutputContainer.MP3,
            OutputContainer.MPEG_TS, OutputContainer.CAF);

    /**
     * States that a file whose length ffprobe guesses lasts about as long as its packets, from the first to the end of the
     * last: a coder's delay, a packet and the interleaving of a transport stream lie within {@value #ROUGH} us.
     */
    static void roughly(CaseRun run, Path file) throws Exception {
        var first = Double.MAX_VALUE;
        var last = 0.0;
        var before = Double.NaN;
        for (var packet : Json.list(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_entries",
                "packet=pts_time,duration_time", file.toString()), "packets")) {
            if (Json.at(packet, "pts_time") instanceof Object time) {
                var at = Double.parseDouble(time.toString());
                var lasts = Json.at(packet, "duration_time");
                first = Math.min(first, at);
                // the packets of a CAF file have no length there, so the last is taken for as long as the one before it
                last = Math.max(last, at + (lasts != null ? Double.parseDouble(lasts.toString()) : at > before ? at - before : 0));
                before = at;
            }
        }
        Skip.when(first > last, "input:no-judge", "ffprobe finds no time of a packet of the file");
        long ours;
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            ours = demuxer.durationMicros();
        }
        var theirs = Math.round((last - first) * 1e6);
        run.measure("duration.roughly", ours - theirs);
        run.expect("file-roughly", Math.abs(ours - theirs) <= ROUGH, "the file lasts " + (ours < 0 ? "no known time" : ours
                + " us") + ", its packets by ffprobe " + theirs + ": " + (ours - theirs));
    }

    private static final long ROUGH = 100_000;

    /** States that a file lasts as long by Smalt as by ffprobe. */
    static void lasting(CaseRun run, Path file, OutputContainer container) throws Exception {
        var found = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_entries", "format=duration,start_time:stream=duration,start_time",
                file.toString());
        var stated = Json.at(found, "format", "duration");
        Skip.when(stated == null, "input:no-judge", "ffprobe finds no duration of the file");
        long ours;
        // ffprobe counts an MP4 file from its first packet on, Smalt from zero
        long start;
        // what ffprobe counts otherwise: a sound with its delay in Ogg and in fragments
        var others = new ArrayList<Long>();
        var longest = 0L;
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            ours = demuxer.durationMicros();
            // the start of what is played, or of what is decoded before it
            start = List.of(OutputContainer.MP4, OutputContainer.MOV, OutputContainer.M4A).contains(container)
                    && Json.at(found, "format", "start_time") != null ? Math.round(Double.parseDouble(Json.at(found, "format",
                    "start_time").toString()) * 1e6) : 0;
            if (container == OutputContainer.FRAGMENTED_MP4) {
                // the last packet of a sound may be longer than the sound, which ffprobe does not see there
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    var number = packet.trackId();
                    var track = demuxer.tracks().stream().filter(one -> one.id() == number).findFirst().orElseThrow();
                    longest = track instanceof AudioTrack sound ? Math.max(longest, track.timeBase().toMicros(packet.duration())
                            + Math.round(skipped(sound) * 1e6 / sound.sampleRate())) : longest;
                }
            }
            // where a sound begins late in an MP4 file ffprobe counts what its edit leaves out too
            var late = List.of(OutputContainer.MP4, OutputContainer.MOV, OutputContainer.M4A).contains(container) && Json.list(
                    found, "streams").stream().map(stream -> Json.at(stream, "start_time")).filter(Objects::nonNull).anyMatch(
                    value -> Double.parseDouble(value.toString()) > 0);
            if (late || container == OutputContainer.OGG || container == OutputContainer.FRAGMENTED_MP4) {
                demuxer.tracks().stream().filter(AudioTrack.class::isInstance).map(AudioTrack.class::cast).forEach(track ->
                        others.add(-Math.round(skipped(track) * 1e6 / track.sampleRate())));
            }
        }
        // of fragments ffprobe adds the start of a track once more to its end, which has it already
        var ends = container != OutputContainer.FRAGMENTED_MP4 ? OptionalDouble.empty() : Json.list(found, "streams").stream()
                .map(stream -> Json.at(stream, "duration")).filter(Objects::nonNull).mapToDouble(value -> Double.parseDouble(
                        value.toString())).max();
        var theirs = Math.round(ends.orElse(Double.parseDouble(stated.toString())) * 1e6) + start;
        Skip.when(ours == -1 && List.of(OutputContainer.MATROSKA, OutputContainer.WEBM).contains(container) && !PlainSound.lasts(file), "input:no-judge", "the file states no duration, ffprobe finds its last packet");
        // the end of the packet that is decoded last before a pause, if it lasted until the pause is over
        var pause = "";
        if (Math.abs(ours - theirs) > 1500 && List.of(OutputContainer.MP4, OutputContainer.MOV, OutputContainer.FRAGMENTED_MP4).contains(container)) {
            var end = Json.list(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-select_streams", "v", "-show_entries",
                    "packet=pts_time,duration_time", file.toString()), "packets").stream().filter(packet -> Json.at(packet, "pts_time") != null
                    && Json.at(packet, "duration_time") != null).mapToLong(packet -> Math.round((Double.parseDouble(Json.at(packet, "pts_time")
                    .toString()) + Double.parseDouble(Json.at(packet, "duration_time").toString())) * 1e6)).max().orElse(-1) - theirs;
            pause = end > 0 && Math.abs(ours - theirs - end) <= 1500 ? ", as if the packet before the pause were shown until its end" : "";
        }
        // of some of these files it counts the pause before the first packet itself: then the file states the same
        var itself = start > 0 && Math.abs(ours - theirs + start) <= 1500 && Math.abs(ours - PlainSound.movie(file)) <= 1500;
        run.measure("duration.apart", ours - theirs);
        run.expect("file", itself || Math.abs(ours - theirs) <= 1500 || ours < theirs && ours > theirs - longest || others.stream().anyMatch(other -> Math.abs(ours - theirs
                - other) <= 1500), "the file lasts " + (ours < 0 ? "no known time" : ours + " us")
                + ", by ffprobe " + theirs + ": " + (ours - theirs) + pause);
    }

    /** The samples that the last packet of a sound leaves out at its end, by ffprobe, or -1. */
    private static long padding(CaseRun run, Path file, int rank) throws IOException {
        var packets = Json.list(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-select_streams", "a:" + rank,
                "-show_packets", file.toString()), "packets");
        return packets.isEmpty() || Json.at(packets.getLast(), "side_data_list") == null ? -1 : Json.list(packets.getLast(),
                "side_data_list").stream().map(side -> Json.at(side, "discard_padding")).filter(Objects::nonNull)
                .mapToLong(value -> Long.parseLong(value.toString())).findFirst().orElse(-1);
    }

    private static int rate(CaseRun run, Path file, int rank) throws IOException {
        var streams = Json.list(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-select_streams", "a:" + rank,
                "-show_entries", "stream=sample_rate", file.toString()), "streams");
        Skip.when(streams.isEmpty(), "input:no-judge", "ffprobe finds no sound " + rank);
        return Integer.parseInt(Json.at(streams.getFirst(), "sample_rate").toString());
    }

    static int channels(CaseRun run, Path file, int rank) throws IOException {
        var streams = Json.list(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-select_streams", "a:" + rank,
                "-show_entries", "stream=channels", file.toString()), "streams");
        Skip.when(streams.isEmpty(), "input:no-judge", "ffprobe finds no sound " + rank);
        return Integer.parseInt(Json.at(streams.getFirst(), "channels").toString());
    }

    private static Object name(CaseRun run, Path file, int rank) throws IOException {
        var name = Json.at(Json.list(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-select_streams", "a:"
                + rank, "-show_entries", "stream=codec_name", file.toString()), "streams").getFirst(), "codec_name");
        Skip.when(name == null, "input:no-judge", "ffprobe does not know the codec");
        return name;
    }

    /** The samples that ffmpeg plays of a sound, the channels of a frame one after the other, or null if it plays none. */
    static float[] sound(CaseRun run, Path file, int rank, int channels) throws IOException {
        return sound(run, file, rank, channels, 0, 0);
    }

    /** The same at a rate, or at its own where that is 0, without some samples at its start. */
    static float[] sound(CaseRun run, Path file, int rank, int channels, int rate, int without, String... input)
            throws IOException {
        // behind a head, so that a sound without a sample is an answer too
        var name = name(run, file, rank);
        var arguments = new ArrayList<>(List.of("-v", "error"));
        // the decoders that PlainSound takes, whose reasons hold here too
        var decoder = switch (name.toString()) {
            case "opus" -> "libopus";
            case "vorbis" -> "libvorbis";
            case "amr_nb" -> "libopencore_amrnb";
            case "amr_wb" -> "libopencore_amrwb";
            default -> null;
        };
        if (decoder != null) {
            arguments.addAll(List.of("-c:a", decoder));
        }
        arguments.addAll(List.of(input));
        arguments.addAll(List.of("-i", file.toString(), "-map", "0:a:" + rank, "-c:a", "pcm_f32le", "-ac", Integer.toString(
                channels)));
        if (rate > 0) {
            arguments.addAll(List.of("-af", "atrim=start_sample=" + without, "-ar", Integer.toString(rate)));
        }
        arguments.addAll(List.of("-f", "wav", "-"));
        var wav = ByteBuffer.wrap(run.judge(Oracle.Tool.FFMPEG, arguments.toArray(String[]::new))).order(
                ByteOrder.LITTLE_ENDIAN);
        var position = 12;
        while (position + 8 <= wav.capacity() && wav.getInt(position) != 0x61746164) {
            position += 8 + wav.getInt(position + 4);
        }
        if (position + 8 >= wav.capacity()) {
            return null;
        }
        var samples = new float[(wav.capacity() - position - 8) / 4];
        wav.position(position + 8).slice().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(samples);
        if ("libvorbis".equals(decoder)) {
            PlainSound.order(samples, channels);
        }
        return samples;
    }

    private static List<String> pictures(CaseRun run, Path file, int rank) throws IOException {
        if (file.toString().endsWith(".ts")) {
            // ffmpeg calls AV1 in a transport stream data, and gives it as it is
            var streams = Json.list(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_entries",
                    "stream=index,codec_type,codec_name", file.toString()), "streams").stream().filter(stream -> !"audio".equals(
                    Json.at(stream, "codec_type"))).toList();
            if (rank < streams.size() && "data".equals(Json.at(streams.get(rank), "codec_type"))) {
                return av1(run, file, units(run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", file.toString(), "-map", "0:"
                        + Json.at(streams.get(rank), "index"), "-c", "copy", "-f", "data", "-")));
            }
        }
        return hashes(run, "-noautorotate", "-i", file.toString(), "-map", "0:v:" + rank);
    }

    private static List<String> hashes(CaseRun run, String... input) throws IOException {
        var arguments = new ArrayList<>(List.of("-v", "error"));
        arguments.addAll(List.of(input));
        arguments.addAll(List.of("-fps_mode", "passthrough", "-f", "framemd5", "-"));
        return new String(run.judge(Oracle.Tool.FFMPEG, arguments.toArray(String[]::new)), StandardCharsets.UTF_8).lines()
                .filter(line -> !line.startsWith("#")).map(line -> line.substring(line.lastIndexOf(',') + 1).strip()).toList();
    }

    /** What ffmpeg decodes of the units of AV1, each with its size, in a file of their own. */
    private static List<String> av1(CaseRun run, Path beside, byte[] units) throws IOException {
        var bare = beside.resolveSibling(beside.getFileName() + ".obu");
        try {
            Files.write(bare, units);
            return hashes(run, "-f", "obu", "-i", bare.toString());
        } finally {
            Files.deleteIfExists(bare);
        }
    }

    /**
     * Undoes the form that AV1 has in a transport stream ("Carriage of AV1 in MPEG-2 TS", 3.2): each unit is preceded by
     * 00 00 01, and a 03 behind 00 00 protects what looks like it.
     */
    private static byte[] units(byte[] stream) {
        var units = new java.io.ByteArrayOutputStream();
        var from = -1;
        for (var at = 0; at <= stream.length; at++) {
            var next = at == stream.length || at + 2 < stream.length && stream[at] == 0 && stream[at + 1] == 0 && stream[at
                    + 2] == 1;
            if (!next) {
                continue;
            }
            if (from >= 0) {
                var unit = new java.io.ByteArrayOutputStream();
                var zeros = 0;
                for (var index = from; index < at; index++) {
                    if (zeros >= 2 && stream[index] == 3) {
                        zeros = 0;
                        continue;
                    }
                    zeros = stream[index] == 0 ? zeros + 1 : 0;
                    unit.write(stream[index]);
                }
                sized(units, unit.toByteArray());
            }
            from = at + 3;
        }
        return units.toByteArray();
    }

    /** Writes a unit with the size that a file of units needs, which one in a transport stream may leave out. */
    private static void sized(java.io.ByteArrayOutputStream units, byte[] unit) {
        if (unit.length == 0 || (unit[0] & 2) != 0) {
            units.writeBytes(unit);
            return;
        }
        var head = 1 + (unit[0] >> 2 & 1);
        units.write(unit[0] | 2);
        units.write(unit, 1, head - 1);
        var left = unit.length - head;
        do {
            units.write(left & 127 | (left > 127 ? 128 : 0));
            left >>= 7;
        } while (left > 0);
        units.write(unit, head, unit.length - head);
    }

    /** States that ffmpeg decodes the pictures of AV1 in a transport stream that it decodes of the packets alone. */
    static void av1(CaseRun run, Path file, int rank, List<Packet> written) throws IOException {
        var units = new java.io.ByteArrayOutputStream();
        for (var packet : written) {
            // a packet has no temporal delimiter of its own
            units.writeBytes(new byte[]{0x12, 0});
            units.writeBytes(packet.data());
        }
        var was = av1(run, file, units.toByteArray());
        Skip.when(was.isEmpty(), "input:no-judge", "ffmpeg decodes no picture of the packets alone");
        var is = pictures(run, file, rank);
        run.expect("ffmpeg." + new Starts.Which(TrackKind.VIDEO, rank).id(), was.equals(is), "ffmpeg shows " + is.size() + " pictures, of the packets alone "
                + was.size() + (was.size() == is.size() ? ", others" : ""));
    }

    /** States that a copy for which the second pictures were chosen has those, at their place beside the sound. */
    static void chosen(CaseRun run, Path before, Path after, boolean sound) throws Exception {
        var second = new Starts.Which(TrackKind.VIDEO, 1);
        var was = pictures(run, before, 1);
        var is = pictures(run, after, 0);
        Skip.when(was.isEmpty(), "input:no-judge", "ffmpeg decodes no picture of the original");
        run.expect("ffmpeg." + second.id(), was.equals(is), "ffmpeg shows " + is.size() + " pictures of the copy, " + was.size()
                + " of the second track" + (was.size() == is.size() ? ", others" : ""));
        if (Stream.of(before, after).anyMatch(file -> file.toString().endsWith(".ts"))) {
            return;
        }
        var held = packets(run, before, second);
        var found = packets(run, after, Starts.PICTURES);
        run.expect("ffprobe." + second.id(), held.equals(found), "ffprobe finds " + found.size() + " packets, " + held.size()
                + " in the second track, the first " + same(held, found) + " the same");
        if (!sound) {
            // nothing else is in the copy: its pictures begin at the time they had in the original
            var from = Starts.theirs(run, before, second);
            var to = Starts.theirs(run, after, Starts.PICTURES);
            Skip.when(from == null || to == null, "input:no-judge", "ffprobe finds no time of the first packet of a track");
            run.expect("start." + second.id() + "-kept", Math.abs(to[0] - from[0]) <= from[1] + to[1] + 2e-6,
                    "the second pictures begin " + Math.round((to[0] - from[0]) * 1e6) + " us later than they did");
        } else {
            var from = new double[][]{Starts.theirs(run, before, second), Starts.theirs(run, before, Starts.SOUND)};
            var to = new double[][]{Starts.theirs(run, after, Starts.PICTURES), Starts.theirs(run, after, Starts.SOUND)};
            Skip.when(Stream.of(from[0], from[1], to[0], to[1]).anyMatch(java.util.Objects::isNull), "input:no-judge",
                    "ffprobe finds no time of the first packet of a track");
            var moved = to[0][0] - to[1][0] - from[0][0] + from[1][0];
            run.expect("start." + second.id() + "-kept", Math.abs(moved) <= from[0][1] + from[1][1] + to[0][1] + to[1][1] + 2e-6,
                    "the second pictures begin " + Math.round(moved * 1e6) + " us later beside the sound than they did");
        }
    }

    /** How many samples later the second sound comes, by the best match near the start; none where that fits. */
    private static int shift(float[] was, float[] is, int channels, double limit) {
        var best = 0;
        var least = noise(was, 0, is, 0, Math.min(STRETCH, Math.min(was.length, is.length) / channels), channels, Double
                .POSITIVE_INFINITY);
        if (least <= limit) {
            return 0;
        }
        for (var shift = -PRIMING; shift <= PRIMING; shift++) {
            var from = Math.max(0, -shift);
            var length = Math.min(STRETCH, Math.min(was.length / channels - from, is.length / channels - from - shift));
            // not the few samples where two ends meet
            if (length < Math.min(STRETCH, Math.min(was.length, is.length) / channels / 2)) {
                continue;
            }
            var noise = noise(was, from, is, from + shift, length, channels, least);
            if (noise < least) {
                least = noise;
                best = shift;
            }
        }
        return best;
    }

    /** Whether a sound has steps between those of 16 bits. */
    private static boolean fine(float[] samples) {
        for (var sample : samples) {
            if (sample * 32768 != Math.rint(sample * 32768)) {
                return true;
            }
        }
        return false;
    }

    /** Whether every sample of 16 bits is the nearest to the one that it was made of, or the other neighbour of that. */
    private static boolean rounded(float[] was, float[] is, int channels, int shift) {
        for (var index = Math.max(0, -shift) * channels; index < Math.min(was.length, is.length - shift * channels); index++) {
            if (Math.abs(was[index] - is[index + shift * channels]) > 1.01 / 32768) {
                return false;
            }
        }
        return true;
    }

    /** The largest difference of a stretch of two sounds that are shifted, over all that both have. */
    private static double worst(float[] was, float[] is, int channels, int shift) {
        var from = Math.max(0, -shift);
        var end = Math.min(was.length / channels, is.length / channels - shift);
        var worst = 0.0;
        for (var at = from; at < end; at += STRETCH) {
            worst = Math.max(worst, noise(was, at, is, at + shift, Math.min(STRETCH, end - at), channels, Double
                    .POSITIVE_INFINITY));
        }
        return end <= from ? 1 : worst;
    }

    /** The energy of the difference as a share of that of the sound; gives up where it is over a limit. */
    private static double noise(float[] was, int from, float[] is, int other, int length, int channels, double most) {
        // a third of a step of 16 bits is no difference, however quiet the sound is
        var signal = 1e-5 * length * channels;
        for (var index = 0; index < length * channels; index++) {
            signal += was[from * channels + index] * was[from * channels + index];
        }
        var noise = 0.0;
        for (var index = 0; index < length * channels && noise <= most * signal; index++) {
            var difference = was[from * channels + index] - is[other * channels + index];
            noise += difference * difference;
        }
        return length <= 0 ? 0 : noise / signal;
    }

    /** The pictures of a file, at the times that ffprobe reads. */
    private record Film(List<Double> shown, double clocks) {
        static Film of(CaseRun run, Path file, boolean clock) throws Exception {
            var video = new Starts.Which(TrackKind.VIDEO, 0);
            var first = Starts.theirs(run, file, video);
            Skip.when(first == null, "input:no-judge", "ffprobe finds no time of the first packet of the pictures");
            var shown = new ArrayList<Double>();
            // in ticks: the times in seconds that ffprobe prints are rounded to a microsecond, some of them down
            for (var frame : Json.list(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-select_streams",
                    "v:0", "-show_entries", "frame=pts", file.toString()), "frames")) {
                if (Json.at(frame, "pts") != null) {
                    shown.add(Double.parseDouble(Json.at(frame, "pts").toString()) * first[2]);
                }
            }
            Skip.when(shown.isEmpty(), "input:no-judge", "ffprobe finds no picture with a time");
            shown.sort(null);
            return new Film(shown, clock ? Starts.ours(file).get(video)[0] - first[0] : 0);
        }
    }

    /** Says how many pictures come after one. */
    private static String behind(Film film, double target) {
        return ", " + film.shown().stream().filter(time -> time > target).count() + " come after it";
    }

    /**
     * States that the pictures begin and are found by a seek where ffprobe says.
     *
     * @param clock whether the times begin anywhere, so that only distances say something
     */
    static void shown(CaseRun run, Path file, boolean clock) throws Exception {
        var film = Film.of(run, file, clock);
        var shown = film.shown();
        try (var chained = VideoReader.open(MediaSource.of(file))) {
            var tick = Starts.slack((double) chained.track().timeBase().numerator() / chained.track().timeBase().denominator())
                    + 1e-6;
            var first = time(chained) - film.clocks();
            run.expect("first.pictures", Math.abs(first - shown.getFirst()) <= tick, "the first picture is at " + Math.round(
                    first * 1e6) + " us, ffprobe says " + Math.round(shown.getFirst() * 1e6));
            for (var again : List.of(false, true)) {
                for (var part : List.of(2, 5, 3)) {
                    var target = shown.get(shown.size() * part / 7);
                    // the first microsecond of the picture: one before it the picture before is right
                    var micros = (long) Math.ceil((target + film.clocks()) * 1e6 - 1e-3);
                    double picture;
                    if (again) {
                        chained.seek(micros);
                        picture = time(chained);
                    } else {
                        try (var fresh = VideoReader.open(MediaSource.of(file))) {
                            fresh.seek(micros);
                            picture = time(fresh);
                        }
                    }
                    run.expect((again ? "again" : "seek") + ".pictures", Math.abs(picture - film.clocks() - target) <= tick,
                            "a seek to " + micros + " us shows " + (Double.isNaN(picture) ? "no picture" + behind(film, target)
                                    : "the picture of " + Math.round(picture * 1e6) + " us"));
                }
            }
        }
    }

    /**
     * Writes what ffmpeg plays of a Matroska file with the pauses in it that the times of the file ask for, which ffmpeg leaves
     * out. Each is as long as Smalt plays it if that is what the times say but for their rounding, which the step play judges.
     */
    static Path paused(CaseRun run, Path file) throws Exception {
        int rate;
        int channels;
        float[] linear;
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            rate = reader.sampleRate();
            channels = reader.layout().channels();
            linear = drain(reader, Integer.MAX_VALUE);
        }
        var theirs = sound(run, file, 0, channels);
        Skip.when(theirs == null, "input:no-judge", "ffmpeg plays nothing");
        var out = new java.io.ByteArrayOutputStream();
        var taken = 0;
        var given = 0;
        for (var pause : PlainSound.pauses(run, file, rate)) {
            var round = (int) Math.ceil(2e-3 * rate) + 1;
            var place = (int) pause[0];
            var from = Math.max(0, place - round);
            while (from < place + round && !quiet(linear, channels, from)) {
                from++;
            }
            var to = from;
            while (quiet(linear, channels, to)) {
                to++;
            }
            var right = Math.abs(to - from - pause[1]) <= round;
            var begin = Math.clamp((long) (right ? from : place) - given, taken, theirs.length / channels);
            var lasts = right ? to - from : (int) pause[1];
            write(out, theirs, taken * channels, begin * channels);
            write(out, new float[lasts * channels], 0, lasts * channels);
            taken = begin;
            given += lasts;
        }
        write(out, theirs, taken * channels, theirs.length);
        var data = out.toByteArray();
        var head = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(0x46464952).putInt(36 + data.length)
                .putInt(0x45564157).putInt(0x20746D66).putInt(16).putShort((short) 3).putShort((short) channels).putInt(rate)
                .putInt(rate * channels * 4).putShort((short) (channels * 4)).putShort((short) 32).putInt(0x61746164)
                .putInt(data.length).array();
        var known = Files.createTempFile(com.github.auties00.smalt.testkit.Scratch.directory("structured"), "paused", ".wav");
        try (var stream = Files.newOutputStream(known)) {
            stream.write(head);
            stream.write(data);
        }
        return known;
    }

    private static boolean quiet(float[] samples, int channels, int frame) {
        for (var channel = 0; channel < channels; channel++) {
            if ((frame + 1) * channels > samples.length || samples[frame * channels + channel] != 0) {
                return false;
            }
        }
        return true;
    }

    private static void write(java.io.ByteArrayOutputStream out, float[] samples, int from, int to) {
        var bytes = java.nio.ByteBuffer.allocate(Math.max(0, to - from) * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (var index = from; index < to; index++) {
            bytes.putFloat(samples[index]);
        }
        out.writeBytes(bytes.array());
    }

    /**
     * States that a seek gives the sound of the time that was asked for, by the time that ffprobe reads and the samples
     * that ffmpeg plays, and together with the picture of that time. A reader that counts from its own start instead would
     * pass every comparison with itself.
     *
     * @param known a file with the sound that ffmpeg reads
     * @param exact whether the codec defines its samples after a seek to the bit
     * @param pictures whether the file has pictures, whose times are then the targets
     * @param clock whether the times begin anywhere, so that only distances say something
     * @param stops whether the sound has a pause, whose two ends are rounded to the milliseconds of Matroska
     */
    static void sought(CaseRun run, Path file, Path known, boolean exact, boolean pictures, boolean clock, boolean stops) throws Exception {
        var sound = new Starts.Which(TrackKind.AUDIO, 0);
        var begins = Starts.theirs(run, file, sound);
        Skip.when(begins == null, "input:no-judge", "ffprobe finds no time of the first packet of the sound");
        int rate;
        int channels;
        float[] linear;
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            rate = reader.sampleRate();
            channels = reader.layout().channels();
            linear = drain(reader, Integer.MAX_VALUE);
        }
        var theirs = sound(run, known, 0, channels);
        Skip.when(theirs == null, "input:no-judge", "ffmpeg plays nothing");
        // where the first sample that Smalt plays is in what ffmpeg plays; that it is the right one is the business of play
        var shift = shift(linear, theirs, channels, ROUNDING);
        var length = Math.min(linear.length / channels, theirs.length / channels - shift);
        Skip.when(shift < 0 || worst(linear, theirs, channels, shift) > PLACE, "input:no-judge", "Smalt and ffmpeg play other"
                + " sounds, which the step play judges");
        var film = pictures ? Film.of(run, file, clock) : null;
        var clocks = film != null ? film.clocks() : clock ? Starts.ours(file).get(sound)[0] - begins[0] : 0;
        var seconds = (double) length / rate;
        var targets = new ArrayList<Double>();
        for (var part : List.of(0.31, 0.67, 0.13)) {
            var time = begins[0] + part * seconds;
            if (film != null) {
                // the time of a picture, so that both are asked for at once, as a player does
                var at = time;
                time = film.shown().stream().filter(other -> other >= begins[0] && other <= at).reduce((_, other) -> other)
                        .orElse(Double.NaN);
            }
            if (!Double.isNaN(time) && begins[0] + seconds - time > 0.2) {
                targets.add(time);
            }
        }
        Skip.when(targets.isEmpty(), "input:no-judge", "no picture lies in the sound");
        run.measure("sought.targets", targets.size());
        // both clocks are rounded, and a target to a microsecond
        var ticks = (int) Math.ceil(begins[1] * rate + (stops ? 2e-3 * rate : 0)) + 2;
        try (var chained = AudioReader.open(MediaSource.of(file)); var shown = pictures ? VideoReader.open(MediaSource.of(
                file)) : null) {
            for (var again : List.of(false, true)) {
                for (var target : targets) {
                    var micros = (long) Math.ceil((target + clocks) * 1e6 - 1e-3);
                    var index = (int) Math.round((target - begins[0]) * rate);
                    float[] got;
                    if (again) {
                        chained.seek(micros);
                        got = drain(chained, rate / 2);
                    } else {
                        try (var fresh = AudioReader.open(MediaSource.of(file))) {
                            fresh.seek(micros);
                            got = drain(fresh, rate / 2);
                        }
                    }
                    var place = place(got, theirs, channels, shift + index, exact ? 0 : rate / 10, rate, exact ? ROUNDING
                            : PLACE, ticks);
                    var when = again ? "again" : "seek";
                    // counted from its own first sample and not from time zero
                    var counted = place != null && Math.abs(place) > ticks && Math.abs(place - (begins[0] + clocks) * rate)
                            <= ticks ? ", all the time that the sound begins from time zero" : place == null ? left(got.length
                            / channels, theirs.length / channels - shift - index, (begins[0] + clocks) * rate, rate / 2) : "";
                    run.expect(when + ".sound", place != null && Math.abs(place) <= ticks, "a seek to " + micros + " us gives"
                            + (place == null ? " no sound that ffmpeg plays near there" : " the sound " + place + " samples later")
                            + ", the sound begins at " + Math.round((begins[0] + clocks) * 1e6) + " us" + counted);
                    if (shown == null) {
                        continue;
                    }
                    double picture;
                    if (again) {
                        shown.seek(micros);
                        picture = time(shown);
                    } else {
                        try (var fresh = VideoReader.open(MediaSource.of(file))) {
                            fresh.seek(micros);
                            picture = time(fresh);
                        }
                    }
                    var tick = Starts.slack((double) shown.track().timeBase().numerator() / shown.track().timeBase()
                            .denominator());
                    var apart = place == null ? Double.NaN : target + (double) place / rate - (picture - clocks);
                    run.expect(when + ".offset", Math.abs(apart) <= tick + (double) ticks / rate, "a seek to " + micros
                            + " us gives " + (place == null ? "a sound of no place" : Double.isNaN(picture) ? "no picture"
                            + behind(film, target) : "the sound "
                            + Math.round(apart * 1e6) + " us after the picture") + counted);
                }
            }
        }
    }

    /**
     * Says that near the end of a sound only those samples are left that lie behind the target counted from its own first
     * sample, up to a packet: a stretch that is too short to be looked for.
     *
     * @param got the samples that were given, not more than {@code most}
     * @param right the samples that lie behind the target
     * @param begins the samples from time zero to the first one
     */
    private static String left(int got, int right, double begins, int most) {
        return got < Math.min(most, right) && Math.abs(got - Math.max(0, right - begins)) <= PACKET ? ", " + "all the time that the sound"
                + " begins from time zero nearer to its end" : "";
    }

    /**
     * Returns how many samples later than expected a stretch comes in what ffmpeg plays, or null where nothing within a
     * second fits.
     *
     * @param expected the frame it is expected at
     * @param settling the frames that a decoder needs until its output says something
     * @param ticks the shifts that are looked at first, the nearest first
     */
    private static Integer place(float[] got, float[] theirs, int channels, int expected, int settling, int rate, double limit,
                                 int ticks) {
        var frames = Math.min(got.length / channels, theirs.length / channels - expected) - settling;
        if (frames < rate / 50) {
            return null;
        }
        var length = Math.min(frames, rate / 4);
        Integer best = null;
        var least = limit;
        for (var step = 0; step <= 2 * rate; step++) {
            // a tone fits nearly as well one of its waves earlier: what fits best within the next packet is it
            if (best != null && step > 2 * Math.max(ticks, Math.abs(best) > ticks ? Math.abs(best) + PACKET : 0)) {
                break;
            }
            var offset = step % 2 == 0 ? step / 2 : -(step + 1) / 2;
            var at = expected + settling + offset;
            if (at < 0 || at + length > theirs.length / channels) {
                continue;
            }
            var noise = noise(got, settling, theirs, at, length, channels, least);
            if (noise < least) {
                least = noise;
                best = offset;
            }
        }
        return best;
    }

    private static double time(VideoReader reader) throws Exception {
        var frame = reader.read();
        var base = reader.track().timeBase();
        return frame == null ? Double.NaN : (double) frame.pts() * base.numerator() / base.denominator();
    }

    static float[] drain(AudioReader reader, int most) throws Exception {
        var channels = reader.layout().channels();
        var samples = new float[channels * Math.min(most, reader.sampleRate() * 4)];
        var length = 0;
        for (var block = reader.read(); block != null; block = reader.read()) {
            if (length + block.frames() * channels > samples.length) {
                samples = Arrays.copyOf(samples, Math.max(2 * samples.length, length + block.frames() * channels));
            }
            for (var frame = 0; frame < block.frames(); frame++) {
                for (var channel = 0; channel < channels; channel++) {
                    samples[length++] = block.plane(channel)[frame];
                }
            }
            if (length / channels >= most) {
                break;
            }
        }
        return Arrays.copyOf(samples, length);
    }
}
