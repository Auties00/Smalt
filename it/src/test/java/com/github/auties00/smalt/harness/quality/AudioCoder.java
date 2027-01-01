package com.github.auties00.smalt.harness.quality;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioEncoder;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.aac.AacEncoder;
import com.github.auties00.smalt.audio.aac.AacEncoderOptions;
import com.github.auties00.smalt.audio.aac.AacProfile;
import com.github.auties00.smalt.audio.ac3.Ac3Encoder;
import com.github.auties00.smalt.audio.ac3.Ac3EncoderOptions;
import com.github.auties00.smalt.audio.ac3.Eac3Encoder;
import com.github.auties00.smalt.audio.ac3.Eac3EncoderOptions;
import com.github.auties00.smalt.audio.mp3.Mp3Encoder;
import com.github.auties00.smalt.audio.mp3.Mp3EncoderOptions;
import com.github.auties00.smalt.audio.opus.OpusEncoder;
import com.github.auties00.smalt.audio.opus.OpusEncoderOptions;
import com.github.auties00.smalt.audio.vorbis.VorbisEncoder;
import com.github.auties00.smalt.audio.vorbis.VorbisEncoderOptions;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.transcode.OutputContainer;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

/**
 * One mode of an audio encoder and the reference encoder it is compared with, both in Matroska.
 *
 * @param format the codec and the mode, the format part of the case ids
 * @param codec the codec
 * @param decoder the ffmpeg decoder that decodes the files of both encoders
 * @param settings the settings, bitrates in kbit/s or qualities, of both encoders
 * @param engine makes Smalt's encoder at a setting
 * @param reference returns the ffmpeg options of the reference encoder at a setting
 * @param judged what is compared
 */
record AudioCoder(String format, Codec codec, String decoder, List<Integer> settings,
                  IntFunction<AudioEncoder> engine, IntFunction<List<String>> reference, Judged judged) {
    /** What of the decoded sound is compared. */
    enum Judged {
        /** The levels of the bands and the audible noise. */
        NOISE,
        /** Those, and the level of the upper half of the band, which both encoders have the decoder rebuild. */
        NOISE_AND_REBUILT_BAND,
        /**
         * The levels of the bands only: this encoder has the decoder rebuild a band or the stereo image from parameters
         * and the reference encoder does not, so the difference of the samples says nothing.
         */
        LEVELS
    }

    private static final int RATE = Sounds.RATE;

    private static final ChannelLayout STEREO = ChannelLayout.STEREO;

    /** {@return the encoders and modes compared} */
    static List<AudioCoder> all() {
        return List.of(
                new AudioCoder("mp3/cbr", Codec.MP3, "mp3float", List.of(64, 96, 128, 192), rate -> new Mp3Encoder(
                        Mp3EncoderOptions.ofConstantBitrate(rate * 1000).toBuilder().format(RATE, STEREO).build()),
                        rate -> List.of("-c:a", "libmp3lame", "-b:a", rate + "k"), Judged.NOISE),
                new AudioCoder("mp3/vbr", Codec.MP3, "mp3float", List.of(6, 4, 2, 0), quality -> new Mp3Encoder(
                        Mp3EncoderOptions.ofVariableBitrate(quality).toBuilder().format(RATE, STEREO).build()),
                        quality -> List.of("-c:a", "libmp3lame", "-q:a", Integer.toString(quality)), Judged.NOISE),
                new AudioCoder("opus/audio", Codec.OPUS, "libopus", List.of(32, 64, 96, 160), rate -> new OpusEncoder(
                        OpusEncoderOptions.builder().format(RATE, 2).bitrate(rate * 1000).build()),
                        rate -> List.of("-c:a", "libopus", "-b:a", rate + "k"), Judged.NOISE),
                new AudioCoder("vorbis/quality", Codec.VORBIS, "vorbis", List.of(0, 2, 4, 7), quality ->
                        new VorbisEncoder(VorbisEncoderOptions.ofQuality(quality).toBuilder().format(RATE, STEREO)
                                .build()),
                        quality -> List.of("-c:a", "libvorbis", "-q:a", Integer.toString(quality)), Judged.NOISE),
                new AudioCoder("aac/lc", Codec.AAC, "aac", List.of(64, 96, 128, 192), rate -> aac(AacProfile.LC, rate),
                        rate -> List.of("-c:a", "aac", "-b:a", rate + "k"), Judged.NOISE),
                // the encoder of Windows; 4 is ffmpeg's number of HE-AAC. It has no version 2, whose purpose is to be
                // better than version 1 at the lowest rates
                new AudioCoder("aac/he", Codec.AAC, "aac", List.of(24, 32, 48, 64), rate -> aac(AacProfile.HE, rate),
                        rate -> List.of("-c:a", "aac_mf", "-profile:a", "4", "-b:a", rate + "k"),
                        Judged.NOISE_AND_REBUILT_BAND),
                new AudioCoder("aac/he-v2", Codec.AAC, "aac", List.of(16, 24, 32, 48), rate -> aac(AacProfile.HE_V2,
                        rate), rate -> List.of("-c:a", "aac_mf", "-profile:a", "4", "-b:a", rate + "k"),
                        Judged.LEVELS),
                // no encoder of USAC is installed: its frequency domain coder has all of AAC-LC's tools and a better
                // entropy coder, so an AAC-LC encoder is what it must at least equal
                new AudioCoder("aac/usac", Codec.AAC, "aac", List.of(64, 96, 128, 192), rate -> aac(AacProfile.USAC,
                        rate), rate -> List.of("-c:a", "aac", "-b:a", rate + "k"), Judged.NOISE),
                new AudioCoder("ac3/cbr", Codec.AC3, "ac3", List.of(128, 192, 256, 384), rate -> new Ac3Encoder(
                        Ac3EncoderOptions.of(RATE, STEREO).toBuilder().bitrate(rate * 1000).build()),
                        rate -> List.of("-c:a", "ac3", "-b:a", rate + "k"), Judged.NOISE),
                eac3("eac3/default", true, Judged.LEVELS), eac3("eac3/no-extension", false, Judged.NOISE));
    }

    private static AudioCoder eac3(String format, boolean extension, Judged judged) {
        return new AudioCoder(format, Codec.EAC3, "eac3", List.of(96, 128, 192, 256), rate -> new Eac3Encoder(
                Eac3EncoderOptions.of(RATE, STEREO).toBuilder().bitrate(rate * 1000).spectralExtension(extension)
                        .build()), rate -> List.of("-c:a", "eac3", "-b:a", rate + "k"), judged);
    }

    /** {@return whether the decoder rebuilds a band from parameters} */
    boolean rebuilds() {
        return judged != Judged.NOISE;
    }

    /** {@return whether the reference encoder is part of Windows} */
    boolean needsWindows() {
        return reference.apply(settings.getFirst()).contains("aac_mf");
    }

    private static AudioEncoder aac(AacProfile profile, int rate) {
        return new AacEncoder(AacEncoderOptions.builder().format(RATE, STEREO).profile(profile).bitrate(rate * 1000)
                .build());
    }

    /** Encodes interleaved stereo samples with Smalt and writes the file. */
    void encode(float[] samples, int setting, Path output) throws Exception {
        var packets = new ArrayList<Packet>();
        try (var encoder = engine.apply(setting)) {
            var planes = new float[2][samples.length / 2];
            for (var i = 0; i < samples.length; i++) {
                planes[i & 1][i / 2] = samples[i];
            }
            Codecs.encode(encoder, new AudioBuffer(STEREO, RATE, planes, planes[0].length), packets::add);
            Codecs.finish(encoder, packets::add);
            var track = AudioTrack.builder().id(1).codec(codec).timeBase(new Rational(1, encoder.sampleRate()))
                    .sampleRate(encoder.sampleRate()).layout(encoder.layout())
                    .bitsPerSample(encoder.bitsPerSample());
            encoder.codecConfig().ifPresent(track::codecConfig);
            write(track.build(), packets, output);
        }
    }

    /** Writes the packets of a track of id 1 to a Matroska file. */
    static void write(AudioTrack track, List<Packet> packets, Path output) throws Exception {
        try (var sink = MediaSink.of(output); var muxer = Containers.openMuxer(OutputContainer.MATROSKA, sink)) {
            muxer.addTrack(track);
            for (var packet : packets) {
                muxer.writePacket(packet.withTrackId(1));
            }
            muxer.finish();
            sink.finish();
        }
    }

    /** Returns the file of the reference encoder. */
    Recipe reference(Recipe sound, int setting) {
        var arguments = new ArrayList<>(List.of("-v", "error", "-y", "-f", "f32le", "-ar", Integer.toString(RATE),
                "-ac", "2", "-i", "{0}"));
        arguments.addAll(reference.apply(setting));
        arguments.addAll(List.of("-fflags", "+bitexact", "{out}"));
        return Recipe.tool(Oracle.Tool.FFMPEG, "mka", List.of(sound), arguments.toArray(String[]::new));
    }
}
