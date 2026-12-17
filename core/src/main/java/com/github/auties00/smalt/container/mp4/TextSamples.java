package com.github.auties00.smalt.container.mp4;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.subtitle.CueSegmenter;
import com.github.auties00.smalt.internal.subtitle.SimpleText;
import com.github.auties00.smalt.internal.subtitle.TimedText;
import com.github.auties00.smalt.internal.subtitle.WebVttSamples;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Turns the packets of a text subtitle track into the gapless, non-overlapping samples an MP4
 * subtitle track stores.
 *
 * <p>Packets may overlap and leave gaps, as cues do. The timeline is cut wherever a cue starts or
 * ends ({@link CueSegmenter}); each piece becomes one sample holding every cue shown during it:
 * for {@link Codec#MOV_TEXT} the packet itself when one cue is shown, the cue texts on separate
 * lines when several are, and an empty sample in a gap; for {@link Codec#WEBVTT} one {@code vttc}
 * box per cue, or a {@code vtte} box in a gap; for a plain text track ({@code stxt} or {@code sbtt} of
 * {@code text/plain} samples) the packet itself when one cue is shown, the cue texts on separate lines when several
 * are, and a sample of one line feed, a blank line that shows nothing, in a gap (a sample of no bytes would show
 * nothing too, but ffmpeg 8 refuses a movie fragment that holds one). The timeline starts at zero, so a first cue that
 * starts later is preceded by an empty sample. A packet without a duration lasts until the next
 * packet starts, and is dropped when it is the last. An empty 3GPP sample or a blank plain text sample only clears
 * the screen, so it adds no cue.
 *
 * <p>The packets of a {@link Codec#TTML} track are whole documents, which must not overlap: each
 * becomes one sample, and a gap, the start of the track included, becomes a sample holding a
 * document that shows nothing. Packets without a duration follow the same rule as cues. A document followed by
 * image resources comes with its sub-samples ({@link TtmlEntries#subsamples(byte[], int, int)}).
 *
 * <p>Instances are not thread-safe.
 *
 * @param <X> the exception of the sink that is not an {@link IOException} or a {@link MediaException}
 */
final class TextSamples<X extends Exception> {
    /**
     * Receives the samples.
     *
     * @param <X> the exception of the sink
     */
    @FunctionalInterface
    interface Sink<X extends Exception> {
        /**
         * Receives one sample.
         *
         * @param trackId the track identifier
         * @param data the sample bytes, a new array
         * @param time the sample time in track time-base units
         * @param duration the sample duration in track time-base units, positive
         * @param subsamples the sizes of the sample's sub-samples, or {@code null} when it has none
         * @throws IOException if reading the source fails
         * @throws MediaException.Malformed if the data is corrupt
         * @throws MediaException.CapacityExceeded if the output cannot represent the result
         * @throws X if the sink fails otherwise
         */
        void sample(int trackId, byte[] data, long time, long duration, int[] subsamples)
                throws IOException, MediaException.Malformed, MediaException.CapacityExceeded, X;
    }

    /**
     * The track identifier.
     */
    private final int trackId;

    /**
     * The codec, {@link Codec#MOV_TEXT}, {@link Codec#WEBVTT}, {@link Codec#TTML}, or {@link Codec#DATA} for a plain
     * text track.
     */
    private final Codec codec;

    /**
     * The receiver of the samples.
     */
    private final Sink<X> sink;

    /**
     * The end of the last TTML sample, in track time-base units.
     */
    private long position;

    /**
     * The cutter of the timeline.
     */
    private final CueSegmenter<Object, X> segmenter;

    /**
     * The packet without a duration waiting for the next start, or {@code null}.
     */
    private Packet open;

    /**
     * Constructs the sample writer of one track.
     *
     * @param track a track {@link #handles(Track)} accepts
     * @param sink the receiver of the samples
     */
    TextSamples(Track track, Sink<X> sink) {
        var trackId = track.id();
        this.trackId = trackId;
        this.codec = track.codec();
        this.sink = sink;
        this.segmenter = new CueSegmenter<>((start, end, cues) -> sink.sample(trackId, encode(cues), start, end - start,
                null));
    }

    /**
     * Returns whether a track is written through this class.
     *
     * @param track the track to look up
     * @return {@code true} for {@link Codec#MOV_TEXT}, {@link Codec#WEBVTT}, {@link Codec#TTML} and plain text tracks
     */
    static boolean handles(Track track) {
        var codec = track.codec();
        return codec == Codec.MOV_TEXT || codec == Codec.WEBVTT || codec == Codec.TTML || SimpleText.isPlainText(track);
    }

    /**
     * {@return why {@link #offer} would reject a packet, or {@code null} when it accepts it}
     *
     * @param packet the packet, in start order
     */
    String problem(Packet packet) {
        var start = packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts();
        if (start == Packet.NO_TIMESTAMP) {
            start = codec == Codec.TTML ? position : segmenter.position();
        }
        if (packet.duration() > 0 && start > Long.MAX_VALUE - packet.duration()) {
            return "a packet of track " + trackId + " ends past the range of timestamps";
        }
        if (codec != Codec.TTML) {
            return null;
        }
        if (start < 0) {
            return "a TTML packet of track " + trackId + " starts at " + start + ", before the start of the track";
        }
        var reached = open == null ? position : Math.max(position, startOf(open));
        return start >= reached ? null : "TTML packets of track " + trackId + " overlap: a packet starts at " + start
                + " and the track already reaches " + reached;
    }

    /**
     * Adds one packet.
     *
     * @param packet the packet, in start order
     * @throws IllegalArgumentException if the packet of a TTML track starts before zero or before
     * the previous one ends
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws X if the sink fails otherwise
     */
    void offer(Packet packet) throws IOException, MediaException.Malformed, MediaException.CapacityExceeded,
            X {
        var start = packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts();
        if (start == Packet.NO_TIMESTAMP) {
            start = codec == Codec.TTML ? position : segmenter.position();
        }
        if (open != null) {
            add(open, startOf(open), start);
            open = null;
        }
        if (packet.duration() <= 0) {
            open = packet.withTiming(start, start, 0);
            return;
        }
        add(packet, start, start + packet.duration());
    }

    /**
     * Emits the remaining samples.
     */
    void finish() throws IOException, MediaException.Malformed, MediaException.CapacityExceeded, X {
        open = null;
        segmenter.finish();
    }

    /**
     * Saves the state that {@link #finish()} changes, for a call of a muxer that may be taken back.
     *
     * @return puts the track back to its state at the time of this call
     */
    Runnable undo() {
        var position = this.position;
        var open = this.open;
        var segmenter = this.segmenter.undo();
        return () -> {
            this.position = position;
            this.open = open;
            segmenter.run();
        };
    }

    /**
     * Returns the start of a packet whose timing was normalized.
     *
     * @param packet a packet whose duration was resolved
     * @return its presentation timestamp
     */
    private static long startOf(Packet packet) {
        return packet.pts();
    }

    /**
     * Adds the cue of a packet to the timeline.
     *
     * @param packet the packet holding the cue
     * @param start the cue start
     * @param end the cue end
     */
    private void add(Packet packet, long start, long end) throws IOException, MediaException.Malformed,
            MediaException.CapacityExceeded, X {
        if (codec == Codec.TTML) {
            addDocument(packet, start, end);
        } else if (codec == Codec.MOV_TEXT) {
            if (!TimedText.isEmpty(packet.data())) {
                segmenter.offer(start, end, packet.data());
            }
        } else if (codec == Codec.DATA) {
            if (!SimpleText.decode(packet.data()).isBlank()) {
                segmenter.offer(start, end, packet.data());
            }
        } else {
            segmenter.offer(start, end, WebVttSamples.cue(packet));
        }
    }

    /**
     * Emits the sample of a TTML document, preceded by an empty document when it starts after the
     * previous sample ends.
     *
     * @param packet the packet holding the document
     * @param start the document start
     * @param end the document end
     * @throws IllegalArgumentException if the document starts before zero or before the previous
     * sample ends
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.CapacityExceeded if the output exceeds what its format can represent
     * @throws X if the sink fails otherwise
     */
    private void addDocument(Packet packet, long start, long end) throws IOException, MediaException.Malformed,
            MediaException.CapacityExceeded, X {
        if (start < 0) {
            throw new IllegalArgumentException("a TTML packet of track " + trackId + " starts at " + start
                    + ", before the start of the track");
        }
        if (start < position || end < start) {
            throw new IllegalArgumentException("TTML packets of track " + trackId + " overlap: a packet spans " + start
                    + " to " + end + " and the track already reaches " + position);
        }
        if (end == start) {
            return;
        }
        if (start > position) {
            sink.sample(trackId, TtmlEntries.emptyDocument(), position, start - position, null);
        }
        var data = packet.data().clone();
        sink.sample(trackId, data, start, end - start, TtmlEntries.subsamples(data, 0, data.length));
        position = end;
    }

    /**
     * Encodes the sample of the cues shown during one piece of the timeline.
     *
     * @param cues the cue values: sample bytes for 3GPP timed text and plain text, cues for WebVTT
     * @return the sample
     */
    private byte[] encode(List<Object> cues) {
        if (codec == Codec.DATA) {
            if (cues.isEmpty()) {
                return SimpleText.encode("\n");
            }
            if (cues.size() == 1) {
                return ((byte[]) cues.getFirst()).clone();
            }
            var text = new StringBuilder();
            for (var cue : cues) {
                if (!text.isEmpty()) {
                    text.append('\n');
                }
                text.append(SimpleText.decode((byte[]) cue));
            }
            return SimpleText.encode(text.toString());
        }
        if (codec == Codec.MOV_TEXT) {
            if (cues.isEmpty()) {
                return TimedText.emptySample();
            }
            if (cues.size() == 1) {
                return ((byte[]) cues.getFirst()).clone();
            }
            var samples = new ArrayList<byte[]>(cues.size());
            for (var cue : cues) {
                samples.add((byte[]) cue);
            }
            return TimedText.merge(samples);
        }
        var list = new ArrayList<WebVttSamples.Cue>(cues.size());
        for (var cue : cues) {
            list.add((WebVttSamples.Cue) cue);
        }
        return WebVttSamples.encode(list);
    }

    /**
     * {@return the track identifier}
     */
    int trackId() {
        return trackId;
    }
}
