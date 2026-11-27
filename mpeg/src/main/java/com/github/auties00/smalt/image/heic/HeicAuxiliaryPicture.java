package com.github.auties00.smalt.image.heic;

import com.github.auties00.smalt.image.Picture;

import java.util.Arrays;
import java.util.Objects;

/**
 * Holds an auxiliary image a {@link HeicEncoder} stores next to a picture: a depth map, a matte or any other image of
 * the same scene, typed by a URN (ISO/IEC 23008-12 6.5.8, {@code auxC} property, and an {@code auxl} reference to the
 * picture).
 *
 * <p>The image is coded as its own image item with the codec of the encoder options: a gray
 * {@link com.github.auties00.smalt.image.ChannelPicture} or a monochrome planar picture as a monochrome item, any
 * other picture in the chroma format the encoder options give it, at the options' quality and bit depth and with the
 * orientation of the picture. Its size may differ from the picture's; a large one is split into an image grid as the
 * picture is. {@link HeicDecoder#auxiliaryImages(com.github.auties00.smalt.io.MediaSource)} lists it.
 *
 * <p>Instances are immutable and thread-safe, but hold the picture as given.
 *
 * @param type the auxiliary type URN, for example {@link #DEPTH}; not an alpha type, which the encoder writes for the
 * alpha of the picture itself
 * @param picture the image
 * @param subtype the {@code aux_subtype} bytes the property carries after the type, empty for none
 */
public record HeicAuxiliaryPicture(String type, Picture picture, byte[] subtype) {
    /**
     * The auxiliary type of a depth map in HEVC terms ({@code AuxId} 2 of ITU-T H.265 F.7.4.3.1.1), the type HEIF
     * readers list as a depth image.
     */
    public static final String DEPTH = "urn:mpeg:hevc:2015:auxid:2";

    /**
     * Validates the image and copies the subtype.
     *
     * @throws IllegalArgumentException if the type is empty, not ASCII, holds a NUL character, or is an alpha type
     */
    public HeicAuxiliaryPicture {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(picture, "picture");
        Objects.requireNonNull(subtype, "subtype");
        if (type.isEmpty() || !type.chars().allMatch(c -> c > 0 && c < 128)) {
            throw new IllegalArgumentException("invalid auxiliary type '" + type + "'");
        }
        if (type.equals("urn:mpeg:mpegB:cicp:systems:auxiliary:alpha") || type.equals("urn:mpeg:hevc:2015:auxid:1")) {
            throw new IllegalArgumentException("the alpha of a picture is written from the picture itself");
        }
        subtype = subtype.clone();
    }

    /**
     * Creates an auxiliary picture without a subtype.
     *
     * @param type the auxiliary type URN
     * @param picture the image
     * @throws IllegalArgumentException if the type is empty, not ASCII, holds a NUL character, or is an alpha type
     */
    public HeicAuxiliaryPicture(String type, Picture picture) {
        this(type, picture, new byte[0]);
    }

    /**
     * Creates a depth map ({@link #DEPTH}) without depth representation information.
     *
     * @param picture the depth map
     * @return the auxiliary picture
     */
    public static HeicAuxiliaryPicture depth(Picture picture) {
        return new HeicAuxiliaryPicture(DEPTH, picture);
    }

    /**
     * {@return a copy of the {@code aux_subtype} bytes}
     */
    @Override
    public byte[] subtype() {
        return subtype.clone();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof HeicAuxiliaryPicture that && type.equals(that.type) && picture.equals(that.picture)
                && Arrays.equals(subtype, that.subtype);
    }

    @Override
    public int hashCode() {
        return Objects.hash(type, picture, Arrays.hashCode(subtype));
    }

    @Override
    public String toString() {
        return "HeicAuxiliaryPicture[type=" + type + ", picture=" + picture.width() + "x" + picture.height()
                + ", subtype=" + subtype.length + " bytes]";
    }
}
