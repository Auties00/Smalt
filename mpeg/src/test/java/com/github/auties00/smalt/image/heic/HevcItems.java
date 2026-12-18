package com.github.auties00.smalt.image.heic;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.internal.heif.HeifFile;
import com.github.auties00.smalt.internal.heif.HeifProperty;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.HeifBuilder;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static com.github.auties00.smalt.testkit.HeifBuilder.essential;
import static com.github.auties00.smalt.testkit.HeifBuilder.plain;

/**
 * Codes pictures of random samples losslessly with Smalt's HEVC encoder and adds them to the files of the test kit's
 * {@link HeifBuilder} as {@code hvc1} items, so that a decode returns exactly the samples coded.
 */
final class HevcItems {
    /** The coded image of one {@code hvc1} item: its payload and its ispe, hvcC, colr and pixi properties. */
    record Coded(byte[] payload, List<HeifBuilder.Property> properties, int width, int height) {
    }

    private HevcItems() {
    }

    /** Codes a picture losslessly, in its own chroma format (RGB as 4:4:4 with the identity matrix). */
    static Coded code(Picture picture, ChromaFormat chroma, int depth) throws IOException, MediaException,
            InterruptedException {
        var options = HeicEncoderOptions.builder().lossless(true).bitDepth(depth).noMetadata();
        if (chroma != null) {
            options.chromaFormat(chroma);
        }
        var bytes = HeicEncoder.encode(picture, options.build());
        var file = HeifFile.parse(MediaSource.of(bytes), MediaLimits.DEFAULT);
        var item = file.primaryItem();
        if (!item.type().equals("hvc1")) {
            throw new AssertionError("the encoder coded a " + item.type() + " item");
        }
        var properties = new ArrayList<HeifBuilder.Property>();
        properties.add(plain(HeifBuilder.ispe(picture.width(), picture.height())));
        properties.add(essential(HeifBuilder.box("hvcC", item.property(HeifProperty.HevcConfiguration.class)
                .record())));
        var nclx = item.property(HeifProperty.ColorNclx.class);
        if (nclx != null) {
            properties.add(plain(HeifBuilder.nclx(nclx.primaries(), nclx.transfer(), nclx.matrix(),
                    nclx.fullRange())));
        }
        var pixi = item.property(HeifProperty.PixelInformation.class);
        if (pixi != null) {
            properties.add(plain(HeifBuilder.pixi(pixi.depths())));
        }
        return new Coded(file.readItem(MediaSource.of(bytes), item, MediaLimits.DEFAULT), List.copyOf(properties),
                picture.width(), picture.height());
    }

    /**
     * Codes a picture of random samples: {@code rgb3} (8-bit RGB), {@code gray} (8-bit monochrome), or Y'CbCr
     * {@code 420}, {@code 420-10} (10 bits) or {@code 444}.
     */
    static Coded random(String kind, int width, int height, long seed) throws IOException, MediaException,
            InterruptedException {
        var random = new Random(seed);
        return switch (kind) {
            case "rgb3" -> {
                var pixels = new byte[width * height * 4];
                random.nextBytes(pixels);
                yield code(RgbaPicture.of(width, height, width * 4, pixels, false), null, 8);
            }
            case "gray" -> {
                var luma = new byte[width * height];
                random.nextBytes(luma);
                yield code(YuvPicture.builder().size(width, height).chromaFormat(ChromaFormat.MONOCHROME)
                        .color(ColorInfo.JPEG).luma(luma, width).build(), ChromaFormat.MONOCHROME, 8);
            }
            default -> {
                var format = kind.startsWith("420") ? ChromaFormat.YUV420 : ChromaFormat.YUV444;
                var depth = kind.endsWith("10") ? 10 : 8;
                var chromaWidth = format.chromaWidth(width);
                var chromaSize = chromaWidth * format.chromaHeight(height);
                if (depth > 8) {
                    var planes = new short[3][];
                    for (var plane = 0; plane < 3; plane++) {
                        planes[plane] = new short[plane == 0 ? width * height : chromaSize];
                        for (var i = 0; i < planes[plane].length; i++) {
                            planes[plane][i] = (short) random.nextInt(1 << depth);
                        }
                    }
                    yield code(Yuv16Picture.builder().size(width, height).chromaFormat(format).bitDepth(depth)
                            .color(ColorInfo.JPEG).luma(planes[0], width).chroma(planes[1], planes[2], chromaWidth)
                            .build(), format, depth);
                }
                var y = new byte[width * height];
                var u = new byte[chromaSize];
                var v = new byte[chromaSize];
                random.nextBytes(y);
                random.nextBytes(u);
                random.nextBytes(v);
                yield code(YuvPicture.builder().size(width, height).chromaFormat(format).color(ColorInfo.JPEG)
                        .luma(y, width).chroma(u, v, chromaWidth).build(), format, depth);
            }
        };
    }

    /** Adds a coded image as an {@code hvc1} item with extra properties, and returns its identifier. */
    static int item(HeifBuilder builder, Coded coded, HeifBuilder.Property... extra) {
        var properties = new ArrayList<>(coded.properties());
        properties.addAll(List.of(extra));
        return builder.item("hvc1", coded.payload(), properties.toArray(HeifBuilder.Property[]::new));
    }

    /** A builder of a HEIC file. */
    static HeifBuilder heic() {
        return new HeifBuilder().brands("heic", "heic", "mif1");
    }
}
