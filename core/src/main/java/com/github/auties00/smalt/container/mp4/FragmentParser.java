package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.heif.BoxCursor;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/**
 * Appends the samples of a movie fragment ({@code moof}) to the sample indexes of its tracks.
 *
 * <p>Follows ISO/IEC 14496-12 clause 8.8: {@code tfhd} selects the track and overrides the
 * {@code trex} defaults, {@code tfdt} states the decoding time of the first sample, and each
 * {@code trun} lists samples whose data starts at the base data offset plus the run's data
 * offset. The base data offset is the {@code tfhd} value when present, otherwise the start of
 * the {@code moof} for the first track fragment (and for every track fragment when
 * {@code default-base-is-moof} is set), otherwise the end of the previous track fragment's data.
 * Runs without a data offset continue where the previous run's data ended. Sample flags mark a
 * sample as a sync sample unless {@code sample_is_non_sync_sample} is set or
 * {@code sample_depends_on} says it depends on other samples; samples a track fragment's
 * {@code sbgp} assigns to a random access ({@code rap } or {@code sync}) group are sync samples
 * too. The samples of a track fragment use the sample description its {@code tfhd} names, or else
 * the default of the track's {@code trex}.
 *
 * <p>The samples of a protected track take their Common Encryption auxiliary information (ISO/IEC 23001-7) from the
 * track fragment: the {@code seig} sample groups of its {@code sbgp} and {@code sgpd} boxes, then its sample
 * encryption box ({@code senc}), or, without one, the information its {@code saiz} and {@code saio}
 * boxes locate, whose offsets count from the base data offset.
 */
final class FragmentParser {
    /**
     * The {@code tfhd} flag announcing a base data offset.
     */
    private static final int TFHD_BASE_DATA_OFFSET = 0x000001;

    /**
     * The {@code tfhd} flag announcing a sample description index.
     */
    private static final int TFHD_DESCRIPTION_INDEX = 0x000002;

    /**
     * The {@code tfhd} flag announcing a default sample duration.
     */
    private static final int TFHD_DEFAULT_DURATION = 0x000008;

    /**
     * The {@code tfhd} flag announcing a default sample size.
     */
    private static final int TFHD_DEFAULT_SIZE = 0x000010;

    /**
     * The {@code tfhd} flag announcing default sample flags.
     */
    private static final int TFHD_DEFAULT_FLAGS = 0x000020;

    /**
     * The {@code tfhd} flag making the enclosing {@code moof} the base of every data offset.
     */
    private static final int TFHD_DEFAULT_BASE_IS_MOOF = 0x020000;

    /**
     * The {@code trun} flag announcing a data offset.
     */
    private static final int TRUN_DATA_OFFSET = 0x000001;

    /**
     * The {@code trun} flag announcing the flags of the first sample.
     */
    private static final int TRUN_FIRST_FLAGS = 0x000004;

    /**
     * The {@code trun} flag announcing per-sample durations.
     */
    private static final int TRUN_DURATION = 0x000100;

    /**
     * The {@code trun} flag announcing per-sample sizes.
     */
    private static final int TRUN_SIZE = 0x000200;

    /**
     * The {@code trun} flag announcing per-sample flags.
     */
    private static final int TRUN_FLAGS = 0x000400;

    /**
     * The {@code trun} flag announcing per-sample composition offsets.
     */
    private static final int TRUN_CTS = 0x000800;

    /**
     * The sample flag {@code sample_is_non_sync_sample}.
     */
    private static final int NON_SYNC = 0x00010000;

    private FragmentParser() {
        throw new AssertionError();
    }

    /**
     * Parses one {@code moof} and appends its samples.
     *
     * <p>An explicit base data offset is an absolute file offset (ISO/IEC 14496-12 8.8.7.1), except in a media
     * segment ({@code styp}) when it lies before the start of that segment: a DASH or CMAF segment is self-contained,
     * so such an offset counts from the start of the segment's own file, as in the segments of packagers that write
     * the offset of the media data in the segment (and a player that appends each segment on its own reads it).
     *
     * @param moof the box payload
     * @param moofStart the absolute file offset of the first byte of the {@code moof} box
     * @param segmentStart the absolute file offset of the {@code styp} box of the segment that holds the fragment, or
     * {@code -1} when it is in none
     * @param tracks the tracks of the movie
     * @param aux reads the sample auxiliary information that {@code saio} boxes locate
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if a box is corrupt
     * @throws MediaException.Unsupported if the input uses a feature that is not supported
     * @throws MediaException.LimitExceeded if a track exceeds the sample limit
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    static void parse(BoxCursor moof, long moofStart, long segmentStart, List<Mp4Track> tracks,
                      CencSamples.AuxSource aux) throws IOException, MediaException.Malformed,
            MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
        var previousEnd = moofStart;
        var firstTraf = true;
        while (moof.hasBox()) {
            var box = moof.nextBox();
            if (box.type() != BoxTypes.TRAF) {
                continue;
            }
            previousEnd = parseTrackFragment(box, moofStart, segmentStart, firstTraf ? moofStart : previousEnd, tracks,
                    aux);
            firstTraf = false;
        }
    }

    /**
     * Parses one {@code traf}.
     *
     * @param traf the box payload
     * @param moofStart the absolute offset of the enclosing {@code moof}
     * @param segmentStart the absolute offset of the segment that holds it, or {@code -1}
     * @param implicitBase the base data offset to use when neither {@code tfhd} nor
     * {@code default-base-is-moof} gives one
     * @param tracks the tracks of the movie
     * @param aux reads the sample auxiliary information that {@code saio} boxes locate
     * @return the absolute offset just past the last sample of this track fragment
     */
    private static long parseTrackFragment(BoxCursor traf, long moofStart, long segmentStart, long implicitBase,
                                           List<Mp4Track> tracks, CencSamples.AuxSource aux) throws IOException,
            MediaException.Malformed, MediaException.Unsupported, MediaException.LimitExceeded, InterruptedException {
        BoxCursor tfhd = null;
        BoxCursor tfdt = null;
        BoxCursor randomAccess = null;
        BoxCursor saiz = null, saio = null, senc = null, seigGroups = null, seigSamples = null;
        var start = traf.position();
        while (traf.hasBox()) {
            var box = traf.nextBox();
            switch (box.type()) {
                case BoxTypes.TFHD -> tfhd = tfhd == null ? box : tfhd;
                case BoxTypes.TFDT -> tfdt = tfdt == null ? box : tfdt;
                case BoxTypes.SBGP -> {
                    if (randomAccess == null && MovieParser.isRandomAccessGroup(box)) {
                        randomAccess = box;
                    } else if (seigSamples == null && MovieParser.isGroup(box, BoxTypes.SEIG)) {
                        seigSamples = box;
                    }
                }
                case BoxTypes.SGPD -> {
                    if (seigGroups == null && MovieParser.isGroup(box, BoxTypes.SEIG)) {
                        seigGroups = box;
                    }
                }
                case BoxTypes.SAIZ -> saiz = saiz == null ? box : saiz;
                case BoxTypes.SAIO -> saio = saio == null ? box : saio;
                case BoxTypes.SENC -> senc = senc == null ? box : senc;
                default -> {
                }
            }
        }
        if (tfhd == null) {
            throw new MediaException.Malformed("traf without tfhd");
        }
        var flags = tfhd.fullBoxHeader() & 0xFFFFFF;
        var trackId = tfhd.s32();
        Mp4Track track = null;
        for (var candidate : tracks) {
            if (candidate.fileId == trackId) {
                track = candidate;
                break;
            }
        }
        if (track == null) {
            return implicitBase;
        }
        var base = implicitBase;
        if ((flags & TFHD_BASE_DATA_OFFSET) != 0) {
            base = tfhd.u64();
            if (base < 0) {
                throw new MediaException.Malformed("negative base data offset");
            }
            if (segmentStart > 0 && base < segmentStart) {
                base += segmentStart;
            }
        } else if ((flags & TFHD_DEFAULT_BASE_IS_MOOF) != 0) {
            base = moofStart;
        }
        var description = track.defaultDescription;
        if ((flags & TFHD_DESCRIPTION_INDEX) != 0) {
            description = MovieParser.descriptionIndex(tfhd.u32(), track.entries.length);
        }
        var defaultDuration = (flags & TFHD_DEFAULT_DURATION) != 0 ? tfhd.u32() : track.defaultDuration;
        var defaultSize = (flags & TFHD_DEFAULT_SIZE) != 0 ? tfhd.u32() : track.defaultSize;
        var defaultFlags = (flags & TFHD_DEFAULT_FLAGS) != 0 ? tfhd.s32() : track.defaultFlags;
        if (tfdt != null) {
            var version = tfdt.fullBoxHeader() >>> 24;
            track.nextFragmentDts = version == 1 ? tfdt.u64() : tfdt.u32();
        }
        var position = base;
        var first = track.samples.count;
        var runs = new int[4];
        var runCount = 0;
        traf.position(start);
        while (traf.hasBox()) {
            var box = traf.nextBox();
            if (box.type() == BoxTypes.TRUN) {
                if (runCount == runs.length - 1) {
                    runs = Arrays.copyOf(runs, runs.length * 2);
                }
                runs[runCount++] = track.samples.count;
                position = parseRun(box, track, base, position, defaultDuration, defaultSize, defaultFlags, description);
            }
        }
        runs[runCount++] = track.samples.count;
        if (randomAccess != null) {
            MovieParser.markRandomAccess(track.samples, randomAccess, first, track.samples.count);
        }
        var cenc = track.cenc;
        var end = track.samples.count;
        if (cenc != null && end > first) {
            var fragmentGroups = -1;
            if (seigGroups != null) {
                var groups = cenc.groups.size();
                if (cenc.addGroups(seigGroups) >= 0) {
                    fragmentGroups = groups;
                }
            }
            if (seigSamples != null) {
                cenc.assignGroups(seigSamples, track.samples, first, end, fragmentGroups);
            }
            if (senc != null) {
                cenc.readSampleEncryption(senc, track, first, end);
            } else if (saiz != null && saio != null) {
                cenc.readAuxiliaryInfo(saiz, saio, track, Arrays.copyOf(runs, runCount), base, aux,
                        track.protection().scheme());
            }
        }
        return position;
    }

    /**
     * Parses one {@code trun} and appends its samples to the track.
     *
     * <p>Composition offsets are read as signed values in both versions of the box, because
     * writers use version 0 for negative offsets too.
     *
     * @param trun the box payload
     * @param track the track the run belongs to
     * @param base the base data offset of the track fragment
     * @param position the offset where the previous run's data ended
     * @param defaultDuration the default sample duration
     * @param defaultSize the default sample size
     * @param defaultFlags the default sample flags
     * @param description the zero-based sample description index of the run's samples
     * @return the absolute offset just past the run's data
     */
    private static long parseRun(BoxCursor trun, Mp4Track track, long base, long position, long defaultDuration,
                                 long defaultSize, int defaultFlags, int description) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        var flags = trun.fullBoxHeader() & 0xFFFFFF;
        var count = trun.u32();
        if ((flags & TRUN_DATA_OFFSET) != 0) {
            position = base + trun.s32();
            if (position < 0) {
                throw new MediaException.Malformed("negative trun data offset");
            }
        }
        var firstFlags = (flags & TRUN_FIRST_FLAGS) != 0 ? trun.s32() : 0;
        var recordSize = ((flags & TRUN_DURATION) != 0 ? 4 : 0) + ((flags & TRUN_SIZE) != 0 ? 4 : 0)
                + ((flags & TRUN_FLAGS) != 0 ? 4 : 0) + ((flags & TRUN_CTS) != 0 ? 4 : 0);
        if (count * recordSize > trun.remaining()) {
            throw new MediaException.Malformed("trun declares " + count + " samples in " + trun.remaining() + " bytes");
        }
        var table = track.samples;
        table.ensureCapacity(count);
        var dts = track.nextFragmentDts;
        for (var index = 0L; index < count; index++) {
            var duration = (flags & TRUN_DURATION) != 0 ? trun.u32() : defaultDuration;
            var size = (flags & TRUN_SIZE) != 0 ? trun.u32() : defaultSize;
            int sampleFlags;
            if ((flags & TRUN_FLAGS) != 0) {
                sampleFlags = trun.s32();
            } else if (index == 0 && (flags & TRUN_FIRST_FLAGS) != 0) {
                sampleFlags = firstFlags;
            } else {
                sampleFlags = defaultFlags;
            }
            var cts = (flags & TRUN_CTS) != 0 ? trun.s32() : 0;
            if (size > Integer.MAX_VALUE) {
                throw new MediaException.Malformed("fragment sample size " + size + " is too large");
            }
            var keyframe = (sampleFlags & NON_SYNC) == 0 && ((sampleFlags >>> 24) & 3) != 1;
            table.add(position, (int) size, dts, (int) duration, cts, keyframe);
            table.setDescription(table.count - 1, description);
            position += size;
            dts += duration;
        }
        track.nextFragmentDts = dts;
        return position;
    }
}
