package com.github.auties00.smalt.image.heic;

import com.github.auties00.smalt.Media;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.HeifBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static com.github.auties00.smalt.testkit.HeifBuilder.essential;
import static com.github.auties00.smalt.testkit.HeifBuilder.plain;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the items of the codings Smalt does not decode, uncompressed ({@code unci}, ISO/IEC 23001-17) and JPEG 2000
 * ({@code j2k1}, ISO/IEC 15444-16): the probe reads the header of a file whose image is one, the decoder refuses it
 * as unsupported, and an alternative or an alpha image of such a coding is passed over as for any refused item.
 */
@DisplayName("HEIC items of refused codings")
class HeicRefusedItemsTest {
    /**
     * An item of a refused coding of 16x8 pixels of 12 bits, with the essential property of its coding and extra
     * properties.
     */
    private static int refused(HeifBuilder builder, String type, HeifBuilder.Property... extra) {
        var configuration = type.equals("unci")
                ? HeifBuilder.fullBox("uncC", 1, 0, new byte[]{'r', 'g', 'b', '3'})
                : HeifBuilder.box("j2kH", HeifBuilder.box("cdef", new byte[]{0, 0}));
        var properties = new ArrayList<>(List.of(plain(HeifBuilder.ispe(16, 8)),
                plain(HeifBuilder.pixi(12, 12, 12)), essential(configuration)));
        properties.addAll(List.of(extra));
        return builder.item(type, new byte[16 * 8 * 3], properties.toArray(HeifBuilder.Property[]::new));
    }

    private static HeifBuilder builder(String type) {
        return type.equals("unci") ? new HeifBuilder().brands("mif1", "mif1", "miaf")
                : new HeifBuilder().brands("j2ki", "j2ki", "mif1");
    }

    @Nested
    @DisplayName("as the primary image")
    class Primary {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"unci", "j2k1"})
        @DisplayName("is probed from its header and refused as unsupported by the decoder")
        void primary(String type) throws Exception {
            var builder = builder(type);
            var id = refused(builder, type);
            var data = builder.primary(id).build();
            var info = Media.probe(MediaSource.of(data)).image().orElseThrow();
            assertEquals(16, info.width());
            assertEquals(8, info.height());
            assertEquals(12, info.bitDepth().orElse(-1));
            var expected = "item " + id + " is coded as '" + type + "'";
            var decode = assertThrows(MediaException.Unsupported.Feature.class,
                    () -> HeicDecoder.decode(MediaSource.of(data)));
            assertTrue(decode.getMessage().contains(expected), decode.getMessage());
            var probe = assertThrows(MediaException.Unsupported.Feature.class,
                    () -> HeicDecoder.probe(MediaSource.of(data)));
            assertTrue(probe.getMessage().contains(expected), probe.getMessage());
            assertThrows(MediaException.Unsupported.class, () -> Images.decode(data));
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"unci", "j2k1"})
        @DisplayName("as a grid image makes the grid unsupported")
        void gridImage(String type) throws Exception {
            var builder = builder(type);
            var coded = HevcItems.random("420", 16, 8, 1);
            var first = HevcItems.item(builder, coded);
            var second = refused(builder, type);
            builder.hidden(first).hidden(second);
            var grid = builder.idatItem("grid", HeifBuilder.grid(1, 2, 32, 8), plain(HeifBuilder.ispe(32, 8)));
            var data = builder.reference("dimg", grid, first, second).primary(grid).build();
            assertEquals(32, Media.probe(MediaSource.of(data)).image().orElseThrow().width());
            assertThrows(MediaException.Unsupported.class, () -> HeicDecoder.decode(MediaSource.of(data)));
        }
    }

    @Nested
    @DisplayName("next to an HEVC image")
    class Alternatives {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"unci", "j2k1"})
        @DisplayName("gives way to the HEVC alternative its alternatives group lists before it")
        void alternative(String type) throws Exception {
            var coded = HevcItems.random("444", 16, 8, 2);
            var plain = HevcItems.heic();
            plain.primary(HevcItems.item(plain, coded));
            var expected = assertInstanceOf(YuvPicture.class,
                    HeicDecoder.decode(MediaSource.of(plain.build())).picture());
            var builder = builder(type);
            var hevc = HevcItems.item(builder, coded);
            var primary = refused(builder, type);
            builder.hidden(hevc).primary(primary)
                    .metaBox(HeifBuilder.grpl(HeifBuilder.entityGroup("altr", 1, hevc, primary)));
            var data = builder.build();
            var decoded = assertInstanceOf(YuvPicture.class, HeicDecoder.decode(MediaSource.of(data)).picture());
            assertArrayEquals(expected.y(), decoded.y());
            assertArrayEquals(expected.u(), decoded.u());
            assertArrayEquals(expected.v(), decoded.v());
            assertEquals(16, HeicDecoder.probe(MediaSource.of(data)).width());
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"unci", "j2k1"})
        @DisplayName("as an alpha image is left out, the HEVC image decoding without alpha")
        void alpha(String type) throws Exception {
            var builder = builder(type);
            var color = HevcItems.item(builder, HevcItems.random("444", 16, 8, 3));
            var alpha = refused(builder, type, essential(HeifBuilder.auxC("urn:mpeg:hevc:2015:auxid:1")));
            builder.reference("auxl", alpha, color).hidden(alpha).primary(color);
            var data = builder.build();
            var decoded = HeicDecoder.decode(MediaSource.of(data));
            assertFalse(decoded.picture().hasAlpha());
            assertFalse(HeicDecoder.probe(MediaSource.of(data)).hasAlpha());
        }
    }
}
