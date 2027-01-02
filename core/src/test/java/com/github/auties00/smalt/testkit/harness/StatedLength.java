package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.TrackKind;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * How many samples of its first sound a file itself says are to be played, read from its bytes without Smalt and without
 * ffmpeg, which leaves the end of several formats in.
 */
final class StatedLength {
    /** The file says nothing exact, or says it in a way that is not read here. */
    static final long UNKNOWN = -1;

    /** The file may well say it, in a way that is not read here: what asked for it was not judged, which has to be said. */
    static final long UNREAD = -2;

    private static final Pattern TAG = Pattern.compile("DURATION.{2,12}?(\\d\\d):(\\d\\d):(\\d\\d\\.\\d{9})", Pattern.DOTALL);

    private StatedLength() {
        throw new AssertionError();
    }

    /**
     * Reads the length.
     *
     * @param file the file
     * @param format the container and the codec, as the rows of {@link Samples} name them
     * @param rate the rate the samples are counted at
     * @return the samples of a channel, {@link #UNKNOWN} or {@link #UNREAD}
     */
    static long of(Path file, String format, int rate) throws IOException {
        if (!List.of("ogg/vorbis", "ogg/opus", "mpegts/opus").contains(format) && !format.startsWith("mp4/")
                && !format.startsWith("caf/")) {
            return UNKNOWN;
        }
        var data = Files.readAllBytes(file);
        return switch (format.substring(0, format.indexOf('/'))) {
            case "ogg" -> ogg(data, format.endsWith("/opus"));
            case "mpegts" -> transport(data);
            case "caf" -> caf(ByteBuffer.wrap(data), rate);
            default -> new Movie(ByteBuffer.wrap(data)).samples(rate);
        };
    }

    /**
     * Reads the length a file gives only roughly: the edit of an MP4 file in ticks of the movie, the duration of the track
     * or of the segment of a Matroska file. A reader that ends there is recognized by it (BUGS.md H156, H157).
     *
     * @param file the file
     * @param format the container and the codec, as the rows of {@link Samples} name them
     * @param rate the rate the samples are counted at
     * @return the nearest sample, or {@link #UNKNOWN}
     */
    static long rounded(Path file, String format, int rate) throws IOException {
        if (format.startsWith("mp4/")) {
            var movie = new Movie(ByteBuffer.wrap(Files.readAllBytes(file)));
            return movie.sound().filter(track -> track.edits == 1 && track.duration > 0 && movie.movie > 0).map(track ->
                    Math.round((double) track.duration * rate / movie.movie)).orElse(UNKNOWN);
        }
        if (format.startsWith("matroska/") || format.startsWith("webm/")) {
            // the text of the tag DURATION, as ffmpeg and mkvmerge write one for each track, in their order
            var tag = TAG.matcher(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1));
            var found = true;
            for (var before = rank(file, 0); found && before >= 0; before--) {
                found = tag.find();
            }
            return found ? length(tag, rate) : UNKNOWN;
        }
        return UNKNOWN;
    }

    /**
     * Tells whether the first packet of AAC has the Kaiser-Bessel window. The window that a stream begins with is the one
     * that its first packet ends with (ISO/IEC 14496-3 section 4.6.11.3.2), and ffmpeg begins with a sine.
     *
     * @param file the file
     * @return whether window_shape is 1 there
     */
    static boolean kaiser(Path file) throws IOException {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            var sound = demuxer.tracks().stream().filter(track -> track.kind() == TrackKind.AUDIO).findFirst().orElseThrow();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                if (packet.trackId() != sound.id()) {
                    continue;
                }
                var bytes = packet.data();
                var bits = new BigInteger(1, bytes);
                var length = 8 * bytes.length;
                var at = 0;
                // a fill element may come first
                while (bits(bits, length, at, 3) == 6) {
                    var count = bits(bits, length, at + 3, 4);
                    at += 7;
                    if (count == 15) {
                        count += bits(bits, length, at, 8) - 1;
                        at += 8;
                    }
                    at += 8 * count;
                }
                // a single channel has its gain before the window, a pair says that both have one window
                return switch (bits(bits, length, at, 3)) {
                    case 0 -> bits(bits, length, at + 18, 1) == 1;
                    case 1 -> bits(bits, length, at + 7, 1) == 1 ? bits(bits, length, at + 11, 1) == 1
                            : bits(bits, length, at + 19, 1) == 1;
                    default -> false;
                };
            }
            return false;
        } catch (MediaException | InterruptedException refused) {
            return false;
        }
    }

    private static int bits(BigInteger data, int length, int at, int count) {
        return at + count > length ? -1 : data.shiftRight(length - at - count).intValue() & (1 << count) - 1;
    }

    /** How many tracks a file has before its first sound. */
    /** The length of the text of the tag of a later sound of a Matroska file, or {@link #UNKNOWN}. */
    static long rounded(Path file, int sound, int rate) throws IOException {
        var tag = TAG.matcher(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1));
        var found = true;
        for (var before = rank(file, sound); found && before >= 0; before--) {
            found = tag.find();
        }
        return found ? length(tag, rate) : UNKNOWN;
    }

    private static long length(java.util.regex.Matcher tag, int rate) {
        return new BigDecimal(tag.group(3)).add(BigDecimal.valueOf(Integer.parseInt(tag.group(1)) * 3600L + Integer.parseInt(
                tag.group(2)) * 60L)).multiply(BigDecimal.valueOf(rate)).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    private static int rank(Path file, int sound) throws IOException {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            var kinds = demuxer.tracks().stream().map(track -> track.kind() == TrackKind.AUDIO).toList();
            return Math.max(0, java.util.stream.IntStream.range(0, kinds.size()).filter(kinds::get).skip(sound).findFirst()
                    .orElse(0));
        } catch (MediaException | InterruptedException refused) {
            return 0;
        }
    }

    /**
     * Reads what the edit of an MP4 file leaves out at the start of its first sound, where ffmpeg misreads it: it takes
     * the ticks of the edit for samples ({@code skip_samples} is 23220 for 1024 samples and a clock of a million ticks),
     * which only a clock of the sampling rate makes right. In a fragmented file it leaves the edit out ("advanced_editlist
     * does not work with fragmented MP4"), and of AC-3 and E-AC-3 nothing else tells it what to skip.
     *
     * @param file the file
     * @param rate the rate the samples are counted at
     * @param mp3 whether the sound is MP3, of which fragments tell ffmpeg no more than of AC-3
     * @return the samples, 0 where ffmpeg can be left to read the edit
     */
    static int misread(Path file, int rate, boolean mp3) throws IOException {
        var data = Files.readAllBytes(file);
        if (!starts(data, 4, "ftyp")) {
            return 0;
        }
        return new Movie(ByteBuffer.wrap(data)).sound().filter(track -> track.edits == 1 && track.start > 0
                && track.scale > 0 && (track.scale != rate || holds(data, "moof") && (mp3 || holds(data, "dac3") || holds(data,
                "dec3")))).map(track -> (int) Math.round((double) track.start * rate
                / track.scale))
                .orElse(0);
    }

    /**
     * Reads what the one edit of an MP4 file leaves out at the start of its first sound.
     *
     * @param file the file
     * @param rate the rate the samples are counted at
     * @return the samples, 0 if the file has no such edit
     */
    static int edit(Path file, int rate) throws IOException {
        var data = Files.readAllBytes(file);
        if (!starts(data, 4, "ftyp")) {
            return 0;
        }
        return new Movie(ByteBuffer.wrap(data)).sound().filter(track -> track.edits == 1 && track.start > 0
                && track.scale > 0).map(track -> (int) Math.round((double) track.start * rate / track.scale)).orElse(0);
    }

    /** {@return the samples at the start of its first sound that an MP4 file leaves out, by its edit or by the codec's own word} */
    static long before(Path file, int rate) throws IOException {
        return new Movie(ByteBuffer.wrap(Files.readAllBytes(file))).sound().filter(track -> track.scale > 0).map(track ->
                scaled(Math.max(0, track.edits == 0 ? track.skip : track.start), rate, track.scale)).orElse(0L);
    }

    /**
     * Reads how long an MP4 file waits before the first sound: the empty edit before the one that is played.
     *
     * @param file the file
     * @return the seconds, 0 if the sound begins at once, or {@link Double#NaN} where the file has no edit that is played
     */
    static double late(Path file) throws IOException {
        var data = Files.readAllBytes(file);
        if (!starts(data, 4, "ftyp")) {
            return Double.NaN;
        }
        var movie = new Movie(ByteBuffer.wrap(data));
        return movie.sound().filter(track -> track.edits == 1 && movie.movie > 0).map(track -> (double) track.empty
                / movie.movie).orElse(Double.NaN);
    }

    /**
     * Reads the clock that the edits of an MP4 file count in, to which the start of a late track is rounded.
     *
     * @param file the file
     * @return the seconds of a tick, 0 where the file is no MP4 file
     */
    static double movieTick(Path file) throws IOException {
        var data = Files.readAllBytes(file);
        if (!starts(data, 4, "ftyp")) {
            return 0;
        }
        var movie = new Movie(ByteBuffer.wrap(data));
        return movie.movie > 0 ? 1.0 / movie.movie : 0;
    }

    /**
     * Reads the delay of the codec that a Matroska file states for its first sound, which a player takes off the start
     * (RFC 9559 section 5.1.4.1.25).
     *
     * @param file the file
     * @param rate the rate the samples are counted at
     * @return the samples, 0 where the file states none
     */
    static int delay(Path file, int rate) throws IOException {
        var nanos = delay(ByteBuffer.wrap(Files.readAllBytes(file)), 0, (int) Files.size(file));
        return nanos <= 0 ? 0 : (int) Math.round(nanos * (double) rate / 1e9);
    }

    private static boolean holds(byte[] data, String type) {
        return new String(data, StandardCharsets.ISO_8859_1).contains(type);
    }

    /**
     * Reads where the last block of a Matroska file with one track ends, if its duration is all that says so. One rule
     * gives the end of every such file: all samples of all packets, less the delay of the codec, less
     * <ol>
     * <li>the DiscardPadding of the last block where it has one, which is exact, and nothing else: a duration beside it
     * is that of the block without the padding, and says the same once more (H153, H166);
     * <li>else what the packet holds beyond the duration of the last block, where that is more than a tick of the file:
     * both the time and the duration are rounded to one (H165, where the coder states too short an end);
     * <li>else nothing. The length of the segment, a DURATION tag and a duration that differs by a tick or less are
     * rounded and cut nothing (H156).
     * </ol>
     *
     * @param file the file
     * @param rate the rate the samples are counted at
     * @param all the samples of all packets without the delay
     * @return the end in the second case and the samples of a tick, the most it may be off, or nothing in the others
     */
    static Optional<long[]> last(Path file, int rate, long all) throws IOException {
        var data = ByteBuffer.wrap(Files.readAllBytes(file));
        var blocks = new Ending();
        blocks.read(data, 0, data.capacity());
        if (blocks.several || blocks.duration < 0 || blocks.padding != 0) {
            return Optional.empty();
        }
        var samples = Math.round((blocks.time + blocks.duration) * (double) blocks.scale * rate / 1e9) - delay(file, rate);
        var most = (long) Math.ceil(blocks.scale * (double) rate / 1e9);
        return all - samples > most ? Optional.of(new long[]{samples, most}) : Optional.empty();
    }

    /**
     * Returns whether a sound ends where the padding of its last block is taken off twice: that block has a DiscardPadding,
     * and a duration from which it is taken off already. The end is then the time of the block and what the padding leaves
     * of the duration, less the delay of the codec, to the sample; at a rate that is no multiple of 1000 the time of the
     * block is rounded to one.
     *
     * @param file the file
     * @param rate the rate the samples are counted at
     * @param frames the samples that are played
     * @param begins where the last packet begins by the length of those before it, which holds instead of the time of the
     *     block where that is no more than its tick away, or -1 for a codec without a fixed length
     * @return whether they end there
     */
    static boolean twice(Path file, int rate, long frames, long begins) throws IOException {
        var blocks = ending(file);
        if (blocks.several || blocks.duration < 0 || blocks.padding <= 0) {
            return false;
        }
        var time = Math.round(blocks.time * (double) blocks.scale * rate / 1e9);
        var fixed = begins >= 0 && Math.abs(begins - time) <= Math.ceil(blocks.scale * (double) rate / 1e9);
        var end = (fixed ? begins : time) + Math.max(0, Math.round((blocks.duration
                * (double) blocks.scale - blocks.padding) * rate / 1e9)) - delay(file, rate);
        return Math.abs(end - frames) <= (fixed || rate % 1000 == 0 ? 0 : 1);
    }

    /**
     * Returns whether the packets of the first sound of an MP4 file differ in how long they are, as the times of Matroska
     * make them that are written as they come (H173).
     */
    static boolean uneven(Path file) throws IOException {
        return new Movie(ByteBuffer.wrap(Files.readAllBytes(file))).sound().map(Movie.Track::uneven).orElse(false);
    }

    /**
     * Returns how many blocks of a Matroska file have a DiscardPadding though another one follows: each cuts the sound
     * in the middle (H23).
     */
    static int cuts(Path file) throws IOException {
        return ending(file).cuts;
    }

    /** Returns a Matroska file whose DiscardPaddings say nothing, but for that of the last block. */
    static byte[] uncut(Path file) throws IOException {
        var data = Files.readAllBytes(file);
        var found = ending(file);
        var last = found.padding == 0 ? -1 : found.paddings.keySet().stream().mapToInt(Integer::intValue).max().orElse(-1);
        found.paddings.forEach((at, width) -> {
            if (at != last) {
                Arrays.fill(data, at, at + width, (byte) 0);
            }
        });
        return data;
    }

    /**
     * Reads the length of a sound of Opus that ffmpeg misreads because it is so short: one packet of a Matroska file
     * with a DiscardPadding, where ffmpeg plays the delay of the codec too, or an MP4 file whose edit is no longer than
     * what it leaves out at the start, of which ffmpeg plays nothing and puts the packet at zero. GPAC plays such an MP4
     * file as it says (1, 311 and 312 samples).
     *
     * @param file the file, whose first sound is Opus
     * @return the samples at 48000 Hz, or {@link #UNKNOWN} for a file that ffmpeg reads right
     */
    static long brief(Path file) throws IOException {
        var data = Files.readAllBytes(file);
        if (starts(data, 4, "ftyp")) {
            var movie = new Movie(ByteBuffer.wrap(data));
            var samples = movie.samples(48_000);
            return samples > 0 && samples <= edit(file, 48_000) ? samples : UNKNOWN;
        }
        if (data.length < 4 || (data[0] & 0xFF) != 0x1A || (data[1] & 0xFF) != 0x45) {
            return UNKNOWN;
        }
        var blocks = ending(file);
        var only = blocks.tracks.get(blocks.sound);
        if (only == null || only[0] != 1 || only[1] < 0 || only[2] <= 0) {
            return UNKNOWN;
        }
        // the table of contents of RFC 6716 section 3.1, in samples
        var toc = (int) only[1] & 0xFF;
        var kind = toc >> 3;
        var frame = kind < 12 ? new int[]{480, 960, 1920, 2880}[kind & 3] : kind < 16 ? 480 << (kind & 1) : 120 << (kind & 3);
        var count = (toc & 3) == 0 ? 1 : (toc & 3) < 3 ? 2 : (int) only[1] >> 8 & 63;
        return Math.max(0, (long) frame * count - delay(file, 48_000) - Math.round(only[2] * 48_000 / 1e9));
    }

    /**
     * Returns where the last block of a track of a Matroska file ends by its own duration, to the sample if the clock of
     * the file is as fine, or {@link #UNKNOWN} where it has none.
     */
    static long lasting(Path file, long track, int rate) throws IOException {
        var blocks = ending(file);
        var own = blocks.tracks.get(track);
        return own == null || own[3] < 0 ? UNKNOWN : Math.round(own[3] * (double) blocks.scale * rate / 1e9);
    }

    /** Whether the last block of a Matroska file has a DiscardPadding. */
    static boolean pads(Path file) throws IOException {
        return ending(file).padding != 0;
    }

    /** Returns the delay and the padding of the LAME tag that Smalt writes into an MP3 file, or nothing without one. */
    static Optional<int[]> tag(Path file) throws IOException {
        var data = Files.readAllBytes(file);
        for (var at = 0; at + 24 <= Math.min(data.length, 1 << 16); at++) {
            if (starts(data, at, "LAMESmalt")) {
                var both = (data[at + 21] & 0xFF) << 16 | (data[at + 22] & 0xFF) << 8 | data[at + 23] & 0xFF;
                return Optional.of(new int[]{both >> 12, both & 0xFFF});
            }
        }
        return Optional.empty();
    }

    private static Ending ending(Path file) throws IOException {
        var data = ByteBuffer.wrap(Files.readAllBytes(file));
        var blocks = new Ending();
        blocks.read(data, 0, data.capacity());
        return blocks;
    }

    /** Returns how long an MP4 file states that it lasts, in microseconds, or -1. */
    static long movie(Path file) throws IOException {
        var data = ByteBuffer.wrap(Files.readAllBytes(file));
        for (int at = 0, end = data.capacity(); at + 8 <= end; ) {
            var size = Integer.toUnsignedLong(data.getInt(at));
            var type = data.getInt(at + 4);
            var head = size == 1 && at + 16 <= end ? 16 : 8;
            size = head == 16 ? data.getLong(at + 8) : size == 0 ? end - at : size;
            if (type == 0x6D766864 && at + head + 32 <= end) {
                var wide = data.get(at + head) == 1;
                var scale = Integer.toUnsignedLong(data.getInt(at + head + (wide ? 20 : 12)));
                var ticks = wide ? data.getLong(at + head + 24) : Integer.toUnsignedLong(data.getInt(at + head + 16));
                return scale == 0 ? -1 : Math.round(ticks * 1e6 / scale);
            }
            // its header lies in the box of the movie
            at = type == 0x6D6F6F76 ? at + head : size < head || at + size > end ? end : (int) (at + size);
        }
        return -1;
    }

    /** Returns whether a Matroska file states how long it lasts. */
    static boolean lasts(Path file) throws IOException {
        return ending(file).lasts > 0;
    }

    /**
     * Returns the packets of a CAF file as a file of their own, for a sound that no other tool reads in a CAF: they lie
     * one behind the other in its data chunk.
     *
     * @param file the file
     * @param magic what stands before the packets in a file of the codec
     * @return the bytes
     */
    static byte[] bare(Path file, String magic) throws IOException {
        var data = ByteBuffer.wrap(Files.readAllBytes(file));
        for (var at = 8; at + 16 <= data.capacity(); ) {
            var size = data.getLong(at + 4);
            var to = size < 0 || at + 12 + size > data.capacity() ? data.capacity() : (int) (at + 12 + size);
            if (data.getInt(at) == 0x64617461) {
                var out = new ByteArrayOutputStream();
                out.writeBytes(magic.getBytes(StandardCharsets.US_ASCII));
                // the chunk starts with a count of its edits
                out.write(data.array(), at + 16, to - at - 16);
                return out.toByteArray();
            }
            at = to;
        }
        throw new IOException("no data chunk: " + file);
    }

    /** What the last block of a Matroska file says of its end. */
    private static final class Ending {
        private long scale = 1_000_000;
        private double lasts;
        private long cluster;
        private long time;
        private long duration = -1;
        private long padding;
        private int track = -1;
        private int last = -1;
        private boolean foreign;
        private long starts;
        private boolean several;
        /** The number of the first track of sound, and of each track how many blocks it has, the start and the padding. */
        private long sound = -1;
        private long number;
        private boolean heard;
        private final Map<Long, long[]> tracks = new HashMap<>();
        private int cuts;
        /** Where the values of the DiscardPaddings lie, and how long each is. */
        private final Map<Integer, Integer> paddings = new HashMap<>();

        void read(ByteBuffer data, int from, int to) {
            for (var at = from; at < to; ) {
                var width = Integer.numberOfLeadingZeros(data.get(at) & 0xFF) - 23;
                var id = number(data, at, width);
                at += width;
                width = Integer.numberOfLeadingZeros(data.get(at) & 0xFF) - 23;
                var size = number(data, at, width) & (1L << 7 * width) - 1;
                var unknown = size == (1L << 7 * width) - 1;
                at += width;
                var next = unknown || at + size > to ? to : (int) (at + size);
                if (id == 0x18538067 || id == 0x1549A966 || id == 0x1F43B675 || id == 0xA0) {
                    read(data, at, next);
                } else if (id == 0x2AD7B1) {
                    scale = number(data, at, next - at);
                } else if (id == 0x4489) {
                    lasts = next - at == 4 ? data.getFloat(at) : next - at == 8 ? data.getDouble(at) : 0;
                } else if (id == 0xE7) {
                    cluster = number(data, at, next - at);
                } else if (id == 0xA1 || id == 0xA3) {
                    // where the file says which track is the sound, the end is that of its last block, not of the file's
                    foreign = sound >= 0 && (data.get(at) & 0x7F) != sound;
                    track = data.get(at);
                    starts = cluster + data.getShort(at + 1);
                    if (!foreign) {
                        cuts += padding > 0 ? 1 : 0;
                        duration = -1;
                        padding = 0;
                        time = cluster + data.getShort(at + 1);
                        several |= last >= 0 && last != track;
                        last = track;
                    }
                    // behind the head of a block without lacing the packet starts
                    var own = tracks.computeIfAbsent((long) track & 0x7F, _ -> new long[]{0, -1, 0, -1});
                    own[0]++;
                    own[1] = (data.get(at + 3) & 6) == 0 && at + 4 < next ? data.get(at + 4) & 0xFF
                            | (at + 5 < next ? data.get(at + 5) & 0xFF : 0) << 8 : -1;
                    own[2] = 0;
                    own[3] = -1;
                } else if (id == 0x9B) {
                    var lasts = number(data, at, next - at);
                    duration = foreign ? duration : lasts;
                    if (tracks.containsKey((long) track & 0x7F)) {
                        tracks.get((long) track & 0x7F)[3] = starts + lasts;
                    }
                } else if (id == 0x75A2) {
                    // signed, in as few bytes as it takes
                    paddings.put(at, next - at);
                    var cut = number(data, at, next - at) << 64 - 8 * (next - at) >> 64 - 8 * (next - at);
                    padding = foreign ? padding : cut;
                    if (tracks.containsKey((long) track & 0x7F)) {
                        tracks.get((long) track & 0x7F)[2] = cut;
                    }
                } else if (id == 0x1654AE6B) {
                    read(data, at, next);
                } else if (id == 0xAE) {
                    heard = false;
                    read(data, at, next);
                    sound = heard && sound < 0 ? number : sound;
                } else if (id == 0xD7) {
                    number = number(data, at, next - at);
                } else if (id == 0x83) {
                    heard = number(data, at, next - at) == 2;
                }
                at = next;
            }
        }
    }

    /** Returns the delay of the first sound in nanoseconds, or -1 where there is no sound between two places. */
    private static long delay(ByteBuffer data, int from, int to) {
        for (var at = from; at < to; ) {
            var width = Integer.numberOfLeadingZeros(data.get(at) & 0xFF) - 23;
            var id = number(data, at, width);
            at += width;
            width = Integer.numberOfLeadingZeros(data.get(at) & 0xFF) - 23;
            var size = number(data, at, width) & (1L << 7 * width) - 1;
            var unknown = size == (1L << 7 * width) - 1;
            at += width;
            var end = unknown || at + size > to ? to : (int) (at + size);
            if (id == 0x18538067 || id == 0x1654AE6B) {
                var found = delay(data, at, end);
                if (found >= 0) {
                    return found;
                }
            } else if (id == 0xAE) {
                var values = new HashMap<Long, Long>();
                for (var in = at; in < end; ) {
                    var wide = Integer.numberOfLeadingZeros(data.get(in) & 0xFF) - 23;
                    var name = number(data, in, wide);
                    in += wide;
                    wide = Integer.numberOfLeadingZeros(data.get(in) & 0xFF) - 23;
                    var length = (int) (number(data, in, wide) & (1L << 7 * wide) - 1);
                    in += wide;
                    values.put(name, length > 8 ? 0 : number(data, in, length));
                    in += length;
                }
                if (values.getOrDefault(0x83L, 0L) == 2) {
                    return values.getOrDefault(0x56AAL, 0L);
                }
            }
            at = end;
        }
        return -1;
    }

    private static long number(ByteBuffer data, int at, int width) {
        var value = 0L;
        for (var i = 0; i < width; i++) {
            value = value << 8 | data.get(at + i) & 0xFF;
        }
        return value;
    }

    // Ogg: the granule position of the last page is the end, which may lie before that of its last packet (Vorbis I
    // section A.2, RFC 7845 section 4.4). A stream that does not start at zero is left alone.

    private static long ogg(byte[] data, boolean opus) {
        var file = ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        var mark = opus ? "OpusHead" : "\1vorbis";
        Integer serial = null;
        var packets = new ArrayList<byte[]>();
        var open = new ByteArrayOutputStream();
        var last = UNKNOWN;
        var first = UNKNOWN;
        var until = 0;
        for (var at = 0; at + 27 <= data.length; ) {
            if (!starts(data, at, "OggS")) {
                return UNREAD;
            }
            var lacing = data[at + 26] & 0xFF;
            var body = at + 27 + lacing;
            if (serial == null && starts(data, body, mark)) {
                serial = file.getInt(at + 14);
            }
            var mine = serial != null && serial == file.getInt(at + 14);
            for (var i = 0; i < lacing; i++) {
                // the last page may be cut off
                var size = Math.min(data[at + 27 + i] & 0xFF, Math.max(0, data.length - body));
                if (mine) {
                    open.write(data, body, size);
                    if (size < 255) {
                        packets.add(open.toByteArray());
                        open.reset();
                    }
                }
                body += size;
            }
            var granule = file.getLong(at + 6);
            // a last page that is cut off has lost its last packets, and its time is theirs
            if (mine && granule > 0 && (body < data.length || last < 0 || !cut(data, at))) {
                last = granule;
                if (first < 0) {
                    first = granule;
                    until = packets.size();
                }
            }
            at = body;
        }
        if (last < 0) {
            return UNKNOWN;
        }
        var coded = 0L;
        if (opus) {
            for (var packet : packets.subList(2, until)) {
                coded += opus(packet, 0);
            }
        } else {
            var blocks = new Blocks(packets.get(0), packets.get(2));
            for (var i = 4; i < until; i++) {
                coded += (blocks.of(packets.get(i - 1)) + blocks.of(packets.get(i))) / 4;
            }
        }
        if (coded < first) {
            return UNREAD;
        }
        return opus ? last - (packets.getFirst()[10] & 0xFF | (packets.getFirst()[11] & 0xFF) << 8) : last;
    }

    /** {@return whether a page of Ogg states more bytes than the file has} */
    private static boolean cut(byte[] data, int at) {
        var end = at + 27 + (data[at + 26] & 0xFF);
        for (var index = at + 27; index < at + 27 + (data[at + 26] & 0xFF) && index < data.length; index++) {
            end += data[index] & 0xFF;
        }
        return end > data.length;
    }

    /** The sizes of the blocks of Vorbis, which the number of the mode of a packet tells (Vorbis I section 4.2.4). */
    private static final class Blocks {
        private final int small;
        private final int large;
        private final List<Boolean> modes = new ArrayList<>();

        private Blocks(byte[] identification, byte[] setup) {
            small = 1 << (identification[28] & 15);
            large = 1 << (identification[28] >> 4 & 15);
            // the modes are the last of the header, 41 bits each: a flag, two numbers that are zero, and a mapping
            var end = setup.length * 8 - 1;
            while (!bit(setup, end)) {
                end--;
            }
            while (true) {
                end -= 41;
                if (bits(setup, end + 1, 16) != 0 || bits(setup, end + 17, 16) != 0) {
                    throw new IllegalStateException("the modes of a Vorbis header are not found");
                }
                modes.addFirst(bit(setup, end));
                if (bits(setup, end - 6, 6) + 1 == modes.size() && bits(setup, end - 40, 16) + bits(setup, end - 24, 16)
                        != 0) {
                    return;
                }
            }
        }

        private int of(byte[] packet) {
            return modes.get(bits(packet, 1, 32 - Integer.numberOfLeadingZeros(modes.size() - 1))) ? large : small;
        }

        private static boolean bit(byte[] data, int at) {
            return (data[at / 8] >> at % 8 & 1) != 0;
        }

        private static int bits(byte[] data, int at, int count) {
            var value = 0;
            for (var i = 0; i < count; i++) {
                value |= bit(data, at + i) ? 1 << i : 0;
            }
            return value;
        }
    }

    /** Returns the samples at 48 kHz of a packet of Opus (RFC 6716 section 3.1). */
    private static int opus(byte[] data, int at) {
        var kind = (data[at] & 0xFF) >> 3;
        var frame = kind < 12 ? new int[]{480, 960, 1920, 2880}[kind & 3] : kind < 16 ? 480 << (kind & 1)
                : 120 << (kind & 3);
        return frame * switch (data[at] & 3) {
            case 0 -> 1;
            case 3 -> data[at + 1] & 0x3F;
            default -> 2;
        };
    }

    // MPEG-TS: the control header before each packet of Opus says how much of its start and of its end does not count
    // (start_trim and end_trim of the mapping of Opus into MPEG-2 transport streams).

    private static long transport(byte[] data) {
        var units = new ArrayList<ByteArrayOutputStream>();
        var pid = -1;
        for (var at = 0; at + 188 <= data.length; at += 188) {
            var number = (data[at + 1] & 0x1F) << 8 | data[at + 2] & 0xFF;
            var control = data[at + 3] >> 4 & 3;
            var from = at + 4 + ((control & 2) != 0 ? 1 + (data[at + 4] & 0xFF) : 0);
            if ((control & 1) == 0 || from >= at + 188) {
                continue;
            }
            if ((data[at + 1] & 0x40) != 0 && from + 9 <= at + 188 && data[from] == 0 && data[from + 1] == 0
                    && data[from + 2] == 1 && (data[from + 3] & 0xFF) == 0xBD) {
                var payload = from + 9 + (data[from + 8] & 0xFF);
                if (pid < 0 && payload + 1 < at + 188 && data[payload] == 0x7F && (data[payload + 1] & 0xE0) == 0xE0) {
                    pid = number;
                }
                if (number == pid) {
                    units.add(new ByteArrayOutputStream());
                    from = payload;
                }
            }
            if (number == pid && !units.isEmpty() && from < at + 188) {
                units.getLast().write(data, from, at + 188 - from);
            }
        }
        var samples = 0L;
        for (var unit : units) {
            var bytes = unit.toByteArray();
            for (var at = 0; at + 2 < bytes.length && bytes[at] == 0x7F; ) {
                var flags = bytes[at + 1];
                at += 2;
                var size = 0;
                while (bytes[at] == -1) {
                    size += 255;
                    at++;
                }
                size += bytes[at++] & 0xFF;
                for (var flag : new int[]{0x10, 0x08}) {
                    if ((flags & flag) != 0) {
                        samples -= (bytes[at] & 0x1F) << 8 | bytes[at + 1] & 0xFF;
                        at += 2;
                    }
                }
                if ((flags & 4) != 0) {
                    at += 1 + (bytes[at] & 0xFF);
                }
                samples += opus(bytes, at);
                at += size;
            }
        }
        return units.isEmpty() ? UNKNOWN : samples;
    }

    // CAF: the packet table says how many frames count (Core Audio Format Specification, Packet Table Chunk).

    private static long caf(ByteBuffer data, int rate) {
        var frames = 0.0;
        for (var at = 8; at + 12 <= data.capacity(); ) {
            var size = data.getLong(at + 4);
            if (data.getInt(at) == 0x64657363) {
                frames = data.getDouble(at + 12);
            } else if (data.getInt(at) == 0x70616B74) {
                // a table that trims nothing says nothing of the end: ffmpeg writes whole packets there, whatever they hold
                return data.getLong(at + 28) == 0 ? UNKNOWN : scaled(data.getLong(at + 20), rate, (long) frames);
            }
            if (size < 0 || size > data.capacity()) {
                return UNREAD;
            }
            at += (int) (12 + size);
        }
        return UNKNOWN;
    }

    /**
     * Returns the samples that the first packet of Opus in a transport stream says to leave out, 0 where it does not: the
     * start trim of its control header (Encapsulation of Opus in MPEG-TS, opus-codec.org: 11 bits of prefix, a
     * flag for each trim, the size of the unit in bytes of up to 255, then 3 reserved bits and the 13 of the trim).
     */
    static int trimmed(Path file) throws IOException {
        var data = Files.readAllBytes(file);
        for (var packet = 0; packet + 188 <= data.length; packet += 188) {
            // the packets of the sound come in a private stream: 00 00 01 BD
            for (var at = packet + 4; at + 12 < packet + 188; at++) {
                if (data[at] == 0 && data[at + 1] == 0 && data[at + 2] == 1 && (data[at + 3] & 0xFF) == 0xBD) {
                    var unit = at + 9 + (data[at + 8] & 0xFF);
                    if (unit + 5 >= packet + 188 || (data[unit] & 0xFF) != 0x7F || (data[unit + 1] & 0xE0) != 0xE0) {
                        continue;
                    }
                    if ((data[unit + 1] & 0x10) == 0) {
                        return 0;
                    }
                    var next = unit + 2;
                    while ((data[next++] & 0xFF) == 255) {
                        // the size goes on
                    }
                    return (data[next] & 0x1F) << 8 | data[next + 1] & 0xFF;
                }
            }
        }
        return 0;
    }

    /**
     * Reads the priming that the packet table of a CAF file states.
     *
     * @param file the file
     * @return the frames before the first one that counts, 0 without a table
     */
    static int primed(Path file) throws IOException {
        var data = ByteBuffer.wrap(Files.readAllBytes(file));
        for (var at = 8; at + 32 <= data.capacity(); ) {
            var size = data.getLong(at + 4);
            if (data.getInt(at) == 0x70616B74) {
                return data.getInt(at + 28);
            }
            if (size < 0 || size > data.capacity()) {
                return 0;
            }
            at += (int) (12 + size);
        }
        return 0;
    }

    /** {@return the frames that the packet table of a CAF file says to leave out at the end, 0 without a table} */
    static int remainder(Path file) throws IOException {
        var data = ByteBuffer.wrap(Files.readAllBytes(file));
        for (var at = 8; at + 36 <= data.capacity(); ) {
            var size = data.getLong(at + 4);
            if (data.getInt(at) == 0x70616B74) {
                return data.getInt(at + 32);
            }
            if (size < 0 || size > data.capacity()) {
                return 0;
            }
            at += (int) (12 + size);
        }
        return 0;
    }

    private static long scaled(long count, long rate, long scale) {
        var parts = BigInteger.valueOf(count).multiply(BigInteger.valueOf(rate)).divideAndRemainder(BigInteger.valueOf(
                scale));
        return parts[1].signum() == 0 ? parts[0].longValueExact() : UNREAD;
    }

    private static boolean starts(byte[] data, int at, String text) {
        var bytes = text.getBytes(StandardCharsets.ISO_8859_1);
        return at + bytes.length <= data.length && java.util.Arrays.equals(data, at, at + bytes.length, bytes, 0,
                bytes.length);
    }

    /**
     * The first sound of an ISO base media file. Its samples last as long as the sample table and the fragments say, to
     * the tick of its own clock. The edit list says where they start, and where they end in ticks of the movie, often a
     * thousandth of a second: an end less than one such tick before that of the samples is theirs, only rounded
     * (BUGS.md H157). Files with several edits are left alone, but for an empty one at the start.
     */
    private static final class Movie {
        private static final Map<String, Boolean> INSIDE = Map.of("moov", true, "trak", true, "mdia", true, "minf", true,
                "stbl", true, "edts", true, "mvex", true, "moof", true, "traf", true);

        private final ByteBuffer data;
        private long movie;
        private final List<Track> tracks = new ArrayList<>();
        private Track current;
        private long base;

        private static final class Track {
            private int id;
            private boolean sound;
            private long scale;
            private final Map<Long, Long> lasting = new HashMap<>();
            private long last;
            private long usual;
            private int edits;
            private long empty;
            private long duration;
            private long start;
            private int skip;
            private long head;

            private void add(long count, long duration) {
                if (count > 0) {
                    lasting.merge(duration, count, Long::sum);
                    last = duration;
                }
            }

            /**
             * Returns how long the packets are together: all as long as most, or of two the longer, but the last, which
             * may be cut short. The
             * times of a file copied from Matroska jitter by its rounding: what they add up to is what the file says.
             * Otherwise unknown.
             */
            private long samples() {
                var most = lasting.entrySet().stream().max(Map.Entry.<Long, Long>comparingByValue()
                        .thenComparing(Map.Entry.comparingByKey())).orElse(null);
                if (most == null || lasting.keySet().stream().filter(one -> one != last || lasting.get(one) > 1)
                        .anyMatch(one -> Math.abs(one - most.getKey()) > 2 + scale / 500)) {
                    return UNKNOWN;
                }
                return lasting.entrySet().stream().mapToLong(one -> one.getKey() * one.getValue()).sum();
            }

            /** Whether packets before the last one differ in how long they are, and all of them by a rounded time at most. */
            private boolean uneven() {
                var most = lasting.entrySet().stream().max(Map.Entry.<Long, Long>comparingByValue()
                        .thenComparing(Map.Entry.comparingByKey())).orElseThrow().getKey();
                return lasting.keySet().stream().allMatch(one -> Math.abs(one - most) <= scale / 1000) && lasting.keySet().stream().filter(one -> one != last || lasting.get(one) > 1).count() > 1;
            }
        }

        private Movie(ByteBuffer data) {
            this.data = data;
            walk(0, data.capacity());
        }

        private Optional<Track> sound() {
            return tracks.stream().filter(one -> one.sound).findFirst();
        }

        private long samples(int rate) {
            var track = sound().orElse(null);
            if (track == null || track.edits > 1 || track.start < 0 || track.scale == 0) {
                return UNREAD;
            }
            var start = track.edits == 0 ? track.skip : track.start;
            var end = track.samples();
            // an edit that ends with the samples of the movie header was written before the fragments came, and says nothing of them
            var old = track.head > 0 && end > track.head && start * movie + track.duration * track.scale <= track.head * movie + track.scale;
            if (end >= 0 && track.duration > 0 && !old) {
                // both ends in ticks of the movie times those of the sound
                var stated = (start * movie + track.duration * track.scale);
                if (end * movie - stated >= track.scale) {
                    return scaled(track.duration, rate, movie);
                }
            }
            return end <= start ? UNREAD : scaled(end - start, rate, track.scale);
        }

        private void walk(int from, int to) {
            for (var at = from; at + 8 <= to; ) {
                var size = Integer.toUnsignedLong(data.getInt(at));
                var body = at + 8;
                if (size == 1) {
                    size = data.getLong(at + 8);
                    body = at + 16;
                } else if (size == 0) {
                    size = to - at;
                }
                if (size < 8 || at + size > to) {
                    return;
                }
                var type = new String(new byte[]{data.get(at + 4), data.get(at + 5), data.get(at + 6), data.get(at + 7)},
                        StandardCharsets.ISO_8859_1);
                var end = (int) (at + size);
                if (type.equals("trak")) {
                    current = new Track();
                    tracks.add(current);
                }
                if (INSIDE.containsKey(type)) {
                    walk(body, end);
                } else {
                    box(type, body, end);
                }
                at = end;
            }
        }

        private void box(String type, int at, int end) {
            var wide = at < end && data.get(at) == 1;
            var flags = at + 4 <= end ? data.getInt(at) & 0xFFFFFF : 0;
            switch (type) {
                case "mvhd" -> movie = Integer.toUnsignedLong(data.getInt(at + (wide ? 20 : 12)));
                case "tkhd" -> current.id = data.getInt(at + (wide ? 20 : 12));
                case "mdhd" -> current.scale = Integer.toUnsignedLong(data.getInt(at + (wide ? 20 : 12)));
                case "hdlr" -> {
                    // QuickTime has a second one for the data handler
                    if (data.getInt(at + 8) == 0x736F756E) {
                        current.sound = true;
                    }
                }
                case "elst" -> {
                    current.edits = data.getInt(at + 4);
                    if (current.edits > 1 && (wide ? data.getLong(at + 16) : data.getInt(at + 12)) == -1) {
                        // an empty edit first only delays the sound (ISO/IEC 14496-12 section 8.6.6)
                        current.edits--;
                        current.empty = wide ? data.getLong(at + 8) : Integer.toUnsignedLong(data.getInt(at + 8));
                        at += wide ? 20 : 12;
                    }
                    if (current.edits > 0) {
                        current.duration = wide ? data.getLong(at + 8) : Integer.toUnsignedLong(data.getInt(at + 8));
                        current.start = wide ? data.getLong(at + 16) : data.getInt(at + 12);
                    }
                }
                case "stts" -> {
                    for (var i = 0; i < data.getInt(at + 4); i++) {
                        current.add(Integer.toUnsignedLong(data.getInt(at + 8 + 8 * i)), Integer.toUnsignedLong(data
                                .getInt(at + 12 + 8 * i)));
                    }
                }
                case "stsd" -> {
                    for (var i = at; i + 8 <= end; i++) {
                        if (data.getInt(i) == 0x644F7073) {
                            current.skip = data.getShort(i + 6) & 0xFFFF;
                            return;
                        }
                    }
                }
                case "trex" -> track(data.getInt(at + 4)).usual = Integer.toUnsignedLong(data.getInt(at + 12));
                case "tfhd" -> {
                    current = track(data.getInt(at + 4));
                    base = (flags & 8) == 0 ? current.usual : Integer.toUnsignedLong(data.getInt(at + 8 + ((flags & 1)
                            != 0 ? 8 : 0) + ((flags & 2) != 0 ? 4 : 0)));
                }
                case "trun" -> {
                    if (current.head == 0) {
                        // what the header of the movie holds itself, before the first fragment
                        current.head = current.lasting.entrySet().stream().mapToLong(one -> one.getKey() * one.getValue()).sum();
                        current.head = current.head == 0 ? -1 : current.head;
                    }
                    var entry = at + 8 + ((flags & 1) != 0 ? 4 : 0) + ((flags & 4) != 0 ? 4 : 0);
                    for (var i = 0; i < data.getInt(at + 4); i++) {
                        current.add(1, (flags & 0x100) == 0 ? base : Integer.toUnsignedLong(data.getInt(entry)));
                        entry += 4 * Integer.bitCount(flags & 0xF00);
                    }
                }
                default -> {
                }
            }
        }

        private Track track(int id) {
            return tracks.stream().filter(one -> one.id == id).findFirst().orElseGet(Track::new);
        }
    }
}
