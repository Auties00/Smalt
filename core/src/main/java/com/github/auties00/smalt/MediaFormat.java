package com.github.auties00.smalt;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.track.Codec;

/**
 * A format Smalt names: the coding format of a track ({@link Codec}), an image format ({@link ImageFormat}) or a
 * container format ({@link ContainerFormat}).
 *
 * <p>A value of this type is one constant of the three enums, so a {@code switch} over it with one case per enum is
 * exhaustive. It is the type of a failure that applies to any of them, such as
 * {@link com.github.auties00.smalt.exception.MediaException.Unsupported.MissingProvider#format()}.
 *
 * <p>This sealed type is closed: new subtypes come only in a major release.
 */
public sealed interface MediaFormat permits Codec, ImageFormat, ContainerFormat {
}
