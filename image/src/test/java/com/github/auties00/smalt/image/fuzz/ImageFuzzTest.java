package com.github.auties00.smalt.image.fuzz;

import com.code_intelligence.jazzer.junit.FuzzTest;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.AuxiliaryImage;
import com.github.auties00.smalt.image.DecodedImage;
import com.github.auties00.smalt.image.ImageDecoderOptions;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.image.Images;
import com.github.auties00.smalt.image.gainmap.GainMap;
import com.github.auties00.smalt.image.gif.GifDecoder;
import com.github.auties00.smalt.image.jpeg.JpegDecoder;
import com.github.auties00.smalt.image.jxl.JxlDecoder;
import com.github.auties00.smalt.image.jxl.JxlEncoder;
import com.github.auties00.smalt.image.jxl.JxlEncoderOptions;
import com.github.auties00.smalt.image.png.PngDecoder;
import com.github.auties00.smalt.image.tiff.TiffDecoder;
import com.github.auties00.smalt.image.tiff.TiffPage;
import com.github.auties00.smalt.image.tiff.TiffTag;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Throwing;
import com.github.auties00.smalt.testkit.fuzz.Fuzz;
import com.github.auties00.smalt.testkit.fuzz.FuzzGainMaps;
import com.github.auties00.smalt.testkit.fuzz.FuzzMedia;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.zip.DataFormatException;

/**
 * Fuzz targets of the image decoders of this module, one per format. Each input is probed, decoded at full and
 * reduced size, read as an animation and as pages (see {@link FuzzMedia#image}). The format-specific entry
 * points have targets of their own: the JPEG XL floating-point decoder ({@link JxlDecoder#decodeFloat}), the
 * JPEG XL preview, gain map, box, reduced-size and seek entry points ({@link JxlDecoder#decodePreview}, {@link JxlDecoder#decodeGainMap},
 * {@link JxlDecoder#readBoxes}), the JPEG XT high dynamic range decoder ({@link JpegDecoder#decodeHdr}), the JPEG XL
 * to JPEG reconstruction ({@link JxlDecoder#reconstructJpeg}), and
 * the JPEG parser of the lossless JPEG recompression ({@link JxlEncoder#recompressJpeg}), whose output must rebuild
 * the input byte for byte, the TIFF page descriptions, generic tags and GeoTIFF tags ({@link TiffPage},
 * {@link com.github.auties00.smalt.image.tiff.TiffPages#tags(int)}).
 */
class ImageFuzzTest {
    @FuzzTest
    void jpeg(byte[] data) throws Exception {
        FuzzMedia.image(ImageFormat.JPEG, data);
    }

    @FuzzTest
    void png(byte[] data) throws Exception {
        FuzzMedia.image(ImageFormat.PNG, data);
        var run = Fuzz.start("pngChunks");
        var options = ImageDecoderOptions.builder().limits(Fuzz.LIMITS).highBitDepth(true).build();
        Throwing.ifPresent(run.value("ancillary chunks", () -> PngDecoder.readAncillaryChunks(MediaSource.of(data), options)), chunks -> {
                    chunks.toString();
                    Throwing.ifPresent(chunks.modificationTime(), time -> run.step("instant", time::toInstant));
                    Throwing.ifPresent(chunks.pixelCalibration(), calibration -> run.step("physical value",
                            () -> calibration.physicalValue(calibration.originalValue(1, 255))));
                    Throwing.ifPresent(chunks.physicalScale(), scale -> run.step("scale", scale::widthValue));
                    run.output();
                });
        run.step("16-bit animation", () -> {
            try (var animation = PngDecoder.openAnimation(MediaSource.of(data), options)) {
                for (var index = 0; index < Fuzz.LIMITS.maxFrames(); index++) {
                    var frame = animation.read();
                    if (frame == null) {
                        break;
                    }
                    FuzzMedia.touch(run, frame.picture(), false);
                }
            }
        });
    }

    @FuzzTest
    void gif(byte[] data) throws Exception {
        FuzzMedia.image(ImageFormat.GIF, data);
        var run = Fuzz.start("gifPlainText");
        var options = ImageDecoderOptions.builder().limits(Fuzz.LIMITS).build();
        run.value("plain text", () -> GifDecoder.readPlainTexts(MediaSource.of(data), options))
                .ifPresent(texts -> run.output());
    }

    @FuzzTest
    void webp(byte[] data) throws Exception {
        FuzzMedia.image(ImageFormat.WEBP, data);
    }

    @FuzzTest
    void bmp(byte[] data) throws Exception {
        FuzzMedia.image(ImageFormat.BMP, data);
    }

    @FuzzTest
    void tiff(byte[] data) throws Exception {
        FuzzMedia.image(ImageFormat.TIFF, data);
    }

    @FuzzTest
    void tiffTags(byte[] data) throws Exception {
        var run = Fuzz.start("tiffTags");
        var options = ImageDecoderOptions.builder().limits(Fuzz.LIMITS).build();
        Throwing.ifPresent(run.value("open", () -> TiffDecoder.openPages(MediaSource.of(data), options)), pages -> {
            try (pages) {
                for (var i = 0; i < Math.min(pages.pageCount(), 8); i++) {
                    var index = i;
                    Throwing.ifPresent(run.value("page", () -> pages.page(index)).flatMap(TiffPage::geoTiff), geo -> run.step("affine transform", geo::affineTransform));
                    run.value("tags", () -> pages.tags(index)).ifPresent(tags -> {
                        run.output();
                        tags.forEach(tag -> {
                            if (tag.type().isInteger()) {
                                tag.longs();
                            } else if (tag.type() != TiffTag.Type.ASCII && tag.type() != TiffTag.Type.UNDEFINED) {
                                tag.doubles();
                            }
                        });
                    });
                }
            }
        });
    }

    @FuzzTest
    void ico(byte[] data) throws Exception {
        FuzzMedia.image(ImageFormat.ICO, data);
    }

    @FuzzTest
    void jxl(byte[] data) throws Exception {
        FuzzMedia.image(ImageFormat.JXL, data);
    }

    @FuzzTest
    void jxlFloat(byte[] data) throws Exception {
        var run = Fuzz.start("jxlFloat");
        run.value("decode", () -> JxlDecoder.decodeFloat(MediaSource.of(data), ImageDecoderOptions.builder()
                .limits(Fuzz.LIMITS)
                .build())).ifPresent(image -> {
                    // the record checks the plane count and sizes against the canvas
                    for (var type : image.extraChannelTypes()) {
                        image.extraChannel(type).orElseThrow();
                    }
                    run.output();
                });
    }

    @FuzzTest
    void jxlFeatures(byte[] data) throws Exception {
        var run = Fuzz.start("jxlFeatures");
        var options = ImageDecoderOptions.builder().limits(Fuzz.LIMITS).build();
        // the last byte, which mutations of it explore, picks the size hint and the seek time
        var selector = data.length == 0 ? 0 : data[data.length - 1] & 0xFF;
        run.value("boxes", () -> JxlDecoder.readBoxes(MediaSource.of(data), options)).ifPresent(boxes -> run.output());
        run.value("preview", () -> JxlDecoder.decodePreview(MediaSource.of(data), options).orElse(null))
                .ifPresent(preview -> run.output());
        run.value("gain map", () -> JxlDecoder.decodeGainMap(MediaSource.of(data), options).orElse(null))
                .ifPresent(gainMap -> run.output());
        var hinted = options.toBuilder().minSize(1 + selector % 64, 1 + (selector >>> 2) % 48).build();
        run.value("reduced", () -> JxlDecoder.decode(MediaSource.of(data), hinted)).ifPresent(image -> {
            if (image.picture().width() > image.sourceWidth() || image.picture().height() > image.sourceHeight()) {
                throw new AssertionError("a reduced picture larger than the image: " + image);
            }
            run.output();
        });
        run.step("seek", () -> {
            try (var animation = JxlDecoder.openAnimation(MediaSource.of(data), options)) {
                animation.seek(selector * 25_000L);
                for (var read = 0; read < 2 && animation.read() != null; read++) {
                    run.output();
                }
                animation.seek(0);
                animation.read();
            }
        });
    }

    @FuzzTest
    void jxlJpeg(byte[] data) throws Exception {
        var run = Fuzz.start("jxlJpeg");
        var options = ImageDecoderOptions.builder().limits(Fuzz.LIMITS).build();
        Throwing.ifPresent(run.value("reconstruct", () -> JxlDecoder.reconstructJpeg(MediaSource.of(data), options).orElse(null)), jpeg -> {
                    run.output();
                    run.step("decode the JPEG", () -> Images.decode(MediaSource.of(jpeg), options));
                });
    }

    @FuzzTest
    void jxlRecompress(byte[] data) throws Exception {
        var run = Fuzz.start("jxlRecompress");
        Throwing.ifPresent(run.value("recompress", () -> JxlEncoder.recompressJpeg(MediaSource.of(data), JxlEncoderOptions.defaults(),
                Fuzz.LIMITS)), jxl -> {
            run.output();
            var options = ImageDecoderOptions.builder().limits(Fuzz.LIMITS).build();
            var rebuilt = run.value("reconstruct", () -> JxlDecoder.reconstructJpeg(MediaSource.of(jxl), options)
                    .orElseThrow());
            if (rebuilt.isEmpty() || !java.util.Arrays.equals(rebuilt.get(), data)) {
                throw new AssertionError("a recompressed JPEG did not rebuild byte for byte");
            }
        });
    }

    /** The largest output of the general-purpose decoder targets. */
    private static final int MAX_OUTPUT = 1 << 20;

    /**
     * An action of a general-purpose decoder, which reports invalid data with a {@link DataFormatException}.
     */
    private interface Decoding<T> {
        T run() throws DataFormatException;
    }

    private static <T> T malformed(Decoding<T> action) throws MediaException.Malformed {
        try {
            return action.run();
        } catch (DataFormatException exception) {
            throw new MediaException.Malformed(exception.getMessage(), exception);
        }
    }

    @FuzzTest
    void jpegHdr(byte[] data) throws Exception {
        var run = Fuzz.start("jpegHdr");
        var options = ImageDecoderOptions.builder().limits(Fuzz.LIMITS).keepChannels(true).build();
        run.value("high dynamic range image", () -> JpegDecoder.decodeHdr(MediaSource.of(data), options))
                .flatMap(image -> image)
                .ifPresent(image -> run.output());
    }

    @FuzzTest
    void jpegGainMap(byte[] data) throws Exception {
        FuzzGainMaps.run("jpegGainMap", data, new FuzzGainMaps.Decoder() {
            @Override
            public DecodedImage decode(MediaSource source, ImageDecoderOptions options) throws IOException,
                    MediaException, InterruptedException {
                return JpegDecoder.decode(source, options);
            }

            @Override
            public Optional<GainMap> gainMap(MediaSource source, ImageDecoderOptions options) throws IOException,
                    MediaException, InterruptedException {
                return JpegDecoder.decodeGainMap(source, options);
            }

            @Override
            public List<AuxiliaryImage> auxiliaryImages(MediaSource source, MediaLimits limits) throws IOException,
                    MediaException, InterruptedException {
                return JpegDecoder.auxiliaryImages(source, limits);
            }

            @Override
            public DecodedImage auxiliaryImage(MediaSource source, int index, ImageDecoderOptions options)
                    throws IOException, MediaException, InterruptedException {
                return JpegDecoder.decodeAuxiliaryImage(source, index, options);
            }
        });
    }
}
