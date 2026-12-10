package com.github.auties00.smalt.internal.codec;

/**
 * Tracks whether the output of a decoder's last packet is drained, as the contracts of
 * {@link com.github.auties00.smalt.video.VideoDecoder} and {@link com.github.auties00.smalt.audio.AudioDecoder} define
 * it: until a poll returns {@code null} or throws.
 *
 * <p>A decoder calls {@link #requireDrained()} before it takes a packet, {@link #open()} once it took it, and starts
 * every poll with {@link #take()}, which closes the output until the poll reopens it for the block it returns; a poll
 * that returns {@code null} or throws thereby leaves it drained. Instances are not thread-safe.
 */
public final class PendingOutput {
    private boolean open;

    /**
     * Rejects a packet, a concealment or the end of the stream while output may still be due.
     *
     * @throws IllegalStateException if the output is not drained
     */
    public void requireDrained() {
        if (open) {
            throw new IllegalStateException("the output of the previous packet is not drained: poll until null");
        }
    }

    /**
     * Marks output as due, after a packet was taken or a poll produced a block.
     */
    public void open() {
        open = true;
    }

    /**
     * Gives up the output still due, when the decoder is reset.
     */
    public void discard() {
        open = false;
    }

    /**
     * Starts a poll.
     *
     * @return whether output may be due; {@code false} makes the poll return {@code null}
     */
    public boolean take() {
        var due = open;
        open = false;
        return due;
    }
}
