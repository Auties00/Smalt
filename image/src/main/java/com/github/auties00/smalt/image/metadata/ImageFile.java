package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.edit.EditPlan;
import java.io.IOException;

/**
 * Reads the metadata of one image file and plans the rewrite that changes it.
 *
 * <p>An instance is created over an opened source, whose structure it parses once; it is not
 * thread-safe.
 *
 * @implSpec Implementations copy the compressed pixel data unchanged and raise only
 * {@link MediaException} for corrupt input.
 */
interface ImageFile<X extends Exception, Y extends Exception> {
    /**
     * Returns the metadata of the file.
     *
     * @return the metadata
     */
    ImageMetadata metadata() throws X, MediaException, Y;

    /**
     * Plans the output that carries the resolved metadata.
     *
     * @param target the metadata to write
     * @return the plan of the whole output
     * @throws X if reading the input fails
     * @throws MediaException.Unsupported   if the format cannot store the metadata or cannot be
     *                                      edited
     * @throws MediaException.LimitExceeded if an item exceeds a limit of the format
     * @throws MediaException if the content cannot be handled for another reason
     * @throws Y if the thread is interrupted while it waits for the input
     */
    EditPlan plan(Resolved target) throws X, MediaException, Y;

    /**
     * Returns whether the format embeds a C2PA manifest store, so that an edit may add or replace one.
     *
     * @return {@code true} when {@link #plan(Resolved)} writes a replacing store; {@code false} by default
     */
    default boolean holdsC2pa() {
        return false;
    }
}
