package com.github.auties00.smalt.harness.reader;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioDecoders;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.property.Streams;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Harmless;
import com.github.auties00.smalt.testkit.harness.Reading;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.video.VideoDecoders;
import com.github.auties00.smalt.video.VideoFrame;

import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The rules of the content: ffmpeg's decode of the file against the decode of the packets that were written, by Smalt's
 * decoder, which the conformance suites hold to the reference decoders.
 */
final class Content {
    /**
     * The least signal to noise ratio of ffmpeg's decode over Smalt's, in dB. Two decoders of a lossy codec differ by
     * their rounding: ISO/IEC 14496-26 allows an AAC decoder an error of 2^-15 / sqrt(12) of full scale, 86 dB under
     * the sines of the streams; the noise that a decoder makes up (noise substitution, comfort noise) has no such
     * bound, so what is asked is only that the waveform is the same, sample by sample, in every channel.
     */
    private static final double SAME_WAVEFORM = 20;

    private Content() {
        throw new AssertionError();
    }

    /** States the rules for one stream of a file. */
    static void state(CaseRun run, OutputContainer container, Streams.Encoded stream, Reading reading, int index,
                      Path file) throws Exception {
        state(run, container, stream, reading, index, file, List.of());
    }

    /**
     * States the rules for one stream of a file of several.
     *
     * @param others the warnings that ffmpeg gives about the other streams, for it reads the whole file
     */
    static void state(CaseRun run, OutputContainer container, Streams.Encoded stream, Reading reading, int index,
                      Path file, List<String> others) throws Exception {
        switch (stream.track()) {
            case VideoTrack video -> video(run, container, video, stream.packets(), index, file, others);
            case AudioTrack audio -> audio(run, container, audio, stream.packets(), reading, index, file, others);
            default -> {
            }
        }
    }

    private static void video(CaseRun run, OutputContainer container, VideoTrack track, List<Packet> packets, int index,
                              Path file, List<String> others)
            throws Exception {
        // the crop of the container is a field of its own; the pictures are compared as they are coded
        var read = Reading.pictures(run, file, index, "-apply_cropping", "codec");
        Reading.expectQuiet(run, "warning", read.getLast(), MuxReaderTest.with(Control.warnings(container, track.codec(),
                null), others));
        if (track.codec() == Codec.MJPEG) {
            Control.wholePictures(run, file);
        }
        if (!VideoDecoders.isSupported(track.codec()) || track.codec() == Codec.MJPEG
                || track.codec() == Codec.RAW_VIDEO) {
            // no decoder of the other codecs is in Smalt, JPEG leaves the inverse transform to the decoder, and the
            // layout of raw frames is one that ffmpeg unpacks
            var original = Sources.original(track.codec());
            var expected = original == null ? null : Reading.pictures(run, original, -1).getFirst();
            run.expect("pictures", expected == null ? read.getFirst().size() == packets.size()
                    : expected.equals(read.getFirst()), packets.size() + " written, " + read.getFirst().size()
                    + " decoded, of ffmpeg's own file " + (expected == null ? "none" : expected.size()));
            return;
        }
        var expected = new ArrayList<String>();
        try (var decoder = VideoDecoders.create(track)) {
            Throwing.Consumer<VideoFrame> output = frame -> expected.add(TrackRules.md5(planes(frame)));
            for (var packet : packets) {
                Codecs.decode(decoder, packet, output);
            }
            Codecs.finish(decoder, output);
        }
        run.expect("pictures", expected.equals(read.getFirst()), "the decoded pictures differ: " + expected.size()
                + " written, " + read.getFirst().size() + " decoded, the first at " + first(expected, read.getFirst()));
    }

    private static int first(List<String> expected, List<String> actual) {
        var index = 0;
        while (index < Math.min(expected.size(), actual.size()) && expected.get(index).equals(actual.get(index))) {
            index++;
        }
        return index;
    }

    /** {@return the samples of a frame as ffmpeg's framemd5 hashes them: the planes without padding, little endian} */
    static byte[] planes(VideoFrame frame) {
        var out = new ByteArrayOutputStream();
        switch (frame.picture()) {
            case YuvPicture yuv -> {
                plane(out, yuv.y(), yuv.yStride(), yuv.width(), yuv.height());
                plane(out, yuv.u(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
                plane(out, yuv.v(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
            }
            case Yuv16Picture yuv -> {
                plane(out, yuv.y(), yuv.yStride(), yuv.width(), yuv.height());
                plane(out, yuv.u(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
                plane(out, yuv.v(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
            }
            default -> throw new IllegalArgumentException(frame.picture().getClass().toString());
        }
        return out.toByteArray();
    }

    private static void plane(ByteArrayOutputStream out, byte[] plane, int stride, int width, int height) {
        for (var row = 0; row < height; row++) {
            out.write(plane, row * stride, width);
        }
    }

    private static void plane(ByteArrayOutputStream out, short[] plane, int stride, int width, int height) {
        for (var row = 0; row < height; row++) {
            for (var column = 0; column < width; column++) {
                out.write(plane[row * stride + column]);
                out.write(plane[row * stride + column] >> 8);
            }
        }
    }

    private static void audio(CaseRun run, OutputContainer container, AudioTrack track, List<Packet> packets,
                              Reading reading, int index, Path file, List<String> others) throws Exception {
        var decoded = reading.decode(run, file, index);
        var control = new ArrayList<>(Control.warnings(container, track.codec(), track.layout().orElseThrow()
                .channels() == 1 ? "mono" : "stereo"));
        control.addAll(Harmless.of(reading, file));
        control.addAll(others);
        var original = Sources.original(track.codec());
        if (original != null) {
            // what ffmpeg says about the file the packets came from
            var source = Reading.of(run, original);
            control.addAll(source.decode(run, original, source.stream("audio", 0)).warnings());
        }
        Reading.expectQuiet(run, "warning", decoded.warnings(), control);
        if (!AudioDecoders.isSupported(track.codec())) {
            run.expect("samples", decoded.frames() > 0, "nothing decoded");
            return;
        }
        var written = decode(track, packets);
        var skip = track.codec() == Codec.OPUS ? 0 : TrackRules.priming(track);
        var speakers = reading.speakers(index);
        var frames = written[0].length - skip;
        var samples = reading.presented(file, index, decoded.samples(), frames);
        var untold = switch (container.format()) {
            case ADTS, AMR, WAV, MPEG_TS -> true;
            default -> false;
        };
        if (untold && samples[0].length != frames) {
            // these have no field for the delay of an encoder, so another decoder plays it: Smalt's leaves it out of
            // Opus by itself
            if (track.codec() == Codec.OPUS) {
                var priming = TrackRules.priming(track);
                samples = java.util.Arrays.stream(samples).map(plane -> java.util.Arrays.copyOfRange(plane,
                        Math.min(priming, plane.length), plane.length)).toArray(double[][]::new);
            } else {
                skip = 0;
            }
        }
        samples(run, written, skip, TrackRules.foldedNames(TrackRules.names(track.layout().orElseThrow())), samples,
                TrackRules.foldedNames(speakers));
    }

    /**
     * States the rules that decoded samples are the written ones: as many, at the same place, in the same channels.
     *
     * @param written the written samples, by channel
     * @param skip the first of them that is played
     * @param names the speakers of the written channels
     * @param read the samples of the other tool
     * @param speakers the speakers of its channels
     */
    static void samples(CaseRun run, double[][] written, long skip, List<String> names, double[][] read,
                        List<String> speakers) {
        var frames = written[0].length - skip;
        run.expect("samples", read[0].length == frames, "written " + frames + ", decoded " + read[0].length);
        for (var channel = 0; channel < written.length; channel++) {
            var other = speakers == null ? channel : speakers.indexOf(names.get(channel));
            if (other < 0 || other >= read.length) {
                run.expect("channel", false, names.get(channel) + " is not among " + speakers);
                continue;
            }
            var ratio = ratio(written[channel], (int) skip, read[other]);
            run.expect("waveform", ratio >= SAME_WAVEFORM, names.get(channel) + " is " + ratio
                    + " dB over its difference from what was written");
        }
    }

    /** {@return the signal to noise ratio of the common samples, in dB; infinite when they are equal} */
    static double ratio(double[] written, int skip, double[] read) {
        var signal = 0.0;
        var noise = 0.0;
        for (var index = 0; index < Math.min(written.length - skip, read.length); index++) {
            signal += written[index + skip] * written[index + skip];
            var difference = written[index + skip] - read[index];
            noise += difference * difference;
        }
        return noise == 0 ? signal > 0 ? Double.POSITIVE_INFINITY : 0 : 10 * Math.log10(signal / noise);
    }

    /** Decodes packets with Smalt's decoder. */
    static double[][] decode(AudioTrack track, List<Packet> packets) throws Exception {
        var blocks = new ArrayList<float[][]>();
        try (var decoder = AudioDecoders.create(track)) {
            Throwing.Consumer<AudioBuffer> output = buffer -> {
                var block = new float[buffer.channels()][];
                for (var channel = 0; channel < block.length; channel++) {
                    block[channel] = java.util.Arrays.copyOf(buffer.plane(channel), buffer.frames());
                }
                blocks.add(block);
            };
            for (var packet : packets) {
                Codecs.decode(decoder, packet, output);
            }
            Codecs.finish(decoder, output);
        }
        var frames = blocks.stream().mapToInt(block -> block[0].length).sum();
        var samples = new double[blocks.getFirst().length][frames];
        var position = 0;
        for (var block : blocks) {
            for (var channel = 0; channel < block.length; channel++) {
                for (var index = 0; index < block[channel].length; index++) {
                    samples[channel][position + index] = block[channel][index];
                }
            }
            position += block[0].length;
        }
        return samples;
    }
}
