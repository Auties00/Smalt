package com.github.auties00.smalt.harness.reader;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.property.Streams;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Harmless;
import com.github.auties00.smalt.testkit.harness.Reading;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.transcode.OutputContainer;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** The rules of the second reader for files that another check makes: the structured fuzzing. */
public final class SecondReader {
    private SecondReader() {
        throw new AssertionError();
    }

    /**
     * States that ffprobe and ffmpeg read a track as it was written: its fields, its packets, what they decode to, and
     * no warning but those of {@link Control} and {@link Harmless}.
     *
     * @param run the run
     * @param container the container
     * @param stream the first track of its kind, as it was given to the muxer
     * @param tracks all tracks of the file
     * @param file the file
     * @param block the seconds by which the whole file is moved, one short block of Vorbis, 0 for a file that is not
     */
    public static void written(CaseRun run, OutputContainer container, Streams.Encoded stream, List<Track> tracks,
                               Path file, double block) throws Exception {
        var codec = stream.track().codec();
        if (codec == Codec.AV1 && container.format() == ContainerFormat.MPEG_TS) {
            // ffprobe reads none there; the mux cases ask GPAC
            return;
        }
        // ffprobe needs more than two frames behind a tag to find the format
        Skip.when(container == OutputContainer.ADTS && stream.packets().size()
                < 3, "input:no-judge", "ffprobe does not know ADTS by fewer than three frames");
        var reading = Reading.of(run, file);
        var index = reading.stream(stream.track() instanceof VideoTrack ? "video" : "audio", 0);
        run.expect("stream", index >= 0, "ffprobe finds no stream of the kind");
        if (index < 0 || !TrackRules.named(run, container, reading, index)) {
            return;
        }
        TrackRules.codec(run, container, codec, reading.text(index, "codec_name"));
        TrackRules.kind(run, container, stream.track(), reading, index);
        if (codec == Codec.OPUS && container.format() == ContainerFormat.MATROSKA && stream.track() instanceof AudioTrack
                audio && audio.codecConfig().isPresent()) {
            // RFC 7845 section 5.1 and the Opus mapping of Matroska: CodecDelay is the pre-skip of the header
            var head = audio.codecConfig().get();
            TrackRules.equal(run, "opus.delay", String.valueOf(head[10] & 0xFF | (head[11] & 0xFF) << 8), reading.text(
                    index, "initial_padding"));
        }
        if (!codec.isPcm()) {
            TrackRules.packets(run, container, stream, reading, index, Transformed.is(container, codec), block);
        }
        var control = new ArrayList<>(Harmless.of(reading, file));
        for (var track : tracks) {
            // the tool reads the whole file, and warns about the other track too
            control.addAll(Control.warnings(container, track.codec(), track instanceof AudioTrack audio ? audio.layout()
                    .orElseThrow().channels() == 1 ? "mono" : "stereo" : null));
        }
        Reading.expectQuiet(run, "warning", reading.warnings(), control);
        MuxReaderTest.stored(run, container, stream, index, file);
        if (whole(stream) && (container.format() != ContainerFormat.AIFF || codec == Codec.PCM_S16LE
                || !"pcm_s16le".equals(reading.text(index, "codec_name")))) {
            Content.state(run, container, stream, reading, index, file, control);
        }
    }

    /**
     * {@return whether the rules on the content can judge a stream: they count whole frames, which a coded sound that
     * is cut within its last one does not have, and compare waveforms, of which one or two frames are too little}
     */
    private static boolean whole(Streams.Encoded stream) {
        var packets = stream.packets();
        return stream.track() instanceof VideoTrack || List.of(Codec.FLAC, Codec.ALAC).contains(stream.track().codec())
                || stream.track().codec().isPcm() || packets.size() > 2 && packets.getLast().duration() >= packets.get(1)
                .duration() - 1;
    }

    /**
     * States that a copy keeps what ffmpeg's copy keeps.
     *
     * @param run the run
     * @param container the container of the copy
     * @param input the file
     * @param file the copy, which has the first track of each kind
     * @param artists the artists of the input
     */
    public static void copied(CaseRun run, OutputContainer container, Path input, Path file, List<String> artists)
            throws Exception {
        var before = Reading.of(run, input);
        Skip.when(container == OutputContainer.WAV && before.stream("audio", 0)
                >= 0 && "opus".equals(before.text(before.stream("audio", 0), "codec_name")), "input:no-judge",
                "ffprobe 8.0 does not know the tag of Opus in WAV");
        for (var kind : List.of("audio", "video")) {
            var stream = before.stream(kind, 0);
            Skip.when(stream >= 0 && before.text(stream, "codec_name") == null || stream >= 0 && input.toString().endsWith(".wav")
                    && "opus".equals(before.text(stream, "codec_name")), "input:no-judge", "ffprobe 8.0 does not know the"
                    + " codec of the original in its container");
        }
        var name = file.getFileName().toString();
        RemuxReaderTest.judge(run, container, input, before, file, name.substring(0, name.lastIndexOf(
                '.')), null, 1, artists);
    }
}
