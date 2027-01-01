package com.github.auties00.smalt.harness.reader;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.Recipe;

import java.util.ArrayList;
import java.util.List;

/** Files of ffmpeg and mkvmerge that use what their containers can say, with values that no reader assumes. */
final class Rich {
    private static final String PICTURES = "testsrc2=size=96x64:rate=24000/1001:duration=2.5";
    private static final String VOICE = "aevalsrc=0.3*sin(2*PI*440*t)|0.2*sin(2*PI*1250*t):s=48000:d=2.4";
    private static final String SURROUND = "aevalsrc=0.2*sin(2*PI*300*t)|0.2*sin(2*PI*400*t)|0.2*sin(2*PI*500*t)"
            + "|0.2*sin(2*PI*50*t)|0.2*sin(2*PI*700*t)|0.2*sin(2*PI*800*t):s=48000:c=5.1:d=2.4";

    /** Pictures of 10 bits whose mastering display and light levels are in the stream. */
    private static final Recipe HDR = Recipe.ffmpeg("mp4", "-f", "lavfi", "-i", PICTURES, "-f",
            "lavfi", "-i", VOICE, "-vf", "format=yuv420p10le,setparams=color_primaries=bt2020:"
            + "color_trc=smpte2084:colorspace=bt2020nc:range=pc,setsar=40/33", "-c:v", "libx265", "-x265-params",
            "log-level=error:keyint=12:colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc:range=full:"
                    + "master-display=G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(9870000,123):"
                    + "max-cll=1234,567", "-tag:v", "hvc1", "-c:a", "aac", "-metadata:s:v:0", "language=swe",
            "-metadata:s:a:0", "language=fin");

    private static final Recipe SUBTITLES = Recipe.java("three cues", "srt", List.of(), (inputs, output) ->
            java.nio.file.Files.writeString(output, "1\n00:00:00,250 --> 00:00:00,900\nfirst\n\n2\n00:00:01,000 --> "
                    + "00:00:01,430\nsecond\nline\n\n3\n00:00:01,900 --> 00:00:02,210\nthird\n\n"));

    private static final Recipe CHAPTERS = Recipe.java("two chapters", "txt", List.of(), (inputs, output) ->
            java.nio.file.Files.writeString(output, ";FFMETADATA1\ntitle=The film\nartist=The band\n[CHAPTER]\n"
                    + "TIMEBASE=1/1000\nSTART=0\nEND=834\ntitle=One\n[CHAPTER]\nTIMEBASE=1/1000\nSTART=834\nEND=2400\n"
                    + "title=Two\n"));

    private Rich() {
        throw new AssertionError();
    }

    static List<Case<Recipe>> files() {
        var cases = new ArrayList<Case<Recipe>>();
        var film = film("mkv", "libx264", List.of("-pix_fmt", "yuv420p", "-preset", "veryfast", "-g", "12", "-bf",
                "2", "-c:a:0", "aac", "-c:a:1", "ac3", "-c:s", "srt"));
        cases.add(new Case<>("matroska/h264-aac-ac3-srt", "film", film));
        cases.add(new Case<>("mp4/h264-aac-ac3-text", "film", film("mp4", "libx264", List.of("-pix_fmt", "yuv420p",
                "-preset", "veryfast", "-g", "12", "-bf", "2", "-c:a:0", "aac", "-c:a:1", "ac3", "-c:s",
                "mov_text"))));
        // coded into the stream, since its times would else be those of the Matroska file, in milliseconds
        cases.add(new Case<>("mpegts/h264-aac-ac3", "film", Recipe.ffmpeg("ts", "-f", "lavfi", "-i", PICTURES, "-f",
                "lavfi", "-i", VOICE, "-f", "lavfi", "-itsoffset", "0.35", "-i", SURROUND, "-map", "0", "-map", "1",
                "-map", "2", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-g", "12", "-c:a:0", "aac", "-c:a:1", "ac3",
                "-metadata:s:a:0", "language=fin", "-metadata:s:a:1", "language=nob")));
        cases.add(new Case<>("mp4/hevc-aac", "hdr", HDR));
        cases.add(new Case<>("mp4/h264", "rotated", turned("mp4")));
        cases.add(new Case<>("matroska/h264", "rotated", turned("mkv")));
        cases.add(new Case<>("webm/vp9-opus-vorbis", "film", Recipe.ffmpeg("webm", "-f", "lavfi", "-i", PICTURES,
                "-f", "lavfi", "-i", VOICE, "-f", "lavfi", "-itsoffset", "0.35", "-i", SURROUND, "-map", "0", "-map",
                "1", "-map", "2", "-c:v", "libvpx-vp9", "-g", "12", "-deadline", "realtime", "-cpu-used", "8",
                "-c:a:0", "libopus", "-c:a:1", "libvorbis", "-metadata:s:a:0", "language=fin", "-metadata:s:a:1",
                "language=swe", "-metadata:s:a:1", "title=Surround", "-disposition:a:0", "0", "-disposition:a:1",
                "default+original")));
        cases.add(new Case<>("matroska/vp8-flac", "alpha", Recipe.ffmpeg("mkv", "-f", "lavfi", "-i", PICTURES,
                "-f", "lavfi", "-i", VOICE, "-vf", "format=yuva420p,colorchannelmixer=aa=0.5", "-c:v", "libvpx",
                "-auto-alt-ref", "0", "-g", "12", "-c:a", "flac", "-sample_fmt", "s32", "-bits_per_raw_sample",
                "24")));
        cases.add(new Case<>("mov/h264-pcm", "interlaced-timecode", Recipe.ffmpeg("mov", "-f", "lavfi", "-i",
                "testsrc2=size=96x64:rate=50:duration=2", "-f", "lavfi", "-i", VOICE, "-vf",
                "format=yuv420p,interlace=scan=bff:lowpass=0,setsar=16/11,setfield=bff", "-c:v", "libx264",
                "-x264-params", "bff=1", "-g", "12", "-c:a", "pcm_s24be", "-timecode", "01:02:03:04")));
        cases.add(new Case<>("mp4/h264", "variable-frame-rate", Recipe.ffmpeg("mp4", "-f", "lavfi", "-i", PICTURES,
                "-vf", "format=yuv420p,select='not(mod(n\\,3))+eq(mod(n\\,7)\\,1)'", "-fps_mode", "vfr", "-c:v",
                "libx264", "-g", "9")));
        cases.add(new Case<>("mp4/h264-aac", "cut-by-edit-list", film.then("mp4", "-map", "0:v", "-map", "0:a:0",
                "-c", "copy").then("mp4", "-c", "copy", "-ss", "0.7")));
        cases.add(new Case<>("mp4/av1-opus", "defaults", Recipe.ffmpeg("mp4", "-f", "lavfi", "-i", PICTURES, "-f",
                "lavfi", "-i", VOICE, "-pix_fmt", "yuv420p10le", "-c:v", "libsvtav1", "-preset", "12", "-g", "12",
                "-svtav1-params", "enable-hdr=0", "-c:a", "libopus")));
        cases.add(new Case<>("matroska/h264-aac", "mkvmerge-crop-stereo", Recipe.tool(Oracle.Tool.MKVMERGE, "mkv",
                List.of(film), "-q", "-o", "{out}", "-S", "-a", "1", "--cropping", "0:8,2,12,6", "--stereo-mode",
                "0:side_by_side_right_first", "--language", "0:sv-FI", "--language", "1:fi-SE",
                "--hearing-impaired-flag", "1:yes", "{0}")));
        cases.add(new Case<>("matroska/hevc-aac", "mkvmerge-hdr", Recipe.tool(Oracle.Tool.MKVMERGE, "mkv",
                List.of(HDR), "-q", "-o", "{out}", "--max-content-light", "0:1234", "--max-frame-light", "0:567",
                "--chromaticity-coordinates", "0:0.68,0.32,0.265,0.69,0.15,0.06", "--white-colour-coordinates",
                "0:0.3127,0.329", "--max-luminance", "0:987", "--min-luminance", "0:0.0123", "{0}")));
        for (var sound : List.of("aac:m4a", "alac:m4a", "libmp3lame:mp3", "flac:flac", "libopus:opus",
                "libvorbis:ogg", "pcm_s24le:wav", "pcm_s16be:aiff", "alac:caf", "aac:aac", "eac3:mka")) {
            var fields = sound.split(":");
            cases.add(new Case<>(fields[1] + "/" + fields[0], "tagged", Recipe.ffmpeg(fields[1], "-f", "lavfi", "-i",
                    VOICE, "-c:a", fields[0], "-metadata", "title=The song", "-metadata", "artist=The band",
                    "-metadata:s:a:0", "language=fin")));
        }
        return cases;
    }

    /**
     * A film with everything a player shows: pictures, two sound tracks of which one starts late, cues and chapters.
     */
    private static Recipe film(String extension, String encoder, List<String> codecs) {
        var arguments = new ArrayList<>(List.of("-v", "error", "-y", "-f", "lavfi", "-i", PICTURES, "-f", "lavfi",
                "-i", VOICE, "-f", "lavfi", "-itsoffset", "0.35", "-i", SURROUND, "-i", "{0}", "-i", "{1}", "-map",
                "0:v", "-map", "1:a", "-map", "2:a", "-map", "3:s", "-map_metadata", "4", "-map_chapters", "4",
                "-vf", "setsar=40/33,setparams=color_primaries=smpte432:color_trc=arib-std-b67:colorspace=bt2020nc:"
                        + "range=pc", "-c:v", encoder));
        arguments.addAll(codecs);
        arguments.addAll(List.of("-metadata:s:v:0", "language=swe", "-metadata:s:v:0", "title=Main camera",
                "-metadata:s:a:0", "language=fin", "-metadata:s:a:0", "title=Voice", "-metadata:s:a:1",
                "language=nob", "-metadata:s:a:1", "title=Surround", "-metadata:s:s:0", "language=jpn",
                "-disposition:a:0", "comment", "-disposition:a:1", "default", "-disposition:s:0", "forced",
                "{out}"));
        return Recipe.tool(Oracle.Tool.FFMPEG, extension, List.of(SUBTITLES, CHAPTERS), arguments.toArray(
                String[]::new));
    }

    private static Recipe turned(String extension) {
        var upright = Recipe.ffmpeg("mp4", "-f", "lavfi", "-i", PICTURES, "-pix_fmt", "yuv420p", "-c:v", "libx264",
                "-g", "12");
        return Recipe.tool(Oracle.Tool.FFMPEG, extension, List.of(upright), "-v", "error", "-y", "-display_rotation",
                "90", "-i", "{0}", "-c", "copy", "{out}");
    }
}
