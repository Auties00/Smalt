package com.github.auties00.smalt.probe;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.internal.TrackStatistics;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.internal.codec.Ac3Configs;
import com.github.auties00.smalt.internal.codec.AudioConfigs;
import com.github.auties00.smalt.internal.codec.CodecConfigs;
import com.github.auties00.smalt.internal.codec.MpegVideoHeaders;
import com.github.auties00.smalt.internal.codec.VideoConfigs;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.tags.TagFiles;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Implements {@link com.github.auties00.smalt.Media#probe}: recognizes the file, then describes an
 * image from its headers or a container from its demuxer and the codec configuration records of
 * its tracks.
 *
 * <p>{@link ProbeOptions} registers {@link #probe(MediaSource, ProbeOptions)} and
 * {@link #probe(byte[], ProbeOptions)} with {@link com.github.auties00.smalt.internal.probe.ProbeAccess} when it is
 * initialized, so the facade outside this package reaches them without making them public API.
 */
final class Prober {
    /**
     * The largest number of packets read to find the first key frame of tracks without a
     * configuration record.
     */
    private static final int MAX_PEEKED_PACKETS = 256;

    /**
     * Prevents instantiation.
     */
    private Prober() {
        throw new AssertionError();
    }

    /**
     * Describes a media file.
     *
     * @param source the input
     * @param options the probe options
     * @return the description
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the headers are corrupt
     * @throws MediaException.Unsupported if the input is neither a recognized image nor a
     * recognized container
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    static MediaInfo probe(MediaSource source, ProbeOptions options)
            throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(options, "options");
        var size = source.size();
        var image = Images.detect(source).orElse(null);
        if (image != null) {
            return image(Input.of(source), image, size);
        }
        if (Containers.detect(source).isEmpty()) {
            throw unknown();
        }
        return container(source, size, options);
    }

    /**
     * Describes a media file in memory.
     *
     * <p>The demuxer of a container reads a {@link MediaSource}: it reads the file through the boundary of the
     * memory input, which turns the {@link IOException} that a source in memory cannot raise into an
     * {@link AssertionError}. A presentation of many files (HLS, DASH), whose demuxer reads
     * the other files itself, is refused.
     *
     * @param data the file; not copied, and not modified
     * @param options the probe options
     * @return the description
     * @throws MediaException.Malformed if the headers are corrupt or end early
     * @throws MediaException.Unsupported if the input is neither a recognized image nor a recognized container, or
     * is an HLS playlist or a DASH manifest
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    static MediaInfo probe(byte[] data, ProbeOptions options) throws MediaException, InterruptedException {
        Objects.requireNonNull(data, "data");
        Objects.requireNonNull(options, "options");
        var input = Input.of(MediaSource.of(data));
        var image = Images.detect(data).orElse(null);
        if (image != null) {
            return image(input, image, data.length);
        }
        var format = Containers.detect(data).orElseThrow(Prober::unknown);
        if (format == ContainerFormat.HLS || format == ContainerFormat.DASH) {
            throw new MediaException.Unsupported.Feature(format.shortName(), "an " + format + " presentation is "
                    + "many files, which a probe of memory does not read: probe its source instead");
        }
        return input.throughSource(source -> container(source, data.length, options));
    }

    /**
     * {@return the failure of an input that is neither a recognized image nor a recognized container}
     */
    private static MediaException.Unsupported unknown() {
        return new MediaException.Unsupported.Feature("unknown format",
                "the input is neither a recognized image nor a recognized container");
    }

    /**
     * Describes an image file from its headers.
     *
     * @param <X> the exception of a failed read
     * @param <Y> the exception of an interrupted wait
     * @param input the file
     * @param image the format recognized from its leading bytes
     * @param size the file size, or {@code -1}
     * @return the description
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the headers are corrupt
     * @throws MediaException.Unsupported if the headers use a feature the reader lacks
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private static <X extends Exception, Y extends Exception> MediaInfo image(Input<X, Y, ?> input, ImageFormat image,
                                                                              long size)
            throws X, MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded, Y {
        var header = ImageHeaders.read(input, image);
        var fields = new StreamFields(0, -1, null, header.durationMicros, -1, header.frames, Map.of(), Set.of());
        var stream = new ImageStreamInfo(fields, image, header.width, header.height, header.orientation,
                header.bitDepth, header.alpha, header.animated, header.loops);
        var bitRate = size >= 0 && header.durationMicros > 0 ? size * 8_000_000L / header.durationMicros : -1;
        return new MediaInfo(null, null, image, size, header.durationMicros, bitRate, List.of(stream), header.tags,
                List.of(), List.of());
    }

    /**
     * Describes a container file through its demuxer.
     *
     * @param source the file
     * @param size the file size, or {@code -1}
     * @param options the probe options
     * @return the description
     * @throws IOException if reading the source fails
     * @throws MediaException if the container is corrupt, unsupported or exceeds the limits
     * @throws InterruptedException if the thread is interrupted
     */
    private static MediaInfo container(MediaSource source, long size, ProbeOptions options)
            throws IOException, MediaException, InterruptedException {
        try (var demuxer = Containers.openDemuxer(source, DemuxerOptions.builder().limits(options.limits()).build())) {
            return describe(demuxer, size, options);
        }
    }

    /**
     * Describes an open container.
     *
     * @param demuxer the open demuxer of the input
     * @param size the file size, or {@code -1}
     * @param options the probe options
     * @return the description
     */
    private static MediaInfo describe(Demuxer demuxer, long size, ProbeOptions options) throws IOException,
            MediaException, InterruptedException {
        var tracks = demuxer.tracks();
        var firstFrames = options.readFirstFrames() ? firstKeyFrames(demuxer, tracks) : Map.<Integer, byte[]>of();
        var statistics = TrackStatistics.of(demuxer);
        var streams = new ArrayList<StreamInfo>(tracks.size());
        var longest = -1L;
        var earliest = Long.MAX_VALUE;
        for (var index = 0; index < tracks.size(); index++) {
            var track = tracks.get(index);
            var duration = track.duration() >= 0 ? safeMicros(track.timeBase(), track.duration()) : -1;
            var frames = statistics != null ? statistics.sampleCount().applyAsLong(track.id()) : -1;
            var bytes = statistics != null ? statistics.sampleBytes().applyAsLong(track.id()) : -1;
            var start = statistics != null ? statistics.startMicros().applyAsLong(track.id()) : 0;
            var played = duration - Math.max(0, start);
            if (played > 0) {
                earliest = Math.min(earliest, Math.max(0, start));
            }
            var bitRate = bytes >= 0 && played > 0 ? bytes * 8_000_000L / played : -1;
            var fields = new StreamFields(index, track.id(), track.language().orElse(null), duration, -1, frames,
                    TagNames.normalize(demuxer.trackMetadata(track.id())), Set.copyOf(demuxer.trackDisposition(track.id())));
            streams.add(switch (track) {
                case VideoTrack video -> {
                    longest = Math.max(longest, duration);
                    yield video(withBitRate(fields, bitRate), video, firstFrames.get(track.id()));
                }
                case AudioTrack audio -> {
                    longest = Math.max(longest, duration);
                    yield audio(withBitRate(fields, bitRate >= 0 ? bitRate : pcmBitRate(audio)), audio,
                            firstFrames.get(track.id()));
                }
                case DataTrack data -> new DataStreamInfo(withBitRate(fields, bitRate), data.codec(), data.handler().orElse(null));
            });
        }
        var duration = demuxer.durationMicros() >= 0 ? demuxer.durationMicros() : longest;
        var played = duration - (earliest == Long.MAX_VALUE ? 0 : earliest);
        var bitRate = size >= 0 && played > 0 ? size * 8_000_000L / played : -1;
        var metadata = demuxer.metadata();
        if (demuxer.format() == ContainerFormat.WAV) {
            var renamed = new LinkedHashMap<String, String>();
            metadata.forEach((key, value) -> renamed.putIfAbsent(TagFiles.riffInfoKey(key), value));
            metadata = renamed;
        }
        return new MediaInfo(demuxer.format(), demuxer.formatName(), null, size, duration, bitRate, streams,
                TagNames.normalize(metadata), demuxer.chapters(),
                options.attachedPictures() ? demuxer.attachedPictures() : List.of());
    }

    /**
     * Converts a duration to microseconds without overflowing.
     *
     * @param timeBase the unit of {@code value}
     * @param value the duration in that time base
     * @return the duration in microseconds, or {@code -1} when it does not fit
     */
    private static long safeMicros(Rational timeBase, long value) {
        try {
            return timeBase.toMicros(value);
        } catch (ArithmeticException exception) {
            return -1;
        }
    }

    /**
     * {@return a copy of shared fields with another bit rate}
     *
     * @param fields the fields to copy
     * @param bitRate the bit rate in bits per second, or {@code -1} when unknown
     */
    private static StreamFields withBitRate(StreamFields fields, long bitRate) {
        return new StreamFields(fields.index(), fields.trackId(), fields.language(), fields.durationMicros(), bitRate,
                fields.frameCount(), fields.tags(), fields.disposition());
    }

    /**
     * {@return the bit rate of uncompressed audio in bits per second, or {@code -1} for compressed
     * audio or an incomplete description}
     *
     * @param track an audio track
     */
    private static long pcmBitRate(AudioTrack track) {
        if (!track.codec().isPcm() || track.bitsPerSample() <= 0 || track.sampleRate() <= 0) {
            return -1;
        }
        var channels = track.layout().map(ChannelLayout::channels).orElse(0);
        return channels <= 0 ? -1 : (long) track.sampleRate() * channels * track.bitsPerSample();
    }

    /**
     * Reads the first packets until every video track without a usable configuration record, and
     * every AC-3 and E-AC-3 track, met its first key frame.
     *
     * @param demuxer the demuxer, at its start
     * @param tracks the tracks to look for a key frame of
     * @return the first key frame of each such track, by track identifier
     */
    private static Map<Integer, byte[]> firstKeyFrames(Demuxer demuxer, List<Track> tracks)
            throws IOException, MediaException, InterruptedException {
        var wanted = new HashMap<Integer, Codec>();
        for (var track : tracks) {
            if (track instanceof VideoTrack video && needsKeyFrame(video)
                    || track.codec() == Codec.AC3 || track.codec() == Codec.EAC3) {
                wanted.put(track.id(), track.codec());
            }
        }
        var result = new HashMap<Integer, byte[]>();
        for (var count = 0; count < MAX_PEEKED_PACKETS && result.size() < wanted.size(); count++) {
            Packet packet;
            try {
                packet = demuxer.read();
            } catch (MediaException.Malformed | EOFException exception) {
                break;
            }
            if (packet == null) {
                break;
            }
            if (wanted.containsKey(packet.trackId()) && packet.keyframe() && !result.containsKey(packet.trackId())) {
                result.put(packet.trackId(), packet.data());
            }
        }
        return result;
    }

    /**
     * Returns whether a video track lacks a configuration record that describes it.
     *
     * @param track a video track
     * @return {@code true} for VP8, ProRes, DNxHD and Motion JPEG 2000 tracks, and VP9, AV1, MPEG-1 video and
     * MPEG-2 video tracks without one
     */
    private static boolean needsKeyFrame(VideoTrack track) {
        return switch (track.codec()) {
            case VP8, PRORES, DNXHD, JPEG2000 -> true;
            case VP9, AV1, MPEG1_VIDEO, MPEG2_VIDEO -> track.codecConfig().isEmpty();
            default -> false;
        };
    }

    /**
     * Describes a video track.
     *
     * @param fields the shared fields
     * @param track the track to describe
     * @param keyFrame the first key frame, or {@code null} when none was read
     * @return the description
     */
    private static VideoStreamInfo video(StreamFields fields, VideoTrack track, byte[] keyFrame) {
        var info = VideoConfigs.describe(track.codec(), track.codecConfig().orElse(null));
        var width = track.width();
        var height = track.height();
        String profile = null;
        var level = -1;
        var bitDepth = 0;
        ChromaFormat chroma = null;
        ColorInfo color = track.color().orElse(null);
        var sar = track.sampleAspectRatio().orElse(null);
        Rational frameRate = track.frameRate().orElse(null);
        if (info != null) {
            profile = info.profile();
            level = info.level();
            bitDepth = info.bitDepth();
            chroma = info.chroma();
            if (sar == null && info.sampleAspect() != null) {
                sar = info.sampleAspect().reduce();
            }
            if (color == null) {
                color = info.color();
            }
            if (width <= 0 || height <= 0) {
                width = info.width();
                height = info.height();
            }
            if (frameRate == null) {
                frameRate = info.frameRate();
            }
        }
        if (keyFrame != null) {
            switch (track.codec()) {
                case VP8 -> {
                    if (keyFrame.length >= 10 && (keyFrame[0] & 1) == 0) {
                        profile = Integer.toString((keyFrame[0] >> 1) & 0x07);
                        bitDepth = 8;
                        chroma = ChromaFormat.YUV420;
                        if (width <= 0 || height <= 0) {
                            width = ((keyFrame[6] & 0xFF) | (keyFrame[7] & 0xFF) << 8) & 0x3FFF;
                            height = ((keyFrame[8] & 0xFF) | (keyFrame[9] & 0xFF) << 8) & 0x3FFF;
                        }
                    }
                }
                case VP9 -> {
                    var header = VideoConfigs.vp9KeyFrame(keyFrame);
                    if (header != null) {
                        profile = profile != null ? profile : "Profile " + header.profile();
                        if (color == null) {
                            var matrix = MatrixCoefficients.of(VideoConfigs.vp9Matrix(header.colorSpace()));
                            color = new ColorInfo(matrix, header.fullRange() ? ColorRange.FULL
                                    : ColorRange.LIMITED, ColorPrimaries.UNSPECIFIED, TransferCharacteristics.UNSPECIFIED);
                        }
                        bitDepth = header.bitDepth();
                        chroma = header.subsamplingX() == 1 && header.subsamplingY() == 1 ? ChromaFormat.YUV420
                                : header.subsamplingX() == 1 ? ChromaFormat.YUV422
                                : header.subsamplingY() == 1 ? ChromaFormat.YUV440 : ChromaFormat.YUV444;
                        if (width <= 0 || height <= 0) {
                            width = header.width();
                            height = header.height();
                        }
                    }
                }
                case AV1 -> {
                    var obus = av1LowOverhead(keyFrame);
                    var header = VideoConfigs.sequenceHeaderOf(obus);
                    if (header != null) {
                        var described = VideoConfigs.describe(Codec.AV1, av1Record(obus));
                        if (described != null) {
                            profile = described.profile();
                            level = described.level();
                            bitDepth = described.bitDepth();
                            chroma = described.chroma();
                            if (color == null) {
                                color = described.color();
                            }
                        }
                    }
                }
                case MPEG1_VIDEO, MPEG2_VIDEO -> {
                    var described = info != null ? null
                            : VideoConfigs.describe(track.codec(), MpegVideoHeaders.config(keyFrame));
                    if (described != null) {
                        profile = described.profile();
                        level = described.level();
                        bitDepth = described.bitDepth();
                        chroma = described.chroma();
                        if (color == null) {
                            color = described.color();
                        }
                        if (sar == null && described.sampleAspect() != null) {
                            sar = described.sampleAspect();
                        }
                        if (frameRate == null) {
                            frameRate = described.frameRate();
                        }
                        if (width <= 0 || height <= 0) {
                            width = described.width();
                            height = described.height();
                        }
                    }
                }
                default -> {
                }
            }
        }
        return new VideoStreamInfo(fields, track.codec(), profile, level, width, height, track.orientation(), frameRate,
                sar, color, bitDepth, chroma, track.interlacing().orElse(null), track.dolbyVision().orElse(null));
    }

    /**
     * {@return the {@code av1C} record of a key frame's temporal unit, or an empty array when it
     * cannot be built}
     *
     * @param keyFrame the temporal unit
     */
    private static byte[] av1Record(byte[] keyFrame) {
        var record = CodecConfigs.av1Config(keyFrame);
        return record != null ? record : new byte[0];
    }

    /**
     * Returns the OBUs of an AV1 temporal unit in the low-overhead format: the OBUs of a well-formed
     * length-delimited unit of the AV1 specification's Annex B (every size field consistent with the
     * unit's length), each given an {@code obu_size} field, or the unit itself otherwise.
     *
     * @param unit the temporal unit
     * @return the OBUs, each with an {@code obu_size} field when the unit is length-delimited
     */
    private static byte[] av1LowOverhead(byte[] unit) {
        var field = leb128(unit, 0, unit.length);
        if (field < 0 || field >>> 4 != unit.length - (field & 15)) {
            return unit;
        }
        var out = new ByteArrayOutputStream(unit.length + 16);
        var pos = (int) (field & 15);
        while (pos < unit.length) {
            field = leb128(unit, pos, unit.length);
            if (field < 0) {
                return unit;
            }
            pos += (int) (field & 15);
            if (field >>> 4 > unit.length - pos) {
                return unit;
            }
            var frameEnd = pos + (int) (field >>> 4);
            while (pos < frameEnd) {
                field = leb128(unit, pos, frameEnd);
                if (field < 0) {
                    return unit;
                }
                pos += (int) (field & 15);
                var length = (int) (field >>> 4);
                if (length == 0 || length > frameEnd - pos) {
                    return unit;
                }
                var header = unit[pos] & 0xFF;
                var headerLength = (header & 4) != 0 ? 2 : 1;
                if ((header & 2) != 0 || length < headerLength) {
                    out.write(unit, pos, length);
                } else {
                    out.write(header | 2);
                    out.write(unit, pos + 1, headerLength - 1);
                    var payload = length - headerLength;
                    do {
                        out.write((payload & 0x7F) | (payload > 0x7F ? 0x80 : 0));
                        payload >>>= 7;
                    } while (payload != 0);
                    out.write(unit, pos + headerLength, length - headerLength);
                }
                pos += length;
            }
        }
        return out.toByteArray();
    }

    /**
     * Reads a {@code leb128()} value of at most 8 bytes.
     *
     * @param data the buffer
     * @param pos the first byte of the value
     * @param end the end of the readable bytes
     * @return the value shifted left by 4 bits with the number of bytes it took in the low 4 bits, or
     * {@code -1} when it runs past {@code end} or past 8 bytes
     */
    private static long leb128(byte[] data, int pos, int end) {
        long value = 0;
        for (var i = 0; i < 8 && pos + i < end; i++) {
            var b = data[pos + i] & 0xFF;
            value |= (long) (b & 0x7F) << (7 * i);
            if ((b & 0x80) == 0) {
                return value << 4 | (i + 1);
            }
        }
        return -1;
    }

    /**
     * Describes an audio track.
     *
     * <p>The first packet of an AC-3 or E-AC-3 track supplies the layout with its dependent
     * substreams, the bit rate, the dialogue level and the Dolby Atmos signal.
     *
     * @param fields the shared fields
     * @param track the track to describe
     * @param firstFrame the first packet of an AC-3 or E-AC-3 track, or {@code null} when none was read
     * @return the description
     */
    private static AudioStreamInfo audio(StreamFields fields, AudioTrack track, byte[] firstFrame)
            throws MediaException.Unsupported.Feature {
        var config = track.codecConfig().orElse(null);
        var channels = track.layout().map(ChannelLayout::channels).orElse(0);
        var layout = track.layout().orElse(null);
        var rate = track.sampleRate();
        String profile = null;
        var dialogueLevel = 0;
        var dolby = firstFrame == null ? null : Ac3Configs.describe(firstFrame, 0, firstFrame.length);
        if (dolby != null) {
            layout = dolby.layout();
            channels = layout.channels();
            rate = rate == 0 ? dolby.sampleRate() : rate;
            dialogueLevel = dolby.dialogueLevel();
            if (dolby.objectAudio()) {
                profile = "Dolby Digital Plus + Dolby Atmos";
            }
            if (fields.bitRate() < 0) {
                fields = withBitRate(fields, dolby.bitrate());
            }
        }
        if (config != null) {
            try {
                switch (track.codec()) {
                    case AAC -> {
                        profile = aacProfile(config);
                        if (channels == 0 || rate == 0) {
                            var aac = AudioConfigs.parseAac(config);
                            channels = channels == 0 ? aac.channels() : channels;
                            rate = rate == 0 ? aac.outputRate() : rate;
                        }
                    }
                    case OPUS -> {
                        if (channels == 0) {
                            channels = AudioConfigs.parseOpusHead(config).channels();
                        }
                    }
                    default -> {
                    }
                }
            } catch (MediaException.Malformed ignored) {
                // a damaged configuration leaves the container's own description
            }
        }
        var bits = track.bitsPerSample();
        if (track.codec() == Codec.FLAC && bits <= 0 && config != null) {
            try {
                bits = AudioConfigs.parseFlac(config).bitDepth();
            } catch (MediaException.Malformed ignored) {
                // a damaged configuration leaves the bit depth unknown
            }
        }
        if (!lossless(track.codec())) {
            bits = 0;
        }
        return new AudioStreamInfo(fields, track.codec(), profile, rate, channels, layout, bits, dialogueLevel);
    }

    /**
     * {@return whether a codec stores samples at a fixed resolution: PCM, FLAC, ALAC, WavPack, Monkey's Audio, TTA,
     * Shorten, DSD and DST}
     *
     * @param codec an audio codec
     */
    private static boolean lossless(Codec codec) {
        return codec == Codec.FLAC || codec == Codec.ALAC || codec == Codec.WAVPACK || codec == Codec.APE
                || codec == Codec.TTA || codec == Codec.SHORTEN
                || codec == Codec.DST || codec.isPcm() || codec.isDsd();
    }

    /**
     * Names the profile of an {@code AudioSpecificConfig} as ffprobe does.
     *
     * @param config the {@code AudioSpecificConfig}
     * @return the profile name, or {@code null} for an unknown object type
     */
    private static String aacProfile(byte[] config) {
        if (config.length < 2) {
            return null;
        }
        var objectType = (config[0] & 0xFF) >> 3;
        if (objectType == 31) {
            objectType = 32 + (((config[0] & 0x07) << 3) | ((config[1] & 0xFF) >> 5));
        }
        var sbr = false;
        try {
            sbr = AudioConfigs.parseAac(config).sbr();
        } catch (MediaException.Malformed ignored) {
            // the object type alone names the profile
        }
        return switch (objectType) {
            case 1 -> "Main";
            case 2 -> sbr ? "HE-AAC" : "LC";
            case 3 -> "SSR";
            case 4 -> "LTP";
            case 5 -> "HE-AAC";
            case 29 -> "HE-AACv2";
            case 23 -> "LD";
            case 39 -> "ELD";
            default -> null;
        };
    }
}
