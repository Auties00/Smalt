package com.github.auties00.smalt.testkit.fuzz;

import com.github.auties00.smalt.Media;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.exception.MemoryBudgetExceededException;
import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioDecoder;
import com.github.auties00.smalt.audio.AudioDecoderOptions;
import com.github.auties00.smalt.audio.AudioDecoders;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.DoubleAudioBuffer;
import com.github.auties00.smalt.audio.IntegerAudioBuffer;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.DecryptionKeys;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.matroska.MatroskaDemuxer;
import com.github.auties00.smalt.container.ts.TsDemuxer;
import com.github.auties00.smalt.container.ts.TsDemuxerOptions;
import com.github.auties00.smalt.internal.tags.MatroskaSegmentProbe;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.Region;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.image.PictureDump;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.StreamSourceOptions;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.metadata.TagEditor;
import com.github.auties00.smalt.metadata.TagReadOptions;
import com.github.auties00.smalt.metadata.TagWriteOptions;
import com.github.auties00.smalt.metadata.TrackTags;
import com.github.auties00.smalt.probe.ProbeOptions;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.VideoDecoder;
import com.github.auties00.smalt.video.VideoDecoderOptions;
import com.github.auties00.smalt.video.VideoDecoders;
import com.github.auties00.smalt.video.VideoFrame;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * The drivers the fuzz targets share: each hands an input to one family of Smalt entry points under the
 * {@link Fuzz} contract.
 */
public final class FuzzMedia {
    /** The time base of the packets the decoder drivers build: 90 kHz. */
    private static final Rational TIME_BASE = new Rational(1, 90_000);

    /** The pages of a multi-page image a driver reads. */
    private static final int MAX_PAGES = 8;

    private FuzzMedia() {
        throw new AssertionError();
    }

    /**
     * Decodes an image of one format: probes it, decodes it at full size, and then decodes it at a reduced size
     * with every high-depth and channel option, reads its animation frames and reads its pages (one of these
     * three while fuzzing, see {@link FuzzRun#sampled}). With the reduced-size decode it also decodes a region,
     * picked by the input's last bytes, of an image that decodes whole, and checks that it equals the crop of the
     * whole decode.
     *
     * <p>An input that {@link Images#detect} does not recognize as {@code format} is skipped, so the
     * target stays on the decoder it is named after.
     *
     * @param format the format of the target
     * @param data the input
     * @return the run
     */
    public static FuzzRun image(ImageFormat format, byte[] data) throws Exception {
        var run = Fuzz.start(format.name());
        var detected = run.value("detect", () -> Images.detect(MediaSource.of(data)).orElse(null));
        if (detected.isEmpty() || detected.get() != format) {
            run.skip("detected " + detected.map(Enum::name).orElse("nothing"));
            return run;
        }
        var plain = ImageDecoderOptions.builder().limits(Fuzz.LIMITS).build();
        var deep = ImageDecoderOptions.builder()
                .limits(Fuzz.LIMITS)
                .minSize(16, 16)
                .highBitDepth(true)
                .keepChannels(true)
                .convertToSrgb(true)
                .build();
        run.step("probe", () -> Images.probe(MediaSource.of(data)));
        var whole = run.value("decode", () -> Images.decode(MediaSource.of(data), plain));
        Throwing.ifPresent(whole, image -> touch(run, image.picture(), true));
        if (run.sampled(data, 0, 3)) {
            run.step("decode reduced", () -> touch(run, Images.decode(MediaSource.of(data), deep).picture(), true));
            // without the conversion to sRGB, which gives 16-bit samples, the planes keep the depth of the image
            var planes = plain.toBuilder().highBitDepth(true).build();
            run.step("decode deep", () -> touch(run, Images.decode(MediaSource.of(data), planes).picture(), false));
            Throwing.ifPresent(whole, image -> region(run, data, plain, image));
        }
        if (run.sampled(data, 1, 3)) {
            animation(run, data, plain);
        }
        if (run.sampled(data, 2, 3)) {
            pages(run, data, plain);
        }
        return run;
    }

    private static void region(FuzzRun run, byte[] data, ImageDecoderOptions plain, DecodedImage whole)
            throws Exception {
        var width = whole.sourceWidth();
        var height = whole.sourceHeight();
        if (whole.picture().width() != width || whole.picture().height() != height) {
            return;
        }
        var first = data.length > 1 ? data[data.length - 2] & 0xFF : 0;
        var second = data.length > 0 ? data[data.length - 1] & 0xFF : 0;
        var x = first * 31 % width;
        var y = second * 17 % height;
        var region = new Region(x, y, 1 + (first * 7 + second) % (width - x), 1 + (second * 5 + first) % (height - y));
        run.step("decode region", () -> {
            DecodedImage decoded;
            try {
                decoded = Images.decode(MediaSource.of(data), plain.toBuilder().region(region).build());
            } catch (MediaException exception) {
                throw new IllegalStateException("region " + region + " fails to decode where the whole image decodes",
                        exception);
            }
            var expected = PictureDump.picture(ImageOps.crop(whole.picture(), region));
            var actual = PictureDump.picture(decoded.picture());
            if (whole.format() == ImageFormat.WEBP) {
                // a lossless WebP picture without the alpha hint declares the alpha of the rows it decodes
                expected = expected.replaceAll(" alpha=\\w+", "");
                actual = actual.replaceAll(" alpha=\\w+", "");
            }
            if (!expected.equals(actual)) {
                throw new IllegalStateException("region " + region + " decodes to " + actual + ", not the crop "
                        + expected + " of the whole image");
            }
            run.output();
        });
    }

    private static void animation(FuzzRun run, byte[] data, ImageDecoderOptions plain) throws Exception {
        run.step("animation", () -> {
            try (var animation = Images.openAnimation(MediaSource.of(data), plain)) {
                var last = -1L;
                for (var index = 0; index < Fuzz.LIMITS.maxFrames(); index++) {
                    var frame = animation.read();
                    if (frame == null) {
                        break;
                    }
                    touch(run, frame.picture(), index == 0);
                    last = frame.timestampMicros();
                }
                // seeks back into the last frame and to the start, so that the seek paths see every input too
                if (last >= 0 && animation.isSeekable()) {
                    for (var target : new long[]{last, 0}) {
                        animation.seek(target);
                        var frame = animation.read();
                        if (frame != null) {
                            touch(run, frame.picture(), false);
                        }
                    }
                }
            }
        });
    }

    private static void pages(FuzzRun run, byte[] data, ImageDecoderOptions plain) throws Exception {
        run.step("pages", () -> {
            try (var pages = Images.openPages(MediaSource.of(data), plain)) {
                var count = Math.min(pages.pageCount(), MAX_PAGES);
                for (var index = 0; index < count; index++) {
                    pages.probe(index);
                    touch(run, pages.read(index).picture(), false);
                }
            }
        });
    }

    /**
     * Decodes a video stream in the {@link FuzzPackets} format.
     *
     * <p>Options bit 0 asks for high-bit-depth output. A packet the decoder rejects is skipped and decoding
     * goes on with the next one, as a player would, so the error paths leave a decoder that still obeys the
     * contract. The decoder runs on the calling thread only.
     *
     * @param codec the codec of the target
     * @param data the input
     * @return the run
     */
    public static FuzzRun video(Codec codec, byte[] data) throws Exception {
        return video(codec, codec.name(), data, null);
    }

    /**
     * Decodes a video stream in the {@link FuzzPackets} format with a decoder the target opens itself, as
     * {@link #video(Codec, byte[])} does with the registry's decoder.
     *
     * @param codec the codec of the track
     * @param name the name of the target
     * @param data the input
     * @param open opens the decoder of the track from the options byte of the header, or {@code null} for the
     *             registry's decoder
     * @return the run
     */
    public static FuzzRun video(Codec codec, String name, byte[] data, Throwing.BiFunction<VideoTrack, Integer, VideoDecoder> open)
            throws Exception {
        var run = Fuzz.start(name);
        var input = FuzzPackets.parse(data, FuzzPackets.VIDEO_FIELDS);
        var header = input.header();
        var track = VideoTrack.builder()
                .id(1)
                .codec(codec)
                .timeBase(TIME_BASE)
                .width(header.unsigned(1, 2))
                .height(header.unsigned(3, 2));
        header.config().ifPresent(track::codecConfig);
        var packets = new ArrayList<Packet>(input.packets().size());
        for (var index = 0; index < input.packets().size(); index++) {
            packets.add(packet(input.packets().get(index), index));
        }
        if (open == null) {
            decode(run, track.build(), (header.options() & 1) != 0, packets);
        } else {
            var built = track.build();
            var options = header.options();
            decode(run, run.value("open", () -> open.apply(built, options)), packets);
        }
        return run;
    }

    /**
     * The separator between the color frame and the alpha frame of a packet of {@link #videoAlpha(Codec, byte[])}.
     */
    public static final byte[] ALPHA_MARKER = "FUZZ-ALP".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    /**
     * Decodes a transparent video stream in the {@link FuzzPackets} format, as {@link #video(Codec, byte[])} does,
     * through a track that {@linkplain VideoTrack#hasAlpha() carries alpha}: each packet's payload is its color frame,
     * then {@link #ALPHA_MARKER} and its alpha frame, or only a color frame when the marker is absent.
     *
     * @param codec the codec of the target
     * @param data the input
     * @return the run
     */
    public static FuzzRun videoAlpha(Codec codec, byte[] data) throws Exception {
        var run = Fuzz.start(codec.name() + "-alpha");
        var input = FuzzPackets.parse(data, FuzzPackets.VIDEO_FIELDS);
        var header = input.header();
        var track = VideoTrack.builder().id(1).codec(codec).timeBase(TIME_BASE).width(header.unsigned(1, 2))
                .height(header.unsigned(3, 2)).alpha(true);
        header.config().ifPresent(track::codecConfig);
        var packets = new ArrayList<Packet>(input.packets().size());
        for (var index = 0; index < input.packets().size(); index++) {
            var part = input.packets().get(index);
            var payload = part.data();
            var split = indexOf(payload, ALPHA_MARKER);
            var color = split < 0 ? payload : java.util.Arrays.copyOfRange(payload, 0, split);
            var packet = packet(new FuzzPackets.Part(color, part.keyframe()), index);
            if (split >= 0) {
                packet = packet.withSideData(com.github.auties00.smalt.track.PacketSideData.builder()
                        .alphaFrame(java.util.Arrays.copyOfRange(payload, split + ALPHA_MARKER.length, payload.length))
                        .build());
            }
            packets.add(packet);
        }
        decode(run, track.build(), (header.options() & 1) != 0, packets);
        return run;
    }

    /**
     * {@return the index of the first occurrence of a pattern in data, or -1}
     *
     * @param data the data to search
     * @param pattern the pattern
     */
    private static int indexOf(byte[] data, byte[] pattern) {
        outer:
        for (var start = 0; start + pattern.length <= data.length; start++) {
            for (var index = 0; index < pattern.length; index++) {
                if (data[start + index] != pattern[index]) {
                    continue outer;
                }
            }
            return start;
        }
        return -1;
    }

    /**
     * Decodes the packets of a video track on the calling thread, as {@link #video(Codec, byte[])} does: a packet
     * the decoder rejects is skipped and decoding goes on with the next one.
     *
     * @param run the run to add the steps to
     * @param track the track, which gives the codec and its configuration
     * @param highBitDepth whether to ask for high-bit-depth output
     * @param packets the packets, in decoding order
     */
    public static void decode(FuzzRun run, VideoTrack track, boolean highBitDepth, List<Packet> packets)
            throws Exception {
        var options = VideoDecoderOptions.builder()
                .limits(Fuzz.LIMITS)
                .threads(1)
                .highBitDepth(highBitDepth)
                .build();
        decode(run, run.value("open", () -> VideoDecoders.create(track, options)), packets);
    }

    /**
     * Decodes packets with a decoder that may have failed to open: a packet the decoder rejects is skipped and
     * decoding goes on with the next one.
     *
     * @param run the run to add the steps to
     * @param decoder the decoder, empty when it could not be opened
     * @param packets the packets, in decoding order
     */
    private static void decode(FuzzRun run, Optional<? extends VideoDecoder> decoder, List<Packet> packets)
            throws Exception {
        if (decoder.isEmpty()) {
            return;
        }
        var frames = new int[1];
        Throwing.Consumer<VideoFrame> sink = frame -> touch(run, frame.picture(), frames[0]++ == 0);
        try (var opened = decoder.get()) {
            for (var index = 0; index < packets.size(); index++) {
                var packet = packets.get(index);
                run.step("packet " + index, () -> Codecs.decode(opened, packet, sink));
            }
            run.step("flush", () -> Codecs.finish(opened, sink));
        }
    }

    /**
     * Decodes an audio stream in the {@link FuzzPackets} format.
     *
     * <p>Options bit 0 asks for output at 48 kHz, bit 1 for the integrity check (which codecs without a checksum
     * ignore, so the PCM target's use of bits 1 to 7 is unaffected). Rejected packets are skipped as in
     * {@link #video(Codec, byte[])}. A codec with integer or double output decodes the stream again through it, in a
     * decoder of its own, and every packet that both decoders accept must give the blocks of the float output: the
     * same sizes, integers that fit their sample size and that the floats equal once scaled, and doubles that the
     * floats equal once rounded (a finite double beyond the float range rounding to an infinity, which the float
     * output replaces with {@code +-1}).
     *
     * @param codec the codec of the target
     * @param data the input
     * @return the run
     */
    public static FuzzRun audio(Codec codec, byte[] data) throws Exception {
        var run = Fuzz.start(codec.name());
        var input = FuzzPackets.parse(data, FuzzPackets.AUDIO_FIELDS);
        var header = input.header();
        var track = AudioTrack.builder()
                .id(1)
                .codec(codec)
                .timeBase(TIME_BASE)
                .sampleRate(header.unsigned(1, 3))
                .bitsPerSample(header.unsigned(5, 1));
        var channels = header.unsigned(4, 1);
        if (channels > 0) {
            track.layout(ChannelLayout.defaultFor(Math.min(channels, Fuzz.LIMITS.maxChannels())));
        }
        header.config().ifPresent(track::codecConfig);
        var options = AudioDecoderOptions.builder().limits(Fuzz.LIMITS).verifyIntegrity((header.options() & 2) != 0);
        if ((header.options() & 1) != 0) {
            options.preferredSampleRate(48_000);
        }
        var built = track.build();
        var decoder = run.value("open", () -> AudioDecoders.create(built, options.build()));
        if (decoder.isEmpty()) {
            return run;
        }
        var floats = new ArrayList<AudioBuffer>();
        Throwing.Consumer<AudioBuffer> sink = buffer -> {
            touch(run, buffer);
            floats.add(buffer.copy());
        };
        AudioDecoder exact = null;
        try (var opened = decoder.get()) {
            opened.sampleRate();
            opened.layout();
            if (opened.supportsIntegerOutput() || opened.supportsDoubleOutput()) {
                exact = run.value("open exact", () -> AudioDecoders.create(built, options.build())).orElse(null);
            }
            var integers = new ArrayList<IntegerAudioBuffer>();
            var doubles = new ArrayList<DoubleAudioBuffer>();
            for (var index = 0; index < input.packets().size(); index++) {
                var packet = packet(input.packets().get(index), index);
                floats.clear();
                var accepted = run.step("packet " + index, () -> Codecs.decode(opened, packet, sink));
                if (exact != null) {
                    exactPacket(run, exact, packet, index, accepted ? floats : null, integers, doubles,
                            codec == Codec.PCM_S64LE || codec == Codec.PCM_S64BE);
                }
            }
            run.step("flush", () -> Codecs.finish(opened, sink));
            if (exact != null) {
                var last = exact;
                if (last.supportsIntegerOutput()) {
                    run.step("flush integers", () -> Codecs.finishIntegers(last, block -> touch(block)));
                } else {
                    run.step("flush doubles", () -> Codecs.finishDoubles(last, block -> touch(block)));
                }
            }
        } finally {
            if (exact != null) {
                exact.close();
            }
        }
        if (run.sampled(data, 0, 2)) {
            conceal(run, input, () -> AudioDecoders.create(built, options.build()));
        }
        return run;
    }

    /**
     * Decodes the packets again with every third one lost, concealing a span derived from the packet in its place,
     * and checks that every concealment hands over the samples it reports, in consistent blocks.
     *
     * @param run the run
     * @param input the parsed input
     * @param open creates the decoder
     */
    private static void conceal(FuzzRun run, FuzzPackets input, Throwing.Supplier<AudioDecoder> open)
            throws Exception {
        var decoder = run.value("open concealing", open);
        if (decoder.isEmpty()) {
            return;
        }
        try (var opened = decoder.get()) {
            if (!opened.supportsConcealment()) {
                return;
            }
            var handed = new long[1];
            Throwing.Consumer<AudioBuffer> sink = buffer -> {
                touch(run, buffer);
                handed[0] += buffer.frames();
            };
            for (var index = 0; index <= input.packets().size(); index++) {
                var last = index == input.packets().size();
                var packet = last ? null : packet(input.packets().get(index), index);
                if (last || index % 3 == 1) {
                    var span = 1 + Math.floorMod((packet == null ? 0 : packet.size()) * 37 + index * 101, 4096);
                    run.step("conceal " + index, () -> {
                        handed[0] = 0;
                        var produced = Codecs.conceal(opened, span, sink);
                        if (produced < 0 || produced != handed[0]) {
                            throw new IllegalStateException("concealment of " + span + " samples reported " + produced
                                    + " and handed over " + handed[0]);
                        }
                    });
                } else {
                    run.step("decode " + index, () -> Codecs.decode(opened, packet, sink));
                }
            }
        }
    }

    /**
     * Decodes one packet through the integer output of a decoder, or its double output when it has no integer
     * one, and compares the blocks with the float blocks of the same packet.
     *
     * @param run the run
     * @param exact the decoder of the exact output
     * @param packet the packet
     * @param index the index of the packet, for messages
     * @param floats the float blocks of the packet, or {@code null} when the float decoder rejected it
     * @param integers scratch list of integer blocks
     * @param doubles scratch list of double blocks
     * @param sixtyFourBit whether the coded samples are 64-bit integers, which both outputs round
     */
    private static void exactPacket(FuzzRun run, AudioDecoder exact, Packet packet, int index, List<AudioBuffer> floats,
                                    List<IntegerAudioBuffer> integers, List<DoubleAudioBuffer> doubles,
                                    boolean sixtyFourBit) throws Exception {
        integers.clear();
        doubles.clear();
        boolean accepted;
        if (exact.supportsIntegerOutput()) {
            accepted = run.step("integers " + index, () -> Codecs.decodeIntegers(exact, packet, block -> integers.add(touch(block))));
        } else {
            accepted = run.step("doubles " + index, () -> Codecs.decodeDoubles(exact, packet, block -> doubles.add(touch(block))));
        }
        if (!accepted || floats == null) {
            return;
        }
        var count = exact.supportsIntegerOutput() ? integers.size() : doubles.size();
        if (count != floats.size()) {
            throw new IllegalStateException("packet " + index + ": " + count + " exact blocks for " + floats.size()
                    + " float blocks");
        }
        for (var b = 0; b < count; b++) {
            var reference = floats.get(b);
            var frames = exact.supportsIntegerOutput() ? integers.get(b).frames() : doubles.get(b).frames();
            if (frames != reference.frames()) {
                throw new IllegalStateException("packet " + index + ": an exact block of " + frames + " frames for a float"
                        + " block of " + reference.frames());
            }
            for (var c = 0; c < reference.channels(); c++) {
                var expected = reference.plane(c);
                if (exact.supportsIntegerOutput()) {
                    var block = integers.get(b);
                    var scale = Math.scalb(1.0, 1 - block.bitsPerSample());
                    for (var i = 0; i < frames; i++) {
                        if (Float.compare((float) (block.plane(c)[i] * scale), expected[i]) != 0) {
                            throw new IllegalStateException("packet " + index + ": integer " + block.plane(c)[i]
                                    + " of " + block.bitsPerSample() + " bits does not scale to the float " + expected[i]);
                        }
                    }
                } else {
                    var block = doubles.get(b);
                    for (var i = 0; i < frames; i++) {
                        var rounded = (float) block.plane(c)[i];
                        if (Float.isInfinite(rounded)) {
                            rounded = Math.copySign(1.0f, rounded);
                        }
                        if (Float.compare(rounded, expected[i]) != 0
                                && !(sixtyFourBit && roundsTwice(block.plane(c)[i], expected[i]))) {
                            throw new IllegalStateException("packet " + index + ": double " + block.plane(c)[i]
                                    + " does not round to the float " + expected[i]);
                        }
                    }
                }
            }
        }
    }

    /**
     * Returns whether a double lies halfway between a float and one of its neighbors. A sample too precise for a double
     * may round to such a double from either side, so the sample itself rounds to either float, while the double rounds
     * to the even one.
     *
     * @param value the sample rounded to a double
     * @param rounded the sample rounded to a float
     * @return {@code true} if both can be roundings of one sample
     */
    private static boolean roundsTwice(double value, float rounded) {
        return value == ((double) rounded + Math.nextUp(rounded)) / 2
                || value == ((double) rounded + Math.nextDown(rounded)) / 2;
    }

    /**
     * Checks that an integer block is consistent and its samples fit its sample size.
     *
     * @param block the block
     * @return a copy of the block
     */
    private static IntegerAudioBuffer touch(IntegerAudioBuffer block) {
        var frames = block.frames();
        var bits = block.bitsPerSample();
        if (frames < 0 || frames > block.capacity() || block.channels() != block.layout().channels()) {
            throw new IllegalStateException("integer block of " + frames + " frames, " + block.channels() + " planes");
        }
        var min = bits == 32 ? Integer.MIN_VALUE : -(1 << (bits - 1));
        var max = bits == 32 ? Integer.MAX_VALUE : (1 << (bits - 1)) - 1;
        for (var plane : block.planes()) {
            for (var i = 0; i < frames; i++) {
                if (plane[i] < min || plane[i] > max) {
                    throw new IllegalStateException("integer sample " + plane[i] + " does not fit " + bits + " bits");
                }
            }
        }
        return block.copy();
    }

    /**
     * Checks that a double block is consistent and its samples are finite.
     *
     * @param block the block
     * @return a copy of the block
     */
    private static DoubleAudioBuffer touch(DoubleAudioBuffer block) {
        var frames = block.frames();
        for (var channel = 0; channel < block.channels(); channel++) {
            var plane = block.plane(channel);
            for (var i = 0; i < frames; i++) {
                if (!Double.isFinite(plane[i])) {
                    throw new IllegalStateException("non-finite sample " + plane[i] + " at frame " + i + " of channel "
                            + channel + " in the double output");
                }
            }
        }
        return block.copy();
    }

    /** The probe window of a transport stream with low thresholds, the smallest its options accept: 64 KiB. */
    private static final int LOW_PROBE_BYTES = 1 << 16;

    /** The bytes a stream read once keeps in memory with low thresholds. */
    private static final int LOW_MEMORY_BUDGET = 1 << 16;

    /**
     * Demuxes a container of one format: reads its tracks, metadata and every packet, seeks before the first packet,
     * to the middle and to a time the input chooses, where the packets must be those of the linear read
     * ({@link PacketTrace#checkSeeks}), and reads the file again as a stream read once, which must give the same
     * packets. It also probes the file and reads its tags, and writes the tags back when the format supports it.
     *
     * <p>A transport stream longer than the smallest probe window is demuxed again with that window, and a stream
     * longer than 64 KiB is read with that much memory, so that inputs far below the default thresholds (8 MiB and
     * 16 MiB) reach the code for files longer than them.
     *
     * <p>An input that {@link Containers#detect} does not recognize as {@code format} is skipped.
     *
     * @param format the format of the target
     * @param data the input
     * @return the run
     */
    public static FuzzRun demuxer(ContainerFormat format, byte[] data) throws Exception {
        return demuxer(format, data, DecryptionKeys.none());
    }

    /**
     * Demuxes a container of one format as {@link #demuxer(ContainerFormat, byte[])} does, decrypting its protected
     * tracks with keys; with keys other than {@link DecryptionKeys#none()}, the demuxing step is the only one.
     *
     * @param format the format of the target
     * @param data the input
     * @param keys the keys that decrypt protected tracks
     * @return the run
     */
    public static FuzzRun demuxer(ContainerFormat format, byte[] data, DecryptionKeys keys) throws Exception {
        var run = Fuzz.start(format.name());
        var detected = run.value("detect", () -> Containers.detect(MediaSource.of(data)).orElse(null));
        if (detected.isEmpty() || detected.get() != format) {
            run.skip("detected " + detected.map(Enum::name).orElse("nothing"));
            return run;
        }
        var options = DemuxerOptions.builder().limits(Fuzz.FILE_LIMITS).decryptionKeys(keys).build();
        var trace = run.value("demux", () -> {
            try (var demuxer = Containers.openDemuxer(MediaSource.of(data), options)) {
                demuxer.format();
                for (var track : demuxer.tracks()) {
                    demuxer.trackMetadata(track.id());
                }
                demuxer.metadata();
                demuxer.chapters();
                demuxer.attachedPictures();
                var linear = PacketTrace.read(run, demuxer);
                linear.checkSeeks(run, demuxer, data);
                return linear;
            }
        });
        if (format == ContainerFormat.MPEG_TS && data.length > LOW_PROBE_BYTES && run.sampled(data, 0, 2)) {
            run.step("demux with a short probe", () -> {
                try (var demuxer = new TsDemuxer(MediaSource.of(data), TsDemuxerOptions.builder()
                        .limits(Fuzz.FILE_LIMITS).probeBytes(LOW_PROBE_BYTES).build())) {
                    PacketTrace.read(run, demuxer).checkSeeks(run, demuxer, data);
                }
            });
        }
        if (run.sampled(data, 1, 2)) {
            Throwing.ifPresent(trace, linear -> stream(run, data, options, linear));
        }
        if (!keys.equals(DecryptionKeys.none())) {
            // probing and tag editing read protected files without keys; the clear targets run them
            return run;
        }
        if (!run.sampled(data, 0, 2)) {
            return run;
        }
        run.step("probe", () -> Media.probe(MediaSource.of(data), ProbeOptions.builder()
                .limits(Fuzz.FILE_LIMITS)
                .attachedPictures(true)
                .readFirstFrames(true)
                .build()));
        if (TagEditor.isSupported(format)) {
            tags(run, data);
        } else {
            run.refuse("tags", "TagEditor.isSupported");
        }
        return run;
    }

    /**
     * Reads every packet of a demuxer a target opened itself, then seeks with the checks of
     * {@link #demuxer(ContainerFormat, byte[])}.
     *
     * @param run the run, which counts the packets
     * @param demuxer the demuxer, at its start
     * @param data the input
     * @param check checks each packet of the linear read
     */
    public static void linear(FuzzRun run, Demuxer demuxer, byte[] data, Consumer<Packet> check)
            throws Exception {
        var linear = PacketTrace.read(run, demuxer);
        linear.packets().forEach(check);
        linear.checkSeeks(run, demuxer, data);
    }

    /**
     * Reads a file that demuxes to its end again as a stream read once of unknown length, in one of three settings: in
     * memory, in memory with a budget of {@link #LOW_MEMORY_BUDGET} bytes, and with that budget and a spill file. Each
     * must give the packets of the file. The stream may only be refused when it is opened, because the format needs
     * bytes that have passed ({@link MediaException.Unsupported}), or when a budget without a spill file is used up.
     *
     * @param run the run to add the steps to
     * @param data the input
     * @param options the demuxer options
     * @param linear the packets of the file
     */
    private static void stream(FuzzRun run, byte[] data, DemuxerOptions options, PacketTrace linear)
            throws Exception {
        var low = StreamSourceOptions.builder().memoryBudget(LOW_MEMORY_BUDGET);
        var settings = List.of(StreamSourceOptions.memoryOnly(), low.memoryOnly(true).build(),
                low.memoryOnly(false).build());
        for (var index = 0; index < settings.size(); index++) {
            if (index > 0 && data.length <= LOW_MEMORY_BUDGET) {
                // nothing reaches the budget
                return;
            }
            if (!run.sampled(data, index, data.length <= LOW_MEMORY_BUDGET ? 1 : settings.size())) {
                continue;
            }
            var setting = settings.get(index);
            run.step("read once with " + setting.memoryBudget() + " bytes", () -> readOnce(run, data, options, setting,
                    linear));
        }
    }

    /** The parser that threw, without the reader of its bytes, which all of them share. */
    private static String place(Throwable thrown) {
        for (var frame : thrown.getStackTrace()) {
            var name = frame.getClassName().substring(frame.getClassName().lastIndexOf('.') + 1);
            if (frame.getClassName().startsWith("com.github.auties00.smalt.") && !name.equals("SourceReader")) {
                return ", in " + name + "." + frame.getMethodName();
            }
        }
        return "";
    }

    private static void readOnce(FuzzRun run, byte[] data, DemuxerOptions options, StreamSourceOptions setting,
                                 PacketTrace linear) throws Exception {
        try (var source = MediaSource.of(new ByteArrayInputStream(data), -1, setting)) {
            Demuxer opened;
            try {
                opened = Containers.openDemuxer(source, options);
            } catch (MediaException.Unsupported refused) {
                Fuzz.check("read once", refused);
                run.refuse("read once", refused.getClass().getSimpleName());
                return;
            }
            try (var demuxer = opened) {
                var listed = demuxer.tracks();
                var streamed = PacketTrace.read(run, demuxer);
                if (demuxer.format() == ContainerFormat.AMR && partAtTag(data, linear, streamed)) {
                    return;
                }
                linear.sameFrom("a stream read once", listed, streamed, demuxer.format() == ContainerFormat.MPEG_TS
                        ? track -> !FuzzTransportStreams.inFirstMap(data, track) : track -> false);
            }
        } catch (MemoryBudgetExceededException refused) {
            Fuzz.check("read once", refused);
        } catch (MediaException | EOFException exception) {
            if (linear.complete()) {
                throw new AssertionError("a file demuxes to its end and the same bytes read once do not" + place(exception),
                        exception);
            }
            throw exception;
        }
    }

    /**
     * Returns whether an AMR file and the same bytes read once differ only at a tag: a stream of unknown length ends at
     * the signature of a tag where a frame would start, and reads through a tag at the end that does not start there.
     *
     * @param data the input
     * @param file the packets of the file
     * @param stream the packets of the stream
     */
    private static boolean partAtTag(byte[] data, PacketTrace file, PacketTrace stream) {
        var fromFile = file.packets();
        var fromStream = stream.packets();
        var common = Math.min(fromFile.size(), fromStream.size());
        if (fromFile.size() == fromStream.size() || !file.complete() && !stream.complete()) {
            return false;
        }
        var bytes = new java.io.ByteArrayOutputStream();
        for (var index = 0; index < common; index++) {
            if (!Arrays.equals(fromFile.get(index).data(), fromStream.get(index).data())
                    || fromFile.get(index).pts() != fromStream.get(index).pts()) {
                return false;
            }
            bytes.writeBytes(fromFile.get(index).data());
        }
        var magic = indexOf(data, "#!AMR".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        var end = magic;
        while (end >= 0 && end < data.length && data[end] != '\n') {
            end++;
        }
        var frames = bytes.size() == 0 ? 0 : indexOf(Arrays.copyOfRange(data, Math.min(end + 1, data.length),
                data.length), bytes.toByteArray());
        if (magic < 0 || frames < 0) {
            return false;
        }
        var next = end + 1 + frames + bytes.size();
        if (fromStream.size() < fromFile.size()) {
            // a file of several channels has four bytes of header after the line
            return startsTag(data, next) || bytes.size() == 0 && startsTag(data, next + 4);
        }
        for (var at = next; at < Math.min(data.length, next + MAX_AMR_FRAME); at++) {
            if (startsTag(data, at)) {
                return true;
            }
        }
        return false;
    }

    /** The bytes of the longest AMR frame, of AMR-WB at 23.85 kb/s, in each of the six channels a file may have. */
    private static final int MAX_AMR_FRAME = 6 * 61;

    private static boolean startsTag(byte[] data, int at) {
        for (var signature : List.of("TAG", "APETAGEX", "LYRICSBEGIN", "ID3")) {
            var bytes = signature.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            if (at >= 0 && at + bytes.length <= data.length
                    && Arrays.equals(data, at, at + bytes.length, bytes, 0, bytes.length)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Demuxes a container of one format through a stream read once whose length is unknown, as a network stream
     * delivers it: reads every packet, checking that each belongs to a track the track list holds by then and that
     * the list only grows by appending, and seeks forward once, by reading, after the first packets.
     *
     * <p>An input that {@link Containers#detect} does not recognize as {@code format} is skipped.
     *
     * @param format the format of the target
     * @param data the input
     * @return the run
     */
    public static FuzzRun streamDemuxer(ContainerFormat format, byte[] data) throws Exception {
        var run = Fuzz.start(format.name() + " stream");
        var detected = run.value("detect", () -> Containers.detect(MediaSource.of(data)).orElse(null));
        if (detected.isEmpty() || detected.get() != format) {
            run.skip("detected " + detected.map(Enum::name).orElse("nothing"));
            return run;
        }
        var options = DemuxerOptions.builder().limits(Fuzz.FILE_LIMITS).build();
        // a target derived from the input, so that mutations reach seeks into every part of a stream
        var target = Integer.toUnsignedLong(Arrays.hashCode(data)) % 30_000_000L;
        run.step("stream demux", () -> {
            try (var source = MediaSource.of(new ByteArrayInputStream(data), -1, StreamSourceOptions.memoryOnly());
                 var demuxer = Containers.openDemuxer(source, options)) {
                var listed = demuxer.tracks();
                for (var count = 0; count < Fuzz.MAX_PACKETS; count++) {
                    if (count == 4) {
                        try {
                            demuxer.seek(target);
                        } catch (MediaException.Unsupported | UnsupportedOperationException refused) {
                            // a stream read once seeks only forward, and only when it is timestamped
                        }
                    }
                    var packet = demuxer.read();
                    if (packet == null) {
                        return;
                    }
                    if (!lists(listed, packet.trackId())) {
                        var grown = demuxer.tracks();
                        if (grown.size() <= listed.size() || !grown.subList(0, listed.size()).equals(listed)
                                || !lists(grown, packet.trackId())) {
                            throw new IllegalStateException("packet of track " + packet.trackId() + " outside the"
                                    + " track list, or a listed track changed: " + listed + " then " + grown);
                        }
                        listed = grown;
                        demuxer.trackMetadata(packet.trackId());
                    }
                    run.output();
                }
            }
        });
        return run;
    }

    /**
     * {@return whether a track list holds a track}
     *
     * @param tracks the list
     * @param trackId the identifier of the track
     */
    private static boolean lists(List<Track> tracks, int trackId) {
        for (var track : tracks) {
            if (track.id() == trackId) {
                return true;
            }
        }
        return false;
    }

    /**
     * Demuxes a set of linked Matroska files: the input is up to four files one after another, each starting at an
     * EBML header, and the first is demuxed with a resolver that supplies the others by the segment identifiers
     * their {@code Info} holds, so that ordered chapters and hard links reach them. The demuxer reads every packet,
     * seeks as {@link #demuxer(ContainerFormat, byte[])} does, and is closed.
     *
     * @param data the input
     * @return the run
     */
    public static FuzzRun linkedMatroska(byte[] data) throws Exception {
        var run = Fuzz.start("MATROSKA linked");
        var files = new ArrayList<byte[]>();
        var start = 0;
        for (var index = 1; index + 4 <= data.length && files.size() < 3; index++) {
            if (data[index] == 0x1A && data[index + 1] == 0x45 && (data[index + 2] & 0xFF) == 0xDF
                    && (data[index + 3] & 0xFF) == 0xA3) {
                files.add(Arrays.copyOfRange(data, start, index));
                start = index;
            }
        }
        files.add(Arrays.copyOfRange(data, start, data.length));
        var detected = run.value("detect", () -> Containers.detect(MediaSource.of(files.getFirst())).orElse(null));
        if (detected.isEmpty() || detected.get() != ContainerFormat.MATROSKA) {
            run.skip("detected " + detected.map(Enum::name).orElse("nothing"));
            return run;
        }
        DataReferenceResolver resolver = reference -> {
            for (var file : files.subList(1, files.size())) {
                var identifiers = MatroskaSegmentProbe.probe(MediaSource.of(file));
                if (identifiers == null) {
                    continue;
                }
                var wanted = switch (reference.kind()) {
                    case MATROSKA_SEGMENT -> identifiers.segmentUuid();
                    case MATROSKA_NEXT_SEGMENT -> identifiers.prevUuid();
                    default -> null;
                };
                if (reference.location().equals(wanted)) {
                    return Optional.of(MediaSource.of(file));
                }
            }
            return Optional.empty();
        };
        var options = DemuxerOptions.builder().limits(Fuzz.FILE_LIMITS).dataReferences(resolver).build();
        run.step("demux", () -> {
            try (var demuxer = new MatroskaDemuxer(MediaSource.of(files.getFirst()), options)) {
                demuxer.tracks();
                demuxer.chapterEditions();
                demuxer.isVirtualTimeline();
                PacketTrace.read(run, demuxer).checkSeeks(run, demuxer, data);
            }
        });
        return run;
    }

    /**
     * Reads the tags of a file, writes them back with a changed title, and reads the result, which must hold the title
     * and the name of the track.
     *
     * @param run the run to add the steps to
     * @param data the input
     */
    public static void tags(FuzzRun run, byte[] data) throws Exception {
        var read = run.value("read tags", () -> TagEditor.read(MediaSource.of(data),
                TagReadOptions.builder().limits(Fuzz.FILE_LIMITS).build()));
        if (read.isEmpty()) {
            return;
        }
        var builder = read.get().toBuilder().set(StandardTag.TITLE, "fuzz").set(StandardTag.TITLE_SORT, "fuzz")
                .set(StandardTag.RATING, "4");
        var renamed = read.get().tracks().isEmpty() ? null : read.get().tracks().getFirst().withName("fuzz track");
        if (renamed != null) {
            builder.track(renamed);
        }
        var edited = builder.build();
        var options = TagWriteOptions.builder().limits(Fuzz.FILE_LIMITS).build();
        var written = run.optional("write tags", () -> TagEditor.write(data, edited, options));
        // a format that stores only track tags (MPEG-TS) rejects the title, so its tracks are edited alone
        var global = written.isPresent();
        if (!global && renamed != null) {
            written = run.optional("write track tags", () -> TagEditor.write(data,
                    read.get().toBuilder().track(renamed).build(), options));
        }
        Throwing.ifPresent(written, bytes -> run.step("reread tags", () -> {
            var reread = reread(bytes);
            run.check("title read back", () -> {
                if (global && !"fuzz".equals(reread.get(StandardTag.TITLE).orElse(null))) {
                    throw new AssertionError("the written title is not read back: " + reread.get(StandardTag.TITLE));
                }
            });
            run.check("track name read back", () -> {
                if (renamed != null && !reread.track(renamed.trackId()).flatMap(TrackTags::name).equals(renamed
                        .name())) {
                    throw new AssertionError("the written track name is not read back: "
                            + reread.track(renamed.trackId()));
                }
            });
            run.output();
        }));
    }

    private static MediaTags reread(byte[] bytes) throws Exception {
        try {
            return TagEditor.read(MediaSource.of(bytes), TagReadOptions.builder().limits(Fuzz.FILE_LIMITS).build());
        } catch (MediaException | EOFException exception) {
            throw new AssertionError("the tags of a file whose tags were written do not read back", exception);
        }
    }

    /**
     * Returns an empty tag set with one title, for building tag inputs.
     *
     * @return the tags
     */
    public static MediaTags titleOnly() {
        return MediaTags.builder().set(StandardTag.TITLE, "fuzz").build();
    }

    private static Packet packet(FuzzPackets.Part part, int index) {
        var pts = index * 3000L;
        return new Packet(1, part.data(), pts, pts, 3000, part.keyframe() || index == 0);
    }

    /**
     * Checks a decoded picture: it has a size, and the samples of a picture of 9 to 15 bits are in the range of its
     * depth, which {@link Yuv16Picture} asks of whoever makes one.
     *
     * @param run the run, which counts the picture
     * @param picture the picture
     * @param convert whether to convert the picture to RGBA too, when it is small enough
     */
    public static void touch(FuzzRun run, Picture picture, boolean convert) throws MediaException.Unsupported,
            MediaException.CapacityExceeded {
        if (picture.width() <= 0 || picture.height() <= 0) {
            throw new IllegalStateException("decoded an empty picture " + picture.width() + "x" + picture.height());
        }
        picture.hasAlpha();
        picture.bitDepth();
        if (picture instanceof Yuv16Picture deep && deep.bitDepth() < 16) {
            inRange(deep, "luma", deep.y(), deep.width(), deep.height(), deep.yStride());
            if (deep.chromaFormat().hasChroma()) {
                inRange(deep, "Cb", deep.u(), deep.chromaWidth(), deep.chromaHeight(), deep.uvStride());
                inRange(deep, "Cr", deep.v(), deep.chromaWidth(), deep.chromaHeight(), deep.uvStride());
            }
            if (deep.hasAlpha()) {
                inRange(deep, "alpha", deep.alpha(), deep.width(), deep.height(), deep.alphaStride());
            }
        }
        if (convert && (long) picture.width() * picture.height() <= Fuzz.MAX_CONVERTED_PIXELS) {
            ImageOps.toRgba(picture);
        }
        run.output();
    }

    private static void inRange(Yuv16Picture picture, String name, short[] plane, int width, int height, int stride) {
        var above = -1 << picture.bitDepth();
        for (var y = 0; y < height; y++) {
            var bits = 0;
            for (var at = y * stride; at < y * stride + width; at++) {
                bits |= plane[at] & 0xFFFF;
            }
            if ((bits & above) != 0) {
                throw new IllegalStateException("row " + y + " of the " + name + " plane holds a sample above "
                        + picture.bitDepth() + " bits");
            }
        }
    }

    /**
     * Checks a decoded audio buffer: its frames fit its planes, its planes its layout, and every sample is finite.
     * The peak is not bounded, since a hostile spectrum may be loud and well formed.
     *
     * @param run the run, which counts the buffer
     * @param buffer the buffer
     */
    public static void touch(FuzzRun run, AudioBuffer buffer) {
        var frames = buffer.frames();
        if (frames < 0 || frames > buffer.capacity()) {
            throw new IllegalStateException("audio buffer holds " + frames + " of " + buffer.capacity() + " frames");
        }
        if (buffer.channels() != buffer.layout().channels()) {
            throw new IllegalStateException("audio buffer has " + buffer.planes().length + " planes for "
                    + buffer.layout().channels() + " channels");
        }
        for (var plane : buffer.planes()) {
            if (plane.length < frames) {
                throw new IllegalStateException("audio plane shorter than the frame count");
            }
            for (var i = 0; i < frames; i++) {
                if (!Float.isFinite(plane[i])) {
                    throw new IllegalStateException("decoded a non-finite sample, " + plane[i] + " at frame " + i);
                }
            }
        }
        run.output();
    }
}
