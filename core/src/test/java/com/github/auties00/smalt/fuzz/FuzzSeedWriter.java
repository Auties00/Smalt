package com.github.auties00.smalt.fuzz;

import com.github.auties00.smalt.audio.Ambisonics;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.container.Attachment;
import com.github.auties00.smalt.container.Chapter;
import com.github.auties00.smalt.container.ChapterEdition;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.aiff.AiffMuxer;
import com.github.auties00.smalt.container.matroska.MatroskaMuxer;
import com.github.auties00.smalt.container.caf.CafMuxer;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.container.mp4.Mp4MuxerOptions;
import com.github.auties00.smalt.container.raw.RawMuxer;
import com.github.auties00.smalt.container.wav.WavMuxer;
import com.github.auties00.smalt.container.ts.TsMuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.color.ColorProfile;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.metadata.TagWriteOptions;
import com.github.auties00.smalt.metadata.TrackTags;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.container.PresentationSamples;
import com.github.auties00.smalt.testkit.fuzz.FuzzPackets;
import com.github.auties00.smalt.testkit.fuzz.FuzzPresentations;
import com.github.auties00.smalt.testkit.fuzz.FuzzSeeds;
import com.github.auties00.smalt.testkit.subtitle.CaptionScript;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.SphericalVideo;
import com.github.auties00.smalt.track.StereoMode;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;
import com.github.auties00.smalt.video.RawPixelFormat;
import com.github.auties00.smalt.video.RawVideoFormat;
import com.github.auties00.smalt.track.VideoTrack;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.args;
import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.copy;
import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.ffmpeg;
import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.tone;
import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.vector;
import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.video;
import static com.github.auties00.smalt.testkit.fuzz.FuzzSeeds.write;

/**
 * Writes the committed seeds of the core fuzz targets (tools/fuzz/README.md): small files made by ffmpeg from
 * its synthetic sources and by Smalt itself. Runs only with {@code -Dsmalt.fuzz.writeSeeds=true}.
 */
@EnabledIfSystemProperty(named = "smalt.fuzz.writeSeeds", matches = "true",
        disabledReason = "[opt-in:fuzz-seeds] runs only with -Dsmalt.fuzz.writeSeeds=true")
class FuzzSeedWriter {
    /**
     * The seed of the low-latency playlist target: a request of part 1 of segment 4, then a playlist holding it.
     */
    private static final String LL_HLS_SEED = """
            _HLS_msn=4&_HLS_part=1
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:1
            #EXT-X-MEDIA-SEQUENCE:3
            #EXT-X-SERVER-CONTROL:CAN-BLOCK-RELOAD=YES,PART-HOLD-BACK=0.600000
            #EXT-X-PART-INF:PART-TARGET=0.200000
            #EXT-X-MAP:URI="v_video_init.mp4"
            #EXT-X-PART:DURATION=0.200000,URI="v_video_part00016.m4s",INDEPENDENT=YES
            #EXTINF:0.200000,
            v_video_00004.m4s
            #EXT-X-PART:DURATION=0.200000,URI="v_video_part00017.m4s",INDEPENDENT=YES
            #EXT-X-PART:DURATION=0.200000,URI="v_video_part00018.m4s"
            #EXT-X-PRELOAD-HINT:TYPE=PART,URI="v_video_part00019.m4s"
            """;

    private static final String SRT = "1\n00:00:00,000 --> 00:00:00,500\n<i>Hello</i> world\n\n"
            + "2\n00:00:00,600 --> 00:00:01,000\n{\\an8}second <b>cue</b>\n";

    private static final String VTT = "WEBVTT\n\nNOTE seed\n\nintro\n00:00.000 --> 00:00.500 align:start line:10%\n"
            + "<v Ann>Hello <c.yellow>there</c></v>\n\n00:00.600 --> 00:01.000\n<b>two</b> <ruby>x<rt>y</rt></ruby>\n";

    private static final String ASS_HEADER = "[Script Info]\nScriptType: v4.00+\nPlayResX: 384\nPlayResY: 288\n\n"
            + "[V4+ Styles]\nFormat: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, "
            + "BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, "
            + "Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\nStyle: Default,Arial,16,&Hffffff,&Hffffff,"
            + "&H0,&H0,0,0,0,0,100,100,0,0,1,1,0,2,10,10,10,0\n\n[Events]\nFormat: Layer, Start, End, Style, Name, "
            + "MarginL, MarginR, MarginV, Effect, Text\n";

    private static final String VTT_LAYOUT = "WEBVTT\n\nSTYLE\n::cue(.loud) { color: red; font: bold 6vh serif }\n"
            + "::cue(v[voice=\"Ann\"] > b, #intro) { background: rgba(0, 0, 0, 0.5) }\n\nREGION\nid:r width:40% lines:2 "
            + "regionanchor:0%,100% viewportanchor:10%,90% scroll:up";

    private static final String XMP = "<?xpacket begin=\"﻿\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n"
            + "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">"
            + "<rdf:Description rdf:about=\"\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" "
            + "xmlns:xmp=\"http://ns.adobe.com/xap/1.0/\" xmp:CreatorTool=\"seed\" xmp:Rating=\"3\">"
            + "<dc:title><rdf:Alt><rdf:li xml:lang=\"x-default\">Seed</rdf:li><rdf:li xml:lang=\"it\">Seme</rdf:li>"
            + "</rdf:Alt></dc:title><dc:subject><rdf:Bag><rdf:li>a</rdf:li><rdf:li>b</rdf:li></rdf:Bag></dc:subject>"
            + "<dc:creator><rdf:Seq><rdf:li>Smalt</rdf:li></rdf:Seq></dc:creator>"
            + "<xmp:Thumbnails rdf:parseType=\"Resource\"><xmp:format>JPEG</xmp:format></xmp:Thumbnails>"
            + "</rdf:Description></rdf:RDF></x:xmpmeta>\n<?xpacket end=\"w\"?>";

    @Test
    @DisplayName("copies a seed of every image format to the probe target, whose header readers live in core")
    void imageHeaders() throws IOException {
        var images = Path.of("..", "image", "src", "test", "resources", "com", "github", "auties00", "smalt", "image",
                "fuzz", "ImageFuzzTestInputs");
        for (var seed : List.of("jpeg/valid-baseline-420.jpg", "png/valid-animated.apng", "gif/valid-animated.gif",
                "webp/valid-animated.webp", "bmp/valid-24bit.bmp", "tiff/valid-deflate.tif", "ico/valid-icon.ico",
                "jxl/valid-grayscale.jxl")) {
            var file = images.resolve(seed);
            copy(ProbeFuzzTest.class, "probe", file.getFileName().toString(), file);
        }
        copy(ProbeFuzzTest.class, "probe", "valid-still.avif", Path.of("..", "video", "src", "test", "resources", "com",
                "github", "auties00", "smalt", "video", "fuzz", "VideoFuzzTestInputs", "avif", "valid-still.avif"));
        copy(ProbeFuzzTest.class, "probe", "valid-still.heic", Path.of("..", "mpeg", "src", "test", "resources", "com",
                "github", "auties00", "smalt", "mpeg", "fuzz", "MpegFuzzTestInputs", "heic", "valid-still.heic"));
    }

    @Test
    @DisplayName("writes the seeds of the demuxer, probe and tag targets")
    void containers() throws IOException, MediaException, InterruptedException {
        var av = args(video(64, 48, 3), tone(8000, 0.3));
        var mp4 = ffmpeg("mp4", av, "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac", "-b:a", "16k",
                "-ac", "1", "-metadata", "title=seed", "-metadata", "artist=smalt");
        copy(DemuxerFuzzTest.class, "mp4", "valid-h264-aac.mp4", mp4);
        write(DemuxerFuzzTest.class, "mp4", "valid-compressed-moov.mp4", compressBoxes(Files.readAllBytes(mp4),
                java.util.Set.of("moov")));
        var fragmented = ffmpeg("mp4", av, "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac", "-b:a", "16k",
                "-ac", "1", "-movflags", "frag_keyframe+empty_moov+default_base_moof");
        copy(DemuxerFuzzTest.class, "mp4", "valid-fragmented.mp4", fragmented);
        write(DemuxerFuzzTest.class, "mp4", "valid-compressed-fragments.mp4", compressBoxes(Files.readAllBytes(fragmented),
                java.util.Set.of("moov", "moof")));
        copy(DemuxerFuzzTest.class, "mp4", "valid-mjpeg-pcm.mov", ffmpeg("mov", args(video(32, 32, 2),
                tone(8000, 0.2)), "-c:v", "mjpeg", "-q:v", "20", "-c:a", "pcm_s16le"));
        copy(DemuxerFuzzTest.class, "mp4", "valid-h263-amr.3gp", ffmpeg("3gp", args(video(128, 96, 2),
                tone(8000, 0.2)), "-c:v", "h263", "-q:v", "20", "-c:a", "libopencore_amrnb", "-ar", "8000"));
        var m4a = ffmpeg("m4a", tone(8000, 0.2), "-c:a", "alac", "-metadata", "title=seed");
        copy(DemuxerFuzzTest.class, "mp4", "valid-alac.m4a", m4a);

        var srt = Files.writeString(Files.createTempFile("seed", ".srt"), SRT);
        var mkv = ffmpeg("mkv", args(video(32, 32, 2), tone(8000, 0.2), List.of("-i", srt.toString())),
                "-map", "0", "-map", "1", "-map", "2", "-c:v", "libvpx-vp9", "-deadline", "realtime", "-b:v", "50k",
                "-c:a", "libopus", "-b:a", "8k", "-c:s", "srt", "-metadata", "title=seed");
        copy(DemuxerFuzzTest.class, "matroska", "valid-vp9-opus-srt.mkv", mkv);
        copy(DemuxerFuzzTest.class, "matroska", "valid-vp8-vorbis.webm", ffmpeg("webm", args(video(32, 32, 2),
                tone(8000, 0.2)), "-c:v", "libvpx", "-deadline", "realtime", "-b:v", "50k", "-c:a", "libvorbis",
                "-ac", "1"));
        copy(DemuxerFuzzTest.class, "matroska", "valid-vp8-alpha.webm", ffmpeg("webm", video(32, 32, 2), "-c:v",
                "libvpx", "-pix_fmt", "yuva420p", "-auto-alt-ref", "0", "-deadline", "realtime", "-b:v", "50k", "-vf",
                "format=yuva420p,geq=lum='lum(X,Y)':cb='cb(X,Y)':cr='cr(X,Y)':a='8*X'"));
        copy(DemuxerFuzzTest.class, "matroska", "valid-h264-ac3.mkv", ffmpeg("mkv", args(video(32, 32, 2),
                tone(48000, 0.1)), "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "ac3", "-b:a", "64k"));

        var vorbis = ffmpeg("ogg", tone(8000, 0.3), "-c:a", "libvorbis", "-metadata", "title=seed");
        copy(DemuxerFuzzTest.class, "ogg", "valid-vorbis.ogg", vorbis);
        var opus = ffmpeg("opus", tone(48000, 0.2), "-c:a", "libopus", "-b:a", "8k", "-metadata", "title=seed");
        copy(DemuxerFuzzTest.class, "ogg", "valid-opus.opus", opus);
        copy(DemuxerFuzzTest.class, "ogg", "valid-flac.oga", ffmpeg("oga", tone(8000, 0.1), "-c:a", "flac"));
        // a chain of a Vorbis, an Opus and a FLAC link with distinct serial numbers, whose later links a stream read
        // once describes while reading
        var chain = new java.io.ByteArrayOutputStream();
        for (var link : List.of(ffmpeg("ogg", tone(8000, 0.3), "-c:a", "libvorbis", "-serial_offset", "100"),
                ffmpeg("opus", tone(48000, 0.2), "-c:a", "libopus", "-b:a", "8k", "-serial_offset", "200"),
                ffmpeg("oga", tone(8000, 0.1), "-c:a", "flac", "-serial_offset", "300"))) {
            chain.writeBytes(Files.readAllBytes(link));
        }
        FuzzSeeds.write(DemuxerFuzzTest.class, "oggStream", "valid-vorbis-opus-flac-chain.ogg", chain.toByteArray());
        copy(DemuxerFuzzTest.class, "oggStream", "valid-opus.opus", opus);

        var mp3 = ffmpeg("mp3", tone(8000, 0.3), "-c:a", "libmp3lame", "-b:a", "8k", "-id3v2_version", "3",
                "-metadata", "title=seed", "-metadata", "track=1/2");
        copy(DemuxerFuzzTest.class, "mpegAudio", "valid-mp3-id3.mp3", mp3);
        copy(DemuxerFuzzTest.class, "mpegAudio", "valid-mp2.mp2", ffmpeg("mp2", tone(16000, 0.2), "-c:a", "mp2",
                "-b:a", "32k"));

        copy(DemuxerFuzzTest.class, "adts", "valid-aac.aac", ffmpeg("aac", tone(8000, 0.3), "-c:a", "aac",
                "-b:a", "16k"));

        var wav = ffmpeg("wav", tone(8000, 0.05), "-c:a", "pcm_s16le", "-metadata", "title=seed");
        copy(DemuxerFuzzTest.class, "wav", "valid-s16.wav", wav);
        copy(DemuxerFuzzTest.class, "wav", "valid-float-stereo.wav", ffmpeg("wav", tone(8000, 0.05),
                "-c:a", "pcm_f32le", "-ac", "2"));
        copy(DemuxerFuzzTest.class, "wav", "valid-ima-adpcm.wav", ffmpeg("wav", tone(8000, 0.1),
                "-c:a", "adpcm_ima_wav"));
        copy(DemuxerFuzzTest.class, "wav", "valid-ms-adpcm.wav", ffmpeg("wav", tone(8000, 0.1), "-c:a", "adpcm_ms"));
        // GSM 06.10 from the behavior sample libgsm encoded (tools/testdata/behavior/make-wav-samples.py), since the
        // ffmpeg of every runner has no GSM encoder
        copy(DemuxerFuzzTest.class, "wav", "valid-gsm-ms.wav", Path.of("src", "test", "resources", "samples", "wav",
                "gsm.wav"));
        copy(DemuxerFuzzTest.class, "wav", "valid-g726.wav", ffmpeg("wav", tone(8000, 0.1), "-c:a", "g726",
                "-b:a", "40k"));
        copy(DemuxerFuzzTest.class, "wav", "valid-g722.wav", ffmpeg("wav", tone(16000, 0.1), "-c:a", "g722"));
        // the ADPCM, telephony and MACE behavior samples outside WAVE (make-adpcm-samples.py, tools/testdata/mace)
        for (var sample : new String[][]{{"aiff", "ima4.aifc"}, {"mp4", "gsm.mov"}, {"mp4", "ms-adpcm.mov"},
                {"matroska", "ima-adpcm.mka"}, {"aiff", "mace3.aifc"}, {"aiff", "mace6.aifc"},
                {"mp4", "mace3.mov"}, {"mp4", "mace6.mov"}}) {
            copy(DemuxerFuzzTest.class, sample[0], "valid-" + sample[1], Path.of("src", "test", "resources",
                    "samples", sample[0], sample[1]));
        }

        var flac = ffmpeg("flac", tone(8000, 0.1), "-c:a", "flac", "-metadata", "title=seed");
        copy(DemuxerFuzzTest.class, "flac", "valid-flac.flac", flac);

        copy(DemuxerFuzzTest.class, "amr", "valid-nb.amr", ffmpeg("amr", tone(8000, 0.2),
                "-c:a", "libopencore_amrnb", "-ar", "8000"));
        copy(DemuxerFuzzTest.class, "amr", "valid-wb.amr", ffmpeg("amr", tone(16000, 0.2),
                "-c:a", "libvo_amrwbenc", "-ar", "16000"));
        // multichannel files: the first frame-blocks of the behavior samples of make-amr-mc-samples.py
        var amrSamples = Path.of("src", "test", "resources", "samples", "amr");
        write(DemuxerFuzzTest.class, "amr", "valid-nb-stereo.amr",
                Arrays.copyOf(Files.readAllBytes(amrSamples.resolve("nb-stereo.amr")), 16 + 10 * 2 * 32));
        write(DemuxerFuzzTest.class, "amr", "valid-wb-3ch.amr",
                Arrays.copyOf(Files.readAllBytes(amrSamples.resolve("wb-3ch.awb")), 19 + 6 * 3 * 61));

        copy(DemuxerFuzzTest.class, "aiff", "valid-s16.aiff", ffmpeg("aiff", tone(8000, 0.05),
                "-c:a", "pcm_s16be"));

        // the behavior samples of tools/testdata/behavior/make-audio-container-samples.py
        var audioSamples = Path.of("src", "test", "resources", "samples");
        copy(DemuxerFuzzTest.class, "caf", "valid-opus.caf", audioSamples.resolve("caf/opus.caf"));
        copy(DemuxerFuzzTest.class, "caf", "valid-ima4.caf", audioSamples.resolve("caf/ima4.caf"));

        var ts = ffmpeg("ts", av, "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac", "-b:a", "16k", "-ac", "1");
        copy(DemuxerFuzzTest.class, "mpegTs", "valid-h264-aac.ts", ts);
        write(DemuxerFuzzTest.class, "mpegTs", "valid-h264-aac-names.ts", namedTracks(Files.readAllBytes(ts)));
        write(DemuxerFuzzTest.class, "mpegTs", "valid-klv-programs.ts", klvPrograms(Files.readAllBytes(ts)));
        // VVC: the low-delay VVenC stream of smalt-mpeg's test vectors, timed at 25 frames per second
        var vvcMp4 = ffmpeg("mp4", List.of("-r", "25", "-f", "vvc", "-i", java.nio.file.Path.of("..", "mpeg", "src",
                "test", "resources", "com", "github", "auties00", "smalt", "video", "vvc", "ld-420-8bit.vvc")
                .toAbsolutePath().toString()), "-c", "copy");
        copy(DemuxerFuzzTest.class, "mpegTs", "valid-vvc.ts", ffmpeg("ts", List.of("-i",
                vvcMp4.toAbsolutePath().toString()), "-c", "copy"));
        copy(DemuxerFuzzTest.class, "mpegTs", "valid-hevc-mp2.ts", ffmpeg("ts", args(video(32, 32, 2),
                tone(16000, 0.2)), "-c:v", "libx265", "-preset", "ultrafast", "-x265-params", "log-level=0",
                "-c:a", "mp2", "-b:a", "32k"));

        write(DemuxerFuzzTest.class, "subRip", "valid-cues.srt", SRT.getBytes(StandardCharsets.UTF_8));
        write(DemuxerFuzzTest.class, "webVtt", "valid-cues.vtt", VTT.getBytes(StandardCharsets.UTF_8));

        copy(ProbeFuzzTest.class, "probe", "valid-h264-aac.mp4", mp4);
        copy(ProbeFuzzTest.class, "probe", "valid-vp9-opus-srt.mkv", mkv);
        copy(ProbeFuzzTest.class, "probe", "valid-mp3-id3.mp3", mp3);
        copy(ProbeFuzzTest.class, "probe", "valid-s16.wav", wav);

        copy(TagFuzzTest.class, "tags", "valid-mp3-id3.mp3", mp3);
        copy(TagFuzzTest.class, "tags", "valid-flac.flac", flac);
        copy(TagFuzzTest.class, "tags", "valid-alac.m4a", m4a);
        copy(TagFuzzTest.class, "tags", "valid-vorbis.ogg", vorbis);
        copy(TagFuzzTest.class, "tags", "valid-opus.opus", opus);
        copy(TagFuzzTest.class, "tags", "valid-s16.wav", wav);
        copy(TagFuzzTest.class, "tags", "valid-vp9-opus-srt.mkv", mkv);
        var taggedAmr = withTags(Files.readAllBytes(ffmpeg("amr", tone(8000, 0.2), "-c:a", "libopencore_amrnb",
                "-ar", "8000")));
        write(TagFuzzTest.class, "tags", "valid-nb-id3.amr", taggedAmr);
        write(DemuxerFuzzTest.class, "amr", "valid-nb-id3.amr", taggedAmr);
        var seekForward = seekForward(Files.readAllBytes(mp3));
        write(TagFuzzTest.class, "tags", "valid-mp3-seek-forward.mp3", seekForward);
        write(DemuxerFuzzTest.class, "mpegAudio", "valid-mp3-seek-forward.mp3", seekForward);
        write(TagFuzzTest.class, "tags", "valid-mp3-lyrics3-tagplus.mp3", legacyTrailingTags(Files.readAllBytes(mp3)));
        write(TagFuzzTest.class, "tags", "valid-flac-id3.flac", leadingId3(Files.readAllBytes(flac)));
        copy(TagFuzzTest.class, "tags", "valid-s16-info.caf", ffmpeg("caf", tone(8000, 0.1), "-c:a", "pcm_s16le",
                "-metadata", "title=seed", "-metadata", "artist=smalt"));
        write(TagFuzzTest.class, "tags", "valid-h264-aac-names.ts", namedTracks(Files.readAllBytes(ts)));
        write(TagFuzzTest.class, "xmp", "valid-packet.xmp", XMP.getBytes(StandardCharsets.UTF_8));

        copy(SubtitleFuzzTest.class, "read", "valid-cues.srt", Files.writeString(srt, SRT));
        write(SubtitleFuzzTest.class, "read", "valid-cues.vtt", VTT.getBytes(StandardCharsets.UTF_8));
        for (var sample : List.of("cues.ass", "cues.ssa", "cues.ttml")) {
            copy(SubtitleFuzzTest.class, "read", "valid-" + sample, Path.of("src", "test", "resources", "samples",
                    "subtitle", sample));
        }
        copy(SubtitleFuzzTest.class, "read", "valid-mov-text.mp4", ffmpeg("mp4", args(video(32, 32, 2),
                List.of("-i", srt.toString())), "-map", "0", "-map", "1", "-c:v", "libx264", "-preset", "ultrafast",
                "-c:s", "mov_text"));
        copy(SubtitleFuzzTest.class, "read", "valid-ass.mkv", ffmpeg("mkv", args(video(32, 32, 2),
                List.of("-i", srt.toString())), "-map", "0", "-map", "1", "-c:v", "libvpx", "-deadline", "realtime",
                "-c:s", "ass"));
        Files.delete(srt);
    }

    @Test
    @DisplayName("writes the SAMPLE-AES transport stream seeds: the committed clip encrypted, and cut in a slice")
    void sampleAes() throws IOException, MediaException, MediaException.Malformed, InterruptedException {
        var key = java.util.HexFormat.of().parseHex("8899aabbccddeeff0011223344556677");
        var iv = java.util.HexFormat.of().parseHex("f0e1d2c3b4a5968778695a4b3c2d1e0f");
        var clip = Path.of("src", "test", "resources", "com", "github", "auties00", "smalt", "container", "ts",
                "sample-aes", "sample-aes-input.mp4");
        byte[] clear;
        byte[] encrypted;
        try (var source = com.github.auties00.smalt.io.MediaSource.of(clip);
             var demuxer = com.github.auties00.smalt.container.Containers.openDemuxer(source)) {
            var clearSink = com.github.auties00.smalt.io.MediaSink.memory();
            var encryptedSink = com.github.auties00.smalt.io.MediaSink.memory();
            try (var clearMuxer = new com.github.auties00.smalt.container.ts.TsMuxer(clearSink);
                 var encryptedMuxer = new com.github.auties00.smalt.container.ts.TsMuxer(encryptedSink,
                         com.github.auties00.smalt.container.ts.TsMuxerOptions.builder().sampleAes(key, iv).build())) {
                for (var track : demuxer.tracks()) {
                    clearMuxer.addTrack(track);
                    encryptedMuxer.addTrack(track);
                }
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    clearMuxer.writePacket(packet);
                    encryptedMuxer.writePacket(packet);
                }
                clearMuxer.finish();
                encryptedMuxer.finish();
            }
            clear = clearSink.toByteArray();
            encrypted = encryptedSink.toByteArray();
        }
        // the first hundred transport packets hold the first key frame and the first audio frames of every stream
        write(EncryptionFuzzTest.class, "sampleAesDemux", "valid-clip.ts", Arrays.copyOf(encrypted, 100 * 188));
        write(EncryptionFuzzTest.class, "sampleAesDemux", "valid-corners.ts", Arrays.copyOf(
                com.github.auties00.smalt.container.ts.SampleAesStreams.corners(clear, key, iv), 100 * 188));
        // cut three packets after the start of the second video PES packet, inside its first encrypted slice
        var videoStarts = 0;
        var cut = encrypted.length;
        for (var offset = 0; offset + 188 <= encrypted.length; offset += 188) {
            var pid = ((encrypted[offset + 1] & 0x1F) << 8) | (encrypted[offset + 2] & 0xFF);
            if (pid == 0x100 && (encrypted[offset + 1] & 0x40) != 0 && ++videoStarts == 2) {
                cut = offset + 3 * 188;
                break;
            }
        }
        write(EncryptionFuzzTest.class, "sampleAesDemux", "truncated-slice.ts", Arrays.copyOf(encrypted, cut));
        write(EncryptionFuzzTest.class, "sampleAesMux", "valid-h264", Files.readAllBytes(Path.of("src", "test",
                "resources", "com", "github", "auties00", "smalt", "fuzz", "EncryptionFuzzTestInputs", "encryptedMux",
                "valid-h264-cbcs")));
        // packed audio segments of a few frames each, under the same key and vector
        for (var kind : com.github.auties00.smalt.container.hls.PackedAudioStreams.Kind.values()) {
            var frames = com.github.auties00.smalt.container.hls.PackedAudioStreams.frames(kind);
            var segment = com.github.auties00.smalt.container.hls.PackedAudioStreams.segment(kind,
                    frames.subList(0, 6), 900_000, key, iv);
            var name = "valid-" + kind.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
            write(EncryptionFuzzTest.class, "sampleAesPackedAudio", name, segment);
            if (kind == com.github.auties00.smalt.container.hls.PackedAudioStreams.Kind.AC3) {
                write(EncryptionFuzzTest.class, "sampleAesPackedAudio", "truncated-ac3",
                        Arrays.copyOf(segment, segment.length - frames.get(5).getFirst().length / 2));
            }
        }
    }

    @Test
    @DisplayName("writes the transport stream seeds of AV1, PCM, SCTE 35, MPEG-4 Part 2, LATM and program map changes")
    void transportStreams() throws IOException, MediaException, MediaException.Malformed, InterruptedException {
        copy(DemuxerFuzzTest.class, "mpegTs", "valid-lpcm.m2ts", ffmpeg("m2ts", tone(48000, 0.02), "-c:a", "pcm_bluray",
                "-ac", "2", "-f", "mpegts", "-mpegts_m2ts_mode", "1"));
        copy(DemuxerFuzzTest.class, "mpegTs", "valid-s302m.ts", ffmpeg("ts", tone(48000, 0.02), "-c:a", "s302m",
                "-strict", "-2", "-ac", "2"));
        copy(DemuxerFuzzTest.class, "mpegTs", "valid-mpeg4-latm.ts", ffmpeg("ts", args(video(32, 32, 2),
                tone(16000, 0.1)), "-c:v", "mpeg4", "-q:v", "20", "-c:a", "aac", "-b:a", "16k", "-ac", "1",
                "-mpegts_flags", "latm"));
        var first = Files.readAllBytes(ffmpeg("ts", args(video(32, 32, 2), tone(16000, 0.1)), "-c:v", "libx264",
                "-preset", "ultrafast", "-c:a", "aac", "-b:a", "16k", "-ac", "1"));
        var second = Files.readAllBytes(ffmpeg("ts", args(video(32, 32, 2), tone(16000, 0.1)), "-c:v", "libx264",
                "-preset", "ultrafast", "-c:a", "mp2", "-b:a", "32k", "-mpegts_start_pid", "0x200", "-tables_version",
                "1"));
        var both = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, both, first.length, second.length);
        write(DemuxerFuzzTest.class, "mpegTs", "valid-pmt-change.ts", both);
        var av1 = ffmpeg("webm", video(32, 32, 2), "-c:v", "libaom-av1", "-cpu-used", "8", "-b:v", "50k");
        try (var source = com.github.auties00.smalt.io.MediaSource.of(av1);
             var demuxer = com.github.auties00.smalt.container.Containers.openDemuxer(source)) {
            var sink = com.github.auties00.smalt.io.MediaSink.memory();
            try (var muxer = new com.github.auties00.smalt.container.ts.TsMuxer(sink)) {
                var video = demuxer.tracks().getFirst();
                muxer.addTrack(video);
                muxer.addTrack(com.github.auties00.smalt.track.DataTrack.builder().id(video.id() + 1)
                        .timeBase(com.github.auties00.smalt.track.Rational.timeBaseOf(90_000)).handler("scte35").build());
                for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                    muxer.writePacket(packet);
                    if (packet.keyframe()) {
                        var time = video.timeBase().rescale(packet.pts(),
                                com.github.auties00.smalt.track.Rational.timeBaseOf(90_000));
                        muxer.writePacket(new com.github.auties00.smalt.track.Packet(video.id() + 1, spliceNull(),
                                time, time, 0, true));
                    }
                }
                muxer.finish();
            }
            write(DemuxerFuzzTest.class, "mpegTs", "valid-av1-scte35.ts", sink.toByteArray());
        }
    }

    /** Returns an SCTE 35 {@code splice_info_section} holding a {@code splice_null} command. */
    private static byte[] spliceNull() {
        var section = new byte[]{(byte) 0xFC, 0x30, 0x11, 0, 0, 0, 0, 0, 0, 0, (byte) 0xFF, (byte) 0xF0, 0, 0, 0, 0,
                0, 0, 0, 0};
        var crc = com.github.auties00.smalt.internal.header.Crc32Mpeg.update(
                com.github.auties00.smalt.internal.header.Crc32Mpeg.MPEG_INIT, section, 0, section.length - 4);
        section[section.length - 4] = (byte) (crc >>> 24);
        section[section.length - 3] = (byte) (crc >>> 16);
        section[section.length - 2] = (byte) (crc >>> 8);
        section[section.length - 1] = (byte) crc;
        return section;
    }

    @Test
    @DisplayName("writes the seeds of QuickTime compressed movies, compressed Matroska frames and the decompressors")
    void compression() throws IOException {
        var mov = Files.readAllBytes(Path.of("src", "test", "resources", "samples", "mp4", "prores.mov"));
        write(DemuxerFuzzTest.class, "mp4", "valid-cmov.mov", quickTimeCompressed(mov));
        var vectors = Path.of("src", "test", "resources", "com", "github", "auties00", "smalt", "internal", "compress");
        for (var algorithm : new int[]{1, 2}) {
            var format = algorithm == 1 ? "bzip2" : "lzo";
            var extension = algorithm == 1 ? ".bz2" : ".lzo";
            var frames = List.of(Files.readAllBytes(vectors.resolve(format).resolve("frame-12" + extension)),
                    Files.readAllBytes(vectors.resolve(format).resolve("frame-14" + extension)));
            write(DemuxerFuzzTest.class, "matroska", "valid-" + (algorithm == 1 ? "bzlib" : "lzo") + ".mkv",
                    compressedMatroska(algorithm, frames));
        }
        for (var name : List.of("randomized.bz2", "four-same-9.bz2", "all-bytes-1.bz2", "text-9.bz2", "concatenated.bz2")) {
            copy(CompressionFuzzTest.class, "bzip2", "valid-" + name, vectors.resolve("bzip2").resolve(name));
        }
        for (var name : List.of("m1-short.lzo", "m1-far.lzo", "text.lzo", "all-bytes.lzo", "empty.lzo")) {
            copy(CompressionFuzzTest.class, "lzo1x", "valid-" + name, vectors.resolve("lzo").resolve(name));
        }
    }

    @Test
    @DisplayName("writes the seeds of chapter editions, attachments, timecodes, spherical video and descriptive chunks")
    void descriptive() throws Exception {
        var editions = List.of(new ChapterEdition(List.of(new Chapter(0, 50_000, Optional.of("Intro"),
                        List.of(new Chapter.Title("Intro", "eng"), new Chapter.Title("Introduction", "fr-CA")),
                        List.of(Chapter.of(10_000, 20_000, "inner"))), Chapter.of(50_000, 100_000, "Rest")), false, false,
                List.of(new Chapter.Title("Cut", "en"))),
                new ChapterEdition(List.of(Chapter.of(0, 100_000, "All")), true, true, List.of()));
        var mkvTags = MediaTags.builder().editions(editions).add("timecode", "01:00:00:05")
                .addAttachment(Attachment.of("font.ttf", "font/ttf", "", new byte[64])).build();
        var spherical = new SphericalVideo(new SphericalVideo.Equirectangular(1, 2, 3, 4), 10, -5, 2.5, "seed");
        var video = Containers.openDemuxer(MediaSource.of(ffmpeg("mkv", video(32, 32, 2), "-c:v", "mpeg4")));
        var tracks = new java.util.ArrayList<com.github.auties00.smalt.track.Track>();
        var packets = new java.util.ArrayList<com.github.auties00.smalt.track.Packet>();
        try (video) {
            for (var track : video.tracks()) {
                tracks.add(track instanceof VideoTrack picture ? picture.toBuilder().spherical(spherical)
                        .stereoMode(StereoMode.TOP_BOTTOM_LEFT_FIRST).build() : track);
            }
            for (var packet = video.read(); packet != null; packet = video.read()) {
                packets.add(packet);
            }
        }
        var mkv = muxed(MatroskaMuxer::new, tracks, packets, mkvTags);
        write(DemuxerFuzzTest.class, "matroska", "valid-editions-spherical.mkv", mkv);
        write(TagFuzzTest.class, "tags", "valid-editions-spherical.mkv", mkv);
        var mov = muxed(sink -> new Mp4Muxer(sink, Mp4MuxerOptions.quickTime()), tracks, packets,
                MediaTags.builder().add("timecode", "01:00:00:05").build());
        write(DemuxerFuzzTest.class, "mp4", "valid-timecode-spherical.mov", mov);
        var chapters = List.of(Chapter.of(0, 40_000, "one"), Chapter.of(40_000, 100_000, "two"));
        var wavTags = MediaTags.builder().chapters(chapters).add("originator", "seed").add("time_reference", "8000")
                .add("coding_history", "A=PCM").add("ixml", "<BWFXML/>").add("chna", "1 ATU_00000001 AT_00010001_01 AP_00010002")
                .add("smpl:unity_note", "60").add("smpl:loop", "0 0 10 20 0 0").build();
        var wav = withMuxedTags(ffmpeg("wav", tone(8000, 0.1), "-c:a", "pcm_s16le"), WavMuxer::new, wavTags);
        write(DemuxerFuzzTest.class, "wav", "valid-bext-cue.wav", wav);
        write(TagFuzzTest.class, "tags", "valid-bext-cue.wav", wav);
        var aiffTags = MediaTags.builder().chapters(chapters).add("inst:base_note", "60")
                .add("inst:sustain_loop", "1 10 20").build();
        var aiff = withMuxedTags(ffmpeg("aiff", tone(8000, 0.1), "-c:a", "pcm_s16be"), AiffMuxer::new, aiffTags);
        write(DemuxerFuzzTest.class, "aiff", "valid-markers.aiff", aiff);
        write(TagFuzzTest.class, "tags", "valid-markers.aiff", aiff);
        var flac = withMuxedTags(ffmpeg("flac", tone(8000, 0.1), "-c:a", "flac"), RawMuxer::new,
                MediaTags.builder().chapters(chapters).build());
        write(DemuxerFuzzTest.class, "flac", "valid-cuesheet.flac", flac);
        write(TagFuzzTest.class, "tags", "valid-cuesheet.flac", flac);
    }

    @Test
    @DisplayName("writes the tag seeds that carry XMP packets, QuickTime keyed metadata and 3GPP locations")
    void xmpAndPhoneMetadata() throws IOException, MediaException, InterruptedException {
        var samples = Path.of("src", "test", "resources", "samples", "mp4");
        copy(TagFuzzTest.class, "tags", "valid-phone-keyed.mov", samples.resolve("phone-keyed.mov"));
        copy(TagFuzzTest.class, "tags", "valid-location-xmp.mp4", samples.resolve("location-xmp.mp4"));
        var seeds = Path.of("src", "test", "resources", "com", "github", "auties00", "smalt", "fuzz",
                "TagFuzzTestInputs", "tags");
        var packet = com.github.auties00.smalt.metadata.XmpPacket.parse(XMP);
        for (var base : List.of("valid-s16.wav", "valid-markers.aiff", "valid-mp3-id3.mp3")) {
            var data = Files.readAllBytes(seeds.resolve(base));
            var name = "valid-xmp-" + base.substring("valid-".length());
            write(TagFuzzTest.class, "tags", name, TagEditor.write(data, TagEditor.read(MediaSource.of(data)).toBuilder()
                    .set(StandardTag.TITLE, "seed").xmp(packet).build(), TagWriteOptions.defaults()));
        }
    }

    @Test
    @DisplayName("writes the tag seed of the structured ID3v2 frames, derived from the MP3 seed")
    void structuredId3() throws IOException, MediaException, InterruptedException {
        var seeds = Path.of("src", "test", "resources", "com", "github", "auties00", "smalt", "fuzz",
                "TagFuzzTestInputs", "tags");
        var data = Files.readAllBytes(seeds.resolve("valid-mp3-id3.mp3"));
        var tags = TagEditor.read(MediaSource.of(data)).toBuilder()
                .set(StandardTag.PRODUCER, "Producer").set("involved_people:mastering", "Mastering")
                .set("performer:guitar", "Guitarist").set("comment:Source", "Described").set("lyrics:Verse", "Words")
                .set(StandardTag.SYNCED_LYRICS, "[00:00.100]Syl<00:00.200>la\n[00:00.250]ble")
                .set(StandardTag.PLAY_COUNT, "7").set("WXXX:Shop", "http://example.org/")
                .set(StandardTag.MOVEMENT_NUMBER, "2").set(StandardTag.MOVEMENT_TOTAL, "4")
                .set(StandardTag.MOOD, "Calm").set(StandardTag.ORIGINAL_DATE, "1999-05-01")
                .set("iTunNORM", " 000003E8 000003E8 000009C4 000009C4 00000000 00000000 00008000 00008000 00000000"
                        + " 00000000")
                .addAttachment(Attachment.of("seed.bin", "application/octet-stream", "Seed", new byte[]{1, 2, 3}))
                .build();
        write(TagFuzzTest.class, "tags", "valid-mp3-id3-structured.mp3", TagEditor.write(data, tags,
                TagWriteOptions.builder().id3Version(TagWriteOptions.Id3Version.V2_4).build()));
    }

    @Test
    @DisplayName("writes the Ogg VP8, Skeleton and chained, and CAF FLAC, AMR, GSM, MACE and iLBC seeds")
    void flvOggCafFormats() throws IOException, MediaException, MediaException.Malformed,
            MediaException.CapacityExceeded, InterruptedException {
        // Ogg: a VP8 link and an Opus link, each opened by a Skeleton stream
        var vp8 = Containers.openDemuxer(MediaSource.of(ffmpeg("ogg", video(32, 32, 4), "-c:v", "libvpx",
                "-deadline", "realtime", "-b:v", "50k", "-auto-alt-ref", "0")));
        var opus = Containers.openDemuxer(MediaSource.of(ffmpeg("opus", tone(48000, 0.1), "-c:a", "libopus",
                "-b:a", "8k")));
        var ogg = MediaSink.memory();
        try (vp8; opus; var muxer = new com.github.auties00.smalt.container.ogg.OggMuxer(ogg,
                com.github.auties00.smalt.container.ogg.OggMuxerOptions.builder().serial(10).skeleton(true).build())) {
            muxer.addTrack(vp8.tracks().getFirst());
            for (var packet = vp8.read(); packet != null; packet = vp8.read()) {
                muxer.writePacket(packet);
            }
            muxer.startLink();
            var track = opus.tracks().getFirst();
            muxer.addTrack(((com.github.auties00.smalt.track.AudioTrack) track).toBuilder().id(track.id() + 1)
                    .build());
            for (var packet = opus.read(); packet != null; packet = opus.read()) {
                muxer.writePacket(packet.withTrackId(track.id() + 1));
            }
            muxer.finish();
        }
        write(DemuxerFuzzTest.class, "ogg", "valid-vp8-skeleton-chained.ogg", ogg.toByteArray());

        // CAF: FLAC with its dfLa cookie, AMR-NB with a packet table, and the constant-size speech formats
        try (var flac = Containers.openDemuxer(MediaSource.of(ffmpeg("flac", tone(8000, 0.1), "-c:a", "flac")))) {
            write(DemuxerFuzzTest.class, "caf", "valid-flac.caf", cafOf(flac));
        }
        try (var amr = Containers.openDemuxer(MediaSource.of(ffmpeg("amr", tone(8000, 0.1), "-c:a",
                "libopencore_amrnb", "-ar", "8000")))) {
            write(DemuxerFuzzTest.class, "caf", "valid-amr-nb.caf", cafOf(amr));
        }
        for (var codec : List.of(Codec.GSM_MS, Codec.MACE6, Codec.ILBC)) {
            var frame = codec == Codec.GSM_MS ? 65 : codec == Codec.MACE6 ? 1 : 38;
            var frames = codec == Codec.GSM_MS ? 320 : codec == Codec.MACE6 ? 6 : 160;
            var track = com.github.auties00.smalt.track.AudioTrack.builder().id(1).codec(codec)
                    .timeBase(Rational.timeBaseOf(8000)).sampleRate(8000).layout(ChannelLayout.MONO).build();
            var sink = MediaSink.memory();
            try (var muxer = new CafMuxer(sink)) {
                muxer.addTrack(track);
                for (var index = 0; index < 4; index++) {
                    var data = new byte[frame];
                    Arrays.fill(data, (byte) (0x31 * (index + 1)));
                    muxer.writePacket(new com.github.auties00.smalt.track.Packet(1, data, (long) index * frames,
                            (long) index * frames, frames, true));
                }
                muxer.finish();
            }
            write(DemuxerFuzzTest.class, "caf", "valid-" + codec.name().toLowerCase().replace('_', '-') + ".caf",
                    sink.toByteArray());
        }
    }

    /** Writes the first track of a demuxer into a CAF file. */
    private static byte[] cafOf(com.github.auties00.smalt.container.Demuxer demuxer) throws IOException,
            MediaException.Malformed, MediaException, InterruptedException {
        var sink = MediaSink.memory();
        try (var muxer = new CafMuxer(sink)) {
            muxer.addTrack(demuxer.tracks().getFirst());
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }

    @Test
    @DisplayName("writes the seed of every program of a transport stream: two programs sharing an H.264 video")
    void mpegTsAllPrograms() throws IOException {
        var stream = ffmpeg("ts", List.of("-f", "lavfi", "-i", "testsrc2=size=64x48:rate=10:duration=0.5",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=16000:duration=0.5",
                "-f", "lavfi", "-i", "sine=frequency=880:sample_rate=16000:duration=0.5"),
                "-map", "0", "-map", "1", "-map", "2", "-c:v", "libx264", "-preset", "ultrafast", "-g", "5",
                "-c:a", "mp2", "-b:a", "32k", "-program", "program_num=1:st=0:st=1", "-program",
                "program_num=2:st=0:st=2", "-f", "mpegts");
        copy(DemuxerFuzzTest.class, "mpegTsAllPrograms", "valid-two-programs.ts", stream);
    }

    @Test
    @DisplayName("writes the DVB TTML seed: a TTML document of three cues cut into the segments of ETSI EN 303 560")
    void dvbTtml() throws IOException, MediaException.Unsupported, MediaException.CapacityExceeded,
            MediaException.Malformed, MediaException.LimitExceeded, InterruptedException {
        var document = ("<tt xmlns=\"http://www.w3.org/ns/ttml\" xml:lang=\"en\"><body><div>"
                + "<p begin=\"0.5s\" end=\"2s\">one</p><p begin=\"3s\" end=\"4.5s\">two</p>"
                + "<p begin=\"6s\" end=\"7s\">three</p></div></body></tt>").getBytes(StandardCharsets.UTF_8);
        var sink = MediaSink.memory();
        var muxer = new TsMuxer(sink, com.github.auties00.smalt.container.ts.TsMuxerOptions.builder()
                .psiIntervalMicros(2_000_000).build());
        muxer.setTags(com.github.auties00.smalt.metadata.MediaTags.builder().track(
                com.github.auties00.smalt.metadata.TrackTags.of(1, "Seed",
                        com.github.auties00.smalt.track.TrackDisposition.HEARING_IMPAIRED)).build());
        var track = com.github.auties00.smalt.internal.subtitle.TtmlWriter.track(1).toBuilder().language("eng").build();
        com.github.auties00.smalt.container.MuxSupport.mux(List.of(track),
                List.of(new com.github.auties00.smalt.track.Packet(1, document, 0, 0, 7000, true)), muxer);
        write(DemuxerFuzzTest.class, "mpegTs", "valid-dvb-ttml.ts", sink.toByteArray());
    }

    @Test
    @DisplayName("writes the ID3 timed metadata seeds: the tag ffmpeg writes and an HLS timestamp sample")
    void timedId3() throws IOException {
        var mp3 = Files.readAllBytes(ffmpeg("mp3", tone(8000, 0.1), "-c:a", "libmp3lame", "-b:a", "8k",
                "-id3v2_version", "4", "-metadata", "title=seed", "-metadata", "song_id=7"));
        var size = (int) com.github.auties00.smalt.internal.tags.Id3v2Tag.size(mp3, 0);
        write(TagFuzzTest.class, "timedId3", "valid-text.id3", Arrays.copyOf(mp3, size));
        // the private frame HLS packed audio starts with (RFC 8216 clause 3.4), its 33-bit timestamp in eight bytes
        var owner = "com.apple.streaming.transportStreamTimestamp\0".getBytes(StandardCharsets.ISO_8859_1);
        var frame = ByteBuffer.allocate(10 + owner.length + 8);
        frame.put("PRIV".getBytes(StandardCharsets.US_ASCII)).putInt(owner.length + 8).putShort((short) 0).put(owner)
                .putLong(0x1_2345_6789L);
        var tag = ByteBuffer.allocate(10 + frame.capacity());
        tag.put(new byte[]{'I', 'D', '3', 4, 0, 0, 0, 0, 0, (byte) frame.capacity()}).put(frame.array());
        write(TagFuzzTest.class, "timedId3", "valid-hls-timestamp.id3", tag.array());
    }

    @Test
    @DisplayName("writes the Matroska seeds of content encodings, a virtual track, WebM encryption and an Ogg Kate stream")
    void contentEncodings() throws Exception {
        var pcm = com.github.auties00.smalt.track.AudioTrack.builder().codec(Codec.PCM_S16LE)
                .timeBase(Rational.timeBaseOf(8000)).sampleRate(8000)
                .layout(com.github.auties00.smalt.audio.ChannelLayout.MONO).bitsPerSample(16);
        var packets = new ArrayList<com.github.auties00.smalt.track.Packet>();
        for (var index = 0; index < 4; index++) {
            var frame = new byte[160];
            frame[0] = 0x55;
            frame[1] = 0x2A;
            Arrays.fill(frame, 2, frame.length, (byte) index);
            packets.add(new com.github.auties00.smalt.track.Packet(1, frame, index * 80L, index * 80L, 80, true));
            packets.add(new com.github.auties00.smalt.track.Packet(2, frame, index * 80L, index * 80L, 80, true));
        }
        var options = com.github.auties00.smalt.container.matroska.MatroskaMuxerOptions.builder()
                .compression(1, com.github.auties00.smalt.container.matroska.MatroskaCompression.zlib())
                .compression(2, com.github.auties00.smalt.container.matroska.MatroskaCompression.headerStripping(
                        new byte[]{0x55, 0x2A})).build();
        var sink = MediaSink.memory();
        try (var muxer = new MatroskaMuxer(sink, options)) {
            muxer.addTrack(pcm.id(1).build());
            muxer.addTrack(pcm.id(2).build());
            muxer.addVirtualTrack(pcm.id(3).build(), java.util.EnumSet.noneOf(TrackDisposition.class),
                    com.github.auties00.smalt.container.matroska.MatroskaTrackOperation.joinBlocks(1, 2));
            for (var element : packets) {
                muxer.writePacket(element);
            }
            muxer.finish();
        }
        write(DemuxerFuzzTest.class, "matroska", "valid-content-encodings-virtual.mkv", sink.toByteArray());
        var vp8 = VideoTrack.builder().id(1).codec(Codec.VP8).width(16).height(16)
                .timeBase(Rational.MILLISECONDS).build();
        var frames = new ArrayList<com.github.auties00.smalt.track.Packet>();
        for (var index = 0; index < 4; index++) {
            var frame = new byte[48];
            Arrays.fill(frame, (byte) (index + 1));
            frames.add(new com.github.auties00.smalt.track.Packet(1, frame, index * 40L, index * 40L, 40, index == 0));
        }
        // the key of the matroskaEncrypted target, with a clear lead of the first frame
        var encryption = com.github.auties00.smalt.container.matroska.WebmEncryption.builder()
                .keyId(HexFormat.of().parseHex("30313233343536373839303132333435"))
                .key(HexFormat.of().parseHex("ebdd62f16814d27b68ef122afce4ae3c"))
                .initializationVector(new byte[8]).clearLeadMicros(20_000).build();
        write(DemuxerFuzzTest.class, "matroskaEncrypted", "valid-smalt-encrypted.webm", muxed(sinkOf ->
                new MatroskaMuxer(sinkOf, com.github.auties00.smalt.container.matroska.MatroskaMuxerOptions.webm()
                        .toBuilder().encryption(encryption).build()), List.of(vp8), frames, MediaTags.empty()));
        // a Kate stream grouped with a Vorbis one, so that the tag steps of the target have a stream to tag: both
        // beginning-of-stream pages first, then the other pages of each stream, every page kept as it is
        var vorbis = oggPages(DemuxerFuzzTest.class, "ogg/valid-vorbis.ogg");
        var kate = oggPages(Conformance.vector("smalt-kate-srt.ogg"));
        var grouped = new java.io.ByteArrayOutputStream();
        grouped.writeBytes(vorbis.getFirst());
        grouped.writeBytes(kate.getFirst());
        vorbis.subList(1, vorbis.size()).forEach(grouped::writeBytes);
        kate.subList(1, kate.size()).forEach(grouped::writeBytes);
        write(DemuxerFuzzTest.class, "ogg", "valid-vorbis-kate.ogg", grouped.toByteArray());
    }

    private static List<byte[]> oggPages(Class<?> fuzzClass, String seed) throws IOException {
        return oggPages(Path.of("src", "test", "resources", fuzzClass.getPackageName().replace('.', '/'),
                fuzzClass.getSimpleName() + "Inputs", seed));
    }

    /**
     * Splits an Ogg file into its pages, each with its header, segment table and body.
     */
    private static List<byte[]> oggPages(Path file) throws IOException {
        var data = com.github.auties00.smalt.testkit.Fixtures.read(file);
        var pages = new ArrayList<byte[]>();
        var position = 0;
        while (position + 27 <= data.length) {
            var segments = data[position + 26] & 0xFF;
            var size = 27 + segments;
            for (var index = 0; index < segments; index++) {
                size += data[position + 27 + index] & 0xFF;
            }
            pages.add(Arrays.copyOfRange(data, position, position + size));
            position += size;
        }
        return pages;
    }

    @Test
    @DisplayName("writes the Matroska seed of JPEG XS: V_QUICKTIME with the jxsm sample description of the first codestream")
    void jpegXs() throws Exception {
        var codestream = com.github.auties00.smalt.testkit.Fixtures.read(Path.of("..", "mpeg", "src", "test", "resources", "com", "github", "auties00",
                "smalt", "mpeg", "fuzz", "MpegFuzzTestInputs", "jpegXs", "valid-rgb-lossless.jxc"));
        var track = VideoTrack.builder().id(1).codec(Codec.JPEG_XS).width(37).height(19)
                .timeBase(com.github.auties00.smalt.track.Rational.timeBaseOf(25))
                .frameRate(new com.github.auties00.smalt.track.Rational(25, 1)).build();
        var packets = List.of(new com.github.auties00.smalt.track.Packet(1, codestream, 0, 0, 1, true),
                new com.github.auties00.smalt.track.Packet(1, codestream, 1, 1, 1, true));
        write(DemuxerFuzzTest.class, "matroska", "valid-jpeg-xs.mkv", muxed(MatroskaMuxer::new,
                List.of(track), packets, MediaTags.empty()));
    }

    private static byte[] muxed(Throwing.Function<MediaSink, com.github.auties00.smalt.container.Muxer> factory,
                                List<com.github.auties00.smalt.track.Track> tracks,
                                List<com.github.auties00.smalt.track.Packet> packets, MediaTags tags)
            throws Exception {
        var sink = MediaSink.memory();
        try (var muxer = factory.apply(sink)) {
            for (var element : tracks) {
                muxer.addTrack(element);
            }
            muxer.setTags(tags);
            for (var element : packets) {
                muxer.writePacket(element);
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }

    private static byte[] withMuxedTags(Path file, Throwing.Function<MediaSink,
            com.github.auties00.smalt.container.Muxer> factory, MediaTags tags) throws Exception {
        var sink = MediaSink.memory();
        try (var demuxer = Containers.openDemuxer(MediaSource.of(file)); var muxer = factory.apply(sink)) {
            for (var element : demuxer.tracks()) {
                muxer.addTrack(element);
            }
            muxer.setTags(tags);
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }

    /** Replaces the movie box of a file by a QuickTime compressed movie: cmov holding dcom zlib and cmvd. */
    private static byte[] quickTimeCompressed(byte[] file) {
        var out = new java.io.ByteArrayOutputStream();
        var position = 0;
        while (position + 8 <= file.length) {
            var size = java.nio.ByteBuffer.wrap(file, position, 4).getInt();
            var type = new String(file, position + 4, 4, StandardCharsets.ISO_8859_1);
            if (type.equals("moov")) {
                var deflater = new java.util.zip.Deflater();
                deflater.setInput(file, position, size);
                deflater.finish();
                var compressed = new java.io.ByteArrayOutputStream();
                var buffer = new byte[8192];
                while (!deflater.finished()) {
                    compressed.write(buffer, 0, deflater.deflate(buffer));
                }
                deflater.end();
                var cmvd = java.nio.ByteBuffer.allocate(4 + compressed.size()).putInt(size).put(compressed.toByteArray())
                        .array();
                out.writeBytes(atom("moov", atom("cmov", concat(atom("dcom", "zlib".getBytes(StandardCharsets.ISO_8859_1)),
                        atom("cmvd", cmvd)))));
            } else {
                out.write(file, position, size);
            }
            position += size;
        }
        return out.toByteArray();
    }

    private static byte[] atom(String type, byte[] payload) {
        return java.nio.ByteBuffer.allocate(8 + payload.length).putInt(8 + payload.length)
                .put(type.getBytes(StandardCharsets.ISO_8859_1)).put(payload).array();
    }

    private static byte[] concat(byte[]... parts) {
        var out = new java.io.ByteArrayOutputStream();
        for (var part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    /** Writes a Matroska file of one 16-bit mono PCM track whose frames are compressed with a ContentCompAlgo. */
    private static byte[] compressedMatroska(int algorithm, List<byte[]> frames) {
        var header = element(0x1A45DFA3, concat(uint(0x4286, 1), uint(0x42F7, 1), uint(0x42F2, 4), uint(0x42F3, 8),
                element(0x4282, "matroska".getBytes(StandardCharsets.US_ASCII)), uint(0x4287, 4), uint(0x4285, 2)));
        var info = element(0x1549A966, uint(0x2AD7B1, 1_000_000));
        var encoding = element(0x6D80, element(0x6240, concat(uint(0x5032, 1), element(0x5034, uint(0x4254, algorithm)))));
        var audio = element(0xE1, concat(element(0xB5, java.nio.ByteBuffer.allocate(8).putDouble(8000).array()),
                uint(0x9F, 1), uint(0x6264, 16)));
        var track = element(0xAE, concat(uint(0xD7, 1), uint(0x73C5, 1), uint(0x83, 2),
                element(0x86, "A_PCM/INT/LIT".getBytes(StandardCharsets.US_ASCII)), audio, encoding));
        var blocks = new java.io.ByteArrayOutputStream();
        blocks.writeBytes(uint(0xE7, 0));
        for (var index = 0; index < frames.size(); index++) {
            blocks.writeBytes(element(0xA3, concat(new byte[]{(byte) 0x81, (byte) (index >> 0), 0, (byte) 0x80},
                    frames.get(index))));
        }
        var segment = concat(info, element(0x1654AE6B, track), element(0x1F43B675, blocks.toByteArray()));
        return concat(header, element(0x18538067, segment));
    }

    private static byte[] element(long id, byte[] payload) {
        var out = new java.io.ByteArrayOutputStream();
        var idLength = (64 - Long.numberOfLeadingZeros(id) + 7) / 8;
        for (var i = idLength - 1; i >= 0; i--) {
            out.write((int) (id >>> (8 * i)));
        }
        long size = payload.length;
        var length = 1;
        while (size >= (1L << (7 * length)) - 1) {
            length++;
        }
        var marked = size | (1L << (7 * length));
        for (var i = length - 1; i >= 0; i--) {
            out.write((int) (marked >>> (8 * i)));
        }
        out.writeBytes(payload);
        return out.toByteArray();
    }

    private static byte[] uint(long id, long value) {
        var length = Math.max(1, (64 - Long.numberOfLeadingZeros(value) + 7) / 8);
        var bytes = new byte[length];
        for (var i = 0; i < length; i++) {
            bytes[i] = (byte) (value >>> (8 * (length - 1 - i)));
        }
        return element(id, bytes);
    }

    @Test
    @DisplayName("copies demuxer seeds to the remux target")
    void remux() throws IOException {
        // the remuxer reads ISO base media, Matroska, MPEG-TS and Ogg files
        for (var seed : List.of("mp4/valid-h264-aac.mp4", "mp4/valid-fragmented.mp4", "mp4/valid-alac.m4a",
                "matroska/valid-h264-ac3.mkv", "ogg/valid-opus.opus", "mpegTs/valid-h264-aac.ts")) {
            var file = FuzzSeeds.directory(DemuxerFuzzTest.class, seed.substring(0, seed.indexOf('/')))
                    .resolve(seed.substring(seed.indexOf('/') + 1));
            copy(RemuxFuzzTest.class, "mp4", file.getFileName().toString(), file);
        }
        copy(RemuxFuzzTest.class, "mp4", "valid-mov-text.mp4", FuzzSeeds.directory(SubtitleFuzzTest.class, "read")
                .resolve("valid-mov-text.mp4"));
    }

    @Test
    @DisplayName("writes tagged seeds, with chapters and a cover, of the remux tags target")
    void remuxTags() throws IOException {
        var metadata = Files.createDirectories(Path.of("target", "media-fixtures")).resolve("remux-tags-seed.txt");
        Files.writeString(metadata, ";FFMETADATA1\ntitle=Seed Title\nartist=Seed Artist\nalbum=Seed Album\n\n"
                + "[CHAPTER]\nTIMEBASE=1/1000\nSTART=0\nEND=100\ntitle=One\n\n"
                + "[CHAPTER]\nTIMEBASE=1/1000\nSTART=100\nEND=200\ntitle=Two\n");
        var cover = ffmpeg("png", List.of("-f", "lavfi", "-i", "testsrc2=size=16x16:rate=1"), "-frames:v", "1");
        var sources = FuzzSeeds.directory(RemuxFuzzTest.class, "mp4");
        copy(RemuxFuzzTest.class, "tags", "valid-tagged.m4a", ffmpeg("m4a", List.of("-i",
                sources.resolve("valid-alac.m4a").toString(), "-i", metadata.toString(), "-i", cover.toString()),
                "-map", "0", "-map", "2", "-c", "copy", "-disposition:v", "attached_pic", "-map_metadata", "1",
                "-map_chapters", "1"));
        copy(RemuxFuzzTest.class, "tags", "valid-tagged.mkv", ffmpeg("mkv", List.of("-i",
                sources.resolve("valid-h264-ac3.mkv").toString(), "-i", metadata.toString()), "-map", "0", "-c", "copy",
                "-map_metadata", "1", "-map_chapters", "1", "-attach", cover.toString(), "-metadata:s:t",
                "mimetype=image/png", "-metadata:s:t", "filename=cover.png"));
    }

    @Test
    @DisplayName("writes the seeds of the subtitle cue and markup targets")
    void cues() throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        write(SubtitleFuzzTest.class, "cues", "valid-subrip.bin", cues(0, null, "<i>Hello</i>\nworld", "two"));
        write(SubtitleFuzzTest.class, "cues", "valid-webvtt.bin", cues(1, null,
                "<v Ann>Hello <c.loud>there</c></v>", "<b>two</b>"));
        // "Hello" with a styl box making it italic at 18 px
        var movText = new byte[]{0, 5, 'H', 'e', 'l', 'l', 'o', 0, 0, 0, 22, 's', 't', 'y', 'l', 0, 1, 0, 0, 0, 5,
                0, 1, 2, 18, -1, -1, -1, -1};
        write(SubtitleFuzzTest.class, "cues", "valid-mov-text.bin", cues(2, null, new String(movText,
                StandardCharsets.ISO_8859_1), "\u0000\u0003two"));
        write(SubtitleFuzzTest.class, "cues", "valid-ttml.bin", cues(4, null, TTML_SEED));
        write(SubtitleFuzzTest.class, "cues", "valid-mov-text-modifiers.bin", movTextModifiers());
        write(SubtitleFuzzTest.class, "read", "valid-plain-text.mp4", plainTextFile());
        write(SubtitleFuzzTest.class, "mp4Ttml", "valid-images.bin", imageDocuments());
        write(SubtitleFuzzTest.class, "cues", "valid-ass.bin", cues(3, ASS_HEADER,
                "0,0,Default,,0,0,0,,{\\i1}Hello{\\i0}\\Nworld", "1,0,Default,,0,0,0,,two"));
        write(SubtitleFuzzTest.class, "cues", "valid-webvtt-styled.bin", cues(1, VTT_LAYOUT,
                "<c.loud>Hello</c> <v Ann>there</v>", "<i><b>two</b></i>"));
        write(SubtitleFuzzTest.class, "read", "valid-styled.vtt", (VTT_LAYOUT + "\n\nintro\n00:00.000 --> 00:00.500 "
                + "region:r align:left\n<c.loud>Hello</c> <v Ann>there</v>\n").getBytes(StandardCharsets.UTF_8));
        write(SubtitleFuzzTest.class, "read", "valid-fonts.ass", (ASS_HEADER.replace("[Events]",
                "[Fonts]\nfontname: a_0.ttf\n47&O41\n\n[Events]") + "Dialogue: 0,0:00:00.00,0:00:01.00,Default,,0,0,0,,x\n")
                .getBytes(StandardCharsets.UTF_8));
        write(SubtitleFuzzTest.class, "markup", "valid-subrip.txt",
                "<i>it</i> <b>bold</b> <font color=\"red\">red</font>\n{\\an8}top".getBytes(StandardCharsets.UTF_8));
        write(SubtitleFuzzTest.class, "markup", "valid-webvtt.txt",
                "<v Ann>Hi</v> <c.yellow.bg_blue>c</c> &amp; <00:00:01.000>k".getBytes(StandardCharsets.UTF_8));
        write(SubtitleFuzzTest.class, "markup", "valid-ass.txt",
                "{\\i1}it{\\i0}\\N{\\b1\\c&H00FF00&}green{\\r}\\h end".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("writes the seeds of the bitmap subtitle, caption and closed caption targets and demuxers")
    void bitmapsAndCaptions() throws Exception {
        write(SubtitleFuzzTest.class, "readBitmaps", "valid-imsc-image.ttml", imscImageFile());
        write(SubtitleFuzzTest.class, "readBitmaps", "valid-imsc-image.mp4", mux(List.<com.github.auties00.smalt.track.Track>of(
                com.github.auties00.smalt.track.DataTrack.builder().id(1).codec(Codec.TTML)
                        .timeBase(com.github.auties00.smalt.track.Rational.MILLISECONDS).build()),
                List.of(new com.github.auties00.smalt.track.Packet(1, join(imageDocument(0, 1000, 2), TINY_PNG,
                        TINY_PNG), 0, 0, 1000, true)), Mp4Muxer::new));

        // SCTE 27: the vector's transport stream, and its first message bodies as bitmap packets
        var scte27 = vector("smalt-scte27-subtitles.ts");
        copy(DemuxerFuzzTest.class, "mpegTs", "valid-scte27-subtitles.ts", scte27);
        copy(SubtitleFuzzTest.class, "readBitmaps", "valid-scte27-subtitles.ts", scte27);
        var scte27Demuxed = com.github.auties00.smalt.container.ContainerProbe.demux(scte27, Containers::openDemuxer);
        var scte27Messages = scte27Demuxed.packetsOf(scte27Demuxed.tracks().stream()
                .filter(track -> track.codec() == Codec.SCTE27_SUBTITLE).findFirst().orElseThrow()).stream()
                .limit(3).map(Packet::data).toArray(byte[][]::new);
        write(SubtitleFuzzTest.class, "bitmaps", "valid-scte27.bin", packets(0, null, scte27Messages));
        var script = new CaptionScript().command(0, 1, 0x20).preamble(1, 1, 15, 0).text(2, 1, "Pop on")
                .control(5, 1, 0x11, 0x2E).text(6, 1, "x").command(8, 1, 0x2F).command(16, 1, 0x2C)
                .service(1, 1, join(new byte[]{(byte) 0x98, 0x38, 0x4A, 0, 0, 0x1F, 0}, "dtv".getBytes(
                        StandardCharsets.US_ASCII))).service(16, 1, new byte[]{(byte) 0x8C, 0x01});
        var cc = script.build(20, 10);
        var field1 = new byte[cc.length][];
        for (var frame = 0; frame < cc.length; frame++) {
            field1[frame] = Arrays.copyOf(cc[frame], 6);
        }
        write(SubtitleFuzzTest.class, "captions", "valid-cea608.bin", packets(0, null, field1));
        write(SubtitleFuzzTest.class, "captions", "valid-cea708.bin", packets(17, null, cc));
        // CEA-708 window and pen styles: a ticker tape window, window attributes printing right to left with word
        // wrap, pen attributes and colors, text not to be displayed, a delay and its cancel
        var styles = new CaptionScript()
                .service(1, 1, join(new byte[]{(byte) 0x98, 0x38, (byte) 0xDA, 0x32, 0x71, 0x07, 0x3E},
                        "tick".getBytes(StandardCharsets.US_ASCII), new byte[]{0x0D}, "er".getBytes(
                        StandardCharsets.US_ASCII)))
                .service(3, 1, join(new byte[]{(byte) 0x99, 0x38, 0x10, 0x20, 0x21, 0x0B, 0x15},
                        new byte[]{(byte) 0x97, (byte) 0x83, 0x00, 0x5D, 0x00, (byte) 0x92, 0x00, 0x0B},
                        "wrapped words".getBytes(StandardCharsets.US_ASCII)))
                .service(5, 1, join(new byte[]{(byte) 0x90, 0x06, (byte) 0xC4, (byte) 0x91, (byte) 0xBC, 0x30,
                        0x00}, "big".getBytes(StandardCharsets.US_ASCII), new byte[]{(byte) 0x90, (byte) 0xF5, 0x00},
                        "no".getBytes(StandardCharsets.US_ASCII)))
                .service(7, 1, join(new byte[]{(byte) 0x8D, 0x05, 0x0C}, "later".getBytes(StandardCharsets.US_ASCII)))
                .service(9, 1, new byte[]{(byte) 0x8E})
                .service(16, 1, new byte[]{(byte) 0x8C, 0x03});
        write(SubtitleFuzzTest.class, "captions", "valid-cea708-styles.bin", packets(17, null, styles.build(20,
                10)));

        var h264 = new byte[cc.length][];
        var hevc = new byte[cc.length][];
        var mpeg2 = new byte[cc.length][];
        for (var frame = 0; frame < cc.length; frame++) {
            h264[frame] = prefixed(CaptionScript.seiUnit(cc[frame], false));
            hevc[frame] = prefixed(CaptionScript.seiUnit(cc[frame], true));
            mpeg2[frame] = join(new byte[]{0, 0, 1, 0, 0, 0x0F, (byte) 0xFF, (byte) 0xF8}, new byte[]{0, 0, 1,
                    (byte) 0xB2}, CaptionScript.ga94(cc[frame]), new byte[]{0, 0, 1, 1, 0x12, 0x34});
        }
        write(SubtitleFuzzTest.class, "closedCaptions", "valid-h264.bin", packets(0, null, h264));
        write(SubtitleFuzzTest.class, "closedCaptions", "valid-hevc.bin", packets(1, null, hevc));
        write(SubtitleFuzzTest.class, "closedCaptions", "valid-mpeg2.bin", packets(2, null, mpeg2));
        var vvc = new byte[cc.length][];
        for (var frame = 0; frame < cc.length; frame++) {
            vvc[frame] = prefixed(CaptionScript.seiUnit(cc[frame], com.github.auties00.smalt.track.Codec.VVC));
        }
        write(SubtitleFuzzTest.class, "closedCaptions", "valid-vvc.bin", packets(4, null, vvc));
    }

    /** Returns a NAL unit behind a four-byte length. */
    private static byte[] prefixed(byte[] unit) {
        return join(new byte[]{(byte) (unit.length >>> 24), (byte) (unit.length >>> 16), (byte) (unit.length >>> 8),
                (byte) unit.length}, unit);
    }

    /** Joins byte arrays. */
    private static byte[] join(byte[]... parts) {
        var out = new java.io.ByteArrayOutputStream();
        for (var part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    /** Returns the packets of a FuzzPackets input with one header field and a configuration, every packet key. */
    private static byte[] packets(int options, byte[] config, byte[]... packets) {
        var out = new java.io.ByteArrayOutputStream();
        out.write(options);
        if (config != null) {
            out.writeBytes(config);
        }
        for (var packet : packets) {
            out.writeBytes(FuzzPackets.MARKER);
            out.write(1);
            out.writeBytes(packet);
        }
        return out.toByteArray();
    }

    @Test
    @DisplayName("writes ambisonic seeds: SA3D and chan in MP4 and QuickTime, CAF labels, the B-format WAVE "
            + "sub-format, BW64 ADM and Opus mapping family 2")
    void ambisonic() throws Exception {
        var foa = ffmpeg("wav", tone(8000, 0.05), "-c:a", "pcm_s16le", "-ac", "6");
        try (var demuxer = Containers.openDemuxer(MediaSource.of(foa))) {
            var packets = new java.util.ArrayList<com.github.auties00.smalt.track.Packet>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                packets.add(packet);
            }
            var track = (com.github.auties00.smalt.track.AudioTrack) demuxer.tracks().getFirst();
            var headLocked = track.toBuilder().layout(ChannelLayout.ofAmbisonics(Ambisonics.of(1),
                    List.of(Speaker.FRONT_LEFT, Speaker.FRONT_RIGHT))).build();
            write(DemuxerFuzzTest.class, "mp4", "valid-ambisonic-pcm.mp4", mux(List.of(headLocked), packets,
                    sink -> new Mp4Muxer(sink, Mp4MuxerOptions.builder().brand(Mp4MuxerOptions.Brand.MP4).build())));
        }
        var bFormat = ffmpeg("wav", tone(8000, 0.05), "-c:a", "pcm_s16le", "-ac", "4");
        try (var demuxer = Containers.openDemuxer(MediaSource.of(bFormat))) {
            var packets = new java.util.ArrayList<com.github.auties00.smalt.track.Packet>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                packets.add(packet);
            }
            var track = (com.github.auties00.smalt.track.AudioTrack) demuxer.tracks().getFirst();
            write(DemuxerFuzzTest.class, "wav", "valid-ambisonic-bformat.wav", mux(List.of(track.toBuilder()
                    .layout(ChannelLayout.ofAmbisonics(Ambisonics.ofFurseMalham(4))).build()), packets, WavMuxer::new));
        }
        copy(DemuxerFuzzTest.class, "ogg", "valid-opus-ambisonic.opus", ffmpeg("opus", tone(48000, 0.1),
                "-ac", "4", "-c:a", "libopus", "-mapping_family", "2", "-b:a", "48k"));
        copy(DemuxerFuzzTest.class, "wav", "valid-adm-hoa.wav", Path.of("src", "test", "resources", "samples", "wav",
                "adm-hoa-order1-sn3d.wav"));
        try (var demuxer = Containers.openDemuxer(MediaSource.of(bFormat))) {
            var packets = new java.util.ArrayList<com.github.auties00.smalt.track.Packet>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                packets.add(packet);
            }
            var track = (com.github.auties00.smalt.track.AudioTrack) demuxer.tracks().getFirst();
            // a Core Audio higher-order ambisonics tag in a QuickTime chan atom, and HOA channel labels in CAF
            write(DemuxerFuzzTest.class, "mp4", "valid-ambisonic-chan.mov", mux(List.of(track.toBuilder()
                    .layout(ChannelLayout.ofAmbisonics(Ambisonics.of(1, Ambisonics.Normalization.N3D))).build()),
                    packets, sink -> new Mp4Muxer(sink, Mp4MuxerOptions.builder()
                            .brand(Mp4MuxerOptions.Brand.QUICKTIME).build())));
            write(DemuxerFuzzTest.class, "caf", "valid-ambisonic-labels.caf", mux(List.of(track.toBuilder()
                    .layout(ChannelLayout.ofAmbisonics(new Ambisonics(Ambisonics.Normalization.N3D,
                            List.of(3, 1, 2, 0)))).build()), packets, CafMuxer::new));
        }
    }

    @Test
    @DisplayName("writes the seeds of the MP4 demuxer's event message boxes")
    void eventMessages() throws IOException, MediaException, MediaException.Malformed, InterruptedException {
        // version 1 boxes before the moof of Smalt's fragments, each opened by a styp and a sidx
        var h264 = ffmpeg("mp4", video(64, 48, 6), "-c:v", "libx264", "-preset", "ultrafast", "-g", "2");
        var options = com.github.auties00.smalt.container.mp4.FragmentedMp4MuxerOptions.cmaf().toBuilder()
                .segmentIndex(com.github.auties00.smalt.container.mp4.FragmentedMp4MuxerOptions.SegmentIndex.PER_FRAGMENT)
                .fragmentMicros(200_000).build();
        var sink = MediaSink.memory();
        try (var source = MediaSource.of(h264);
             var demuxer = new com.github.auties00.smalt.container.mp4.Mp4Demuxer(source);
             var muxer = new com.github.auties00.smalt.container.mp4.FragmentedMp4Muxer(sink, options)) {
            for (var element : demuxer.tracks()) {
                muxer.addTrack(element);
            }
            muxer.addEventMessage(com.github.auties00.smalt.container.EventMessage.of("urn:scte:scte35:2013:bin", "",
                    90_000, 9_000, 90_000, 1, new byte[]{(byte) 0xFC, 0x30, 0x11}));
            muxer.addEventMessage(com.github.auties00.smalt.container.EventMessage.of("https://aomedia.org/emsg/ID3",
                    "", 1000, 400, com.github.auties00.smalt.container.EventMessage.UNKNOWN_DURATION, 2,
                    "ID3".getBytes(StandardCharsets.US_ASCII)));
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        write(DemuxerFuzzTest.class, "mp4", "valid-emsg-v1.mp4", sink.toByteArray());
        // version 0 boxes after the sidx of AndroidX Media3's DASH segments (Apache-2.0)
        var joined = new java.io.ByteArrayOutputStream();
        for (var part : List.of("segment_init.mp4", "segment_1.m4s", "segment_2.m4s")) {
            joined.writeBytes(Files.readAllBytes(FuzzSeeds.vector("media3-dash-multi-segment-with-emsg0-" + part)));
        }
        write(DemuxerFuzzTest.class, "mp4", "valid-emsg-v0.mp4", joined.toByteArray());
    }

    @Test
    @DisplayName("writes the seeds of VC-1, uncompressed video and BCP 47 language tags in MP4 and Matroska")
    void codecMatrix() throws Exception {
        var timeBase = Rational.timeBaseOf(90_000);
        // an advanced profile sequence header (64x48, progressive) and entry point
        var vc1 = VideoTrack.builder().id(1).codec(Codec.VC1).timeBase(timeBase).width(64).height(48)
                .frameRate(new Rational(25, 1)).languageTag("en-US")
                .codecConfig(new byte[]{0, 0, 1, 0x0F, (byte) 0xC2, 0x00, 0x00, 0x1F, (byte) 0xC0, 0x17, (byte) 0x80,
                        0, 0, 1, 0x0E, 0x40, 0x00, 0x00, 0x01, (byte) 0xF8}).build();
        var raw = com.github.auties00.smalt.video.RawVideoFormat.of(com.github.auties00.smalt.video.RawPixelFormat.PAL2)
                .withPalette(new int[]{0xFF102030, 0xFF405060, 0xFFFFFFFF, 0xFF000000}).withRowAlignment(2);
        var palette = VideoTrack.builder().id(2).codec(Codec.RAW_VIDEO).timeBase(timeBase).width(8).height(4)
                .codecConfig(raw.toCodecConfig()).languageTag("zh-Hant-TW").build();
        var uyvy = VideoTrack.builder().id(3).codec(Codec.RAW_VIDEO).timeBase(timeBase).width(8).height(4)
                .codecConfig(com.github.auties00.smalt.video.RawVideoFormat.of(
                        com.github.auties00.smalt.video.RawPixelFormat.UYVY422).toCodecConfig()).build();
        var packets = new ArrayList<com.github.auties00.smalt.track.Packet>();
        for (var index = 0; index < 3; index++) {
            var key = index == 0;
            packets.add(new com.github.auties00.smalt.track.Packet(1, new byte[]{0, 0, 1, 0x0D, (byte) (key ? 0x10 : 0x50),
                    0x22}, 3600L * index, 3600L * index, 3600, key));
            packets.add(new com.github.auties00.smalt.track.Packet(2, new byte[8], 3600L * index, 3600L * index, 3600,
                    true));
            packets.add(new com.github.auties00.smalt.track.Packet(3, new byte[64], 3600L * index, 3600L * index, 3600,
                    true));
        }
        write(DemuxerFuzzTest.class, "mp4", "valid-vc1-raw-elng.mov", mux(List.of(vc1, palette, uyvy), packets,
                sink -> new Mp4Muxer(sink, Mp4MuxerOptions.quickTime())));
        write(DemuxerFuzzTest.class, "matroska", "valid-vc1-raw-bcp47.mkv", mux(List.of(vc1, uyvy),
                packets.stream().filter(packet -> packet.trackId() != 2).toList(),
                com.github.auties00.smalt.container.matroska.MatroskaMuxer::new));
        // a main profile track (STRUCT_C 40 00 00 01, no B frames) in the payload format header of SMPTE RP 227 5.3.1:
        // an I frame, then P frames, whose bytes need emulation prevention
        var main = VideoTrack.builder().id(1).codec(Codec.VC1).timeBase(timeBase).width(64).height(48)
                .codecConfig(new byte[]{0x40, 0x00, 0x00, 0x01}).build();
        var mainPackets = new ArrayList<com.github.auties00.smalt.track.Packet>();
        for (var index = 0; index < 3; index++) {
            var key = index == 0;
            mainPackets.add(new com.github.auties00.smalt.track.Packet(1, new byte[]{(byte) (key ? 0x00 : 0x20), 0, 0,
                    1, 0x55, 0, 0}, 3600L * index, 3600L * index, 3600, key));
        }
        write(DemuxerFuzzTest.class, "mpegTs", "valid-vc1-main.ts", mux(List.of(main), mainPackets,
                com.github.auties00.smalt.container.ts.TsMuxer::new));
    }

    @Test
    @DisplayName("writes the seed of data tracks in MP4")
    void dataTracks() throws Exception {
        var tracks = new ArrayList<com.github.auties00.smalt.track.Track>();
        var packets = new ArrayList<com.github.auties00.smalt.track.Packet>();
        // a GoPro metadata track and ID3 timed metadata, which becomes a urim entry
        tracks.add(com.github.auties00.smalt.track.DataTrack.builder().id(3).timeBase(Rational.timeBaseOf(1000))
                .format("gpmd").handler("meta").codecConfig(new byte[4]).build());
        tracks.add(com.github.auties00.smalt.track.DataTrack.builder().id(4).timeBase(Rational.timeBaseOf(1000))
                .handler("id3").build());
        for (var index = 0; index < 2; index++) {
            packets.add(new com.github.auties00.smalt.track.Packet(3, "DEVC   ".getBytes(
                    StandardCharsets.US_ASCII), 500L * index, 500L * index, 500, true));
            packets.add(new com.github.auties00.smalt.track.Packet(4, "ID3      ".getBytes(
                    StandardCharsets.US_ASCII), 500L * index, 500L * index, 500, true));
        }
        write(DemuxerFuzzTest.class, "mp4", "valid-data-tracks.mp4", mux(tracks, packets,
                sink -> new Mp4Muxer(sink, Mp4MuxerOptions.mp4())));
    }

    /** Muxes packets into memory. */
    private static byte[] mux(List<com.github.auties00.smalt.track.Track> tracks,
                              List<com.github.auties00.smalt.track.Packet> packets,
                              Throwing.Function<MediaSink, com.github.auties00.smalt.container.Muxer> factory)
            throws Exception {
        var sink = MediaSink.memory();
        try (var muxer = factory.apply(sink)) {
            for (var element : tracks) {
                muxer.addTrack(element);
            }
            for (var element : packets) {
                muxer.writePacket(element);
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }

    @Test
    @DisplayName("writes the seeds of the ICC and PCM targets")
    void profilesAndPcm() throws IOException, MediaException, InterruptedException {
        write(ColorFuzzTest.class, "icc", "valid-srgb.icc", ColorProfile.srgb().toByteArray());
        write(ColorFuzzTest.class, "icc", "valid-display-p3.icc", ColorProfile.displayP3().toByteArray());
        write(ColorFuzzTest.class, "icc", "valid-rec2020.icc", ColorProfile.rec2020().toByteArray());
        write(ColorFuzzTest.class, "icc", "valid-gray.icc", ColorProfile.grayGamma22().toByteArray());
        write(ColorFuzzTest.class, "icc", "valid-lcms-pq.icc", Files.readAllBytes(Path.of("src", "test", "resources",
                "com", "github", "auties00", "smalt", "image", "color", "hdr", "lcms-pq.icc")));
        for (var name : new String[]{"mpe-rgb", "link-mpe-rgb", "abstract-mpe-lab", "named-cmyk"}) {
            write(ColorFuzzTest.class, "icc", "valid-" + name + ".icc", Files.readAllBytes(Path.of("src", "test",
                    "resources", "com", "github", "auties00", "smalt", "image", "color", "advanced", name + ".icc")));
        }
        for (var name : new String[]{"ink2", "ink3-lut8"}) {
            write(ColorFuzzTest.class, "icc", "valid-" + name + ".icc", Files.readAllBytes(Path.of("src", "test",
                    "resources", "com", "github", "auties00", "smalt", "image", "color", "inks", name + ".icc")));
        }
        var codecs = Arrays.stream(Codec.values()).filter(Codec::isPcm).toList();
        var s16 = ffmpeg("wav", tone(8000, 0.02), "-c:a", "pcm_s16le", "-ac", "2");
        write(PcmFuzzTest.class, "pcm", "valid-s16le.bin", FuzzSeeds.packets(s16, Codec.PCM_S16LE,
                codecs.indexOf(Codec.PCM_S16LE) << 1, 8));
        var f32 = ffmpeg("wav", tone(8000, 0.02), "-c:a", "pcm_f32le");
        write(PcmFuzzTest.class, "pcm", "valid-f32le.bin", FuzzSeeds.packets(f32, Codec.PCM_F32LE,
                codecs.indexOf(Codec.PCM_F32LE) << 1, 8));
    }

    /**
     * Replaces the leading tag of an MP3 with an ID3v2.4 tag whose {@code SEEK} frame points 100 bytes short of a
     * second ID3v2.4 tag placed after the audio, without a footer, so only a forward search from the target finds it.
     */
    private static byte[] seekForward(byte[] mp3) {
        var audioStart = (int) com.github.auties00.smalt.internal.tags.Id3v2Tag.size(mp3, 0);
        var audio = Arrays.copyOfRange(mp3, audioStart, mp3.length);
        var seek = ByteBuffer.allocate(4).putInt(audio.length - 100).array();
        var leading = id3v24Tag(id3v24Frame("TIT2", text("Seed lead")), id3v24Frame("SEEK", seek));
        var located = id3v24Tag(id3v24Frame("TIT2", text("Seed seek")), id3v24Frame("TALB", text("Seed")));
        var output = new java.io.ByteArrayOutputStream();
        output.writeBytes(leading);
        output.writeBytes(audio);
        output.writeBytes(located);
        return output.toByteArray();
    }

    /** Returns a UTF-8 ID3v2.4 text frame payload. */
    private static byte[] text(String value) {
        var bytes = value.getBytes(StandardCharsets.UTF_8);
        var payload = new byte[bytes.length + 1];
        payload[0] = 3;
        System.arraycopy(bytes, 0, payload, 1, bytes.length);
        return payload;
    }

    /** Returns an ID3v2.4 frame without flags. */
    private static byte[] id3v24Frame(String id, byte[] payload) {
        var output = new java.io.ByteArrayOutputStream();
        output.writeBytes(id.getBytes(StandardCharsets.US_ASCII));
        output.writeBytes(syncsafe(payload.length));
        output.writeBytes(new byte[2]);
        output.writeBytes(payload);
        return output.toByteArray();
    }

    /** Returns an ID3v2.4 tag without flags or padding. */
    private static byte[] id3v24Tag(byte[]... frames) {
        var body = new java.io.ByteArrayOutputStream();
        for (var frame : frames) {
            body.writeBytes(frame);
        }
        var output = new java.io.ByteArrayOutputStream();
        output.writeBytes(new byte[]{'I', 'D', '3', 4, 0, 0});
        output.writeBytes(syncsafe(body.size()));
        output.writeBytes(body.toByteArray());
        return output.toByteArray();
    }

    /** Returns a 28-bit syncsafe integer. */
    private static byte[] syncsafe(int value) {
        return new byte[]{(byte) (value >> 21 & 0x7F), (byte) (value >> 14 & 0x7F), (byte) (value >> 7 & 0x7F),
                (byte) (value & 0x7F)};
    }

    /**
     * Appends a Lyrics3 v2.00 block (indications, lyrics, extended title and an image link), an enhanced ID3v1
     * {@code TAG+} block and an ID3v1 tag to an MP3 stream.
     */
    private static byte[] legacyTrailingTags(byte[] mp3) {
        var fields = "IND00003110LYR00013[00:01]seed\r\nETT00037A seed title longer than thirty bytesIMG00010seed.jpg||";
        var lyrics = "LYRICSBEGIN" + fields;
        var plus = new byte[227];
        var v1 = new byte[128];
        System.arraycopy("TAG+".getBytes(StandardCharsets.US_ASCII), 0, plus, 0, 4);
        System.arraycopy("y bytes".getBytes(StandardCharsets.US_ASCII), 0, plus, 4, 7);
        plus[184] = 2;
        System.arraycopy("Seed Genre".getBytes(StandardCharsets.US_ASCII), 0, plus, 185, 10);
        System.arraycopy("000:01000:02".getBytes(StandardCharsets.US_ASCII), 0, plus, 215, 12);
        System.arraycopy("TAGA seed title longer than thirt".getBytes(StandardCharsets.US_ASCII), 0, v1, 0, 33);
        v1[127] = (byte) 0xFF;
        var output = new java.io.ByteArrayOutputStream();
        output.writeBytes(mp3);
        output.writeBytes((lyrics + String.format("%06d", lyrics.length()) + "LYRICS200")
                .getBytes(StandardCharsets.US_ASCII));
        output.writeBytes(plus);
        output.writeBytes(v1);
        return output.toByteArray();
    }

    /** Puts an ID3v2.4 tag titled "Seed" before a FLAC stream, as some taggers do. */
    private static byte[] leadingId3(byte[] flac) {
        var text = "\u0003Seed".getBytes(StandardCharsets.ISO_8859_1);
        var frame = new java.io.ByteArrayOutputStream();
        frame.writeBytes("TIT2".getBytes(StandardCharsets.US_ASCII));
        frame.writeBytes(syncsafe(text.length));
        frame.writeBytes(new byte[2]);
        frame.writeBytes(text);
        var output = new java.io.ByteArrayOutputStream();
        output.writeBytes(new byte[]{'I', 'D', '3', 4, 0, 0});
        output.writeBytes(syncsafe(frame.size()));
        output.writeBytes(frame.toByteArray());
        output.writeBytes(flac);
        return output.toByteArray();
    }

    /** Adds an ID3v2.4 tag without padding and an ID3v1 tag, both titled "Seed", to a raw stream. */
    private static byte[] withTags(byte[] stream) throws IOException, MediaException, InterruptedException {
        return TagEditor.write(stream, MediaTags.builder().set(StandardTag.TITLE, "Seed").build(),
                TagWriteOptions.builder().padding(0).id3v1Mode(TagWriteOptions.Id3v1Mode.ALWAYS).build());
    }

    /** Remuxes a transport stream with a component name for every track and the hearing-impaired audio type. */
    private static byte[] namedTracks(byte[] ts) throws IOException, MediaException, MediaException.Malformed,
            MediaException.Unsupported, InterruptedException {
        var sink = MediaSink.memory();
        try (var demuxer = Containers.openDemuxer(MediaSource.of(ts)); var muxer = new TsMuxer(sink)) {
            var tags = MediaTags.builder();
            for (var track : demuxer.tracks()) {
                muxer.addTrack(track);
                tags.track(TrackTags.of(track.id(), "Stream " + track.id(), TrackDisposition.HEARING_IMPAIRED));
            }
            muxer.setTags(tags.build());
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }

    /**
     * Remuxes a transport stream of video and audio as two programs, the video with synchronous KLV metadata in the
     * first and the audio in the second, each named in the service description table.
     */
    static byte[] klvPrograms(byte[] ts) throws IOException, MediaException, MediaException.Malformed,
            MediaException.CapacityExceeded, InterruptedException {
        var sink = MediaSink.memory();
        try (var demuxer = Containers.openDemuxer(MediaSource.of(ts)); var muxer = new TsMuxer(sink)) {
            var klv = com.github.auties00.smalt.track.DataTrack.builder().id(99).timeBase(Rational.timeBaseOf(90_000))
                    .handler("klv").build();
            for (var track : demuxer.tracks()) {
                muxer.addTrack(track, track.kind() == com.github.auties00.smalt.track.TrackKind.AUDIO ? 2 : 1);
            }
            muxer.addTrack(klv, 1);
            muxer.setProgramTags(1, MediaTags.builder().set(StandardTag.TITLE, "Video").set(StandardTag.PUBLISHER,
                    "Smalt").build());
            muxer.setProgramTags(2, MediaTags.builder().set(StandardTag.TITLE, "Radio è").build());
            var next = 0L;
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                var id = packet.trackId();
                var track = demuxer.tracks().stream().filter(t -> t.id() == id).findFirst().orElseThrow();
                var time = track.timeBase().rescale(packet.dts() != com.github.auties00.smalt.track.Packet.NO_TIMESTAMP
                        ? packet.dts() : packet.pts(), Rational.timeBaseOf(90_000));
                while (next <= time) {
                    var item = new byte[]{0x06, 0x0E, 0x2B, 0x34, 0x02, 0x0B, 0x01, 0x01, 0x0E, 0x01, 0x03, 0x01,
                            0x01, 0x00, 0x00, 0x00, 4, 5, 2, (byte) (next >> 8), (byte) next};
                    muxer.writePacket(new com.github.auties00.smalt.track.Packet(99, item, next, next, 9_000, true));
                    next += 9_000;
                }
                muxer.writePacket(packet);
            }
            muxer.finish();
        }
        return sink.toByteArray();
    }

    /** The document of the TTML seed: two timed paragraphs with a style, a span and a line break. */
    private static final String TTML_SEED = "<tt xmlns=\"http://www.w3.org/ns/ttml\" xmlns:tts=\"http://www.w3.org/ns/ttml#styling\">"
            + "<body><div><p begin=\"0s\" end=\"1s\">Hello <span tts:fontStyle=\"italic\">there</span></p>"
            + "<p begin=\"1s\" end=\"2s\">two<br/>lines</p></div></body></tt>";

    /**
     * A 1x1 RGBA PNG image whose pixel data is a stored deflate block, so that the bytes do not depend on the zlib
     * build.
     */
    private static final byte[] TINY_PNG = java.util.HexFormat.of().parseHex("89504e470d0a1a0a0000000d494844520000"
            + "00010000000108060000001f15c48900000010494441547801010500faff00204060ff030401c0fd9a4c7f0000000049454e44ae"
            + "426082");

    /**
     * The TTML seed of the bitmap file target: an IMSC 1.1 image document whose regions show the image embedded as
     * a TTML2 resource, as a SMPTE-TT {@code smpte:image} and as a {@code data:} URI.
     */
    private static byte[] imscImageFile() {
        var base64 = java.util.Base64.getEncoder().encodeToString(TINY_PNG);
        return ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<tt xmlns=\"http://www.w3.org/ns/ttml\" "
                + "xmlns:tts=\"http://www.w3.org/ns/ttml#styling\" "
                + "xmlns:smpte=\"http://www.smpte-ra.org/schemas/2052-1/2010/smpte-tt\" "
                + "xmlns:itts=\"http://www.w3.org/ns/ttml/profile/imsc1#styling\" tts:extent=\"64px 32px\" "
                + "xml:lang=\"en\"><head><metadata><smpte:image xml:id=\"s\" imagetype=\"PNG\" encoding=\"Base64\">"
                + base64 + "</smpte:image></metadata><resources><data xml:id=\"d\" encoding=\"base64\">" + base64
                + "</data></resources><layout><region xml:id=\"a\" tts:origin=\"0px 0px\" tts:extent=\"16px 16px\"/>"
                + "<region xml:id=\"b\" tts:origin=\"16px 0px\" tts:extent=\"16px 16px\" itts:forcedDisplay=\"true\"/>"
                + "<region xml:id=\"c\" tts:origin=\"32px 16px\" tts:extent=\"1px 1px\"/></layout></head><body>"
                + "<div region=\"a\" begin=\"0s\" end=\"2s\"><image src=\"#d\" type=\"image/png\"/></div>"
                + "<div region=\"b\" begin=\"1s\" end=\"3s\" smpte:backgroundImage=\"#s\"/>"
                + "<div region=\"c\" begin=\"2s\" end=\"4s\"><image src=\"data:image/png;base64," + base64
                + "\" type=\"image/png\"/></div></body></tt>\n").getBytes(StandardCharsets.UTF_8);
    }

    /**
     * The seed of the MP4 TTML target: an IMSC image document followed by two PNG images, a text document, and a
     * document followed by one image, the image {@link #TINY_PNG}.
     */
    private static byte[] imageDocuments() {
        var png = TINY_PNG;
        var out = new java.io.ByteArrayOutputStream();
        out.write(0);
        var packets = List.of(join(imageDocument(0, 1000, 2), png, png),
                "<tt xmlns=\"http://www.w3.org/ns/ttml\"><body><p begin=\"1s\" end=\"2s\">text</p></body></tt>"
                        .getBytes(StandardCharsets.UTF_8),
                join(imageDocument(2000, 3000, 1), png));
        for (var packet : packets) {
            out.writeBytes(FuzzPackets.MARKER);
            out.write(1);
            out.writeBytes(packet);
        }
        return out.toByteArray();
    }

    private static byte[] imageDocument(int begin, int end, int images) {
        var divs = new StringBuilder();
        for (var image = 1; image <= images; image++) {
            divs.append("<div begin=\"").append(begin).append("ms\" end=\"").append(end)
                    .append("ms\" smpte:backgroundImage=\"urn:mpeg:14496-30:subs:").append(image).append("\"/>");
        }
        return ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<tt xmlns=\"http://www.w3.org/ns/ttml\" "
                + "xmlns:smpte=\"http://www.smpte-ra.org/schemas/2052-1/2010/smpte-tt\" xml:lang=\"en\"><body>" + divs
                + "</body></tt>\n").getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Returns a 3GPP timed text input whose sample entry scrolls text in and out from right to left in a 384x288
     * region, and whose samples carry a link, blinking, a scroll delay, a text box and a wrap mode (3GPP TS 26.245
     * 5.17.1), then the same text without a delay.
     */
    private static byte[] movTextModifiers() {
        var config = new byte[]{0, 0, 0, (byte) 0xE0, 1, -1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 16,
                -1, -1, -1, -1, 0, 0, 0, 18, 'f', 't', 'a', 'b', 0, 1, 0, 1, 5, 'S', 'e', 'r', 'i', 'f'};
        var text = new byte[]{0, 10, 'V', 'i', 's', 'i', 't', ' ', 's', 'i', 't', 'e'};
        var boxes = new byte[]{0, 0, 0, 22, 'h', 'r', 'e', 'f', 0, 6, 0, 10, 8, 'h', 't', 't', 'p', ':', '/', '/', 'x',
                0, 0, 0, 0, 12, 'b', 'l', 'n', 'k', 0, 0, 0, 5, 0, 0, 0, 12, 'd', 'l', 'a', 'y', 0, 0, 1, (byte) 0xF4,
                0, 0, 0, 16, 't', 'b', 'o', 'x', 0, (byte) 228, 0, 0, 1, 32, 1, (byte) 128, 0, 0, 0, 9, 't', 'w',
                'r', 'p', 0};
        var out = new java.io.ByteArrayOutputStream();
        out.write(2);
        out.writeBytes(config);
        out.writeBytes(FuzzPackets.MARKER);
        out.write(1);
        out.writeBytes(text);
        out.writeBytes(boxes);
        out.writeBytes(FuzzPackets.MARKER);
        out.write(1);
        out.writeBytes(text);
        return out.toByteArray();
    }

    /** Returns an MP4 file holding a plain text track ({@code sbtt}, {@code text/plain}) of overlapping cues. */
    private static byte[] plainTextFile() throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.LimitExceeded, MediaException.CapacityExceeded, InterruptedException {
        var track = com.github.auties00.smalt.subtitle.SubtitleEncoder.plainTextTrack("sbtt", 1);
        var encoder = new com.github.auties00.smalt.subtitle.SubtitleEncoder(track);
        var sink = MediaSink.memory();
        try (var muxer = new Mp4Muxer(sink)) {
            muxer.addTrack(track);
            muxer.writePacket(encoder.encode(com.github.auties00.smalt.subtitle.SubtitleCue.of(200_000, 900_000,
                    "First line\nsecond line"), com.github.auties00.smalt.subtitle.SubtitleMarkup.SUBRIP));
            muxer.writePacket(encoder.encode(com.github.auties00.smalt.subtitle.SubtitleCue.of(600_000, 1_500_000,
                    "Overlap"), com.github.auties00.smalt.subtitle.SubtitleMarkup.SUBRIP));
            muxer.finish();
        }
        return sink.toByteArray();
    }

    private static byte[] cues(int codec, String config, String... texts) {
        // mov_text samples are binary, carried here as ISO 8859-1 strings
        var charset = codec == 2 ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8;
        var parts = Arrays.stream(texts).map(text -> new FuzzPackets.Part(text.getBytes(charset), true)).toList();
        var header = new byte[1 + (config == null ? 0 : config.getBytes(StandardCharsets.UTF_8).length)];
        header[0] = (byte) codec;
        if (config != null) {
            var bytes = config.getBytes(StandardCharsets.UTF_8);
            System.arraycopy(bytes, 0, header, 1, bytes.length);
        }
        var out = new java.io.ByteArrayOutputStream();
        out.writeBytes(header);
        for (var part : parts) {
            out.writeBytes(FuzzPackets.MARKER);
            out.write(1);
            out.writeBytes(part.data());
        }
        return out.toByteArray();
    }

    /**
     * Replaces the top-level boxes of the given types by their gzip-compressed forms ({@code !mov}, {@code !mof}),
     * every offset left unchanged, as the offsets of a file with compressed boxes count in the file uncompressed.
     */
    private static byte[] compressBoxes(byte[] file, java.util.Set<String> types) throws IOException {
        var out = new java.io.ByteArrayOutputStream();
        var position = 0;
        var compressed = 0;
        while (position + 8 <= file.length) {
            var size = java.nio.ByteBuffer.wrap(file, position, 4).getInt();
            var type = new String(file, position + 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
            if (types.contains(type)) {
                var payload = new java.io.ByteArrayOutputStream();
                try (var zip = new java.util.zip.GZIPOutputStream(payload)) {
                    zip.write(file, position + 8, size - 8);
                }
                out.writeBytes(java.nio.ByteBuffer.allocate(8).putInt(8 + payload.size())
                        .put(java.util.Map.of("moov", "!mov", "moof", "!mof").get(type)
                                .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))
                        .array());
                payload.writeTo(out);
                compressed++;
            } else {
                out.write(file, position, size);
            }
            position += size;
        }
        if (compressed == 0) {
            throw new IllegalStateException("no " + types + " box");
        }
        return out.toByteArray();
    }

    @Test
    @DisplayName("HLS and DASH presentations packaged by Smalt from the behavior samples, the first half second")
    void presentations() throws IOException, MediaException, InterruptedException {
        for (var name : PresentationSamples.names()) {
            var sample = PresentationSamples.of(name, 500_000);
            write(DemuxerFuzzTest.class, name.startsWith("dash") ? "dash" : "hls", "valid-" + name,
                    FuzzPresentations.pack(sample.manifestBytes(), sample.others()));
        }
    }

    @Test
    @DisplayName("HLS presentations with the tags of the revised specification, and live HLS presentations: every "
            + "version of their media playlists, one segment or part more each")
    void hlsTags() throws IOException, MediaException, InterruptedException {
        var cmaf = PresentationSamples.of("hls-cmaf", Long.MAX_VALUE);
        var files = new java.util.LinkedHashMap<>(cmaf.others());
        var master = new String(cmaf.manifestBytes(), StandardCharsets.UTF_8).replace("#EXT-X-INDEPENDENT-SEGMENTS",
                "#EXT-X-INDEPENDENT-SEGMENTS\n#EXT-X-DEFINE:NAME=\"video\",VALUE=\"clip_video\"\n"
                        + "#EXT-X-START:TIME-OFFSET=0.5\n#EXT-X-SESSION-KEY:METHOD=SAMPLE-AES,URI=\"skd://seed\","
                        + "KEYFORMAT=\"com.apple.streamingkeydelivery\"");
        var video = new String(files.get("clip_video.m3u8"), StandardCharsets.UTF_8);
        files.put("clip_video.m3u8", withParts(video, true).getBytes(StandardCharsets.UTF_8));
        write(DemuxerFuzzTest.class, "hls", "valid-hls-tags", FuzzPresentations.pack(master.getBytes(
                StandardCharsets.UTF_8), files));

        var ts = PresentationSamples.of("hls-ts", Long.MAX_VALUE);
        var tsFiles = new ArrayList<java.util.Map.Entry<String, byte[]>>();
        for (var entry : ts.others().entrySet()) {
            if (entry.getKey().equals("clip.m3u8") || entry.getKey().equals("cues.m3u8")) {
                for (var version : progressive(new String(entry.getValue(), StandardCharsets.UTF_8))) {
                    tsFiles.add(java.util.Map.entry(entry.getKey(), version.getBytes(StandardCharsets.UTF_8)));
                }
            } else {
                tsFiles.add(entry);
            }
        }
        write(DemuxerFuzzTest.class, "hlsLive", "valid-hls-live-ts", FuzzPresentations.pack(ts.manifestBytes(),
                tsFiles));

        var llFiles = new ArrayList<java.util.Map.Entry<String, byte[]>>();
        for (var entry : cmaf.others().entrySet()) {
            var name = entry.getKey();
            if (name.endsWith(".m3u8") && !name.contains("iframes")) {
                var text = new String(entry.getValue(), StandardCharsets.UTF_8);
                if (name.equals("clip_video.m3u8")) {
                    text = withParts(text, false);
                }
                for (var version : progressive(text)) {
                    llFiles.add(java.util.Map.entry(name, version.getBytes(StandardCharsets.UTF_8)));
                }
            } else {
                llFiles.add(entry);
            }
        }
        write(DemuxerFuzzTest.class, "hlsLive", "valid-hls-live-ll", FuzzPresentations.pack(master.getBytes(
                StandardCharsets.UTF_8), llFiles));
    }

    @Test
    @DisplayName("a live DASH presentation: the template layout's manifest made dynamic, then its static version")
    void dashLive() throws IOException, MediaException, InterruptedException {
        var template = PresentationSamples.of("dash-template", 500_000);
        var text = new String(template.manifestBytes(), StandardCharsets.UTF_8);
        var dynamic = text.replace("type=\"static\"", "type=\"dynamic\" availabilityStartTime=\"2026-01-01T00:00:00Z\" "
                + "minimumUpdatePeriod=\"PT1S\" timeShiftBufferDepth=\"PT10S\"")
                .replaceAll("mediaPresentationDuration=\"[^\"]*\"", "");
        if (dynamic.equals(text)) {
            throw new AssertionError("the template manifest is not static");
        }
        var files = new ArrayList<java.util.Map.Entry<String, byte[]>>(template.others().entrySet());
        files.add(java.util.Map.entry(FuzzPresentations.LIVE_DASH_MANIFEST, template.manifestBytes()));
        write(DemuxerFuzzTest.class, "dashLive", "valid-dash-live", FuzzPresentations.pack(dynamic.getBytes(
                StandardCharsets.UTF_8), files));
    }

    /**
     * Rewrites a media playlist of fragmented MP4 segments into a Low-Latency one: each segment also listed as its
     * one part, a server that can block, a program date and a date range, and its segments named through a variable
     * the master playlist defines.
     */
    private static String withParts(String playlist, boolean ended) {
        var text = new StringBuilder();
        var lines = playlist.lines().toList();
        for (var index = 0; index < lines.size(); index++) {
            var line = lines.get(index);
            if (line.startsWith("#EXT-X-TARGETDURATION")) {
                text.append("#EXT-X-DEFINE:IMPORT=\"video\"\n#EXT-X-SERVER-CONTROL:CAN-BLOCK-RELOAD=YES,"
                        + "PART-HOLD-BACK=2.1\n#EXT-X-PART-INF:PART-TARGET=0.7\n").append(line).append('\n');
            } else if (line.startsWith("#EXT-X-MAP")) {
                text.append(line).append("\n#EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:00Z\n#EXT-X-DATERANGE:ID=\"ad\","
                        + "CLASS=\"ads\",START-DATE=\"2026-01-01T00:00:00.5Z\",DURATION=0.5,SCTE35-OUT=0xFC30\n");
            } else if (line.startsWith("clip_video_")) {
                var name = "{$video}" + line.substring("clip_video".length());
                text.append(name).append('\n');
            } else if (line.startsWith("#EXTINF")) {
                text.append("#EXT-X-PART:DURATION=").append(line, "#EXTINF:".length(), line.indexOf(','))
                        .append(",URI=\"").append(lines.get(index + 1)).append("\",INDEPENDENT=YES\n").append(line)
                        .append('\n');
            } else if (!line.equals("#EXT-X-ENDLIST") || ended) {
                text.append(line).append('\n');
            }
        }
        if (!ended) {
            text.append("#EXT-X-PRELOAD-HINT:TYPE=PART,URI=\"clip_video_hint.m4s\"\n");
        }
        return text.toString();
    }

    /**
     * Returns one version of a media playlist per segment, live, each with the playlist's preload hint, then the
     * ended playlist.
     */
    private static List<String> progressive(String full) {
        var hint = full.lines().filter(line -> line.startsWith("#EXT-X-PRELOAD-HINT")).map(line -> line + "\n")
                .findFirst().orElse("");
        var versions = new ArrayList<String>();
        var text = new StringBuilder();
        for (var line : full.lines().toList()) {
            if (line.equals("#EXT-X-ENDLIST") || line.startsWith("#EXT-X-PLAYLIST-TYPE")
                    || line.startsWith("#EXT-X-PRELOAD-HINT")) {
                continue;
            }
            text.append(line).append('\n');
            if (!line.isBlank() && !line.startsWith("#")) {
                versions.add(text + hint);
            }
        }
        versions.add(full.contains("#EXT-X-ENDLIST") ? full : text + "#EXT-X-ENDLIST\n");
        return versions;
    }

    @Test
    @DisplayName("the ordered-chapters behavior sample; the linked-file seeds come from make-timeline-samples.py")
    void timelines() throws IOException {
        var samples = Path.of("src", "test", "resources", "samples");
        copy(DemuxerFuzzTest.class, "matroska", "valid-ordered-parts.mkv",
                samples.resolve("matroska/ordered-parts.mkv"));
    }

    @Test
    @DisplayName("VC-1 behavior sample: the advanced profile transport stream")
    void vc1() throws IOException {
        var samples = Path.of("src", "test", "resources", "samples");
        copy(DemuxerFuzzTest.class, "mpegTs", "valid-vc1.ts", samples.resolve("ts/vc1.ts"));
    }

    @Test
    @DisplayName("Dolby Vision behavior samples and the first RPU of each, unescaped, for the RPU target")
    void dolbyVision() throws IOException, MediaException, InterruptedException {
        var samples = Path.of("src", "test", "resources", "samples");
        copy(DemuxerFuzzTest.class, "mp4", "valid-dolby-vision-p84.mp4", samples.resolve("mp4/dolby-vision-p84.mp4"));
        copy(DemuxerFuzzTest.class, "mp4", "valid-dolby-vision-p5.mp4", samples.resolve("mp4/dolby-vision-p5.mp4"));
        copy(DemuxerFuzzTest.class, "matroska", "valid-dolby-vision-p84.mkv",
                samples.resolve("matroska/dolby-vision-p84.mkv"));
        copy(DemuxerFuzzTest.class, "mpegTs", "valid-dolby-vision-p84.ts", samples.resolve("ts/dolby-vision-p84.ts"));
        for (var profile : List.of("p84", "p5")) {
            try (var demuxer = Containers.openDemuxer(MediaSource.of(samples.resolve("mp4/dolby-vision-" + profile
                    + ".mp4")))) {
                var nal = com.github.auties00.smalt.testkit.DolbyVisionRpus.rpuNals(demuxer.read().data()).getFirst();
                write(DolbyVisionFuzzTest.class, "rpu", "valid-" + profile + ".bin",
                        com.github.auties00.smalt.internal.nal.NalUnits.unescape(nal, 2, nal.length - 2));
                var rpu = com.github.auties00.smalt.internal.nal.NalUnits.unescape(nal, 2, nal.length - 2);
                var seed = new byte[rpu.length + 1];
                System.arraycopy(rpu, 0, seed, 1, rpu.length);
                write(DolbyVisionFuzzTest.class, "reconstruct", "valid-" + profile + ".bin", seed);
            }
        }
    }

    @Test
    @DisplayName("scripted responses of the HTTP source target: ranges, a whole body, a retry, chunked, empty")
    void httpSource() throws IOException {
        var body = filler(10_000);
        write(HttpSourceFuzzTest.class, "responses", "valid-ranged.bin", HttpSourceFuzzTest.join(
                HttpSourceFuzzTest.encode(206, "Content-Range: bytes 0-4095/10000\nETag: \"seed\"\n",
                        Arrays.copyOfRange(body, 0, 4096)),
                HttpSourceFuzzTest.encode(206, "Content-Range: bytes 4096-9999/10000\nETag: \"seed\"\n",
                        Arrays.copyOfRange(body, 4096, 10_000))));
        write(HttpSourceFuzzTest.class, "responses", "valid-whole.bin", HttpSourceFuzzTest.encode(200,
                "Content-Length: 5000\n", filler(5000)));
        write(HttpSourceFuzzTest.class, "responses", "valid-retry.bin", HttpSourceFuzzTest.join(
                HttpSourceFuzzTest.encode(503, "Retry-After: 0\n", new byte[0]),
                HttpSourceFuzzTest.encode(206, "Content-Range: bytes 0-99/100\n", filler(100))));
        write(HttpSourceFuzzTest.class, "responses", "valid-chunked.bin", HttpSourceFuzzTest.encode(200, "",
                filler(3000)));
        write(HttpSourceFuzzTest.class, "responses", "empty.bin", HttpSourceFuzzTest.encode(416,
                "Content-Range: bytes */0\n", new byte[0]));
    }

    /** Returns printable filler bytes: the letters a to z repeated. */
    private static byte[] filler(int length) {
        var bytes = new byte[length];
        for (var index = 0; index < length; index++) {
            bytes[index] = (byte) ('a' + index % 26);
        }
        return bytes;
    }

    @Test
    @DisplayName("transcode seeds: 16-bit PCM WAV tones (one with silent spans) and a SubRip file, joined by FUZZ-TAG")
    void transcodes() throws IOException {
        var marker = FuzzPackets.MARKER;
        var srt = "1\n00:00:00,050 --> 00:00:00,150\nHello\n".getBytes(StandardCharsets.US_ASCII);
        write(TranscodeFuzzTest.class, "concat", "valid-two-wavs",
                join(toneWav(8_000, 1, 0.25, 440), marker, toneWav(8_000, 1, 0.2, 660)));
        write(TranscodeFuzzTest.class, "concat", "valid-rates", join(toneWav(8_000, 1, 0.2, 440), marker,
                toneWav(11_025, 2, 0.1, 330), marker, toneWav(8_000, 1, 0.1, 550)));
        write(TranscodeFuzzTest.class, "combine", "valid-wav-srt", join(toneWav(8_000, 1, 0.25, 440), marker, srt));
        write(TranscodeFuzzTest.class, "combine", "valid-two-wavs",
                join(toneWav(8_000, 1, 0.2, 440), marker, toneWav(16_000, 2, 0.2, 880)));
        write(TranscodeFuzzTest.class, "effects", "valid-wav",
                toneWav(8_000, 1, 0.3, 440, 0.0, 0.05, 0.12, 0.2, 0.28, 0.3));
        write(TranscodeFuzzTest.class, "effects", "valid-stereo", toneWav(16_000, 2, 0.25, 300));
    }

    /**
     * Returns a 16-bit PCM WAV file of a cosine per channel, 110 Hz apart, silent in the given start and end pairs
     * of seconds.
     */
    private static byte[] toneWav(int rate, int channels, double seconds, double frequency, double... silences) {
        var frames = (int) (rate * seconds);
        var samples = ByteBuffer.allocate(frames * channels * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (var index = 0; index < frames; index++) {
            var t = (double) index / rate;
            var quiet = false;
            for (var span = 0; span + 1 < silences.length; span += 2) {
                quiet |= silences[span] <= t && t < silences[span + 1];
            }
            for (var channel = 0; channel < channels; channel++) {
                samples.putShort((short) (quiet ? 0
                        : (int) (12_000 * Math.cos(2 * Math.PI * (frequency + 110 * channel) * t))));
            }
        }
        var header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        header.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + samples.capacity())
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1)
                .putShort((short) channels).putInt(rate).putInt(rate * channels * 2).putShort((short) (channels * 2))
                .putShort((short) 16).put("data".getBytes(StandardCharsets.US_ASCII)).putInt(samples.capacity());
        return join(header.array(), samples.array());
    }

    @Test
    @DisplayName("writes the seeds of AVI subtitles, IDIT and XMP, the WAV formats passed through, RIFX, BW64 and the "
            + "cart, acid, DISP and dbmd chunks")
    void riffFamily() throws Exception {
        var wav = Files.readAllBytes(ffmpeg("wav", tone(8000, 0.05), "-c:a", "pcm_s16le"));
        var opaque = wav.clone();
        ByteBuffer.wrap(opaque).order(java.nio.ByteOrder.LITTLE_ENDIAN).putShort(
                new String(opaque, StandardCharsets.ISO_8859_1).indexOf("fmt ") + 8, (short) 0x1234);
        write(DemuxerFuzzTest.class, "wav", "valid-unknown-tag.wav", opaque);
        var chunks = MediaTags.builder().add("cart:title", "seed").add("cart:post_timer", "SEC1 100")
                .add("cart:tag_text", "text").add("acid:beats", "4").add("acid:tempo", "120").add("disp", "seed")
                .add("dbmd:segment", "8 0102").build();
        var broadcast = withMuxedTags(ffmpeg("wav", tone(8000, 0.05), "-c:a", "pcm_s16le"), WavMuxer::new, chunks);
        write(DemuxerFuzzTest.class, "wav", "valid-cart-acid-disp-dbmd.wav", broadcast);
        write(TagFuzzTest.class, "tags", "valid-cart-acid-disp-dbmd.wav", broadcast);
        // the headers and first four frames of an ATRAC3 and an ATRAC3plus file, with the sizes of the cut file
        write(DemuxerFuzzTest.class, "wav", "valid-atrac3.wav", cutWave(Files.readAllBytes(
                Conformance.vector("wav-fate-atrac3-mc_sich_at3_066_small.wav")), 4 * 192));
        write(DemuxerFuzzTest.class, "wav", "valid-atrac3plus.wav", cutWave(Files.readAllBytes(
                Conformance.vector("wav-samples-atrac3p-SND0.at3")), 4 * 280));
    }

    /**
     * Cuts a WAVE file whose {@code data} chunk is its last chunk to the first bytes of that chunk, and sets the RIFF
     * and {@code data} sizes to the cut file's.
     *
     * @param wave the file
     * @param dataBytes the bytes of the data chunk to keep
     * @return the cut file
     */
    private static byte[] cutWave(byte[] wave, int dataBytes) {
        var data = new String(wave, StandardCharsets.ISO_8859_1).indexOf("data", 12);
        var cut = Arrays.copyOf(wave, data + 8 + dataBytes);
        var buffer = ByteBuffer.wrap(cut).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(4, cut.length - 8);
        buffer.putInt(data + 4, dataBytes);
        return cut;
    }

    @Test
    @DisplayName("writes the seeds of the CEA-608 text mode and extended data services and of caption encoding")
    void closedCaptionEncoding() throws IOException {
        // field 2: a program name XDS packet ("Seed": 0x01 + 0x03 + 'S' + 'e' + 'e' + 'd' + 0x0F = 404, checksum
        // 128 - 404 mod 128 = 0x6C) interrupted by a T3 Text Restart and continued, then the text of T3 and a
        // carriage return
        var script = new CaptionScript().pair(0, 3, 0x01, 0x03).pair(1, 3, 'S', 'e').command(2, 3, 0x2A)
                .text(4, 3, "Text").pair(6, 3, 0x02, 0x03).pair(7, 3, 'e', 'd').pair(8, 3, 0x0F, 0x6C)
                .command(9, 3, 0x2D);
        var cc = script.build(14, 2);
        // options 136: CEA-608 (136 mod 3 = 1), the text channel (bit 7) T3 (bits 2 and 3 hold 2)
        write(SubtitleFuzzTest.class, "captions", "valid-cea608-xds-text.bin", packets(136, null, cc));
        write(SubtitleFuzzTest.class, "captionEncoding", "valid-pop-on.txt", join(new byte[]{0},
                "<i>Hello</i> <font color=\"#00ff00\">café</font> ♪\n{\\an8}second row".getBytes(
                        StandardCharsets.UTF_8)));
        write(SubtitleFuzzTest.class, "captionEncoding", "valid-roll-up-708.txt", join(new byte[]{0x0B},
                "A roll-up caption long enough to wrap over two rows ™ €".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    @DisplayName("writes the seeds of Matroska tag targets, chapter skip types, URLs and images, CAF regions and XMP"
            + " qualifiers")
    void chapterLinks() throws Exception {
        var audio = Containers.openDemuxer(MediaSource.of(ffmpeg("mka", tone(8000, 0.2), "-c:a", "flac")));
        var tracks = new ArrayList<Track>();
        var packets = new ArrayList<Packet>();
        try (audio) {
            tracks.addAll(audio.tracks());
            for (var packet = audio.read(); packet != null; packet = audio.read()) {
                packets.add(packet);
            }
        }
        var targets = new com.github.auties00.smalt.metadata.MatroskaTag.Targets(30, Optional.of("CHAPTER"),
                List.of(), List.of(1L), List.of(2L), List.of());
        var mkvTags = MediaTags.builder().set(StandardTag.TITLE, "seed")
                .chapters(List.of(Chapter.of(0, 100_000, "one").withSkipType(Chapter.SkipType.OPENING_CREDITS),
                        Chapter.of(100_000, 200_000, "two")))
                .addMatroskaTag(com.github.auties00.smalt.metadata.MatroskaTag.of(70,
                        com.github.auties00.smalt.metadata.MatroskaTag.SimpleTag.text("TITLE", "set")))
                .addMatroskaTag(new com.github.auties00.smalt.metadata.MatroskaTag(targets, List.of(
                        com.github.auties00.smalt.metadata.MatroskaTag.SimpleTag.text("TITLE", "deux")
                                .withLanguage("fr-CA").withDefaultLanguage(false).withChildren(List.of(
                                        com.github.auties00.smalt.metadata.MatroskaTag.SimpleTag.binary("THUMB",
                                                new byte[]{1, 2, 3}))))))
                .build();
        write(TagFuzzTest.class, "tags", "valid-targets-skip.mka", muxed(MatroskaMuxer::new, tracks, packets,
                mkvTags));
        var caf = Files.readAllBytes(ffmpeg("caf", tone(8000, 0.2), "-c:a", "pcm_s16le"));
        var regions = TagEditor.write(caf, MediaTags.builder().set(StandardTag.TITLE, "seed").chapters(List.of(
                Chapter.of(0, 100_000, "one"), Chapter.of(100_000, 200_000, null))).build(), TagWriteOptions.defaults());
        write(TagFuzzTest.class, "tags", "valid-s16-regions.caf", regions);
        write(DemuxerFuzzTest.class, "caf", "valid-s16-regions.caf", regions);
        var mp3 = Files.readAllBytes(ffmpeg("mp3", tone(8000, 0.2), "-c:a", "libmp3lame", "-b:a", "32k"));
        var picture = com.github.auties00.smalt.container.AttachedPicture.of(
                com.github.auties00.smalt.container.AttachedPicture.Type.OTHER, "image/png", "",
                Files.readAllBytes(ffmpeg("png", video(8, 8, 1), "-frames:v", "1")));
        write(TagFuzzTest.class, "tags", "valid-mp3-chapter-links.mp3", TagEditor.write(mp3, MediaTags.builder()
                .chapters(List.of(Chapter.of(0, 100_000, "one").withUrl("https://example.com/1").withImage(picture),
                        Chapter.of(100_000, 200_000, "two").withUrl("https://example.com/2"))).build(),
                TagWriteOptions.defaults()));
        write(TagFuzzTest.class, "xmp", "valid-qualifiers.xmp", ("<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF"
                + " xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\"><rdf:Description rdf:about=\"\""
                + " xmlns:xmp=\"http://ns.adobe.com/xap/1.0/\" xmlns:q=\"http://ns.adobe.com/xmp/Identifier/qual/1.0/\">"
                + "<xmp:Identifier><rdf:Bag><rdf:li rdf:parseType=\"Resource\"><rdf:value>1</rdf:value>"
                + "<q:Scheme>ISBN</q:Scheme></rdf:li></rdf:Bag></xmp:Identifier>"
                + "<xmp:Label xml:lang=\"en\" rdf:value=\"x\" q:Scheme=\"s\"/></rdf:Description></rdf:RDF></x:xmpmeta>")
                .getBytes(StandardCharsets.UTF_8));
    }
}
