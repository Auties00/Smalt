package com.github.auties00.smalt.harness.reader;

import com.github.auties00.smalt.Media;
import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.hls.HlsDemuxer;
import com.github.auties00.smalt.container.ts.TsMuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.probe.AudioStreamInfo;
import com.github.auties00.smalt.probe.StreamInfo;
import com.github.auties00.smalt.probe.VideoStreamInfo;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Reading;
import com.github.auties00.smalt.testkit.harness.PlainSound;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.testkit.harness.Samples;
import com.github.auties00.smalt.testkit.harness.Unusual;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Smalt's description of files that other tools and devices wrote, against ffprobe's: the streams, the one that is
 * played, sizes, rates, durations and counts.
 */
@Tag("harness")
@Tag("harness-reader")
@DisplayName("Second reader: files of other tools")
class DescribeReaderTest {
    @TestFactory
    @DisplayName("files of ffmpeg, mkvmerge, flac and LAME are described as ffprobe describes them")
    Stream<DynamicTest> made() throws Exception {
        var cases = new ArrayList<Case<Recipe>>();
        Stream.concat(Samples.audio().stream(), Samples.video().stream()).forEach(sample -> cases.add(new Case<>(
                sample.format(), sample.options(), sample.seconds(Samples.SHORT))));
        cases.addAll(Unusual.files());
        return Check.of(DescribeReaderTest.class).cases("describe", cases, (recipe, run) ->
                describe(Corpus.file(recipe), run));
    }

    /** A file, and the key frames it says it has, by their places. */
    private record Keys(Recipe recipe, List<Integer> listed) {
    }

    /**
     * A table of key frames that is there and lists none says that no frame can be started at (ISO/IEC 14496-12 section
     * 8.6.2.1); only a file without the table says that every one can.
     */
    @TestFactory
    @DisplayName("a frame is a key frame only if the file or ffprobe says so")
    Stream<DynamicTest> keys() throws Exception {
        var cases = new ArrayList<Case<Keys>>();
        for (var container : List.of("mp4", "mov")) {
            // 20 frames, the 1st, 6th, 11th and 16th of them key frames
            var plain = Recipe.ffmpeg(container, "-f", "lavfi", "-i", "testsrc=s=64x64:r=25:d=0.8", "-c:v", "libx264",
                    "-g", "5", "-bf", "0", "-sc_threshold", "0", "-pix_fmt", "yuv420p");
            cases.add(new Case<>(container + "/h264", "key-frames-listed", new Keys(plain, List.of(0, 5, 10, 15))));
            // a list is what the file says, however short: ISO/IEC 14496-12 section 8.6.2
            for (var left : List.of(0, 1, 2)) {
                cases.add(new Case<>(container + "/h264", left == 0 ? "no-key-frame-listed" : left == 1 ? "one-key-frame-listed"
                        : "two-key-frames-listed", new Keys(Recipe.java(left + " key frames in the table", container, List.of(plain),
                        (inputs, output) -> Files.write(output, listed(Files.readAllBytes(inputs.getFirst()), left))),
                        List.of(0, 5).subList(0, left))));
            }
        }
        // fragments say it in flags: of the first sample in trun, of the samples of the fragment in tfhd, of those of the track in
        // trex (section 8.8); ffmpeg writes the first kind alone
        var groups = fragmented("5");
        cases.add(new Case<>("fragmented-mp4/h264", "key-frames-listed", new Keys(groups, List.of(0, 5, 10, 15))));
        var every = fragmented("1");
        for (var where : List.of("trun", "tfhd", "trex")) {
            for (var lost : new boolean[]{false, true}) {
                // a key frame in every fragment, or in the first one alone; the flags of a track are those of all
                var left = !lost ? 20 : where.equals("trex") ? 0 : 1;
                cases.add(new Case<>("fragmented-mp4/h264", "flags-in-" + where + (lost ? "-of-" + (left == 0 ? "none" : "the-first") : ""),
                        new Keys(Recipe.java("the flags of the samples in " + where + ", " + left + " key frames", "mp4", List.of(every),
                                (inputs, output) -> Files.write(output, flagged(Files.readAllBytes(inputs.getFirst()), where, lost))),
                                IntStream.range(0, left).boxed().toList())));
            }
        }
        return Check.of(DescribeReaderTest.class).cases("keys", cases, (keys, run) -> {
            var file = Corpus.file(keys.recipe);
            var ours = new ArrayList<Double>();
            try (var source = MediaSource.of(file); var demuxer = Containers.openDemuxer(source)) {
                var base = demuxer.tracks().getFirst().timeBase();
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    if (packet.keyframe()) {
                        ours.add(packet.pts() * (double) base.numerator() / base.denominator());
                    }
                }
            }
            var packets = Reading.of(run, file).packets(0);
            var times = packets.stream().map(Reading.Packet::pts).sorted().toList();
            var theirs = packets.stream().filter(Reading.Packet::key).map(Reading.Packet::pts).toList();
            // the file says which ones they are; ffprobe adds those that the frames themselves say to be one
            var stated = keys.listed.stream().map(times::get).toList();
            run.expect("judge", theirs.containsAll(stated), "ffprobe calls " + theirs + " key frames, the file " + stated);
            run.expect("more", ours.stream().allMatch(time -> stated.stream().anyMatch(other -> Math.abs(other - time) < 1e-5)),
                    "Smalt calls " + ours.size() + " of " + times.size() + " frames key frames, the file " + stated.size());
            run.expect("fewer", stated.stream().allMatch(time -> ours.stream().anyMatch(other -> Math.abs(other - time) < 1e-5)),
                    "Smalt calls " + ours.size() + " of " + times.size() + " frames key frames, the file " + stated.size());
        });
    }

    private static Recipe fragmented(String group) {
        return Recipe.ffmpeg("mp4", "-f", "lavfi", "-i", "testsrc=s=64x64:r=25:d=0.8", "-c:v", "libx264", "-g", group, "-bf", "0",
                "-sc_threshold", "0", "-pix_fmt", "yuv420p", "-movflags",
                "+frag_keyframe+empty_moov+default_base_moof");
    }

    /** Leaves so many key frames in the table stss of a file with four; the place of the others becomes a free box. */
    private static byte[] listed(byte[] data, int left) throws IOException {
        var table = new String(data, StandardCharsets.ISO_8859_1).indexOf("stss");
        var buffer = ByteBuffer.wrap(data);
        if (buffer.getInt(table - 4) != 32 || buffer.getInt(table + 8) != 4) {
            throw new IOException("ffmpeg listed " + buffer.getInt(table + 8) + " key frames, not 4");
        }
        buffer.putInt(table - 4, 16 + 4 * left).putInt(table + 8, left).putInt(table + 12 + 4 * left, 16 - 4 * left)
                .putInt(table + 16 + 4 * left, 0x66726565);
        return data;
    }

    /** The flags of a sample that depends on no other, and of one that does and is no sync sample (ISO/IEC 14496-12 section 8.8.3.1). */
    private static final int KEY = 0x0200_0000;
    private static final int NO_KEY = 0x0101_0000;

    /**
     * Moves the flags of the samples in the fragments of a file with one track and a key frame in each.
     *
     * @param where the box that has them: trun, tfhd or trex
     * @param lost whether only the first fragment keeps its key frame, or none where the track has the flags
     */
    private static byte[] flagged(byte[] data, String where, boolean lost) throws IOException {
        var out = new ByteArrayOutputStream();
        var fragments = 0;
        for (var at = 0; at + 8 <= data.length; ) {
            var size = ByteBuffer.wrap(data).getInt(at);
            var type = new String(data, at + 4, 4, StandardCharsets.ISO_8859_1);
            var box = Arrays.copyOfRange(data, at, at + size);
            at += size;
            if (type.equals("moof")) {
                var flags = lost && fragments++ > 0 ? NO_KEY : KEY;
                var run = new String(box, StandardCharsets.ISO_8859_1).indexOf("trun");
                var runs = ByteBuffer.wrap(box).getInt(run + 4) & 0xFFFFFF;
                if ((runs & 0x405) != 5 || ByteBuffer.wrap(box).getInt(run + 8) != 1) {
                    throw new IOException("ffmpeg wrote another trun");
                }
                if (where.equals("trun")) {
                    ByteBuffer.wrap(box).putInt(run + 16, flags);
                } else {
                    box = without(box, "trun", run + 16, 4);
                    var header = new String(box, StandardCharsets.ISO_8859_1).indexOf("tfhd");
                    var said = ByteBuffer.wrap(box).getInt(header + 4) & 0xFFFFFF;
                    if ((said & 0x20) == 0) {
                        throw new IOException("ffmpeg wrote no flags into tfhd");
                    }
                    // behind the identifier of the track, each only if it is there
                    var place = header + 12 + ((said & 1) != 0 ? 8 : 0) + ((said & 2) != 0 ? 4 : 0) + ((said & 8) != 0 ? 4 : 0)
                            + ((said & 0x10) != 0 ? 4 : 0);
                    if (where.equals("tfhd")) {
                        ByteBuffer.wrap(box).putInt(place, flags);
                    } else {
                        box = without(box, "tfhd", place, 0x20);
                    }
                }
            }
            // the index at the end counts bytes that are others now
            if (!type.equals("mfra")) {
                out.write(box);
            }
        }
        var changed = out.toByteArray();
        if (where.equals("trex")) {
            ByteBuffer.wrap(changed).putInt(new String(changed, StandardCharsets.ISO_8859_1).indexOf("trex") + 24, lost ? NO_KEY : KEY);
        }
        return changed;
    }

    /** Takes a field of four bytes out of a box of a movie fragment, with its flag, and moves the samples up. */
    private static byte[] without(byte[] moof, String type, int place, int flag) {
        var buffer = ByteBuffer.wrap(moof);
        var text = new String(moof, StandardCharsets.ISO_8859_1);
        for (var name : List.of("moof", "traf", type)) {
            var start = text.indexOf(name) - 4;
            buffer.putInt(start, buffer.getInt(start) - 4);
        }
        buffer.putInt(text.indexOf(type) + 4, buffer.getInt(text.indexOf(type) + 4) & ~flag);
        var offset = text.indexOf("trun") + 12;
        buffer.putInt(offset, buffer.getInt(offset) - 4);
        var left = new byte[moof.length - 4];
        buffer.get(0, left, 0, place).get(place + 4, left, place, left.length - place);
        return left;
    }

    /**
     * Smalt and ffmpeg write the packet table of a CAF file behind its sound; Apple's specification lets it stand before,
     * and then a file that ends early still says where its packets are. ffmpeg plays those that are there.
     */
    @TestFactory
    @DisplayName("a CAF file with its table first that is cut short gives the packets that are there, as a file and as a stream")
    Stream<DynamicTest> cut() throws Exception {
        var cases = new ArrayList<Case<Recipe>>();
        for (var codec : List.of("alac", "libopus")) {
            cases.add(new Case<>("caf/" + codec, "table-first", Recipe.java("a CAF file with its table first", "caf",
                    List.of(Recipe.ffmpeg("caf", "-f", "lavfi", "-i", "aevalsrc=0.3*sin(2*PI*440*t):s=48000:d=1", "-c:a",
                            codec)), (inputs, output) -> Files.write(output, tableFirst(Files.readAllBytes(inputs.getFirst()))))));
        }
        return Check.of(DescribeReaderTest.class).cases("cut", cases, (recipe, run) -> {
            var whole = Files.readAllBytes(Corpus.file(recipe));
            var packets = new ArrayList<Cut>();
            var broken = packets(MediaSource.of(whole), packets);
            var start = whole.length - packets.stream().mapToInt(packet -> packet.data.length).sum();
            // ffprobe says what the packets of the whole file are, and the data chunk is at the end of it
            var judged = Reading.of(run, Corpus.file(recipe)).packets(0);
            var hashes = judged.stream().map(Reading.Packet::hash).toList();
            run.expect("whole", broken == null && packets.size() >= 10 && hashes.equals(packets.stream().map(packet -> TrackRules.md5(packet.data))
                    .toList()), "the whole file gives " + packets.size() + " packets, then " + broken + ", ffprobe reads "
                    + hashes.size() + ", others");
            // ffmpeg leaves the priming in, so its times begin elsewhere: each packet begins as far behind the first
            var late = IntStream.range(0, Math.min(judged.size(), packets.size())).filter(index -> Math.abs(packets.get(index).seconds
                    - packets.getFirst().seconds - judged.get(index).pts() + judged.getFirst().pts()) > 1e-4).boxed().toList();
            run.expect("whole.times", late.isEmpty(), "other times than in ffprobe: packets " + late);
            // and the first itself begins where the file does, or its priming before that
            var off = packets.getFirst().seconds - judged.getFirst().pts();
            var primed = PlainSound.primed(Corpus.file(recipe)) / 48_000.0;
            run.expect("whole.start", Math.abs(off) <= 1e-4 || Math.abs(off + primed) <= 1e-4, "the first packet is " + off
                    + " s off ffprobe's, the priming is " + primed + " s");
            for (var percent : new int[]{30, 60, 90}) {
                var cut = Arrays.copyOf(whole, start + (whole.length - start) * percent / 100);
                var there = 0;
                for (var end = start; there < packets.size() && (end += packets.get(there).data.length) <= cut.length; ) {
                    there++;
                }
                for (var way : List.of("file", "stream")) {
                    var found = new ArrayList<Cut>();
                    var end = packets(way.equals("file") ? MediaSource.of(cut)
                            : MediaSource.of(new ByteArrayInputStream(cut), -1), found);
                    var right = 0;
                    while (right < Math.min(there, found.size()) && Arrays.equals(found.get(right).data, packets.get(right).data)) {
                        right++;
                    }
                    var moved = IntStream.range(0, Math.min(there, found.size())).filter(index -> found.get(index).seconds
                            != packets.get(index).seconds || found.get(index).lasts != packets.get(index).lasts).boxed().toList();
                    run.expect(way + ".times", moved.isEmpty(), "cut to " + percent + "% these packets have another time or length"
                            + " than in the whole file: " + moved);
                    // nothing behind them: what is there of the next packet is none
                    run.expect(way, right == there && found.size() == there, "cut to " + percent + "% it gives " + found.size()
                            + " packets of the " + there + " that are there, " + right + " of them right, then " + end);
                }
            }
        });
    }

    /** A packet with its time and how long it lasts, in seconds. */
    private record Cut(byte[] data, double seconds, double lasts) {
    }

    /** Reads the packets of a source, and returns what ended it early, or {@code null}. */
    private static String packets(MediaSource source, List<Cut> packets) throws IOException, InterruptedException {
        try (source; var demuxer = Containers.openDemuxer(source)) {
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                var base = demuxer.tracks().getFirst().timeBase();
                packets.add(new Cut(packet.data(), packet.pts() * (double) base.numerator() / base.denominator(),
                        packet.duration() * (double) base.numerator() / base.denominator()));
            }
            return null;
        } catch (MediaException exception) {
            return exception.toString();
        }
    }

    /** Moves the data chunk of a CAF file behind all others. */
    private static byte[] tableFirst(byte[] file) {
        var others = new ByteArrayOutputStream();
        var data = new ByteArrayOutputStream();
        others.write(file, 0, 8);
        for (var at = 8; at + 12 <= file.length; ) {
            var length = 12 + (int) ByteBuffer.wrap(file).getLong(at + 4);
            (new String(file, at, 4, StandardCharsets.US_ASCII).equals("data") ? data : others).write(file, at, length);
            at += length;
        }
        others.writeBytes(data.toByteArray());
        return others.toByteArray();
    }

    @TestFactory
    @DisplayName("the hosted files of devices and test suites are described as ffprobe describes them")
    Stream<DynamicTest> hosted() throws Exception {
        var cases = new ArrayList<Case<String>>();
        for (var name : Hosted.media()) {
            cases.add(new Case<>("hosted", name, name));
        }
        return Check.of(DescribeReaderTest.class).cases("describe", cases, (name, run) -> {
            var reason = Hosted.leftOut(name);
            Skip.when(reason.isPresent(), "input:left-out", reason.orElse(""));
            if (Hosted.invalid(name) || Hosted.damaged(name)) {
                survives(Corpus.file(Recipe.hosted(name)), Hosted.invalid(name), run);
                return;
            }
            var playlist = Hosted.playlist(name);
            if (playlist.isPresent()) {
                encrypted(playlist.get(), run);
                return;
            }
            describe(Corpus.file(Hosted.recipe(name)), run);
        });
    }

    /** States that an invalid file is read or refused by an exception of the API, and refused where it has to be. */
    private static void survives(Path file, boolean invalid, CaseRun run) throws Exception {
        try {
            Media.probe(file);
            run.expect("refused", !invalid, "its suite says that a reader must refuse it, Smalt reads it");
        } catch (MediaException | java.io.IOException refused) {
            run.measure("refused", refused.toString());
            if (invalid) {
                run.checked("refused");
            } else {
                run.reached("refused");
            }
        } catch (RuntimeException unchecked) {
            run.expect("survived", false, unchecked.toString());
        }
    }

    /** Compares an encrypted segment, read through its playlist, with ffmpeg's: tracks, times, sound, pictures. */
    private static void encrypted(Path playlist, CaseRun run) throws Exception {
        var options = new String[]{"-allowed_extensions", "ALL"};
        var reading = Reading.of(run, playlist, options);
        var clear = playlist.resolveSibling("clear.ts");
        var starts = new java.util.HashMap<Integer, List<Double>>();
        var tracks = new ArrayList<Track>();
        try (var demuxer = HlsDemuxer.open(playlist); var sink = MediaSink.of(clear); var muxer = new TsMuxer(sink)) {
            tracks.addAll(demuxer.tracks());
            for (var track : tracks) {
                muxer.addTrack(track);
                starts.put(track.id(), new ArrayList<>());
            }
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                var id = packet.trackId();
                starts.get(id).add(TrackRules.seconds(tracks.stream().filter(track -> track.id() == id).findFirst()
                        .orElseThrow().timeBase(), packet.pts()));
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        var copy = Reading.of(run, clear);
        run.expect("streams", tracks.size() == reading.streams(), tracks.size() + " tracks, ffprobe finds "
                + reading.streams());
        // a player may count from any time, but from the same one for every track
        var ours = starts.values().stream().flatMap(List::stream).mapToDouble(time -> time).min().orElseThrow();
        var theirs = java.util.stream.IntStream.range(0, reading.streams()).boxed().flatMap(index -> reading.packets(
                index).stream()).mapToDouble(Reading.Packet::pts).min().orElseThrow();
        for (var kind : List.of("video", "audio")) {
            var index = reading.stream(kind, 0);
            var track = tracks.stream().filter(element -> element instanceof VideoTrack == kind.equals("video"))
                    .findFirst().orElseThrow();
            codec(run, kind, track.codec(), reading, index);
            var times = starts.get(track.id());
            var packets = reading.packets(index);
            run.expect(kind + ".count", times.size() == packets.size(), times.size() + ", ffprobe reads "
                    + packets.size());
            for (var packet = 0; packet < Math.min(times.size(), packets.size()); packet++) {
                // a tick of 90 kHz on either side
                TrackRules.near(run, kind + ".pts", times.get(packet) - ours, packets.get(packet).pts() - theirs,
                        2.0 / 90_000);
            }
        }
        for (var video : tracks.stream().filter(VideoTrack.class::isInstance).map(VideoTrack.class::cast).toList()) {
            var index = reading.stream("video", 0);
            TrackRules.equal(run, "video.size", video.width() + "x" + video.height(), reading.text(index, "width")
                    + "x" + reading.text(index, "height"));
        }
        for (var audio : tracks.stream().filter(AudioTrack.class::isInstance).map(AudioTrack.class::cast).toList()) {
            var index = reading.stream("audio", 0);
            TrackRules.equal(run, "audio.rate", Integer.toString(audio.sampleRate()), reading.text(index,
                    "sample_rate"));
            var sound = copy.decode(run, clear, copy.stream("audio", 0));
            Reading.expectQuiet(run, "clear", sound.warnings());
            run.expect("audio.samples", java.util.Arrays.deepEquals(sound.samples(), reading.decode(run, playlist,
                    index, options).samples()), "ffmpeg decrypts another sound");
        }
        var pictures = Reading.pictures(run, clear, -1);
        Reading.expectQuiet(run, "clear", pictures.get(1));
        var other = Reading.pictures(run, playlist, -1, options).getFirst();
        // ffmpeg hands on the last two packets of a playlist still encrypted, which a decryption by the steps of
        // Apple's "MPEG-2 Stream Encryption Format for HTTP Live Streaming" shows; those two are judged by their decode
        var last = pictures.getFirst().size() - 2;
        run.measure("pictures.last", pictures.getFirst().subList(last, last + 2));
        run.expect("video.pictures", other.size() == last + 2 && other.subList(0, last).equals(pictures.getFirst()
                .subList(0, last)), "not the pictures ffmpeg decrypts, of which there are " + other.size());
    }

    /** Compares the description of a file that ffprobe does not read with those of MP4Box and mkvmerge. */
    private static void without(com.github.auties00.smalt.probe.MediaInfo info, Path file, CaseRun run)
            throws Exception {
        if (file.toString().endsWith(".ogg")) {
            var answer = SecondJudge.mkvmerge(run, file);
            var tracks = Json.list(answer, "tracks").size();
            run.expect("streams", info.streams().size() == tracks, info.streams().size() + " streams, mkvmerge finds "
                    + tracks);
            return;
        }
        String text;
        try {
            text = SecondJudge.describe(run, file);
        } catch (IllegalStateException unread) {
            text = "Not Compliant";
        }
        Skip.when(text.contains("Not Compliant"), "input:no-judge", "neither ffprobe nor MP4Box reads it");
        for (var kind : List.of("vide", "soun")) {
            var parts = java.util.Arrays.stream(text.split("# Track ")).filter(part -> part.contains("Media Type: "
                    + kind)).toList();
            var streams = new ArrayList<StreamInfo>(kind.equals("vide") ? info.videoStreams() : info.audioStreams());
            run.expect(kind + ".streams", parts.size() == streams.size(), streams.size() + " streams, MP4Box finds "
                    + parts.size());
            for (var index = 0; index < Math.min(parts.size(), streams.size()); index++) {
                SecondJudge.entry(run, "codec", kind, streams.get(index) instanceof VideoStreamInfo video
                        ? video.codec() : ((AudioStreamInfo) streams.get(index)).codec(), parts.get(index));
                if (streams.get(index) instanceof VideoStreamInfo video) {
                    var size = Pattern.compile("Visual Sample Entry Info: width=(\\d+) height=(\\d+)").matcher(parts
                            .get(index));
                    run.expect("size", !size.find() || size.group(1).equals(Integer.toString(video.width())) && size
                            .group(2).equals(Integer.toString(video.height())), video.width() + "x" + video.height()
                            + ", MP4Box reads " + parts.get(index).lines().filter(line -> line.contains("Visual"))
                            .findFirst().orElse("none"));
                }
                var samples = Pattern.compile("(?:Media Samples: |Fragmented track: )(\\d+)").matcher(parts.get(index));
                if (samples.find() && streams.get(index).frameCount().isPresent()) {
                    var count = streams.get(index).frameCount().getAsLong();
                    run.expect("count", Long.parseLong(samples.group(1)) == count, count + ", MP4Box reads "
                            + samples.group(1));
                }
            }
        }
    }

    /**
     * {@return whether the sounds Smalt lists are all those of one version of the program table, as TSDuck reads it}
     */
    private static boolean program(com.github.auties00.smalt.probe.MediaInfo info, Path file, CaseRun run)
            throws Exception {
        var ids = new java.util.TreeSet<Integer>();
        info.audioStreams().forEach(stream -> stream.trackId().ifPresent(ids::add));
        var tables = new String(run.ask(Oracle.Tool.TSTABLES, "--tid", "2", file.toString()).stdout(),
                StandardCharsets.UTF_8);
        for (var table : tables.split("\\* PMT")) {
            var sounds = new java.util.TreeSet<Integer>();
            Pattern.compile("Elementary stream: .*Audio.*PID: 0x([0-9A-F]+)").matcher(table).results().forEach(match ->
                    sounds.add(Integer.parseInt(match.group(1), 16)));
            if (!sounds.isEmpty() && sounds.equals(ids)) {
                return true;
            }
        }
        return false;
    }

    private static void describe(Path file, CaseRun run) throws Exception {
        var answer = Oracle.execute(Oracle.Tool.FFPROBE, java.time.Duration.ofMinutes(1), null, List.of("-v", "error",
                "-show_streams", "-of", "json", file.toString()));
        var theirs = answer.exitCode() == 0 && !Json.list(Json.parse(new String(answer.stdout(),
                StandardCharsets.UTF_8)), "streams").isEmpty();
        com.github.auties00.smalt.probe.MediaInfo info;
        try {
            info = Media.probe(file);
        } catch (MediaException | java.io.EOFException refused) {
            run.measure("refused", refused.toString());
            run.expect("opened", !theirs, "ffprobe reads it, Smalt refuses it: " + refused);
            return;
        }
        if (!theirs) {
            without(info, file, run);
            return;
        }
        var reading = Reading.of(run, file);
        if (reading.programs().size() > 1) {
            // one of them at least, if any can be described
            var known = java.util.stream.IntStream.range(0, reading.streams()).filter(index -> reading.value(index,
                    "width") > 0 || reading.value(index, "sample_rate") > 0).toArray();
            run.expect("program", known.length == 0 || java.util.Arrays.stream(known).anyMatch(index -> plays(info,
                    reading, index)), "Smalt describes no program, ffprobe " + known.length + " streams");
        }
        for (var kind : List.of("video", "audio")) {
            var streams = new ArrayList<StreamInfo>();
            streams.addAll(kind.equals("video") ? info.videoStreams() : info.audioStreams());
            var indexes = new ArrayList<Integer>();
            for (var rank = 0; reading.stream(kind, rank) >= 0; rank++) {
                var index = reading.stream(kind, rank);
                if (!"1".equals(reading.text(index, "disposition", "attached_pic")) && plays(info, reading, index)) {
                    indexes.add(index);
                }
            }
            run.expect(kind + ".streams", streams.size() == indexes.size() || kind.equals("audio") && !streams
                    .isEmpty() && "mpegts".equals(reading.format("format_name")) && program(info, file, run), streams
                    .size() + " streams, ffprobe finds "
                    + indexes.size());
            if (streams.size() != indexes.size()) {
                continue;
            }
            for (var rank = 0; rank < indexes.size(); rank++) {
                switch (streams.get(rank)) {
                    case VideoStreamInfo video -> video(run, video, reading, indexes.get(rank), file);
                    case AudioStreamInfo audio -> {
                        audio(run, audio, reading, indexes.get(rank));
                        unnamed(run, "audio", audio.codec(), reading, indexes.get(rank), file);
                    }
                    default -> throw new AssertionError();
                }
                common(run, kind, streams.get(rank), reading, indexes.get(rank), file);
            }
        }
        if (!info.audioStreams().isEmpty() && reading.programs().size() < 2) {
            chosen(run, file, info.audioStreams(), reading);
        }
        run.reached("asked");
    }

    /**
     * Returns whether a stream is one to compare. Of a transport stream with several programs Smalt describes one,
     * unless asked for all (TsDemuxerOptions.allPrograms); and a stream of which ffprobe finds neither a size nor a
     * rate, for want of a packet in the clear, is one that neither tool can describe.
     */
    private static boolean plays(com.github.auties00.smalt.probe.MediaInfo info, Reading reading, int index) {
        if (!"mpegts".equals(reading.format("format_name"))) {
            return true;
        }
        if (!(reading.value(index, "width") > 0) && !(reading.value(index, "sample_rate") > 0)) {
            return false;
        }
        var ids = info.streams().stream().filter(stream -> stream.trackId().isPresent()).map(stream -> stream.trackId()
                .getAsInt()).toList();
        return reading.programs().size() < 2 || reading.programs().stream().anyMatch(program -> program.contains(index)
                && program.stream().anyMatch(other -> ids.contains(Integer.decode(reading.text(other, "id")))));
    }

    private static void common(CaseRun run, String kind, StreamInfo stream, Reading reading, int index, Path file)
            throws IOException {
        var language = reading.text(index, "tags", "language");
        if (language != null && !language.equals("und")) {
            TrackRules.equal(run, kind + ".language", stream.language().orElse(null), language);
        }
        var packets = reading.packets(index);
        var duration = reading.value(index, "duration");
        if (duration > 0 && packets.size() != 1) {
            // a transport stream has no field for it, and ffprobe reads the end of the file for the last times
            run.expect("mpegts".equals(reading.format("format_name")) ? "duration.unstored" : kind
                    + ".duration.known", stream.durationMicros().isPresent(), "ffprobe has " + duration + " s");
            if (stream.durationMicros().isPresent()) {
                var ours = stream.durationMicros().getAsLong() / 1e6;
                // a tick of the container, or the microsecond of Smalt's API
                var tolerance = Math.max(reading.tick(index), 2e-6);
                if (Math.abs(ours - duration) <= tolerance) {
                    run.expect(kind + ".duration", true, "");
                } else {
                    var others = others(run, kind, reading, index, file, ours);
                    // MP4Box prints milliseconds; a decode is whole samples
                    run.expect(kind + ".duration", others.stream().anyMatch(other -> Math.abs(ours - other)
                            <= Math.max(tolerance, 0.001)), ours + " s, ffprobe " + duration + ", the other judges "
                            + others);
                }
            }
        }
        var frames = stream.frameCount();
        if (frames.isPresent()) {
            var ours = frames.getAsLong();
            if (packets.isEmpty()) {
                run.measure("undecided." + kind + ".count", ours + ", ffprobe reads no packet");
                return;
            }
            var counted = ours == packets.size() || mp4(reading) && track(run, reading, index, file).contains(
                    "Media Samples: " + ours) || mp4(reading) && track(run, reading, index, file).contains(
                    "Fragmented track: " + ours + " samples");
            // an edit list leaves packets out of ffprobe's list, and it lists none of some files with subsegments
            run.expect(kind + ".count", counted, ours + ", ffprobe reads " + packets.size()
                    + " packets, and MP4Box does not side with Smalt");
        }
    }

    private static boolean mp4(Reading reading) {
        return String.valueOf(reading.format("format_name")).contains("mp4");
    }

    /**
     * Returns the durations further judges give a stream: the time its packets span, what ffmpeg decodes of a sound,
     * and for an MP4 MP4Box's duration of the track and of its media.
     */
    private static List<Double> others(CaseRun run, String kind, Reading reading, int index, Path file,
                                       double ours)
            throws IOException {
        var durations = new ArrayList<Double>();
        if (kind.equals("audio") && reading.gapless() > 0) {
            durations.add(reading.gapless() / reading.value(index, "sample_rate"));
        }
        var packets = reading.packets(index);
        var start = packets.stream().mapToDouble(Reading.Packet::pts).min().orElse(0);
        var description = mp4(reading) ? track(run, reading, index, file) : "";
        // MP4Box gives a fragmented track an edit of no length, which stands for all of it
        description = description.replaceAll("edits: track duration is 00:00:00.000", "");
        if (!description.contains("edits: track duration") && !(kind.equals("audio") && start < 0)) {
            // with an edit list or a priming before time zero the packets span more than is played
            durations.add(packets.stream().mapToDouble(packet -> packet.pts() + packet.duration()).max().orElse(0)
                    - start);
        }
        if (kind.equals("audio") && Files.size(file) < 6_000_000) {
            var rate = reading.value(index, "sample_rate");
            try {
                // without the priming and the padding that the file declares, where ffmpeg plays them
                durations.add(reading.presented(file, index, reading.decode(run, file, index).samples(), (int) Math
                        .round(ours * rate))[0].length / rate);
            } catch (IllegalStateException undecodable) {
                run.measure("undecodable", undecodable.getMessage().lines().findFirst().orElse(""));
            }
        }
        if ("mp3".equals(reading.format("format_name")) && Oracle.find(Oracle.Tool.LAME).isPresent()) {
            var wav = com.github.auties00.smalt.testkit.Scratch.directory("reader").resolve("lame.wav");
            run.ask(Oracle.Tool.LAME, "--decode", file.toString(), wav.toString());
            durations.add((Files.size(wav) - 44) / 2 / reading.value(index, "channels") / reading.value(index,
                    "sample_rate"));
        }
        if (mp4(reading)) {
            // the edits say what is played; the media, only where there are none
            var matcher = Pattern.compile((description.contains("edits: track duration") ? "track duration is"
                    : "(?:Media Duration|recomputed)") + " (\\d+):(\\d+):([\\d.]+)").matcher(description);
            while (matcher.find()) {
                durations.add(Integer.parseInt(matcher.group(1)) * 3600 + Integer.parseInt(matcher.group(2)) * 60
                        + Double.parseDouble(matcher.group(3)));
            }
        }
        run.measure(kind + ".durations", durations);
        return durations;
    }

    /** {@return what MP4Box says about one track, found by its id} */
    private static String track(CaseRun run, Reading reading, int index, Path file) throws IOException {
        var id = Integer.decode(reading.text(index, "id"));
        String description;
        try {
            description = SecondJudge.describe(run, file);
        } catch (IllegalStateException unread) {
            run.measure("mp4box", "does not read the file");
            return "";
        }
        for (var part : description.split("# Track ")) {
            if (part.contains("- ID " + id + " -")) {
                return part;
            }
        }
        return "";
    }

    private static void video(CaseRun run, VideoStreamInfo video, Reading reading, int index, Path file)
            throws IOException {
        codec(run, "video", video.codec(), reading, index);
        unnamed(run, "video", video.codec(), reading, index, file);
        var size = video.width() + "x" + video.height();
        var theirs = reading.text(index, "width") + "x" + reading.text(index, "height");
        // the sample entry and the coded stream may differ: MP4Box reads the entry, ffprobe the stream
        run.expect("video.size", size.equals(theirs) || mp4(reading) && track(run, reading, index, file).contains(
                "width=" + video.width() + " height=" + video.height()), size + ", ffprobe reads " + theirs);
        var aspect = reading.value(index, "sample_aspect_ratio");
        // without a pasp box ffprobe computes a ratio from the size of the track, which ISO/IEC 14496-12 section 12.1.4
        // does not make one; MP4Box prints the box only
        if (mp4(reading) && Pattern.compile("Pixel Aspect Ratio (\\d+:\\d+)").matcher(track(run, reading, index, file))
                .results().anyMatch(ratio -> ratio.group(1).equals(video.sampleAspectRatio().map(value -> value
                        .numerator() + ":" + value.denominator()).orElse("1:1")))) {
            // the box and the coded stream may differ, as with the size
            run.checked("video.aspect");
        } else if (aspect > 0 && Double.isFinite(aspect) && (aspect == 1 || !mp4(reading) || track(run, reading, index,
                file).contains("Pixel Aspect Ratio"))) {
            TrackRules.near(run, "video.aspect", video.sampleAspectRatio().map(ratio -> ratio.toDouble()).orElse(1.0),
                    aspect, 1e-3);
        }
        if (video.frameRate().isEmpty() && String.valueOf(reading.format("format_name")).contains("matroska")
                && Json.at(SecondJudge.mkvmerge(run, file), "tracks", index, "properties",
                "default_duration") == null) {
            run.measure("undecided.video.frame-rate", "none, mkvmerge finds no default duration, ffprobe reads "
                    + reading.text(index, "avg_frame_rate"));
        }
        var average = video.frameRate().isEmpty() && run.measured("undecided.video.frame-rate") ? Double.NaN
                : reading.value(index, "avg_frame_rate");
        var base = reading.value(index, "r_frame_rate");
        if (average > 0 && Double.isFinite(average) && reading.packets(index).size() > 1) {
            // ffprobe has two: the mean, and the lowest one all times are multiples of; a rate that is declared may be
            // either. The mean is over the packets, of which the last has no gap behind it
            var rate = video.frameRate().map(value -> value.toDouble()).orElse(Double.NaN);
            var slack = 1.0 / reading.packets(index).size() + 1e-3;
            run.expect("video.frame-rate", Math.abs(rate / average - 1) <= slack || Math.abs(rate / base - 1) <= 1e-3,
                    rate + ", ffprobe reads " + average + " and " + base);
        }
        color(run, video, reading, index, file);
        var format = reading.text(index, "pix_fmt");
        var digits = format == null ? null : Pattern.compile("(9|10|12|14|16)(?:le|be)$").matcher(format);
        if (format != null && video.bitDepth().isPresent() && format.matches("(yuvj?|gray|nv|p0|gbr).*")) {
            var bits = digits.find() ? digits.group(1) : "8";
            if (!bits.equals(Integer.toString(video.bitDepth().getAsInt())) && "vvc".equals(reading.text(index, "codec_name"))) {
                // the parameter sets decide, which ffprobe decodes: a configuration box that states something else is wrong, and
                // Smalt, which only passes that on, is told from one that gives neither
                var box = Pattern.compile("<VVCDecoderConfigurationRecord[^>]*chroma_bit_depth=\"(\\d+)\"").matcher(new String(
                        run.judge(Oracle.Tool.MP4BOX, "-diso", file.toString(), "-std"), StandardCharsets.UTF_8));
                run.measure("video.depth-of-the-stream", bits);
                if (box.find() && box.group(1).equals(Integer.toString(video.bitDepth().getAsInt()))) {
                    run.expect("video.depth-of-the-box", false, video.bitDepth().getAsInt() + " as the configuration box states, the"
                            + " stream has " + bits);
                    bits = box.group(1);
                }
            }
            TrackRules.equal(run, "video.depth", Integer.toString(video.bitDepth().getAsInt()), bits);
        }
        var matrix = reading.sideData(index, "Display Matrix");
        if (matrix != null) {
            var turn = Math.floorMod(Math.round(-Double.parseDouble(String.valueOf(Json.at(matrix, "rotation")))), 360);
            var ours = switch (video.orientation()) {
                case ROTATE_90, TRANSPOSE -> 90;
                case ROTATE_180, FLIP_VERTICAL -> 180;
                case ROTATE_270, TRANSVERSE -> 270;
                default -> 0;
            };
            if (turn % 90 == 0) {
                TrackRules.equal(run, "video.rotation", Integer.toString(ours), Integer.toString(turn));
            }
        }
    }

    /** States the rules of the code points that ffprobe names; those it leaves out say nothing. */
    private static void color(CaseRun run, VideoStreamInfo video, Reading reading, int index, Path file)
            throws IOException {
        var color = video.color();
        for (var field : List.of("color_primaries", "color_transfer", "color_space", "color_range")) {
            var theirs = reading.text(index, field);
            if (theirs == null || theirs.equals("unknown") || theirs.equals("reserved")) {
                // ffprobe says so too where the boxes know: only a value that nothing holds is invented
                var ours = color.isEmpty() ? null : switch (field) {
                    case "color_primaries" -> color.get().primaries().name();
                    case "color_transfer" -> color.get().transfer().name();
                    case "color_space" -> color.get().matrix().name();
                    default -> color.get().range() == com.github.auties00.smalt.image.ColorRange.FULL ? "FULL" : null;
                };
                run.expect("video." + field + ".invented", ours == null || ours.equals("UNSPECIFIED"), ours
                        + ", ffprobe finds none");
                continue;
            }
            if (field.equals("color_range") && theirs.equals("tv")) {
                // the default, which ffprobe names for some codecs without being told
                run.expect("video.color_range", color.isEmpty() || color.get().range() != com.github.auties00.smalt
                        .image.ColorRange.FULL, "full, ffprobe reads tv");
                continue;
            }
            if (color.isEmpty() && mp4(reading) && !List.of("h264", "hevc", "av1", "vp9", "vvc", "mpeg2video").contains(
                    reading.text(index, "codec_name")) && !run.judgeJson(Oracle.Tool.EXIFTOOL, "-j", "-n",
                    "-ColorPrimaries", "-TransferCharacteristics", "-MatrixCoefficients", "-VideoFullRangeFlag", file
                            .toString()).toString().matches(".*(Primaries|Characteristics|Coefficients|RangeFlag).*")) {
                // ExifTool finds no color in the boxes, and the coded pictures of these codecs are ffmpeg's to know:
                // one tool alone does not decide
                run.measure("undecided.video." + field, "none, ffprobe reads " + theirs);
                continue;
            }
            if (color.isEmpty()) {
                run.expect("video." + field, false, "none, ffprobe reads " + theirs);
                continue;
            }
            if (field.equals("color_range") && mp4(reading) && theirs.equals("pc") && String.valueOf(Json.at(run
                    .judgeJson(Oracle.Tool.EXIFTOOL, "-j", "-n", "-VideoFullRangeFlag", file.toString()), 0,
                    "VideoFullRangeFlag")).equals("0")) {
                // the cameras of one maker write one range into the box and another into the stream: ExifTool reads the
                // box, as Smalt does
                run.expect("video.color_range", color.get().range() != com.github.auties00.smalt.image.ColorRange.FULL,
                        "full, the box says limited");
                continue;
            }
            var ours = switch (field) {
                case "color_primaries" -> TrackRules.primaries(color.get().primaries());
                case "color_transfer" -> TrackRules.transfer(color.get().transfer());
                case "color_space" -> TrackRules.matrix(color.get().matrix());
                default -> color.get().range() == com.github.auties00.smalt.image.ColorRange.FULL ? "pc" : "tv";
            };
            TrackRules.equal(run, "video." + field, ours, theirs);
        }
    }

    private static void audio(CaseRun run, AudioStreamInfo audio, Reading reading, int index) throws IOException {
        codec(run, "audio", audio.codec(), reading, index);
        TrackRules.equal(run, "audio.rate", Integer.toString(audio.sampleRate()), reading.text(index, "sample_rate"));
        TrackRules.equal(run, "audio.channels", Integer.toString(audio.channels()), reading.text(index, "channels"));
        var speakers = reading.speakers(index);
        if (speakers != null) {
            run.expect("audio.layout.known", audio.layout().isPresent(), "none, ffprobe reads " + speakers);
        }
        if (speakers != null && audio.layout().isPresent()) {
            var ours = TrackRules.folded(TrackRules.names(audio.layout().get()));
            run.expect("audio.layout", ours.equals(TrackRules.folded(speakers)), ours + ", ffprobe reads " + speakers);
            if (audio.codec().isPcm()) {
                // a packet of PCM has the channels in the order of the file, which no decoder puts right
                var order = TrackRules.foldedNames(TrackRules.names(audio.layout().get()));
                run.expect("audio.layout.order", order.equals(TrackRules.foldedNames(speakers)), order + ", ffprobe reads " + speakers);
            }
        }
        var bits = reading.value(index, "bits_per_raw_sample");
        if ((audio.codec() == Codec.FLAC || audio.codec() == Codec.ALAC || audio.codec().isPcm()) && bits > 0) {
            TrackRules.equal(run, "audio.depth", audio.bitsPerSample().isPresent() ? Integer.toString(audio
                    .bitsPerSample().getAsInt()) : null, Integer.toString((int) bits));
        }
    }

    private static void codec(CaseRun run, String kind, Codec codec, Reading reading, int index) {
        var name = reading.text(index, "codec_name");
        if (name == null || name.equals("unknown") || name.equals("none")) {
            run.measure(kind + ".unnamed", codec + ", ffprobe " + name);
            return;
        }
        if (name.equals("s302m")) {
            run.expect(kind + ".codec", codec.isPcm(), codec + ", ffprobe reads " + name);
        } else {
            var ours = TrackRules.codecName(com.github.auties00.smalt.transcode.OutputContainer.MP4, codec);
            run.expect(kind + ".codec", simplified(ours).equals(simplified(name)), ours + ", ffprobe reads " + name);
        }
    }

    /** States the codec of a stream that ffprobe finds and does not name, by MP4Box or mkvmerge. */
    private static void unnamed(CaseRun run, String kind, Codec codec, Reading reading, int index, Path file)
            throws IOException {
        if (!run.measured(kind + ".unnamed")) {
            return;
        }
        var name = reading.text(index, "codec_name");
        if (name != null && !name.equals("unknown") && !name.equals("none")) {
            return;
        }
        if (mp4(reading)) {
            SecondJudge.entry(run, kind + ".codec", kind.equals("video") ? "vide" : "soun", codec, track(run, reading,
                    index, file));
        } else if (String.valueOf(reading.format("format_name")).contains("matroska")) {
            TrackRules.equal(run, kind + ".codec", SecondJudge.identifier(codec), String.valueOf(Json.at(SecondJudge
                    .mkvmerge(run, file), "tracks", index, "properties", "codec_id"))
                    // the name RealMedia files of RealAudio 1.0 in the third version of the container give it
                    .replace("A_REAL/LPCJ", "A_REAL/14_4"));
        } else {
            run.expect(kind + ".codec", false, codec + ", and no tool names it");
        }
    }

    private static String simplified(String name) {
        // the framing of AAC in a transport stream is no other codec
        return name.equals("dv") ? "dvvideo" : name.equals("aac_latm") ? "aac"
                : name.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    private static final Pattern MAPPED = Pattern.compile("Stream #0:(\\d+)(?:\\[[^\\]]*\\])?(?:\\([^)]*\\))? -> #0:0");

    /** States the rule that the track played when none is asked for is the one ffmpeg takes, with as many samples. */
    private static void chosen(CaseRun run, Path file, List<AudioStreamInfo> streams, Reading reading)
            throws Exception {
        var answer = Oracle.execute(Oracle.Tool.FFMPEG, java.time.Duration.ofMinutes(2), null, List.of("-hide_banner",
                "-v", "info", "-i", file.toString(), "-vn", "-sn", "-dn", "-c:a", "copy", "-f", "null", "-"));
        var match = MAPPED.matcher(answer.stderr());
        if (!match.find()) {
            run.measure("chosen", "ffmpeg plays none");
            return;
        }
        var theirs = Integer.parseInt(match.group(1));
        int ours;
        try (var source = MediaSource.of(file); var reader = AudioReader.open(source)) {
            ours = reader.track().id();
        } catch (MediaException exception) {
            run.measure("chosen", exception.toString());
            return;
        }
        for (var rank = 0; rank < streams.size(); rank++) {
            if (streams.get(rank).trackId().orElse(-1) == ours) {
                run.expect("chosen", reading.stream("audio", rank) == theirs, "Smalt plays stream "
                        + reading.stream("audio", rank) + ", ffmpeg stream " + theirs);
            }
        }
    }
}
