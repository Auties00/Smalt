package com.github.auties00.smalt.audio.behavior;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioWriter;
import com.github.auties00.smalt.audio.AudioWriterOptions;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.io.InterruptedWriters;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.transcode.OutputContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Audio writers with the encoders of this module under interrupts: every write and the finish, interrupted at each
 * write to the sink in turn, has no effect, may be repeated or followed by another call, and the file equals the one
 * of an uninterrupted run.
 */
@DisplayName("audio writers with mpeg encoders under interrupts")
final class MpegAudioWriterInterruptTest {
    /**
     * The fields that only hold scratch between calls or what earlier calls owe the muxer.
     */
    private static final Set<String> CACHES = Set.of("AudioWriter.converted", "AudioWriter.mixed",
            "AudioWriter.resampled", "AudioWriter.block", "AudioWriter.resamplerSaved", "AudioWriter.owed",
            "AudioWriter.polling", "CallOutput.owed", "FrameEncoder.frameWriter", "FrameEncoder.counter",
            "FrameEncoder.sink", "EncoderSession.frames",
            // AAC: the per-frame helpers, which keep nothing from one frame to the next
            "EncoderEngine.writer", "EncoderChannel.coder", "EncoderChannel.mdct", "EncoderChannel.longTns",
            "EncoderChannel.shortTns", "SbrEncoderElement.writer", "SbrEncoderElement.scratch",
            // AMR: the frame array and the per-frame search and quantizer helpers
            "AmrEncoder.frame", "EncoderCore.codebook", "GainQuantizer.modes", "Lsp.lpc", "WbEncoder.filters",
            "WbEncoder.lpc", "WbEncoder.isfQuantizer", "WbEncoder.pitch", "WbEncoder.acelp", "WbEncoder.gainQuantizer",
            "WbEncoder.params",
            // TS: the buffer each transport packet is built in whole
            "TsMuxer.packet");

    private static final int RATE = 48000;

    private static final int BLOCK = 1500;

    static Stream<Arguments> cases() {
        return Stream.of(Arguments.of(OutputContainer.MATROSKA, Codec.AC3),
                Arguments.of(OutputContainer.MP4, Codec.AC3),
                Arguments.of(OutputContainer.MATROSKA, Codec.EAC3),
                Arguments.of(OutputContainer.MP4, Codec.EAC3),
                Arguments.of(OutputContainer.M4A, Codec.AAC),
                Arguments.of(OutputContainer.ADTS, Codec.AAC),
                Arguments.of(OutputContainer.MPEG_TS, Codec.AAC),
                Arguments.of(OutputContainer.MATROSKA, Codec.AAC),
                Arguments.of(OutputContainer.AMR, Codec.AMR_NB),
                Arguments.of(OutputContainer.AMR, Codec.AMR_WB));
    }

    private static InterruptedWriters.Scenario<AudioWriter> scenario(OutputContainer container, Codec codec) {
        var options = AudioWriterOptions.of(RATE, ChannelLayout.STEREO).toBuilder().codec(codec).build();
        List<Throwing.Consumer<AudioWriter>> calls = new ArrayList<>();
        for (var index = 0; index < 5; index++) {
            var block = block(index);
            calls.add(writer -> writer.write(block));
        }
        var late = block(9);
        return new InterruptedWriters.Scenario<>(sink -> AudioWriter.open(sink, container, options), List.of(),
                List.copyOf(calls), writer -> writer.write(late), AudioWriter::finish, true, CACHES, false, true);
    }

    private static AudioBuffer block(int index) {
        var planes = new float[2][BLOCK];
        for (var frame = 0; frame < BLOCK; frame++) {
            planes[0][frame] = (float) Math.sin((frame + index * BLOCK) * 0.05) * 0.5f;
            planes[1][frame] = (float) Math.cos((frame + index * 31) * 0.021) * 0.25f;
        }
        return new AudioBuffer(ChannelLayout.STEREO, RATE, planes, BLOCK);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("cases")
    @DisplayName("each write and the finish is atomic, on a seekable sink and on a stream")
    void atomic(OutputContainer container, Codec codec) throws Exception {
        var scenario = scenario(container, codec);
        InterruptedWriters.assertAtomic("AudioWriter " + codec + " to " + container, scenario, true);
        InterruptedWriters.assertAtomic("AudioWriter " + codec + " to " + container, scenario, false);
    }
}
