package com.github.auties00.smalt.container.matroska;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.internal.Languages;
import com.github.auties00.smalt.container.internal.RawVideoTags;
import com.github.auties00.smalt.container.internal.ConfigChanges;
import com.github.auties00.smalt.container.internal.SphericalBoxes;
import com.github.auties00.smalt.container.internal.WaveFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.image.TransferCharacteristics;
import com.github.auties00.smalt.container.internal.PlayedLength;
import com.github.auties00.smalt.internal.codec.PacketSamples;
import com.github.auties00.smalt.internal.codec.AudioConfigs;
import com.github.auties00.smalt.internal.codec.CodecConfigs;
import com.github.auties00.smalt.internal.codec.DolbyVisionConfigs;
import com.github.auties00.smalt.internal.codec.NalConfigs;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.io.ByteWriter;
import com.github.auties00.smalt.container.internal.MuxerCheckpoints;
import com.github.auties00.smalt.internal.io.CallOutput;
import com.github.auties00.smalt.internal.nal.NalRecords;
import com.github.auties00.smalt.internal.nal.NalUnits;
import com.github.auties00.smalt.internal.subtitle.AssScript;
import com.github.auties00.smalt.internal.subtitle.TextFiles;
import com.github.auties00.smalt.internal.subtitle.WebVttSamples;
import com.github.auties00.smalt.internal.subtitle.WebVttText;
import com.github.auties00.smalt.internal.tags.Ebml;
import com.github.auties00.smalt.internal.tags.EbmlIds;
import com.github.auties00.smalt.internal.tags.MatroskaTags;
import com.github.auties00.smalt.internal.tags.MuxerTags;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.metadata.TrackTags;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Interlacing;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.SphericalVideo;
import com.github.auties00.smalt.track.StereoMode;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;
import com.github.auties00.smalt.track.TrackKind;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.RawVideoFormat;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Writes Matroska and WebM files (RFC 9559, and the WebM profile of it) from the packets of video,
 * audio, text subtitle and data tracks.
 *
 * <p>Supported codecs, with their codec identifier and {@code CodecPrivate}:
 * <ul>
 *   <li>WebM and Matroska: VP8 ({@code V_VP8}, none), VP9 ({@code V_VP9}, the profile, level, bit
 *       depth and chroma subsampling features, from the track's {@code vpcC} or the first key
 *       frame), AV1 ({@code V_AV1}, the {@code av1C} record, synthesized from the first key
 *       frame's sequence header when the track has none), Opus ({@code A_OPUS}, the
 *       {@code OpusHead}, synthesized for at most two channels when absent) and Vorbis
 *       ({@code A_VORBIS}, the Xiph-laced headers);</li>
 *   <li>Matroska only: H.264 ({@code V_MPEG4/ISO/AVC}, {@code avcC}), HEVC ({@code V_MPEGH/ISO/HEVC}, {@code hvcC}),
 *       VVC ({@code V_MPEGI/ISO/VVC}, {@code vvcC} without its full box header), MPEG-4 Part 2
 *       ({@code V_MPEG4/ISO/ASP}, the decoder specific information of the track's configuration, when it has one),
 *       MPEG-1 and MPEG-2 video ({@code V_MPEG1}, {@code V_MPEG2}, the sequence header of the track's configuration,
 *       when it has one), Motion-JPEG ({@code V_MJPEG}, none), uncompressed video ({@code V_UNCOMPRESSED} with the
 *       FourCC of the frame layout of the track's {@link RawVideoFormat} as {@code ColourSpace}, or, for a Windows
 *       bitmap layout no FourCC names (palette indices, 5-5-5, 5-6-5, 24 and 32-bit RGB rows padded to 4 bytes),
 *       {@code V_MS/VFW/FOURCC} with its {@code BITMAPINFOHEADER}), Theora ({@code V_THEORA}, the Xiph-laced headers),
 *       FFV1 ({@code V_FFV1}, the configuration record of a version 3 stream, none for versions 0 and 1), AAC
 *       ({@code A_AAC}, the {@code AudioSpecificConfig}), FLAC ({@code A_FLAC}, the {@code fLaC} marker and metadata
 *       blocks), ALAC ({@code A_ALAC}, the 24-byte {@code ALACSpecificConfig}), MP3 and
 *       MP2 ({@code A_MPEG/L3}, {@code A_MPEG/L2}), AC-3 and E-AC-3, DTS and DTS-HD ({@code A_DTS}, one frame with its
 *       extension substream per block), Dolby TrueHD ({@code A_TRUEHD}, one access unit per block), AMR-NB and AMR-WB
 *       ({@code A_MS/ACM}, a {@code WAVEFORMATEX} of format tag {@code 0x0038} or {@code 0x0058}; storage-format
 *       frames), ATRAC3 configured with its {@code WAVEFORMATEX} and ATRAC3plus ({@code A_MS/ACM}, the
 *       track's configuration; one frame per packet), ATRAC1 ({@code A_ATRAC/AT1}, without a configuration), MLP
 *       ({@code A_MLP}, none), TTA ({@code A_TTA1}, the track's configuration, when it has one, with the track's bit
 *       depth as {@code BitDepth}), RealAudio 1.0, 2.0, Cook, Sipro, ATRAC3 of a RealAudio configuration and Lossless
 *       ({@code A_REAL/14_4}, {@code A_REAL/28_8}, {@code A_REAL/COOK}, {@code A_REAL/SIPR}, {@code A_REAL/ATRC},
 *       {@code A_REAL/RALF}, the track's configuration) and RealVideo 1.0 to 4.0 ({@code V_REAL/RV10} to
 *       {@code V_REAL/RV40}, the track's configuration), whose packets are written as they are, and PCM
 *       ({@code A_PCM/INT/LIT} for 8-bit and little-endian integers up to 32 bits, {@code A_PCM/INT/BIG} for big-endian
 *       integers up to 32 bits, {@code A_MS/ACM} with a {@code WAVEFORMATEXTENSIBLE} for 64-bit integers, of the
 *       Ambisonic B-format sub-format for the Furse-Malham layouts of
 *       {@link com.github.auties00.smalt.audio.Ambisonics#ofFurseMalham(int)}, {@code A_PCM/FLOAT/IEEE} for floats).
 *       Matroska stores 8-bit PCM as unsigned, and float and 64-bit integer PCM as little-endian, so signed 8-bit
 *       samples are written with their sign bit flipped and big-endian floats and 64-bit integers byte-swapped; such a
 *       track reads back as {@link Codec#PCM_U8}, {@link Codec#PCM_F32LE}, {@link Codec#PCM_F64LE} or
 *       {@link Codec#PCM_S64LE}.</li>
 *   <li>Text subtitles: WebVTT ({@code D_WEBVTT/SUBTITLES}, with the WebVTT header as
 *       {@code CodecPrivate} in Matroska when it holds more than the signature, none in WebM),
 *       and in Matroska only SubRip ({@code S_TEXT/UTF8}, none) and ASS ({@code S_TEXT/ASS}, or
 *       {@code S_TEXT/SSA} for a v4.00 script, the script header). Subtitle packets become {@code BlockGroup}s
 *       with a {@code BlockDuration};
 *       a WebVTT block holds the cue identifier line, the settings line and the payload. Subtitle
 *       tracks get no cue points.</li>
 *   <li>Bitmap subtitles, in Matroska only: PGS ({@code S_HDMV/PGS}, none) and BMP pictures ({@code S_IMAGE/BMP},
 *       none), written like text subtitles; and HDMV text subtitles ({@code S_HDMV/TEXTST}, the dialog style segment),
 *       Kate ({@code S_KATE}, the Xiph-laced headers) and USF ({@code S_TEXT/USF}, the track's configuration, when it
 *       has one), whose packets are written as they are. A subtitle packet of zero duration keeps a
 *       {@code BlockDuration} of zero.</li>
 *   <li>Other data, in Matroska only: a {@link Codec#DATA} track whose
 *       {@link com.github.auties00.smalt.track.DataTrack#handler() handler} is a Matroska codec
 *       identifier (a capital letter other than {@code V} and {@code A}, an underscore and
 *       printable ASCII, for example {@code S_HDMV/PGS}) is written with that identifier and its
 *       configuration as {@code CodecPrivate}, as a subtitle track ({@code TrackType} 17) for an
 *       {@code S_} identifier and a {@code D_WEBVTT/} one other than {@code D_WEBVTT/METADATA}, a
 *       buttons track (18) for a {@code B_} one and a metadata track (33) otherwise. Its packets
 *       are written as they are, like those of subtitle tracks.</li>
 * </ul>
 * {@link MatroskaMuxerOptions#compression()} compresses the frames of a track with zlib or header stripping and
 * {@link MatroskaMuxerOptions#encryption()} encrypts those of the audio and video tracks with the WebM AES-CTR
 * encryption, each written as a {@code ContentEncoding} of the track (see {@link MatroskaCompression} and
 * {@link WebmEncryption}); an encrypted file declares {@code DocTypeVersion} 4. A virtual track of
 * {@link #addVirtualTrack(Track, Set, MatroskaTrackOperation)} has a {@code TrackOperation} and no blocks.
 * Each track becomes a {@code TrackEntry} numbered from one in declaration order, with its
 * language ({@code und} when undeclared) and, in Matroska, the {@code LanguageBCP47} of a
 * {@linkplain Track#languageTag() language tag} that says more than that ISO 639-2 code (such as {@code en-US}),
 * the flags of {@link #addTrack(Track, Set)}, the
 * {@code DefaultDuration} of a video track with a frame rate, the {@code Colour} element of a
 * video track with a color description, the {@code FlagInterlaced} and {@code FieldOrder} of a
 * video track with a declared {@link VideoTrack#interlacing() scan}, the {@code PixelCrop} elements of a video
 * track with a {@link VideoTrack#crop() crop}, the {@code DisplayWidth} and
 * {@code DisplayHeight} of a video track with a declared
 * {@link VideoTrack#sampleAspectRatio() sample aspect ratio} (of the picture the crop leaves: in pixels with its
 * height when the stretched width is a whole number, otherwise as a display aspect ratio, {@code DisplayUnit}
 * 3), the {@code StereoMode} of a video track with a declared {@link VideoTrack#stereoMode() stereo mode}
 * (in WebM only the mono, side by side and top-bottom modes the WebM specification allows),
 * the {@code Projection} of a video track with a {@link VideoTrack#spherical() spherical projection} (its
 * type, the payload of its Spherical Video V2 box as {@code ProjectionPrivate} and its pose), and the
 * sampling frequency, channel count and (for PCM) bit depth of an audio track. An audio
 * track's {@link AudioTrack#skipSamples()} becomes its {@code CodecDelay}; Opus stores its pre-skip there
 * instead, with an 80 ms {@code SeekPreRoll}.
 * The {@code Colour} element holds the matrix, range, transfer characteristics and primaries, the
 * {@linkplain ColorInfo#chromaSiting() chroma siting} as
 * {@code ChromaSitingHorz} and {@code ChromaSitingVert} (a siting on the bottom luma row keeps only
 * its horizontal position, which is all Matroska can express), and the static high-dynamic-range
 * metadata: the content light level as {@code MaxCLL} and {@code MaxFALL} and the mastering
 * display as {@code MasteringMetadata}, with exact floating-point values.
 *
 * <p>The {@linkplain com.github.auties00.smalt.track.PacketSideData#hdr10Plus() HDR10+ message}
 * of a video packet is written as the {@code BlockAdditional} of {@code BlockAddID} 4 in the
 * {@code BlockAdditions} of the packet's {@code BlockGroup}. The track entry of a video track whose
 * transfer characteristics are PQ, or that has an HDR10+ message queued when the header is
 * written, declares that {@code BlockAddID} with a {@code MaxBlockAdditionID} of 4 and a
 * {@code BlockAdditionMapping} of {@code BlockAddIDType} 4 (ITU-T T.35 metadata). A message on
 * any other video track (one that is not PQ and whose first message comes after the header, as in
 * live output) is still written under {@code BlockAddID} 4, but its entry declares no mapping, so a
 * reader that follows the mappings may skip it; WebM assigns {@code BlockAddID} 4 of VP9 to ITU-T
 * T.35 metadata without a mapping.
 *
 * <p>In a Matroska file, the track entry of an H.264, HEVC or AV1 track with a
 * {@link VideoTrack#dolbyVision() Dolby Vision configuration} gets a {@code BlockAdditionMapping} of
 * {@code BlockAddIDType} {@code dvcC} (up to profile 7), {@code dvvC} (profiles 8 to 10) or {@code dvwC} (above)
 * whose {@code BlockAddIDExtraData} is the configuration record; the reference processing units stay in the
 * packets. WebM has no Dolby Vision mapping, so a WebM file stores the base layer only.
 *
 * <p>A video track that {@linkplain VideoTrack#hasAlpha() carries alpha} declares {@code AlphaMode} 1
 * in its {@code Video} element and a {@code MaxBlockAdditionID} of at least 1, and the
 * {@linkplain com.github.auties00.smalt.track.PacketSideData#alphaFrame() alpha frame} of each of its
 * packets is written as the {@code BlockAdditional} of {@code BlockAddID} 1 in the
 * {@code BlockAdditions} of the packet's {@code BlockGroup}, as transparent VP8 and VP9 video is
 * stored in WebM. The alpha frame of a packet on any other track is not written.
 *
 * <p>Packets of every track are interleaved by decoding time: a packet is written once every
 * track has a later one queued. An audio or video track without a queued packet holds the others
 * back until its next packet arrives, so an encoder that holds frames back (a lookahead) still gets
 * its blocks written in decoding order; only {@linkplain MatroskaMuxerOptions#live() live} output
 * writes a packet more than a second older than the newest one without waiting for such a track. A
 * subtitle or data track, whose packets are sparse, holds the others back for at most a second. Over
 * 64 MiB of queued packets the oldest is written whatever the other tracks hold.
 * Blocks store presentation timestamps in segment ticks; a reader takes the {@code CodecDelay} off
 * them, so the packets of an Opus track that start before zero by their pre-skip, as those of Ogg do, get it
 * back, while those that start at zero or later, as those of an encoder or of another Matroska file do, are
 * stamped as they are. An Opus, AAC, MP2, MP3, Vorbis, AC-3 or E-AC-3
 * packet whose {@link Packet#duration()} is shorter than its coded duration, when it is the last of its track or says
 * so itself ({@link com.github.auties00.smalt.track.PacketSideData#discardEnd()}), gets a {@code BlockGroup} with the
 * difference as {@code DiscardPadding}; an AAC track declares its frame duration as {@code DefaultDuration}, which a
 * reader needs to apply the padding. When the first packets reaching the output have negative timestamps, every
 * timestamp is shifted so the earliest is zero. A video packet with an HDR10+ message or an alpha frame also gets a
 * {@code BlockGroup}, with a {@code ReferenceBlock} pointing at the track's previous block when it is not a key
 * frame. Every other packet becomes a {@code SimpleBlock}, flagged as a key frame when it is one (audio packets
 * always are), without lacing. A packet flagged {@link PacketFlag#DISCARD} gets the invisible flag, so a reader
 * decodes it without presenting it.
 *
 * <p>A track stores one {@code CodecPrivate}, so a packet that changes the codec configuration is
 * written in band where the codec allows it: from an H.264 or HEVC packet that changes the
 * configuration record on, every key frame that carries no parameter set gets those of the new
 * record, and the NAL unit lengths are rewritten to the size of the track's record; VP8, VP9 and
 * AV1 frames describe themselves and are written as they are. A change on any other track is
 * rejected. The final {@code STREAMINFO} of a FLAC track and the final {@code ALACSpecificConfig} of an
 * ALAC track, which their encoders report once flushed, reach the file through
 * {@link #updateCodecConfig(int, byte[])}.
 *
 * <p>Output modes, following {@link MatroskaMuxerOptions}:
 * <ul>
 *   <li>on a seekable sink, each cluster is written with its size once complete, and
 *       {@link #finish()} appends the {@code Cues} (one cue point per video key frame, or per
 *       cluster for audio-only files) and patches the segment size, the {@code Duration} and the
 *       {@code SeekHead}, which then points at {@code Info}, {@code Tracks} and {@code Cues};</li>
 *   <li>on a streaming sink, the segment has an unknown size and no {@code Duration},
 *       {@code Cues} are not written, and clusters are still written with their size;</li>
 *   <li>{@linkplain MatroskaMuxerOptions#live() live} output also gives every cluster an unknown
 *       size and writes each block as soon as it is interleaved, whatever the sink.</li>
 * </ul>
 * The sink is written from its position at construction and is never closed by the muxer. Instances
 * are not thread-safe.
 *
 * <p>On a seekable sink without live output the muxer {@linkplain #supportsLateTracks() takes tracks
 * declared after the first packet}. A track declared before the header is written joins it; one
 * declared later gets blocks from its first packet on, and {@link #finish()} then writes the
 * {@code Tracks} element again after the clusters, with every track, turns the first one into a
 * {@code Void} element of the same size and points the {@code SeekHead} at the new one, so a reader
 * that follows the {@code SeekHead} finds every track.
 *
 * @implNote This implementation numbers tracks and derives their {@code TrackUID}s from their declaration order and
 * writes no {@code DateUTC}, so equal input gives byte-identical output. WebVTT tracks use the WebM codec identifier
 * {@code D_WEBVTT/SUBTITLES} in Matroska files too, not {@code S_TEXT/WEBVTT}: common players read only the former,
 * and the demuxer reads both. In files with video a cluster ends before a video key frame only once it lasts at
 * least {@value #MIN_KEYFRAME_CLUSTER_MICROS} microseconds, so all-intra video does not get a cluster per frame.
 */
public final class MatroskaMuxer implements Muxer {
    static {
        MuxerCheckpoints.register(MatroskaMuxer.class,
                (muxer, hold) -> MuxerCheckpoints.of(((MatroskaMuxer) muxer).undoFinish(), ((MatroskaMuxer) muxer).output, hold));
    }

    /**
     * The shortest cluster ended before a video key frame, in microseconds.
     */
    private static final long MIN_KEYFRAME_CLUSTER_MICROS = 250_000;

    /**
     * The largest decoding-time gap between the oldest queued packet and the newest one before
     * the oldest is written without waiting for an empty subtitle or data track, or, in live output, for
     * any empty track, in microseconds.
     */
    private static final long MAX_INTERLEAVE_MICROS = 1_000_000;

    /**
     * The largest number of queued packet bytes before the oldest packet is written without
     * waiting for the other tracks.
     */
    private static final long MAX_QUEUED_BYTES = 64L << 20;

    /**
     * The room reserved after the {@code SeekHead} for the {@code Cues} entry added at the end.
     */
    private static final int SEEK_HEAD_RESERVE = 64;

    /**
     * The {@code SeekPreRoll} of Opus tracks, 80 ms in nanoseconds (RFC 7845 section 4.6).
     */
    private static final long OPUS_SEEK_PRE_ROLL = 80_000_000;

    /**
     * The Opus time base, one 48 kHz sample.
     */
    private static final Rational OPUS_RATE = Rational.timeBaseOf(48_000);

    /**
     * The nanosecond time base.
     */
    private static final Rational NANOSECONDS = new Rational(1, 1_000_000_000);

    /**
     * The {@code CuePoint} element identifier.
     */
    private static final int CUE_POINT = 0xBB;

    /**
     * The block flag of a frame that is decoded but not presented.
     */
    private static final int INVISIBLE = 0x08;

    /**
     * The {@code CueTime} element identifier.
     */
    private static final int CUE_TIME = 0xB3;

    /**
     * The {@code CueTrackPositions} element identifier.
     */
    private static final int CUE_TRACK_POSITIONS = 0xB7;

    /**
     * The {@code CueTrack} element identifier.
     */
    private static final int CUE_TRACK = 0xF7;

    /**
     * The {@code CueClusterPosition} element identifier.
     */
    private static final int CUE_CLUSTER_POSITION = 0xF1;

    /**
     * The {@code CueRelativePosition} element identifier.
     */
    private static final int CUE_RELATIVE_POSITION = 0xF0;

    /**
     * The {@code TrackType} of subtitle tracks.
     */
    private static final int TRACK_TYPE_SUBTITLE = 17;

    /**
     * The {@code BlockAddID} of the HDR10+ ITU-T T.35 messages of a video track.
     */
    private static final int HDR10_PLUS_ADD_ID = 4;

    /**
     * The {@code BlockAddID} of the alpha frames of a video track whose {@code AlphaMode} is 1.
     */
    private static final int ALPHA_ADD_ID = 1;

    /**
     * The {@code BlockAddIDType} of ITU-T T.35 metadata.
     */
    private static final int ITU_T_T35_ADD_ID_TYPE = 4;

    /**
     * The {@code TrackType} of buttons tracks.
     */
    private static final int TRACK_TYPE_BUTTONS = 18;

    /**
     * The {@code TrackType} of metadata tracks.
     */
    private static final int TRACK_TYPE_METADATA = 33;

    /**
     * The bytes of the {@code Void} reserved after the {@code CodecPrivate} of a FLAC track on a
     * seekable sink, so that a final configuration longer than the initial one still fits.
     */
    private static final int PRIVATE_RESERVE = 64;

    /**
     * The {@code WAVEFORMATEX} format tag of AMR-NB.
     */
    private static final int AMR_NB_TAG = 0x0038;

    /**
     * The {@code WAVEFORMATEX} format tag of AMR-WB.
     */
    private static final int AMR_WB_TAG = 0x0058;

    /**
     * The output sink.
     */
    private final CallOutput output;

    /**
     * The configuration.
     */
    private final MatroskaMuxerOptions options;

    /**
     * The segment tick as a time base.
     */
    private final Rational segmentBase;

    /**
     * Whether the muxer patches sizes and writes {@code Cues}: a seekable sink, not live.
     */
    private final boolean indexed;

    /**
     * The declared tracks, in declaration order.
     */
    private final List<TrackState> tracks;

    /**
     * The cue points written by {@link #finish()}: time, track number, cluster position and
     * relative position, four longs per point.
     */
    private long[] cues = new long[64];

    /**
     * The number of longs used in {@link #cues}.
     */
    private int cueLength;

    /**
     * The body of the cluster being assembled, when the output is not live.
     */
    private final EbmlOutput cluster;

    /**
     * The scratch buffer of a block's header, reused for every block.
     */
    private final EbmlOutput blockHeader;

    /**
     * The scratch buffer of the elements that follow the {@code Block} of a {@code BlockGroup},
     * reused for every block.
     */
    private final EbmlOutput blockTrailer;

    /**
     * Whether a cluster is open.
     */
    private boolean clusterOpen;

    /**
     * The timestamp of the open cluster in segment ticks.
     */
    private long clusterTicks;

    /**
     * The position of the open cluster relative to the segment data.
     */
    private long clusterPosition;

    /**
     * The number of bytes in the open cluster.
     */
    private long clusterBytes;

    /**
     * The size of the open cluster's {@code Timestamp} element, which precedes its blocks in the
     * cluster data that {@code CueRelativePosition} counts from.
     */
    private int clusterPrefix;

    /**
     * Whether any declared track is video.
     */
    private boolean hasVideo;

    /**
     * The absolute offset of the segment data.
     */
    private long segmentStart;

    /**
     * The absolute offset of the segment size field.
     */
    private long segmentSizeOffset;

    /**
     * The absolute offset of the {@code SeekHead} and the room reserved after it.
     */
    private long seekHeadOffset;

    /**
     * The bytes of the {@code SeekHead} area: the element and the reserved {@code Void}.
     */
    private int seekHeadArea;

    /**
     * The positions of {@code Info} and {@code Tracks} relative to the segment data.
     */
    private long infoPosition;

    /**
     * The position of {@code Tracks} relative to the segment data.
     */
    private long tracksPosition;

    /**
     * The absolute offset of the {@code Duration} value, or {@code -1}.
     */
    private long durationOffset = -1;

    /**
     * The shift added to every block timestamp, in segment ticks.
     */
    private long shiftTicks;

    /**
     * The end of the latest block, in segment ticks: fractional when the packets' own time bases are finer than a
     * tick, so that the segment {@code Duration} ends on the exact last sample.
     */
    private double endTicks;

    /**
     * The decoding time of the newest queued packet, in microseconds.
     */
    private long newestMicros = Long.MIN_VALUE;

    /**
     * The number of queued packet bytes.
     */
    private long queuedBytes;

    /**
     * The {@code Chapters}, {@code Attachments} and {@code Tags} elements the tags were encoded to,
     * written after {@code Tracks}; each empty when absent.
     */
    private byte[][] metadata = new byte[][]{new byte[0], new byte[0], new byte[0]};

    /**
     * The segment title the tags set, overriding the options, or {@code null}.
     */
    private String title;

    /**
     * The tags of {@link #setTags(MediaTags)}.
     */
    private MediaTags tags = MediaTags.empty();

    /**
     * The positions of the {@code Chapters}, {@code Attachments} and {@code Tags} elements relative
     * to the segment data, {@code -1} for each absent one.
     */
    private long[] metadataPositions = new long[]{-1, -1, -1};

    /**
     * The size of the {@code Tracks} element the header holds.
     */
    private int tracksSize;

    /**
     * Whether a track was declared after the header was written, so {@link #finish()} writes {@code Tracks} again.
     */
    private boolean relocated;

    /**
     * The number of tracks the header declares, the first entries of {@link #tracks}.
     */
    private int declaredInHeader;

    /**
     * Whether the header was written.
     */
    private boolean started;

    /**
     * Whether a packet was accepted.
     */
    private boolean accepting;

    /**
     * Whether {@link #finish()} or {@link #close()} ran.
     */
    private boolean finished;

    /**
     * Constructs a muxer writing a Matroska file to a sink with
     * {@link MatroskaMuxerOptions#defaults()}.
     *
     * @param output the sink, written from its position; not closed by this muxer
     */
    public MatroskaMuxer(MediaSink output) {
        this(output, MatroskaMuxerOptions.defaults());
    }

    /**
     * Constructs a muxer writing to a sink.
     *
     * @param output the sink, written from its position; not closed by this muxer
     * @param options the configuration
     */
    public MatroskaMuxer(MediaSink output, MatroskaMuxerOptions options) {
        this.output = new CallOutput(output);
        this.options = Objects.requireNonNull(options, "options");
        this.segmentBase = new Rational(options.timestampScaleNanos(), 1_000_000_000L);
        this.indexed = output.isSeekable() && !options.live();
        this.tracks = new ArrayList<>();
        this.cluster = new EbmlOutput(64 * 1024);
        this.blockHeader = new EbmlOutput(32);
        this.blockTrailer = new EbmlOutput(64);
    }

    /**
     * Returns whether a document type can carry a codec.
     *
     * @param docType the document type
     * @param codec the codec of the track to add
     * @return {@code true} when {@link #addTrack(Track)} accepts tracks of the codec; a
     * {@link Codec#DATA} track also needs a handler that is a Matroska codec identifier
     */
    public static boolean supports(MatroskaDocType docType, Codec codec) {
        Objects.requireNonNull(docType, "docType");
        var id = codecId(Objects.requireNonNull(codec, "codec"));
        if (id == null) {
            return docType == MatroskaDocType.MATROSKA && codec == Codec.DATA;
        }
        return docType != MatroskaDocType.WEBM
                || codec == Codec.VP8 || codec == Codec.VP9 || codec == Codec.AV1 || codec == Codec.OPUS || codec == Codec.VORBIS
                || codec == Codec.WEBVTT;
    }

    /**
     * Returns the Matroska codec identifier of a codec.
     *
     * @param codec the codec to identify
     * @return the identifier, or {@code null} when the muxer does not support the codec or, for
     * {@link Codec#DATA}, the track's handler names it
     */
    private static String codecId(Codec codec) {
        return switch (codec) {
            case VP8 -> "V_VP8";
            case VP9 -> "V_VP9";
            case AV1 -> "V_AV1";
            case H264 -> "V_MPEG4/ISO/AVC";
            case HEVC -> "V_MPEGH/ISO/HEVC";
            case VVC -> "V_MPEGI/ISO/VVC";
            case MPEG4_PART2 -> "V_MPEG4/ISO/ASP";
            case MPEG1_VIDEO -> "V_MPEG1";
            case MPEG2_VIDEO -> "V_MPEG2";
            case MJPEG -> "V_MJPEG";
            case RAW_VIDEO -> "V_UNCOMPRESSED";
            case THEORA -> "V_THEORA";
            case FFV1 -> "V_FFV1";
            case RV10 -> "V_REAL/RV10";
            case RV20 -> "V_REAL/RV20";
            case RV30 -> "V_REAL/RV30";
            case RV40 -> "V_REAL/RV40";
            case OPUS -> "A_OPUS";
            case VORBIS -> "A_VORBIS";
            case AAC -> "A_AAC";
            case FLAC -> "A_FLAC";
            case ALAC -> "A_ALAC";
            case MP3 -> "A_MPEG/L3";
            case MP2 -> "A_MPEG/L2";
            case AC3 -> "A_AC3";
            case EAC3 -> "A_EAC3";
            case DTS -> "A_DTS";
            case TRUEHD -> "A_TRUEHD";
            case MLP -> "A_MLP";
            case TTA -> "A_TTA1";
            case RA_144 -> "A_REAL/14_4";
            case RA_288 -> "A_REAL/28_8";
            case COOK -> "A_REAL/COOK";
            case SIPR -> "A_REAL/SIPR";
            case ATRAC3 -> "A_REAL/ATRC";
            case RALF -> "A_REAL/RALF";
            case AMR_NB, AMR_WB, PCM_S64LE, PCM_S64BE, ATRAC3PLUS -> "A_MS/ACM";
            case ATRAC1 -> "A_ATRAC/AT1";
            case PCM_U8, PCM_S8, PCM_S16LE, PCM_S24LE, PCM_S32LE -> "A_PCM/INT/LIT";
            case PCM_S16BE, PCM_S24BE, PCM_S32BE -> "A_PCM/INT/BIG";
            case PCM_F32LE, PCM_F64LE, PCM_F32BE, PCM_F64BE -> "A_PCM/FLOAT/IEEE";
            case SUBRIP -> "S_TEXT/UTF8";
            case ASS -> "S_TEXT/ASS";
            case WEBVTT -> "D_WEBVTT/SUBTITLES";
            case PGS -> "S_HDMV/PGS";
            case HDMV_TEXT_SUBTITLE -> "S_HDMV/TEXTST";
            case KATE -> "S_KATE";
            case USF -> "S_TEXT/USF";
            case BMP_SUBTITLE -> "S_IMAGE/BMP";
            default -> null;
        };
    }

    /**
     * Declares a track, flagged {@link TrackDisposition#DEFAULT} when it is the first of its kind.
     *
     * @param track the track description
     * @throws IllegalArgumentException if the id is already used, the document type cannot carry the codec, the
     * track lacks what its codec needs (a configuration, a frame size, a sample rate, a layout or, for a data track,
     * a Matroska codec identifier as its handler)
     * @throws IllegalStateException if a packet was already written and the sink is not seekable or the output is
     * live, or the muxer is finished
     */
    @Override
    public void addTrack(Track track) throws MediaException.Malformed, MediaException.Unsupported {
        Objects.requireNonNull(track, "track");
        var first = true;
        for (var existing : tracks) {
            first &= existing.track.kind() != track.kind();
        }
        addTrack(track, first ? EnumSet.of(TrackDisposition.DEFAULT) : EnumSet.noneOf(TrackDisposition.class));
    }

    /**
     * Declares a track with explicit dispositions.
     *
     * <p>The dispositions become the flag elements of the {@code TrackEntry}: {@code FlagDefault},
     * {@code FlagForced}, {@code FlagHearingImpaired}, {@code FlagVisualImpaired}, {@code FlagTextDescriptions}
     * ({@link TrackDisposition#DESCRIPTIONS}), {@code FlagOriginal} and {@code FlagCommentary}; the other
     * dispositions are not stored. The track tags of {@link #setTags(MediaTags)} replace them.
     *
     * @param track the track description
     * @param flags the dispositions of its {@code TrackEntry}; a flag not in the set is written as cleared
     * @throws IllegalArgumentException if the id is already used, the document type cannot carry the codec, the
     * track lacks what its codec needs (a configuration, a frame size, a sample rate, a layout or, for a data track,
     * a Matroska codec identifier as its handler)
     * @throws IllegalStateException if a packet was already written and the sink is not seekable or the output is
     * live, or the muxer is finished
     * @throws MediaException.Malformed if the track's codec configuration, which the muxer reads to write it, is
     * corrupt
     * @throws MediaException.Unsupported if an uncompressed video configuration names a pixel format or layout
     * version this release does not know
     */
    public void addTrack(Track track, Set<TrackDisposition> flags)
            throws MediaException.Malformed, MediaException.Unsupported {
        Objects.requireNonNull(track, "track");
        Objects.requireNonNull(flags, "flags");
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        if (accepting && !indexed) {
            throw new IllegalStateException("tracks must be declared before the first packet unless the sink is"
                    + " seekable and the output is not live");
        }
        for (var existing : tracks) {
            if (existing.track.id() == track.id()) {
                throw new IllegalArgumentException("track id " + track.id() + " is already used");
            }
        }
        var codec = track.codec();
        if (!supports(options.docType(), codec)) {
            throw new IllegalArgumentException(options.docType().name().toLowerCase() + " cannot carry " + codec.displayName());
        }
        var copy = EnumSet.noneOf(TrackDisposition.class);
        copy.addAll(flags);
        var state = new TrackState(track, tracks.size() + 1, copy);
        state.configure();
        state.encoder = ContentEncoder.of(track, options);
        state.late = started;
        relocated |= started;
        hasVideo |= state.video;
        tracks.add(state);
    }

    /**
     * Declares a virtual track: a track with no blocks of its own, whose {@code TrackOperation} combines other tracks
     * of the file (RFC 9559 section 18.8), the planes of a 3D picture or the tracks whose blocks it joins.
     *
     * <p>The track describes the virtual track's {@code TrackEntry} as {@link #addTrack(Track, Set)} does (its codec
     * and what the codec needs, such as the configuration and frame size of a video track, usually those of the
     * tracks it combines); it takes no packets. The tracks the operation names must be declared before the header is
     * written, as must the virtual track. The {@code DocTypeVersion} of the file is then at least 3, the version that
     * defines {@code TrackOperation}.
     *
     * @param track the description of the virtual track
     * @param flags the dispositions of its {@code TrackEntry}
     * @param operation the operation, naming the tracks it combines by their identifiers
     * @throws IllegalArgumentException if {@link #addTrack(Track, Set)} rejects the track, or the output is WebM,
     * which has no {@code TrackOperation}
     * @throws IllegalStateException if a packet was already written, or the muxer is finished
     * @throws MediaException.Malformed if the track's codec configuration, which the muxer reads to write it, is
     * corrupt
     * @throws MediaException.Unsupported if an uncompressed video configuration names a pixel format or layout version
     * this release does not know
     */
    public void addVirtualTrack(Track track, Set<TrackDisposition> flags, MatroskaTrackOperation operation)
            throws MediaException.Malformed, MediaException.Unsupported {
        Objects.requireNonNull(operation, "operation");
        if (options.docType() == MatroskaDocType.WEBM) {
            throw new IllegalArgumentException("WebM has no TrackOperation");
        }
        if (accepting || started) {
            throw new IllegalStateException("virtual tracks must be declared before the first packet");
        }
        addTrack(track, flags);
        tracks.getLast().operation = operation;
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code true} when the sink is seekable and the output is not live
     */
    @Override
    public boolean supportsLateTracks() {
        return indexed;
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code true}
     */
    @Override
    public boolean supportsTags() {
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code true}
     */
    @Override
    public boolean supportsAlpha() {
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The title becomes the segment title of {@code Info}, replacing the configured one; the
     * other tags become a {@code Tags} element, the chapter editions a {@code Chapters} element (nested
     * chapters and localized titles included; an edition's names make a Matroska file declare
     * {@code DocTypeVersion} 5, the version of their {@code EditionDisplay} elements) and the pictures
     * (the first front cover named {@code cover.*}) and the other attachments {@code Attachments}, all written
     * after {@code Tracks} and indexed by the {@code SeekHead}. The tags of a declared track
     * become its {@code Name} (the title), its flag elements (the dispositions, replacing those
     * of {@link #addTrack(Track, Set)}) and a {@code Tag} targeting its {@code TrackUID} (the other
     * entries). A WebM file stores the default edition alone, without edition flags or names and keeping
     * only the localized titles in ISO 639-2 languages, and no {@code Attachments} element: the pictures and
     * the other attachments are left out, as the WebM specification allows none of them.
     */
    @Override
    public void setTags(MediaTags tags) throws MediaException.Unsupported, MediaException.CapacityExceeded {
        Objects.requireNonNull(tags, "tags");
        if (started || finished) {
            throw new IllegalStateException("tags must be set before the first packet");
        }
        this.title = tags.get(StandardTag.TITLE).orElse(null);
        this.tags = tags;
    }

    /**
     * Encodes the {@code Chapters}, {@code Attachments} and {@code Tags} elements of the tags,
     * the {@code Tags} element holding the tags of the declared tracks too.
     */
    private void encodeMetadata() {
        var trackTags = new ArrayList<byte[]>();
        for (var state : tracks) {
            var track = tags.track(state.track.id());
            if (track.isEmpty()) {
                continue;
            }
            var entries = track.get().tags().toBuilder().remove(StandardTag.TITLE).build().entries();
            if (!entries.isEmpty()) {
                trackTags.add(MuxerTags.matroskaTrackTag(uid(state.number), entries));
            }
        }
        var encoded = MuxerTags.matroska(tags.toBuilder().remove(StandardTag.TITLE).build(), trackTags,
                options.docType() == MatroskaDocType.WEBM);
        this.metadata = new byte[][]{encoded[1], encoded[2], encoded[0]};
    }

    /**
     * {@inheritDoc}
     *
     * <p>A FLAC configuration, reduced to the blocks {@code CodecPrivate} keeps (without
     * {@code SEEKTABLE} and {@code PADDING}), or the {@code ALACSpecificConfig} of an ALAC
     * configuration, replaces the track's: before the header is written it is written instead of
     * the initial one, and afterwards, on a seekable sink without
     * {@linkplain MatroskaMuxerOptions#live() live} output, it is rewritten in place over the
     * initial {@code CodecPrivate} (and, for FLAC, the {@code Void} reserved after it), when it
     * fits there. Once a track was declared after the header, it goes to the {@code Tracks} element
     * {@link #finish()} writes after the clusters, whatever its size. On a streaming sink, in live
     * output, or when it does not fit, the initial configuration stays. Every other codec keeps its
     * configuration.
     *
     * @throws IllegalArgumentException if the track was not declared, or a FLAC configuration
     * describes another sample rate, channel count or sample size than the track's, or an ALAC
     * configuration another frame length, sample size, channel count or sampling rate
     * @throws IllegalStateException if the muxer is finished
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if a FLAC configuration does not start with a valid {@code STREAMINFO}, or an
     * ALAC configuration holds no valid {@code ALACSpecificConfig}
     * @throws MediaException.CapacityExceeded {@inheritDoc}
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public void updateCodecConfig(int trackId, byte[] config)
            throws IOException, MediaException.Malformed, MediaException.CapacityExceeded, InterruptedException {
        output.begin();
        try {
            configure(trackId, config);
        } finally {
            output.end();
        }
    }

    private void configure(int trackId, byte[] config)
            throws IOException, MediaException.Malformed, MediaException.CapacityExceeded {
        Objects.requireNonNull(config, "config");
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        var state = find(trackId);
        if (state == null) {
            throw new IllegalArgumentException("undeclared track " + trackId);
        }
        var codec = state.track.codec();
        if (codec != Codec.FLAC && codec != Codec.ALAC) {
            return;
        }
        byte[] replacement;
        if (codec == Codec.FLAC) {
            replacement = AudioConfigs.flacContainerConfig(config);
            var parsed = AudioConfigs.parseFlac(replacement);
            if (!parsed.equals(AudioConfigs.parseFlac(state.codecPrivate))) {
                throw new IllegalArgumentException("the final FLAC configuration of track " + trackId
                        + " describes another stream than the initial one");
            }
        } else {
            replacement = AudioConfigs.alacConfig(config);
            var parsed = AudioConfigs.parseAlac(replacement);
            if (!parsed.equals(AudioConfigs.parseAlac(state.codecPrivate))) {
                throw new IllegalArgumentException("the final ALAC configuration of track " + trackId
                        + " describes another stream than the initial one");
            }
        }
        if (!started || relocated) {
            state.codecPrivate = replacement;
            return;
        }
        if (state.privateOffset < 0) {
            return;
        }
        var area = new EbmlOutput((int) state.privateArea);
        if (!writePrivate(area, replacement, state.privateArea)) {
            return;
        }
        var end = output.position();
        output.position(state.privateOffset);
        area.writeTo(output);
        output.position(end);
        state.codecPrivate = replacement;
    }

    /**
     * Writes a {@code CodecPrivate} element followed by the {@code Void} that fills an area.
     *
     * <p>The element's size field grows past its shortest length when the remainder would be a
     * single byte, which no {@code Void} element fits.
     *
     * @param out the destination
     * @param data the codec private data
     * @param area the bytes to fill
     * @return {@code true} when the element fits the area, {@code false} when nothing was written
     */
    private static boolean writePrivate(EbmlOutput out, byte[] data, long area) {
        var idLength = Ebml.idLength(EbmlIds.CODEC_PRIVATE);
        for (var sizeLength = Ebml.sizeLength(data.length); sizeLength <= 8; sizeLength++) {
            var rest = area - idLength - sizeLength - data.length;
            if (rest < 0) {
                return false;
            }
            if (rest != 1) {
                out.id(EbmlIds.CODEC_PRIVATE);
                out.writeSize(data.length, sizeLength);
                out.raw(data, 0, data.length);
                if (rest > 0) {
                    out.voidElement((int) rest);
                }
                return true;
            }
        }
        return false;
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if the track was not declared or is virtual, a timestamp cannot be
     * represented in microseconds, or a frame of a track whose content encoding strips a header does not start with
     * the stripped bytes
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if a new H.264, HEVC or VVC configuration cannot be parsed, or a packet of
     * such a track whose parameter sets it rewrites in band is not made of length-prefixed NAL units
     * @throws MediaException.Unsupported if the packet changes the codec configuration of a track
     * that is not H.264, HEVC, VVC, VP8, VP9 or AV1
     * @throws MediaException.CapacityExceeded if a NAL unit of such a packet does not fit the NAL unit length size
     * of its track
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public void writePacket(Packet packet)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.CapacityExceeded,
                   InterruptedException {
        output.begin();
        try {
            put(packet);
        } finally {
            output.end();
        }
    }

    private void put(Packet packet)
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.CapacityExceeded {
        Objects.requireNonNull(packet, "packet");
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        var state = find(packet.trackId());
        if (tracks.isEmpty() || state == null) {
            throw new IllegalArgumentException("packet for undeclared track " + packet.trackId());
        }
        if (state.operation != null) {
            throw new IllegalArgumentException("track " + packet.trackId() + " is virtual and has no blocks");
        }
        packet = inBand(state, packet);
        accepting = true;
        if (state.encoder != null) {
            if (state.sparse && state.track.codec() == Codec.WEBVTT) {
                var block = WebVttSamples.webmBlock(packet);
                state.encoder.check(block, block.length, packet.trackId());
            } else {
                state.encoder.check(state.blockData(packet), packet.size(), packet.trackId());
            }
        }
        state.settleLead(packet);
        var micros = state.orderMicros(packet);
        state.queue.add(new Queued(packet, micros, state.discardPadding(packet)));
        if (state.late) {
            // a track declared after the header learns from its first packet what the header learns from the others'
            state.late = false;
            state.hdr10PlusMapping = state.video && carriesHdr10Plus(state);
            state.resolveConfig(packet);
        }
        queuedBytes += packet.size();
        newestMicros = Math.max(newestMicros, micros);
        drain(false);
    }

    /**
     * Applies a packet's codec configuration change in band: records the parameter sets of a new
     * H.264 or HEVC record and rewrites the key frames that follow to carry them, and every packet
     * that follows when the NAL unit length size of the record differs from the track's.
     *
     * @param state the packet's track
     * @param packet the packet about to be queued
     * @return the packet to write
     * @throws MediaException.Malformed if a new H.264, HEVC or VVC record cannot be parsed or a
     * packet is not made of length-prefixed NAL units
     * @throws MediaException.Unsupported if the packet changes the configuration of a track whose
     * codec cannot carry it in band
     * @throws MediaException.CapacityExceeded if a NAL unit does not fit the length size of the track
     */
    private Packet inBand(TrackState state, Packet packet) throws MediaException.Malformed, MediaException.Unsupported,
            MediaException.CapacityExceeded {
        var codec = state.track.codec();
        var newConfig = ConfigChanges.changed(packet, state.latestConfig);
        if (newConfig != null) {
            switch (codec) {
                case H264, HEVC, VVC -> {
                    var parsed = parseNalConfig(codec, newConfig);
                    var declared = parseNalConfig(codec, state.codecPrivate);
                    if (parsed == null || declared == null) {
                        throw new MediaException.Malformed("the new " + codec.displayName() + " configuration of track "
                                + packet.trackId() + " cannot be parsed");
                    }
                    state.inBandSets = parsed.parameterSets();
                    state.inBandLengthSize = parsed.lengthSize();
                    state.trackLengthSize = declared.lengthSize();
                }
                case VP8, VP9, AV1 -> {
                }
                default -> throw ConfigChanges.unsupported("Matroska", packet.trackId());
            }
            state.latestConfig = newConfig;
        }
        if (state.inBandSets == null || (!packet.keyframe() && state.inBandLengthSize == state.trackLengthSize)) {
            return packet;
        }
        var rewritten = NalUnits.relength(packet.data(), state.inBandLengthSize, state.trackLengthSize,
                codec, packet.keyframe() ? state.inBandSets : null);
        return packet.withData(rewritten);
    }

    /**
     * Takes apart the configuration record of an H.264, HEVC or VVC track.
     *
     * @param codec the codec of the track
     * @param config the {@code avcC}, {@code hvcC} or {@code vvcC} record, or {@code null}
     * @return the length prefix size and parameter sets, or {@code null} when the record is missing or truncated
     */
    private static NalRecords.Parsed parseNalConfig(Codec codec, byte[] config) throws MediaException.Malformed {
        return switch (codec) {
            case HEVC -> NalConfigs.parseHevc(config);
            case VVC -> NalConfigs.parseVvc(config);
            default -> NalConfigs.parseAvc(config);
        };
    }

    /**
     * Ends the open cluster, so that the next block starts a new one: every packet written so far, those still
     * queued for interleaving included, is written into the clusters before the cut, and the cluster is written to
     * the sink at once unless the output is {@linkplain MatroskaMuxerOptions#live() live}, whose clusters are written
     * block by block anyway. A segmenter cuts the output here into self-contained runs of clusters, such as the
     * media segments of a WebM DASH representation, each opening with the key frame written next. Without an open
     * cluster the header is written, so that every byte before the next block is on the sink.
     *
     * @throws IllegalStateException if the muxer is finished
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if a held packet, which the muxer reads to encrypt it, is corrupt
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    public void startCluster() throws IOException, MediaException.Malformed, InterruptedException {
        output.begin();
        try {
            if (finished) {
                throw new IllegalStateException("the muxer is finished");
            }
            drain(true);
            if (!started) {
                writeHeader();
            }
            closeCluster();
        } finally {
            output.end();
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>A muxer without packets writes the header and the track list.
     *
     * @throws IllegalStateException if the muxer is already finished
     * @throws IOException if writing the sink fails
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public void finish()
            throws IOException, MediaException.Malformed, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                   InterruptedException {
        output.<MediaException.Malformed, MediaException.LimitExceeded, MediaException.CapacityExceeded>finish(
                this::complete, undoFinish());
    }

    /**
     * Records the state of the muxer between two calls, for a writer that drives it and takes back a call of its
     * own: what {@link #startCluster()} and {@link #finish()} change, and the position of the output. Packets
     * written since are not taken back.
     *
     * @return puts the muxer back to this time
     */
    private Runnable undoFinish() {
        var cues = this.cues;
        var cueLength = this.cueLength;
        var clusterOpen = this.clusterOpen;
        var clusterTicks = this.clusterTicks;
        var clusterPosition = this.clusterPosition;
        var clusterBytes = this.clusterBytes;
        var clusterPrefix = this.clusterPrefix;
        var segmentStart = this.segmentStart;
        var segmentSizeOffset = this.segmentSizeOffset;
        var seekHeadOffset = this.seekHeadOffset;
        var seekHeadArea = this.seekHeadArea;
        var infoPosition = this.infoPosition;
        var tracksPosition = this.tracksPosition;
        var durationOffset = this.durationOffset;
        var shiftTicks = this.shiftTicks;
        var endTicks = this.endTicks;
        var queuedBytes = this.queuedBytes;
        var tracksSize = this.tracksSize;
        var relocated = this.relocated;
        var declaredInHeader = this.declaredInHeader;
        var started = this.started;
        var accepting = this.accepting;
        var finished = this.finished;
        var newestMicros = this.newestMicros;
        var cluster = this.cluster.undo();
        var blockHeader = this.blockHeader.undo();
        var blockTrailer = this.blockTrailer.undo();
        var metadataPositions = this.metadataPositions.clone();
        var undone = tracks.stream().map(TrackState::undo).toList();
        return () -> {
            this.cues = cues;
            this.cueLength = cueLength;
            // later cue points only append past the saved length, which was zero before
            Arrays.fill(cues, cueLength, cues.length, 0);
            this.clusterOpen = clusterOpen;
            this.clusterTicks = clusterTicks;
            this.clusterPosition = clusterPosition;
            this.clusterBytes = clusterBytes;
            this.clusterPrefix = clusterPrefix;
            this.segmentStart = segmentStart;
            this.segmentSizeOffset = segmentSizeOffset;
            this.seekHeadOffset = seekHeadOffset;
            this.seekHeadArea = seekHeadArea;
            this.infoPosition = infoPosition;
            this.tracksPosition = tracksPosition;
            this.durationOffset = durationOffset;
            this.shiftTicks = shiftTicks;
            this.endTicks = endTicks;
            this.queuedBytes = queuedBytes;
            this.tracksSize = tracksSize;
            this.relocated = relocated;
            this.declaredInHeader = declaredInHeader;
            this.started = started;
            this.accepting = accepting;
            this.finished = finished;
            this.newestMicros = newestMicros;
            cluster.run();
            blockHeader.run();
            blockTrailer.run();
            this.metadataPositions = metadataPositions;
            undone.forEach(Runnable::run);
        };
    }

    private void complete()
            throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded {
        if (finished) {
            throw new IllegalStateException("the muxer is already finished");
        }
        drain(true);
        if (!started) {
            writeHeader();
        }
        closeCluster();
        finished = true;
        if (!indexed) {
            return;
        }
        if (relocated) {
            relocateTracks();
        }
        long cuesPosition = -1;
        if (options.cues() && cueLength > 0) {
            cuesPosition = output.position() - segmentStart;
            var element = new EbmlOutput(cueLength * 8 + 64);
            element.begin(EbmlIds.CUES);
            for (var index = 0; index < cueLength; index += 4) {
                element.begin(CUE_POINT);
                element.unsigned(CUE_TIME, cues[index]);
                element.begin(CUE_TRACK_POSITIONS);
                element.unsigned(CUE_TRACK, cues[index + 1]);
                element.unsigned(CUE_CLUSTER_POSITION, cues[index + 2]);
                element.unsigned(CUE_RELATIVE_POSITION, cues[index + 3]);
                element.end();
                element.end();
            }
            element.end();
            element.writeTo(output);
        }
        var end = output.position();
        var seekHead = new EbmlOutput(seekHeadArea);
        writeSeekHead(seekHead, cuesPosition);
        seekHead.voidElement(seekHeadArea - seekHead.size());
        output.position(seekHeadOffset);
        seekHead.writeTo(output);
        var duration = new EbmlOutput(8);
        duration.writeSize(end - segmentStart, 8);
        output.position(segmentSizeOffset);
        duration.writeTo(output);
        if (durationOffset >= 0 && endTicks > 0) {
            var bits = Double.doubleToLongBits(endTicks);
            var value = new byte[8];
            for (var index = 0; index < 8; index++) {
                value[index] = (byte) (bits >>> (56 - 8 * index));
            }
            output.position(durationOffset);
            output.write(value);
        } else if (durationOffset >= 0) {
            // a Duration must be positive: an output without a timed frame turns the 11-byte element (2-byte id,
            // 1-byte size, 8-byte value) into a Void element of the same size (1-byte id, 2-byte size)
            var placeholder = new byte[11];
            placeholder[0] = (byte) 0xEC;
            placeholder[1] = 0x40;
            placeholder[2] = 0x08;
            output.position(durationOffset - 3);
            output.write(placeholder);
        }
        output.position(end);
    }

    /**
     * Writes the {@code Tracks} element at the end of the output, with every track, and turns the one the header
     * holds into a {@code Void} element of the same size.
     */
    private void relocateTracks() throws IOException {
        var first = segmentStart + tracksPosition;
        tracksPosition = output.position() - segmentStart;
        buildTracks().writeTo(output);
        var end = output.position();
        var blank = new EbmlOutput(tracksSize);
        blank.voidElement(tracksSize);
        output.position(first);
        blank.writeTo(output);
        output.position(end);
    }

    /**
     * Marks the muxer finished without writing what is still queued; the output is not closed.
     */
    @Override
    public void close() {
        finished = true;
        output.close();
    }

    /**
     * Returns the {@code DocTypeVersion} the track entries need: 4 when a track is encrypted
     * ({@code ContentEncAESSettings}), 3 when one is virtual ({@code TrackOperation}), otherwise 0.
     *
     * @return the version
     */
    private int elementsVersion() {
        var version = 0;
        for (var state : tracks) {
            if (state.encoder != null && state.encoder.encrypts()) {
                version = Math.max(version, 4);
            }
            if (state.operation != null) {
                version = Math.max(version, 3);
            }
        }
        return version;
    }

    /**
     * Returns the state of a declared track.
     *
     * @param trackId the track identifier
     * @return the state, or {@code null} when the track was not declared
     */
    private TrackState find(int trackId) {
        for (var state : tracks) {
            if (state.track.id() == trackId) {
                return state;
            }
        }
        return null;
    }

    /**
     * Writes queued packets in decoding-time order while the interleaving allows.
     *
     * @param all whether to write every queued packet
     */
    private void drain(boolean all) throws IOException, MediaException.Malformed {
        while (true) {
            TrackState oldest = null;
            var waiting = false;
            var sparse = false;
            for (var state : tracks) {
                if (state.operation != null) {
                    continue;
                }
                var head = state.queue.peekFirst();
                if (head == null) {
                    if (state.sparse) {
                        sparse = true;
                    } else {
                        waiting = true;
                    }
                } else if (oldest == null || head.micros < oldest.queue.peekFirst().micros) {
                    oldest = state;
                }
            }
            if (oldest == null) {
                return;
            }
            var head = oldest.queue.peekFirst();
            if (!all && queuedBytes <= MAX_QUEUED_BYTES) {
                if (waiting && !options.live()) {
                    return;
                }
                if ((waiting || sparse) && newestMicros - head.micros <= MAX_INTERLEAVE_MICROS) {
                    return;
                }
            }
            // a length shorter than what the packet codes ends the sound where it is the last one, and is the
            // rounding of its container where another follows; only what a packet says itself to drop counts anywhere
            var ends = head.padding > 0 && head.packet.sideData().discardEnd() == 0;
            if (ends && !all && oldest.queue.size() == 1 && queuedBytes <= MAX_QUEUED_BYTES
                    && (!options.live() || newestMicros - head.micros <= MAX_INTERLEAVE_MICROS)) {
                return;
            }
            if (!started) {
                writeHeader();
            }
            oldest.queue.removeFirst();
            queuedBytes -= head.packet.size();
            writeBlock(oldest, head.packet, ends && (!oldest.queue.isEmpty() || !all && !options.live()) ? 0
                    : head.padding);
        }
    }

    /**
     * Writes the EBML header and the segment up to the first cluster.
     */
    private void writeHeader() throws IOException {
        started = true;
        var minimum = Long.MAX_VALUE;
        for (var state : tracks) {
            state.hdr10PlusMapping = state.video && carriesHdr10Plus(state);
            var head = state.queue.peekFirst();
            if (head != null) {
                state.resolveConfig(head.packet);
                var ticks = state.rawTicks(head.packet);
                if (ticks != Long.MIN_VALUE) {
                    minimum = Math.min(minimum, ticks);
                }
            }
        }
        shiftTicks = minimum != Long.MAX_VALUE && minimum < 0 ? -minimum : 0;
        var header = new EbmlOutput(256);
        header.begin(EbmlIds.EBML);
        header.unsigned(EbmlIds.EBML_VERSION, 1);
        header.unsigned(EbmlIds.EBML_READ_VERSION, 1);
        header.unsigned(EbmlIds.EBML_MAX_ID_LENGTH, 4);
        header.unsigned(EbmlIds.EBML_MAX_SIZE_LENGTH, 8);
        header.string(EbmlIds.DOC_TYPE, options.docType() == MatroskaDocType.WEBM ? "webm" : "matroska");
        header.unsigned(EbmlIds.DOC_TYPE_VERSION, options.docType() == MatroskaDocType.WEBM ? 4
                : Math.max(MatroskaTags.docTypeVersion(tags.editions()), elementsVersion()));
        header.unsigned(EbmlIds.DOC_TYPE_READ_VERSION, 2);
        header.end();
        header.id(EbmlIds.SEGMENT);
        var base = output.position();
        segmentSizeOffset = base + header.size();
        header.writeSize(indexed ? 0 : EbmlOutput.UNKNOWN_SIZE & 0x00FFFFFFFFFFFFFFL, 8);
        segmentStart = base + header.size();
        encodeMetadata();
        var info = buildInfo();
        var trackList = buildTracks();
        var seekHead = new EbmlOutput(128);
        var size = -1;
        while (size != seekHead.size()) {
            size = seekHead.size();
            infoPosition = size + (indexed ? SEEK_HEAD_RESERVE : 0);
            tracksPosition = infoPosition + info.output.size();
            var cursor = tracksPosition + trackList.size();
            for (var index = 0; index < metadata.length; index++) {
                metadataPositions[index] = metadata[index].length > 0 ? cursor : -1;
                cursor += metadata[index].length;
            }
            seekHead.reset();
            writeSeekHead(seekHead, -1);
        }
        seekHeadOffset = segmentStart;
        if (indexed) {
            seekHeadArea = seekHead.size() + SEEK_HEAD_RESERVE;
            seekHead.voidElement(SEEK_HEAD_RESERVE);
            durationOffset = segmentStart + infoPosition + info.durationOffset;
        }
        header.raw(seekHead.buffer(), 0, seekHead.size());
        header.raw(info.output.buffer(), 0, info.output.size());
        var tracksAt = base + header.size();
        for (var state : tracks) {
            if (state.privateMark >= 0) {
                state.privateOffset = tracksAt + trackList.markPosition(state.privateMark);
            }
        }
        tracksSize = trackList.size();
        declaredInHeader = tracks.size();
        header.raw(trackList.buffer(), 0, trackList.size());
        for (var element : metadata) {
            header.raw(element, 0, element.length);
        }
        header.writeTo(output);
    }

    /**
     * Returns whether a video track declares HDR10+ metadata in its track entry: when its transfer
     * characteristics are {@linkplain TransferCharacteristics#PQ PQ}, the only transfer HDR10+
     * applies to, or when a packet queued for it carries an HDR10+ message.
     *
     * @param state the video track
     * @return whether the entry gets a {@code BlockAdditionMapping} for HDR10+
     */
    private static boolean carriesHdr10Plus(TrackState state) {
        if (state.track instanceof VideoTrack video
                && video.color().map(color -> color.transfer() == TransferCharacteristics.PQ).orElse(false)) {
            return true;
        }
        for (var queued : state.queue) {
            if (queued.packet.sideData().hdr10Plus().isPresent()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Writes a {@code SeekHead} pointing at {@code Info}, {@code Tracks} and, when present,
     * {@code Cues}.
     *
     * @param out the destination
     * @param cuesPosition the position of {@code Cues} relative to the segment data, or {@code -1}
     */
    private void writeSeekHead(EbmlOutput out, long cuesPosition) {
        out.begin(EbmlIds.SEEK_HEAD);
        writeSeek(out, EbmlIds.INFO, infoPosition);
        writeSeek(out, EbmlIds.TRACKS, tracksPosition);
        var metadataIds = new int[]{EbmlIds.CHAPTERS, EbmlIds.ATTACHMENTS, EbmlIds.TAGS};
        for (var index = 0; index < metadataIds.length; index++) {
            if (metadataPositions[index] >= 0) {
                writeSeek(out, metadataIds[index], metadataPositions[index]);
            }
        }
        if (cuesPosition >= 0) {
            writeSeek(out, EbmlIds.CUES, cuesPosition);
        }
        out.end();
    }

    /**
     * Writes one {@code Seek} entry.
     *
     * @param out the destination
     * @param id the identifier of the element pointed at
     * @param position its position relative to the segment data
     */
    private static void writeSeek(EbmlOutput out, int id, long position) {
        out.begin(EbmlIds.SEEK);
        var length = Ebml.idLength(id);
        var bytes = new byte[length];
        for (var index = 0; index < length; index++) {
            bytes[index] = (byte) (id >>> (8 * (length - 1 - index)));
        }
        out.binary(EbmlIds.SEEK_ID, bytes);
        out.unsigned(EbmlIds.SEEK_POSITION, position);
        out.end();
    }

    /**
     * Holds a serialized {@code Info} element and the offset of its {@code Duration} value.
     *
     * @param output the element
     * @param durationOffset the offset of the 8-byte {@code Duration} value within the element, or {@code -1}
     */
    private record InfoElement(EbmlOutput output, int durationOffset) {
    }

    /**
     * Serializes the {@code Info} element.
     *
     * @return the element
     */
    private InfoElement buildInfo() {
        var body = new EbmlOutput(128);
        body.unsigned(EbmlIds.TIMESTAMP_SCALE, options.timestampScaleNanos());
        body.string(EbmlIds.MUXING_APP, "Smalt");
        body.string(EbmlIds.WRITING_APP, options.writingApp());
        var segmentTitle = title != null ? title : options.title().orElse(null);
        if (segmentTitle != null) {
            body.string(EbmlIds.TITLE, segmentTitle);
        }
        var duration = indexed ? body.floating(EbmlIds.DURATION, 0) : -1;
        var element = new EbmlOutput(body.size() + 16);
        element.id(EbmlIds.INFO);
        element.size(body.size());
        var prefix = element.size();
        element.raw(body.buffer(), 0, body.size());
        return new InfoElement(element, duration < 0 ? -1 : prefix + duration);
    }

    /**
     * Serializes the {@code Tracks} element.
     *
     * @return the element
     */
    private EbmlOutput buildTracks() {
        var out = new EbmlOutput(1024);
        out.begin(EbmlIds.TRACKS);
        for (var state : tracks) {
            state.writeEntry(out);
        }
        out.end();
        return out;
    }

    /**
     * Writes one packet as a block, opening a new cluster when needed.
     *
     * @param state the packet's track
     * @param packet the packet to write, on the track's time base
     * @param padding its {@code DiscardPadding} in nanoseconds, or 0
     */
    private void writeBlock(TrackState state, Packet packet, long padding) throws IOException, MediaException.Malformed {
        var raw = state.rawTicks(packet);
        var previousTicks = state.lastTicks;
        var ticks = raw == Long.MIN_VALUE ? state.lastTicks : Math.max(0, saturatingAdd(raw, shiftTicks));
        state.lastTicks = ticks;
        // a TrueHD access unit without a major sync cannot start decoding, unlike the frames of other audio codecs
        var key = !state.video && state.track.codec() != Codec.TRUEHD && state.track.codec() != Codec.MLP
                || packet.keyframe();
        if (!clusterOpen || shouldSplit(state, ticks, key)) {
            openCluster(ticks);
        }
        if (state.sparse) {
            writeTextBlock(state, packet, ticks);
            return;
        }
        var relative = ticks - clusterTicks;
        var hdr10Plus = state.video ? packet.sideData().hdr10Plus().orElse(null) : null;
        var alpha = state.alpha ? packet.sideData().alphaFrame().orElse(null) : null;
        var trailer = groupTrailer(key, previousTicks - ticks, padding, hdr10Plus, alpha);
        var data = state.blockData(packet);
        var size = packet.size();
        if (state.encoder != null) {
            data = state.encoder.encode(data, size, segmentBase.toMicros(ticks));
            size = data.length;
        }
        var trackNumberLength = Ebml.sizeLength(state.number);
        var payload = trackNumberLength + 3L + size;
        var header = blockHeader;
        header.reset();
        if (trailer != null) {
            var block = EbmlOutput.elementLength(EbmlIds.BLOCK, payload);
            header.id(EbmlIds.BLOCK_GROUP);
            header.size(block + trailer.size());
            header.id(EbmlIds.BLOCK);
        } else {
            header.id(EbmlIds.SIMPLE_BLOCK);
        }
        header.size(payload);
        header.size(state.number);
        header.rawByte((int) (relative >> 8));
        header.rawByte((int) relative);
        var invisible = packet.flags().contains(PacketFlag.DISCARD) ? INVISIBLE : 0;
        header.rawByte((trailer != null || !key ? 0 : 0x80) | invisible);
        var position = clusterPrefix + clusterBytes;
        if (options.live()) {
            header.writeTo(output);
            output.write(data, 0, size);
        } else {
            cluster.raw(header.buffer(), 0, header.size());
            cluster.raw(data, 0, size);
        }
        clusterBytes += header.size() + size;
        if (trailer != null) {
            if (options.live()) {
                trailer.writeTo(output);
            } else {
                cluster.raw(trailer.buffer(), 0, trailer.size());
            }
            clusterBytes += trailer.size();
        }
        if (key && (state.video || !hasVideo && !state.cuedInCluster)) {
            state.cuedInCluster = true;
            addCue(ticks, state.number, clusterPosition, position);
        }
        endTicks = Math.max(endTicks, state.endTicks(packet, ticks, shiftTicks));
    }

    /**
     * Serializes the elements that follow the {@code Block} of a {@code BlockGroup}: a
     * {@code ReferenceBlock} for a frame that is not a key frame, the {@code DiscardPadding} and the
     * {@code BlockAdditions} holding an alpha frame and an HDR10+ message.
     *
     * @param key whether the frame is a key frame
     * @param reference the timestamp of the track's previous block relative to this one, in segment ticks
     * @param padding the {@code DiscardPadding} in nanoseconds, or {@code 0} for none
     * @param hdr10Plus the HDR10+ ITU-T T.35 message, or {@code null} for none
     * @param alpha the coded alpha frame, or {@code null} for none
     * @return the elements, in a scratch buffer that the next block reuses, or {@code null} when the
     *         frame needs no {@code BlockGroup}
     */
    private EbmlOutput groupTrailer(boolean key, long reference, long padding, byte[] hdr10Plus, byte[] alpha) {
        if (padding <= 0 && hdr10Plus == null && alpha == null) {
            return null;
        }
        var trailer = blockTrailer;
        trailer.reset();
        if (!key) {
            // a ReferenceBlock of zero would point at the block itself
            trailer.signed(EbmlIds.REFERENCE_BLOCK, reference != 0 ? reference : -1);
        }
        if (padding > 0) {
            trailer.signed(EbmlIds.DISCARD_PADDING, padding);
        }
        if (hdr10Plus != null || alpha != null) {
            trailer.begin(EbmlIds.BLOCK_ADDITIONS);
            if (alpha != null) {
                trailer.begin(EbmlIds.BLOCK_MORE);
                trailer.unsigned(EbmlIds.BLOCK_ADD_ID, ALPHA_ADD_ID);
                trailer.binary(EbmlIds.BLOCK_ADDITIONAL, alpha);
                trailer.end();
            }
            if (hdr10Plus != null) {
                trailer.begin(EbmlIds.BLOCK_MORE);
                trailer.unsigned(EbmlIds.BLOCK_ADD_ID, HDR10_PLUS_ADD_ID);
                trailer.binary(EbmlIds.BLOCK_ADDITIONAL, hdr10Plus);
                trailer.end();
            }
            trailer.end();
        }
        return trailer;
    }

    /**
     * Writes one subtitle or data packet as a {@code BlockGroup} with its {@code BlockDuration}; a WebVTT
     * block holds the cue identifier line, the settings line and the payload.
     *
     * @param state the packet's track
     * @param packet the subtitle or data packet to write
     * @param ticks the block timestamp in segment ticks
     */
    private void writeTextBlock(TrackState state, Packet packet, long ticks)
            throws IOException, MediaException.Malformed {
        var relative = ticks - clusterTicks;
        var data = state.track.codec() == Codec.WEBVTT ? WebVttSamples.webmBlock(packet) : packet.data();
        if (state.encoder != null) {
            data = state.encoder.encode(data, data.length, segmentBase.toMicros(ticks));
        }
        var duration = state.durationTicks(packet);
        var group = new EbmlOutput(data.length + 64);
        group.begin(EbmlIds.BLOCK_GROUP);
        group.id(EbmlIds.BLOCK);
        group.size(Ebml.sizeLength(state.number) + 3L + data.length);
        group.size(state.number);
        group.rawByte((int) (relative >> 8));
        group.rawByte((int) relative);
        group.rawByte(0);
        group.raw(data, 0, data.length);
        // a cue that declares no time, as the end packet of a Kate stream, keeps its BlockDuration of zero
        if (duration > 0 || packet.duration() == 0) {
            group.unsigned(EbmlIds.BLOCK_DURATION, duration);
        }
        group.end();
        if (options.live()) {
            group.writeTo(output);
        } else {
            cluster.raw(group.buffer(), 0, group.size());
        }
        clusterBytes += group.size();
        endTicks = Math.max(endTicks, state.endTicks(packet, ticks, shiftTicks));
    }

    /**
     * Returns whether a block must start a new cluster.
     *
     * @param state the block's track
     * @param ticks the block timestamp in segment ticks
     * @param key whether the block is a key frame
     * @return {@code true} when the block's offset does not fit 16 bits, the cluster reached a limit, or the block is a
     * video key frame of a long enough cluster
     */
    private boolean shouldSplit(TrackState state, long ticks, boolean key) {
        var relative = ticks - clusterTicks;
        if (relative < Short.MIN_VALUE || relative > Short.MAX_VALUE || clusterBytes >= options.maxClusterBytes()) {
            return true;
        }
        var micros = segmentBase.toMicros(relative);
        if (micros >= options.maxClusterMicros()) {
            return true;
        }
        return state.video && key && micros >= MIN_KEYFRAME_CLUSTER_MICROS;
    }

    /**
     * Writes the open cluster and starts a new one.
     *
     * @param ticks the cluster timestamp in segment ticks
     */
    private void openCluster(long ticks) throws IOException {
        closeCluster();
        clusterOpen = true;
        clusterTicks = ticks;
        clusterBytes = 0;
        clusterPosition = output.position() - segmentStart;
        for (var state : tracks) {
            state.cuedInCluster = false;
        }
        var timestamp = new EbmlOutput(16);
        timestamp.unsigned(EbmlIds.TIMESTAMP, ticks);
        if (options.live()) {
            var header = new EbmlOutput(32);
            header.id(EbmlIds.CLUSTER);
            header.writeSize(EbmlOutput.UNKNOWN_SIZE & 0x00FFFFFFFFFFFFFFL, 8);
            header.raw(timestamp.buffer(), 0, timestamp.size());
            header.writeTo(output);
            clusterPrefix = timestamp.size();
        } else {
            cluster.reset();
            cluster.raw(timestamp.buffer(), 0, timestamp.size());
            clusterPrefix = timestamp.size();
        }
    }

    /**
     * Writes the open cluster with its size, when the output is not live.
     */
    private void closeCluster() throws IOException {
        if (!clusterOpen) {
            return;
        }
        clusterOpen = false;
        if (options.live()) {
            return;
        }
        var header = new EbmlOutput(16);
        header.id(EbmlIds.CLUSTER);
        header.size(cluster.size());
        header.writeTo(output);
        cluster.writeTo(output);
    }

    /**
     * Records a cue point.
     *
     * @param ticks the block timestamp
     * @param trackNumber the track number
     * @param clusterPosition the cluster position relative to the segment data
     * @param blockPosition the block offset from the start of the cluster data
     */
    private void addCue(long ticks, int trackNumber, long clusterPosition, long blockPosition) {
        if (cueLength + 4 > cues.length) {
            cues = Arrays.copyOf(cues, cues.length * 2);
        }
        cues[cueLength++] = ticks;
        cues[cueLength++] = trackNumber;
        cues[cueLength++] = clusterPosition;
        cues[cueLength++] = blockPosition;
    }

    /**
     * Adds two values, saturating to the {@code long} range.
     *
     * @param a the first value
     * @param b the second value
     * @return the sum
     */
    private static long saturatingAdd(long a, long b) {
        var sum = a + b;
        return ((a ^ sum) & (b ^ sum)) < 0 ? (a < 0 ? Long.MIN_VALUE : Long.MAX_VALUE) : sum;
    }

    /**
     * Holds a queued packet with its decoding time.
     *
     * @param packet the packet waiting for its turn in decoding order
     * @param micros its decoding time in microseconds, the interleaving key
     * @param padding the {@code DiscardPadding} its length makes, in nanoseconds, or 0
     */
    private record Queued(Packet packet, long micros, long padding) {
    }

    /**
     * Holds the description and state of one output track.
     */
    private final class TrackState {
        /**
         * The track.
         */
        final Track track;

        /**
         * The track number.
         */
        final int number;

        /**
         * The dispositions of the track entry.
         */
        final Set<TrackDisposition> flags;

        /**
         * Whether the track is video.
         */
        final boolean video;

        /**
         * Whether the track is video that carries alpha frames.
         */
        final boolean alpha;

        /**
         * Whether the track is a text subtitle or data track, whose packets are sparse and written
         * as {@code BlockGroup}s.
         */
        final boolean sparse;

        /**
         * The compression and encryption of the track's frames, or {@code null} when they are stored as they are.
         */
        ContentEncoder encoder;

        /**
         * The {@code TrackOperation} of a virtual track, or {@code null} for a track with blocks.
         */
        MatroskaTrackOperation operation;

        /**
         * The Matroska codec identifier.
         */
        String codecId;

        /**
         * The {@code TrackType}.
         */
        int trackType;

        /**
         * The handle of the {@code CodecPrivate} position in the {@code Tracks} output, or
         * {@code -1} when no room is reserved for a final configuration.
         */
        int privateMark = -1;

        /**
         * The absolute offset of the {@code CodecPrivate} element, or {@code -1} when it cannot
         * be rewritten.
         */
        long privateOffset = -1;

        /**
         * The bytes of the {@code CodecPrivate} element and the {@code Void} after it.
         */
        long privateArea;

        /**
         * How packet payloads are converted: {@code 0} not at all, {@code 1} by flipping the sign
         * bit of 8-bit samples, {@code 4} or {@code 8} by reversing the bytes of each sample of
         * that size.
         */
        int conversion;

        /**
         * The converted payload of the latest block, reused across blocks.
         */
        byte[] scratch = new byte[0];

        /**
         * The packets waiting for the interleaving.
         */
        final ArrayDeque<Queued> queue = new ArrayDeque<>();

        /**
         * The codec private data, or {@code null}.
         */
        byte[] codecPrivate;

        /**
         * The {@code ColourSpace} FourCC of a {@code V_UNCOMPRESSED} track, or {@code null}.
         */
        byte[] colourSpace;

        /**
         * The codec configuration the track's packets last established, initially the track's.
         */
        byte[] latestConfig;

        /**
         * The parameter sets written in band before the key frames of an H.264 or HEVC track
         * whose configuration changed, or {@code null} while it has not.
         */
        List<byte[]> inBandSets;

        /**
         * The NAL unit length size of the packets after an in-band configuration change.
         */
        int inBandLengthSize = 4;

        /**
         * The NAL unit length size of the track's {@code CodecPrivate}.
         */
        int trackLengthSize = 4;

        /**
         * The sampling frequency of an audio track.
         */
        int sampleRate;

        /**
         * The channel count of an audio track.
         */
        int channels;

        /**
         * The Opus pre-skip in track time-base units, or {@code 0}.
         */
        long preSkip;

        /**
         * The part of the pre-skip the timestamps of the packets have taken off already, which the blocks get back: as
         * far as the first packet starts before zero. {@link Long#MIN_VALUE} before the first packet.
         */
        long lead = Long.MIN_VALUE;

        /**
         * Counts the samples the packets code, or {@code null} for Opus and AAC, which count their own, and for a codec
         * whose packets do not tell.
         */
        PacketSamples samples;

        /**
         * The number of samples every packet of an AAC track decodes to, at {@link #aacOutputRate},
         * or {@code 0} for another codec.
         */
        long aacFrameSamples;

        /**
         * The output sampling rate of an AAC track, or {@code 0} for another codec.
         */
        int aacOutputRate;

        /**
         * The codec delay in nanoseconds.
         */
        long codecDelayNanos;

        /**
         * The timestamp of the previous block in segment ticks.
         */
        long lastTicks;

        /**
         * The decoding time of the previous packet in microseconds.
         */
        long lastMicros;

        /**
         * Whether a cue point was recorded for this track in the open cluster.
         */
        boolean cuedInCluster;

        /**
         * Whether the track entry maps {@link #HDR10_PLUS_ADD_ID} to ITU-T T.35 metadata.
         */
        boolean hdr10PlusMapping;

        /**
         * Whether the track was declared after the header was written and its first packet was not queued yet.
         */
        boolean late;

        /**
         * Constructs the state of a track.
         *
         * @param track the declared track
         * @param number the track number
         * @param flags the entry flags
         */
        TrackState(Track track, int number, Set<TrackDisposition> flags) throws MediaException.Malformed {
            this.track = track;
            this.latestConfig = track.codecConfig().orElse(null);
            this.number = number;
            this.flags = flags;
            this.video = track.kind() == TrackKind.VIDEO;
            this.alpha = track instanceof VideoTrack videoTrack && videoTrack.hasAlpha();
            this.sparse = track.kind() == TrackKind.DATA;
            this.codecId = track.codec() == Codec.ASS && track.codecConfig()
                    .map(bytes -> AssScript.parse(TextFiles.decode(bytes)).isSsa()).orElse(false)
                    ? "S_TEXT/SSA" : WaveFormat.isAtracStructure(track.codec(), track.codecConfig().orElse(null))
                    ? "A_MS/ACM" : codecId(track.codec());
            this.trackType = video ? 1 : sparse ? TRACK_TYPE_SUBTITLE : 2;
            this.conversion = switch (track.codec()) {
                case PCM_S8 -> 1;
                case PCM_F32BE -> 4;
                case PCM_F64BE, PCM_S64BE -> 8;
                default -> 0;
            };
        }

        /**
         * Returns what takes back what the end of the file does to the track.
         *
         * @return puts the queue and the state of the last block back
         */
        Runnable undo() {
            var privateMark = this.privateMark;
            var privateOffset = this.privateOffset;
            var privateArea = this.privateArea;
            var codecPrivate = this.codecPrivate;
            var latestConfig = this.latestConfig;
            var inBandSets = this.inBandSets;
            var inBandLengthSize = this.inBandLengthSize;
            var lead = this.lead;
            var counted = samples == null ? 0 : samples.state();
            var lastTicks = this.lastTicks;
            var lastMicros = this.lastMicros;
            var cuedInCluster = this.cuedInCluster;
            var hdr10PlusMapping = this.hdr10PlusMapping;
            var queue = List.copyOf(this.queue);
            var encoded = encoder != null ? encoder.undo() : null;
            return () -> {
                if (encoded != null) {
                    encoded.run();
                }
                this.privateMark = privateMark;
                this.privateOffset = privateOffset;
                this.privateArea = privateArea;
                this.codecPrivate = codecPrivate;
                this.latestConfig = latestConfig;
                this.inBandSets = inBandSets;
                this.inBandLengthSize = inBandLengthSize;
                this.lastTicks = lastTicks;
                this.lead = lead;
                if (samples != null) {
                    samples.restore(counted);
                }
                this.lastMicros = lastMicros;
                this.cuedInCluster = cuedInCluster;
                this.hdr10PlusMapping = hdr10PlusMapping;
                this.queue.clear();
                this.queue.addAll(queue);
            };
        }

        /**
         * Returns the payload of a packet as the block stores it.
         *
         * @param packet a packet of this track
         * @return the packet's data, or the converted payload in {@link #scratch}; the first
         * {@code packet.size()} bytes hold the payload
         */
        byte[] blockData(Packet packet) {
            var data = packet.data();
            if (conversion == 0) {
                return data;
            }
            if (scratch.length < data.length) {
                scratch = new byte[data.length];
            }
            if (conversion == 1) {
                for (var index = 0; index < data.length; index++) {
                    scratch[index] = (byte) (data[index] ^ 0x80);
                }
                return scratch;
            }
            var whole = data.length - data.length % conversion;
            for (var sample = 0; sample < whole; sample += conversion) {
                for (var index = 0; index < conversion; index++) {
                    scratch[sample + index] = data[sample + conversion - 1 - index];
                }
            }
            System.arraycopy(data, whole, scratch, whole, data.length - whole);
            return scratch;
        }

        /**
         * Validates the handler of a data track and derives its codec identifier and track type.
         *
         * @throws IllegalArgumentException if the handler is absent or not a Matroska codec identifier of a track
         * that is neither video nor audio
         */
        private void configureData() {
            var handler = track instanceof DataTrack data ? data.handler().orElse(null) : null;
            if (handler == null || !isDataCodecId(handler)) {
                throw new IllegalArgumentException("data track " + track.id() + " needs a Matroska codec identifier as"
                        + " its handler, not " + handler);
            }
            codecId = handler;
            trackType = switch (handler.charAt(0)) {
                case 'S' -> TRACK_TYPE_SUBTITLE;
                case 'B' -> TRACK_TYPE_BUTTONS;
                default -> handler.startsWith("D_WEBVTT/") && !handler.equals("D_WEBVTT/METADATA")
                        ? TRACK_TYPE_SUBTITLE : TRACK_TYPE_METADATA;
            };
        }

        /**
         * Validates the track and derives its codec private data and audio parameters.
         *
         * @throws IllegalArgumentException if the track lacks what its codec needs
         * @throws MediaException.Malformed if the input is corrupt
         * @throws MediaException.Unsupported if the input uses a feature that is not supported
         */
        void configure() throws MediaException.Malformed, MediaException.Unsupported {
            var codec = track.codec();
            var config = track.codecConfig().filter(bytes -> bytes.length > 0).orElse(null);
            if (track.kind() == TrackKind.DATA) {
                switch (codec) {
                    case ASS -> codecPrivate = require(config);
                    case WEBVTT -> {
                        var header = WebVttText.header(config == null ? null : new String(config, StandardCharsets.UTF_8));
                        codecPrivate = options.docType() == MatroskaDocType.WEBM
                                || header.equals(WebVttText.DEFAULT_HEADER) ? null : header.getBytes(StandardCharsets.UTF_8);
                    }
                    case SUBRIP, PGS, BMP_SUBTITLE -> codecPrivate = null;
                    case HDMV_TEXT_SUBTITLE, USF -> codecPrivate = config;
                    case KATE -> codecPrivate = require(config);
                    case DATA -> {
                        configureData();
                        codecPrivate = config;
                    }
                    default -> throw new IllegalArgumentException("Matroska cannot carry " + codec.displayName());
                }
                return;
            }
            if (track instanceof VideoTrack videoTrack) {
                if (videoTrack.width() <= 0 || videoTrack.height() <= 0) {
                    throw new IllegalArgumentException("video track " + track.id() + " needs its frame size");
                }
                switch (codec) {
                    case H264, HEVC, THEORA -> codecPrivate = require(config);
                    case VVC -> codecPrivate = NalRecords.withoutVvcBoxHeader(require(config));
                    case AV1, MPEG4_PART2, MPEG1_VIDEO, MPEG2_VIDEO, FFV1, RV10, RV20, RV30, RV40 -> codecPrivate = config;
                    case VP9 -> codecPrivate = config == null ? null : vp9Features(config);
                    case RAW_VIDEO -> configureRaw(videoTrack, require(config));
                    default -> {
                    }
                }
                return;
            }
            var audio = (AudioTrack) track;
            sampleRate = audio.sampleRate();
            samples = switch (codec) {
                case MP2, MP3, VORBIS, AC3, EAC3 -> sampleRate > 0 ? PacketSamples.nominal(audio, (int) sampleRate) : null;
                default -> null;
            };
            channels = audio.layout().map(layout -> layout.channels()).orElse(0);
            switch (codec) {
                case OPUS -> {
                    codecPrivate = config != null ? config : opusHead(audio);
                    if (codecPrivate.length < 19 || !new String(codecPrivate, 0, 8, StandardCharsets.ISO_8859_1).equals("OpusHead")) {
                        throw new MediaException.Malformed("invalid OpusHead");
                    }
                    channels = codecPrivate[9] & 0xFF;
                    sampleRate = 48_000;
                    var skip = AudioConfigs.opusPreSkip(codecPrivate);
                    preSkip = OPUS_RATE.rescale(skip, track.timeBase());
                    codecDelayNanos = OPUS_RATE.rescale(skip, NANOSECONDS);
                }
                case VORBIS -> {
                    codecPrivate = require(config);
                    vorbisParameters(codecPrivate);
                }
                case AAC -> {
                    codecPrivate = require(config);
                    aacParameters(codecPrivate);
                }
                case FLAC -> {
                    codecPrivate = require(config);
                    if (codecPrivate.length < 42 || codecPrivate[0] != 'f' || codecPrivate[1] != 'L') {
                        throw new IllegalArgumentException("a FLAC track needs its fLaC marker and STREAMINFO block");
                    }
                    codecPrivate = AudioConfigs.flacContainerConfig(codecPrivate);
                    if (sampleRate == 0) {
                        sampleRate = (codecPrivate[18] & 0xFF) << 12 | (codecPrivate[19] & 0xFF) << 4 | (codecPrivate[20] & 0xF0) >> 4;
                    }
                    if (channels == 0) {
                        channels = ((codecPrivate[20] >> 1) & 7) + 1;
                    }
                }
                case ALAC -> {
                    AudioConfigs.AlacConfig parsed;
                    codecPrivate = AudioConfigs.alacConfig(require(config));
                    parsed = AudioConfigs.parseAlac(codecPrivate);
                    if (sampleRate == 0) {
                        sampleRate = parsed.sampleRate();
                    }
                    if (channels == 0) {
                        channels = parsed.channels();
                    }
                }
                case AMR_NB, AMR_WB -> {
                    var rate = codec == Codec.AMR_NB ? 8_000 : 16_000;
                    if (sampleRate != 0 && sampleRate != rate || channels > 1) {
                        throw new IllegalArgumentException(codec.displayName() + " track " + track.id()
                                + " must be mono at " + rate + " Hz");
                    }
                    sampleRate = rate;
                    channels = 1;
                    // the byte rates are those of the largest storage-format frames, 32 and 61 bytes per 20 ms
                    codecPrivate = codec == Codec.AMR_NB ? waveFormat(AMR_NB_TAG, 1, rate, 1600, 0)
                            : waveFormat(AMR_WB_TAG, 1, rate, 3050, 0);
                }
                case TTA, RA_144, RA_288, COOK, SIPR, ATRAC3, RALF -> codecPrivate = config;
                case ATRAC3PLUS -> {
                    if (!WaveFormat.isAtracStructure(codec, config)) {
                        throw new IllegalArgumentException("ATRAC3plus track " + track.id()
                                + " needs its WAVEFORMATEXTENSIBLE as its configuration");
                    }
                    codecPrivate = config;
                }
                case PCM_S64LE, PCM_S64BE -> {
                    if (sampleRate > 0 && channels > 0) {
                        var bFormat = audio.layout().filter(WaveFormat::isAmbisonicBFormat).isPresent();
                        var wave = new WaveFormat(WaveFormat.PCM, channels, sampleRate, (long) sampleRate * channels * 8,
                                channels * 8, 64, 64,
                                bFormat ? 0 : audio.layout().map(WaveFormat::channelMask).orElse(0L),
                                bFormat ? WaveFormat.SubFormat.AMBISONIC : WaveFormat.SubFormat.STANDARD, new byte[0]);
                        var out = new ByteWriter(wave.size(true));
                        wave.write(out, true);
                        codecPrivate = out.toByteArray();
                    }
                }
                default -> {
                }
            }
            if (sampleRate <= 0 || channels <= 0) {
                throw new IllegalArgumentException("audio track " + track.id() + " needs its sample rate and channel layout");
            }
            if (codec != Codec.OPUS && audio.skipSamples() > 0) {
                codecDelayNanos = Rational.timeBaseOf(sampleRate).rescale(audio.skipSamples(), NANOSECONDS);
            }
        }

        /**
         * Chooses how an uncompressed video track is stored: {@code V_UNCOMPRESSED} with the FourCC of its frame
         * layout as {@code ColourSpace}, for a layout no FourCC names, {@code V_MS/VFW/FOURCC} with the
         * {@code BITMAPINFOHEADER} of the bitmap, and otherwise {@code V_QUICKTIME} with the QuickTime sample
         * description of a layout that has its own sample entry type ({@code AVrp}, {@code b48r}, ...), as ffmpeg
         * stores them.
         *
         * @param video the track
         * @param config the track's configuration
         * @throws IllegalArgumentException if none of these stores the configuration's layout
         * @throws MediaException.Malformed if the configuration is corrupt
         * @throws MediaException.Unsupported if the configuration names a pixel format or layout version this
         * release does not know
         */
        private void configureRaw(VideoTrack video, byte[] config)
                throws MediaException.Malformed, MediaException.Unsupported {
            var format = RawVideoFormat.fromCodecConfig(config);
            var fourCc = RawVideoTags.fourCcOf(format, video.width());
            if (fourCc != null) {
                colourSpace = fourCc.getBytes(StandardCharsets.ISO_8859_1);
                return;
            }
            var header = RawVideoTags.bitmapInfo(format, video.width(), video.height());
            if (header != null) {
                codecId = "V_MS/VFW/FOURCC";
                codecPrivate = header;
                return;
            }
            var entry = RawVideoTags.sampleEntryOf(format, video.width());
            if (entry == null || entry.type().equals("raw ")) {
                throw new IllegalArgumentException("Matroska cannot store raw video frames of the layout " + format);
            }
            codecId = "V_QUICKTIME";
            codecPrivate = quickTimeDescription(video, (int) ByteArrays.u32be(entry.type().getBytes(
                    StandardCharsets.ISO_8859_1), 0), entry.type(), entry.depth(), null);
        }

        /**
         * Rejects a missing codec configuration.
         *
         * @param config the configuration, or {@code null}
         * @return {@code config}
         * @throws IllegalArgumentException if {@code config} is {@code null}
         */
        private byte[] require(byte[] config) {
            if (config == null) {
                throw new IllegalArgumentException(track.codec().displayName() + " track " + track.id()
                        + " needs its codec configuration");
            }
            return config;
        }

        /**
         * Builds the {@code CodecPrivate} of a {@code V_QUICKTIME} track of a codec without sample description
         * extensions: a QuickTime video sample description of 86 bytes, followed by a color table when there is
         * one.
         *
         * @param video the track
         * @param type the sample entry type
         * @param name the compressor name
         * @param depth the bits per pixel the description declares
         * @param colorTable the color table as QuickTime stores it, or {@code null} for none
         * @return the sample description
         */
        private static byte[] quickTimeDescription(VideoTrack video, int type, String name, int depth,
                byte[] colorTable) {
            var table = colorTable == null ? new byte[0] : colorTable;
            var buffer = ByteBuffer.allocate(86 + table.length);
            buffer.putInt(86 + table.length).putInt(type).put(new byte[6]).putShort((short) 1);
            buffer.putShort((short) 0).putShort((short) 0).putInt(0).putInt(0x200).putInt(0x200);
            buffer.putShort((short) video.width()).putShort((short) video.height());
            buffer.putInt(0x00480000).putInt(0x00480000).putInt(0).putShort((short) 1);
            var compressor = new byte[32];
            compressor[0] = (byte) name.length();
            System.arraycopy(name.getBytes(StandardCharsets.US_ASCII), 0, compressor, 1, name.length());
            buffer.put(compressor).putShort((short) depth).putShort((short) (table.length > 0 ? 0 : -1)).put(table);
            return buffer.array();
        }

        /**
         * Builds the {@code CodecPrivate} of an {@code A_MS/ACM} track: an 18-byte
         * {@code WAVEFORMATEX} without extra bytes.
         *
         * @param tag the format tag
         * @param channels the channel count
         * @param rate the sampling rate in hertz
         * @param byteRate the average number of bytes per second
         * @param bits the bits per sample, 0 for a compressed format
         * @return the structure
         */
        private static byte[] waveFormat(int tag, int channels, int rate, long byteRate, int bits) {
            var blockAlign = bits == 0 ? 1 : channels * bits / 8;
            var wave = new WaveFormat(tag, channels, rate, byteRate, blockAlign, bits, bits, 0,
                    WaveFormat.SubFormat.NONE, new byte[0]);
            var out = new ByteWriter(wave.size(true));
            wave.write(out, true);
            return out.toByteArray();
        }

        /**
         * Builds an {@code OpusHead} for channel mapping family 0.
         *
         * @param audio the track
         * @return the header
         * @throws IllegalArgumentException if the track has no layout or more than two channels
         */
        private static byte[] opusHead(AudioTrack audio) {
            int count = audio.layout().map(layout -> layout.channels()).orElse(0);
            if (count < 1 || count > 2) {
                throw new IllegalArgumentException("an Opus track of " + count + " channels needs its OpusHead");
            }
            var rate = audio.sampleRate() > 0 ? audio.sampleRate() : 48_000;
            var skip = Rational.timeBaseOf(rate).rescale(audio.skipSamples(), OPUS_RATE);
            if (skip > 0xFFFF) {
                throw new IllegalArgumentException("pre-skip " + skip + " does not fit an OpusHead");
            }
            var head = new byte[19];
            System.arraycopy("OpusHead".getBytes(StandardCharsets.ISO_8859_1), 0, head, 0, 8);
            head[8] = 1;
            head[9] = (byte) count;
            head[10] = (byte) skip;
            head[11] = (byte) (skip >> 8);
            head[12] = (byte) rate;
            head[13] = (byte) (rate >> 8);
            head[14] = (byte) (rate >> 16);
            head[15] = (byte) (rate >> 24);
            return head;
        }

        /**
         * Reads the rate and channel count of a track from its {@code AudioSpecificConfig} when
         * the track does not declare them.
         *
         * @param config the configuration
         * @throws IllegalArgumentException if the configuration is truncated or uses a reserved sampling frequency
         * index
         * @throws MediaException.Malformed if the input is corrupt
         */
        private void aacParameters(byte[] config) throws MediaException.Malformed {
            var parsed = AudioConfigs.parseAac(config);
            if (sampleRate == 0) {
                sampleRate = parsed.sampleRate();
            }
            if (channels == 0) {
                channels = parsed.channels();
            }
            aacOutputRate = parsed.outputRate();
            aacFrameSamples = (long) parsed.frameLength() * parsed.outputRate() / parsed.sampleRate();
        }

        /**
         * Reads the rate and channel count of a track from its Vorbis identification header when
         * the track does not declare them.
         *
         * @param config the Xiph-laced header packets
         * @throws MediaException.Malformed if the lacing does not hold three packets led by an identification header
         */
        private void vorbisParameters(byte[] config) throws MediaException.Malformed {
            var count = (config[0] & 0xFF) + 1;
            var offset = 1;
            for (var lace = 0; lace < count - 1; lace++) {
                while (offset < config.length && (config[offset] & 0xFF) == 255) {
                    offset++;
                }
                offset++;
            }
            if (count != 3 || offset + 16 > config.length || config[offset] != 1) {
                throw new MediaException.Malformed("invalid Vorbis headers");
            }
            if (channels == 0) {
                channels = config[offset + 11] & 0xFF;
            }
            if (sampleRate == 0) {
                sampleRate = (config[offset + 12] & 0xFF) | (config[offset + 13] & 0xFF) << 8 | (config[offset + 14] & 0xFF) << 16
                        | (config[offset + 15] & 0x7F) << 24;
            }
        }

        /**
         * Converts a {@code vpcC} record body to the VP9 {@code CodecPrivate} features.
         *
         * @param vpcc the record body: profile, level, bit depth and chroma byte, ...
         * @return the features: profile, level, bit depth and chroma subsampling, or {@code null} when the record is
         * too short
         */
        private static byte[] vp9Features(byte[] vpcc) {
            if (vpcc.length < 3) {
                return null;
            }
            return new byte[]{1, 1, vpcc[0], 2, 1, vpcc[1], 3, 1, (byte) ((vpcc[2] & 0xFF) >> 4), 4, 1, (byte) ((vpcc[2] >> 1) & 7)};
        }

        /**
         * Derives a missing AV1 or VP9 configuration from the first packet.
         *
         * @param first the track's first packet
         */
        void resolveConfig(Packet first) {
            var videoTrack = (track instanceof VideoTrack v) ? v : null;
            if (codecPrivate != null || !first.keyframe()) {
                return;
            }
            if (track.codec() == Codec.AV1) {
                codecPrivate = CodecConfigs.av1Config(first.data());
            } else if (track.codec() == Codec.VP9 && videoTrack != null) {
                var vpcc = CodecConfigs.vp9Config(first.data(), videoTrack.width(), videoTrack.height(),
                        videoTrack.color().orElse(null));
                codecPrivate = vpcc == null ? null : vp9Features(vpcc);
            }
        }

        /**
         * Writes the {@code TrackEntry} element.
         *
         * @param out the destination
         */
        void writeEntry(EbmlOutput out) {
            out.begin(EbmlIds.TRACK_ENTRY);
            out.unsigned(EbmlIds.TRACK_NUMBER, number);
            out.unsigned(EbmlIds.TRACK_UID, uid(number));
            out.unsigned(EbmlIds.TRACK_TYPE, trackType);
            out.unsigned(EbmlIds.FLAG_LACING, 0);
            var described = tags.track(track.id());
            var disposition = described.isPresent() ? described.get().disposition() : flags;
            out.unsigned(EbmlIds.FLAG_DEFAULT, disposition.contains(TrackDisposition.DEFAULT) ? 1 : 0);
            if (disposition.contains(TrackDisposition.FORCED)) {
                out.unsigned(EbmlIds.FLAG_FORCED, 1);
            }
            if (disposition.contains(TrackDisposition.HEARING_IMPAIRED)) {
                out.unsigned(EbmlIds.FLAG_HEARING_IMPAIRED, 1);
            }
            if (disposition.contains(TrackDisposition.VISUAL_IMPAIRED)) {
                out.unsigned(EbmlIds.FLAG_VISUAL_IMPAIRED, 1);
            }
            if (disposition.contains(TrackDisposition.DESCRIPTIONS)) {
                out.unsigned(EbmlIds.FLAG_TEXT_DESCRIPTIONS, 1);
            }
            if (disposition.contains(TrackDisposition.ORIGINAL)) {
                out.unsigned(EbmlIds.FLAG_ORIGINAL, 1);
            }
            if (disposition.contains(TrackDisposition.COMMENTARY)) {
                out.unsigned(EbmlIds.FLAG_COMMENTARY, 1);
            }
            var name = described.flatMap(TrackTags::name).orElse(null);
            if (name != null && !name.isEmpty()) {
                out.string(EbmlIds.NAME, name);
            }
            var language = track.language().filter(MatroskaMuxer::isLanguage).orElse("und");
            out.string(EbmlIds.LANGUAGE, language);
            var languageTag = track.languageTag().orElse(null);
            if (options.docType() == MatroskaDocType.MATROSKA && Languages.tagAddsTo(languageTag, language)) {
                out.string(EbmlIds.LANGUAGE_BCP47, languageTag);
            }
            out.string(EbmlIds.CODEC_ID, codecId);
            if (codecPrivate != null && indexed && (track.codec() == Codec.FLAC || track.codec() == Codec.ALAC)) {
                // an ALAC configuration keeps its length, so it needs no room to grow
                privateMark = out.mark();
                privateArea = EbmlOutput.elementLength(EbmlIds.CODEC_PRIVATE, codecPrivate.length)
                        + (track.codec() == Codec.FLAC ? PRIVATE_RESERVE : 0);
                writePrivate(out, codecPrivate, privateArea);
            } else if (codecPrivate != null) {
                out.binary(EbmlIds.CODEC_PRIVATE, codecPrivate);
            }
            if (alpha && !hdr10PlusMapping) {
                out.unsigned(EbmlIds.MAX_BLOCK_ADDITION_ID, ALPHA_ADD_ID);
            }
            if (hdr10PlusMapping) {
                out.unsigned(EbmlIds.MAX_BLOCK_ADDITION_ID, HDR10_PLUS_ADD_ID);
                out.begin(EbmlIds.BLOCK_ADDITION_MAPPING);
                out.unsigned(EbmlIds.BLOCK_ADD_ID_VALUE, HDR10_PLUS_ADD_ID);
                out.unsigned(EbmlIds.BLOCK_ADD_ID_TYPE, ITU_T_T35_ADD_ID_TYPE);
                out.end();
            }
            if (track instanceof VideoTrack video && options.docType() != MatroskaDocType.WEBM
                    && (track.codec() == Codec.H264 || track.codec() == Codec.HEVC || track.codec() == Codec.AV1)) {
                video.dolbyVision().ifPresent(configuration -> {
                    out.begin(EbmlIds.BLOCK_ADDITION_MAPPING);
                    out.unsigned(EbmlIds.BLOCK_ADD_ID_TYPE, DolbyVisionConfigs.configType(configuration));
                    out.binary(EbmlIds.BLOCK_ADD_ID_EXTRA_DATA, DolbyVisionConfigs.record(configuration));
                    out.end();
                });
            }
            if (codecDelayNanos > 0) {
                out.unsigned(EbmlIds.CODEC_DELAY, codecDelayNanos);
            }
            if (track.codec() == Codec.OPUS) {
                out.unsigned(EbmlIds.SEEK_PRE_ROLL, OPUS_SEEK_PRE_ROLL);
            }
            if (track instanceof VideoTrack videoTrack) {
                videoTrack.frameRate().ifPresent(rate -> {
                    var nanos = rate.invert().rescale(1, NANOSECONDS);
                    if (nanos > 0) {
                        out.unsigned(EbmlIds.DEFAULT_DURATION, nanos);
                    }
                });
                out.begin(EbmlIds.VIDEO);
                videoTrack.interlacing().ifPresent(scan -> {
                    out.unsigned(EbmlIds.FLAG_INTERLACED, scan.isInterlaced() ? 1 : 2);
                    if (scan.isInterlaced() && scan != Interlacing.INTERLACED) {
                        out.unsigned(EbmlIds.FIELD_ORDER, scan.code());
                    }
                });
                videoTrack.stereoMode().filter(mode -> options.docType() != MatroskaDocType.WEBM || webmStereo(mode))
                        .ifPresent(mode -> out.unsigned(EbmlIds.STEREO_MODE, mode.code()));
                if (alpha) {
                    out.unsigned(EbmlIds.ALPHA_MODE, 1);
                }
                if (colourSpace != null) {
                    out.binary(EbmlIds.COLOUR_SPACE, colourSpace);
                }
                out.unsigned(EbmlIds.PIXEL_WIDTH, videoTrack.width());
                out.unsigned(EbmlIds.PIXEL_HEIGHT, videoTrack.height());
                var crop = videoTrack.crop().filter(shown -> shown.fits(videoTrack.width(), videoTrack.height()))
                        .orElse(null);
                if (crop != null) {
                    writeCrop(out, EbmlIds.PIXEL_CROP_BOTTOM, crop.bottom());
                    writeCrop(out, EbmlIds.PIXEL_CROP_TOP, crop.top());
                    writeCrop(out, EbmlIds.PIXEL_CROP_LEFT, crop.left());
                    writeCrop(out, EbmlIds.PIXEL_CROP_RIGHT, crop.right());
                }
                var shownWidth = crop == null ? videoTrack.width() : videoTrack.width() - crop.left() - crop.right();
                var shownHeight = crop == null ? videoTrack.height() : videoTrack.height() - crop.top() - crop.bottom();
                videoTrack.sampleAspectRatio().ifPresent(aspect -> writeDisplaySize(out, shownWidth, shownHeight,
                        aspect));
                videoTrack.color().ifPresent(color -> writeColor(out, color));
                videoTrack.spherical().ifPresent(spherical -> writeProjection(out, spherical));
                out.end();
            } else if (!sparse) {
                if (aacFrameSamples > 0) {
                    // the frame duration lets a reader apply the DiscardPadding of a shortened last frame
                    out.unsigned(EbmlIds.DEFAULT_DURATION, Rational.timeBaseOf(aacOutputRate).rescale(aacFrameSamples,
                            NANOSECONDS));
                }
                out.begin(EbmlIds.AUDIO);
                out.floating(EbmlIds.SAMPLING_FREQUENCY, sampleRate);
                out.unsigned(EbmlIds.CHANNELS, channels);
                if (track.codec().isPcm() && codecId.startsWith("A_PCM/")) {
                    out.unsigned(EbmlIds.BIT_DEPTH, track.codec().pcmBitsPerSample().orElseThrow());
                }
                if (track instanceof AudioTrack audioTrack && track.codec() == Codec.TTA
                        && audioTrack.bitsPerSample() > 0) {
                    out.unsigned(EbmlIds.BIT_DEPTH, audioTrack.bitsPerSample());
                }
                out.end();
            }
            if (operation != null) {
                writeOperation(out);
            }
            if (encoder != null) {
                encoder.write(out);
            }
            out.end();
        }

        /**
         * Writes the {@code TrackOperation} of a virtual track, naming the tracks it combines by their
         * {@code TrackUID}.
         *
         * @param out the destination, inside the {@code TrackEntry}
         * @throws IllegalArgumentException if the operation names a track that was not declared, or the virtual track
         * itself
         */
        private void writeOperation(EbmlOutput out) {
            out.begin(EbmlIds.TRACK_OPERATION);
            if (!operation.planes().isEmpty()) {
                out.begin(EbmlIds.TRACK_COMBINE_PLANES);
                for (var plane : operation.planes()) {
                    out.begin(EbmlIds.TRACK_PLANE);
                    out.unsigned(EbmlIds.TRACK_PLANE_UID, operandUid(plane.trackId()));
                    out.unsigned(EbmlIds.TRACK_PLANE_TYPE, plane.type().code());
                    out.end();
                }
                out.end();
            }
            if (!operation.joinedTracks().isEmpty()) {
                out.begin(EbmlIds.TRACK_JOIN_BLOCKS);
                for (var joined : operation.joinedTracks()) {
                    out.unsigned(EbmlIds.TRACK_JOIN_UID, operandUid(joined));
                }
                out.end();
            }
            out.end();
        }

        /**
         * Returns the {@code TrackUID} of a track a {@code TrackOperation} names.
         *
         * @param trackId the identifier of the track
         * @return its UID
         * @throws IllegalArgumentException if the track was not declared, or is this virtual track
         */
        private long operandUid(int trackId) {
            var operand = find(trackId);
            if (operand == null || operand == this) {
                throw new IllegalArgumentException("the track operation of track " + track.id() + " names track "
                        + trackId + ", which is " + (operand == null ? "not declared" : "the virtual track itself"));
            }
            return uid(operand.number);
        }

        /**
         * Returns whether a WebM file can store a stereo mode: mono, the two side by side and the two top-bottom
         * packings.
         *
         * @param mode the stereo mode
         * @return {@code true} when the WebM {@code StereoMode} element accepts it
         */
        private static boolean webmStereo(StereoMode mode) {
            return switch (mode) {
                case MONO, SIDE_BY_SIDE_LEFT_FIRST, SIDE_BY_SIDE_RIGHT_FIRST, TOP_BOTTOM_LEFT_FIRST,
                     TOP_BOTTOM_RIGHT_FIRST -> true;
                default -> false;
            };
        }

        /**
         * Writes the {@code Projection} element of a spherical projection: its type, the payload of its
         * Spherical Video V2 box as {@code ProjectionPrivate}, and the angles of its pose that are not zero.
         *
         * @param out the destination, inside the {@code Video} element
         * @param spherical the projection
         */
        private static void writeProjection(EbmlOutput out, SphericalVideo spherical) {
            out.begin(EbmlIds.PROJECTION);
            out.unsigned(EbmlIds.PROJECTION_TYPE, SphericalBoxes.type(spherical.projection()));
            out.binary(EbmlIds.PROJECTION_PRIVATE, SphericalBoxes.payload(spherical.projection()));
            if (spherical.yaw() != 0) {
                out.floating(EbmlIds.PROJECTION_POSE_YAW, spherical.yaw());
            }
            if (spherical.pitch() != 0) {
                out.floating(EbmlIds.PROJECTION_POSE_PITCH, spherical.pitch());
            }
            if (spherical.roll() != 0) {
                out.floating(EbmlIds.PROJECTION_POSE_ROLL, spherical.roll());
            }
            out.end();
        }

        /**
         * Writes a {@code PixelCrop} element that is not zero.
         *
         * @param out the destination, inside the {@code Video} element
         * @param id the element identifier
         * @param amount the pixels the element removes
         */
        private static void writeCrop(EbmlOutput out, int id, int amount) {
            if (amount > 0) {
                out.unsigned(id, amount);
            }
        }

        /**
         * Writes the {@code DisplayWidth} and {@code DisplayHeight} of a sample aspect ratio, for the picture the
         * {@code PixelCrop} elements leave: in pixels, with the shown height, when the stretched width is a whole
         * number; otherwise as the display aspect ratio in lowest terms ({@code DisplayUnit} 3).
         *
         * @param out the destination, inside the {@code Video} element
         * @param shownWidth the width of the picture after the crop
         * @param shownHeight the height of the picture after the crop
         * @param aspect the sample aspect ratio
         */
        private static void writeDisplaySize(EbmlOutput out, int shownWidth, int shownHeight, Rational aspect) {
            var stretched = BigInteger.valueOf(shownWidth).multiply(BigInteger.valueOf(aspect.numerator()));
            var height = BigInteger.valueOf(shownHeight);
            var divisions = stretched.divideAndRemainder(BigInteger.valueOf(aspect.denominator()));
            if (divisions[1].signum() == 0 && divisions[0].bitLength() <= 63 && divisions[0].signum() > 0) {
                out.unsigned(EbmlIds.DISPLAY_WIDTH, divisions[0].longValue());
                out.unsigned(EbmlIds.DISPLAY_HEIGHT, shownHeight);
                return;
            }
            var tall = height.multiply(BigInteger.valueOf(aspect.denominator()));
            var gcd = stretched.gcd(tall);
            var width = stretched.divide(gcd);
            var shown = tall.divide(gcd);
            while (width.bitLength() > 63 || shown.bitLength() > 63) {
                width = width.shiftRight(1).max(BigInteger.ONE);
                shown = shown.shiftRight(1).max(BigInteger.ONE);
            }
            out.unsigned(EbmlIds.DISPLAY_WIDTH, width.longValue());
            out.unsigned(EbmlIds.DISPLAY_HEIGHT, shown.longValue());
            out.unsigned(EbmlIds.DISPLAY_UNIT, 3);
        }

        /**
         * Writes the {@code Colour} element of a color description: the matrix, the chroma siting,
         * the range, the transfer characteristics and the primaries, then the {@code MaxCLL} and
         * {@code MaxFALL} of its content light level and the {@code MasteringMetadata} of its
         * mastering display when present.
         *
         * <p>A siting on the bottom luma row, which {@code ChromaSitingVert} cannot express, keeps
         * only its horizontal position.
         *
         * @param out the destination
         * @param color the color description
         */
        private static void writeColor(EbmlOutput out, ColorInfo color) {
            out.begin(EbmlIds.COLOR);
            out.unsigned(EbmlIds.MATRIX_COEFFICIENTS, color.matrix().code());
            var siting = color.chromaSiting();
            var horizontal = switch (siting) {
                case LEFT, TOP_LEFT, BOTTOM_LEFT -> 1;
                case CENTER, TOP, BOTTOM -> 2;
                case UNSPECIFIED -> 0;
            };
            var vertical = switch (siting) {
                case TOP_LEFT, TOP -> 1;
                case LEFT, CENTER -> 2;
                case BOTTOM_LEFT, BOTTOM, UNSPECIFIED -> 0;
            };
            if (horizontal != 0) {
                out.unsigned(EbmlIds.CHROMA_SITING_HORZ, horizontal);
            }
            if (vertical != 0) {
                out.unsigned(EbmlIds.CHROMA_SITING_VERT, vertical);
            }
            out.unsigned(EbmlIds.RANGE, color.range() == ColorRange.FULL ? 2 : 1);
            out.unsigned(EbmlIds.TRANSFER_CHARACTERISTICS, color.transfer().code());
            out.unsigned(EbmlIds.PRIMARIES, color.primaries().code());
            color.contentLightLevel().ifPresent(level -> {
                out.unsigned(EbmlIds.MAX_CLL, level.maxContentLightLevel());
                out.unsigned(EbmlIds.MAX_FALL, level.maxFrameAverageLightLevel());
            });
            color.masteringDisplay().ifPresent(display -> {
                out.begin(EbmlIds.MASTERING_METADATA);
                out.floating(EbmlIds.PRIMARY_R_CHROMATICITY_X, display.red().x());
                out.floating(EbmlIds.PRIMARY_R_CHROMATICITY_Y, display.red().y());
                out.floating(EbmlIds.PRIMARY_G_CHROMATICITY_X, display.green().x());
                out.floating(EbmlIds.PRIMARY_G_CHROMATICITY_Y, display.green().y());
                out.floating(EbmlIds.PRIMARY_B_CHROMATICITY_X, display.blue().x());
                out.floating(EbmlIds.PRIMARY_B_CHROMATICITY_Y, display.blue().y());
                out.floating(EbmlIds.WHITE_POINT_CHROMATICITY_X, display.whitePoint().x());
                out.floating(EbmlIds.WHITE_POINT_CHROMATICITY_Y, display.whitePoint().y());
                out.floating(EbmlIds.LUMINANCE_MAX, display.maxLuminance());
                out.floating(EbmlIds.LUMINANCE_MIN, display.minLuminance());
                out.end();
            });
            out.end();
        }

        /**
         * Returns the decoding time of a packet in microseconds, the interleaving key.
         *
         * @param packet a packet of this track
         * @return the decoding time, or the previous packet's when the packet has no timestamp
         * @throws IllegalArgumentException if the timestamp does not fit in microseconds
         */
        long orderMicros(Packet packet) {
            var time = packet.dts() != Packet.NO_TIMESTAMP ? packet.dts() : packet.pts();
            if (time == Packet.NO_TIMESTAMP) {
                return lastMicros;
            }
            try {
                lastMicros = track.timeBase().toMicros(time);
            } catch (ArithmeticException exception) {
                throw new IllegalArgumentException("timestamp " + time + " of track " + track.id() + " is out of range", exception);
            }
            return lastMicros;
        }

        /**
         * Returns where a packet ends in segment ticks: its exact end in its own time base, unrounded, when its
         * timestamp and duration are known, otherwise its block timestamp plus its rounded duration.
         *
         * @param packet a packet of this track
         * @param ticks the block timestamp of the packet in segment ticks, shifted
         * @param shift the shift added to every block timestamp, in segment ticks
         * @return the end, in segment ticks
         */
        double endTicks(Packet packet, long ticks, long shift) {
            var time = packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts();
            if (time == Packet.NO_TIMESTAMP || packet.duration() <= 0) {
                return ticks + durationTicks(packet);
            }
            var timeBase = track.timeBase();
            var end = ((double) time + Math.max(0, lead) + packet.duration()) * timeBase.numerator() * segmentBase.denominator()
                    / ((double) timeBase.denominator() * segmentBase.numerator()) + shift;
            return Double.isFinite(end) ? Math.max(end, ticks) : ticks + durationTicks(packet);
        }

        /**
         * Learns from the first packet of the track whether its timestamps have taken the pre-skip off.
         *
         * @param packet a packet of this track, in the order they are written
         */
        void settleLead(Packet packet) {
            var time = packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts();
            if (lead == Long.MIN_VALUE && time != Packet.NO_TIMESTAMP) {
                lead = time >= 0 ? 0 : Math.min(preSkip, time == Long.MIN_VALUE + 1 ? Long.MAX_VALUE : -time);
            }
        }

        /**
         * Returns the block timestamp of a packet in segment ticks, before the global shift.
         *
         * @param packet a packet of this track
         * @return the presentation timestamp plus the {@link #lead}, or {@link Long#MIN_VALUE} when the packet has no
         * timestamp
         */
        long rawTicks(Packet packet) {
            var time = packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts();
            if (time == Packet.NO_TIMESTAMP) {
                return Long.MIN_VALUE;
            }
            try {
                return track.timeBase().rescale(saturatingAdd(time, Math.max(0, lead)), segmentBase);
            } catch (ArithmeticException exception) {
                return time < 0 ? Long.MIN_VALUE + 1 : Long.MAX_VALUE / 2;
            }
        }

        /**
         * Returns the duration of a packet in segment ticks.
         *
         * @param packet a packet of this track
         * @return the duration, or {@code 0} when unknown
         */
        long durationTicks(Packet packet) {
            if (packet.duration() <= 0) {
                return 0;
            }
            try {
                return track.timeBase().rescale(packet.duration(), segmentBase);
            } catch (ArithmeticException exception) {
                return 0;
            }
        }

        /**
         * Returns the {@code DiscardPadding} of an audio packet whose duration is shorter
         * than its coded duration, for the codecs whose packets tell the latter.
         *
         * <p>A duration equal to the coded duration rounded to the track's time base, as a time
         * base coarser than one sample gives every packet, is not shortened.
         *
         * @param packet a packet of this track
         * @return the padding in nanoseconds, or {@code 0}
         */
        long discardPadding(Packet packet) {
            if (packet.duration() <= 0) {
                if (samples != null) {
                    samples.count(packet);
                }
                return 0;
            }
            long coded;
            Rational base;
            if (samples != null) {
                coded = samples.count(packet);
                base = Rational.timeBaseOf(sampleRate);
                if (coded <= 0) {
                    return 0;
                }
            } else if (track.codec() == Codec.OPUS) {
                coded = opusSamples(packet.data());
                base = OPUS_RATE;
            } else if (aacFrameSamples > 0) {
                coded = aacFrameSamples;
                base = Rational.timeBaseOf(aacOutputRate);
            } else {
                return 0;
            }
            long kept;
            try {
                if (packet.duration() >= base.rescale(coded, track.timeBase())) {
                    return 0;
                }
                kept = track.timeBase().rescale(packet.duration(), base);
            } catch (ArithmeticException exception) {
                return 0;
            }
            if (packet.sideData().discardEnd() == 0 && packet.duration() + PlayedLength.rounding(track)
                    >= base.rescale(coded, track.timeBase())) {
                // a duration that the container of the input rounded leaves nothing out
                return 0;
            }
            return coded > kept ? base.rescale(coded - kept, NANOSECONDS) : 0;
        }
    }

    /**
     * Returns the number of 48 kHz samples an Opus packet codes, from its TOC byte (RFC 6716
     * section 3.1).
     *
     * @param packet the Opus packet, starting with its TOC byte
     * @return the sample count, or {@code 0} for an empty or malformed packet
     */
    static int opusSamples(byte[] packet) {
        if (packet.length == 0) {
            return 0;
        }
        var toc = packet[0] & 0xFF;
        var config = toc >> 3;
        int frame;
        if (config < 12) {
            frame = new int[]{480, 960, 1920, 2880}[config & 3];
        } else if (config < 16) {
            frame = (config & 1) == 0 ? 480 : 960;
        } else {
            frame = 120 << (config & 3);
        }
        var frames = switch (toc & 3) {
            case 0 -> 1;
            case 1, 2 -> 2;
            default -> packet.length < 2 ? 0 : packet[1] & 0x3F;
        };
        return frame * frames;
    }

    /**
     * Returns whether a string is a Matroska codec identifier a data track can carry.
     *
     * @param id the candidate
     * @return {@code true} for a capital letter other than {@code V} and {@code A}, an underscore,
     * and at least one printable ASCII character
     */
    private static boolean isDataCodecId(String id) {
        if (id.length() < 3 || id.charAt(1) != '_') {
            return false;
        }
        var prefix = id.charAt(0);
        if (prefix < 'A' || prefix > 'Z' || prefix == 'V' || prefix == 'A') {
            return false;
        }
        for (var index = 2; index < id.length(); index++) {
            var c = id.charAt(index);
            if (c < 0x21 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns whether a string is a plausible ISO 639-2 code.
     *
     * @param language the candidate
     * @return {@code true} for three lowercase ASCII letters
     */
    private static boolean isLanguage(String language) {
        if (language.length() != 3) {
            return false;
        }
        for (var index = 0; index < 3; index++) {
            var c = language.charAt(index);
            if (c < 'a' || c > 'z') {
                return false;
            }
        }
        return true;
    }

    /**
     * Derives a non-zero {@code TrackUID} from a track number.
     *
     * @implNote This implementation mixes the number with the SplitMix64 finalizer, so UIDs look random yet stay
     * reproducible.
     *
     * @param number the track number
     * @return the UID, non-zero
     */
    private static long uid(int number) {
        var z = number * 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        z ^= z >>> 31;
        return (z & 0x7FFFFFFFFFFFFFFFL) | 1;
    }
}
