package com.github.auties00.smalt.desktop.imageio;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageEncoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.IIOException;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.metadata.IIOMetadataNode;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers animated WebP writing through the ImageIO sequence API: the bytes match the registry's
 * animation writer, and frame delays and loop counts carry over from Smalt and JDK GIF metadata.
 */
@DisplayName("ImageIO WebP sequences")
class ImageIoSequenceTest {
    private static final String GIF_FORMAT = "javax_imageio_gif_image_1.0";

    private static List<BufferedImage> frames(boolean alpha) throws MediaException.Unsupported,
            MediaException.CapacityExceeded {
        var frames = new ArrayList<BufferedImage>();
        for (var i = 0; i < 3; i++) {
            var frame = BufferedImages.toBufferedImage(BufferedImagesTest.gradient(48, 32, alpha));
            var graphics = frame.createGraphics();
            graphics.setColor(new Color(40 + i * 80, 200 - i * 60, i * 100));
            graphics.fillRect(4 + i * 12, 6, 10, 12);
            graphics.dispose();
            frames.add(frame);
        }
        return frames;
    }

    private static ImageWriter webpWriter() {
        return ImageIO.getImageWritersByFormatName("webp").next();
    }

    private static ImageWriteParam lossless(ImageWriter writer) {
        var param = writer.getDefaultWriteParam();
        param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
        param.setCompressionType(SmaltImageWriteParam.LOSSLESS);
        return param;
    }

    private static byte[] writeSequence(List<IIOImage> images) throws IOException {
        var writer = webpWriter();
        var bytes = new ByteArrayOutputStream();
        try (var output = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(output);
            writer.prepareWriteSequence(null);
            for (var image : images) {
                writer.writeToSequence(image, lossless(writer));
            }
            writer.endWriteSequence();
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }

    private static List<Integer> durations(byte[] webp) throws IOException, MediaException, InterruptedException {
        var result = new ArrayList<Integer>();
        try (var reader = Images.openAnimation(MediaSource.of(webp))) {
            for (var frame = reader.read(); frame != null; frame = reader.read()) {
                result.add(frame.durationMillis());
            }
        }
        return result;
    }

    private static int loopCount(byte[] webp) throws IOException, MediaException, InterruptedException {
        try (var reader = Images.openAnimation(MediaSource.of(webp))) {
            return reader.loopCount();
        }
    }

    @Test
    @DisplayName("writes the bytes of the registry's animation writer, 100 ms per frame without metadata")
    void sameBytes() throws IOException, MediaException, InterruptedException {
        var frames = frames(true);
        var images = frames.stream().map(frame -> new IIOImage(frame, null, null)).toList();
        assertTrue(webpWriter().canWriteSequence());
        var data = writeSequence(images);
        var sink = MediaSink.memory();
        try (var writer = Images.openAnimationWriter(ImageFormat.WEBP, 48, 32, ImageEncoderOptions.lossless(), sink)) {
            for (var frame : frames) {
                writer.write(BufferedImages.toPicture(frame), 100_000);
            }
            writer.finish();
        }
        assertArrayEquals(sink.toByteArray(), data);
        assertEquals(List.of(100, 100, 100), durations(data));
    }

    @Test
    @DisplayName("keeps the delays and loop count of a WebP animation read through ImageIO")
    void smaltMetadata() throws IOException, MediaException, InterruptedException {
        var sink = MediaSink.memory();
        try (var writer = Images.openAnimationWriter(ImageFormat.WEBP, 48, 32,
                ImageEncoderOptions.lossless().toBuilder().loopCount(3).build(), sink)) {
            var delays = new int[]{40, 80, 120};
            var frames = frames(false);
            for (var i = 0; i < frames.size(); i++) {
                writer.write(BufferedImages.toPicture(frames.get(i)), delays[i] * 1000L);
            }
            writer.finish();
        }
        var images = new ArrayList<IIOImage>();
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(sink.toByteArray()))) {
            var reader = ImageIO.getImageReaders(input).next();
            reader.setInput(input);
            for (var i = 0; i < reader.getNumImages(true); i++) {
                images.add(reader.readAll(i, null));
            }
            reader.dispose();
        }
        var copy = writeSequence(images);
        assertEquals(List.of(40, 80, 120), durations(copy));
        assertEquals(3, loopCount(copy));
    }

    @Test
    @DisplayName("takes the delays and loop count of the JDK GIF reader's metadata")
    void gifMetadata() throws IOException, MediaException, InterruptedException {
        var gifWriter = ImageIO.getImageWritersByFormatName("gif").next();
        var gif = new ByteArrayOutputStream();
        try (var output = ImageIO.createImageOutputStream(gif)) {
            gifWriter.setOutput(output);
            gifWriter.prepareWriteSequence(null);
            for (var frame : frames(false)) {
                var metadata = gifWriter.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(frame), null);
                var root = (IIOMetadataNode) metadata.getAsTree(GIF_FORMAT);
                var control = (IIOMetadataNode) root.getElementsByTagName("GraphicControlExtension").item(0);
                control.setAttribute("delayTime", "7");
                var extensions = new IIOMetadataNode("ApplicationExtensions");
                var netscape = new IIOMetadataNode("ApplicationExtension");
                netscape.setAttribute("applicationID", "NETSCAPE");
                netscape.setAttribute("authenticationCode", "2.0");
                netscape.setUserObject(new byte[]{1, 2, 0});
                extensions.appendChild(netscape);
                root.appendChild(extensions);
                metadata.mergeTree(GIF_FORMAT, root);
                gifWriter.writeToSequence(new IIOImage(frame, null, metadata), null);
            }
            gifWriter.endWriteSequence();
        } finally {
            gifWriter.dispose();
        }
        var images = new ArrayList<IIOImage>();
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(gif.toByteArray()))) {
            var reader = ImageIO.getImageReaders(input).next();
            reader.setInput(input);
            for (var i = 0; i < reader.getNumImages(true); i++) {
                images.add(reader.readAll(i, null));
            }
            reader.dispose();
        }
        var webp = writeSequence(images);
        assertEquals(List.of(70, 70, 70), durations(webp));
        assertEquals(2, loopCount(webp));
    }

    /** {@return a frame of one color, opaque} */
    private static BufferedImage solid(int width, int height, Color color) {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(color);
        graphics.fillRect(0, 0, width, height);
        graphics.dispose();
        return image;
    }

    @Test
    @DisplayName("composites the sub-frames of a GIF the JDK reads at their offsets, honoring their disposal")
    void gifSubFrames() throws IOException, MediaException, InterruptedException {
        // the frames, their positions and their disposal methods
        var frames = List.of(solid(40, 30, new Color(10, 120, 200)), solid(10, 8, Color.RED), solid(12, 6, Color.GREEN),
                solid(6, 6, Color.BLUE));
        int[][] positions = {{0, 0}, {5, 4}, {20, 15}, {0, 0}};
        var disposals = List.of("none", "restoreToBackgroundColor", "restoreToPrevious", "none");
        var gifWriter = ImageIO.getImageWritersByFormatName("gif").next();
        var gif = new ByteArrayOutputStream();
        try (var output = ImageIO.createImageOutputStream(gif)) {
            gifWriter.setOutput(output);
            gifWriter.prepareWriteSequence(null);
            for (var i = 0; i < frames.size(); i++) {
                var frame = frames.get(i);
                var metadata = gifWriter.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(frame), null);
                var root = (IIOMetadataNode) metadata.getAsTree(GIF_FORMAT);
                var descriptor = (IIOMetadataNode) root.getElementsByTagName("ImageDescriptor").item(0);
                descriptor.setAttribute("imageLeftPosition", Integer.toString(positions[i][0]));
                descriptor.setAttribute("imageTopPosition", Integer.toString(positions[i][1]));
                var control = (IIOMetadataNode) root.getElementsByTagName("GraphicControlExtension").item(0);
                control.setAttribute("disposalMethod", disposals.get(i));
                metadata.setFromTree(GIF_FORMAT, root);
                gifWriter.writeToSequence(new IIOImage(frame, null, metadata), null);
            }
            gifWriter.endWriteSequence();
        } finally {
            gifWriter.dispose();
        }
        var images = new ArrayList<IIOImage>();
        javax.imageio.metadata.IIOMetadata stream;
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(gif.toByteArray()))) {
            var reader = ImageIO.getImageReaders(input).next();
            reader.setInput(input);
            stream = reader.getStreamMetadata();
            for (var i = 0; i < reader.getNumImages(true); i++) {
                images.add(reader.readAll(i, null));
            }
            reader.dispose();
        }
        assertEquals(10, images.get(1).getRenderedImage().getWidth(), "the JDK reader returns the sub-frame");
        // the canvases a viewer shows, background transparent
        var canvas = new int[40 * 30];
        var expected = new ArrayList<int[]>();
        int[] previous = null;
        for (var i = 0; i < frames.size(); i++) {
            if (i > 0 && disposals.get(i - 1).equals("restoreToBackgroundColor")) {
                var last = images.get(i - 1).getRenderedImage();
                for (var y = 0; y < last.getHeight(); y++) {
                    for (var x = 0; x < last.getWidth(); x++) {
                        canvas[(positions[i - 1][1] + y) * 40 + positions[i - 1][0] + x] = 0;
                    }
                }
            } else if (i > 0 && disposals.get(i - 1).equals("restoreToPrevious")) {
                canvas = previous.clone();
            }
            previous = canvas.clone();
            var image = (BufferedImage) images.get(i).getRenderedImage();
            for (var y = 0; y < image.getHeight(); y++) {
                for (var x = 0; x < image.getWidth(); x++) {
                    canvas[(positions[i][1] + y) * 40 + positions[i][0] + x] = image.getRGB(x, y);
                }
            }
            expected.add(canvas.clone());
        }
        var writer = webpWriter();
        var bytes = new ByteArrayOutputStream();
        try (var output = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(output);
            writer.prepareWriteSequence(stream);
            for (var image : images) {
                writer.writeToSequence(image, lossless(writer));
            }
            writer.endWriteSequence();
        } finally {
            writer.dispose();
        }
        try (var reader = Images.openAnimation(MediaSource.of(bytes.toByteArray()))) {
            for (var i = 0; i < frames.size(); i++) {
                var frame = BufferedImages.toBufferedImage(reader.read().picture());
                assertEquals(40, frame.getWidth());
                assertEquals(30, frame.getHeight());
                for (var y = 0; y < 30; y++) {
                    for (var x = 0; x < 40; x++) {
                        var want = expected.get(i)[y * 40 + x];
                        var got = frame.getRGB(x, y);
                        var where = "frame " + i + " at " + x + "," + y;
                        assertEquals(want >>> 24, got >>> 24, where);
                        if (want >>> 24 != 0) {
                            assertEquals(want, got, where);
                        }
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("the canvas grows from the GIF logical screen to hold the first frame")
    void gifScreenGrows() throws IOException, MediaException, InterruptedException {
        var gifWriter = ImageIO.getImageWritersByFormatName("gif").next();
        var frame = solid(10, 10, Color.RED);
        var stream = gifWriter.getDefaultStreamMetadata(null);
        var streamFormat = "javax_imageio_gif_stream_1.0";
        var streamRoot = (IIOMetadataNode) stream.getAsTree(streamFormat);
        var screen = (IIOMetadataNode) streamRoot.getElementsByTagName("LogicalScreenDescriptor").item(0);
        screen.setAttribute("logicalScreenWidth", "20");
        screen.setAttribute("logicalScreenHeight", "20");
        stream.setFromTree(streamFormat, streamRoot);
        var metadata = gifWriter.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(frame), null);
        var root = (IIOMetadataNode) metadata.getAsTree(GIF_FORMAT);
        var descriptor = (IIOMetadataNode) root.getElementsByTagName("ImageDescriptor").item(0);
        descriptor.setAttribute("imageLeftPosition", "15");
        descriptor.setAttribute("imageTopPosition", "12");
        metadata.setFromTree(GIF_FORMAT, root);
        gifWriter.dispose();
        var writer = webpWriter();
        var bytes = new ByteArrayOutputStream();
        try (var output = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(output);
            writer.prepareWriteSequence(stream);
            writer.writeToSequence(new IIOImage(frame, null, metadata), lossless(writer));
            writer.endWriteSequence();
        } finally {
            writer.dispose();
        }
        try (var reader = Images.openAnimation(MediaSource.of(bytes.toByteArray()))) {
            var shown = BufferedImages.toBufferedImage(reader.read().picture());
            assertEquals(25, shown.getWidth());
            assertEquals(22, shown.getHeight());
            assertEquals(0xFFFF0000, shown.getRGB(24, 21));
            assertEquals(0, shown.getRGB(0, 0) >>> 24);
        }
    }

    @Test
    @DisplayName("a GIF logical screen too large to composite on is refused with an IIOException")
    void hugeGifScreen() throws IOException {
        var gifWriter = ImageIO.getImageWritersByFormatName("gif").next();
        var frame = solid(10, 10, Color.RED);
        var type = ImageTypeSpecifier.createFromRenderedImage(frame);
        var stream = gifWriter.getDefaultStreamMetadata(null);
        var streamFormat = "javax_imageio_gif_stream_1.0";
        var streamRoot = (IIOMetadataNode) stream.getAsTree(streamFormat);
        var screen = (IIOMetadataNode) streamRoot.getElementsByTagName("LogicalScreenDescriptor").item(0);
        screen.setAttribute("logicalScreenWidth", "65535");
        screen.setAttribute("logicalScreenHeight", "65535");
        stream.setFromTree(streamFormat, streamRoot);
        var metadata = gifWriter.getDefaultImageMetadata(type, null);
        gifWriter.dispose();
        var writer = webpWriter();
        try (var output = ImageIO.createImageOutputStream(new ByteArrayOutputStream())) {
            writer.setOutput(output);
            writer.prepareWriteSequence(stream);
            assertThrows(IIOException.class, () -> writer.writeToSequence(new IIOImage(frame, null, metadata), null));
        } finally {
            writer.dispose();
        }
    }

    @Test
    @DisplayName("rejects misuse of the sequence calls")
    void misuse() throws IOException, MediaException.Unsupported, MediaException.CapacityExceeded {
        var writer = webpWriter();
        var frame = frames(false).getFirst();
        assertThrows(IllegalStateException.class, () -> writer.prepareWriteSequence(null));
        try (var output = ImageIO.createImageOutputStream(new ByteArrayOutputStream())) {
            writer.setOutput(output);
            assertThrows(IllegalStateException.class, () -> writer.writeToSequence(new IIOImage(frame, null, null), null));
            assertThrows(IllegalStateException.class, writer::endWriteSequence);
            writer.prepareWriteSequence(null);
            assertThrows(IllegalStateException.class, () -> writer.prepareWriteSequence(null));
            assertThrows(IIOException.class, writer::endWriteSequence);
            writer.prepareWriteSequence(null);
            writer.writeToSequence(new IIOImage(frame, null, null), null);
            var other = new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
            assertThrows(IllegalArgumentException.class, () -> writer.writeToSequence(new IIOImage(other, null, null), null));
        } finally {
            writer.dispose();
        }
    }
}
