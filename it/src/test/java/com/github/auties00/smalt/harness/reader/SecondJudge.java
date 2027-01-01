package com.github.auties00.smalt.harness.reader;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.metadata.TrackTags;
import com.github.auties00.smalt.property.Streams;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Reading;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.transcode.OutputContainer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * A reader beside ffprobe for the two containers with the most fields: MP4Box for ISO base media, mkvmerge for
 * Matroska. Its rules carry the name of the tool, so that a report shows whether both contradict Smalt or one alone.
 */
final class SecondJudge {
    private SecondJudge() {
        throw new AssertionError();
    }

    /** States the rules of a file of one track. */
    static void state(CaseRun run, OutputContainer container, Streams.Encoded stream, TrackTags tags, Path file)
            throws IOException {
        if (container.format() == ContainerFormat.MATROSKA) {
            matroska(run, stream.track(), tags, file);
        } else if (container.format() == ContainerFormat.MP4) {
            mp4(run, container, stream, tags, file);
        }
    }

    /** {@return mkvmerge's description of a file, without what it prints before the JSON about elements it skips} */
    static Object mkvmerge(CaseRun run, Path file) throws IOException {
        var text = new String(run.judge(Oracle.Tool.MKVMERGE, "-J", file.toString()), StandardCharsets.UTF_8);
        return Json.parse(text.substring(Math.max(0, text.indexOf('{'))));
    }

    private static final Pattern FRAME = Pattern.compile("frame, track \\d+, timestamp (\\d+):(\\d+):([\\d.]+),"
            + "(?: duration (\\d+):(\\d+):([\\d.]+),)?.* size (\\d+), adler 0x([0-9a-f]+)");

    /**
     * States that a Matroska file of one track holds its packets, by mkvinfo, which opens no decoder: ffprobe does, and
     * gives up on bytes without a meaning.
     */
    static void frames(CaseRun run, Streams.Encoded stream, Path file) throws IOException {
        var text = new String(run.judge(Oracle.Tool.MKVINFO, "-s", "-c", file.toString()), StandardCharsets.UTF_8);
        var frames = FRAME.matcher(text).results().toList();
        var packets = stream.packets();
        run.expect("packets", frames.size() == packets.size(), "written " + packets.size() + ", mkvinfo reads "
                + frames.size());
        var bytes = new TrackRules.Mismatch();
        var times = new TrackRules.Mismatch();
        var durations = new TrackRules.Mismatch();
        for (var index = 0; index < Math.min(frames.size(), packets.size()); index++) {
            var frame = frames.get(index);
            var sum = new java.util.zip.Adler32();
            sum.update(packets.get(index).data());
            bytes.add(Integer.parseInt(frame.group(7)) == packets.get(index).size()
                    && Long.parseLong(frame.group(8), 16) == sum.getValue(), index, packets.get(index).size()
                    + " bytes", frame.group(7) + " bytes");
            var time = Integer.parseInt(frame.group(1)) * 3600 + Integer.parseInt(frame.group(2)) * 60
                    + Double.parseDouble(frame.group(3));
            var want = TrackRules.seconds(stream.track().timeBase(), packets.get(index).pts());
            times.add(Math.abs(time - want) <= 0.001, index, want, time);
            var length = TrackRules.seconds(stream.track().timeBase(), packets.get(index).duration());
            if (frame.group(4) != null) {
                var read = Integer.parseInt(frame.group(4)) * 3600 + Integer.parseInt(frame.group(5)) * 60
                        + Double.parseDouble(frame.group(6));
                durations.add(Math.abs(read - length) <= 0.001, index, length, read);
            } else if (stream.track() instanceof com.github.auties00.smalt.track.DataTrack && stream.track().codec()
                    != Codec.DATA) {
                // nothing else says how long a subtitle is shown (RFC 9559 section 5.1.3.5.3, BlockDuration)
                durations.add(false, index, length, "none");
            }
        }
        bytes.state(run, "bytes");
        times.state(run, "pts");
        durations.state(run, "duration");
    }

    /**
     * {@return the identifier that the Matroska codec mappings (draft-ietf-cellar-codec) and mkvmerge give a codec, or
     * {@code null} for those another rule names}
     */
    static String identifier(Codec codec) {
        return switch (codec) {
            case RV30 -> "V_REAL/RV30";
            case RV40 -> "V_REAL/RV40";
            case COOK -> "A_REAL/COOK";
            case SIPR -> "A_REAL/SIPR";
            case RALF -> "A_REAL/RALF";
            case RA_144 -> "A_REAL/14_4";
            case RA_288 -> "A_REAL/28_8";
            case ATRAC1 -> "A_ATRAC/AT1";
            case WMA_PRO, WMA_VOICE, WMA_LOSSLESS -> "A_MS/ACM";
            case PGS -> "S_HDMV/PGS";
            case HDMV_TEXT_SUBTITLE -> "S_HDMV/TEXTST";
            case BMP_SUBTITLE -> "S_IMAGE/BMP";
            default -> null;
        };
    }

    /**
     * States that a codec is the one a sample entry stands for, by the registry of mp4ra.org, where MP4Box is the only
     * tool that names the entry. An entry that is not in the list breaks the rule too.
     *
     * @param kind {@code vide} or {@code soun}
     * @param text MP4Box's description of the track
     */
    static void entry(CaseRun run, String rule, String kind, Codec codec, String text) {
        var name = first(text, "Media Type: " + kind + ":(\\w+)");
        var codecs = name == null ? java.util.List.<Codec>of() : switch (name) {
            case "avc1", "avc3" -> java.util.List.of(Codec.H264);
            // the second view of a stereo stream, coded as Annex H of H.264
            case "mvc1" -> java.util.List.of(Codec.H264, Codec.UNKNOWN_VIDEO);
            case "hvc1", "hev1" -> java.util.List.of(Codec.HEVC);
            // the layers above the first and the tiles, which no single-layer decoder reads by themselves
            case "hvc2", "hev2", "lhv1", "lhe1", "hvt1" -> java.util.List.of(Codec.HEVC, Codec.UNKNOWN_VIDEO);
            case "vvc1", "vvi1" -> java.util.List.of(Codec.VVC);
            // subpictures, and a track under a restriction scheme, which are not to be decoded as they are
            case "vvs1", "resv" -> java.util.List.of(Codec.UNKNOWN_VIDEO);
            case "mp4v" -> java.util.List.of(Codec.MPEG4_PART2, Codec.MPEG2_VIDEO, Codec.MPEG1_VIDEO, Codec.MJPEG);
            case "j420" -> java.util.List.of(Codec.RAW_VIDEO);
            case "mp4a" -> java.util.List.of(Codec.AAC, Codec.MP3, Codec.MP2);
            // the enhancement layer of scalable lossless coding
            case "m4ae" -> java.util.List.of(Codec.UNKNOWN_AUDIO);
            case "samr" -> java.util.List.of(Codec.AMR_NB);
            case "sawb" -> java.util.List.of(Codec.AMR_WB);
            case "Opus" -> java.util.List.of(Codec.OPUS);
            case "fLaC" -> java.util.List.of(Codec.FLAC);
            case "alac" -> java.util.List.of(Codec.ALAC);
            default -> java.util.List.<Codec>of();
        };
        run.expect(rule, codecs.contains(codec), codec + ", MP4Box reads " + name);
    }

    private static void matroska(CaseRun run, Track track, TrackTags tags, Path file) throws IOException {
        var answer = mkvmerge(run, file);
        var fields = Json.at(answer, "tracks", 0, "properties");
        for (var warning : Json.list(answer, "warnings")) {
            run.expect("mkvmerge.warning", false, warning.toString());
        }
        if (!file.toString().endsWith(".webm")) {
            // the elements WebM allows have no LanguageBCP47, and core/README.md names Matroska alone for it
            track.languageTag().ifPresent(tag -> equal(run, "mkvmerge.language-tag", tag, Json.at(fields,
                    "language_ietf")));
        }
        track.language().ifPresent(language -> equal(run, "mkvmerge.language", language, Json.at(fields, "language")));
        var identifier = identifier(track.codec());
        if (identifier != null) {
            equal(run, "mkvmerge.codec", identifier, Json.at(fields, "codec_id"));
        }
        if ("A_MS/ACM".equals(identifier)) {
            // the format tag in it tells one Windows Media codec from another
            equal(run, "mkvmerge.configuration", java.util.HexFormat.of().formatHex(track.codecConfig()
                    .orElseThrow()), Json.at(fields, "codec_private_data"));
        }
        tags.name().ifPresent(name -> equal(run, "mkvmerge.name", name, Json.at(fields, "track_name")));
        equal(run, "mkvmerge.default", tags.has(TrackDisposition.DEFAULT), Json.at(fields, "default_track"));
        equal(run, "mkvmerge.forced", tags.has(TrackDisposition.FORCED), Json.at(fields, "forced_track"));
        if (tags.has(TrackDisposition.COMMENTARY)) {
            equal(run, "mkvmerge.commentary", true, Json.at(fields, "flag_commentary"));
        }
        if (track instanceof AudioTrack audio) {
            equal(run, "mkvmerge.rate", audio.sampleRate(), Json.at(fields, "audio_sampling_frequency"));
            equal(run, "mkvmerge.channels", audio.layout().orElseThrow().channels(), Json.at(fields,
                    "audio_channels"));
        } else if (track instanceof VideoTrack video) {
            equal(run, "mkvmerge.size", video.width() + "x" + video.height(), Json.at(fields, "pixel_dimensions"));
            video.crop().ifPresent(crop -> equal(run, "mkvmerge.crop", crop.left() + "," + crop.top() + ","
                    + crop.right() + "," + crop.bottom(), Json.at(fields, "cropping")));
            video.color().ifPresent(color -> {
                equal(run, "mkvmerge.primaries", color.primaries() == ColorPrimaries.SMPTE432 ? 12 : -1, Json.at(
                        fields, "color_primaries"));
                color.contentLightLevel().ifPresent(level -> {
                    equal(run, "mkvmerge.light.max", level.maxContentLightLevel(), Json.at(fields,
                            "max_content_light"));
                    equal(run, "mkvmerge.light.average", level.maxFrameAverageLightLevel(), Json.at(fields,
                            "max_frame_light"));
                });
            });
        }
    }

    private static void mp4(CaseRun run, OutputContainer container, Streams.Encoded stream, TrackTags tags,
                            Path file) throws IOException {
        var text = describe(run, file);
        var track = stream.track();
        // the tag of the elng box, before the three letters of the media header
        track.languageTag().ifPresent(language -> equal(run, "mp4box.language", language, first(text,
                "Media Language: .*\\(([A-Za-z-]+)\\)")));
        // MP4Box takes the string of QuickTime for the full box of 3GPP and cuts the first four letters, in files of
        // ffmpeg too
        tags.name().filter(name -> name.length() > 8).ifPresent(name -> equal(run, "mp4box.name", name.substring(4),
                first(text, "\\tname: (.*)")));
        if (!track.codec().isPcm() && track.codec() != Codec.MOV_TEXT && track.codec() != Codec.WEBVTT
                && container != OutputContainer.FRAGMENTED_MP4) {
            equal(run, "mp4box.samples", stream.packets().size(), first(text, "Media Samples: (\\d+)"));
        }
        if (track instanceof AudioTrack audio) {
            // it names no rate for some of the sample entries
            var rate = first(text, "Sample ?Rate (\\d+)");
            if (rate != null) {
                equal(run, "mp4box.rate", audio.sampleRate(), rate);
            }
        } else if (track instanceof VideoTrack video) {
            equal(run, "mp4box.size", video.width() + "x" + video.height(), String.valueOf(first(text,
                    "Sample Entry Info: width=(\\d+ height=\\d+)")).replace(" height=", "x"));
        }
        for (var line : text.lines().filter(line -> line.startsWith("[") || line.contains("Warning")).toList()) {
            run.expect("mp4box.warning", false, line);
        }
    }

    /** States that no track of an MP4 is said to play longer than its media lasts, for which ffprobe cuts it. */
    static void edits(CaseRun run, Reading reading, Path file) throws IOException {
        for (var part : describe(run, file).split("# Track ")) {
            var id = first(part, "- ID (\\d+) -");
            var edit = first(part, "edits: track duration is ([\\d:.]+)");
            // the span of the samples where it is longer than the sum of their durations, as with irregular pictures
            var media = first(part, "Media Duration [\\d:.]+ +\\(recomputed ([\\d:.]+)\\)");
            media = media == null ? first(part, "Media Duration ([\\d:.]+)") : media;
            for (var index = 0; id != null && edit != null && media != null && index < reading.streams(); index++) {
                if (Integer.decode(reading.text(index, "id")) == Integer.parseInt(id) && !reading.packets(index)
                        .isEmpty()) {
                    // an empty edit delays the start; MP4Box prints milliseconds
                    var start = Math.max(0, reading.packets(index).getFirst().pts());
                    run.expect("mp4box.edit", seconds(edit) <= seconds(media) + start + 0.002, "track " + id + " plays "
                            + edit + " of " + media);
                }
            }
        }
    }

    /**
     * States that a transport stream of AV1 holds the same access units at the same distances as GPAC's own of the same
     * pictures: ffprobe reads neither.
     *
     * @param run the run
     * @param file the transport stream
     * @param plain an MP4 of the pictures, which GPAC reads
     * @param times the seconds the pictures were written at, which a copy of the file cannot vouch for
     * @return the access units
     */
    static int transportStream(CaseRun run, Path file, Path plain, java.util.List<Double> times)
            throws Exception {
        var theirs = com.github.auties00.smalt.testkit.Scratch.directory("reader").resolve("gpac.ts");
        java.nio.file.Files.deleteIfExists(theirs);
        var made = Oracle.execute(Oracle.Tool.GPAC, java.time.Duration.ofMinutes(1), null, java.util.List.of("-i",
                plain.toString(), "-o", theirs.toString()));
        if (made.exitCode() != 0 || !java.nio.file.Files.exists(theirs)) {
            throw new IllegalStateException("gpac writes no transport stream: " + made.stderr());
        }
        run.measure("judge", "gpac");
        var tables = new String(run.ask(Oracle.Tool.TSTABLES, "--tid", "2", file.toString()).stdout(),
                StandardCharsets.UTF_8);
        run.expect("registration", tables.contains("AV01"), "TSDuck finds no registration of AV1");
        var ours = units(file);
        var reference = units(theirs);
        run.expect("packets", !ours.isEmpty(), "no access unit");
        // GPAC gives a hidden frame an access unit of its own, with a temporal delimiter and a time in between
        run.expect("bytes", obus(ours).equals(obus(reference)), obus(ours).size() + " OBUs are not the " + obus(
                reference).size() + " of GPAC");
        var distances = distances(ours, false);
        run.expect("pts", distances(reference, false).containsAll(distances) && distances.getLast().equals(distances(
                reference, false).getLast()), "at " + distances + ", GPAC " + distances(reference, false));
        var written = times.stream().map(time -> Math.round((time - times.getFirst()) * 90_000)).sorted().toList();
        var read = java.util.List.copyOf(distances);
        run.expect("times", written.size() == read.size() && java.util.stream.IntStream.range(0, read.size()).allMatch(
                index -> Math.abs(written.get(index) - read.get(index)) <= 1), "written at " + written + ", read at "
                + read);
        var keys = distances(ours, true);
        run.expect("random-access", keys.equals(distances(reference, true)), "marked at " + keys + ", GPAC "
                + distances(reference, true));
        return ours.size();
    }

    private record Unit(long pts, boolean key, byte[] data) {
    }

    /** {@return the OBUs between the start codes of the units, but for the temporal delimiters} */
    private static java.util.List<String> obus(java.util.List<Unit> units) {
        var bytes = new java.io.ByteArrayOutputStream();
        units.forEach(unit -> bytes.writeBytes(unit.data()));
        return java.util.Arrays.stream(new String(bytes.toByteArray(), StandardCharsets.ISO_8859_1).split(
                "\0\0\1")).filter(obu -> !obu.isEmpty() && (obu.charAt(0) >> 3 & 15) != 2).toList();
    }

    /** {@return the times of the units, or of those to start from, after the first one in ticks of 90 kHz} */
    private static java.util.TreeSet<Long> distances(java.util.List<Unit> units, boolean keys) {
        var times = new java.util.TreeSet<Long>();
        units.stream().filter(unit -> !keys || unit.key()).forEach(unit -> times.add(unit.pts() - units.getFirst()
                .pts()));
        return times;
    }

    /**
     * States that the granule position of every page of VP8 in Ogg is that of its last frame: the frames up to it in
     * the upper 32 bits, and the distance to the last key frame in 27 bits above the lowest three, which a seek uses.
     */
    static void granules(CaseRun run, Reading reading, int index, Path file) throws IOException {
        var data = java.nio.ByteBuffer.wrap(java.nio.file.Files.readAllBytes(file)).order(java.nio.ByteOrder
                .LITTLE_ENDIAN);
        var keys = reading.packets(index).stream().map(Reading.Packet::key).toList();
        var headers = 2;
        var frames = 0;
        var pages = new TrackRules.Mismatch();
        var page = 0;
        var serial = -1L;
        for (var position = 0; position + 27 <= data.capacity(); page++) {
            var granule = data.getLong(position + 6);
            var stream = data.getInt(position + 14) & 0xFFFFFFFFL;
            var segments = data.get(position + 26) & 0xFF;
            var size = 0;
            var ended = 0;
            for (var segment = 0; segment < segments; segment++) {
                var length = data.get(position + 27 + segment) & 0xFF;
                size += length;
                ended += length < 255 ? 1 : 0;
            }
            var body = position + 27 + segments;
            position = body + size;
            if (serial < 0 && size >= 5 && data.get(body) == 'O' && data.get(body + 1) == 'V' && data.get(body + 2)
                    == 'P' && data.get(body + 3) == '8' && data.get(body + 4) == '0') {
                serial = stream;
            }
            if (stream != serial) {
                // a page of another stream
                continue;
            }
            var skipped = Math.min(headers, ended);
            headers -= skipped;
            frames += ended - skipped;
            if (ended == skipped || frames > keys.size()) {
                continue;
            }
            var distance = 0;
            while (!keys.get(frames - 1 - distance)) {
                distance++;
            }
            var expected = frames + " frames, " + distance + " after a key frame";
            var said = (granule >>> 32) + " frames, " + (granule >>> 3 & 0x7FFFFFF) + " after a key frame";
            pages.add(expected.equals(said), page, expected, said);
        }
        run.expect("granules.frames", frames == keys.size(), frames + " frames in the pages, ffprobe reads "
                + keys.size());
        pages.state(run, "granules");
    }

    /** {@return the PES packets with a time of a transport stream of one track (ISO/IEC 13818-1 section 2.4.3.6)} */
    private static java.util.List<Unit> units(Path file) throws IOException {
        var data = java.nio.file.Files.readAllBytes(file);
        var units = new java.util.ArrayList<Unit>();
        var body = new java.io.ByteArrayOutputStream();
        var pts = -1L;
        var key = false;
        var pid = -1;
        for (var start = 0; start + 188 <= data.length; start += 188) {
            var id = (data[start + 1] & 0x1F) << 8 | data[start + 2] & 0xFF;
            var control = data[start + 3] >> 4 & 3;
            var position = start + 4 + ((control & 2) != 0 ? 1 + (data[start + 4] & 0xFF) : 0);
            if ((control & 1) == 0) {
                continue;
            }
            if ((data[start + 1] & 0x40) != 0 && position + 14 <= start + 188 && data[position] == 0
                    && data[position + 1] == 0 && data[position + 2] == 1 && (data[position + 7] & 0x80) != 0) {
                if (pts >= 0) {
                    units.add(new Unit(pts, key, body.toByteArray()));
                    body.reset();
                }
                pid = id;
                // the random access indicator of the adaptation field
                key = (control & 2) != 0 && data[start + 4] != 0 && (data[start + 5] & 0x40) != 0;
                pts = (long) (data[position + 9] >> 1 & 7) << 30 | (data[position + 10] & 0xFFL) << 22
                        | (data[position + 11] >> 1 & 0x7FL) << 15 | (data[position + 12] & 0xFFL) << 7
                        | data[position + 13] >> 1 & 0x7F;
                position += 9 + (data[position + 8] & 0xFF);
            }
            if (id == pid) {
                body.write(data, position, start + 188 - position);
            }
        }
        if (pts >= 0) {
            units.add(new Unit(pts, key, body.toByteArray()));
        }
        return units;
    }

    private static double seconds(String time) {
        var fields = time.split(":");
        return Integer.parseInt(fields[0]) * 3600 + Integer.parseInt(fields[1]) * 60 + Double.parseDouble(fields[2]);
    }

    /** The box with the name of a track, of a length that leaves less than four bytes for the name. */
    private static final Pattern SHORT_NAME = Pattern.compile("udta\\x00\\x00\\x00[\\x08-\\x0b]name", Pattern.DOTALL);

    /** {@return MP4Box's description of a file, which it writes to standard error} */
    static String describe(CaseRun run, Path file) throws IOException {
        // GPAC takes the text for a number and gives up the whole file, one by ffmpeg with such a name too
        var data = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
        Skip.when(SHORT_NAME.matcher(data).find(), "input:no-judge", "MP4Box does not read a file with a track name of less than"
                + " four bytes");
        var result = run.ask(Oracle.Tool.MP4BOX, "-info", file.toString());
        return new String(result.stdout(), StandardCharsets.UTF_8) + result.stderr();
    }

    private static String first(String text, String pattern) {
        var matcher = Pattern.compile(pattern).matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static void equal(CaseRun run, String rule, Object written, Object read) {
        TrackRules.equal(run, rule, written.toString(), read == null ? null : read.toString());
    }
}
