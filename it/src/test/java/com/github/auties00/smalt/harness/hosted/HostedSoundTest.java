package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.transcode.OutputContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.util.EnumSet;
import java.util.Set;
import java.util.stream.Stream;

/** The hosted sounds of other makers play as the reference of their set, from every place and on every way to them. */
@Tag("harness")
@Tag("harness-hosted")
@DisplayName("Hosted sounds")
class HostedSoundTest {
    /** The containers with a form for AAC in all its object types. */
    private static final EnumSet<OutputContainer> AAC = EnumSet.of(OutputContainer.MP4, OutputContainer.MOV, OutputContainer.M4A,
            OutputContainer.FRAGMENTED_MP4, OutputContainer.MATROSKA, OutputContainer.CAF);

    /** Those that take some of them: their headers have no form for some rates and channels. */
    private static final EnumSet<OutputContainer> FRAMED = EnumSet.of(OutputContainer.WAV, OutputContainer.ADTS,
            OutputContainer.MPEG_TS);

    @TestFactory
    @DisplayName("the USAC sequences of ISO/IEC 23003-3")
    Stream<DynamicTest> usac() throws Exception {
        return Check.of(HostedSoundTest.class).cases("sound", UsacSet.cases(), (sequence, run) -> {
            var file = sequence.file();
            var played = SoundRules.play(run, file, "opens");
            if (played == null) {
                return;
            }
            SoundRules.length(run, file, played, "mp4/aac");
            if (sequence.reference().isPresent()) {
                SoundRules.plain(run, played, sequence.waveform(), sequence.closeness(), "reference");
            } else {
                // it plays the last packet to its end, and the rule on the length says where the file ends
                SoundRules.plain(run, played, Xaac.decode(run, file, 24).upTo(played.frames()), sequence.closeness(), "libxaac");
            }
            SoundRules.everywhere(run, file, played, AAC, Set.of(), false);
        });
    }

    @TestFactory
    @DisplayName("the AAC streams of ISO/IEC 14496-26")
    Stream<DynamicTest> aac() throws Exception {
        return Check.of(HostedSoundTest.class).cases("sound", AacSet.cases().stream().filter(stream -> stream.input().kept())
                .toList(), (stream, run) -> {
            var file = stream.file();
            var played = SoundRules.play(run, file, "opens");
            if (played == null) {
                return;
            }
            SoundRules.length(run, file, played, "mp4/aac");
            AacSet.judge(run, stream, played);
            SoundRules.everywhere(run, file, played, AAC, FRAMED, AacSet.NOISY.matcher(stream.name()).matches());
        });
    }

    @TestFactory
    @DisplayName("the streams of ISO/IEC 14496-26 in object types that Smalt leaves out are refused by name")
    Stream<DynamicTest> others() throws Exception {
        return Check.of(HostedSoundTest.class).cases("refused", AacSet.cases().stream().filter(stream -> !stream.input().kept())
                .toList(), (stream, run) -> {
            try (var reader = AudioReader.open(MediaSource.of(stream.file()))) {
                run.expect("unsupported", false, "it opens: " + reader.track());
            } catch (MediaException refusal) {
                run.expect("unsupported", refusal instanceof MediaException.Unsupported, "the refusal blames the file: " + refusal);
            }
        });
    }

    @TestFactory
    @DisplayName("the streams of ISO/IEC 11172-4 and 13818-4")
    Stream<DynamicTest> layers() throws Exception {
        return Check.of(HostedSoundTest.class).cases("sound", FileSet.layers(), (name, run) -> FileSet.layerThree(run, name));
    }

    @TestFactory
    @DisplayName("the files of other makers")
    Stream<DynamicTest> files() throws Exception {
        return Check.of(HostedSoundTest.class).cases("sound", FileSet.cases(), (name, run) -> FileSet.judge(run, name));
    }
}
