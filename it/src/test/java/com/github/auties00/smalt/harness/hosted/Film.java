package com.github.auties00.smalt.harness.hosted;

import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.video.VideoReader;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * The pictures of a video, as checksums of every sample of every plane.
 *
 * @param pictures the pictures in the order in which they are shown
 * @param whole the checksum of all pictures one after the other
 * @param filled the same with the missing color planes of gray pictures filled with gray, as some reference decoders write them
 */
record Film(List<Shown> pictures, String whole, String filled) {
    /**
     * A picture.
     *
     * @param micros the time at which it is shown
     * @param width its width
     * @param height its height
     * @param size the bytes of its planes
     * @param filledSize the bytes with the missing planes filled
     * @param plain the checksum of its planes, samples of more than 8 bits as two bytes, the low one first
     * @param filled the checksum with the missing planes filled
     * @param damaged whether Smalt says that it could not decode all of it
     */
    record Shown(double micros, int width, int height, int size, int filledSize, String plain, String filled,
                 boolean damaged) {
    }

    /** {@return whether every picture comes after the one before it} */
    boolean ascends() {
        for (var index = 1; index < pictures.size(); index++) {
            if (pictures.get(index).micros() <= pictures.get(index - 1).micros()) {
                return false;
            }
        }
        return true;
    }

    /** {@return whether a picture is marked as one that could not be decoded whole} */
    boolean damaged() {
        return pictures.stream().anyMatch(Shown::damaged);
    }

    /** Reads pictures from where a reader stands to its end. */
    static Film of(VideoReader reader) throws Exception {
        return of(reader, 0);
    }

    /**
     * Reads pictures whose color has fewer bits than their light, where Smalt gives both the same: by so many bits less; or whose light has
     * fewer than their color, which a number below zero says.
     */
    static Film of(VideoReader reader, int fewer) throws Exception {
        var base = reader.track().timeBase();
        var pictures = new ArrayList<Shown>();
        var whole = md5();
        var filled = md5();
        for (var frame = reader.read(); frame != null; frame = reader.read()) {
            var planes = planes(frame.picture());
            var light = 2 * frame.picture().width() * frame.picture().height();
            for (var at = fewer > 0 ? light : 0; fewer != 0 && at < (fewer > 0 ? planes.length : light); at += 2) {
                var sample = (planes[at] & 0xFF | (planes[at + 1] & 0xFF) << 8) >> Math.abs(fewer);
                planes[at] = (byte) sample;
                planes[at + 1] = (byte) (sample >> 8);
            }
            var gray = gray(frame.picture());
            whole.update(planes);
            filled.update(planes);
            filled.update(gray);
            var one = md5();
            one.update(planes);
            var plain = HexFormat.of().formatHex(one.digest());
            one.update(planes);
            one.update(gray);
            pictures.add(new Shown(1e6 * frame.pts() * base.numerator() / base.denominator(), frame.picture().width(), frame
                    .picture().height(), planes.length, planes.length + gray.length, plain, HexFormat.of().formatHex(one
                    .digest()), frame.damaged()));
        }
        return new Film(pictures, HexFormat.of().formatHex(whole.digest()), HexFormat.of().formatHex(filled.digest()));
    }

    /**
     * Compares the pictures with those of a file without headers.
     *
     * @param reference the file
     * @param length its bytes
     * @param longer whether its maker says that it holds more pictures than the stream
     * @return what is wrong, or empty
     */
    Optional<String> wrong(InputStream reference, long length, boolean longer) throws IOException {
        var full = pictures.stream().mapToLong(Shown::size).sum() != length;
        var expected = new ArrayList<String>();
        for (var picture : pictures) {
            var bytes = reference.readNBytes(full ? picture.filledSize() : picture.size());
            expected.add(HexFormat.of().formatHex(md5().digest(bytes)));
        }
        var behind = reference.transferTo(java.io.OutputStream.nullOutputStream());
        return behind > 0 && !longer ? Optional.of(pictures.size() + " pictures, and the reference goes on for " + behind + " bytes")
                : wrong(expected);
    }

    /** Compares the pictures with the checksums of others, and says what is wrong. */
    Optional<String> wrong(List<String> expected) {
        for (var index = 0; index < Math.min(pictures.size(), expected.size()); index++) {
            if (!expected.get(index).equals(pictures.get(index).plain()) && !expected.get(index).equals(pictures.get(index)
                    .filled())) {
                var wrong = 0;
                for (var later = index; later < Math.min(pictures.size(), expected.size()); later++) {
                    wrong += expected.get(later).equals(pictures.get(later).plain()) || expected.get(later).equals(pictures.get(
                            later).filled()) ? 0 : 1;
                }
                return Optional.of("picture " + index + " is another one, and " + wrong + " of " + expected.size() + " in all; "
                        + pictures.size() + " pictures");
            }
        }
        return pictures.size() == expected.size() ? Optional.empty() : Optional.of(pictures.size() + " pictures, not "
                + expected.size());
    }

    static MessageDigest md5() {
        try {
            return MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static byte[] planes(Picture picture) {
        return switch (picture) {
            case YuvPicture yuv -> {
                var chroma = yuv.chromaFormat() == ChromaFormat.MONOCHROME ? 0 : yuv.chromaWidth() * yuv.chromaHeight();
                var bytes = new byte[yuv.width() * yuv.height() + 2 * chroma];
                var at = plane(yuv.y(), yuv.yStride(), yuv.width(), yuv.height(), bytes, 0);
                if (chroma > 0) {
                    at = plane(yuv.u(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight(), bytes, at);
                    plane(yuv.v(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight(), bytes, at);
                }
                yield bytes;
            }
            case Yuv16Picture yuv -> {
                var chroma = yuv.chromaFormat() == ChromaFormat.MONOCHROME ? 0 : yuv.chromaWidth() * yuv.chromaHeight();
                var bytes = new byte[2 * (yuv.width() * yuv.height() + 2 * chroma)];
                var at = plane(yuv.y(), yuv.yStride(), yuv.width(), yuv.height(), bytes, 0);
                if (chroma > 0) {
                    at = plane(yuv.u(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight(), bytes, at);
                    plane(yuv.v(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight(), bytes, at);
                }
                yield bytes;
            }
            default -> throw new IllegalStateException("a video of " + picture.getClass().getSimpleName());
        };
    }

    /** {@return the two planes that a gray picture of 4:2:0 would have, in the middle of their range, and nothing for others} */
    private static byte[] gray(Picture picture) {
        var size = 2 * ((picture.width() + 1) / 2) * ((picture.height() + 1) / 2);
        if (picture instanceof YuvPicture yuv && yuv.chromaFormat() == ChromaFormat.MONOCHROME) {
            var bytes = new byte[size];
            java.util.Arrays.fill(bytes, (byte) 128);
            return bytes;
        }
        if (picture instanceof Yuv16Picture yuv && yuv.chromaFormat() == ChromaFormat.MONOCHROME) {
            var bytes = new byte[2 * size];
            for (var at = 0; at < bytes.length; at += 2) {
                bytes[at] = (byte) (1 << yuv.bitDepth() - 1);
                bytes[at + 1] = (byte) (1 << yuv.bitDepth() - 1 >> 8);
            }
            return bytes;
        }
        return new byte[0];
    }

    private static int plane(byte[] samples, int stride, int width, int height, byte[] bytes, int at) {
        for (var row = 0; row < height; row++, at += width) {
            System.arraycopy(samples, row * stride, bytes, at, width);
        }
        return at;
    }

    private static int plane(short[] samples, int stride, int width, int height, byte[] bytes, int at) {
        for (var row = 0; row < height; row++) {
            for (var column = 0; column < width; column++) {
                var sample = samples[row * stride + column];
                bytes[at++] = (byte) sample;
                bytes[at++] = (byte) (sample >> 8);
            }
        }
        return at;
    }
}
