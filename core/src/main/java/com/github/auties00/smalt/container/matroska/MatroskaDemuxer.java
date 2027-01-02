package com.github.auties00.smalt.container.matroska;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.DecryptionKeys;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.AttachedPicture;
import com.github.auties00.smalt.container.Attachment;
import com.github.auties00.smalt.container.Chapter;
import com.github.auties00.smalt.container.ChapterEdition;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.Timecode;
import com.github.auties00.smalt.container.internal.AacExtensions;
import com.github.auties00.smalt.container.internal.AdpcmBlocks;
import com.github.auties00.smalt.container.internal.Annotations;
import com.github.auties00.smalt.container.internal.SeekFilter;
import com.github.auties00.smalt.container.internal.TimecodeTags;
import com.github.auties00.smalt.container.internal.SeekIndex;
import com.github.auties00.smalt.container.internal.SeekTimes;
import com.github.auties00.smalt.internal.codec.PacketSamples;
import com.github.auties00.smalt.internal.codec.PacketTimes;
import com.github.auties00.smalt.internal.codec.VorbisBlocks;
import com.github.auties00.smalt.internal.io.Backlog;
import com.github.auties00.smalt.internal.io.ForwardOnlySource;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.io.SourceBytes;
import com.github.auties00.smalt.internal.io.SourceReader;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.subtitle.WebVttSamples;
import com.github.auties00.smalt.internal.tags.Ebml;
import com.github.auties00.smalt.internal.tags.EbmlIds;
import com.github.auties00.smalt.internal.tags.MatroskaTags;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;
import com.github.auties00.smalt.track.PacketSideData;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;
import com.github.auties00.smalt.track.VideoTrack;

import java.io.EOFException;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Demuxes Matroska and WebM files, per RFC 8794 (EBML) and RFC 9559 (Matroska).
 *
 * <p>The constructor checks the EBML header ({@code DocType} {@code matroska} or {@code webm}),
 * enters the first {@code Segment} (known or unknown size), and reads the {@code Info},
 * {@code Tracks} and {@code Tags} that precede the first {@code Cluster}, following the
 * {@code SeekHead} to the ones stored after the clusters. {@link #read()} then streams the
 * clusters: {@code SimpleBlock}s and {@code BlockGroup}s (whose {@code ReferenceBlock} marks a
 * non-key frame and whose {@code BlockDuration} gives the duration) become one packet per frame,
 * Xiph, EBML and fixed-size lacing are split, and frames after the first of a lace get the block
 * timestamp plus the frame duration ({@code DefaultDuration}, or the {@code BlockDuration} divided
 * among the frames), or, when neither is known, the durations the TOCs of the Opus frames before
 * them give and no timestamp for other codecs. A frame of an IMA or Microsoft ADPCM
 * {@code A_MS/ACM} track that holds several blocks of its format's block alignment becomes one packet per
 * block, timed in samples from the frame's timestamp. An {@code A_MS/ACM} track of the ATRAC9
 * {@code WAVEFORMATEXTENSIBLE} sub-format is an ATRAC9 track configured with the configuration word of its extra
 * bytes, an {@code A_MS/ACM} track of a Windows Media Audio format tag, of the ATRAC3 tag {@code 0x0270} or of the
 * ATRAC3plus sub-format a WMA, ATRAC3 or ATRAC3plus track configured with the whole {@code WAVEFORMATEX} (or
 * {@code WAVEFORMATEXTENSIBLE}), and {@code A_ATRAC/AT1} an ATRAC1 track. Opus frames without a declared
 * duration get the duration of their TOC, and a positive {@code DiscardPadding} shortens the
 * duration of the frame it trims and is reported as its {@link PacketSideData#discardEnd()}, a
 * negative one as its {@link PacketSideData#discardStart()}. The {@code SimpleBlock} discardable
 * flag and the invisible flag become {@link PacketFlag#DISCARDABLE} and {@link PacketFlag#DISCARD};
 * {@code BlockAdditions} become side data of the block's frames: an ITU-T T.35 HDR10+ message
 * under {@code BlockAddID} 4 as {@link PacketSideData#hdr10Plus()}, the alpha frame under
 * {@code BlockAddID} 1 of a video track whose {@code AlphaMode} is 1 (reported as
 * {@link VideoTrack#hasAlpha()}) as {@link PacketSideData#alphaFrame()}, anything else under the
 * {@link PacketSideData#extra()} key {@code "matroska:BlockAdditional:<id>"}. Text subtitle
 * tracks are {@link Codec#SUBRIP} ({@code S_TEXT/UTF8}), {@link Codec#ASS}
 * ({@code S_TEXT/ASS}, {@code S_TEXT/SSA}) and {@link Codec#WEBVTT} ({@code S_TEXT/WEBVTT} and
 * the WebM {@code D_WEBVTT} codecs); WebVTT blocks are returned in the {@link Codec#WEBVTT} packet
 * form, the identifier and settings moved from the block addition or the block's leading lines to
 * the side data. Bitmap subtitle tracks are {@link Codec#PGS} ({@code S_HDMV/PGS}),
 * {@link Codec#DVB_SUBTITLE} ({@code S_DVBSUB}, its five-byte {@code CodecPrivate} turned into a subtitling
 * descriptor entry), {@link Codec#DVD_SUBTITLE} ({@code S_VOBSUB}, the VobSub index header as configuration) and
 * {@link Codec#BMP_SUBTITLE} ({@code S_IMAGE/BMP}); {@code S_HDMV/TEXTST}, {@code S_KATE} and {@code S_TEXT/USF}
 * tracks are {@link Codec#HDMV_TEXT_SUBTITLE}, {@link Codec#KATE} and {@link Codec#USF}, configured with their
 * {@code CodecPrivate};
 * {@code V_MPEG1} and {@code V_MPEG2} tracks are {@link Codec#MPEG1_VIDEO} and {@link Codec#MPEG2_VIDEO},
 * {@code A_MLP} and {@code A_TTA1} tracks {@link Codec#MLP} and {@link Codec#TTA}, and the RealMedia codecs
 * ({@code V_REAL/RV10} to {@code V_REAL/RV40}, {@code A_REAL/14_4} or mkvmerge's {@code A_REAL/LPCJ},
 * {@code A_REAL/28_8}, {@code A_REAL/COOK}, {@code A_REAL/SIPR}, {@code A_REAL/ATRC}, {@code A_REAL/RALF}) the
 * {@link Codec#RV10} to {@link Codec#RV40}, {@link Codec#RA_144}, {@link Codec#RA_288}, {@link Codec#COOK},
 * {@link Codec#SIPR}, {@link Codec#ATRAC3} and {@link Codec#RALF} tracks, configured with their
 * {@code CodecPrivate}. The {@code TrackOperation} of a virtual track is {@link #trackOperation(int)}, and the
 * {@code TagBinary} values of the tags {@link #binaryMetadata()} and {@link #binaryTrackMetadata(int)}. Clusters
 * of unknown
 * size (live WebM)
 * end at the next top-level element. The editions of {@code Chapters} that are not hidden become
 * {@link #chapterEditions()} (with their nested chapters and the title of each {@code ChapterDisplay} in each
 * of its languages, hidden chapters left out), and the default one {@link #chapters()}; the edition
 * {@link DemuxerOptions#edition()} names is reported as the default one instead. Attachments whose
 * media type is an image become {@link #attachedPictures()} (a file named like {@code cover.jpg} as the front
 * cover), and the other attachments {@link #attachments()}. A {@code TIMECODE} tag of the segment, or of the
 * first video track, becomes {@link #timecode()}, counted at that track's frame rate rounded up (at 30 frames
 * per second for a drop-frame address when the track declares no rate). Track
 * names and the tags that target one track become {@link #trackMetadata(int)}. A video track's
 * {@code DisplayWidth} and {@code DisplayHeight}, against its pixel size after the
 * {@code PixelCrop} elements and in any known {@code DisplayUnit}, give its sample aspect ratio, the
 * {@code PixelCrop} elements its {@link VideoTrack#crop() crop},
 * {@code FlagInterlaced} with {@code FieldOrder} its scan, {@code StereoMode} its stereo mode, and a
 * {@code Projection} of a spherical type, with its {@code ProjectionPrivate} and pose, its spherical
 * projection; the roll, yaw and pitch of a rectangular {@code Projection} are its orientation, a yaw or pitch of
 * 180 degrees mirroring it
 * ({@link VideoTrack#sampleAspectRatio()}, {@link VideoTrack#interlacing()},
 * {@link VideoTrack#stereoMode()}, {@link VideoTrack#spherical()}). The {@code BlockAddIDExtraData} of an H.264,
 * HEVC or AV1 track's {@code BlockAdditionMapping} of type {@code dvcC}, {@code dvvC} or {@code dvwC} is its
 * {@link VideoTrack#dolbyVision() Dolby Vision configuration}.
 *
 * <p>An edition of ordered chapters ({@code EditionFlagOrdered}) and a chain of hard-linked segments ({@code PrevUUID},
 * {@code NextUUID}) define a virtual timeline (RFC 9559 sections 17 and 20.1.3), which the demuxer presents when
 * {@link DemuxerOptions#virtualTimeline()} is set, as it is by default. The played edition is the one
 * {@link DemuxerOptions#edition()} names, or the default edition. When it is ordered, its chapters play in their stored
 * order, each from its {@code ChapterTimeStart} to its {@code ChapterTimeEnd}: a chapter with nested chapters plays
 * them instead of its own span, a chapter whose {@code ChapterFlagEnabled} is 0 plays nothing, hidden chapters play,
 * and a chapter without end plays to the end of its segment. A chapter with a {@code ChapterSegmentUUID} plays that
 * span of the named segment, and with a {@code ChapterSegmentEditionUID} that edition of the named segment instead (all
 * of the segment when the edition is not ordered); nested chapters without a {@code ChapterSegmentUUID} play the
 * segment of their parent. The other segments are files the {@link DemuxerOptions#dataReferences()} resolver supplies
 * for a {@link com.github.auties00.smalt.io.DataReference.Kind#MATROSKA_SEGMENT} reference (every one is opened when
 * the demuxer is created, and closed when it is closed); chapters whose segment it does not supply, or that link
 * editions in a cycle, play nothing, and when no chapter of the edition plays, the segment is presented as stored.
 * Without an ordered edition, a segment with a {@code PrevUUID} or {@code NextUUID} plays with the segments of its
 * chain the resolver supplies, from the first, each whole and with its timestamps as stored, which continue those of
 * the segment before it (a {@code NextUUID} taking precedence over the {@code PrevUUID} of the segment it names, and a
 * segment without {@code NextUUID} followed by the one whose {@code PrevUUID} names it, which the resolver supplies for
 * a {@link com.github.auties00.smalt.io.DataReference.Kind#MATROSKA_NEXT_SEGMENT} reference). The tracks are those of
 * the file's own segment: a track of another segment feeds the track of the same number, kind and codec, or else the
 * next unmatched track of its kind and codec, and its packets carry its codec configuration as
 * {@link PacketSideData#newCodecConfig()} where it changes.
 *
 * <p>On a virtual timeline every part plays its segment from the key frame at or before its start: video frames that
 * end at or before the start are returned flagged {@link PacketFlag#DISCARD}, and so are the audio frames before it
 * that rebuild the decoder state (counted per codec as for the edits of an MP4 track: none for PCM, FLAC and ALAC, 80
 * ms for Opus, two packets for AAC, one for most other codecs), while the other frames that end at or before it are not
 * returned; video and data frames that straddle it are cut to it, and audio frames that straddle it keep their
 * timestamp and carry the samples before it as their {@link PacketSideData#discardStart()}. A frame presented at or
 * after the end of the part is not returned, except a frame of a track whose frames are stored out of presentation
 * order (H.264, HEVC, MPEG-4 Part 2, MPEG-1 and MPEG-2 video) that a later frame before the end follows, which is
 * returned flagged {@link PacketFlag#DISCARD}; an audio frame straddling the end carries the samples after it as its
 * {@link PacketSideData#discardEnd()} and a video or data frame straddling it is cut. The bounds of a part are the
 * times its samples play, which for audio lie the codec delay of the track (the Opus pre-skip, {@code CodecDelay})
 * after the block timestamps: each audio part presents the samples played between its bounds, after the priming the
 * decoder drops once, at the start of the timeline, as {@link AudioTrack#skipSamples()} or the Opus header gives it;
 * the {@code skipSamples} of an audio track other than Opus is the codec delay of the segment the first part reads.
 * Timestamps are those of the timeline, decoding timestamps never decrease, and a discarded video or data frame has a
 * negative presentation timestamp, which no presented frame has. A seek within a hard-linked segment before its first
 * key frame reads from the last key frames of the segment before. The parts read at most four times the size of their
 * segments, or 4 MiB when that is more, between seeks. The duration, the track durations and the chapters are those of
 * the timeline: {@link #chapterEditions()} holds the played edition alone, flagged as the default and not ordered, its
 * chapters (the visible ones, nested as stored, the visible chapters nested in a hidden one in its place) spanning the
 * parts they play; a hard-linked chain reports the chapters of the default edition of each of its segments.
 *
 * <p>Seeking uses the {@code Cues}, read on the first {@link #seek(long)}: the cue points of the first video track (of
 * any track when there is no video) name the cluster holding the last key frame at or before the target. Without usable
 * cues, the clusters are scanned once, reading only element headers, block headers and cluster timestamps, into an
 * index of the clusters and the first key frame of that track in each. A key frame within a second before the target
 * makes the seek start at the cluster a second before the target, since a muxer that starts clusters at key frames
 * stores the audio that straddles a key frame in an earlier cluster. From the chosen cluster every track then restarts
 * at its last key frame at or before the target, as {@link SeekFilter} describes. Timestamps keep the precision of
 * {@code TimestampScale} (a millisecond by default).
 *
 * <p>Video and data timestamps are in the segment time base ({@code TimestampScale} nanoseconds, a
 * millisecond by default). Audio tracks use the sample period instead (1/48000 for Opus,
 * 1/{@code SamplingFrequency} otherwise), so that a {@code DiscardPadding} or a
 * {@code DefaultDuration} converts to an exact number of samples; their block timestamps are
 * rescaled to it, keeping the rounding of the stored timestamps. Timestamps are the block
 * timestamps as stored: Matroska stores presentation timestamps only,
 * so the decoding timestamp of codecs that reorder frames (H.264, HEVC, VVC, MPEG-4 Part 2, MPEG-1 and MPEG-2
 * video) is {@link Packet#NO_TIMESTAMP}, and equals the presentation timestamp for every other track. The
 * {@code CodecDelay} of an audio track is reported as {@link AudioTrack#skipSamples()} rather
 * than subtracted from the timestamps, except for Opus, whose pre-skip already signals it in band.
 * An AAC track whose {@code SamplingFrequency} is the rate of the AAC core while spectral band
 * replication doubles it (HE-AAC without an {@code OutputSamplingFrequency}), or whose parametric
 * stereo turns a mono core into stereo, is described by the format its first frame decodes to
 * through the registered AAC decoder, as players do: the constructor reads ahead to that frame,
 * and {@link #read()} returns the frames read on the way first. The track keeps its time base,
 * and its {@code CodecDelay} skip is rescaled to the decoded rate.
 * Frames of tracks with {@code ContentEncodings} are decoded: header stripping prepends the
 * stripped bytes, and zlib, bzlib and LZO1X decompress, bounded by the allocation limit; the frames of tracks
 * encrypted with the WebM AES-CTR encryption are decrypted with {@link DemuxerOptions#decryptionKeys()}. A track
 * encrypted otherwise (another {@code ContentEncAlgo} or AES mode, whose frame layout no specification defines), or
 * whose codec private data is encrypted, raises {@link MediaException.Unsupported}, as does an encrypted track
 * without keys.
 *
 * <p>Damage inside a cluster (an invalid element header, or an element that overruns its cluster)
 * makes the demuxer resynchronize at the next {@code Cluster} identifier, and junk before the
 * first cluster is skipped up to the next top-level element; a block with an invalid lace is
 * skipped; a file cut short inside a block returns the blocks before it, then {@link #read()} raises
 * {@link MediaException.Malformed}. Every element read into memory is bounded by the {@link MediaLimits}, and
 * master elements are parsed to a bounded depth.
 *
 * <p>A source that reads its input once, front to back (a stream), is told before every element
 * which bytes are no longer needed, except on a virtual timeline, whose parts may go back in it. The header
 * elements stored after the clusters (tags, chapters, attachments) are read only when they lie within the
 * source's memory budget; {@code Tracks} is always read.
 */
public final class MatroskaDemuxer implements Demuxer {
    /**
     * The {@code SimpleBlock} flag marking a frame no other frame depends on.
     */
    private static final int DISCARDABLE = 0x01;

    /**
     * The block flag marking a frame that is decoded but not shown.
     */
    private static final int INVISIBLE = 0x08;

    /**
     * The extra side data key of the {@code BlockAdditional} of {@code BlockAddID} 1.
     */
    private static final String ALPHA_ADDITION = "matroska:BlockAdditional:1";

    /**
     * The size of the buffer of the underlying reader.
     */
    private static final int READ_BUFFER = 256 * 1024;

    /**
     * The time base of Opus TOC durations, which count 48 kHz samples whatever the coded rate.
     */
    private static final Rational OPUS_RATE = Rational.timeBaseOf(48_000);

    /**
     * The largest header element ({@code Info}, {@code Tracks}, {@code Tags}, {@code SeekHead})
     * read into memory.
     */
    private static final int MAX_HEADER_ELEMENT = 64 << 20;

    /**
     * The distance before a seek target within which a key frame makes the seek start that far before the target,
     * in microseconds: longer than any audio block.
     */
    private static final long LOOKBACK_MICROS = 1_000_000;

    /**
     * The largest number of frames read ahead to find the first frame of an AAC track whose
     * output format is refined.
     */
    private static final int MAX_PEEKED_FRAMES = 512;

    /**
     * The largest number of frames of a Vorbis track examined to find out what its timestamps name.
     */
    private static final int MAX_VORBIS_FRAMES = 96;

    /**
     * The largest number of elements a scan for the next cluster walks.
     */
    private static final int MAX_SCANNED_ELEMENTS = 1 << 16;

    /**
     * The largest number of further {@code SeekHead} elements followed from the first.
     */
    private static final int MAX_SEEK_HEADS = 8;

    /**
     * The deepest nesting of {@code SimpleTag} elements followed.
     */
    private static final int MAX_TAG_DEPTH = 8;

    /**
     * The largest number of attachments kept.
     */
    private static final int MAX_ATTACHMENTS = 4096;

    /**
     * The number of seconds between 1970-01-01 and 2001-01-01, the Matroska date epoch.
     */
    private static final long EPOCH_2001_SECONDS = 978307200L;

    /**
     * The formatter of creation times: ISO 8601 in UTC with microseconds.
     */
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withZone(ZoneOffset.UTC);

    /**
     * The source being demuxed.
     */
    private final MediaSource source;

    /**
     * The limits applied to every size read from the source.
     */
    private final MediaLimits limits;

    /**
     * The buffered reader positioned at the next element.
     */
    private final SourceReader<IOException, InterruptedException> reader;

    /**
     * The source size sampled at construction, or {@code -1} when unknown.
     */
    private final long sourceSize;

    /**
     * The {@code DocType} of the EBML header.
     */
    private final MatroskaDocType docType;

    /**
     * The public track descriptions, in file order, with the durations of the virtual timeline.
     */
    private final List<Track> tracks;

    /**
     * The track descriptions of the segment as stored.
     */
    private final List<Track> rawTracks;

    /**
     * The parsed track entries keyed by track number.
     */
    private final Map<Long, MatroskaTrackEntry> byNumber;

    /**
     * The numbers {@link State#vorbis} holds of each track.
     */
    private static final int VORBIS_FIELDS = 3;

    /**
     * The number of Vorbis tracks with a place in {@link State#vorbis}.
     */
    private int vorbisTracks;

    /**
     * The container-level metadata tags.
     */
    private final Map<String, String> metadata;

    /**
     * The presentation duration in microseconds, or {@code -1}.
     */
    private final long durationMicros;

    /**
     * The duration of the segment as stored in nanoseconds, or {@code -1}.
     */
    private final long rawDurationNanos;

    /**
     * The {@code SegmentUUID} as hexadecimal digits, or {@code null}.
     */
    private final String segmentUuid;

    /**
     * The {@code PrevUUID} as hexadecimal digits, or {@code null}.
     */
    private final String prevUuid;

    /**
     * The {@code NextUUID} as hexadecimal digits, or {@code null}.
     */
    private final String nextUuid;

    /**
     * The {@code PrevFilename}, or empty.
     */
    private final String prevFilename;

    /**
     * The {@code NextFilename}, or empty.
     */
    private final String nextFilename;

    /**
     * Every edition of the {@code Chapters}, hidden ones included, as playback reads them.
     */
    private final List<MatroskaTags.EditionEntry> editionEntries;

    /**
     * The visible editions as stored.
     */
    private final List<ChapterEdition> rawEditions;

    /**
     * The virtual timeline presented, or {@code null} when the segment is presented as stored.
     */
    private final MatroskaTimeline timeline;

    /**
     * The source this demuxer opened and closes, or {@code null}.
     */
    private final MediaSource ownedSource;

    /**
     * Whether a source read once keeps every byte, since a virtual timeline may go back in it.
     */
    private boolean retained;

    /**
     * What changes while the demuxer reads.
     */
    private static final class State implements ReaderState<State> {
        /**
         * The number of frame payload bytes read from the segment, whether returned or dropped.
         */
        private long frameBytes;

        /**
         * The offset below which a source read once no longer holds its bytes.
         */
        private long releasedTo;

        /**
         * Whether the reader is inside a cluster.
         */
        private boolean inCluster;

        /**
         * The absolute end offset of the current cluster, or {@code -1} when its size is unknown.
         */
        private long clusterEnd;

        /**
         * The timestamp of the current cluster.
         */
        private long clusterTimestamp;

        /**
         * The frames read but not yet returned: those of the last block, or, while the constructor
         * looks for the first frame of a track, those of every block read so far.
         */
        private final Backlog<Packet> queue = new Backlog<>();

        /**
         * Whether the end of the segment was reached.
         */
        private boolean finished;

        /**
         * The filter trimming the packets read after a seek, or {@code null}.
         */
        private SeekFilter filter;

        /**
         * The last packet read of each Vorbis track, {@link #VORBIS_FIELDS} numbers from that of its
         * {@link MatroskaTrackEntry#vorbisSlot} on: its block size, or -1 before the first packet, the time its sound
         * starts at in samples, or {@link Packet#NO_TIMESTAMP}, and how long it lasts, or -1 when the packet before
         * it is not known.
         */
        private long[] vorbis = new long[0];

        /**
         * Whether reading began behind the first cluster, where the packet before the first one is not known.
         */
        private boolean jumped;

        /**
         * The Vorbis packet whose block may be stamped late, held in {@link #queue} until the next packet of its track
         * tells, or {@code null}.
         */
        private LateVorbis late;

        @Override
        public void copyFrom(State from) {
            frameBytes = from.frameBytes;
            releasedTo = from.releasedTo;
            inCluster = from.inCluster;
            clusterEnd = from.clusterEnd;
            clusterTimestamp = from.clusterTimestamp;
            queue.copyFrom(from.queue);
            finished = from.finished;
            filter = from.filter;
            if (vorbis.length != from.vorbis.length) {
                vorbis = new long[from.vorbis.length];
            }
            System.arraycopy(from.vorbis, 0, vorbis, 0, vorbis.length);
            jumped = from.jumped;
            late = from.late;
        }
    }

    /**
     * Runs the calls of this demuxer, which an interrupt leaves as it was.
     */
    private final ReaderCalls<State> calls;

    /**
     * The state {@link #calls} saves.
     */
    private final State state;

    /**
     * The segment time base, {@code TimestampScale} nanoseconds, in which block timestamps and
     * {@code BlockDuration} are expressed.
     */
    private final Rational segmentBase;

    /**
     * The absolute offset of the first byte after the segment, or {@link Long#MAX_VALUE} when the
     * segment size is unknown.
     */
    private final long segmentEnd;

    /**
     * The frames of the element being read, which join {@link State#queue} when all of them are there.
     */
    private final List<Packet> unpacked = new ArrayList<>();

    /**
     * The absolute offset of the segment payload, to which {@code SeekHead} and {@code Cues}
     * positions are relative.
     */
    private final long segmentStart;

    /**
     * The absolute offset of the first {@code Cluster}, or {@code -1} when there is none.
     */
    private final long firstCluster;

    /**
     * The absolute offset of the {@code Cues}, or {@code -1} when the headers do not locate them.
     */
    private final long cuesPosition;

    /**
     * The track number cue points and the cluster scan follow: the first video track, or
     * {@code -1} when there is none.
     */
    private final long referenceTrack;

    /**
     * The visible chapter editions.
     */
    private final List<ChapterEdition> editions;

    /**
     * The chapters of the default edition.
     */
    private final List<Chapter> chapters;

    /**
     * The attached pictures.
     */
    private final List<AttachedPicture> pictures;

    /**
     * The attachments that are not pictures.
     */
    private final List<Attachment> attachments;

    /**
     * The timecode of the {@code TIMECODE} tag, or {@code null}.
     */
    private final Timecode timecode;

    /**
     * The tags of each track, by track identifier.
     */
    private final Map<Integer, Map<String, String>> trackTags;

    /**
     * The global tags whose value is a {@code TagBinary}.
     */
    private final Map<String, byte[]> binaryMetadata;

    /**
     * The tags of each track whose value is a {@code TagBinary}, by track identifier.
     */
    private final Map<Integer, Map<String, byte[]>> trackBinaryTags;

    /**
     * The {@code TrackOperation} of each virtual track, by track identifier.
     */
    private final Map<Integer, MatroskaTrackOperation> operations;

    /**
     * Whether {@link #cueTimes} was loaded.
     */
    private boolean cuesLoaded;

    /**
     * The cue times of the usable cue points, in segment ticks and increasing order, or
     * {@code null} when the file has no usable cues.
     */
    private long[] cueTimes;

    /**
     * The absolute cluster offsets matching {@link #cueTimes}.
     */
    private long[] cuePositions;

    /**
     * The clusters found by scanning, by cluster timestamp: offset, whether the cluster holds a
     * key frame of {@link #referenceTrack} (state {@code 1}), and that key frame's timestamp
     * relative to the cluster (extra).
     */
    private SeekIndex clusterIndex;

    /**
     * The absolute offset where the cluster scan resumes, or {@code -1} once it reached the end.
     */
    private long scanPosition;

    /**
     * The reader the cluster scan and the cue loading use, allocated on first use.
     */
    private SourceReader<IOException, InterruptedException> scanner;

    /**
     * Constructs a demuxer over {@code source} with {@link DemuxerOptions#defaults()}.
     *
     * @param source the input, not closed by this demuxer
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the file is not a Matroska file or its headers are corrupt
     * @throws MediaException.Unsupported if the {@code DocType} is neither {@code matroska} nor {@code webm}, or a
     * track is encrypted or compressed with an unsupported algorithm
     * @throws MediaException.MissingKey if a track is encrypted and the options give no decryption key
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public MatroskaDemuxer(MediaSource source) throws IOException, MediaException, InterruptedException {
        this(source, DemuxerOptions.defaults());
    }

    /**
     * Constructs a demuxer over {@code source} that enforces the limits of {@code options}.
     *
     * @param source the input, not closed by this demuxer
     * @param options the demuxing options
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the file is not a Matroska file or its headers are corrupt
     * @throws MediaException.Unsupported if the {@code DocType} is neither {@code matroska} nor {@code webm}, or a
     * track is encrypted or compressed with an unsupported algorithm
     * @throws MediaException.MissingKey if a track is encrypted and the options give no decryption key
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public MatroskaDemuxer(MediaSource source, DemuxerOptions options) throws IOException, MediaException,
            InterruptedException {
        this(source, options, null);
    }

    /**
     * Opens a Matroska file on disk under the default options, with the linked segments in its directory.
     *
     * @param file the Matroska file, whose directory holds the linked segments
     * @return the demuxer, which the caller closes
     * @throws MediaException.Malformed if the file is not a Matroska file or its headers are corrupt
     * @throws MediaException.Unsupported if the {@code DocType} is neither {@code matroska} nor {@code webm}, or a
     * track is encrypted or compressed with an unsupported algorithm
     * @throws MediaException.MissingKey if a track is encrypted and the options give no decryption key
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws IOException if opening or reading a file fails
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     * @see #open(Path, DemuxerOptions)
     */
    public static MatroskaDemuxer open(Path file) throws IOException, MediaException, InterruptedException {
        return open(file, DemuxerOptions.defaults());
    }

    /**
     * Opens a Matroska file on disk, with the linked segments in its directory, whatever resolver the options hold.
     *
     * <p>The other segments a virtual timeline plays are the files of the file's directory that
     * {@link DataReferenceResolver#directory(Path)} supplies. The demuxer closes the file when it is closed.
     *
     * @param file the Matroska file, whose directory holds the linked segments
     * @param options the demuxing options
     * @return the demuxer, which the caller closes
     * @throws IOException if opening or reading a file fails
     * @throws MediaException.Malformed if the file is not a Matroska file or its headers are corrupt
     * @throws MediaException.Unsupported if the {@code DocType} is neither {@code matroska} nor {@code webm}, or a
     * track is encrypted or compressed with an unsupported algorithm
     * @throws MediaException.MissingKey if a track is encrypted and the options give no decryption key
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    public static MatroskaDemuxer open(Path file, DemuxerOptions options) throws IOException, MediaException,
            InterruptedException {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(options, "options");
        var directory = file.toAbsolutePath().getParent();
        var resolved = directory == null ? options : options.toBuilder()
                .dataReferences(DataReferenceResolver.directory(directory)).build();
        var source = MediaSource.of(file);
        MatroskaDemuxer demuxer = null;
        try {
            demuxer = new MatroskaDemuxer(source, resolved, source);
        } finally {
            if (demuxer == null) {
                source.close();
            }
        }
        return demuxer;
    }

    private MatroskaDemuxer(MediaSource source, DemuxerOptions options, MediaSource ownedSource) throws IOException,
            MediaException, InterruptedException {
        this.source = Objects.requireNonNull(source, "source");
        this.limits = Objects.requireNonNull(options.limits(), "limits");
        var keys = options.decryptionKeys();
        this.ownedSource = ownedSource;
        this.reader = SourceReader.of(source, READ_BUFFER);
        this.calls = new ReaderCalls<>(State::new, reader);
        this.state = calls.state();
        this.sourceSize = source.size();
        this.docType = readEbmlHeader();
        var segmentSize = enterSegment();
        var segmentStart = reader.position();
        this.segmentEnd = segmentSize == EbmlCursor.UNKNOWN_SIZE ? Long.MAX_VALUE : segmentStart + segmentSize;
        this.segmentStart = segmentStart;
        var header = new SegmentHeader();
        var firstCluster = readSegmentHeader(header);
        // a SeekHead may index a further SeekHead (written after the clusters) that indexes the rest
        var visited = new HashSet<Long>();
        for (var depth = 0; depth < MAX_SEEK_HEADS; depth++) {
            var next = header.seeks.remove((long) EbmlIds.SEEK_HEAD);
            if (next == null || !visited.add(next)
                    || !ForwardOnlySource.isCheapToReach(source, segmentStart + next + READ_BUFFER)) {
                break;
            }
            readSeekTarget(header, segmentStart + next, EbmlIds.SEEK_HEAD);
        }
        for (var id : new int[]{EbmlIds.INFO, EbmlIds.TRACKS, EbmlIds.TAGS, EbmlIds.CHAPTERS, EbmlIds.ATTACHMENTS}) {
            var seek = header.seeks.get((long) id);
            var seen = switch (id) {
                case EbmlIds.INFO -> header.infoParsed;
                case EbmlIds.TRACKS -> header.trackEntries != null;
                case EbmlIds.TAGS -> header.tagsParsed;
                case EbmlIds.CHAPTERS -> header.chaptersParsed;
                default -> header.attachmentsParsed;
            };
            if (seek != null && !seen && (id == EbmlIds.TRACKS
                    || ForwardOnlySource.isCheapToReach(source, segmentStart + seek + READ_BUFFER))) {
                readSeekTarget(header, segmentStart + seek, id);
            }
        }
        var cues = header.seeks.get((long) EbmlIds.CUES);
        this.cuesPosition = header.cuesPosition >= 0 ? header.cuesPosition : cues != null ? segmentStart + cues : -1;
        this.firstCluster = firstCluster;
        this.scanPosition = firstCluster;
        if (header.trackEntries == null) {
            throw new MediaException.Malformed("Matroska segment has no Tracks");
        }
        var timestampScale = header.timestampScale;
        this.segmentBase = new Rational(timestampScale, 1_000_000_000L).reduce();
        this.byNumber = new HashMap<>();
        this.trackTags = new HashMap<>();
        this.trackBinaryTags = new HashMap<>();
        this.operations = new HashMap<>();
        var numbers = new HashMap<Long, Long>();
        for (var entry : header.trackEntries) {
            numbers.putIfAbsent(entry.uid, entry.number);
        }
        var publicTracks = new ArrayList<Track>();
        var entries = new ArrayList<>(header.trackEntries);
        entries.sort(Comparator.comparing(entry -> !entry.enabled));
        for (var entry : entries) {
            if (entry.encrypted()) {
                if (keys.equals(DecryptionKeys.none())) {
                    throw new MediaException.MissingKey(entry.encryptionKeyId(), "track " + entry.number
                            + " is encrypted and no decryption key was given");
                }
                entry.keys = keys;
            }
            var tagged = header.trackDurations.get(entry.uid);
            if (tagged != null) {
                entry.taggedDuration = tagged;
            }
            publicTracks.add(entry.toTrack(segmentBase, header.duration, limits));
            byNumber.put(entry.number, entry);
            var tags = new LinkedHashMap<String, String>();
            if (entry.name != null && !entry.name.isEmpty()) {
                tags.put("title", entry.name);
            }
            var targeted = header.trackTags.get(entry.uid);
            if (targeted != null) {
                targeted.forEach(tags::putIfAbsent);
            }
            if (!tags.isEmpty()) {
                trackTags.put((int) entry.number, Collections.unmodifiableMap(tags));
            }
            var binary = header.trackBinaryTags.get(entry.uid);
            if (binary != null) {
                trackBinaryTags.put((int) entry.number, Collections.unmodifiableMap(binary));
            }
            var operation = entry.operation(numbers);
            if (operation != null) {
                operations.put((int) entry.number, operation);
            }
        }
        this.metadata = Collections.unmodifiableMap(header.tags);
        this.binaryMetadata = Collections.unmodifiableMap(header.binaryTags);
        var storedDuration = header.duration > 0 ? Math.round(header.duration * timestampScale / 1000.0) : -1;
        this.rawDurationNanos = header.duration > 0 ? Math.round(header.duration * timestampScale) : -1;
        this.rawEditions = editions(header, storedDuration);
        this.editionEntries = editionEntries(header);
        this.segmentUuid = header.segmentUuid;
        this.prevUuid = header.prevUuid;
        this.nextUuid = header.nextUuid;
        this.prevFilename = header.prevFilename;
        this.nextFilename = header.nextFilename;
        this.pictures = header.annotations.pictures();
        this.attachments = List.copyOf(header.attachments);
        this.timecode = timecode(header.tags, trackTags, publicTracks);
        var reference = -1L;
        for (var index = 0; index < publicTracks.size(); index++) {
            if (publicTracks.get(index) instanceof VideoTrack) {
                reference = entries.get(index).number;
                break;
            }
        }
        this.referenceTrack = reference;
        reader.seek(firstCluster >= 0 ? firstCluster : Math.min(segmentEnd, Math.max(sourceSize, 0)));
        state.finished = firstCluster < 0;
        for (var index = 0; index < publicTracks.size(); index++) {
            if (publicTracks.get(index) instanceof AudioTrack audio && AacExtensions.mayRefine(audio)) {
                publicTracks.set(index, AacExtensions.refine(audio, peekFirstFrame(audio.id())));
            }
        }
        for (var track : publicTracks) {
            if (track.codec() == Codec.VORBIS) {
                settleVorbisTimes(byNumber.get((long) track.id()));
            }
        }
        this.rawTracks = Collections.unmodifiableList(publicTracks);
        var built = options.virtualTimeline() ? MatroskaTimeline.build(this, options) : null;
        this.timeline = built;
        if (built != null) {
            var nanos = built.durationNanos();
            this.durationMicros = nanos < 0 ? -1 : Math.round(nanos / 1000.0);
            this.editions = built.editions();
            this.tracks = withDuration(built.tracks(), nanos);
        } else {
            this.durationMicros = storedDuration;
            this.editions = selectEdition(rawEditions, options);
            this.tracks = rawTracks;
        }
        var defaultEdition = ChapterEdition.defaultIndex(editions);
        this.chapters = defaultEdition < 0 ? List.of() : sortedChapters(editions.get(defaultEdition).chapters());
    }

    /**
     * Flags the edition the options name as the default one.
     *
     * @param editions the visible editions
     * @param options the options naming the edition, if any
     * @return the editions, the one the options name flagged as the only default; {@code editions} when the options
     * name none of them
     */
    private static List<ChapterEdition> selectEdition(List<ChapterEdition> editions, DemuxerOptions options) {
        var requested = options.edition();
        if (requested.isEmpty() || requested.getAsInt() >= editions.size()) {
            return editions;
        }
        var selected = new ArrayList<ChapterEdition>(editions.size());
        for (var index = 0; index < editions.size(); index++) {
            var edition = editions.get(index);
            selected.add(new ChapterEdition(edition.chapters(), index == requested.getAsInt(), edition.ordered(),
                    edition.names()));
        }
        return List.copyOf(selected);
    }

    /**
     * Gives tracks the duration of the timeline.
     *
     * @param tracks the tracks of the segment
     * @param nanos the duration in nanoseconds, or {@code -1} when unknown
     * @return the tracks with that duration, unmodifiable
     */
    private static List<Track> withDuration(List<Track> tracks, long nanos) {
        var result = new ArrayList<Track>(tracks.size());
        for (var track : tracks) {
            var duration = nanos < 0 ? Packet.UNKNOWN_DURATION
                    : MatroskaTrackEntry.NANOSECONDS.rescale(nanos, track.timeBase());
            result.add(switch (track) {
                case VideoTrack video -> video.toBuilder().duration(duration).durationStated(false).build();
                case AudioTrack audio -> audio.toBuilder().duration(duration).durationStated(false).build();
                case DataTrack data -> data.toBuilder().duration(duration).durationStated(false)
                        .build();
            });
        }
        return Collections.unmodifiableList(result);
    }

    /**
     * Decodes every edition of the {@code Chapters} element for playback; damaged chapters and chapters above the
     * limits leave none.
     *
     * @param header the parsed header
     * @return the editions
     */
    private List<MatroskaTags.EditionEntry> editionEntries(SegmentHeader header) {
        if (header.chaptersData == null) {
            return List.of();
        }
        try {
            return List.copyOf(MatroskaTags.decodeEditionEntries(header.chaptersData, header.chaptersElement, limits));
        } catch (MediaException.LimitExceeded ignored) {
            // chapters are descriptive; damaged Chapters leave the file playable as stored
            return List.of();
        }
    }

    /**
     * Finds out whether the blocks of a Vorbis track are stamped with the end of the sound their packet completes
     * instead of its start, as some writers do. The two differ where short and long blocks change, by half the
     * difference of their lengths, which looks like a pause before a long block and an overlap behind it. Two
     * changes that fit the end, before one that fits the start, tell the former from a real pause. The frames read
     * ahead for it are kept in {@link State#queue}, each with
     * the {@linkplain PacketSideData#timestampDelay() delay} of its stamp; the stamps stay those of the file.
     *
     * @param entry the track
     */
    private void settleVorbisTimes(MatroskaTrackEntry entry) throws IOException, MediaException.Malformed,
            MediaException.MissingKey, MediaException.LimitExceeded, InterruptedException {
        var blocks = entry.vorbisBlocks();
        if (blocks == null || entry.timeBase.denominator() > Integer.MAX_VALUE) {
            return;
        }
        var rounding = entry.timeBase.denominator() / 1000 + 2;
        var frames = new ArrayList<Packet>();
        var fits = 0;
        var seen = 0;
        var times = new long[3];
        var sizes = new int[3];
        while (seen < MAX_VORBIS_FRAMES && fits < 2) {
            frames.clear();
            for (var packet : state.queue) {
                if (packet.trackId() == entry.number) {
                    frames.add(packet);
                }
            }
            for (; seen < frames.size() && fits < 2; seen++) {
                System.arraycopy(times, 1, times, 0, 2);
                System.arraycopy(sizes, 1, sizes, 0, 2);
                times[2] = frames.get(seen).pts();
                sizes[2] = blocks.block(frames.get(seen).data());
                if (seen < 2 || times[1] == Packet.NO_TIMESTAMP || times[2] == Packet.NO_TIMESTAMP) {
                    continue;
                }
                var before = VorbisBlocks.duration(sizes[0], sizes[1]);
                var own = VorbisBlocks.duration(sizes[1], sizes[2]);
                var step = times[2] - times[1];
                if (Math.abs(own - before) <= 2 * rounding) {
                    continue;
                }
                if (Math.abs(step - before) <= rounding) {
                    return;
                }
                if (Math.abs(step - own) <= rounding) {
                    fits++;
                }
            }
            if (fits < 2 && !readAhead()) {
                break;
            }
        }
        if (fits < 2) {
            return;
        }
        entry.stampsEnds = true;
        state.late = null;
        var queued = new ArrayList<Packet>();
        state.queue.forEach(queued::add);
        state.queue.clear();
        var previous = 0;
        for (var packet : queued) {
            if (packet.trackId() == entry.number) {
                var block = blocks.block(packet.data());
                packet = endStamped(packet, previous == 0 ? 0 : VorbisBlocks.duration(previous, block));
                previous = block;
            }
            state.queue.add(packet);
        }
    }

    /**
     * {@return a packet stamped with the end of its sound that says so}
     *
     * @param packet the packet, in samples
     * @param samples how long it lasts
     */
    private static Packet endStamped(Packet packet, long samples) {
        return packet.pts() == Packet.NO_TIMESTAMP || samples <= 0 ? packet : packet.withSideData(packet.sideData()
                .toBuilder().timestampDelay(samples).build());
    }

    /**
     * Reads ahead to the first frame of a track, keeping every frame read in {@link State#queue} for
     * {@link #read()}.
     *
     * @param trackId the track
     * @return the frame's payload, or {@code null} when none is found within {@value #MAX_PEEKED_FRAMES} frames
     */
    private byte[] peekFirstFrame(int trackId) throws IOException, MediaException.Malformed,
            MediaException.MissingKey, MediaException.LimitExceeded, InterruptedException {
        while (true) {
            for (var packet : state.queue) {
                if (packet.trackId() == trackId) {
                    return packet.data();
                }
            }
            if (!readAhead()) {
                return null;
            }
        }
    }

    /**
     * Reads the next element of the segment, whose frames join {@link State#queue}.
     *
     * @return {@code false} when the segment ended or the queue holds as many frames as may be read ahead
     */
    private boolean readAhead() throws IOException, MediaException.Malformed, MediaException.MissingKey,
            MediaException.LimitExceeded, InterruptedException {
        if (state.finished || state.queue.size() >= MAX_PEEKED_FRAMES) {
            return false;
        }
        if (!step()) {
            state.finished = true;
        }
        return true;
    }

    /**
     * Collects the segment-level elements that precede the first cluster.
     */
    private static final class SegmentHeader {
        /**
         * The positions of the elements the {@code SeekHead} indexes, relative to the segment
         * data, keyed by element identifier.
         */
        private final Map<Long, Long> seeks = new HashMap<>();

        /**
         * Whether an {@code Info} element was read.
         */
        private boolean infoParsed;

        /**
         * The {@code TimestampScale}.
         */
        private long timestampScale = 1_000_000;

        /**
         * The {@code Duration} in timestamp units, or {@code 0}.
         */
        private double duration;

        /**
         * The parsed track entries, or {@code null} when {@code Tracks} was not read yet.
         */
        private List<MatroskaTrackEntry> trackEntries;

        /**
         * Whether a {@code Tags} element was read.
         */
        private boolean tagsParsed;

        /**
         * The metadata tags.
         */
        private final Map<String, String> tags = new LinkedHashMap<>();

        /**
         * The {@code DURATION} tags of tracks in nanoseconds, keyed by track UID.
         */
        private final Map<Long, Long> trackDurations = new HashMap<>();

        /**
         * The tags that target one track, by track UID.
         */
        private final Map<Long, Map<String, String>> trackTags = new HashMap<>();

        /**
         * The global tags whose value is a {@code TagBinary}.
         */
        private final Map<String, byte[]> binaryTags = new LinkedHashMap<>();

        /**
         * The tags that target one track and whose value is a {@code TagBinary}, by track UID.
         */
        private final Map<Long, Map<String, byte[]>> trackBinaryTags = new HashMap<>();

        /**
         * Whether the {@code Chapters} were read.
         */
        private boolean chaptersParsed;

        /**
         * Whether the {@code Attachments} were read.
         */
        private boolean attachmentsParsed;

        /**
         * The absolute offset of a {@code Cues} met before the first cluster, or {@code -1}.
         */
        private long cuesPosition = -1;

        /**
         * The pictures collected.
         */
        private final Annotations annotations = new Annotations();

        /**
         * The attachments that are not pictures.
         */
        private final List<Attachment> attachments = new ArrayList<>();

        /**
         * The bytes holding the {@code Chapters} element, or {@code null}.
         */
        private byte[] chaptersData;

        /**
         * The {@code Chapters} element within {@link #chaptersData}.
         */
        private Ebml.Element chaptersElement;

        /**
         * The {@code SegmentUUID} as hexadecimal digits, or {@code null}.
         */
        private String segmentUuid;

        /**
         * The {@code PrevUUID} as hexadecimal digits, or {@code null}.
         */
        private String prevUuid;

        /**
         * The {@code NextUUID} as hexadecimal digits, or {@code null}.
         */
        private String nextUuid;

        /**
         * The {@code PrevFilename}, or empty.
         */
        private String prevFilename = "";

        /**
         * The {@code NextFilename}, or empty.
         */
        private String nextFilename = "";
    }

    /**
     * Reads and validates the EBML header.
     *
     * @return the {@code DocType}
     */
    private MatroskaDocType readEbmlHeader() throws IOException, MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded, InterruptedException {
        if (reader.atEnd()) {
            throw new MediaException.Malformed("empty input is not a Matroska file");
        }
        var id = readId();
        if (id != EbmlIds.EBML) {
            throw new MediaException.Malformed("not a Matroska file: no EBML header");
        }
        var size = readSize();
        if (size < 0 || size > 4096) {
            throw new MediaException.Malformed("EBML header of size " + size);
        }
        var header = new EbmlCursor(reader.bytes(size, 4096));
        var type = "matroska";
        while (header.hasMore()) {
            var element = header.next();
            var body = element.payload();
            switch ((int) element.id()) {
                case EbmlIds.DOC_TYPE -> type = body.string();
                case EbmlIds.EBML_READ_VERSION -> {
                    if (body.unsigned() > 1) {
                        throw new MediaException.Unsupported.Feature("ebml", "EBMLReadVersion above 1");
                    }
                }
                case EbmlIds.EBML_MAX_ID_LENGTH -> {
                    if (body.unsigned() > 4) {
                        throw new MediaException.Unsupported.Feature("ebml", "EBMLMaxIDLength above 4");
                    }
                }
                case EbmlIds.EBML_MAX_SIZE_LENGTH -> {
                    if (body.unsigned() > 8) {
                        throw new MediaException.Unsupported.Feature("ebml", "EBMLMaxSizeLength above 8");
                    }
                }
                default -> {
                }
            }
        }
        if (!type.equals("matroska") && !type.equals("webm")) {
            throw new MediaException.Unsupported.Feature("ebml doctype " + type, "EBML DocType '" + type + "' is not Matroska or WebM");
        }
        return type.equals("webm") ? MatroskaDocType.WEBM : MatroskaDocType.MATROSKA;
    }

    /**
     * Skips the elements between the EBML header and the {@code Segment} and reads the segment
     * header.
     *
     * @return the segment data size, or {@link EbmlCursor#UNKNOWN_SIZE}
     */
    private long enterSegment() throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
            InterruptedException {
        for (var skipped = 1; ; skipped++) {
            LimitChecks.checkEntries(limits, skipped, "elements before the Matroska Segment");
            if (reader.atEnd()) {
                throw new MediaException.Malformed("Matroska file has no Segment");
            }
            var id = readId();
            var size = readSize();
            if (id == EbmlIds.SEGMENT) {
                return size;
            }
            if (id < 0 || size < 0) {
                throw new MediaException.Malformed("invalid element before the Segment");
            }
            reader.skip(size);
        }
    }

    /**
     * Reads the segment-level elements up to the first cluster.
     *
     * @param header the collected header
     * @return the absolute offset of the first cluster, or {@code -1} when the segment has none
     */
    private long readSegmentHeader(SegmentHeader header) throws IOException, MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded, InterruptedException {
        for (var count = 1; ; count++) {
            LimitChecks.checkEntries(limits, count, "elements before the first Matroska Cluster");
            var position = reader.position();
            if (position >= segmentEnd || reader.atEnd()) {
                return -1;
            }
            var id = readId();
            var size = readSize();
            if (id < 0 || size == -2) {
                var next = scan(position + 1, true);
                if (next < 0) {
                    return -1;
                }
                reader.seek(next);
                continue;
            }
            if (id == EbmlIds.CLUSTER) {
                return position;
            }
            if (id == EbmlIds.EBML || id == EbmlIds.SEGMENT) {
                return -1;
            }
            if (size == EbmlCursor.UNKNOWN_SIZE) {
                throw new MediaException.Malformed("element 0x" + Long.toHexString(id) + " has an unknown size");
            }
            switch ((int) id) {
                case EbmlIds.SEEK_HEAD, EbmlIds.INFO, EbmlIds.TRACKS, EbmlIds.TAGS, EbmlIds.CHAPTERS ->
                        readHeaderElement(header, (int) id, size);
                case EbmlIds.ATTACHMENTS -> {
                    if (size <= Math.min(limits.maxBytes(), MAX_HEADER_ELEMENT)) {
                        readHeaderElement(header, (int) id, size);
                    } else {
                        reader.skip(size);
                    }
                }
                case EbmlIds.CUES -> {
                    header.cuesPosition = position;
                    reader.skip(size);
                }
                default -> reader.skip(size);
            }
        }
    }

    /**
     * Reads the element a {@code SeekHead} entry points to, when it is the expected element.
     *
     * @param header the collected header
     * @param position the absolute offset of the element
     * @param expected the expected element identifier
     */
    private void readSeekTarget(SegmentHeader header, long position, int expected) throws IOException,
            MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded,
            InterruptedException {
        if (position < 0 || (sourceSize >= 0 && position >= sourceSize)) {
            return;
        }
        try {
            reader.seek(position);
            var id = readId();
            var size = readSize();
            if (id == expected && size >= 0 && size != EbmlCursor.UNKNOWN_SIZE
                    && (expected != EbmlIds.ATTACHMENTS || size <= Math.min(limits.maxBytes(), MAX_HEADER_ELEMENT))) {
                readHeaderElement(header, expected, size);
            }
        } catch (MediaException.Malformed | MediaException.LimitExceeded exception) {
            if (expected == EbmlIds.TRACKS) {
                throw exception;
            }
        }
    }

    /**
     * Reads one header element into memory and parses it.
     *
     * @param header the collected header
     * @param id the element identifier
     * @param size the element data size
     */
    private void readHeaderElement(SegmentHeader header, int id, long size) throws IOException,
            MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded,
            InterruptedException {
        var bound = Math.min(limits.maxBytes(), MAX_HEADER_ELEMENT);
        var body = new EbmlCursor(reader.bytes(size, bound));
        switch (id) {
            case EbmlIds.SEEK_HEAD -> parseSeekHead(header, body);
            case EbmlIds.INFO -> parseInfo(header, body);
            case EbmlIds.TRACKS -> {
                if (header.trackEntries == null) {
                    header.trackEntries = parseTracks(body);
                }
            }
            case EbmlIds.TAGS -> {
                header.tagsParsed = true;
                try {
                    parseTags(header, body);
                } catch (MediaException.Malformed | MediaException.LimitExceeded ignored) {
                    // tags are descriptive; a damaged Tags element leaves the file playable
                }
            }
            case EbmlIds.CHAPTERS -> {
                header.chaptersParsed = true;
                parseChapters(header, body);
            }
            case EbmlIds.ATTACHMENTS -> {
                header.attachmentsParsed = true;
                try {
                    parseAttachments(header, body);
                } catch (MediaException.LimitExceeded ignored) {
                    // attachments are descriptive; damaged Attachments leave the file playable
                }
            }
            default -> {
            }
        }
    }

    /**
     * Parses a {@code SeekHead}.
     *
     * @param header the collected header
     * @param body the element data
     */
    private static void parseSeekHead(SegmentHeader header, EbmlCursor body) throws MediaException.Malformed {
        while (body.hasMore()) {
            var seek = body.next();
            if (seek.id() != EbmlIds.SEEK) {
                continue;
            }
            var entry = seek.payload();
            var id = -1L;
            var position = -1L;
            while (entry.hasMore()) {
                var element = entry.next();
                if (element.id() == EbmlIds.SEEK_ID) {
                    id = element.payload().unsigned();
                } else if (element.id() == EbmlIds.SEEK_POSITION) {
                    position = element.payload().unsigned();
                }
            }
            if (id >= 0 && position >= 0) {
                header.seeks.putIfAbsent(id, position);
            }
        }
    }

    /**
     * Parses an {@code Info} element.
     *
     * @param header the collected header
     * @param body the element data
     */
    private static void parseInfo(SegmentHeader header, EbmlCursor body) throws MediaException.Malformed {
        header.infoParsed = true;
        while (body.hasMore()) {
            var element = body.next();
            var value = element.payload();
            switch ((int) element.id()) {
                case EbmlIds.TIMESTAMP_SCALE -> {
                    var scale = value.unsigned();
                    if (scale <= 0 || scale > 1_000_000_000_000L) {
                        throw new MediaException.Malformed("invalid TimestampScale " + scale);
                    }
                    header.timestampScale = scale;
                }
                case EbmlIds.DURATION -> {
                    var duration = value.floating();
                    header.duration = Double.isFinite(duration) && duration > 0 ? duration : 0;
                }
                case EbmlIds.TITLE -> header.tags.put("title", value.string());
                case EbmlIds.SEGMENT_UUID -> header.segmentUuid = uuid(value);
                case EbmlIds.PREV_UUID -> header.prevUuid = uuid(value);
                case EbmlIds.NEXT_UUID -> header.nextUuid = uuid(value);
                case EbmlIds.PREV_FILENAME -> header.prevFilename = value.string();
                case EbmlIds.NEXT_FILENAME -> header.nextFilename = value.string();
                case EbmlIds.DATE_UTC -> {
                    var nanos = value.signed();
                    var seconds = Math.floorDiv(nanos, 1_000_000_000L) + EPOCH_2001_SECONDS;
                    header.tags.put("creation_time", TIME_FORMAT.format(Instant.ofEpochSecond(seconds, Math.floorMod(nanos, 1_000_000_000L))));
                }
                default -> {
                }
            }
        }
    }

    /**
     * Reads a segment identifier.
     *
     * @param value the element data
     * @return the identifier as hexadecimal digits, or {@code null} when it is not 16 bytes long or all zeros
     */
    private static String uuid(EbmlCursor value) {
        var bytes = value.bytes();
        if (bytes.length != 16) {
            return null;
        }
        for (var b : bytes) {
            if (b != 0) {
                return MatroskaTimeline.hex(bytes);
            }
        }
        return null;
    }

    /**
     * Parses a {@code Tracks} element.
     *
     * @param body the element data
     * @return the entries, in file order, without duplicate track numbers
     */
    private List<MatroskaTrackEntry> parseTracks(EbmlCursor body) throws MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        var entries = new ArrayList<MatroskaTrackEntry>();
        var numbers = new java.util.HashSet<Long>();
        while (body.hasMore()) {
            var element = body.next();
            if (element.id() != EbmlIds.TRACK_ENTRY) {
                continue;
            }
            LimitChecks.checkEntries(limits, entries.size() + 1L, "Matroska tracks");
            var entry = MatroskaTrackEntry.parse(element.payload(), limits);
            if (entry.number <= 0 || entry.number > Integer.MAX_VALUE) {
                throw new MediaException.Malformed("invalid track number " + entry.number);
            }
            if (numbers.add(entry.number)) {
                entries.add(entry);
            }
        }
        return entries;
    }

    /**
     * Parses a {@code Tags} element: global tags become metadata, and the {@code DURATION} tag of
     * a track becomes its duration.
     *
     * @param header the collected header
     * @param body the element data
     */
    private void parseTags(SegmentHeader header, EbmlCursor body) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        while (body.hasMore()) {
            var tag = body.next();
            if (tag.id() != EbmlIds.TAG) {
                continue;
            }
            var content = tag.payload();
            var trackUid = 0L;
            var global = true;
            var typeValue = MatroskaTags.Targets.DEFAULT_TYPE_VALUE;
            var simpleTags = new ArrayList<EbmlCursor>();
            while (content.hasMore()) {
                var element = content.next();
                if (element.id() == EbmlIds.TARGETS) {
                    var payload = element.payload();
                    var targets = MatroskaTags.targets(payload.array(), payload.asElement(EbmlIds.TARGETS), limits);
                    trackUid = targets.trackUid();
                    global = targets.global();
                    typeValue = targets.typeValue();
                } else if (element.id() == EbmlIds.SIMPLE_TAG) {
                    simpleTags.add(element.payload());
                }
            }
            for (var simpleTag : simpleTags) {
                parseSimpleTag(header, simpleTag, "", global, trackUid, typeValue, 0);
            }
        }
    }

    /**
     * Parses one {@code SimpleTag} and its nested tags.
     *
     * @param header the collected header
     * @param body the element data
     * @param prefix the names of the enclosing tags joined with {@code '/'}, or empty
     * @param global whether the tag targets the whole segment
     * @param trackUid the targeted track UID, an unsigned number, or {@code 0} (no valid UID) for none
     * @param typeValue the target type value of the tag, which names the level a ReplayGain value applies to
     * @param depth the current nesting
     */
    private static void parseSimpleTag(SegmentHeader header, EbmlCursor body, String prefix, boolean global, long trackUid,
                                       long typeValue, int depth) throws MediaException.Malformed {
        if (depth > MAX_TAG_DEPTH) {
            return;
        }
        String name = null;
        String value = null;
        byte[] binary = null;
        var nested = new ArrayList<EbmlCursor>();
        while (body.hasMore()) {
            var element = body.next();
            if (element.id() == EbmlIds.TAG_NAME) {
                name = element.payload().string();
            } else if (element.id() == EbmlIds.TAG_BINARY) {
                binary = element.payload().bytes();
            } else if (element.id() == EbmlIds.TAG_STRING) {
                value = element.payload().string();
            } else if (element.id() == EbmlIds.SIMPLE_TAG) {
                nested.add(element.payload());
            }
        }
        if (name == null) {
            return;
        }
        var level = prefix.isEmpty() ? MatroskaTags.levelTag(name, typeValue) : null;
        var key = level != null ? level.vorbisField() : prefix.isEmpty() ? name : prefix + "/" + name;
        if (value != null) {
            if (global && header.tags.size() < 1024) {
                header.tags.putIfAbsent(key, value);
            } else if (!global && trackUid != 0 && name.equalsIgnoreCase("DURATION")) {
                var nanos = parseDuration(value);
                if (nanos >= 0) {
                    header.trackDurations.put(trackUid, nanos);
                }
            }
            if (!global && trackUid != 0) {
                var tags = header.trackTags.computeIfAbsent(trackUid, _ -> new LinkedHashMap<>());
                if (tags.size() < 1024) {
                    tags.putIfAbsent(key, value);
                }
            }
        }
        if (value == null && binary != null) {
            if (global && header.binaryTags.size() < 1024) {
                header.binaryTags.putIfAbsent(key, binary);
            } else if (!global && trackUid != 0) {
                var tags = header.trackBinaryTags.computeIfAbsent(trackUid, _ -> new LinkedHashMap<>());
                if (tags.size() < 1024) {
                    tags.putIfAbsent(key, binary);
                }
            }
        }
        for (var child : nested) {
            parseSimpleTag(header, child, key, global, trackUid, typeValue, depth + 1);
        }
    }

    /**
     * Parses a {@code DURATION} tag value of the form {@code HH:MM:SS.nnnnnnnnn}.
     *
     * @param value the tag value
     * @return the duration in nanoseconds, or {@code -1} when the value is malformed
     */
    private static long parseDuration(String value) {
        var parts = value.trim().split(":");
        if (parts.length != 3) {
            return -1;
        }
        try {
            var hours = Long.parseLong(parts[0]);
            var minutes = Long.parseLong(parts[1]);
            var seconds = new java.math.BigDecimal(parts[2]);
            if (hours < 0 || hours > 1_000_000 || minutes < 0 || minutes > 59 || seconds.signum() < 0) {
                return -1;
            }
            return (hours * 3600 + minutes * 60) * 1_000_000_000L
                    + seconds.movePointRight(9).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact();
        } catch (NumberFormatException | ArithmeticException exception) {
            return -1;
        }
    }

    /**
     * Reads an element identifier at the reader position.
     *
     * @return the identifier, or {@code -1} when the bytes are not a valid identifier
     */
    private long readId() throws IOException, MediaException.Malformed, InterruptedException {
        return readId(reader);
    }

    /**
     * Reads an element identifier from a reader.
     *
     * @param reader the reader, positioned at the element ID
     * @return the identifier with its marker bits, or {@code -1} when it is longer than four bytes
     */
    private static long readId(SourceReader<IOException, InterruptedException> reader) throws IOException,
            MediaException.Malformed, InterruptedException {
        var first = reader.u8();
        var length = Integer.numberOfLeadingZeros(first) - 23;
        if (first == 0 || length > 4) {
            return -1;
        }
        long value = first;
        for (var index = 1; index < length; index++) {
            value = (value << 8) | reader.u8();
        }
        return value;
    }

    /**
     * Reads a data size at the reader position.
     *
     * @return the size, {@link EbmlCursor#UNKNOWN_SIZE} for an unknown size, or {@code -2} when the bytes are not a
     * valid size
     */
    private long readSize() throws IOException, MediaException.Malformed, InterruptedException {
        return readSize(reader);
    }

    /**
     * Reads an element data size from a reader.
     *
     * @param reader the reader, positioned at the element size
     * @return the size, {@link EbmlCursor#UNKNOWN_SIZE} for the reserved all-ones value, or {@code -2} for an invalid
     * zero lead byte
     */
    private static long readSize(SourceReader<IOException, InterruptedException> reader) throws IOException,
            MediaException.Malformed, InterruptedException {
        var first = reader.u8();
        if (first == 0) {
            return -2;
        }
        var length = Integer.numberOfLeadingZeros(first) - 23;
        long value = first & (0xFF >> length);
        var allOnes = value == (0xFF >> length);
        for (var index = 1; index < length; index++) {
            var next = reader.u8();
            allOnes &= next == 0xFF;
            value = (value << 8) | next;
        }
        return allOnes ? EbmlCursor.UNKNOWN_SIZE : value;
    }

    /**
     * {@return the document type of the file, read from the {@code DocType} element of its EBML header}
     */
    public MatroskaDocType docType() {
        return docType;
    }

    /**
     * {@return whether the demuxer presents a virtual timeline, that of an ordered edition or of a chain of
     * hard-linked segments, rather than its segment as stored}
     */
    public boolean isVirtualTimeline() {
        return timeline != null;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The sources of the linked segments the demuxer opened are closed, and so is the file
     * {@link #open(Path, DemuxerOptions)} opened.
     */
    @Override
    public void close() {
        try {
            if (timeline != null) {
                timeline.close();
            }
        } finally {
            if (ownedSource != null) {
                ownedSource.close();
            }
        }
    }

    /**
     * {@return the number of frame payload bytes read from the segment so far, those a seek drops included}
     */
    long frameBytesRead() {
        return state.frameBytes;
    }

    /**
     * {@return the size of the source sampled when the demuxer was created, or {@code -1} when unknown}
     */
    long rawSourceSize() {
        return sourceSize;
    }

    /**
     * {@return the tracks of the segment as stored}
     */
    List<Track> rawTracks() {
        return rawTracks;
    }

    /**
     * {@return the visible editions of the segment as stored}
     */
    List<ChapterEdition> rawEditions() {
        return rawEditions;
    }

    /**
     * {@return every edition of the segment, hidden ones included, as playback reads them}
     */
    List<MatroskaTags.EditionEntry> editionEntries() {
        return editionEntries;
    }

    /**
     * {@return the duration of the segment as stored in nanoseconds, or {@code -1} when unknown}
     */
    long rawDurationNanos() {
        return rawDurationNanos;
    }

    /**
     * {@return the {@code SegmentUUID} as hexadecimal digits, or {@code null}}
     */
    String segmentUuid() {
        return segmentUuid;
    }

    /**
     * {@return the {@code PrevUUID} as hexadecimal digits, or {@code null}}
     */
    String prevUuid() {
        return prevUuid;
    }

    /**
     * {@return the {@code NextUUID} as hexadecimal digits, or {@code null}}
     */
    String nextUuid() {
        return nextUuid;
    }

    /**
     * {@return the {@code PrevFilename}, or empty}
     */
    String prevFilename() {
        return prevFilename;
    }

    /**
     * {@return the {@code NextFilename}, or empty}
     */
    String nextFilename() {
        return nextFilename;
    }

    /**
     * Returns whether the frames of a track may be stored out of presentation order.
     *
     * @param trackId the track
     * @return {@code true} for H.264, HEVC, VVC, MPEG-4 Part 2, MPEG-1 video, MPEG-2 video and unidentified video
     */
    boolean reorders(int trackId) {
        var entry = byNumber.get((long) trackId);
        return entry != null && entry.reorders();
    }

    @Override
    public ContainerFormat format() {
        return ContainerFormat.MATROSKA;
    }

    @Override
    public List<Track> tracks() {
        return tracks;
    }

    @Override
    public Map<String, String> metadata() {
        return metadata;
    }

    /**
     * {@inheritDoc}
     *
     * <p>It is the duration the segment states, which some writers count from the first packet instead of time zero,
     * until the packets read go on behind it; once they were read to the end from the start, it is where they end.
     */
    @Override
    public long durationMicros() {
        if (timeline != null) {
            return durationMicros;
        }
        MatroskaTrackEntry last = null;
        for (var track : rawTracks) {
            var entry = byNumber.get((long) track.id());
            if (!(track instanceof DataTrack) && entry != null && entry.readEnd >= 0 && (last == null
                    || entry.timeBase.toMicros(entry.readEnd) > last.timeBase.toMicros(last.readEnd))) {
                last = entry;
            }
        }
        return settled(durationMicros, last);
    }

    /**
     * Returns when a track ends, counted from time zero as the timestamps of its packets are: as the file states it,
     * until the packets read go on behind that, and where they end once they were read to the end from the start.
     *
     * @param trackId the identifier of a track of {@link #tracks()}
     * @return the time in microseconds, or {@code -1} when the file states none and it is not known yet
     * @throws IllegalArgumentException if there is no such track
     */
    public long trackEndMicros(int trackId) {
        for (var track : tracks) {
            if (track.id() == trackId) {
                var stated = track.duration() < 0 ? -1 : track.timeBase().toMicros(track.duration());
                var entry = byNumber.get((long) trackId);
                return timeline != null ? stated : settled(stated, entry);
            }
        }
        throw new IllegalArgumentException("no track " + trackId);
    }

    /**
     * {@return the end of a track that counts, of the one the file states and that of the packets read, in
     * microseconds}
     *
     * @param stated the stated end in microseconds, or -1
     * @param entry the track
     */
    private long settled(long stated, MatroskaTrackEntry entry) {
        if (entry == null || entry.readEnd < 0) {
            return stated;
        }
        var least = entry.timeBase.toMicros(entry.readEnd);
        var most = entry.timeBase.toMicros(entry.readEnd + entry.readSlack);
        // the blocks are stamped in whole units, so that two of them say nothing against a finer statement
        var rounding = 2 * Math.max(1000, segmentBase.toMicros(1));
        if (stated > most + rounding && state.finished && !state.jumped || stated < least - rounding) {
            return most;
        }
        return stated;
    }

    /**
     * Returns the global tags whose value is binary: the {@code SimpleTag} elements of the tags {@link #metadata()}
     * reads that hold a {@code TagBinary} rather than a {@code TagString} (RFC 9559 section 5.1.8.1.2.6), named as
     * {@link #metadata()} names them.
     *
     * @return the tag values, each a copy, in file order; empty when there are none
     */
    public Map<String, byte[]> binaryMetadata() {
        return copyValues(binaryMetadata);
    }

    /**
     * Returns the tags of one track whose value is binary: the {@code SimpleTag} elements of the tags
     * {@link #trackMetadata(int)} reads that hold a {@code TagBinary} rather than a {@code TagString}.
     *
     * @param trackId the track identifier
     * @return the tag values, each a copy, in file order; empty when there are none or the track is unknown
     */
    public Map<String, byte[]> binaryTrackMetadata(int trackId) {
        return copyValues(trackBinaryTags.getOrDefault(trackId, Map.of()));
    }

    /**
     * Returns a map whose values are copies of another's.
     *
     * @param values the map
     * @return the copy, unmodifiable, in the same order
     */
    private static Map<String, byte[]> copyValues(Map<String, byte[]> values) {
        var copy = new LinkedHashMap<String, byte[]>();
        values.forEach((key, value) -> copy.put(key, value.clone()));
        return Collections.unmodifiableMap(copy);
    }

    /**
     * Returns the {@code TrackOperation} of a virtual track: the planes it combines into a 3D picture or the tracks
     * whose blocks it joins (RFC 9559 section 18.8). The virtual track is one of {@link #tracks()}, described by its
     * own {@code TrackEntry}; it has no blocks, and its codec is what its entry names. The UIDs the operation names
     * are resolved to the identifiers of the tracks of the segment; planes of an undefined
     * {@code TrackPlaneType} and UIDs no track has are left out.
     *
     * @param trackId the track identifier
     * @return the operation, or empty when the track has none or it names no track of the segment
     */
    public Optional<MatroskaTrackOperation> trackOperation(int trackId) {
        return Optional.ofNullable(operations.get(trackId));
    }

    /**
     * {@inheritDoc}
     *
     * <p>The dispositions are those of the flag elements of the {@code TrackEntry}: {@code FlagDefault} (set unless
     * declared otherwise), {@code FlagForced}, {@code FlagHearingImpaired}, {@code FlagVisualImpaired},
     * {@code FlagTextDescriptions}, {@code FlagOriginal} and {@code FlagCommentary}.
     */
    @Override
    public Set<TrackDisposition> trackDisposition(int trackId) {
        var entry = byNumber.get((long) trackId);
        return entry == null ? Set.of() : Collections.unmodifiableSet(EnumSet.copyOf(entry.disposition));
    }

    @Override
    public List<Chapter> chapters() {
        return chapters;
    }

    @Override
    public List<ChapterEdition> chapterEditions() {
        return editions;
    }

    @Override
    public List<AttachedPicture> attachedPictures() {
        return pictures;
    }

    @Override
    public List<Attachment> attachments() {
        return attachments;
    }

    @Override
    public Map<String, String> trackMetadata(int trackId) {
        return trackTags.getOrDefault(trackId, Map.of());
    }

    @Override
    public Optional<Timecode> timecode() {
        return Optional.ofNullable(timecode);
    }

    /**
     * Decodes the editions of the {@code Chapters} element; damaged chapters and chapters above the limits leave
     * none.
     *
     * @param header the parsed header
     * @param durationMicros the segment duration, or {@code -1}
     * @return the visible editions
     */
    private List<ChapterEdition> editions(SegmentHeader header, long durationMicros) {
        if (header.chaptersData == null) {
            return List.of();
        }
        try {
            return List.copyOf(MatroskaTags.decodeEditions(header.chaptersData, header.chaptersElement,
                    durationMicros, limits));
        } catch (MediaException.LimitExceeded ignored) {
            // chapters are descriptive; damaged Chapters leave the file playable
            return List.of();
        }
    }

    /**
     * Sorts chapters by start, keeping the order of those that start together.
     *
     * @param chapters the chapters to sort
     * @return the sorted chapters; unmodifiable
     */
    private static List<Chapter> sortedChapters(List<Chapter> chapters) {
        var sorted = new ArrayList<>(chapters);
        sorted.sort(Comparator.comparingLong(Chapter::startMicros));
        return List.copyOf(sorted);
    }

    /**
     * Reads the {@code TIMECODE} tag of the segment or, without one, of the first video track, counted at the
     * nominal rate of that track's frame rate, or at 30 frames per second for a drop-frame address of a track
     * without frame rate.
     *
     * @param tags the segment tags
     * @param trackTags the tags of each track
     * @param tracks the tracks, whose first video track gives the rate
     * @return the timecode, or {@code null} when there is no valid one
     */
    private static Timecode timecode(Map<String, String> tags, Map<Integer, Map<String, String>> trackTags,
                                     List<Track> tracks) {
        var video = TimecodeTags.firstVideo(tracks);
        var text = TimecodeTags.lookup(tags, "TIMECODE");
        if (text == null && video != null) {
            text = TimecodeTags.lookup(trackTags.getOrDefault(video.id(), Map.of()), "TIMECODE");
        }
        return TimecodeTags.parse(text, video);
    }

    /**
     * {@inheritDoc}
     *
     * <p>On a virtual timeline the packets are those of its parts, in their order.
     *
     * @throws IOException {@inheritDoc}
     * @throws MediaException.Malformed {@inheritDoc}
     * @throws MediaException.LimitExceeded if the parts of a virtual timeline read more than four times the size of
     * its segments, and more than {@link MediaLimits#maxBytes()}, since the demuxer was created or last sought, as an
     * edition of many short chapters can make them
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public Packet read() throws IOException, MediaException, InterruptedException {
        return calls.call(this::readNextPacket);
    }

    private Packet readNextPacket() throws IOException, MediaException, InterruptedException {
        if (timeline == null) {
            return rawRead();
        }
        return timeline.read();
    }

    /**
     * Reads the next packet of the segment as stored.
     *
     * @return the packet, or {@code null} at the end of the segment
     */
    Packet rawRead() throws IOException, MediaException, InterruptedException {
        return calls.call(this::nextFiltered);
    }

    private Packet nextFiltered() throws IOException, MediaException.Malformed, MediaException.MissingKey,
            MediaException.LimitExceeded, InterruptedException {
        if (state.filter != null) {
            while (true) {
                var packet = state.filter.poll();
                if (packet != null) {
                    return packet;
                }
                if (state.filter.isTransparent()) {
                    state.filter = null;
                    return nextPacket();
                }
                var next = nextPacket();
                if (next == null) {
                    state.filter.finish();
                } else {
                    state.filter.offer(next);
                }
                // the filter holds the packet, which a caller sees once the filter lets it go
                calls.progress();
            }
        }
        return nextPacket();
    }

    /**
     * Returns the next frame in file order, without the seek filter.
     *
     * @return the frame, or {@code null} at the end of the segment
     */
    private Packet nextPacket() throws IOException, MediaException.Malformed, MediaException.MissingKey,
            MediaException.LimitExceeded, InterruptedException {
        while (true) {
            if (state.late != null && state.queue.peek() == state.late.packet() && readAhead()) {
                continue;
            }
            var packet = state.queue.poll();
            if (packet != null) {
                var entry = byNumber.get((long) packet.trackId());
                if (entry != null && entry.codec == Codec.WEBVTT) {
                    packet = WebVttSamples.fromMatroska(packet, entry.codecId.startsWith("D_WEBVTT"));
                }
                if (entry != null && packet.pts() != Packet.NO_TIMESTAMP
                        && !packet.flags().contains(PacketFlag.DISCARD)) {
                    entry.read(PacketTimes.start(packet), packet.duration());
                }
                return packet;
            }
            if (state.finished) {
                return null;
            }
            if (timeline == null && !retained) {
                state.releasedTo = Math.max(state.releasedTo, reader.position());
                calls.release(source, state.releasedTo);
            }
            if (!step()) {
                state.finished = true;
            }
        }
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code true}: the demuxer seeks through the {@code Cues} or, without them, by scanning the clusters
     */
    @Override
    public boolean isSeekable() {
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The demuxer moves to the cluster that holds the last key frame of the first video track
     * (of any track when there is no video) at or before {@code micros}, found through the
     * {@code Cues} or a scan of the clusters, and every track restarts at its own last key frame
     * at or before {@code micros}. On a virtual timeline the demuxer moves so within the part that plays
     * {@code micros}; the frames of the part's segment before the part are returned flagged
     * {@link PacketFlag#DISCARD}, as when the part is reached by reading, and a time before the timeline restarts
     * it, the packets then being those a read from the start returns.
     * @throws IOException if reading the source fails
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void seek(long micros) throws IOException, MediaException, InterruptedException {
        calls.seek(() -> seekTo(micros));
    }

    private void seekTo(long micros) throws IOException, MediaException, InterruptedException {
        if (timeline == null) {
            rawSeek(micros);
            return;
        }
        timeline.seek(micros);
    }

    /**
     * Keeps what the running call did so far, as {@link ReaderCalls#progress()} does, for a virtual timeline whose
     * place already includes it.
     */
    void progress() {
        calls.progress();
    }

    /**
     * Makes a source read once keep every byte, for a virtual timeline that reads this segment.
     */
    void retainSource() {
        retained = true;
    }

    /**
     * Positions the segment as stored at its first cluster, every frame from there returned as a read from the start
     * returns it, without the trimming of a seek.
     */
    void rewind() {
        calls.move(this::restart);
    }

    private void restart() {
        state.queue.clear();
        state.filter = null;
        state.inCluster = false;
        state.clusterEnd = -1;
        state.clusterTimestamp = 0;
        java.util.Arrays.fill(state.vorbis, -1);
        state.jumped = false;
        state.late = null;
        state.finished = firstCluster < 0;
        if (!state.finished) {
            reader.seek(firstCluster);
        }
    }

    /**
     * Positions the segment as stored on the key frames at or before a time.
     *
     * @param micros the time in microseconds
     */
    void rawSeek(long micros) throws IOException, MediaException, InterruptedException {
        rawSeek(micros, track -> 0);
    }

    /**
     * Positions the segment as stored on the key frames at or before a time, some tracks restarting earlier.
     *
     * <p>The cluster read from is the one a seek to {@code micros} reads from, usually a second or more before it;
     * a track with a lead restarts at its last key frame from that cluster on at or before {@code micros} less the
     * lead.
     *
     * @param micros the time in microseconds
     * @param leadMicros the lead of each track in microseconds, as {@link SeekFilter} takes it
     */
    void rawSeek(long micros, java.util.function.ToLongFunction<Track> leadMicros) throws IOException,
            MediaException, InterruptedException {
        calls.seek(() -> moveTo(micros, leadMicros));
    }

    private void moveTo(long micros, java.util.function.ToLongFunction<Track> leadMicros) throws IOException,
            MediaException.Malformed, MediaException.Unsupported.Feature, MediaException.LimitExceeded,
            InterruptedException {
        var target = SeekTimes.floor(micros, segmentBase);
        var position = firstCluster < 0 ? -1 : locateCluster(target);
        if (position >= 0) {
            requireReachable(reader, position);
        }
        var replacement = new SeekFilter(tracks, micros, leadMicros);
        state.queue.clear();
        state.inCluster = false;
        state.clusterEnd = -1;
        state.clusterTimestamp = 0;
        java.util.Arrays.fill(state.vorbis, -1);
        state.jumped = position != firstCluster;
        state.late = null;
        if (position < 0) {
            state.finished = true;
            state.filter = null;
            return;
        }
        reader.seek(position);
        state.finished = false;
        state.filter = replacement;
    }

    /**
     * Finds the cluster a seek starts reading at.
     *
     * @param target the target in segment ticks
     * @return the absolute offset of the cluster
     */
    private long locateCluster(long target) throws IOException, MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded, InterruptedException {
        loadCues();
        if (cueTimes != null) {
            var low = 0;
            var high = cueTimes.length - 1;
            var found = -1;
            while (low <= high) {
                var middle = (low + high) >>> 1;
                if (cueTimes[middle] <= target) {
                    found = middle;
                    low = middle + 1;
                } else {
                    high = middle - 1;
                }
            }
            if (found < 0) {
                return firstCluster;
            }
            requireReachable(null, cuePositions[found]);
            if (isClusterAt(cuePositions[found])) {
                var early = target - lookback();
                if (cueTimes[found] <= early) {
                    return cuePositions[found];
                }
                var earlier = found - 1;
                while (earlier >= 0 && cueTimes[earlier] > early) {
                    earlier--;
                }
                var position = earlier < 0 ? firstCluster : cuePositions[earlier];
                // a source read once may have dropped the start of that range: read from the first cluster it holds
                for (var next = earlier + 1; !isReachable(position) && next < found; next++) {
                    position = cuePositions[next];
                }
                return isReachable(position) && isClusterAt(position) ? position : cuePositions[found];
            }
            cueTimes = null;
        }
        return scanClusters(target);
    }

    /**
     * {@return whether the bytes at an offset can still be read: always, except below what a source read once was
     * told it may drop}
     *
     * @param position the absolute offset
     */
    private boolean isReachable(long position) {
        return !ForwardOnlySource.isForwardOnly(source) || position >= state.releasedTo;
    }

    /**
     * Refuses a seek that needs bytes a source read once no longer holds, before the demuxer moves, as the source
     * would refuse their read with an {@code IOException}.
     *
     * @param via the reader the bytes are read through, whose buffer may still hold them, or {@code null} for a
     * direct read of the source
     * @param position the absolute offset the seek reads from
     * @throws MediaException.Unsupported.Feature if neither the reader nor the source holds the byte at
     * {@code position}
     */
    private void requireReachable(SourceReader<IOException, InterruptedException> via, long position)
            throws MediaException.Unsupported.Feature {
        // only bytes below what this demuxer released can be gone; the source may still keep the chunk they lie in
        if (!isReachable(position) && (via == null || !via.buffers(position, position + 1))
                && !ForwardOnlySource.keeps(source, position, position + 1)) {
            throw new MediaException.Unsupported.Feature("seek", "the seek needs the bytes at offset " + position
                    + ", which a source read once no longer holds");
        }
    }

    /**
     * {@return the distance before a seek target, in segment ticks, within which a key frame makes the seek start
     * that far before the target}
     *
     * <p>A muxer that starts a cluster at every key frame stores the audio block that straddles a key frame in an
     * earlier cluster, so a seek to a target just after a key frame reads from that far back to restart the audio at
     * its last block at or before the target.
     */
    private long lookback() {
        return Rational.MICROSECONDS.rescale(LOOKBACK_MICROS, segmentBase);
    }

    /**
     * Returns whether a {@code Cluster} element starts at an offset.
     *
     * @param position the absolute offset
     * @return {@code true} when the four bytes there are the cluster identifier
     */
    private boolean isClusterAt(long position) throws IOException, InterruptedException {
        if (position < 0 || (sourceSize >= 0 && position + 4 > sourceSize)) {
            return false;
        }
        var bytes = new byte[4];
        if (SourceBytes.readAvailable(source, position, bytes, 0, 4) < 4) {
            return false;
        }
        return ((bytes[0] & 0xFF) << 24 | (bytes[1] & 0xFF) << 16 | (bytes[2] & 0xFF) << 8 | (bytes[3] & 0xFF))
                == EbmlIds.CLUSTER;
    }

    /**
     * Returns the reader used outside the packet path, creating it on first use.
     *
     * @return the reader
     */
    private SourceReader<IOException, InterruptedException> scanner() {
        if (scanner == null) {
            scanner = SourceReader.of(source, 64 * 1024);
        }
        return scanner;
    }

    /**
     * Reads the {@code Cues} once, keeping the cue points of {@link #referenceTrack} (of every
     * track when it has none) in time order.
     */
    private void loadCues() throws IOException, MediaException.Unsupported.Feature, InterruptedException {
        if (cuesLoaded) {
            return;
        }
        if (cuesPosition >= 0 && (sourceSize < 0 || cuesPosition < sourceSize)) {
            requireReachable(scanner(), cuesPosition);
        }
        var failing = true;
        try {
            parseCues();
            failing = false;
        } catch (InterruptedException exception) {
            failing = false;
            throw exception;
        } finally {
            if (failing) {
                cuesLoaded = true;
            }
        }
        cuesLoaded = true;
    }

    /**
     * Reads the {@code Cues} into {@link #cueTimes} and {@link #cuePositions}, which it changes after the last read.
     */
    private void parseCues() throws IOException, InterruptedException {
        if (cuesPosition < 0 || (sourceSize >= 0 && cuesPosition >= sourceSize)) {
            return;
        }
        try {
            var cursor = scanner();
            cursor.seek(cuesPosition);
            var id = readId(cursor);
            var size = readSize(cursor);
            if (id != EbmlIds.CUES || size < 0 || size == EbmlCursor.UNKNOWN_SIZE) {
                return;
            }
            var body = new EbmlCursor(cursor.bytes(size, Math.min(limits.maxBytes(), MAX_HEADER_ELEMENT)));
            var times = new long[64];
            var positions = new long[64];
            var count = 0;
            var referenced = false;
            while (body.hasMore()) {
                var point = body.next();
                if (point.id() != EbmlIds.CUE_POINT) {
                    continue;
                }
                var content = point.payload();
                var time = -1L;
                var position = -1L;
                var matches = false;
                while (content.hasMore()) {
                    var element = content.next();
                    if (element.id() == EbmlIds.CUE_TIME) {
                        time = element.payload().unsigned();
                    } else if (element.id() == EbmlIds.CUE_TRACK_POSITIONS) {
                        var positionsOf = element.payload();
                        var track = -1L;
                        var cluster = -1L;
                        while (positionsOf.hasMore()) {
                            var child = positionsOf.next();
                            if (child.id() == EbmlIds.CUE_TRACK) {
                                track = child.payload().unsigned();
                            } else if (child.id() == EbmlIds.CUE_CLUSTER_POSITION) {
                                cluster = child.payload().unsigned();
                            }
                        }
                        if (cluster >= 0 && (position < 0 || track == referenceTrack)) {
                            position = cluster;
                            matches |= track == referenceTrack;
                        }
                    }
                }
                if (time < 0 || position < 0) {
                    continue;
                }
                if (matches && !referenced) {
                    referenced = true;
                    count = 0;
                }
                if (referenced && !matches) {
                    continue;
                }
                if (count == times.length) {
                    times = java.util.Arrays.copyOf(times, count * 2);
                    positions = java.util.Arrays.copyOf(positions, count * 2);
                }
                times[count] = time;
                positions[count] = segmentStart + position;
                count++;
            }
            if (count == 0) {
                return;
            }
            var order = new Integer[count];
            for (var index = 0; index < count; index++) {
                order[index] = index;
            }
            var sortedTimes = times;
            java.util.Arrays.sort(order, java.util.Comparator.comparingLong(index -> sortedTimes[index]));
            cueTimes = new long[count];
            cuePositions = new long[count];
            for (var index = 0; index < count; index++) {
                cueTimes[index] = times[order[index]];
                cuePositions[index] = positions[order[index]];
            }
        } catch (MediaException.Malformed | MediaException.LimitExceeded | EOFException ignored) {
            cueTimes = null;
            // a damaged Cues element falls back to scanning the clusters
        }
    }

    /**
     * Finds the cluster to read from by scanning the clusters, extending the cluster index up to
     * the first cluster past the target.
     *
     * @param target the target in segment ticks
     * @return the absolute offset of the cluster holding the last key frame of {@link #referenceTrack} at or before the
     * target, of the last cluster starting at or before it when there is no reference track, or of the first cluster
     */
    private long scanClusters(long target) throws IOException, MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded, InterruptedException {
        if (clusterIndex == null) {
            clusterIndex = new SeekIndex();
        }
        while (scanPosition >= 0 && (clusterIndex.size() == 0
                || clusterIndex.timestamp(clusterIndex.size() - 1) <= target)) {
            requireReachable(scanner(), scanPosition);
            scanPosition = scanCluster(scanPosition);
        }
        var index = clusterIndex.floor(target);
        if (referenceTrack >= 0) {
            for (var candidate = index; candidate >= 0; candidate--) {
                if (clusterIndex.state(candidate) == 1
                        && clusterIndex.timestamp(candidate) + clusterIndex.extra(candidate) <= target) {
                    var key = clusterIndex.timestamp(candidate) + clusterIndex.extra(candidate);
                    return key > target - lookback() ? earlierCluster(candidate, target)
                            : clusterIndex.offset(candidate);
                }
            }
            return firstCluster;
        }
        if (index < 0) {
            return firstCluster;
        }
        return clusterIndex.timestamp(index) > target - lookback() ? earlierCluster(index, target)
                : clusterIndex.offset(index);
    }

    /**
     * Returns the cluster a seek reads from when the cluster it lands on starts within {@link #lookback()} of the
     * target: the last indexed cluster that starts that far before the target, or the first cluster.
     *
     * @param index the index of the cluster the seek lands on
     * @param target the target in segment ticks
     * @return the absolute offset of the cluster, or of the first later one a source read once still holds
     */
    private long earlierCluster(int index, long target) {
        var earlier = Math.min(clusterIndex.floor(target - lookback()), index);
        var position = earlier < 0 ? firstCluster : clusterIndex.offset(earlier);
        // a source read once may have dropped the start of that range: read from the first cluster it holds
        for (var next = earlier + 1; !isReachable(position) && next < index; next++) {
            position = clusterIndex.offset(next);
        }
        return isReachable(position) ? position : clusterIndex.offset(index);
    }

    /**
     * Indexes the cluster at or after an offset.
     *
     * @param position the absolute offset where the scan resumes
     * @return the offset after the indexed cluster, or {@code -1} at the end of the segment
     */
    private long scanCluster(long position) throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
            InterruptedException {
        var cursor = scanner();
        var limit = sourceSize >= 0 ? Math.min(sourceSize, segmentEnd) : segmentEnd;
        for (var skipped = 0; skipped < MAX_SCANNED_ELEMENTS; skipped++) {
            if (position + 2 > limit) {
                return -1;
            }
            cursor.seek(position);
            var id = readId(cursor);
            var size = readSize(cursor);
            if (id < 0 || size == -2) {
                position = scan(position + 1, false);
                if (position < 0) {
                    return -1;
                }
                continue;
            }
            if (id == EbmlIds.EBML || id == EbmlIds.SEGMENT) {
                return -1;
            }
            var dataStart = cursor.position();
            if (id != EbmlIds.CLUSTER) {
                if (size == EbmlCursor.UNKNOWN_SIZE || dataStart + size > limit) {
                    position = scan(position + 1, false);
                    if (position < 0) {
                        return -1;
                    }
                } else {
                    position = dataStart + size;
                }
                continue;
            }
            var end = size == EbmlCursor.UNKNOWN_SIZE ? -1 : Math.min(limit, dataStart + size);
            var timestamp = -1L;
            var keyOffset = Integer.MIN_VALUE;
            var child = dataStart;
            while (end < 0 ? child + 2 <= limit : child < end) {
                cursor.seek(child);
                var childId = readId(cursor);
                var childSize = readSize(cursor);
                if (childId < 0 || childSize < 0 || childSize == EbmlCursor.UNKNOWN_SIZE) {
                    break;
                }
                if (end < 0 && EbmlIds.isTopLevel(childId)) {
                    break;
                }
                var body = cursor.position();
                if (body + childSize > limit) {
                    break;
                }
                if (childId == EbmlIds.TIMESTAMP && childSize <= 8) {
                    timestamp = new EbmlCursor(cursor.bytes(childSize, 8)).unsigned();
                } else if (keyOffset == Integer.MIN_VALUE && referenceTrack >= 0
                        && (childId == EbmlIds.SIMPLE_BLOCK || childId == EbmlIds.BLOCK_GROUP)) {
                    keyOffset = keyFrameOffset(cursor, childId, body, childSize);
                }
                child = body + childSize;
            }
            if (timestamp >= 0) {
                var hasKey = keyOffset != Integer.MIN_VALUE;
                if (clusterIndex.size() == 0 || clusterIndex.timestamp(clusterIndex.size() - 1) <= timestamp) {
                    clusterIndex.add(timestamp, position, hasKey ? 1 : 0, hasKey ? keyOffset : 0);
                }
            }
            return end >= 0 ? end : child;
        }
        return -1;
    }

    /**
     * Returns the relative timestamp of a block when it is a key frame of
     * {@link #referenceTrack}.
     *
     * @param cursor the reader
     * @param id the element identifier, {@code SimpleBlock} or {@code BlockGroup}
     * @param body the absolute offset of the element payload
     * @param size the payload size
     * @return the timestamp relative to the cluster, or {@link Integer#MIN_VALUE} when the block is not a key frame of
     * the reference track
     */
    private int keyFrameOffset(SourceReader<IOException, InterruptedException> cursor, long id, long body, long size)
            throws IOException, MediaException.Malformed, InterruptedException {
        if (id == EbmlIds.SIMPLE_BLOCK) {
            return blockKeyOffset(cursor, body, size, true);
        }
        var end = body + size;
        var child = body;
        var blockStart = -1L;
        var blockSize = 0L;
        var referenced = false;
        while (child < end) {
            cursor.seek(child);
            var childId = readId(cursor);
            var childSize = readSize(cursor);
            if (childId < 0 || childSize < 0 || childSize == EbmlCursor.UNKNOWN_SIZE) {
                return Integer.MIN_VALUE;
            }
            var payload = cursor.position();
            if (childId == EbmlIds.BLOCK) {
                blockStart = payload;
                blockSize = childSize;
            } else if (childId == EbmlIds.REFERENCE_BLOCK) {
                referenced = true;
            }
            child = payload + childSize;
        }
        if (blockStart < 0 || referenced) {
            return Integer.MIN_VALUE;
        }
        return blockKeyOffset(cursor, blockStart, blockSize, false);
    }

    /**
     * Reads the header of a block and returns its relative timestamp when it is a key frame of
     * {@link #referenceTrack}.
     *
     * @param cursor the reader
     * @param start the absolute offset of the block
     * @param size the block size
     * @param simple whether the block is a {@code SimpleBlock}, whose flags mark key frames
     * @return the relative timestamp, or {@link Integer#MIN_VALUE}
     */
    private int blockKeyOffset(SourceReader<IOException, InterruptedException> cursor, long start, long size,
            boolean simple) throws IOException, MediaException.Malformed, InterruptedException {
        if (size < 4) {
            return Integer.MIN_VALUE;
        }
        cursor.seek(start);
        var first = cursor.u8();
        var length = Integer.numberOfLeadingZeros(first) - 23;
        if (first == 0 || length > 8 || size < length + 3) {
            return Integer.MIN_VALUE;
        }
        long track = first & (0xFF >> length);
        for (var index = 1; index < length; index++) {
            track = (track << 8) | cursor.u8();
        }
        var relative = (short) cursor.u16be();
        var flags = cursor.u8();
        if (track != referenceTrack || (simple && (flags & 0x80) == 0)) {
            return Integer.MIN_VALUE;
        }
        return relative;
    }

    /**
     * Keeps the {@code Chapters} element, decoded once the segment duration is known.
     *
     * @param header receives the element
     * @param body the element data
     */
    private static void parseChapters(SegmentHeader header, EbmlCursor body) {
        header.chaptersData = body.array();
        header.chaptersElement = body.asElement(EbmlIds.CHAPTERS);
    }

    /**
     * Parses the {@code Attachments} element: the attached images become pictures, the other files with a name,
     * a media type and data attachments.
     *
     * @param header receives the pictures and attachments
     * @param body the element data
     */
    private void parseAttachments(SegmentHeader header, EbmlCursor body) throws MediaException.LimitExceeded {
        var pictures = new ArrayList<AttachedPicture>();
        var files = new ArrayList<Attachment>();
        MatroskaTags.decodeAttachments(body.array(), body.asElement(EbmlIds.ATTACHMENTS), pictures, files, null,
                limits);
        pictures.forEach(header.annotations::addPicture);
        header.attachments.addAll(files.subList(0, Math.min(files.size(), MAX_ATTACHMENTS)));
    }

    /**
     * Reads the next element of the segment or the current cluster, queueing the frames of a
     * block.
     *
     * @return {@code false} at the end of the segment
     */
    private boolean step() throws IOException, MediaException.Malformed, MediaException.MissingKey,
            MediaException.LimitExceeded, InterruptedException {
        try {
            return readElement();
        } finally {
            if (!unpacked.isEmpty()) {
                state.queue.addAll(unpacked);
                unpacked.clear();
            }
        }
    }

    private boolean readElement() throws IOException, MediaException.Malformed, MediaException.MissingKey,
            MediaException.LimitExceeded, InterruptedException {
        var position = reader.position();
        if (state.inCluster && state.clusterEnd >= 0 && position >= state.clusterEnd) {
            state.inCluster = false;
        }
        if (position >= segmentEnd || reader.atEnd()) {
            return false;
        }
        if (sourceSize >= 0 && sourceSize - position < 2) {
            return false;
        }
        var id = readId();
        if (id < 0) {
            return resync(position);
        }
        var size = readSize();
        if (size == -2) {
            return resync(position);
        }
        var dataStart = reader.position();
        if (!state.inCluster) {
            if (id == EbmlIds.CLUSTER) {
                state.inCluster = true;
                state.clusterEnd = size == EbmlCursor.UNKNOWN_SIZE ? -1 : dataStart + size;
                state.clusterTimestamp = 0;
                return true;
            }
            if (id == EbmlIds.EBML || id == EbmlIds.SEGMENT) {
                return false;
            }
            if (size == EbmlCursor.UNKNOWN_SIZE || dataStart + size > segmentEnd) {
                return resync(position);
            }
            reader.seek(dataStart + size);
            return true;
        }
        if (state.clusterEnd < 0 && EbmlIds.isTopLevel(id)) {
            state.inCluster = false;
            reader.seek(position);
            return true;
        }
        if (size == EbmlCursor.UNKNOWN_SIZE || (state.clusterEnd >= 0 && dataStart + size > state.clusterEnd)
                || dataStart + size > segmentEnd) {
            return resync(position);
        }
        if (sourceSize >= 0 && dataStart + size > sourceSize) {
            throw new MediaException.Malformed("element at offset " + position + " runs past the end of the input");
        }
        switch ((int) id) {
            case EbmlIds.TIMESTAMP -> {
                if (size > 8) {
                    return resync(position);
                }
                state.clusterTimestamp = new EbmlCursor(reader.bytes(size, 8)).unsigned();
            }
            case EbmlIds.SIMPLE_BLOCK -> readSimpleBlock(dataStart, size);
            case EbmlIds.BLOCK_GROUP -> {
                LimitChecks.checkAllocation(limits, size);
                readBlockGroup(new EbmlCursor(reader.bytes(size, Integer.MAX_VALUE)));
            }
            default -> reader.seek(dataStart + size);
        }
        return true;
    }

    /**
     * Parses a {@code BlockGroup}.
     *
     * @param group the element data
     */
    private void readBlockGroup(EbmlCursor group) throws MediaException.Malformed, MediaException.MissingKey,
            MediaException.LimitExceeded {
        byte[] block = null;
        var duration = -1L;
        var referenced = false;
        var padding = 0L;
        var additions = PacketSideData.NONE;
        try {
            while (group.hasMore()) {
                var element = group.next();
                var body = element.payload();
                switch ((int) element.id()) {
                    case EbmlIds.BLOCK -> block = body.bytes();
                    case EbmlIds.BLOCK_DURATION -> duration = body.unsigned();
                    case EbmlIds.REFERENCE_BLOCK -> referenced = true;
                    case EbmlIds.DISCARD_PADDING -> padding = body.signed();
                    case EbmlIds.BLOCK_ADDITIONS -> additions = parseAdditions(body);
                    default -> {
                    }
                }
            }
        } catch (MediaException.Malformed exception) {
            return;
        }
        if (block != null) {
            readBlock(block, false, referenced, duration);
            if (!unpacked.isEmpty()) {
                if (!additions.isEmpty()) {
                    var entry = byNumber.get((long) unpacked.getFirst().trackId());
                    var sideData = entry != null && entry.alphaMode == 1 ? alphaAdditions(additions) : additions;
                    unpacked.replaceAll(packet -> packet.withSideData(sideData));
                }
                if (padding > 0) {
                    trimLast(padding);
                } else if (padding < 0) {
                    discardFirst(-padding);
                }
            }
        }
    }

    /**
     * Parses a {@code BlockAdditions} element into packet side data.
     *
     * <p>A {@code BlockAdditional} under {@code BlockAddID} 4 holding an ITU-T T.35 message of the
     * HDR10+ application (country code 0xB5, provider 0x003C, provider-oriented code 0x0001,
     * application identifier 4) becomes {@link PacketSideData#hdr10Plus()}; every other one is
     * stored under {@code "matroska:BlockAdditional:<id>"}.
     *
     * @param additions the element data
     * @return the side data
     */
    private static PacketSideData parseAdditions(EbmlCursor additions) throws MediaException.Malformed {
        var builder = PacketSideData.builder();
        while (additions.hasMore()) {
            var more = additions.next();
            if ((int) more.id() != EbmlIds.BLOCK_MORE) {
                continue;
            }
            var body = more.payload();
            var id = 1L;
            byte[] payload = null;
            while (body.hasMore()) {
                var element = body.next();
                switch ((int) element.id()) {
                    case EbmlIds.BLOCK_ADD_ID -> id = element.payload().unsigned();
                    case EbmlIds.BLOCK_ADDITIONAL -> payload = element.payload().bytes();
                    default -> {
                    }
                }
            }
            if (payload == null) {
                continue;
            }
            if (id == 4 && isHdr10Plus(payload)) {
                builder.hdr10Plus(payload);
            } else {
                builder.extra("matroska:BlockAdditional:" + id, payload);
            }
        }
        return builder.build();
    }

    /**
     * Moves the {@code BlockAdditional} of {@code BlockAddID} 1, the alpha frame of a track whose
     * {@code AlphaMode} is 1, from the extra payloads to {@link PacketSideData#alphaFrame()}.
     *
     * @param additions the side data of the block's {@code BlockAdditions}
     * @return the side data with the alpha frame typed, or {@code additions} when it has none
     */
    private static PacketSideData alphaAdditions(PacketSideData additions) {
        var alpha = additions.extra(ALPHA_ADDITION).orElse(null);
        if (alpha == null) {
            return additions;
        }
        return additions.toBuilder().extra(ALPHA_ADDITION, null).alphaFrame(alpha).build();
    }

    /**
     * Returns whether an ITU-T T.35 message carries HDR10+ dynamic metadata (SMPTE ST 2094-40).
     *
     * @param message the message, starting with its country code
     * @return whether the header identifies the HDR10+ application
     */
    private static boolean isHdr10Plus(byte[] message) {
        return message.length >= 6 && (message[0] & 0xFF) == 0xB5 && message[1] == 0 && message[2] == 0x3C
                && message[3] == 0 && message[4] == 1 && message[5] == 4;
    }

    /**
     * Records a negative {@code DiscardPadding} as the discard at the start of the first frame of
     * a block, leaving its duration unchanged.
     *
     * @param paddingNanos the padding in nanoseconds; positive
     */
    private void discardFirst(long paddingNanos) {
        var first = unpacked.getFirst();
        var entry = byNumber.get((long) first.trackId());
        if (entry == null) {
            return;
        }
        var padding = MatroskaTrackEntry.NANOSECONDS.rescale(paddingNanos, entry.timeBase);
        if (padding > 0) {
            var sideData = first.sideData().toBuilder().discard(padding, first.sideData().discardEnd()).build();
            unpacked.set(0, first.withSideData(sideData));
        }
    }

    /**
     * {@return how long the samples a frame codes last in the track's time base, or -1 when its bytes do not tell}
     *
     * @param entry the track
     * @param packet the frame
     */
    private long codedSamples(MatroskaTrackEntry entry, Packet packet) {
        if (entry.codec == Codec.VORBIS) {
            return -1;
        }
        for (var track : rawTracks == null ? List.<Track>of() : rawTracks) {
            if (track.id() == entry.number && track instanceof AudioTrack audio && audio.sampleRate() > 0) {
                var counter = PacketSamples.nominal(audio, audio.sampleRate());
                var samples = counter == null ? -1 : counter.count(packet);
                return samples <= 0 ? -1 : Rational.timeBaseOf(audio.sampleRate()).rescale(samples, entry.timeBase);
            }
        }
        return entry.codec == Codec.OPUS ? OPUS_RATE.rescale(opusSamples(packet.data()), entry.timeBase) : -1;
    }

    /**
     * Shortens the duration of the last queued frame by a {@code DiscardPadding}.
     *
     * @param paddingNanos the padding in nanoseconds; positive
     */
    private void trimLast(long paddingNanos) {
        var last = unpacked.getLast();
        var entry = byNumber.get((long) last.trackId());
        if (entry == null) {
            return;
        }
        // the padding counts from what the packet codes: a block may state no duration, or one that is without the
        // padding
        var coded = entry.vorbisSlot >= 0 && entry.vorbisSlot < state.vorbis.length && state.vorbis[entry.vorbisSlot + 2] > 0
                ? state.vorbis[entry.vorbisSlot + 2] : codedSamples(entry, last);
        if (coded > 0) {
            last = last.withTiming(last.pts(), last.dts(), coded);
        }
        if (last.duration() <= 0) {
            return;
        }
        var padding = MatroskaTrackEntry.NANOSECONDS.rescale(paddingNanos, entry.timeBase);
        var trimmed = Math.max(0, last.duration() - padding);
        var sideData = last.sideData().toBuilder().discard(last.sideData().discardStart(), last.duration() - trimmed)
                .build();
        unpacked.set(unpacked.size() - 1, last.withTiming(last.pts(), last.dts(), trimmed).withSideData(sideData));
    }

    /**
     * Splits a {@code SimpleBlock} or {@code Block} into frames and queues one packet per frame.
     *
     * <p>A block for an undeclared track, or whose header or lacing is inconsistent with its
     * size, is skipped.
     *
     * @param block the block bytes
     * @param simple whether the block is a {@code SimpleBlock}, whose flags carry the keyframe bit
     * @param referenced whether the enclosing {@code BlockGroup} has a {@code ReferenceBlock}
     * @param blockDuration the {@code BlockDuration}, or {@code -1}
     */
    private void readBlock(byte[] block, boolean simple, boolean referenced, long blockDuration)
            throws MediaException.Malformed, MediaException.MissingKey, MediaException.LimitExceeded {
        var layout = BlockLayout.parse(block);
        if (layout == null) {
            return;
        }
        var entry = byNumber.get(layout.trackNumber());
        if (entry == null) {
            return;
        }
        var keyframe = simple ? (layout.flags() & 0x80) != 0 : !referenced;
        var timestamp = state.clusterTimestamp + layout.relativeTimestamp();
        var frames = layout.frameCount();
        var encoded = entry.encodesFrames();
        // the samples of the earlier frames of an Opus or Vorbis lace, which time the later frames when no duration is
        // declared
        var laceSamples = entry.codec == Codec.OPUS || entry.codec == Codec.VORBIS ? 0L : -1L;
        for (var index = 0; index < frames; index++) {
            var offset = layout.frameOffset(index);
            var length = layout.frameLength(index);
            var data = encoded ? entry.decodeFrame(block, offset, length, limits) : java.util.Arrays.copyOfRange(block, offset, offset + length);
            queueFrame(entry, data, timestamp, index, frames, blockDuration, keyframe,
                    simple ? layout.flags() : layout.flags() & INVISIBLE, laceSamples);
            if (laceSamples >= 0) {
                var samples = entry.codec == Codec.VORBIS ? placeVorbis(entry, data, frames) : opusSamples(data);
                laceSamples = samples < 0 ? -1 : laceSamples + samples;
            }
        }
    }

    /**
     * Reads a {@code SimpleBlock} whose data starts at the reader position; an unlaced frame of a
     * track without content encodings is read straight into its packet, any other block goes
     * through {@link #readBlock(byte[], boolean, boolean, long)}.
     *
     * @param dataStart the absolute offset of the block data
     * @param size the block size
     */
    private void readSimpleBlock(long dataStart, long size) throws IOException, MediaException.Malformed,
            MediaException.MissingKey, MediaException.LimitExceeded, InterruptedException {
        LimitChecks.checkAllocation(limits, size);
        var first = size >= 4 ? reader.u8() : 0;
        var length = Integer.numberOfLeadingZeros(first) - 23;
        if (first == 0 || size < length + 3) {
            reader.seek(dataStart + size);
            return;
        }
        long track = first & (0xFF >> length);
        for (var index = 1; index < length; index++) {
            track = (track << 8) | reader.u8();
        }
        var relative = (short) reader.u16be();
        var flags = reader.u8();
        var entry = byNumber.get(track);
        if (entry == null) {
            reader.seek(dataStart + size);
            return;
        }
        if (((flags >> 1) & 3) != 0 || entry.encodesFrames()) {
            reader.seek(dataStart);
            readBlock(reader.bytes(size, Integer.MAX_VALUE), true, false, -1);
            return;
        }
        var data = new byte[(int) (size - length - 3)];
        reader.readFully(data, 0, data.length);
        queueFrame(entry, data, state.clusterTimestamp + relative, 0, 1, -1, (flags & 0x80) != 0, flags, -1);
        if (entry.codec == Codec.VORBIS) {
            placeVorbis(entry, data, 1);
        }
    }

    /**
     * A Vorbis packet with a short block behind a long one whose stamp is late by half the difference of the two, as
     * some versions of ffmpeg stamp it, or behind a pause of that length.
     *
     * @param packet the packet, as its block stamps it
     * @param track the track number
     * @param start the time its sound starts at without a pause
     * @param samples how long it lasts
     */
    private record LateVorbis(Packet packet, long track, long start, long samples) {
    }

    /**
     * Notes the Vorbis packet queued last and makes it say how late it is stamped where the blocks of the track are
     * stamped with ends, or where its stamp alone is late: the packet after it then starts where it would without the
     * delay, and after a real pause as much later as this one.
     *
     * @param entry the packet's track
     * @param data the packet
     * @param frames the number of frames in its block
     * @return the samples the packet lasts, or -1 when they are not known
     */
    private long placeVorbis(MatroskaTrackEntry entry, byte[] data, int frames) {
        var blocks = entry.vorbisBlocks();
        if (blocks == null) {
            return -1;
        }
        if (entry.vorbisSlot < 0) {
            entry.vorbisSlot = vorbisTracks++ * VORBIS_FIELDS;
        }
        var slot = entry.vorbisSlot;
        if (slot >= state.vorbis.length) {
            var known = state.vorbis.length;
            state.vorbis = java.util.Arrays.copyOf(state.vorbis, slot + VORBIS_FIELDS);
            java.util.Arrays.fill(state.vorbis, known, state.vorbis.length, -1);
        }
        var previousBlock = (int) state.vorbis[slot];
        var previousStart = state.vorbis[slot + 1];
        var previousSamples = state.vorbis[slot + 2];
        var first = previousBlock < 0;
        var block = blocks.block(data);
        var samples = block == 0 || first && state.jumped ? -1 : VorbisBlocks.duration(first ? 0 : previousBlock, block);
        var packet = unpacked.getLast();
        if (entry.stampsEnds && frames == 1 && (!first || state.jumped)) {
            packet = endStamped(packet, samples >= 0 ? samples : VorbisBlocks.duration(block, block));
            unpacked.set(unpacked.size() - 1, packet);
        }
        var start = PacketTimes.start(packet);
        var rounding = entry.timeBase.denominator() / 1000 + 2;
        if (state.late != null && state.late.track() == entry.number) {
            var late = state.late;
            state.late = null;
            if (start != Packet.NO_TIMESTAMP && Math.abs(start - late.start() - late.samples()) <= 2 * rounding) {
                restamp(late);
            }
        } else if (!entry.stampsEnds && frames == 1 && !first && previousSamples >= 0 && samples >= 0
                && start != Packet.NO_TIMESTAMP && previousStart != Packet.NO_TIMESTAMP && previousBlock > block) {
            var expected = previousStart + previousSamples;
            if (Math.abs(start - expected - (previousBlock - block) / 4) <= rounding) {
                state.late = new LateVorbis(packet, entry.number, expected, samples);
            }
        }
        state.vorbis[slot] = block;
        state.vorbis[slot + 1] = start;
        state.vorbis[slot + 2] = samples;
        return samples;
    }

    /**
     * Makes a packet in the queue say how much later than its sound it is stamped.
     *
     * @param late the packet and the time
     */
    private void restamp(LateVorbis late) {
        var queued = new ArrayList<Packet>();
        state.queue.forEach(queued::add);
        state.queue.clear();
        for (var packet : queued) {
            state.queue.add(packet == late.packet() ? packet.withSideData(packet.sideData().toBuilder()
                    .timestampDelay(Math.max(0, packet.pts() - late.start())).build()) : packet);
        }
    }

    /**
     * Queues one frame of a block as a packet.
     *
     * <p>Timestamps and durations are converted from the segment time base to the track's
     * {@link MatroskaTrackEntry#timeBase}. The first frame takes the block timestamp; a later
     * frame of a lace takes the block timestamp plus its offset in the lace, computed from the
     * frame duration: the track's {@code DefaultDuration}, or the {@code BlockDuration} divided
     * among the frames. Without either, the duration of an Opus frame comes from its TOC, a later
     * frame of an Opus or Vorbis lace takes the block timestamp plus the durations of the frames before it,
     * and a later frame of another codec gets no timestamp.
     *
     * @param entry the frame's track
     * @param data the frame bytes
     * @param timestamp the block timestamp, in segment time base units
     * @param index the index of the frame in its block
     * @param frames the number of frames in the block
     * @param blockDuration the {@code BlockDuration} in segment time base units, or {@code -1}
     * @param keyframe whether the block is a key frame
     * @param blockFlags the flags byte of a {@code SimpleBlock}, or the invisible bit of a {@code Block}
     * @param laceSamples the samples of the frames before this one in an Opus (48 kHz) or Vorbis lace, or
     * {@code -1} when they are not known
     */
    private void queueFrame(MatroskaTrackEntry entry, byte[] data, long timestamp, int index, int frames, long blockDuration,
                            boolean keyframe, int blockFlags, long laceSamples) {
        var base = entry.timeBase;
        var frameDuration = -1.0;
        if (entry.defaultDuration > 0) {
            frameDuration = entry.defaultDuration * (double) base.denominator() / (1e9 * base.numerator());
        } else if (blockDuration >= 0) {
            frameDuration = blockDuration * ((double) segmentBase.numerator() * base.denominator())
                    / ((double) segmentBase.denominator() * base.numerator()) / frames;
        }
        var start = segmentBase.rescale(timestamp, base);
        long pts;
        if (index == 0) {
            pts = start;
        } else {
            pts = frameDuration >= 0 ? start + Math.round(index * frameDuration)
                    : laceSamples < 0 ? Packet.NO_TIMESTAMP
                    : start + (entry.codec == Codec.OPUS ? OPUS_RATE.rescale(laceSamples, base) : laceSamples);
        }
        long duration;
        if (frames == 1 && blockDuration >= 0) {
            duration = segmentBase.rescale(blockDuration, base);
        } else if (frameDuration >= 0) {
            duration = Math.round((index + 1) * frameDuration) - Math.round(index * frameDuration);
        } else if (entry.codec == Codec.OPUS) {
            duration = OPUS_RATE.rescale(opusSamples(data), base);
        } else {
            duration = Packet.UNKNOWN_DURATION;
        }
        state.frameBytes += data.length;
        if (entry.adpcmBlockBytes > 0 && data.length > entry.adpcmBlockBytes) {
            queueBlocks(entry, data, pts, keyframe, blockFlags);
            return;
        }
        unpacked.add(withBlockFlags(new Packet((int) entry.number, data, pts,
                entry.reorders() ? Packet.NO_TIMESTAMP : pts, duration, keyframe), blockFlags));
    }

    /**
     * Queues the IMA or Microsoft ADPCM blocks of a frame that holds several, one packet each, timed in samples from
     * the frame's timestamp; trailing bytes too short for a block's headers and one group of codes are dropped.
     *
     * @param entry the frame's track, whose {@link MatroskaTrackEntry#adpcmBlockBytes} is the block size
     * @param data the frame bytes
     * @param pts the frame's timestamp in the track's sample time base, or {@link Packet#NO_TIMESTAMP}
     * @param keyframe whether the block is a key frame
     * @param blockFlags the flags byte of a {@code SimpleBlock}, or the invisible bit of a {@code Block}
     */
    private void queueBlocks(MatroskaTrackEntry entry, byte[] data, long pts, boolean keyframe, int blockFlags) {
        var codec = entry.codec;
        var channels = (int) Math.max(1, Math.min(entry.channels, Integer.MAX_VALUE));
        var time = pts;
        for (var offset = 0; offset < data.length; offset += entry.adpcmBlockBytes) {
            var length = AdpcmBlocks.tail(codec, Math.min(entry.adpcmBlockBytes, data.length - offset), channels,
                    entry.adpcmCodeSize);
            var samples = AdpcmBlocks.samples(codec, length, channels, entry.adpcmCodeSize);
            if (samples == 0) {
                break;
            }
            var block = java.util.Arrays.copyOfRange(data, offset, offset + length);
            unpacked.add(withBlockFlags(new Packet((int) entry.number, block, time, time, samples, keyframe),
                    blockFlags));
            time = time == Packet.NO_TIMESTAMP ? Packet.NO_TIMESTAMP : time + samples;
        }
    }

    /**
     * Returns a packet with the discardable and invisible flags of its block.
     *
     * @param packet a packet of the block
     * @param blockFlags the flags byte of a {@code SimpleBlock}, or the invisible bit of a {@code Block}
     * @return the packet, flagged
     */
    private static Packet withBlockFlags(Packet packet, int blockFlags) {
        if ((blockFlags & (DISCARDABLE | INVISIBLE)) != 0) {
            var flags = EnumSet.noneOf(PacketFlag.class);
            flags.addAll(packet.flags());
            if ((blockFlags & DISCARDABLE) != 0) {
                flags.add(PacketFlag.DISCARDABLE);
            }
            if ((blockFlags & INVISIBLE) != 0) {
                flags.add(PacketFlag.DISCARD);
            }
            return packet.withFlags(flags);
        }
        return packet;
    }

    /**
     * Returns the number of 48 kHz samples an Opus packet decodes to, from its TOC byte and frame
     * count, per RFC 6716 clause 3.1.
     *
     * @param packet the packet bytes
     * @return the duration in samples, or {@code 0} for an empty or invalid packet
     */
    static int opusSamples(byte[] packet) {
        if (packet.length == 0) {
            return 0;
        }
        var toc = packet[0] & 0xFF;
        var config = toc >> 3;
        int frameSamples;
        if (config < 12) {
            frameSamples = (config & 3) == 3 ? 2880 : 480 << (config & 3);
        } else if (config < 16) {
            frameSamples = (config & 1) == 0 ? 480 : 960;
        } else {
            frameSamples = 120 << (config & 3);
        }
        var frames = switch (toc & 3) {
            case 0 -> 1;
            case 1, 2 -> 2;
            default -> packet.length < 2 ? 0 : packet[1] & 0x3F;
        };
        var samples = frameSamples * frames;
        return samples > 5760 ? 0 : samples;
    }

    /**
     * Searches for the next {@code Cluster} identifier after damage and positions the reader on
     * it.
     *
     * @param damaged the offset where the damaged element started
     * @return {@code true} when a cluster was found, {@code false} at the end of the input
     */
    private boolean resync(long damaged) throws IOException, InterruptedException {
        state.inCluster = false;
        var found = scan(damaged + 1, false);
        if (found < 0) {
            return false;
        }
        reader.seek(found);
        return true;
    }

    /**
     * Searches the input for the four-byte identifier of a {@code Cluster}, or of any top-level
     * element.
     *
     * @param from the absolute offset where the search starts
     * @param anyTopLevel whether any top-level identifier matches, rather than only {@code Cluster}
     * @return the absolute offset of the identifier, or {@code -1} when the segment has none
     */
    private long scan(long from, boolean anyTopLevel) throws IOException, InterruptedException {
        var buffer = new byte[64 * 1024];
        var position = from;
        var limit = sourceSize >= 0 ? Math.min(sourceSize, segmentEnd) : segmentEnd;
        while (position + 4 <= limit) {
            var length = (int) Math.min(buffer.length, limit - position);
            var read = SourceBytes.readAvailable(source, position, buffer, 0, length);
            if (read < 4) {
                return -1;
            }
            for (var index = 0; index + 4 <= read; index++) {
                var lead = buffer[index] & 0xFF;
                if (lead < 0x10 || lead > 0x1F) {
                    continue;
                }
                var id = ((long) lead << 24) | ((buffer[index + 1] & 0xFF) << 16) | ((buffer[index + 2] & 0xFF) << 8)
                        | (buffer[index + 3] & 0xFF);
                if (id == EbmlIds.CLUSTER || (anyTopLevel && EbmlIds.isTopLevel(id) && id != EbmlIds.EBML && id != EbmlIds.SEGMENT)) {
                    return position + index;
                }
            }
            position += read - 3;
        }
        return -1;
    }

    /**
     * Describes the header and lacing of a {@code Block} or {@code SimpleBlock}, per RFC 9559
     * clause 10.
     *
     * @param trackNumber the track number
     * @param relativeTimestamp the signed timestamp relative to the cluster
     * @param flags the flags byte
     * @param offsets the offset of each frame in the block
     * @param lengths the length of each frame
     */
    record BlockLayout(long trackNumber, int relativeTimestamp, int flags, int[] offsets, int[] lengths) {
        /**
         * Parses a block header and its lacing.
         *
         * @param block the block bytes
         * @return the layout, or {@code null} when the header or lacing is inconsistent
         */
        static BlockLayout parse(byte[] block) {
            if (block.length < 4) {
                return null;
            }
            var first = block[0] & 0xFF;
            if (first == 0) {
                return null;
            }
            var length = Integer.numberOfLeadingZeros(first) - 23;
            if (block.length < length + 3) {
                return null;
            }
            long track = first & (0xFF >> length);
            for (var index = 1; index < length; index++) {
                track = (track << 8) | (block[index] & 0xFF);
            }
            var position = length;
            var relative = (short) (((block[position] & 0xFF) << 8) | (block[position + 1] & 0xFF));
            var flags = block[position + 2] & 0xFF;
            position += 3;
            var lacing = (flags >> 1) & 3;
            if (lacing == 0) {
                return new BlockLayout(track, relative, flags, new int[]{position}, new int[]{block.length - position});
            }
            if (position >= block.length) {
                return null;
            }
            var count = (block[position++] & 0xFF) + 1;
            var lengths = new int[count];
            var total = 0L;
            switch (lacing) {
                case 1 -> {
                    for (var frame = 0; frame < count - 1; frame++) {
                        var size = 0L;
                        while (true) {
                            if (position >= block.length) {
                                return null;
                            }
                            var value = block[position++] & 0xFF;
                            size += value;
                            if (value != 255) {
                                break;
                            }
                        }
                        if (size > block.length) {
                            return null;
                        }
                        lengths[frame] = (int) size;
                        total += size;
                    }
                }
                case 3 -> {
                    var previous = 0L;
                    for (var frame = 0; frame < count - 1; frame++) {
                        if (position >= block.length) {
                            return null;
                        }
                        var lead = block[position] & 0xFF;
                        if (lead == 0) {
                            return null;
                        }
                        var width = Integer.numberOfLeadingZeros(lead) - 23;
                        if (position + width > block.length) {
                            return null;
                        }
                        long value = lead & (0xFF >> width);
                        for (var index = 1; index < width; index++) {
                            value = (value << 8) | (block[position + index] & 0xFF);
                        }
                        position += width;
                        long size;
                        if (frame == 0) {
                            size = value;
                        } else {
                            size = previous + value - ((1L << (7 * width - 1)) - 1);
                        }
                        if (size < 0 || size > block.length) {
                            return null;
                        }
                        lengths[frame] = (int) size;
                        previous = size;
                        total += size;
                    }
                }
                default -> {
                    var remaining = block.length - position;
                    if (remaining % count != 0) {
                        return null;
                    }
                    java.util.Arrays.fill(lengths, remaining / count);
                    total = (long) remaining / count * (count - 1);
                }
            }
            var last = block.length - position - total;
            if (last < 0) {
                return null;
            }
            lengths[count - 1] = (int) last;
            var offsets = new int[count];
            var offset = position;
            for (var frame = 0; frame < count; frame++) {
                offsets[frame] = offset;
                offset += lengths[frame];
            }
            return new BlockLayout(track, relative, flags, offsets, lengths);
        }

        /**
         * {@return the number of frames, at least one}
         */
        int frameCount() {
            return offsets.length;
        }

        /**
         * Returns the offset of a frame.
         *
         * @param index the frame index
         * @return the offset in the block
         */
        int frameOffset(int index) {
            return offsets[index];
        }

        /**
         * Returns the length of a frame.
         *
         * @param index the frame index
         * @return the length in bytes
         */
        int frameLength(int index) {
            return lengths[index];
        }
    }
}
