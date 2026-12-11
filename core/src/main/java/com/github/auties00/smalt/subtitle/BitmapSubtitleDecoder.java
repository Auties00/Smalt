package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.internal.limits.Guards;
import com.github.auties00.smalt.internal.subtitle.bitmap.BitmapStream;
import com.github.auties00.smalt.internal.subtitle.bitmap.Scte27Stream;
import com.github.auties00.smalt.internal.subtitle.bitmap.TtmlImageStream;
import com.github.auties00.smalt.io.DataReferenceResolver;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Turns the packets of a bitmap subtitle track into {@link BitmapCue}s.
 *
 * <p>The decoder reads the packets of a {@link Codec#SCTE27_SUBTITLE} track, in presentation order. A cue is complete
 * once its end is known, so {@link #decode(Packet)} returns the cues that end at or before the packet: the screen a
 * later message replaces or clears, a screen whose own display duration or the packet's duration, when the container
 * gives one, has passed. {@link #flush()} returns the cue still shown after the last packet. Consecutive screens with
 * the same pictures are one cue, and a screen replaced at the instant it appears yields no cue.
 *
 * <p>The decoder also reads the images of a {@link Codec#TTML} track whose documents follow the IMSC image profile
 * (IMSC 1.0.1 {@code smpte:backgroundImage} and IMSC 1.1 {@code image} elements, and SMPTE-TT images): each packet is a
 * whole document, its images shown in their regions of the root container, whose {@code tts:extent} in pixels is the
 * canvas. An image is embedded in the document ({@code smpte:image}, a TTML2 resource or a {@code data:} URI), follows
 * the document in its MP4 sample ({@code urn:mpeg:14496-30:subs:N}), or is a file the decoder's {@link
 * DataReferenceResolver} supplies, such as {@link DataReferenceResolver#directory(java.nio.file.Path)} over the
 * directory of a TTML file. The images are PNG datastreams, which the decoder decodes itself, the colors taken as sRGB;
 * an image whose size is not that of its region is stretched over it. {@code itts:forcedDisplay} marks a cue forced
 * when every image on it has it. The text of a TTML document is not drawn: {@link SubtitleDecoder} reads it.
 *
 * <p>An instance is not thread-safe.
 */
public final class BitmapSubtitleDecoder {
    /**
     * The length of one step of a fade, in microseconds.
     */
    static final long FADE_STEP_MICROS = 20_000;

    private final Track track;
    private final BitmapStream stream;

    /**
     * The screen shown, or {@code null}.
     */
    private Pending pending;

    /**
     * The latest time a packet covers, in microseconds.
     */
    private long latest = Long.MIN_VALUE;

    /**
     * Constructs a decoder for a track with the default limits.
     *
     * @param track the track; its codec must be {@link Codec#SCTE27_SUBTITLE} or {@link Codec#TTML}
     * @throws IllegalArgumentException if the track's codec is neither a bitmap subtitle codec nor TTML
     * @throws MediaException.Unsupported if the track's codec is a bitmap subtitle codec other than SCTE 27
     */
    public BitmapSubtitleDecoder(Track track) throws MediaException.Unsupported {
        this(track, MediaLimits.defaults());
    }

    /**
     * Constructs a decoder for a track.
     *
     * @param track the track; its codec must be {@link Codec#SCTE27_SUBTITLE} or {@link Codec#TTML}
     * @param limits the bounds of the canvas and the pictures
     * @throws IllegalArgumentException if the track's codec is neither a bitmap subtitle codec nor TTML
     * @throws MediaException.Unsupported if the track's codec is a bitmap subtitle codec other than SCTE 27
     */
    public BitmapSubtitleDecoder(Track track, MediaLimits limits) throws MediaException.Unsupported {
        this(track, limits, DataReferenceResolver.none());
    }

    /**
     * Constructs a decoder for a track whose pictures may be stored in other files, as those of TTML documents of
     * the image profile may be.
     *
     * @param track the track; its codec must be {@link Codec#SCTE27_SUBTITLE} or {@link Codec#TTML}
     * @param limits the bounds of the canvas and the pictures
     * @param images supplies the images a TTML document references but neither embeds nor is followed by in its
     * packet; the other codecs do not use it
     * @throws IllegalArgumentException if the track's codec is neither a bitmap subtitle codec nor TTML
     * @throws MediaException.Unsupported if the track's codec is a bitmap subtitle codec other than SCTE 27
     */
    public BitmapSubtitleDecoder(Track track, MediaLimits limits, DataReferenceResolver images)
            throws MediaException.Unsupported {
        this(track, BitmapSubtitleDecoderOptions.builder()
                .limits(Objects.requireNonNull(limits, "limits"))
                .images(Objects.requireNonNull(images, "images"))
                .build());
    }

    /**
     * Constructs a decoder for a track with options.
     *
     * @param track the track; its codec must be {@link Codec#SCTE27_SUBTITLE} or {@link Codec#TTML}
     * @param options the limits, the resolver of referenced images and the drawing choices of the decoder
     * @throws IllegalArgumentException if the track's codec is neither a bitmap subtitle codec nor TTML
     * @throws MediaException.Unsupported if the track's codec is a bitmap subtitle codec other than SCTE 27
     */
    public BitmapSubtitleDecoder(Track track, BitmapSubtitleDecoderOptions options) throws MediaException.Unsupported {
        this.track = Objects.requireNonNull(track, "track");
        Objects.requireNonNull(options, "options");
        var limits = options.limits();
        this.stream = switch (track.codec()) {
            case SCTE27_SUBTITLE -> new Scte27Stream(limits);
            case TTML -> new TtmlImageStream(limits, options.images());
            default -> {
                if (track.codec().isBitmapSubtitle()) {
                    throw new MediaException.Unsupported.MissingProvider(track.codec(), "the "
                            + track.codec().displayName() + " bitmap subtitles are carried, not decoded", null);
                }
                throw new IllegalArgumentException(track.codec().displayName() + " is not a bitmap subtitle codec");
            }
        };
    }

    /**
     * Returns the codec of the track.
     *
     * @return the codec
     */
    public Codec codec() {
        return track.codec();
    }

    /**
     * Decodes one packet.
     *
     * @param packet the next packet of the track, in presentation order
     * @return the cues that ended by the time of the packet or the screens it shows, in start order; often empty
     * @throws IOException if reading the source fails
     * @throws MediaException.Malformed if the packet is corrupt beyond what the decoder skips
     * @throws MediaException.LimitExceeded if a canvas or picture exceeds the limits
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public List<BitmapCue> decode(Packet packet) throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(packet, "packet");
        return Guards.reading(track.codec().displayName() + " packet", () -> decodePacket(packet));
    }

    /**
     * Decodes one packet, unguarded.
     *
     * @param packet the packet of the track to decode
     * @return the cues that ended
     */
    private List<BitmapCue> decodePacket(Packet packet) throws IOException, InterruptedException {
        var time = packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts();
        var micros = time == Packet.NO_TIMESTAMP ? Math.max(latest, 0) : micros(time);
        var cap = packet.duration() <= 0 ? BitmapStream.NO_DEADLINE : time == Packet.NO_TIMESTAMP
                ? micros + micros(packet.duration()) : micros(saturatingAdd(time, packet.duration()));
        latest = Math.max(latest, cap != BitmapStream.NO_DEADLINE ? cap : micros);
        var result = new ArrayList<BitmapCue>();
        expire(micros, result);
        stream.decode(packet.data(), micros, sink(cap, result));
        return result;
    }

    /**
     * Returns the sink that turns the screens of the stream into cues.
     *
     * @param cap the latest end of a screen shown, or {@link BitmapStream#NO_DEADLINE}
     * @param result receives the cues that end
     * @return the sink
     */
    private BitmapStream.Sink sink(long cap, List<BitmapCue> result) {
        return new BitmapStream.Sink() {
            @Override
            public void show(long at, BitmapStream.Screen screen, long deadline) {
                expire(at, result);
                var end = cap == BitmapStream.NO_DEADLINE ? deadline
                        : deadline == BitmapStream.NO_DEADLINE ? cap : Math.min(deadline, cap);
                var next = new Pending(at, screen, end);
                if (pending != null) {
                    if (pending.sameScreen(next)) {
                        pending = new Pending(pending.start, pending.screen, end);
                        return;
                    }
                    emit(pending, at, result);
                }
                pending = next;
            }

            @Override
            public void clear(long at) {
                expire(at, result);
                if (pending != null) {
                    emit(pending, at, result);
                    pending = null;
                }
            }
        };
    }

    /**
     * Ends the cue still shown after the last packet.
     *
     * <p>The cue ends at its deadline when it has one, otherwise at the latest time a packet covered (its
     * presentation time plus its duration when known); a cue that would end where it starts is dropped. The
     * decoder then starts afresh, as after {@link #reset()}.
     *
     * @return the cue, or an empty list when nothing is shown
     */
    public List<BitmapCue> flush() {
        var result = new ArrayList<BitmapCue>();
        stream.finish(sink(BitmapStream.NO_DEADLINE, result));
        if (pending != null) {
            emit(pending, pending.deadline != BitmapStream.NO_DEADLINE ? pending.deadline : latest, result);
        }
        reset();
        return result;
    }

    /**
     * Discards the screen shown and the state built from earlier packets, as after a seek.
     */
    public void reset() {
        pending = null;
        latest = Long.MIN_VALUE;
        stream.reset();
    }

    /**
     * Emits the shown screen whose deadline has passed by a time.
     */
    private void expire(long micros, List<BitmapCue> result) {
        if (pending != null && pending.deadline != BitmapStream.NO_DEADLINE && pending.deadline <= micros) {
            emit(pending, pending.deadline, result);
            pending = null;
        }
    }

    /**
     * Adds the cue of a screen that ends at a time, unless it would be empty, split into the steps of its fades
     * when it has any.
     */
    private static void emit(Pending shown, long end, List<BitmapCue> result) {
        if (end <= shown.start) {
            return;
        }
        var screen = shown.screen;
        var fadeIn = screen.fadeInMicros();
        var fadeOut = screen.fadeOutMicros();
        if (fadeIn <= 0 && fadeOut <= 0) {
            result.add(new BitmapCue(shown.start, end, screen.width(), screen.height(), screen.regions(),
                    screen.forced()));
            return;
        }
        var length = end - shown.start;
        if (fadeIn + fadeOut > length) {
            var shared = (long) ((double) length * fadeIn / (fadeIn + fadeOut));
            fadeIn = shared;
            fadeOut = length - shared;
        }
        var opaqueStart = shown.start + fadeIn;
        var opaqueEnd = end - fadeOut;
        for (var from = shown.start; from < opaqueStart; from += FADE_STEP_MICROS) {
            var to = Math.min(from + FADE_STEP_MICROS, opaqueStart);
            faded(screen, from, to, ((from + to) / 2.0 - shown.start) / fadeIn, result);
        }
        if (opaqueEnd > opaqueStart) {
            result.add(new BitmapCue(opaqueStart, opaqueEnd, screen.width(), screen.height(), screen.regions(),
                    screen.forced()));
        }
        for (var from = opaqueEnd; from < end; from += FADE_STEP_MICROS) {
            var to = Math.min(from + FADE_STEP_MICROS, end);
            faded(screen, from, to, (end - (from + to) / 2.0) / fadeOut, result);
        }
    }

    /**
     * Adds the cue of one step of a fade: the pictures of a screen with their opacity scaled.
     *
     * @param screen the screen whose pictures are scaled
     * @param from the start of the step, in microseconds
     * @param to the end of the step, in microseconds
     * @param opacity the scale of the opacity, 0 to 1
     * @param result receives the cue
     */
    private static void faded(BitmapStream.Screen screen, long from, long to, double opacity,
                              List<BitmapCue> result) {
        var regions = new ArrayList<BitmapRegion>(screen.regions().size());
        for (var region : screen.regions()) {
            var source = region.picture();
            var picture = RgbaPicture.allocate(source.width(), source.height(), true);
            var out = picture.pixels();
            var row = source.width() * 4;
            for (var y = 0; y < source.height(); y++) {
                System.arraycopy(source.pixels(), y * source.stride(), out, y * row, row);
            }
            for (var at = 3; at < out.length; at += 4) {
                out[at] = (byte) Math.round((out[at] & 0xFF) * opacity);
            }
            regions.add(new BitmapRegion(region.x(), region.y(), picture));
        }
        result.add(new BitmapCue(from, to, screen.width(), screen.height(), regions, screen.forced()));
    }

    private static long saturatingAdd(long a, long b) {
        var sum = a + b;
        return ((a ^ sum) & (b ^ sum)) < 0 ? (a < 0 ? Long.MIN_VALUE : Long.MAX_VALUE) : sum;
    }

    private long micros(long value) {
        Rational timeBase = track.timeBase();
        try {
            return timeBase.toMicros(value);
        } catch (ArithmeticException exception) {
            return value < 0 ? Long.MIN_VALUE / 2 : Long.MAX_VALUE / 2;
        }
    }

    /**
     * Holds the screen shown.
     *
     * @param start the time it appeared, in microseconds
     * @param screen the pictures
     * @param deadline its latest end, or {@link BitmapStream#NO_DEADLINE}
     */
    private record Pending(long start, BitmapStream.Screen screen, long deadline) {
        boolean sameScreen(Pending other) {
            var a = screen;
            var b = other.screen;
            return a.width() == b.width() && a.height() == b.height() && a.forced() == b.forced()
                    && new BitmapCue(0, 0, a.width(), a.height(), a.regions(), false)
                    .equals(new BitmapCue(0, 0, b.width(), b.height(), b.regions(), false));
        }
    }
}
