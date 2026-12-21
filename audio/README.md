# smalt-audio

> Pure-Java audio codecs (Opus, Vorbis, FLAC, ALAC and MP3) and voice processing.

[← Back to Smalt](../README.md) · [Javadoc](https://javadoc.io/doc/com.github.auties00/smalt-audio)

## At a glance

- Decodes and encodes Opus, Vorbis, MP3, FLAC and ALAC: see [Formats](#formats).
- Plugs into core's `AudioReader`, `AudioWriter` and `Transcoder` once on the class path; use a codec class directly for raw packets.
- `VoiceProcessor` brings WebRTC's echo cancellation, noise suppression and gain control to calls: see [Voice processing](#voice-processing).
- **Bit-exact**: decoded samples equal the reference decoder's. **Byte-identical**: encoded output equals the reference encoder's.
- Most decoders are bit-exact; the Opus, Vorbis and ALAC encoders are byte-identical. Details are under [Formats](#formats).
- Needs Java 26 and [smalt-core](../core/README.md#at-a-glance) only. Optional: `--add-modules jdk.incubator.vector` (plus `-Dsmalt.simd=true` on Windows) turns on SIMD; see [JVM flags](../README.md#jvm-flags).

## Install

```xml
<dependency>
    <groupId>com.github.auties00</groupId>
    <artifactId>smalt-audio</artifactId>
</dependency>
```

The version comes from the BOM: see [Install](../README.md#install) for the BOM import and Gradle.
On the module path, add `requires com.github.auties00.smalt.audio;`.

## Examples

### Decode a file to samples

`AudioReader` picks the decoder from this module and returns float blocks, one plane per channel.

```java
try (var source = MediaSource.of(Path.of("song.mp3"));
     var reader = AudioReader.open(source)) {
    System.out.println(reader.sampleRate() + " Hz, " + reader.layout());
    for (var block = reader.read(); block != null; block = reader.read()) {
        float[] left = block.plane(0);
        System.out.println(block.frames() + " frames");
    }
}
```

### Transcode a file to FLAC

`Transcoder` demuxes, decodes, re-encodes and muxes in one call.

```java
Transcoder.transcode(Path.of("song.wav"), Path.of("song.flac"), TranscodeOptions.of(OutputContainer.FLAC));
```

### Encode a WAV file to Opus

`AudioWriter` finds the Opus encoder of this module through core's codec registry.

```java
var input = AudioReaderOptions.of(48_000, ChannelLayout.STEREO);
var output = AudioWriterOptions.builder()
        .codec(Codec.OPUS)
        .sampleRate(48_000)
        .layout(ChannelLayout.STEREO)
        .bitrate(96_000)
        .build();
try (var source = MediaSource.of(Path.of("song.wav"));
     var sink = MediaSink.of(Path.of("song.opus"));
     var reader = AudioReader.open(source, input);
     var writer = AudioWriter.open(sink, OutputContainer.OGG, output)) {
    for (var block = reader.read(); block != null; block = reader.read()) {
        writer.write(block);
    }
    writer.finish();
    sink.finish();
}
```

### Encode MP3 packets at variable bitrate

`Mp3Encoder` works packet by packet; `vbr(2)` picks VBR quality 2 on a scale from 0 (best) to 9 (smallest).

```java
var packets = new ArrayList<Packet>();
try (var source = MediaSource.of(Path.of("song.wav"));
     var reader = AudioReader.open(source, AudioReaderOptions.of(44_100, ChannelLayout.STEREO));
     var encoder = new Mp3Encoder(Mp3EncoderOptions.builder()
             .format(44_100, ChannelLayout.STEREO)
             .vbr(2)
             .build())) {
    for (var block = reader.read(); block != null; block = reader.read()) {
        encoder.encode(block);
    }
    encoder.finish();
    for (var packet = encoder.poll(); packet != null; packet = encoder.poll()) {
        packets.add(packet);
    }
}
```

### Read FLAC samples as exact integers

`pollIntegers` returns the stored samples, with no trip through floating point.

```java
try (var source = MediaSource.of(Path.of("song.flac"));
     var demuxer = Containers.openDemuxer(source);
     var decoder = new FlacDecoder((AudioTrack) demuxer.tracks().getFirst())) {
    for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
        decoder.decode(packet);
        for (var block = decoder.pollIntegers(); block != null; block = decoder.pollIntegers()) {
            System.out.println(block.frames() + " samples of " + block.bitsPerSample() + " bits");
        }
    }
}
```

### Encode and decode Opus packets for a call

Each call fills your own arrays. At complexity 5 or more, the decoder hides lost packets with libopus's neural concealment.

```java
try (var encoder = new OpusEncoder(OpusEncoderOptions.forVoip(48_000, 1).toBuilder()
             .inbandFec(true).packetLossPercent(10).build());
     var decoder = new OpusDecoder(OpusDecoderOptions.of(48_000, 1).toBuilder().complexity(7).build())) {
    var microphone = new short[960]; // 20 ms at 48 kHz
    var speaker = new short[960];
    var packet = new byte[OpusEncoder.maxPacketBytes()];
    var length = encoder.encode(microphone, 0, 960, packet, 0, packet.length);
    decoder.decode(packet, 0, length, speaker, 0, 960);
    // The next packet was lost: fill its 20 ms
    decoder.conceal(speaker, 0, 960);
    // The network got slower: lower the bitrate mid-call
    encoder.setBitrate(24_000);
}
```

### Remove echo and noise from a call

Every 10 ms, pass what the speaker plays to `processRender`, then what the microphone records to `processCapture`; see [Voice processing](#voice-processing).

```java
var processor = new VoiceProcessor(VoiceProcessorOptions.forVoip().toBuilder()
        .gainControl(GainControl.ADAPTIVE_DIGITAL).build());
var speaker = new float[processor.frameSamples()];
var microphone = new float[processor.frameSamples()];
var cleaned = new float[processor.frameSamples()];
processor.processRender(speaker, 0);
processor.processCapture(microphone, 0, cleaned, 0);
```

<details>
<summary><b>Defaults when you encode through AudioWriter or Transcoder</b></summary>

| Codec | Default with no bitrate | `realtime(true)` |
|---|---|---|
| Opus | 32 kbit/s per channel | VOIP application instead of AUDIO |
| MP3 | 64 kbit/s per channel * | No bit reservoir |
| Vorbis | Quality 3 | No effect |
| FLAC | Level 5, 16 bit | Level 0 |
| ALAC | 16 bit | Fast mode |

\* 32 kbit/s per channel at 16-24 kHz, 16 below.

- MP3 is always CBR here; use `Mp3Encoder` for VBR or ABR.
- MP3 snaps to the nearest legal sample rate and bitrate.
- ALAC rounds the requested bit depth up to 16, 20, 24 or 32.

</details>

## Formats

Containers are not part of this module: core demuxes and muxes them (see [core formats](../core/README.md#formats)).

### Lossy

| Format | Decode | Encode | Notes |
|---|:-:|:-:|---|
| Opus | ✅ | ✅ | 1-255 channels; loss recovery (FEC, deep PLC, DRED), DTX |
| Vorbis | ✅ | ✅ | Encoder byte-identical to libvorbis 1.3.7 |
| MP3 (MPEG-1, 2, 2.5) | ✅ | ✅ | CBR, VBR and ABR encode |

✅ supported · ➖ not applicable

Usual files: `.opus`, `.ogg`, `.mp3`, plus Matroska, WebM and MP4 tracks ([core formats](../core/README.md#formats)).

### Lossless

| Format | Decode | Encode | Notes |
|---|:-:|:-:|---|
| FLAC | ✅ | ✅ | 1-8 channels, 4-32 bit, levels 0-8 |
| ALAC | ✅ | ✅ | Encoder byte-identical to Apple's reference |

Usual files: `.flac`, `.m4a` and `.caf` (ALAC), plus Matroska and MP4 tracks ([core formats](../core/README.md#formats)).

<details>
<summary><b>Codec constants and classes</b></summary>

| Format | `Codec` | Classes | Package (`com.github.auties00.smalt.audio.*`) |
|---|---|---|---|
| Opus | `OPUS` | `OpusDecoder`, `OpusEncoder` | `opus` |
| Vorbis | `VORBIS` | `VorbisDecoder`, `VorbisEncoder` | `vorbis` |
| MP3 | `MP3` | `Mp3Decoder`, `Mp3Encoder` | `mp3` |
| FLAC | `FLAC` | `FlacDecoder`, `FlacEncoder` | `flac` |
| ALAC | `ALAC` | `AlacDecoder`, `AlacEncoder` | `alac` |
| Voice processing | ➖ | `VoiceProcessor` | `voice` |

</details>

<details>
<summary><b>Opus</b></summary>

- **Decode:** every packet form, SILK, hybrid and CELT modes, frames of 2.5 to 60 ms.
- **Decode output:** native 8, 12, 16, 24 or 48 kHz; bit-exact with libopus 1.6.1 (float build, no SIMD).
- **Quality extension (QEXT):** `qualityExtension` decodes and encodes the extension payload of libopus 1.6
  (padding extension 124: finer main bands and the extra bands above 20 kHz), and 96 kHz in both directions;
  bit-exact and byte-identical with libopus 1.6.1 built with `--enable-qext`.
- **Channel mappings:** families 0, 1 (up to 7.1), 2 and 3 (ambisonics) and 255; downmix to mono or stereo.
- **Loss handling:** classic concealment and in-band FEC (`recover`) at any complexity.
- **Decode controls:** `phaseInversionDisabled` decodes intensity-coded stereo bands in phase, as libopus's
  `OPUS_SET_PHASE_INVERSION_DISABLED`, so a later downmix does not cancel them.
- **Neural decoding:** complexity 5+ adds deep PLC and DRED recovery; 6 adds LACE, 7+ NoLACE; `bandwidthExtension`
  extends wideband SILK speech to fullband at 48 kHz from complexity 4.
- **Encode:** 1-255 channels; surround up to 7.1 with LFE, ambisonics (any order, or orders 1-5 with projection), or discrete channels.
- **Encode controls:** total bitrate from 500 bit/s to 750 kbit/s per channel; VBR, constrained VBR or CBR; frames of 2.5 to 120 ms.
- **Encode extras:** in-band FEC, DTX, and DRED up to 1040 ms; live setters change bitrate and more mid-stream.
- **Applications:** VoIP, audio, and the restricted low-delay, SILK-only and CELT-only applications of libopus 1.6.
- **Sample formats:** 16-bit, float and the 24-bit integers of libopus 1.6 (`encode(int[], ...)`, `decode(..., int[], ...)`).
- **Encode output:** byte-identical to libopus 1.6.1 (float build, no SIMD), with one surround exception.
- **Presets:** `OpusEncoderOptions.defaults()`, `forSpeech(bitrate)`, `forRealtime()`, `forVoip(rate, channels)`.
- **Packets:** `OpusPackets` reads a packet's bandwidth, channels and frames, and merges or splits packets, keeping
  the padding extensions (including the repeated extensions of libopus 1.6).

</details>

<details>
<summary><b>MP3</b></summary>

- **Decode:** MPEG-1, 2 and 2.5 Layer III; CRC-16 checks with concealment; a stream with the ISO/IEC 13818-3
  multichannel extension decodes to its compatible stereo.
- **MP3 encode:** 9 rates from 8 to 48 kHz; mono, stereo, joint (M/S) or dual channel.
- **MP3 bitrate:** CBR, VBR quality 0-9 (fractions such as 2.5 too), or ABR; 32-320 kbit/s at 32-48 kHz, 8-160 kbit/s below.
- **MP3 coding tools:** `intensityStereo(true)` codes the bands above 4-14 kHz (lower at lower bitrates) as intensity stereo, decoded alike by FFmpeg and LAME; `mixedBlocks(true)` keeps the two lowest subbands long in short granules, reconstructed exactly across the switches by decoders that follow the standard's windows.
- **MP3 free format:** `freeFormat(true)` codes any constant bitrate from 8 to 640 kbit/s (320 below 32 kHz) as free-format frames.
- **MP3 header and tuning:** copyright, original, private and emphasis bits (`Mp3Emphasis`); `complexity(0-9)` trades speed for quality, like LAME's `-q`.
- **MP3 file tag:** core's MP3 muxer writes a Xing/LAME tag with a seek table.
- **MP3 extras:** bit reservoir, CRC, lowpass from 1 to 24 kHz; `forRealtime()` turns the reservoir off.
- **De-emphasis:** `Mp3DecoderOptions.builder().deemphasis(true)` applies the 50/15 µs or J.17 de-emphasis the frame headers ask for (off by default, as in FFmpeg).

</details>

<details>
<summary><b>Vorbis, FLAC and ALAC</b></summary>

- **Vorbis decode:** floor 0 and floor 1, 1-255 channels, concealment.
- **Vorbis encode:** quality -1 to 10, a nominal bitrate that picks the quality, or a managed average, minimum or maximum bitrate.
- **Vorbis encode controls:** `lowpassKhz`, `impulseNoiseTune` and `coupling`, libvorbis's `vorbis_encode_ctl`
  lowpass, impulse block bias and coupling, byte-identical to libvorbis 1.3.7.
- **FLAC decode:** all of RFC 9639; MD5 check when `verifyIntegrity` is on (`md5Verified()`).
- **FLAC encode:** levels 0-8 with libFLAC's choices; 3 stereo modes, LPC up to order 32, apodizations.
- **FLAC file layout:** seek table and padding; write the final STREAMINFO with `updateCodecConfig` after `finish`.
- **ALAC decode:** 4-32 bit, 1-8 channels, from MP4 `alac` and Matroska `A_ALAC`.
- **ALAC encode:** 16, 20, 24 or 32 bit, 1-8 channels, frames of 16 to 65536 samples (default 4096), fast mode.
- **Exact output:** FLAC and ALAC give integers or doubles with `decodeIntegers` and `decodeDoubles`.

</details>

<details>
<summary><b>Terms</b></summary>

| Term | Meaning |
|---|---|
| FEC | Redundant data to rebuild a lost packet |
| DTX | Sends almost nothing during silence |
| PLC, deep PLC | Fills a lost packet with a guess; deep PLC guesses with a neural network |
| DRED | Neural redundancy for long losses |
| LACE, NoLACE | Neural enhancers for SILK speech |
| BBWENet | Neural bandwidth extension of wideband SILK speech to fullband |
| CBR, VBR, ABR | Constant, variable or average bitrate |
| M/S | Mid/side stereo: sum and difference channels |
| LFE | Subwoofer channel |
| LPC | Linear prediction, the core of FLAC's compression |
| STREAMINFO | FLAC header with the stream's length and MD5 |

</details>

## Known limits

- MP3 encodes mono or stereo only.
- The Opus decoder runs at complexity 0 by default: deep PLC, DRED, LACE and NoLACE stay off until you raise it.
- Codec instances are not thread-safe.

<details>
<summary><b>Opus</b></summary>

- The encoder takes 8, 12, 16, 24, 48 or 96 kHz input only; 96 kHz always codes as libopus with `--enable-qext`.
- DRED encoding needs a mono or stereo single-stream encoder and a multiple of 10 ms, up to 1040 ms.
- DRED networks load when the encoder is created and cost time on every frame.
- The decoder's neural networks (about 4.6 MB in the jar) load on first use.
- DRED is the standardized one of libopus 1.6 (version 12); libopus 1.5's experimental version 10 parses as no DRED.
- Neural output matches libopus only when libopus runs its generic C networks (no SSE, AVX or NEON).
- QEXT is off by default: a packet carrying it decodes to its standard layer, as libopus without `--enable-qext`
  decodes it. A QEXT encoder or decoder (`qualityExtension`, or 96 kHz) rounds every CELT frame as the
  `--enable-qext` build does, slightly differently from the default build even without the extension.
- A QEXT frame can take up to 3825 bytes (`OpusEncoder.maxQualityExtensionPacketBytes()`); libopus warns that the
  extension hurts quality below very high bitrates. Deep PLC is off at 96 kHz output, as in libopus.
- The OSCE bandwidth extension (BBWENet, `bandwidthExtension`, off by default) works at 48 kHz output from
  complexity 4 and includes two libopus fixes made after 1.6.1, so CELT frames after extended SILK frames decode
  (libopus 1.6.1 outputs silence for them).
- Surround (3+ channels) is byte-identical to libopus only at an explicit bitrate with no bandwidth setting.
- Per-packet `encode` fails while buffered input waits for a full packet.
- Float output can exceed [-1, 1]; the 16-bit methods round off peaks smoothly (soft clipping).
- The stereo downmix matches opusfile 0.12 for every channel count but four.

</details>

<details>
<summary><b>MP3</b></summary>

- The MP3 encoder codes no mixed blocks at 8 kHz, no intensity stereo below 4 kHz (so none at 8 kHz), none in a frame holding a mixed block, and none in MPEG-2 and 2.5 frames with short blocks, which FFmpeg 8.0 decodes unlike LAME and Smalt.
- The decoder keeps encoder delay and padding; `AudioReader` trims them from the container data.

</details>

<details>
<summary><b>Vorbis, FLAC and ALAC</b></summary>

- Vorbis bitrate targets work only from 8 to 50 kHz; other rates take a quality.
- Uncoupled Vorbis settings are chosen by quality only: libvorbis has none by bitrate.
- The Vorbis encoder differs from libvorbis on one edge case: it writes a 1-byte packet where libvorbis writes an empty one.
- The FLAC block size must be at least the maximum LPC order.
- FLAC and ALAC return concealed blocks as floats only: `pollIntegers` and `pollDoubles` throw
  `IllegalStateException` while they are due, so call `poll()` after `conceal`. The blocks after a loss are
  overlapped with the concealment in float output only; integer and double output stay exact.
- The ALAC encoder writes 16, 20, 24 or 32 bit only and clips float input.
- ALAC has one fixed speaker arrangement per channel count; other speakers fill its free slots in input order.
- The ALAC decoder rejects a compressed 32-bit channel pair with no shifted bytes (`MediaException.Unsupported`):
  Apple's reference decoder cannot read that 33-bit prediction and Apple's encoder never writes it.

</details>

## Voice processing

`VoiceProcessor` cleans 10 ms frames of `float[]` or `short[]` samples.
Default (`forVoip()`): 16 kHz mono, standard echo canceller, high noise suppression, no gain control.

| Stage | Option | Values |
|---|---|---|
| Echo cancellation | `echoCancellation` | `OFF`, `STANDARD` (AEC3), `MOBILE` (AECM) |
| Noise suppression | `noiseSuppression` | `OFF`, `LOW`, `MODERATE`, `HIGH`, `VERY_HIGH` |
| Gain control | `gainControl` | `OFF`, `ADAPTIVE_DIGITAL`, `FIXED_DIGITAL`, `ADAPTIVE_ANALOG`, `MANAGED_ANALOG` |
| Level control | `levelControl` | `LevelControlOptions`, or `noLevelControl()` |
| High-pass filter | `highPassFilter`, `highPassFilterFullBand` | 100 Hz; always on with echo or noise stage |
| Pre-amplifier and output gain | `preGain`, `postGain` | Linear factor, 0-1000 |
| Voice detection | `voiceDetection` | Speech probability in `statistics()` |

- `STANDARD` (AEC3) suits every device; `MOBILE` (AECM) costs less but suppresses less echo.
- The standard echo canceller finds the delay itself, up to about 600 ms.
- With analog gain control, report the microphone volume with `setAnalogLevel` and apply `recommendedAnalogLevel()`.
- Capture, output and render rates are set apart (`captureSampleRate`, `outputSampleRate`, `renderSampleRate`) or together (`sampleRate`).
- `statistics()` reports the standard echo canceller's echo return loss, its enhancement and delay, and the speech probability.

<details>
<summary><b>Voice processing limits</b></summary>

- Rates are multiples of 100 Hz from 8 to 384 kHz (44.1 kHz but not 22.05 kHz), with 1-8 channels.
- Signals are processed at 16, 32 or 48 kHz; other rates are resampled, adding about 1 ms each way.
- A resampled float output can ring slightly past full scale near clipping, as in WebRTC.
- A 48 kHz output of a capture processed at a lower rate drops `preGain` unless a band stage (echo, noise, gain control, high-pass filter) runs, as in WebRTC.
- Not bit-exact with WebRTC: values under 1e-10 of full scale flush to zero, and the delay estimator sums in another order, the same on every platform.
- Render and capture calls must alternate every 10 ms.
- The standard echo canceller queues up to 1 s of render frames and drops the rest.
- The standard echo canceller adds 4 ms of delay, noise suppression 6 ms.
- The mobile echo canceller needs `setStreamDelayMs`, clamped to 0-500 ms.

</details>
