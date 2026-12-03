package com.github.auties00.smalt.desktop.imageio;

import com.github.auties00.smalt.image.ImageFormat;
import org.w3c.dom.Node;

import javax.imageio.metadata.IIOInvalidTreeException;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Holds the stream metadata of a file read by {@link SmaltImageReader}, or of a sequence to write with
 * {@link SmaltImageWriter}.
 *
 * <p>The native format is {@link SmaltStreamMetadataFormat}; the standard format is not supported, as it
 * has no stream-level values. The metadata of a read file is read-only and describes its format, size,
 * layout, image count and loop count. The metadata a writer returns
 * ({@link SmaltImageWriter#getDefaultStreamMetadata}, {@link SmaltImageWriter#convertStreamMetadata}) can be
 * modified: {@link #mergeTree(String, Node)} sets the {@code loopCount} of its root, which an animation
 * written with {@link SmaltImageWriter#prepareWriteSequence} then uses in place of the loop count of its
 * first frame's image metadata, and {@link #reset()} removes it.
 *
 * <p>Instances are not thread-safe.
 */
public final class SmaltStreamMetadata extends IIOMetadata {
    /**
     * How a file arranges its images.
     */
    public enum Layout {
        /**
         * One image.
         */
        STILL,

        /**
         * The frames of an animation, each the composited canvas.
         */
        ANIMATION,

        /**
         * The pages of a multi-page file, each decoded on its own.
         */
        PAGES
    }

    /**
     * Whether the metadata can be modified.
     */
    private final boolean writable;

    /**
     * The format of the file, or {@code null} for writer metadata.
     */
    private final ImageFormat format;

    /**
     * The canvas or first page width, or {@code 0} for writer metadata.
     */
    private final int width;

    /**
     * The canvas or first page height, or {@code 0} for writer metadata.
     */
    private final int height;

    /**
     * The layout, or {@code null} for writer metadata.
     */
    private final Layout layout;

    /**
     * The number of images, or {@code -1} when unknown.
     */
    private final int imageCount;

    /**
     * The number of plays of an animation, {@code 0} for forever, or {@code -1} when not set.
     */
    private int loopCount;

    /**
     * Constructs the read-only metadata of a read file.
     *
     * @param format the format of the file
     * @param width the canvas width, or the width of the first page
     * @param height the canvas height, or the height of the first page
     * @param layout how the file arranges its images
     * @param imageCount the number of images, or {@code -1} when unknown
     * @param loopCount the number of plays of an animation, {@code 0} for forever, or {@code -1} for a file
     * that does not animate
     */
    SmaltStreamMetadata(ImageFormat format, int width, int height, Layout layout, int imageCount, int loopCount) {
        super(false, SmaltStreamMetadataFormat.NAME, SmaltStreamMetadataFormat.class.getName(), null, null);
        this.writable = false;
        this.format = Objects.requireNonNull(format, "format");
        this.width = width;
        this.height = height;
        this.layout = Objects.requireNonNull(layout, "layout");
        this.imageCount = imageCount;
        this.loopCount = loopCount;
    }

    /**
     * Constructs empty, modifiable metadata of a sequence a writer writes.
     */
    SmaltStreamMetadata() {
        super(false, SmaltStreamMetadataFormat.NAME, SmaltStreamMetadataFormat.class.getName(), null, null);
        this.writable = true;
        this.format = null;
        this.width = 0;
        this.height = 0;
        this.layout = null;
        this.imageCount = -1;
        this.loopCount = -1;
    }

    /**
     * Returns the format of a read file.
     *
     * @return the format, or empty for writer metadata
     */
    public Optional<ImageFormat> format() {
        return Optional.ofNullable(format);
    }

    /**
     * Returns how a read file arranges its images.
     *
     * @return the layout, or empty for writer metadata
     */
    public Optional<Layout> layout() {
        return Optional.ofNullable(layout);
    }

    /**
     * Returns the number of images of a read file.
     *
     * @return the count, or empty when it cannot be known without decoding the whole file, and for writer
     * metadata
     */
    public OptionalInt imageCount() {
        return imageCount >= 0 ? OptionalInt.of(imageCount) : OptionalInt.empty();
    }

    /**
     * Returns the number of times an animation plays.
     *
     * @return the count, {@code 0} for forever, or empty for a file that does not animate and for writer
     * metadata whose loop count is not set
     */
    public OptionalInt loopCount() {
        return loopCount >= 0 ? OptionalInt.of(loopCount) : OptionalInt.empty();
    }

    /**
     * Returns whether the metadata is read-only.
     *
     * @return {@code true} for the metadata of a read file, {@code false} for writer metadata
     */
    @Override
    public boolean isReadOnly() {
        return !writable;
    }

    @Override
    public Node getAsTree(String formatName) {
        Objects.requireNonNull(formatName, "formatName");
        if (!formatName.equals(SmaltStreamMetadataFormat.NAME)) {
            throw new IllegalArgumentException("unsupported metadata format " + formatName);
        }
        var root = new IIOMetadataNode(SmaltStreamMetadataFormat.NAME);
        if (format != null) {
            root.setAttribute("format", format.name().toLowerCase(Locale.ROOT));
            root.setAttribute("width", Integer.toString(width));
            root.setAttribute("height", Integer.toString(height));
            root.setAttribute("layout", layout.name().toLowerCase(Locale.ROOT));
        }
        if (imageCount >= 0) {
            root.setAttribute("imageCount", Integer.toString(imageCount));
        }
        if (loopCount >= 0) {
            root.setAttribute("loopCount", Integer.toString(loopCount));
        }
        return root;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Only the {@code loopCount} of the root is taken; the other attributes describe read files.
     *
     * @throws IllegalStateException if the metadata is read-only
     * @throws IIOInvalidTreeException if the root is not the format's root or the loop count is not a
     * non-negative integer
     */
    @Override
    public void mergeTree(String formatName, Node root) throws IIOInvalidTreeException {
        Objects.requireNonNull(formatName, "formatName");
        Objects.requireNonNull(root, "root");
        if (!writable) {
            throw new IllegalStateException("the metadata is read-only");
        }
        if (!formatName.equals(SmaltStreamMetadataFormat.NAME)) {
            throw new IllegalArgumentException("unsupported metadata format " + formatName);
        }
        if (!SmaltStreamMetadataFormat.NAME.equals(root.getNodeName()) || !(root instanceof IIOMetadataNode element)) {
            throw new IIOInvalidTreeException("the root must be an IIOMetadataNode named "
                    + SmaltStreamMetadataFormat.NAME, root);
        }
        if (element.hasAttribute("loopCount")) {
            var value = element.getAttribute("loopCount");
            int count;
            try {
                count = Integer.parseInt(value);
            } catch (NumberFormatException exception) {
                var failure = new IIOInvalidTreeException("invalid loopCount " + value, root);
                failure.initCause(exception);
                throw failure;
            }
            if (count < 0) {
                throw new IIOInvalidTreeException("invalid loopCount " + value, root);
            }
            loopCount = count;
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>The loop count is removed.
     *
     * @throws IllegalStateException if the metadata is read-only
     */
    @Override
    public void reset() {
        if (!writable) {
            throw new IllegalStateException("the metadata is read-only");
        }
        loopCount = -1;
    }

    /**
     * Copies the loop count of other stream metadata into this writable one.
     *
     * @param other the metadata to copy
     */
    void copyFrom(SmaltStreamMetadata other) {
        loopCount = other.loopCount;
    }
}
