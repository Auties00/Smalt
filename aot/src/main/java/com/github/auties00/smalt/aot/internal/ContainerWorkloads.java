package com.github.auties00.smalt.aot.internal;

import com.github.auties00.smalt.Media;
import com.github.auties00.smalt.aot.TrainingFamily;
import com.github.auties00.smalt.aot.TrainingWorkload;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.loudness.LoudnessNormalization;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.dash.DashDemuxer;
import com.github.auties00.smalt.container.hls.HlsDemuxer;
import com.github.auties00.smalt.container.packaging.PackageOutput;
import com.github.auties00.smalt.container.packaging.Packager;
import com.github.auties00.smalt.container.packaging.PackagingOptions;
import com.github.auties00.smalt.container.packaging.Rendition;
import com.github.auties00.smalt.container.wav.WavMuxer;
import com.github.auties00.smalt.container.wav.WavMuxerOptions;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.ByteArrayMediaSink;
import com.github.auties00.smalt.io.DataReference;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.subtitle.SubtitleCue;
import com.github.auties00.smalt.subtitle.SubtitleMarkup;
import com.github.auties00.smalt.subtitle.Subtitles;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.transcode.AudioTranscodeOptions;
import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.transcode.SilenceTrim;
import com.github.auties00.smalt.transcode.TranscodeInput;
import com.github.auties00.smalt.transcode.TranscodeOptions;
import com.github.auties00.smalt.transcode.Transcoder;
import com.github.auties00.smalt.transcode.VideoTranscodeOptions;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;

import static com.github.auties00.smalt.aot.internal.WorkloadFactory.file;

/**
 * Creates the {@link TrainingFamily#TRANSCODE} workloads of the containers the other workloads leave out: the PCM,
 * AAC, IEC 61937 and elementary audio files, Ogg, MPEG-TS, merged and concatenated inputs, the text subtitle files,
 * and HLS and DASH presentations.
 */
final class ContainerWorkloads {
    /**
     * The sampling rate of the synthetic PCM tracks.
     */
    private static final int RATE = 48000;

    /**
     * Prevents instantiation.
     */
    private ContainerWorkloads() {
        throw new AssertionError();
    }

    /**
     * Returns the factories of the workloads.
     *
     * @return the factories, in order
     */
    static List<WorkloadFactory> factories() {
        return List.of(
                file("containers-audio", ContainerWorkloads::audio),
                file("containers-video", ContainerWorkloads::video),
                file("joined-inputs", ContainerWorkloads::joinedInputs),
                file("subtitle-files", ContainerWorkloads::subtitles),
                file("streaming-presentations", ContainerWorkloads::presentations));
    }

    /**
     * Returns a workload that writes and reads audio files: 16-bit PCM as AIFF and CAF; AAC packets as ADTS and CAF;
     * Opus packets in a WAVE file, self-delimited; AC-3 and AAC as IEC 61937 bursts in WAVE files; and that reads the
     * files of the Opus, Vorbis and FLAC in Ogg, raw FLAC, MP3, AMR and AC-3 in Matroska that the transcoder wrote once
     * from a synthetic M4A.
     *
     * @return the workload
     */
    private static TrainingWorkload audio() throws IOException, MediaException, InterruptedException {
        var m4a = SyntheticFiles.m4a(2);
        var aac = read(m4a);
        var big = pcm(Codec.PCM_S16BE, true);
        var transcoded = new ArrayList<byte[]>();
        var opus = transcode(m4a, TranscodeOptions.of(OutputContainer.OGG));
        var ac3 = transcode(m4a, TranscodeOptions.of(OutputContainer.MATROSKA).toBuilder()
                .audio(AudioTranscodeOptions.encode(Codec.AC3)).build());
        var opusTracks = read(opus);
        var ac3Tracks = read(ac3);
        for (var output : List.of(
                TranscodeOptions.of(OutputContainer.OGG).toBuilder()
                        .audio(AudioTranscodeOptions.encode(Codec.VORBIS)).build(),
                TranscodeOptions.of(OutputContainer.OGG_FLAC), TranscodeOptions.of(OutputContainer.FLAC),
                TranscodeOptions.of(OutputContainer.MP3), TranscodeOptions.of(OutputContainer.AMR))) {
            transcoded.add(transcode(m4a, output));
        }
        transcoded.add(opus);
        transcoded.add(ac3);
        return TrainingWorkload.of("containers-audio", () -> {
            for (var format : List.of(ContainerFormat.AIFF, ContainerFormat.CAF)) {
                readAll(write(format, big));
            }
            for (var format : List.of(ContainerFormat.ADTS, ContainerFormat.CAF)) {
                readAll(write(format, aac));
            }
            for (var file : transcoded) {
                readAll(file);
            }
            readAll(wav(opusTracks, WavMuxerOptions.defaults()));
            readAll(wav(ac3Tracks, WavMuxerOptions.forIec61937()));
            readAll(wav(aac, WavMuxerOptions.builder().encapsulation(WavMuxerOptions.Encapsulation.IEC61937_EXTENSIBLE)
                    .build()));
        });
    }

    /**
     * Returns a workload that writes the H.264 and AAC packets of a synthetic MP4 as MPEG-TS and Matroska, reads them
     * back, and joins two MP4 files into a Matroska file, copying their streams.
     *
     * @return the workload
     */
    private static TrainingWorkload video() throws IOException, MediaException, InterruptedException {
        var mp4 = SyntheticFiles.mp4(320, 180, 2);
        var stream = read(mp4);
        var concat = TranscodeOptions.of(OutputContainer.MATROSKA).toBuilder().video(VideoTranscodeOptions.copy())
                .audio(AudioTranscodeOptions.copy()).build();
        return TrainingWorkload.of("containers-video", () -> {
            readAll(write(ContainerFormat.MPEG_TS, stream));
            readAll(write(ContainerFormat.MATROSKA, stream));
            var sink = MediaSink.memory();
            Transcoder.transcode(List.of(TranscodeInput.concat(List.of(MediaSource.of(mp4), MediaSource.of(mp4)))),
                    sink, concat);
            readAll(sink.toByteArray());
        });
    }

    /**
     * Returns a workload of the transcodes of {@link #joinedJobs}: inputs merged and files concatenated, with their
     * streams re-encoded.
     *
     * @return the workload
     */
    private static TrainingWorkload joinedInputs() throws IOException, MediaException, InterruptedException {
        var mp4 = SyntheticFiles.mp4(320, 180, 2);
        var m4a = SyntheticFiles.m4a(2);
        var flac = transcode(m4a, TranscodeOptions.of(OutputContainer.FLAC).toBuilder()
                .audio(AudioTranscodeOptions.encode(Codec.FLAC).toBuilder().sampleRate(RATE).build()).build());
        var jobs = joinedJobs(mp4, m4a, flac);
        return TrainingWorkload.of("joined-inputs", () -> {
            for (var job : jobs) {
                var sink = MediaSink.memory();
                Transcoder.transcode(job.inputs(), sink, job.options());
                Blackhole.consume(sink.toByteArray().length);
            }
        });
    }

    /**
     * A transcode of several inputs.
     *
     * @param inputs the inputs, merged when there are several
     * @param options the output container and stream options
     */
    record JoinedJob(List<TranscodeInput> inputs, TranscodeOptions options) {
    }

    /**
     * Returns the transcodes of the joined inputs workload: the video of an MP4 merged with the audio of an M4A as
     * Matroska, the video copied and the audio re-encoded as Opus with its leading and trailing silence trimmed; an
     * M4A and a FLAC file of another sampling rate concatenated as an M4A, re-encoded as AAC with two-pass loudness
     * normalization; and an MP4 concatenated with itself as an MP4, its video re-encoded and its audio copied.
     *
     * @param mp4 an MP4 file of H.264 video and AAC audio
     * @param m4a an M4A file of 44.1 kHz AAC audio
     * @param flac a FLAC file of 48 kHz audio
     * @return the inputs and options of the three transcodes, in that order
     */
    static List<JoinedJob> joinedJobs(byte[] mp4, byte[] m4a, byte[] flac) {
        var merge = TranscodeOptions.of(OutputContainer.MATROSKA).toBuilder()
                .video(VideoTranscodeOptions.copy().toBuilder().input(0).build())
                .audio(AudioTranscodeOptions.encode(Codec.OPUS).toBuilder().input(1).build())
                .silenceTrim(SilenceTrim.defaults()).build();
        var audio = TranscodeOptions.of(OutputContainer.M4A).toBuilder()
                .audio(AudioTranscodeOptions.encode(Codec.AAC).toBuilder()
                        .loudnessNormalization(LoudnessNormalization.ebuR128()).build()).build();
        var video = TranscodeOptions.of(OutputContainer.MP4).toBuilder()
                .video(VideoTranscodeOptions.encode(Codec.H264).toBuilder().maxShortEdge(90).build())
                .audio(AudioTranscodeOptions.copy()).build();
        return List.of(
                new JoinedJob(List.of(TranscodeInput.of(MediaSource.of(mp4)), TranscodeInput.of(MediaSource.of(m4a))),
                        merge),
                new JoinedJob(List.of(TranscodeInput.concat(List.of(MediaSource.of(m4a), MediaSource.of(flac)))),
                        audio),
                new JoinedJob(List.of(TranscodeInput.concat(List.of(MediaSource.of(mp4), MediaSource.of(mp4)))),
                        video));
    }

    /**
     * Returns a workload that writes synthetic cues with markup as SubRip, WebVTT, ASS and TTML files and reads each
     * back.
     *
     * @return the workload
     */
    private static TrainingWorkload subtitles() {
        var cues = new ArrayList<SubtitleCue>();
        for (var index = 0; index < 40; index++) {
            var start = index * 1_500_000L;
            var text = index % 3 == 0 ? "<i>Line " + index + "</i>\nsecond <b>row</b>" : "Cue number " + index;
            cues.add(SubtitleCue.of(start, start + 1_200_000L, text));
        }
        var formats = List.of(ContainerFormat.SUBRIP, ContainerFormat.WEBVTT, ContainerFormat.ASS,
                ContainerFormat.TTML);
        return TrainingWorkload.of("subtitle-files", () -> {
            for (var format : formats) {
                var sink = MediaSink.memory();
                Subtitles.write(cues, SubtitleMarkup.SUBRIP, format, sink);
                Blackhole.consume(Subtitles.read(MediaSource.of(sink.toByteArray())).size());
            }
        });
    }

    /**
     * Writes tracks and packets as a WAVE file.
     *
     * @param tracks the tracks and packets
     * @param options the options of the WAVE muxer
     * @return the file
     */
    private static byte[] wav(Tracks tracks, WavMuxerOptions options) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        var sink = MediaSink.memory();
        try (var muxer = new WavMuxer(sink, options)) {
            for (var track : tracks.tracks()) {
                muxer.addTrack(track);
            }
            for (var packet : tracks.packets()) {
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }

    /**
     * Returns a workload that packages a synthetic MP4 as an HLS presentation of MPEG-TS segments and as a DASH
     * presentation of fragmented MP4 segments, in memory, and reads every packet of each presentation back.
     *
     * @return the workload
     * @throws IOException if reading the source or writing the sink fails
     * @throws MediaException if the encoder fails
     * @throws InterruptedException if the thread is interrupted
     */
    private static TrainingWorkload presentations() throws IOException, MediaException, InterruptedException {
        var mp4 = SyntheticFiles.mp4(320, 180, 4);
        return TrainingWorkload.of("streaming-presentations", () -> {
            for (var options : List.of(PackagingOptions.hls(), PackagingOptions.dash())) {
                var files = new HashMap<String, ByteArrayMediaSink>();
                PackageOutput output = name -> files.computeIfAbsent(name, ignored -> MediaSink.memory());
                var result = Packager.pack(List.of(Rendition.of(MediaSource.of(mp4))), output, options);
                var resolver = new DataReferenceResolver() {
                    @Override
                    public Optional<MediaSource> resolve(DataReference reference) {
                        var file = files.get(reference.fileName());
                        return file == null ? Optional.empty() : Optional.of(MediaSource.of(file.toByteArray()));
                    }
                };
                var demuxerOptions = DemuxerOptions.builder().dataReferences(resolver).build();
                var entry = result.masterPlaylist().or(result::manifest).orElseThrow();
                var source = MediaSource.of(files.get(entry).toByteArray());
                try (Demuxer demuxer = result.masterPlaylist().isPresent() ? new HlsDemuxer(source, demuxerOptions)
                        : new DashDemuxer(source, demuxerOptions)) {
                    for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                        Blackhole.consume(packet.size());
                    }
                }
            }
        });
    }

    /**
     * The tracks and packets of a file.
     *
     * @param packets the packets, in file order
     */
    record Tracks(List<Track> tracks, List<Packet> packets) {
    }

    /**
     * Reads every track and packet of a file.
     *
     * @return the tracks and packets
     */
    static Tracks read(byte[] file) throws IOException, MediaException, InterruptedException {
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            var packets = new ArrayList<Packet>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                packets.add(packet);
            }
            return new Tracks(List.copyOf(demuxer.tracks()), List.copyOf(packets));
        }
    }

    /**
     * Probes a file and reads every packet of it.
     *
     */
    private static void readAll(byte[] file) throws IOException, MediaException, InterruptedException {
        Blackhole.consume(Media.probe(MediaSource.of(file)).hashCode());
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file))) {
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                Blackhole.consume(packet.size());
            }
        }
    }

    /**
     * Writes tracks and packets in a container format.
     *
     * @param stream the tracks and packets
     * @return the file
     */
    static byte[] write(ContainerFormat format, Tracks stream) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded,
            InterruptedException {
        var sink = MediaSink.memory();
        try (var muxer = Containers.openMuxer(format, sink)) {
            for (var track : stream.tracks()) {
                muxer.addTrack(track);
            }
            for (var packet : stream.packets()) {
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }

    /**
     * Transcodes a file.
     *
     * @return the transcoded file
     */
    private static byte[] transcode(byte[] file, TranscodeOptions options) throws IOException, MediaException,
            InterruptedException {
        var sink = MediaSink.memory();
        try (var in = MediaSource.of(file)) {
            Transcoder.transcode(in, sink, options);
        }
        return sink.toByteArray();
    }

    /**
     * Returns a track of two seconds of synthetic stereo music as 16-bit PCM, in packets of 4096 frames.
     *
     * @param codec {@link Codec#PCM_S16LE} or {@link Codec#PCM_S16BE}
     * @param bigEndian whether the samples are big endian
     * @return the track and its packets
     */
    static Tracks pcm(Codec codec, boolean bigEndian) {
        var planes = SyntheticAudio.music(RATE, 2);
        var track = AudioTrack.builder().id(1).codec(codec).timeBase(new Rational(1, RATE)).sampleRate(RATE)
                .layout(ChannelLayout.STEREO).build();
        var packets = new ArrayList<Packet>();
        var frames = planes[0].length;
        for (var start = 0; start < frames; start += 4096) {
            var count = Math.min(4096, frames - start);
            var data = new byte[count * 4];
            for (var frame = 0; frame < count; frame++) {
                for (var channel = 0; channel < 2; channel++) {
                    var value = (int) Math.round(Math.clamp(planes[channel][start + frame], -1f, 1f) * 32767);
                    var at = (frame * 2 + channel) * 2;
                    data[at + (bigEndian ? 1 : 0)] = (byte) value;
                    data[at + (bigEndian ? 0 : 1)] = (byte) (value >> 8);
                }
            }
            packets.add(new Packet(1, data, start, start, count, true));
        }
        return new Tracks(List.of(track), List.copyOf(packets));
    }
}
