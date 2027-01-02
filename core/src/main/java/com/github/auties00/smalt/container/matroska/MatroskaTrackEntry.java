package com.github.auties00.smalt.container.matroska;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.container.DecryptionKeys;
import com.github.auties00.smalt.container.internal.RiffCodecs;
import com.github.auties00.smalt.container.internal.DvTags;
import com.github.auties00.smalt.container.internal.AdpcmBlocks;
import com.github.auties00.smalt.container.internal.BitmapTrackConfigs;
import com.github.auties00.smalt.container.internal.Languages;
import com.github.auties00.smalt.container.internal.RawVideoTags;
import com.github.auties00.smalt.container.internal.SphericalBoxes;
import com.github.auties00.smalt.container.internal.WaveFormat;
import com.github.auties00.smalt.image.ChromaSiting;
import com.github.auties00.smalt.image.Chromaticity;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorPrimaries;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.ContentLightLevel;
import com.github.auties00.smalt.image.MasteringDisplay;
import com.github.auties00.smalt.image.MatrixCoefficients;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.internal.cenc.CencCipher;
import com.github.auties00.smalt.internal.cenc.CencScheme;
import com.github.auties00.smalt.internal.codec.VorbisBlocks;
import com.github.auties00.smalt.internal.codec.Atrac9Configs;
import com.github.auties00.smalt.internal.codec.AudioConfigs;
import com.github.auties00.smalt.internal.codec.CodecConfigs;
import com.github.auties00.smalt.internal.codec.DolbyVisionConfigs;
import com.github.auties00.smalt.internal.codec.IntermediateFrames;
import com.github.auties00.smalt.internal.codec.Jp2Frames;
import com.github.auties00.smalt.internal.codec.JxsConfigs;
import com.github.auties00.smalt.internal.header.OpusHeader;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.nal.NalRecords;
import com.github.auties00.smalt.internal.tags.EbmlIds;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.DolbyVision;
import com.github.auties00.smalt.track.Interlacing;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.SphericalVideo;
import com.github.auties00.smalt.track.StereoMode;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;
import com.github.auties00.smalt.track.VideoCrop;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.RawVideoFormat;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Holds one parsed {@code TrackEntry} and maps its {@code CodecID} to a {@link Track}, per the
 * Matroska codec specification (RFC 9559 and the Matroska codec mappings registry).
 *
 * <p>Codec configurations follow {@link Track#codecConfig()}: {@code CodecPrivate} is passed
 * through for H.264 ({@code avcC}), HEVC ({@code hvcC}), VVC ({@code vvcC}, without the full box header some
 * writers keep), AV1 ({@code av1C}), MPEG-4 Part 2, AAC,
 * Opus ({@code OpusHead}), Vorbis (Xiph-laced headers) and FLAC ({@code fLaC} and metadata
 * blocks); legacy {@code A_AAC/MPEG2/...} and {@code A_AAC/MPEG4/...} identifiers, and an
 * {@code A_AAC} track without {@code CodecPrivate}, get an {@code AudioSpecificConfig} synthesized
 * from the object type in the identifier and the declared rates and channels. VP8 and VP9 carry no
 * configuration (their bitstreams are self-describing). Tracks stored through the
 * {@code V_MS/VFW/FOURCC} and {@code A_MS/ACM} compatibility identifiers are mapped from their
 * {@code BITMAPINFOHEADER} and {@code WAVEFORMATEX} structures, and those of {@code V_QUICKTIME} from the sample
 * entry type of their QuickTime image description; a JPEG XS ({@code jxsm}) entry gives its {@code jpvi} and
 * {@code jxpl} boxes as the configuration, and their frame rate and field order when the track declares none, as does
 * a {@code V_MS/VFW/FOURCC} track of FourCC {@code jxsm} whose extra bytes hold that entry (as ffmpeg copies one).
 */
final class MatroskaTrackEntry {
    /**
     * The signal byte bit of an encrypted WebM frame.
     */
    private static final int SIGNAL_ENCRYPTED = 1;

    /**
     * The signal byte bit of a partitioned WebM frame.
     */
    private static final int SIGNAL_PARTITIONED = 2;

    /**
     * The size of the initialization vector of an encrypted WebM frame.
     */
    private static final int IV_SIZE = 8;

    /**
     * The largest number of planes, and of joined tracks, read from a {@code TrackOperation}.
     */
    private static final int MAX_OPERATION_TRACKS = 64;

    /**
     * The nanosecond time base in which Matroska expresses {@code DefaultDuration},
     * {@code CodecDelay}, {@code DiscardPadding} and the {@code DURATION} tag.
     */
    static final Rational NANOSECONDS = new Rational(1, 1_000_000_000);

    /**
     * The {@code TrackType} of a video track.
     */
    private static final int TYPE_VIDEO = 1;

    /**
     * The size of a visual sample entry up to its child boxes: the box header, the sample entry fields and the
     * visual fields of ISO/IEC 14496-12 clause 12.1.3.
     */
    private static final int VISUAL_SAMPLE_ENTRY = 86;

    /**
     * The size of a {@code BITMAPINFOHEADER} without its extra bytes.
     */
    private static final int BITMAP_INFO_HEADER = 40;

    /**
     * The {@code TrackType} of an audio track.
     */
    private static final int TYPE_AUDIO = 2;

    /**
     * The track number blocks refer to.
     */
    long number;

    /**
     * The track's unique identifier, which tags refer to.
     */
    long uid;

    /**
     * The {@code TrackType}.
     */
    long type;

    /**
     * The {@code CodecID}.
     */
    String codecId = "";

    /**
     * The {@code CodecPrivate}, or {@code null}.
     */
    byte[] codecPrivate;

    /**
     * The {@code DefaultDuration} in nanoseconds, or {@code 0}.
     */
    long defaultDuration;

    /**
     * The {@code CodecDelay} in nanoseconds.
     */
    long codecDelay;

    /**
     * The {@code Name} of the track, or {@code null}.
     */
    String name;

    /**
     * The {@code Language}, {@code eng} unless declared.
     */
    String language = "eng";

    /**
     * The {@code LanguageBCP47}, which overrides {@link #language}, or {@code null}.
     */
    String languageBcp47;

    /**
     * Whether the track is usable ({@code FlagEnabled}, set unless declared otherwise).
     */
    boolean enabled = true;

    /**
     * The dispositions of the flag elements: {@code FlagDefault} (set unless declared otherwise),
     * {@code FlagForced}, {@code FlagHearingImpaired}, {@code FlagVisualImpaired},
     * {@code FlagTextDescriptions}, {@code FlagOriginal} and {@code FlagCommentary}.
     */
    final Set<TrackDisposition> disposition = EnumSet.of(TrackDisposition.DEFAULT);

    /**
     * The {@code PixelWidth}.
     */
    long pixelWidth;

    /**
     * The {@code ColourSpace} FourCC of an uncompressed video track, or {@code null}.
     */
    byte[] colourSpace;

    /**
     * The {@code PixelHeight}.
     */
    long pixelHeight;

    /**
     * The {@code PixelCropTop}, {@code PixelCropBottom}, {@code PixelCropLeft} and
     * {@code PixelCropRight}, in that order.
     */
    final long[] pixelCrop = new long[4];

    /**
     * The {@code DisplayWidth}, or {@code 0} when absent.
     */
    long displayWidth;

    /**
     * The {@code DisplayHeight}, or {@code 0} when absent.
     */
    long displayHeight;

    /**
     * The {@code DisplayUnit}: 0 pixels, 1 centimeters, 2 inches, 3 display aspect ratio, 4 unknown.
     */
    long displayUnit;

    /**
     * The {@code FlagInterlaced}: 0 undetermined, 1 interlaced, 2 progressive.
     */
    long flagInterlaced;

    /**
     * The {@code FieldOrder}, 2 (undetermined) unless declared.
     */
    long fieldOrder = 2;

    /**
     * The color description of the {@code Color} element, or {@code null}.
     */
    ColorInfo color;

    /**
     * The display orientation of the {@code Projection} pose of a rectangular projection.
     */
    Orientation orientation = Orientation.NORMAL;

    /**
     * The spherical projection of a {@code Projection} of another type, or {@code null}.
     */
    SphericalVideo spherical;

    /**
     * The {@code StereoMode}, or {@code null} when absent or unknown.
     */
    StereoMode stereoMode;

    /**
     * The {@code AlphaMode}, 0 unless declared.
     */
    long alphaMode;

    /**
     * The Dolby Vision configuration of the first {@code BlockAdditionMapping} of a Dolby Vision type, or
     * {@code null}.
     */
    DolbyVision dolbyVision;

    /**
     * The {@code SamplingFrequency} in hertz.
     */
    double samplingFrequency = 8000;

    /**
     * The {@code OutputSamplingFrequency} in hertz, or {@code 0} when absent.
     */
    double outputSamplingFrequency;

    /**
     * The {@code Channels}.
     */
    long channels = 1;

    /**
     * The {@code BitDepth}, or {@code 0}.
     */
    long bitDepth;

    /**
     * The content encodings, in the order they must be undone.
     */
    List<ContentEncoding> encodings = List.of();

    /**
     * The {@code TrackPlaneType} of each plane of the {@code TrackCombinePlanes} of the track's
     * {@code TrackOperation}, in file order.
     */
    final List<MatroskaTrackOperation.PlaneType> planeTypes = new ArrayList<>();

    /**
     * The {@code TrackPlaneUID} of each entry of {@link #planeTypes}.
     */
    final List<Long> planeUids = new ArrayList<>();

    /**
     * The {@code TrackJoinUID} elements of the track's {@code TrackOperation}, in file order.
     */
    final List<Long> joinUids = new ArrayList<>();

    /**
     * The keys that decrypt the frames of an encrypted track.
     */
    DecryptionKeys keys = DecryptionKeys.none();

    /**
     * The cipher of an encrypted track, created from {@link #keys} on its first frame.
     */
    private CencCipher cipher;

    /**
     * The track duration from a {@code DURATION} tag, in nanoseconds, or {@code -1}.
     */
    long taggedDuration = -1;

    /**
     * The mapped codec, set by {@link #toTrack(Rational, double, MediaLimits)}.
     */
    Codec codec = Codec.DATA;

    /**
     * The block size of an IMA or Microsoft ADPCM track, whose frames the demuxer splits into blocks, or 0; set by
     * {@link #toTrack(Rational, double, MediaLimits)}.
     */
    int adpcmBlockBytes;

    /**
     * The block sizes {@link #vorbisBlocks()} read, or {@code null}.
     */
    private VorbisBlocks vorbisBlocks;

    private boolean vorbisRead;

    /**
     * Whether the blocks of a Vorbis track are stamped with the end of the sound their packet completes.
     */
    boolean stampsEnds;

    /**
     * Where the demuxer keeps what it needs of the track's last Vorbis packet, or -1 before the first.
     */
    int vorbisSlot = -1;

    /**
     * The latest end of a packet read so far in {@link #timeBase} units, or the start of one of unknown duration, or
     * {@code -1}.
     */
    long readEnd = -1;

    /**
     * How long the packet of {@link #readEnd} lasts when it does not tell: the step between the two packets before its
     * end, else 0.
     */
    long readSlack;

    /**
     * The start of the last packet read, or {@code -1}.
     */
    private long readStart = -1;

    /**
     * The code size of an IMA ADPCM track whose frames the demuxer splits into blocks, 4 for Microsoft ADPCM, or 0;
     * set by {@link #toTrack(Rational, double, MediaLimits)}.
     */
    int adpcmCodeSize;

    /**
     * The time base of the track's packets, set by {@link #toTrack(Rational, double, MediaLimits)}:
     * the sample period of an audio track (48 kHz for Opus), so that durations and
     * {@code DiscardPadding} trims are sample-exact, and the segment time base otherwise.
     */
    Rational timeBase;

    /**
     * Records the value of a flag element.
     *
     * @param value the disposition the flag names
     * @param flag the element value, nonzero when set
     */
    private void flag(TrackDisposition value, long flag) {
        if (flag != 0) {
            disposition.add(value);
        } else {
            disposition.remove(value);
        }
    }

    /**
     * Parses a {@code TrackEntry} element.
     *
     * @param entry the element data
     * @param limits the limits bounding the codec private data after decompression
     * @return the entry
     * @throws MediaException.Malformed if a child element is corrupt
     * @throws MediaException.Unsupported.Feature if the track is encrypted or uses an unsupported compression
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     */
    static MatroskaTrackEntry parse(EbmlCursor entry, MediaLimits limits) throws MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        var track = new MatroskaTrackEntry();
        while (entry.hasMore()) {
            var element = entry.next();
            var body = element.payload();
            switch ((int) element.id()) {
                case EbmlIds.TRACK_NUMBER -> track.number = body.unsigned();
                case EbmlIds.TRACK_UID -> track.uid = body.unsigned();
                case EbmlIds.TRACK_TYPE -> track.type = body.unsigned();
                case EbmlIds.CODEC_ID -> track.codecId = body.string();
                case EbmlIds.CODEC_PRIVATE -> track.codecPrivate = body.bytes();
                case EbmlIds.DEFAULT_DURATION -> track.defaultDuration = body.unsigned();
                case EbmlIds.CODEC_DELAY -> track.codecDelay = body.unsigned();
                case EbmlIds.LANGUAGE -> track.language = body.string();
                case EbmlIds.LANGUAGE_BCP47 -> track.languageBcp47 = body.string();
                case EbmlIds.FLAG_ENABLED -> track.enabled = body.unsigned() != 0;
                case EbmlIds.NAME -> track.name = body.string();
                case EbmlIds.FLAG_DEFAULT -> track.flag(TrackDisposition.DEFAULT, body.unsigned());
                case EbmlIds.FLAG_FORCED -> track.flag(TrackDisposition.FORCED, body.unsigned());
                case EbmlIds.FLAG_HEARING_IMPAIRED -> track.flag(TrackDisposition.HEARING_IMPAIRED, body.unsigned());
                case EbmlIds.FLAG_VISUAL_IMPAIRED -> track.flag(TrackDisposition.VISUAL_IMPAIRED, body.unsigned());
                case EbmlIds.FLAG_TEXT_DESCRIPTIONS -> track.flag(TrackDisposition.DESCRIPTIONS, body.unsigned());
                case EbmlIds.FLAG_ORIGINAL -> track.flag(TrackDisposition.ORIGINAL, body.unsigned());
                case EbmlIds.FLAG_COMMENTARY -> track.flag(TrackDisposition.COMMENTARY, body.unsigned());
                case EbmlIds.VIDEO -> track.parseVideo(body);
                case EbmlIds.AUDIO -> track.parseAudio(body);
                case EbmlIds.CONTENT_ENCODINGS -> track.parseEncodings(body);
                case EbmlIds.BLOCK_ADDITION_MAPPING -> track.parseMapping(body);
                case EbmlIds.TRACK_OPERATION -> track.parseOperation(body);
                default -> {
                }
            }
        }
        if (track.codecPrivate != null) {
            for (var encoding : track.encodings) {
                if (encoding.appliesToPrivate() && encoding.decompresses()) {
                    track.codecPrivate = encoding.decode(track.codecPrivate, 0, track.codecPrivate.length, limits);
                }
            }
        }
        return track;
    }

    /**
     * Parses a {@code BlockAdditionMapping} element: one of type {@code dvcC}, {@code dvvC} or {@code dvwC} holds a
     * Dolby Vision configuration record in its {@code BlockAddIDExtraData}; the other mappings describe block
     * additions this demuxer reads by their {@code BlockAddID}.
     *
     * @param mapping the element data
     */
    private void parseMapping(EbmlCursor mapping) throws MediaException.Malformed {
        var type = 0L;
        byte[] extra = null;
        while (mapping.hasMore()) {
            var element = mapping.next();
            switch ((int) element.id()) {
                case EbmlIds.BLOCK_ADD_ID_TYPE -> type = element.payload().unsigned();
                case EbmlIds.BLOCK_ADD_ID_EXTRA_DATA -> extra = element.payload().bytes();
                default -> {
                }
            }
        }
        if (dolbyVision == null && DolbyVisionConfigs.isConfigType(type) && extra != null) {
            dolbyVision = DolbyVisionConfigs.parseRecord(extra);
        }
    }

    /**
     * Parses a {@code Video} element.
     *
     * @param video the element data
     */
    private void parseVideo(EbmlCursor video) throws MediaException.Malformed {
        while (video.hasMore()) {
            var element = video.next();
            var body = element.payload();
            switch ((int) element.id()) {
                case EbmlIds.PIXEL_WIDTH -> pixelWidth = body.unsigned();
                case EbmlIds.PIXEL_HEIGHT -> pixelHeight = body.unsigned();
                case EbmlIds.PIXEL_CROP_TOP -> pixelCrop[0] = body.unsigned();
                case EbmlIds.PIXEL_CROP_BOTTOM -> pixelCrop[1] = body.unsigned();
                case EbmlIds.PIXEL_CROP_LEFT -> pixelCrop[2] = body.unsigned();
                case EbmlIds.PIXEL_CROP_RIGHT -> pixelCrop[3] = body.unsigned();
                case EbmlIds.DISPLAY_WIDTH -> displayWidth = body.unsigned();
                case EbmlIds.DISPLAY_HEIGHT -> displayHeight = body.unsigned();
                case EbmlIds.DISPLAY_UNIT -> displayUnit = body.unsigned();
                case EbmlIds.FLAG_INTERLACED -> flagInterlaced = body.unsigned();
                case EbmlIds.FIELD_ORDER -> fieldOrder = body.unsigned();
                case EbmlIds.COLOUR_SPACE -> colourSpace = body.bytes();
                case EbmlIds.COLOR -> color = parseColor(body);
                case EbmlIds.PROJECTION -> parseProjection(body);
                case EbmlIds.STEREO_MODE -> {
                    var mode = body.unsigned();
                    stereoMode = mode >= 0 && mode <= 14 ? StereoMode.ofCode(mode) : null;
                }
                case EbmlIds.ALPHA_MODE -> alphaMode = body.unsigned();
                default -> {
                }
            }
        }
    }

    /**
     * Parses a {@code Projection} element: the pose of a rectangular projection becomes the orientation, and the
     * other projections, with their private data and pose, the spherical projection. A missing private data reads
     * as zero bytes, except for a mesh projection; a projection whose private data or pose is invalid is ignored.
     *
     * @param projection the element data
     */
    private void parseProjection(EbmlCursor projection) throws MediaException.Malformed {
        var type = 0L;
        byte[] payload = null;
        var yaw = 0.0;
        var pitch = 0.0;
        var roll = 0.0;
        while (projection.hasMore()) {
            var child = projection.next();
            var body = child.payload();
            switch ((int) child.id()) {
                case EbmlIds.PROJECTION_TYPE -> type = body.unsigned();
                case EbmlIds.PROJECTION_PRIVATE -> payload = body.bytes();
                case EbmlIds.PROJECTION_POSE_YAW -> yaw = body.floating();
                case EbmlIds.PROJECTION_POSE_PITCH -> pitch = body.floating();
                case EbmlIds.PROJECTION_POSE_ROLL -> roll = body.floating();
                default -> {
                }
            }
        }
        if (type == 0) {
            // RFC 9559 5.1.4.1.32.4 to 5.1.4.1.32.6: on a rectangular projection a yaw of 180 degrees mirrors left to
            // right and a pitch of 180 degrees top to bottom; the yaw applies before the roll, which is
            // counter-clockwise where the orientation is clockwise. Any other pose is not a 2D transform.
            if (pitch == 0 && (yaw == 0 || Math.abs(yaw) == 180) && Double.isFinite(roll)) {
                orientation = Orientation.ofRotation((int) Math.round(-roll), yaw != 0);
            } else if (yaw == 0 && roll == 0 && Math.abs(pitch) == 180) {
                orientation = Orientation.FLIP_VERTICAL;
            }
            return;
        }
        if (payload == null && type != SphericalBoxes.MESH) {
            // Spherical Video V2 reads a missing ProjectionPrivate as 20 zero bytes: a full equirectangular
            // projection, or a cubemap of the default layout without padding
            payload = new byte[20];
        }
        var shape = payload == null ? null : SphericalBoxes.parse(type, payload, 0, payload.length);
        spherical = SphericalBoxes.spherical(shape, yaw, pitch, roll, "");
    }

    /**
     * Returns the sample aspect ratio the display size declares (RFC 9559 section 5.1.4.1.28.12 to
     * 5.1.4.1.28.14): the display size divided by the pixel size after the {@code PixelCrop}
     * elements, whatever the unit of a known {@code DisplayUnit}.
     *
     * @return the ratio in lowest terms, or {@code null} when neither display dimension is declared, the unit is
     * unknown, a dimension is zero or the crop leaves no picture
     */
    Rational sampleAspect() {
        if ((displayWidth == 0 && displayHeight == 0) || displayUnit > 3) {
            return null;
        }
        var width = pixelWidth - pixelCrop[2] - pixelCrop[3];
        var height = pixelHeight - pixelCrop[0] - pixelCrop[1];
        if (pixelWidth <= 0 || pixelHeight <= 0 || width <= 0 || height <= 0 || width > pixelWidth
                || height > pixelHeight) {
            return null;
        }
        var shownWidth = displayWidth != 0 ? displayWidth : displayUnit == 0 ? width : 0;
        var shownHeight = displayHeight != 0 ? displayHeight : displayUnit == 0 ? height : 0;
        if (shownWidth <= 0 || shownHeight <= 0) {
            return null;
        }
        var numerator = BigInteger.valueOf(shownWidth).multiply(BigInteger.valueOf(height));
        var denominator = BigInteger.valueOf(shownHeight).multiply(BigInteger.valueOf(width));
        var gcd = numerator.gcd(denominator);
        numerator = numerator.divide(gcd);
        denominator = denominator.divide(gcd);
        if (numerator.bitLength() > 63 || denominator.bitLength() > 63) {
            return null;
        }
        return new Rational(numerator.longValue(), denominator.longValue());
    }

    /**
     * Returns the crop the {@code PixelCropTop}, {@code PixelCropBottom}, {@code PixelCropLeft} and
     * {@code PixelCropRight} elements declare (RFC 9559 section 5.1.4.1.28.4 to 5.1.4.1.28.7).
     *
     * @param width the coded width the track declares, or {@code 0}
     * @param height the coded height the track declares, or {@code 0}
     * @return the crop, or {@code null} when every element is zero, an amount does not fit an {@code int}, or the
     * crop leaves nothing of a declared picture
     */
    VideoCrop crop(int width, int height) {
        if (pixelCrop[0] == 0 && pixelCrop[1] == 0 && pixelCrop[2] == 0 && pixelCrop[3] == 0) {
            return null;
        }
        for (var amount : pixelCrop) {
            if (amount < 0 || amount > Integer.MAX_VALUE) {
                return null;
            }
        }
        var crop = new VideoCrop((int) pixelCrop[0], (int) pixelCrop[1], (int) pixelCrop[2], (int) pixelCrop[3]);
        return width > 0 && height > 0 && !crop.fits(width, height) ? null : crop;
    }

    /**
     * Returns the scan {@code FlagInterlaced} and {@code FieldOrder} declare.
     *
     * @return the scan, or {@code null} when {@code FlagInterlaced} is undetermined or unknown
     */
    Interlacing interlacing() {
        if (flagInterlaced == 2) {
            return Interlacing.PROGRESSIVE;
        }
        if (flagInterlaced != 1) {
            return null;
        }
        return fieldOrder == 0 ? Interlacing.INTERLACED : Interlacing.ofCode(fieldOrder);
    }

    /**
     * Parses a {@code Color} element.
     *
     * <p>Besides the color description, the chroma siting ({@code ChromaSitingHorz} and
     * {@code ChromaSitingVert}), the content light level ({@code MaxCLL} and {@code MaxFALL}) and
     * the mastering display ({@code MasteringMetadata}) are read; a light level or mastering
     * display whose values are out of range is ignored.
     *
     * @param color the element data
     * @return the color description
     */
    private static ColorInfo parseColor(EbmlCursor color) throws MediaException.Malformed {
        var matrix = 2L;
        var range = 0L;
        var transfer = 2L;
        var primaries = 2L;
        var sitingHorizontal = 0L;
        var sitingVertical = 0L;
        var maxCll = -1L;
        var maxFall = -1L;
        MasteringDisplay mastering = null;
        while (color.hasMore()) {
            var element = color.next();
            var body = element.payload();
            switch ((int) element.id()) {
                case EbmlIds.MATRIX_COEFFICIENTS -> matrix = body.unsigned();
                case EbmlIds.RANGE -> range = body.unsigned();
                case EbmlIds.TRANSFER_CHARACTERISTICS -> transfer = body.unsigned();
                case EbmlIds.PRIMARIES -> primaries = body.unsigned();
                case EbmlIds.CHROMA_SITING_HORZ -> sitingHorizontal = body.unsigned();
                case EbmlIds.CHROMA_SITING_VERT -> sitingVertical = body.unsigned();
                case EbmlIds.MAX_CLL -> maxCll = body.unsigned();
                case EbmlIds.MAX_FALL -> maxFall = body.unsigned();
                case EbmlIds.MASTERING_METADATA -> mastering = parseMastering(body);
                default -> {
                }
            }
        }
        var info = new ColorInfo(MatrixCoefficients.of((int) Math.min(matrix, 255)), range == 2 ? ColorRange.FULL : ColorRange.LIMITED,
                ColorPrimaries.of((int) Math.min(primaries, 255)), TransferCharacteristics.of((int) Math.min(transfer, 255)))
                .withChromaSiting(siting(sitingHorizontal, sitingVertical))
                .withMasteringDisplay(mastering);
        if (maxCll >= 0 && maxCll <= 0xFFFF && maxFall >= 0 && maxFall <= 0xFFFF) {
            info = info.withContentLightLevel(new ContentLightLevel((int) maxCll, (int) maxFall));
        }
        return info;
    }

    /**
     * Returns the chroma siting of the {@code ChromaSitingHorz} and {@code ChromaSitingVert}
     * values, each 0 for unspecified, 1 for co-sited with the left or top luma sample, and 2 for
     * half-way.
     *
     * @param horizontal the horizontal siting
     * @param vertical the vertical siting
     * @return the siting, {@link ChromaSiting#UNSPECIFIED} when either is unspecified or unknown
     */
    private static ChromaSiting siting(long horizontal, long vertical) {
        if (horizontal == 1 && vertical == 1) {
            return ChromaSiting.TOP_LEFT;
        }
        if (horizontal == 1 && vertical == 2) {
            return ChromaSiting.LEFT;
        }
        if (horizontal == 2 && vertical == 1) {
            return ChromaSiting.TOP;
        }
        if (horizontal == 2 && vertical == 2) {
            return ChromaSiting.CENTER;
        }
        return ChromaSiting.UNSPECIFIED;
    }

    /**
     * Parses a {@code MasteringMetadata} element.
     *
     * @param metadata the element data
     * @return the mastering display, or {@code null} when an element is missing, malformed or out of range
     */
    private static MasteringDisplay parseMastering(EbmlCursor metadata) throws MediaException.Malformed {
        var values = new double[10];
        Arrays.fill(values, Double.NaN);
        while (metadata.hasMore()) {
            var element = metadata.next();
            var index = switch ((int) element.id()) {
                case EbmlIds.PRIMARY_R_CHROMATICITY_X -> 0;
                case EbmlIds.PRIMARY_R_CHROMATICITY_Y -> 1;
                case EbmlIds.PRIMARY_G_CHROMATICITY_X -> 2;
                case EbmlIds.PRIMARY_G_CHROMATICITY_Y -> 3;
                case EbmlIds.PRIMARY_B_CHROMATICITY_X -> 4;
                case EbmlIds.PRIMARY_B_CHROMATICITY_Y -> 5;
                case EbmlIds.WHITE_POINT_CHROMATICITY_X -> 6;
                case EbmlIds.WHITE_POINT_CHROMATICITY_Y -> 7;
                case EbmlIds.LUMINANCE_MAX -> 8;
                case EbmlIds.LUMINANCE_MIN -> 9;
                default -> -1;
            };
            if (index >= 0) {
                try {
                    values[index] = element.payload().floating();
                } catch (MediaException.Malformed exception) {
                    return null;
                }
            }
        }
        try {
            return new MasteringDisplay(new Chromaticity(values[0], values[1]), new Chromaticity(values[2], values[3]),
                    new Chromaticity(values[4], values[5]), new Chromaticity(values[6], values[7]), values[8], values[9]);
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    /**
     * Parses an {@code Audio} element.
     *
     * @param audio the element data
     */
    private void parseAudio(EbmlCursor audio) throws MediaException.Malformed {
        while (audio.hasMore()) {
            var element = audio.next();
            var body = element.payload();
            switch ((int) element.id()) {
                case EbmlIds.SAMPLING_FREQUENCY -> samplingFrequency = body.floating();
                case EbmlIds.OUTPUT_SAMPLING_FREQUENCY -> outputSamplingFrequency = body.floating();
                case EbmlIds.CHANNELS -> channels = body.unsigned();
                case EbmlIds.BIT_DEPTH -> bitDepth = body.unsigned();
                default -> {
                }
            }
        }
    }

    /**
     * Parses a {@code TrackOperation} element: the planes of its {@code TrackCombinePlanes} whose
     * {@code TrackPlaneUID} is not zero and whose {@code TrackPlaneType} RFC 9559 defines, and the non-zero
     * {@code TrackJoinUID} elements of its {@code TrackJoinBlocks}, at most {@value #MAX_OPERATION_TRACKS} of each.
     *
     * @param operation the element data
     */
    private void parseOperation(EbmlCursor operation) throws MediaException.Malformed {
        while (operation.hasMore()) {
            var element = operation.next();
            var body = element.payload();
            if (element.id() == EbmlIds.TRACK_COMBINE_PLANES) {
                while (body.hasMore()) {
                    var plane = body.next();
                    if (plane.id() != EbmlIds.TRACK_PLANE || planeUids.size() >= MAX_OPERATION_TRACKS) {
                        continue;
                    }
                    var uid = 0L;
                    var type = -1L;
                    var fields = plane.payload();
                    while (fields.hasMore()) {
                        var field = fields.next();
                        if (field.id() == EbmlIds.TRACK_PLANE_UID) {
                            uid = field.payload().unsigned();
                        } else if (field.id() == EbmlIds.TRACK_PLANE_TYPE) {
                            type = field.payload().unsigned();
                        }
                    }
                    var planeType = MatroskaTrackOperation.PlaneType.of(type);
                    if (uid != 0 && planeType != null) {
                        planeUids.add(uid);
                        planeTypes.add(planeType);
                    }
                }
            } else if (element.id() == EbmlIds.TRACK_JOIN_BLOCKS) {
                while (body.hasMore()) {
                    var join = body.next();
                    if (join.id() == EbmlIds.TRACK_JOIN_UID && joinUids.size() < MAX_OPERATION_TRACKS) {
                        var uid = join.payload().unsigned();
                        if (uid != 0) {
                            joinUids.add(uid);
                        }
                    }
                }
            }
        }
    }

    /**
     * Returns the {@code TrackOperation} of the track, its UIDs resolved to the track numbers of the segment.
     *
     * @param numbers the track number of each {@code TrackUID} of the segment
     * @return the operation, or {@code null} when the track has none or it names no track of the segment
     */
    MatroskaTrackOperation operation(Map<Long, Long> numbers) {
        var planes = new ArrayList<MatroskaTrackOperation.Plane>();
        for (var index = 0; index < planeUids.size(); index++) {
            var number = numbers.get(planeUids.get(index));
            if (number != null && number <= Integer.MAX_VALUE) {
                planes.add(new MatroskaTrackOperation.Plane(number.intValue(), planeTypes.get(index)));
            }
        }
        var joined = new ArrayList<Integer>();
        for (var uid : joinUids) {
            var number = numbers.get(uid);
            if (number != null && number <= Integer.MAX_VALUE) {
                joined.add(number.intValue());
            }
        }
        return planes.isEmpty() && joined.isEmpty() ? null : new MatroskaTrackOperation(planes, joined);
    }

    /**
     * Parses a {@code ContentEncodings} element.
     *
     * @param encodings the element data
     */
    private void parseEncodings(EbmlCursor encodings)
            throws MediaException.Malformed, MediaException.Unsupported.Feature {
        var result = new ArrayList<ContentEncoding>();
        while (encodings.hasMore()) {
            var element = encodings.next();
            if (element.id() == EbmlIds.CONTENT_ENCODING && result.size() < 8) {
                result.add(ContentEncoding.parse(element.payload()));
            }
        }
        result.sort(Comparator.comparingLong(ContentEncoding::order).reversed());
        this.encodings = List.copyOf(result);
    }

    /**
     * {@return whether frames of this track need decoding before use: a content encoding applies to frames}
     */
    boolean encodesFrames() {
        for (var encoding : encodings) {
            if (encoding.appliesToFrames()) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@return the block sizes of a Vorbis track, or {@code null} when its headers do not tell them}
     */
    VorbisBlocks vorbisBlocks() {
        if (!vorbisRead) {
            vorbisRead = true;
            vorbisBlocks = VorbisBlocks.of(codecPrivate);
        }
        return vorbisBlocks;
    }

    /**
     * Undoes the content encodings of one frame.
     *
     * @param data the stored bytes
     * @param offset the index of the first stored byte
     * @param length the number of stored bytes
     * @param limits the limits bounding decoded sizes
     * @return the frame
     */
    byte[] decodeFrame(byte[] data, int offset, int length, MediaLimits limits) throws MediaException.Malformed,
            MediaException.MissingKey, MediaException.LimitExceeded {
        var result = Arrays.copyOfRange(data, offset, offset + length);
        for (var encoding : encodings) {
            if (encoding.encrypts()) {
                result = decrypt(result, encoding);
            } else if (encoding.appliesToFrames()) {
                result = encoding.decode(result, 0, result.length, limits);
            }
        }
        return result;
    }

    /**
     * Returns whether a content encoding of the track encrypts its frames.
     *
     * @return {@code true} for a WebM encrypted track
     */
    boolean encrypted() {
        return encryptionKeyId() != null;
    }

    /**
     * {@return the {@code ContentEncKeyID} of the first encryption of the track, or {@code null} when the track is
     * not encrypted}
     */
    byte[] encryptionKeyId() {
        for (var encoding : encodings) {
            if (encoding.encrypts()) {
                return encoding.keyId();
            }
        }
        return null;
    }

    /**
     * Decrypts one frame of the WebM encryption format: a signal byte whose bit 0 marks an encrypted frame and bit 1
     * a partitioned one, then for an encrypted frame an 8-byte initialization vector and, when partitioned, a
     * partition count and that many 32-bit big-endian partition offsets, then the frame. The partitions alternate
     * clear and encrypted bytes, starting with clear ones, and the encrypted ones are one AES-CTR stream whose
     * counter block is the initialization vector followed by a 64-bit block counter starting at zero.
     *
     * @param frame the stored frame
     * @param encoding the encryption
     * @return the clear frame
     * @throws MediaException.Malformed if the frame is truncated or its partitions are out of order
     * @throws MediaException.MissingKey if the keys do not know the frame's key
     */
    private byte[] decrypt(byte[] frame, ContentEncoding encoding) throws MediaException.Malformed,
            MediaException.MissingKey {
        if (frame.length == 0) {
            throw new MediaException.Malformed("an encrypted track holds an empty frame");
        }
        var signal = frame[0] & 0xFF;
        if ((signal & ~(SIGNAL_ENCRYPTED | SIGNAL_PARTITIONED)) != 0) {
            throw new MediaException.Malformed("encrypted frame signal byte 0x" + Integer.toHexString(signal));
        }
        if ((signal & SIGNAL_ENCRYPTED) == 0) {
            return Arrays.copyOfRange(frame, 1, frame.length);
        }
        var position = 1 + IV_SIZE;
        int[] subsamples = null;
        var pairs = 0;
        if ((signal & SIGNAL_PARTITIONED) != 0) {
            if (frame.length < position + 1) {
                throw new MediaException.Malformed("encrypted frame of " + frame.length + " bytes");
            }
            var count = frame[position] & 0xFF;
            var header = position + 1 + 4 * count;
            if (frame.length < header) {
                throw new MediaException.Malformed("encrypted frame of " + frame.length + " bytes declares " + count
                        + " partitions");
            }
            var size = frame.length - header;
            pairs = count / 2 + 1;
            subsamples = new int[pairs * 2];
            var previous = 0L;
            for (var partition = 0; partition <= count; partition++) {
                var end = partition < count ? readU32(frame, position + 1 + 4 * partition) : size;
                if (end < previous || end > size) {
                    throw new MediaException.Malformed("encrypted frame partition offset " + end + " out of order");
                }
                subsamples[partition] = (int) (end - previous);
                previous = end;
            }
            position = header;
        } else if (frame.length < position) {
            throw new MediaException.Malformed("encrypted frame of " + frame.length + " bytes");
        }
        var data = Arrays.copyOfRange(frame, position, frame.length);
        cipher(encoding).decrypt(CencScheme.CENC, data, 0, data.length, frame, 1, IV_SIZE, subsamples, 0, pairs, 0, 0);
        return data;
    }

    /**
     * Returns the cipher of an encryption, asking the keys for it the first time.
     *
     * @param encoding the encryption
     * @return the cipher
     * @throws IllegalStateException if the key the keys return is not 16 bytes long
     * @throws MediaException.MissingKey if the keys do not know the key
     */
    private CencCipher cipher(ContentEncoding encoding) throws MediaException.MissingKey {
        if (cipher == null) {
            var key = keys.find(encoding.keyId().clone()).orElseThrow(() -> new MediaException.MissingKey(
                    encoding.keyId(), "no decryption key for key ID " + HexFormat.of().formatHex(encoding.keyId())));
            if (key.length != 16) {
                throw new IllegalStateException("the decryption keys returned a key of " + key.length
                        + " bytes, not 16, for key ID " + HexFormat.of().formatHex(encoding.keyId()));
            }
            cipher = new CencCipher(key);
        }
        return cipher;
    }

    private static long readU32(byte[] data, int position) {
        return ((data[position] & 0xFFL) << 24) | ((data[position + 1] & 0xFF) << 16)
                | ((data[position + 2] & 0xFF) << 8) | (data[position + 3] & 0xFF);
    }

    /**
     * {@return the output sampling rate in hertz: the output rate when declared, otherwise the
     * sampling frequency, rounded}
     */
    int sampleRate() {
        var rate = outputSamplingFrequency > 0 ? outputSamplingFrequency : samplingFrequency;
        return rate > 0 && rate < Integer.MAX_VALUE ? (int) Math.round(rate) : 0;
    }

    /**
     * Builds the public description of the track and sets {@link #codec} and {@link #timeBase}.
     *
     * @param segmentBase the segment time base, from the {@code TimestampScale}
     * @param segmentDuration the segment {@code Duration} in segment time base units, or a non-positive value when
     * absent
     * @param limits the limits bounding dimensions and channel counts
     * @return the track
     */
    Track toTrack(Rational segmentBase, double segmentDuration, MediaLimits limits) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        var id = (int) number;
        var code = languageBcp47 != null ? Languages.bibliographicCode(languageBcp47) : language;
        var lang = code.isEmpty() || code.equals("und") ? Optional.<String>empty() : Optional.of(code);
        var tag = Languages.declaredTag(languageBcp47, lang.orElse("und"));
        timeBase = segmentBase;
        if (type == TYPE_VIDEO || codecId.startsWith("V_")) {
            byte[] config = codecPrivate;
            codec = switch (codecId) {
                case "V_MPEG4/ISO/AVC" -> Codec.H264;
                case "V_MPEGH/ISO/HEVC" -> Codec.HEVC;
                case "V_MPEGI/ISO/VVC" -> Codec.VVC;
                case "V_VP8" -> Codec.VP8;
                case "V_VP9" -> Codec.VP9;
                case "V_AV1" -> Codec.AV1;
                case "V_MPEG4/ISO/SP", "V_MPEG4/ISO/ASP", "V_MPEG4/ISO/AP" -> Codec.MPEG4_PART2;
                case "V_MPEG1" -> Codec.MPEG1_VIDEO;
                case "V_MPEG2" -> Codec.MPEG2_VIDEO;
                case "V_MJPEG" -> Codec.MJPEG;
                case "V_JPEG2000" -> Codec.JPEG2000;
                case "V_PRORES" -> Codec.PRORES;
                case "V_THEORA" -> Codec.THEORA;
                case "V_FFV1" -> Codec.FFV1;
                case "V_REAL/RV10" -> Codec.RV10;
                case "V_REAL/RV20" -> Codec.RV20;
                case "V_REAL/RV30" -> Codec.RV30;
                case "V_REAL/RV40" -> Codec.RV40;
                case "V_MS/VFW/FOURCC" -> videoFromBitmapInfo();
                case "V_QUICKTIME" -> videoFromImageDescription();
                case "V_UNCOMPRESSED" -> colourSpace != null && RawVideoTags.fourCc(colourSpace, 0) != null
                        ? Codec.RAW_VIDEO : Codec.UNKNOWN_VIDEO;
                default -> Codec.UNKNOWN_VIDEO;
            };
            if (codecId.equals("V_MS/VFW/FOURCC") && codec == Codec.UNKNOWN_VIDEO
                    && RawVideoTags.bitmap(codecPrivate) != null) {
                codec = Codec.RAW_VIDEO;
            }
            if (codec == Codec.VP8 || codec == Codec.VP9) {
                config = null;
            } else if (codecId.equals("V_QUICKTIME")) {
                config = codec == Codec.PRORES || codec == Codec.HAP ? Arrays.copyOfRange(codecPrivate, 4, 8)
                        : codec == Codec.DNXHD ? dnxhdConfig(codecPrivate)
                        : codec == Codec.QTRLE ? qtrleConfig(codecPrivate)
                        : codec == Codec.VVC ? vvcFromImageDescription()
                        : codec == Codec.JPEG_XS ? jpegXsBoxes(VISUAL_SAMPLE_ENTRY) : null;
            } else if (codecId.equals("V_MS/VFW/FOURCC")) {
                config = RiffCodecs.configuredByBitmapInfo(codec) ? codecPrivate.clone()
                        : codec == Codec.DNXHD || codec == Codec.HAP ? hapOrDnxhdFourCc(codec, codecPrivate)
                        : codec == Codec.DV || codec == Codec.PNG || codec == Codec.TIFF || codec == Codec.CFHD
                        || codec == Codec.NOTCHLC ? null
                        : codec == Codec.JPEG_XS ? (isJxsmDescription(BITMAP_INFO_HEADER)
                        ? jpegXsBoxes(BITMAP_INFO_HEADER + VISUAL_SAMPLE_ENTRY) : null)
                        : codecPrivate != null && codecPrivate.length > 40 ? Arrays.copyOfRange(codecPrivate, 40, codecPrivate.length) : null;
            }
            if (codec == Codec.VVC && config != null) {
                config = NalRecords.withoutVvcBoxHeader(config);
            }
            if (codec == Codec.JPEG2000 && !Jp2Frames.isHeader(config)) {
                config = null;
            }
            if (codec == Codec.RAW_VIDEO) {
                var raw = codecId.equals("V_UNCOMPRESSED") ? RawVideoTags.fourCc(colourSpace, 0)
                        : codecId.equals("V_QUICKTIME") ? rawFromImageDescription()
                        : RawVideoTags.bitmap(codecPrivate);
                config = raw.toCodecConfig();
            }
            var width = (int) Math.min(pixelWidth, Integer.MAX_VALUE);
            var height = (int) Math.min(pixelHeight, Integer.MAX_VALUE);
            if (width > 0 && height > 0) {
                LimitChecks.checkPicture(limits, width, height);
            }
            var frameRate = defaultDuration > 0 ? Optional.of(new Rational(1_000_000_000L, defaultDuration).reduce()) : Optional.<Rational>empty();
            var jxs = codec == Codec.JPEG_XS ? JxsConfigs.parseConfig(config) : null;
            if (frameRate.isEmpty() && jxs != null) {
                frameRate = Optional.ofNullable(jxs.frameRate());
            }
            var builder = VideoTrack.builder().id(id).codec(codec).timeBase(timeBase)
                    .duration(duration(segmentBase, segmentDuration)).durationStated(true)
                    .codecConfig(config)
                    .language(lang.orElse(null))
                    .languageTag(tag)
                    .width(width)
                    .height(height)
                    .frameRate(frameRate.orElse(null))
                    .color(color)
                    .orientation(orientation);
            var aspect = sampleAspect();
            if (aspect != null) {
                builder.sampleAspectRatio(aspect);
            }
            var crop = crop(width, height);
            if (crop != null) {
                builder.crop(crop);
            }
            var scan = interlacing();
            if (scan == null && jxs != null) {
                scan = jxs.interlacing();
            }
            if (scan != null) {
                builder.interlacing(scan);
            }
            if (spherical != null) {
                builder.spherical(spherical);
            }
            if (stereoMode != null) {
                builder.stereoMode(stereoMode);
            }
            if (dolbyVision != null && (codec == Codec.HEVC || codec == Codec.H264 || codec == Codec.AV1)) {
                builder.dolbyVision(dolbyVision);
            }
            // FFV1 codes its transparency plane in band, whatever AlphaMode a writer declares
            return builder.alpha(alphaMode == 1 && codec != Codec.FFV1).build();
        }
        if (type == TYPE_AUDIO || codecId.startsWith("A_")) {
            var config = codecPrivate;
            var bits = (int) Math.min(bitDepth, 64);
            codec = switch (codecId) {
                case "A_AAC" -> Codec.AAC;
                case "A_OPUS" -> Codec.OPUS;
                case "A_VORBIS" -> Codec.VORBIS;
                case "A_FLAC" -> Codec.FLAC;
                case "A_MPEG/L3" -> Codec.MP3;
                case "A_MPEG/L2", "A_MPEG/L1" -> Codec.MP2;
                case "A_PCM/INT/LIT" -> integerPcm(bits, true);
                case "A_PCM/INT/BIG" -> integerPcm(bits, false);
                case "A_PCM/FLOAT/IEEE" -> bits == 64 ? Codec.PCM_F64LE : bits == 32 ? Codec.PCM_F32LE : Codec.UNKNOWN_AUDIO;
                case "A_AC3", "A_AC3/BSID9", "A_AC3/BSID10" -> Codec.AC3;
                case "A_EAC3" -> Codec.EAC3;
                case "A_DTS", "A_DTS/EXPRESS", "A_DTS/LOSSLESS" -> Codec.DTS;
                case "A_TRUEHD" -> Codec.TRUEHD;
                case "A_ALAC" -> Codec.ALAC;
                case "A_WAVPACK4" -> Codec.WAVPACK;
                case "A_AMR/NB" -> Codec.AMR_NB;
                case "A_AMR/WB" -> Codec.AMR_WB;
                case "A_ATRAC/AT1" -> Codec.ATRAC1;
                case "A_MLP" -> Codec.MLP;
                case "A_TTA1" -> Codec.TTA;
                // mkvmerge names RealAudio 1.0 after its RealMedia FourCC lpcJ rather than as the registry's 14_4
                case "A_REAL/14_4", "A_REAL/LPCJ" -> Codec.RA_144;
                case "A_REAL/28_8" -> Codec.RA_288;
                case "A_REAL/COOK" -> Codec.COOK;
                case "A_REAL/SIPR" -> Codec.SIPR;
                case "A_REAL/ATRC" -> Codec.ATRAC3;
                case "A_REAL/RALF" -> Codec.RALF;
                case "A_MS/ACM" -> audioFromWaveFormat();
                default -> codecId.startsWith("A_AAC/") ? Codec.AAC : Codec.UNKNOWN_AUDIO;
            };
            var codeSize = 0;
            if (AdpcmBlocks.supports(codec)) {
                var wave = WaveFormat.parse(codecPrivate, codecPrivate.length);
                codeSize = AdpcmBlocks.codeSize(codec, wave);
                if (codeSize < 0) {
                    codec = Codec.UNKNOWN_AUDIO;
                } else if (AdpcmBlocks.hasBlocks(codec)) {
                    adpcmBlockBytes = wave.blockAlign();
                    adpcmCodeSize = codeSize;
                }
            }
            if (codec == Codec.AAC && (config == null || config.length < 2 || codecId.startsWith("A_AAC/"))) {
                config = synthesizeAudioSpecificConfig();
            } else if (codec == Codec.ALAC && config != null) {
                config = AudioConfigs.alacConfig(config);
            } else if (codecId.equals("A_MS/ACM")) {
                var extra = codec == Codec.AAC ? WaveFormat.parse(codecPrivate, codecPrivate.length).extra() : null;
                config = extra != null && extra.length > 0 ? extra : null;
                if (codec == Codec.AAC && config == null) {
                    config = synthesizeAudioSpecificConfig();
                }
                if (codec == Codec.ADPCM_MS) {
                    config = WaveFormat.msAdpcmConfig(WaveFormat.parse(codecPrivate, codecPrivate.length)
                            .extra());
                }
                if (codec == Codec.ATRAC9) {
                    config = WaveFormat.atrac9Config(WaveFormat.parse(codecPrivate, codecPrivate.length)
                            .extra());
                    if (config == null) {
                        codec = Codec.UNKNOWN_AUDIO;
                    }
                }
                if (WaveFormat.isStructureConfigured(codec)) {
                    config = WaveFormat.waveFormatConfig(codecPrivate, codecPrivate.length);
                }
            }
            if (bits == 0) {
                bits = codec.pcmBitsPerSample().orElse(0);
            }
            var amr = codec == Codec.AMR_NB || codec == Codec.AMR_WB;
            // the ATRAC9 configuration word, not the track's elements, gives the rate and channels the decoder outputs
            var atrac9 = codec == Codec.ATRAC9 ? Atrac9Configs.parse(config) : null;
            var channelCount = amr ? 1
                    : atrac9 != null ? atrac9.channels() : (int) Math.min(channels, Integer.MAX_VALUE);
            LimitChecks.checkChannels(limits, channelCount);
            var sampleRate = codec == Codec.AMR_WB ? 16_000 : codec == Codec.AMR_NB ? 8_000
                    : atrac9 != null ? atrac9.sampleRate() : sampleRate();
            var skip = codec == Codec.OPUS || sampleRate == 0 ? 0 : NANOSECONDS.rescale(codecDelay,
                    Rational.timeBaseOf(sampleRate));
            var packetRate = codec == Codec.OPUS ? 48_000 : sampleRate;
            if (packetRate > 0) {
                timeBase = Rational.timeBaseOf(packetRate);
            }
            return AudioTrack.builder().id(id).codec(codec).timeBase(timeBase)
                    .duration(duration(segmentBase, segmentDuration)).durationStated(true)
                    .codecConfig(config)
                    .language(lang.orElse(null))
                    .languageTag(tag)
                    .sampleRate(sampleRate)
                    .layout(audioLayout(codec, config, channelCount))
                    .bitsPerSample(codec.isPcm() || codec == Codec.WAVPACK || codec == Codec.TTA ? bits
                            : AdpcmBlocks.supports(codec) ? codeSize : 0)
                    .skipSamples(Math.max(skip, 0))
                    .timestampPrecision(precision(segmentBase))
                    .build();
        }
        codec = switch (codecId) {
            case "S_TEXT/UTF8", "S_TEXT/ASCII" -> Codec.SUBRIP;
            case "S_TEXT/ASS", "S_TEXT/SSA", "S_ASS", "S_SSA" -> Codec.ASS;
            case "S_TEXT/WEBVTT" -> Codec.WEBVTT;
            case "S_HDMV/PGS" -> Codec.PGS;
            case "S_DVBSUB" -> Codec.DVB_SUBTITLE;
            case "S_VOBSUB" -> Codec.DVD_SUBTITLE;
            case "S_HDMV/TEXTST" -> Codec.HDMV_TEXT_SUBTITLE;
            case "S_KATE" -> Codec.KATE;
            case "S_TEXT/USF" -> Codec.USF;
            case "S_IMAGE/BMP" -> Codec.BMP_SUBTITLE;
            default -> codecId.startsWith("D_WEBVTT") ? Codec.WEBVTT : Codec.DATA;
        };
        var config = switch (codec) {
            case PGS, BMP_SUBTITLE -> null;
            case DVB_SUBTITLE -> BitmapTrackConfigs.dvbFromMatroska(codecPrivate, lang.orElse(null));
            default -> codecPrivate;
        };
        return DataTrack.builder().id(id).codec(codec).timeBase(timeBase).duration(duration(segmentBase, segmentDuration)).durationStated(true)
                .codecConfig(config)
                .language(lang.orElse(null))
                .languageTag(tag)
                .handler(codecId)
                .build();
    }

    /**
     * Returns the layout of an audio track: the ambisonic layout of an Opus identification header of mapping
     * family 2 or 3, the Furse-Malham layout of an {@code A_MS/ACM} codec private of the Ambisonic B-format
     * sub-format, otherwise the default layout of the channel count.
     *
     * @param codec the coding format of the track
     * @param config the codec configuration, or {@code null}
     * @param channels the channel count of the track entry
     * @return the layout
     */
    private ChannelLayout audioLayout(Codec codec, byte[] config, int channels) throws MediaException.Malformed {
        if (codec == Codec.OPUS && config != null && config.length > OpusHeader.BASE_SIZE
                && (config[9] & 0xFF) == channels) {
            var ambisonic = OpusHeader.ambisonicLayout(channels, config[18] & 0xFF);
            if (ambisonic != null) {
                return ambisonic;
            }
        }
        if (codecId.equals("A_MS/ACM") && codecPrivate != null && codecPrivate.length >= 16) {
            var format = WaveFormat.parse(codecPrivate, codecPrivate.length);
            if (format.subFormat() == WaveFormat.SubFormat.AMBISONIC && format.channels() == channels) {
                return format.layout();
            }
        }
        return ChannelLayout.defaultFor(channels);
    }

    /**
     * Returns the precision of the block timestamps of an audio track: the segment's tick, but never finer than the
     * millisecond that common writers round times to whatever tick the segment declares.
     *
     * @param segmentBase the duration of a segment tick
     * @return the precision
     */
    private static Rational precision(Rational segmentBase) {
        return segmentBase.toMicros(1) > 1000 ? segmentBase : new Rational(1, 1000);
    }

    /**
     * Returns the duration of the track in {@link #timeBase} units: the {@code DURATION} tag when
     * present, otherwise the segment {@code Duration}.
     *
     * @param segmentBase the segment time base
     * @param segmentDuration the segment {@code Duration} in segment time base units, or a non-positive value when
     * absent
     * @return the duration, or {@code -1} when neither is declared
     */
    private long duration(Rational segmentBase, double segmentDuration) {
        if (taggedDuration >= 0) {
            return NANOSECONDS.rescale(taggedDuration, timeBase);
        }
        if (segmentDuration <= 0) {
            return -1;
        }
        return Math.round(segmentDuration * segmentBase.numerator() * timeBase.denominator()
                / ((double) segmentBase.denominator() * timeBase.numerator()));
    }

    /**
     * Notes when a packet read lasts, to learn where the track ends.
     *
     * @param start the packet's time
     * @param duration its duration, or not positive when unknown
     */
    void read(long start, long duration) {
        if (start + Math.max(0, duration) >= readEnd) {
            readEnd = start + Math.max(0, duration);
            readSlack = duration > 0 || readStart < 0 ? 0 : Math.max(0, start - readStart);
        }
        readStart = start;
    }

    /**
     * Returns whether blocks of this track may be stored out of presentation order, so that their
     * decoding timestamps cannot be taken from the block timestamps.
     *
     * @return {@code true} for H.264, HEVC, VVC, MPEG-4 Part 2, MPEG-1 video, MPEG-2 video and unidentified video
     */
    boolean reorders() {
        return codec == Codec.H264 || codec == Codec.HEVC || codec == Codec.VVC || codec == Codec.MPEG4_PART2 || codec == Codec.MPEG1_VIDEO
                || codec == Codec.MPEG2_VIDEO || codec == Codec.UNKNOWN_VIDEO;
    }

    /**
     * Returns the integer PCM codec for a sample size.
     *
     * @param bits the sample size
     * @param littleEndian whether samples are little-endian
     * @return the codec
     */
    private static Codec integerPcm(int bits, boolean littleEndian) {
        return switch (bits) {
            case 8 -> Codec.PCM_U8;
            case 16 -> littleEndian ? Codec.PCM_S16LE : Codec.PCM_S16BE;
            case 24 -> littleEndian ? Codec.PCM_S24LE : Codec.PCM_S24BE;
            case 32 -> littleEndian ? Codec.PCM_S32LE : Codec.PCM_S32BE;
            case 64 -> littleEndian ? Codec.PCM_S64LE : Codec.PCM_S64BE;
            default -> Codec.UNKNOWN_AUDIO;
        };
    }

    /**
     * Maps the compression code of a {@code BITMAPINFOHEADER} codec private.
     *
     * @return the codec
     */
    private Codec videoFromBitmapInfo() {
        if (codecPrivate == null || codecPrivate.length < 40) {
            return Codec.UNKNOWN_VIDEO;
        }
        var fourCc = new String(codecPrivate, 16, 4, java.nio.charset.StandardCharsets.ISO_8859_1).toUpperCase(java.util.Locale.ROOT);
        if (DvTags.riff(fourCc)) {
            return Codec.DV;
        }
        return switch (fourCc) {
            case "H264", "X264", "AVC1", "DAVC" -> Codec.H264;
            case "HEVC", "H265", "HVC1" -> Codec.HEVC;
            case "XVID", "DIVX", "DX50", "FMP4", "MP4V" -> Codec.MPEG4_PART2;
            case "MJPG", "AVRN", "LJPG", "JPGL", "AVDJ", "DMB1" -> Codec.MJPEG;
            case "MJ2C", "MJP2", "LJ2C", "LJ2K", "IPJ2", "AVJ2" -> Codec.JPEG2000;
            case "H263", "S263" -> Codec.H263;
            case "FLV1" -> Codec.FLV1;
            case "VP80" -> Codec.VP8;
            case "VP90" -> Codec.VP9;
            case "AV01" -> Codec.AV1;
            case "WMV3", "WVC1", "WMVA" -> Codec.VC1;
            case "AVDN", "AVDH" -> Codec.DNXHD;
            case "FFV1" -> Codec.FFV1;
            case "MPNG", "PNG1", "PNG " -> Codec.PNG;
            case "TIFF" -> Codec.TIFF;
            case "CFHD" -> Codec.CFHD;
            case "HAP1", "HAP5", "HAPY", "HAPM", "HAPA", "HAP7", "HAPH" -> Codec.HAP;
            case "JXSM" -> Codec.JPEG_XS;
            case "ICOD" -> Codec.AIC;
            case "PXLT" -> Codec.PIXLET;
            case "NLC1" -> Codec.NOTCHLC;
            default -> RiffCodecs.legacyVideo(fourCc);
        };
    }

    /**
     * Returns the configuration of a DNxHD track from a QuickTime image description codec private:
     * the sample entry type followed by the Avid extensions after the 86 fixed bytes.
     *
     * @param description the image description, at least 8 bytes
     * @return the configuration
     */
    private static byte[] dnxhdConfig(byte[] description) {
        var extensions = description.length > 86
                ? CodecConfigs.avidExtensions(description, 86, description.length) : new byte[0];
        var config = Arrays.copyOfRange(description, 4, 8 + extensions.length);
        System.arraycopy(extensions, 0, config, 4, extensions.length);
        return config;
    }

    /**
     * Returns the configuration of a DNxHD or HAP track from a {@code BITMAPINFOHEADER} codec private: its
     * compression FourCC, with the case of the HAP sample entry types for HAP.
     *
     * @param codec {@link Codec#DNXHD} or {@link Codec#HAP}
     * @param header the codec private, at least 40 bytes
     * @return the configuration
     */
    private static byte[] hapOrDnxhdFourCc(Codec codec, byte[] header) {
        var fourCc = Arrays.copyOfRange(header, 16, 20);
        if (codec == Codec.HAP) {
            fourCc[0] = 'H';
            fourCc[1] = 'a';
            fourCc[2] = 'p';
            if (fourCc[3] >= 'a' && fourCc[3] <= 'z') {
                fourCc[3] = (byte) (fourCc[3] - 'a' + 'A');
            }
        }
        return fourCc;
    }

    /**
     * Returns the configuration of a QuickTime Animation track from a QuickTime image description codec private:
     * its depth and, when the color table identifier is 0, the color table after the 86 fixed bytes.
     *
     * @param description the image description, at least 8 bytes
     * @return the configuration
     */
    private static byte[] qtrleConfig(byte[] description) {
        if (description.length < 86) {
            return IntermediateFrames.qtrleConfig(24, null);
        }
        var depth = (description[82] & 0xFF) << 8 | description[83] & 0xFF;
        var tableId = (short) ((description[84] & 0xFF) << 8 | description[85] & 0xFF);
        var indexed = depth == 1 || depth == 2 || depth == 4 || depth == 8;
        byte[] table = null;
        if (tableId == 0 && indexed && description.length >= 94) {
            var entries = ((description[92] & 0xFF) << 8 | description[93] & 0xFF) + 1;
            var end = 94 + 8L * entries;
            if (entries <= 256 && end <= description.length) {
                table = Arrays.copyOfRange(description, 86, (int) end);
            }
        }
        return IntermediateFrames.qtrleConfig(depth, table);
    }

    /**
     * Maps the sample entry type of a QuickTime image description codec private
     * ({@code V_QUICKTIME}): ProRes, DNxHD, Motion JPEG 2000, VVC, PNG, TIFF, GIF, QuickTime Animation, CineForm,
     * HAP, JPEG XS, Apple Intermediate Codec, Apple Pixlet, NotchLC and the uncompressed entries of
     * {@link #rawFromImageDescription()}.
     *
     * @return the codec
     */
    private Codec videoFromImageDescription() {
        if (codecPrivate == null || codecPrivate.length < 8) {
            return Codec.UNKNOWN_VIDEO;
        }
        var type = new String(codecPrivate, 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
        if (DvTags.quickTime(type)) {
            return Codec.DV;
        }
        return switch (type) {
            case "apco", "apcs", "apcn", "apch", "ap4h", "ap4x" -> Codec.PRORES;
            case "AVdn", "AVdh" -> Codec.DNXHD;
            case "mjp2" -> Codec.JPEG2000;
            case "vvc1", "vvi1" -> Codec.VVC;
            case "png " -> Codec.PNG;
            case "tiff" -> Codec.TIFF;
            case "gif " -> Codec.GIF;
            case "rle " -> Codec.QTRLE;
            case "CFHD" -> Codec.CFHD;
            case "Hap1", "Hap5", "HapY", "HapM", "HapA", "Hap7", "HapH" -> Codec.HAP;
            case "jxsm" -> Codec.JPEG_XS;
            case "icod" -> Codec.AIC;
            case "pxlt" -> Codec.PIXLET;
            case "nclc" -> Codec.NOTCHLC;
            default -> rawFromImageDescription() != null ? Codec.RAW_VIDEO : Codec.UNKNOWN_VIDEO;
        };
    }

    /**
     * Maps a QuickTime image description codec private ({@code V_QUICKTIME}) of an uncompressed sample entry other
     * than {@code raw } ({@code v210}, {@code AVrp}, {@code b48r} and the others {@link RawVideoTags#sampleEntry}
     * reads), as ffmpeg stores the frame layouts that have no FourCC of {@code V_UNCOMPRESSED} or a
     * {@code BITMAPINFOHEADER}.
     *
     * @return the frame layout, or {@code null} when the description is no such entry
     */
    private RawVideoFormat rawFromImageDescription() {
        if (codecPrivate == null || codecPrivate.length < VISUAL_SAMPLE_ENTRY) {
            return null;
        }
        var type = new String(codecPrivate, 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
        if (type.equals("raw ")) {
            return null;
        }
        var depth = (codecPrivate[82] & 0xFF) << 8 | (codecPrivate[83] & 0xFF);
        return RawVideoTags.sampleEntry(type, depth, null);
    }

    /**
     * Returns the {@code VvcDecoderConfigurationRecord} of a QuickTime image description codec private, the visual
     * sample entry a {@code V_QUICKTIME} track stores: the body of its {@code vvcC} box without the full box header,
     * or the bare record, with or without that header, that follows the visual fields, as ffmpeg 7.1 writes it.
     *
     * @return the record, or {@code null} when the description holds none
     */
    private byte[] vvcFromImageDescription() {
        var position = VISUAL_SAMPLE_ENTRY;
        while (position + 8 <= codecPrivate.length) {
            var size = ((codecPrivate[position] & 0xFFL) << 24) | ((codecPrivate[position + 1] & 0xFF) << 16)
                    | ((codecPrivate[position + 2] & 0xFF) << 8) | (codecPrivate[position + 3] & 0xFF);
            if (size < 8 || size > codecPrivate.length - position) {
                return position == VISUAL_SAMPLE_ENTRY ? bareVvcRecord() : null;
            }
            var type = new String(codecPrivate, position + 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
            if (type.equals("vvcC") && size > 12) {
                return Arrays.copyOfRange(codecPrivate, position + 12, position + (int) size);
            }
            position += (int) size;
        }
        return null;
    }

    /**
     * Returns the configuration of a JPEG XS track from the boxes of its codec private that start at {@code start}:
     * those of the {@code jxsm} visual sample entry (ISO/IEC 21122-3 Annex B) of a {@code V_QUICKTIME} track, or of
     * that entry after the {@code BITMAPINFOHEADER} of a {@code V_MS/VFW/FOURCC} track of FourCC {@code jxsm}, as
     * ffmpeg writes the first when it copies it. The video information ({@code jpvi}) and profile
     * and level ({@code jxpl}) boxes are kept, the others dropped. The boxes end where the size field of the
     * sample description says it ends, or at the end of the codec private when that size is out of range.
     *
     * @param start the offset of the first box, 86 bytes after the description's size field
     * @return the {@code jpvi} and {@code jxpl} boxes, or {@code null} when the codec private holds neither
     */
    private byte[] jpegXsBoxes(int start) {
        if (codecPrivate.length <= start) {
            return null;
        }
        var from = start - VISUAL_SAMPLE_ENTRY;
        var size = (codecPrivate[from] & 0xFFL) << 24 | (codecPrivate[from + 1] & 0xFF) << 16
                | (codecPrivate[from + 2] & 0xFF) << 8 | codecPrivate[from + 3] & 0xFF;
        var end = size >= VISUAL_SAMPLE_ENTRY && size <= codecPrivate.length - from ? from + (int) size
                : codecPrivate.length;
        if (end <= start) {
            return null;
        }
        var parsed = JxsConfigs.parseConfig(Arrays.copyOfRange(codecPrivate, start, end));
        return parsed == null ? null : JxsConfigs.config(parsed);
    }

    /**
     * {@return whether a QuickTime sample description of type {@code jxsm} starts at {@code offset} of the codec
     * private}
     *
     * @param offset the position of its size field
     */
    private boolean isJxsmDescription(int offset) {
        return codecPrivate.length >= offset + VISUAL_SAMPLE_ENTRY && codecPrivate[offset + 4] == 'j'
                && codecPrivate[offset + 5] == 'x' && codecPrivate[offset + 6] == 's' && codecPrivate[offset + 7] == 'm';
    }

    /**
     * Returns the bare {@code VvcDecoderConfigurationRecord} that follows the visual fields of a QuickTime image
     * description, with the full box header it may carry.
     *
     * @return the record, or {@code null} when the bytes after the visual fields do not start one
     */
    private byte[] bareVvcRecord() {
        var start = VISUAL_SAMPLE_ENTRY;
        var header = codecPrivate.length > start + 4 && codecPrivate[start] == 0 && codecPrivate[start + 1] == 0
                && codecPrivate[start + 2] == 0 && codecPrivate[start + 3] == 0 ? 4 : 0;
        if (codecPrivate.length <= start + header || (codecPrivate[start + header] & 0xF8) != 0xF8) {
            return null;
        }
        return Arrays.copyOfRange(codecPrivate, start, codecPrivate.length);
    }

    /**
     * Maps the format tag of a {@code WAVEFORMATEX} codec private.
     *
     * @return the codec
     */
    private Codec audioFromWaveFormat() throws MediaException.Malformed {
        if (codecPrivate == null || codecPrivate.length < 16) {
            return Codec.UNKNOWN_AUDIO;
        }
        var format = WaveFormat.parse(codecPrivate, codecPrivate.length);
        return format.codec();
    }

    /**
     * Builds an {@code AudioSpecificConfig} from the codec identifier and the declared audio
     * parameters, with explicit backward-compatible SBR signaling for the {@code /SBR} identifiers
     * or an output rate above the sampling rate.
     *
     * @return the configuration bytes, or {@code null} when the declared rate or channel count cannot be expressed
     */
    private byte[] synthesizeAudioSpecificConfig() {
        var objectType = 2;
        if (codecId.contains("/MAIN")) {
            objectType = 1;
        } else if (codecId.contains("/SSR")) {
            objectType = 3;
        } else if (codecId.contains("/LTP")) {
            objectType = 4;
        }
        var coreRate = (int) Math.round(samplingFrequency);
        var outputRate = outputSamplingFrequency > 0 ? (int) Math.round(outputSamplingFrequency) : coreRate;
        if (codecId.endsWith("/SBR") && outputRate == coreRate) {
            outputRate = coreRate * 2;
        }
        var channelCount = (int) Math.min(channels, 8);
        try {
            return AudioConfigs.audioSpecificConfig(objectType, coreRate, channelCount == 8 ? 7 : Math.min(channelCount, 7),
                    outputRate > coreRate ? outputRate : 0, false);
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }
}
