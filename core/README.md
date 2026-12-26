# smalt-core

> The media model, the codec registries, every container, image and audio processing, loudness, subtitles, PCM, tag editing and XMP.

[← Back to Smalt](../README.md) · [Javadoc](https://javadoc.io/doc/com.github.auties00/smalt-core)

[Examples](#examples) · [Formats](#formats) · [Known limits](#known-limits) · [API map](#api-map)

## At a glance

- **You rarely add it yourself.** Every other Smalt artifact depends on core; add core alone only for probing, tags, remuxing or PCM.
- **Every container lives here.** Demuxing, muxing, remuxing, probing and tag editing need no codec artifact.
- **Codecs plug in.** Add a codec artifact and the registries (`Images`, `AudioDecoders`, ...) find it. Core itself codes only PCM and raw video.
- **Failures are checked, one type per cause.** `MediaException` for the content, sealed into `Malformed`, `Unsupported`, `MissingKey`, `LimitExceeded`, `CapacityExceeded` and `TargetUnreachable`; the source's or sink's own `IOException`; and `InterruptedException` when the thread is interrupted, while a call waits for a source or sink or while a codec computes. None is wrapped in another, and no runtime exception reports bad input.
- **A missing codec, image format or container provider throws `MediaException.Unsupported.MissingProvider`.** Its `format()` names what is missing and its `artifact()` the artifact to add, when Smalt has one.
- **Encoders declare what they code.** `VideoEncoderOptions` asks any codec for a chroma format, a constant quality (0 to 100), a profile (ffmpeg's `-profile:v` names) and alpha; `VideoEncoders.chromaFormats`, `encodesQuality`, `profiles`, `encodesAlpha` and `encodesAlphaInBand` list what each codec honors, and a request it cannot honor throws `MediaException.Unsupported` instead of being ignored.
- **Also inside:** [transcoding](#api-map), [HLS and DASH](#streaming), [subtitles](#subtitles-and-captions), [tags](#tag-editing), subtitle burn-in, thumbnails, and picture, color and audio processing.
- **No dependencies and no JVM flag.** `--add-modules jdk.incubator.vector` turns on the vectorized (SIMD) kernels; see [JVM flags](../README.md#jvm-flags).

## Install

```xml
<dependency>
    <groupId>com.github.auties00</groupId>
    <artifactId>smalt-core</artifactId>
</dependency>
```

Import the BOM first so the version is managed for you: see [Install](../README.md#install). On the module path, add `requires com.github.auties00.smalt;`.

## Examples

### Probe a file

`Media.probe` reads the headers and describes the container and each track.

```java
var info = Media.probe(Path.of("talk.mp4"));
System.out.println(info.containerName().orElse("?"));
info.durationMicros().ifPresent(us -> System.out.println(us / 1e6 + " s"));
info.video().ifPresent(video -> System.out.println(
        video.codec() + " " + video.displayWidth() + "x" + video.displayHeight()));
info.audio().ifPresent(audio -> System.out.println(
        audio.codec() + " " + audio.sampleRate() + " Hz, " + audio.channels() + " ch"));
```

### Work on bytes in memory

Bytes already in memory need no source to open and close, and the `byte[]` methods never declare `IOException`: only `MediaException`, for what the bytes hold, and `InterruptedException`, since decoding them is work an interrupt stops.

```java
byte[] file = Files.readAllBytes(Path.of("song.m4a")); // or bytes from a message, a database, a cache
try {
    var info = Media.probe(file);
    var tags = TagEditor.read(file);
    byte[] retitled = TagEditor.write(file, tags.toBuilder().set(StandardTag.TITLE, "New title").build(),
            TagWriteOptions.defaults());
} catch (MediaException exception) {
    // the bytes are corrupt, of a format no artifact handles, or past the limits
}
```

`Images`, `Containers.detect`, `Loudness`, `Waveform`, `Thumbnails`, `Subtitles.read` and `Mp4Remuxer.isFastStart` take `byte[]` too. `MediaSource.of(bytes)` returns a `MemoryMediaSource`, so the codec classes' overloads that take one (`JpegDecoder.decode`, `HeicDecoder.decodeGainMap`, `JpegTransforms.rotate` and the others) are in-memory calls too. An HLS playlist or DASH manifest, and an image stored in another file, are refused in memory with `MediaException.Unsupported`: read them through a `MediaSource` of their location.

### Edit tags

`TagEditor` rewrites the tags in place when they fit, or rewrites the file when they do not.

```java
var song = Path.of("song.mp3");
var cover = AttachedPicture.of(AttachedPicture.Type.FRONT_COVER, "image/jpeg", "", // "" = no description
        Files.readAllBytes(Path.of("cover.jpg")));
var tags = TagEditor.read(song).toBuilder()
        .set(StandardTag.TITLE, "New title")
        .set(StandardTag.ARTIST, "First artist", "Second artist")
        .pictures(List.of(cover))
        .build();
System.out.println(TagEditor.write(song, tags)); // UNCHANGED, IN_PLACE or REWRITTEN
```

### Remux to MP4

`Mp4Remuxer` copies the streams, without decoding, into an MP4 with its index at the front (fast start), so playback starts before the download ends.

```java
try (var input = MediaSource.of(Path.of("clip.mkv"));
     var output = MediaSink.of(Path.of("clip.mp4"))) {
    var options = RemuxOptions.builder().allAudioTracks().allSubtitleTracks().build();
    var result = Mp4Remuxer.remux(input, output, options);
    System.out.println(result.inputFormat() + ": " + result.tracks().size() + " tracks");
    output.finish();
}
```

### Trim and re-encode a clip

`Transcoder` keeps 0:10 to 0:40, scales to 480 lines and writes WebM. This input needs `smalt-mpeg`, `smalt-video` and `smalt-audio`.

```java
var options = TranscodeOptions.of(OutputContainer.WEBM).toBuilder()
        .range(10_000_000, 40_000_000) // microseconds
        .video(VideoTranscodeOptions.builder().maxSize(0, 480).build()) // 0 = any width
        .listener(progress -> progress.fraction().ifPresent(f -> System.out.printf("%.0f%%%n", f * 100)))
        .build();
Transcoder.transcode(Path.of("talk.mp4"), Path.of("talk.webm"), options);
```

### Read audio as PCM

`AudioReader` decodes the first audio track into blocks of float samples, one array per channel.

```java
try (var source = MediaSource.of(Path.of("song.wav"));
     var reader = AudioReader.open(source)) {
    System.out.println(reader.sampleRate() + " Hz, " + reader.layout().channels() + " ch");
    float peak = 0;
    for (var block = reader.read(); block != null; block = reader.read()) {
        for (int c = 0; c < block.channels(); c++) {
            for (int i = 0; i < block.frames(); i++) peak = Math.max(peak, Math.abs(block.plane(c)[i]));
        }
    }
    System.out.println("peak " + peak);
}
```

### Convert subtitles

`Subtitles.read` returns the cues of a file, and `Subtitles.write` writes them in another format.

```java
try (var source = MediaSource.of(Path.of("talk.srt"));
     var sink = MediaSink.of(Path.of("talk.vtt"))) {
    var cues = Subtitles.read(source);
    Subtitles.write(cues, SubtitleMarkup.SUBRIP, ContainerFormat.WEBVTT, sink);
    sink.finish();
}
```

### Measure loudness

`Loudness.measure` reports integrated loudness (LUFS), loudness range (LU) and true peak (dBTP), and `forPodcast()` gives the gain to reach the podcast target.

```java
var stats = Loudness.measure(Path.of("song.wav"));
System.out.printf("%.1f LUFS, %.1f LU, %.1f dBTP%n", stats.integrated(), stats.loudnessRange(), stats.truePeakDb());
System.out.printf("apply %.1f dB%n", LoudnessNormalization.forPodcast().gainDb(stats));
```

## Formats

### Codecs in core

| Codec | Decode | Encode | Notes |
|---|---|---|---|
| PCM, 8 to 64-bit integer | ✅ | ✅ | Little and big endian |
| PCM, 32 and 64-bit float | ✅ | ✅ | |
| Raw video | ✅ | ✅ | 36 pixel formats, among them `v210` and Avid 1:1 10-bit RGB (`AVrp`) |
| Image formats | ❌ | ❌ | Add [smalt-image](../image/README.md#formats), [smalt-mpeg](../mpeg/README.md#formats) or [smalt-video](../video/README.md#formats) |

✅ supported · ❌ not supported · ➖ not applicable

Every other audio and video codec comes from [smalt-audio](../audio/README.md#formats), [smalt-video](../video/README.md#formats) or [smalt-mpeg](../mpeg/README.md#formats).

### Containers

| Format | Demux | Mux | Notes |
|---|---|---|---|
| MP4, MOV, M4A, 3GP | ✅ | ✅ | Fragmented MP4 and CMAF too; index at the front (fast start) by default |
| Matroska | ✅ | ✅ | Ordered editions, attachments, live mode; zlib and header stripping compression (`MatroskaMuxerOptions.compression`); `TrackOperation` virtual tracks; `TagBinary` values |
| WebM | ✅ | ✅ | VP8, VP9, AV1, Opus, Vorbis, WebVTT |
| Ogg | ✅ | ✅ | Opus, Vorbis, FLAC, VP8; Kate read; chained links read and written (`OggMuxer.startLink`); Ogg Skeleton 4.0 read and written (`OggMuxerOptions.skeleton`) |
| MPEG-TS, M2TS | ✅ | ✅ | 188, 192 and 204-byte packets; program selection or every program at once (`TsDemuxerOptions.allPrograms`); multi-program output; DVB service names; SCTE 35; KLV metadata; DVB TTML subtitles (ETSI EN 303 560) |

### Audio files

| Format | Demux | Mux | Notes |
|---|---|---|---|
| WAV, RF64 | ✅ | ✅ | Switches to RF64 past 4 GiB; AC-3, E-AC-3, MP3 and AAC passthrough (IEC 61937); ATRAC3, ATRAC3plus (`.at3`) and ATRAC9 (`.at9`) frames read with their `fact` delay; formats it does not decode (unknown tags and GUIDs, WMA, the other IEC 61937 types) pass through |
| AIFF, AIFF-C | ✅ | ✅ | PCM; A-law, mu-law, IMA, GSM and MACE read |
| CAF | ✅ | ✅ | PCM, AAC, ALAC, Opus, MP3, AC-3, E-AC-3, FLAC, AMR |
| MP3 | ✅ | ✅ | Xing and LAME gapless info read and written |
| FLAC | ✅ | ✅ | STREAMINFO and seek table finalized on a seekable sink |
| ADTS | ✅ | ✅ | AAC |
| AMR | ✅ | ✅ | AMR-NB, AMR-WB, multichannel |

### Subtitles and captions

| Format | Decode | Encode | Notes |
|---|---|---|---|
| SubRip | ✅ | ✅ | Works on a streaming sink |
| WebVTT | ✅ | ✅ | Works on a streaming sink; header blocks kept; `STYLE` and `REGION` applied on conversion |
| SSA, ASS | ✅ | ✅ | Script header kept; `[Fonts]` decoded to attachments |
| TTML, DFXP, IMSC | ✅ | ✅ | IMSC 1.0.1/1.1 text styles incl. opacity, outline, shadow, `tts:position` and speakers; image profile images decoded to `BitmapCue`s by `Subtitles.readBitmaps`; written as IMSC 1.0.1, IMSC 1.1, EBU-TT-D (EN 303 560) or SMPTE-TT (`Subtitles.writeTtml`); media, `smpte` and `clock` time bases (`ttp:clockMode` local, GPS or UTC) |
| 3GPP timed text (`tx3g`) | ✅ | ✅ | In MP4 and MOV; styles, highlight, karaoke, text boxes; links shown as underlined blue text; decoded to ASS, the `twrp` wrap mode as `\q` and marquee scrolling with its `dlay` delay as `\move` clipped to the text box; blinking (`blnk`) not shown, which TS 26.245 allows |
| Plain text (`stxt`, `sbtt`) | ✅ | ✅ | ISO/IEC 14496-12/-30 entries in MP4 as `Codec.DATA` tracks (content encoding, MIME type, `txtC`); `text/plain` samples decoded to cues and written by `SubtitleEncoder.plainTextTrack` |
| CEA-608, CEA-708 | ✅ | ✅ | From H.264, HEVC and VVC SEI, AV1 metadata, MPEG-2 user data (ATSC, SCTE 20) or QuickTime tracks; CEA-708 window and pen styles, placement and delays; CEA-608 text channels T1 to T4 and extended data services (`XdsDecoder`: program name, ratings, time of day). `CaptionEncoder` writes pop-on, roll-up and paint-on captions to CC1 to CC4, T1 to T4 and CEA-708 services, and XDS packets, as per-frame `cc_data` for `c608`/`c708` tracks or video side data |

### Streaming

| Format | Read | Write | Notes |
|---|---|---|---|
| HLS, MPEG-TS segments | ✅ | ✅ | `PackagingOptions.hls()` |
| HLS, CMAF segments | ✅ | ✅ | `PackagingOptions.hlsCmaf()` |
| HLS, packed audio segments | ✅ | ✅ | `PackagingOptions.hlsPackedAudio()`: AAC (ADTS), MP3, AC-3, E-AC-3 behind an ID3 timestamp, video in MPEG-TS; clear, AES-128 or SAMPLE-AES |
| HLS variant and rendition selection | ✅ | — | `HlsDemuxerOptions.variantSelector`, `preferredLanguages` |
| HLS live playlists | ✅ | ✅ | Read with `HlsDemuxerOptions.followLive`, written with `PackagingOptions.Presentation.LIVE` |
| Low-Latency HLS | ✅ | ✅ | Blocking reloads, partial segments, preload hints, rendition reports; written with `PackagingOptions.Builder.lowLatency`, blocking reloads answered by `LowLatencyPlaylists` |
| HLS `EXT-X-DATERANGE`, SCTE-35 | ✅ | ✅ | Read from `HlsDemuxer.dateRanges`; written from `PackagingOptions.events` with a program date and time: `SCTE35-OUT`/`SCTE35-IN` breaks, `SCTE35-CMD` |
| HLS `EXT-X-SESSION-KEY`, `EXT-X-SESSION-DATA` | ✅ | ✅ | Session keys preloaded when read and written for encrypted presentations; session data from `PackagingOptions.sessionData` |
| HLS `EXT-X-DEFINE`, `EXT-X-START` | ✅ | ❌ | |
| Content steering | ✅ | ✅ | `PackagingOptions.contentSteering`: HLS `EXT-X-CONTENT-STEERING` and `PATHWAY-ID` variants, DASH `ContentSteering` and `BaseURL@serviceLocation`; read as alternative base URLs |
| Closed captions (CEA-608, CEA-708) signalling | ✅ | ✅ | `Rendition.Builder.closedCaptions`: HLS `CLOSED-CAPTIONS` renditions, DASH SCTE 214 `Accessibility` |
| DASH, CMAF segments | ✅ | ✅ | `dash()`, `dashOnDemand()`, or `cmaf()` for both |
| DASH, WebM segments | ✅ | ✅ | `dashWebm()`: VP8, VP9, AV1, Opus, Vorbis; segment templates, byte ranges, or one file indexed by its `Cues` (WebM on-demand profile); WebM encryption |
| DASH periods, preselections | ✅ | ✅ | `PackagingOptions.periodStarts`, `preselections` |
| DASH representation selection | ✅ | — | `DashDemuxerOptions.representationSelector`, `preferredLanguages`; adaptation set switching |
| DASH dynamic manifests | ✅ | ✅ | Read with `DashDemuxerOptions.followLive`, written with `PackagingOptions.Presentation.LIVE`; HTTP time sources with `PackagingOptions.Builder.timeSources` |
| Low-latency DASH | — | ✅ | Chunked CMAF segments, `availabilityTimeOffset`, `ServiceDescription` latency, a `ProducerReferenceTime` in every adaptation set, HTTP time sources in `UTCTiming`; `PackagingOptions.Builder.lowLatency`, `timeSources` |
| DASH `$SubNumber$`, base URL failover, `xlink` | ✅ | ❌ | Segment sequences (`S@k`), alternative `BaseURL`s, remote elements |
| Event messages (`emsg`, MPD `EventStream`) | ✅ | ✅ | SCTE-35, ID3, callbacks; in band or in the manifest |
| AES-128, SAMPLE-AES, SAMPLE-AES-CTR | ✅ | ✅ | Clear keys only |
| CENC (`cenc`, `cbc1`, `cens`, `cbcs`) | ✅ | ✅ | Fragmented and progressive MP4; a key per track, key rotation |
| WebM AES-CTR | ✅ | ✅ | Decrypted with `DecryptionKeys`; `MatroskaMuxerOptions.encryption` encrypts whole frames, with a clear lead; Matroska's other AES modes and encrypted codec private data are refused (no specification defines them) |
| Encrypted passthrough | ✅ | ✅ | MP4 samples copied without the key, with their `senc`, `seig` and `pssh` |

CMAF segments are fragmented MP4 that HLS and DASH share. Read means `HlsDemuxer` or `DashDemuxer`, and for encrypted files `Mp4Demuxer` or `MatroskaDemuxer` with `DemuxerOptions.decryptionKeys`. Write means `Packager`, `FragmentedMp4Muxer` or `Mp4Muxer`, encrypting with `CommonEncryption`.

`HlsDemuxer` reads every variant and rendition of a master playlist unless `HlsDemuxerOptions` chooses: a `VariantSelector` (`highestBandwidth`, `lowestBandwidth`, `bandwidthAtMost`, or your own over `HlsDemuxer.variants()`) picks one variant and the renditions of its groups, and `preferredLanguages` one rendition per group. With `followLive(true)` a live playlist is followed from near its end (its hold-back, or `liveFromFirstSegment`), reloaded as RFC 8216 asks, with `_HLS_msn`/`_HLS_part` blocking reloads, partial segments and preload hints when the server offers them; `read()` blocks while it waits. Open the playlist by its URL with `HlsDemuxer.open(String, DemuxerOptions, HlsDemuxerOptions)` so that it can be reloaded.

`DashDemuxer` reads every representation unless `DashDemuxerOptions` chooses: a `RepresentationSelector` (the same three, or your own over `DashDemuxer.representations()`) picks one representation of each adaptation set, or of the sets an adaptation set switching property links, and `preferredLanguages` one audio and one text adaptation set per period. Adaptation sets and representations with an `EssentialProperty` it does not understand are skipped (trick play among them; the CICP colour properties are understood). Several `BaseURL`s are alternatives, tried in order when a segment fails; `xlink:href` remote elements are resolved through the resolver, `resolve-to-zero` and broken links removing their element. With `followLive(true)` a dynamic manifest is followed from near its live edge (`suggestedPresentationDelay`, or three maximum segment durations, or `liveFromFirstSegment`) as its segments become available on `DashDemuxerOptions.clock`, reloaded every `minimumUpdatePeriod` (from its `Location`) or at once on an MPD validity event, each stream continuing from period to period; open it with `DashDemuxer.open(String, DemuxerOptions, DashDemuxerOptions)` so that it can be reloaded.

Timed events (SCTE-35 splice information, ID3 timed metadata, DASH callbacks) are `EventMessage`s. `TimedId3` decodes an ID3 timed metadata sample (a packet of an `id3` data track of MPEG-TS or MP4, or the data of an ID3 event message) into tags, its private frames by owner and the HLS `transportStreamTimestamp`. `Mp4Demuxer.eventMessages` reads the `emsg` boxes of version 0 and 1, `FragmentedMp4Muxer.addEventMessage` writes them before the `moof` of the fragment each falls in, and `PackagingOptions.events` (or `PackageWriter.writeEvent`, live) lists them in the DASH manifest's `EventStream`s or carries them in band, as `PackagingOptions.eventDelivery` chooses. `PackagingOptions.periodStarts` splits a DASH presentation into periods at the next key frame, every stream cut there, with period continuity signaled.

Without the keys, `DemuxerOptions.keepEncryption(true)` passes protected MP4 samples through encrypted: `Mp4Demuxer.trackEncryption` and `protectionSystems` report the `tenc` and `pssh` boxes, each packet carries its key ID, IV and subsample map in `PacketSideData.encryption()`, and `setEncryption` on either MP4 muxer writes them back, as `RemuxOptions.keepEncryption` does in `Mp4Remuxer`. `DashDemuxer.contentProtection` gives the `ContentProtection` descriptors of a track.

### Tag editing

Every container below is read and written.

| Container | What you can edit |
|---|---|
| MP3, ADTS, AMR | ID3v2.3 and 2.4 (structured frames too), APEv2, ID3v1 and its `TAG+` block, Lyrics3 v1 and v2.00 fields, chapters (with their `WXXX` URLs and `APIC` images), attachments |
| FLAC | Vorbis comments, pictures, chapters; ID3v2 tags before or after the stream are read and folded into the Vorbis comments, APE, Lyrics3 and ID3v1 (`TAG+`) after the frames |
| Ogg Vorbis, Opus, FLAC | Comment header, pictures, chapters |
| MP4, M4A, MOV | iTunes atoms, chapters (with the `href` URLs of the chapter track), timecode, XMP |
| Matroska, WebM | Tags (every target level and target, `TagLanguage`/`TagLanguageBCP47`, `TagDefault`, `TagBinary`, as `MediaTags.matroskaTags`), chapters (with `ChapterSkipType`), attachments |
| WAV, RF64 | INFO, `bext`, iXML, `axml`, `chna`, `smpl`, `cart` (AES46), `acid`, text `DISP`, `dbmd` (Dolby metadata segments), XMP, cue chapters |
| AIFF | Text chunks, ID3, XMP, markers |
| CAF | The `info` chunk, standard tags under Apple's keys; chapters as `regn` regions (read from `mark` markers without regions) named by `strg` |
| MPEG-TS | Track names and audio types; the subtitle purpose (hard of hearing, audio description, commentary) and service name of DVB TTML subtitles; title and publisher as the DVB service name and provider; edited in place |

`StandardTag` names one vocabulary across ID3v2, Vorbis comments, MP4, Matroska, APE and RIFF INFO, with the Picard and Matroska native names: titles, people (composer, conductor, remixer, arranger, engineer, producer, mixer, DJ), dates (release and original release), release data (label, catalog number, barcode, media, country, status, type, ASIN), work and movement, mood, key, ReplayGain, MusicBrainz and AcoustID identifiers, rating, play count, web pages and lyrics. The structured ID3v2 frames read and write as keys too: comments and lyrics with a description and language (`comment:Source`), synchronized lyrics as LRC text (`SYLT`), the involved people and musician credits lists (`TIPL`, `TMCL`, `IPLS`), the movement (`MVIN`), the play counter (`PCNT`), user URLs (`WXXX`) and encapsulated objects (`GEOB`, as attachments). The legacy Vorbis `COVERART` field reads as a front cover. `SoundCheck` converts the iTunes `iTunNORM` tag, and `ReplayGain` reads and writes it as a third tag form.

`TagEditor.stripLocation` removes the GPS and place data it knows in one call; in `1.0.0` it can leave a position in the file, and `hasLocation` can then answer `false`, so do not rely on it to protect someone's location. `XmpPacket` parses, edits and writes XMP, qualifiers (`XmpValue.qualifiers`, such as `xmpidq:Scheme`) included.

<details>
<summary><b>Codecs each muxer writes</b></summary>

Video:

| Codec | MP4 | MOV | MKV | WebM | TS | Ogg |
|---|---|---|---|---|---|---|
| H.264 | ✅ | ✅ | ✅ | ❌ | ✅ | ❌ |
| HEVC | ✅ | ✅ | ✅ | ❌ | ✅ | ❌ |
| VVC | ✅ | ✅ | ✅ | ❌ | ✅ | ❌ |
| AV1 | ✅ | ✅ | ✅ | ✅ | ✅ | ❌ |
| VP8 | ✅ | ✅ | ✅ | ✅ | ❌ | ✅ |
| VP9 | ✅ | ✅ | ✅ | ✅ | ❌ | ❌ |
| MPEG-1/2 video | ✅ | ✅ | ✅ | ❌ | ✅ | ❌ |
| MPEG-4 Part 2 | ✅ | ✅ | ✅ | ❌ | ✅ | ❌ |
| H.263 | ✅ | ✅ | ❌ | ❌ | ❌ | ❌ |
| MJPEG | ✅ | ✅ | ✅ | ❌ | ❌ | ❌ |
| FFV1 | ❌ | ❌ | ✅ | ❌ | ❌ | ❌ |
| Theora | ❌ | ❌ | ✅ | ❌ | ❌ | ❌ |
| Raw video (frame layouts) | ❌ | ✅ | ✅ | ❌ | ❌ | ❌ |

- Raw video frame layouts: MOV writes the QuickTime entries (`2vuy`, `yuvs`, `v210`, `AVrp`, `24BG`, `BGRA`, `RGBA`, `b48r`, `b64a`, `raw ` and the others); Matroska writes `V_UNCOMPRESSED` with a FourCC, a `BITMAPINFOHEADER` for Windows bitmaps and `v210`, or else, like ffmpeg, `V_QUICKTIME` with the QuickTime sample description (`AVrp`, `b48r`, `b64a`, `b16g`, ...). A layout the container cannot hold (for example a bottom-up bitmap in MOV) is refused when the track is added.

Audio:

| Codec | MP4 | MOV | MKV | WebM | TS | Ogg |
|---|---|---|---|---|---|---|
| AAC, MP3 | ✅ | ✅ | ✅ | ❌ | ✅ | ❌ |
| MP2 | ✅ | ✅ | ✅ | ❌ | ✅ | ❌ |
| Opus | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| Vorbis | ❌ | ❌ | ✅ | ✅ | ❌ | ✅ |
| FLAC | ✅ | ✅ | ✅ | ❌ | ❌ | ✅ |
| ALAC | ✅ | ✅ | ✅ | ❌ | ❌ | ❌ |
| AC-3 | ✅ | ✅ | ✅ | ❌ | ✅ | ❌ |
| E-AC-3 | ✅ | ✅ | ✅ | ❌ | ✅ | ❌ |
| DTS | ❌ | ❌ | ✅ | ❌ | ❌ | ❌ |
| TrueHD | ❌ | ❌ | ✅ | ❌ | ❌ | ❌ |
| MLP | ❌ | ❌ | ✅ | ❌ | ❌ | ❌ |
| AMR | ✅ | ✅ | ✅ | ❌ | ❌ | ❌ |
| PCM | ✅ | ✅ | ✅ | ❌ | ✅ | ❌ |

- PCM depths differ: TS takes 16 and 24-bit, MP4 16-bit and up.
- MOV reads QDesign Music 1 and 2 (`QDMC`, `QDM2`, configured with their `wave` atom; no Smalt decoder).
- DTS in MP4 and MOV (`dtsc`, `dtsh`, `dtsl`, `dtse`) is read with the sampling rate and layout of its `ddts` box, and TrueHD (`mlpa`) with those of its `dmlp` box; neither is written.
- TS writes AAC in ADTS (`0x0F`) by default and in LOAS/LATM (`0x11`) with `TsMuxerOptions.AacFraming.LATM`.
- TS writes TTML as DVB TTML subtitles (ETSI EN 303 560): the TTML subtitling descriptor carries the language, the subtitle purpose of the track's dispositions, its name and the profile of `TsMuxerOptions.ttmlProfile` (IMSC1 text by default, or EBU-TT-D); each packet is a TTML segment with its `segment_mediatime` and `CRC_32`, gzip compressed when it does not fit a PES packet. A packet longer than the five-second maximum period of activation (a whole TTML file) is cut into three-second segments written in that profile, with the empty document where no subtitle is shown; gaps between packets are not filled.
- Matroska keeps ATRAC1, ATRAC3plus (as `A_MS/ACM`), MLP, TTA and RealAudio (14.4, 28.8, Cook, Sipro, ATRAC3, RALF; no Smalt decoder) tracks in a remux; it reads and keeps RealVideo 1.0 to 4.0 the same way.

Subtitles and captions:

| Codec | MP4 | MOV | MKV | WebM | TS |
|---|---|---|---|---|---|
| WebVTT | ✅ | ✅ | ✅ | ✅ | ❌ |
| SubRip, ASS | ❌ | ❌ | ✅ | ❌ | ❌ |
| 3GPP timed text | ✅ | ✅ | ❌ | ❌ | ❌ |
| TTML | ✅ | ✅ | ❌ | ❌ | ✅ |
| CEA-608, CEA-708 | ✅ | ✅ | ❌ | ❌ | ❌ |
| HDMV TextST, Kate, USF, BMP subtitles | ❌ | ❌ | ✅ | ❌ | ❌ |

Other data tracks (`Codec.DATA`): MP4, MOV and fragmented MP4 write a track under the sample entry its `DataTrack.format()` names, its configuration as the entry's fields and boxes, as `Mp4Demuxer` reads them: timed metadata (`mett`, `metx`, `urim`), plain text (`stxt` under the `text` handler, `sbtt` under `subt` with a `sthd` media header; `text/plain` tracks are cut into gapless samples like subtitles), QuickTime metadata (`mebx`), GoPro metadata (`gpmd`), camera motion metadata (`camm`) and other data entries. ID3 timed metadata from MPEG-TS (handler `id3`) becomes a `urim` track of the `https://aomedia.org/emsg/ID3` scheme, which demuxes back as ID3. Matroska writes data tracks whose handler is a Matroska codec ID, and MPEG-TS ID3 timed metadata. MPEG-TS writes and reads SMPTE KLV metadata (handler `klv`) as synchronous metadata (`0x15`, MISB ST 1402) and also reads the asynchronous carriage (`0x06` with the `KLVA` registration).

Picture geometry: `VideoTrack.crop()` is read and written as the MP4 and MOV clean aperture (`clap`) and as the Matroska `PixelCrop` elements, so a remux keeps it either way. `VideoTrack.stereoVideo()` (eye views, hero eye, camera baseline, disparity adjustment, horizontal field of view) is read and written as Apple's `vexu` and `hfov` boxes in MP4 and MOV; the packing and projection a `vexu` box declares also give `stereoMode()` and `spherical()`. MP4 reads the `SmDm` and `CoLL` mastering metadata of the VP codec binding as it reads `mdcv` and `clli`, which it writes.

Informative MP4 boxes: `Mp4Demuxer.bitRate` reads a track's `btrt`, which `Mp4Muxer` writes, measured on the samples, in every audio and video sample entry (not in MOV, whose format has no such box); `trackGroups` reads its `trgr` box and `loudness` the `tlou` and `alou` boxes of its `ludt`, which `setTrackGroups` and `setLoudness` of both MP4 muxers write and `Mp4Remuxer` copies; `producerReferenceTimes` reads the `prft` boxes, which `FragmentedMp4MuxerOptions.producerReferenceClock` writes before each fragment; `levelAssignments` and `subsegmentLevels` read the `leva` and `ssix` boxes of a DASH segment.

A track may switch codec between its MP4 sample descriptions (ISO/IEC 14496-12 clause 8.5.2): the first packet of another codec's description carries the track as that description establishes it in `PacketSideData.newTrack()`. `Mp4Muxer` writes such a packet as a description of the new codec, between H.264, HEVC, VVC, VP8, VP9, AV1, AAC, Opus, FLAC and ALAC; the other muxers and the decoders refuse the switch with `MediaException.Unsupported`.

Ogg takes no subtitles. M4A takes MP4's compressed audio codecs only. 3GP takes H.263, MPEG-4 Part 2, H.264, AMR, AAC and 3GPP timed text.

</details>

<details>
<summary><b>Transcode outputs and their default codecs</b></summary>

`OutputContainer` picks the first codec in each list that has an encoder installed.

| Output | Default video | Default audio |
|---|---|---|
| `MP4`, `FRAGMENTED_MP4` | H.264, VP9, AV1, HEVC | AAC, Opus |
| `MOV` | H.264, HEVC | AAC |
| `M4A` | ➖ | AAC, Opus |
| `MATROSKA` | VP9, H.264, VP8, AV1, HEVC | Opus, AAC, FLAC, PCM |
| `WEBM` | VP9, VP8, AV1 | Opus, Vorbis |
| `OGG`, `OGG_FLAC` | ➖ | Opus, Vorbis; FLAC |
| `WAV`, `AIFF` | ➖ | 16-bit PCM |
| `CAF` | ➖ | ALAC, 16-bit PCM |
| `ADTS` | ➖ | AAC |
| `MP3`, `FLAC`, `AMR` | ➖ | The named codec |
| `MPEG_TS` | H.264, HEVC | AAC, MP3, Opus |
| `SRT`, `WEBVTT`, `ASS`, `SSA`, `TTML` | ➖ | ➖ |

The subtitle outputs write text cues. Bitmap subtitles are copied into a container that carries them and left out otherwise.

</details>

## Known limits

### Codecs and artifacts

- Core has no image codec: `Images.decode` throws `MediaException.Unsupported` until you add an image artifact.
- With core alone, writers and transcodes encode only PCM, raw video and text subtitles.
- Without `smalt-mpeg` (the AAC decoder), demuxers cannot detect implicit HE-AAC (MP4, Matroska, ADTS, CAF, MPEG-TS), so they report the AAC core rate.

### Containers

- Seeking in MPEG-TS needs a source of known size.
- Write HLS and DASH through `Packager`: `Containers.openMuxer` rejects them.
- `Mp4Remuxer` reads MP4, Matroska, MPEG-TS and Ogg, and fails on codecs MP4 cannot carry; a track a chained Ogg file starts while it is read keeps no track tags.
- TAK files are refused (`MediaException.Unsupported`): the format has no public specification.

<details>
<summary><b>More container limits</b></summary>

- An MP4 without fast start needs a seekable sink.
- CAF with variable-size packets (every codec but PCM) needs a seekable sink.
- CAF writes FLAC with its metadata blocks in a `dfLa` magic cookie, and AMR-NB as `samr` and AMR-WB as `sawb` (no magic cookie).
- Matroska timestamps keep the file's timestamp scale (1 ms by default).
- A track's BCP 47 language tag (`Track.languageTag()`, such as `en-US`) is read and written as Matroska `LanguageBCP47` and as the MP4/MOV `elng` box; other containers keep the ISO 639-2 code only.
- WebM drops the Dolby Vision mapping and keeps the base layer.
- Ogg Skeleton output has no keyframe `index` packets; on a stream its `fishead` leaves the segment length and content offset 0.
- MP4 subsegment index (`ssix`) and level assignment (`leva`) boxes are read but not written: the muxers have no
  way to assign samples to levels.
- MPEG-TS drops scrambled packets: there is no descrambling.
- A TS read once from a stream of unknown size, or one past its memory budget, leaves out a stream that a later program table (PMT) adds.
- The MPEG-TS demuxer reads the Blu-ray TrueHD stream type (`0x83`) as unidentified audio, one PES packet per packet.
- An Ogg file read once from a stream seeks forward only.
- Subtitle files hold one track each.

</details>

### Tags

- MPEG-TS holds track tags and the service name and provider of its program, edited in place; its other text tags, such as the artist, are ignored. An edit that outgrows the PMT or SDT packets is rejected, and a stream without an SDT cannot get a title or publisher by an edit (the muxer writes one).
- CAF holds text entries and chapters only: a write with pictures, attachments, XMP or track tags is rejected; a write that changes the chapters replaces the `mark`, `regn` and `strg` chunks with one region per top-level chapter.
- A FLAC write drops the ID3v2 tags FLAC does not define; their fields and pictures move to the Vorbis comments and `PICTURE` blocks. A Lyrics3 block is updated, never added.
- `TagEditor` does not edit subtitle files. Subtitle muxers: SSA/ASS stores the `title` and the descriptive `[Script Info]` fields (`Original Script`, `Update Details`, ...), TTML the `title`, `description` and `copyright` as `ttm:title`, `ttm:desc` and `ttm:copyright`; WebVTT and SubRip have no metadata fields and store no tags.
- WebM keeps chapters of the default edition only, without skip types, and takes no new attachments or pictures.
- Matroska `TagBinary` values are not text tags: `MatroskaDemuxer.binaryMetadata` and `binaryTrackMetadata` read them, and the tag editor reads the global ones as `MediaTags.matroskaTags` and keeps those of track tags as they are. A rewrite keeps the `TagLanguage` and `TagLanguageBCP47` of the text entries it writes back unchanged; a new or changed value is written as `und`, and the other language versions of a name (`TagDefault` 0) are Matroska tags and keep theirs.
- An in-place edit can leave a file inconsistent if the process dies. `TagWriteOptions` with `inPlace(false)` always rewrites to a temporary file.
- A rewrite replaces the file with the temporary file: it keeps the POSIX permissions (and the owner and group where the process may set them) and edits the file a symbolic link points to, but a hard link to the old file keeps the old tags.
- Editing one file from several threads at once is not safe.

### Transcoding

- Speed must be between 0.1 and 10, and any speed other than 1 re-encodes audio and video.
- Copied streams start at a key frame (video) or packet (audio). The cut is exact only in MP4, MOV and M4A (edit lists), or for PCM.
- Shortening pauses with `SilenceTrim` needs an audio-only output.
- `Fade.out(duration)` needs a known output end: a range or a declared input duration.
- Transcoding copies timed metadata only as ID3 into MP4, QuickTime and fragmented MP4, and as ID3, KLV and SCTE 35 into MPEG-TS, and drops it when it changes the speed or cuts parts out; other data tracks (QuickTime `mebx`, GoPro `gpmd`) are left out.

### Streaming

- `Packager` never re-encodes. It cuts video segments only at key frames.
- Every HLS playlist declares one target duration: the declared one, or else the segment duration rounded to whole seconds (the longest segment, on demand). Segments end at the last key frame that keeps them within it, so they are shorter when key frames are irregular, and key frames must be less than the target plus half a second apart: otherwise an event, a live presentation or a declared target fails with `MediaException.Unsupported` when the segment reaches that length. A low-latency segment, whose parts are published as they are written, ends early only when the longest interval between key frames so far could overrun, so a longer interval than any before can fail it too; declare a longer target for sparse or irregular key frames.
- DASH needs CMAF or WebM segments: MPEG-TS and packed audio segments are HLS only, WebM segments DASH only.
- Encryption uses clear keys. DRM key servers and the data of their `pssh` boxes are up to you.
- Reading a remote presentation needs `DataReferenceResolver.http`. Without `HlsDemuxerOptions.variantSelector` or `DashDemuxerOptions.representationSelector`, every variant or representation is read in full. A live playlist or dynamic manifest is read as far as it is listed unless `HlsDemuxerOptions.followLive` or `DashDemuxerOptions.followLive` follows it; a followed presentation cannot seek.

<details>
<summary><b>More streaming limits</b></summary>

- `AES_128` is HLS only: not with DASH, `segmentIndex` or trick play.
- `SAMPLE_AES_CTR` is CMAF and WebM only (WebM encryption, AES-CTR); `SAMPLE_AES` is not for WebM. SAMPLE-AES in MPEG-TS carries H.264, AAC, AC-3 and E-AC-3 only, and in packed audio AAC, AC-3 and E-AC-3.
- Packed audio and WebM segments carry no event messages in band, and MPEG-TS segments only SCTE-35 splice information and ID3 timed metadata; the subtitle renditions of a WebM presentation are CMAF text tracks.
- Subtitle renditions take text codecs only, and are never encrypted.
- Next to audio renditions, a variant must have video, and it carries video only.
- HLS: SAMPLE-AES packed audio is decrypted for ADTS, AC-3 and E-AC-3 (Apple defines no SAMPLE-AES for MPEG audio, which is refused); its audio setup information gives the codec, the priming and the HE-AAC configuration. WebVTT segments under a SAMPLE-AES key are read as they are, since sample encryption covers no text; AES-128 WebVTT segments are decrypted.
- HLS: a followed live playlist keeps the tracks its first segments have; a track of a new kind or codec that a later segment adds is left out. Partial segments are read for fragmented MP4 not encrypted with AES-128; transport stream playlists are followed segment by segment. Renditions are not switched (`EXT-X-RENDITION-REPORT` is not used), and delta updates (`_HLS_skip`) are not requested.
- Encrypted passthrough cannot describe a sample protected with several keys (ISO/IEC 23001-7:2023 multi-key), and a copy marks the clear samples of a protected track with a `seig` group, which ffmpeg does not read.
- A progressive MP4 does not encrypt PCM, whose samples are single frames.
- DASH: adaptation sets and representations with an `EssentialProperty` other than the CICP colour description are skipped. `$SubNumber$` counts from 1, as ISO/IEC 23009-1:2022 and the CTA WAVE vectors do (the 2026 edition counts from 0). A followed manifest keeps the tracks its first segments have, as HLS does, is timed by the clock of the options as its `UTCTiming` corrects it (the `direct`, `http-xsdate` and `http-iso` schemes; `http-head` and NTP are not read), and does not apply MPD patches.
- Period starts need segments addressed by template or list: not with `segmentIndex`.
- An event listed in the manifest carries its message as text: binary messages other than SCTE-35 go in band, since the current ISO/IEC 23009-1 schema prohibits the `contentEncoding` attribute that carried them (the DASH demuxer still decodes it). HLS date ranges need a program date and time; an event other than SCTE-35 carries its value and data in `X-EVENT-VALUE` and `X-EVENT-DATA`.
- Low latency needs an event or live presentation of CMAF segments, not AES-128; its parts must be at least about seven frames long (each part but the last of a segment lasts 85% of the part target or more). Subtitle renditions and trick play stay whole segments. A low-latency DASH timeline lists the completed segments only. The clock of a dynamic DASH manifest is a `urn:mpeg:dash:utc:direct:2014` `UTCTiming` of its publish time unless `PackagingOptions.Builder.timeSources` names HTTP time sources (`http-xsdate`, `http-iso`), which the DASH-IF low-latency profile requires: without them a low-latency manifest declares that profile but does not conform to its clock rule. Time sources put the availability times on UTC, so they suit a presentation packaged as it is produced, whose program date and time, if any, is the wall-clock time of its media time zero. `LowLatencyPlaylists` offers no delta updates (`_HLS_skip`).
- Content steering writes the files once: serving them on every pathway, and the steering server's manifest, are up to the application. Closed captions are declared, not detected: the caption data stays in the video as it is.

</details>

### Subtitles

- Bitmap subtitles never become text (no OCR): a transcode copies them or leaves them out.
- Captions are copied, or converted to text when the output cannot carry them.
- `CaptionEncoder` lays a caption out in rows of 32 columns: CEA-608 colors are the nearest of its seven, and a character no CEA-608 set has is sent as its base letter or a space; CEA-708 positions are the cue's alignment, not its exact position. A caption shows late when the line 21 or DTVCC bandwidth before it is taken.
- `SubtitleTranscodeOptions.closedCaptions` extracts the captions of H.264, HEVC, VVC, MPEG-1/2 and AV1 video as text; Smalt decodes no VVC or MPEG-1/2 video, so a transcode extracts theirs only when the video is copied or left out (`CaptionExtractor` reads them from the packets).
- TTML styles that only a renderer applies (`tts:fontVariant`, `tts:shear`, `tts:textCombine`, `tts:textEmphasis`, ruby styles, `tts:writingMode`, `tts:lineHeight`, `tts:padding`, `tts:luminanceGain`, `tts:disparity`, `tts:direction`, `tts:unicodeBidi`, `itts:fillLineGap`, `ebutts:linePadding`, `ebutts:multiRowAlign`) do not reach cue text, though the bidirectional algorithm still orders the text; a cue keeps the first of several text shadows, and the blur of a shadow is not written as ASS. A TTML karaoke cue is written with each syllable shown from the time it is sung. IMSC image profile images are PNG datastreams, decoded by core; images stored beside a TTML file need `SubtitleReaderOptions.dataReferences`. TTML is written as text only (no image profile output). Under the `clock` time base the cue times are the clock times of the document, seconds since the midnight of its `ttp:clockMode` clock; the frames and the `f` metric, an error there, are no time expressions.
- The renderer draws ASS cues as libass does (styles, every override tag, drawings, clips, karaoke, animations, effects, layers, collisions and `@` vertical fonts; checked against libass renderings), with TrueType, CFF and CFF2 fonts, the track's attached fonts and fallback fonts, the bidirectional algorithm and HarfBuzz's shaping (GSUB, GPOS, `kern`, Arabic joining, the syllable reordering of the Indic, Khmer, Myanmar, Thai, Lao and Universal Shaping Engine scripts, the Hangul jamo features, Hebrew mark order, automatic fractions and variation sequences from `cmap` format 14; for fonts that lack the layout tables, HarfBuzz's fallbacks: marks placed by combining class without `GPOS`, Arabic presentation forms (or the Windows-1256 glyph layout) without Arabic `GSUB`, Hebrew presentation forms, the Thai private-use glyphs without Thai `GSUB`, and the width of the spaces a font lacks; checked against HarfBuzz). Fonts are not hinted, as libass draws them by default. Burned in, ASS colors reach Y'CbCr video through the script's `YCbCr Matrix` (TV.601 when missing), as libass documents.
- WebVTT `vertical` cues are laid out in columns of the horizontal glyph forms, each upright in a square cell: vertical alternates (`vert`) are not applied, so CJK punctuation and brackets keep their horizontal forms; there is no underline or strikeout, and such cues are placed outside regions and not stacked.
- WebVTT `::cue` style sheets give colors, bold, italic, underline, strikeout, font family and size, `opacity`, `visibility`, `text-shadow` (its first shadow), and `:past`/`:future` by the drawing time: the other CSS properties (`outline`, which outlines the cue box rather than the glyphs, `line-height`, `white-space`, `text-combine-upright`, `ruby-position`) are not applied; selectors take the descendant, child and sibling combinators. The cues of a region stack at its bottom and the lines above it are hidden; a scroll region is drawn without its transition.
- Charset detection without a byte order mark recognizes UTF-8, UTF-16, Shift_JIS, EUC-JP, EUC-KR, GBK, Big5, Windows-1251 and KOI8-R, and reads anything else as Windows-1252; set `charset` for the others (Windows-1250, 1253, 1254, 1255, 1256, Thai).
- The renderer uses the fonts of `SubtitleStyle` and those attached to the track, never the system's: a font an ASS script names but does not attach is drawn with a supplied face that covers the characters.

### Audio

- `SampleFormat.INTEGER` and `DOUBLE` keep the codec's rate and layout: only `FLOAT` output is resampled and remixed.
- `ChannelMixer` renders ambisonics from the first-order components only, with no binaural output.
- `AudioReader.seek` stays sample-exact by restarting in the state a decode from the start has. MPEG audio and ADTS files of up to 64 MiB and WAV, AIFF, CAF, FLAC and AMR files, whose timestamps count samples, seek at the same cost anywhere; elsewhere timestamps are trusted only once the packets are shown to start where they put them, which an MP4 file's sample table shows for AAC and ALAC without reading media data. Otherwise the first seek past what the reader has read reads the track up to the target (decoding it for FLAC, ALAC and AAC in Matroska, WebM, MPEG-TS, HLS and DASH, which round their timestamps, and where the timestamps do not hold), and a seek within it is as cheap as elsewhere. In those containers codecs other than PCM, MP3, Vorbis, FLAC, ALAC and AAC decode from the start of the track, as they do elsewhere when the timestamps do not hold. MPEG audio and ADTS streams over 64 MiB, and AC-3 ones in WAV files and HLS packed audio, whose seeks estimate where they land, go on from what the reader decoded when the target lies less than 30 seconds ahead (any distance on a stream read once) and otherwise restart at the start of the track (replaying only MP3 frame headers). AAC decodes from the start, as USAC and AAC Main, LTP and LD do, when its first packets or those the reader decoded show spectral band replication, parametric stereo, MPEG-D DRC or a program configuration in the stream, and in a container that rounds its timestamps it decodes from the last state before its noise substitution first draws noise: such a seek takes longer the later the target. On a stream read once, a seek that needs bytes the stream released fails with `MediaException.Unsupported`, and a seek ahead keeps the packets it passes until it ends, failing with `MediaException.LimitExceeded` past `MediaLimits.maxBytes()` of them.
- `AudioStreamDecoder` queues the silence of a gap as its length, not its samples; a gap whose silence would take more bytes than the `MediaLimits` buffer size fails with `MediaException.LimitExceeded`.

### Images, color and video

- A PQ or HLG profile converts only to or from one other profile: no longer chains, no proofing.
- HLG converts through the BT.2100 reference display of 1000 cd/m2, whatever display the content was graded on.
- Frame side data (`VideoFrame.sideData()`) carries per-frame HDR10+ and Dolby Vision RPU metadata, active format,
  bars, pan-scan rectangles and time codes as the decoders report them. A transcode passes the closed captions of
  the decoded frames to the encoder, and, while each output frame is one input frame (no frame rate conversion,
  pulldown or deinterlacing), the time codes, the active format and bars of a picture whose geometry it keeps, the
  HDR10+ metadata of a picture whose color it keeps, and the Dolby Vision RPU of one that keeps both; pan-scan
  rectangles are not passed.
- Alpha coded as a second stream (VP8, VP9) survives only in Matroska and WebM. A transcode to any other output flattens it.
- Seeking backward in an animation (GIF, APNG, animated WebP) composes its frames again from the first one.

### I/O and runtime

- A source read from an `InputStream` keeps 16 MiB in memory, then spills to an encrypted temporary file.
- With `StreamSourceOptions.memoryOnly()`, a read past the memory budget fails with a `MemoryBudgetExceededException`, an `IOException`.
- A read that runs past the end of a source fails with an `EOFException` from the source, or, in memory (the `byte[]` methods), with `MediaException.Malformed`.
- Codec work stops when its thread is interrupted. A codec call, a `byte[]` method and a method that reads a source or writes a sink check the interrupt status when they start and at every unit of work (a row or tile of a picture, a band, a picture of a group, a block of samples); the helper threads stop at their next unit, the call waits for them and throws `InterruptedException` with the status clear, so nothing Smalt started still runs. An interrupted codec call has no effect, so it can be made again and gives the same output; an interrupted encoder `finish()` keeps the packets it completed and goes on with the rest when called again. An interrupt that arrives after the last check leaves the call complete and the status set. Pure processing (`ImageOps`, `ColorTransform.transform`, resampling, loudness over decoded samples) does not declare `InterruptedException` and runs to its end.
- `TranscodeJob.cancel()`, from any thread, stops a running job within such a unit too, and `run()` returns `TranscodeOutcome.Canceled`. It does not interrupt the thread, so a wait for a source or sink ends first; interrupt the thread to end that wait as well, with `InterruptedException`.
- An HTTP server without range support gives a forward-only source.
- Image work uses a shared pool of helper threads; `-Dsmalt.threads=N` caps it, and `1` runs on the calling thread.
- On Windows the SIMD kernels are opt-in with `-Dsmalt.simd=true` ([JDK-8365196](https://bugs.openjdk.org/browse/JDK-8365196)).
- Kernels written for 256-bit vectors run scalar on narrower hardware: NEON, SVE-128 and x86 without AVX2.

Default `MediaLimits` for untrusted input:

| Limit | Default |
|---|---|
| Side | 16384 px |
| Pixels | 128 Mi |
| Frames | 1,000,000 |
| Channels | 64 |
| Buffer | 1 GiB |
| Entries (tracks, playlist segments, tag values, elements of a structure) | 1,048,576 |
| Depth (nesting) | 64 |

The frame cap counts video samples: an MP4 with more than a million video frames (4.6 hours at 60 frames per
second) needs `MediaLimits.builder().maxFrames(...)`.

## API map

| Task | Start with | Package (`com.github.auties00.` omitted) |
|---|---|---|
| Describe a file | `Media.probe` | `smalt` |
| Read and write bytes in memory, files, streams or HTTP | `MediaSource.of`, `MediaSink.of`, `MemoryMediaSource` | `smalt.io` |
| Read and write packets | `Containers.openDemuxer`, `Containers.openMuxer` | `smalt.container` |
| Remux to MP4 | `Mp4Remuxer.remux` | `smalt.container.mp4` |
| Convert, trim, join, speed up, fade | `Transcoder.transcode`, `Transcoder.concatFiles` | `smalt.transcode` |
| Edit tags and XMP | `TagEditor`, `MediaTags`, `XmpPacket` | `smalt.metadata` |
| Decode and encode images (needs an image artifact) | `Images.decode`, `Images.encode` | `smalt.image` |
| Resize, crop, filter, adjust, composite | `ImageOps`, `ImageFilters`, `ImageAdjustments`, `ImageCompositing` | `smalt.image.ops` |
| ICC color management and HDR tone mapping | `ColorProfile`, `ColorTransform` | `smalt.image.color` |
| HDR gain maps | `GainMaps.apply`, `GainMaps.compute` | `smalt.image.gainmap` |
| Read and write audio samples | `AudioReader`, `AudioWriter` | `smalt.audio` |
| Resample, mix, filter, stretch | `Resampler`, `ChannelMixer`, `Biquad`, `TimeStretcher` | `smalt.audio.process` |
| Loudness, ReplayGain, silence | `Loudness`, `LoudnessMeter`, `ReplayGain` | `smalt.audio.loudness` |
| Read and write video frames | `VideoReader`, `VideoWriter` | `smalt.video` |
| Thumbnails and waveforms | `Thumbnails`, `Waveform` | `smalt.preview` |
| Read, write, convert and render subtitles | `Subtitles`, `SubtitleReader`, `SubtitleRenderer` | `smalt.subtitle` |
| Package HLS and DASH | `Packager` | `smalt.container.packaging` |
| Bound untrusted input, inspect SIMD and threads | `MediaLimits`, `MediaRuntime` | `smalt` |

Images and every codec except PCM and raw video need a codec artifact.

## Plug in a codec

Implement a provider from `smalt.spi` and declare it with `provides` in `module-info.java`, or in a `META-INF/services` entry; the registries find it through `ServiceLoader`.

| Provider | Registry it feeds |
|---|---|
| `ImageCodecProvider` | `Images` |
| `AudioCodecProvider` | `AudioDecoders`, `AudioEncoders` |
| `VideoCodecProvider` | `VideoDecoders`, `VideoEncoders` |
| `ContainerProvider` | `Containers`, `Media.probe`, `TagEditor` |
