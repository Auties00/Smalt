package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.subtitle.bitmap.BitmapStream;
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
 * <p>The decoder reads the images of a {@link Codec#TTML} track whose documents follow the IMSC image profile
 * (IMSC 1.0.1 {@code smpte:backgroundImage} and IMSC 1.1 {@code image} elements, and SMPTE-TT images): each packet is a
 * whole document, its images shown in their regions of the root container, whose {@code tts:extent} in pixels is the
 * canvas. An image is embedded in the document ({@code smpte:image}, a TTML2 resource or a {@code data:} URI), follows
 * the document in its MP4 sample ({@code urn:mpeg:14496-30:subs:N}), or is a file the decoder's {@link
 * DataReferenceResolver} supplies, such as {@link DataReferenceResolver#directory(java.nio.file.Path)} over the
 * directory of a TTML file. The images are PNG datastreams, which the decoder decodes itself, the colors taken as sRGB;
 * an image whose size is not that of its region is stretched over it. {@code itts:forcedDisplay} marks a cue forced
 * when every image on it has it. The text of a TTML document is not drawn: {@link SubtitleDecoder} reads it.
 *
 * <p>The packets are read in presentation order. A cue is complete once its end is known, so
 * {@link #decode(Packet)} returns the cues that end at or before the packet: the screen a later document replaces
 * or clears, a screen whose end, as its document times it or as the packet's duration gives it when the container
 * gives one, has passed. {@link #flush()} returns the cue still shown after the last packet. Consecutive screens
 * with the same pictures are one cue, and a screen replaced at the instant it appears yields no cue.
 *
 * <p>The bitmap subtitle codecs that kept containers carry ({@link Codec#isBitmapSubtitle()}, such as SCTE 27,
 * PGS and DVB subtitles) are demuxed and copied but not decoded: the constructors refuse them with
 * {@link MediaException.Unsupported}.
 *
 * <p>An instance is not thread-safe.
 */
public final class BitmapSubtitleDecoder {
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
     * @param track the track; its codec must be {@link Codec#TTML}
     * @throws IllegalArgumentException if the track's codec is neither a bitmap subtitle codec nor TTML
     * @throws MediaException.Unsupported if the track's codec is a bitmap subtitle codec
     */
    public BitmapSubtitleDecoder(Track track) throws MediaException.Unsupported {
        this(track, MediaLimits.defaults());
    }

    /**
     * Constructs a decoder for a track.
     *
     * @param track the track; its codec must be {@link Codec#TTML}
     * @param limits the bounds of the canvas and the pictures
     * @throws IllegalArgumentException if the track's codec is neither a bitmap subtitle codec nor TTML
     * @throws MediaException.Unsupported if the track's codec is a bitmap subtitle codec
     */
    public BitmapSubtitleDecoder(Track track, MediaLimits limits) throws MediaException.Unsupported {
        this(track, limits, DataReferenceResolver.none());
    }

    /**
     * Constructs a decoder for a track whose pictures may be stored in other files, as those of TTML documents of
     * the image profile may be.
     *
     * @param track the track; its codec must be {@link Codec#TTML}
     * @param limits the bounds of the canvas and the pictures
     * @param images supplies the images a TTML document references but neither embeds nor is followed by in its
     * packet; the other codecs do not use it
     * @throws IllegalArgumentException if the track's codec is neither a bitmap subtitle codec nor TTML
     * @throws MediaException.Unsupported if the track's codec is a bitmap subtitle codec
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
     * @param track the track; its codec must be {@link Codec#TTML}
     * @param options the limits, the resolver of referenced images and the drawing choices of the decoder
     * @throws IllegalArgumentException if the track's codec is neither a bitmap subtitle codec nor TTML
     * @throws MediaException.Unsupported if the track's codec is a bitmap subtitle codec
     */
    public BitmapSubtitleDecoder(Track track, BitmapSubtitleDecoderOptions options) throws MediaException.Unsupported {
        this.track = Objects.requireNonNull(track, "track");
        Objects.requireNonNull(options, "options");
        var limits = options.limits();
        this.stream = switch (track.codec()) {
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
     * @throws MediaException if the content cannot be handled for another reason
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    public List<BitmapCue> decode(Packet packet) throws IOException, MediaException, InterruptedException {
        Objects.requireNonNull(packet, "packet");
        return decodePacket(packet);
    }

    /**
     * Decodes one packet, unguarded.
     *
     * @param packet the packet of the track to decode
     * @return the cues that ended
     */
    private List<BitmapCue> decodePacket(Packet packet) throws IOException, MediaException, InterruptedException {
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
     * Adds the cue of a screen that ends at a time, unless it would be empty.
     */
    private static void emit(Pending shown, long end, List<BitmapCue> result) {
        if (end <= shown.start) {
            return;
        }
        var screen = shown.screen;
        result.add(new BitmapCue(shown.start, end, screen.width(), screen.height(), screen.regions(),
                screen.forced()));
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
