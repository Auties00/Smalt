package com.github.auties00.smalt.fuzz;

import com.code_intelligence.jazzer.junit.FuzzTest;
import com.github.auties00.smalt.audio.loudness.ReplayGain;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.TimedId3;
import com.github.auties00.smalt.metadata.XmpPacket;
import com.github.auties00.smalt.testkit.fuzz.Fuzz;
import com.github.auties00.smalt.testkit.fuzz.FuzzMedia;

import java.nio.charset.StandardCharsets;

/**
 * Fuzz targets of the tag readers and writers of every container ({@code TagEditor}), of the XMP parser, of the
 * ID3 timed metadata samples ({@link TimedId3}) and of the ReplayGain tag fields (the {@code REPLAYGAIN_*},
 * {@code R128_*} and Sound Check {@code iTunNORM} forms).
 */
class TagFuzzTest {
    /**
     * The most a gain moves when written with two decimals: half a hundredth, plus the error of the binary
     * fractions on both sides of a tie such as 52.375 written as 52.38.
     */
    private static final double GAIN_ROUNDING = 0.005 + 1e-9;

    @FuzzTest
    void tags(byte[] data) throws Exception {
        FuzzMedia.tags(Fuzz.start("tags"), data);
    }

    @FuzzTest
    void xmp(byte[] data) throws Exception {
        var run = Fuzz.start("xmp");
        var packet = run.value("parse", () -> XmpPacket.parse(data));
        if (packet.isEmpty()) {
            return;
        }
        var parsed = packet.get();
        parsed.properties();
        parsed.prefixes();
        var edited = parsed.with(XmpPacket.DC, "title", "fuzz").without(XmpPacket.XMP, "CreatorTool");
        var reparsed = XmpPacket.parse(edited.toBytes());
        if (reparsed.text(XmpPacket.DC, "title").isEmpty()) {
            throw new AssertionError("the written dc:title is not read back from " + edited.toXml());
        }
        XmpPacket.parse(parsed.toXml(64));
        run.output();
    }

    /**
     * Decodes an ID3 timed metadata sample, then reads every part of it.
     */
    @FuzzTest
    void timedId3(byte[] data) throws Exception {
        var run = Fuzz.start("timed-id3");
        var sample = run.value("parse", () -> TimedId3.parse(data, Fuzz.LIMITS));
        if (sample.isEmpty()) {
            return;
        }
        var decoded = sample.get();
        decoded.tags().entries();
        for (var frame : decoded.privateFrames()) {
            if (decoded.privateData(frame.owner()).isEmpty()) {
                throw new AssertionError("private frame of " + frame.owner() + " not found by its owner");
            }
        }
        var timestamp = decoded.transportStreamTimestamp();
        if (timestamp.isPresent() && (timestamp.getAsLong() < 0 || timestamp.getAsLong() >= 1L << 33)) {
            throw new AssertionError("timestamp out of 33 bits: " + timestamp.getAsLong());
        }
        decoded.toString();
        run.output();
    }

    /**
     * Reads ReplayGain fields from {@code key=value} lines, then checks that the gains are in range and survive a
     * write and a read in both tag forms.
     */
    @FuzzTest
    void replayGain(byte[] data) throws Exception {
        var run = Fuzz.start("replaygain");
        var builder = MediaTags.builder();
        for (var line : new String(data, StandardCharsets.UTF_8).split("\n", 64)) {
            var separator = line.indexOf('=');
            if (separator <= 0 || !validKey(line.substring(0, separator))) {
                continue;
            }
            builder.add(line.substring(0, separator), line.substring(separator + 1).replace("\0", ""));
        }
        var gains = run.value("parse", () -> ReplayGain.fromTags(builder.build())).orElseThrow();
        for (var gain : new double[]{gains.trackGainDb(), gains.albumGainDb()}) {
            if (!Double.isNaN(gain) && !(Math.abs(gain) <= 200)) {
                throw new AssertionError("gain out of range: " + gains);
            }
        }
        for (var peak : new double[]{gains.trackPeak(), gains.albumPeak()}) {
            if (!Double.isNaN(peak) && !(peak >= 0 && Double.isFinite(peak))) {
                throw new AssertionError("peak out of range: " + gains);
            }
        }
        var written = ReplayGain.fromTags(gains.toTags(MediaTags.empty(), ReplayGain.TagFormat.REPLAYGAIN));
        if (!close(gains.trackGainDb(), written.trackGainDb(), GAIN_ROUNDING)
                || !close(gains.albumGainDb(), written.albumGainDb(), GAIN_ROUNDING)
                || !close(gains.trackPeak(), written.trackPeak(), 5e-7 + Math.abs(gains.trackPeak()) * 1e-12)) {
            throw new AssertionError(gains + " read back as " + written);
        }
        var r128 = ReplayGain.fromTags(gains.toTags(MediaTags.empty(), ReplayGain.TagFormat.R128));
        if (Math.abs(gains.trackGainDb() - 5) < 127 && !close(gains.trackGainDb(), r128.trackGainDb(), 1 / 512.0 + 1e-9)) {
            throw new AssertionError(gains + " read back from R128 as " + r128);
        }
        var soundCheck = ReplayGain.fromTags(gains.toTags(MediaTags.empty(), ReplayGain.TagFormat.SOUND_CHECK));
        if (Double.isNaN(gains.trackGainDb()) || Math.abs(gains.trackGainDb()) <= 30) {
            // the tag holds the adjustment as a whole number of thousandths, so the gain reads back as that of the
            // nearest one, which for a boost of 25 dB, an adjustment of three thousandths, is most of a decibel away
            var adjustment = Math.round(1000 * StrictMath.pow(10, -gains.trackGainDb() / 10));
            var expected = Double.isNaN(gains.trackGainDb()) ? Double.NaN : -10 * StrictMath.log10(adjustment / 1000.0);
            if (!close(expected, soundCheck.trackGainDb(), 1e-9)) {
                throw new AssertionError(gains + " read back from Sound Check as " + soundCheck);
            }
        }
        for (var mode : ReplayGain.Mode.values()) {
            gains.playbackGainDb(mode, -3, true).ifPresent(gain -> {
                if (!Double.isFinite(gain)) {
                    throw new AssertionError("playback gain " + gain);
                }
            });
        }
        if (!Double.isNaN(gains.trackGainDb())) {
            run.output();
        }
    }

    private static boolean validKey(String key) {
        return !key.isBlank() && key.chars().noneMatch(c -> c == '=' || c < 0x20 || c == 0x7F);
    }

    private static boolean close(double expected, double actual, double tolerance) {
        return Double.isNaN(expected) ? Double.isNaN(actual) : Math.abs(expected - actual) <= tolerance;
    }
}
