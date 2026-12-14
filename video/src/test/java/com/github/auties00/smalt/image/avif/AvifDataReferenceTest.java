package com.github.auties00.smalt.image.avif;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.HeifBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

import static com.github.auties00.smalt.image.avif.AvifStructureTest.still;
import static com.github.auties00.smalt.image.avif.AvifStructureTest.tile;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Decodes an AVIF file whose primary AV1 item is stored in another file, which the {@code dref} box of its
 * {@code meta} box names, through the data reference resolver of {@link ImageDecoderOptions}: the picture equals
 * the one of the same item stored in the file, and without a resolver that supplies the file the item is
 * unsupported.
 */
@DisplayName("AVIF items in other files")
class AvifDataReferenceTest {
    @TempDir
    Path work;

    @Test
    @DisplayName("an AV1 item in another file decodes like the same item in the file")
    void external() throws IOException, MediaException, InterruptedException {
        var coded = tile(0, 0, "yuv420p");
        var inline = new HeifBuilder();
        inline.primary(still(inline, coded));
        var expected = assertInstanceOf(YuvPicture.class, AvifDecoder.decode(MediaSource.of(inline.build())).picture());

        // the payload sits after 77 bytes of other data in the referenced file
        var random = new Random(8);
        var payload = coded.payload();
        var referenced = new byte[77 + payload.length + 31];
        random.nextBytes(referenced);
        System.arraycopy(payload, 0, referenced, 77, payload.length);
        Files.write(work.resolve("frame.obu"), referenced);
        var builder = new HeifBuilder();
        var id = still(builder, new AvifStructureTest.Coded(new byte[payload.length], coded.config(), coded.width(),
                coded.height()));
        builder.primary(id).extents(id, 0, new HeifBuilder.Extent(77, payload.length, 0)).dataReference(id, 1)
                .metaBox(HeifBuilder.dinf(HeifBuilder.urlEntry("frame.obu")));
        var file = builder.build();

        var options = ImageDecoderOptions.builder().dataReferences(DataReferenceResolver.directory(work)).build();
        // a source whose static type is MediaSource takes the path that asks the resolver
        MediaSource source = MediaSource.of(file);
        var decoded = assertInstanceOf(YuvPicture.class, AvifDecoder.decode(source, options).picture());
        assertEquals(expected.width(), decoded.width());
        assertArrayEquals(expected.y(), decoded.y(), "y");
        assertArrayEquals(expected.u(), decoded.u(), "u");
        assertArrayEquals(expected.v(), decoded.v(), "v");
        var throughRegistry = Images.decode(source, options);
        assertArrayEquals(expected.y(), assertInstanceOf(YuvPicture.class, throughRegistry.picture()).y());

        var failure = assertThrows(MediaException.Unsupported.Feature.class, () -> AvifDecoder.decode(MediaSource.of(file)));
        assertEquals("heif", failure.feature());

        // a file in memory reads only the memory it is given: the resolver is never asked
        var inMemory = assertThrows(MediaException.Unsupported.Feature.class,
                () -> AvifDecoder.decode(MediaSource.of(file), options));
        assertEquals("heif", inMemory.feature());
        assertThrows(MediaException.Unsupported.Feature.class, () -> Images.decode(file, options));
        Files.write(work.resolve("frame.obu"), Arrays.copyOf(referenced, 90));
        assertThrows(MediaException.Malformed.class, () -> AvifDecoder.decode(source, options));
    }

    /**
     * libavif's idat files: the item stored in the meta box's idat, also with a meta box of size 0 (to the end of
     * the file) and as a progressive two-layer item; each decodes to the same picture, close to its PNG original.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"libavif-draw_points_idat_metasize0.avif",
            "libavif-draw_points_idat_progressive.avif", "libavif-draw_points_idat_progressive_metasize0.avif"})
    @DisplayName("an item in idat decodes like the same item in every storage variant, close to the original")
    void idat(String vector) throws IOException, MediaException, InterruptedException {
        com.github.auties00.smalt.testkit.Oracle.assume(com.github.auties00.smalt.testkit.Oracle.Tool.FFMPEG);
        var reference = AvifDecoder.decode(MediaSource.of(com.github.auties00.smalt.testkit.Fixtures.read(com.github.auties00.smalt.testkit.Conformance.vector("libavif-draw_points_idat.avif")))).picture();
        var decoded = AvifDecoder.decode(MediaSource.of(com.github.auties00.smalt.testkit.Fixtures.read(com.github.auties00.smalt.testkit.Conformance.vector(vector)))).picture();
        AvifConformanceTest.assertPlanesEqual(AvifReference.Planes.of(reference), AvifReference.Planes.of(decoded),
                vector);
        var png = com.github.auties00.smalt.testkit.Oracle.decodeVideo(
                com.github.auties00.smalt.testkit.Conformance.vector("libavif-draw_points.png"), "rgba", 1);
        var rgba = com.github.auties00.smalt.image.ops.ImageOps.toRgba(decoded);
        assertEquals(png.length, rgba.width() * rgba.height() * 4);
        com.github.auties00.smalt.testkit.Tolerance.psnr(30).assertWithin(vector + " against draw_points.png", png,
                Arrays.copyOf(rgba.pixels(), png.length));
    }

    @Test
    @DisplayName("an item of two extents with a byte between them decodes as ffmpeg decodes the joined extents")
    void extents() throws IOException, MediaException, InterruptedException {
        com.github.auties00.smalt.testkit.Oracle.assume(com.github.auties00.smalt.testkit.Oracle.Tool.FFMPEG);
        var data = com.github.auties00.smalt.testkit.Fixtures.read(com.github.auties00.smalt.testkit.Conformance.vector("libavif-arc_triomphe_extent1000_nullbyte_extent1310.avif"));
        var decoded = AvifDecoder.decode(MediaSource.of(data),
                ImageDecoderOptions.builder().highBitDepth(true).build()).picture();
        AvifConformanceTest.assertPlanesEqual(AvifReference.primary(data), AvifReference.Planes.of(decoded),
                "arc_triomphe");
    }
}
