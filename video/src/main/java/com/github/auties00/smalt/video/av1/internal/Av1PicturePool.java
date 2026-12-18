package com.github.auties00.smalt.video.av1.internal;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.codec.SavedElements;
import com.github.auties00.smalt.internal.limits.LimitChecks;

import java.util.ArrayDeque;
import java.util.ArrayList;

/**
 * Recycles the planes of released pictures, so that a stream of equally sized frames allocates no
 * new planes once the reference slots are full.
 *
 * <p>The pool keeps at most {@link #MAX_FREE} free pictures; the free pictures of another geometry
 * are dropped when a new geometry is requested. Instances are not thread-safe; the decoding
 * thread owns them.
 */
public final class Av1PicturePool {
    /**
     * The most free pictures kept.
     */
    private static final int MAX_FREE = 10;

    /**
     * The free pictures, most recently released first.
     */
    private final ArrayDeque<Av1Picture> free = new ArrayDeque<>();

    /**
     * The free pictures when {@link #save()} was called, in their order.
     */
    private final SavedElements<Av1Picture> savedFree = new SavedElements<>();

    /**
     * The free pictures taken since {@link #save()}, with the samples they held.
     */
    private final ArrayList<Taken> taken = new ArrayList<>();

    /**
     * Sample arrays of earlier entries of {@link #taken}, to copy into.
     */
    private final ArrayDeque<short[][]> spare = new ArrayDeque<>();

    /**
     * Whether the samples of the free pictures taken are kept.
     */
    private boolean keeping;

    /**
     * The whole-state record that keeps what the pictures taken held, or {@code null}.
     */
    private Hold hold;

    /**
     * The resource limits checked before every allocation.
     */
    private final MediaLimits limits;

    /**
     * Constructs an empty pool.
     *
     * @param limits the resource limits checked before every allocation
     */
    public Av1PicturePool(MediaLimits limits) {
        this.limits = limits;
    }

    /**
     * Returns a picture of a geometry, reusing free planes when possible.
     *
     * @param w the frame width
     * @param h the frame height
     * @param layout the pixel layout, a {@code SequenceHeader.LAYOUT_} constant
     * @param bpc the bits per sample
     * @return the picture, with one holder and unspecified samples
     * @throws IllegalArgumentException if a dimension is not positive
     * @throws com.github.auties00.smalt.exception.MediaException.LimitExceeded if the picture exceeds the
     * limits
     */
    public Av1Picture obtain(int w, int h, int layout, int bpc) throws MediaException.LimitExceeded {
        LimitChecks.checkPictureLimits(limits, w, h);
        for (var it = free.iterator(); it.hasNext(); ) {
            var picture = it.next();
            if (picture.fits(w, h, layout)) {
                it.remove();
                if (keeping) {
                    keep(picture);
                }
                if (hold != null) {
                    hold.keep(picture);
                }
                picture.reset(w, h, bpc);
                return picture;
            }
        }
        free.clear();
        LimitChecks.checkAllocationLimits(limits, Av1Picture.samples(w, h, layout) * 2);
        return new Av1Picture(this, w, h, layout, bpc);
    }

    /**
     * Checks a geometry against limits as {@link #obtain(int, int, int, int)} checks it before it allocates, so
     * that an encoder can reject at construction a size whose pictures it would allocate later.
     *
     * @param limits the resource limits
     * @param w the frame width, positive
     * @param h the frame height, positive
     * @param layout the pixel layout, a {@code SequenceHeader.LAYOUT_} constant
     * @throws IllegalArgumentException if a dimension is not positive
     * @throws MediaException.LimitExceeded if a picture of the geometry exceeds the limits
     */
    public static void checkLimits(MediaLimits limits, int w, int h, int layout) throws MediaException.LimitExceeded {
        LimitChecks.checkPictureLimits(limits, w, h);
        LimitChecks.checkAllocationLimits(limits, Av1Picture.samples(w, h, layout) * 2);
    }

    /**
     * Takes back a picture that no holder references any more.
     *
     * @param picture the released picture, whose planes this pool may hand out again
     */
    void recycle(Av1Picture picture) {
        if (free.size() < MAX_FREE) {
            free.addFirst(picture);
        }
    }

    /**
     * Keeps the order of the free pictures and, from now on, the samples of those taken, for {@link #restore()}.
     *
     * <p>The search of the good-quality encoder reads samples next to a block before the picture holds them, where a
     * reused picture still has those of an earlier one, so a picture coded again must find them as the first attempt
     * did.
     */
    public void save() {
        forget();
        savedFree.save(free);
        keeping = true;
    }

    /**
     * Puts the free pictures and their samples back as they were at {@link #save()}. The pictures taken since then are
     * in use no more.
     */
    public void restore() {
        for (var entry : taken) {
            for (var plane = 0; plane < entry.samples.length; plane++) {
                if (entry.samples[plane] != null) {
                    System.arraycopy(entry.samples[plane], 0, entry.picture.data[plane], 0, entry.samples[plane].length);
                }
            }
        }
        savedFree.restore(free);
        forget();
    }

    /**
     * Ends what {@link #save()} began.
     */
    private void forget() {
        for (var entry : taken) {
            spare.add(entry.samples);
        }
        taken.clear();
        keeping = false;
    }

    /**
     * Copies the samples of a free picture that is taken.
     *
     * @param picture the picture whose samples are kept
     */
    private void keep(Av1Picture picture) {
        for (var entry : taken) {
            if (entry.picture == picture) {
                return;
            }
        }
        var samples = spare.isEmpty() ? new short[picture.data.length][] : spare.remove();
        for (var plane = 0; plane < samples.length; plane++) {
            var source = picture.data[plane];
            if (source == null) {
                samples[plane] = null;
                continue;
            }
            if (samples[plane] == null || samples[plane].length != source.length) {
                samples[plane] = new short[source.length];
            }
            System.arraycopy(source, 0, samples[plane], 0, source.length);
        }
        taken.add(new Taken(picture, samples));
    }

    /**
     * Starts a record of the whole pool, for an encoder that takes several frames back: the order of the free pictures
     * now and, from now on, what each free picture held when it is first taken. A new record replaces this one.
     *
     * @return the record
     */
    public Hold hold() {
        hold = new Hold();
        return hold;
    }

    /**
     * The free pictures at one time and what the pictures taken since held, for {@link #hold()}.
     */
    public final class Hold {
        /**
         * The free pictures when the record started, in their order.
         */
        private final ArrayList<Av1Picture> free = new ArrayList<>(Av1PicturePool.this.free);

        /**
         * What each picture taken since held when it was first taken.
         */
        private final ArrayList<Av1Picture.State> kept = new ArrayList<>();

        private Hold() {
        }

        /**
         * Keeps what a picture held, unless an earlier take kept it.
         *
         * @param picture the picture being taken
         */
        private void keep(Av1Picture picture) {
            for (var state : kept) {
                if (state.picture() == picture) {
                    return;
                }
            }
            kept.add(picture.state(true));
        }

        /**
         * Puts the free pictures, and the pictures taken since the record started, back as they were then. The record
         * goes on, so that this may run more than once.
         */
        public void restore() {
            for (var state : kept) {
                state.restore();
            }
            Av1PicturePool.this.free.clear();
            Av1PicturePool.this.free.addAll(free);
            hold = this;
        }

        /**
         * Ends the record. Neither method may be called after this one.
         */
        public void release() {
            kept.clear();
            if (hold == this) {
                hold = null;
            }
        }
    }

    /**
     * A free picture that was taken.
     *
     * @param picture the picture, in use since
     * @param samples the samples it held, by plane
     */
    private record Taken(Av1Picture picture, short[][] samples) {
    }
}
