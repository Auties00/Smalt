package com.github.auties00.smalt.image.heic.internal;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.nal.NalUnits;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;

import java.util.List;

/**
 * Decodes the NAL unit payloads of coded image items and sequence samples with a video decoding
 * engine of this module: HEVC for {@code hvc1} items and tracks, and AVC for {@code avc1} items and
 * {@code avc1} or {@code avc3} tracks.
 *
 * <p>An item is decoded on a fresh engine: the parameter sets of its configuration record first,
 * then the items it is predicted from ({@code pred} references), then the item itself, each
 * payload a sequence of NAL units prefixed by their length. A sequence keeps one engine for all
 * its samples, because each sample predicts from the ones before it. Instances are not
 * thread-safe: a grid decoded in parallel uses one instance per thread.
 */
abstract sealed class ItemDecoder permits HevcItemDecoder, AvcItemDecoder {
    /**
     * The resource bounds of every picture.
     */
    final MediaLimits limits;

    /**
     * The most pictures the engine decodes concurrently; 1 decodes on the calling thread.
     */
    final int threads;

    /**
     * The size of the NAL unit length prefixes of the current configuration.
     */
    int lengthSize = 4;

    /**
     * Whether an item rather than the samples of a sequence is being decoded: the first picture of
     * an item may be an intra picture that is not a random access point.
     */
    boolean decodingItem;

    /**
     * The payload {@link #feed} was interrupted in, or {@code null}.
     */
    private byte[] due;

    /**
     * The number of NAL units of that payload the engine has taken.
     */
    private int taken;

    /**
     * The number of NAL units of the payload the running call has reached.
     */
    private int reached;

    /**
     * Whether the engine was told of the end of the stream by a call of {@link #flush()} that was interrupted.
     */
    private boolean ending;

    /**
     * Constructs a decoder.
     *
     * @param limits the bounds checked against every picture
     * @param threads the most pictures decoded concurrently; 1 decodes on the calling thread
     */
    ItemDecoder(MediaLimits limits, int threads) {
        this.limits = limits;
        this.threads = threads;
    }

    /**
     * Returns a decoder for the items or samples of a codec.
     *
     * @param codec the codec of the payloads: {@link Codec#H264}, or HEVC for any other
     * @param limits the bounds checked against every picture
     * @param threads the most pictures decoded concurrently; 1 decodes on the calling thread
     * @return the decoder
     */
    static ItemDecoder of(Codec codec, MediaLimits limits, int threads) {
        return switch (codec) {
            case H264 -> new AvcItemDecoder(limits, threads);
            default -> new HevcItemDecoder(limits, threads);
        };
    }

    /**
     * Decodes a coded item, after the items it is predicted from.
     *
     * <p>The returned picture is the last one the engine outputs, cropped to its visible area. It
     * stays valid until the next call on this decoder. The first payload may hold a picture that is
     * not a random access point, such as an intra-coded trailing picture of an HEVC stream.
     *
     * @param configurations the configuration record of each payload
     * @param payloads the payloads in decoding order, the item's own payload last
     * @return the decoded picture
     * @throws MediaException.Malformed if a payload is corrupt or no intact picture is output
     * @throws MediaException.Unsupported if the item uses a coding tool the engine lacks
     * @throws MediaException.LimitExceeded if the picture exceeds the limits
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    CodedFrame decodeItem(List<byte[]> configurations, List<byte[]> payloads)
            throws MediaException, InterruptedException {
        CodedFrame last = null;
        decodingItem = true;
        open();
        try {
            for (var i = 0; i < payloads.size(); i++) {
                configure(configurations.get(i));
                feed(payloads.get(i), Packet.NO_TIMESTAMP, 0);
                last = latest(last);
            }
            flush();
            last = latest(last);
        } finally {
            close();
            decodingItem = false;
        }
        if (last == null) {
            throw new MediaException.Malformed("heic: the item shows no picture");
        }
        if (last instanceof AvcTile avc && avc.damaged()) {
            throw new MediaException.Malformed("heic: the item decodes to a damaged picture");
        }
        return last;
    }

    /**
     * Takes the pictures that are due and returns the last one.
     *
     * @param previous the result when none is due
     * @return the last picture due, or {@code previous}
     */
    private CodedFrame latest(CodedFrame previous) {
        var last = previous;
        for (var frame = next(); frame != null; frame = next()) {
            last = frame;
        }
        return last;
    }

    /**
     * Starts a new decoding state.
     */
    abstract void open();

    /**
     * Returns the next picture that is due, in output order, also after a call that failed.
     *
     * @return the picture, whose samples may be reused once this method is called again and another payload is fed,
     * or {@code null} when none is due
     */
    abstract CodedFrame next();

    /**
     * Feeds the parameter sets of a configuration record, unless they were fed last.
     *
     * @param record the configuration record, or {@code null} when the payloads carry their
     * parameter sets
     * @throws MediaException.Malformed if the record is corrupt
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    abstract void configure(byte[] record) throws MediaException, InterruptedException ;

    /**
     * Decodes one payload of length-prefixed NAL units as one access unit.
     *
     * <p>A call that an interrupt ends keeps its place: made again with the same array it goes on with the first unit
     * the engine did not take.
     *
     * @param data the payload
     * @param pts the presentation timestamp the pictures of the payload carry
     * @param duration the duration the pictures of the payload carry
     * @throws MediaException.Malformed if a length prefix runs past the payload or a NAL unit is
     * corrupt
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted
     */
    final void feed(byte[] data, long pts, long duration) throws MediaException, InterruptedException {
        if (due != data) {
            due = data;
            taken = 0;
            beginUnit(pts, duration);
        }
        reached = 0;
        var interrupted = false;
        var complete = false;
        try {
            forEachNal(data, (unit, offset, length) -> {
                if (reached++ >= taken) {
                    decodeNal(unit, offset, length);
                }
            });
            endUnit();
            complete = true;
        } catch (InterruptedException exception) {
            interrupted = true;
            throw exception;
        } finally {
            if (!interrupted) {
                due = null;
                if (!complete) {
                    abandonUnit();
                }
            }
        }
    }

    /**
     * Starts an access unit.
     *
     * @param pts the presentation timestamp its pictures carry
     * @param duration the duration its pictures carry
     */
    abstract void beginUnit(long pts, long duration);

    /**
     * Passes one NAL unit to the engine, after the waits it needs, and calls {@link #take()} at the point from which the
     * unit must not be passed again after an interrupt.
     *
     * @param data the array holding the unit
     * @param offset the index of its first byte
     * @param length its length in bytes
     * @throws MediaException if the unit cannot be decoded
     * @throws InterruptedException if the thread is interrupted
     */
    abstract void decodeNal(byte[] data, int offset, int length) throws MediaException, InterruptedException;

    /**
     * Completes the access unit; called again when an interrupt ends it.
     *
     * @throws MediaException if the unit cannot be decoded
     * @throws InterruptedException if the thread is interrupted
     */
    abstract void endUnit() throws MediaException, InterruptedException;

    /**
     * Gives up the access unit after a failure.
     */
    void abandonUnit() {
    }

    /**
     * Records that the engine has the NAL unit being passed.
     */
    final void take() {
        taken = reached;
    }

    /**
     * Forgets a payload and an end of the stream an interrupt left incomplete, for an engine that was just opened.
     */
    final void forget() {
        due = null;
        ending = false;
    }

    /**
     * Makes every picture still waiting in the engine due. A call that an interrupt ends is made again.
     */
    final void flush() throws MediaException, InterruptedException {
        var interrupted = false;
        try {
            finish(!ending);
        } catch (InterruptedException exception) {
            interrupted = true;
            throw exception;
        } finally {
            if (!interrupted) {
                ending = false;
            }
        }
    }

    /**
     * Ends the stream and waits for the pictures in flight.
     *
     * @param first whether the engine was not told of the end yet, after which the method calls {@link #endBegun()}
     */
    abstract void finish(boolean first) throws MediaException, InterruptedException;

    /**
     * Records that the engine was told of the end of the stream.
     */
    final void endBegun() {
        ending = true;
    }

    /**
     * Discards the decoding state, waiting for the pictures in flight.
     */
    abstract void close();

    /**
     * Passes the length-prefixed NAL units of a payload to a consumer.
     *
     * @param data the payload
     * @param consumer receives each NAL unit as an array, an offset and a length
     * @throws MediaException.Malformed if a length prefix runs past the payload
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while a unit is decoded
     */
    final void forEachNal(byte[] data, NalUnits.Sink<InterruptedException> consumer)
            throws MediaException, InterruptedException {
        var broken = NalUnits.forEachLengthPrefixed(data, lengthSize, consumer);
        if (broken < data.length) {
            if (broken + lengthSize > data.length) {
                throw new MediaException.Malformed("heic: truncated NAL unit length prefix");
            }
            throw new MediaException.Malformed("heic: NAL unit length " + NalUnits.readLength(data, broken, lengthSize)
                    + " exceeds the payload");
        }
    }
}
