# smalt-image

> Pure-Java still image codecs (JPEG, PNG, WebP, GIF, BMP, TIFF, ICO and JPEG XL), EXIF and image metadata editing, lossless JPEG transforms, and the VP8 and Motion-JPEG video codecs.

[← Back to Smalt](../README.md) · [Javadoc](https://javadoc.io/doc/com.github.auties00/smalt-image)

## At a glance

- Decode and encode JPEG, PNG, WebP, GIF, BMP, TIFF, ICO and JPEG XL ([Formats](#formats)).
- Put the jar on the path and core's `Images` finds these codecs by itself; you can also call a codec class such as `JpegEncoder` directly.
- Rotate and crop JPEGs without re-encoding, and edit EXIF, XMP, IPTC, ICC and C2PA Content Credentials in place.
- Read and write animations (GIF, APNG, WebP, JPEG XL) and multi-page files (TIFF, ICO).
- The VP8 and Motion-JPEG video codecs plug into core's `VideoReader` and `VideoWriter`.
- Depends only on [smalt-core](../core/README.md#at-a-glance). Optional: `--add-modules jdk.incubator.vector` turns on the faster vector code (see [JVM flags](../README.md#jvm-flags)).

Using `ImageIO`? Add [smalt-desktop](../desktop/README.md) and `ImageIO.read` opens these formats. AVIF is in [smalt-video](../video/README.md#formats), HEIC in [smalt-mpeg](../mpeg/README.md#formats).

## Install

```xml
<dependency>
    <groupId>com.github.auties00</groupId>
    <artifactId>smalt-image</artifactId>
</dependency>
```

The version comes from the BOM: see [Install](../README.md#install) for the BOM import and Gradle. On the module path, add `requires com.github.auties00.smalt.image;`.

## Examples

Imports: `Images` and `ImageFormat` are in `com.github.auties00.smalt.image` (core); each codec has a package of its own, such as `...smalt.image.jpeg` or `...smalt.image.jxl`.

### Convert a photo to WebP

`Images.decode` returns a `DecodedImage` (pixels, format, orientation, ICC, EXIF, XMP), and `metadataOf` carries its orientation and color profile into the WebP.

```java
var image = Images.decode(Path.of("photo.jpg"));
// quality runs from 1 (smallest) to 100 (best)
var options = ImageEncoderOptions.builder().quality(80).metadataOf(image).build();
byte[] webp = Images.encode(image.picture(), ImageFormat.WEBP, options);
Files.write(Path.of("photo.webp"), webp);
```

### Rotate a JPEG losslessly

`JpegTransforms` moves the coded blocks, so the pixels are never decoded or re-compressed.

```java
try (var source = MediaSource.of(Path.of("photo.jpg"))) {
    Files.write(Path.of("rotated.jpg"), JpegTransforms.rotate(source, 90));
}
```

Bytes already in memory go through `MediaSource.of(bytes)`, a `MemoryMediaSource`: the transforms and the decoders take one without declaring `IOException`, as `Images.decode(byte[])` does.

```java
byte[] rotated = JpegTransforms.rotate(MediaSource.of(jpegBytes), 90); // MediaException or InterruptedException
```

### Strip location data from a photo

`ImageMetadataEditor` rewrites the file in place and copies the image data unchanged.

```java
ImageMetadataEditor.apply(Path.of("photo.jpg"), ImageMetadataEdit.stripLocation());
```

> [!WARNING]
> In `1.0.0` this can leave a position in the file, and `hasLocation` can then answer `false`. `stripAll` removes more, but it is not
> complete either. Do not rely on them to protect someone's location. The fix comes with `1.1.0`.

### Turn an animated GIF into an animated WebP

Any animation reader feeds any animation writer, frame by frame; pass the loop count on, or the WebP loops forever.

```java
try (var source = MediaSource.of(Path.of("loop.gif"));
     var reader = Images.openAnimation(source);
     var sink = MediaSink.of(Path.of("loop.webp"));
     var writer = Images.openAnimationWriter(ImageFormat.WEBP, reader.width(), reader.height(),
             ImageEncoderOptions.builder().loopCount(reader.loopCount()).build(), sink)) {
    for (var frame = reader.read(); frame != null; frame = reader.read()) {
        writer.write(frame);
    }
    writer.finish();
    sink.finish();
}
```

### Split a multi-page TIFF into PNGs

`Images.openPages` gives you the page count and decodes each page by index.

```java
try (var source = MediaSource.of(Path.of("scan.tiff"));
     var pages = Images.openPages(source)) {
    for (var i = 0; i < pages.pageCount(); i++) {
        var page = pages.read(i);
        Files.write(Path.of("page" + i + ".png"), Images.encode(page.picture(), ImageFormat.PNG));
    }
}
```

### Recompress a JPEG into JPEG XL

`JxlEncoder.recompressJpeg` stores the JPEG losslessly; `JxlDecoder.reconstructJpeg` gives back the original bytes.

```java
try (var source = MediaSource.of(Path.of("photo.jpg"))) {
    Files.write(Path.of("photo.jxl"), JxlEncoder.recompressJpeg(source));
}
try (var source = MediaSource.of(Path.of("photo.jxl"))) {
    Files.write(Path.of("restored.jpg"), JxlDecoder.reconstructJpeg(source).orElseThrow());
}
```

## Formats

### Still images

| Format | Decode | Encode | Notes |
|---|:-:|:-:|---|
| JPEG | ✅ | ✅ | Baseline, progressive, arithmetic, lossless; 8 and 12 bit; decode JPEG XT HDR (JPEG-HDR, profile B) |
| JPEG XL | ✅ | ✅ | Lossless, lossy, progressive, animation, layers, gain maps, JPEG recompression |
| PNG and APNG | ✅ | ✅ | 1-16 bit, interlaced, HDR |
| GIF | ✅ | ✅ | Animation; palette quantization and dithering |
| WebP | ✅ | ✅ | Lossy, lossless, animation |
| BMP | ✅ | ✅ | OS/2 to V5 headers, RLE |
| TIFF and BigTIFF | ✅ | ✅ | Multi-page; none, PackBits, LZW, Deflate and JPEG; GeoTIFF, COG |
| ICO and CUR | ✅ | ✅ | PNG, 32-bit, 24-bit or paletted BMP entries, cursor hotspots |

✅ supported · ❌ not supported · ➖ not applicable

The `ImageFormat` constant is the format name, except `JXL` (JPEG XL).

### Animations and pages

| Capability | Formats | Entry point |
|---|---|---|
| Read animations | GIF, APNG, WebP, JPEG XL | `Images.openAnimation` |
| Write animations | GIF, APNG (`ImageFormat.PNG`), WebP, JPEG XL | `Images.openAnimationWriter` |
| Read pages | TIFF, ICO and CUR, BMP arrays | `Images.openPages` |
| Write pages | TIFF, ICO; cursors with `IcoEncoder.openPageWriter` | `Images.openPageWriter` |

A still image opened with `Images.openAnimation` reads as one frame.

### Video codecs

| Codec | Decode | Encode | Notes |
|---|:-:|:-:|---|
| VP8 | ✅ | ✅ | Bit-exact with libvpx; alpha in WebM |
| Motion-JPEG | ✅ | ✅ | Interlaced fields; baseline encode |

### Metadata

`ImageMetadata` reads and `ImageMetadataEditor` edits metadata without touching the image data.

| Format | Read | Edit | What an edit can change |
|---|:-:|:-:|---|
| JPEG | ✅ | ✅ | EXIF, XMP, IPTC, ICC, comments, C2PA |
| PNG and APNG | ✅ | ✅ | EXIF, XMP, IPTC, ICC, comments, text, C2PA |
| WebP | ✅ | ✅ | EXIF, XMP, ICC, C2PA |
| GIF | ✅ | ✅ | XMP, ICC, comments, C2PA |
| HEIC and AVIF | ✅ | ✅ | EXIF, XMP, ICC, C2PA |
| TIFF and BigTIFF | ✅ | ✅ | EXIF, XMP, IPTC, ICC, comments, text, C2PA |
| JPEG XL | ✅ | ✅ | EXIF, XMP, C2PA |
| BMP | ✅ | ✅ | ICC only |

- Metadata of HEIC and AVIF files works with smalt-image alone.
- `ImageMetadata` throws `MediaException.Unsupported` for the formats the table does not list, such as ICO.
- **C2PA:** `ImageMetadata.c2pa()` reads the Content Credentials manifest store (JPEG `APP11` JUMBF segments, PNG `caBX`, WebP `C2PA`, GIF `C2PA_GIF`, HEIF/AVIF C2PA `uuid` box, TIFF tag 52545, JPEG XL `jumb` boxes) and decodes its manifests, claims and CBOR assertions; `ImageMetadataEdit.Builder.c2pa(store)` embeds a store where the C2PA reference implementation puts it, so a store signed for a file and removed from it can be put back with its hard binding intact. `ImageMetadata.jumbf()` returns every JUMBF superbox.
- **Text and comments:** PNG text chunks; TIFF `ImageDescription` (comments) and the IFD0 ASCII tags `DocumentName`, `Make`, `Model`, `PageName`, `Software`, `DateTime`, `Artist`, `HostComputer` and `Copyright` (text).
- **PNG IPTC** is the `Raw profile type iptc` `zTXt` chunk that exiftool and ImageMagick use.
- A TIFF edit that removes XMP, IPTC, the location or the EXIF block removes them from every page, not only IFD0: removing the location drops the GPS directory of every page and the location properties of every page's XMP packet and IPTC data.

### Per-format details

Open a block for the exact profiles and options of each codec.

<details>
<summary><b>JPEG</b></summary>

- **Decode:** SOF0-3 and SOF9-11, Huffman and arithmetic, 1-255 components, DNL (height after the scan), 16-bit quantization tables.
- **Decode output:** bit-exact with `djpeg -dct int` at 8 and 12 bit; 1/2, 1/4 and 1/8 reduced sizes.
- **Encode:** SOF0/1/2/3/9/10/11; YCbCr, gray, RGB, CMYK and YCCK; any sampling; scan scripts; custom quantization tables.
- **Encode output:** byte-identical to `cjpeg -dct int` with matching switches.
- **Ultra HDR:** `JpegDecoder.decodeGainMap` reads ISO 21496-1 and `hdrgm` gain maps; `JpegEncoder.encode(picture, gainMap, ...)` writes them.
- **JPEG XT decode:** `JpegDecoder.decodeHdr` merges the base layer with the extension layer of a JPEG-HDR file (ISO/IEC 18477-2) or a JPEG XT profile B file (ISO/IEC 18477-7: boxes joined by instance and sequence, merging specification curves and matrices, legacy checksum) into linear floating-point samples, equal sample for sample to the Dolby and Trellis reference decoders; `decode` keeps returning the backward-compatible base layer.
- **Transforms:** rotate, flip, transpose, crop by MCU (8x8 or 16x16 block), extend, wipe, drop, grayscale, progressive and sequential.
- **Transform output:** byte-identical to `jpegtran` under `JpegTransformOptions.jpegtran()`, image by image.
- **Transforms with gain maps:** the gain map (Ultra HDR, ISO 21496-1, Apple) and every other image of a Multi-Picture Format index is rotated, flipped and transcoded with the base image; the MPF index and the XMP container lengths are rewritten, and a motion photo's video is carried after them.
- **Via `Images`:** default quality 75; `ImageEncoderOptions.lossless()` writes lossless JPEG (SOF3).

</details>

<details>
<summary><b>JPEG XL</b></summary>

- **JPEG XL decode:** modular and VarDCT, patches, splines, noise, animation, extra channels, previews, gain maps.
- **JPEG XL encode:** lossless modular (effort 1-10, default 7) or lossy VarDCT at a distance (default 1.0).
- **JPEG XL encode features:** progressive passes, lossy modular (`modular`), lossy alpha (`alphaDistance`), photon noise, patches, splines (`JxlSpline`).
- **JPEG XL encode depth and frames:** coded bit depth 1-16 (10/12-bit), preview frames, layered images (`encodeLayers`), gain maps (`jhgm`).
- **JPEG XL channels:** 8/16-bit int or 32-bit float; gray, RGB or CMYK plus alpha, depth and spot channels.
- **JPEG XL recompression:** `recompressJpeg` and `reconstructJpeg` round-trip a JPEG byte for byte.

</details>

<details>
<summary><b>PNG, GIF, WebP and BMP</b></summary>

- **PNG decode:** every color type and depth, Adam7 interlacing, cICP, mDCV, cLLI, iCCP, eXIf and XMP.
- **PNG ancillary chunks:** `PngDecoder.readAncillaryChunks` reads bKGD, sBIT, tIME, sPLT, hIST, oFFs, pCAL, sCAL and sTER.
- **PNG encode:** picks the smallest lossless color type and depth; writes 16 bit from 16-bit pictures.
- **APNG decode:** 16-bit frames with `ImageDecoderOptions.highBitDepth`, equal to ffmpeg's 16-bit decode.
- **APNG encode:** changed rectangles, dispose and blend chosen by size, exact fraction delays, fallback image, 16 bit from 16-bit frames.
- **GIF decode:** the pixel aspect ratio as the image density; `GifDecoder.readPlainTexts` returns the Plain Text Extensions.
- **GIF encode:** exact palette up to 256 colors (255 with transparency), else median cut or NeuQuant with ordered or error-diffusion dithering.
- **GIF encode options:** the pixel aspect ratio from `GifEncoderOptions.density`.
- **GIF via `Images`:** quality `q` gives a palette of `round(256 * q / 100)` colors, at least 2.
- **WebP decode:** byte-identical to `dwebp` and the libwebp animation decoder.
- **WebP reduced size:** the size hint resamples still images, byte-identical to `dwebp -scale`.
- **WebP lossy encode:** byte-identical to cwebp 1.6.0 (see [Known limits](#known-limits)).
- **WebP options:** presets, method, SNS, filters, segments, target size or PSNR, near-lossless.
- **BMP decode:** 1-64 bit, bit masks, RLE4/RLE8, OS/2 Huffman and RLE24, embedded JPEG and PNG, CMYK.
- **BMP encode:** palette 1/4/8 bit (RLE for 4 and 8 bit), 555, 565, 888, XRGB and ARGB; INFO, V4 or V5 headers.

</details>

<details>
<summary><b>TIFF</b></summary>

| Compression | Decode | Encode |
|---|:-:|:-:|
| None, PackBits, LZW, Deflate | ✅ | ✅ |
| JPEG (TN2) | ✅ | ✅ |
| Old JPEG | ✅ | ❌ |

- **Decode:** strips, tiles, planar data; 1-32 bit integer, 16-64 bit float, CMYK, Lab, YCbCr and ink sets.
- **Encode:** gray, RGB, CMYK, palette, bilevel, YCbCr or CIE Lab; 8, 16 or 32-bit integers (unsigned or signed), 16, 32 or 64-bit floats; strips or tiles; BigTIFF.
- **JPEG pages:** 8 or 12-bit gray and YCbCr, RGB and CMYK streams.
- **Pyramids and COG:** reduced-resolution levels in `SubIFDs` or in the main chain (`TiffEncoderOptions.overviews`); `cloudOptimized(true)` writes a Cloud Optimized GeoTIFF in GDAL's layout (IFDs first, ghost header, smallest level first, tile leaders and trailers).
- **Tags:** `TiffPages.tags(page)` lists every directory entry as a `TiffTag`; `TiffEncoderOptions.tag(...)` writes extra entries.
- **GeoTIFF:** `TiffPage.geoTiff()` reads GeoTIFF 1.1 georeferencing (pixel scale, tie points, transformation, every GeoKey); `TiffEncoderOptions.geoTiff(...)` writes it in GDAL's layout.
- **Presets:** `TiffEncoderOptions.defaults()` (LZW), `uncompressed()`, `deflate()`, `jpeg()`.
- **Streaming:** `new TiffEncoder(options, sink).addPage(...)` writes one page at a time.

</details>

<details>
<summary><b>ICO and CUR</b></summary>

- **ICO and CUR:** `IcoEncoderOptions.windowsSizes()` writes 16, 24, 32, 48, 64 and 256 px entries from one picture; `IcoEncoderOptions.Encoding` picks PNG, 32-bit, 24-bit or 1, 4 and 8-bit paletted bitmap entries; `IcoEncoder.encodeCursor` gives each cursor entry its own hotspot.

</details>

<details>
<summary><b>Video codecs</b></summary>

- **VP8 decode:** RFC 6386, bit-exact with libvpx on the vp80-00 to vp80-06 vectors.
- **VP8 encode:** real-time CBR (constant bitrate), good-quality and best-quality modes; one or two pass via `Vp8FirstPass`.
- **VP8 alpha:** the encoder writes alpha as a second VP8 stream; `VideoDecoders` decodes it back.
- **Motion-JPEG decode:** DCT or lossless frames; gray and YCbCr to Y'CbCr pictures, RGB, CMYK and YCCK to RGBA; AVI1, QuickTime A and B fields; missing tables default to the standard (Annex K) ones.
- **Motion-JPEG encode:** optional DHT (Huffman table) omission with `MjpegEncoderOptions.forAvi()`.

</details>

## Known limits

- Region decoding (decoding only a rectangle) is native for JPEG, TIFF and still WebP without a reduced-size hint; other formats, WebP animations and a WebP region with a hint decode in full, then crop.
- An edit a format cannot store throws `MediaException.Unsupported`; nothing is dropped silently.

<details>
<summary><b>JPEG</b></summary>

- The JPEG encoder ignores alpha: flatten the picture first with `ImageOps.flatten`.
- 16-bit DCT precision, hierarchical (T.81 Annex J) and JPEG-LS images are rejected.
- JPEG XT profiles A and C and parts 6, 8 and 9 (integer, lossless and alpha coding) are rejected by `decodeHdr` (`jpeg xt profile`): no reference decoder under a permissive license is available for them. Their files still decode through their base layer.
- Lossless images ignore the reduced-size hint and decode at full size.
- CMYK and YCCK decode without color management unless `ImageDecoderOptions.convertToSrgb` is set and a CMYK profile is embedded.
- The encoder uses the accurate integer DCT only.
- Lossless transforms refuse lossless files.
- Transforms trim partial edge MCUs by default; `JpegTransformOptions` `perfect(true)` refuses such images instead.
- Wipe and drop transforms leave the gain map, the other secondary images and a motion photo's video out, with their index and the XMP properties that describe them (the container directory, `hdrgm` and the motion photo properties); so does a crop whose area does not fall on whole pixels and on the MCU grid of a secondary image, or that extends the image or comes with an imperfect rotation or flip.
- 12-bit Huffman transform output always gets optimized tables.

</details>

<details>
<summary><b>JPEG XL</b></summary>

- JPEG XL patches cover repeats of pieces up to 32 pixels; splines are given by the caller, not detected.
- JPEG XL animations and layered images take no patches, splines or preview.
- JPEG XL recompression takes 8-bit Huffman JPEGs with 1 or 3 components only, and also refuses subsampled RGB, a height defined by a DNL marker, a quantization table no component uses (unless it repeats the table before it), DC coefficients out of range and fewer than 2 or more than 89 Huffman table definitions.

</details>

<details>
<summary><b>PNG, GIF, WebP and BMP</b></summary>

- The APNG encoder does not keep the color of fully transparent pixels, and blends 16-bit frames only with `APNG_BLEND_OP_SOURCE`.
- GIF transparency is on or off per pixel, set by an alpha threshold.
- GIF Plain Text Extensions are returned as data, not drawn: GIF89a leaves the font to the decoder.
- WebP animations ignore the reduced-size hint.
- WebP lossy output matches cwebp only with one token partition and no target size.
- BMP linked color profiles are never opened; OS/2 icon and pointer entries are skipped.
- A fully transparent ARGB BMP reads back as opaque.

</details>

<details>
<summary><b>TIFF</b></summary>

- `Images` always writes TIFF with the LZW defaults (`encode` and `openPageWriter`); use `TiffEncoder` for other compressions.
- TIFF decode rejects the compressions the table does not list, CFA, LinearRaw, LogL and LogLuv photometrics, complex Lab and interleaved subsampled YCbCr with extra samples (no reader or writer defines them); JPEG and old-style JPEG pages of samples of different sizes, complex samples or Lab samples other than 8- and 16-bit integers; and some predictor, ink set and YCbCr depth combinations, each named in the exception.

</details>

<details>
<summary><b>ICO and CUR</b></summary>

- ICO entries are at most 256 px; `Images` scales larger pictures into a 256 px square.

</details>

<details>
<summary><b>Video codecs</b></summary>

- VP8 decodes to 8-bit 4:2:0 only; key-frame scale fields are reported, not applied.
- VP8 encodes sizes up to 16383 px; real-time mode is CBR only, and good and best quality take no CBR, frame dropping, error resilience or temporal layers.
- VP8 good-quality mode looks ahead up to 25 frames, so the last packets arrive after `finish`.
- The Motion-JPEG encoder writes baseline frames only.

</details>

<details>
<summary><b>Metadata</b></summary>

- TIFF edits write new metadata to the first directory only (removals reach every page), take only the TIFF text keys listed above, and cannot add an EXIF thumbnail.
- HEIC and AVIF edits change only the primary item's ICC profile, and refuse files without a primary item.
- C2PA manifest stores are read and written as stored: their signatures, certificates and hash bindings are not validated, and no manifest is signed. Changing any other metadata of a signed file breaks its hard binding, as it does with every C2PA tool.
- JPEG XL edits cannot change the ICC profile; with JPEG reconstruction data, EXIF and XMP cannot be removed or grow past the length the original JPEG had (a shorter block, such as one without its location, is padded to that length).
- BMP edits refuse OS/2 bitmap arrays and OS/2 Huffman or RLE24 files.
- A JPEG XL metadata read or edit holds the whole file in memory, so a file over `MediaLimits.maxBytes` is refused.

</details>
