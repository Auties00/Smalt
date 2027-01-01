package com.github.auties00.smalt.desktop.harness.content;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.testkit.harness.Recipe;
import com.github.auties00.smalt.testkit.harness.Stills;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.event.IIOReadProgressListener;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Stream;

/** What ImageIO tells beside the pixels: the events of a read and the whole metadata tree, beside the JDK's own readers. */
@Tag("harness")
@Tag("harness-content")
@DisplayName("Content of ImageIO events and metadata")
class ImageIoContentTest {
    private static final String STANDARD = "javax_imageio_1.0";

    /** The events of a read, each with the image it names; progress only if it does not grow from 0 to 100. */
    private static final class Events implements IIOReadProgressListener {
        private final List<String> events = new ArrayList<>();
        private float last = -1;
        private final boolean abort;

        private Events(boolean abort) {
            this.abort = abort;
        }

        @Override
        public void sequenceStarted(ImageReader source, int minIndex) {
            events.add("sequence " + minIndex);
        }

        @Override
        public void sequenceComplete(ImageReader source) {
            events.add("sequence complete");
        }

        @Override
        public void imageStarted(ImageReader source, int imageIndex) {
            events.add("started " + imageIndex);
        }

        @Override
        public void imageProgress(ImageReader source, float percentageDone) {
            if (percentageDone < last || percentageDone < 0 || percentageDone > 100) {
                events.add("progress " + percentageDone + " after " + last);
            }
            last = percentageDone;
            if (abort) {
                source.abort();
            }
        }

        @Override
        public void imageComplete(ImageReader source) {
            events.add("complete");
        }

        @Override
        public void thumbnailStarted(ImageReader source, int imageIndex, int thumbnailIndex) {
            events.add("thumbnail " + imageIndex + "/" + thumbnailIndex);
        }

        @Override
        public void thumbnailProgress(ImageReader source, float percentageDone) {
        }

        @Override
        public void thumbnailComplete(ImageReader source) {
            events.add("thumbnail complete");
        }

        @Override
        public void readAborted(ImageReader source) {
            events.add("aborted");
        }
    }

    private interface Use {
        void with(ImageReader reader) throws Exception;
    }

    private static boolean read(Path file, Predicate<ImageReader> wanted, Use use) throws Exception {
        try (var input = ImageIO.createImageInputStream(file.toFile())) {
            Iterable<ImageReader> readers = () -> (Iterator<ImageReader>) ImageIO.getImageReaders(input);
            for (var reader : readers) {
                if (wanted.test(reader)) {
                    try {
                        reader.setInput(input);
                        use.with(reader);
                        return true;
                    } finally {
                        reader.dispose();
                    }
                }
            }
        }
        return false;
    }

    private static boolean smalt(ImageReader reader) {
        return reader.getClass().getName().startsWith("com.github.auties00.smalt.");
    }

    private static boolean jdk(ImageReader reader) {
        return reader.getClass().getName().startsWith("com.sun.imageio.");
    }

    /** {@return the pictures whose formats have a reader of Smalt: it leaves GIF, JPEG and plain PNG to the JDK} */
    private static List<Case<Recipe>> files() {
        return Stills.stills().stream().filter(image -> !List.of("gif", "jpeg", "png").contains(image.format())).map(image -> new Case<>(image.format(), image.options(), image.width(Stills.SMALL))).toList();
    }

    @TestFactory
    @DisplayName("a read tells its listeners what the JDK's reader tells them")
    Stream<DynamicTest> events() throws Exception {
        return Check.of(ImageIoContentTest.class).cases("imageio-events", files(), (recipe, run) -> {
            var file = Corpus.file(recipe);
            var found = new TreeMap<String, List<String>>();
            for (var abort : List.of(false, true)) {
                var ours = new Events(abort);
                var last = new int[1];
                run.expect("reader", read(file, ImageIoContentTest::smalt, reader -> {
                    last[0] = reader.getNumImages(true) - 1;
                    reader.addIIOReadProgressListener(ours);
                    for (var index = 0; index <= last[0]; index++) {
                        ours.last = -1;
                        reader.read(index);
                    }
                }), "no reader of Smalt takes the file");
                var expected = new ArrayList<String>();
                for (var index = 0; index <= last[0]; index++) {
                    // IIOReadProgressListener: a read that is aborted ends with readAborted and without imageComplete
                    expected.add("started " + index);
                    expected.add(abort ? "aborted" : "complete");
                }
                run.expect(abort ? "abort" : "events", ours.events.equals(expected), "listeners hear " + ours.events + ", not " + expected);
                run.expect("all-of-it", abort || ours.last == 100, "the progress ends at " + ours.last);
                found.put("smalt-" + abort, ours.events);
                var theirs = new Events(abort);
                if (read(file, ImageIoContentTest::jdk, reader -> {
                    reader.addIIOReadProgressListener(theirs);
                    reader.read(0);
                })) {
                    run.expect("judge", theirs.events.equals(ours.events.subList(0, Math.min(2, ours.events.size()))), "the JDK's reader says "
                            + theirs.events + ", Smalt's " + ours.events);
                }
            }
            run.measure("events", found);
        });
    }

    /** Hides how long it is, as the stream of a socket does. */
    private static final class Endless extends javax.imageio.stream.MemoryCacheImageInputStream {
        private Endless(byte[] bytes) {
            super(new java.io.ByteArrayInputStream(bytes));
        }

        @Override
        public long length() {
            return -1;
        }
    }

    @TestFactory
    @DisplayName("an image behind other bytes in a stream is the image of the file")
    Stream<DynamicTest> behind() throws Exception {
        return Check.of(ImageIoContentTest.class).cases("imageio-behind", files(), (recipe, run) -> {
            var file = Corpus.file(recipe);
            var bytes = java.nio.file.Files.readAllBytes(file);
            var whole = new ArrayList<int[]>();
            run.expect("reader", read(file, ImageIoContentTest::smalt, reader -> whole.addAll(pixels(reader))), "no reader of Smalt takes the file");
            for (var before : List.of(1, 4097)) {
                var moved = new byte[before + bytes.length];
                java.util.Arrays.fill(moved, 0, before, (byte) 0xA5);
                System.arraycopy(bytes, 0, moved, before, bytes.length);
                var other = java.nio.file.Files.write(com.github.auties00.smalt.testkit.Scratch.directory("behind").resolve(before
                        + "-" + file.getFileName()), moved);
                try (var stated = new javax.imageio.stream.FileImageInputStream(other.toFile()); var endless = new Endless(moved)) {
                    for (var input : List.of(stated, endless)) {
                        input.seek(before);
                        var readers = ImageIO.getImageReaders(input);
                        var reader = (ImageReader) null;
                        while (readers.hasNext() && (reader == null || !smalt(reader))) {
                            reader = readers.next();
                        }
                        var name = (input == stated ? "stated" : "endless") + " behind " + before;
                        run.expect("found", reader != null && smalt(reader), name + ": no reader of Smalt takes the stream");
                        run.expect("found.place", input.getStreamPosition() == before, name + ": the search leaves the stream at "
                                + input.getStreamPosition());
                        reader.setInput(input);
                        var found = pixels(reader);
                        run.expect("count", found.size() == whole.size(), name + ": " + found.size() + " images, not " + whole.size());
                        for (var index = 0; index < Math.min(found.size(), whole.size()); index++) {
                            run.expect("pixels", java.util.Arrays.equals(found.get(index), whole.get(index)), name + ": image " + index
                                    + " is another one than in the file");
                        }
                        reader.dispose();
                    }
                } finally {
                    java.nio.file.Files.delete(other);
                }
            }
        });
    }

    private static List<int[]> pixels(ImageReader reader) throws java.io.IOException {
        var images = new ArrayList<int[]>();
        for (var index = 0; index < reader.getNumImages(true); index++) {
            var image = reader.read(index);
            images.add(image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth()));
        }
        return images;
    }

    @TestFactory
    @DisplayName("the metadata tree of every image says what an outside reader says")
    Stream<DynamicTest> trees() throws Exception {
        return Check.of(ImageIoContentTest.class).cases("imageio-tree", files(), (recipe, run) -> {
            var file = Corpus.file(recipe);
            var animated = file.toString().matches(".*\\.apng");
            var answer = run.judgeJson(Oracle.Tool.FFPROBE, "-v", "error", "-show_entries",
                    "stream=width,height,pix_fmt:packet=pts_time,duration_time", "-of", "json", file.toString());
            run.expect("reader", read(file, ImageIoContentTest::smalt, reader -> {
                var count = reader.getNumImages(true);
                for (var index = 0; index < count; index++) {
                    var root = (Element) reader.getImageMetadata(index).getAsTree("com_github_auties00_smalt_image_1.0");
                    var image = reader.read(index);
                    var size = Json.at(answer, "streams", 0, "width") + "x" + Json.at(answer, "streams", 0, "height");
                    run.expect("tree.size", (root.getAttribute("width") + "x" + root.getAttribute("height")).equals(size), "the tree says "
                            + root.getAttribute("width") + "x" + root.getAttribute("height") + ", ffprobe " + size);
                    run.expect("image.size", (image.getWidth() + "x" + image.getHeight()).equals(size) && reader.getWidth(index)
                            == image.getWidth() && reader.getHeight(index) == image.getHeight(), "image " + index + " is " + image.getWidth()
                            + "x" + image.getHeight() + ", the reader says " + reader.getWidth(index) + "x" + reader.getHeight(index)
                            + ", ffprobe " + size);
                    // what the file has: an animation is drawn on a canvas that is clear where nothing is
                    // of lossless WebP ffprobe always says so, whatever the file states
                    var alpha = file.toString().endsWith(".webp") ? new String(run.judge(Oracle.Tool.WEBPINFO, file.toString()),
                            StandardCharsets.UTF_8).contains("Alpha: 1") : String.valueOf(Json.at(answer, "streams", 0, "pix_fmt")).matches("(rgba|argb|bgra|abgr|ya|yuva|gbrap).*");
                    run.expect("tree.alpha", root.getAttribute("hasAlpha").equals(Boolean.toString(alpha)) && (image.getColorModel()
                            .hasAlpha() || !alpha), "the tree says " + root.getAttribute("hasAlpha") + ", ffprobe " + alpha + ", the image "
                            + image.getColorModel().hasAlpha());
                    run.expect("tree.animated", root.getAttribute("animated").equals(Boolean.toString(animated)), "the tree says "
                            + root.getAttribute("animated"));
                    if (animated) {
                        var animation = (Element) root.getElementsByTagName("Animation").item(0);
                        var at = millis(Json.at(answer, "packets", index, "pts_time"));
                        var lasts = millis(Json.at(answer, "packets", index, "duration_time"));
                        run.expect("tree.animation", animation.getAttribute("frameIndex").equals(Integer.toString(index)) && animation
                                        .getAttribute("timestampMillis").equals(at) && (animation.getAttribute("delayMillis").equals(lasts)
                                        || lasts.equals("none")), "image " + index + " is frame " + animation.getAttribute("frameIndex")
                                + " at " + animation.getAttribute("timestampMillis") + " for " + animation.getAttribute("delayMillis")
                                + " ms, ffprobe says at " + at + " for " + lasts);
                    }
                    standard(run, file, index, flat(reader.getImageMetadata(index).getAsTree(STANDARD)), alpha ? 4 : 3);
                }
            }), "no reader of Smalt takes the file");
        });
    }

    /** Compares the standard tree with the one of the JDK's reader, in what both say of the picture the application gets. */
    private static void standard(CaseRun run, Path file, int index, Map<String, String> ours, int channels) throws Exception {
        run.expect("standard.channels", ours.getOrDefault("Chroma/NumChannels@value", "").equals(Integer.toString(channels)),
                "the tree says " + ours.get("Chroma/NumChannels@value") + " channels, the file has " + channels);
        run.expect("standard.orientation", ours.getOrDefault("Dimension/ImageOrientation@value", "").equals("Normal"), "the tree says "
                + ours.get("Dimension/ImageOrientation@value"));
        read(file, ImageIoContentTest::jdk, reader -> {
            if (index >= reader.getNumImages(true)) {
                return;
            }
            var theirs = flat(reader.getImageMetadata(index).getAsTree(STANDARD));
            run.measure("jdk." + index, theirs);
            for (var key : List.of("Dimension/PixelAspectRatio@value", "Dimension/HorizontalPixelSize@value",
                    "Dimension/VerticalPixelSize@value")) {
                if (theirs.containsKey(key) && ours.containsKey(key)) {
                    var ratio = Double.parseDouble(ours.get(key)) / Double.parseDouble(theirs.get(key));
                    run.expect("standard.judge", Math.abs(ratio - 1) < 1e-4, key + " is " + ours.get(key) + ", the JDK says " + theirs.get(
                            key));
                }
            }
        });
    }

    private static String millis(Object seconds) {
        return seconds == null ? "none" : Long.toString(Math.round(Double.parseDouble(seconds.toString()) * 1000));
    }

    /** {@return every attribute of a tree by its path} */
    private static Map<String, String> flat(Node root) {
        var values = new TreeMap<String, String>();
        for (var group = root.getFirstChild(); group != null; group = group.getNextSibling()) {
            for (var entry = group.getFirstChild(); entry != null; entry = entry.getNextSibling()) {
                var attributes = entry.getAttributes();
                for (var index = 0; index < attributes.getLength(); index++) {
                    values.put(group.getNodeName() + "/" + entry.getNodeName() + "@" + attributes.item(index).getNodeName(), attributes
                            .item(index).getNodeValue());
                }
            }
        }
        return values;
    }
}
