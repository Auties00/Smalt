package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/** What was played of a file, to be held to what ffmpeg plays of it: every channel, from the start to the end. */
public final class PlainSound {
    /** The priming an application may see or not see, in samples: two frames of the longest codec, HE-AAC. */
    private static final int SHIFT = 4096;

    /** The stretch the shift is found by, in samples: several frames of any codec. */
    private static final int STRETCH = 8192;

    /** The energy that a coefficient gets where the samples become ones of 16 bits: a sixth of the square of a step. */
    private static final double SIXTEEN = 1.0 / 6 / 32768 / 32768;

    /** The samples of a packet of USAC. */
    private static final int PACKET = 1024;

    /** The samples of a packet of Opus of 20 ms, the most any encoder primes with. */
    private static final int OPUS = 960;

    /**
     * The noise two decoders of one standard may differ by, as a share of the energy of a second: 50 dB below it. Each
     * rounds alone, to 24 bits, or to the 16 bits Java Sound converts to; a gain wrong by one in a hundred is at 40 dB.
     */
    private static final double ROUNDING = 1e-5;

    /**
     * What two decoders of AC-3 and of E-AC-3 may differ by in the samples, as a multiple of what ffmpeg differs from
     * itself by with another dither: each decoder draws its own for the coefficients that were not coded (ATSC A/52
     * section 7.3.4), and how many those are depends on the sound and on the encoder. 3 dB of room for the chance in it.
     * The coefficients that were coded are held to {@link #ROUNDING} by {@link CodedBands}.
     */
    private static final double DITHER = 2;

    private final int rate;
    private final int channels;
    private float[] samples;
    private int length;
    private boolean copy;
    private long original = -1;
    private boolean unread;
    private boolean unpadded;

    /**
     * Starts with nothing played.
     *
     * @param rate the sample rate
     * @param channels the number of channels
     */
    public PlainSound(int rate, int channels) {
        this.rate = rate;
        this.channels = channels;
        this.samples = new float[60 * rate * channels];
    }

    /**
     * Takes the next sample that was played, the channels of a frame one after the other.
     *
     * @param sample its value, from -1 to 1
     */
    public void add(float sample) {
        if (length == samples.length) {
            samples = Arrays.copyOf(samples, samples.length * 2);
        }
        samples[length++] = sample;
    }

    /**
     * Plays a file to its end.
     *
     * @param reader the reader, at the start of the file
     * @return what it plays
     */
    public static PlainSound of(AudioReader reader) throws Exception {
        var sound = new PlainSound(reader.sampleRate(), reader.layout().channels());
        for (var block = reader.read(); block != null; block = reader.read()) {
            for (var frame = 0; frame < block.frames(); frame++) {
                for (var channel = 0; channel < block.channels(); channel++) {
                    sound.add(block.plane(channel)[frame]);
                }
            }
        }
        return sound;
    }

    /**
     * Ends the case as one that was not judged in full where the file may state its length in a way the harness does not
     * read, such as several edits: the sound was then only held to ffmpeg. To be called after every other rule.
     */
    public void requireRead() {
        Skip.when(unread, "input:no-judge", "the length that the file states is not read: the sound is only held to ffmpeg");
    }

    /**
     * Tells whether the file is a copy that Smalt made, of which a message then says that its last packet is missing.
     *
     * @param copy whether it is
     */
    public void copy(boolean copy) {
        this.copy = copy;
    }

    /**
     * Tells how many samples Smalt played of the file that the copy was made of.
     *
     * @param original the samples of a channel, or -1 where nobody counted them
     */
    public void original(long original) {
        this.original = original;
    }

    /**
     * States that ffmpeg plays the same: the first sound of the file, at its rate, from its start to its end.
     *
     * @param run the run
     * @param file the file
     * @param format the container and the codec, as the rows of {@link Samples} name them
     */
    public void judge(CaseRun run, Path file, String format) throws IOException {
        judge(run, file, format, -1);
    }

    /**
     * States the same of a file of which it may be known how many samples went into it.
     *
     * @param run the run
     * @param file the file
     * @param format the container and the codec, as the rows of {@link Samples} name them
     * @param written the samples of a channel that were coded, or -1
     * @return the samples of a channel that both play
     */
    public int judge(CaseRun run, Path file, String format, long written) throws IOException {
        return judge(run, file, format, written, false);
    }

    /**
     * Judges the sound as {@link #judge(CaseRun, Path, String, long)} does.
     *
     * @param outside whether another program wrote the file: where that one does not say the exact end, Smalt is right to
     * play what was coded, and where Smalt wrote it, leaving the end out is the bug (H158)
     */
    public int judge(CaseRun run, Path file, String format, long written, boolean outside) throws IOException {
        return judge(run, file, format, written, outside, StatedLength.misread(file, rate, format.endsWith("/mp3")));
    }

    /** Judges the sound with ffmpeg told to leave the edit of the file alone if {@code cut}, its start, is not 0. */
    private int judge(CaseRun run, Path file, String format, long written, boolean outside, int cut) throws IOException {
        var arguments = new ArrayList<>(List.of("-v", "error"));
        if (format.endsWith("/opus")) {
            // ffmpeg's own decoder is only 22 dB from the reference decoder of RFC 6716 on some sounds, libopus is it
            arguments.addAll(List.of("-c:a", "libopus"));
        } else if (format.endsWith("/amr_wb") || format.endsWith("/amr_nb")) {
            // 3GPP TS 26.073 and 26.173 define the samples to the bit; ffmpeg's own decoders compute in floats, 28 dB
            // from it, and that of AMR-WB makes up the highest band itself, 22 dB from it. OpenCORE is their code
            arguments.addAll(List.of("-c:a", "libopencore_" + format.substring(format.indexOf('/') + 1).replace("_",
                    "")));
        }
        if (format.endsWith("/vorbis")) {
            // ffmpeg's own decoder is 9 dB from libvorbis on some streams of its own encoder, and Smalt 79 dB
            arguments.addAll(List.of("-c:a", "libvorbis"));
        }
        if (cut > 0) {
            arguments.addAll(List.of("-ignore_editlist", "1"));
        }
        // of a single packet ffmpeg plays the delay too: it gives the whole packet, and the file says what of it counts
        var brief = format.equals("matroska/opus") || format.equals("webm/opus") ? StatedLength.brief(file)
                : StatedLength.UNKNOWN;
        if (brief >= 0) {
            arguments.addAll(List.of("-flags2", "+skip_manual"));
        }
        var known = known(file, format);
        var bare = known.equals(file) ? null : known;
        if (format.startsWith("adts/")) {
            // of a sound of two packets ffmpeg does not guess what it is
            arguments.addAll(List.of("-f", "aac"));
        }
        arguments.addAll(List.of("-i", (bare == null ? file : bare).toString(), "-map", "0:a:0", "-map_metadata", "-1", "-c:a", "pcm_f32le", "-f", "wav", "-"));
        var wav = ByteBuffer.wrap(run.judge(Oracle.Tool.FFMPEG, arguments.toArray(String[]::new))).order(
                ByteOrder.LITTLE_ENDIAN);
        var position = 12;
        var theirChannels = 0;
        var theirRate = 0;
        while (wav.getInt(position) != 0x61746164) {
            if (wav.getInt(position) == 0x20746D66) {
                theirChannels = wav.getShort(position + 10);
                theirRate = wav.getInt(position + 12);
            }
            position += 8 + wav.getInt(position + 4);
        }
        var start = position + 8;
        var matroska = format.startsWith("matroska/") || format.startsWith("webm/");
        if (rate == theirRate && channels == theirChannels && List.of("matroska/aac", "matroska/mp3", "matroska/mp2",
                "matroska/ac3", "matroska/eac3").contains(format)) {
            // ffmpeg plays the delay of the codec that the file states for these, and leaves it out for Opus
            var delay = StatedLength.delay(file, rate);
            run.measure("plain.delay", delay);
            start += 4 * channels * delay;
        }
        // the decoder of Opus takes the delay in its head off by itself where no edit does
        start += format.endsWith("/opus") ? 0 : 4 * theirChannels * cut;
        if (brief >= 0) {
            start += 4 * theirChannels * StatedLength.delay(file, theirRate);
        }
        if (bare != null || List.of("caf/mp3", "caf/ac3").contains(format)) {
            // the priming of the packet table, which ffmpeg plays
            start += 4 * theirChannels * StatedLength.primed(file);
        }
        var movie = List.of("mp4", "mov", "m4a").contains(format.substring(0, format.indexOf('/')));
        var paused = (matroska || movie) && !format.endsWith("/vorbis") ? withoutPauses(run, file) : 0;
        var frames = length / channels;
        // the file decides where it says so exactly, else ffmpeg
        var stated = brief >= 0 ? brief : StatedLength.of(file, format, rate);
        stated -= stated >= 0 && movie ? paused : 0;
        var theirFrames = (wav.capacity() - start) / (4 * theirChannels);
        unread = stated == StatedLength.UNREAD;
        if ((bare != null || brief >= 0) && stated >= 0) {
            // the packet table that says where the sound ends stayed behind
            theirFrames = (int) Math.min(theirFrames, stated);
        }
        if (cut == 0 && stated > theirFrames && StatedLength.edit(file, rate) > 0) {
            // ffmpeg drops a sound that is shorter than a packet: what it left out would be compared with nothing
            return judge(run, file, format, written, outside, StatedLength.edit(file, rate));
        }
        if (cut > 0) {
            // told to leave the edit alone, it plays what lies behind it too
            run.measure("plain.edit-misread", cut);
            var end = stated < 0 ? StatedLength.rounded(file, format, rate) : stated;
            theirFrames = (int) Math.min(theirFrames, end < 0 ? theirFrames : end);
        }
        run.expect("plain.track", rate == theirRate && channels == theirChannels, "Smalt plays " + channels
                + " channels at " + rate + " Hz, ffmpeg " + theirChannels + " at " + theirRate);
        var least = Math.min(frames, theirFrames);
        if (rate != theirRate || channels != theirChannels) {
            return least;
        }
        long right = stated < 0 ? theirFrames : stated;
        if (outside && stated < 0 && written >= 0 && frames == written) {
            // the file does not say its end, ffmpeg plays the padding too, and Smalt what was coded
            right = written;
        } else if (stated < 0 && matroska) {
            // ffmpeg plays the last packet to its end where only the duration of its block says that it is shorter. The
            // end is then as exact as a tick of the file, and no more is allowed
            var last = StatedLength.last(file, rate, theirFrames);
            if (last.isPresent()) {
                run.measure("plain.last-block", last.get()[0]);
                right = Math.abs(frames - last.get()[0]) <= last.get()[1] ? frames : last.get()[0];
            }
        }
        if (stated < 0 && paused > 0 && frames != right) {
            // the times of the packets behind a pause are rounded, and so is where they would end: the file says where the sound
            // does, in Matroska by its duration and in a movie by its edit
            var ends = (matroska ? Math.round(Double.parseDouble(String.valueOf(Json.at(run.judgeJson(Oracle.Tool.FFPROBE, "-v",
                    "error", "-of", "json", "-show_entries", "format=duration", file.toString()), "format", "duration"))) * rate)
                    : StatedLength.rounded(file, format, rate)) - paused;
            run.measure("plain.ends", ends);
            right = ends < theirFrames && theirFrames - ends <= (matroska ? 1e-3 * rate + 1 : rate / 10) && Math.abs(frames - ends) <= 1 ? frames : right;
        }
        run.measure("plain.length", frames - right);
        var rounded = frames == right ? StatedLength.UNKNOWN : StatedLength.rounded(file, format, rate);
        var theirs = new float[theirFrames * channels];
        wav.position(start).slice().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(theirs);
        if (format.endsWith("/vorbis")) {
            order(theirs, channels);
        }
        var silent = silence(run, file, 0, samples, length / channels, theirs, channels, rate);
        run.expect("plain.length", frames == right, "Smalt plays " + frames + " samples, " + (stated < 0 ? "" : "the file"
                + " states " + stated + ", ") + "ffmpeg " + theirFrames + (written < 0 ? "" : ", coded were " + written)
                + ": " + (frames - right) + (rounded < 0 ? "" : ", the rounded length is " + rounded)
                + (format.endsWith("ac3") && matroska && written >= 0 && frames > written && frames - written == StatedLength.delay(file, rate)
                ? ", the delay of the codec more than were coded" : "")
                + (frames < right && matroska && StatedLength.twice(file, rate, frames, begins(file, rate))
                ? ", the padding of the last block once more" : "") + (copy && frames != right ? why(file, frames, matroska) : "") + silent);
        var codec = format.substring(format.indexOf('/') + 1);
        if (!outside && written >= 0 && !format.startsWith("mpegts/") && (codec.startsWith("pcm_") || List.of("opus", "flac",
                "alac").contains(codec) || format.equals("ogg/vorbis") || frames < written)) {
            // two readers that end where the file says are both wrong if Smalt, which wrote it, says the wrong place
            run.expect("plain.coded", frames != right || frames == written, "Smalt and the file agree on " + frames
                    + " samples, coded were " + written + ": " + (frames - written) + (codec.equals("opus") && frames > written
                    ? unpadded(file, frames, rate) : codec.equals("vorbis") && frames > written ? whole(file, rate) : ""));
        }
        if (stated >= 0) {
            run.measure("plain.stated", stated);
            if (format.equals("ogg/vorbis")) {
                run.measure("plain.short-block", shortest(file));
            }
            if (theirFrames > stated) {
                // what the file says to leave out, by what states it beside the length: all that ffmpeg may play too much
                var left = movie ? padding(run, file, format, rate, stated) : format.startsWith("caf/") ? StatedLength.remainder(file)
                        + (List.of("caf/aac", "caf/opus").contains(format) ? StatedLength.primed(file) : 0) : 0;
                run.measure("plain.left-out", left);
            }
            // what is read of the file is held to ffmpeg, whose own deviations are listed as legitimate differences
            run.atMost("plain.ffmpeg-longer", Math.max(0, theirFrames - stated), 0, "ffmpeg plays " + theirFrames
                    + " samples, the file states " + stated);
            run.atMost("plain.ffmpeg-shorter", Math.max(0, stated - theirFrames), 0, "ffmpeg plays " + theirFrames
                    + " samples, the file states " + stated);
        }
        if (least == 0) {
            return 0;
        }
        var shift = least < 2 * SHIFT + STRETCH ? near(theirs, least, format.equals("caf/aac") ? StatedLength
                .primed(file) : List.of("mpegts/opus", "caf/opus").contains(format) ? OPUS : 0) : shift(theirs, SHIFT, STRETCH, SHIFT);
        run.measure("plain.shift", shift);
        // ffmpeg applies the priming of every format here but that of a CAF file, where it plays the first packet too,
        // and that of Opus in a transport stream, which the control header of its first packet gives. What it plays too
        // much is then what the file says to leave out, to the sample: with less, Smalt would play some of it as well
        var untrimmed = switch (format) {
            case "caf/aac", "caf/opus" -> StatedLength.primed(file);
            case "mpegts/opus" -> StatedLength.trimmed(file);
            default -> 0;
        };
        run.measure("plain.untrimmed", untrimmed);
        // a sound that its file cuts between two packets is compared with one that lacks samples there
        var cuts = copy && matroska ? StatedLength.cuts(file) : 0;
        var inside = cuts == 0 || !uncut(run, file, arguments, start) ? "" : ", the file cuts samples out behind " + cuts + " packets before the last";
        run.expect("plain.shift", shift == untrimmed, "ffmpeg plays the sound " + shift + " samples later"
                + (untrimmed == 0 ? "" : ", the file leaves out " + untrimmed) + inside + silent);
        // one shift for all of it: a sample left out or put in anywhere makes everything after it differ
        float[] again = null;
        if (format.endsWith("ac3")) {
            arguments.addAll(0, List.of("-cons_noisegen", "1"));
            var other = ByteBuffer.wrap(run.judge(Oracle.Tool.FFMPEG, arguments.toArray(String[]::new))).order(
                    ByteOrder.LITTLE_ENDIAN);
            again = new float[theirs.length];
            // the same file once more
            other.position(start).slice().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                    .get(again);
        }
        var ends = Math.min(frames, theirFrames - shift);
        var first = Math.max(0, -shift);
        if (format.endsWith("/usac")) {
            // the first access unit apart: what it overlaps with is in the AudioPreRoll of the stream
            run.expect("plain.start", noise(samples, theirs, shift, first, Math.min(ends, PACKET)) <= ROUNDING, "the first packet differs from"
                    + " ffmpeg's");
            first = PACKET;
        } else if (format.endsWith("/aac") && shift == 0 && noise(samples, theirs, 0, 0, Math.min(ends, PACKET)) > ROUNDING
                && StatedLength.kaiser(file)) {
            run.expect("plain.start", false, "the first packet begins with the window that it ends with, ffmpeg's with a sine");
            // the first window has nothing to overlap with, so its shape is a factor of each sample, and the sound is judged
            // to the sample all the same
            window(theirs, channels);
        }
        var most = 0.0;
        if (format.endsWith("/vorbis") && worst(samples, theirs, shift, first, ends) > ROUNDING) {
            // the libvorbis of ffmpeg gives 16 bits and cuts off what is louder, and its own decoder gives floats, but errs on some streams: one of
            // the two has to agree from the start to the end, so that no fault can pick its judge second by second
            var own = own(run, arguments, start, theirs.length);
            if (worst(samples, own, shift, first, ends) <= ROUNDING) {
                theirs = own;
                run.measure("plain.judge", "the decoder of ffmpeg itself, for the whole sound");
            }
        }
        for (var from = first; from < ends; from += rate) {
            var to = Math.min(from + rate, ends);
            var noise = noise(samples, theirs, shift, from, to);
            var limit = again == null ? ROUNDING : ROUNDING + DITHER * noise(theirs, again, 0, from + shift, to + shift);
            most = Math.max(most, noise);
            if (noise > limit) {
                run.expect("plain.samples", false, "the second from sample " + from + " differs from ffmpeg's by "
                        + -10 * Math.log10(noise) + " dB, shifted by " + shift + " samples" + inside + silent);
                break;
            }
        }
        if (again != null && shift == 0) {
            CodedBands.judge(run, bare == null ? file : bare, format.endsWith("/eac3") ? "eac3" : "ac3", samples, ends, channels, rate,
                    theirs, 0);
        }
        if (bare != null) {
            Files.delete(bare);
        }
        run.measure("plain.decibels", most == 0 ? 999 : -10 * Math.log10(most));
        return least;
    }

    /**
     * Says in a message that a sound ends where its last packet begins, to the tick of a millisecond: the length of the
     * track was then stated without that packet (BUGS.md H55).
     *
     * @param file the file
     * @param frames the samples of a channel that are played
     * @param rate their rate
     * @return the words, empty for a sound that ends anywhere else
     */
    public static String last(Path file, long frames, int rate) throws IOException {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            var track = demuxer.tracks().stream().filter(AudioTrack.class::isInstance).findFirst().orElse(null);
            var starts = -1L;
            for (var packet = track == null ? null : demuxer.read(); packet != null; packet = demuxer.read()) {
                if (packet.trackId() == track.id()) {
                    starts = Math.round((double) packet.pts() * rate * track.timeBase().numerator() / track.timeBase()
                            .denominator());
                }
            }
            // exactly there, the time in milliseconds rounded to the nearest sample
            if (starts < 0 || starts != frames) {
                return "";
            }
            // a track that states more was not cut by what it states
            var stated = stated(track, rate);
            return ", which is where its last packet begins" + (Math.abs(stated - frames) <= 1 ? "" : ", but its track states "
                    + stated);
        } catch (MediaException | InterruptedException refused) {
            // another rule says why
            return "";
        }
    }

    /** Says that a file of Opus plays all of its packets but their delay, though the last of them was padded. */
    private static String unpadded(Path file, long frames, int rate) throws IOException {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            var track = (AudioTrack) demuxer.tracks().stream().filter(AudioTrack.class::isInstance).findFirst().orElseThrow();
            var most = 0L;
            var count = 0;
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                if (packet.trackId() == track.id()) {
                    // that of the last one may be given without its padding
                    most = Math.max(most, track.timeBase().rescale(packet.duration(), Rational.timeBaseOf(rate)));
                    count++;
                }
            }
            return frames == most * count - 312 ? ", all of its packets" : "";
        } catch (MediaException | InterruptedException refused) {
            // another rule says why
            return "";
        }
    }

    private static AudioTrack sound(Demuxer demuxer) {
        return (AudioTrack) demuxer.tracks().stream().filter(AudioTrack.class::isInstance).findFirst().orElseThrow();
    }

    /** The samples of a short and of a long block of Vorbis, which its first header states (Vorbis I, 4.2.2). */
    private static int[] blocks(AudioTrack track) {
        var config = track.codecConfig().orElseThrow();
        for (var at = 0; at + 29 <= config.length; at++) {
            if (config[at] == 1 && new String(config, at + 1, 6, StandardCharsets.ISO_8859_1).equals("vorbis")) {
                return new int[]{1 << (config[at + 28] & 0xF), 1 << (config[at + 28] >> 4 & 0xF)};
            }
        }
        throw new IllegalStateException("no header of Vorbis");
    }

    /** Returns the samples that two short blocks of a file of Vorbis give. */
    public static int shortest(Path file) throws IOException {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            return blocks(sound(demuxer))[0] / 2;
        } catch (MediaException | InterruptedException refused) {
            throw new IllegalStateException(refused);
        }
    }

    /** Says that the last packet of a file of Vorbis is played to its end, though it was padded (Vorbis I, 4.3.8). */
    private String whole(Path file, int rate) throws IOException {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            var track = sound(demuxer);
            var blocks = blocks(track);
            var last = 0L;
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                last = packet.trackId() == track.id() ? track.timeBase().rescale(packet.duration(), Rational.timeBaseOf(rate)) : last;
            }
            return List.of(blocks[0] / 2L, blocks[1] / 2L, (blocks[0] + blocks[1]) / 4L).contains(last) ? ", its last packet whole"
                    + (unpadded ? ", as the Matroska file it was copied from states no padding of it" : "") : "";
        } catch (MediaException | InterruptedException refused) {
            // another rule says why
            return "";
        }
    }

    /** Says why a copy may play too little: it ends where its last packet begins, or its last block has no padding. */
    private String why(Path file, long frames, boolean matroska) throws IOException {
        var last = last(file, frames, rate);
        if (!last.isEmpty() || !matroska) {
            return last;
        }
        if (frames == original && !StatedLength.pads(file)) {
            return ", its last block has no padding";
        }
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            // the length was made of the rounded time of the last packet (BUGS.md H156)
            return demuxer.tracks().stream().filter(AudioTrack.class::isInstance).findFirst().filter(track -> stated(track,
                    rate) == frames).map(_ -> ", all that its track states").orElse("");
        } catch (MediaException | InterruptedException refused) {
            return "";
        }
    }

    /** The samples that a track says to have, or -1. */
    private static long stated(Track track, int rate) {
        return track.duration() < 0 ? -1 : track.timeBase().rescale(track.duration(), Rational.timeBaseOf(rate));
    }

    /**
     * Returns whether ffmpeg and Smalt play a Matroska file alike once it cuts nothing between its packets any more: the
     * cuts alone are then what makes the two differ (H23). Of the file as it is, Smalt keeps the times of the packets and
     * fills what several cuts leave open, and ffmpeg joins the rest.
     */
    private boolean uncut(CaseRun run, Path file, List<String> arguments, int start) throws IOException {
        var whole = Files.write(file.resolveSibling(file.getFileName() + ".uncut.mkv"), StatedLength.uncut(file));
        try {
            var others = arguments.stream().map(argument -> argument.equals(file.toString()) ? whole.toString() : argument);
            PlainSound ours;
            try (var reader = AudioReader.open(MediaSource.of(whole))) {
                ours = of(reader);
            } catch (Exception refused) {
                return false;
            }
            var frames = ours.length / channels;
            var wav = ByteBuffer.wrap(run.judge(Oracle.Tool.FFMPEG, others.toArray(String[]::new))).order(
                    ByteOrder.LITTLE_ENDIAN);
            if (frames == 0 || wav.capacity() - start < 4 * channels * frames) {
                return false;
            }
            var theirs = new float[frames * channels];
            wav.position(start).slice().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(theirs);
            for (var from = 0; from < frames; from += rate) {
                if (noise(ours.samples, theirs, 0, from, Math.min(from + rate, frames)) > ROUNDING) {
                    return false;
                }
            }
            return true;
        } finally {
            Files.delete(whole);
        }
    }

    /**
     * Returns a file that ffmpeg reads with the sound of a file: the file itself, but for a CAF with a codec that ffmpeg,
     * GPAC and mkvmerge do not know there its packets alone, in a file beside it that the caller deletes.
     */
    public static Path known(Path file, String format) throws IOException {
        return switch (format) {
            case "caf/eac3" -> scratch(file, ".eac3", "");
            case "caf/amr_wb" -> scratch(file, ".amr", "#!AMR-WB\n");
            default -> file;
        };
    }

    /** Writes the packets of a CAF file into a file beside it. */
    private static Path scratch(Path file, String extension, String magic) throws IOException {
        return Files.write(file.resolveSibling(file.getFileName() + extension), StatedLength.bare(file, magic));
    }

    /**
     * Whether an MP3 file cannot say where a sound starts: a player leaves out the 529 samples of its decoder beside the
     * delay that the LAME tag states, which is not negative, so a sound of which less is left out has no tag.
     */
    public static boolean untaggable(Path file) throws IOException {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            return demuxer.tracks().stream().filter(AudioTrack.class::isInstance).map(AudioTrack.class::cast).findFirst()
                    .filter(track -> track.skipSamples() < 529).isPresent();
        } catch (MediaException | InterruptedException refused) {
            return false;
        }
    }

    /**
     * Says what is wrong with the LAME tag of an MP3 file that Smalt copied: that it is not there though the sound starts
     * later (H174), or that it counts from a length that the original rounds (H156).
     *
     * @param all the samples of all packets of the copy
     * @param rounded the rounded length of the original
     */
    public static String tag(Path file, long all, long rounded) throws IOException {
        var tag = StatedLength.tag(file);
        return tag.isEmpty() ? "; it has no tag" : tag.get()[0] + tag.get()[1] == all - rounded
                ? "; its tag counts up to the rounded length of the original" : "";
    }

    /**
     * Reads the length of a sound of Opus that is too short for ffmpeg, from the file itself.
     *
     * @param file the file, whose first sound is Opus
     * @return the samples at 48000 Hz, or -1 for a file that ffmpeg reads right
     */
    public static long brief(Path file) throws IOException {
        return Math.max(-1, StatedLength.brief(file));
    }

    /** Whether the packets of the first sound of an MP4 file differ in how long they are. */
    public static boolean uneven(Path file) throws IOException {
        return StatedLength.uneven(file);
    }

    /**
     * Says what a copy of MP3 does not state that plays every sample of its packets but the delay: the padding (H94) or
     * anything (H174). The track of a Matroska file then states the length of the original and
     * the delay, or that of the packets.
     */
    public static String silent(Path file, long frames, long original, long stated, int rate) throws IOException {
        var packets = 0;
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            while (demuxer.read() != null) {
                packets++;
            }
        } catch (MediaException | InterruptedException refused) {
            return "";
        }
        // a frame of MPEG-1, and half of one at the rates of MPEG-2
        if (frames != packets * (rate < 32_000 ? 576L : 1152L) - StatedLength.delay(file, rate)) {
            return "";
        }
        var head = new byte[4];
        try (var in = Files.newInputStream(file)) {
            in.readNBytes(head, 0, 4);
        }
        // the first bytes of EBML
        return head[0] == 0x1A && head[1] == 0x45 ? StatedLength.pads(file) || Math.min(Math.abs(stated - original
                - StatedLength.delay(file, rate)), Math.abs(stated - frames - StatedLength.delay(file, rate))) > rate / 1000 + 1
                ? "" : ", its last block has no padding"
                : file.toString().endsWith(".mp3") && StatedLength.tag(file).isEmpty() ? ", it has no tag" : "";
    }

    /** Where the last packet of a file with one track of MP3 begins by the frames before it, or -1 for any other. */
    private static long begins(Path file, int rate) throws IOException {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            if (demuxer.tracks().size() != 1 || demuxer.tracks().getFirst().codec() != Codec.MP3) {
                return -1;
            }
            var packets = 0;
            while (demuxer.read() != null) {
                packets++;
            }
            return (packets - 1) * (rate < 32_000 ? 576L : 1152L);
        } catch (MediaException | InterruptedException refused) {
            return -1;
        }
    }

    /** Says that a sound of a Matroska file lacks the padding of its last block once more (H166). */
    public static String twice(Path file, int rate, long frames) throws IOException {
        return StatedLength.twice(file, rate, frames, begins(file, rate)) ? "; the padding of the last block once more" : "";
    }

    /**
     * States that what ffmpeg plays of a copy without loss has the coded coefficients of a stream of AC-3 or E-AC-3.
     *
     * @param run the run
     * @param bare the bare stream
     * @param codec the name ffmpeg gives its format
     * @param samples what is played of the copy, the channels of a frame one after the other
     * @param channels the channels
     * @param rate the sample rate
     * @param theirs what ffmpeg plays of the original
     */
    public static void coded(CaseRun run, Path bare, String codec, float[] samples, int channels, int rate, float[] theirs)
            throws IOException {
        CodedBands.judge(run, bare, codec, samples, Math.min(samples.length, theirs.length) / channels, channels, rate, theirs,
                SIXTEEN);
    }

    /** Returns how long an MP4 file states that it lasts, in microseconds, or -1. */
    public static long movie(Path file) throws IOException {
        return StatedLength.movie(file);
    }

    /** Returns whether the last block of a Matroska file states its padding. */
    public static boolean pads(Path file) throws IOException {
        return StatedLength.pads(file);
    }

    /** Tells whether the file is a copy of a Matroska file whose last block states no padding. */
    public void unpadded(boolean unpadded) {
        this.unpadded = unpadded;
    }

    /** Returns whether a Matroska file states how long it lasts. */
    public static boolean lasts(Path file) throws IOException {
        return StatedLength.lasts(file);
    }

    /** Returns how many samples of a channel Smalt plays of a file. */
    public static long played(Path file) throws IOException {
        try (var reader = AudioReader.open(MediaSource.of(file))) {
            var sound = of(reader);
            return sound.length / sound.channels;
        } catch (IOException refused) {
            throw refused;
        } catch (Exception refused) {
            throw new IllegalStateException(refused);
        }
    }

    /** How many blocks of a Matroska file cut the sound in its middle. */
    public static int cuts(Path file) throws IOException {
        return StatedLength.cuts(file);
    }

    /**
     * Puts the channels that ffmpeg's libvorbis decoder gives in the order of the format (section 4.3.9 of the Vorbis I
     * specification) into the order that a WAV file and ffmpeg's own decoder have.
     *
     * @param samples the samples, the channels of a frame one after the other, which are changed
     * @param channels the number of channels
     */
    public static void order(float[] samples, int channels) {
        var from = switch (channels) {
            case 3 -> new int[]{0, 2, 1};
            case 5 -> new int[]{0, 2, 1, 3, 4};
            case 6 -> new int[]{0, 2, 1, 5, 3, 4};
            case 7 -> new int[]{0, 2, 1, 6, 5, 3, 4};
            case 8 -> new int[]{0, 2, 1, 7, 5, 6, 3, 4};
            default -> null;
        };
        if (from == null) {
            return;
        }
        var frame = new float[channels];
        for (var at = 0; at + channels <= samples.length; at += channels) {
            System.arraycopy(samples, at, frame, 0, channels);
            for (var channel = 0; channel < channels; channel++) {
                samples[at + channel] = frame[from[channel]];
            }
        }
    }

    /** The length of the first sound that a file states exactly, or a negative number. */
    public static long stated(Path file, String format, int rate) throws IOException {
        return StatedLength.of(file, format, rate);
    }

    /** Where the last block of a track of a Matroska file ends by its own duration, in samples, or a negative number. */
    public static long lasting(Path file, long track, int rate) throws IOException {
        var data = Files.readAllBytes(file);
        // the first bytes of EBML
        return data.length > 1 && data[0] == 0x1A && data[1] == 0x45 ? StatedLength.lasting(file, track, rate) : -1;
    }

    /** The same of a later sound of a Matroska file. */
    public static long rounded(Path file, int sound, int rate) throws IOException {
        return StatedLength.rounded(file, sound, rate);
    }

    /** The length of the first sound that a file gives only roughly, or a negative number. */
    public static long rounded(Path file, String format, int rate) throws IOException {
        return StatedLength.rounded(file, format, rate);
    }

    /**
     * Returns the options that make ffmpeg leave the edit of a file alone where it misreads it: what the edit cuts off
     * the start is then played.
     *
     * @param file the file
     * @param rate the rate of its first sound
     * @return the options, none for most files
     */
    public static List<String> edit(Path file, int rate) throws IOException {
        return StatedLength.misread(file, rate, false) == 0 ? List.of() : List.of("-ignore_editlist", "1");
    }

    /**
     * Takes out the pauses that the times of the file ask for. Smalt plays them as silence (AudioReader), ffmpeg plays the
     * packets one after the other. Each has to be as long as the times say, at the place they say and silent all through,
     * but for the rounding of both times to a millisecond; one that is not stays in and fails.
     */
    private int withoutPauses(CaseRun run, Path file) throws IOException {
        var taken = 0;
        for (var pause : pauses(run, file, rate)) {
            var round = (int) Math.ceil(2e-3 * rate) + 1;
            var place = (int) pause[0] - taken;
            var from = Math.max(0, place - round);
            while (from < place + round && !quiet(from)) {
                from++;
            }
            var to = from;
            while (quiet(to)) {
                to++;
            }
            var right = Math.abs(to - from - pause[1]) <= round;
            run.expect("plain.pause", right, "the times have a pause of " + pause[1] + " samples behind sample " + place
                    + ", Smalt plays " + (to - from) + " samples of silence there");
            if (right) {
                System.arraycopy(samples, to * channels, samples, from * channels, length - to * channels);
                length -= (to - from) * channels;
                taken += to - from;
            }
        }
        if (taken > 0) {
            run.measure("plain.pauses", taken);
        }
        return taken;
    }

    /**
     * {@return the pauses that the times of the first sound of a file ask for: the frame each begins at, counted with the
     * pauses before it, and how many it lasts}
     */
    public static java.util.List<long[]> pauses(CaseRun run, Path file, int rate) throws IOException {
        var packets = Json.list(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-select_streams", "a:0",
                "-show_entries", "packet=pts_time,duration_time:stream=codec_name", file.toString()), "packets");
        // in a movie the packet before a pause lasts until it is over: it is longer than the most of them
        var movie = !List.of("mkv", "webm", "mka").contains(file.toString().substring(file.toString().lastIndexOf('.') + 1));
        var usual = packets.stream().map(packet -> String.valueOf(Json.at(packet, "duration_time"))).collect(
                java.util.stream.Collectors.groupingBy(java.util.function.Function.identity(), java.util.stream.Collectors.counting()))
                .entrySet().stream().filter(entry -> entry.getValue() > 3).max(java.util.Map.Entry.comparingByValue()).map(java.util.Map.Entry::getKey).filter(most ->
                !most.equals("null")).map(Double::parseDouble).orElse(Double.POSITIVE_INFINITY);
        // what Opus leaves out at the start, where the times do not begin before zero for it
        var left = Double.NaN;
        var first = Double.NaN;
        var end = Double.NaN;
        var pauses = new ArrayList<long[]>();
        for (var packet : packets) {
            var time = Json.at(packet, "pts_time");
            var lasts = Json.at(packet, "duration_time");
            if (time == null || lasts == null) {
                return List.of();
            }
            var begin = Double.parseDouble(time.toString());
            if (Double.isNaN(first)) {
                first = Math.max(0, begin);
                left = Math.max(0, skipped(run, file) * (double) rate / 48_000 + Math.min(0, begin) * rate);
            }
            var pause = Math.round((begin - end) * rate);
            // no block here is so long that the rounding of its times would look like it
            if (begin - end > 0.01 && pause < Integer.MAX_VALUE / 2) {
                pauses.add(new long[]{Math.round((begin - first) * rate - left) - pause, pause});
            }
            var length = Double.parseDouble(lasts.toString());
            end = begin + (movie && length > usual + 0.01 ? usual : length);
        }
        return pauses;
    }

    /**
     * Returns how much of its last packet a movie leaves out, which ffmpeg plays: it decodes every packet that holds a sample
     * to be played, and all of it. The end that the movie states and what its edit leaves out at the start say which one that
     * is, and the length that most packets of the table have says where it would end.
     *
     * @param stated the samples of a channel the movie states
     * @return the samples of a channel, less than a packet
     */
    private static long padding(CaseRun run, Path file, String format, int rate, long stated) throws IOException {
        var lasts = Json.list(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-select_streams", "a:0",
                "-show_entries", "packet=duration_time", file.toString()), "packets").stream().map(packet -> Json.at(packet,
                "duration_time")).filter(java.util.Objects::nonNull).map(Object::toString).toList();
        if (lasts.isEmpty()) {
            return 0;
        }
        var usual = lasts.stream().collect(java.util.stream.Collectors.groupingBy(java.util.function.Function.identity(),
                java.util.stream.Collectors.counting())).entrySet().stream().max(java.util.Map.Entry.comparingByValue())
                .orElseThrow().getKey();
        // of one or two packets none is usual: the table may shorten each, and the codec says how long they are
        var frame = switch (format.substring(format.indexOf('/') + 1)) {
            case "opus" -> OPUS * rate / 48_000;
            case "aac" -> PACKET;
            case "mp3" -> 1152;
            case "ac3", "eac3" -> 1536;
            default -> 0;
        };
        var packet = Math.max(lasts.size() > 2 ? 0 : frame, Math.round(Double.parseDouble(usual) * rate));
        return packet <= 0 ? 0 : Math.floorMod(-(StatedLength.before(file, rate) + stated), packet);
    }

    /**
     * States that a file into which Smalt copied a sound ends where the original says. The rules for what is played hold the
     * file to its own word, and the packets are the same with a word that is wrong by less than one of them.
     *
     * @param run the run
     * @param file the copy
     * @param format its container and codec, as the rows of {@link Samples} name them
     * @param source the original
     * @param was the container and codec of that
     */
    public void copied(CaseRun run, Path file, String format, Path source, String was) throws IOException {
        var states = StatedLength.of(file, format, rate);
        var original = StatedLength.of(source, was, rate);
        if (states < 0 || original < 0) {
            run.measure("plain.copied", "no exact end in " + (states < 0 ? format : was));
            return;
        }
        run.expect("plain.copied", states == original, "Smalt wrote an end at " + states + " samples, the original states "
                + original + ": " + (states - original));
    }

    /** {@return the samples at 48 kHz that an Opus sound in Matroska leaves out at its start, 0 for any other} */
    private static long skipped(CaseRun run, Path file) throws IOException {
        var stream = Json.at(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-select_streams", "a:0",
                "-show_entries", "stream=codec_name,initial_padding", file.toString()), "streams", 0);
        return "opus".equals(Json.at(stream, "codec_name")) && Json.at(stream, "initial_padding") != null
                ? Long.parseLong(Json.at(stream, "initial_padding").toString()) : 0;
    }

    /** Whether a frame that is played is 0 in every channel. */
    private boolean quiet(int frame) {
        return frame < length / channels && IntStream.range(0, channels).allMatch(channel -> samples[frame * channels + channel] == 0);
    }

    /**
     * Says that silence that Smalt puts in between the blocks of a file is all that makes the sounds differ (H25): without
     * the runs of samples that are 0 in every channel, which no coded sound of the harness has, the rest is the same to
     * its last second. Each run begins where ffprobe has a block begin and is no longer than a block. A sound that ends
     * elsewhere than the file says is told apart, and any other silence is another failure.
     *
     * @param run the run
     * @param file the file whose blocks count
     * @param rank the sound of it
     * @param samples what Smalt made of it
     * @param ends the samples of each channel of that
     * @param theirs what ffmpeg plays of the file
     * @param channels the channels of both
     * @param rate the rate of both
     * @return the words, empty where anything else differs
     */
    public static String silence(CaseRun run, Path file, int rank, float[] samples, int ends, float[] theirs, int channels, int rate) throws IOException {
        var starts = new HashSet<Integer>();
        var at = 0;
        var length = 0;
        var arguments = new ArrayList<>(List.of("-v", "error", "-of", "json"));
        if (file.toString().endsWith(".aac")) {
            // of a sound of two packets ffprobe does not guess what it is
            arguments.addAll(List.of("-f", "aac"));
        }
        arguments.addAll(List.of("-select_streams", "a:" + rank, "-show_entries", "frame=nb_samples", file.toString()));
        for (var one : Json.list(run.judgeJson(Oracle.Tool.FFPROBE, arguments.toArray(String[]::new)), "frames")) {
            starts.add(at);
            length = Integer.parseInt(Json.at(one, "nb_samples").toString());
            at += length;
        }
        var rest = new float[ends * channels];
        var kept = 0;
        var gaps = new ArrayList<int[]>();
        var quiet = 0;
        for (var frame = 0; frame <= ends; frame++) {
            var silent = frame < ends;
            for (var channel = 0; silent && channel < channels; channel++) {
                silent = samples[frame * channels + channel] == 0;
            }
            if (silent) {
                quiet++;
                continue;
            }
            if ((quiet >= QUIET || quiet > 0 && starts.contains(kept / channels)) && frame < ends) {
                gaps.add(new int[]{kept / channels, quiet});
            } else {
                // a few zeros are part of a sound
                kept += quiet * channels;
            }
            quiet = 0;
            if (frame < ends) {
                System.arraycopy(samples, frame * channels, rest, kept, channels);
                kept += channels;
            }
        }
        var frames = kept / channels;
        if (gaps.isEmpty() || frames < rate / 10 || frames * channels > theirs.length) {
            return "";
        }
        for (var from = 0; from < frames; from += rate / 10) {
            if (noise(rest, theirs, 0, from, Math.min(from + rate / 10, frames), channels) > ROUNDING) {
                return "";
            }
        }
        // it lies between two blocks of the codec, and is no longer than one
        if (gaps.stream().anyMatch(gap -> !starts.contains(gap[0]) || gap[1] > BLOCK)) {
            return "";
        }
        // the time at which the file ends, which it says to a thousandth of a sample, or where its last packet begins
        var end = Json.at(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-show_entries",
                "format=duration", file.toString()), "format", "duration");
        var whole = end == null ? ends : Math.round(Double.parseDouble(end.toString()) * rate);
        // of several tracks the longest one ends the file, and each may have its own length
        var matroska = Stream.of(".mkv", ".webm").anyMatch(file.toString()::endsWith);
        var own = rank > 0 ? matroska ? StatedLength.rounded(file, rank, rate) : -1 : StatedLength.rounded(file, matroska ? "matroska/" : "", rate);
        var early = whole == ends || own < 0 ? whole - ends : own - ends;
        // the last block as the time it states in milliseconds cuts it
        var block = Json.list(run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-of", "json", "-select_streams", "a:" + rank,
                "-show_entries", "packet=duration_time", file.toString()), "packets");
        var lasts = block.isEmpty() ? null : Json.at(block.getLast(), "duration_time");
        var cut = lasts != null && theirs.length / channels - frames == length - Math.round(Double.parseDouble(lasts.toString()) * rate)
                ? ", where the time that its last block states ends" : "";
        return ", only by " + gaps.stream().mapToInt(gap -> gap[1]).sum() + " samples of silence that Smalt puts in" + (early == 0
                && end != null || rank == 0 && !last(file, ends, rate).isEmpty() ? "" : ", and ends " + early + " samples before the file does" + cut);
    }

    /**
     * Gives the start of what ffmpeg plays the window of Kaiser and Bessel that the file asks for (ISO/IEC 14496-3 section
     * 4.6.11.3.2, with an alpha of 4) in place of the sine that ffmpeg takes.
     */
    private static void window(float[] theirs, int channels) {
        var sums = new double[WINDOW + 1];
        for (var at = 0; at <= WINDOW; at++) {
            var place = 2.0 * at / WINDOW - 1;
            sums[at] = (at == 0 ? 0 : sums[at - 1]) + bessel(Math.PI * 4 * Math.sqrt(1 - place * place));
        }
        for (var at = 0; at < Math.min(WINDOW, theirs.length / channels); at++) {
            var factor = Math.sqrt(sums[at] / sums[WINDOW]) / Math.sin(Math.PI * (at + 0.5) / (2 * WINDOW));
            for (var channel = 0; channel < channels; channel++) {
                theirs[at * channels + channel] *= (float) factor;
            }
        }
    }

    /** The modified Bessel function of the first kind and of order 0. */
    private static double bessel(double x) {
        var sum = 1.0;
        var term = 1.0;
        for (var at = 1; term > sum * 1e-16; at++) {
            term *= x * x / (4.0 * at * at);
            sum += term;
        }
        return sum;
    }

    /** The samples of half a long window of AAC. */
    private static final int WINDOW = 1024;

    /** The samples of silence in a row that no sound of the harness has inside. */
    private static final int QUIET = 4;

    /** The samples that the longest block of Vorbis here gives. */
    private static final int BLOCK = 1024;

    /** The samples that the one edit of an MP4 file leaves out at the start of its first sound, or 0. */
    public static int edited(Path file, int rate) throws IOException {
        return StatedLength.edit(file, rate);
    }

    /** Returns the samples before the first one that counts, by the packet table of a CAF file, or 0. */
    public static int primed(Path file) throws IOException {
        return StatedLength.primed(file);
    }

    /** Returns the samples that the first packet of Opus in a transport stream leaves out at its start, or 0. */
    public static int trimmed(Path file) throws IOException {
        return StatedLength.trimmed(file);
    }

    /**
     * Returns how long an MP4 file waits before its first sound.
     *
     * @param file the file
     * @return the seconds, or {@link Double#NaN} where the file has no edit that says where the sound begins
     */
    public static double late(Path file) throws IOException {
        return StatedLength.late(file);
    }

    /**
     * Reads the clock that the edits of an MP4 file count in, to which the start of a late track is rounded.
     *
     * @param file the file
     * @return the seconds of a tick, 0 where the file is no MP4 file
     */
    public static double movieTick(Path file) throws IOException {
        return StatedLength.movieTick(file);
    }

    /**
     * Reads the delay of the codec that a Matroska file states.
     *
     * @param file the file
     * @param rate the rate of its first sound
     * @return the samples, 0 where it states none
     */
    public static int delay(Path file, int rate) throws IOException {
        return StatedLength.delay(file, rate);
    }

    /** Returns the energy of the difference as a share of that of the sound, between two samples. */
    private double noise(float[] samples, float[] theirs, int shift, int from, int to) {
        return noise(samples, theirs, shift, from, to, channels);
    }

    private double worst(float[] samples, float[] theirs, int shift, int first, int ends) {
        var most = 0.0;
        for (var from = first; from < ends; from += rate) {
            most = Math.max(most, noise(samples, theirs, shift, from, Math.min(from + rate, ends)));
        }
        return most;
    }

    /** {@return the same sound by the decoder of ffmpeg itself, silent where it has none} */
    private static float[] own(CaseRun run, List<String> arguments, int start, int length) throws IOException {
        var plain = new ArrayList<>(arguments);
        var at = plain.indexOf("libvorbis");
        plain.subList(at - 1, at + 1).clear();
        var found = new float[length];
        var wav = ByteBuffer.wrap(run.judge(Oracle.Tool.FFMPEG, plain.toArray(String[]::new))).order(ByteOrder.LITTLE_ENDIAN);
        var sound = wav.position(start).slice().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        sound.get(found, 0, Math.min(length, sound.remaining()));
        return found;
    }

    private static double noise(float[] samples, float[] theirs, int shift, int from, int to, int channels) {
        // decoders round to 16 bits or finer: a difference of a third of such a step is none, however quiet the sound is
        var signal = 1e-5 * (to - from) * channels;
        var noise = 0.0;
        for (var index = from * channels; index < to * channels; index++) {
            var difference = samples[index] - theirs[index + shift * channels];
            signal += samples[index] * samples[index];
            noise += difference * difference;
        }
        return noise / signal;
    }

    /**
     * Returns the same for a sound that is too short to look for a stretch of it anywhere: the few places ffmpeg may play
     * it at in a format, of which no shift is the only one of most.
     */
    private int near(float[] theirs, int least, int most) {
        var best = 0;
        var lowest = Double.POSITIVE_INFINITY;
        for (var offset = 0; offset <= most && offset < theirs.length / channels; offset++) {
            var noise = noise(samples, theirs, offset, 0, Math.min(least, theirs.length / channels - offset));
            if (noise < lowest) {
                lowest = noise;
                best = offset;
            }
        }
        return best;
    }

    /** Returns how many samples later ffmpeg plays what Smalt plays, by the best match of a stretch near the start. */
    private int shift(float[] theirs, int from, int stretch, int most) {
        return shift(samples, theirs, channels, from, stretch, most);
    }

    /**
     * Returns how many samples later one sound comes in another, by the best match of a stretch.
     *
     * @param samples the sound, the channels of a frame one after the other
     * @param theirs the other
     * @param channels the channels of both
     * @param from the frame the stretch starts at
     * @param stretch its frames
     * @param most the largest shift, to either side
     * @return the shift in frames
     */
    static int shift(float[] samples, float[] theirs, int channels, int from, int stretch, int most) {
        var least = Double.POSITIVE_INFINITY;
        var shift = 0;
        // no shift first, so that it wins where the sound repeats
        for (var step = 0; step <= 2 * most; step++) {
            var offset = step % 2 == 0 ? step / 2 : -(step + 1) / 2;
            if (from + offset < 0 || (from + offset + stretch) * channels > theirs.length) {
                continue;
            }
            var noise = 0.0;
            for (var index = from * channels; index < (from + stretch) * channels && noise < least; index++) {
                var difference = samples[index] - theirs[index + offset * channels];
                noise += difference * difference;
            }
            if (noise < least) {
                least = noise;
                shift = offset;
            }
        }
        return shift;
    }
}
