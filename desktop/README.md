# smalt-desktop

> ImageIO readers and writers and Java Sound providers for the formats the other Smalt artifacts handle.

[← Back to Smalt](../README.md) · [Javadoc](https://javadoc.io/doc/com.github.auties00/smalt-desktop)

## At a glance

- **Keep your JDK code.** `ImageIO.read`, `ImageIO.write`, `AudioSystem.getAudioInputStream` and `AudioSystem.write` pick up the Smalt formats.
- **No setup code.** The JDK finds the plug-ins through `ServiceLoader` when the jar is on the class path or module path.
- **Formats come from the codec artifacts.** This jar adds no codec; add the artifacts listed under [Install](#install).
- **The JDK keeps its own formats.** JPEG, still PNG, GIF, BMP and TIFF stay with the JDK plug-ins under their usual names; only the JPEG files the JDK cannot decode (lossless, arithmetic, 12-bit) reach Smalt.
- **Smalt TIFF, BMP, GIF and JPEG are opt-in.** Ask for them by name with `SmaltImageIo.TIFF`, `.BMP`, `.GIF` or `.JPEG`; plain `"tiff"` still gets the JDK plug-in.
- **Record through Java Sound.** With [smalt-capture](../capture/README.md) added, every microphone and the loopback of every speaker is a Java Sound mixer whose `TargetDataLine` records it.
- **`BufferedImages` and `SampledAudio`** convert Smalt pictures to `BufferedImage` and Smalt samples to Java Sound bytes, and back. See [Public classes](#public-classes).
- Depends on [smalt-core](../core/README.md#at-a-glance) and `java.desktop`, and optionally on smalt-capture. Works on the class path and the module path, with no JVM flag (smalt-capture needs `--enable-native-access`).

## Install

```xml
<dependency>
    <groupId>com.github.auties00</groupId>
    <artifactId>smalt-desktop</artifactId>
</dependency>
<dependency>
    <groupId>com.github.auties00</groupId>
    <artifactId>smalt-image</artifactId>
</dependency>
```

Add the codec artifacts for the formats you want:

| Add | To get |
|---|---|
| [smalt-image](../image/README.md#formats) | WebP, APNG, JPEG XL, TIFF, BMP, ICO and GIF writing |
| [smalt-video](../video/README.md#formats) | AVIF |
| [smalt-mpeg](../mpeg/README.md#formats) | HEIC, AAC, AMR, AC-3, E-AC-3 |
| [smalt-audio](../audio/README.md#formats) | Opus, Vorbis, FLAC, MP3, ALAC |
| [smalt-capture](../capture/README.md) | Java Sound mixers of the microphones and speaker loopbacks |

smalt-core alone already plays PCM in CAF, RF64 and AIFF-C through Java Sound, and writes PCM in CAF, RF64, AIFF-C and Matroska.

The version comes from the BOM: see [Install](../README.md#install) for the BOM import and Gradle.

## Examples

### Read and write images with ImageIO

With smalt-image and smalt-video on the path, the standard ImageIO calls read WebP and write AVIF, JPEG XL and GIF.

```java
BufferedImage image = ImageIO.read(new File("photo.webp"));
ImageIO.write(image, "avif", new File("photo.avif"));
ImageIO.write(image, "jxl", new File("photo.jxl"));
ImageIO.write(image, SmaltImageIo.GIF, new File("photo.gif"));
```

### Write lossless WebP

Pick lossy or lossless with the standard `ImageWriteParam` compression type.

```java
BufferedImage image = ImageIO.read(new File("photo.png"));
ImageWriter writer = ImageIO.getImageWritersByFormatName("webp").next();
ImageWriteParam param = writer.getDefaultWriteParam();
param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
param.setCompressionType(SmaltImageWriteParam.LOSSLESS);
try (var output = ImageIO.createImageOutputStream(new File("photo.webp"))) {
    writer.setOutput(output);
    writer.write(null, new IIOImage(image, null, null), param);
} finally {
    writer.dispose();
}
```

### Turn an animated WebP into a GIF

The sequence API carries each frame's delay from the reader's metadata to the writer.

```java
try (var input = ImageIO.createImageInputStream(new File("clip.webp"));
     var output = ImageIO.createImageOutputStream(new File("clip.gif"))) {
    ImageReader reader = ImageIO.getImageReaders(input).next();
    reader.setInput(input);
    ImageWriter writer = ImageIO.getImageWritersByFormatName(SmaltImageIo.GIF).next();
    writer.setOutput(output);
    writer.prepareWriteSequence(null);
    for (int i = 0; i < reader.getNumImages(true); i++) {
        writer.writeToSequence(reader.readAll(i, null), null);
    }
    writer.endWriteSequence();
    writer.dispose();
    reader.dispose();
}
```

### Read every page of a TIFF

Ask for the Smalt TIFF reader by its `smalt-tiff` name; each page is one image index.

```java
try (var input = ImageIO.createImageInputStream(new File("scan.tif"))) {
    ImageReader reader = ImageIO.getImageReadersByFormatName(SmaltImageIo.TIFF).next();
    reader.setInput(input);
    for (int page = 0; page < reader.getNumImages(true); page++) {
        BufferedImage image = reader.read(page);
        System.out.println(page + ": " + image.getWidth() + "x" + image.getHeight());
    }
    reader.dispose();
}
```

### Convert a Smalt picture to a BufferedImage

Hand a decoded `Picture` to Swing or the JDK plug-ins with `BufferedImages`.

```java
DecodedImage decoded = Images.decode(Path.of("photo.heic"));
BufferedImage image = BufferedImages.toBufferedImage(decoded.picture());
ImageIO.write(image, "png", new File("photo.png"));
```

### Play an Opus file

Convert the compressed stream to PCM and feed it to a `SourceDataLine`.

```java
try (var encoded = AudioSystem.getAudioInputStream(new File("song.opus"));
     var pcm = AudioSystem.getAudioInputStream(AudioFormat.Encoding.PCM_SIGNED, encoded);
     var line = AudioSystem.getSourceDataLine(pcm.getFormat())) {
    line.open(pcm.getFormat());
    line.start();
    byte[] buffer = new byte[16 * 1024];
    for (int read; (read = pcm.read(buffer)) > 0; ) {
        line.write(buffer, 0, read);
    }
    line.drain();
}
```

### Convert MP3 to FLAC

Decode with `AudioSystem` and write with one of the `SmaltAudioFormats` file types.

```java
try (var encoded = AudioSystem.getAudioInputStream(new File("song.mp3"));
     var pcm = AudioSystem.getAudioInputStream(AudioFormat.Encoding.PCM_SIGNED, encoded)) {
    AudioSystem.write(pcm, SmaltAudioFormats.FLAC, new File("song.flac"));
}
```

### Record a microphone

With smalt-capture on the path, pick a mixer whose vendor is `Smalt` and record from its `TargetDataLine`.

```java
Mixer.Info microphone = Arrays.stream(AudioSystem.getMixerInfo())
        .filter(info -> info.getVendor().equals("Smalt"))
        .findFirst().orElseThrow();
AudioFormat format = new AudioFormat(48_000, 16, 2, true, false);
try (var line = (TargetDataLine) AudioSystem.getMixer(microphone)
        .getLine(new DataLine.Info(TargetDataLine.class, format))) {
    line.open(format);
    line.start();
    try (var stream = new AudioInputStream(line)) {
        AudioSystem.write(new AudioInputStream(stream, format, 48_000 * 10), SmaltAudioFormats.FLAC,
                new File("ten-seconds.flac"));
    }
}
```

## Formats

A row works only when the artifact its Notes name is on the class path or module path.

### ImageIO

| Format (ImageIO name) | Decode | Encode | Notes |
|---|:-:|:-:|---|
| WebP (`webp`) | ✅ | ✅ | smalt-image; still and animated |
| APNG (`apng`) | ✅ | ✅ | smalt-image; reads animated PNG only; one image writes a still PNG |
| GIF (`smalt-gif`) | ❌ | ✅ | smalt-image; the JDK reads GIF |
| TIFF (`smalt-tiff`) | ✅ | ✅ | smalt-image; opt-in by name; multi-page |
| BMP (`smalt-bmp`) | ✅ | ✅ | smalt-image; opt-in by name |
| JPEG XL (`jxl`) | ✅ | ✅ | smalt-image; still and animated |
| ICO and CUR (`ico`) | ✅ | ✅ | smalt-image; writes icons, never cursors |
| JPEG (`smalt-jpeg`) | ✅ | ❌ | smalt-image; lossless, arithmetic, 12 and 16-bit; `ImageIO.read` reaches it for those only |
| AVIF (`avif`) | ✅ | ✅ | smalt-video; still and animated |
| HEIC (`heic`, `heif`) | ✅ | ✅ | smalt-mpeg; still and animated |
| JPEG (baseline, extended and progressive 8-bit), still PNG | ➖ | ➖ | JDK plug-ins |

✅ supported · ❌ not supported · ➖ not applicable

Every name also matches in upper case. smalt-image encodes JPEG through its own API, not through ImageIO.

<details>
<summary><b>What the ImageIO reader does</b></summary>

- Detects the format from the content (the first 64 KiB), never from the file name.
- Reads stills deeper than 8 bits as 16-bit images, and also offers 8-bit image types.
- Reads the frames of 10 and 12-bit AVIF and HEIC animations and of 16-bit APNG animations as 16-bit RGBA images; other animations read as 8-bit RGBA.
- Describes the file in stream metadata (`SmaltStreamMetadata`): format, size, still, animation or pages, image count and loop count.
- Honors source region, subsampling, destination offset, image and type, and source and destination bands.
- Supports `readRaster`.
- Reports the tile grid of tiled TIFF images (`isImageTiled`, `getTileWidth`, `getTileHeight`) and reads single tiles with `readTile` and `readTileRaster`.
- Lists thumbnails from HEIF thumbnail items, then from the EXIF JPEG or RGB thumbnail.
- Reports the EXIF orientation in the metadata, but never rotates the pixels.
- Exposes EXIF, ICC, XMP, density, frame delay and loop count through `SmaltImageMetadata`.
- Reports decode failures as an `IIOException` whose cause is the `MediaException`, and an interrupted read as an `InterruptedIOException`, with the thread's interrupt status set: the ImageIO and Java Sound interfaces cannot declare `InterruptedException`.
- TIFF reads old-style JPEG, ThunderScan, BigTIFF, CMYK, YCbCr and float data.
- BMP reads 64-bit, OS/2 Huffman, RLE24, CMYK and OS/2 bitmap arrays (one image index each).

</details>

<details>
<summary><b>What the ImageIO writers do</b></summary>

- Accept images and rasters with 1 to 4 bands; images other than the standard RGB, ARGB and gray types are converted to sRGB first.
- Keep 16 bits for 16-bit sRGB and gray images and for rasters with bands over 8 bits; write other images as 8-bit RGBA.
- Honor source region and subsampling.
- Write sequences as animations for WebP, APNG, GIF, JPEG XL, AVIF and HEIC.
- Write sequences as pages for TIFF and as entries for ICO.
- Take the frame delay from `SmaltImageMetadata` or the JDK GIF `delayTime`, else 100 ms.
- Take the loop count from the stream metadata (`SmaltStreamMetadata`), else from the first frame's metadata or NETSCAPE2.0 block, else loop forever.
- Write the first thumbnail of an image as the JPEG thumbnail of the EXIF block for PNG (`apng`), WebP, JPEG XL, AVIF and HEIC; other thumbnails are dropped with a warning.
- GIF quantizes any image with dithering.
- TIFF writes LZW with the horizontal predictor, gray or RGB, 8 or 16 bit, with or without alpha.
- BMP picks the smallest lossless layout: 1, 4 or 8-bit palette, 24-bit, or 32-bit with alpha.

| Image metadata | Gives |
|---|---|
| `SmaltImageMetadata` | EXIF, ICC, XMP, orientation |
| JDK JPEG metadata | ICC, EXIF, XMP |
| JDK PNG metadata | ICC (`iCCP`), XMP (`iTXt`) |
| Standard tree | Orientation, when not `Normal` |

| `ImageWriteParam` compression | Result |
|---|---|
| `MODE_DEFAULT`, `MODE_COPY_FROM_METADATA` | Encoder defaults |
| `MODE_DISABLED` | Lossless |
| `MODE_EXPLICIT` + `"Lossless"` | Lossless |
| `MODE_EXPLICIT` + `"Lossy"` | Quality `round(q * 100)`, clamped to 1-100 |

</details>

### Java Sound

| Format (file type) | Decode | Encode | Notes |
|---|:-:|:-:|---|
| Ogg Opus (`OGG_OPUS`) | ✅ | ✅ | smalt-audio |
| Ogg (`OGG`) | ✅ | ✅ | smalt-audio; reads any decodable codec, writes Vorbis |
| FLAC (`FLAC`) | ✅ | ✅ | smalt-audio; integer input stays bit-exact |
| MP3 (`MP3`) | ✅ | ✅ | smalt-audio |
| MPEG-4 (`MPEG4`) | ✅ | ✅ | smalt-mpeg writes AAC in M4A; reads any decodable codec in MP4, MOV, 3GP |
| AAC in ADTS (`AAC`) | ✅ | ✅ | smalt-mpeg |
| AMR (`AMR`) | ✅ | ✅ | smalt-mpeg; writes mono AMR-NB or AMR-WB |
| Matroska (`MATROSKA`) | ✅ | ✅ | The track codec's artifact; writes Opus (smalt-audio), else PCM |
| WebM (`WEBM`) | ✅ | ✅ | smalt-audio; writes Opus; read as `MATROSKA` |
| CAF (`CAF`) | ✅ | ✅ | The track codec's artifact; writes ALAC (smalt-audio) for integers up to 24 bits, else PCM |
| RF64 (`RF64`) | ✅ | ✅ | The track codec's artifact; writes PCM; read as `WAVE` |
| AIFF-C (JDK `AIFC`) | ✅ | ✅ | The track codec's artifact; writes PCM |
| MPEG-TS (`MPEG_TS`) | ✅ | ❌ | The track codec's artifact; first audio track only |
| WAVE, AIFF variants (JDK `WAVE`, `AIFF`) | ✅ | ❌ | The track codec's artifact; PCM needs none |

The file types are `SmaltAudioFormats` constants, except the JDK's own `AudioFileFormat.Type` for WAVE, AIFF and AIFF-C.

Smalt reads only the WAVE and AIFF files the JDK declines: RF64, compressed WAVE and AIFF-C other than `NONE` and `ulaw`. The JDK reads the rest, AU files included, and writes WAVE, AIFF and AU; Smalt writes AIFF-C.

`AudioSystem.getAudioInputStream(encoding, stream)` converts compressed audio to PCM and PCM to compressed audio:

| Direction | Target encodings | Notes |
|---|---|---|
| Decode | `PCM_SIGNED`, `PCM_UNSIGNED`, `PCM_FLOAT`, `ULAW`, `ALAW` | Encoding-only targets use a default size |
| Encode | `OPUS`, `VORBIS`, `FLAC`, `MP3`, `AAC`, `AMR_NB`, `AMR_WB` | The stream's bytes form a whole file (Ogg, ADTS, ...) |

<details>
<summary><b>Java Sound in detail</b></summary>

| Encoding-only decode target | Default size |
|---|---|
| `PCM_SIGNED` | 16-bit little-endian |
| `PCM_FLOAT` | 32-bit |
| `PCM_UNSIGNED`, `ULAW`, `ALAW` | 8-bit |

- A full `AudioFormat` target can resample and remix.
- `AudioSystem.write` copies a stream that the conversion provider already encoded byte for byte, without encoding it again.
- PCM tracks in other containers (CAF, RF64) come back as PCM directly, with no conversion step.
- Integer PCM keeps its stored size (64-bit drops to 32, 8-bit unsigned is `PCM_UNSIGNED`); float comes back at 32 bits.
- FLAC writes integer input at its own sample size, G.711 input at 16 bits, and float input at 24 bits.
- AMR writes AMR-WB for input at 16 kHz or more, AMR-NB below, resampled to 16 or 8 kHz.
- CAF, RF64 and the PCM fallback of Matroska keep the input's samples exactly: integers at the smallest of 8, 16, 24 and 32 bits that holds them, floats at 32 or 64 bits, G.711 codes as 16-bit integers of their linear values.
- AIFF-C stores 8-bit input as `raw `, up to 16 bits as `sowt`, up to 24 bits and 32-bit floats as `fl32`, wider input as `fl64`, and G.711 as `sowt`; the floats hold the integers exactly.
- RF64 always has a `ds64` chunk; RF64 and ALAC in CAF written to an `OutputStream` go through a temporary file, since their headers are completed last.
- Encoding names match `Codec` constants (`"OPUS"`, `"AAC"`); map them with `SmaltAudioFormats.encodingOf` and `codecOf`.
- Any codec that [smalt-audio](../audio/README.md#formats) or [smalt-mpeg](../mpeg/README.md#formats) decodes plays through Java Sound.

</details>

### Java Sound capture

With [smalt-capture](../capture/README.md) on the path, `SmaltMixerProvider` adds a mixer (vendor `Smalt`) per microphone, named after it, and per speaker loopback, named after the speaker plus ` (loopback)`, default devices first.

- Each mixer has one kind of line, a `TargetDataLine`; any number of them can record at once.
- Lines record at any whole rate from 1 kHz to 768 kHz and 1 to 32 channels, in 8 to 32-bit integers, 32 or 64-bit floats or G.711; the default is 16-bit PCM at the device's own rate and channels.
- A line keeps only the audio captured while it runs; a full buffer drops its oldest frames.
- The JDK's mixers stay the defaults of `AudioSystem.getTargetDataLine`; pick a Smalt mixer by its info, or set `javax.sound.sampled.TargetDataLine` to `com.github.auties00.smalt.desktop.sound.SmaltMixerProvider#<name>`.
- Loopbacks record on Windows, macOS 14.2 and later, and Linux with a PulseAudio or PipeWire server.

## Known limits

- **No codec artifact, no format.** ImageIO providers deregister, and Java Sound declines the file, when no artifact handles the format.
- **Put the codec artifacts on the path at startup.** ImageIO fixes each provider's format list when it registers the plug-ins.
- **`ImageIO.read` on a TIFF or BMP the JDK's reader accepts** uses only that reader and throws if it fails; ask for
  `SmaltImageIo.TIFF` or `.BMP` by name. Files the JDK declines (BigTIFF, OS/2 bitmap arrays) reach Smalt's reader.
- **Animated JPEG XL reads as 8-bit**, and frames written to an animation must match the first frame's size, except
  GIF frames of the JDK's reader, which are drawn at their positions on the logical screen.
- **Java Sound reads only the first audio track** of a file.
- **AC-3 and E-AC-3** cannot be written through Java Sound, and ALAC only as a CAF file, not as an encoded stream.

<details>
<summary><b>ImageIO limits</b></summary>

- `prepareWriteSequence` throws `UnsupportedOperationException` for BMP.
- An empty sequence throws an `IIOException`.
- Animation frames are written as 8-bit RGBA, and orientation is not recorded for animations.
- Reading frame `i` after a later frame decodes again from the start.
- `getNumImages(true)` on a forward-only input with an unknown frame count throws `IllegalStateException`.
- Animation frames have no thumbnails; HEIF thumbnail items are listed only for single-image AVIF and HEIC.
- `getImageTypes` decodes the still at full size. `getImageMetadata` and `getNumThumbnails` decode a JPEG, JPEG XL,
  AVIF or HEIC still at the smallest size it decodes to, and any other still at full size: none reads the metadata
  without decoding pixels.
- Writers have no tiling and no progressive or interlaced mode: the generic encoder options carry neither. The codec
  APIs (`TiffEncoderOptions`, `PngEncoderOptions`, `JxlEncoderOptions`) and the JDK's PNG and TIFF writers have them.
- Only TIFF images report a tile grid when read; every other image reads as one tile, and a TIFF page always decodes whole.
- Thumbnails are written only into the EXIF block of single images; HEIF thumbnail items are never written.
- Pixel density is written only to TIFF images and pages; a single image of another format drops it with a warning
  to the listeners, and ICO pages and animation frames drop it without one.
- Writers reject rasters with 0 or more than 4 bands, and signed 16-bit samples.
- An APNG whose `acTL` chunk lies past the first 64 KiB (behind large `iCCP`, `eXIf` or text chunks) is taken for a
  still PNG and read by the JDK's PNG reader.
- Subsampled reads of JPEG, JPEG XL, TIFF, AVIF, HEIC, BMP and ICO images decode a reduced picture (DCT scaling, an
  LF image or preview, a stored smaller rendition) and show its pixels, not point samples; other formats give
  exact point samples.

</details>

<details>
<summary><b>Java Sound limits</b></summary>

- An `InputStream` without `markSupported()` is declined.
- An `InputStream`, or a URL other than a file, is read front to back as it decodes: it cannot seek back, and its
  file format has a duration only when the container declares one. A given `InputStream` keeps, under its mark,
  what the reader reads while it opens the file: all of an MP4 whose `moov` box comes last.
- A stream with an ID3v2 tag larger than 64 MiB is declined.
- Decoded streams have a length only when the container declares the sample count (PCM files, a FLAC file decoded
  at its own rate); the others, and encoded streams, have length `NOT_SPECIFIED`, which the JDK's WAVE and AIFF
  writers refuse on an `OutputStream` (a `File` works).
- FLAC from a conversion stream, or written to an `OutputStream`, has no sample count or MD5 in STREAMINFO.
- Encoder delay and padding (gapless info) are recorded only in Ogg, M4A, Matroska, WebM, CAF, and MP3 written to a
  `File`.
- ADTS and AMR files decode to extra samples at the start and end.
- Encoder input needs a positive whole sample rate. A rate the codec cannot code is resampled to 48 kHz, and more
  channels than it codes are mixed to stereo, each on its own: a mono input stays mono.
- `SampledAudio` keeps 24 significant bits for integer samples above 24 bits, and rounds 64-bit float to float.

</details>

## Public classes

You rarely need these: most code calls the JDK APIs directly.

| Class | Use it to |
|---|---|
| `SmaltImageIo` | Name the opt-in formats: `TIFF`, `GIF`, `BMP`, `JPEG` |
| `SmaltImageWriteParam` | Pick `LOSSY` or `LOSSLESS` and a quality |
| `SmaltImageMetadata` | Read orientation, EXIF, ICC, XMP, density, delay, loop count |
| `SmaltStreamMetadata` | Read a file's layout, image count and loop count; set an animation's loop count |
| `BufferedImages` | Convert a `Picture` to `BufferedImage` and back |
| `SmaltAudioFormats` | File types for `AudioSystem.write`; map encodings to `Codec` |
| `SampledAudio` | Convert Java Sound bytes (8-32 bit PCM, float, G.711) to `AudioBuffer` and back |
