package com.github.auties00.smalt.harness.structured;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.testkit.harness.Ways;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.transcode.OutputContainer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

/**
 * Files with sound and pictures: up to two tracks in a container, written by Smalt, ffmpeg or mkvmerge, with times,
 * tags and a layout of their own, and up to five operations one after the other, each on the file the last one left.
 */
final class MediaDomain {
    static final int OPERATIONS = 5;

    /** The containers with room for a second track. */
    private static final List<OutputContainer> SEVERAL = List.of(OutputContainer.MATROSKA, OutputContainer.MP4,
            OutputContainer.MOV, OutputContainer.M4A, OutputContainer.FRAGMENTED_MP4, OutputContainer.WEBM,
            OutputContainer.MPEG_TS);

    /** The containers that store when a packet is presented. */
    static final List<OutputContainer> TIMED = SEVERAL;

    static final List<OutputContainer> CONTAINERS = List.of(OutputContainer.MATROSKA, OutputContainer.MP4,
            OutputContainer.WEBM, OutputContainer.MPEG_TS, OutputContainer.OGG, OutputContainer.MP3,
            OutputContainer.ADTS, OutputContainer.WAV, OutputContainer.FLAC, OutputContainer.FRAGMENTED_MP4,
            OutputContainer.MOV, OutputContainer.M4A, OutputContainer.OGG_FLAC, OutputContainer.AIFF,
            OutputContainer.CAF, OutputContainer.AMR);

    static final List<Codec> CODECS = List.of(Codec.AAC, Codec.H264, Codec.OPUS, Codec.VP9, Codec.HEVC,
            Codec.VORBIS, Codec.MP3, Codec.FLAC, Codec.VP8, Codec.AV1, Codec.ALAC, Codec.AC3, Codec.EAC3,
            Codec.PCM_S16LE, Codec.PCM_S16BE, Codec.AMR_NB, Codec.AMR_WB);

    /** What a step does with the file. */
    enum Operation {
        NONE, READ, WAYS, PROGRAM, SEEK, COST, PLAY, EDIT, STRIP, REMUX, MP4, TRANSCODE, PACKAGE;

        String id() {
            return name().toLowerCase();
        }

        /** Whether it says how it opens the file. */
        private boolean opens() {
            return this == WAYS;
        }
    }

    static final Domain DOMAIN = new Domain("media", fields(), MediaDomain::settle, MediaRun::run);

    private MediaDomain() {
        throw new AssertionError();
    }

    private static List<Field> fields() {
        var fields = new ArrayList<Field>();
        fields.add(new Field("container", CONTAINERS.stream().map(Enum::name).toList()));
        fields.add(Field.of("writer", "smalt", "ffmpeg", "mkvmerge"));
        fields.add(Field.of("layout", "plain", "index-first", "fragmented", "live", "unknown-size", "coded"));
        fields.add(Field.of("repeat", 1, 2, 5, 20, 60, 200, 600));
        fields.add(Field.of("tags", "none", "title", "full"));
        fields.add(new Field("open", Arrays.stream(Ways.Way.values()).map(Ways.Way::id).toList()));
        fields.add(Field.of("order", "by-time", "track-by-track"));
        fields.add(Field.of("damage.kind", "none", "cut", "flip"));
        fields.add(Field.upTo("damage.place", 256));
        for (var track = 1; track <= 2; track++) {
            var codecs = new ArrayList<String>();
            if (track == 2) {
                codecs.add("none");
            }
            CODECS.forEach(codec -> codecs.add(codec.name()));
            var group = "t" + track + ".";
            fields.add(new Field(group + "codec", codecs));
            fields.add(Field.of(group + "coder", "smalt", "ffmpeg"));
            fields.add(Field.of(group + "rate", 44_100, 48_000, 32_000, 22_050, 24_000, 16_000, 11_025, 8000, 96_000,
                    192_000));
            fields.add(Field.of(group + "channels", 2, 1, 6));
            fields.add(Field.of(group + "samples", 22_050, 44_100, 1, 100, 311, 312, 336, 960, 1024, 2048, 4000, 9600,
                    65_536, 132_300));
            fields.add(Field.of(group + "pictures", 12, 1, 2, 3, 5, 25, 50));
            fields.add(Field.of(group + "size", "64x64", "16x16", "66x50", "128x96", "176x144"));
            fields.add(Field.of(group + "group", "4", "1", "12", "4b", "12b", "50b"));
            // the unit the times count in, 0 for that of the coder
            fields.add(Field.of(group + "base", 0, 1_000_000, 90_000, 1000));
            fields.add(Field.of(group + "start", times(0, 1, 40_000, 500_000)));
            fields.add(Field.of(group + "gap", times(0, 1, 3000, 80_000, 600_000_000)));
            fields.add(Field.upTo(group + "place", 16));
        }
        fields.addAll(Domain.repeated("op", OPERATIONS, List.of(
                new Field("kind", Arrays.stream(Operation.values()).map(Operation::id).toList()),
                Field.upTo("place", 256), Field.upTo("amount", 16), Field.upTo("with", 16))));
        return fields;
    }

    /** Usual times, and those around which fields of 31, 32, 33 and 53 bits overflow. */
    private static Object[] times(long... usual) {
        var times = new ArrayList<Object>();
        Arrays.stream(usual).forEach(times::add);
        for (var bits : new int[]{31, 32, 33, 53}) {
            times.add((1L << bits) - 1);
            times.add(1L << bits);
            times.add((1L << bits) + 1);
        }
        return times.toArray();
    }

    private static final Map<String, List<Codec>> HOLDS = new ConcurrentHashMap<>();

    /** {@return the codecs a container holds that a coder makes} */
    private static List<Codec> holds(OutputContainer container) {
        return HOLDS.computeIfAbsent(container.name(), ignored -> CODECS.stream()
                .filter(codec -> Containers.isMuxable(container, codec))
                .filter(codec -> codec.kind() == TrackKind.AUDIO || SEVERAL.contains(container))
                // Smalt documents that its WebM and M4A files hold what their specifications list, and no more
                .filter(codec -> !List.of(OutputContainer.WEBM, OutputContainer.M4A).contains(container)
                        || container.supports(codec))
                .toList());
    }

    static boolean holds(OutputContainer container, Codec codec) {
        return holds(container).contains(codec);
    }

    /** {@return the codec itself, or the one that takes its place in a container that does not hold it} */
    private static Codec held(OutputContainer container, Codec codec) {
        var others = holds(container);
        return others.contains(codec) ? codec : others.get(CODECS.indexOf(codec) % others.size());
    }

    /** Whether ffmpeg 8 does not write what the container holds for the codec, which Smalt does. */
    private static boolean refuses(OutputContainer container, String name) {
        if (name.equals("none")) {
            return false;
        }
        var codec = held(container, Codec.valueOf(name)).name();
        return switch (container) {
            case MP4, FRAGMENTED_MP4 -> codec.equals("VP8");
            case MOV -> List.of("OPUS", "VP9", "FLAC", "VP8", "AV1").contains(codec);
            case M4A -> List.of("OPUS", "MP3", "FLAC", "EAC3").contains(codec);
            case CAF -> List.of("AAC", "EAC3").contains(codec);
            case WAV -> List.of("OPUS", "PCM_S16BE").contains(codec);
            default -> false;
        };
    }

    private static Description settle(Description description) {
        var container = OutputContainer.valueOf(description.get("container"));
        var matroska = container == OutputContainer.MATROSKA || container == OutputContainer.WEBM;
        var mp4 = container == OutputContainer.MP4 || container == OutputContainer.MOV
                || container == OutputContainer.M4A;
        var settled = description;
        if (settled.get("writer").equals("mkvmerge") && !matroska) {
            settled = settled.with("writer", "ffmpeg");
        }
        if (container == OutputContainer.AMR || settled.get("writer").equals("ffmpeg") && (refuses(container, settled.get(
                "t1.codec")) || refuses(container, settled.get("t2.codec")))) {
            settled = settled.with("writer", "smalt");
        }
        var smalt = settled.get("writer").equals("smalt");
        var layout = settled.get("layout");
        var possible = switch (layout) {
            case "index-first", "fragmented" -> mp4 && settled.get("writer").equals("ffmpeg");
            case "live" -> matroska && settled.get("writer").equals("ffmpeg");
            // coded by the writer itself, which then knows the delay of the coder; what it copies has lost it
            case "coded" -> matroska && settled.get("writer").equals("ffmpeg") && settled.plain("t2.codec");
            case "unknown-size" -> container == OutputContainer.WAV;
            default -> true;
        };
        if (!possible) {
            settled = settled.with("layout", 0);
        }
        if (container == OutputContainer.MPEG_TS && !smalt) {
            // ffmpeg writes AV1 into a transport stream in a form that no reader knows, itself included, and copies PCM
            // without a word of what it is
            for (var group : List.of("t1.", "t2.")) {
                var codec = settled.get(group + "codec");
                settled = codec.equals("AV1") || codec.startsWith("PCM") || !codec.equals("none") && !holds(container, Codec.valueOf(codec))
                        ? settled.with(group + "codec", "H264") : settled;
            }
        }
        settled = track(settled, 1, container, smalt);
        settled = track(settled, 2, container, smalt);
        var second = !settled.plain("t2.codec");
        if (second && !SEVERAL.contains(container)) {
            settled = settled.without("t2.");
            second = false;
        }
        if (!second || !smalt || container == OutputContainer.MPEG_TS || container == OutputContainer.FRAGMENTED_MP4) {
            // these are read as they are written, so nobody writes one track after the other
            settled = settled.with("order", 0);
        }
        if (!smalt || settled.get("t1.codec").equals("FLAC") || settled.get("t2.codec").equals("FLAC")) {
            // a FLAC frame knows its number
            settled = settled.with("repeat", 0);
        }
        if (!container.supportsTags() || !smalt) {
            settled = settled.with("tags", 0);
        }
        if (settled.plain("damage.kind")) {
            settled = settled.without("damage.");
        }
        settled = lasting(settled, smalt);
        var opens = false;
        for (var number = 1; number <= OPERATIONS; number++) {
            var group = "op" + number + ".";
            var operation = Operation.values()[settled.choice(group + "kind")];
            opens |= operation.opens();
            if (operation == Operation.NONE) {
                settled = settled.without(group);
            }
            if (!List.of(Operation.PROGRAM, Operation.TRANSCODE).contains(operation)) {
                settled = settled.with(group + "place", 0);
            }
            if (List.of(Operation.READ, Operation.SEEK, Operation.COST, Operation.PLAY, Operation.WAYS,
                    Operation.MP4, Operation.STRIP).contains(operation)) {
                settled = settled.with(group + "amount", 0);
            }
            if (operation == Operation.REMUX) {
                // whether both sounds are copied, not only the first
                settled = settled.with(group + "amount", second && !video(settled, 1) && !video(settled, 2)
                        && settled.choice(group + "amount") == 1 ? 1 : 0);
            }
            if (List.of(Operation.READ, Operation.SEEK, Operation.COST, Operation.PLAY, Operation.EDIT, Operation.MP4,
                    Operation.STRIP).contains(operation)) {
                settled = settled.with(group + "with", 0);
            }
        }
        return opens ? settled : settled.with("open", 0);
    }

    /** Makes the file long enough for the operations: a seek needs seconds, its cost a file of a megabyte. */
    private static Description lasting(Description description, boolean smalt) {
        var operations = IntStream.rangeClosed(1, OPERATIONS).mapToObj(number -> Operation.values()[description.choice(
                "op" + number + ".kind")]).toList();
        if (!description.plain("damage.kind")) {
            return description;
        }
        var codec = Codec.valueOf(description.get("t1.codec"));
        var sound = codec.kind() == TrackKind.AUDIO;
        var repeats = smalt && codec != Codec.FLAC && !description.get("t2.codec").equals("FLAC");
        if (operations.contains(Operation.COST) && sound && repeats && description.plain("t2.codec")) {
            var least = codec.isPcm() ? 20 : 200;
            var settled = description.number("t1.samples") < 44_100 ? description.with("t1.samples", "44100") : description;
            return settled.number("repeat") < least ? settled.with("repeat", Integer.toString(least)) : settled;
        }
        if (!operations.contains(Operation.SEEK)) {
            return description;
        }
        var rate = sound ? description.number("t1.rate") : 25;
        var name = sound ? "t1.samples" : "t1.pictures";
        // pictures that end long before a sound that is long enough are a case of their own
        var seconds = Math.max(seconds(description, 1), seconds(description, 2));
        if (seconds >= 1.5 && seconds <= 12) {
            return description;
        }
        var length = !sound ? 50 : rate < 22_050 ? 65_536 : 132_300;
        return description.with(name, Integer.toString(length)).with("repeat", repeats && length < 1.5 * rate ? "5" : "1");
    }

    private static double seconds(Description description, int track) {
        var codec = description.get("t" + track + ".codec");
        if (codec.equals("none")) {
            return 0;
        }
        var group = "t" + track + ".";
        var amount = Codec.valueOf(codec).kind() == TrackKind.AUDIO
                ? (double) description.number(group + "samples") / description.number(group + "rate")
                : description.number(group + "pictures") / 25.0;
        return amount * description.number("repeat");
    }

    private static boolean video(Description description, int track) {
        var name = description.get("t" + track + ".codec");
        return !name.equals("none") && Codec.valueOf(name).kind() == TrackKind.VIDEO;
    }

    private static Description track(Description description, int number, OutputContainer container, boolean smalt) {
        var group = "t" + number + ".";
        var settled = description;
        if (settled.get(group + "codec").equals("none")) {
            return settled.without(group);
        }
        var codec = Codec.valueOf(settled.get(group + "codec"));
        if (!holds(container, codec)) {
            codec = held(container, codec);
            settled = settled.with(group + "codec", codec.name());
        }
        // what the other tools write is made without Smalt where that is possible
        if (!Essence.codes(codec, true)) {
            settled = settled.with(group + "coder", "smalt");
        } else if (!smalt || !Essence.codes(codec, false)) {
            settled = settled.with(group + "coder", "ffmpeg");
        }
        if (codec.kind() == TrackKind.VIDEO) {
            settled = settled.with(group + "rate", 0).with(group + "channels", 0).with(group + "samples", 0);
            if (codec != Codec.H264 && codec != Codec.HEVC && settled.get(group + "group").endsWith("b")) {
                settled = settled.with(group + "group", settled.get(group + "group").replace("50b", "12").replace("b",
                        ""));
            }
            if (settled.get(group + "coder").equals("ffmpeg") && settled.get(group + "size").equals("16x16")) {
                // x265 and libaom refuse pictures this small
                settled = settled.with(group + "size", 0);
            }
        } else {
            settled = settled.with(group + "pictures", 0).with(group + "size", 0).with(group + "group", 0);
            var rates = Essence.rates(codec);
            if (!rates.contains(settled.number(group + "rate"))) {
                settled = settled.with(group + "rate", rates.get(settled.choice(group + "rate") % rates.size())
                        .toString());
            }
            if (container == OutputContainer.MPEG_TS && codec.isPcm()) {
                // SMPTE ST 302 carries no other rate
                settled = settled.with(group + "rate", "48000");
            }
            if (Essence.channels(codec) == 1) {
                settled = settled.with(group + "channels", "1");
            } else if (settled.get(group + "channels").equals("6") && (!List.of(Codec.AC3, Codec.EAC3, Codec.OPUS,
                    Codec.PCM_S16LE).contains(codec) || codec == Codec.OPUS && container == OutputContainer.CAF)) {
                // ffmpeg does not implement Opus of more than two channels in CAF, and nobody else here reads it
                settled = settled.with(group + "channels", 0);
            }
        }
        if (!smalt || !TIMED.contains(container)) {
            settled = settled.with(group + "base", 0).with(group + "start", 0).with(group + "gap", 0);
        } else if (settled.plain(group + "base")) {
            // times are given in a unit the description names
            settled = settled.with(group + "start", 0).with(group + "gap", 0);
        }
        if (codec.kind() == TrackKind.AUDIO && settled.get(group + "base").equals("1000")
                && (container == OutputContainer.MATROSKA || container == OutputContainer.WEBM)) {
            // Smalt counts the samples between times that are rounded to a millisecond
            settled = settled.with(group + "base", "90000");
        }
        if (container == OutputContainer.MPEG_TS && codec.kind() == TrackKind.AUDIO && !settled.plain(group + "base")) {
            // the clock of a transport stream; at 44.1 kHz and its halves a packet lasts no whole number of its ticks, and
            // Smalt counts the samples of the packets, so that times made of ranks would drift from its own
            settled = settled.with(group + "base", "90000");
            if (settled.number(group + "rate") % 11_025 == 0) {
                settled = settled.with(group + "gap", 0);
            }
        }
        if (codec.kind() == TrackKind.AUDIO && !settled.plain(group + "gap") && settled.big(group + "gap")
                < settled.number(group + "base") / 4) {
            // shorter than a packet of some codec: sounds would overlap
            settled = settled.with(group + "gap", 0);
        }
        for (var time : List.of("start", "gap")) {
            if (settled.get(group + "base").equals("1000") && settled.big(group + time) >= (1L << 53) - 1) {
                // ffprobe reads the milliseconds of Matroska into a double, which does not hold them all
                settled = settled.with(group + time, 0);
            }
        }
        if (codec == Codec.VORBIS) {
            // its packets last differently
            settled = settled.with(group + "gap", 0);
        }
        return settled.plain(group + "gap") ? settled.with(group + "place", 0) : settled;
    }
}
