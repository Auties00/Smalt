package com.github.auties00.smalt.desktop.imageio;

import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;

import javax.imageio.ImageReader;
import javax.imageio.spi.ImageReaderSpi;
import javax.imageio.spi.ServiceRegistry;
import javax.imageio.stream.ImageInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.Locale;

/**
 * Registers Smalt's JPEG reader with ImageIO: {@link SmaltImageReader} for {@link ImageFormat#JPEG}
 * under the format names {@value SmaltImageIo#JPEG} and {@code SMALT-JPEG} only, with no suffix and no MIME
 * type.
 *
 * <p>The JDK's JPEG reader decodes the 8-bit baseline, extended and progressive Huffman processes of
 * ITU-T T.81 and fails on the others. This reader also decodes lossless files (process 14, {@code SOF3}),
 * arithmetic coding ({@code SOF9} to {@code SOF11}) and 12-bit samples. Images deeper than 8 bits read as
 * 16-bit images, as {@link SmaltImageReader} describes.
 *
 * <p>{@link #canDecodeInput(Object)} accepts only the files the JDK's reader cannot decode, and the
 * provider orders itself before every reader that serves {@code jpeg}: {@link javax.imageio.ImageIO#read(java.io.File)}
 * keeps using the JDK's reader for baseline, extended and progressive 8-bit files, and reaches this one for the
 * rest. A caller can also select it by name for any JPEG file, for example with
 * {@code ImageIO.getImageReadersByFormatName("smalt-jpeg")}. The provider deregisters itself unless a codec
 * artifact present at run time ({@code smalt-image}) decodes JPEG.
 *
 * <p>This class is thread-safe.
 */
public final class JpegImageReaderSpi extends ImageReaderSpi {
    /**
     * The most marker segments {@link #canDecodeInput(Object)} walks before giving up on finding a frame header.
     */
    private static final int MAX_SEGMENTS = 1024;

    /**
     * The {@code DHP} marker, which opens a hierarchical image.
     */
    private static final int DHP = 0xDE;

    /**
     * The {@code SOS} marker, which starts the first scan.
     */
    private static final int SOS = 0xDA;

    /**
     * The {@code EOI} marker.
     */
    private static final int EOI = 0xD9;

    /**
     * Constructs the provider.
     */
    public JpegImageReaderSpi() {
        super("Smalt", ImageIoFormats.version(), new String[]{SmaltImageIo.JPEG, "SMALT-JPEG"}, new String[0],
                new String[0], SmaltImageReader.class.getName(), new Class<?>[]{ImageInputStream.class}, null,
                false, SmaltStreamMetadataFormat.NAME, SmaltStreamMetadataFormat.class.getName(), null, null,
                true, SmaltImageMetadataFormat.NAME, SmaltImageMetadataFormat.class.getName(), null, null);
    }

    /**
     * Deregisters the provider when no artifact decodes JPEG, and otherwise orders it before every other
     * reader that serves the {@code jpeg} format name, which then still reads every file this provider
     * declines.
     *
     * @param registry the registry this provider is registered in
     * @param category the category registered under
     */
    @Override
    public void onRegistration(ServiceRegistry registry, Class<?> category) {
        if (!Images.isDecodable(ImageFormat.JPEG)) {
            registry.deregisterServiceProvider(this, ImageReaderSpi.class);
            return;
        }
        ImageIoFormats.order(registry, this, "jpeg", true);
    }

    /**
     * Returns whether the input is a JPEG file the JDK's reader cannot decode.
     *
     * <p>The marker segments are walked up to the first frame header: the input is accepted when that is a
     * frame header of a non-hierarchical process other than {@code SOF0} to {@code SOF2}, or one of those
     * three with a sample precision other than 8 bits. A hierarchical image ({@code DHP} segment), which
     * Smalt does not decode, is declined. The stream's position is restored.
     *
     * @param source the input
     * @return {@code true} for an {@link ImageInputStream} holding such a file
     * @throws IOException if reading the stream fails
     */
    @Override
    public boolean canDecodeInput(Object source) throws IOException {
        if (!(source instanceof ImageInputStream stream)) {
            return false;
        }
        stream.mark();
        try {
            return needsSmalt(stream);
        } catch (EOFException exception) {
            return false;
        } finally {
            stream.reset();
        }
    }

    /**
     * Walks the marker segments of a stream up to its first frame header.
     *
     * @param stream the stream, positioned at the first byte of the image
     * @return whether the frame needs a decoder other than the JDK's
     * @throws IOException if reading the stream fails
     */
    private static boolean needsSmalt(ImageInputStream stream) throws IOException {
        if (stream.read() != 0xFF || stream.read() != 0xD8) {
            return false;
        }
        for (var segment = 0; segment < MAX_SEGMENTS; segment++) {
            if (stream.read() != 0xFF) {
                return false;
            }
            int marker;
            do {
                marker = stream.read();
            } while (marker == 0xFF);
            if (marker < 0) {
                return false;
            }
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                continue;
            }
            if (marker == SOS || marker == EOI || marker == 0xD8 || marker == 0x00) {
                return false;
            }
            var length = stream.readUnsignedShort();
            if (length < 2) {
                return false;
            }
            if (marker == DHP) {
                return false;
            }
            if (isFrameHeader(marker)) {
                var precision = stream.read();
                return marker > 0xC2 || precision != 8;
            }
            stream.skipBytes(length - 2);
        }
        return false;
    }

    /**
     * Returns whether a marker starts a frame header of ITU-T T.81.
     *
     * @param marker the second byte of the marker
     * @return {@code true} for {@code SOF0} to {@code SOF15}, less {@code DHT}, {@code JPG} and {@code DAC}
     */
    private static boolean isFrameHeader(int marker) {
        return marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC;
    }

    /**
     * Creates a reader.
     *
     * @param extension ignored
     * @return a new {@link SmaltImageReader}
     */
    @Override
    public ImageReader createReaderInstance(Object extension) {
        return new SmaltImageReader(this);
    }

    /**
     * Describes the provider.
     *
     * @param locale ignored
     * @return the description
     */
    @Override
    public String getDescription(Locale locale) {
        return "Smalt JPEG image reader (lossless, arithmetic, 12-bit)";
    }
}
