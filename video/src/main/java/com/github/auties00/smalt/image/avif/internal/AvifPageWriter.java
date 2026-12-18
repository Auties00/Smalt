package com.github.auties00.smalt.image.avif.internal;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.Orientation;
import com.github.auties00.smalt.image.PageWriter;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.io.MediaSink;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Writes the pages of an AVIF image collection: holds the pages written, then encodes them as the master images of
 * one file, the first one primary, and writes the file to the sink when finished.
 *
 * <p>A decoded page keeps its orientation, color profile, EXIF metadata and XMP packet, which replace those of the
 * options of its page.
 */
public final class AvifPageWriter implements PageWriter {
    /**
     * The output.
     */
    private final MediaSink sink;

    /**
     * Maps a written picture to the page that encodes it.
     */
    private final Pages pages;

    /**
     * The pages written so far.
     */
    private final List<AvifStillEncoder.Page> written = new ArrayList<>();

    /**
     * Whether the file is complete.
     */
    private boolean finished;

    /**
     * Constructs a writer.
     *
     * @param sink the output, written from its position when the writer finishes; not closed
     * @param pages maps each written picture to the page that encodes it: the picture to code and its options
     */
    public AvifPageWriter(MediaSink sink, Pages pages) {
        this.sink = Objects.requireNonNull(sink, "sink");
        this.pages = Objects.requireNonNull(pages, "pages");
    }

    @Override
    public void write(Picture picture) throws MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded {
        Objects.requireNonNull(picture, "picture");
        checkOpen();
        written.add(pages.apply(picture));
    }

    @Override
    public void write(DecodedImage page) throws MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded {
        Objects.requireNonNull(page, "page");
        checkOpen();
        var base = pages.apply(page.picture());
        var options = base.options().toBuilder();
        if (page.orientation() != Orientation.NORMAL) {
            options.orientation(page.orientation());
        }
        page.colorProfile().ifPresent(options::colorProfile);
        page.exif().ifPresent(options::exif);
        page.xmp().ifPresent(options::xmp);
        written.add(new AvifStillEncoder.Page(base.picture(), options.build(), base.auxiliary()));
    }

    @Override
    public int pageCount() {
        return written.size();
    }

    @Override
    public void finish() throws IOException, MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded, InterruptedException {
        checkOpen();
        if (written.isEmpty()) {
            throw new IllegalStateException("an image collection needs at least one page");
        }
        var file = AvifStillEncoder.encodePages(written);
        // one write, which an interrupt leaves untaken: the writer is then as before the call
        sink.write(file);
        finished = true;
    }

    @Override
    public void close() {
        written.clear();
    }

    /**
     * Rejects use after {@link #finish()}.
     *
     * @throws IllegalStateException if the writer is finished
     */
    private void checkOpen() {
        if (finished) {
            throw new IllegalStateException("the writer is finished");
        }
    }

    /**
     * Maps a written picture to the page that encodes it.
     */
    @FunctionalInterface
    public interface Pages {
        /**
         * Returns the page that encodes a picture.
         *
         * @param picture the written picture
         * @return the picture to code and its options
         * @throws MediaException.Unsupported if the picture cannot be converted to what the page codes
         * @throws MediaException.LimitExceeded if a color profile exceeds the limits it was parsed under
         * @throws MediaException.CapacityExceeded if a converted form of the picture does not fit one Java array
         */
        AvifStillEncoder.Page apply(Picture picture) throws MediaException.Unsupported, MediaException.LimitExceeded,
                MediaException.CapacityExceeded;
    }
}
