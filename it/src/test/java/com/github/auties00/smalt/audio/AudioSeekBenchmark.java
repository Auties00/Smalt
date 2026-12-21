package com.github.auties00.smalt.audio;

import com.github.auties00.smalt.audio.aac.AacEncoder;
import com.github.auties00.smalt.audio.aac.AacEncoderOptions;
import com.github.auties00.smalt.audio.aac.AacProfile;
import com.github.auties00.smalt.container.mp4.Mp4Muxer;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Codecs;
import com.github.auties00.smalt.testkit.Fixtures;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Measures {@link AudioReader#seek(long)} followed by the first {@link AudioReader#read()} at 10, 50 and 90% of a long
 * track: AAC and MP3 in Matroska, whose millisecond timestamps are coarser than a sample, and USAC in MP4, whose
 * decoder state reaches back to the start of the stream. A first seek is the first seek of a fresh reader; a repeated
 * seek is a seek of a reader that already sought elsewhere in the track and read a block there (on a stream read
 * once, 5% before the target, since such a source seeks forward only). The source is the file, a loopback HTTP
 * server that honors ranges, or a stream read once.
 *
 * <p>The track lasts {@code -Dsmalt.bench.seek.seconds} seconds, 7200 by default; the fixtures are made once and
 * cached under {@code target/media-fixtures}.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
public class AudioSeekBenchmark {
    private static final int SECONDS = Integer.getInteger("smalt.bench.seek.seconds", 7200);

    @Param({"aac-mka", "mp3-mka", "usac-mp4"})
    public String file;

    @Param({"10", "50", "90"})
    public int position;

    @Param({"first", "repeated"})
    public String kind;

    @Param({"file", "http", "stream"})
    public String source;

    private Path path;

    private long durationMicros;

    private ServerSocket server;

    private InputStream stream;

    private AudioReader reader;

    @Setup(Level.Trial)
    public void fixture() throws Exception {
        path = switch (file) {
            case "aac-mka" -> Fixtures.ffmpeg("mka", List.of("-f", "lavfi", "-i",
                    "sine=frequency=440:sample_rate=44100:duration=" + SECONDS, "-f", "lavfi", "-i",
                    "anoisesrc=color=pink:sample_rate=44100:amplitude=0.05:duration=" + SECONDS),
                    List.of("-filter_complex", "[0][1]amix=inputs=2,aformat=channel_layouts=stereo", "-c:a", "aac",
                            "-aac_pns", "0", "-b:a", "128k"));
            case "mp3-mka" -> Fixtures.ffmpeg("mka", List.of("-f", "lavfi", "-i",
                    "sine=frequency=440:sample_rate=44100:duration=" + SECONDS, "-f", "lavfi", "-i",
                    "anoisesrc=color=pink:sample_rate=44100:amplitude=0.05:duration=" + SECONDS),
                    List.of("-filter_complex", "[0][1]amix=inputs=2,aformat=channel_layouts=stereo", "-c:a",
                            "libmp3lame", "-b:a", "128k"));
            case "usac-mp4" -> usac();
            default -> throw new IllegalArgumentException(file);
        };
        try (var probe = AudioReader.open(MediaSource.of(path))) {
            durationMicros = probe.durationMicros();
        }
        if (source.equals("http")) {
            server = rangeServer(path);
        }
    }

    @TearDown(Level.Trial)
    public void stopServer() {
        if (server != null) {
            try {
                server.close();
            } catch (IOException ignored) {
                // closing
            }
        }
    }

    @Setup(Level.Invocation)
    public void open() throws Exception {
        var input = switch (source) {
            case "file" -> MediaSource.of(path);
            case "http" -> MediaSource.of(URI.create("http://127.0.0.1:" + server.getLocalPort() + "/media"));
            case "stream" -> {
                stream = Files.newInputStream(path);
                yield MediaSource.of(stream, -1);
            }
            default -> throw new IllegalArgumentException(source);
        };
        reader = AudioReader.open(input);
        if (kind.equals("repeated")) {
            var earlier = source.equals("stream") ? Math.max(0, position - 5) : 100 - position;
            reader.seek(durationMicros / 100 * earlier);
            reader.read();
        }
    }

    @TearDown(Level.Invocation)
    public void close() throws IOException {
        reader.close();
        if (stream != null) {
            stream.close();
            stream = null;
        }
    }

    @Benchmark
    public AudioBuffer seek() throws Exception {
        reader.seek(durationMicros / 100 * position);
        return reader.read();
    }

    /**
     * Returns USAC in MP4 made by Smalt's frequency domain USAC encoder: 48 kHz stereo at 64 kbit/s, an independent
     * frame about once a second, without noise filling.
     */
    private static Path usac() throws Exception {
        var target = Path.of("target", "media-fixtures", "usac-" + SECONDS + ".mp4");
        if (Files.isRegularFile(target)) {
            return target;
        }
        Files.createDirectories(target.getParent());
        var rate = 48_000;
        var options = AacEncoderOptions.builder().profile(AacProfile.USAC).format(rate, ChannelLayout.STEREO)
                .bitrate(64_000).noiseSubstitution(false).build();
        var temporary = Files.createTempFile(target.getParent(), "usac-", ".mp4");
        try (var encoder = new AacEncoder(options); var sink = MediaSink.of(temporary)) {
            var track = AudioTrack.builder().id(1).codec(Codec.AAC).timeBase(Rational.timeBaseOf(rate))
                    .sampleRate(rate).layout(ChannelLayout.STEREO).codecConfig(encoder.codecConfig().orElseThrow())
                    .build();
            try (var muxer = new Mp4Muxer(sink)) {
                muxer.addTrack(track);
                var block = 4800;
                var noise = new Random(7);
                var pending = new ArrayList<Packet>();
                for (long start = 0; start < (long) SECONDS * rate; start += block) {
                    var left = new float[block];
                    var right = new float[block];
                    for (var i = 0; i < block; i++) {
                        var t = (double) (start + i) / rate;
                        left[i] = (float) (0.3 * StrictMath.sin(2 * StrictMath.PI * 440 * t)
                                + 0.02 * noise.nextGaussian());
                        right[i] = (float) (0.3 * StrictMath.sin(2 * StrictMath.PI * 660 * t)
                                + 0.02 * noise.nextGaussian());
                    }
                    Codecs.encode(encoder, new AudioBuffer(ChannelLayout.STEREO, rate, new float[][]{left, right},
                            block), pending::add);
                    for (var packet : pending) {
                        muxer.writePacket(packet.withTrackId(1));
                    }
                    pending.clear();
                }
                Codecs.finish(encoder, pending::add);
                for (var packet : pending) {
                    muxer.writePacket(packet.withTrackId(1));
                }
                muxer.finish();
            }
            sink.finish();
        }
        Files.move(temporary, target);
        return target;
    }

    /**
     * Starts a loopback HTTP/1.1 server that serves a file at any path, keeps connections alive and honors single
     * byte ranges.
     */
    private static ServerSocket rangeServer(Path path) throws IOException {
        var server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        var size = Files.size(path);
        var pool = Executors.newCachedThreadPool(runnable -> {
            var thread = new Thread(runnable, "seek-bench-http");
            thread.setDaemon(true);
            return thread;
        });
        pool.execute(() -> {
            while (!server.isClosed()) {
                try {
                    var socket = server.accept();
                    pool.execute(() -> serve(socket, path, size));
                } catch (IOException closed) {
                    return;
                }
            }
        });
        return server;
    }

    private static void serve(Socket socket, Path path, long size) {
        try (socket; var file = new RandomAccessFile(path.toFile(), "r")) {
            var in = new BufferedInputStream(socket.getInputStream());
            var out = socket.getOutputStream();
            var buffer = new byte[64 << 10];
            while (true) {
                String range = null;
                var first = true;
                for (var line = readLine(in); ; line = readLine(in)) {
                    if (line == null) {
                        return;
                    }
                    if (line.isEmpty()) {
                        if (first) {
                            continue;
                        }
                        break;
                    }
                    first = false;
                    var lower = line.toLowerCase(java.util.Locale.ROOT);
                    if (lower.startsWith("range:")) {
                        range = line.substring(6).trim();
                    }
                }
                long from = 0;
                long to = size - 1;
                var head = new StringBuilder();
                if (range != null && range.startsWith("bytes=")) {
                    var parts = range.substring(6).split("-", -1);
                    from = Long.parseLong(parts[0].trim());
                    if (!parts[1].isBlank()) {
                        to = Math.min(to, Long.parseLong(parts[1].trim()));
                    }
                    head.append("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes ").append(from).append('-')
                            .append(to).append('/').append(size).append("\r\n");
                } else {
                    head.append("HTTP/1.1 200 OK\r\n");
                }
                var length = to - from + 1;
                head.append("Accept-Ranges: bytes\r\nETag: \"fixture\"\r\nContent-Length: ").append(length)
                        .append("\r\n\r\n");
                out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
                file.seek(from);
                for (var remaining = length; remaining > 0; ) {
                    var read = file.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (read < 0) {
                        return;
                    }
                    out.write(buffer, 0, read);
                    remaining -= read;
                }
                out.flush();
            }
        } catch (IOException closed) {
            // the client went away
        }
    }

    private static String readLine(InputStream in) throws IOException {
        var line = new ByteArrayOutputStream();
        for (var next = in.read(); next != '\n'; next = in.read()) {
            if (next < 0) {
                return null;
            }
            if (next != '\r') {
                line.write(next);
            }
        }
        return line.toString(StandardCharsets.US_ASCII);
    }
}
