package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.testkit.Bytes;
import com.github.auties00.smalt.testkit.Oracle;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;

/**
 * The table of pictures that hold more than a picture: further images, videos, trailers, vendor segments, several pages
 * and metadata in unusual places. Each holds the place and the author of {@link Planted} where its name says so.
 */
public final class RichImages {
    /**
     * One row of the table.
     *
     * @param format the format
     * @param name what the picture holds
     * @param recipe makes the file
     * @param place whether the place of {@link Planted} is in it
     */
    public record Rich(String format, String name, Recipe recipe, boolean place) {
    }

    /** Changes the bytes of a file. */
    @FunctionalInterface
    private interface Change {
        byte[] apply(byte[] file, byte[] video) throws Exception;
    }

    private static final Recipe JPEG = still("jpg", "yuvj420p", "mjpeg");

    private static final Recipe PNG = still("png", "rgb24", "png");

    /** Two seconds of video, as phones store them in a motion photo, with the place in its user data. */
    static final Recipe VIDEO = Recipe.ffmpeg("mp4", "-f", "lavfi", "-i", "testsrc2=size=64x48:rate=10:duration=2",
            "-pix_fmt", "yuv420p", "-c:v", "libx264", "-metadata", "location=" + Planted.ISO_6709);

    /** The same video without the place. */
    static final Recipe PLAIN_VIDEO = Recipe.ffmpeg("mp4", "-f", "lavfi", "-i",
            "testsrc2=size=64x48:rate=10:duration=2", "-pix_fmt", "yuv420p", "-c:v", "libx264");

    /** An Ultra HDR photo of a Pixel 9, with a gain map its index and its container directory list. */
    private static final Recipe PIXEL = Recipe.hosted("jpeg-commons-pixel9-ultrahdr-heysong-1.jpg");

    private RichImages() {
        throw new AssertionError();
    }

    /**
     * Returns the small picture without metadata of a format, as an outside encoder writes it where there is one.
     *
     * @param format the format, {@code jxl-from-jpeg} for JPEG XL with the data that rebuilds a JPEG
     * @return the recipe
     */
    public static Recipe plain(String format) {
        return switch (format) {
            case "jpeg" -> JPEG;
            case "png" -> PNG;
            case "webp" -> still("webp", "yuv420p", "libwebp");
            case "tiff" -> still("tiff", "rgb24", "tiff");
            case "gif" -> still("gif", "bgr8", "gif");
            case "bmp" -> still("bmp", "bgr24", "bmp");
            case "avif" -> Recipe.ffmpeg("avif", "-f", "lavfi", "-i", "testsrc2=size=64x48:rate=1", "-frames:v", "1",
                    "-pix_fmt", "yuv420p", "-c:v", "libaom-av1", "-still-picture", "1");
            case "jxl" -> Recipe.tool(Oracle.Tool.CJXL, "jxl", List.of(PNG), "{0}", "{out}");
            case "jxl-from-jpeg" -> recompressed(JPEG);
            case "heic" -> Recipe.java("small heic", "heic", List.of(PNG), (inputs, output) -> Files.write(output,
                    Images.encode(Images.decode(inputs.getFirst()).picture(), ImageFormat.HEIC)));
            default -> throw new IllegalArgumentException(format);
        };
    }

    /**
     * Returns the recipe that makes a JPEG a JPEG XL file from which the JPEG can be rebuilt, with libjxl's encoder.
     *
     * @param jpeg the JPEG
     * @return the recipe
     */
    public static Recipe recompressed(Recipe jpeg) {
        return Recipe.tool(Oracle.Tool.CJXL, "jxl", List.of(jpeg), "{0}", "{out}", "--lossless_jpeg=1");
    }

    private static Recipe still(String extension, String pixels, String encoder) {
        return Recipe.ffmpeg(extension, "-bitexact", "-f", "lavfi", "-i", "testsrc2=size=64x48:rate=1", "-frames:v",
                "1", "-pix_fmt", pixels, "-c:v", encoder);
    }

    /** {@return the rows as cases} */
    public static List<Case<Rich>> cases() {
        return images().stream().map(image -> new Case<>(image.format(), image.name(), image)).toList();
    }

    /** {@return the rows} */
    public static List<Rich> images() {
        var rows = new ArrayList<Rich>();
        rows.add(jpeg("exif-gps", true, (file, video) -> withSegment(file, 1, exif(Planted.exif(
                ByteOrder.BIG_ENDIAN, true, true)))));
        rows.add(jpeg("exif-only-gps", true, (file, video) -> withSegment(file, 1, exif(Planted.exif(
                ByteOrder.LITTLE_ENDIAN, false, true)))));
        rows.add(jpeg("xmp-only-gps", true, (file, video) -> withSegment(file, 1, xmp(Planted.xmp(false, true, "")))));
        rows.add(jpeg("xmp-compact", true, (file, video) -> withSegment(file, 1, xmp(Planted.xmp(true, true, "")))));
        // the names of a place outside the structures LocationShown and LocationCreated, as careless programs write them
        for (var name : List.of("LocationName", "City", "Sublocation")) {
            rows.add(jpeg("xmp-bare-" + name.toLowerCase(java.util.Locale.ROOT), true, (file, video) -> withSegment(file, 1,
                    xmp(Planted.xmp(false, false, " xmlns:Iptc4xmpExt=\"http://iptc.org/std/Iptc4xmpExt/2008-02-29/\""
                            + " Iptc4xmpExt:" + name + "=\"" + Planted.CITY + "\"")))));
        }
        rows.add(jpeg("xmp-extended", true, (file, video) -> extended(file)));
        rows.add(jpeg("photoshop-iptc", true, (file, video) -> withSegment(file, 13, photoshop(0x0404,
                Planted.iptc()))));
        rows.add(jpeg("photoshop-xmp", true, (file, video) -> withSegment(file, 13, photoshop(0x0424,
                Planted.xmp(true, true, "").getBytes(StandardCharsets.UTF_8)))));
        rows.add(jpeg("comment-and-unknown-segments", false, (file, video) -> withSegment(withSegment(withSegment(
                withSegment(file, 1, exif(Planted.exif(ByteOrder.LITTLE_ENDIAN, true, false))), 7,
                "Vendor\0data of a vendor".getBytes(StandardCharsets.US_ASCII)), 10,
                "Text\0more".getBytes(StandardCharsets.US_ASCII)), 0xFE - 0xE0,
                ("A comment by " + Planted.AUTHOR).getBytes(StandardCharsets.US_ASCII))));
        rows.add(jpeg("thumbnail-gps", true, (file, video) -> withSegment(file, 1, exif(thumbnail(
                withSegment(file, 1, exif(Planted.exif(ByteOrder.LITTLE_ENDIAN, true, true))))))));
        rows.add(jpeg("motion-photo", true, (file, video) -> motionPhoto(file, video)));
        rows.add(new Rich("jpeg", "motion-photo-without-place", Recipe.java("motion photo", "jpg", List.of(JPEG,
                PLAIN_VIDEO), (inputs, output) -> Files.write(output, motionPhoto(Files.readAllBytes(inputs.getFirst()),
                Files.readAllBytes(inputs.get(1))))), false));
        rows.add(jpeg("micro-video", true, (file, video) -> Bytes.concat(withSegment(file, 1, xmp(Planted.xmp(true,
                false, " xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\" GCamera:MicroVideo=\"1\""
                        + " GCamera:MicroVideoVersion=\"1\" GCamera:MicroVideoOffset=\"" + video.length + "\""))),
                video)));
        rows.add(jpeg("samsung-trailer", true, (file, video) -> Bytes.concat(withSegment(file, 1, exif(Planted.exif(
                ByteOrder.LITTLE_ENDIAN, true, false))), samsung(video))));
        rows.add(new Rich("jpeg", "gain-map", PIXEL, false));
        rows.add(new Rich("jpeg", "motion-photo-with-gain-map", Recipe.java("motion photo with a gain map", "jpg",
                List.of(PIXEL, VIDEO), (inputs, output) -> Files.write(output, motionPhoto(Files.readAllBytes(
                inputs.getFirst()), Files.readAllBytes(inputs.get(1))))), true));
        rows.add(new Rich("jpeg", "second-image-gps", Recipe.java("second image with a place", "jpg", List.of(
                Recipe.hosted("libavif-apple_gainmap_new.jpg")), (inputs, output) -> Files.write(output,
                secondImage(Files.readAllBytes(inputs.getFirst())))), true));
        rows.add(new Rich("jpeg", "camera-raw-gain-map", Recipe.hosted(
                "jpeg-commons-adobe-camera-raw-gainmap-sony-ilce6400.jpg"), false));
        rows.add(new Rich("jpeg", "orientation-6", Recipe.java("exiftool orientation 6", "jpg", List.of(JPEG), (inputs,
                output) -> {
            Files.delete(output);
            Oracle.run(Oracle.Tool.EXIFTOOL, java.time.Duration.ofMinutes(1), List.of("-n", "-IFD0:Orientation=6",
                    "-ExifIFD:ExifImageWidth=64", "-ExifIFD:ExifImageHeight=48", "-IFD0:Artist=" + Planted.AUTHOR,
                    "-IFD1:ThumbnailImage<=" + inputs.getFirst(), "-o",
                    output.toString(), inputs.getFirst().toString()));
        }), false));
        rows.add(new Rich("bmp", "plain", plain("bmp"), false));
        rows.add(new Rich("jpeg", "progressive", Recipe.hosted("ijg6b-testprog.jpg"), false));

        for (var name : List.of("xmp-only-gps", "xmp-compact", "exif-only-gps", "exif-gps")) {
            var jpeg = rows.stream().filter(row -> row.name().equals(name)).findFirst().orElseThrow();
            rows.add(new Rich("jxl-from-jpeg", name, recompressed(jpeg.recipe()), true));
        }

        rows.add(edited("png", "raw-profiles", true, file -> withChunk(withChunk(withChunk(file, "zTXt",
                rawProfile("exif", exif(Planted.exif(ByteOrder.BIG_ENDIAN, true, true)))), "zTXt", rawProfile("iptc",
                photoshopResource(0x0404, Planted.iptc()))), "tEXt", ("Author\0" + Planted.AUTHOR)
                .getBytes(StandardCharsets.ISO_8859_1))));
        rows.add(edited("png", "exif-xmp-and-unknown-chunk", true, file -> withChunk(withChunk(withChunk(file, "eXIf",
                Planted.exif(ByteOrder.BIG_ENDIAN, true, true)), "iTXt", ("XML:com.adobe.xmp\0\0\0\0\0"
                + Planted.xmp(true, true, "")).getBytes(StandardCharsets.UTF_8)), "prVt", "private".getBytes(
                StandardCharsets.US_ASCII))));
        rows.add(edited("webp", "exif-xmp-and-unknown-chunk", true, file -> webp(file)));
        rows.add(edited("gif", "xmp-comment-and-unknown-extension", true, RichImages::gif));

        var xmp = Planted.xmp(true, true, "");
        rows.add(tiff("second-page", true, xmp));
        // cut inside its last element: ExifTool still reads the place out of it, a strict parser reads nothing
        rows.add(tiff("second-page-with-broken-xmp", true, xmp.replace("/></rdf:RDF></x:xmpmeta>", "></rdf:RDF>")));
        rows.add(new Rich("tiff", "sub-directory-gps", Recipe.java("tiff with a sub directory", "tif", List.of(),
                (inputs, output) -> Files.write(output, new Tiff().page(author(), new Field(0x014A, 13, 1,
                        new Field[]{gps()})).build())), true));
        rows.add(new Rich("tiff", "photoshop-xmp", Recipe.java("tiff with photoshop resources", "tif", List.of(),
                (inputs, output) -> {
                    var resource = photoshopResource(0x0424, xmp.getBytes(StandardCharsets.UTF_8));
                    Files.write(output, new Tiff().page(author(), new Field(0x8649, 7, resource.length, resource))
                            .build());
                }), true));

        // what nobody has a name for: a box of the maker at each level of the video, and a picture beside the picture of a kind of
        // its own; each holds the place as text, or as two whole numbers, which no reader of texts finds
        for (var text : List.of(true, false)) {
            for (var level : List.of("user-data", "movie", "file")) {
                var name = "video-box-" + level + (text ? "-text" : "-numbers");
                rows.add(new Rich("jpeg", name, Recipe.java(name, "jpg", List.of(JPEG, PLAIN_VIDEO), (inputs, output) -> Files.write(output,
                        motionPhoto(Files.readAllBytes(inputs.getFirst()), boxed(Files.readAllBytes(inputs.get(1)), level, text)))), text));
                rows.add(new Rich("heic", name, Recipe.java(name, "heic", List.of(plain("heic"), PLAIN_VIDEO), (inputs, output) ->
                        Files.write(output, motionPhotoBox(Files.readAllBytes(inputs.getFirst()), boxed(Files.readAllBytes(inputs.get(1)),
                                level, text)))), text));
            }
            rows.add(new Rich("heic", "auxiliary-picture-of-unknown-kind" + (text ? "-text" : "-numbers"), Recipe.java("auxiliary kind "
                    + text, "heic", List.of(), (inputs, output) -> Files.write(output, kind(text))), text));
        }
        for (var format : List.of("heic", "avif")) {
            rows.add(new Rich(format, "motion-photo-box", Recipe.java("motion photo box", format, List.of(plain(format),
                    VIDEO), (inputs, output) -> Files.write(output, motionPhotoBox(Files.readAllBytes(
                    inputs.getFirst()), Files.readAllBytes(inputs.get(1))))), true));
        }
        for (var format : List.of("jpg", "png", "webp", "tiff", "gif", "heic", "avif", "jxl")) {
            rows.add(new Rich(format.equals("jpg") ? "jpeg" : format, "c2pa", Recipe.hosted("c2pa-c2patool-signed."
                    + format), false));
        }
        rows.add(new Rich("heic", "exif-xmp-iptc", Recipe.hosted(
                "heic-pillow-tests-images-heif_other-L_exif_xmp_iptc.heic"), false));
        rows.add(new Rich("heic", "spatial-photo", Recipe.hosted("heic-pillow-tests-images-heif_other-spatial_photo.heic"),
                false));
        rows.add(new Rich("heic", "apple-hdr", Recipe.hosted("heic-apple-hdr-heic-hdr-sample.heic"), false));
        return List.copyOf(rows);
    }

    private static Rich jpeg(String name, boolean place, Change change) {
        return new Rich("jpeg", name, Recipe.java(name, "jpg", List.of(JPEG, VIDEO), (inputs, output) -> Files.write(
                output, change.apply(Files.readAllBytes(inputs.getFirst()), Files.readAllBytes(inputs.get(1))))), place);
    }

    private static Rich edited(String format, String name, boolean place, UnaryOperator<byte[]> change) {
        return new Rich(format, name, Recipe.java(name, format, List.of(plain(format)), (inputs, output) -> Files.write(
                output, change.apply(Files.readAllBytes(inputs.getFirst())))), place);
    }

    /** {@return a TIFF file of three pages, each brighter than the one before, of 100, 200 and 300 dots per inch} */
    public static Recipe pages() {
        return Recipe.java("tiff of three densities", "tiff", List.of(), (inputs, output) -> Files.write(output,
                new Tiff(100, 200, 300).page().page().page().build()));
    }

    // ---- JPEG

    /** Inserts a segment before the first that is not JFIF. */
    static byte[] withSegment(byte[] jpeg, int application, byte[] content) {
        var at = 2;
        while ((jpeg[at + 1] & 0xFF) == 0xE0) {
            at += 2 + ((jpeg[at + 2] & 0xFF) << 8 | jpeg[at + 3] & 0xFF);
        }
        var length = content.length + 2;
        return Bytes.concat(Arrays.copyOf(jpeg, at), new byte[]{(byte) 0xFF, (byte) (0xE0 + application),
                (byte) (length >> 8), (byte) length}, content, Arrays.copyOfRange(jpeg, at, jpeg.length));
    }

    static byte[] exif(byte[] tiff) {
        return Bytes.concat("Exif\0\0".getBytes(StandardCharsets.US_ASCII), tiff);
    }

    static byte[] xmp(String packet) {
        return ("http://ns.adobe.com/xap/1.0/\0" + packet).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] photoshopResource(int id, byte[] data) {
        return ByteBuffer.allocate(12 + data.length + (data.length & 1)).put(new byte[]{'8', 'B', 'I', 'M'})
                .putShort((short) id).putShort((short) 0).putInt(data.length).put(data).array();
    }

    static byte[] photoshop(int id, byte[] data) {
        return Bytes.concat("Photoshop 3.0\0".getBytes(StandardCharsets.US_ASCII), photoshopResource(id, data));
    }

    /** A packet too large for a segment: the place is in the part the main packet refers to. */
    private static byte[] extended(byte[] file) throws Exception {
        var extension = Planted.xmp(false, true, "").getBytes(StandardCharsets.UTF_8);
        var id = HexFormat.of().withUpperCase().formatHex(MessageDigest.getInstance("MD5").digest(extension));
        var segment = ByteBuffer.allocate(35 + 32 + 8 + extension.length)
                .put("http://ns.adobe.com/xmp/extension/\0".getBytes(StandardCharsets.US_ASCII))
                .put(id.getBytes(StandardCharsets.US_ASCII)).putInt(extension.length).putInt(0).put(extension).array();
        // each is put before the last
        return withSegment(withSegment(file, 1, segment), 1, xmp(Planted.xmp(true, false,
                " xmlns:xmpNote=\"http://ns.adobe.com/xmp/note/\" xmpNote:HasExtendedXMP=\"" + id + "\"")));
    }

    /** An Exif block whose thumbnail is a JPEG with metadata of its own. */
    private static byte[] thumbnail(byte[] jpeg) {
        var order = ByteOrder.LITTLE_ENDIAN;
        var name = (Planted.AUTHOR + "\0").getBytes(StandardCharsets.US_ASCII);
        var second = 8 + 2 + 12 + 4 + name.length + (name.length & 1);
        var data = second + 2 + 36 + 4;
        var out = ByteBuffer.allocate(data + jpeg.length).order(order);
        out.put(new byte[]{'I', 'I', 42, 0}).putInt(8);
        out.putShort((short) 1).putShort((short) 0x013B).putShort((short) 2).putInt(name.length).putInt(26)
                .putInt(second).put(name).position(second);
        out.putShort((short) 3).putShort((short) 0x0103).putShort((short) 3).putInt(1).putInt(6);
        out.putShort((short) 0x0201).putShort((short) 4).putInt(1).putInt(data);
        out.putShort((short) 0x0202).putShort((short) 4).putInt(1).putInt(jpeg.length).putInt(0).put(jpeg);
        return out.array();
    }

    /** Appends a video and lists it as the Motion Photo format 1.0 does, after a gain map if the file has one. */
    static byte[] motionPhoto(byte[] file, byte[] video) {
        var text = new String(file, StandardCharsets.ISO_8859_1);
        if (!text.contains("</rdf:Seq>")) {
            var container = " xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\" GCamera:MotionPhoto=\"1\""
                    + " GCamera:MotionPhotoVersion=\"1\" GCamera:MotionPhotoPresentationTimestampUs=\"0\"";
            var packet = Planted.xmp(true, false, container).replace("/></rdf:RDF>",
                    " xmlns:Container=\"http://ns.google.com/photos/1.0/container/\""
                            + " xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\"><Container:Directory>"
                            + "<rdf:Seq><rdf:li rdf:parseType=\"Resource\"><Container:Item Item:Mime=\"image/jpeg\""
                            + " Item:Semantic=\"Primary\" Item:Length=\"0\" Item:Padding=\"0\"/></rdf:li>"
                            + item(video.length)
                            + "</rdf:Seq></Container:Directory></rdf:Description></rdf:RDF>");
            return Bytes.concat(withSegment(file, 1, xmp(packet)), video);
        }
        var insertion = item(video.length);
        var at = text.indexOf("</rdf:Seq>");
        var segment = text.lastIndexOf("\u00FF\u00E1", text.lastIndexOf("http://ns.adobe.com/xap/1.0/", at));
        var length = ((file[segment + 2] & 0xFF) << 8 | file[segment + 3] & 0xFF) + insertion.length();
        var edited = Bytes.concat(Arrays.copyOf(file, at), insertion.getBytes(StandardCharsets.US_ASCII),
                Arrays.copyOfRange(file, at, file.length));
        edited[segment + 2] = (byte) (length >> 8);
        edited[segment + 3] = (byte) length;
        growPrimary(edited, insertion.length());
        return Bytes.concat(edited, video);
    }

    private static String item(int length) {
        return "<rdf:li rdf:parseType=\"Resource\"><Container:Item Item:Mime=\"video/mp4\""
                + " Item:Semantic=\"MotionPhoto\" Item:Length=\"" + length + "\" Item:Padding=\"0\"/></rdf:li>";
    }

    /** Returns the position of the first entry of the multi-picture index. */
    private static ByteBuffer index(byte[] file) {
        var start = Planted.indexOf(file, new byte[]{'M', 'P', 'F', 0}, 0) + 4;
        var order = file[start] == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
        var data = ByteBuffer.wrap(file, start, file.length - start).slice().order(order);
        var directory = data.getInt(4);
        for (var i = 0; i < data.getShort(directory); i++) {
            var entry = directory + 2 + 12 * i;
            if ((data.getShort(entry) & 0xFFFF) == 0xB002) {
                return data.position(data.getInt(entry + 8));
            }
        }
        throw new IllegalArgumentException("no entries in the index");
    }

    private static void growPrimary(byte[] file, int growth) {
        var index = index(file);
        index.putInt(index.position() + 4, index.getInt(index.position() + 4) + growth);
    }

    /** Puts a place into the second image of a multi-picture file and corrects its size in the index. */
    private static byte[] secondImage(byte[] file) {
        var index = index(file);
        var second = index.position() + 16;
        var start = index.arrayOffset() + index.getInt(second + 8);
        var size = index.getInt(second + 4);
        var image = withSegment(Arrays.copyOfRange(file, start, start + size), 1, exif(Planted.exif(
                ByteOrder.LITTLE_ENDIAN, true, true)));
        index.putInt(second + 4, image.length);
        return Bytes.concat(Arrays.copyOf(file, start), image, Arrays.copyOfRange(file, start + size, file.length));
    }

    /** The trailer Samsung phones append: named blocks, their directory and its length. */
    private static byte[] samsung(byte[] video) {
        var blocks = new ByteArrayOutputStream();
        var entries = ByteBuffer.allocate(2 * 12).order(ByteOrder.LITTLE_ENDIAN);
        var positions = new ArrayList<int[]>();
        for (var block : List.of(new Object[]{0x0A01, "Image_UTC_Data", "1700000000000".getBytes(
                StandardCharsets.US_ASCII)}, new Object[]{0x0A30, "MotionPhoto_Data", video})) {
            var name = ((String) block[1]).getBytes(StandardCharsets.US_ASCII);
            var data = (byte[]) block[2];
            positions.add(new int[]{(Integer) block[0], blocks.size(), 8 + name.length + data.length});
            blocks.writeBytes(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putShort((short) 0)
                    .putShort(((Integer) block[0]).shortValue()).putInt(name.length).array());
            blocks.writeBytes(name);
            blocks.writeBytes(data);
        }
        for (var position : positions) {
            entries.putShort((short) 0).putShort((short) position[0]).putInt(blocks.size() - position[1])
                    .putInt(position[2]);
        }
        blocks.writeBytes(ByteBuffer.allocate(12 + entries.capacity() + 8).order(ByteOrder.LITTLE_ENDIAN)
                .put(new byte[]{'S', 'E', 'F', 'H'}).putInt(106).putInt(positions.size()).put(entries.array())
                .putInt(12 + entries.capacity()).put(new byte[]{'S', 'E', 'F', 'T'}).array());
        return blocks.toByteArray();
    }

    // ---- other formats

    /** Inserts a chunk after the header of a PNG file. */
    static byte[] withChunk(byte[] png, String type, byte[] data) {
        var body = Bytes.concat(type.getBytes(StandardCharsets.US_ASCII), data);
        var crc = new CRC32();
        crc.update(body);
        var chunk = ByteBuffer.allocate(8 + body.length).putInt(data.length).put(body).putInt((int) crc.getValue());
        return Bytes.concat(Arrays.copyOf(png, 33), chunk.array(), Arrays.copyOfRange(png, 33, png.length));
    }

    /** The text chunk in which ImageMagick keeps a profile: its hexadecimal digits, compressed. */
    private static byte[] rawProfile(String kind, byte[] data) {
        var text = "\n" + kind + "\n" + String.format("%8d", data.length) + "\n" + HexFormat.of().formatHex(data)
                .replaceAll("(.{72})", "$1\n") + "\n";
        var out = new ByteArrayOutputStream();
        out.writeBytes(("Raw profile type " + kind + "\0\0").getBytes(StandardCharsets.US_ASCII));
        try (var deflater = new DeflaterOutputStream(out)) {
            deflater.write(text.getBytes(StandardCharsets.US_ASCII));
        } catch (java.io.IOException exception) {
            throw new IllegalStateException(exception);
        }
        return out.toByteArray();
    }

    private static byte[] webp(byte[] file) {
        var picture = Arrays.copyOfRange(file, 12, file.length);
        var header = ByteBuffer.allocate(18).order(ByteOrder.LITTLE_ENDIAN).put(new byte[]{'V', 'P', '8', 'X'})
                .putInt(10).putInt(0x08 | 0x04).put(new byte[]{63, 0, 0, 47, 0, 0}).array();
        var body = Bytes.concat("WEBP".getBytes(StandardCharsets.US_ASCII), header, picture,
                riffChunk("EXIF", Planted.exif(ByteOrder.LITTLE_ENDIAN, true, true)),
                riffChunk("XMP ", Planted.xmp(true, true, "").getBytes(StandardCharsets.UTF_8)),
                riffChunk("prVt", "private".getBytes(StandardCharsets.US_ASCII)));
        return Bytes.concat(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).put(new byte[]{'R', 'I', 'F', 'F'})
                .putInt(body.length).array(), body);
    }

    static byte[] riffChunk(String type, byte[] data) {
        return ByteBuffer.allocate(8 + data.length + (data.length & 1)).order(ByteOrder.LITTLE_ENDIAN)
                .put(type.getBytes(StandardCharsets.US_ASCII)).putInt(data.length).put(data).array();
    }

    private static byte[] gif(byte[] file) {
        var at = 13 + ((file[10] & 0x80) != 0 ? 3 << (file[10] & 7) + 1 : 0);
        var magic = new byte[258];
        magic[0] = 1;
        for (var i = 0; i < 256; i++) {
            magic[1 + i] = (byte) (255 - i);
        }
        var start = Arrays.copyOf(file, at);
        // the 1989 version of the format, which has extensions
        start[4] = '9';
        return Bytes.concat(start,
                new byte[]{0x21, (byte) 0xFF, 11}, "XMP DataXMP".getBytes(StandardCharsets.US_ASCII),
                Planted.xmp(true, true, "").getBytes(StandardCharsets.UTF_8), magic,
                new byte[]{0x21, (byte) 0xFE, (byte) Planted.AUTHOR.length()},
                Planted.AUTHOR.getBytes(StandardCharsets.US_ASCII), new byte[]{0},
                new byte[]{0x21, (byte) 0xFF, 11}, "VENDOR  1.0".getBytes(StandardCharsets.US_ASCII),
                new byte[]{3, 'a', 'b', 'c', 0}, Arrays.copyOfRange(file, at, file.length));
    }

    /** The place as a maker may write it: with the name of the city, or as two numbers of a ten-millionth of a degree. */
    private static byte[] place(boolean text) {
        return text ? (Planted.CITY + " " + Planted.ISO_6709).getBytes(StandardCharsets.US_ASCII) : ByteBuffer.allocate(8)
                .putInt((int) Math.round(Planted.DEGREES[0] * 1e7)).putInt((int) Math.round(Planted.DEGREES[1] * 1e7)).array();
    }

    private static byte[] box(String type, byte[] content) {
        return ByteBuffer.allocate(8 + content.length).putInt(8 + content.length).put(type.getBytes(StandardCharsets.US_ASCII))
                .put(content).array();
    }

    /** Puts a box of an unknown type at the end of the movie, in its user data or behind it, whose offsets all stay. */
    private static byte[] boxed(byte[] video, String level, boolean text) {
        var unknown = level.equals("movie") ? box("uuid", Bytes.concat("SmaltMakerBox001".getBytes(StandardCharsets.US_ASCII), place(
                text))) : box("xplc", place(text));
        var data = ByteBuffer.wrap(video);
        for (var at = 0; at + 8 <= video.length; at += data.getInt(at)) {
            if (data.getInt(at + 4) == 0x6D6F6F76) {
                if (at + data.getInt(at) != video.length) {
                    throw new IllegalStateException("the movie is not at the end of the file");
                }
                if (level.equals("file")) {
                    break;
                }
                var inside = level.equals("movie") ? unknown : box("udta", unknown);
                var longer = Bytes.concat(video, inside);
                ByteBuffer.wrap(longer).putInt(at, data.getInt(at) + inside.length);
                return longer;
            }
        }
        return Bytes.concat(video, unknown);
    }

    /** A picture with an opacity whose kind is replaced by one that nobody knows, which holds the place. */
    private static byte[] kind(boolean text) throws Exception {
        var pixels = new byte[32 * 32 * 4];
        for (var index = 0; index < pixels.length; index++) {
            pixels[index] = (byte) (index % 4 == 3 ? 40 + index / 32 % 200 : index / 7);
        }
        var heic = Images.encode(com.github.auties00.smalt.image.RgbaPicture.of(32, 32, 128, pixels, true), ImageFormat.HEIC);
        var known = "urn:mpeg:hevc:2015:auxid:1";
        var at = new String(heic, StandardCharsets.ISO_8859_1).indexOf(known);
        if (at < 0) {
            throw new IllegalStateException("the picture has no opacity beside it");
        }
        var other = Arrays.copyOf(("urn:x:" + (text ? Planted.CITY + ":47.3846,8." : "")).getBytes(StandardCharsets.US_ASCII), known.length());
        if (!text) {
            System.arraycopy(place(false), 0, other, 6, 8);
            Arrays.fill(other, 14, other.length, (byte) 'x');
        }
        System.arraycopy(other, 0, heic, at, other.length);
        return heic;
    }

    /** Appends the box in which Google and Samsung phones keep the video of a HEIC or AVIF motion photo. */
    private static byte[] motionPhotoBox(byte[] file, byte[] video) {
        return Bytes.concat(file, ByteBuffer.allocate(8).putInt(8 + video.length).put(new byte[]{'m', 'p', 'v', 'd'})
                .array(), video);
    }

    // ---- TIFF

    /** An entry of a directory; the value is its bytes, or the entries of a directory it locates. */
    record Field(int tag, int type, int count, Object value) {
    }

    static Field author() {
        var name = (Planted.AUTHOR + "\0").getBytes(StandardCharsets.US_ASCII);
        return new Field(0x013B, 2, name.length, name);
    }

    /** The GPS directory of {@link Planted}, taken out of the block it makes. */
    private static Field gps() {
        var block = Planted.exif(ByteOrder.LITTLE_ENDIAN, false, true);
        return new Field(0x8825, 4, 1, new Field[]{new Field(1, 2, 2, new byte[]{'N', 0}),
                new Field(2, 5, 3, Arrays.copyOfRange(block, block.length - 48, block.length - 24)),
                new Field(3, 2, 2, new byte[]{'E', 0}),
                new Field(4, 5, 3, Arrays.copyOfRange(block, block.length - 24, block.length))});
    }

    private static Rich tiff(String name, boolean place, String xmp) {
        return new Rich("tiff", name, Recipe.java("tiff " + name, "tif", List.of(), (inputs, output) -> {
            var packet = xmp.getBytes(StandardCharsets.UTF_8);
            Files.write(output, new Tiff().page(author()).page(author(), new Field(0x02BC, 1, packet.length, packet))
                    .build());
        }), place);
    }

    /** Writes pages of 16 x 16 gray pixels with further entries, little-endian. */
    static final class Tiff {
        private final List<Field[]> pages = new ArrayList<>();
        private final int[] densities;

        /** Takes the horizontal density of each page, twice the vertical one, or none for 300 on each. */
        Tiff(int... densities) {
            this.densities = densities;
        }

        Tiff page(Field... fields) {
            pages.add(fields);
            return this;
        }

        byte[] build() {
            var out = ByteBuffer.allocate(1 << 16).order(ByteOrder.LITTLE_ENDIAN);
            out.put(new byte[]{'I', 'I', 42, 0});
            var link = 4;
            out.putInt(0);
            for (var page = 0; page < pages.size(); page++) {
                var pixels = new byte[256];
                for (var i = 0; i < pixels.length; i++) {
                    pixels[i] = (byte) (i + 40 * page);
                }
                var strip = out.position();
                out.put(pixels);
                var density = densities.length == 0 ? 300 : densities[page];
                var fields = new ArrayList<>(List.of(number(0x0100, 16), number(0x0101, 16), number(0x0102, 8),
                        number(0x0103, 1), number(0x0106, 1), number(0x0111, strip), number(0x0115, 1),
                        number(0x0116, 16), number(0x0117, 256), new Field(0x011A, 5, 1, rational(density)),
                        new Field(0x011B, 5, 1, rational(density / 2)), number(0x0128, 2)));
                fields.addAll(List.of(pages.get(page)));
                var directory = directory(out, fields);
                out.putInt(link, directory[0]);
                link = directory[1];
            }
            return Arrays.copyOf(out.array(), out.position());
        }

        private static Field number(int tag, int value) {
            return new Field(tag, 4, 1, ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array());
        }

        private static byte[] rational(int value) {
            return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(value).putInt(1).array();
        }

        /** Writes the values and then the directory; returns where it is and where its link to the next is. */
        private static int[] directory(ByteBuffer out, List<Field> fields) {
            var sorted = fields.stream().sorted(java.util.Comparator.comparingInt(Field::tag)).toList();
            var values = new int[sorted.size()];
            for (var i = 0; i < values.length; i++) {
                if (sorted.get(i).value() instanceof Field[] nested) {
                    values[i] = directory(out, List.of(nested))[0];
                } else {
                    var bytes = (byte[]) sorted.get(i).value();
                    if (bytes.length <= 4) {
                        values[i] = ByteBuffer.wrap(Arrays.copyOf(bytes, 4)).order(ByteOrder.LITTLE_ENDIAN).getInt();
                    } else {
                        values[i] = out.position();
                        out.put(bytes);
                        out.position(out.position() + (out.position() & 1));
                    }
                }
            }
            var at = out.position();
            out.putShort((short) sorted.size());
            for (var i = 0; i < values.length; i++) {
                out.putShort((short) sorted.get(i).tag()).putShort((short) sorted.get(i).type())
                        .putInt(sorted.get(i).count()).putInt(values[i]);
            }
            var link = out.position();
            out.putInt(0);
            return new int[]{at, link};
        }
    }
}
