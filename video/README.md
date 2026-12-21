# smalt-video

> Pure-Java video codecs: VP9, AV1 and AVIF.

[← Back to Smalt](../README.md) · [Javadoc](https://javadoc.io/doc/com.github.auties00/smalt-video)

## At a glance

- Decode and encode VP9 and AV1; the decoders are bit-exact with libvpx and libaom ([benchmarks](../README.md#performance)).
- Read and write AVIF stills, sequences and gain maps through core's `Images` or `AvifEncoder` and `AvifDecoder`.
- Every codec registers with core's codec registry (`VideoDecoders`, `VideoEncoders`), so `VideoReader`, `VideoWriter` and `Transcoder` use it as soon as the jar is on the path.
- Depends only on [smalt-core](../core/README.md#at-a-glance). For SIMD speed, run with `--add-modules jdk.incubator.vector` (see [JVM flags](../README.md#jvm-flags)).
- VP8 is in [smalt-image](../image/README.md#video-codecs); H.264, HEVC and HEIC are in [smalt-mpeg](../mpeg/README.md#video).

## Install

```xml
<dependency>
    <groupId>com.github.auties00</groupId>
    <artifactId>smalt-video</artifactId>
</dependency>
```

The version comes from the BOM: see [Install](../README.md#install) for the BOM import and Gradle.

## Examples

PNG input needs [smalt-image](../image/README.md#at-a-glance), and H.264 input such as a typical `.mp4` needs [smalt-mpeg](../mpeg/README.md#at-a-glance).

### Convert a photo to AVIF

`AvifEncoderOptions` has presets for lossy, lossless, web, distribution and archive files.

```java
var picture = Images.decode(Path.of("photo.png")).picture();
byte[] avif = AvifEncoder.encode(picture, AvifEncoderOptions.lossy(60));
Files.write(Path.of("photo.avif"), avif);
```

### Encode a video to AV1 in WebM

`VideoWriter` finds the AV1 encoder through the registry and writes the video track only; use `Transcoder` to keep the audio.

```java
try (var source = MediaSource.of(Path.of("talk.mp4"));
     var sink = MediaSink.of(Path.of("talk.webm"));
     var reader = VideoReader.open(source);
     var writer = VideoWriter.open(sink, OutputContainer.WEBM, VideoWriterOptions.builder()
             .codec(Codec.AV1)
             .size(reader.track().width(), reader.track().height())
             .frameRate(reader.track().frameRate().orElse(VideoWriterOptions.DEFAULT_FRAME_RATE))
             .build())) {
    for (var frame = reader.read(); frame != null; frame = reader.read()) {
        writer.write(frame.picture());
    }
    writer.finish();
    sink.finish();
}
```

### Decode 10-bit video at full depth

Decoders round to 8 bits by default; `highBitDepth` keeps 10 and 12-bit samples.

```java
var options = VideoDecoderOptions.builder().highBitDepth(true).build();
try (var source = MediaSource.of(Path.of("hdr.mkv"));
     var reader = VideoReader.open(source, options)) {
    for (var frame = reader.read(); frame != null; frame = reader.read()) {
        var picture = frame.picture(); // a Yuv16Picture for 10 and 12-bit Y'CbCr streams
        System.out.println(picture.bitDepth() + "-bit " + picture.width() + "x" + picture.height());
    }
}
```

## Formats

### Video codecs

| Codec | Decode | Encode | Notes |
|---|:-:|:-:|---|
| VP9 | ✅ | ✅ | Profiles 0-3, 8-12 bit; alpha in WebM; bit-exact with libvpx |
| AV1 | ✅ | ✅ | Main, High, Professional; 8-12 bit; bit-exact with libaom |

✅ supported · ❌ not supported · ➖ not applicable

### AVIF

| Feature | Decode | Encode | Notes |
|---|:-:|:-:|---|
| Still images | ✅ | ✅ | 8-12 bit, grids, alpha, HDR metadata |
| 16-bit images (AVIF 1.2 `sato`) | ✅ | ✅ | Encoded as two images and a sample transform |
| Low-overhead files (`mif3`, `mini`) | ✅ | ✅ | `AvifEncoderOptions.lowOverhead` |
| Sequences (`avis`) | ✅ | ✅ | Color and alpha tracks |
| Gain maps (ISO 21496-1) | ✅ | ✅ | `decodeGainMap`, `encode(picture, gainMap, ...)` |
| Collections and auxiliary images | ✅ | ✅ | `openPages`, `auxiliaryImages`; `encode(List, ...)`, `openPageWriter`, `AvifAuxiliaryPicture` |
| Layered images and thumbnails | ✅ | ✅ | `a1op`/`lsel`; `thmb` under the reduced-size hint; `AvifEncoderOptions.layers`, `thumbnails` |

smalt-mpeg's HEIC decoder uses this AVIF decoder for the AV1 items inside HEIC files.

### Default settings of VideoWriter and Transcoder

The registry picks fixed settings per codec; call the encoder classes for the rest. The generic `chromaFormat`, `quality` (0 to 100), `profile` and `alpha` of `VideoEncoderOptions` choose among them:

| Codec | What the registry encodes | Chroma formats | Quality | Profiles | Alpha |
|---|---|---|---|---|---|
| VP9 | 4:2:0, good quality, `Vp9EncoderSpeed.SPEED_4` | 4:2:0, 4:2:2, 4:4:0, 4:4:4 | constant quality level | from format and depth | second stream |
| AV1 | 4:2:0, good quality, `Av1EncoderSpeed.FAST` | monochrome, 4:2:0, 4:2:2, 4:4:4 | quantizer level | from format and depth | no |

- `SPEED_4` and `FAST` match libvpx `cpu-used` 4 and libaom `cpu-used` 6.
- A quality replaces the bitrate and excludes `realtime(true)`.
- With `realtime(true)` in `VideoWriterOptions` or `VideoEncoderOptions`, VP9 and AV1 switch to their one-pass real-time engines.

<details>
<summary><b>VP9 and AV1 in detail</b></summary>

- **VP9 decode:** profiles 0-3, 8/10/12-bit, 4:2:0, 4:2:2, 4:4:0 and 4:4:4; bit-exact on the libvpx test vectors.
- **VP9 alpha:** `VideoReader` pairs the WebM alpha stream with the color frames; `Vp9Decoder` alone does not.
- **VP9 encode usages:** `REALTIME` (speeds 5-9, CBR), `GOOD_QUALITY` (speeds 0-4) and `BEST_QUALITY`; good and best quality also code one-pass CBR frame by frame, with AQ, frame dropping and temporal layers.
- **VP9 good quality:** 25-frame lookahead, hidden alternate reference frames, VBR, CQ or constant quality.
- **VP9 extras:** two-pass with `Vp9FirstPass`, up to 3 temporal layers (CBR), up to 3 spatial layers in real time (SVC superframes, inter-layer prediction), tile columns and rows, error resilience in every usage, `Vp9Encoder.reconfigure`.
- **VP9 encode alpha:** `Vp9EncoderOptions.Builder.alpha(true)` writes a second 8-bit 4:2:0 VP9 stream with aligned key frames.
- **AV1 decode:** every coding tool, including intra block copy, palette, warped motion, superres and film grain.
- **AV1 decode extras:** scalable operating points, `Av1DecoderOptions.Builder.allLayers`, Annex B (length-prefixed OBU streams), large-scale tile via `Av1Decoder.setAnchorFrames`.
- **AV1 decode metadata:** `Av1Decoder.frameInfo()` gives each frame's temporal and spatial id, render size, ITU-T T.35 and timecode metadata OBUs and film grain parameters; T.35 ATSC captions become `FrameSideData.closedCaptions`, and with `allLayers` each frame names its spatial layer in `FrameSideData.layer`. `Av1DecoderOptions.Builder.applyFilmGrain(false)` outputs frames without grain, the parameters still exported.
- **AV1 conformance:** bit-exact on the libaom vectors and the Argon conformance suite.
- **AV1 encode usages:** `REALTIME`, `GOOD_QUALITY` (35-frame lookahead) and `ALL_INTRA` (`forIntraOnly`).
- **AV1 encode formats:** every usage codes 8/10/12-bit 4:2:0, 4:2:2, 4:4:4 and monochrome.
- **AV1 film grain:** pass an `Av1FilmGrainTable` (libaom text format) or let `Av1EncoderOptions.Builder.denoise(1..50)` estimate it.
- **AV1 extras:** two-pass with `Av1FirstPass`, screen content, superres (9-16), up to 3 temporal layers in real time, `Av1Encoder.reconfigure(w, h)`, timing info.
- **AV1 screen content:** palettes, and intra block copy in the key frames of `ALL_INTRA` and `GOOD_QUALITY` (hash search of repeated 8x8 blocks, DCT or identity residual); a key frame none of whose blocks copies keeps its in-loop filters.
- **AV1 Annex B:** `Av1EncoderOptions.Builder.annexB(true)` writes every usage's packets as length-delimited temporal units (raw `.obu` streams, as `aomenc --annexb=1`).
- **AV1 large-scale tile:** `Av1LargeScaleTileEncoder` codes light fields (spec Annex D): anchor key frames, then tile lists whose tiles are camera views coded from an anchor, for `Av1Decoder.setAnchorFrames`.
- **AV1 scalability:** up to 3 spatial layers (each halving the size of the one above, one frame per layer in every packet, inter-layer prediction) combined with the temporal layers in real time, with an operating point per layer subset; switch frames (`SWITCH_FRAME`) every `switchFrameInterval` pictures in real time, for switching between streams of the same sequence header.
- **AV1 tiles:** `tileColumnsLog2` and `tileRowsLog2` (uniform tiles) in every usage; the stream does not depend on the thread count.
- **AV1 metadata OBUs:** the content light level and mastering display of `Av1EncoderOptions.color()` on key frames, and the frames' closed captions (`FrameSideData.closedCaptions`) as ITU-T T.35 ATSC A/53 caption data.

</details>

<details>
<summary><b>AVIF in detail</b></summary>

- **Decode:** `av01` or `grid` primary items, derived `iden`, `iovl` and AVIF 1.2 `sato` items.
- **Decode depth:** 8-bit by default; `highBitDepth` keeps 10 and 12-bit samples, and `sato` items give up to 16 bits.
- **Decode regions:** with a region, a grid image decodes only the grid images the region covers.
- **Decode alpha:** per item, grid or tile; premultiplied alpha comes back straight.
- **Decode metadata:** `clap` applied, `irot`/`imir` reported as orientation, `nclx`, ICC, `clli`, `mdcv`, EXIF, XMP.
- **Encode quality:** 0-100 on the libavif scale (100 is lossless), speed 0-10; default quality 60, speed 6.
- **Encode presets:** `AvifEncoderOptions.forWeb()` (60, speed 8), `forDistribution()` (70, speed 4), `forArchive()` (90, 4:4:4 10-bit).
- **Encode formats:** 8/10/12-bit, 4:2:0, 4:2:2, 4:4:4 and monochrome; alpha lossless by default.
- **Encode 16-bit:** `bitDepth(16)` codes two images (8+8 or 12+4 bits lossless, or 12+8 overlapping bits) and a `sato` item, libavif's recipes; readers without AVIF 1.2 show the most significant bits.
- **Encode collections:** `encode(List, options)` and `openPageWriter` write one master image per picture; `encode(picture, auxiliaryImages, options)` adds depth maps and other `auxl` images.
- **Encode thumbnails and layers:** `thumbnails(sizes...)` adds `thmb` items; `layers(2..3)` codes the color image as AV1 spatial layers with an `a1lx` property.
- **Low-overhead format:** `lowOverhead(true)` writes a `mif3` file with a `mini` box when the image fits it, a regular file otherwise.
- **Encode large images:** split into a grid automatically above 8192 samples per side.
- **Sequences:** `openAnimation` reads, `openAnimationWriter` writes; lossy color of 8, 10 or 12 bits, in 4:2:0, 4:2:2, 4:4:4 or monochrome and outside the YCgCo-R matrices, uses inter frames.
- **Gain maps:** written as a hidden item plus a `tmap` item; decoding renders libavif's gain-map files within one code value of libavif 1.3.0.

</details>

## Known limits

- The registry (`VideoEncoders`) codes VP9 and AV1 at 4:2:0 unless the options name another chroma format, and a bit depth above 12 at 12 bits, the deepest either codes.
- VP9 and AV1 good-quality encoders hold frames back for lookahead: call `finish`, then `poll` until `null`, to get the last packets.
- The AV1 encoder cannot code 4:4:0 (AV1 has no 4:4:0).
- An AVIF file with HEVC, AVC or JPEG items needs [smalt-mpeg](../mpeg/README.md#at-a-glance) to decode them; without it, an alpha auxiliary image coded so is left out and the image decodes opaque.

<details>
<summary><b>VP9</b></summary>

- Real-time mode is CBR only, at `SPEED_5` or faster, with no first-pass stats.
- Real-time mode has no screen-content tuning, dynamic resize, denoiser or ML partitioning.
- Spatial layers need 8-bit 4:2:0, a width and height divisible by 2^(layers-1), no temporal layers and no alpha; upper layers predict from the layer below at a zero motion vector only.
- Good and best quality take AQ (adaptive quantization), frame dropping and temporal layers only at CBR, which codes without lookahead, alternate references or recode loop.
- Good quality uses one layer of alternate references and skips libvpx's neural-network partition pruning.
- 10 and 12-bit encodes take their decisions on the 8-bit rounding of the samples.

</details>

<details>
<summary><b>AV1</b></summary>

- Inter frames and real-time frames search luma palettes only; the still encoder also searches chroma.
- Intra block copy is searched in the still encoder's key frames only (not real-time key frames), at speeds that search palettes, for blocks of at least 8x8 inside the picture; such frames search their superblock rows in order rather than in a wavefront.
- `Av1LargeScaleTileEncoder` needs a constant quality and tiles of one size (the 8-aligned width and height a whole number of tiles), writes low-overhead packets, and takes at most 128 anchor frames and 512 tiles per tile list, each tile at most 65536 bytes.
- `Av1ScreenContent.DETECT` codes no frame with screen tools in real time or at `FASTER`/`FASTEST` intra speeds.
- Super-resolution uses one fixed denominator; good quality leaves key frames at full width, and `ALL_INTRA` does not support it.
- Real-time cannot take a constant quality, and `ALL_INTRA` requires one.
- First-pass stats need `GOOD_QUALITY`; timing info and superres need `REALTIME` or `GOOD_QUALITY`.
- Spatial layers and switch frames need `REALTIME`; spatial layers cannot be combined with timing info or superres, and a size change restarts a spatial stream with a key frame.
- The decoder model (`Av1TimingInfo.DECODER_MODEL`) needs a bitrate: `build()` refuses it with a constant quality, which does not bound the bitrate of the level the stream signals.
- `reconfigure(w, h)` forces a key frame when a reference is over 2x or under 1/16 of the new size.
- `maxFrameDelay` above 1 returns frames up to that many packets minus one later; it has no effect with one thread.
- Large-scale tile: tile lists decode without CDF (entropy context) adaptation, and `setAnchorFrames` takes at most 128 anchor frames.
- The good-quality encoder searches fewer tools than libaom: no AB or 4-way partitions, wedge or difference-weighted compound, inter-intra, OBMC or global motion, it measures only the few best single-reference modes by their coded cost, has no per-superblock quantizer offsets or loop restoration search on inter frames, and leaves angle deltas, filter intra, CfL and 4x4 blocks out of the intra search of inter frames; real-time coding has no high-precision motion vectors. Its bitrate control derives the quantizers of a frame group from one leaf quantizer, so a group whose alternate reference lands much finer than the earlier ones can overshoot the bitrate.

</details>

<details>
<summary><b>AVIF</b></summary>

- The encoder has no 4:4:0; automatic chroma codes 4:4:0 input as 4:4:4.
- More than 256 grid images per side, or a file over 2 GiB, throws `MediaException.CapacityExceeded`: the file is built in memory, also when it is written to a `MediaSink`.
- Sequence alpha frames are always key frames.
- The decoder ignores EXIF orientation and reports `irot`/`imir` without applying them.
- An unknown essential property throws `Unsupported`; sequences ignore the reduced-size hint.
- Layered images use spatial layers (each half the size of the next), are lossy, at most 8192 samples per side and have a single-layer alpha; a 16-bit image cannot be layered or carry a gain map.
- The low-overhead writer does not write gain maps, grids, 16-bit or layered images, thumbnails, auxiliary images, several pages, a side over 32768, EXIF data that does not start with its TIFF header, or a monochrome image whose matrix is set; such files get a regular `meta` box.

</details>

## API map

Add `requires com.github.auties00.smalt.video;` (it brings in core transitively). Packages are under `com.github.auties00`.

| Codec | Package | Classes |
|---|---|---|
| VP9 | `smalt.video.vp9` | `Vp9Decoder`, `Vp9Encoder`, `Vp9EncoderOptions`, `Vp9FirstPass` |
| AV1 | `smalt.video.av1` | `Av1Decoder`, `Av1DecoderOptions`, `Av1FrameInfo`, `Av1Encoder`, `Av1EncoderOptions`, `Av1FirstPass`, `Av1LargeScaleTileEncoder` |
| AVIF | `smalt.image.avif` | `AvifDecoder`, `AvifEncoder`, `AvifEncoderOptions` |

Core's `VideoDecoderOptions` and `VideoEncoderOptions`, and most codec option classes, take `threads`: 0 (the default) uses the shared pool, 1 the calling thread.

## Licensing

The codecs port code from reference implementations under permissive licenses:

| Codec | Ported from | License |
|---|---|---|
| VP9 | libvpx 1.15.1 and 1.17.0 | BSD 3-Clause |
| AV1 | dav1d, libaom 3.12.1 and 3.13.1 | BSD 2-Clause |
| AVIF | libavif | BSD 2-Clause |
