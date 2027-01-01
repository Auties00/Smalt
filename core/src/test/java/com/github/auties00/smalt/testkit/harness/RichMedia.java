package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Bytes;
import com.github.auties00.smalt.testkit.Oracle;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The table of short audio and video files that hold more than their streams: several tracks with languages, names and
 * flags, chapters, attachments, cover art, tags of several kinds and boxes no reader knows, written by ffmpeg, mkvmerge
 * and ExifTool, or taken from cameras.
 */
public final class RichMedia {
    /**
     * One row of the table.
     *
     * @param format the container
     * @param name what sets the file apart
     * @param recipe makes the file
     */
    public record Rich(String format, String name, Recipe recipe) {
    }

    /** Two seconds of video, two audio tracks and subtitles: the second audio track is the default one. */
    private static final Recipe SUBTITLES = text("srt", "1\n00:00:00,200 --> 00:00:00,900\nHello\n\n"
            + "2\n00:00:01,000 --> 00:00:01,800\nWorld\n");

    private static final Recipe CHAPTERS = text("ffmeta", ";FFMETADATA1\ntitle=A title\nartist=An artist\n"
            + "comment=A comment\n[CHAPTER]\nTIMEBASE=1/1000\nSTART=0\nEND=1000\ntitle=First\n[CHAPTER]\n"
            + "TIMEBASE=1/1000\nSTART=1000\nEND=2000\ntitle=Second\n");

    /** A picture that holds a place, as a phone takes it. */
    private static final Recipe COVER = RichImages.images().stream().filter(row -> row.format().equals("jpeg")
            && row.name().equals("exif-gps")).findFirst().orElseThrow().recipe();

    private static final Recipe MP4 = av("mp4", "-c:s", "mov_text");

    private static final Recipe MOV = av("mov", "-c:s", "mov_text", "-timecode", "01:02:03:04");

    private static final Recipe MKV = matroska(COVER);

    /** The same file with a cover that holds no place. */
    private static final Recipe MKV_WITHOUT_PLACE = matroska(RichImages.plain("jpeg"));

    private static Recipe matroska(Recipe cover) {
        return Recipe.tool(Oracle.Tool.MKVMERGE, "mkv", List.of(av("mkv", "-c:s", "srt", "-metadata", "title=", "-metadata",
                        "artist=", "-metadata", "comment="), cover, SUBTITLES, tags("")),
                "-q", "-o", "{out}", "--track-name", "1:Commentary", "--commentary-flag", "1:yes", "--original-flag",
                "2:yes", "--forced-display-flag", "3:yes", "--global-tags", "{3}", "--attachment-mime-type",
                "image/jpeg", "--attachment-name", "cover.jpg", "--attach-file", "{1}", "--attachment-mime-type",
                "application/octet-stream", "--attachment-name", "data.bin", "--attach-file", "{2}", "{0}");
    }

    /** What the names of the rows start with that are videos of a GoPro camera, whose position only the camera knew. */
    public static final String GOPRO = "gopro-";

    private RichMedia() {
        throw new AssertionError();
    }

    /** {@return the rows as cases} */
    public static List<Case<Rich>> cases(List<Rich> rows) {
        return rows.stream().map(row -> new Case<>(row.format(), row.name(), row)).toList();
    }

    /** {@return the files with several tracks and kinds of tags, none of which needs to be a place} */
    public static List<Rich> files() {
        var rows = new ArrayList<Rich>();
        rows.add(new Rich("mp4", "tracks-chapters", MP4));
        rows.add(new Rich("mp4", "unknown-boxes", Recipe.java("unknown boxes", "mp4", List.of(MP4), (inputs, output) ->
                Files.write(output, Bytes.concat(Files.readAllBytes(inputs.getFirst()), box("zzzz", "unknown"),
                        box("uuid", "0123456789abcdefvendor"))))));
        rows.add(new Rich("mp4", "index-last", MP4.then("mp4", "-map", "0", "-c", "copy")));
        rows.add(new Rich("mp4", "fragmented", MP4.then("mp4", "-map", "0:v", "-map", "0:a", "-c", "copy", "-movflags",
                "frag_keyframe+empty_moov")));
        rows.add(new Rich("mov", "tracks-chapters-timecode", MOV));
        rows.add(new Rich("m4a", "cover", audio("m4a", "aac").thenCover("m4a")));
        rows.add(new Rich("matroska", "tracks-chapters-attachments", MKV));
        rows.add(new Rich("webm", "tracks", av("webm", "-c:s", "webvtt")));
        rows.add(new Rich("mp3", "id3v2-cover-xing", audio("mp3", "libmp3lame").thenCover("mp3")));
        rows.add(new Rich("mp3", "id3v1-and-ape", Recipe.java("mp3 with three tags", "mp3", List.of(audio("mp3",
                "libmp3lame").recipe()), (inputs, output) -> Files.write(output, withTrailingTags(withFrames(Files
                .readAllBytes(inputs.getFirst())))))));
        rows.add(new Rich("flac", "cover", audio("flac", "flac").thenCover("flac")));
        rows.add(new Rich("ogg", "vorbis", audio("ogg", "libvorbis").recipe()));
        rows.add(new Rich("ogg", "opus", audio("opus", "libopus").recipe()));
        rows.add(new Rich("wav", "info-and-unknown-chunk", Recipe.java("wav with an unknown chunk", "wav", List.of(
                audio("wav", "pcm_s16le").recipe()), (inputs, output) -> Files.write(output, withChunks(
                Files.readAllBytes(inputs.getFirst()), RichImages.riffChunk("prVt", "private".getBytes(
                        StandardCharsets.US_ASCII)))))));
        rows.add(new Rich("aiff", "text", audio("aiff", "pcm_s16be").recipe()));
        rows.add(new Rich("caf", "info", audio("caf", "pcm_s16be").recipe()));
        rows.add(new Rich("mpegts", "two-languages", av("ts", "-sn")));
        for (var name : List.of("fate-mov-displaymatrix.mov", "fate-mov-spherical.mov", "fate-mov-fcp_export8-236.mov",
                "fate-mov-white_zombie_scrunch-part.mov")) {
            rows.add(new Rich("mov", name, Recipe.hosted(name)));
        }
        for (var number : List.of(1, 2, 3, 5, 6, 8)) {
            rows.add(new Rich("matroska", "suite-test" + number, Recipe.hosted("matroska-test" + number + ".mkv")));
        }
        return List.copyOf(rows);
    }

    /**
     * The tags that name no place by themselves: where a player's window is, the shop of an account, the direction and
     * the motion of the camera, and the role of a place (shooting, real, fictional).
     */
    private static final java.util.Set<String> NOT_A_PLACE = java.util.Set.of("WindowLocation", "AppleStoreCountry",
            "CameraDirection", "CameraMotion", "LocationRole");

    /** Has ExifTool write one tag. */
    private static Recipe written(Recipe input, String extension, String tag, String value) {
        return Recipe.java("exiftool " + tag + "=" + value, extension, List.of(input), (inputs, output) -> {
            // ExifTool creates its output, and refuses one that is there
            Files.delete(output);
            Oracle.run(Oracle.Tool.EXIFTOOL, java.time.Duration.ofMinutes(1), List.of("-m", "-" + tag + "=" + value,
                    "-o", output.toString(), inputs.getFirst().toString()));
        });
    }

    /**
     * Returns the files that hold a place in their tags: one for each name that ExifTool's lists of the tags of these
     * containers give, and one for each other place a container has for it.
     *
     * @param known ExifTool's list
     * @return the rows
     */
    public static List<Rich> places(List<ExifTool.Known> known) {
        var rows = new ArrayList<Rich>();
        var sound = audio("wav", "pcm_s16le").recipe();
        for (var tag : known) {
            if (tag.table().equals("Matroska::StdTag")) {
                rows.add(new Rich("matroska", "tag-" + tag.id().toLowerCase(java.util.Locale.ROOT), Recipe.tool(
                        Oracle.Tool.MKVMERGE, "mkv", List.of(MKV_WITHOUT_PLACE, tags(simple(tag.id(), Planted.CITY))), "-q",
                        "-o",
                        "{out}", "--no-global-tags", "--global-tags", "{1}", "{0}")));
            } else if (tag.table().equals("Vorbis::Comments")) {
                for (var container : List.of("ogg", "opus", "flac")) {
                    rows.add(new Rich(container, "tag-" + tag.id().toLowerCase(java.util.Locale.ROOT), audio(container,
                            container.equals("ogg") ? "libvorbis" : container.equals("opus") ? "libopus" : "flac",
                            "-metadata", tag.id() + "=" + Planted.CITY).recipe()));
                }
            } else if (tag.table().equals("RIFF::Info")) {
                rows.add(new Rich("wav", "info-" + tag.id().trim(), Recipe.java("wav info " + tag.id(), "wav",
                        List.of(sound), (inputs, output) -> Files.write(output, withChunks(Files.readAllBytes(
                                inputs.getFirst()), RichImages.riffChunk("LIST", Bytes.concat("INFO".getBytes(
                                StandardCharsets.US_ASCII), RichImages.riffChunk(tag.id(), (Planted.CITY + "\0")
                                .getBytes(StandardCharsets.US_ASCII)))))))));
            } else if (tag.writable() && tag.type().equals("QuickTime") && !NOT_A_PLACE.contains(tag.name())) {
                var value = switch (tag.name()) {
                    case "GPSCoordinates" -> "47.3846, 8.5382, 431.7";
                    case "LocationInformation" -> Planted.CITY + " Role=shooting Lat=47.3846 Lon=8.5382 Alt=431.7"
                            + " Body=earth";
                    case "LocationDate" -> "2021:03:04 05:06:07+01:00";
                    case "LocationAccuracyHorizontal" -> "4.75";
                    default -> Planted.CITY;
                };
                for (var container : List.of("mp4", "mov")) {
                    rows.add(new Rich(container, "exiftool-" + tag.group() + "-" + tag.name() + (tag.id().startsWith("@")
                            ? "-3gp" : ""), written(container.equals("mp4") ? MP4 : MOV, container, tag.group() + ":"
                            + tag.name(), value)));
                }
            }
        }
        for (var container : List.of("mp4", "mov", "m4a", "mkv", "mp3", "aiff", "caf")) {
            var codec = switch (container) {
                case "mp3" -> "libmp3lame";
                case "mp4", "mov", "m4a", "mkv" -> "aac";
                default -> "pcm_s16be";
            };
            rows.add(new Rich(container.equals("mkv") ? "matroska" : container, "ffmpeg-location", audio(container,
                    codec, "-metadata", "location=" + (container.startsWith("m") && !container.equals("mkv")
                            && !container.equals("mp3") ? Planted.ISO_6709 : Planted.CITY)).recipe()));
        }
        rows.add(new Rich("mov", "ffmpeg-location-keys", audio("mov", "aac", "-movflags", "use_metadata_tags",
                "-metadata", "com.apple.quicktime.location.ISO6709=" + Planted.ISO_6709).recipe()));
        rows.add(new Rich("matroska", "track-tag", Recipe.tool(Oracle.Tool.MKVMERGE, "mkv",
                List.of(MKV_WITHOUT_PLACE, tags(simple(
                "RECORDING_LOCATION", Planted.CITY))), "-q", "-o", "{out}", "--tags", "0:{1}", "{0}")));
        rows.add(new Rich("matroska", "nested-tag", Recipe.tool(Oracle.Tool.MKVMERGE, "mkv",
                List.of(MKV_WITHOUT_PLACE, tags(
                "<Simple><Name>ARTIST</Name><String>Somebody</String>" + simple("RECORDING_LOCATION", Planted.CITY)
                        + "</Simple>")), "-q", "-o", "{out}", "--no-global-tags", "--global-tags", "{1}", "{0}")));
        for (var container : List.of("m4a", "mp3", "flac")) {
            rows.add(new Rich(container, "cover-with-place", audio(container, container.equals("m4a") ? "aac"
                    : container.equals("mp3") ? "libmp3lame" : "flac").thenCover(container)));
        }
        rows.add(new Rich("matroska", "attachment-with-place", MKV));
        rows.addAll(unnamed());
        var xmp = Planted.xmp(true, true, "").getBytes(StandardCharsets.UTF_8);
        rows.add(new Rich("wav", "xmp", Recipe.java("wav with xmp", "wav", List.of(sound), (inputs, output) ->
                Files.write(output, withChunks(Files.readAllBytes(inputs.getFirst()), RichImages.riffChunk("_PMX",
                        xmp))))));
        rows.add(new Rich("mp4", "xmp", Recipe.java("mp4 with xmp", "mp4", List.of(MP4), (inputs, output) ->
                Files.write(output, Bytes.concat(Files.readAllBytes(inputs.getFirst()), box("uuid", Bytes.concat(
                        new byte[]{(byte) 0xBE, 0x7A, (byte) 0xCF, (byte) 0xCB, (byte) 0x97, (byte) 0xA9, 0x42,
                                (byte) 0xE8, (byte) 0x9C, 0x71, (byte) 0x99, (byte) 0x94, (byte) 0x91, (byte) 0xE3,
                                (byte) 0xAF, (byte) 0xAC}, xmp)))))));
        return List.copyOf(rows);
    }

    /**
     * Returns the files that hold the position where cameras and phones write it for themselves: videos of GoPro cameras,
     * which log it in a track of timed metadata, and the same in the track of Android phones and in the texts of drones.
     */
    private static List<Rich> unnamed() {
        var latitude = Planted.DEGREES[0];
        var longitude = Planted.DEGREES[1];
        // the layout of the Camera Motion Metadata specification: 2 bytes reserved, the type, and for type 5 latitude,
        // longitude and altitude
        var motion = ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN).putShort((short) 0).putShort((short) 5)
                .putDouble(latitude).putDouble(longitude).putDouble(431.7).array();
        var rows = new ArrayList<Rich>();
        for (var name : List.of("Fusion", "hero5", "hero6", "hero6-ble", "hero6a", "hero8", "karma", "max-360mode",
                "max-heromode")) {
            rows.add(new Rich("mp4", GOPRO + name, Recipe.hosted("gpmf-" + name + ".mp4")));
        }
        for (var container : List.of("mp4", "mov")) {
            rows.add(new Rich(container, "timed-camm", Recipe.java("track camm", container, List.of(timedText(container,
                    "x".repeat(motion.length - 2))), (inputs, output) -> Files.write(output, asTrack(Files.readAllBytes(
                            inputs.getFirst()), "camm", motion)))));
            rows.add(new Rich(container, "timed-text", timedText(container, "GPS(" + longitude + "," + latitude + ",431)")));
        }
        return rows;
    }

    /** A video with a track of one text, which drones use for the position. */
    private static Recipe timedText(String container, String text) {
        return Recipe.tool(Oracle.Tool.FFMPEG, container, List.of(text("srt", "1\n00:00:00,000 --> 00:00:01,000\n" + text
                + "\n")), "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=64x48:rate=25:duration=2", "-i", "{0}",
                "-map", "0:v", "-map", "1:s", "-pix_fmt", "yuv420p", "-c:v", "libx264", "-c:s", "mov_text", "{out}");
    }

    /** Makes the track of a text of {@code x} one of another kind, whose sample has as many bytes. */
    private static byte[] asTrack(byte[] file, String type, byte[] sample) {
        var text = "x".repeat(sample.length - 2).getBytes(StandardCharsets.US_ASCII);
        var at = Planted.indexOf(file, text, 0) - 2;
        System.arraycopy(sample, 0, file, at, sample.length);
        // the track of the text is the last: its sample description names the kind 16 bytes after its own type
        var entry = new String(file, StandardCharsets.ISO_8859_1).lastIndexOf("stsd") + 16;
        System.arraycopy(type.getBytes(StandardCharsets.US_ASCII), 0, file, entry, 4);
        for (var handler : List.of("sbtl", "text")) {
            var kind = Planted.indexOf(file, ("\0\0\0\0" + handler).getBytes(StandardCharsets.US_ASCII), 0);
            if (kind >= 0) {
                System.arraycopy("meta".getBytes(StandardCharsets.US_ASCII), 0, file, kind + 4, 4);
            }
        }
        return file;
    }

    /** Sound with common tags, which can get a cover. */
    private record Sound(Recipe recipe) {
        Recipe thenCover(String extension) {
            return Recipe.tool(Oracle.Tool.FFMPEG, extension, List.of(recipe, COVER), "-v", "error", "-y", "-i", "{0}",
                    "-i", "{1}", "-map", "0:a", "-map", "1:v", "-c", "copy", "-disposition:v", "attached_pic",
                    "-map_metadata", "0", "{out}");
        }
    }

    private static Sound audio(String extension, String codec, String... options) {
        var arguments = new ArrayList<>(List.of("-f", "lavfi", "-i", "sine=440:sample_rate=48000:duration=2", "-ac",
                "2", "-c:a", codec, "-metadata", "title=A title", "-metadata", "artist=An artist", "-metadata",
                "comment=A comment", "-metadata", "track=3/9"));
        if (extension.equals("aiff")) {
            arguments.addAll(List.of("-write_id3v2", "1"));
        }
        arguments.addAll(List.of(options));
        return new Sound(Recipe.ffmpeg(extension, arguments.toArray(String[]::new)));
    }

    private static Recipe av(String extension, String... options) {
        var web = extension.equals("webm");
        var arguments = new ArrayList<>(List.of("-v", "error", "-y", "-f", "lavfi", "-i",
                "testsrc2=size=64x48:rate=25:duration=2", "-f", "lavfi", "-i",
                "sine=440:sample_rate=48000:duration=2", "-f", "lavfi", "-i", "sine=880:sample_rate=48000:duration=2",
                "-i", "{0}", "-i", "{1}", "-map", "0:v", "-map", "1:a", "-map", "2:a", "-map", "3:s", "-map_metadata",
                "4", "-map_chapters", "4", "-pix_fmt", "yuv420p", "-c:v", web ? "libvpx-vp9" : "libx264", "-c:a",
                web ? "libopus" : "aac", "-metadata:s:a:0", "language=eng", "-metadata:s:a:1", "language=fre",
                "-metadata:s:s:0", "language=ger", "-disposition:a:0", "0", "-disposition:a:1", "default",
                "-disposition:s:0", "forced"));
        arguments.addAll(List.of(options));
        arguments.add("{out}");
        return Recipe.tool(Oracle.Tool.FFMPEG, extension, List.of(SUBTITLES, CHAPTERS), arguments.toArray(
                String[]::new));
    }

    private static Recipe text(String extension, String text) {
        return Recipe.java("text " + text, extension, List.of(), (inputs, output) -> Files.writeString(output, text));
    }

    /** The tags of a film with a French title, and further ones. */
    private static Recipe tags(String further) {
        return text("xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<Tags><Tag><Targets><TargetTypeValue>50"
                + "</TargetTypeValue></Targets><Simple><Name>TITLE</Name><String>Le Titre</String><TagLanguageIETF>fr-CA"
                + "</TagLanguageIETF></Simple><Simple><Name>ARTIST</Name><String>Une Artiste</String>"
                + "<TagLanguageIETF>fr</TagLanguageIETF></Simple>" + simple("COMMENT", "A comment") + further
                + "</Tag></Tags>");
    }

    private static String simple(String name, String value) {
        return "<Simple><Name>" + name + "</Name><String>" + value + "</String></Simple>";
    }

    private static byte[] box(String type, String text) {
        return box(type, text.getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] box(String type, byte[] data) {
        return ByteBuffer.allocate(8 + data.length).putInt(8 + data.length).put(type.getBytes(
                StandardCharsets.US_ASCII)).put(data).array();
    }

    /** Appends chunks to a RIFF file. */
    private static byte[] withChunks(byte[] wav, byte[] chunks) {
        var file = Bytes.concat(wav, chunks);
        ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN).putInt(4, file.length - 8);
        return file;
    }

    /** Puts a private frame, a file identifier and a frame of no version into the ID3v2.4 tag that starts the file. */
    private static byte[] withFrames(byte[] mp3) {
        var frames = new java.io.ByteArrayOutputStream();
        for (var frame : List.of(List.of("PRIV", "com.example\0private"), List.of("UFID", "http://example.com\0id-1"),
                List.of("XZQX", "unknown"))) {
            var data = frame.getLast().getBytes(StandardCharsets.ISO_8859_1);
            frames.writeBytes(ByteBuffer.allocate(10).put(frame.getFirst().getBytes(StandardCharsets.US_ASCII))
                    .putInt(data.length).putShort((short) 0).array());
            frames.writeBytes(data);
        }
        var size = (mp3[6] << 21 | mp3[7] << 14 | mp3[8] << 7 | mp3[9]) + frames.size();
        var file = Bytes.concat(Arrays.copyOf(mp3, 10), frames.toByteArray(), Arrays.copyOfRange(mp3, 10, mp3.length));
        for (var i = 0; i < 4; i++) {
            file[6 + i] = (byte) (size >> 21 - 7 * i & 0x7F);
        }
        return file;
    }

    /** Appends an APE tag with an item no other tag has, and an ID3v1 tag. */
    private static byte[] withTrailingTags(byte[] mp3) {
        var items = new java.io.ByteArrayOutputStream();
        for (var item : List.of(List.of("Title", "A title"), List.of("Vendor Item", "a value"))) {
            var value = item.getLast().getBytes(StandardCharsets.UTF_8);
            items.writeBytes(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(value.length).putInt(0)
                    .array());
            items.writeBytes((item.getFirst() + "\0").getBytes(StandardCharsets.US_ASCII));
            items.writeBytes(value);
        }
        var footer = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).put("APETAGEX".getBytes(
                StandardCharsets.US_ASCII)).putInt(2000).putInt(items.size() + 32).putInt(2).putInt(0).array();
        var last = new byte[128];
        System.arraycopy("TAGA title".getBytes(StandardCharsets.US_ASCII), 0, last, 0, 10);
        last[127] = (byte) 255;
        return Bytes.concat(mp3, items.toByteArray(), footer, Arrays.copyOf(last, 128));
    }
}
