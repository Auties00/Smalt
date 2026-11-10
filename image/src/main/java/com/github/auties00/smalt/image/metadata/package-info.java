/**
 * Image metadata: EXIF, XMP, IPTC, ICC profiles, comments, text and C2PA Content Credentials read from every image
 * format and edited in JPEG, PNG, WebP, GIF, HEIC, AVIF, TIFF, JPEG XL, JPEG 2000 and the other formats
 * {@link ImageMetadataEditor} lists without re-encoding them ({@link ImageMetadata}, {@link ImageMetadataEditor}),
 * and the JUMBF superboxes and C2PA manifest stores they hold ({@link JumbfBox}, {@link C2paManifestStore},
 * {@link C2paManifest}).
 *
 * <p>Unless otherwise noted, passing a {@code null} argument to a constructor or method in any class or
 * interface in this package will cause a {@link NullPointerException} to be thrown. The {@code @param}
 * definition summarizes the null behavior; {@code @throws NullPointerException} is not documented on each
 * method. Methods that take an object and return a boolean return {@code false} for {@code null}.
 */
package com.github.auties00.smalt.image.metadata;
