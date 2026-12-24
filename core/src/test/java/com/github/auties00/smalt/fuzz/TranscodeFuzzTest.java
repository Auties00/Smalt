package com.github.auties00.smalt.fuzz;

import com.code_intelligence.jazzer.junit.FuzzTest;
import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.audio.AudioReaderOptions;
import com.github.auties00.smalt.audio.process.Biquad;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.fuzz.Fuzz;
import com.github.auties00.smalt.testkit.fuzz.FuzzMedia;
import com.github.auties00.smalt.testkit.fuzz.FuzzPackets;
import com.github.auties00.smalt.testkit.fuzz.FuzzRun;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.transcode.AudioTranscodeOptions;
import com.github.auties00.smalt.transcode.Fade;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.SilenceTrim;
import com.github.auties00.smalt.transcode.TranscodeInput;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.TranscodeOutput;
import com.github.auties00.smalt.transcode.TranscodeResult;
import com.github.auties00.smalt.transcode.Transcoder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Fuzz targets of the transcodes that read several files or change the timing: a concatenation of the files an
 * input holds, separated by {@code FUZZ-TAG}, a combination of them as separate inputs written to two outputs, and
 * one file through the speed, pitch, filter, fade and silence steps. Every output must decode back to the duration
 * the transcode reports.
 */
class TranscodeFuzzTest {
    /**
     * The most files a fuzz input is split into.
     */
    private static final int MAX_FILES = 4;

    @FuzzTest
    void concat(byte[] data) throws Exception {
        var run = Fuzz.start("transcode concat");
        var sources = new ArrayList<MediaSource>();
        var files = split(data, FuzzPackets.MARKER);
        for (var part : files) {
            sources.add(MediaSource.of(part));
        }
        var options = TranscodeOptions.of(OutputContainer.WAV).toBuilder().limits(Fuzz.FILE_LIMITS)
                .audio(AudioTranscodeOptions.builder().codec(Codec.PCM_F32LE).build()).build();
        var sink = MediaSink.memory();
        Throwing.ifPresent(transcode(run, true, files, () -> Transcoder.concat(sources, sink, options)), result -> {
            check(run, sink.toByteArray(), result);
            run.output();
        });
    }

    @FuzzTest
    void combine(byte[] data) throws Exception {
        var run = Fuzz.start("transcode combine");
        var inputs = new ArrayList<TranscodeInput>();
        var files = split(data, FuzzPackets.MARKER);
        for (var part : files) {
            inputs.add(TranscodeInput.of(MediaSource.of(part)));
        }
        var first = MediaSink.memory();
        var second = MediaSink.memory();
        var options = TranscodeOptions.of(OutputContainer.MATROSKA).toBuilder().limits(Fuzz.FILE_LIMITS).noVideo()
                .audio(AudioTranscodeOptions.builder().allTracks().codec(Codec.PCM_S16LE).build()).build();
        var outputs = List.of(new TranscodeOutput(first, options), new TranscodeOutput(second, options.toBuilder()
                .audio(AudioTranscodeOptions.builder().codec(Codec.PCM_S16LE).sampleRate(8_000).build()).build()));
        Throwing.ifPresent(transcode(run, false, files, () -> Transcoder.transcode(inputs, outputs)), results -> {
            if (results.size() != 2) {
                throw new AssertionError("two outputs gave " + results.size() + " results");
            }
            // the reader decodes the first track only, while the result reports the longest of all tracks
            if (results.getFirst().streams().size() == 1 && results.getFirst().streams().getFirst().track().codec()
                    == Codec.PCM_S16LE) {
                check(run, first.toByteArray(), results.getFirst());
            }
            run.output();
        });
    }

    @FuzzTest
    void effects(byte[] data) throws Exception {
        var run = Fuzz.start("transcode effects");
        var audio = AudioTranscodeOptions.builder().codec(Codec.PCM_F32LE);
        var job = TranscodeOptions.of(OutputContainer.WAV).toBuilder().limits(Fuzz.FILE_LIMITS);
        if (run.sampled(data, 0, 3)) {
            job.speed(1.5);
            audio.pitch(0.8);
        }
        if (run.sampled(data, 1, 3)) {
            audio.filters(List.of(Biquad.highPass(100), Biquad.peaking(1_000, 1, 6)))
                    .fades(List.of(Fade.in(10_000), Fade.out(20_000)));
        }
        if (run.sampled(data, 2, 3)) {
            job.silenceTrim(SilenceTrim.shorteningPauses(10_000));
        }
        var options = job.audio(audio.build()).build();
        var sink = MediaSink.memory();
        Throwing.ifPresent(transcode(run, false, List.of(data),
                () -> Transcoder.transcode(MediaSource.of(data), sink, options)), result -> {
            check(run, sink.toByteArray(), result);
            run.output();
        });
    }

    /**
     * Runs a transcode as a step. An {@link IllegalArgumentException} is a finding, unless the target can see for
     * itself that it asked for what {@link Transcoder} documents as an argument error: audio of files without an
     * audio track, or a concatenation of files with different tracks.
     *
     * @param run the run
     * @param concatenated whether the files are concatenated
     * @param files the files
     * @param action the transcode
     */
    private static <T> Optional<T> transcode(FuzzRun run, boolean concatenated, List<byte[]> files,
                                             Throwing.Supplier<T> action) throws Exception {
        try {
            return run.value("transcode", action);
        } catch (IllegalArgumentException exception) {
            var kinds = new ArrayList<List<TrackKind>>();
            for (var file : files) {
                kinds.add(kinds(file));
            }
            if (kinds.stream().noneMatch(tracks -> tracks.contains(TrackKind.AUDIO))) {
                run.accept("transcode-without-audio", exception);
            } else if (concatenated && kinds.stream().distinct().count() > 1) {
                run.accept("concat-of-different-tracks", exception);
            } else {
                throw exception;
            }
            return Optional.empty();
        }
    }

    /**
     * {@return the kinds of the tracks of a file, in order; none for a file no demuxer opens, such as a picture}
     */
    private static List<TrackKind> kinds(byte[] file) throws IOException, InterruptedException {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file), DemuxerOptions.builder()
                .limits(Fuzz.FILE_LIMITS).build())) {
            return demuxer.tracks().stream().map(Track::kind).toList();
        } catch (MediaException exception) {
            return List.of();
        }
    }

    /**
     * Checks that an output decodes to finite samples and to the duration its transcode reports.
     */
    private static void check(FuzzRun run, byte[] output, TranscodeResult result) throws IOException,
            InterruptedException {
        var frames = 0L;
        int rate;
        try (var reader = AudioReader.open(MediaSource.of(output), AudioReaderOptions.builder()
                .limits(Fuzz.FILE_LIMITS.toBuilder().maxFrames(Integer.MAX_VALUE).build()).build())) {
            rate = reader.sampleRate();
            for (var block = reader.read(); block != null; block = reader.read()) {
                frames += block.frames();
                FuzzMedia.touch(run, block);
            }
        } catch (MediaException exception) {
            throw new AssertionError("the output does not decode", exception);
        }
        var micros = Math.round(frames * 1e6 / rate);
        if (Math.abs(micros - result.durationMicros()) > 1_000_000L / rate + 1) {
            throw new AssertionError("the output holds " + micros + " us, the transcode reports "
                    + result.durationMicros());
        }
    }

    /**
     * Splits a fuzz input at a marker into at most {@value #MAX_FILES} files.
     */
    private static List<byte[]> split(byte[] data, byte[] marker) {
        var parts = new ArrayList<byte[]>();
        var start = 0;
        for (var index = 0; index + marker.length <= data.length && parts.size() < MAX_FILES - 1; index++) {
            if (Arrays.equals(data, index, index + marker.length, marker, 0, marker.length)) {
                parts.add(Arrays.copyOfRange(data, start, index));
                start = index + marker.length;
                index = start - 1;
            }
        }
        parts.add(Arrays.copyOfRange(data, start, data.length));
        return parts;
    }
}
