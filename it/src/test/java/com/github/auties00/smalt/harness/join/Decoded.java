package com.github.auties00.smalt.harness.join;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.video.VideoDecoder;
import com.github.auties00.smalt.video.VideoDecoderOptions;
import com.github.auties00.smalt.video.VideoDecoders;
import com.github.auties00.smalt.video.h264.H264Decoder;
import com.github.auties00.smalt.video.h264.H264DecoderOptions;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * What a decoder of Smalt makes of a list of packets.
 *
 * @param frames the frames in output order
 * @param failures the calls that reported a corrupt packet
 * @param error a failure no corrupt packet excuses, or {@code null}
 * @param width the width of the first frame
 * @param height the height of the first frame
 * @param deep whether the first frame has more than 8 bits a sample
 */
record Decoded(List<Frame> frames, int failures, Exception error, int width, int height,
               boolean deep) {
    /**
     * One frame.
     *
     * @param pts its timestamp
     * @param hash the MD5 of its samples, planes and rows packed, as ffmpeg's framehash computes it
     * @param damaged whether the decoder says that it may be wrong
     * @param keyframeNeeded whether the decoder asked for a key frame once it had output this one
     * @param failures the calls that had reported a corrupt packet before it
     * @param call the number of the call it was due with
     */
    record Frame(long pts, String hash, boolean damaged, boolean keyframeNeeded, int failures, int call) {
    }

    /** Decodes packets with the decoder a caller gets from the registry. */
    static Decoded of(Codec codec, List<Packet> packets, int threads) throws Exception {
        return run(VideoDecoders.create(CodedVideo.track(codec, 16, 16), VideoDecoderOptions.builder()
                .highBitDepth(true).threads(threads).build()), packets);
    }

    /** Decodes H.264 packets with a decoder that reports damage only through its frames. */
    static Decoded tolerant(List<Packet> packets) throws Exception {
        return run(new H264Decoder(CodedVideo.track(Codec.H264, 16, 16), H264DecoderOptions.builder()
                .highBitDepth(true).threads(1).tolerant(true).build()), packets);
    }

    private static Decoded run(VideoDecoder decoder, List<Packet> packets) throws Exception {
        var frames = new ArrayList<Frame>();
        var failures = 0;
        var size = new int[2];
        var deep = false;
        try (decoder) {
            for (var i = 0; i <= packets.size(); i++) {
                try {
                    if (i < packets.size()) {
                        decoder.decode(packets.get(i));
                    } else {
                        decoder.finish();
                    }
                    for (var frame = decoder.poll(); frame != null; frame = decoder.poll()) {
                        if (frames.isEmpty()) {
                            size[0] = frame.picture().width();
                            size[1] = frame.picture().height();
                            deep = frame.picture() instanceof Yuv16Picture;
                        }
                        frames.add(new Frame(frame.pts(), hash(frame.picture()), frame.damaged(),
                                decoder instanceof H264Decoder h264 && h264.keyframeNeeded(), failures, i));
                    }
                } catch (MediaException.Malformed corrupt) {
                    // the output of the packet ends here, and the next one may be decoded
                    failures++;
                } catch (MediaException | RuntimeException other) {
                    return new Decoded(List.copyOf(frames), failures, other, size[0], size[1], deep);
                }
            }
        }
        return new Decoded(List.copyOf(frames), failures, null, size[0], size[1], deep);
    }

    static String hash(Picture picture) throws Exception {
        var digest = MessageDigest.getInstance("MD5");
        switch (picture) {
            case YuvPicture yuv -> {
                rows(digest, yuv.y(), yuv.yStride(), yuv.width(), yuv.height());
                if (yuv.chromaFormat() != ChromaFormat.MONOCHROME) {
                    rows(digest, yuv.u(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
                    rows(digest, yuv.v(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
                }
            }
            case Yuv16Picture yuv -> {
                rows(digest, yuv.y(), yuv.yStride(), yuv.width(), yuv.height());
                if (yuv.chromaFormat() != ChromaFormat.MONOCHROME) {
                    rows(digest, yuv.u(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
                    rows(digest, yuv.v(), yuv.uvStride(), yuv.chromaWidth(), yuv.chromaHeight());
                }
            }
            default -> throw new IllegalStateException(picture.getClass().toString());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void rows(MessageDigest digest, byte[] plane, int stride, int width, int height) {
        for (var row = 0; row < height; row++) {
            digest.update(plane, row * stride, width);
        }
    }

    private static void rows(MessageDigest digest, short[] plane, int stride, int width, int height) {
        var bytes = new byte[2 * width];
        for (var row = 0; row < height; row++) {
            for (var x = 0; x < width; x++) {
                var sample = plane[row * stride + x];
                bytes[2 * x] = (byte) sample;
                bytes[2 * x + 1] = (byte) (sample >> 8);
            }
            digest.update(bytes);
        }
    }
}
