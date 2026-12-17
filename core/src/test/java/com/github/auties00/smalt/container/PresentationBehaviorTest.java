package com.github.auties00.smalt.container;

import com.github.auties00.smalt.container.dash.DashDemuxer;
import com.github.auties00.smalt.container.hls.HlsDemuxer;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.container.DemuxerAsserts;
import com.github.auties00.smalt.testkit.container.DemuxerAsserts.SeekPrecision;
import com.github.auties00.smalt.testkit.container.PresentationSamples;
import com.github.auties00.smalt.testkit.io.InterruptedReaders;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Runs the HLS and DASH demuxers through the I/O behavior harness ({@link DemuxerAsserts}): the manifest of each
 * presentation {@link PresentationSamples} packages from the committed samples is the source whose behavior varies,
 * and its segments are read through a resolver over the directory they are written to. Each is compared with its
 * golden dump under {@code src/test/resources/dumps/presentations}. Cues that started before a seek target and are
 * still shown are returned first, and a transport stream restarts every track at the earliest of their key frames
 * (the I-frame playlist's partial audio included), so the seeks are checked at or before the target.
 */
@DisplayName("HLS and DASH demuxers under every source behavior")
class PresentationBehaviorTest {
    static Stream<String> presentations() {
        return PresentationSamples.names().stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("presentations")
    @DisplayName("presentations: identical packets under every source behavior, clean faults, contract seeks")
    void presentation(String name) throws Exception {
        var sample = PresentationSamples.of(name, Long.MAX_VALUE);
        var manifest = PresentationSamples.write(sample, Scratch.directory("presentation-behavior").resolve(name));
        var options = DemuxerOptions.builder().dataReferences(DataReferenceResolver.directory(manifest.getParent()))
                .build();
        DemuxerAsserts.of("presentations/" + name, sample.manifestBytes())
                .factory(source -> name.startsWith("dash") ? new DashDemuxer(source, options)
                        : new HlsDemuxer(source, options))
                .seekPrecision(SeekPrecision.AT_OR_BEFORE)
                .run();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("presentations")
    @DisplayName("presentations: an interrupt while a segment loads leaves the demuxer unusable")
    void interrupted(String name) throws Exception {
        var sample = PresentationSamples.of(name, Long.MAX_VALUE);
        var manifest = PresentationSamples.write(sample, Scratch.directory("presentation-interrupt").resolve(name));
        var files = DataReferenceResolver.directory(manifest.getParent());
        var interrupt = new boolean[1];
        DataReferenceResolver resolver = reference -> {
            var resolved = files.resolve(reference);
            if (resolved.isEmpty()) {
                return resolved;
            }
            var file = resolved.get();
            return Optional.of(new MediaSource() {
                @Override
                public long size() {
                    return file.size();
                }

                @Override
                public int read(long position, byte[] buffer, int offset, int length) throws IOException,
                        InterruptedException {
                    if (interrupt[0]) {
                        interrupt[0] = false;
                        throw new InterruptedException("injected interrupt");
                    }
                    return file.read(position, buffer, offset, length);
                }

                @Override
                public void close() {
                    file.close();
                }
            });
        };
        var options = DemuxerOptions.builder().dataReferences(resolver).build();
        for (var seek : new boolean[]{false, true}) {
            try (var demuxer = name.startsWith("dash") ? new DashDemuxer(MediaSource.of(sample.manifestBytes()), options)
                    : new HlsDemuxer(MediaSource.of(sample.manifestBytes()), options)) {
                if (seek && !demuxer.isSeekable()) {
                    continue;
                }
                demuxer.read();
                var target = Math.max(0, demuxer.durationMicros() * 2 / 3);
                InterruptedReaders.check(name + (seek ? " seek" : " read"), () -> interrupt[0] = true, seek ? () -> {
                    demuxer.seek(target);
                    return null;
                } : demuxer::read, demuxer::read, () -> demuxer.seek(0), demuxer::durationMicros);
                interrupt[0] = false;
                assertFalse(demuxer.tracks().isEmpty(), "the tracks are still listed");
            }
        }
    }
}
