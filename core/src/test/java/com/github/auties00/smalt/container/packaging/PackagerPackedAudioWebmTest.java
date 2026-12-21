package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.container.Containers;
import com.github.auties00.smalt.container.DecryptionKeys;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.container.DemuxerOptions;
import com.github.auties00.smalt.container.dash.DashDemuxer;
import com.github.auties00.smalt.container.hls.HlsDemuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.validate.Validators;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Track;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Packages HLS packed audio (RFC 8216 clause 3.4) and DASH WebM segments, and reads them back: ffmpeg must play the
 * master playlist or manifest through without a warning and read every frame, and ffmpeg's packets of each stream
 * must be those it reads from the source file, by their MD5; Smalt's HLS and DASH demuxers must read the packets of
 * the source, clear or encrypted (HLS SAMPLE-AES and AES-128 packed audio, which ffmpeg decrypts too, and WebM
 * encryption). The playlists, manifests and segments pass the test kit's HLS and DASH validators (packed audio and
 * WebM segments included), and the segments are checked against their formats: each packed audio segment opens with
 * the ID3 tag of its MPEG-2 timestamp, which follows the playlist durations, each WebM media segment with a cluster.
 */
@DisplayName("HLS packed audio and DASH WebM packaging")
class PackagerPackedAudioWebmTest {
    private static final Path OUTPUT = Path.of("target", "packaging-packed-webm");
    private static final byte[] KEY = HexFormat.of().parseHex("00112233445566778899aabbccddeeff");
    private static final byte[] KEY_ID = HexFormat.of().parseHex("0f0e0d0c0b0a09080706050403020100");
    private static final long SEGMENT_MICROS = 2_000_000;

    private static Path h264(String size, String rate) throws IOException {
        return Fixtures.ffmpeg("mp4", List.of(
                "-f", "lavfi", "-i", "testsrc2=size=" + size + ":rate=30:duration=7",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=7"),
                List.of("-c:v", "libx264", "-b:v", rate, "-g", "30", "-keyint_min", "30", "-sc_threshold", "0",
                        "-bf", "2", "-c:a", "aac", "-ac", "2", "-b:a", "96k"));
    }

    private static Path vp9(String size, String rate) throws IOException {
        return Fixtures.ffmpeg("webm", List.of(
                "-f", "lavfi", "-i", "testsrc2=size=" + size + ":rate=30:duration=7",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=7"),
                List.of("-c:v", "libvpx-vp9", "-b:v", rate, "-g", "30", "-keyint_min", "30", "-deadline", "realtime",
                        "-cpu-used", "8", "-c:a", "libopus", "-ac", "2", "-b:a", "64k"));
    }

    private static PackagingResult pack(Path directory, PackagingOptions options, Path... inputs) throws IOException,
            MediaException, InterruptedException {
        deleteAll(directory);
        var sources = new ArrayList<MediaSource>();
        try {
            var renditions = new ArrayList<Rendition>();
            for (var index = 0; index < inputs.length; index++) {
                var source = MediaSource.of(inputs[index]);
                sources.add(source);
                renditions.add(Rendition.of("v" + index, source));
            }
            return Packager.pack(renditions, PackageOutput.directory(directory),
                    options.toBuilder().segmentMicros(SEGMENT_MICROS).build());
        } finally {
            for (var element : sources) {
                element.close();
            }
        }
    }

    private static void deleteAll(Path directory) throws IOException {
        if (Files.isDirectory(directory)) {
            try (var files = Files.list(directory)) {
                for (var file : files.toList()) {
                    Files.delete(file);
                }
            }
        }
    }

    private static byte[] bytes(Path file) throws IOException {
        return Files.readAllBytes(file);
    }

    /**
     * Runs ffmpeg on a file, playlist or manifest, decoding every stream, and returns what it printed at a level.
     */
    private static String ffmpegLog(Path manifest, String level) throws IOException {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var command = new ArrayList<>(List.of(Oracle.find(Oracle.Tool.FFMPEG).orElseThrow().toString(), "-hide_banner",
                "-nostdin", "-v", level, "-xerror"));
        command.addAll(input(manifest));
        command.addAll(List.of("-map", "0", "-f", "null", "-"));
        try {
            var process = new ProcessBuilder(command).redirectErrorStream(true).start();
            process.getOutputStream().close();
            var output = new ByteArrayOutputStream();
            process.getInputStream().transferTo(output);
            assertTrue(process.waitFor(5, TimeUnit.MINUTES), "ffmpeg timed out");
            var text = output.toString(StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), "ffmpeg failed:\n" + text);
            return text;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    /**
     * Returns the ffmpeg options that open a file: an HLS playlist may name segments of any extension.
     */
    private static List<String> input(Path file) {
        var path = file.toAbsolutePath().toString().replace('\\', '/');
        return path.endsWith(".m3u8") ? List.of("-allowed_extensions", "ALL", "-i", path) : List.of("-i", path);
    }

    /**
     * Returns the kinds of message ffmpeg prints at warning level reading a file: each message without the context
     * that prefixes it and without the repetition notes.
     */
    private static Set<String> warningKinds(Path file) throws IOException {
        var kinds = new TreeSet<String>();
        for (var line : ffmpegLog(file, "warning").split("\\R")) {
            var message = line.replaceFirst("^\\[[^\\]]* @ [0-9a-fA-Fx]+] ", "").trim();
            if (!message.isEmpty() && !message.startsWith("Last message repeated")) {
                kinds.add(message);
            }
        }
        return kinds;
    }

    /**
     * Asserts that ffmpeg reads a playlist or manifest without a warning its sources do not give it too (an encoder
     * may write packets its parser warns about).
     */
    private static void assertNoNewWarnings(Path manifest, Path... sources) throws IOException {
        var allowed = new TreeSet<String>();
        for (var source : sources) {
            allowed.addAll(warningKinds(source));
        }
        var found = warningKinds(manifest);
        found.removeAll(allowed);
        assertTrue(found.isEmpty(), "ffmpeg warns of " + found);
    }

    /**
     * Returns the MD5 of each packet ffmpeg reads of one stream of a file, playlist or manifest.
     */
    private static List<String> ffmpegPackets(Path file, String stream) throws IOException {
        return ffmpegPackets(file, stream, List.of());
    }

    /**
     * Returns the MD5 of each packet ffmpeg reads of one stream of a file, playlist or manifest, through extra
     * output options such as a bitstream filter.
     */
    private static List<String> ffmpegPackets(Path file, String stream, List<String> extra) throws IOException {
        Oracle.assume(Oracle.Tool.FFMPEG);
        var arguments = new ArrayList<>(List.of("-v", "error"));
        arguments.addAll(input(file));
        arguments.addAll(List.of("-map", stream, "-c", "copy"));
        arguments.addAll(extra);
        arguments.addAll(List.of("-f", "framemd5", "-"));
        var output = new String(Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(2), arguments),
                StandardCharsets.UTF_8);
        var result = new ArrayList<String>();
        for (var line : output.split("\\R")) {
            if (!line.isBlank() && !line.startsWith("#")) {
                result.add(line.split(",")[5].trim());
            }
        }
        return result;
    }

    /**
     * Checks the ID3 timestamps of the packed audio segments of a media playlist: each segment's is the first one's
     * plus the durations the playlist lists before it, in 90 kHz ticks.
     */
    private static void assertSegmentTimestamps(Path directory, String playlistName) throws IOException {
        var lines = new String(bytes(directory.resolve(playlistName)), StandardCharsets.UTF_8).split("\n");
        var elapsed = 0.0;
        var duration = 0.0;
        Long first = null;
        for (var line : lines) {
            if (line.startsWith("#EXTINF:")) {
                duration = Double.parseDouble(line.substring(8, line.indexOf(',')));
            } else if (!line.isBlank() && !line.startsWith("#")) {
                var stamp = timestamp(bytes(directory.resolve(line)));
                if (first == null) {
                    first = stamp;
                }
                assertEquals(first + Math.round(elapsed * 90_000), stamp, 1, line);
                elapsed += duration;
            }
        }
        assertTrue(first != null, "no segment");
    }

    /**
     * Returns the MPEG-2 timestamp in the ID3 tag that opens a packed audio segment.
     */
    private static long timestamp(byte[] segment) {
        var size = (segment[6] & 0x7F) << 21 | (segment[7] & 0x7F) << 14 | (segment[8] & 0x7F) << 7 | segment[9] & 0x7F;
        var owner = "com.apple.streaming.transportStreamTimestamp\0".getBytes(StandardCharsets.ISO_8859_1);
        var at = indexOf(Arrays.copyOf(segment, 10 + size), owner);
        assertTrue(at > 0, "no timestamp frame");
        var value = 0L;
        for (var index = 0; index < 8; index++) {
            value = value << 8 | segment[at + owner.length + index] & 0xFF;
        }
        return value;
    }

    /**
     * The packets a demuxer reads of the first track of each codec, timed in microseconds, by codec.
     */
    private static Map<Codec, List<Packet>> packets(Demuxer demuxer) throws IOException, MediaException,
            InterruptedException {
        var tracks = new LinkedHashMap<Integer, Track>();
        var first = new LinkedHashMap<Codec, Integer>();
        for (var track : demuxer.tracks()) {
            tracks.put(track.id(), track);
            first.putIfAbsent(track.codec(), track.id());
        }
        var result = new LinkedHashMap<Codec, List<Packet>>();
        for (var packet = demuxer.read(); packet != null; packet = demuxer.read()) {
            var track = tracks.get(packet.trackId());
            if (first.get(track.codec()) != track.id()) {
                continue;
            }
            result.computeIfAbsent(track.codec(), ignored -> new ArrayList<>()).add(packet.withTiming(
                    micros(track, packet.pts()), micros(track, packet.dts()), Packet.UNKNOWN_DURATION));
        }
        return result;
    }

    private static long micros(Track track, long time) {
        return time == Packet.NO_TIMESTAMP ? time : track.timeBase().toMicros(time);
    }

    private static Map<Codec, List<Packet>> source(Path file) throws IOException, MediaException, InterruptedException {
        try (var source = MediaSource.of(file); var demuxer = Containers.openDemuxer(source)) {
            return packets(demuxer);
        }
    }

    private static DemuxerOptions options(Path directory, DecryptionKeys keys) {
        var builder = DemuxerOptions.builder().dataReferences(DataReferenceResolver.directory(directory));
        if (keys != null) {
            builder.decryptionKeys(keys);
        }
        return builder.build();
    }

    /**
     * Asserts that a stream read back holds the packets of the source, their data and their presentation times to
     * within a tolerance, shifted by the time of the source's first packet.
     */
    private static void assertSamePackets(String label, List<Packet> expected, List<Packet> actual, long tolerance) {
        assertEquals(expected.size(), actual.size(), label + " packets");
        var shift = actual.getFirst().pts() - expected.getFirst().pts();
        for (var index = 0; index < expected.size(); index++) {
            assertArrayEquals(expected.get(index).data(), actual.get(index).data(), label + " packet " + index);
            assertEquals(expected.get(index).pts() + shift, actual.get(index).pts(), tolerance,
                    label + " packet " + index);
        }
    }

    @Nested
    @DisplayName("HLS packed audio")
    class PackedAudio {
        @Test
        @DisplayName("writes TS video and packed AAC audio groups that ffmpeg and the HLS demuxer read in full")
        void variants() throws IOException, MediaException, InterruptedException {
            var high = h264("320x240", "400k");
            var low = h264("160x120", "150k");
            var directory = OUTPUT.resolve("packed-variants");
            var result = pack(directory, PackagingOptions.hlsPackedAudio(), high, low);
            var master = directory.resolve(result.masterPlaylist().orElseThrow());
            var text = new String(bytes(master), StandardCharsets.UTF_8);
            assertTrue(text.contains("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio_v0\"")
                    && text.contains("AUDIO=\"audio_v0\""), text);
            assertTrue(text.contains("CODECS=\"avc1.") && text.contains(",mp4a.40.2\""), text);
            assertEquals(4, result.streams().size());
            for (var stream : result.streams()) {
                var kind = stream.codecs().getFirst() == Codec.AAC ? PackagedStream.Format.PACKED_AUDIO
                        : PackagedStream.Format.TRANSPORT_STREAM;
                assertEquals(kind, stream.format(), stream.name());
            }
            for (var file : result.files()) {
                if (file.endsWith(".aac")) {
                    assertPackedSegment(bytes(directory.resolve(file)));
                }
            }
            Validators.assertValidHls(master);
            assertNoNewWarnings(master, high, low);
            var source = source(high);
            for (var variant : List.of("v0", "v1")) {
                assertSegmentTimestamps(directory, variant + "_audio.m3u8");
                // the ADTS headers are stripped so that the access units compare with the MP4 samples
                assertEquals(ffmpegPackets(variant.equals("v0") ? high : low, "0:a:0"),
                        ffmpegPackets(directory.resolve(variant + "_audio.m3u8"), "0:a:0",
                                List.of("-bsf:a", "aac_adtstoasc")), variant);
            }
            try (var demuxer = new HlsDemuxer(MediaSource.of(directory.resolve("v0_audio.m3u8")),
                    options(directory, null))) {
                assertSamePackets("aac", source.get(Codec.AAC), packets(demuxer).get(Codec.AAC), 0);
            }
            // the audio and the video of a variant stay on one timeline: the MPEG-2 timestamps of the ID3 tags and
            // of the transport stream segments share their origin
            var variantMaster = "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"a\",URI=\"v0_audio.m3u8\"\n"
                    + "#EXT-X-STREAM-INF:BANDWIDTH=1,AUDIO=\"a\"\nv0_video.m3u8\n";
            try (var demuxer = new HlsDemuxer(MediaSource.of(variantMaster.getBytes(StandardCharsets.UTF_8)),
                    options(directory, null))) {
                var read = packets(demuxer);
                // the transport stream carries the parameter sets in band: the video is compared by its timing
                var video = read.get(Codec.H264);
                assertEquals(source.get(Codec.H264).size(), video.size());
                var shift = video.getFirst().pts() - source.get(Codec.H264).getFirst().pts();
                for (var index = 0; index < video.size(); index++) {
                    assertEquals(source.get(Codec.H264).get(index).pts() + shift, video.get(index).pts(), 12,
                            "h264 packet " + index);
                }
                var audioStart = read.get(Codec.AAC).getFirst().pts() - source.get(Codec.AAC).getFirst().pts();
                var videoStart = read.get(Codec.H264).getFirst().pts() - source.get(Codec.H264).getFirst().pts();
                assertEquals(videoStart, audioStart, 12, "the audio and video origins");
            }
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"ac3", "eac3", "libmp3lame"})
        @DisplayName("writes AC-3, E-AC-3 and MP3 packed audio that ffmpeg reads to the source's packets")
        void codecs(String encoder) throws IOException, MediaException, InterruptedException {
            var input = Fixtures.tone(encoder.equals("libmp3lame") ? "mp3" : "mka", 440, 48_000, 2, 5,
                    List.of("-c:a", encoder));
            var directory = OUTPUT.resolve("packed-" + encoder);
            var result = pack(directory, PackagingOptions.hlsPackedAudio(), input);
            var stream = result.streams().getFirst();
            assertEquals(PackagedStream.Format.PACKED_AUDIO, stream.format());
            var extension = switch (encoder) {
                case "ac3" -> ".ac3";
                case "eac3" -> ".ec3";
                default -> ".mp3";
            };
            assertTrue(result.files().stream().anyMatch(file -> file.endsWith("_00001" + extension)),
                    result.files().toString());
            var master = directory.resolve(result.masterPlaylist().orElseThrow());
            Validators.assertValidHls(master);
            assertSegmentTimestamps(directory, stream.playlist().orElseThrow());
            if (encoder.equals("libmp3lame")) {
                // ffmpeg's HLS demuxer times the two MP3 frames around a segment boundary from the wrong tag and
                // reports the timestamps going back (ffmpeg 8.0): each segment read alone has the frames its
                // EXTINF lasts and the tags follow those durations, checked above, and the frames are the source's
                // in order, checked below; the report is the only error
                for (var line : ffmpegLog(master, "error").split("\\R")) {
                    assertTrue(line.isBlank() || line.contains("non monotonically increasing dts"), line);
                }
                for (var segment : result.files()) {
                    if (segment.endsWith(".mp3")) {
                        assertTrue(ffmpegLog(directory.resolve(segment), "error").isBlank(), segment);
                    }
                }
            } else {
                assertNoNewWarnings(master, input);
            }
            assertEquals(ffmpegPackets(input, "0:a:0"), ffmpegPackets(master, "0:a:0"));
            try (var demuxer = new HlsDemuxer(MediaSource.of(master), options(directory, null))) {
                var source = source(input);
                var codec = source.keySet().iterator().next();
                assertSamePackets(encoder, source.get(codec), packets(demuxer).get(codec), 0);
            }
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"sample-aes", "sample-aes-ac3", "aes-128", "byte-ranges"})
        @DisplayName("encrypts packed audio, which ffmpeg and the HLS demuxer decrypt to the clear packets")
        void encrypted(String mode) throws IOException, MediaException, InterruptedException {
            var input = mode.endsWith("ac3") ? Fixtures.tone("mka", 440, 48_000, 2, 5, List.of("-c:a", "ac3"))
                    : Fixtures.tone("m4a", 440, 48_000, 2, 5, List.of("-c:a", "aac"));
            var options = switch (mode) {
                case "aes-128" -> PackagingOptions.hlsPackedAudio().toBuilder().encryption(PackagingEncryption
                        .forAes128(KEY, "k.bin").toBuilder().keyFileName("k.bin").build()).build();
                case "byte-ranges" -> PackagingOptions.hlsPackedAudio().toBuilder().byteRanges(true).build();
                default -> PackagingOptions.hlsPackedAudio().toBuilder().encryption(PackagingEncryption
                        .forSampleAes(KEY_ID, KEY, "k.bin").toBuilder().noKeyId().keyFileName("k.bin").build()).build();
            };
            var clearDirectory = OUTPUT.resolve("packed-clear-" + mode);
            var clear = pack(clearDirectory, PackagingOptions.hlsPackedAudio(), input);
            var directory = OUTPUT.resolve("packed-" + mode);
            var result = pack(directory, options, input);
            var master = directory.resolve(result.masterPlaylist().orElseThrow());
            Validators.assertValidHls(master);
            var playlist = new String(bytes(directory.resolve(result.streams().getFirst().playlist().orElseThrow())),
                    StandardCharsets.UTF_8);
            if (mode.startsWith("sample-aes")) {
                assertTrue(playlist.contains("#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k.bin\",IV=0x"), playlist);
                for (var file : result.files()) {
                    if (file.endsWith(".aac") || file.endsWith(".ac3")) {
                        var segment = bytes(directory.resolve(file));
                        assertPackedSegment(segment);
                        assertTrue(contains(segment, "com.apple.streaming.audioDescription"), file);
                    }
                }
            }
            try (var reference = new HlsDemuxer(MediaSource.of(clearDirectory.resolve(clear.masterPlaylist()
                    .orElseThrow())), options(clearDirectory, null));
                 var demuxer = new HlsDemuxer(MediaSource.of(master), options(directory, null))) {
                if (mode.startsWith("sample-aes")) {
                    // the audio setup information carries the priming, which clear packed audio has no place for
                    var priming = skipSamples(input);
                    assertTrue(priming > 0 || mode.endsWith("ac3"), "the AAC encoder's priming");
                    assertEquals(priming, ((AudioTrack) demuxer.tracks().getFirst()).skipSamples(), mode);
                }
                var want = packets(reference);
                var got = packets(demuxer);
                var codec = want.keySet().iterator().next();
                assertSamePackets(mode, want.get(codec), got.get(codec), 0);
            }
            if (mode.equals("sample-aes-ac3")) {
                // ffmpeg's HLS demuxer probes packed AC-3 before it decrypts it and rejects the encrypted syncframes
                // by their CRC (see HlsPackedAudioEncryptionTest), so it reads none of them
                return;
            }
            assertNoNewWarnings(master, input);
            assertEquals(ffmpegPackets(clearDirectory.resolve(clear.masterPlaylist().orElseThrow()), "0:a:0"),
                    ffmpegPackets(master, "0:a:0"));
        }

        /** {@return the skipped samples of the audio track of a file} */
        private static long skipSamples(Path input) throws IOException, MediaException, InterruptedException {
            try (var source = MediaSource.of(input); var demuxer = Containers.openDemuxer(source)) {
                return ((AudioTrack) demuxer.tracks().getFirst()).skipSamples();
            }
        }

        @Test
        @DisplayName("rejects codecs packed audio does not carry, MP3 under SAMPLE-AES, and DASH")
        void rejections() throws IOException {
            var opus = Fixtures.tone("ogg", 440, 48_000, 2, 1, List.of("-c:a", "libopus"));
            try (var source = MediaSource.of(opus)) {
                assertThrows(com.github.auties00.smalt.exception.MediaException.Unsupported.class, () -> Packager.pack(
                        List.of(Rendition.of(source)), name -> com.github.auties00.smalt.io.MediaSink.memory(),
                        PackagingOptions.hlsPackedAudio()));
            }
            var mp3 = Fixtures.tone("mp3", 440, 48_000, 2, 1, List.of("-c:a", "libmp3lame"));
            try (var source = MediaSource.of(mp3)) {
                var options = PackagingOptions.hlsPackedAudio().toBuilder().encryption(PackagingEncryption
                        .forSampleAes(KEY_ID, KEY, "k.bin")).build();
                assertThrows(com.github.auties00.smalt.exception.MediaException.Unsupported.class, () -> Packager.pack(
                        List.of(Rendition.of(source)), name -> com.github.auties00.smalt.io.MediaSink.memory(),
                        options));
            }
            assertThrows(IllegalArgumentException.class, () -> PackagingOptions.hlsPackedAudio().toBuilder()
                    .dash(true).build());
            assertThrows(IllegalArgumentException.class, () -> PackagingOptions.hlsPackedAudio().toBuilder()
                    .encryption(PackagingEncryption.forSampleAesCtr(KEY_ID, KEY, "k.bin")).build());
        }
    }

    /**
     * Checks that a packed audio segment opens with an ID3v2.4 tag holding the HLS timestamp frame, followed by a
     * frame of its codec.
     */
    private static void assertPackedSegment(byte[] segment) {
        assertEquals("ID3", new String(segment, 0, 3, StandardCharsets.ISO_8859_1));
        assertEquals(4, segment[3]);
        var size = (segment[6] & 0x7F) << 21 | (segment[7] & 0x7F) << 14 | (segment[8] & 0x7F) << 7 | segment[9] & 0x7F;
        assertTrue(contains(Arrays.copyOf(segment, 10 + size), "com.apple.streaming.transportStreamTimestamp"));
        var frame = 10 + size;
        var adtsOrMpeg = (segment[frame] & 0xFF) == 0xFF && (segment[frame + 1] & 0xE0) == 0xE0;
        var ac3 = segment[frame] == 0x0B && segment[frame + 1] == 0x77;
        assertTrue(adtsOrMpeg || ac3, "a frame follows the tag");
    }

    private static boolean contains(byte[] data, String text) {
        return indexOf(data, text.getBytes(StandardCharsets.ISO_8859_1)) >= 0;
    }

    private static int indexOf(byte[] data, byte[] needle) {
        for (var at = 0; at + needle.length <= data.length; at++) {
            if (Arrays.equals(data, at, at + needle.length, needle, 0, needle.length)) {
                return at;
            }
        }
        return -1;
    }

    /**
     * Checks that the initialization range and the media ranges of each representation of a byte-range manifest
     * tile its file from the first byte to the last.
     */
    private static void assertRangesTile(Path directory, String mpd) throws IOException {
        var files = java.util.regex.Pattern.compile("<Initialization sourceURL=\"([^\"]+)\" range=\"0-(\\d+)\"/>")
                .matcher(mpd);
        var count = 0;
        while (files.find()) {
            var file = files.group(1);
            var next = Long.parseLong(files.group(2)) + 1;
            var ranges = java.util.regex.Pattern.compile("<SegmentURL media=\"" + java.util.regex.Pattern.quote(file)
                    + "\" mediaRange=\"(\\d+)-(\\d+)\"/>").matcher(mpd);
            while (ranges.find()) {
                assertEquals(next, Long.parseLong(ranges.group(1)), file);
                next = Long.parseLong(ranges.group(2)) + 1;
            }
            assertEquals(bytes(directory.resolve(file)).length, next, file);
            count++;
        }
        assertEquals(4, count);
    }

    @Nested
    @DisplayName("DASH WebM")
    class Webm {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"segments", "byte-ranges", "on-demand"})
        @DisplayName("writes WebM representations that ffmpeg and the DASH demuxer read to the source's packets")
        void representations(String mode) throws IOException, MediaException, InterruptedException {
            var high = vp9("320x240", "300k");
            var low = vp9("160x120", "120k");
            var options = switch (mode) {
                case "byte-ranges" -> PackagingOptions.dashWebm().toBuilder().byteRanges(true).build();
                case "on-demand" -> PackagingOptions.dashWebm().toBuilder().byteRanges(true).segmentIndex(true).build();
                default -> PackagingOptions.dashWebm();
            };
            var directory = OUTPUT.resolve("webm-" + mode);
            var result = pack(directory, options, high, low);
            var manifest = directory.resolve(result.manifest().orElseThrow());
            Validators.assertValidDash(manifest);
            var mpd = new String(bytes(manifest), StandardCharsets.UTF_8);
            assertTrue(mpd.contains("mimeType=\"video/webm\"") && mpd.contains("mimeType=\"audio/webm\""), mpd);
            assertTrue(mpd.contains(mode.equals("on-demand") ? "urn:webm:dash:profile:webm-on-demand:2012"
                    : "urn:mpeg:dash:profile:full:2011"), mpd);
            assertTrue(mpd.contains("codecs=\"vp09.") && mpd.contains("codecs=\"opus\""), mpd);
            for (var stream : result.streams()) {
                assertEquals(PackagedStream.Format.WEBM, stream.format(), stream.name());
                assertTrue(stream.segments() >= 3, stream.name() + ": " + stream.segments());
            }
            if (mode.equals("segments")) {
                assertTrue(result.files().contains("v0_video_init.webm"), result.files().toString());
                var segment = bytes(directory.resolve("v0_video_00002.webm"));
                assertArrayEquals(new byte[]{0x1F, 0x43, (byte) 0xB6, 0x75}, Arrays.copyOf(segment, 4));
            }
            if (mode.equals("byte-ranges")) {
                // ffmpeg's DASH demuxer does not read WebM addressed by byte ranges (it loops on its own dash muxer's
                // single-file WebM output too, ffmpeg 8.0): the ranges must tile each file, which ffmpeg reads whole
                assertRangesTile(directory, mpd);
                assertEquals(ffmpegPackets(high, "0:v:0"), ffmpegPackets(directory.resolve("v0_video.webm"), "0:v:0"));
                assertEquals(ffmpegPackets(high, "0:a:0"), ffmpegPackets(directory.resolve("v0_audio.webm"), "0:a:0"));
            } else {
                assertNoNewWarnings(manifest, high, low);
                // the representations of a kind are read in order: the high encode first
                assertEquals(ffmpegPackets(high, "0:v:0"), ffmpegPackets(manifest, "0:v:0"));
                assertEquals(ffmpegPackets(low, "0:v:0"), ffmpegPackets(manifest, "0:v:1"));
                assertEquals(ffmpegPackets(high, "0:a:0"), ffmpegPackets(manifest, "0:a:0"));
                assertEquals(ffmpegPackets(low, "0:a:0"), ffmpegPackets(manifest, "0:a:1"));
            }
            var source = source(high);
            try (var demuxer = new DashDemuxer(MediaSource.of(manifest), options(directory, null))) {
                var read = packets(demuxer);
                assertSamePackets("vp9", source.get(Codec.VP9), read.get(Codec.VP9), 1000);
                assertSamePackets("opus", source.get(Codec.OPUS), read.get(Codec.OPUS), 1000);
            }
        }

        @Test
        @DisplayName("encrypts the frames with WebM encryption, which the DASH demuxer decrypts")
        void encrypted() throws IOException, MediaException, InterruptedException {
            var input = vp9("160x120", "120k");
            var directory = OUTPUT.resolve("webm-encrypted");
            var result = pack(directory, PackagingOptions.dashWebm().toBuilder().encryption(PackagingEncryption
                    .forSampleAesCtr(KEY_ID, KEY, "k.bin")).build(), input);
            var manifest = directory.resolve(result.manifest().orElseThrow());
            Validators.assertValidDash(manifest);
            var mpd = new String(bytes(manifest), StandardCharsets.UTF_8);
            assertTrue(mpd.contains("value=\"cenc\" cenc:default_KID=\"0f0e0d0c-"), mpd);
            // the track entries name the key by its identifier (ContentEncKeyID)
            var init = bytes(directory.resolve("v0_video_init.webm"));
            assertTrue(Arrays.equals(init, indexOf(init, KEY_ID), indexOf(init, KEY_ID) + 16, KEY_ID, 0, 16));
            var source = source(input);
            try (var demuxer = new DashDemuxer(MediaSource.of(manifest), options(directory,
                    DecryptionKeys.of(KEY_ID, KEY)))) {
                var read = packets(demuxer);
                assertSamePackets("vp9", source.get(Codec.VP9), read.get(Codec.VP9), 1000);
                assertSamePackets("opus", source.get(Codec.OPUS), read.get(Codec.OPUS), 1000);
            }
            // the frames are not the clear ones
            var clearDirectory = OUTPUT.resolve("webm-encrypted-clear");
            pack(clearDirectory, PackagingOptions.dashWebm(), input);
            assertFalse(Arrays.equals(bytes(clearDirectory.resolve("v0_video_00001.webm")),
                    bytes(directory.resolve("v0_video_00001.webm"))));
        }

        @Test
        @DisplayName("rejects HLS, SAMPLE-AES and codecs WebM does not carry")
        void rejections() throws IOException {
            assertThrows(IllegalArgumentException.class, () -> PackagingOptions.dashWebm().toBuilder().hls(true)
                    .build());
            assertThrows(IllegalArgumentException.class, () -> PackagingOptions.dashWebm().toBuilder()
                    .encryption(PackagingEncryption.forSampleAes(KEY_ID, KEY, "k.bin")).build());
            assertTrue(PackagingOptions.dashWebm().dashEnabled() && !PackagingOptions.dashWebm().hlsEnabled());
            try (var source = MediaSource.of(h264("160x120", "150k"))) {
                assertThrows(com.github.auties00.smalt.exception.MediaException.Unsupported.class, () -> Packager.pack(
                        List.of(Rendition.of(source)), name -> com.github.auties00.smalt.io.MediaSink.memory(),
                        PackagingOptions.dashWebm()));
            }
        }
    }
}
