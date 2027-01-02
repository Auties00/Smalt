package com.github.auties00.smalt.container.internal;

import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackDisposition;
import com.github.auties00.smalt.track.VideoTrack;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads the streams of an adaptive streaming presentation (the media playlists of an HLS master playlist, the
 * representations of a DASH manifest) as one demuxer: their tracks numbered from one in stream order, their packets
 * interleaved in decoding order, each stream's timestamps moved by its offset.
 *
 * <p>A stream whose demuxer is {@link Refillable}, such as a followed live playlist, may run out of packets before
 * it ends: its demuxer then returns {@code null} until it is refilled. The merge refills it, which may block, only
 * once every packet before the time its loaded media reaches has been read, so that the streams stay interleaved.
 *
 * <p>Instances are not thread-safe.
 */
public final class StreamMerge implements AutoCloseable {
    /**
     * The demuxer of a stream that grows while it is read: the packets it has returned {@code null} after are
     * followed by more once it is refilled.
     */
    public interface Refillable {
        /**
         * Loads more of the stream, waiting until there is more or the stream ends.
         *
         * @return {@code true} when the demuxer has more packets to read, {@code false} when the stream has ended
         * @throws IOException if reading the source fails
         * @throws MediaException if loading fails
         * @throws InterruptedException if the thread is interrupted while it waits for the source
         */
        boolean refill() throws IOException, MediaException, InterruptedException;

        /**
         * {@return the time the media loaded so far reaches on the stream's timeline, before its offset is added,
         * in microseconds: no packet read after a refill is earlier}
         */
        long horizonMicros();
    }

    /**
     * One stream of the presentation.
     *
     * @param demuxer the demuxer of the stream, closed with the merge
     * @param offsetMicros the time added to the stream's timestamps, in microseconds
     * @param language the ISO 639-2 language its tracks take when they declare none, or {@code null}
     * @param title the title of its tracks, or {@code null}
     * @param dispositions the dispositions of its tracks
     * @param resources what is closed after the demuxer: the sources it reads
     */
    public record Stream(Demuxer demuxer, long offsetMicros, String language, String title,
                         Set<TrackDisposition> dispositions, List<MediaSource> resources) {
        /**
         * Copies the lists of the stream.
         */
        public Stream {
            dispositions = Set.copyOf(dispositions);
            resources = List.copyOf(resources);
        }
    }

    /**
     * The streams, in order.
     */
    private final List<Stream> streams;

    /**
     * The tracks, renumbered.
     */
    private final List<Track> tracks = new ArrayList<>();

    /**
     * The identifiers the tracks of each stream have in it, by stream index.
     */
    private final int[][] innerIds;

    /**
     * The offset of each renumbered track in its time base, by renumbered identifier less one.
     */
    private final long[] offsets;

    /**
     * The stream index of each renumbered track, by renumbered identifier less one.
     */
    private final int[] streamOf;

    /**
     * The identifier of the first track of each stream, less one: a stream's tracks are numbered consecutively.
     */
    private final int[] firstIds;

    /**
     * What changes while the streams are read, beside their demuxers.
     */
    private static final class State implements ReaderState<State> {
        /**
         * The next packet of each stream, or {@code null} once it ended or before it was read.
         */
        private final Packet[] next;

        /**
         * The decoding time of each stream's next packet, in microseconds.
         */
        private final long[] times;

        /**
         * Whether each stream has ended.
         */
        private final boolean[] ended;

        /**
         * Whether each stream has run out of the packets loaded so far and must be refilled before it is read again.
         */
        private final boolean[] dry;

        /**
         * Whether the next packet of each stream must be read before the merge can go on: at the start and after a seek
         * or a refill.
         */
        private final boolean[] due;

        private State(int count) {
            next = new Packet[count];
            times = new long[count];
            ended = new boolean[count];
            dry = new boolean[count];
            due = new boolean[count];
        }

        @Override
        public void copyFrom(State from) {
            System.arraycopy(from.next, 0, next, 0, next.length);
            System.arraycopy(from.times, 0, times, 0, next.length);
            System.arraycopy(from.ended, 0, ended, 0, next.length);
            System.arraycopy(from.dry, 0, dry, 0, next.length);
            System.arraycopy(from.due, 0, due, 0, next.length);
        }
    }

    /**
     * Runs the calls of the merge, which an interrupt leaves as it was.
     */
    private final ReaderCalls<State> calls;

    /**
     * The state {@link #calls} saves.
     */
    private final State state;

    /**
     * Returns whether every stream's demuxer lands its seeks exactly, as {@link ExactSeeks} tells.
     *
     * @return {@code true} when all of them do
     */
    public boolean seeksExactly() {
        for (var stream : streams) {
            if (!ExactSeeks.exact(stream.demuxer())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Merges streams.
     *
     * @param streams the streams, in order
     */
    public StreamMerge(List<Stream> streams) {
        this.streams = List.copyOf(streams);
        this.calls = new ReaderCalls<>(() -> new State(this.streams.size()));
        this.state = calls.state();
        Arrays.fill(state.due, true);
        this.innerIds = new int[this.streams.size()][];
        this.firstIds = new int[this.streams.size()];
        var offsetList = new ArrayList<Long>();
        var streamList = new ArrayList<Integer>();
        for (var index = 0; index < this.streams.size(); index++) {
            var stream = this.streams.get(index);
            var inner = stream.demuxer().tracks();
            firstIds[index] = tracks.size();
            innerIds[index] = new int[inner.size()];
            for (var position = 0; position < inner.size(); position++) {
                var track = inner.get(position);
                innerIds[index][position] = track.id();
                tracks.add(renumber(track, tracks.size() + 1, stream.language(), stream.offsetMicros()));
                offsetList.add(Rational.MICROSECONDS.rescale(stream.offsetMicros(), track.timeBase()));
                streamList.add(index);
            }
        }
        this.offsets = offsetList.stream().mapToLong(Long::longValue).toArray();
        this.streamOf = streamList.stream().mapToInt(Integer::intValue).toArray();
    }

    /**
     * Returns the renumbered identifier of a track of a stream.
     *
     * @param index the stream index
     * @param innerId the identifier the track has in its stream
     * @return the renumbered identifier, or -1 for a track the stream did not list
     */
    private int outerId(int index, int innerId) {
        var inner = innerIds[index];
        for (var position = 0; position < inner.length; position++) {
            if (inner[position] == innerId) {
                return firstIds[index] + position + 1;
            }
        }
        return -1;
    }

    /**
     * Returns a track under another identifier, with a language when it declares none.
     *
     * @param track the track to renumber
     * @param id the identifier
     * @param language the ISO 639-2 language, or {@code null}
     * @param offsetMicros how much later the packets of the track are stamped, in microseconds
     * @return the track
     */
    private static Track renumber(Track track, int id, String language, long offsetMicros) {
        var end = track.duration() < 0 ? Track.UNKNOWN_DURATION
                : Math.max(0, track.duration() + Rational.MICROSECONDS.rescale(offsetMicros, track.timeBase()));
        var keep = language == null || track.language().filter(code -> !code.equals("und")).isPresent();
        return switch (track) {
            case VideoTrack video -> keep ? video.toBuilder().id(id).duration(end).build()
                    : video.toBuilder().id(id).duration(end).language(language).build();
            case AudioTrack audio -> keep ? audio.toBuilder().id(id).duration(end).build()
                    : audio.toBuilder().id(id).duration(end).language(language).build();
            case DataTrack data -> keep ? data.toBuilder().id(id).duration(end).build()
                    : data.toBuilder().id(id).duration(end).language(language).build();
        };
    }

    /**
     * {@return the tracks of every stream, numbered from one}
     */
    public List<Track> tracks() {
        return List.copyOf(tracks);
    }

    /**
     * Returns the metadata of a track: its stream's title.
     *
     * @param trackId the renumbered track identifier
     * @return the metadata
     */
    public Map<String, String> trackMetadata(int trackId) {
        if (trackId < 1 || trackId > tracks.size()) {
            return Map.of();
        }
        var index = streamOf[trackId - 1];
        var stream = streams.get(index);
        var inner = new HashMap<>(stream.demuxer().trackMetadata(innerId(index, trackId)));
        if (stream.title() != null) {
            inner.put("title", stream.title());
        }
        return Map.copyOf(inner);
    }

    /**
     * Returns the dispositions of a track: its stream's and its own.
     *
     * @param trackId the renumbered track identifier
     * @return the dispositions
     */
    public Set<TrackDisposition> trackDisposition(int trackId) {
        if (trackId < 1 || trackId > tracks.size()) {
            return Set.of();
        }
        var index = streamOf[trackId - 1];
        var stream = streams.get(index);
        var all = new HashSet<>(stream.demuxer().trackDisposition(innerId(index, trackId)));
        all.addAll(stream.dispositions());
        return Set.copyOf(all);
    }

    /**
     * Returns the identifier a renumbered track has in its stream.
     *
     * @param index the stream index
     * @param trackId the renumbered identifier
     * @return the inner identifier
     */
    private int innerId(int index, int trackId) {
        return innerIds[index][trackId - 1 - firstIds[index]];
    }

    /**
     * Returns the stream of a track.
     *
     * @param trackId the renumbered track identifier
     * @return the index of its stream, or -1 for an unknown identifier
     */
    public int streamIndex(int trackId) {
        return trackId < 1 || trackId > tracks.size() ? -1 : streamOf[trackId - 1];
    }

    /**
     * Returns the demuxer of a stream.
     *
     * @param index the stream index
     * @return the demuxer
     */
    public Demuxer demuxer(int index) {
        return streams.get(index).demuxer();
    }

    /**
     * Returns the identifier a track has in the demuxer of its stream.
     *
     * @param trackId the renumbered track identifier
     * @return the identifier in its stream
     * @throws IllegalArgumentException if the identifier names no track
     */
    public int innerTrackId(int trackId) {
        var index = streamIndex(trackId);
        if (index < 0) {
            throw new IllegalArgumentException("no track " + trackId);
        }
        return innerId(index, trackId);
    }

    /**
     * {@return the duration of the longest stream, in microseconds, or -1 when none reports one}
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public long durationMicros() throws IOException, MediaException, InterruptedException {
        var duration = -1L;
        for (var stream : streams) {
            var inner = stream.demuxer().durationMicros();
            if (inner >= 0) {
                duration = Math.max(duration, inner + stream.offsetMicros());
            }
        }
        return duration;
    }

    /**
     * Reads the next packet in decoding order across the streams.
     *
     * @return the packet, with its renumbered track identifier and moved timestamps, or {@code null} at the end
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public Packet read() throws IOException, MediaException, InterruptedException {
        return calls.call(this::readEarliest);
    }

    private Packet readEarliest() throws IOException, MediaException, InterruptedException {
        while (true) {
            for (var index = 0; index < streams.size(); index++) {
                if (state.due[index]) {
                    state.due[index] = false;
                    advance(index);
                    calls.progress();
                }
            }
            var earliest = -1;
            for (var index = 0; index < streams.size(); index++) {
                if (state.next[index] != null && (earliest < 0 || state.times[index] < state.times[earliest])) {
                    earliest = index;
                }
            }
            var refill = -1;
            var horizon = Long.MAX_VALUE;
            for (var index = 0; index < streams.size(); index++) {
                if (state.dry[index]) {
                    var reach = horizon(index);
                    if (refill < 0 || reach < horizon) {
                        refill = index;
                        horizon = reach;
                    }
                }
            }
            if (refill >= 0 && (earliest < 0 || horizon <= state.times[earliest])) {
                state.dry[refill] = false;
                if (((Refillable) streams.get(refill).demuxer()).refill()) {
                    state.due[refill] = true;
                } else {
                    state.ended[refill] = true;
                }
                calls.progress();
                continue;
            }
            if (earliest < 0) {
                return null;
            }
            var packet = state.next[earliest];
            advance(earliest);
            return packet;
        }
    }

    /**
     * Returns the time the loaded media of a refillable stream reaches on the presentation timeline.
     *
     * @param index the stream index
     * @return the time in microseconds
     */
    private long horizon(int index) {
        var stream = streams.get(index);
        var reach = ((Refillable) stream.demuxer()).horizonMicros();
        try {
            return Math.addExact(reach, stream.offsetMicros());
        } catch (ArithmeticException exception) {
            return reach < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
        }
    }

    /**
     * Reads the next packet of a stream.
     *
     * @param index the stream index
     */
    private void advance(int index) throws IOException, MediaException, InterruptedException {
        state.next[index] = null;
        if (state.ended[index]) {
            return;
        }
        var stream = streams.get(index);
        while (true) {
            var packet = stream.demuxer().read();
            if (packet == null) {
                if (stream.demuxer() instanceof Refillable) {
                    state.dry[index] = true;
                } else {
                    state.ended[index] = true;
                }
                return;
            }
            var id = outerId(index, packet.trackId());
            if (id < 0) {
                continue;
            }
            var offset = offsets[id - 1];
            var pts = packet.pts() == Packet.NO_TIMESTAMP ? Packet.NO_TIMESTAMP : packet.pts() + offset;
            var dts = packet.dts() == Packet.NO_TIMESTAMP ? Packet.NO_TIMESTAMP : packet.dts() + offset;
            var moved = new Packet(id, packet.data(), pts, dts, packet.duration(), packet.flags(),
                    packet.sideData());
            var time = dts != Packet.NO_TIMESTAMP ? dts : pts;
            if (time != Packet.NO_TIMESTAMP) {
                try {
                    state.times[index] = tracks.get(id - 1).timeBase().toMicros(time);
                } catch (ArithmeticException exception) {
                    // a time past the long range in microseconds still orders after (or before) every other
                    state.times[index] = time < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
                }
            }
            state.next[index] = moved;
            return;
        }
    }

    /**
     * {@return whether every stream can seek}
     */
    public boolean isSeekable() {
        for (var stream : streams) {
            if (!stream.demuxer().isSeekable()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Seeks every stream.
     *
     * @param micros the presentation time
     * @throws UnsupportedOperationException if a stream cannot seek
     * @throws IOException if reading the source fails
     * @throws MediaException if the content cannot be handled
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public void seek(long micros) throws IOException, MediaException, InterruptedException {
        calls.seek(() -> seekTo(micros));
    }

    private void seekTo(long micros) throws IOException, MediaException, InterruptedException {
        for (var index = 0; index < streams.size(); index++) {
            var stream = streams.get(index);
            stream.demuxer().seek(micros - stream.offsetMicros());
            state.ended[index] = false;
            state.dry[index] = false;
            state.next[index] = null;
            state.due[index] = true;
        }
    }

    @Override
    public void close() {
        RuntimeException failure = null;
        for (var stream : streams) {
            try {
                stream.demuxer().close();
            } catch (RuntimeException exception) {
                failure = failure == null ? exception : failure;
            }
            for (var resource : stream.resources()) {
                try {
                    resource.close();
                } catch (RuntimeException exception) {
                    failure = failure == null ? exception : failure;
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
