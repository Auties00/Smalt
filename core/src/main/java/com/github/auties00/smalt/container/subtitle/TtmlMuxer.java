package com.github.auties00.smalt.container.subtitle;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.CallOutput;
import com.github.auties00.smalt.internal.subtitle.TtmlDocument;
import com.github.auties00.smalt.internal.subtitle.TtmlMetadata;
import com.github.auties00.smalt.internal.subtitle.TtmlWriter;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.StandardTag;
import com.github.auties00.smalt.subtitle.TtmlProfile;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;

/**
 * Writes a TTML file from one {@link Codec#TTML} track.
 *
 * <p>A track of one document, or of documents that are all the same, is written as that document,
 * unchanged. A track of several documents, as the samples of an MP4 {@code stpp} track are, is written as
 * one document holding their cues: each document's cues are cut to its packet's span, the pieces of a cue
 * that continues across documents joined, and the result written in the muxer's {@link TtmlProfile} (the IMSC
 * 1.0.1 text profile by default), its styles, placements and speakers kept as far as cues carry them. The file is
 * written by {@link #finish()}.
 *
 * <p>Tags set with {@link #setTags(MediaTags)} replace the document metadata of the head: the {@code title},
 * {@code description} and {@code copyright} tags become its {@code ttm:title}, {@code ttm:desc} and
 * {@code ttm:copyright} elements, as {@link TtmlDemuxer} reads them back, in a {@code metadata} element that is the
 * first child of {@code head}; the head's old elements of those names are removed and the rest of the document is
 * kept byte for byte, re-encoded in UTF-8 when it had another encoding.
 *
 * <p>Instances are not thread-safe.
 */
public final class TtmlMuxer implements Muxer {
    /**
     * The output.
     */
    private final CallOutput output;

    /**
     * The profile a document merged from several is written in.
     */
    private final TtmlProfile profile;

    /**
     * The documents received.
     */
    private final List<Document> documents = new ArrayList<>();

    /**
     * The declared track, or {@code null}.
     */
    private Track track;

    /**
     * Whether {@link #finish()} or {@link #close()} ran.
     */
    private boolean finished;

    /**
     * The tags of {@link #setTags(MediaTags)}, or {@code null}.
     */
    private MediaTags tags;

    /**
     * Holds one document and its span.
     *
     * @param data the document bytes
     * @param startMicros the packet start
     * @param endMicros the packet end, {@code Long.MAX_VALUE} for a packet without a duration
     */
    private record Document(byte[] data, long startMicros, long endMicros) {
    }

    /**
     * Constructs a muxer writing to a sink from its current position.
     *
     * @param output the sink; not closed by the muxer
     */
    public TtmlMuxer(MediaSink output) {
        this(output, TtmlProfile.IMSC1_TEXT);
    }

    /**
     * Constructs a muxer writing to a sink from its current position, merging several documents into one of a
     * profile.
     *
     * @param output the sink; not closed by the muxer
     * @param profile the profile of a document merged from several; a track of one document is written unchanged
     */
    public TtmlMuxer(MediaSink output, TtmlProfile profile) {
        this.output = new CallOutput(output);
        this.profile = Objects.requireNonNull(profile, "profile");
    }

    /**
     * Returns whether the muxer accepts tracks of a codec.
     *
     * @param codec the codec to look up
     * @return {@code true} for {@link Codec#TTML} only
     */
    public static boolean supports(Codec codec) {
        return codec == Codec.TTML;
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if a track is already declared or its codec is not {@link Codec#TTML}
     */
    @Override
    public void addTrack(Track track) throws MediaException.Malformed, MediaException.Unsupported {
        Objects.requireNonNull(track, "track");
        if (finished || !documents.isEmpty()) {
            throw new IllegalStateException("tracks must be declared before the first packet");
        }
        if (this.track != null) {
            throw new IllegalArgumentException("a TTML file holds one track");
        }
        if (track.codec() != Codec.TTML) {
            throw new IllegalArgumentException("TTML files cannot carry " + track.codec().displayName());
        }
        this.track = track;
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
     * <p>The tags replace the document metadata, as the class description states; other tags, pictures,
     * attachments and chapters are not stored.
     *
     * @throws IllegalStateException if a packet was already written or the muxer is finished
     */
    @Override
    public void setTags(MediaTags tags) throws MediaException.Unsupported, MediaException.CapacityExceeded {
        Objects.requireNonNull(tags, "tags");
        if (finished || !documents.isEmpty()) {
            throw new IllegalStateException("tags must be set before the first packet");
        }
        this.tags = tags;
    }

    @Override
    public void writePacket(Packet packet)
            throws MediaException.Malformed, MediaException.Unsupported, MediaException.CapacityExceeded {
        Objects.requireNonNull(packet, "packet");
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        if (track == null || packet.trackId() != track.id()) {
            throw new IllegalArgumentException("packet for undeclared track " + packet.trackId());
        }
        var timeBase = track.timeBase();
        var time = packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts();
        var start = time == Packet.NO_TIMESTAMP ? 0 : micros(timeBase, time);
        var end = packet.duration() > 0 ? start + micros(timeBase, packet.duration()) : Long.MAX_VALUE;
        documents.add(new Document(packet.data().clone(), start, end));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IOException {@inheritDoc}
     * @throws MediaException.Malformed if the track has several documents and one is not a well-formed TTML
     * document
     * @throws MediaException.LimitExceeded if a document parsed exceeds the {@linkplain MediaLimits#defaults() default
     * limits}
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public void finish()
            throws IOException, MediaException.Malformed, MediaException.LimitExceeded, MediaException.CapacityExceeded,
                   InterruptedException {
        output.<MediaException.Malformed, MediaException.LimitExceeded, MediaException.CapacityExceeded>finish(
                this::complete, undoFinish());
    }

    private Runnable undoFinish() {
        var finished = this.finished;
        return () -> this.finished = finished;
    }

    private void complete()
            throws IOException, MediaException.Malformed, MediaException.LimitExceeded,
                   MediaException.CapacityExceeded {
        if (finished) {
            throw new IllegalStateException("the muxer is already finished");
        }
        finished = true;
        if (!documents.isEmpty() && documents.stream().allMatch(document -> Arrays.equals(document.data(),
                documents.getFirst().data()))) {
            output.write(withTags(documents.getFirst().data()));
            return;
        }
        var cues = new ArrayList<TtmlDocument.Cue>();
        for (var document : documents) {
            for (var cue : TtmlDocument.parse(document.data(), MediaLimits.DEFAULT).cues()) {
                var start = Math.max(cue.startMicros(), document.startMicros());
                var end = Math.min(cue.endMicros(), document.endMicros());
                if (end > start) {
                    cues.add(new TtmlDocument.Cue(start, end, cue.text()));
                }
            }
        }
        cues.sort(Comparator.comparingLong(TtmlDocument.Cue::startMicros));
        var joined = new ArrayList<TtmlDocument.Cue>(cues.size());
        for (var cue : cues) {
            var merged = false;
            for (var index = joined.size() - 1; index >= 0 && index >= joined.size() - 16; index--) {
                var previous = joined.get(index);
                if (previous.endMicros() == cue.startMicros() && previous.text().equals(cue.text())) {
                    joined.set(index, new TtmlDocument.Cue(previous.startMicros(), cue.endMicros(), previous.text()));
                    merged = true;
                    break;
                }
            }
            if (!merged) {
                joined.add(cue);
            }
        }
        output.write(withTags(TtmlWriter.writeStyled(joined, profile)));
    }

    /**
     * Writes the tags into a document.
     *
     * @param document the document bytes
     * @return the document with the tags as its metadata, or {@code document} itself without tags
     */
    private byte[] withTags(byte[] document) throws MediaException.Malformed, MediaException.LimitExceeded {
        if (tags == null) {
            return document;
        }
        var values = new HashMap<String, String>();
        tags.get(StandardTag.TITLE).ifPresent(value -> values.put("title", value));
        tags.get(StandardTag.DESCRIPTION).ifPresent(value -> values.put("desc", value));
        tags.get(StandardTag.COPYRIGHT).ifPresent(value -> values.put("copyright", value));
        return TtmlMetadata.apply(document, values, MediaLimits.DEFAULT);
    }

    @Override
    public void close() {
        finished = true;
        output.close();
    }

    /**
     * Converts a time to microseconds, saturating instead of overflowing.
     *
     * @param timeBase the time base
     * @param value the time in time-base units
     * @return the time in microseconds
     */
    private static long micros(Rational timeBase, long value) {
        try {
            return timeBase.toMicros(value);
        } catch (ArithmeticException exception) {
            return value < 0 ? 0 : Long.MAX_VALUE / 4;
        }
    }
}
