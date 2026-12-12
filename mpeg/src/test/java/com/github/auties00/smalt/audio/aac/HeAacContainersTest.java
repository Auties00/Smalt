package com.github.auties00.smalt.audio.aac;

import com.github.auties00.smalt.audio.AudioDecoders;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.caf.CafMuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.mpeg.FfmpegPcm;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.AudioTrack;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reads ISO/IEC 14496-26 HE-AAC conformance streams, as published (MP4 whose sample entries
 * declare the core rate) and remuxed by ffmpeg into ADTS and Matroska, through
 * {@link Containers} and the registered AAC decoder, and as Smalt's {@link CafMuxer} writes them
 * (with its {@code ldsc} chunk of layers, and without it, when the first packet decides), and checks that the track
 * declares the
 * output rate and layout of spectral band replication and parametric stereo before any packet is
 * decoded, that every buffer has that rate, and that the decoded audio meets the 16-bit
 * conformance criterion against ffmpeg's decode of the original stream. The streams cover
 * implicit signaling, backward-compatible explicit signaling, a mono core with parametric
 * stereo, and five channels.
 */
class HeAacContainersTest {
    private record Decoded(AudioTrack track, float[][] planes) {
    }

    private static Decoded read(byte[] file) throws Exception {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            var track = (AudioTrack) demuxer.tracks().getFirst();
            var chunks = new ArrayList<float[][]>();
            try (var decoder = AudioDecoders.create(track)) {
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    Codecs.decode(decoder, packet, buffer -> {
                        var copy = new float[buffer.channels()][];
                        for (var c = 0; c < copy.length; c++) {
                            copy[c] = Arrays.copyOf(buffer.plane(c), buffer.frames());
                        }
                        assertEquals(track.sampleRate(), buffer.sampleRate(), "buffer rate");
                        chunks.add(copy);
                    });
                }
            }
            return new Decoded(track, concatenate(chunks));
        }
    }

    /**
     * Writes the AAC track of a file as CAF, with its {@code ldsc} chunk or with that chunk renamed {@code free}.
     */
    private static byte[] caf(byte[] file, boolean layers) throws IOException, MediaException, MediaException.Malformed,
            InterruptedException {
        var sink = MediaSink.memory();
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file)); var muxer = new CafMuxer(sink)) {
            var track = demuxer.tracks().getFirst();
            muxer.addTrack(track);
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                if (packet.trackId() == track.id()) {
                    muxer.writePacket(packet);
                }
            }
            muxer.finish();
        }
        var caf = sink.toByteArray();
        var ldsc = new String(caf, StandardCharsets.ISO_8859_1).indexOf("ldsc");
        assertTrue(ldsc > 0, "the CAF file lists the HE-AAC layers");
        if (!layers) {
            System.arraycopy("free".getBytes(StandardCharsets.US_ASCII), 0, caf, ldsc, 4);
        }
        return caf;
    }

    private static float[][] concatenate(List<float[][]> chunks) {
        var channels = chunks.getFirst().length;
        var length = 0;
        for (var chunk : chunks) {
            length += chunk[0].length;
        }
        var planes = new float[channels][length];
        var position = 0;
        for (var chunk : chunks) {
            for (var c = 0; c < channels; c++) {
                System.arraycopy(chunk[c], 0, planes[c], position, chunk[c].length);
            }
            position += chunk[0].length;
        }
        return planes;
    }

    @ParameterizedTest(name = "{0} as {1}")
    @CsvSource({
            "al_sbr_sig_48_2_sig0, mp4, 48000, 2", "al_sbr_sig_48_2_sig0, adts, 48000, 2",
            "al_sbr_sig_48_2_sig0, mkv, 48000, 2", "al_sbr_sr_48_2_fsaac24, mp4, 48000, 2",
            "al_sbr_sr_48_2_fsaac24, adts, 48000, 2", "al_sbr_sr_48_2_fsaac24, mkv, 48000, 2",
            "al_sbr_ps_01, mp4, 32000, 2", "al_sbr_ps_01, adts, 32000, 2", "al_sbr_ps_01, mkv, 32000, 2",
            "al_sbr_cm_48_5, mp4, 48000, 5", "al_sbr_cm_48_5, adts, 48000, 5", "al_sbr_cm_48_5, mkv, 48000, 5",
            "al_sbr_sig_48_2_sig0, caf, 48000, 2", "al_sbr_sig_48_2_sig0, caf-core, 48000, 2",
            "al_sbr_sr_48_2_fsaac24, caf, 48000, 2", "al_sbr_sr_48_2_fsaac24, caf-core, 48000, 2",
            "al_sbr_ps_01, caf, 32000, 2", "al_sbr_ps_01, caf-core, 32000, 2",
            "al_sbr_cm_48_5, caf, 48000, 5", "al_sbr_cm_48_5, caf-core, 48000, 5"
    })
    @DisplayName("declares the extended output and decodes it within the conformance criterion")
    void remuxed(String name, String extension, int rate, int channels) throws Exception {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var original = HeAacConformanceTest.file(name);
        // ffmpeg writes no AAC in CAF, so Smalt's muxer writes those files
        var remuxed = extension.equals("mp4") ? Fixtures.read(original)
                : extension.startsWith("caf") ? caf(Fixtures.read(original), extension.equals("caf"))
                : Fixtures.read(Fixtures.ffmpeg(extension, List.of("-i", original.toString()),
                        List.of("-map", "0:a", "-c", "copy")));
        var decoded = read(remuxed);
        assertEquals(rate, decoded.track().sampleRate(), "declared rate");
        assertNotNull(decoded.track().layout().orElse(null), "declared layout");
        assertEquals(channels, decoded.track().layout().orElseThrow().channels(), "declared channels");
        assertEquals(channels, decoded.planes().length);
        // the ISO/IEC 14496-26 references of the stream ffmpeg decodes wrongly (HeAacConformanceTest)
        var reference = name.equals(HeAacConformanceTest.FFMPEG_SINUSOID_MAPPING)
                ? HeAacConformanceTest.channelReferences(name, decoded.planes())
                : AacTestSupport.deinterleave(Oracle.decodeAudio(original), channels);
        var frames = reference[0].length;
        assertEquals(frames, decoded.planes()[0].length, "decoded length");
        for (var c = 0; c < channels; c++) {
            double squared = 0;
            double peak = 0;
            for (var i = 0; i < frames; i++) {
                var d = Math.abs((double) reference[c][i] - decoded.planes()[c][i]);
                squared += d * d;
                peak = Math.max(peak, d);
            }
            var rms = Math.sqrt(squared / frames);
            assertTrue(rms <= AacConformanceTest.RMS_LIMIT, name + " channel " + c + ": RMS " + rms);
            assertTrue(peak <= AacConformanceTest.PEAK_LIMIT, name + " channel " + c + ": peak " + peak);
        }
    }

    /**
     * The most samples per channel the decode may have beyond ffmpeg's: four HE-AAC frames of 2048 samples.
     */
    private static final int MAX_EXTRA = 8192;

    /**
     * Decodes a file through {@link Containers} and the registered decoder and requires the declared rate, the output
     * channel count, and every channel within the 16-bit conformance criterion of ffmpeg's decode of the same file.
     * ffmpeg's decode is read back from a file in order, and the decode is kept only up to the length it may have,
     * so that a feature-length 5.1 stream (750 MB of float samples per decode) fits the test heap.
     */
    static void assertLikeFfmpeg(String label, byte[] data, int rate, int channels) throws Exception {
        assertLikeFfmpeg(label, data, rate, channels, 0, 0, 0);
    }

    /**
     * Compares a decode with ffmpeg's as {@link #assertLikeFfmpeg(String, byte[], int, int)} does, from frame
     * {@code first} of ffmpeg's decode on, taking frames {@code fixedFrom} to {@code fixedTo} (exclusive) from
     * ffmpeg's fixed-point decoder ({@code aac_fixed}) instead of its float decoder, where the float decoder is shown
     * wrong.
     */
    private static void assertLikeFfmpeg(String label, byte[] data, int rate, int channels, int first, int fixedFrom,
                                         int fixedTo) throws Exception {
        var file = StreamingVectors.write(label.replaceAll("[^A-Za-z0-9._-]", "_"), data);
        try (var reference = FfmpegPcm.decode(file, file.resolveSibling(file.getFileName() + ".f32"), List.of());
             var fixed = fixedTo > fixedFrom ? FfmpegPcm.decode(file, file.resolveSibling(file.getFileName()
                     + ".fixed.f32"), List.of("-c:a", "aac_fixed")) : null) {
            if (fixed != null) {
                assertEquals(reference.samples(), fixed.samples(), label + " fixed-point decode length");
            }
            var frames = Math.toIntExact(reference.samples() / channels);
            var decoded = read(data, frames + MAX_EXTRA);
            assertEquals(rate, decoded.track().sampleRate(), label + " declared rate");
            assertEquals(channels, decoded.planes().length, label + " channels");
            // ffmpeg trims the priming and the padding an edit list or the fragments' durations name; the samples of
            // the decode it keeps are found at the offset that matches them best, within four HE-AAC frames
            var extra = decoded.length() - frames;
            assertTrue(extra >= 0 && extra <= MAX_EXTRA, label + " decoded length " + decoded.length() + " for "
                    + frames);
            // the first second of every channel, read ahead for the offset search
            var head = new float[Math.min(frames, 48000) * channels];
            for (var i = 0; i < head.length; i++) {
                head[i] = reference.next();
            }
            var offset = 0;
            var best = Double.POSITIVE_INFINITY;
            for (var candidate = 0; candidate <= extra; candidate++) {
                double squared = 0;
                for (var i = 0; i < head.length / channels; i++) {
                    var d = (double) head[i * channels] - decoded.planes()[0][i + candidate];
                    squared += d * d;
                }
                if (squared < best) {
                    best = squared;
                    offset = candidate;
                }
            }
            var squared = new double[channels];
            var peak = new double[channels];
            for (var i = 0; i < frames; i++) {
                for (var c = 0; c < channels; c++) {
                    var expected = i * channels + c < head.length ? head[i * channels + c] : reference.next();
                    if (fixed != null) {
                        var substitute = fixed.next();
                        if (i >= fixedFrom && i < fixedTo) {
                            expected = substitute;
                        }
                    }
                    if (i < first) {
                        continue;
                    }
                    var d = Math.abs((double) expected - decoded.planes()[c][i + offset]);
                    squared[c] += d * d;
                    peak[c] = Math.max(peak[c], d);
                }
            }
            for (var c = 0; c < channels; c++) {
                var rms = Math.sqrt(squared[c] / (frames - first));
                assertTrue(rms <= AacConformanceTest.RMS_LIMIT, label + " channel " + c + ": RMS " + rms);
                assertTrue(peak[c] <= AacConformanceTest.PEAK_LIMIT, label + " channel " + c + ": peak " + peak[c]);
            }
        }
    }

    /**
     * A decode kept up to a capacity: the track, the planes of the first {@code min(length, capacity)} samples of
     * each channel, and the decoded length.
     */
    private record Bounded(AudioTrack track, float[][] planes, long length) {
    }

    /**
     * Decodes a file as {@link #read(byte[])} does, keeping at most {@code capacity} samples of each channel, with
     * the channel count of the first buffer.
     */
    private static Bounded read(byte[] data, int capacity) throws Exception {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(data))) {
            var track = (AudioTrack) demuxer.tracks().getFirst();
            var planes = new float[1][][];
            var length = new long[1];
            try (var decoder = AudioDecoders.create(track)) {
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    Codecs.decode(decoder, packet, buffer -> {
                        assertEquals(track.sampleRate(), buffer.sampleRate(), "buffer rate");
                        if (planes[0] == null) {
                            planes[0] = new float[buffer.channels()][capacity];
                        }
                        var kept = (int) Math.max(0, Math.min(buffer.frames(), capacity - length[0]));
                        for (var c = 0; c < Math.min(planes[0].length, buffer.channels()); c++) {
                            System.arraycopy(buffer.plane(c), 0, planes[0][c], (int) length[0], kept);
                        }
                        length[0] += buffer.frames();
                    });
                }
            }
            return new Bounded(track, planes[0], length[0]);
        }
    }

    /**
     * Streams of production encoders: HE-AAC v1 and v2 stereo and HE-AAC 5.1 CMAF of the CTA WAVE test content (the
     * initialization segment followed by the media segments), and the Fraunhofer HE-AAC 5.1 and 7.1 (channel
     * configuration 12) segments of the DASH-IF multichannel audio test vectors (the feature-length 5.1 one in
     * {@link #productionFeatureLength()}).
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "cta-wave-caac-he_aac-at6-2023-04-27.zip, 48000, 2",
            "cta-wave-caac-he_aac_v2-at7-2023-04-27.zip, 48000, 2",
            "cta-wave-camc-he_aac-at12-2023-04-27.zip, 48000, 6",
            "dashif-mca-fhg-heaac-6ch_ident_48kHz-en-11s-6-heaac-160000bps_seg.mp4, 48000, 6",
            "dashif-mca-fhg-heaac-8chID-en-14s-8-heaac-256000bps_seg.mp4, 48000, 8"
    })
    @DisplayName("decodes the fragmented MP4 of production encoders within the conformance criterion")
    void production(String vector, int rate, int channels) throws Exception {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var data = vector.endsWith(".zip") ? StreamingVectors.cmaf(vector)
                : Fixtures.read(com.github.auties00.smalt.testkit.Conformance.vector(vector));
        assertLikeFfmpeg(vector.replace(".zip", ".mp4"), data, rate, channels);
    }

    /**
     * The 653 s HE-AAC 5.1 stream of the DASH-IF vectors, against ffmpeg's decode but in two places:
     * <ul>
     * <li>the first block (2048 samples) is left out: its first half overlaps a frame before the first, which the
     *     standard does not define; Smalt takes the first frame's own window shape for it, as the ISO/IEC 14496-26
     *     ed-2 reference decoder does, where ffmpeg takes the sine shape (both surround channels part by 6.3e-5
     *     there, one sample each);</li>
     * <li>block 778 (frames 1593344 to 1595391) is taken from ffmpeg's fixed-point decoder: there ffmpeg's float
     *     decoder parts from every other decoder in 223 samples of the centre channel (up to 1.95e-4 from Smalt),
     *     while its fixed-point decoder agrees with Smalt within 4e-5 and libxaac (commit 2fbadd57, 16-bit output)
     *     agrees with Smalt within 3.6 LSB16 and with the float decoder only within 8.5 LSB16 there (in the centre
     *     channel of blocks 777 and 779 it agrees with both within 2.5 LSB16).</li>
     * </ul>
     */
    @org.junit.jupiter.api.Test
    @DisplayName("decodes the 653 s HE-AAC 5.1 stream within the conformance criterion")
    void productionFeatureLength() throws Exception {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var vector = "dashif-mca-fhg-heaac-ED-CM-5.1-DVD_length_fixed-en-653s-6-heaac-67000bps_seg.mp4";
        assertLikeFfmpeg(vector, Fixtures.read(com.github.auties00.smalt.testkit.Conformance.vector(vector)), 48000, 6,
                2048, 778 * 2048, 779 * 2048);
    }
}
