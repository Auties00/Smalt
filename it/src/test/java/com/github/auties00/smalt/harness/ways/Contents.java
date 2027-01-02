package com.github.auties00.smalt.harness.ways;

import com.github.auties00.smalt.audio.AudioReader;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.metadata.ImageMetadata;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.probe.MediaInfo;
import com.github.auties00.smalt.testkit.Dumps;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.harness.PlainPictures;
import com.github.auties00.smalt.testkit.image.PictureDump;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoReader;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32;

/**
 * What an application learns from a file, part by part, in a form that can be compared: the name of a part, and its
 * value. The duration is a part of its own, since a reader may have to measure it.
 */
public final class Contents {
    private Contents() {
        throw new AssertionError();
    }

    /** The samples of an audio reader: how many of each channel, and their checksum whatever the blocks. */
    static final class Sound {
        private final CRC32 checksum = new CRC32();
        private ByteBuffer bytes = ByteBuffer.allocate(0);
        long frames;

        /**
         * Reads blocks up to a number of samples, of the last block only what belongs to it; returns whether all came.
         */
        boolean read(AudioReader reader, long limit) throws Exception {
            while (frames < limit) {
                var block = reader.read();
                if (block == null) {
                    return false;
                }
                var count = (int) Math.min(block.frames(), limit - frames);
                var size = count * block.channels() * Float.BYTES;
                if (bytes.capacity() < size) {
                    bytes = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
                }
                bytes.clear();
                for (var frame = 0; frame < count; frame++) {
                    for (var channel = 0; channel < block.channels(); channel++) {
                        bytes.putFloat(block.plane(channel)[frame]);
                    }
                }
                checksum.update(bytes.flip());
                frames += count;
            }
            return true;
        }

        @Override
        public String toString() {
            return frames + " samples, checksum " + Long.toHexString(checksum.getValue());
        }
    }

    private static Track timeless(Track track) {
        return switch (track) {
            case AudioTrack audio -> audio.toBuilder().duration(-1).build();
            case VideoTrack video -> video.toBuilder().duration(-1).build();
            case com.github.auties00.smalt.track.DataTrack data -> data.toBuilder().duration(-1).build();
            default -> track;
        };
    }

    /** The part that holds the duration again once everything is read: a source that is read once may know it only then. */
    static final String END = "duration.end";

    /** Reads the audio of a source to its end. */
    public static Map<String, Object> audio(MediaSource source) throws Exception {
        var parts = new LinkedHashMap<String, Object>();
        try (var reader = AudioReader.open(source)) {
            parts.put("format", List.of(reader.format(), reader.formatName(), timeless(reader.track()),
                    reader.sampleRate(), reader.layout(), reader.sampleFormat(), reader.bitsPerSample()));
            parts.put("duration", reader.durationMicros());
            var sound = new Sound();
            sound.read(reader, Long.MAX_VALUE);
            parts.put("samples", sound.toString());
            parts.put(END, reader.durationMicros());
        }
        return parts;
    }

    /** Reads the first pictures of a source. */
    public static Map<String, Object> video(MediaSource source, int limit) throws Exception {
        var parts = new LinkedHashMap<String, Object>();
        try (var reader = VideoReader.open(source)) {
            parts.put("format", List.of(reader.format(), reader.formatName(), timeless(reader.track())));
            parts.put("duration", reader.durationMicros());
            var frames = new ArrayList<String>();
            for (var frame = reader.read(); frame != null && frames.size() < limit; frame = reader.read()) {
                frames.add(frame.pts() + "+" + frame.duration() + " " + PictureDump.picture(frame.picture()));
            }
            parts.put("samples", frames);
        }
        return parts;
    }

    /** Reads every packet and every description of a source. */
    public static Map<String, Object> packets(MediaSource source) throws Exception {
        var parts = new LinkedHashMap<String, Object>();
        try (var demuxer = Containers.openDemuxer(source)) {
            parts.put("format", List.of(demuxer.format(), demuxer.formatName(), demuxer.tracks().stream()
                    .map(Contents::timeless).toList()));
            parts.put("metadata", new TreeMap<>(demuxer.metadata()) + " " + demuxer.chapters() + " "
                    + demuxer.tracks().stream().map(track -> new TreeMap<>(demuxer.trackMetadata(track.id())) + " "
                    + demuxer.trackDisposition(track.id())).toList() + " " + demuxer.attachedPictures().stream()
                    .map(picture -> picture.type() + " " + Dumps.crc32(picture.data())).toList());
            parts.put("duration", demuxer.durationMicros());
            var packets = new ArrayList<String>();
            for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
                packets.add(packet.trackId() + " " + packet.pts() + " " + packet.dts() + " " + packet.duration() + " "
                        + packet.flags() + " " + packet.sampleIndex() + " " + packet.sideData().discardStart() + " "
                        + packet.sideData().discardEnd() + " " + Dumps.crc32(packet.data()));
            }
            parts.put("samples", packets);
            parts.put(END, demuxer.durationMicros());
        }
        return parts;
    }

    /** Lists what probing found, without what only the length of the file tells. */
    public static Map<String, Object> probe(MediaInfo info) {
        var parts = new LinkedHashMap<String, Object>();
        parts.put("format", List.of(info.container(), info.containerName(), info.imageFormat()));
        parts.put("streams", info.streams().stream().map(stream -> stream.toString()
                .replaceAll("(duration\\w*|bitRate)=[^,\\]]*(, )?", "")).toList());
        parts.put("metadata", new TreeMap<>(info.tags()) + " " + info.chapters());
        parts.put("duration", info.durationMicros().orElse(-1L));
        return parts;
    }

    /** Reads the frames of an animation from where its reader stands. */
    static List<String> frames(AnimationReader reader, int limit) throws Exception {
        var frames = new ArrayList<String>();
        while (frames.size() < limit) {
            var frame = reader.read();
            if (frame == null) {
                break;
            }
            frames.add(frame.timestampMicros() + "+" + frame.durationMicros() + " "
                    + PictureDump.picture(frame.picture()));
        }
        return frames;
    }

    /** Describes a decoded image with all it carries. */
    static String image(DecodedImage image) {
        return PictureDump.image(image) + " " + image.density() + " " + image.xmp().map(Dumps::crc32) + " "
                + image.exif().map(Dumps::crc32) + " " + image.iccProfile().map(Dumps::crc32);
    }

    /** Returns the pictures of a file as an application shows them: its frames, its pages or its only one. */
    public static List<PlainPictures.Shown> shown(Path file, String options) throws Exception {
        var shown = new ArrayList<PlainPictures.Shown>();
        if (options.equals("six-pages")) {
            try (var reader = Images.openPages(MediaSource.of(file))) {
                for (var page = 0; page < reader.pageCount(); page++) {
                    shown.add(shown(reader.read(page).picture()));
                }
            }
        } else if (options.startsWith("six-")) {
            try (var reader = Images.openAnimation(MediaSource.of(file))) {
                for (var frame = reader.read(); frame != null; frame = reader.read()) {
                    shown.add(shown(frame.picture()));
                }
            }
        } else {
            shown.add(shown(Images.decode(file).picture()));
        }
        return shown;
    }

    private static PlainPictures.Shown shown(Picture picture) throws Exception {
        var rgba = ImageOps.toRgba(picture);
        var pixels = new int[rgba.width() * rgba.height()];
        for (var y = 0; y < rgba.height(); y++) {
            for (var x = 0; x < rgba.width(); x++) {
                var at = y * rgba.stride() + x * 4;
                pixels[y * rgba.width() + x] = (rgba.pixels()[at + 3] & 0xFF) << 24 | (rgba.pixels()[at] & 0xFF) << 16
                        | (rgba.pixels()[at + 1] & 0xFF) << 8 | rgba.pixels()[at + 2] & 0xFF;
            }
        }
        return new PlainPictures.Shown(rgba.width(), rgba.height(), pixels);
    }

    /** Describes the metadata of an image. */
    static String metadata(ImageMetadata metadata) {
        return metadata.format() + " " + metadata.exifBytes().map(Dumps::crc32) + " " + metadata.orientation() + " "
                + metadata.iccProfile().map(Dumps::crc32) + " " + metadata.comments() + " " + metadata.text() + " "
                + metadata.xmp().isPresent() + " " + metadata.iptc().isPresent() + " " + metadata.jumbf().size();
    }

    /** Opens a source once more. */
    @FunctionalInterface
    public interface Opener {
        MediaSource open() throws Exception;
    }

    /** Reads a picture, its frames, its pages and its description, each from a source of its own. */
    public static Map<String, Object> picture(Opener opener) throws Exception {
        var parts = new LinkedHashMap<String, Object>();
        part(parts, "format", opener, Images::probe);
        part(parts, "samples", opener, source -> image(Images.decode(source)));
        part(parts, "metadata", opener, source -> metadata(ImageMetadata.read(source)));
        part(parts, "frames", opener, source -> {
            try (var reader = Images.openAnimation(source)) {
                return reader.frameCount() + " x " + reader.loopCount() + " " + frames(reader, 50);
            }
        });
        part(parts, "pages", opener, source -> {
            try (var reader = Images.openPages(source)) {
                var pages = new ArrayList<String>();
                for (var page = 0; page < reader.pageCount(); page++) {
                    pages.add(reader.probe(page) + " " + image(reader.read(page)));
                }
                return pages;
            }
        });
        return parts;
    }

    /** Puts what an operation gives, or how it is refused: a format without frames has none in any way. */
    private static void part(Map<String, Object> parts, String name, Opener opener,
                             Throwing.Function<MediaSource, Object> operation) throws Exception {
        try (var source = opener.open()) {
            parts.put(name, operation.apply(source));
        } catch (MediaException refused) {
            parts.put(name, "refused: " + refused.getClass().getSimpleName());
        }
    }
}
