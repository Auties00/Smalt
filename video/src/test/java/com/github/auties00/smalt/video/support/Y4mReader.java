package com.github.auties00.smalt.video.support;

import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.container.Demuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaSiting;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.ColorRange;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Interlacing;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.VideoTrack;
import com.github.auties00.smalt.video.RawPixelFormat;
import com.github.auties00.smalt.video.RawVideoFormat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Reads YUV4MPEG2 files ({@code .y4m}), the format of the natural-content clips of libvpx, libaom and Xiph's test
 * media: a text header line starting with {@code YUV4MPEG2}, then frames, each a {@code FRAME} line followed by the
 * planar samples of one picture. Smalt reads no y4m file: this test-only demuxer, registered with
 * {@link Y4mContainerProvider}, feeds those clips to the encoder and decoder tests.
 *
 * <p>The file becomes one {@link VideoTrack} of {@link Codec#RAW_VIDEO} with identifier 1, whose codec
 * configuration is the {@link RawVideoFormat} its {@code C} parameter names: {@code 420jpeg}, {@code 420mpeg2},
 * {@code 420paldv} and {@code 420} (8-bit 4:2:0, with the chroma siting the name gives), {@code 422}, {@code 444},
 * {@code 411}, {@code 444alpha}, {@code mono} and the deeper {@code 420pN}, {@code 422pN}, {@code 444pN} and
 * {@code monoN} (little-endian samples of N bits); a header without {@code C} is 4:2:0. {@code W} and {@code H} give
 * the size, {@code F} the frame rate (25 when absent), {@code A} the sample aspect ratio, {@code I} the interlacing
 * and the {@code XCOLORRANGE} extension the color range (limited by default, full for gray, as ffmpeg reads them).
 * Every frame becomes one key frame packet whose timestamp is its index in a time base of one frame period. A frame
 * cut short by the end of the file, or a blank last line, ends the stream. Seeking reads the frame lines up to the
 * target.
 */
public final class Y4mReader implements Demuxer {
    /** The magic that starts a file. */
    static final String MAGIC = "YUV4MPEG2";

    /** The longest header or frame line accepted, in bytes. */
    private static final int MAX_LINE = 64 * 1024;

    private final MediaSource source;

    private final VideoTrack track;

    private final long frameSize;

    /** The offset of the first frame line. */
    private final long dataStart;

    /**
     * What changes while the demuxer reads.
     */
    private static final class State implements ReaderState<State> {
        /** The offset of the next frame line. */
        private long position;

        /** The index of the next frame. */
        private long next;

        /** Whether the stream ended. */
        private boolean ended;

        @Override
        public void copyFrom(State from) {
            position = from.position;
            next = from.next;
            ended = from.ended;
        }
    }

    /**
     * Runs the calls of this demuxer, which an interrupt leaves as it was.
     */
    private final ReaderCalls<State> calls = new ReaderCalls<>(State::new);

    /**
     * The state {@link #calls} saves.
     */
    private final State state = calls.state();

    /**
     * Opens a y4m file.
     *
     * @param source the file, not closed by this demuxer
     * @throws MediaException.Malformed if the header is missing, malformed or lacks the picture size
     * @throws MediaException.Unsupported if the header names an unknown colorspace
     */
    public Y4mReader(MediaSource source) throws IOException, MediaException.Malformed,
            MediaException.Unsupported.Feature, InterruptedException {
        this.source = Objects.requireNonNull(source, "source");
        var header = readLine();
        if (header == null || !header.startsWith(MAGIC)
                || (header.length() > MAGIC.length() && header.charAt(MAGIC.length()) != ' ')) {
            throw new MediaException.Malformed("not a YUV4MPEG2 file");
        }
        this.dataStart = state.position;
        var width = -1;
        var height = -1;
        Rational frameRate = null;
        Rational aspect = null;
        Interlacing interlacing = null;
        var colorspace = "420jpeg";
        ColorRange range = null;
        for (var parameter : header.substring(MAGIC.length()).trim().split(" +")) {
            if (parameter.isEmpty()) {
                continue;
            }
            var value = parameter.substring(1);
            switch (parameter.charAt(0)) {
                case 'W' -> width = parseInt(value);
                case 'H' -> height = parseInt(value);
                case 'F' -> frameRate = ratio(value);
                case 'A' -> aspect = ratio(value);
                case 'I' -> interlacing = switch (value) {
                    case "p" -> Interlacing.PROGRESSIVE;
                    case "t" -> Interlacing.TOP_FIELD_FIRST;
                    case "b" -> Interlacing.BOTTOM_FIELD_FIRST;
                    case "m" -> Interlacing.INTERLACED;
                    default -> null;
                };
                case 'C' -> colorspace = value;
                case 'X' -> {
                    if (value.equalsIgnoreCase("COLORRANGE=FULL")) {
                        range = ColorRange.FULL;
                    } else if (value.equalsIgnoreCase("COLORRANGE=LIMITED")) {
                        range = ColorRange.LIMITED;
                    }
                }
                default -> {
                }
            }
        }
        if (width <= 0 || height <= 0) {
            throw new MediaException.Malformed("the YUV4MPEG2 header lacks the picture size");
        }
        var format = format(colorspace);
        if (format == null) {
            throw new MediaException.Unsupported.Feature("y4m", "unknown YUV4MPEG2 colorspace " + colorspace);
        }
        this.frameSize = format.frameSize(width, height);
        if (frameRate == null) {
            frameRate = new Rational(25, 1);
        }
        var gray = format.pixelFormat() == RawPixelFormat.GRAY;
        var color = (gray ? ColorInfo.JPEG : ColorInfo.BT601_LIMITED)
                .withRange(range != null ? range : gray ? ColorRange.FULL : ColorRange.LIMITED);
        if (format.pixelFormat() == RawPixelFormat.YUV420P) {
            color = color.withChromaSiting(switch (colorspace) {
                case "420mpeg2" -> ChromaSiting.LEFT;
                case "420paldv" -> ChromaSiting.TOP_LEFT;
                default -> ChromaSiting.CENTER;
            });
        }
        var builder = VideoTrack.builder()
                .id(1)
                .codec(Codec.RAW_VIDEO)
                .timeBase(frameRate.invert())
                .frameRate(frameRate)
                .width(width)
                .height(height)
                .color(color)
                .codecConfig(format.toCodecConfig());
        if (aspect != null) {
            builder.sampleAspectRatio(aspect);
        }
        if (interlacing != null) {
            builder.interlacing(interlacing);
        }
        var size = source.size();
        if (size >= 0 && (size - dataStart) % (6 + frameSize) == 0) {
            builder.duration((size - dataStart) / (6 + frameSize));
        }
        this.track = builder.build();
    }

    /**
     * Returns whether bytes start a YUV4MPEG2 file.
     *
     * @param header the leading bytes of the input
     * @return {@code true} when they start with {@code YUV4MPEG2} and a space
     */
    static boolean matches(byte[] header) {
        if (header.length < MAGIC.length() + 1) {
            return false;
        }
        for (var i = 0; i < MAGIC.length(); i++) {
            if (header[i] != MAGIC.charAt(i)) {
                return false;
            }
        }
        return header[MAGIC.length()] == ' ';
    }

    /**
     * Returns the raw format of a {@code C} parameter.
     *
     * @param tag the parameter value
     * @return the format, or {@code null} for an unknown colorspace
     */
    private static RawVideoFormat format(String tag) {
        if (tag.startsWith("mono")) {
            var depth = depth(tag.substring(4));
            return depth < 0 ? null : RawVideoFormat.of(RawPixelFormat.GRAY, depth);
        }
        if (tag.equals("444alpha")) {
            return RawVideoFormat.of(RawPixelFormat.YUVA444P);
        }
        RawPixelFormat pixelFormat;
        var rest = tag.length() >= 3 ? tag.substring(3) : "";
        if (tag.startsWith("420")) {
            pixelFormat = RawPixelFormat.YUV420P;
            if (rest.equals("jpeg") || rest.equals("mpeg2") || rest.equals("paldv")) {
                rest = "";
            }
        } else if (tag.startsWith("422")) {
            pixelFormat = RawPixelFormat.YUV422P;
        } else if (tag.startsWith("444")) {
            pixelFormat = RawPixelFormat.YUV444P;
        } else if (tag.startsWith("411")) {
            pixelFormat = RawPixelFormat.YUV411P;
        } else {
            return null;
        }
        if (rest.isEmpty()) {
            return RawVideoFormat.of(pixelFormat);
        }
        if (!rest.startsWith("p") || pixelFormat == RawPixelFormat.YUV411P) {
            return null;
        }
        var depth = depth(rest.substring(1));
        return depth <= 8 ? null : RawVideoFormat.of(pixelFormat, depth);
    }

    /**
     * Reads the bit depth suffix of a colorspace.
     *
     * @param suffix the digits after the chroma format, empty for 8 bits
     * @return the depth, or -1 when invalid
     */
    private static int depth(String suffix) {
        if (suffix.isEmpty()) {
            return 8;
        }
        if (suffix.length() > 2 || !suffix.chars().allMatch(Character::isDigit)) {
            return -1;
        }
        var depth = Integer.parseInt(suffix);
        return depth >= 8 && depth <= 16 ? depth : -1;
    }

    private static int parseInt(String value) throws MediaException.Malformed {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException invalid) {
            throw new MediaException.Malformed("invalid YUV4MPEG2 size " + value);
        }
    }

    /** Reads a ratio parameter {@code n:d}: the reduced ratio, or {@code null} when malformed or with a zero term. */
    private static Rational ratio(String value) {
        var colon = value.indexOf(':');
        if (colon <= 0) {
            return null;
        }
        try {
            var numerator = Long.parseLong(value.substring(0, colon));
            var denominator = Long.parseLong(value.substring(colon + 1));
            return numerator > 0 && denominator > 0 && numerator <= Integer.MAX_VALUE
                    && denominator <= Integer.MAX_VALUE ? new Rational(numerator, denominator).reduce() : null;
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    /**
     * Reads the line at {@link #position} and moves past it.
     *
     * @return the line without its line feed, or {@code null} when the input ends first
     */
    private String readLine() throws IOException, MediaException.Malformed, InterruptedException {
        var line = new ByteArrayOutputStream();
        var chunk = new byte[256];
        while (true) {
            var read = source.read(state.position, chunk, 0, chunk.length);
            if (read <= 0) {
                return null;
            }
            for (var i = 0; i < read; i++) {
                if (chunk[i] == '\n') {
                    line.write(chunk, 0, i);
                    state.position += i + 1;
                    return line.toString(StandardCharsets.ISO_8859_1);
                }
            }
            if (line.size() + read > MAX_LINE) {
                throw new MediaException.Malformed("a YUV4MPEG2 line exceeds " + MAX_LINE + " bytes");
            }
            line.write(chunk, 0, read);
            state.position += read;
        }
    }

    /**
     * Moves past the frame line at {@link #position}, checking that a whole frame follows it.
     *
     * @return whether a whole frame follows; {@code false} at the end of the stream
     * @throws MediaException.Malformed if the line is not a {@code FRAME} line
     */
    private boolean frameLine() throws IOException, MediaException.Malformed, InterruptedException {
        var line = readLine();
        if (line == null || line.isBlank() && (source.size() < 0 || state.position >= source.size())) {
            return false;
        }
        if (!line.startsWith("FRAME") || (line.length() > 5 && line.charAt(5) != ' ')) {
            throw new MediaException.Malformed("expected a FRAME line at offset " + state.position);
        }
        return source.size() < 0 || source.size() - state.position >= frameSize;
    }

    @Override
    public ContainerFormat format() {
        return ContainerFormat.OTHER;
    }

    @Override
    public String formatName() {
        return Y4mContainerProvider.NAME;
    }

    @Override
    public List<Track> tracks() {
        return List.of(track);
    }

    @Override
    public Map<String, String> metadata() {
        return Map.of();
    }

    @Override
    public long durationMicros() {
        return track.duration() < 0 ? -1 : track.timeBase().toMicros(track.duration());
    }

    @Override
    public Packet read() throws IOException, MediaException, InterruptedException {
        return calls.call(this::nextPacket);
    }

    private Packet nextPacket() throws IOException, MediaException.Malformed, InterruptedException {
        if (state.ended) {
            return null;
        }
        if (!frameLine()) {
            state.ended = true;
            return null;
        }
        var data = new byte[Math.toIntExact(frameSize)];
        var filled = 0;
        while (filled < data.length) {
            var read = source.read(state.position + filled, data, filled, data.length - filled);
            if (read <= 0) {
                state.ended = true;
                return null;
            }
            filled += read;
        }
        state.position += frameSize;
        var time = state.next++;
        return new Packet(1, data, time, time, 1, true);
    }

    @Override
    public boolean isSeekable() {
        return true;
    }

    @Override
    public void seek(long micros) throws IOException, MediaException, InterruptedException {
        calls.seek(() -> seekTo(micros));
    }

    private void seekTo(long micros) throws IOException, MediaException.Malformed, InterruptedException {
        var target = Math.max(0, Math.floorDiv(micros * track.timeBase().denominator(),
                1_000_000L * track.timeBase().numerator()));
        state.position = dataStart;
        state.next = 0;
        state.ended = false;
        while (state.next < target) {
            if (!frameLine()) {
                state.ended = true;
                return;
            }
            state.position += frameSize;
            state.next++;
        }
    }
}
