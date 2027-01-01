package com.github.auties00.smalt.harness.reader;

import com.github.auties00.smalt.audio.AudioEncoderOptions;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.image.ops.Region;
import com.github.auties00.smalt.image.ops.ResizeFilter;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Reading;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.transcode.AudioTranscodeOptions;
import com.github.auties00.smalt.transcode.Fade;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.ScaleMode;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import com.github.auties00.smalt.transcode.VideoTranscodeOptions;
import com.github.auties00.smalt.video.VideoEncoderOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Pairs of transcoder options with a lossless output against the ffmpeg command that means the same, and the options of
 * the encoders that a transcode can set.
 */
@Tag("harness")
@Tag("harness-reader")
@DisplayName("Second reader: transcoder options")
class TranscodeOptionsReaderTest {
    /**
     * The least signal to noise ratio of resampled sound over ffmpeg's, in dB: both pass a tone of 1.25 kHz unchanged,
     * and the least accurate resampler of swresample is specified at a stop band of 16 bits, 96 dB.
     */
    private static final double SAME_SOUND = 60;

    /**
     * The least peak signal to noise ratio of a picture over ffmpeg's, in dB: 1.4 steps of 255 on average, for the
     * rounding of the two passes of a resize. The map asks for 45 dB.
     */
    private static final double SAME_PICTURE = 45;

    /** Slow tones on six channels, different on each. */
    private static final Recipe SOUND = Recipe.ffmpeg("wav", "-f", "lavfi", "-i", "aevalsrc=0.15*sin(2*PI*310*t)"
            + "|0.12*sin(2*PI*420*t)|0.14*sin(2*PI*530*t)|0.2*sin(2*PI*50*t)|0.1*sin(2*PI*740*t)|0.13*sin(2*PI*850*t)"
            + ":s=48000:c=5.1:d=2", "-c:a", "pcm_f32le");

    /**
     * Smooth moving shapes, which every resampling filter keeps, with sides that differ. At 25 frames a second every
     * time is a whole number of the milliseconds of Matroska, so that no tool rounds one frame up and the next down.
     */
    private static final Recipe PICTURES = Recipe.ffmpeg("mkv", "-f", "lavfi", "-i", "testsrc2=size=192x128:rate=25:"
            + "duration=2", "-vf", "gblur=sigma=6,format=yuv420p", "-c:v", "rawvideo");

    private enum SoundOption {
        /** 0.5 s to 1.6 s. */
        RANGE("atrim=0.5:1.6,asetpts=PTS-STARTPTS"),
        LAYOUT("pan=stereo|FL=FL+0.7071067811865476*FC+0.7071067811865476*BL"
                + "|FR=FR+0.7071067811865476*FC+0.7071067811865476*BR"),
        RATE("aresample=32000:resampler=soxr:precision=28"),
        FADE("afade=in:st=0:d=0.3"),
        GAIN("volume=-4.5dB");

        /** What means the same to ffmpeg, in the order the transcoder documents. */
        private final String filter;

        SoundOption(String filter) {
            this.filter = filter;
        }
    }

    /** Every length is a whole number of frames at both rates, since ffmpeg counts a fade in frames. */
    private enum PictureOption {
        RANGE("trim=0.48:1.52,setpts=PTS-STARTPTS"),
        CROP("crop=160:96:16:24"),
        SIZE("scale=w=iw/2:h=ih/2:flags=bicubic+accurate_rnd+full_chroma_int"),
        RATE("fps=25/2"),
        FADE("fade=in:st=0:d=0.48");

        private final String filter;

        PictureOption(String filter) {
            this.filter = filter;
        }
    }

    private static <E extends Enum<E>> List<Case<List<E>>> pairs(String format, E[] values) {
        var cases = new ArrayList<Case<List<E>>>();
        for (var first = 0; first < values.length; first++) {
            for (var second = first; second < values.length; second++) {
                cases.add(new Case<>(format, first == second ? values[first].name() : values[first] + "-"
                        + values[second], first == second ? List.of(values[first])
                        : List.of(values[first], values[second])));
            }
        }
        return cases;
    }

    @TestFactory
    @DisplayName("sound options in pairs give ffmpeg's samples")
    Stream<DynamicTest> sound() throws Exception {
        return Check.of(TranscodeOptionsReaderTest.class).cases("options", pairs("audio", SoundOption.values()),
                TranscodeOptionsReaderTest::sound);
    }

    private static void sound(List<SoundOption> options, CaseRun run) throws Exception {
        var input = Corpus.file(SOUND);
        var audio = AudioTranscodeOptions.encode(Codec.PCM_F32LE).toBuilder();
        var all = TranscodeOptions.of(OutputContainer.WAV).toBuilder();
        for (var option : options) {
            switch (option) {
                case RANGE -> all.range(500_000, 1_600_000);
                case LAYOUT -> audio.layout(ChannelLayout.STEREO);
                case RATE -> audio.sampleRate(32_000);
                case FADE -> audio.fades(List.of(Fade.in(300_000)));
                case GAIN -> audio.gainDb(-4.5);
            }
        }
        var name = "options-" + String.join("-", options.stream().map(Enum::name).toList());
        var ours = Scratch.directory("reader").resolve(name + ".wav");
        Transcoder.transcode(input, ours, all.audio(audio.build()).build());
        var theirs = Scratch.directory("reader").resolve(name + "-ffmpeg.wav");
        run.ask(Oracle.Tool.FFMPEG, "-v", "warning", "-stats", "-y", "-i", input.toString(), "-af", String.join(",",
                options.stream().map(option -> option.filter).toList()), "-c:a", "pcm_f32le", theirs.toString());
        var mine = Reading.of(run, ours);
        var other = Reading.of(run, theirs);
        for (var field : List.of("sample_rate", "channels", "codec_name")) {
            TrackRules.equal(run, field, mine.text(0, field), other.text(0, field));
        }
        var left = mine.decode(run, ours, 0).samples();
        var right = other.decode(run, theirs, 0).samples();
        // a resampler may end a sample earlier or later
        run.expect("length", Math.abs(left[0].length - right[0].length) <= (options.contains(SoundOption.RATE) ? 1
                : 0), left[0].length + " samples, ffmpeg " + right[0].length);
        for (var channel = 0; channel < Math.min(left.length, right.length); channel++) {
            var ratio = Content.ratio(right[channel], 0, left[channel]);
            run.expect("samples", ratio >= SAME_SOUND, "channel " + channel + ": " + ratio + " dB");
        }
    }

    @TestFactory
    @DisplayName("picture options in pairs give ffmpeg's pictures")
    Stream<DynamicTest> pictures() throws Exception {
        return Check.of(TranscodeOptionsReaderTest.class).cases("options", pairs("video", PictureOption.values()),
                TranscodeOptionsReaderTest::pictures);
    }

    private static void pictures(List<PictureOption> options, CaseRun run) throws Exception {
        var input = Corpus.file(PICTURES);
        var video = VideoTranscodeOptions.encode(Codec.RAW_VIDEO).toBuilder().filter(ResizeFilter.BICUBIC);
        var all = TranscodeOptions.of(OutputContainer.MATROSKA).toBuilder();
        for (var option : options) {
            switch (option) {
                case RANGE -> all.range(480_000, 1_520_000);
                case CROP -> video.crop(new Region(16, 24, 160, 96));
                case SIZE -> video.size(options.contains(PictureOption.CROP) ? 80 : 96, options.contains(
                        PictureOption.CROP) ? 48 : 64, ScaleMode.EXACT);
                case RATE -> video.frameRate(new Rational(25, 2));
                case FADE -> video.fades(List.of(Fade.in(480_000)));
            }
        }
        var name = "options-video-" + String.join("-", options.stream().map(Enum::name).toList());
        var ours = Scratch.directory("reader").resolve(name + ".mkv");
        Transcoder.transcode(input, ours, all.video(video.build()).noAudio().build());
        var theirs = Scratch.directory("reader").resolve(name + "-ffmpeg.mkv");
        run.ask(Oracle.Tool.FFMPEG, "-v", "warning", "-stats", "-y", "-i", input.toString(), "-vf", String.join(",",
                options.stream().map(option -> option.filter).toList()), "-c:v", "rawvideo", theirs.toString());
        var mine = Reading.of(run, ours);
        var other = Reading.of(run, theirs);
        for (var field : List.of("width", "height", "pix_fmt")) {
            TrackRules.equal(run, field, mine.text(0, field), other.text(0, field));
        }
        var left = mine.packets(0);
        var right = other.packets(0);
        run.expect("frames", left.size() == right.size(), left.size() + " frames, ffmpeg " + right.size());
        var times = new TrackRules.Mismatch();
        for (var index = 0; index < Math.min(left.size(), right.size()); index++) {
            times.add(Math.abs(left.get(index).pts() - right.get(index).pts()) <= 0.001 + 1e-6, index,
                    right.get(index).pts(), left.get(index).pts());
        }
        times.state(run, "times");
        if (!mine.text(0, "width").equals(other.text(0, "width"))) {
            return;
        }
        var first = raw(run, ours);
        var second = raw(run, theirs);
        var size = Integer.parseInt(mine.text(0, "width")) * Integer.parseInt(mine.text(0, "height")) * 3 / 2;
        var least = Double.POSITIVE_INFINITY;
        for (var start = 0; start + size <= Math.min(first.length, second.length); start += size) {
            var sum = 0.0;
            for (var index = start; index < start + size; index++) {
                var difference = (first[index] & 0xFF) - (second[index] & 0xFF);
                sum += difference * difference;
            }
            least = Math.min(least, sum == 0 ? Double.POSITIVE_INFINITY : 10 * Math.log10(255.0 * 255 * size / sum));
        }
        run.measure("psnr", least);
        run.expect("pictures", least >= SAME_PICTURE, least + " dB for the worst picture");
    }

    private static byte[] raw(CaseRun run, java.nio.file.Path file) throws Exception {
        return run.judge(Oracle.Tool.FFMPEG, "-v", "error", "-i", file.toString(), "-fps_mode", "passthrough", "-f",
                "rawvideo", "-");
    }

    /**
     * One option of an encoder.
     *
     * @param setter its setter
     * @param transcoder the builder of the transcoder's options
     */
    record Option(String setter, Class<?> transcoder) {
    }

    @TestFactory
    @DisplayName("every option of an encoder is one of the transcoder")
    Stream<DynamicTest> reach() throws Exception {
        var cases = new ArrayList<Case<Option>>();
        for (var setter : setters(AudioEncoderOptions.Builder.class)) {
            cases.add(new Case<>("audio", setter, new Option(setter, AudioTranscodeOptions.Builder.class)));
        }
        for (var setter : setters(VideoEncoderOptions.Builder.class)) {
            cases.add(new Case<>("video", setter, new Option(setter, VideoTranscodeOptions.Builder.class)));
        }
        return Check.of(TranscodeOptionsReaderTest.class).cases("reach", cases, (option, run) -> {
            // two setters in one, in the encoder options
            var names = option.setter().equals("format") ? List.of("sampleRate", "layout") : List.of(option.setter());
            // the transcoder asks for alpha itself when the pictures have it, and takes the ratio of the source: its
            // options say what else to do
            if (option.transcoder() == VideoTranscodeOptions.Builder.class) {
                names = names.equals(List.of("alpha")) ? List.of("flatten") : names.equals(List.of(
                        "sampleAspectRatio")) ? List.of("sampleAspect") : names;
            }
            run.expect("reachable", all(option.transcoder()).containsAll(names), "no setter " + names + " in "
                    + option.transcoder().getName());
        });
    }

    private static java.util.Set<String> all(Class<?> builder) {
        var names = new TreeSet<String>();
        Arrays.stream(builder.getMethods()).filter(method -> method.getReturnType() == builder).forEach(method -> names
                .add(method.getName()));
        return names;
    }

    /** {@return the setters that take a value; the others put a default back} */
    private static TreeSet<String> setters(Class<?> builder) {
        var names = new TreeSet<String>();
        Arrays.stream(builder.getMethods()).filter(method -> method.getReturnType() == builder
                && method.getParameterCount() > 0).forEach(method -> names.add(method.getName()));
        return names;
    }
}
