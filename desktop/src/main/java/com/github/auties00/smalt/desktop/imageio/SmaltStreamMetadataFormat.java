package com.github.auties00.smalt.desktop.imageio;

import javax.imageio.ImageTypeSpecifier;
import javax.imageio.metadata.IIOMetadataFormat;
import javax.imageio.metadata.IIOMetadataFormatImpl;
import java.util.List;

/**
 * Describes the native stream metadata of the Smalt ImageIO readers and writers, {@value #NAME}: what a
 * file holds as a whole, as opposed to the {@link SmaltImageMetadataFormat image metadata} of each of its
 * images.
 *
 * <p>The tree is a single element:
 * {@snippet :
 * <com_github_auties00_smalt_stream_1.0 format="webp" width="640" height="480" layout="animation"
 *                                        imageCount="12" loopCount="0"/>
 * }
 *
 * <p>{@code layout} is {@code still} for a file of one image, {@code animation} for an animation (whose
 * images are its frames, of the canvas size {@code width} by {@code height}) and {@code pages} for a
 * multi-page file (whose images are its pages; {@code width} and {@code height} are then those of the first
 * page). {@code imageCount} is the number of images, absent when it cannot be known without decoding the
 * whole file. {@code loopCount} is present only for animations and counts plays, {@code 0} meaning forever.
 *
 * <p>Writer stream metadata holds only {@code loopCount}, absent until it is set; the other attributes are
 * those of a read file.
 */
public final class SmaltStreamMetadataFormat extends IIOMetadataFormatImpl {
    /**
     * The name of the format and of its root element.
     */
    public static final String NAME = "com_github_auties00_smalt_stream_1.0";

    /**
     * The only instance.
     */
    private static final SmaltStreamMetadataFormat INSTANCE = new SmaltStreamMetadataFormat();

    /**
     * Declares the attributes of the format.
     */
    private SmaltStreamMetadataFormat() {
        super(NAME, CHILD_POLICY_EMPTY);
        addAttribute(NAME, "format", DATATYPE_STRING, false, null);
        addAttribute(NAME, "width", DATATYPE_INTEGER, false, null, "1", null, true, false);
        addAttribute(NAME, "height", DATATYPE_INTEGER, false, null, "1", null, true, false);
        addAttribute(NAME, "layout", DATATYPE_STRING, false, null, List.of("still", "animation", "pages"));
        addAttribute(NAME, "imageCount", DATATYPE_INTEGER, false, null, "1", null, true, false);
        addAttribute(NAME, "loopCount", DATATYPE_INTEGER, false, null, "0", null, true, false);
    }

    /**
     * Returns the only instance, as {@link javax.imageio.metadata.IIOMetadata#getMetadataFormat(String)}
     * requires.
     *
     * @return the format
     */
    public static IIOMetadataFormat getInstance() {
        return INSTANCE;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The root element may appear in the stream metadata of any file.
     */
    @Override
    public boolean canNodeAppear(String elementName, ImageTypeSpecifier imageType) {
        return NAME.equals(elementName);
    }
}
