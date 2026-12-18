package com.github.auties00.smalt.internal.provider.image;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.PageWriter;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.ico.IcoEncoder;
import com.github.auties00.smalt.image.ico.IcoEncoderOptions;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.image.ops.ResizeFilter;
import com.github.auties00.smalt.internal.check.LosslessDepth;
import com.github.auties00.smalt.internal.codec.EncodeMetadata;
import com.github.auties00.smalt.io.MediaSink;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Writes the entries of an icon or cursor through {@link IcoEncoder}, one entry per page, with the entry encoding
 * and the cursor hotspot of its {@link IcoEncoderOptions}.
 *
 * <p>The icon directory precedes the entries and records their sizes, so the entries are kept until
 * {@link #finish()} writes the whole file. A page larger than 256 pixels on a side is scaled into a
 * 256-pixel square entry, as an icon encoded from one picture is. An icon records no color profile and no
 * orientation, so a page is converted to sRGB through its profile and turned upright first: the profile and
 * orientation of the writer's options for {@link #write(Picture)}, those of the page for
 * {@link #write(DecodedImage)}.
 */
public final class IcoPageWriter implements PageWriter {
    /**
     * The most entries an icon directory holds.
     */
    private static final int MAX_ENTRIES = 0xFFFF;

    /**
     * The output.
     */
    private final MediaSink sink;

    /**
     * The options of the writer: whether pages are checked to fit 8 bits per sample, and the profile and
     * orientation of the pictures.
     */
    private final ImageEncoderOptions options;

    /**
     * The entry encoding and the cursor hotspot.
     */
    private final IcoEncoderOptions icon;

    /**
     * The entries written so far.
     */
    private final List<RgbaPicture> entries = new ArrayList<>();

    /**
     * Whether {@link #finish()} ran.
     */
    private boolean finished;

    /**
     * Constructs a writer of an icon of {@link IcoEncoderOptions#defaults()}.
     *
     * @param sink the output, written from its position; not closed
     * @param options the options of the writer
     */
    IcoPageWriter(MediaSink sink, ImageEncoderOptions options) {
        this(sink, options, IcoEncoderOptions.defaults());
    }

    /**
     * Constructs a writer.
     *
     * @param sink the output, written from its position; not closed
     * @param options the options of the writer
     * @param icon the entry encoding and the cursor hotspot; without sizes
     */
    public IcoPageWriter(MediaSink sink, ImageEncoderOptions options, IcoEncoderOptions icon) {
        this.sink = sink;
        this.options = options;
        this.icon = icon;
    }

    @Override
    public void write(Picture picture) throws MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded {
        Objects.requireNonNull(picture, "picture");
        add(picture, options);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The page is converted to sRGB through its color profile and turned upright by its orientation.
     */
    @Override
    public void write(DecodedImage page) throws MediaException.Unsupported, MediaException.LimitExceeded,
            MediaException.CapacityExceeded {
        Objects.requireNonNull(page, "page");
        add(page.picture(), options.toBuilder().metadataOf(page).build());
    }

    /**
     * Adds a page.
     *
     * @param picture the stored pixels of the page
     * @param metadata the options holding its profile and orientation
     */
    private void add(Picture picture, ImageEncoderOptions metadata)
            throws MediaException.Unsupported, MediaException.LimitExceeded, MediaException.CapacityExceeded
            {
        if (finished) {
            throw new IllegalStateException("the icon file is finished");
        }
        if (entries.size() == MAX_ENTRIES) {
            throw new IllegalArgumentException("an icon file holds at most " + MAX_ENTRIES + " entries");
        }
        picture = EncodeMetadata.upright(EncodeMetadata.color(picture, metadata, (profile, coded) -> false).picture(),
                metadata);
        if (metadata.isLossless()) {
            picture = LosslessDepth.fit(picture, 8, "ico");
        }
        var rgba = ImageOps.toRgba(picture);
        if (rgba.width() > 256 || rgba.height() > 256) {
            rgba = (RgbaPicture) ImageOps.fitInto(rgba, 256, 256, ResizeFilter.AREA, 0);
        }
        entries.add(rgba);
    }

    @Override
    public int pageCount() {
        return entries.size();
    }

    @Override
    public void finish()
            throws IOException, MediaException.Malformed, MediaException.Unsupported, MediaException.CapacityExceeded,
                    InterruptedException {
        if (finished) {
            throw new IllegalStateException("the icon file is already finished");
        }
        if (entries.isEmpty()) {
            throw new IllegalStateException("an icon file needs at least one entry");
        }
        var file = IcoEncoder.encode(entries, icon);
        // one write, which an interrupt leaves untaken: the writer is then as before the call
        sink.write(file);
        finished = true;
        entries.clear();
    }

    @Override
    public void close() {
        entries.clear();
    }
}
