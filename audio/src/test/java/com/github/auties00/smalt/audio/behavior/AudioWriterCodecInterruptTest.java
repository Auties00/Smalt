package com.github.auties00.smalt.audio.behavior;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioWriter;
import com.github.auties00.smalt.audio.AudioWriterOptions;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.ogg.OggMuxer;
import com.github.auties00.smalt.container.ogg.OggMuxerOptions;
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
 * Interrupts an audio writer that encodes with the encoders of this module at every call of its sink: each write
 * and the finish has its whole effect or none, and the finish is taken back whole through the checkpoints of the
 * encoder and of the muxer.
 */
@DisplayName("audio writers with real encoders under interrupts")
final class AudioWriterCodecInterruptTest {
    /**
     * The fields that may differ after a call that was taken back: scratch memory, the saved twin of the
     * resampler, what earlier calls owed, and the scratch of the encoders.
     */
    private static final Set<String> CACHES = Set.of("AudioWriter.converted", "AudioWriter.mixed",
            "AudioWriter.resampled", "AudioWriter.block", "AudioWriter.resamplerSaved", "AudioWriter.owed",
            "AudioWriter.polling", "CallOutput.owed", "FlacFrameEncoder.wideSide", "FlacFrameEncoder.windowed",
            "FlacFrameEncoder.autoc", "FlacFrameEncoder.rootAutoc", "FlacFrameEncoder.lpCoefficients",
            "FlacFrameEncoder.levinsonScratch", "FlacFrameEncoder.lpcError", "FlacFrameEncoder.quantized",
            "FlacFrameEncoder.fixedErrors", "FlacFrameEncoder.partitionSums", "FlacFrameEncoder.partitionRawBits",
            "FlacFrameEncoder.parameterScratch", "FlacFrameEncoder.rawBitsScratch", "FlacFrameEncoder.writer",
            "FlacFrameEncoder.slots", "FlacFrameEncoder.windows", "FlacMd5.buffer", "AlacEncoder.writer",
            "AlacElementEncoder.mixU", "AlacElementEncoder.mixV", "AlacElementEncoder.predictorU",
            "AlacElementEncoder.predictorV", "AlacElementEncoder.shiftUV", "OggCrc.scratch",
            "Mp3AnalysisFilterbank.sums", "Mp3AnalysisFilterbank.folded", "Mp3AnalysisFilterbank.slot",
            "Mp3FrameEncoder.quantizers", "Mp3FrameEncoder.mainData", "Mp3FrameEncoder.sideInfo",
            "Mp3FrameEncoder.lengths", "Mp3FrameEncoder.mixedShortLines", "Mp3FrameEncoder.shortEnergies",
            "Mp3FrameEncoder.shortThresholds", "Mp3FrameEncoder.intensityLines", "Mp3FrameEncoder.intensityEnergy",
            "Mp3FrameEncoder.intensityThreshold", "Mp3FrameEncoder.positions", "Mp3FrameEncoder.intensityBand",
            "Mp3Psychoacoustics.powers", "Mp3Psychoacoustics.shortScratch", "Psy.work", "Psy.seed", "Psy.sumN",
            "Psy.sumX", "Psy.sumXX", "Psy.sumY", "Psy.sumXY", "Psy.positionStack", "Psy.amplitudeStack",
            "Floor1Encoder.fits", "ResidueEncoder.interleaved", "VorbisAnalyzer.couplingScratch",
            "VorbisAnalyzer.blobWriters", "VorbisAnalyzer.blobPosts", "VorbisAnalyzer.interpolated",
            "VorbisAnalyzer.blobBytes", "VorbisAnalyzer.choice", "Envelope.vec", "EncoderCodebook.point",
            "ForwardMdct.work", "PowerSpectrum.c", "PowerSpectrum.ch", "PowerSpectrum.out", "CeltEncoder.bands",
            "CeltEncoder.coarseScratch", "CeltEncoder.pitchScratch", "OpusStreamEncoder.enc",
            "OpusEncoder.packetBuffer", "OpusEncoder.int24Frame", "OpusEncoder.floatFrame", "OpusEncoder.shortFrame");

    private static final int RATE = 16000;

    private static final int BLOCK = 1500;

    static Stream<Arguments> cases() {
        return Stream.of(Arguments.of(OutputContainer.FLAC, Codec.FLAC, true, false),
                Arguments.of(OutputContainer.OGG_FLAC, Codec.FLAC, true, false),
                Arguments.of(OutputContainer.MATROSKA, Codec.FLAC, true, false),
                Arguments.of(OutputContainer.CAF, Codec.ALAC, false, false),
                Arguments.of(OutputContainer.M4A, Codec.ALAC, true, false),
                Arguments.of(OutputContainer.MP3, Codec.MP3, true, false),
                Arguments.of(OutputContainer.MATROSKA, Codec.MP3, true, false),
                Arguments.of(OutputContainer.OGG_FLAC, Codec.FLAC, true, true),
                Arguments.of(OutputContainer.MP3, Codec.MP3, true, true),
                Arguments.of(OutputContainer.OGG, Codec.VORBIS, true, false),
                Arguments.of(OutputContainer.WEBM, Codec.VORBIS, true, false),
                Arguments.of(OutputContainer.OGG, Codec.VORBIS, true, true),
                Arguments.of(OutputContainer.OGG, Codec.OPUS, true, false),
                Arguments.of(OutputContainer.WEBM, Codec.OPUS, true, false),
                Arguments.of(OutputContainer.OGG, Codec.OPUS, true, true));
    }

    private static InterruptedWriters.Scenario<AudioWriter> scenario(OutputContainer container, Codec codec,
                                                                     boolean convert) {
        // Opus takes no 22.05 kHz: its converted case feeds 44.1 kHz, which the writer resamples to 48 kHz
        var rate = convert && codec == Codec.OPUS ? 44100 : RATE;
        var builder = AudioWriterOptions.of(rate, ChannelLayout.STEREO).toBuilder().codec(codec);
        if (convert && codec != Codec.OPUS) {
            // resampled to another rate and mixed down to one channel before the encoder
            builder.outputSampleRate(22050).outputLayout(ChannelLayout.MONO);
        }
        var options = builder.build();
        List<Throwing.Consumer<AudioWriter>> calls = new ArrayList<>();
        for (var index = 0; index < 5; index++) {
            var block = block(index, rate);
            calls.add(writer -> writer.write(block));
        }
        var late = block(9, rate);
        // an Ogg muxer of its own, whose serial numbers are fixed rather than random, so that runs compare
        InterruptedWriters.Opener<AudioWriter> opener = container.format() == ContainerFormat.OGG
                ? sink -> AudioWriter.open(new OggMuxer(sink, OggMuxerOptions.builder().serial(0x5EED).build()), options)
                : sink -> AudioWriter.open(sink, container, options);
        return new InterruptedWriters.Scenario<>(opener, List.of(),
                List.copyOf(calls), writer -> writer.write(late), AudioWriter::finish, true, CACHES, false, true);
    }

    /**
     * {@return a block of stereo samples that differs with its index}
     *
     * @param index the index of the block
     */
    private static AudioBuffer block(int index, int rate) {
        var planes = new float[2][BLOCK];
        for (var frame = 0; frame < BLOCK; frame++) {
            planes[0][frame] = (float) Math.sin((frame + index * BLOCK) * 0.05) * 0.5f;
            planes[1][frame] = (float) Math.cos((frame + index * 31) * 0.021) * 0.25f;
        }
        return new AudioBuffer(ChannelLayout.STEREO, rate, planes, BLOCK);
    }

    @ParameterizedTest(name = "{0} {1}, converted: {3}")
    @MethodSource("cases")
    @DisplayName("each write and the finish is atomic, on a seekable sink and, where the format allows, on a stream")
    void atomic(OutputContainer container, Codec codec, boolean stream, boolean convert) throws Exception {
        var scenario = scenario(container, codec, convert);
        InterruptedWriters.assertAtomic("AudioWriter " + codec + " to " + container, scenario, true);
        if (stream) {
            InterruptedWriters.assertAtomic("AudioWriter " + codec + " to " + container, scenario, false);
        }
    }
}
