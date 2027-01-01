package com.github.auties00.smalt.harness.players;

import com.github.auties00.smalt.container.packaging.PackagingEncryption;
import com.github.auties00.smalt.container.packaging.PackagingOptions;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Recipe;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** The presentations on demand, and the packagers beside Smalt. */
final class Shows {
    static final String KEY_ID = "00112233445566778899aabbccddeeff";
    static final String LICENSE = "license.json";
    static final String KEY = "0f1e2d3c4b5a69788796a5b4c3d2e1f0";

    private static final Duration TIMEOUT = Duration.ofMinutes(3);

    private static final int LENGTH = Content.SECONDS;

    private static final String[] X264 = {"-c:v", "libx264", "-preset", "veryfast", "-bf", "2"};

    /** The pictures of a group: two seconds. */
    static final int GROUP = 50;

    private static final String[] GROUPS = {"-g", "50", "-keyint_min", "50", "-sc_threshold", "0"};

    private Shows() {
        throw new AssertionError();
    }

    static String[] join(String[]... parts) {
        return Arrays.stream(parts).flatMap(Arrays::stream).toArray(String[]::new);
    }

    private static String[] options(String... options) {
        return options;
    }

    /** H.264 with B-frames and AAC, key frames every two seconds. */
    static Recipe avc() {
        return Content.both("mp4", LENGTH, join(X264, GROUPS, options("-c:a", "aac", "-b:a", "128k")));
    }

    static Recipe avc(String... sound) {
        return Content.both("mkv", LENGTH, join(X264, GROUPS, sound));
    }

    /** Key frames where no segment length fits them. */
    private static Recipe irregular() {
        return Content.both("mp4", LENGTH, join(X264, options("-g", "250", "-sc_threshold", "0", "-force_key_frames",
                "0,1.4,3.6,4.2,6.6,9.4,10.2", "-c:a", "aac", "-b:a", "128k")));
    }

    static Recipe pictures(int bitrate) {
        return Content.pictures("mp4", LENGTH, join(X264, GROUPS, options("-b:v", bitrate + "k")));
    }

    static Recipe aac(String language) {
        return Content.sound("m4a", language, LENGTH, "-c:a", "aac", "-b:a", "128k");
    }

    private static Recipe vp9() {
        return Content.both("webm", LENGTH, "-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8", "-b:v",
                "300k", "-g", "50", "-keyint_min", "50", "-c:a", "libopus", "-b:a", "96k");
    }

    private static Recipe vp8() {
        return Content.both("webm", LENGTH, "-c:v", "libvpx", "-deadline", "realtime", "-cpu-used", "8", "-b:v",
                "300k", "-g", "50", "-keyint_min", "50", "-c:a", "libvorbis", "-b:a", "96k");
    }

    private static Recipe av1() {
        // at a constant quality: with a bit rate this encoder spoils a picture at the start
        return Content.both("mkv", LENGTH, "-c:v", "libaom-av1", "-usage", "realtime", "-cpu-used", "8", "-crf", "20",
                "-b:v", "0", "-g", "50", "-keyint_min", "50", "-c:a", "libopus", "-b:a", "96k");
    }

    /** One cue a second, some with settings, one over a segment boundary. */
    static String webVtt(String language) {
        var text = new StringBuilder("WEBVTT\n\n");
        for (var second = 0; second < LENGTH; second++) {
            var settings = switch (second) {
                case 3 -> " line:0";
                case 4 -> " position:20% align:start size:60%";
                case 5 -> " vertical:rl";
                default -> "";
            };
            var start = second + 0.2;
            var end = second == 7 ? 8.9 : second + 0.8;
            text.append(String.format(Locale.ROOT, "00:00:%06.3f --> 00:00:%06.3f%s%n%s %d%n%n", start, end, settings,
                    language, second));
        }
        return text.toString().replace("\r\n", "\n");
    }

    private static Recipe subtitles(String language) {
        return Recipe.java("WebVTT of " + language, "vtt", List.of(),
                (inputs, out) -> Files.writeString(out, webVtt(language)));
    }

    private static PackagingOptions.Builder two(PackagingOptions options) {
        return options.toBuilder().segmentMicros(2_000_000);
    }

    /** The presentations on demand. */
    static List<Show> onDemand() {
        var plain = List.of(Show.Part.variant(avc()));
        var languages = List.of(Show.Part.variant(pictures(300)), Show.Part.sound("en", aac("en")),
                Show.Part.sound("fr", aac("fr")), Show.Part.subtitles("en", subtitles("en")),
                Show.Part.subtitles("fr", subtitles("fr")));
        var french = Map.<String, Object>of("language", "fr", "subtitles", "fr");
        var ladder = List.of(Show.Part.variant("low", pictures(100)), Show.Part.variant("high", pictures(600)),
                Show.Part.sound("en", aac("en")));
        var change = Map.<String, Object>of("change", true);
        var shows = new ArrayList<Show>();
        // HLS
        shows.add(new Show("hls/ts", "h264-aac", plain, two(PackagingOptions.hls()).build(), hls("mpegts"), Map.of()));
        shows.add(new Show("hls/ts", "byte-ranges", plain, two(PackagingOptions.hls()).byteRanges(true).build(),
                hls("mpegts", "-hls_flags", "single_file"), Map.of()));
        shows.add(new Show("hls/ts", "irregular", List.of(Show.Part.variant(irregular())),
                two(PackagingOptions.hls()).build(), hls("mpegts"), Map.of()));
        shows.add(new Show("hls/ts", "mp3", List.of(Show.Part.variant(avc("-c:a", "libmp3lame", "-b:a", "128k"))),
                two(PackagingOptions.hls()).build(), hls("mpegts"), Map.of()));
        shows.add(new Show("hls/ts", "languages", languages, two(PackagingOptions.hls()).build(), hls("mpegts"),
                french));
        shows.add(new Show("hls/ts", "sound-only", List.of(Show.Part.variant("sound", aac("en"))),
                two(PackagingOptions.hls()).build(), hls("mpegts"), Map.of()));
        shows.add(new Show("hls/ts", "ladder", ladder, two(PackagingOptions.hls()).build(), hls("mpegts"), change));
        shows.add(new Show("hls/ts", "trick-play", plain, two(PackagingOptions.hls()).trickPlay(true).build(),
                hls("mpegts"), Map.of()));
        shows.add(new Show("hls/ts", "aes-128", plain, two(PackagingOptions.hls()).encryption(PackagingEncryption
                .builder().method(PackagingEncryption.Method.AES_128).key(bytes(KEY)).keyUri("key.bin")
                .keyFileName("key.bin").build()).build(), hls("mpegts", "-hls_key_info_file", "{keys}"), Map.of()));
        // Shaka Player states that it plays no encrypted transport stream (its error 4040)
        shows.add(new Show("hls/ts", "sample-aes", plain, two(PackagingOptions.hls()).encryption(PackagingEncryption
                .builder().method(PackagingEncryption.Method.SAMPLE_AES).key(bytes(KEY)).keyUri("key.bin")
                .keyFileName("key.bin").build()).build(), null, Map.of("player", "hls")));
        shows.add(new Show("hls/packed-audio", "aac", plain, two(PackagingOptions.hlsPackedAudio()).build(),
                separate("mpegts"), Map.of()));
        shows.add(new Show("hls/packed-audio", "mp3", List.of(Show.Part.variant(avc("-c:a", "libmp3lame", "-b:a",
                "128k"))), two(PackagingOptions.hlsPackedAudio()).build(), separate("mpegts"), Map.of()));
        shows.add(new Show("hls/cmaf", "h264-aac", plain, two(PackagingOptions.hlsCmaf()).build(), separate("fmp4"),
                Map.of()));
        shows.add(new Show("hls/cmaf", "byte-ranges", plain, two(PackagingOptions.hlsCmaf()).byteRanges(true).build(),
                hls("fmp4", "-hls_flags", "single_file"), Map.of()));
        shows.add(new Show("hls/cmaf", "irregular", List.of(Show.Part.variant(irregular())),
                two(PackagingOptions.hlsCmaf()).build(), separate("fmp4"), Map.of()));
        for (var bits : new String[]{"16", "24"}) {
            shows.add(new Show("hls/cmaf", "flac-" + bits, List.of(Show.Part.variant(avc("-c:a", "flac", "-sample_fmt",
                    bits.equals("16") ? "s16" : "s32"))), two(PackagingOptions.hlsCmaf()).build(), separate("fmp4"),
                    Map.of()));
        }
        shows.add(new Show("hls/cmaf", "opus", List.of(Show.Part.variant(avc("-c:a", "libopus", "-b:a", "96k"))),
                two(PackagingOptions.hlsCmaf()).build(), separate("fmp4"), Map.of()));
        shows.add(new Show("hls/cmaf", "vp9-opus", List.of(Show.Part.variant(vp9())),
                two(PackagingOptions.hlsCmaf()).build(), separate("fmp4"), Map.of()));
        shows.add(new Show("hls/cmaf", "languages", languages, two(PackagingOptions.hlsCmaf()).build(), hls("fmp4"),
                french));
        shows.add(new Show("hls/cmaf", "ladder", ladder, two(PackagingOptions.hlsCmaf()).build(), hls("fmp4"),
                change));
        shows.add(new Show("hls/cmaf", "trick-play", plain, two(PackagingOptions.hlsCmaf()).trickPlay(true).build(),
                separate("fmp4"), Map.of()));
        for (var method : List.of(PackagingEncryption.Method.SAMPLE_AES, PackagingEncryption.Method.SAMPLE_AES_CTR)) {
            var name = method == PackagingEncryption.Method.SAMPLE_AES ? "cbcs" : "cenc";
            // the two forms of a clear key: its bytes at the address, which hls.js knows in transport streams only, and
            // the key system of the browsers, which Shaka Player does not know in HLS
            shows.add(new Show("hls/cmaf", name + "-identity", plain, two(PackagingOptions.hlsCmaf())
                    .encryption(common(method, "key.bin")).build(), null, keys("shaka")));
            shows.add(new Show("hls/cmaf", name + "-clear-key", plain, two(PackagingOptions.hlsCmaf()).encryption(
                    common(method, "key.bin").toBuilder().keyFormat("org.w3.clearkey").build()).build(), null,
                    keys("hls")));
        }
        // DASH
        shows.add(new Show("dash/cmaf", "h264-aac", plain, two(PackagingOptions.dash()).build(), dash(), Map.of()));
        shows.add(new Show("dash/cmaf", "byte-ranges", plain, two(PackagingOptions.dash()).byteRanges(true).build(),
                dash("-single_file", "1"), Map.of()));
        shows.add(new Show("dash/cmaf", "segment-index", plain, two(PackagingOptions.dashOnDemand()).build(),
                gpac("onDemand"), Map.of()));
        shows.add(new Show("dash/cmaf", "irregular", List.of(Show.Part.variant(irregular())),
                two(PackagingOptions.dash()).build(), dash(), Map.of()));
        for (var bits : new String[]{"16", "24"}) {
            shows.add(new Show("dash/cmaf", "flac-" + bits, List.of(Show.Part.variant(avc("-c:a", "flac",
                    "-sample_fmt", bits.equals("16") ? "s16" : "s32"))), two(PackagingOptions.dash()).build(), dash(),
                    Map.of()));
        }
        shows.add(new Show("dash/cmaf", "vp9-opus", List.of(Show.Part.variant(vp9())),
                two(PackagingOptions.dash()).build(), dash("-dash_segment_type", "mp4"), Map.of()));
        shows.add(new Show("dash/cmaf", "av1-opus", List.of(Show.Part.variant(av1())),
                two(PackagingOptions.dash()).build(), dash("-dash_segment_type", "mp4"), Map.of()));
        shows.add(new Show("dash/cmaf", "languages", languages, two(PackagingOptions.dash()).build(), gpac("live"),
                french));
        shows.add(new Show("dash/cmaf", "ladder", ladder, two(PackagingOptions.dash()).build(), dash(), change));
        shows.add(new Show("dash/cmaf", "sound-only", List.of(Show.Part.variant("sound", aac("en"))),
                two(PackagingOptions.dash()).build(), dash(), Map.of()));
        shows.add(new Show("dash/cmaf", "periods", plain, two(PackagingOptions.dash())
                .periodStarts(List.of(4_000_000L, 7_500_000L)).build(), null, Map.of()));
        shows.add(new Show("dash/cmaf", "trick-play", plain, two(PackagingOptions.dash()).trickPlay(true).build(),
                dash(), Map.of()));
        for (var method : List.of(PackagingEncryption.Method.SAMPLE_AES, PackagingEncryption.Method.SAMPLE_AES_CTR)) {
            shows.add(new Show("dash/cmaf", method == PackagingEncryption.Method.SAMPLE_AES ? "cbcs" : "cenc", plain,
                    two(PackagingOptions.dash()).encryption(common(method, null)).build(),
                    encrypted(method, gpac("live")), keys("shaka")));
        }
        shows.add(new Show("dash/webm", "vp9-opus", List.of(Show.Part.variant(vp9())),
                two(PackagingOptions.dashWebm()).build(), dash("-dash_segment_type", "webm"), Map.of()));
        shows.add(new Show("dash/webm", "vp8-vorbis", List.of(Show.Part.variant(vp8())),
                two(PackagingOptions.dashWebm()).build(), dash("-dash_segment_type", "webm"), Map.of()));
        shows.add(new Show("dash/webm", "av1-opus", List.of(Show.Part.variant(av1())),
                two(PackagingOptions.dashWebm()).build(), dash("-dash_segment_type", "webm"), Map.of()));
        shows.add(new Show("dash/webm", "segment-index", List.of(Show.Part.variant(vp9())),
                two(PackagingOptions.dashWebm()).byteRanges(true).segmentIndex(true).build(), indexedWebm(), Map.of()));
        shows.add(new Show("dash/webm", "cenc", List.of(Show.Part.variant(vp9())), two(PackagingOptions.dashWebm())
                .encryption(common(PackagingEncryption.Method.SAMPLE_AES_CTR, null)).build(), null, keys("shaka")));
        return shows;
    }

    private static Map<String, Object> keys(String player) {
        return Map.of("encrypted", true, "player", player, "config.shaka", Map.of("drm", Map.of("clearKeys",
                Map.of(KEY_ID, KEY))));
    }

    /** Returns the configuration of hls.js for a clear key that a server hands out. */
    static Map<String, Object> licensed(String address) {
        return Map.of("emeEnabled", true, "drmSystems", Map.of("org.w3.clearkey", Map.of("licenseUrl", address
                + LICENSE)));
    }

    /** The answer of a server of clear keys (Encrypted Media Extensions, 9.1.4). */
    static byte[] license() {
        var base64 = Base64.getUrlEncoder().withoutPadding();
        return Json.write(Map.of("type", "temporary", "keys", List.of(Map.of("kty", "oct", "kid",
                base64.encodeToString(bytes(KEY_ID)), "k", base64.encodeToString(bytes(KEY))))))
                .getBytes(StandardCharsets.UTF_8);
    }

    /** Encrypts the file with MP4Box before a packager gets it. */
    private static Show.Outside encrypted(PackagingEncryption.Method method, Show.Outside packager) {
        return (files, directory) -> {
            var scratch = Files.createTempDirectory(Scratch.directory("players"), "encrypted-").toAbsolutePath();
            var pattern = method == PackagingEncryption.Method.SAMPLE_AES;
            var tracks = new StringBuilder("<?xml version=\"1.0\"?><GPACDRM type=\"" + (pattern ? "cbcs" : "cenc")
                    + "\">");
            for (var track = 1; track <= 2; track++) {
                tracks.append("<CrypTrack trackID=\"").append(track)
                        .append("\" IsEncrypted=\"1\" saiSavedBox=\"senc\" ")
                        .append(pattern ? "constant_IV_size=\"16\" constant_IV=\"0x" + KEY_ID + "\"" + (track == 1
                                ? " crypt_byte_block=\"1\" skip_byte_block=\"9\"" : "")
                                : "IV_size=\"8\" first_IV=\"0x0011223344556677\"")
                        .append("><key KID=\"0x").append(KEY_ID).append("\" value=\"0x").append(KEY)
                        .append("\"/></CrypTrack>");
            }
            var description = Files.writeString(scratch.resolve("keys.xml"), tracks.append("</GPACDRM>"));
            var file = scratch.resolve("encrypted.mp4");
            Oracle.run(Oracle.Tool.MP4BOX, TIMEOUT, List.of("-crypt", description.toString(), files.getFirst()
                    .toString(), "-out", file.toString()));
            packager.pack(List.of(file), directory);
        };
    }

    private static PackagingEncryption common(PackagingEncryption.Method method, String keyFile) {
        var builder = PackagingEncryption.builder().method(method).keyId(bytes(KEY_ID)).key(bytes(KEY));
        if (keyFile != null) {
            builder.keyUri(keyFile).keyFileName(keyFile);
        }
        return builder.build();
    }

    static byte[] bytes(String hex) {
        return HexFormat.of().parseHex(hex);
    }

    /** ffmpeg looks for the directory of its segments before the last slash only; else they are where it runs. */
    private static String slashes(Path path) {
        return path.toString().replace('\\', '/');
    }

    /** Returns ffmpeg's HLS muxer. */
    static Show.Outside hls(String segments, String... options) {
        return (files, directory) -> {
            var command = new ArrayList<>(List.of("-v", "error", "-y"));
            var streams = new ArrayList<String>();
            var maps = inputs(files, command, streams);
            command.addAll(maps);
            command.addAll(List.of("-c", "copy", "-f", "hls", "-hls_time", "2", "-hls_playlist_type", "vod",
                    "-hls_segment_type", segments, "-strict", "-2"));
            for (var option : options) {
                if (option.equals("{keys}")) {
                    Files.write(directory.resolve("key.bin"), bytes(KEY));
                    option = Files.writeString(directory.resolve("keys.txt"), "key.bin\n"
                            + directory.resolve("key.bin").toString().replace('\\', '/') + "\n").toString();
                }
                command.add(option);
            }
            var media = files.stream().filter(file -> !file.toString().endsWith(".vtt")).count();
            if (media > 1) {
                command.addAll(List.of("-master_pl_name", "master.m3u8", "-var_stream_map", String.join(" ", streams)));
            }
            // it leaves a variant whose bitrate it does not know out of the master playlist, so where there is one, the
            // player gets its media playlist
            command.add(slashes(directory.resolve(media > 1 ? "stream_%v.m3u8" : "master.m3u8")));
            Oracle.run(Oracle.Tool.FFMPEG, TIMEOUT, command);
            if (media > 1 && !Files.readString(directory.resolve("master.m3u8")).contains("#EXT-X-STREAM-INF")) {
                throw new IllegalStateException("ffmpeg wrote a master playlist without variants");
            }
        };
    }

    /**
     * Returns ffmpeg's HLS muxer with the sound of one file in segments of its own, as Smalt packages CMAF. No other
     * packager here writes packed audio, and for it transport streams of the sound come closest.
     */
    static Show.Outside separate(String segments) {
        // the muxer leaves out a variant whose bit rate it does not know
        return (files, directory) -> Oracle.run(Oracle.Tool.FFMPEG, TIMEOUT, List.of("-v", "error", "-y", "-i",
                files.getFirst().toString(), "-map", "0", "-c", "copy", "-b:v", "300k", "-strict", "-2", "-f", "hls",
                "-hls_time", "2", "-hls_playlist_type", "vod", "-hls_segment_type", segments, "-master_pl_name",
                "master.m3u8", "-var_stream_map", "v:0,agroup:sound a:0,agroup:sound,language:en,default:yes",
                slashes(directory.resolve("stream_%v.m3u8"))));
    }

    /** Returns ffmpeg's muxers of one WebM file a stream and of the manifest for them. */
    private static Show.Outside indexedWebm() {
        return (files, directory) -> {
            var manifest = new ArrayList<>(List.of("-v", "error", "-y"));
            for (var kind : new String[]{"v", "a"}) {
                var file = directory.resolve(kind + ".webm").toString();
                Oracle.run(Oracle.Tool.FFMPEG, TIMEOUT, List.of("-v", "error", "-y", "-i", files.getFirst().toString(),
                        "-map", "0:" + kind, "-c", "copy", "-f", "webm", "-dash", "1", file));
                manifest.addAll(List.of("-f", "webm_dash_manifest", "-i", file));
            }
            manifest.addAll(List.of("-c", "copy", "-map", "0", "-map", "1", "-f", "webm_dash_manifest",
                    "-adaptation_sets", "id=0,streams=0 id=1,streams=1", directory.resolve("manifest.mpd").toString()));
            Oracle.run(Oracle.Tool.FFMPEG, TIMEOUT, manifest);
        };
    }

    /** Adds the inputs of an ffmpeg command, returns the maps and collects the entries of a stream map. */
    private static List<String> inputs(List<Path> files, List<String> command, List<String> streams) {
        var maps = new ArrayList<String>();
        var video = 0;
        var audio = 0;
        for (var i = 0; i < files.size(); i++) {
            // the subtitles are judged by their source: ffmpeg writes one track of them for a variant
            if (files.get(i).toString().endsWith(".vtt")) {
                continue;
            }
            command.addAll(List.of("-i", files.get(i).toString()));
            maps.addAll(List.of("-map", Integer.toString(i)));
            if (files.get(i).toString().endsWith(".m4a")) {
                streams.add("a:" + audio + ",agroup:sound,language:" + (audio == 0 ? "en,default:yes" : "fr"));
                audio++;
            } else {
                streams.add("v:" + video++ + ",agroup:sound");
            }
        }
        return maps;
    }

    /** Returns ffmpeg's DASH muxer; the option <code>{live}</code> makes it read the input in real time. */
    static Show.Outside dash(String... options) {
        return (files, directory) -> {
            var command = new ArrayList<>(List.of("-v", "error", "-y"));
            var arguments = new ArrayList<>(List.of(options));
            if (arguments.remove("{live}")) {
                // in real time
                command.add("-re");
            }
            var maps = inputs(files, command, new ArrayList<>());
            command.addAll(maps);
            command.addAll(List.of("-c", "copy", "-f", "dash", "-seg_duration", "2", "-strict", "-2"));
            command.addAll(arguments);
            command.add(slashes(directory.resolve("manifest.mpd")));
            Oracle.run(Oracle.Tool.FFMPEG, TIMEOUT, command);
        };
    }

    /** Returns GPAC's packager with a DASH profile. */
    static Show.Outside gpac(String profile, String... options) {
        return (files, directory) -> {
            var command = new ArrayList<>(List.of("-dash", "2000", "-rap", "-profile", profile, "-out",
                    directory.resolve("manifest.mpd").toString()));
            command.addAll(List.of(options));
            for (var file : files) {
                if (file.toString().endsWith(".m4a") || file.toString().endsWith(".vtt")) {
                    command.add(file + (file.equals(files.get(1)) ? ":lang=en" : ":lang=fr"));
                } else if (files.size() == 1) {
                    command.addAll(List.of(file + "#video", file + "#audio"));
                } else {
                    command.add(file.toString());
                }
            }
            Oracle.run(Oracle.Tool.MP4BOX, TIMEOUT, command);
        };
    }
}
