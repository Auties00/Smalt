package com.github.auties00.smalt.harness.structured;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.audio.process.Biquad;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.mp4.Mp4Remuxer;
import com.github.auties00.smalt.container.mp4.RemuxOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.harness.cost.AudioSeekCostTest;
import com.github.auties00.smalt.harness.edits.TagEditTest;
import com.github.auties00.smalt.harness.extremes.BoundedSink;
import com.github.auties00.smalt.harness.extremes.Judges;
import com.github.auties00.smalt.harness.extremes.Timing;
import com.github.auties00.smalt.harness.privacy.MediaPrivacyTest;
import com.github.auties00.smalt.harness.reader.SecondReader;
import com.github.auties00.smalt.harness.reader.TrackRules;
import com.github.auties00.smalt.harness.join.SeekJoinTest;
import com.github.auties00.smalt.harness.ways.Contents;
import com.github.auties00.smalt.harness.ways.PlainVideo;
import com.github.auties00.smalt.harness.ways.SequenceTest;
import com.github.auties00.smalt.harness.ways.WaysTest;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.metadata.TagWriteOptions;
import com.github.auties00.smalt.property.MuxDemuxIdentityTest;
import com.github.auties00.smalt.property.PackageDemuxIdentityTest;
import com.github.auties00.smalt.property.Streams;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.container.DemuxDump;
import com.github.auties00.smalt.testkit.fuzz.FuzzMedia;
import com.github.auties00.smalt.testkit.fuzz.FuzzRemux;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.HasLocation;
import com.github.auties00.smalt.testkit.harness.Openings;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.PlainSound;
import com.github.auties00.smalt.testkit.harness.Planted;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.testkit.harness.Samples;
import com.github.auties00.smalt.testkit.harness.Ways;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.transcode.AudioTranscodeOptions;
import com.github.auties00.smalt.transcode.Fade;
import com.github.auties00.smalt.transcode.FadeCurve;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import com.github.auties00.smalt.transcode.VideoTranscodeOptions;

import org.opentest4j.TestAbortedException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/** Builds the file of a description of the media domain and runs its operations on it. */
final class MediaRun {
    /** A place no other content of a file spells, so that its bytes can be searched for it. */
    private static final String PLACE = Planted.ISO_6709;

    /** The longest files whose sound is sought in or coded anew: a sound is held as a whole, more than once. */
    private static final double PLAYED = 65;

    /** The most samples of a sound that is played, all channels together: ten minutes of one channel. */
    private static final double HELD = 32e6;

    /** The rates sounds are transcoded to. */
    private static final List<Integer> RATES = List.of(8000, 11_025, 96_000, 44_101, 48_000);

    /** The most bytes of a file that is read packet by packet in every way. */
    private static final long READ = 4L << 20;

    /**
     * The file an operation finds.
     *
     * @param container its container
     * @param layout the layout of the description, {@code plain} for a file Smalt wrote
     * @param path the file
     * @param codecs the codecs of its tracks
     * @param seconds how long it lasts, by the packets that went into it
     */
    private record Media(OutputContainer container, String layout, Path path, List<Codec> codecs, double seconds) {
        String format() {
            return container.name().toLowerCase().replace('_', '-') + "/" + String.join("+", codecs.stream()
                    .map(Essence::name).toList());
        }

        Media with(OutputContainer other) {
            return new Media(other, layout, path, codecs, seconds);
        }

        boolean sound() {
            return codecs.stream().anyMatch(codec -> codec.kind() == TrackKind.AUDIO);
        }

        /** The codec of the first sound. */
        Codec audio() {
            return codecs.stream().filter(codec -> codec.kind() == TrackKind.AUDIO).findFirst().orElseThrow();
        }

        boolean pictures() {
            return codecs.stream().anyMatch(codec -> codec.kind() == TrackKind.VIDEO);
        }

        /** The format as the rows of {@link Samples} spell it, of the first sound or the pictures. */
        String sample() {
            var name = switch (container) {
                case MP4, MOV, M4A, FRAGMENTED_MP4 -> "mp4";
                case OGG, OGG_FLAC -> "ogg";
                case MPEG_TS -> "mpegts";
                default -> container.name().toLowerCase();
            };
            var codec = codecs.stream().filter(other -> other.kind() == TrackKind.AUDIO).findFirst()
                    .orElse(codecs.getFirst());
            return name + "/" + (codec.isPcm() ? "pcm" : Essence.name(codec));
        }

        boolean measured() {
            return Openings.measured(new Samples.Sample(sample(), container == OutputContainer.FRAGMENTED_MP4
                    ? "fragmented" : layout, null));
        }
    }

    /** How long the first sound of the file lasts as it is built, in seconds. */
    private double first;

    /** The file that Smalt wrote of the description, and when each of its tracks was given to begin, in seconds. */
    private Path written;
    private final Map<Starts.Which, Double> given = new HashMap<>();

    /** Whether the files stay, for a person to look at with other tools. */
    static boolean keep;

    private final Description description;
    private final Trial trial;
    private final List<Path> files = new ArrayList<>();

    private MediaRun(Description description, Trial trial) {
        this.description = description;
        this.trial = trial;
    }

    static void run(Description description, Trial trial) throws Exception {
        var run = new MediaRun(description, trial);
        try {
            run.run();
        } finally {
            for (var file : run.files) {
                if (keep) {
                    System.out.println("# " + file.toAbsolutePath());
                    continue;
                }
                Files.deleteIfExists(file);
            }
        }
    }

    private void run() throws Exception {
        trial.trait(!description.plain("writer"), "by-" + description.get("writer"));
        trial.trait(!description.plain("layout"), description.get("layout"));
        var gap = Math.max(description.big("t1.gap"), description.big("t2.gap"));
        trial.trait(gap >= (1L << 31) - 1, "gap-31-bits");
        trial.trait(gap > 0 && gap < (1L << 31) - 1, "gap");
        trial.trait(!description.plain("t1.start") || !description.plain("t2.start"), "late");
        trial.trait(!description.plain("repeat"), "long");
        var media = description.plain("writer") ? mux() : outside();
        if (media == null) {
            return;
        }
        if (description.plain("writer")) {
            var coded = new ArrayList<Path>();
            for (var number = 1; number <= 2; number++) {
                if ((number == 1 || !description.plain("t2.codec")) && essence("t" + number + ".").outside()) {
                    coded.add(essence("t" + number + ".").file());
                }
            }
            if (!coded.isEmpty()) {
                trial.made(coded);
            }
        } else {
            trial.made(List.of(media.path()));
        }
        trial.fact("container", media.container().name());
        trial.fact("tracks", media.codecs().stream().map(Enum::name).toList());
        trial.fact("seconds", media.seconds());
        trial.fact("writer", description.get("writer"));
        trial.fact("damage", description.get("damage.kind"));
        if (description.get("layout").equals("unknown-size")) {
            media = new Media(media.container(), "unknown-size", change(media, MediaRun::withoutSizes), media.codecs(),
                    media.seconds());
        }
        if (!description.plain("damage.kind")) {
            damaged(media);
            return;
        }
        inspect(media);
        for (var number = 1; number <= MediaDomain.OPERATIONS && media != null; number++) {
            media = apply(media, "op" + number + ".");
        }
    }

    private Path scratch(OutputContainer container) throws IOException {
        var file = Scratch.directory("structured").resolve(ProcessHandle.current().pid() + "-" + files.size() + "."
                + container.extension());
        Files.deleteIfExists(file);
        files.add(file);
        return file;
    }

    // The file Smalt's muxer makes of coded streams.

    /** A stream of the description, with its times. */
    private record Placed(Streams.Encoded stream, boolean timed, long ticks, Timing timing) {
    }

    private Essence essence(String group) {
        var codec = Codec.valueOf(description.get(group + "codec"));
        var video = codec.kind() == TrackKind.VIDEO;
        return new Essence(codec, description.get(group + "coder").equals("ffmpeg"), video ? 0 : description.number(group
                + "rate"), video ? 0 : description.number(group + "channels"), description.number(group + (video
                ? "pictures" : "samples")), description.get(group + "size"), description.get(group + "group"));
    }

    private Placed placed(int number) throws Exception {
        var group = "t" + number + ".";
        var essence = essence(group);
        var coded = new Streams.Encoded[1];
        trial.step("code", "none/" + Essence.name(essence.codec()), run -> {
            try {
                coded[0] = essence.stream();
            } catch (IllegalArgumentException refused) {
                throw told(refused, description.number(group + "rate"));
            }
            run.expect("packets", !coded[0].packets().isEmpty(), "no packet");
        });
        if (coded[0] == null || coded[0].packets().isEmpty()) {
            return null;
        }
        var stream = essence.stream(description.number("repeat"));
        var track = stream.track();
        var base = description.plain(group + "base") ? track.timeBase() : new Rational(1, description.number(group
                + "base"));
        var start = description.big(group + "start");
        var gap = description.big(group + "gap");
        var ticks = 0L;
        Timing timing = null;
        List<Packet> packets;
        if (gap > 0 && stream.packets().size() > 2) {
            // the packets last alike, so their times are those of their ranks
            ticks = Math.max(1, track.timeBase().rescale(stream.packets().get(1).duration(), base));
            timing = new Timing("gap", start, gap, Math.min(description.number(group + "place"), stream.packets().size()
                    - 2));
            packets = timing.apply(stream.packets(), ticks, track.kind() == TrackKind.AUDIO,
                    description.get("container").equals("MPEG_TS"));
            var last = track.timeBase().rescale(stream.packets().getLast().duration(), base);
            if (track.codec() == Codec.OPUS && last > 0 && last < ticks) {
                // but for the last one, whose length says where the sound ends
                packets = new ArrayList<>(packets);
                var packet = packets.removeLast();
                packets.add(packet.withTiming(packet.pts(), packet.dts(), last));
            }
        } else {
            packets = stream.packets().stream().map(packet -> packet.withTiming(start + track.timeBase().rescale(
                    packet.pts(), base), packet.dts() == Packet.NO_TIMESTAMP ? packet.dts() : start + track.timeBase()
                    .rescale(packet.dts(), base), track.timeBase().rescale(packet.duration(), base))).toList();
        }
        var renamed = switch (track) {
            case AudioTrack audio -> audio.toBuilder().id(number).timeBase(base).duration(-1).build();
            case VideoTrack video -> video.toBuilder().id(number).timeBase(base).duration(-1).build();
            default -> throw new IllegalStateException("no track to write: " + track);
        };
        return new Placed(new Streams.Encoded(renamed, packets.stream().map(packet -> packet.withTrackId(number))
                .toList()), !description.plain(group + "base"), ticks, timing);
    }

    private List<Packet> ordered(List<Placed> tracks) {
        var packets = new ArrayList<Packet>();
        tracks.forEach(track -> packets.addAll(track.stream().packets()));
        if (description.plain("order")) {
            var bases = tracks.stream().map(track -> track.stream().track().timeBase()).toList();
            packets.sort(Comparator.comparing(packet -> Timing.nanos(packet.dts() == Packet.NO_TIMESTAMP ? packet.pts()
                    : packet.dts(), bases.get(packet.trackId() - 1))));
        }
        return packets;
    }

    /** The seconds of a sound that its track says to leave out at the start. */
    private static double primed(AudioTrack track) {
        // the head of Opus says it in samples of 48 kHz (RFC 7845, 5.1)
        var head = track.codec() == Codec.OPUS ? track.codecConfig().orElse(null) : null;
        return Math.max((double) track.skipSamples() / track.sampleRate(), head == null || head.length < 12 ? 0 : ((head[10]
                & 0xFF) | (head[11] & 0xFF) << 8) / 48_000.0);
    }

    private Media mux() throws Exception {
        var container = OutputContainer.valueOf(description.get("container"));
        var tracks = new ArrayList<Placed>();
        tracks.add(placed(1));
        if (!description.plain("t2.codec")) {
            tracks.add(placed(2));
        }
        if (tracks.contains(null)) {
            return null;
        }
        var file = scratch(container);
        var codecs = tracks.stream().map(track -> track.stream().track().codec()).toList();
        var longest = tracks.stream().mapToDouble(track -> seconds(track.stream())).max().orElse(0);
        first = tracks.stream().filter(track -> track.stream().track().kind() == TrackKind.AUDIO).findFirst()
                .map(track -> seconds(track.stream())).orElse(0.0);
        var media = new Media(container, "plain", file, codecs, longest);
        trial.trait(tracks.stream().anyMatch(track -> track.stream().packets().size() < 3), "short");
        trial.trait(tracks.stream().anyMatch(track -> track.stream().packets().stream().anyMatch(packet ->
                packet.pts() != packet.dts() && packet.dts() != Packet.NO_TIMESTAMP)), "reordered");
        this.written = file;
        var kinds = which(codecs);
        for (var rank = 0; rank < kinds.size(); rank++) {
            var stream = tracks.get(rank).stream();
            var starts = started(stream);
            // a sound that begins before zero is given with the time of its priming, which nobody plays
            given.put(kinds.get(rank), starts + (stream.track() instanceof AudioTrack sound ? Math.min(Math.max(0, -starts),
                    primed(sound)) : 0));
        }
        var written = new ArrayList<Packet>();
        var finished = new boolean[1];
        trial.step("write", media.format(), run -> {
            var refusal = false;
            var packets = ordered(tracks);
            try (var sink = new BoundedSink(file); var muxer = Containers.openMuxer(container, sink)) {
                for (var track : tracks) {
                    muxer.addTrack(track.stream().track());
                }
                if (!description.plain("tags")) {
                    muxer.setTags(tags(description.get("tags")));
                }
                for (var packet : packets) {
                    try {
                        muxer.writePacket(packet);
                    } catch (IllegalArgumentException | MediaException refused) {
                        run.expect("refused", unusual(tracks.get(packet.trackId() - 1), container, packet), "packet "
                                + written.size() + " of times the container stores is refused: " + refused);
                        refusal = true;
                        break;
                    }
                    written.add(packet);
                }
                muxer.finish();
                sink.finish();
                finished[0] = true;
            } catch (BoundedSink.Overflow | OutOfMemoryError overflow) {
                run.expect("bounded", false, "after " + written.size() + " packets: " + overflow);
            } catch (MediaException | RuntimeException failed) {
                run.expect(refusal ? "usable" : "finish", false, "after " + written.size() + " accepted packets: "
                        + failed);
            }
            run.expect("empty-file", Files.exists(file) && Files.size(file) > 0, "nothing is written" + (finished[0]
                    ? ", and finish() says that it worked" : ""));
        });
        if (!finished[0]) {
            return null;
        }
        var block = block(container, tracks);
        if (block > 0 && Files.size(file) <= READ) {
            trial.step("late-block", media.format(), "reader", "late-block:" + container.name().toLowerCase(), run ->
                    late(run, container, tracks, file, block));
        }
        for (var placed : tracks) {
            var track = placed.stream().track();
            var own = written.stream().filter(packet -> packet.trackId() == track.id()).toList();
            var alone = codecs.stream().filter(codec -> codec.kind() == track.kind()).count() == 1;
            if (own.isEmpty() || Files.size(file) > READ) {
                continue;
            }
            var format = media.container().name().toLowerCase().replace('_', '-') + "/" + Essence.name(track.codec());
            var whole = own.size() == placed.stream().packets().size() && MediaDomain.TIMED.contains(container);
            if (track.codec() == Codec.AV1 && container == OutputContainer.MPEG_TS && trial.asks()) {
                var rank = (int) tracks.stream().limit(track.id() - 1).filter(other -> other.stream().track().kind()
                        == TrackKind.VIDEO).count();
                trial.step("kept-ffmpeg", format, run -> Outside.av1(run, file, rank, own));
            }
            if (!alone) {
                // the gap of one sound beside another is the business of a file of one
                if (whole && description.plain("t" + track.id() + ".gap")) {
                    var rank = (int) tracks.stream().limit(track.id() - 1).filter(other -> other.stream().track().kind()
                            == track.kind()).count();
                    trial.step("kept", format, run -> kept(run, container, placed, rank, file));
                    if (rank > 0 && track.kind() == TrackKind.AUDIO) {
                        trial.step("kept-ffmpeg", format, run -> ends(run, container, placed.stream(), rank, file));
                    }
                }
                continue;
            }
            if (placed.timed() && track.codec().isPcm()) {
                // each container cuts it in its own way, so that only the length with its pauses can be compared; a pause of
                // a second or more is a splice for a transport stream
                if (whole && (container != OutputContainer.MPEG_TS || description.big("t" + track.id() + ".gap")
                        < description.number("t" + track.id() + ".base"))) {
                    trial.step("kept", format, run -> kept(run, container, placed, 0, file));
                }
                continue;
            }
            if (track.codec() == Codec.AV1 && container == OutputContainer.MPEG_TS) {
                trial.without("times", "ffprobe reads no AV1 in a transport stream");
            }
            if (placed.timed() && MediaDomain.TIMED.contains(container) && !(track.codec() == Codec.AV1 && container
                    == OutputContainer.MPEG_TS)) {
                var lasting = track.kind() == TrackKind.VIDEO && own.stream().allMatch(packet -> packet.pts()
                        == packet.dts());
                // MP4Box, the third judge of an MP4 file, reads files of one track
                if (tracks.size() == 1 || container.format() != ContainerFormat.MP4) {
                    var gap = track.timeBase().toMicros(description.big("t" + track.id() + ".gap")) / 1e6;
                    trial.step("times", format, "extremes", "mux:" + format + "/" + WriterDomain.jump(gap), run ->
                            Judges.state(run, container.format(), track.kind(), file,
                            Judges.written(own, track.timeBase(), lasting), track.timeBase(), TrackRules.lead(container,
                            placed.stream())));
                }
            } else if (own.size() == placed.stream().packets().size() && description.plain("repeat") && !(placed.timed()
                    && container == OutputContainer.MPEG_TS && track.codec() == Codec.AV1)) {
                // the frames of a stream that begins again last differently at the seams, which not every format says
                trial.step("identity", format, run -> identity(run, container, placed.stream(), file, late));
            } else if (whole && (!placed.timed() || track.codec() == Codec.AV1)) {
                trial.step("kept", format, run -> kept(run, container, placed, 0, file));
            }
            // of PCM, MP4Box counts the samples and ffprobe packets of its own
            if (trial.asks() && tracks.size() == 1 && container.format() == ContainerFormat.MP4 && !track.codec()
                    .isPcm()) {
                trial.step("judges", format, run -> Judges.disagreements(run, track.kind(), file).forEach(text ->
                        trial.disagree("mp4box." + text.substring(0, text.indexOf(':')) + "/" + format, text)));
            }
        }
        if (trial.asks() && usual() && Files.size(file) <= READ) {
            for (var kind : List.of(TrackKind.VIDEO, TrackKind.AUDIO)) {
                var placed = tracks.stream().filter(track -> track.stream().track().kind() == kind).findFirst();
                if (placed.isPresent()) {
                    var stream = placed.get().stream();
                    var name = container.name().toLowerCase();
                    trial.step("reader", name.replace('_', '-') + "/" + Essence.name(stream.track().codec()), "reader",
                            "mux:" + name + "/" + stream.track().codec().name().toLowerCase(), run ->
                            SecondReader.written(run, container, stream, tracks.stream().<Track>map(track -> track.stream()
                            .track()).toList(), file, late));
                }
            }
        }
        if (!description.plain("tags") && opens(media, "tags")) {
            trial.step("tags", media.format(), run -> {
                var read = TagEditor.read(file);
                run.expect("title", read.get(StandardTag.TITLE).equals(tags("title").get(StandardTag.TITLE)),
                        "the title reads " + read.get(StandardTag.TITLE));
                titled(run, file, tags(description.get("tags")), container);
                // of a transport stream only the title is written, as the name of its service
                if (description.get("tags").equals("full") && container != OutputContainer.MPEG_TS) {
                    var given = tags("full");
                    for (var tag : List.of(StandardTag.ARTIST, StandardTag.ALBUM, StandardTag.TRACK, StandardTag.DATE,
                            StandardTag.COMMENT)) {
                        // CafMuxer documents that a key keeps its first value
                        run.expect("others", read.getAll(tag).equals(given.getAll(tag)) || container
                                == OutputContainer.CAF && read.getAll(tag).equals(given.getAll(tag).subList(0, 1)), tag + " " + given.getAll(
                                tag) + " reads " + read.getAll(tag));
                    }
                }
            });
        }
        return media;
    }

    /** The names that ffprobe gives a tag, in the containers that it reads them of. */
    private static final Map<StandardTag, List<String>> NAMES = Map.of(StandardTag.TITLE, List.of("title", "service_name"),
            StandardTag.ARTIST, List.of("artist"), StandardTag.ALBUM, List.of("album"), StandardTag.TRACK, List.of("track",
            "tracknumber", "track number"), StandardTag.DATE, List.of("date", "date_released", "year"), StandardTag.COMMENT, List.of("comment",
            "comments"), StandardTag.GENRE, List.of("genre"));

    /** States that ffprobe finds each tag by its own name, and that what Smalt reads of the file has the title too. */
    private static void titled(CaseRun run, Path file, MediaTags tags, OutputContainer container) throws Exception {
        var answer = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_entries",
                "format_tags:stream_tags:program_tags", file.toString());
        var found = new java.util.HashMap<String, List<String>>();
        for (var holder : Stream.of(Stream.of(Json.at(answer, "format", "tags")), Json.list(answer, "streams").stream().map(
                stream -> Json.at(stream, "tags")), Json.list(answer, "programs").stream().map(program -> Json.at(program,
                "tags"))).flatMap(all -> all).toList()) {
            if (holder instanceof Map<?, ?> map) {
                map.forEach((name, value) -> found.computeIfAbsent(name.toString().toLowerCase(Locale.ROOT), _ -> new ArrayList<>())
                        .add(String.valueOf(value).strip()));
            }
        }
        for (var tag : List.of(StandardTag.TITLE, StandardTag.ARTIST, StandardTag.ALBUM, StandardTag.TRACK, StandardTag.DATE,
                StandardTag.COMMENT, StandardTag.GENRE)) {
            // of a transport stream only the title is written, as the name of its service
            var given = tags.getAll(tag).stream().map(String::strip).toList();
            if (given.isEmpty() || container == OutputContainer.MPEG_TS && tag != StandardTag.TITLE) {
                continue;
            }
            // of several artists some containers give one, others all of them in one line, and a number may stand without
            // how many there are
            var right = NAMES.get(tag).stream().flatMap(name -> found.getOrDefault(name, List.of()).stream()).anyMatch(value ->
                    given.contains(value) || value.equals(String.join(";", given)) || tag == StandardTag.TRACK && value.equals(
                    given.getFirst().replaceFirst("/.*", "")));
            var name = tag.name().toLowerCase(Locale.ROOT);
            run.expect("ffprobe." + name, right, "ffprobe finds no " + name + " " + given.getFirst() + ": " + answer.toString()
                    .replaceAll("\\s+", " "));
        }
        var number = tags.get(StandardTag.TRACK).orElse("");
        var all = List.of("tracktotal", "totaltracks", "total_parts").stream().flatMap(name -> found.getOrDefault(name, List.of())
                .stream()).toList();
        if (number.contains("/") && container != OutputContainer.MPEG_TS && (!all.isEmpty() || NAMES.get(StandardTag.TRACK)
                .stream().flatMap(name -> found.getOrDefault(name, List.of()).stream()).noneMatch(number::equals))) {
            // of a container that has a field of its own for how many there are
            run.expect("ffprobe.tracks", all.contains(number.replaceFirst(".*/", "")), "ffprobe finds " + all + " as the number of"
                    + " tracks of " + number + ": " + answer.toString().replaceAll("\\s+", " "));
        }
        var title = tags.get(StandardTag.TITLE).map(String::strip).orElse(null);
        if (title == null) {
            return;
        }
        // what a player shows, which the ways to open a file only hold against each other
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            run.expect("read.title", demuxer.metadata().containsValue(title), "the title " + title + " was written"
                    + ", the demuxer gives " + demuxer.metadata());
        }
        var info = com.github.auties00.smalt.Media.probe(MediaSource.of(file));
        run.expect("probe.title", info.tags().containsValue(title), "the title " + title + " was written"
                + ", the prober gives " + info.tags());
    }

    /** Whether the tracks have the times of their coders: the others are the business of {@link Judges}. */
    private boolean usual() {
        return Stream.of("repeat", "order", "t1.base", "t1.start", "t1.gap", "t2.base", "t2.start", "t2.gap").allMatch(
                description::plain);
    }

    /** Whether a packet has times its container has no room for, or that a muxer may refuse for being negative. */
    private static boolean unusual(Placed track, OutputContainer container, Packet packet) {
        var reordered = track.stream().packets().stream().anyMatch(other -> other.pts() != other.dts());
        return packet.pts() < 0 || track.timing() != null && !track.timing().storable(container.format(),
                track.stream().track().timeBase(), track.ticks(), reordered);
    }

    private static double seconds(Streams.Encoded stream) {
        var base = stream.track().timeBase();
        return stream.packets().isEmpty() ? 0 : base.toMicros(stream.packets().getLast().pts() + stream.packets()
                .getLast().duration() - stream.packets().getFirst().pts()) / 1e6;
    }

    /** States that a file gives back the packets of a stream, by the rules of the property tests. */
    private static void identity(CaseRun run, OutputContainer container, Streams.Encoded stream, Path file, double block)
            throws Exception {
        run.reached("runs");
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            var packets = new ArrayList<Packet>();
            Track read = null;
            for (var track : demuxer.tracks()) {
                if (read == null && track.kind() == stream.track().kind()) {
                    read = track;
                }
            }
            if (read == null) {
                throw new AssertionError("no " + stream.track().kind() + " track in the file");
            }
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                if (packet.trackId() == read.id()) {
                    packets.add(packet);
                }
            }
            if (packets.isEmpty()) {
                throw new AssertionError("no packet in the file");
            }
            // the first packet of Opus in MP4 has the time of the first sample that is kept (Mp4Track)
            var zero = container == OutputContainer.MPEG_TS || container.format() == ContainerFormat.MP4
                    && stream.track().codec() == Codec.OPUS;
            var base = stream.track().timeBase();
            // a block of Matroska has no time before zero, where the first packet of Vorbis lies
            var shift = (read.timeBase().toMicros(packets.getFirst().pts()) - base.toMicros(stream.packets().getFirst()
                    .pts())) / 1e6;
            var late = TrackRules.late(run, block, shift, 0.001 + 2e-6);
            MuxDemuxIdentityTest.assertPackets(container.name(), container, late ? moved(stream, Math.round(-shift
                    * base.denominator() / base.numerator())) : zero ? fromZero(stream) : stream, read, packets);
            run.checked("packets");
        }
    }

    /** Moves a stream whose priming lies before time zero, which a transport stream has no place for, as a whole. */
    private static Streams.Encoded fromZero(Streams.Encoded stream) {
        return stream.packets().getFirst().pts() >= 0 ? stream : moved(stream);
    }

    /** The seconds by which the whole file is moved, which {@link #late(CaseRun, OutputContainer, List, Path, double)} sets. */
    private double late;

    /**
     * States that a file of Matroska whose Vorbis starts one short block before time zero, a time it has no place for,
     * is moved by that block and by nothing else: every track of it, without a sample lost, and a copy no further.
     * Only then is this the legitimate difference that the owner approved, and only then do the other rules expect it.
     */
    private void late(CaseRun run, OutputContainer container, List<Placed> tracks, Path file, double block)
            throws Exception {
        var written = new ArrayList<Long>();
        for (var kind : List.of(TrackKind.VIDEO, TrackKind.AUDIO)) {
            tracks.stream().map(Placed::stream).filter(stream -> stream.track().kind() == kind).findFirst().ifPresent(
                    stream -> written.add(stream.track().timeBase().toMicros(stream.packets().getFirst().pts())));
        }
        var shifts = shifts(file, written);
        if (shifts.stream().allMatch(shift -> Math.abs(shift) <= 1002)) {
            return;
        }
        var micros = Math.round(block * 1e6);
        var whole = shifts.stream().allMatch(shift -> Math.abs(shift - micros) <= 1002)
                && Collections.max(shifts) - Collections.min(shifts) <= 1002;
        run.expect("tracks", whole, "the tracks are moved by " + shifts + " us, one short block of Vorbis is " + micros
                + " us");
        var played = samples(file);
        // of a sound that is repeated nobody says how much was coded, and ffmpeg does
        var coded = coded() >= 0 ? coded() : Outside.sound(run, PlainSound.known(file, container.name().toLowerCase() + "/"), 0,
                1).length;
        run.expect("samples", coded >= 0 && played >= coded, "Smalt plays " + played + " samples, coded were " + coded);
        var copy = scratch(container);
        try (var source = MediaSource.of(file); var sink = new BoundedSink(copy)) {
            Transcoder.transcode(source, sink, TranscodeOptions.remux(container));
        }
        var again = shifts(copy, written);
        var still = again.equals(shifts);
        run.expect("growth", still, "the tracks are moved by " + shifts + " us, those of a copy by " + again + " us");
        if (whole && coded >= 0 && played >= coded && still) {
            late = block;
            run.expect("accepted", false, "the whole file comes one short block of Vorbis late, which is " + micros
                    + " us");
        }
    }

    /** The microseconds by which the first video and the first audio track of a file start later than written. */
    private static List<Long> shifts(Path file, List<Long> written) throws Exception {
        var shifts = new ArrayList<Long>();
        for (var kind : List.of(TrackKind.VIDEO, TrackKind.AUDIO)) {
            try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
                var track = demuxer.tracks().stream().filter(other -> other.kind() == kind).findFirst().orElse(null);
                for (var packet = track == null ? null : demuxer.read(); packet != null; packet = demuxer.read()) {
                    if (packet.trackId() == track.id()) {
                        shifts.add(track.timeBase().toMicros(packet.pts()) - written.get(shifts.size()));
                        break;
                    }
                }
            }
        }
        return shifts;
    }

    /** The seconds of the short block of Vorbis that lies before time zero, where Matroska has none, or 0. */
    private static double block(OutputContainer container, List<Placed> tracks) {
        if (container.format() != ContainerFormat.MATROSKA) {
            return 0;
        }
        return tracks.stream().map(Placed::stream).filter(stream -> stream.track().codec() == Codec.VORBIS && stream
                .packets().getFirst().pts() < 0).mapToDouble(stream -> {
            var base = stream.track().timeBase();
            // two short blocks overlap by half, so the shortest packet plays half a block: that is what lies before. The last
            // packet may end sooner
            var shortest = stream.packets().stream().limit(stream.packets().size() - 1).mapToLong(Packet::duration).filter(duration -> duration > 0).min()
                    .orElse(0);
            return shortest == -stream.packets().getFirst().pts() ? base.toMicros(shortest) / 1e6 : 0;
        }).max().orElse(0);
    }

    /** Moves a stream so that it starts at zero. */
    private static Streams.Encoded moved(Streams.Encoded stream) {
        return moved(stream, stream.packets().getFirst().pts());
    }

    private static Streams.Encoded moved(Streams.Encoded stream, long first) {
        return new Streams.Encoded(stream.track(), stream.packets().stream().map(packet ->
                packet.withTiming(packet.pts() - first, packet.dts() == Packet.NO_TIMESTAMP ? packet.dts()
                        : packet.dts() - first, packet.duration())).toList());
    }

    private static MediaTags tags(String amount) {
        var tags = MediaTags.builder().set(StandardTag.TITLE, "A title, \u00E9\u4E16");
        if (amount.equals("full")) {
            tags.set(StandardTag.ARTIST, "One artist", "Another").set(StandardTag.ALBUM, "An album")
                    .set(StandardTag.TRACK, "3/12").set(StandardTag.DATE, "2021-05-04").set(StandardTag.COMMENT,
                            "x".repeat(300)).set("location", PLACE);
        }
        return tags.build();
    }

    // The file another tool makes, without Smalt but for the codecs only Smalt codes.

    private Media outside() throws Exception {
        var container = OutputContainer.valueOf(description.get("container"));
        var inputs = new ArrayList<Recipe>();
        var codecs = new ArrayList<Codec>();
        var longest = 0.0;
        for (var number = 1; number <= 2; number++) {
            if (number == 2 && description.plain("t2.codec")) {
                continue;
            }
            var essence = essence("t" + number + ".");
            codecs.add(essence.codec());
            var lasts = essence.rate() == 0 ? essence.length() / 25.0 : (double) essence.length() / essence.rate();
            longest = Math.max(longest, lasts);
            if (essence.rate() != 0 && first == 0) {
                first = lasts;
            }
            if (!essence.outside()) {
                trial.missed("[input:not-built] no outside tool codes " + essence.codec() + " here");
                return null;
            }
            inputs.add(essence.recipe());
        }
        trial.trait(longest < 0.05, "short");
        Path file;
        try {
            file = Corpus.file(description.get("layout").equals("coded") ? coded(container, essence("t1."))
                    : recipe(container, inputs));
        } catch (IOException | IllegalStateException refused) {
            // the other tool does not write this: nothing to judge Smalt by
            trial.missed("[input:not-built] " + refused.getMessage());
            return null;
        }
        var media = new Media(container, description.get("layout"), file, codecs, longest);
        if (MediaDomain.TIMED.contains(container)) {
            for (var codec : codecs) {
                if (codec.kind() == TrackKind.AUDIO && container.format() == ContainerFormat.MATROSKA) {
                    // Smalt counts the samples between the rounded times of Matroska, ffprobe gives the times as they are
                    continue;
                }
                if (codecs.stream().filter(other -> other.kind() == codec.kind()).count() == 1 && (codecs.size() == 1
                        || container.format() != ContainerFormat.MP4)) {
                    trial.step("agree", media.container().name().toLowerCase().replace('_', '-') + "/" + Essence.name(
                            codec), run -> Judges.agree(run, container.format(), codec.kind(), file));
                }
            }
        }
        return media;
    }

    private static Recipe coded(OutputContainer container, Essence essence) {
        var arguments = new ArrayList<>(essence.arguments());
        arguments.addAll(List.of("-fflags", "+bitexact"));
        return Recipe.ffmpeg(container.extension(), arguments.toArray(String[]::new));
    }

    private Recipe recipe(OutputContainer container, List<Recipe> inputs) {
        if (description.get("writer").equals("mkvmerge")) {
            // the same file every time: its identifiers are drawn from the seed, and it has no date
            var arguments = new ArrayList<>(List.of("-q", "--deterministic", "1", "-o", "{out}"));
            if (container == OutputContainer.WEBM) {
                arguments.add("--webm");
            }
            for (var index = 0; index < inputs.size(); index++) {
                arguments.add("{" + index + "}");
            }
            return Recipe.tool(Oracle.Tool.MKVMERGE, container.extension(), inputs, arguments.toArray(String[]::new));
        }
        var arguments = new ArrayList<>(List.of("-v", "error", "-y"));
        for (var index = 0; index < inputs.size(); index++) {
            arguments.addAll(List.of("-i", "{" + index + "}"));
        }
        for (var index = 0; index < inputs.size(); index++) {
            arguments.addAll(List.of("-map", Integer.toString(index)));
        }
        arguments.addAll(List.of("-c", "copy", "-strict", "-2"));
        switch (description.get("layout")) {
            case "index-first" -> arguments.addAll(List.of("-movflags", "faststart"));
            case "fragmented" -> arguments.addAll(List.of("-movflags", "empty_moov+default_base_moof" + (dolby() ? "+delay_moov" : ""),
                    "-frag_duration", "200000"));
            case "live" -> arguments.addAll(List.of("-live", "1"));
            default -> {
            }
        }
        if (container == OutputContainer.FRAGMENTED_MP4) {
            // the entry of AC-3 and E-AC-3 is made from their packets, so the movie has to wait for one
            arguments.addAll(List.of("-movflags", "frag_keyframe+empty_moov" + (dolby() ? "+delay_moov" : "")));
        }
        arguments.addAll(List.of("-fflags", "+bitexact", "{out}"));
        return Recipe.tool(Oracle.Tool.FFMPEG, container.extension(), inputs, arguments.toArray(String[]::new));
    }

    private boolean dolby() {
        return List.of("AC3", "EAC3").contains(description.get("t1.codec")) || List.of("AC3", "EAC3").contains(
                description.get("t2.codec"));
    }

    // Damage: the description names the part, and only the contract of the fuzz targets is stated.

    private void damaged(Media media) throws Exception {
        trial.trait(true, "damaged-" + description.get("damage.kind"));
        var place = description.place("damage.place");
        var file = change(media, data -> {
            var at = (int) (place * data.length);
            if (description.get("damage.kind").equals("cut")) {
                return Arrays.copyOf(data, Math.max(1, at));
            }
            var changed = data.clone();
            changed[at] ^= (byte) 0xA5;
            return changed;
        });
        if (Files.size(file) > READ) {
            trial.without("damaged", "the file is over " + (READ >> 20) + " MB");
            return;
        }
        // whatever is accepted holds to the invariants, and only the exceptions of the library escape
        trial.target("damaged", media.format(), false, () -> FuzzMedia.demuxer(media.container().format(), Files
                .readAllBytes(file)));
        // PRINCIPLES.md: what still plays can still seek, by reading through where the index is broken
        trial.step("damaged-seeks", media.format(), run -> seeks(run, media.path(), file));
        if (media.sound() && description.get("damage.kind").equals("cut")) {
            trial.step("damaged-ways", media.format(), run -> {
                // a file cut short plays up to the cut however it is opened
                var part = opens(file, false);
                var stream = opens(file, true);
                // some formats cannot be read as a stream at all, whether they are damaged or not
                run.expect("stream", !part.equals("plays") || stream.equals("plays") || opens(media.path(), true)
                        .startsWith("refused"), "a stream " + (stream.isEmpty() ? "plays nothing of what the file gives"
                        : "of what the file gives is " + stream));
                run.expect("file", !part.startsWith("refused") || !stream.equals("plays"), "a stream of the same bytes"
                        + " plays, the file is " + part);
            });
        }
    }

    /**
     * States that a damaged file of which something plays can seek if it could before, and that a seek into the part
     * that plays gives a packet. Where the seek lands is the business of the step before.
     */
    private static void seeks(CaseRun run, Path intact, Path damaged) throws Exception {
        run.reached("runs");
        try (var demuxer = Containers.openDemuxer(MediaSource.of(intact))) {
            if (!demuxer.isSeekable()) {
                return;
            }
        }
        var whole = new HashSet<String>();
        plays(intact, null, (packet, end, micros, start) -> whole.add(packet));
        // the points to start from whose packet the damage left as it was, and every packet that plays, with its time
        var times = new ArrayList<Long>();
        var ends = new ArrayList<Map.Entry<String, Long>>();
        var contents = new HashSet<String>();
        if (!plays(damaged, null, (packet, end, micros, start) -> {
            contents.add(contents(packet));
            ends.add(Map.entry(end, micros == null ? Long.MAX_VALUE : micros));
            if (micros != null && start && whole.contains(packet)) {
                times.add(micros);
            }
        }).opened() || times.size() < 3) {
            return;
        }
        try (var demuxer = Containers.openDemuxer(MediaSource.of(damaged))) {
            run.expect("seekable", demuxer.isSeekable(), times.size() + " points to start from can be read, and the file"
                    + " says that it cannot seek, which it could before it was damaged");
            if (!demuxer.isSeekable()) {
                return;
            }
        }
        var targets = new TreeMap<String, Long>(Map.of("seek", times.get(times.size() / 2), "seek-first",
                times.getFirst(), "seek-last", times.getLast()));
        for (var target : targets.entrySet()) {
            var read = new ArrayList<String>();
            var others = new ArrayList<String>();
            var played = plays(damaged, target.getValue(), (packet, end, micros, start) -> {
                read.add(end);
                if (end.equals(packet) && !contents.contains(contents(packet))) {
                    others.add(packet);
                }
            });
            var failed = read.isEmpty() ? played.end() == null ? "it gives no packet" : played.end() : null;
            var alone = alone(whole, ends, target.getValue());
            run.expect(target.getKey(), failed == null, "the seek to " + target.getValue() + " us, which reading through"
                    + " reaches, fails" + alone + ": " + failed);
            // damaged or not, a seek does not change a packet
            run.expect(target.getKey() + "-bytes", others.isEmpty(), "after the seek to " + target.getValue() + " us "
                    + others.size() + " of " + read.size() + " packets hold bytes that no packet holds without it: "
                    + (others.isEmpty() ? "" : others.getFirst()));
            // what follows the point plays without the seek, up to its end; a track that ended before the point does not
            var last = ends.reversed().stream().filter(end -> end.getValue() >= target.getValue()).findFirst()
                    .orElseThrow().getKey();
            // a seek starts at the last packet of a time, as two of Vorbis have at the start of a file
            var twice = ends.stream().filter(end -> end.getValue().equals(target.getValue()) && has(read, end.getKey())).map(
                    end -> end.getKey().split(" ")[0]).toList();
            var missing = ends.stream().filter(end -> end.getValue() >= target.getValue() && !has(read, end.getKey())
                            && !(end.getValue().equals(target.getValue()) && twice.contains(end.getKey().split(" ")[0])))
                    .map(Map.Entry::getKey).toList();
            // what is lost is all that follows some packet, and not one here and there
            var after = ends.stream().filter(end -> end.getValue() >= target.getValue()).map(Map.Entry::getKey).toList();
            var tail = missing.equals(after.subList(after.size() - missing.size(), after.size())) ? alone : "";
            var track = missing.isEmpty() ? "" : missing.getFirst().split(" ")[0];
            var only = missing.size() == 1 && ends.reversed().stream().map(Map.Entry::getKey)
                    .filter(end -> end.split(" ")[0].equals(track)).findFirst().orElseThrow().equals(missing.getFirst());
            run.expect(target.getKey() + "-end", failed != null || has(read, last), "after the seek to "
                    + target.getValue() + " us " + read.size() + " packets play, and not the last that plays without it, "
                    + (only ? "only the last whole one of its track" : missing.size() + " missing, not only the last of a track")
                    + tail + ": " + played.end());
            run.expect(target.getKey() + "-middle", failed != null || missing.equals(after.subList(after.size() - missing.size(),
                    after.size())), "after the seek to " + target.getValue() + " us " + missing.size() + " packets are missing that"
                    + " play without it, though later ones play: " + (missing.isEmpty() ? "" : missing.getFirst()));
        }
    }

    /**
     * Says that a track has no packet after a time before the damage, when no packet of any track lies two seconds after
     * it: a reader that looks for where each track starts again then meets the damage before it has found all of them.
     */
    private static String alone(Set<String> whole, List<Map.Entry<String, Long>> ends, long micros) {
        var tracks = new java.util.TreeSet<String>();
        whole.forEach(packet -> tracks.add(packet.split(" ")[0]));
        for (var end : ends) {
            if (end.getValue() != Long.MAX_VALUE && end.getValue() > micros) {
                tracks.remove(end.getKey().split(" ")[0]);
                if (end.getValue() > micros + 2_000_000) {
                    return "";
                }
            }
        }
        return tracks.isEmpty() ? "" : ", as nothing of a track follows it before the damage";
    }

    /** Whether a packet was read, or, of a sound that has no packets of its own, every sample of it. */
    private static boolean has(List<String> read, String packet) {
        if (read.contains(packet)) {
            return true;
        }
        var range = PLAIN.matcher(packet);
        if (!range.matches()) {
            return false;
        }
        var from = Long.parseLong(range.group(2));
        var to = Long.parseLong(range.group(3));
        var both = 0L;
        for (var other : read) {
            var match = PLAIN.matcher(other);
            if (match.matches() && match.group(1).equals(range.group(1))) {
                both += Math.max(0, Math.min(to, Long.parseLong(match.group(3))) - Math.max(from, Long.parseLong(match.group(2))));
            }
        }
        return both >= to - from;
    }

    /** How {@link #plays} tells a packet of a sound that has no packets of its own. */
    private static final java.util.regex.Pattern PLAIN = java.util.regex.Pattern.compile("(\\d+) from (-?\\d+) to (-?\\d+)");

    /** The track, the size and the checksum of a packet that is spelled out. */
    private static String contents(String packet) {
        return packet.replaceAll("^(\\S+) .*(size=\\S+ crc=\\S+).*$", "$1 $2");
    }

    /** How a file was read: whether it opened, and what ended it before its end, or {@code null}. */
    private record Played(boolean opened, String end) {
    }

    /**
     * Takes a packet, spelled out, what tells it from others when it is the last, its time in microseconds or
     * {@code null}, and whether one can start from it.
     */
    @FunctionalInterface
    private interface Taker {
        void take(String packet, String end, Long micros, boolean start);
    }

    /** Reads a file from its start or from a time, up to its end or to the first failure. */
    private static Played plays(Path file, Long from, Taker taker) throws InterruptedException {
        var opened = false;
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            var bases = new HashMap<Integer, Rational>();
            var plain = new HashSet<Integer>();
            demuxer.tracks().forEach(track -> {
                bases.put(track.id(), track.timeBase());
                if (track instanceof AudioTrack audio && audio.codec().isPcm()) {
                    plain.add(track.id());
                }
            });
            opened = true;
            if (from != null) {
                demuxer.seek(from);
            }
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                var timed = packet.pts() != Packet.NO_TIMESTAMP && bases.containsKey(packet.trackId())
                        && Math.abs(packet.pts()) < 1L << 40;
                // how long the last packet lasts may follow from the next, which the damage took
                var spelled = DemuxDump.packet(packet).replaceAll(" dur=\\S+", "");
                // PCM has no packets of its own: a time that is rounded to a sample cuts it elsewhere, up to the same end
                var end = plain.contains(packet.trackId()) && packet.duration() != Packet.UNKNOWN_DURATION
                        ? packet.trackId() + " from " + packet.pts() + " to " + (packet.pts() + packet.duration()) : spelled;
                taker.take(spelled, end, timed ? bases.get(packet.trackId()).toMicros(packet.pts()) : null,
                        packet.keyframe());
            }
            return new Played(true, null);
        } catch (MediaException | IOException end) {
            return new Played(opened, end.toString());
        }
    }

    /** Plays a file up to its first failure: {@code plays}, nothing, or how it is refused. */
    private static String opens(Path file, boolean stream) throws Exception {
        var data = Files.readAllBytes(file);
        try (var source = stream ? MediaSource.of(new java.io.ByteArrayInputStream(data), -1) : MediaSource.of(file);
             var reader = AudioReader.open(source)) {
            var frames = 0L;
            try {
                for (var block = reader.read(); block != null; block = reader.read()) {
                    frames += block.frames();
                }
            } catch (MediaException | IOException damaged) {
                // the end of what plays
            }
            return frames == 0 ? "" : "plays";
        } catch (MediaException | IOException refused) {
            return "refused: " + refused;
        }
    }

    /** Changes the bytes of a file. */
    @FunctionalInterface
    private interface Change {
        byte[] apply(byte[] data) throws Exception;
    }

    private Path change(Media media, Change change) throws Exception {
        var file = scratch(media.container());
        Files.write(file, change.apply(Files.readAllBytes(media.path())));
        return file;
    }

    /** Sets the sizes of the RIFF and data chunks to what a program writes that cannot go back to fill them in. */
    private static byte[] withoutSizes(byte[] wav) {
        var buffer = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(4, -1);
        for (var position = 12; position + 8 <= wav.length; position += 8 + buffer.getInt(position + 4)) {
            if (buffer.getInt(position) == 0x61746164) {
                buffer.putInt(position + 4, -1);
                break;
            }
        }
        return wav;
    }

    // The operations.

    /** What every valid file must do, whoever wrote it: open, read to its end, seek, and keep its tags. */
    private void inspect(Media media) throws Exception {
        var kinds = which(media.codecs());
        var clock = media.container() == OutputContainer.MPEG_TS;
        // the other containers have no times: their sound begins with the file
        if (MediaDomain.TIMED.contains(media.container()) && !(clock && kinds.size() < 2) && opens(media, "start")) {
            trial.step(copied ? "start-of-copy" : "start", media.format(), run -> Starts.judge(run, media.path(), kinds,
                    copied || !(media.path().equals(written)) ? Map.of() : given, clock, late));
        }
        // ffprobe takes a packet of 2^31 ticks or more for one of none
        if (Math.max(description.big("t1.gap"), description.big("t2.gap"))
                < (1L << 31) - 1 && opens(media, "duration")) {
            trial.step("duration", media.format(), run -> {
                // of AAC in WAV ffprobe takes the times from a bitrate
                Skip.when(media.container() == OutputContainer.WAV && media.codecs().getFirst() == Codec.AAC, "input:no-judge",
                        "ffprobe guesses the times of AAC in WAV");
                if (Outside.GUESSED.contains(media.container()) || media.container() == OutputContainer.WAV && !media.codecs()
                        .getFirst().isPcm()) {
                    Outside.roughly(run, media.path());
                } else {
                    Outside.lasting(run, media.path(), media.container());
                }
            });
        }
        if (Files.size(media.path()) > READ) {
            trial.without("read", "the file is over " + (READ >> 20) + " MB");
            return;
        }
        trial.target("read", media.format(), true, () -> FuzzMedia.demuxer(media.container().format(), Files
                .readAllBytes(media.path())));
    }

    /** The tracks of some codecs, each by its kind and its rank in it. */
    private static List<Starts.Which> which(List<Codec> codecs) {
        var tracks = new ArrayList<Starts.Which>();
        for (var codec : codecs) {
            tracks.add(new Starts.Which(codec.kind(), (int) tracks.stream().filter(track -> track.kind() == codec.kind())
                    .count()));
        }
        return tracks;
    }

    /** Compares two files. */
    private interface Comparison {
        void run(CaseRun run, Path before, Path after) throws Exception;
    }

    /** Compares a file and what Smalt made of it, or their bare packets where ffmpeg knows the codec but not in there. */
    private static void known(Media media, Path made, OutputContainer container, Comparison comparison, CaseRun run)
            throws Exception {
        var before = PlainSound.known(media.path(), media.sample());
        var after = PlainSound.known(made, media.with(container).sample());
        try {
            comparison.run(run, before, after);
        } finally {
            if (!before.equals(media.path())) {
                Files.delete(before);
            }
            if (!after.equals(made)) {
                Files.delete(after);
            }
        }
    }

    /** The file that another tool wrote, once ffprobe has been asked for it, and whether ffprobe opens it. */
    private Path asked;
    private boolean opened;

    /** Whether ffprobe opens a file that another tool wrote: a step that compares it with ffprobe is left out if not. */
    private boolean opens(Media media, String step) throws Exception {
        if (media.container() == OutputContainer.ADTS && coded() >= 0 && coded() <= 2048) {
            left(media, step, "ffprobe does not know ADTS by fewer than three frames");
            return false;
        }
        if (description.plain("writer") || copied || recoded || media.container() == OutputContainer.CAF) {
            // a file of Smalt that ffprobe does not open is a finding, and in CAF ffprobe misses some codecs
            return true;
        }
        if (asked == null) {
            // what is edited later is as good as it was: ffprobe has to open it if it opened this
            asked = media.path();
            opened = Oracle.execute(Oracle.Tool.FFPROBE, Duration.ofMinutes(1), null, List.of("-v", "error",
                    media.path().toString())).exitCode() == 0;
        }
        if (!opened) {
            left(media, step, "ffprobe does not open what the other tool wrote");
        }
        return opened;
    }

    /** Asks ffmpeg about a file and what Smalt made of it; it does not read AV1 in a transport stream. */
    private void outside(String step, Media media, OutputContainer made, Trial.Step body) throws Exception {
        if (media.codecs().contains(Codec.AV1) && (media.container() == OutputContainer.MPEG_TS || made
                == OutputContainer.MPEG_TS)) {
            if (!step.startsWith("ffmpeg-of-")) {
                left(media, step, "ffmpeg gives the pictures of AV1 in a transport stream without their times");
                return;
            }
        }
        if (media.codecs().contains(Codec.OPUS) && (media.container() == OutputContainer.WAV || made == OutputContainer.WAV)) {
            left(media, step, "no other tool reads Opus in WAV");
            return;
        }
        if (!opens(media, step)) {
            return;
        }
        trial.step(step, media.format(), body);
    }

    private Media apply(Media media, String group) throws Exception {
        var with = description.choice(group + "with");
        var amount = description.choice(group + "amount");
        var kind = MediaDomain.Operation.values()[description.choice(group + "kind")];
        var before = trial.steps();
        left = false;
        Media next;
        try {
            next = operate(media, group, kind, with, amount);
        } catch (TestAbortedException skipped) {
            throw skipped;
        } catch (Exception thrown) {
            // outside of every step, as where the file is opened to see what it holds: a failure like those inside
            trial.step(kind.name().toLowerCase(), media.format(), _ -> {
                throw thrown;
            });
            next = media;
        }
        if (kind != MediaDomain.Operation.NONE) {
            var name = kind.name().toLowerCase();
            trial.operation(name, trial.steps() > before);
            if (trial.steps() == before && !left) {
                // an operation that does nothing and does not say so would look like one that went well
                trial.step("operation", media.format(), run -> run.expect("said", false, name
                        + " did nothing, and gave no reason"));
            }
        }
        return next;
    }

    /** Whether the operation at hand has said why it leaves something out. */
    private boolean left;

    /** Leaves an operation out, or a part of it, with the reason. */
    private Media left(Media media, String operation, String reason) {
        left = true;
        trial.without("operation " + operation, reason);
        return media;
    }

    private Media large(Media media, String operation) {
        return left(media, operation, "the file is over " + (READ >> 20) + " MB");
    }

    private Media operate(Media media, String group, MediaDomain.Operation kind, int with, int amount)
            throws Exception {
        var playable = media.seconds() <= PLAYED;
        switch (kind) {
            case READ -> trial.step("decode", media.format(), run -> decode(run, media));
            case WAYS -> ways(media, with);
            case PROGRAM -> {
                var part = with % 2 == 0 || !playable ? SequenceTest.Part.PACKETS : media.pictures()
                        ? SequenceTest.Part.PICTURES : SequenceTest.Part.SOUND;
                if (Files.size(media.path()) <= READ) {
                    trial.step("program-" + part.name().toLowerCase(), media.format(), run -> SequenceTest.program(run,
                            media.path(), part, Math.round(media.seconds() * 1e6), 1000L * description.choice(group
                                    + "place") + amount, 6));
                } else {
                    large(media, "program");
                }
            }
            case SEEK -> {
                // off the grid of the frames, and with half a second behind the last target
                if (playable && media.seconds() >= 1.5) {
                    var exact = media.codecs().stream().noneMatch(codec -> List.of(Codec.AAC, Codec.OPUS, Codec.AC3,
                                Codec.EAC3, Codec.AMR_NB, Codec.AMR_WB).contains(codec));
                    if (media.sound()) {
                        if (unheard(media) != null) {
                            left(media, "seek", unheard(media));
                        } else {
                            trial.step("seek-sound", media.format(), run -> {
                                var known = soundStops(media) ? Outside.paused(run, media.path()) : PlainSound.known(media.path(),
                                        media.sample());
                                SeekJoinTest.audio(run, media.path(), known, exact);
                                if (!known.equals(media.path())) {
                                    Files.delete(known);
                                }
                            });
                        }
                    }
                    if (media.sound() && unheard(media) == null) {
                        outside("seek-ffmpeg", media, media.container(), run -> {
                            var known = soundStops(media) ? Outside.paused(run, media.path()) : PlainSound.known(media.path(),
                                    media.sample());
                            try {
                                Outside.sought(run, media.path(), known, exact, media.pictures(), media.container()
                                        == OutputContainer.MPEG_TS, soundStops(media));
                            } finally {
                                if (!known.equals(media.path())) {
                                    Files.delete(known);
                                }
                            }
                        });
                    }
                    if (media.pictures()) {
                        outside("show-ffmpeg", media, media.container(), run -> Outside.shown(run, media.path(), media
                                .container() == OutputContainer.MPEG_TS));
                        outside("seek-pictures", media, media.container(), run -> SeekJoinTest.video(run, media.path(), true));
                    }
                } else {
                    left(media, "seek", playable ? "the file is shorter than 1.5 s" : "the file is longer than "
                            + Math.round(PLAYED) + " s");
                }
            }
            case COST -> {
                if (media.sound() && !media.pictures() && Files.size(media.path()) > 1 << 20) {
                    trial.step("cost", media.format(), "cost", "audio-seek:" + media.sample() + "/described", run ->
                            AudioSeekCostTest.bytes(run, media.sample().substring(0,
                            media.sample().indexOf('/')), media.path()));
                } else {
                    left(media, "cost", "only a sound alone, of more than a megabyte");
                }
            }
            case PLAY -> play(media);
            case EDIT -> {
                return edited(media, amount);
            }
            case STRIP -> {
                return stripped(media);
            }
            case REMUX -> {
                return remuxed(media, with, amount == 1);
            }
            case MP4 -> {
                return movie(media);
            }
            case TRANSCODE -> {
                return playable ? transcoded(media, amount, with, description.place(group + "place")) : left(media,
                        "transcode", "the file is longer than " + Math.round(PLAYED) + " s");
            }
            case PACKAGE -> packaged(media, amount, with);
            case NONE -> {
            }
        }
        return media;
    }

    private void decode(CaseRun run, Media media) throws Exception {
        if (media.sound() && media.seconds() <= PLAYED) {
            try (var reader = AudioReader.open(MediaSource.of(media.path()))) {
                var finite = true;
                var frames = 0L;
                for (var block = reader.read(); block != null; block = reader.read()) {
                    frames += block.frames();
                    for (var channel = 0; channel < block.channels(); channel++) {
                        for (var frame = 0; frame < block.frames(); frame++) {
                            finite &= Float.isFinite(block.plane(channel)[frame]);
                        }
                    }
                }
                run.expect("finite", finite, "a sample that is not finite");
                run.expect("length", gaps() || Math.abs((double) frames / reader.sampleRate() - soundSeconds(media))
                        // a Vorbis stream that begins again has a pause at each seam, less than half a long block
                        <= padding(media.audio(), reader.sampleRate()) + (media.audio() != Codec.VORBIS ? 0
                        : (description.number("repeat") - 1) * 1024.0 / reader.sampleRate()), frames + " samples of " + soundSeconds(media)
                        + " s");
            }
        }
        if (media.pictures()) {
            var parts = Contents.video(MediaSource.of(media.path()), 1000);
            run.expect("pictures", !((List<?>) parts.get("samples")).isEmpty(), "no picture");
        }
        run.reached("decodes");
    }

    private void ways(Media media, int with) throws Exception {
        if (Files.size(media.path()) > READ) {
            large(media, "ways");
            return;
        }
        var way = List.of(Ways.Way.values()[description.choice("open")]);
        var played = media.seconds() <= PLAYED;
        switch (with % 3) {
            case 1 -> trial.step("ways-probe", media.format(), run -> WaysTest.agree(run, media.path(),
                    media.measured(), way, source -> Contents.probe(com.github.auties00.smalt.Media.probe(source))));
            case 2 -> {
                if (played && media.sound()) {
                    trial.step("ways-sound", media.format(), run -> WaysTest.agree(run, media.path(), media.measured(),
                            way, Contents::audio));
                }
                if (played && media.pictures()) {
                    trial.step("ways-pictures", media.format(), run -> WaysTest.agree(run, media.path(),
                            media.measured(), way, source -> Contents.video(source, 25)));
                }
                if (!played) {
                    left(media, "ways", "the file is longer than " + Math.round(PLAYED) + " s");
                }
            }
            default -> trial.step("ways-packets", media.format(), run -> WaysTest.agree(run, media.path(),
                    media.measured(), way, Contents::packets));
        }
    }

    /** The last file that an operation wrote: outside tools look at it also where a rule of the operation failed. */
    private Path made;

    /** Whether the file at hand is a copy that Smalt made, whose known bugs are others than those of a file it wrote. */
    private boolean copied;

    /** What Smalt played of the file that the last copy was made of, or -1 where nobody counted it. */
    private long original = -1;

    /** Whether the file at hand was copied from one that has no field for the end of its sound, and so lasts whole packets. */
    private boolean endless;

    /** Whether a file that the one at hand was copied from is Matroska without a padding of its last block. */
    private boolean unpadded;

    /** Whether the file at hand was coded again by Smalt, so that it no longer holds what the description says was coded. */
    private boolean recoded;

    /** How many samples Smalt was to code again, if that is what it plays of them, or -1. */
    private long again = -1;

    /** The highest rate of a sound of the domain, in thousands of samples per second. */
    private static final double RATE = 48_000;

    /**
     * Returns why no tool here plays a sound, or null: the block of a WAV with AAC by ffmpeg is a guess of ffmpeg, and of
     * 131 packets it then finds three; and nobody but Smalt has a tag for Opus in WAV (BUGS.md H104).
     */
    private String unheard(Media media) {
        return !media.sound() || media.container() != OutputContainer.WAV ? null : media.audio() == Codec.OPUS
                ? "no other tool reads Opus in WAV" : media.audio() == Codec.AAC && !description.plain("writer") && !copied
                ? "ffmpeg reads a few packets only of the AAC it writes into WAV" : null;
    }

    private static int channels(Media media) throws Exception {
        return ((AudioTrack) first(media.path(), TrackKind.AUDIO).track()).layout().map(layout -> layout.channels())
                .orElse(2);
    }

    private void play(Media media) throws Exception {
        if (media.sound() && media.seconds() * RATE * channels(media) > HELD) {
            left(media, "play", "the sound has more than " + Math.round(HELD / 1e6) + " million samples");
        } else if (unheard(media) != null) {
            left(media, "play", unheard(media));
        } else if (media.sound()) {
            // as a case of the check that has the rule, so that the deviations of ffmpeg listed for it count here too
            trial.step(copied ? "play-copy" : "play-sound", media.format(), "ways", "audio:" + media.sample() + "/described", run -> {
                PlainSound sound;
                try (var reader = AudioReader.open(MediaSource.of(media.path()))) {
                    sound = PlainSound.of(reader);
                }
                sound.copy(copied);
                sound.original(original);
                sound.unpadded(copied && unpadded);
                sound.judge(run, media.path(), media.sample(), recoded ? again : copied && endless ? -1 : coded(), !description.plain("writer"));
                sound.requireRead();
            });
        }
        if (media.pictures()) {
            outside("play-pictures", media, media.container(), run -> PlainVideo.judge(run, media.path()));
        }
    }

    private static Object packets(Path file) throws Exception {
        return Contents.packets(MediaSource.of(file)).get("samples");
    }

    /** Says that an edit left every byte of a file where it was, but for the sizes in its head, and wrote whole chunks behind. */
    private static String behind(byte[] before, byte[] after) {
        var head = 44;
        if (before.length <= head || after.length <= before.length || !Arrays.equals(before, head, before.length, after, head,
                before.length)) {
            return "";
        }
        var at = (long) before.length;
        while (at + 8 <= after.length) {
            var size = java.nio.ByteBuffer.wrap(after).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt((int) at + 4) & 0xFFFFFFFFL;
            at += 8 + size + (size & 1);
        }
        return at == after.length ? ", with every byte of the file before what was written" : "";
    }

    /** Says at which packet two lists differ first, and how long they are. */
    private static String differ(Object before, Object after) {
        var old = (List<?>) before;
        var now = (List<?>) after;
        var at = 0;
        while (at < Math.min(old.size(), now.size()) && old.get(at).equals(now.get(at))) {
            at++;
        }
        return ": " + old.size() + " became " + now.size() + ", the first " + at + " the same"
                + (at > 0 && at == old.size() - 1 ? ", so all but the last" : "");
    }

    private Media edited(Media media, int amount) throws Exception {
        refused("edit", media);
        if (!TagEditor.isSupported(media.container().format()) || !media.container().supportsTags()
                // the title of a transport stream is that of its service, which an edit cannot add (TagEditor)
                || media.container() == OutputContainer.MPEG_TS || Files.size(media.path()) > READ) {
            return Files.size(media.path()) > READ ? large(media, "edit") : left(media, "edit", "Smalt says that it does"
                    + " not write the tags of " + media.container());
        }
        var file = scratch(media.container());
        var ended = trial.step("edit", media.format(), run -> {
            var data = Files.readAllBytes(media.path());
            var before = TagEditor.read(data);
            var changed = before.toBuilder().set(StandardTag.TITLE, amount == 0 ? "T" : "title ".repeat(amount * amount
                    * 20)).set(StandardTag.GENRE, "changed").build();
            Files.write(file, TagEditor.write(data, changed, TagWriteOptions.defaults()));
            made = file;
            var after = TagEditor.read(file);
            run.expect("title", after.get(StandardTag.TITLE).map(String::strip).equals(changed.get(StandardTag.TITLE)
                    .map(String::strip)), "the title was not written: " + after.get(StandardTag.TITLE));
            run.expect("genre", after.getAll(StandardTag.GENRE).equals(List.of("changed")), "the genre was not written: "
                    + after.getAll(StandardTag.GENRE));
            run.expect("others", others(before, "title", "genre").equals(others(after, "title", "genre")), "the tags "
                    + others(before, "title", "genre") + " became " + others(after, "title", "genre"));
            run.expect("packets", packets(file).equals(packets(media.path())), "the packets are not those from before"
                    + " the edit" + differ(packets(media.path()), packets(file)) + behind(data, Files.readAllBytes(file)));
        });
        if (made == file) {
            outside("edit-ffmpeg", media, media.container(), run -> known(media, file, media.container(), Outside::untouched,
                    run));
            if (amount == 0) {
                // the others are longer than some fields hold
                var changed = TagEditor.read(media.path()).toBuilder().set(StandardTag.TITLE, "T").set(StandardTag.GENRE, "changed")
                        .build();
                if (opens(media, "edit-tags")) {
                    trial.step("edit-tags", media.format(), run -> titled(run, file, changed, media.container()));
                }
            }
        }
        if (ended && read(media) && opens(media, "edit-rest")) {
            trial.step("edit-rest", media.format(), run -> TagEditTest.only(run, media.path(), file, Set.of("title",
                    "genre"), "edit"));
        }
        return ended ? continued(media, file) : media;
    }

    /** Records that Smalt does not edit the tags of a container, which is then no edit that went well. */
    private void refused(String what, Media media) {
        if (!TagEditor.isSupported(media.container().format())) {
            trial.refused(what, media.format(), "TagEditor.isSupported");
        } else if (!media.container().supportsTags()) {
            trial.refused(what, media.format(), "OutputContainer.supportsTags");
        }
    }

    private Media stripped(Media media) throws Exception {
        refused("strip", media);
        if (!TagEditor.isSupported(media.container().format()) || Files.size(media.path()) > READ) {
            return Files.size(media.path()) > READ ? large(media, "strip") : left(media, "strip", "Smalt says that it does"
                    + " not write the tags of " + media.container());
        }
        var file = scratch(media.container());
        var ended = trial.step("strip", media.format(), run -> {
            Files.copy(media.path(), file);
            var before = TagEditor.read(file);
            TagEditor.stripLocation(file);
            made = file;
            var after = TagEditor.read(file);
            var places = Planted.placeIn(Files.readAllBytes(file));
            run.expect("location", !HasLocation.inMedia(file) && places.isEmpty(), "the place is still in the file: " + places);
            // a place that the file does not hold as text or as a number is one for the outside judge
            run.expect("has-location", HasLocation.inMedia(media.path()) || Planted.placeIn(Files.readAllBytes(media.path())).isEmpty(),
                    "a file with a place says it has none");
            run.expect("others", others(before, "location").equals(others(after, "location")), "the tags "
                    + others(before, "location") + " became " + others(after, "location"));
            run.expect("packets", packets(file).equals(packets(media.path())), "the packets are not those from before");
        });
        if (made == file) {
            outside("strip-ffmpeg", media, media.container(), run -> known(media, file, media.container(), Outside::untouched,
                    run));
        }
        if (ended && read(media)) {
            trial.step("strip-places", media.format(), "privacy", "strip-media-location:" + media.format(), run ->
                    MediaPrivacyTest.judge(run, "described", media.path(), original -> Files.readAllBytes(file)));
            if (opens(media, "strip-rest")) {
                trial.step("strip-rest", media.format(), run -> TagEditTest.only(run, media.path(), file, Set.of("location"),
                        "strip"));
            }
        }
        return ended ? continued(media, file) : media;
    }

    /** Whether ExifTool knows a container; of one it does not, the steps of Smalt alone compare the tags and packets. */
    private boolean read(Media media) {
        if (media.container() == OutputContainer.AMR) {
            trial.missed("[input:no-judge] ExifTool does not read AMR");
            return false;
        }
        return true;
    }

    /** The values of the tags but for some. */
    private static Map<String, List<String>> others(MediaTags tags, String... left) {
        var others = new TreeMap<String, List<String>>();
        tags.keys().stream().filter(key -> !List.of(left).contains(key.toLowerCase(Locale.ROOT)))
                .forEach(key -> others.put(key, tags.getAll(key)));
        return others;
    }

    /** The file an operation wrote, held to what holds for any file. */
    private Media continued(Media media, Path file) throws Exception {
        var next = new Media(media.container(), media.layout(), file, media.codecs(), media.seconds());
        inspect(next);
        return next;
    }

    /** The samples the sound of a file has, or -1 without any. */
    private static long samples(Path file) throws Exception {
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            var frames = 0L;
            for (var block = reader.read(); block != null; block = reader.read()) {
                frames += block.frames();
            }
            return frames;
        }
    }

    /** The samples that the first sound of a file leaves out at its start. */
    private static long skipped(Path file) throws Exception {
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            return ((AudioTrack) reader.track()).skipSamples();
        }
    }

    /** Whether a container says how many samples of a coded sound do not count. */
    private static boolean trims(OutputContainer container, Codec codec) {
        return switch (container.format()) {
            case MPEG_TS -> codec == Codec.OPUS;
            case MP4, MATROSKA, CAF, MPEG_AUDIO -> true;
            default -> false;
        };
    }

    /** States that a copy plays as long as the original where both containers say where the sound begins and ends. */
    private void sameLength(CaseRun run, Media media, OutputContainer container, Path copy) throws Exception {
        original = -1;
        var codec = media.codecs().stream().filter(other -> other.kind() == TrackKind.AUDIO).findFirst().orElse(null);
        unpadded |= List.of(OutputContainer.MATROSKA, OutputContainer.WEBM).contains(media.container()) && !PlainSound.pads(media.path());
        endless |= codec != null && !codec.isPcm() && switch (media.container()) {
            case WAV, ADTS, AMR -> true;
            case MPEG_TS -> codec != Codec.OPUS;
            default -> false;
        };
        if (codec == null || media.seconds() > PLAYED || !trims(media.container(), codec) || !trims(container, codec)) {
            return;
        }
        if (container == OutputContainer.MP3 && PlainSound.untaggable(media.path())) {
            // the second reader states it, as a listed difference
            run.measure("undecided.mp3-start", 1);
            return;
        }
        var before = samples(media.path());
        original = before;
        var after = samples(copy);
        try (var reader = AudioReader.open(MediaSource.of(copy))) {
            // the coarsest clock of the two is a millisecond, at both ends
            // but Opus counts its priming in samples everywhere
            var ends = codec == Codec.OPUS ? 1 : 2;
            // the row of a known bug has to tell a copy that states a wrong length from one that lost samples
            var track = (AudioTrack) reader.track();
            var skipped = track.skipSamples() - skipped(media.path());
            var stated = track.duration() < 0 ? "nothing" : track.timeBase().rescale(track.duration(), Rational
                    .timeBaseOf(reader.sampleRate()));
            run.expect("sound-length", Math.abs(before - after) <= ends * reader.sampleRate() / 1000 + 2, "the copy"
                    + " plays " + after + " samples, the original " + before + (coded() < 0 || before == coded() ? ""
                    : " of " + coded() + " coded") + (codec.isPcm() && after < before && after
                    == MuxDemuxIdentityTest.samples(first(media.path(), TrackKind.AUDIO)) ? ", without its pauses" : ", its track"
                    + " states " + stated + (after != before ? PlainSound.last(copy, after, reader.sampleRate()) : "")
                    + (after > before ? ", " + (after - before) + " more" : "")
                    + (codec == Codec.OPUS && after > before ? whole(media.path(), before, after) : "")
                    + (codec == Codec.MP3 && after > before ? PlainSound.silent(copy, after, before, track.duration() < 0 ? -1 : track.timeBase()
                    .rescale(track.duration(), Rational.timeBaseOf(reader.sampleRate())), reader.sampleRate()) : "")
                    + (container == OutputContainer.FRAGMENTED_MP4 && PlainSound.uneven(copy)
                    ? ", its packets keep the times that the original rounded" : "")
                    + (container == OutputContainer.MP3 || skipped == 0 ? "" : ", its start leaves out " + skipped + " more")));
        }
    }

    /**
     * Says that a copy of Opus plays all that the blocks of the original last, though the delay of the codec is not taken
     * off that, or all of its packets but that delay, though the last of them is cut (H153). The original then has to
     * play what is left when that cut is taken off its last block twice, to the sample.
     */
    private static String whole(Path file, long before, long after) throws Exception {
        var original = first(file, TrackKind.AUDIO);
        var track = (AudioTrack) original.track();
        var most = original.packets().stream().mapToLong(packet -> track.timeBase().rescale(packet.duration(), Rational
                .timeBaseOf(track.sampleRate()))).max().orElse(0);
        // Smalt gives the last packet without its padding: the file itself says how long its block lasts
        var all = most * original.packets().size();
        var lasting = PlainSound.lasting(file, track.id(), track.sampleRate());
        var last = most - (all - lasting);
        if (lasting < 0) {
            return after == all - 312 ? ", all of its packets" : "";
        }
        if (before != lasting - 312 - Math.min(last, all - lasting)) {
            return "";
        }
        return after == lasting ? ", all that the blocks of the original last" : after == all - 312
                ? ", all of its packets" : "";
    }

    /** Whether a transport stream carries the sound of a file: PCM only at the rates of SMPTE ST 302 and of Blu-ray. */
    private static boolean carried(Media media) {
        if (media.codecs().stream().noneMatch(Codec::isPcm)) {
            return true;
        }
        try (var demuxer = Containers.openDemuxer(MediaSource.of(media.path()))) {
            return demuxer.tracks().stream().allMatch(track -> !(track instanceof AudioTrack audio)
                    || !audio.codec().isPcm() || List.of(48_000, 96_000, 192_000).contains(audio.sampleRate()));
        } catch (Exception refused) {
            // the copy says why
            return true;
        }
    }

    /** Copies the second pictures of a file, which nobody gets who does not choose them. */
    private void chosen(Media media, OutputContainer target) throws Exception {
        trial.step("second-pictures-to-" + target.name().toLowerCase().replace('_', '-'), media.format(), run -> {
            var file = scratch(target);
            try (var source = MediaSource.of(media.path()); var sink = new BoundedSink(file)) {
                int id;
                try (var demuxer = Containers.openDemuxer(MediaSource.of(media.path()))) {
                    id = demuxer.tracks().stream().filter(track -> track.kind() == TrackKind.VIDEO).skip(1).findFirst().orElseThrow()
                            .id();
                }
                Transcoder.transcode(source, sink, TranscodeOptions.remux(target).toBuilder().video(VideoTranscodeOptions.copy()
                        .toBuilder().trackId(id).build()).build());
            }
            Outside.chosen(run, media.path(), file, media.sound());
            if (!description.plain("tags") && target.supportsTags()) {
                titled(run, file, TagEditor.read(media.path()), target);
            }
            Files.delete(file);
        });
    }

    private Media remuxed(Media media, int with, boolean all) throws Exception {
        var many = media.sound() && media.audio() == Codec.OPUS && channels(media) > 2;
        var targets = Arrays.stream(OutputContainer.values()).filter(container -> media.codecs().stream().allMatch(
                codec -> MediaDomain.holds(container, codec)) && (media.codecs().size() == 1
                || MediaDomain.TIMED.contains(container))).filter(container -> container != OutputContainer.MPEG_TS
                || carried(media)).filter(container -> container != OutputContainer.CAF || !many).toList();
        if (targets.isEmpty() || Files.size(media.path()) > READ) {
            return targets.isEmpty() ? left(media, "remux", "no container of the domain holds its tracks") : large(media,
                    "remux");
        }
        var target = targets.get(with % targets.size());
        var file = scratch(target);
        var ended = trial.step("remux-to-" + target.name().toLowerCase().replace('_', '-'), media.format(), run -> {
            try (var source = MediaSource.of(media.path()); var sink = new BoundedSink(file)) {
                Transcoder.transcode(source, sink, all ? TranscodeOptions.remux(target).toBuilder().audio(
                        AudioTranscodeOptions.copy().toBuilder().allTracks().build()).build() : TranscodeOptions.remux(target));
            }
            made = file;
            var ids = new ArrayList<Integer>();
            try (var demuxer = Containers.openDemuxer(MediaSource.of(media.path()))) {
                // one track of a kind, the first, is what a caller gets who asks for no other
                for (var kind : List.of(TrackKind.VIDEO, TrackKind.AUDIO)) {
                    demuxer.tracks().stream().filter(track -> track.kind() == kind).limit(all && kind == TrackKind.AUDIO ? 2 : 1)
                            .forEach(track -> ids.add(track.id()));
                }
            }
            contents(run, media, target, file, one(media.codecs()));
            FuzzRemux.copied(Files.readAllBytes(media.path()), ids, Files.readAllBytes(file),
                    media.container().format() != target.format());
            times(run, media, target, file, one(media.codecs()));
            sameLength(run, media, target, file);
            run.checked("copied");
        });
        if (made != file) {
            return media;
        }
        var codecs = all ? media.codecs() : one(media.codecs());
        outside("ffmpeg-of-" + target.name().toLowerCase().replace('_', '-'), media, target, run -> known(media, file, target,
                (asked, before, after) -> Outside.alike(asked, before, after, which(codecs)), run));
        if (!description.plain("tags") && target.supportsTags()) {
            // an edit may have changed them
            var tags = TagEditor.read(media.path());
            if (!tags.keys().isEmpty() && opens(media, "tags-of")) {
                trial.step("tags-of-" + target.name().toLowerCase().replace('_', '-'), media.format(), run -> titled(run, file,
                        tags, target));
            }
        }
        if (media.codecs().stream().filter(codec -> codec.kind() == TrackKind.VIDEO).count() > 1 && trial.asks()) {
            chosen(media, target);
        }
        if (trial.asks() && usual() && opens(media, "reader-of")) {
            var name = target.name().toLowerCase();
            trial.step("reader-of-" + name.replace('_', '-'), media.format(), "reader", "remux:" + name + "/from-"
                    + media.format().replace('/', '-'), run -> SecondReader.copied(run, target, media.path(), file, description
                    .get("tags").equals("full") ? tags("full").getAll(StandardTag.ARTIST) : List.of()));
        }
        if (!ended) {
            return media;
        }
        // from here on the times are those of the milliseconds of Matroska, in a finer unit
        trial.trait(media.container().format() == ContainerFormat.MATROSKA && target.format()
                != ContainerFormat.MATROSKA, "rounded");
        var next = new Media(target, "plain", file, codecs, media.pictures()
                ? media.seconds() : soundSeconds(media));
        copied = true;
        inspect(next);
        return next;
    }

    /** States that the first tracks of some kinds hold in a copy what they held before. */
    private static void contents(CaseRun run, Media media, OutputContainer container, Path copy, List<Codec> codecs)
            throws Exception {
        for (var codec : codecs) {
            var original = first(media.path(), codec.kind());
            var copied = first(copy, codec.kind());
            var changed = MuxDemuxIdentityTest.changed(original, copied);
            run.expect("contents", changed == null, codec + ": " + changed);
            if (container.format() == ContainerFormat.MP4) {
                entry(run, original.track(), copy);
            }
            if (container.format() == ContainerFormat.MP4 && original.track() instanceof VideoTrack want
                    && copied.track() instanceof VideoTrack got) {
                run.expect("orientation", want.orientation() == got.orientation(), got.orientation() + ", not "
                        + want.orientation());
            }
        }
    }

    /** The codecs whose sample entry in MP4 has to name the channels and the rate of the sound. */
    private static final List<Codec> NAMED = List.of(Codec.AAC, Codec.MP3, Codec.FLAC, Codec.ALAC, Codec.OPUS);

    /**
     * States that the sample entry of the first sound of an MP4 names its channels and its rate (ISO/IEC 14496-12,
     * 12.2.3). Every reader here believes the configuration of the codec instead, so that none sees a wrong one.
     */
    private static void entry(CaseRun run, Track track, Path file) throws Exception {
        if (!(track instanceof AudioTrack sound) || !NAMED.contains(sound.codec())) {
            return;
        }
        var data = java.nio.ByteBuffer.wrap(Files.readAllBytes(file));
        for (var at = 4; at + 52 <= data.capacity(); at++) {
            // the box, one entry, and in it 'mp4a' or the like of version 0: a sound, as no picture has the same place
            if (data.getInt(at) == 0x73747364 && data.getInt(at + 4) == 0 && data.getInt(at + 8) == 1 && List.of("mp4a",
                    "fLaC", "alac", "Opus", ".mp3").contains(new String(data.array(), at + 16, 4, java.nio.charset
                    .StandardCharsets.ISO_8859_1)) && data.getShort(at + 28) == 0) {
                var channels = data.getShort(at + 36);
                var rate = data.getInt(at + 44) >>> 16;
                run.expect("entry.channels", channels == sound.layout().orElseThrow().channels(), "the sample entry says "
                        + channels + " channels, not " + sound.layout().orElseThrow().channels());
                run.expect("entry.rate", sound.sampleRate() > 0xFFFF || rate == sound.sampleRate(), "the sample entry"
                        + " says " + rate + " Hz, not " + sound.sampleRate());
                return;
            }
        }
    }

    /** States that the first tracks of some kinds have the distances of their times in a copy that stores times. */
    private static void times(CaseRun run, Media media, OutputContainer container, Path copy, List<Codec> codecs)
            throws Exception {
        for (var codec : codecs) {
            if (MediaDomain.TIMED.contains(container)) {
                var original = first(media.path(), codec.kind());
                var copied = first(copy, codec.kind());
                var moved = MuxDemuxIdentityTest.moved(original, copied);
                run.expect("times", moved == null, codec + ": " + moved);
                var late = started(copied) - started(original);
                run.expect("start", !codec.isPcm() || container == OutputContainer.MPEG_TS || media.container()
                        == OutputContainer.MPEG_TS || Math.abs(started(original)) > 1_000 || Math.abs(late) <= 0.001,
                        codec + ": the sound starts " + late + " s later than in the original");
            }
        }
    }

    /**
     * States that ffmpeg plays as much of a second sound as of the same sound alone in the same container, whose length the
     * rules for a first sound hold to what was coded.
     */
    private void ends(CaseRun run, OutputContainer container, Streams.Encoded stream, int rank, Path file) throws Exception {
        var alone = scratch(container);
        try (var sink = new BoundedSink(alone); var muxer = Containers.openMuxer(container, sink)) {
            muxer.addTrack(stream.track());
            for (var packet : stream.packets()) {
                muxer.writePacket(packet);
            }
            muxer.finish();
            sink.finish();
        }
        Outside.ends(run, file, new Starts.Which(TrackKind.AUDIO, rank), alone, ((AudioTrack) stream.track()).sampleRate());
        Files.delete(alone);
    }

    /** States that a file gives back a stream that neither {@link Judges} nor {@link #identity} can compare. */
    private static void kept(CaseRun run, OutputContainer container, Placed placed, int rank, Path file) throws Exception {
        var read = track(file, placed.stream().track().kind(), rank);
        var changed = MuxDemuxIdentityTest.changed(placed.stream(), read);
        run.expect("contents", changed == null, placed.stream().track().codec() + ": " + changed);
        if (rank > 0 && container != OutputContainer.MPEG_TS) {
            // the steps that ask other tools look at the first of a kind
            Outside.held(run, file, new Starts.Which(read.track().kind(), rank), placed.stream().packets());
        }
        if (changed == null) {
            var moved = MuxDemuxIdentityTest.moved(placed.stream(), read);
            run.expect("times", moved == null, placed.stream().track().codec() + ": " + moved);
            var late = started(read) - started(placed.stream());
            // the clock of a transport stream starts anywhere, and a time far out is the business of the extremes check
            run.expect("start", !placed.timed() || !read.track().codec().isPcm() || container == OutputContainer.MPEG_TS
                    || Math.abs(started(placed.stream())) > 1_000 || Math.abs(late) <= 0.001, placed.stream().track()
                    .codec() + ": the sound starts " + late + " s later than it was written");
        }
    }

    private static double started(Streams.Encoded stream) {
        var base = stream.track().timeBase();
        return (double) stream.packets().getFirst().pts() * base.numerator() / base.denominator();
    }

    /** The first track of a kind and its packets. */
    private static Streams.Encoded first(Path file, TrackKind kind) throws Exception {
        return track(file, kind, 0);
    }

    /** A track of a kind, counted from 0, and its packets. */
    private static Streams.Encoded track(Path file, TrackKind kind, int rank) throws Exception {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            var track = demuxer.tracks().stream().filter(other -> other.kind() == kind).skip(rank).findFirst()
                    .orElseThrow(() -> new AssertionError("no " + kind + " track in the file"));
            var packets = new ArrayList<Packet>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                if (packet.trackId() == track.id()) {
                    packets.add(packet);
                }
            }
            return new Streams.Encoded(track, packets);
        }
    }

    /** How long the sound lasts that a copy keeps, the first one: the other track of the file may be longer. */
    private double soundSeconds(Media media) {
        return media.codecs().size() == 1 ? media.seconds() : first;
    }

    /** The samples of the first sound that its coder says it coded, or -1 where the coded sound is repeated. */
    private long coded() {
        return coded(0);
    }

    /** The samples of the sound of a rank that were coded, or -1. */
    private long coded(int rank) {
        var groups = Stream.of("t1.", "t2.").filter(track -> description.plain(track + "codec") ? track.equals("t1.")
                : !description.get(track + "codec").equals("none") && Codec.valueOf(description.get(track + "codec")).kind()
                == TrackKind.AUDIO).toList();
        if (groups.isEmpty()) {
            return rank == 0 ? description.number("t1.samples") : -1;
        }
        if (rank >= groups.size()) {
            return -1;
        }
        var group = groups.get(rank);
        if (description.number("repeat") != 1) {
            return -1;
        }
        var samples = description.number(group + "samples");
        if (description.plain("writer") && !description.plain(group + "coder") && List.of("AC3", "EAC3").contains(
                description.get(group + "codec"))) {
            // ffmpeg takes its delay of 256 samples off at the start and gives the last packet the length of its input, so
            // the end it states, and Smalt writes, comes that much before the end of what it coded
            return samples > 256 ? samples - 256 : -1;
        }
        return samples;
    }

    /** Whether a sound of the description stops and goes on later. */
    private boolean gaps() {
        return !description.plain("t1.gap") || !description.plain("t2.gap");
    }

    /** Whether the first sound of a Matroska file stops and goes on later, by the description of what was written. */
    private boolean soundStops(Media media) {
        return media.sound() && List.of(ContainerFormat.MATROSKA, ContainerFormat.MP4).contains(media.container().format()) && !description.plain((TrackKind.AUDIO == Codec.valueOf(
                description.get("t1.codec")).kind() ? "t1." : "t2.") + "gap");
    }

    /** How much longer or shorter than what was coded a sound may play: a few frames of its codec, in seconds. */
    private static double padding(Codec codec, int rate) {
        var frame = switch (codec) {
            case AAC -> 1024;
            case MP3 -> 1152;
            case AC3, EAC3 -> 1536;
            case VORBIS -> 2048;
            case OPUS -> 960 * rate / 48_000;
            case AMR_NB, AMR_WB -> rate / 50;
            default -> 0;
        };
        // the clock of Matroska counts milliseconds, at both ends
        return 0.003 + 4.0 * frame / rate;
    }

    /** The codecs of a copy with one track of each kind. */
    private static List<Codec> one(List<Codec> codecs) {
        return codecs.stream().filter(codec -> codecs.stream().filter(other -> other.kind() == codec.kind()).findFirst()
                .orElseThrow() == codec).distinct().toList();
    }

    /** The codecs of what Mp4Remuxer makes: every sound, and the first pictures. */
    private static List<Codec> keptByMp4(List<Codec> codecs) {
        var kept = new ArrayList<Codec>();
        for (var codec : codecs) {
            if (codec.kind() == TrackKind.AUDIO || kept.stream().noneMatch(other -> other.kind() == TrackKind.VIDEO)) {
                kept.add(codec);
            }
        }
        return kept;
    }

    private Media movie(Media media) throws Exception {
        // the formats Mp4Remuxer documents
        if (!List.of(ContainerFormat.MP4, ContainerFormat.MATROSKA, ContainerFormat.MPEG_TS, ContainerFormat.OGG)
                .contains(media.container().format())
                || !media.codecs().stream().allMatch(codec -> MediaDomain.holds(OutputContainer.MP4, codec))
                || Files.size(media.path()) > READ) {
            return Files.size(media.path()) > READ ? large(media, "mp4") : left(media, "mp4", "Mp4Remuxer does not"
                    + " document " + media.container() + " with these codecs");
        }
        var file = scratch(OutputContainer.MP4);
        var ended = trial.step("mp4", media.format(), run -> {
            var data = Files.readAllBytes(media.path());
            var sink = MediaSink.memory();
            var result = Mp4Remuxer.remux(MediaSource.of(data), sink, RemuxOptions.builder().allAudioTracks().build());
            Files.write(file, sink.toByteArray());
            made = file;
            contents(run, media, OutputContainer.MP4, file, one(media.codecs()));
            FuzzRemux.check(data, sink.toByteArray(), result, true);
            times(run, media, OutputContainer.MP4, file, one(media.codecs()));
            sameLength(run, media, OutputContainer.MP4, file);
            run.checked("copied");
        });
        // every sound, and the first pictures
        var kept = keptByMp4(media.codecs());
        if (made == file) {
            outside("ffmpeg-of-mp4", media, OutputContainer.MP4, run -> Outside.alike(run, media.path(), file, which(kept)));
        }
        return ended ? continued(new Media(OutputContainer.MP4, "plain", file, kept, media.seconds()), file) : media;
    }

    /** The same refusal, which says at which sample rate: the limits of a coder depend on it. */
    private static IllegalArgumentException told(IllegalArgumentException refused, int rate) {
        if (refused.getMessage() == null || !refused.getMessage().matches("(bitrate|sampl).*")) {
            return refused;
        }
        var told = new IllegalArgumentException(refused.getMessage() + ", at " + rate + " Hz", refused.getCause());
        told.setStackTrace(refused.getStackTrace());
        return told;
    }

    private Media transcoded(Media media, int amount, int with, double place) throws Exception {
        if (!media.sound()) {
            return left(media, "transcode", "the file has no sound");
        }
        var codecs = List.of(Codec.AAC, Codec.OPUS, Codec.FLAC, Codec.VORBIS, Codec.PCM_S16LE, Codec.MP3, Codec.AC3);
        if (with == 15) {
            return faded(media);
        }
        // every sound of several, coded without loss, so that ffmpeg can say what became of each
        var every = with == 14 && media.codecs().size() > 1 && !media.pictures();
        var codec = every ? Codec.FLAC : codecs.get(amount % codecs.size());
        var audio = AudioTranscodeOptions.encode(codec).toBuilder();
        var options = TranscodeOptions.builder().container(OutputContainer.MATROSKA).noSubtitles();
        var expected = soundSeconds(media);
        var name = switch (with) {
            case 1 -> {
                audio.filters(List.of(Biquad.lowPass(3000)));
                yield "low-pass-3k";
            }
            case 2 -> {
                audio.filters(List.of(Biquad.highPass(15_000)));
                yield "high-pass-15k";
            }
            case 3, 4 -> {
                options.speed(with == 3 ? 0.5 : 2);
                expected /= with == 3 ? 0.5 : 2;
                yield "speed";
            }
            case 5, 6, 7, 8, 9 -> {
                audio.sampleRate(RATES.get(with - 5));
                yield "rate";
            }
            case 10 -> {
                options.start(Math.round(place * expected * 1e6));
                expected -= place * expected;
                yield "start";
            }
            case 11 -> {
                audio.maxChannels(1);
                yield "mono";
            }
            case 12 -> {
                audio.pitch(1.1);
                yield "pitch";
            }
            case 13 -> {
                audio.gainDb(-6);
                yield "gain";
            }
            default -> {
                if (every) {
                    audio.allTracks();
                }
                yield every ? "every" : "plain";
            }
        };
        options.audio(audio.build());
        if (media.pictures()) {
            options.video(with == 3 || with == 4 || with == 10 ? VideoTranscodeOptions.drop()
                    : VideoTranscodeOptions.copy());
        }
        var file = scratch(OutputContainer.MATROSKA);
        var lasts = expected;
        var kept = with == 3 || with == 4 || with == 10 ? List.of(codec) : media.pictures() ? List.of(media.codecs()
                .stream().filter(other -> other.kind() == TrackKind.VIDEO).findFirst().orElseThrow(), codec)
                : every ? List.of(codec, codec) : List.of(codec);
        var heard = new double[]{expected, 0};
        var ended = trial.step("transcode-" + name + "-to-" + Essence.name(codec), media.format(), run -> {
            try (var source = MediaSource.of(media.path()); var sink = new BoundedSink(file)) {
                Transcoder.transcode(source, sink, options.build());
            } catch (IllegalArgumentException refused) {
                throw told(refused, with >= 5 && with <= 9 ? RATES.get(with - 5) : Heard.of(media.path()).rate());
            }
            made = file;
            if (kept.size() > 1 && !every) {
                contents(run, media, OutputContainer.MATROSKA, file, kept.subList(0, 1));
                times(run, media, OutputContainer.MATROSKA, file, kept.subList(0, 1));
            }
            var before = Heard.of(media.path());
            var after = Heard.of(file);
            heard[0] = after.seconds();
            heard[1] = after.rate();
            // each coder and container pads or cuts the ends; what stretches the sound counts in windows of its own
            var tolerance = Math.max(1, lasts / soundSeconds(media)) * (padding(media.audio(), before.rate()) + padding(
                    codec, after.rate())) + (List.of("speed", "pitch").contains(name) ? 0.15 : 0) + (gaps() ? 0.25 : 0);
            run.expect("length", Math.abs(after.seconds() - lasts) < tolerance, "the sound lasts " + after.seconds()
                    + " s, expected " + lasts);
            Heard.state(run, before, after, codec, name, with >= 5 && with <= 9 ? RATES.get(with - 5) : 0);
        });
        if (made == file && List.of("plain", "every", "rate", "start", "gain", "mono").contains(name) && !gaps()
                && media.audio() != null) {
            var start = name.equals("start") ? Math.round(place * soundSeconds(media) * 1e6) / 1e6 : 0;
            trial.step("coded-" + name + "-to-" + Essence.name(codec), media.format(), run -> Heard.same(run, Heard.of(
                    media.path()), file, codec, new Heard.Asked(start, name.equals("gain") ? -6 : 0, name.equals("mono"), name.equals("rate"),
                    coded() >= 0 && coded() < Heard.LEAST)));
        }
        if (made != file) {
            return media;
        }
        if (List.of("plain", "every").contains(name) && unheard(media) == null && !gaps()) {
            if (codec == Codec.FLAC || codec == Codec.PCM_S16LE) {
                trial.step("played-ffmpeg", media.format(), run -> {
                    var known = PlainSound.known(media.path(), media.sample());
                    for (var track : which(kept)) {
                        if (track.kind() == TrackKind.AUDIO) {
                            var from = media.codecs().stream().filter(other -> other.kind() == TrackKind.AUDIO).skip(track.rank())
                                    .findFirst().orElseThrow();
                            Outside.decoded(run, known, media.path(), file, track, from != Codec.AC3 && from != Codec.EAC3, coded(track.rank()));
                        }
                    }
                    if (!known.equals(media.path())) {
                        Files.delete(known);
                    }
                });
            }
            if (kept.size() > 1 && every) {
                trial.step("played-second", media.format(), run -> Starts.apart(run, media.path(), file, List.of(
                        new Starts.Which(TrackKind.AUDIO, 1), Starts.SOUND)));
            }
            if (media.pictures()) {
                trial.step("played-offset", media.format(), run -> Starts.apart(run, media.path(), file,
                        List.of(Starts.SOUND, Starts.PICTURES)));
            }
        }
        if (!ended) {
            return media;
        }
        var next = new Media(OutputContainer.MATROSKA, "plain", file, kept, kept.size() == 1 ? heard[0]
                : media.seconds());
        recoded = true;
        again = codec == Codec.VORBIS && kept.size() == 1 && Math.abs(heard[0] - lasts) < 1e-6 ? Math.round(lasts * heard[1]) : -1;
        inspect(next);
        return next;
    }

    /**
     * Fades the sound out at its end: with every curve where the file is open, and read once from a stream, which then may not
     * say how long it lasts. Every sample is the one without a fade times the gain that the curve has there, and a fade is
     * refused only where the input states no duration, with a {@link MediaException}.
     */
    private Media faded(Media media) throws Exception {
        trial.step("transcode-fade-out", media.format(), run -> {
            var lasts = Math.min(200_000, Math.max(1, Math.round(soundSeconds(media) * 5e5)));
            try (var ways = new Ways(media.path())) {
                var plain = faded(run, ways, Ways.Way.FILE, null);
                for (var curve : FadeCurve.values()) {
                    fades(run, plain, faded(run, ways, Ways.Way.FILE, Fade.out(lasts).withCurve(curve)), curve, lasts, "");
                }
                fades(run, plain, faded(run, ways, Ways.Way.STREAM_NO_LENGTH, Fade.out(lasts)), FadeCurve.LINEAR, lasts,
                        ", read once,");
            }
        });
        return media;
    }

    /** A sound: its samples one channel after the other, how many channels there are, its rate, and the end a fade aims at. */
    private record Faded(float[] samples, int channels, int rate, double end) {
    }

    /** Returns the sound with a fade or without, or {@code null} where the fade is refused. */
    private static Faded faded(CaseRun run, Ways ways, Ways.Way way, Fade fade) throws Exception {
        long states;
        try (var reader = AudioReader.open(ways.open(way))) {
            states = reader.durationMicros();
        }
        var options = TranscodeOptions.builder().container(OutputContainer.WAV).noSubtitles().noVideo().audio(
                AudioTranscodeOptions.encode(Codec.PCM_F32LE).toBuilder().fades(fade == null ? List.of() : List.of(fade)).build())
                .build();
        var sink = MediaSink.memory();
        try (var source = ways.open(way)) {
            Transcoder.transcode(source, sink, options);
        } catch (MediaException.Unsupported unknown) {
            if (fade == null || !String.valueOf(unknown.getMessage()).contains("duration")) {
                throw unknown;
            }
            run.measure("fade", "refused: " + unknown.getMessage());
            run.expect("fade.refused", states < 0, "a fade-out at the end is refused, and the input states " + states + " us: "
                    + unknown.getMessage());
            return null;
        }
        try (var reader = AudioReader.open(MediaSource.of(sink.toByteArray()))) {
            return new Faded(Outside.drain(reader, Integer.MAX_VALUE / 16), reader.layout().channels(), reader.sampleRate(),
                    states * (double) reader.sampleRate() / 1e6);
        }
    }

    private static void fades(CaseRun run, Faded plain, Faded made, FadeCurve curve, long lasts, String how) {
        if (made == null) {
            return;
        }
        var frames = plain.samples.length / plain.channels;
        run.expect("fade.length", made.samples.length == plain.samples.length, "with a fade" + how + " the sound has "
                + made.samples.length / made.channels + " samples, without it " + frames);
        // the end is the one that the input states, which is told in ticks of a millisecond, or that of the last sample
        var tick = plain.rate / 1000 + 1;
        var length = lasts * plain.rate / 1e6;
        var least = Double.MAX_VALUE;
        var where = 0;
        for (var end : IntStream.rangeClosed(-tick - 1, tick).mapToDouble(shift -> shift < -tick ? made.end : frames + shift)
                .filter(end -> Math.abs(end - frames) <= tick).toArray()) {
            var worst = worst(plain, made, curve, end, length);
            if (worst[0] < least) {
                least = worst[0];
                where = (int) worst[1];
            }
        }
        var late = Math.round(made.end - frames);
        var states = least > 1e-6 && late > tick && worst(plain, made, curve, made.end, length)[0] <= 1e-6
                ? ", it is the one of a sound that lasts " + late + " samples longer, as the input states" : "";
        run.expect("fade." + curve.name().toLowerCase().replace('_', '-') + (how.isEmpty() ? "" : "-once"), least <= 1e-6, "a fade with the curve " + curve + how + " over the last " + lasts + " us is off by "
                + least + " at sample " + where + " of " + frames + states);
    }

    /** Returns by how much a fade that ends at a frame is off, and the sample where it is the most. */
    private static double[] worst(Faded plain, Faded made, FadeCurve curve, double end, double length) {
        var worst = new double[2];
        for (var index = 0; index < Math.min(made.samples.length, plain.samples.length); index++) {
            var left = (end - index / plain.channels) / length;
            // the gain of a sample earlier or later is right too
            var gain = curve.gain(left);
            var off = Math.abs(made.samples[index] - gain * plain.samples[index]) - Math.abs(plain.samples[index]) * Math.max(
                    Math.abs(gain - curve.gain(left - 1 / length)), Math.abs(gain - curve.gain(left + 1 / length)));
            if (off > worst[0]) {
                worst[0] = off;
                worst[1] = index / plain.channels;
            }
        }
        return worst;
    }

    private void packaged(Media media, int amount, int with) throws Exception {
        var layout = List.of("hls-ts", "hls-cmaf", "dash").get(with % 3);
        var container = layout.equals("hls-ts") ? OutputContainer.MPEG_TS : OutputContainer.FRAGMENTED_MP4;
        var codec = media.codecs().getFirst();
        // the times of a sound in Matroska are rounded, so they say nothing exact about those of the package
        if (codec.kind() == TrackKind.AUDIO && media.container().format() == ContainerFormat.MATROSKA) {
            left(media, "package", "the times of a sound in Matroska are rounded");
            return;
        }
        if (!MediaDomain.holds(container, codec) || codec.isPcm() || Files.size(media.path()) > READ
                || media.seconds() > 60) {
            left(media, "package", "the package does not hold the codec, or the file is too large or too long");
            return;
        }
        trial.step("package-" + layout, media.format(), run -> {
            // a package starts at zero, wherever the file did
            var stream = moved(Streams.demuxed(media.path(), codec, 1));
            PackageDemuxIdentityTest.check(layout, stream, List.of(6_000_000L, 200_000L, 1_000_000L, 50_000L)
                    .get(amount % 4));
            run.checked("read-back");
        });
    }
}
