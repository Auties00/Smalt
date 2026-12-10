package com.github.auties00.smalt.testkit;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.video.VideoDecoder;
import com.github.auties00.smalt.video.VideoFrame;

import java.util.ArrayDeque;
import java.util.function.Consumer;

/**
 * A fake decoder that keeps the contract of {@link VideoDecoder}: a subclass scripts the frames each packet makes due,
 * and a {@link MediaException} the script throws after them surfaces at the poll that follows the last one. The scripted
 * pictures are all made when the packet arrives, so a script never reuses the picture of a frame of the same packet.
 */
public abstract class ScriptedVideoDecoder implements VideoDecoder {
    private final ArrayDeque<VideoFrame> due = new ArrayDeque<>();
    private MediaException failure;
    private boolean drained = true;

    /** Emits the frames a packet makes due. */
    protected abstract void script(Packet packet, Consumer<VideoFrame> output) throws MediaException;

    /** Emits the frames still held at the end of the stream; none by default. */
    protected void scriptEnd(Consumer<VideoFrame> output) throws MediaException {
    }

    @Override
    public final void decode(Packet packet) throws MediaException {
        requireDrained();
        try {
            script(packet, due::add);
        } catch (MediaException exception) {
            fail(exception);
        }
        drained = false;
    }

    @Override
    public final void finish() throws MediaException {
        requireDrained();
        try {
            scriptEnd(due::add);
        } catch (MediaException exception) {
            fail(exception);
        }
        drained = false;
    }

    @Override
    public final VideoFrame poll() throws MediaException {
        var frame = due.poll();
        if (frame != null) {
            return frame;
        }
        drained = true;
        if (failure != null) {
            var thrown = failure;
            failure = null;
            throw thrown;
        }
        return null;
    }

    private void fail(MediaException exception) throws MediaException {
        if (due.isEmpty()) {
            throw exception;
        }
        failure = exception;
    }

    private void requireDrained() {
        if (!drained) {
            throw new IllegalStateException("the output of the previous packet is not drained");
        }
    }
}
