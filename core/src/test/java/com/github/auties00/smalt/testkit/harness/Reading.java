package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Oracle;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What ffprobe reads in a file: every field of its streams and format, every packet with the hash of its bytes, the
 * chapters, and what it warned about while reading.
 */
public final class Reading {
    /**
     * One packet of a stream. Times are in seconds, {@code NaN} where ffprobe has none.
     *
     * @param stream the index of its stream
     * @param pts its presentation time
     * @param dts its decoding time
     * @param duration its duration
     * @param size its bytes
     * @param flags ffprobe's flags: {@code K} for a key frame, {@code D} for one to discard, {@code C} for a corrupt
     * one
     * @param hash the MD5 of its bytes
     * @param skipStart the samples to discard at its start
     * @param skipEnd the samples to discard at its end
     */
    public record Packet(int stream, double pts, double dts, double duration, int size, String flags, String hash,
                         long skipStart, long skipEnd) {
        private Packet at(int stream, double pts) {
            return new Packet(stream, pts, dts, duration, size, flags, hash, skipStart, skipEnd);
        }

        private Packet later(double seconds) {
            return new Packet(stream, pts + seconds, dts + seconds, duration, size, flags, hash, skipStart, skipEnd);
        }

        private Packet from(double pts, double duration) {
            return new Packet(stream, pts, dts, duration, size, flags, hash, skipStart, skipEnd);
        }

        /** {@return whether it is a key frame} */
        public boolean key() {
            return flags.startsWith("K");
        }
    }

    private static Map<String, List<String>> layouts;

    private final Object root;
    private final List<Packet> packets;
    private final List<String> warnings;

    private Reading(Object root, List<Packet> packets, List<String> warnings) {
        this.root = root;
        this.packets = List.copyOf(packets);
        this.warnings = List.copyOf(warnings);
    }

    /**
     * Asks ffprobe about a file.
     *
     * @param run the run, which records the tool as its judge
     * @param file the file, or the playlist or manifest of a presentation
     * @param options further ffprobe options, for example {@code -f}
     * @return what it read
     */
    public static Reading of(CaseRun run, Path file, String... options) throws IOException {
        var arguments = new ArrayList<>(List.of("-v", "warning"));
        arguments.addAll(List.of(options));
        arguments.addAll(List.of("-show_program_version", "-show_streams", "-show_format", "-show_chapters",
                "-show_programs", "-show_packets", "-show_data_hash", "MD5", "-of", "json", file.toString()));
        var answer = run.ask(Oracle.Tool.FFPROBE, arguments.toArray(String[]::new));
        var root = Json.parse(new String(answer.stdout(), StandardCharsets.UTF_8));
        // a judgment of ffmpeg alone is worth rechecking with the version CI pins
        run.measure("ffprobe", String.valueOf(Json.at(root, "program_version", "version")));
        var packets = new ArrayList<Packet>();
        var bases = new LinkedHashMap<Integer, Double>();
        for (var stream : Json.list(root, "streams")) {
            bases.put((int) number(Json.at(stream, "index")), ratio(Json.at(stream, "time_base")));
        }
        for (var packet : Json.list(root, "packets")) {
            var stream = (int) number(Json.at(packet, "stream_index"));
            var base = bases.getOrDefault(stream, Double.NaN);
            var skipStart = 0L;
            var skipEnd = 0L;
            for (var side : Json.list(packet, "side_data_list")) {
                if ("Skip Samples".equals(String.valueOf(Json.at(side, "side_data_type")))) {
                    skipStart = (long) number(Json.at(side, "skip_samples"));
                    skipEnd = (long) number(Json.at(side, "discard_padding"));
                }
            }
            packets.add(new Packet(stream, number(Json.at(packet, "pts")) * base, number(Json.at(packet, "dts")) * base,
                    number(Json.at(packet, "duration")) * base, (int) number(Json.at(packet, "size")),
                    String.valueOf(Json.at(packet, "flags")), String.valueOf(Json.at(packet, "data_hash"))
                    .replaceFirst("^MD5:", ""), skipStart, skipEnd));
        }
        var reading = new Reading(root, packets, warnings(answer.stderr()));
        if ("ogg".equals(reading.format("format_name"))) {
            return reading.joined(run, file);
        }
        return String.valueOf(reading.format("format_name")).contains("mp4") && java.nio.file.Files.isRegularFile(file)
                ? reading.composed(file) : reading;
    }

    /**
     * Puts the packets of Vorbis in Ogg where they belong that ffprobe misplaces, where a long block is followed by a
     * short one. What ffmpeg decodes of each packet decides, and nothing is allowed for: a packet is moved to the end of
     * the one before it, and lasts what is decoded of it, only if that is where ffprobe itself has the next one. A hole or
     * a wrong time in the file moves what follows too, and stays.
     */
    private Reading joined(CaseRun run, Path file) throws IOException {
        var times = new ArrayList<>(packets);
        for (int index = 0, sound = 0; index < streams(); index++) {
            if (!"audio".equals(text(index, "codec_type"))) {
                continue;
            }
            var map = "0:a:" + sound++;
            if (!"vorbis".equals(text(index, "codec_name"))) {
                continue;
            }
            var stream = index;
            var places = java.util.stream.IntStream.range(0, times.size()).filter(place -> times.get(place).stream()
                    == stream).toArray();
            var rounded = tick(index) * 1.5;
            var holes = java.util.stream.IntStream.range(2, places.length).anyMatch(position -> {
                var before = times.get(places[position - 1]);
                return Math.abs(before.pts() + before.duration() - times.get(places[position]).pts()) > rounded;
            });
            if (!holes) {
                continue;
            }
            // one line for each decoded packet: the first of Vorbis gives nothing
            var decoded = new String(run.ask(Oracle.Tool.FFMPEG, "-v", "error", "-i", file.toString(), "-map", map, "-f",
                    "framecrc", "-").stdout(), StandardCharsets.UTF_8).lines().filter(line -> !line.startsWith("#"))
                    .mapToDouble(line -> Long.parseLong(line.split(",")[3].strip()) / value(stream, "sample_rate"))
                    .toArray();
            if (decoded.length != places.length - 1) {
                continue;
            }
            for (var position = 2; position + 1 < places.length; position++) {
                var start = times.get(places[position - 1]).pts() + decoded[position - 2];
                var packet = times.get(places[position]);
                if (Math.abs(packet.pts() - start) > rounded && Math.abs(times.get(places[position + 1]).pts() - start
                        - decoded[position - 1]) <= rounded) {
                    times.set(places[position], packet.from(start, decoded[position - 1]));
                }
            }
        }
        return new Reading(root, times, warnings);
    }

    /** ISO/IEC 14496-12 section 8.8.8, which ffprobe reads as if it were version 1. */
    private static final String UNSIGNED = "trun of version zero with negative offsets";

    /** Takes back what ffprobe adds to the times of a fragmented MP4 with negative composition offsets. */
    private Reading composed(Path file) throws IOException {
        var tracks = Fragments.of(file);
        var times = new ArrayList<>(packets);
        var warnings = new ArrayList<>(this.warnings);
        if (tracks.values().stream().anyMatch(Fragments.Track::unsigned)) {
            warnings.add(UNSIGNED);
        }
        for (var index = 0; index < streams(); index++) {
            var track = text(index, "id") == null ? null : tracks.get(Integer.decode(text(index, "id")));
            if (track == null || track.lead() == 0 || track.times().size() != packets(index).size()) {
                continue;
            }
            var sample = 0;
            for (var position = 0; position < times.size(); position++) {
                var packet = times.get(position);
                if (packet.stream() != index) {
                    continue;
                }
                var time = track.times().get(sample++);
                if (packet.pts() > time && packet.pts() - time <= track.lead() + tick(index)) {
                    times.set(position, packet.at(index, time));
                }
            }
        }
        var sound = stream("audio", 0);
        if (tracks.isEmpty() && sound >= 0 && "opus".equals(text(sound, "codec_name")) && StatedLength.brief(file) >= 0) {
            // ffprobe leaves out what an edit cuts before a sound where the sound is shorter than that; in fragments it reads no edit
            for (var position = 0; position < times.size(); position++) {
                var packet = times.get(position);
                if (packet.stream() == sound) {
                    times.set(position, packet.later(-StatedLength.edit(file, 48_000) / 48_000.0));
                }
            }
        }
        return new Reading(root, times, warnings);
    }

    /**
     * Returns this reading with the packets of other files: those of a presentation read from its segments instead of
     * through the manifest, before whose end ffprobe stops.
     *
     * @param parts the readings of the segments of each representation, joined
     * @return the reading, with the packets of the n-th video, or audio, stream of the parts in its n-th
     */
    public Reading timed(List<Reading> parts) {
        var times = new ArrayList<Packet>();
        var warnings = new ArrayList<>(this.warnings);
        if (parts.stream().anyMatch(part -> part.warnings.contains(UNSIGNED))) {
            warnings.add(UNSIGNED);
        }
        for (var type : List.of("video", "audio")) {
            var rank = 0;
            for (var part : parts) {
                for (var own = 0; part.stream(type, own) >= 0 && stream(type, rank) >= 0; own++, rank++) {
                    var target = stream(type, rank);
                    part.packets(part.stream(type, own)).forEach(packet -> times.add(packet.at(target, packet.pts())));
                }
            }
        }
        return new Reading(root, times, warnings);
    }

    /**
     * Returns a reading of several files that follow each other.
     *
     * @param parts the readings, which have the same streams
     * @return the first one, with the packets of all of them
     */
    public static Reading appended(List<Reading> parts) {
        return new Reading(parts.getFirst().root, parts.stream().flatMap(part -> part.packets.stream()).toList(),
                parts.stream().flatMap(part -> part.warnings.stream()).distinct().toList());
    }

    /**
     * Returns this reading with the packets of one stream only.
     *
     * @param stream the index of the stream
     * @return the reading
     */
    public Reading only(int stream) {
        return new Reading(root, packets(stream), warnings);
    }

    /**
     * Returns this reading of one stream with its packets one behind the other.
     *
     * @param start the time of the first in seconds
     * @return the reading
     */
    public Reading from(double start) {
        var times = new ArrayList<Packet>();
        var time = start;
        for (var packet : packets) {
            times.add(packet.at(packet.stream(), time));
            time += packet.duration();
        }
        return new Reading(root, times, warnings);
    }

    /**
     * Returns the time at which the first packet of a stream would start if its priming were played. ffprobe gives it
     * for most formats, and for an MP3 and a CAF counts from the priming.
     *
     * @param file the file
     * @param stream the index of the stream
     * @return the time in seconds, below zero with a priming
     */
    public double start(Path file, int stream) throws IOException {
        var first = packets(stream).getFirst();
        var rate = value(stream, "sample_rate");
        if ("caf".equals(format("format_name")) && packetTable(file) != null) {
            return first.pts() - packetTable(file)[1] / rate;
        }
        return "mp3".equals(format("format_name")) ? first.pts() - first.skipStart() / rate : first.pts();
    }

    /** {@return the samples that the gapless tag of iTunes says are played, or -1 without one} */
    public long gapless() {
        var tag = format("tags", "iTunSMPB");
        return tag == null ? -1 : Long.parseLong(tag.strip().split(" +")[3], 16);
    }

    /**
     * Returns the distinct warnings of an ffmpeg tool without the addresses and the names of the files.
     *
     * @param stderr its standard error
     * @return the lines
     */
    public static List<String> warnings(String stderr) {
        var lines = new LinkedHashSet<String>();
        for (var line : stderr.lines().toList()) {
            var text = line.replaceAll(" @ (0x)?[0-9a-fA-F]+\\]", "]").strip();
            if (!text.isEmpty() && !text.startsWith("Last message repeated")) {
                lines.add(text);
            }
        }
        return List.copyOf(lines);
    }

    /**
     * States the rule that a tool warned about nothing: one rule for each kind of warning, named by its words without
     * the numbers, so that a legitimate one can be listed without hiding the others.
     *
     * @param run the run
     * @param prefix the start of the names of the rules
     * @param warnings the warnings
     */
    public static void expectQuiet(CaseRun run, String prefix, List<String> warnings) {
        expectQuiet(run, prefix, warnings, List.of());
    }

    /**
     * States the rule of {@link #expectQuiet(CaseRun, String, List)}, but for the kinds of warnings that the tool also
     * gives for a file of its own of the same format.
     *
     * @param run the run
     * @param prefix the start of the names of the rules
     * @param warnings the warnings
     * @param control the warnings about the tool's own file
     */
    public static void expectQuiet(CaseRun run, String prefix, List<String> warnings, List<String> control) {
        run.expect(prefix + ".asked", true, "");
        var own = control.stream().map(Reading::kind).toList();
        var kinds = new LinkedHashMap<String, String>();
        for (var warning : warnings) {
            if (own.contains(kind(warning))) {
                run.measure("own-file-too." + prefix + "." + kind(warning), warning);
            } else if (!warning.contains("Guessed Channel Layout")) {
                // a rule about the channels says it better than this
                kinds.putIfAbsent(kind(warning), warning);
            }
        }
        kinds.forEach((kind, warning) -> run.expect(prefix + "." + kind, false, warning));
    }

    private static String kind(String warning) {
        var words = warning.replaceFirst("^(\\[[^\\]]*\\] *)+", "").replaceAll("[^A-Za-z ]", " ").strip()
                .toLowerCase(Locale.ROOT).split(" +");
        return String.join("-", List.of(words).subList(0, Math.min(6, words.length)));
    }

    /** {@return the warnings of ffprobe} */
    public List<String> warnings() {
        return warnings;
    }

    /** {@return the indexes of the streams of each program of a transport stream; empty for other formats} */
    public List<List<Integer>> programs() {
        return Json.list(root, "programs").stream().map(program -> Json.list(program, "streams").stream().map(stream ->
                (int) number(Json.at(stream, "index"))).toList()).toList();
    }

    /** {@return the number of streams} */
    public int streams() {
        return Json.list(root, "streams").size();
    }

    /**
     * Returns the index of a stream by its type.
     *
     * @param type {@code video}, {@code audio}, {@code subtitle} or {@code data}
     * @param rank which of them, from 0
     * @return the index, or -1
     */
    public int stream(String type, int rank) {
        for (var index = 0; index < streams(); index++) {
            if (type.equals(text(index, "codec_type")) && rank-- == 0) {
                return index;
            }
        }
        return -1;
    }

    /** {@return all fields of a stream, as ffprobe prints them} */
    public Object fields(int stream) {
        return Json.at(root, "streams", stream);
    }

    /**
     * Returns a field of a stream as text.
     *
     * @param stream the index of the stream
     * @param path the path of the field
     * @return the text, or {@code null} without the field
     */
    public String text(int stream, Object... path) {
        var value = Json.at(fields(stream), path);
        return value == null ? null : value.toString();
    }

    /** {@return a field of a stream as a number or a ratio, {@code NaN} without the field} */
    public double value(int stream, Object... path) {
        var text = text(stream, path);
        return text == null || text.equals("N/A") ? Double.NaN : ratio(text);
    }

    /**
     * Returns the side data of a stream of one kind.
     *
     * @param stream the index of the stream
     * @param type ffprobe's name, for example {@code Display Matrix}
     * @return the fields, or {@code null}
     */
    public Object sideData(int stream, String type) {
        for (var side : Json.list(fields(stream), "side_data_list")) {
            if (type.equals(String.valueOf(Json.at(side, "side_data_type")))) {
                return side;
            }
        }
        return null;
    }

    /** {@return a field of the format as text, or {@code null}} */
    public String format(Object... path) {
        var value = Json.at(Json.at(root, "format"), path);
        return value == null ? null : value.toString();
    }

    /** {@return the chapters, as ffprobe prints them} */
    public List<?> chapters() {
        return Json.list(root, "chapters");
    }

    /** {@return the length of a tick of a stream, in seconds} */
    public double tick(int stream) {
        return ratio(text(stream, "time_base"));
    }

    /** {@return the packets of a stream, in file order} */
    public List<Packet> packets(int stream) {
        return packets.stream().filter(packet -> packet.stream() == stream).toList();
    }

    /**
     * Returns the speakers of a stream in the order of its decoded channels.
     *
     * @param stream the index of the stream
     * @return ffmpeg's names, for example {@code FL}, or {@code null} for a layout without names
     */
    public List<String> speakers(int stream) throws IOException {
        var layout = text(stream, "channel_layout");
        return layout == null ? null : speakers(layout);
    }

    /**
     * Returns the speakers of a layout, as ffmpeg itself lists them.
     *
     * @param layout the name of a layout, or its speakers, for example {@code 3 channels (FL+FR+LFE)}
     * @return ffmpeg's names, or {@code null}
     */
    public static synchronized List<String> speakers(String layout) throws IOException {
        if (layouts == null) {
            layouts = new LinkedHashMap<>();
            var text = new String(Oracle.execute(Oracle.Tool.FFMPEG, java.time.Duration.ofMinutes(1), null,
                    List.of("-hide_banner", "-layouts")).stdout(), StandardCharsets.UTF_8);
            for (var line : text.lines().toList()) {
                var fields = line.strip().split(" +");
                if (fields.length == 2 && fields[1].matches("[A-Z0-9]+(\\+[A-Z0-9]+)*") && !fields[0].equals("NAME")) {
                    layouts.put(fields[0], List.of(fields[1].split("\\+")));
                }
            }
        }
        var known = layouts.get(layout);
        if (known != null) {
            return known;
        }
        var open = layout.indexOf('(');
        var names = open < 0 ? layout : layout.substring(open + 1, layout.lastIndexOf(')'));
        return names.matches("[A-Z0-9]+(\\+[A-Z0-9]+)*") ? List.of(names.split("\\+")) : null;
    }

    /**
     * What ffmpeg decodes of an audio stream.
     *
     * @param samples the samples, by channel
     * @param warnings what it warned about
     */
    public record Audio(double[][] samples, List<String> warnings) {
        /** {@return the samples of a channel} */
        public int frames() {
            return samples.length == 0 ? 0 : samples[0].length;
        }
    }

    /**
     * Decodes an audio stream with ffmpeg, in the order of the channels of {@link #speakers(int)}.
     *
     * @param run the run
     * @param file the file
     * @param stream the index of the stream
     * @param options options before the input
     * @return the samples
     */
    public Audio decode(CaseRun run, Path file, int stream, String... options) throws IOException {
        var channels = (int) value(stream, "channels");
        if ("flac".equals(text(stream, "codec_name")) && String.valueOf(text(stream, "channel_layout")).matches("\\d+ channels \\(.*")
                && options.length == 0) {
            var reference = reference(run, file, stream, channels);
            if (reference != null) {
                return reference;
            }
        }
        var arguments = new ArrayList<>(List.of("-v", "warning"));
        if ("opus".equals(text(stream, "codec_name")) && (channels <= 2 || List.of("3.0", "quad", "5.0", "5.1", "6.1",
                "7.1").contains(String.valueOf(text(stream, "channel_layout"))))) {
            // ffmpeg's own decoder is only 22 dB from the reference decoder of RFC 6716 on some sounds, libopus is it; but
            // ffmpeg puts the channels it gives in another order also where they have none (channel mapping family 255)
            arguments.addAll(List.of("-c:" + stream, "libopus"));
        }
        arguments.addAll(List.of(options));
        arguments.addAll(List.of("-i", file.toString(), "-map", "0:" + stream, "-c:a", "pcm_f64le", "-f", "f64le",
                "-"));
        var answer = run.ask(Oracle.Tool.FFMPEG, arguments.toArray(String[]::new));
        var values = ByteBuffer.wrap(answer.stdout()).order(ByteOrder.LITTLE_ENDIAN).asDoubleBuffer();
        var samples = new double[channels][values.remaining() / channels];
        for (var frame = 0; frame < samples[0].length; frame++) {
            for (var channel = 0; channel < channels; channel++) {
                samples[channel][frame] = values.get();
            }
        }
        return new Audio(samples, warnings(answer.stderr()));
    }

    /**
     * Decodes FLAC whose speakers are in an order that has no name with the reference decoder: ffmpeg 8 reads their names from
     * memory it has released and then stops, in one run of forty here and in four of ten on other machines. The packets are
     * copied into a file of FLAC, which has no names; which speaker each channel is, {@link #speakers(int)} says from the file
     * itself, so a wrong order in it is still found.
     */
    private static Audio reference(CaseRun run, Path file, int stream, int channels) throws IOException {
        var bare = Files.createTempFile(com.github.auties00.smalt.testkit.Scratch.directory("reading"), "bare", ".flac");
        try {
            var copied = run.ask(Oracle.Tool.FFMPEG, "-v", "warning", "-i", file.toString(), "-map", "0:" + stream, "-c", "copy",
                    "-f", "flac", "-");
            Files.write(bare, copied.stdout());
            var bits = Integer.parseInt(new String(run.judge(Oracle.Tool.METAFLAC, "--show-bps", bare.toString()),
                    StandardCharsets.UTF_8).strip());
            if (bits % 8 != 0) {
                // the decoder puts such samples into whole bytes in a way of its own
                return null;
            }
            var width = bits / 8;
            var bytes = run.judge(Oracle.Tool.FLAC, "-d", "-s", "-c", "--force-raw-format", "--endian=little", "--sign=signed",
                    bare.toString());
            var samples = new double[channels][bytes.length / width / channels];
            for (var index = 0; index < samples[0].length * channels; index++) {
                // the highest byte has the sign
                var value = (int) bytes[index * width + width - 1];
                for (var at = width - 2; at >= 0; at--) {
                    value = value << 8 | bytes[index * width + at] & 0xFF;
                }
                samples[index % channels][index / channels] = value / (double) (1L << 8 * width - 1);
            }
            return new Audio(samples, warnings(copied.stderr()));
        } finally {
            Files.deleteIfExists(bare);
        }
    }

    /**
     * Returns the hashes of the pictures ffmpeg decodes of a video stream, one for each frame, without its times.
     *
     * @param run the run
     * @param file the file
     * @param stream the index of the stream, or -1 for the first video stream
     * @param options options before the input
     * @return the hashes, then the warnings
     */
    public static List<List<String>> pictures(CaseRun run, Path file, int stream, String... options)
            throws IOException {
        var arguments = new ArrayList<>(List.of("-v", "warning", "-noautorotate"));
        arguments.addAll(List.of(options));
        arguments.addAll(List.of("-i", file.toString(), "-map", stream < 0 ? "0:v:0" : "0:" + stream, "-fps_mode",
                "passthrough", "-f", "framemd5", "-"));
        var answer = run.ask(Oracle.Tool.FFMPEG, arguments.toArray(String[]::new));
        var hashes = new ArrayList<String>();
        for (var line : new String(answer.stdout(), StandardCharsets.UTF_8).lines().toList()) {
            if (!line.startsWith("#")) {
                hashes.add(line.substring(line.lastIndexOf(',') + 1).strip());
            }
        }
        return List.of(hashes, warnings(answer.stderr()));
    }

    /**
     * Returns the samples of a decode that a player presents. ffmpeg leaves out the priming of an encoder in some
     * containers and plays it before time zero in others; what the file says about it is read from the file, never
     * from the length of the decode, so a wrong value shows as a delay or a wrong length.
     *
     * @param file the file
     * @param stream the index of the stream
     * @param decoded the samples, by channel
     * @param frames how many samples a player should present
     * @return the samples between the priming and the padding the file declares, or all of them where it has none or
     *         ffmpeg has left them out already
     */
    public double[][] presented(Path file, int stream, double[][] decoded, int frames) throws IOException {
        var packets = packets(stream);
        if (packets.isEmpty() || decoded[0].length == frames || frames == 0 && "opus".equals(text(stream,
                "codec_name")) && String.valueOf(format("format_name")).matches("ogg|.*webm.*")) {
            // the decoder of Opus leaves out the priming that its head says
            return decoded;
        }
        if ("ogg".equals(format("format_name")) && "vorbis".equals(text(stream, "codec_name"))) {
            // ffmpeg gives the first packet a duration, which has none (Vorbis I section 4.3.8), and so ends as many
            // samples before the last granule position, in its own files too
            var lost = (int) Math.round(packets.getFirst().duration() * value(stream, "sample_rate"));
            if (decoded[0].length + lost != frames) {
                // or plays the last block whole, where the end falls before what it takes for the start of it: the last
                // granule position is the duration
                var end = (int) Math.round(value(stream, "duration") * value(stream, "sample_rate"));
                return end > 0 && end < decoded[0].length ? cut(decoded, 0, end) : decoded;
            }
            var whole = new double[decoded.length][frames];
            for (var channel = 0; channel < whole.length; channel++) {
                System.arraycopy(decoded[channel], 0, whole[channel], 0, decoded[channel].length);
            }
            return whole;
        }
        if (String.valueOf(format("format_name")).contains("mp4")) {
            // ffmpeg starts at the edit list to the sample and ends at a packet: the duration of the track is the
            // edit's but for Opus, whose decoder leaves the priming of its head out by itself
            var start = packets.getFirst().pts() < 0 && packets.getFirst().skipStart() == 0 && !"opus".equals(text(
                    stream, "codec_name")) ? Math.round(
                    -packets.getFirst().pts() * value(stream, "sample_rate")) : 0;
            // where no edit leaves the priming out, as in fragments, the duration counts it too
            var counted = "opus".equals(text(stream, "codec_name")) && value(stream, "start_time") < 0 ? Math.round(
                    -value(stream, "start_time") * value(stream, "sample_rate")) : 0;
            // so it does behind an empty edit at the start: what the file itself says decides
            var stated = "opus".equals(text(stream, "codec_name")) && stream("audio", 1) < 0 ? StatedLength.of(file,
                    "mp4/opus", (int) value(stream, "sample_rate")) : StatedLength.UNKNOWN;
            var end = stated >= 0 ? stated : start + Math.round(value(stream, "duration") * value(stream, "sample_rate"))
                    - counted;
            return start >= end ? decoded : cut(decoded, (int) start, (int) Math.min(end, decoded[0].length));
        }
        long priming;
        long padding = 0;
        if ("caf".equals(format("format_name"))) {
            var table = packetTable(file);
            if (table == null) {
                return decoded;
            }
            // the valid frames, the priming and the remainder: ffmpeg cuts some decodes by them itself
            if (decoded[0].length == table[0]) {
                return decoded;
            }
            priming = table[1];
            padding = decoded[0].length == table[0] + table[1] ? 0 : table[2];
        } else {
            // the field in samples where there is one, since the times of Matroska are milliseconds
            var field = value(stream, "initial_padding");
            priming = field > 0 ? (long) field
                    : Math.round(-packets.getFirst().pts() * value(stream, "sample_rate"));
        }
        if (priming <= 0 && padding == 0 || packets.getFirst().skipStart() > 0
                || decoded[0].length < priming + frames + padding) {
            return decoded;
        }
        return cut(decoded, (int) priming, (int) (decoded[0].length - padding));
    }

    private static double[][] cut(double[][] planes, int start, int end) {
        return java.util.Arrays.stream(planes).map(plane -> java.util.Arrays.copyOfRange(plane, start, end))
                .toArray(double[][]::new);
    }

    /**
     * {@return the valid, the priming and the remainder frames of the packet table chunk of a CAF, or {@code null}}
     */
    private static long[] packetTable(Path file) throws IOException {
        var data = ByteBuffer.wrap(java.nio.file.Files.readAllBytes(file));
        for (var position = 8; position + 12 <= data.capacity(); ) {
            var size = data.getLong(position + 4);
            // 'pakt': the packets, the valid frames, the priming and the remainder frames
            if (data.getInt(position) == 0x70616B74) {
                return new long[]{data.getLong(position + 12 + 8), data.getInt(position + 12 + 16),
                        data.getInt(position + 12 + 20)};
            }
            if (size < 0) {
                return null;
            }
            position += (int) (12 + size);
        }
        return null;
    }

    private static double number(Object value) {
        return value == null || value.toString().equals("N/A") ? Double.NaN : Double.parseDouble(value.toString());
    }

    private static double ratio(Object value) {
        if (value == null) {
            return Double.NaN;
        }
        var fields = value.toString().split("[/:]");
        return fields.length == 1 ? Double.parseDouble(fields[0])
                : Double.parseDouble(fields[0]) / Double.parseDouble(fields[1]);
    }
}
