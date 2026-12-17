package com.github.auties00.smalt.image.webp.internal.anim;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AnimationFrame;
import com.github.auties00.smalt.image.AnimationReader;
import com.github.auties00.smalt.image.RgbaPicture;

import com.github.auties00.smalt.internal.io.IoSupplier;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import java.io.IOException;
import java.util.function.Supplier;

/**
 * Presents a still image as a one-frame animation that plays once.
 *
 * <p>The frame is decoded lazily by the first {@link #advance()}, so opening the reader costs only
 * the header parse.
 */
public final class StillAnimationReader implements AnimationReader {
    /**
     * The image width.
     */
    private final int width;

    /**
     * The image height.
     */
    private final int height;

    /**
     * Decodes the image when the frame is first requested.
     */
    private final IoSupplier<RgbaPicture, MediaException> decoder;

    private final ReaderCalls<State> calls = new ReaderCalls<>(State::new);

    /**
     * Constructs a reader.
     *
     * @param width   the image width
     * @param height  the image height
     * @param decoder decodes the image to RGBA
     */
    public StillAnimationReader(int width, int height, IoSupplier<RgbaPicture, MediaException> decoder) {
        this.width = width;
        this.height = height;
        this.decoder = decoder;
    }

    @Override
    public int width() {
        return width;
    }

    @Override
    public int height() {
        return height;
    }

    /**
     * Returns {@code 1}: a still image is shown once.
     *
     * @return the number of plays, always {@code 1}
     */
    @Override
    public int loopCount() {
        return 1;
    }

    @Override
    public int frameCount() {
        return 1;
    }

    @Override
    public AnimationFrame read() throws IOException, MediaException, InterruptedException {
        return calls.call(() -> {
            var state = calls.state();
            if (state.done) {
                return null;
            }
            var frame = new AnimationFrame(decoder.get(), 0, 0);
            state.done = true;
            return frame;
        });
    }

    /**
     * Where the reader is.
     */
    static final class State implements ReaderState<State> {
        /**
         * Whether the frame was returned.
         */
        private boolean done;

        @Override
        public void copyFrom(State from) {
            done = from.done;
        }
    }
}
