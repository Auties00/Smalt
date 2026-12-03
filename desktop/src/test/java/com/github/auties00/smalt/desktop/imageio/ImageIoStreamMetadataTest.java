package com.github.auties00.smalt.desktop.imageio;

import com.github.auties00.smalt.image.ImageFormat;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.metadata.IIOInvalidTreeException;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers stream metadata: the readers describe the format, size, layout, image count and loop count of a file in
 * a {@link SmaltStreamMetadata}, and the writers take the loop count of an animation from the stream metadata passed
 * to {@code prepareWriteSequence}, which the JDK's GIF reader confirms.
 */
@DisplayName("ImageIO stream metadata")
class ImageIoStreamMetadataTest {
    private static BufferedImage image(int width, int height, int seed) {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        var graphics = image.createGraphics();
        graphics.setColor(new Color(40 * seed % 256, 90, 160));
        graphics.fillRect(0, 0, width, height);
        graphics.setColor(Color.WHITE);
        graphics.fillRect(seed, seed, width / 3, height / 3);
        graphics.dispose();
        return image;
    }

    private static IIOMetadata streamWithLoops(javax.imageio.ImageWriter writer, String loops)
            throws IIOInvalidTreeException {
        var stream = writer.getDefaultStreamMetadata(null);
        var root = new IIOMetadataNode(SmaltStreamMetadataFormat.NAME);
        root.setAttribute("loopCount", loops);
        stream.mergeTree(SmaltStreamMetadataFormat.NAME, root);
        return stream;
    }

    /** Writes a sequence with a writer of a format name, under stream metadata. */
    private static byte[] sequence(String name, IIOMetadataFactory stream, List<BufferedImage> images)
            throws IOException {
        var writer = ImageIO.getImageWritersByFormatName(name).next();
        var bytes = new ByteArrayOutputStream();
        try (var output = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(output);
            writer.prepareWriteSequence(stream.create(writer));
            for (var image : images) {
                writer.writeToSequence(new IIOImage(image, null, null), null);
            }
            writer.endWriteSequence();
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }

    @FunctionalInterface
    private interface IIOMetadataFactory {
        IIOMetadata create(javax.imageio.ImageWriter writer) throws IOException;
    }

    private static SmaltStreamMetadata streamMetadata(String readerName, byte[] file) throws IOException {
        var reader = ImageIO.getImageReadersByFormatName(readerName).next();
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(file))) {
            reader.setInput(input);
            var metadata = reader.getStreamMetadata();
            assertInstanceOf(SmaltStreamMetadata.class, metadata);
            assertTrue(metadata.isReadOnly());
            assertArrayEquals(new String[]{SmaltStreamMetadataFormat.NAME}, metadata.getMetadataFormatNames());
            assertFalse(metadata.isStandardMetadataFormatSupported());
            return (SmaltStreamMetadata) metadata;
        } finally {
            reader.dispose();
        }
    }

    @Test
    @DisplayName("an animation records the stream metadata's loop count, which the JDK GIF reader and Smalt read back")
    void animationLoopCount() throws IOException {
        var frames = List.of(image(24, 16, 1), image(24, 16, 2), image(24, 16, 3));
        var gif = sequence(SmaltImageIo.GIF, writer -> streamWithLoops(writer, "3"), frames);
        // GIF stores repetitions after the first play in its NETSCAPE2.0 block: 3 plays are 2 repetitions
        var jdk = ImageIO.getImageReadersByFormatName("gif").next();
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(gif))) {
            jdk.setInput(input);
            var root = jdk.getImageMetadata(0).getAsTree("javax_imageio_gif_image_1.0");
            var found = false;
            for (var child = root.getFirstChild(); child != null; child = child.getNextSibling()) {
                if (child.getNodeName().equals("ApplicationExtensions")) {
                    var extension = (IIOMetadataNode) child.getFirstChild();
                    assertEquals("NETSCAPE", extension.getAttribute("applicationID"));
                    var data = (byte[]) extension.getUserObject();
                    assertEquals(2, (data[1] & 0xFF) | (data[2] & 0xFF) << 8);
                    found = true;
                }
            }
            assertTrue(found);
        } finally {
            jdk.dispose();
        }

        var webp = sequence("webp", writer -> streamWithLoops(writer, "3"), frames);
        var metadata = streamMetadata("webp", webp);
        assertEquals(ImageFormat.WEBP, metadata.format().orElseThrow());
        assertEquals(SmaltStreamMetadata.Layout.ANIMATION, metadata.layout().orElseThrow());
        assertEquals(3, metadata.loopCount().orElseThrow());
        var tree = (IIOMetadataNode) metadata.getAsTree(SmaltStreamMetadataFormat.NAME);
        assertEquals("webp", tree.getAttribute("format"));
        assertEquals("24", tree.getAttribute("width"));
        assertEquals("16", tree.getAttribute("height"));
        assertEquals("animation", tree.getAttribute("layout"));
        assertEquals("3", tree.getAttribute("loopCount"));
        if (metadata.imageCount().isPresent()) {
            assertEquals(3, metadata.imageCount().getAsInt());
        }

        // the stream metadata wins over the first frame's metadata; without either the animation loops forever
        var forever = sequence("webp", writer -> null, frames);
        assertEquals(0, streamMetadata("webp", forever).loopCount().orElseThrow());
        var once = sequence("webp", writer -> {
            var reader = ImageIO.getImageReadersByFormatName("webp").next();
            try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(webp))) {
                reader.setInput(input);
                var converted = writer.convertStreamMetadata(reader.getStreamMetadata(), null);
                assertFalse(converted.isReadOnly());
                return converted;
            } finally {
                reader.dispose();
            }
        }, frames);
        assertEquals(3, streamMetadata("webp", once).loopCount().orElseThrow());
    }

    @Test
    @DisplayName("a multi-page file and a still image describe their layout and image count")
    void pagesAndStills() throws IOException {
        var tiff = sequence(SmaltImageIo.TIFF, writer -> writer.getDefaultStreamMetadata(null),
                List.of(image(30, 20, 1), image(12, 40, 2)));
        var pages = streamMetadata(SmaltImageIo.TIFF, tiff);
        assertEquals(SmaltStreamMetadata.Layout.PAGES, pages.layout().orElseThrow());
        assertEquals(2, pages.imageCount().orElseThrow());
        assertTrue(pages.loopCount().isEmpty());
        var tree = (IIOMetadataNode) pages.getAsTree(SmaltStreamMetadataFormat.NAME);
        assertEquals("30", tree.getAttribute("width"));
        assertFalse(tree.hasAttribute("loopCount"));

        var bytes = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image(9, 7, 4), "webp", bytes));
        var still = streamMetadata("webp", bytes.toByteArray());
        assertEquals(SmaltStreamMetadata.Layout.STILL, still.layout().orElseThrow());
        assertEquals(1, still.imageCount().orElseThrow());
        assertThrows(IllegalStateException.class, still::reset);
        assertThrows(IllegalArgumentException.class, () -> still.getAsTree("javax_imageio_1.0"));
    }

    @Test
    @DisplayName("writer stream metadata takes a non-negative loop count only")
    void writerMetadata() throws IOException {
        var writer = ImageIO.getImageWritersByFormatName("webp").next();
        try {
            var stream = (SmaltStreamMetadata) writer.getDefaultStreamMetadata(null);
            assertFalse(stream.isReadOnly());
            assertTrue(stream.loopCount().isEmpty());
            assertTrue(stream.format().isEmpty());
            for (var invalid : List.of("-1", "x")) {
                var root = new IIOMetadataNode(SmaltStreamMetadataFormat.NAME);
                root.setAttribute("loopCount", invalid);
                assertThrows(IIOInvalidTreeException.class, () -> stream.mergeTree(SmaltStreamMetadataFormat.NAME, root));
            }
            assertThrows(IIOInvalidTreeException.class,
                    () -> stream.mergeTree(SmaltStreamMetadataFormat.NAME, new IIOMetadataNode("other")));
            assertThrows(IllegalArgumentException.class,
                    () -> stream.mergeTree("javax_imageio_1.0", new IIOMetadataNode("javax_imageio_1.0")));
            var root = new IIOMetadataNode(SmaltStreamMetadataFormat.NAME);
            root.setAttribute("loopCount", "5");
            stream.mergeTree(SmaltStreamMetadataFormat.NAME, root);
            assertEquals(5, stream.loopCount().orElseThrow());
            stream.reset();
            assertTrue(stream.loopCount().isEmpty());
            assertNotNull(SmaltStreamMetadataFormat.getInstance().getRootName());
        } finally {
            writer.dispose();
        }
    }
}
