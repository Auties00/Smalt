# smalt-mpeg

> Smalt's codecs for patent-licensed standards (H.264, HEVC, HEIC, AAC, AMR, AC-3 and E-AC-3), in one artifact so you can leave them out.

[← Back to Smalt](../README.md) · [Javadoc](https://javadoc.io/doc/com.github.auties00/smalt-mpeg)

## At a glance

- **No setup:** add the jar and `Images`, `VideoReader`, `AudioReader`, `VideoWriter`, `AudioWriter` and `Transcoder` use these codecs.
- **Video:** H.264 and HEVC decode and encode.
- **Images:** HEIC decodes and encodes, through `Images` or its own classes.
- **Audio:** AAC (LC, HE-AAC v1/v2, USAC), AMR, AC-3 and E-AC-3 decode and encode.
- **Kept apart on purpose:** leave this artifact out and none of these codecs ships with your app. See [Patents](#patents).
- Depends only on [smalt-core](../core/README.md#at-a-glance).
- Faster with the optional Vector API flag: see [JVM flags](../README.md#jvm-flags).

## Install

```xml
<dependency>
    <groupId>com.github.auties00</groupId>
    <artifactId>smalt-mpeg</artifactId>
</dependency>
```

The version comes from the BOM: see [Install](../README.md#install) for the BOM import and Gradle.

## Examples

### Read a HEIC photo

With this jar present, core's `Images` reads HEIC; you apply the orientation yourself. A gain map is the extra layer that turns the SDR photo into its HDR version.

```java
var photo = Images.decode(Path.of("photo.heic"));
var upright = ImageOps.orient(photo.picture(), photo.orientation());
try (var source = MediaSource.of(Path.of("photo.heic"))) {
    Optional<GainMap> gainMap = HeicDecoder.decodeGainMap(source);
}
```

### Save a picture as HEIC

`HeicEncoder` takes any `Picture`; reading the PNG here needs [smalt-image](../image/README.md#formats).

```java
var picture = Images.decode(Path.of("photo.png")).picture();
Files.write(Path.of("photo.heic"), HeicEncoder.encode(picture, HeicEncoderOptions.ofQuality(60)));
Files.write(Path.of("exact.heic"), HeicEncoder.encode(picture, HeicEncoderOptions.forLossless()));
```

### Decode an AAC song

`AudioReader` finds the AAC decoder in this jar.

```java
try (var source = MediaSource.of(Path.of("song.m4a"));
     var reader = AudioReader.open(source)) {
    for (var block = reader.read(); block != null; block = reader.read()) {
        System.out.println(block.frames());
    }
}
```

### Decode HEVC at 10 bits

Without `highBitDepth`, the decoder rounds deeper streams to 8 bits. For per-track control, build an `HevcDecoder` from the track instead.

```java
var options = VideoDecoderOptions.builder().highBitDepth(true).build();
try (var source = MediaSource.of(Path.of("hdr.mkv"));
     var reader = VideoReader.open(source, options)) {
    for (var frame = reader.read(); frame != null; frame = reader.read()) {
        System.out.println(frame.pts() + " " + frame.picture().bitDepth());
    }
}
```

### Transcode a video to HEVC

`Transcoder` encodes with this jar's HEVC and AAC encoders; add smalt-video if the input is VP9 or AV1.

```java
var options = TranscodeOptions.of(OutputContainer.MP4).toBuilder()
        .video(VideoTranscodeOptions.encode(Codec.HEVC))
        .audio(AudioTranscodeOptions.encode(Codec.AAC))
        .build();
Transcoder.transcode(Path.of("talk.mkv"), Path.of("talk.mp4"), options);
```

### Encode H.264 for a video call

The real-time preset sends every frame at once at a constant bitrate. You can change the bitrate or ask for a key frame mid-stream; reading the PNG needs [smalt-image](../image/README.md#formats).

```java
var picture = Images.decode(Path.of("webcam.png")).picture();
var options = H264EncoderOptions.forRealtime().toBuilder().bitrate(1_200_000).build();
try (var encoder = new H264Encoder(picture.width(), picture.height(), options)) {
    // 90 kHz clock: 3000 ticks is one frame at 30 fps
    encoder.encode(new VideoFrame(picture, 0, 3000, true));
    System.out.println(encoder.poll().size());
    encoder.setTargetBitrate(800_000);
    encoder.requestKeyframe();
    encoder.encode(new VideoFrame(picture, 3000, 3000, false));
    System.out.println(encoder.poll().size());
}
```

### Encode a 7.1 mix to E-AC-3

`AudioWriter` picks the E-AC-3 encoder, which stores the channels beyond 5.1 in linked extra streams.

```java
var input = AudioReaderOptions.of(48_000, ChannelLayout.SURROUND_7_1);
var options = AudioWriterOptions.builder()
        .codec(Codec.EAC3).sampleRate(48_000).layout(ChannelLayout.SURROUND_7_1).bitrate(768_000)
        .build();
try (var source = MediaSource.of(Path.of("mix.wav"));
     var sink = MediaSink.of(Path.of("mix.ec3"));
     var reader = AudioReader.open(source, input);
     var writer = AudioWriter.open(sink, OutputContainer.EAC3, options)) {
    for (var block = reader.read(); block != null; block = reader.read()) {
        writer.write(block);
    }
    writer.finish();
    sink.finish();
}
```

## Formats

### Video

| Format | Decode | Encode | Notes |
|---|:-:|:-:|---|
| H.264 / AVC | ✅ | ✅ | Every profile up to High 4:4:4; the base layer or view of SVC, MVC and 3D-AVC streams decodes |
| HEVC / H.265 | ✅ | ✅ | Main, 4:4:4 (RExt), MV-HEVC and auxiliary layers; the base layer of SHVC and 3D-HEVC streams decodes; 8 to 12-bit encode |

✅ supported · ❌ not supported · ➖ not applicable

### Images

| Format | Decode | Encode | Notes |
|---|:-:|:-:|---|
| HEIC / HEIF | ✅ | ✅ | Grids, alpha, gain maps, sequences; decode up to 16 bit, encode 8 to 12 bit with HEVC or AVC |

- It registers with `Images` as `ImageFormat.HEIC`.
- With [smalt-desktop](../desktop/README.md#at-a-glance), `ImageIO` reads and writes it too.
- The HEIC decoder also serves the HEIF decoders of other artifacts (such as AVIF files with HEVC items) when this jar is present.

### Audio

| Format | Decode | Encode | Notes |
|---|:-:|:-:|---|
| AAC-LC | ✅ | ✅ | Up to 22.2 channels; CBR or VBR encode |
| HE-AAC v1 and v2 | ✅ | ✅ | SBR and parametric stereo |
| USAC (MPEG-D, xHE-AAC) | ✅ | ✅ | eSBR, MPEG Surround 2-1-2, MPEG-D DRC decode; frequency domain encode with noise filling |
| AC-3 | ✅ | ✅ | 32-640 kbit/s encode |
| E-AC-3 | ✅ | ✅ | 7.1 and up via dependent substreams |
| AMR-NB and AMR-WB | ✅ | ✅ | Bit-exact with the 3GPP reference |

<details>
<summary><b>Codec classes</b></summary>

| Format | Decoder | Encoder |
|---|---|---|
| H.264 | `H264Decoder` | `H264Encoder` |
| HEVC | `HevcDecoder` | `HevcEncoder` |
| HEIC | `HeicDecoder` | `HeicEncoder` |
| AAC, USAC | `AacDecoder` | `AacEncoder` |
| AMR | `AmrDecoder` | `AmrEncoder` |
| AC-3, E-AC-3 | `Ac3Decoder` | `Ac3Encoder`, `Eac3Encoder`, `Eac3MultiProgramEncoder` |

</details>

<details>
<summary><b>H.264 in detail</b></summary>

**Decode**

- Baseline (with FMO and ASO), Extended (SP/SI, data partitioning), Main, High, High 10, High 4:2:2, High 4:4:4 Predictive and the Intra profiles.
- 4:0:0 to 4:4:4, 8 to 14 bit, separate color planes, lossless macroblocks, CABAC and CAVLC.
- Field pictures and MBAFF; output matches the normative decoding process.
- Scalable (SVC), multiview (MVC, MFC, MVCD) and 3D-AVC streams decode to their base layer or base view: the NAL
  units of the other layers and views are skipped.
- Alpha auxiliary pictures, film grain, and frame-parallel threads.
- Frame side data from SEI: frame packing, display orientation, captions, ambient viewing environment, content colour
  volume, sample aspect ratio and 360-degree (omnidirectional) video messages, HDR10+ (SMPTE ST 2094-40), active
  format description and bar data, pan-scan rectangles, and the time codes of picture timing messages.
- `VideoFrame.damaged()` marks damaged frames, a decoder with `H264DecoderOptions.tolerant()` reports corrupt data in no other way, `decodeIncomplete` takes what arrived of a packet with lost parts, and `keyframeNeeded()` tells you when to ask for a key frame.
- `forRealtime()` outputs each frame before the decode call returns.
- `H264StreamInfo.probe` reads profile, level, size, depth and color from `avcC` or Annex B bytes.

**Encode**

- Constrained Baseline, Extended, Main, High, High 10, High 4:2:2, High 4:4:4 Predictive, and the Intra profiles
  (High 10 Intra, High 4:2:2 Intra, High 4:4:4 Intra, CAVLC 4:4:4 Intra) that code IDR pictures only.
- 4:0:0 to 4:4:4, 8 to 14 bit; lossless in High 4:4:4 Predictive, High 4:4:4 Intra and CAVLC 4:4:4 Intra.
- Progressive, field pictures or MBAFF; CABAC or CAVLC, CAVLC with B-frames and the 8x8 transform too.
- Up to 8 B-frames, with a B pyramid for 8-bit 4:2:0 progressive streams; lookahead and macroblock tree for every
  lossy stream.
- B macroblocks: direct (spatial or temporal), skip, 16x16, and at `SLOW` 16x8, 8x16 and 8x8 partitions.
- Weighted prediction: explicit weights in P pictures (fades), implicit weights in B pictures.
- Scaling matrices (`H264ScalingMatrices`): the default ones or custom 4x4 and 8x8 matrices.
- Constant quality, average or constant bitrate, two-pass, and HRD signaling.
- Slices, a maximum slice size, intra refresh and 1-4 temporal layers.
- Presets `forFile()` and `forRealtime()`; output is the same for any thread count.

</details>

<details>
<summary><b>HEVC in detail</b></summary>

**HEVC decode**

- Main, Main 10, Main Still Picture and every RExt profile: 4:0:0 to 4:4:4, 8 to 16 bit.
- MV-HEVC (Apple spatial video included), plus alpha and depth auxiliary layers (Apple HEVC with alpha included).
- Scalable (SHVC) and 3D-HEVC streams decode to their base layer: asking for an output layer set with their
  enhancement, depth or 3D layers throws `Unsupported` once (`hevc scalable layers` or `hevc 3D layers`), then the base
  layer goes on decoding.
- Dolby Vision streams decode as their base layer, each frame carrying its reference processing unit (RPU) in its
  side data.
- Film grain, decoded picture hash checks, and threads across pictures, rows and planes.
- Frame side data from SEI: frame packing, display orientation, captions, ambient viewing environment, content colour
  volume, sample aspect ratio and 360-degree (omnidirectional) video messages, HDR10+ (SMPTE ST 2094-40), active
  format description and bar data, pan-scan rectangles and time codes.

**HEVC encode**

- Main, Main 10, Main Still Picture, Main 10 Still Picture, Main 4:2:2 10, Main 4:4:4, Main 4:4:4 10, Main 4:4:4 Still
  Picture, Main 12, Main 4:2:2 12, Main 4:4:4 12, Monochrome, Monochrome 10 and Monochrome 12.
- Monochrome (4:0:0), 4:2:0, 4:2:2 or 4:4:4 at 8 to 12 bit; lossless in any profile.
- Interlaced input coded as a field sequence, each field a picture with its picture timing SEI.
- Up to 7 B-frames in a pyramid, SAO, deblocking and wavefront threads.
- Asymmetric motion partitions, default or custom scaling lists and explicit weighted prediction (fades).
- Slices of whole rows or tiles, and uniform tiles coded on threads of their own.
- Temporal layers (up to 4) whose lower layers form decodable sub-bitstreams.
- Periodic intra refresh with recovery point SEI, instead of IDR pictures.
- Constant quality, average or constant bitrate, two-pass average bitrate (`HevcFirstPass`); HRD signalling
  (buffering period and picture timing SEI, CBR filler data); HDR mastering and light-level SEI.
- Frame side data to SEI: closed captions (ATSC A/53), frame packing arrangement, display orientation, HDR10+, active
  format description, bar data and time codes; the Dolby Vision RPU as the access unit's last NAL unit (profile 8).
- Presets `forFile()`, `forRealtime()` and `forStillPicture()`; same stream for any thread count.

</details>

<details>
<summary><b>HEIC in detail</b></summary>

**HEIC decode**

- HEVC, H.264 and layered HEVC items; JPEG and AV1 items with the artifact that decodes them.
- Grids, overlays, alpha, clean aperture, ICC and HDR metadata, EXIF and XMP.
- 10-bit 4:2:2 `.hif` files, region decode, and thumbnails through the reduced-size hint.
- Gain maps (ISO and Apple), stereo views, auxiliary images, image sequences (HEVC or H.264 tracks), and collections as pages.

**HEIC encode**

- HEVC (`hvc1`) or H.264 (`avc1`, the `avci` brand) items; quality 0-100 and 4 speeds.
- 8, 10 or 12 bit, monochrome, 4:2:0, 4:2:2 or 4:4:4, lossy or lossless, in the matching HEVC or H.264 profile.
- Lossless keeps RGB as 4:4:4, or the source's chroma format for YCbCr pictures.
- Alpha, ICC, EXIF, XMP, orientation and HDR metadata.
- Thumbnails (`thumbnails`), auxiliary images such as depth maps (`HeicAuxiliaryPicture`), and ISO 21496-1 gain maps
  as a `tmap` item in an alternatives group.
- Pictures past the HEVC level 5.1 limit are split into a grid of 512 px tiles.
- Animations through `HeicEncoder.openAnimationWriter`, with a loop count.

</details>

<details>
<summary><b>Audio in detail</b></summary>

**AAC**

- Decode: 960 and 1024-sample frames, 7.35-96 kHz, channel configurations 1-7 and 11-14, and program config elements.
- Decode: USAC frequency and linear-prediction domains, eSBR, MPEG Surround 2-1-2 and MPEG-D loudness control.
- Decode: dynamic range control (light or heavy) and loudness normalization to a target level.
- Decode: MPEG-D DRC of the `uniDrc()` payloads of AAC fill elements (DRC sets, loudness normalization, limiter).
- Decode: stereo or mono downmix from ETSI TS 101 154 levels (Amd. 4 extension), the PCE matrix mixdown or defaults.
- Encode: LC, HE-AAC, HE-AAC v2 and USAC; CBR or VBR; layouts up to 22.2 and 7.1.4.
- Encode (USAC): the frequency domain coder with arithmetic coded spectra, an independent frame each second, and noise filling on request (`noiseSubstitution`).
- Encode: perceptual noise substitution and intensity stereo on request (`noiseSubstitution`, `intensityStereo`).
- Encode: three ways to signal SBR (implicit, backward compatible, hierarchical).
- Encode (LC, HE): program loudness (`dynamic_range_info` and MPEG-D `loudnessInfoSet`), DRC profiles, downmix levels.

**AC-3 and E-AC-3**

- AC-3 decode: every channel mode, coupling, downmix to Lo/Ro, Lt/Rt or mono, dialogue normalization.
- AC-3 and E-AC-3 decode: the stream metadata of every frame (`Ac3Decoder.metadata()`: service type, mix levels, Annex D and E-AC-3 mixing and informational metadata, program scale factors), optionally applied E-AC-3 program scale factors, and karaoke reproduction (A/52 Annex C, karaoke-aware and karaoke-capable with vocal selection).
- AC-3 encode: 32, 44.1 and 48 kHz, mono to 3/2 with LFE, Annex D metadata, Dolby-named DRC profiles.
- E-AC-3 decode: dependent substreams (7.1 and up), program select, spectral extension, enhanced coupling, AHT.
- E-AC-3 decode: Dolby Atmos object audio (joint object coding, ETSI TS 103 420): the bed, the object essences with their metadata, or the objects rendered onto any BS.2051 layout (7.1.4 by default) with the ITU-R BS.2127 renderer.
- E-AC-3 encode: mono to 5.1 in one substream; 7.1 and 5.1.2 add a dependent substream.
- E-AC-3 encode: layouts with more extra channels, such as 7.1.4, use several dependent substreams.
- E-AC-3 encode: several programs in one stream as independent substreams 0 to 7 (`Eac3MultiProgramEncoder`), such as a main program and an associated commentary.
**AMR**

- AMR-NB: 8 modes, 4.75-12.2 kbit/s; AMR-WB: 9 modes, 6.6-23.85 kbit/s; DTX and concealment.
- AMR encode with DTX; AMR-NB offers VAD option 1 or 2.

</details>

## Known limits

- The HEVC encoder writes 8 to 12 bit.
- E-AC-3 Atmos objects render with ITU-R BS.2127 (the EBU ADM Renderer's allocentric panner), not Dolby's renderer, whose behaviour is not public: a rendering differs from Dolby's, and intermediate spatial format objects are refused.

<details>
<summary><b>H.264</b></summary>

- CABAC slice data partitioning throws `MediaException.Unsupported`: data partitioning exists only in the Extended profile, which allows CAVLC only, so such a stream belongs to no profile.
- Deeper than 8-bit output is rounded to 8 bit unless `highBitDepth` is set.
- Film grain matches SMPTE RDD 5 exactly only for 8-bit 4:2:0. Film grain messages of the autoregressive model, with multiplicative blending, or with a colour description of their own that differs from the stream's are not rendered.
- A stream that starts on a non-IDR picture decodes from the first I picture or recovery point; the recovery point's `recovery_frame_cnt` is not used, so the pictures of a gradual intra refresh are output before it completes, and only those that reference a missing picture are marked damaged.
- Encoder: lossless needs a 4:4:4 profile; separate planes and the identity matrix need 4:4:4.
- Encoder: Extended streams use no slice data partitioning and no SP or SI slices; no stream uses FMO or ASO.
- Encoder: no B-frames with Constrained Baseline, real-time mode, intra refresh or temporal layers.
- Encoder: streams other than 8-bit 4:2:0 progressive lossy get no B pyramid, no weighted prediction and no temporal
  direct prediction, and their macroblocks use 16x16 partitions in B pictures and one partition in P pictures.
- Encoder: B sub-macroblocks are 8x8 (no 8x4, 4x8 or 4x4 B partitions).
- Encoder: interlaced coding needs a level from 2.1 to 4.1.
- Dolby Vision profile 9 (H.264) RPUs are not reported: Dolby does not publish how an H.264 stream carries them (only the HEVC carriage, NAL unit type 62, is known), and the decoder ignores the NAL unit types H.264 leaves unspecified.
- Encoder: time codes and pan-scan rectangles of frames are not written (picture timing carries no clock timestamps).

</details>

<details>
<summary><b>HEVC</b></summary>

- HEVC with an external base layer (one carried outside the stream, such as an AVC base) throws `Unsupported`; a layered
  HEIC item that references one shows the file's base item instead.
- SHVC enhancement layers and 3D-HEVC depth and 3D layers are not decoded: selecting an output layer set that needs them
  (the default is the base layer) makes one poll throw `Unsupported`; the polls after it return the base layer's frames.
- HEVC streams that enable the screen content coding tools (SCC) throw `Unsupported`.
- `HevcDecoder` throws `Unsupported` for non-backward-compatible Dolby Vision (profile 5) unless `dolbyVisionBaseLayer` is set, which outputs the base layer as it is; `VideoDecoders` reconstructs profile 5 with its RPUs.
- A stream that starts at a recovery point outputs nothing before it.
- HEVC encoder: pan-scan rectangles of frames are not written.
- HEVC encoder: no 16 bit (Monochrome 16), PCM or long-term references.
- HEVC encoder: no transform skip or RDOQ; adaptive quantization (`adaptiveQuantizationStrength`) is off by default, takes one quantizer per coding tree unit, and is not offered by the HEIC encoder.
- HEVC encoder: no B-frames in real-time mode, with still picture profiles, intra refresh or temporal layers.
- HEVC encoder: tiles replace the wavefront substreams; intra refresh takes no tiles; HRD signalling takes one
  temporal layer.

</details>

<details>
<summary><b>HEIC</b></summary>

- HEIC JPEG items need smalt-image; AV1 items need smalt-video.
- HEIC decode: JPEG 2000 (`j2k1`) and uncompressed (`unci`) items throw `Unsupported`.
- The HEIC decoder ignores EXIF orientation; it reports `irot` and `imir` for `ImageOps.orient`.
- HEIC encode: the identity matrix needs 4:4:4; no 4:4:0, no 16 bit, no YCgCo-R matrices, and no entity groups but the
  gain map's alternatives group (no stereo pairs).
- HEIC encode: H.264 animations code P pictures only, no B pictures, also without alpha: a reader pairs color and alpha samples by index, and the H.264 encoder places B pictures adaptively.
- HEIC decode: image sequences of other codecs than HEVC and H.264 (such as JPEG `mjp1` tracks) throw `Unsupported`.
- A frame of a HEIC animation lasts at most about 71 minutes (2^32 microseconds, a 32-bit sample duration), and a reordered (B) frame may be presented at most about 35 minutes after it is decoded.

</details>

<details>
<summary><b>Audio</b></summary>

- USAC ignores the SBR and compression options (its eSBR is part of its configuration and its loudness control is MPEG-D DRC); PVC in a channel pair throws `Unsupported`.
- USAC encode codes 1024-sample frames with the frequency domain coder only: no linear prediction domain, eSBR, MPEG Surround 2-1-2, complex prediction or time-warped MDCT; configurations 1-7, and of the metadata only the program loudness (`loudnessInfoSet()`).
- HE-AAC v2 encode is stereo only; the encoder does not measure loudness itself.
- AAC MPEG-D DRC runs on the decoded layout and starts with the first `uniDrc()` payload; its delay shortens that block.
- ADTS carries 1024-sample frames of channel configurations 0 to 7 only (0 with the program config element repeated in every frame): use MP4 or Matroska for 960-sample frames and the configurations above 7.
- E-AC-3 downmix uses the 5.1 substream; channel extensions decode only with `Ac3Downmix.NONE`.
- The AC-3 encoder takes 32, 44.1 and 48 kHz only.
- E-AC-3 encode: AHT and enhanced coupling are off by default. Some decoders misread AHT, and ffmpeg rejects enhanced coupling.
- E-AC-3 encode does not code Dolby Atmos objects (joint object coding): their EMDF container needs protection data that ETSI TS 102 366 leaves undefined, and Dolby's decoders reject containers without Dolby's.
- E-AC-3 streams of several programs do not decode in ffmpeg, which rejects independent substreams beyond the first; Dolby's decoders and Smalt's decode them.

**Through the generic APIs** (`AudioEncoders`, `AudioWriter`, `Transcoder`)

- AAC encodes as LC (64 kbit/s per channel unless you set a bitrate), in real-time mode too.
- Use `AacEncoder` for HE-AAC.
- AMR encodes 8 kHz (NB) or 16 kHz (WB) mono only, without DTX.
- AC-3 and E-AC-3 move unsupported sample rates to 48 kHz and pick the closest layout.

</details>

## Patents

The code is MIT-licensed, but some of these standards are covered by patents you license separately.

| Codecs | Patent status |
|---|---|
| H.264, AAC | Via LA AVC and AAC pools |
| HEVC | Access Advance and Via LA pools |
| HEIC | Codes with HEVC: the HEVC pools apply |
| AMR-WB | VoiceAge AMR-WB pool |
| E-AC-3 | May be covered by Dolby patents |

- The AC-3 patents expired in 2017.
- Other codecs here are not listed; check them yourself.
- This table is not legal advice: check the terms that apply to your product.
