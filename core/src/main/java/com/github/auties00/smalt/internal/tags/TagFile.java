package com.github.auties00.smalt.internal.tags;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.edit.EditPlan;
import com.github.auties00.smalt.metadata.MediaTags;
import com.github.auties00.smalt.metadata.TagWriteOptions;
import java.io.IOException;

/**
 * Reads the tags of one file and plans the rewrite that replaces them.
 *
 * <p>An instance is created over an opened source, whose structure it parses once. Implementations
 * must raise only {@link MediaException} for corrupt input, must plan an in-place edit whenever
 * the new tags fit the space the old ones occupied, and must never change a byte of the audio or
 * video data. Instances are not thread-safe.
 */
public sealed interface TagFile permits CafTagFile, FlacTagFile, Id3StreamTagFile, MatroskaTagFile,
        Mp4TagFile, OggTagFile, ProvidedTagFile, RiffTagFile, TsTagFile {
    /**
     * Returns the tags, pictures and chapters of the file.
     *
     * @return the tags
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the metadata is corrupt
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    MediaTags read() throws IOException, MediaException, InterruptedException;

    /**
     * Plans the output that replaces the tags of the file.
     *
     * @param tags the tags to write, replacing every tag, picture and chapter
     * @param options how to write them
     * @return the plan of the whole output
     * @throws IOException if reading the source fails
     * @throws MediaException.Unsupported if the format cannot store the tags this way
     * @throws MediaException.LimitExceeded if the metadata exceeds a format or resource limit
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    EditPlan plan(MediaTags tags, TagWriteOptions options) throws IOException, MediaException, InterruptedException;
}
