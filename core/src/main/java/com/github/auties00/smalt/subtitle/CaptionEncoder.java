package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.internal.caption.CaptionSchedule;
import com.github.auties00.smalt.internal.caption.Cea608Writer;
import com.github.auties00.smalt.internal.caption.Cea708Writer;
import com.github.auties00.smalt.internal.subtitle.Markup;
import com.github.auties00.smalt.internal.subtitle.StyledText;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.DataTrack;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * Turns {@link SubtitleCue}s into closed captions: the CEA-608 byte pairs and CEA-708 caption channel packets of a
 * video's frames, as the {@code cc_data} constructs of {@link Codec#CEA_608} and {@link Codec#CEA_708} packets.
 *
 * <p>The encoder writes every cue to each of its {@link CaptionService}s: CEA-608 caption channels (CC1 to CC4) and
 * text channels (T1 to T4), and, on a {@link Codec#CEA_708} track, CEA-708 caption services. It returns one packet a
 * frame, from the frame at time 0 on, with the frame's time as its presentation time: the pairs of line 21 at its
 * rate of about 30 pairs a second and field (25 at 25 and 50 Hz), and on a CEA-708 track the caption channel packets,
 * in the {@code cc_count} constructs a frame of the frame rate has (20 at 29.97 Hz), padded. The packets go into a
 * {@code c608} or {@code c708} track, into the video's frames as their {@link
 * com.github.auties00.smalt.video.FrameSideData#closedCaptions()} for a video encoder to carry in its bitstream, or
 * into a caption file.
 *
 * <p>Captions are written in a {@link Style}: pop-on captions are sent ahead into non-displayed memory or a hidden
 * window and shown at the cue's start; roll-up and paint-on captions are sent from the cue's start and show as they
 * arrive. A text channel writes its text after a Resume Text Display, a line at a time. The caption shown is erased at
 * the cue's end, unless the next cue starts by then and replaces it; erasing a text channel restarts its text. A cue
 * shows from the frame nearest its start, later when the data before it has not been sent by then: each field and
 * the caption channel carry only so many bytes a frame, so a caption that follows another closely may show late.
 *
 * <p>The text is laid out in rows of at most 32 columns, wrapped at spaces. A CEA-608 caption sits at the bottom of
 * the screen (at the top or in the middle for a cue aligned there; a roll-up caption on the bottom row, a text channel
 * from the top), each row left aligned, centered or right aligned as the cue is, its italics, underline and colors
 * (the nearest of CEA-608's seven) set by preamble address and mid-row codes; the characters of the CEA-608
 * character sets are sent as they are, others as their base letter or a space, and the ASCII apostrophe as the
 * apostrophe of the basic set. A CEA-708 caption is a window anchored by the cue's alignment, its text with the
 * cue's italics, underline, text and background colors (each component at the nearest of four levels), in the G0,
 * G1 and G2 sets or as 16-bit characters. Pop-on CEA-708 captions alternate between windows 0 and 1, roll-up and
 * paint-on captions use window 0.
 *
 * <p>{@link #encode(XdsPacket, long)} adds extended data services packets (CEA-608-E section 9) to field 2.
 *
 * <p>An instance is not thread-safe.
 */
public final class CaptionEncoder {
    /**
     * Enumerates the ways captions are written.
     */
    public enum Style {
        /**
         * Pop-on captions: each caption is prepared out of sight and appears whole at its start.
         */
        POP_ON,

        /**
         * Roll-up captions: each line appears a character at a time on the bottom row, pushing the lines before it
         * up, in a window of a few rows.
         */
        ROLL_UP,

        /**
         * Paint-on captions: each caption appears a character at a time where it is placed.
         */
        PAINT_ON
    }

    /**
     * Builds a {@link CaptionEncoder}.
     */
    public static final class Builder {
        private final Track track;
        private final Rational frameRate;
        private List<CaptionService> services;
        private Style style = Style.POP_ON;
        private int rollUpRows = 3;

        private Builder(Track track, Rational frameRate) {
            this.track = track;
            this.frameRate = frameRate;
        }

        /**
         * Sets the services each cue is written to.
         *
         * <p>The default is CC1, and service 1 too on a {@link Codec#CEA_708} track. No service at all leaves only
         * the extended data services packets.
         *
         * @param services the CEA-608 caption and text channels and, on a {@link Codec#CEA_708} track, CEA-708
         * caption services, each at most once
         * @return this builder
         * @throws IllegalArgumentException if a service repeats or is a CEA-708 service on a
         * {@link Codec#CEA_608} track
         */
        public Builder services(List<CaptionService> services) {
            var distinct = new LinkedHashSet<CaptionService>();
            for (var service : Objects.requireNonNull(services, "services")) {
                Objects.requireNonNull(service, "service");
                if (!service.readableFrom(track.codec())) {
                    throw new IllegalArgumentException(service + " cannot be written to a "
                            + track.codec().displayName() + " track");
                }
                if (!distinct.add(service)) {
                    throw new IllegalArgumentException(service + " is given twice");
                }
            }
            this.services = List.copyOf(distinct);
            return this;
        }

        /**
         * Sets how the captions are written; text channels write their text as text mode has it whatever the style.
         *
         * @param style the style, {@link Style#POP_ON} by default
         * @return this builder
         */
        public Builder style(Style style) {
            this.style = Objects.requireNonNull(style, "style");
            return this;
        }

        /**
         * Sets the rows of a roll-up caption.
         *
         * @param rows the rows, 2 to 4; 3 by default
         * @return this builder
         * @throws IllegalArgumentException if {@code rows} is out of range
         */
        public Builder rollUpRows(int rows) {
            if (rows < 2 || rows > 4) {
                throw new IllegalArgumentException("roll-up captions have 2 to 4 rows, not " + rows);
            }
            this.rollUpRows = rows;
            return this;
        }

        /**
         * Builds the encoder.
         *
         * @return the encoder
         */
        public CaptionEncoder build() {
            var chosen = services;
            if (chosen == null) {
                chosen = track.codec() == Codec.CEA_708
                        ? List.of(CaptionService.cea608(1), CaptionService.cea708(1))
                        : List.of(CaptionService.cea608(1));
            }
            return new CaptionEncoder(this, chosen);
        }
    }

    /**
     * The state of one service: where its data may go next and the end of the caption it shows.
     */
    private abstract static class Service {
        /**
         * The first slot (CEA-608) or frame (CEA-708) the next caption may take.
         */
        int next;

        /**
         * The slot or frame after the command that showed the last pop-on caption.
         */
        int shown;

        /**
         * The end of the caption shown, in microseconds, or {@code -1} when it is erased or there is none.
         */
        long end = -1;

        abstract boolean popOn();
    }

    /**
     * A CEA-608 caption or text channel.
     */
    private static final class Line21 extends Service {
        final Cea608Writer writer;

        Line21(Cea608Writer writer) {
            this.writer = writer;
        }

        @Override
        boolean popOn() {
            return writer.mode() == Cea608Writer.Mode.POP_ON;
        }
    }

    /**
     * A CEA-708 caption service.
     */
    private static final class Digital extends Service {
        final int number;
        final Cea708Writer writer;
        final boolean popOn;

        Digital(int number, Cea708Writer writer, boolean popOn) {
            this.number = number;
            this.writer = writer;
            this.popOn = popOn;
        }

        @Override
        boolean popOn() {
            return popOn;
        }
    }

    private final Track track;
    private final Rational frameRate;
    private final Rational frameDuration;
    private final List<CaptionService> serviceNames;
    private final List<Service> services = new ArrayList<>();
    private final CaptionSchedule schedule;
    private long lastStart = Long.MIN_VALUE;
    private boolean flushed;

    private CaptionEncoder(Builder builder, List<CaptionService> serviceNames) {
        this.track = builder.track;
        this.frameRate = builder.frameRate.reduce();
        this.frameDuration = frameRate.invert();
        this.serviceNames = serviceNames;
        this.schedule = new CaptionSchedule(frameRate, track.codec() == Codec.CEA_708);
        var mode = switch (builder.style) {
            case POP_ON -> Cea608Writer.Mode.POP_ON;
            case ROLL_UP -> Cea608Writer.Mode.ROLL_UP;
            case PAINT_ON -> Cea608Writer.Mode.PAINT_ON;
        };
        for (var service : serviceNames) {
            services.add(switch (service.kind()) {
                case CEA_608 -> new Line21(new Cea608Writer(service.number(), mode, builder.rollUpRows));
                case CEA_608_TEXT -> new Line21(new Cea608Writer(service.number(), Cea608Writer.Mode.TEXT, 0));
                case CEA_708 -> new Digital(service.number(), new Cea708Writer(mode, builder.rollUpRows),
                        mode == Cea608Writer.Mode.POP_ON);
            });
        }
    }

    /**
     * Returns a builder of an encoder for a track.
     *
     * @param track the {@link Codec#CEA_608} or {@link Codec#CEA_708} track the packets belong to
     * @param frameRate the frame rate of the video the captions go with, from 1 to 120 frames a second
     * @return the builder
     * @throws IllegalArgumentException if the track is not a closed caption track or the frame rate is out of range
     */
    public static Builder builder(Track track, Rational frameRate) {
        Objects.requireNonNull(track, "track");
        Objects.requireNonNull(frameRate, "frameRate");
        if (track.codec() != Codec.CEA_608 && track.codec() != Codec.CEA_708) {
            throw new IllegalArgumentException(track.codec().displayName() + " is not a closed caption codec");
        }
        if (frameRate.toDouble() < 1 || frameRate.toDouble() > 120) {
            throw new IllegalArgumentException("unsupported caption frame rate " + frameRate);
        }
        return new Builder(track, frameRate);
    }

    /**
     * Creates a closed caption track whose time base is the duration of a frame.
     *
     * @param codec {@link Codec#CEA_608} or {@link Codec#CEA_708}
     * @param id the track identifier
     * @param frameRate the frame rate of the video, such as {@code 30000/1001}
     * @return the track
     * @throws IllegalArgumentException if the codec is not a closed caption codec
     */
    public static DataTrack track(Codec codec, int id, Rational frameRate) {
        Objects.requireNonNull(codec, "codec");
        Objects.requireNonNull(frameRate, "frameRate");
        if (codec != Codec.CEA_608 && codec != Codec.CEA_708) {
            throw new IllegalArgumentException(codec.displayName() + " is not a closed caption codec");
        }
        return DataTrack.builder().id(id).codec(codec).timeBase(frameRate.reduce().invert()).build();
    }

    /**
     * {@return the track the packets belong to}
     */
    public Track track() {
        return track;
    }

    /**
     * {@return the frame rate of the video the captions go with}
     */
    public Rational frameRate() {
        return frameRate;
    }

    /**
     * {@return the services each cue is written to}
     */
    public List<CaptionService> services() {
        return serviceNames;
    }

    /**
     * Encodes one cue.
     *
     * @param cue the cue, which starts no earlier than the cue encoded before it; a cue that starts before the one
     * before it ends cuts that one short
     * @param markup the markup of the cue text
     * @return the packets of the frames that are complete, in order; the frames that may still change with the
     * next cue (the one the caption shown ends on, and those after the last data sent) come later
     * @throws IllegalArgumentException if the cue starts before the cue before it, or before time 0
     * @throws IllegalStateException if the encoder was flushed
     */
    public List<Packet> encode(SubtitleCue cue, SubtitleMarkup markup) {
        Objects.requireNonNull(cue, "cue");
        Objects.requireNonNull(markup, "markup");
        checkOpen();
        if (cue.startMicros() < 0 || cue.startMicros() < lastStart) {
            throw new IllegalArgumentException("cue starts at " + cue.startMicros() + " before "
                    + Math.max(0, lastStart));
        }
        lastStart = cue.startMicros();
        var text = Markup.parseCue(cue, markup, Markup.Context.of(cue));
        for (var service : services) {
            switch (service) {
                case Line21 line21 -> write(line21, cue, text);
                case Digital digital -> write(digital, cue, text);
                default -> throw new AssertionError(service);
            }
        }
        return packets(horizon());
    }

    /**
     * Sends one extended data services packet in field 2, at a time or as soon after it as the field is free.
     *
     * <p>The captions come first: the packet takes the first run of free pairs of field 2 long enough for it once
     * the captions of its frames are written, after the packets sent before it.
     *
     * @param packet the extended data services packet
     * @param micros the time to send it at, in microseconds
     * @return the packets of the frames that are complete, in order
     * @throws IllegalStateException if the encoder was flushed
     */
    public List<Packet> encode(XdsPacket packet, long micros) {
        Objects.requireNonNull(packet, "packet");
        checkOpen();
        var data = packet.data();
        var pairs = new int[2 + (data.length + 1) / 2];
        var start = packet.category().startCode();
        pairs[0] = start << 8 | packet.type();
        var sum = start + packet.type() + 0x0F;
        for (var index = 0; index < data.length; index += 2) {
            var second = index + 1 < data.length ? data[index + 1] : 0;
            pairs[1 + index / 2] = data[index] << 8 | second;
            sum += data[index] + second;
        }
        pairs[pairs.length - 1] = 0x0F << 8 | (-sum & 0x7F);
        schedule.defer(pairs, schedule.slot(schedule.frameAt(micros)));
        if (services.isEmpty()) {
            schedule.placeDeferred();
        }
        return packets(horizon());
    }

    /**
     * Erases the captions still shown at their ends and returns the packets of the frames left, up to the last
     * frame that holds data.
     *
     * @return the packets, in order
     * @throws IllegalStateException if the encoder was flushed
     */
    public List<Packet> flush() {
        checkOpen();
        for (var service : services) {
            if (service.end >= 0) {
                erase(service, service.end);
            }
        }
        schedule.placeDeferred();
        flushed = true;
        return packets(schedule.end());
    }

    private void checkOpen() {
        if (flushed) {
            throw new IllegalStateException("the caption encoder was flushed");
        }
    }

    /**
     * Writes a cue to a CEA-608 channel.
     */
    private void write(Line21 service, SubtitleCue cue, StyledText text) {
        var writer = service.writer;
        var field = writer.field();
        var start = schedule.frameAt(cue.startMicros());
        if (service.end >= 0) {
            if (schedule.frameAt(service.end) < start) {
                erase(service, service.end);
            } else {
                service.end = -1;
            }
        }
        var pairs = writer.caption(text);
        if (pairs.length == 0) {
            return;
        }
        var desired = Math.max(schedule.slot(start), service.next);
        if (service.popOn()) {
            var show = writer.show();
            var low = service.shown;
            var from = desired;
            while (true) {
                var slot = schedule.firstRun(field, show.length, from);
                if (schedule.placeBefore(field, pairs, low, slot) >= 0) {
                    schedule.placeAfter(field, show, slot);
                    service.shown = slot + show.length;
                    service.next = Math.max(service.next, service.shown);
                    break;
                }
                from = schedule.firstRun(field, pairs.length, low) + pairs.length;
            }
        } else {
            // the pair that changes the screen (the carriage return, the erase or the first character) on the frame
            // of the start
            var from = Math.max(schedule.slot(start) - writer.lead(), service.next);
            service.next = schedule.placeAfter(field, pairs, from) + pairs.length;
        }
        service.end = cue.endMicros();
    }

    /**
     * Writes a cue to a CEA-708 service.
     */
    private void write(Digital service, SubtitleCue cue, StyledText text) {
        var writer = service.writer;
        var start = schedule.frameAt(cue.startMicros());
        if (service.end >= 0) {
            if (schedule.frameAt(service.end) < start) {
                erase(service, service.end);
            } else {
                service.end = -1;
            }
        }
        var commands = writer.caption(text);
        if (commands.isEmpty()) {
            return;
        }
        var desired = Math.max(start, service.next);
        if (service.popOn()) {
            var show = writer.show();
            var frame = desired;
            while (!schedule.fits(service.number, show, frame)
                    || !schedule.dtvccBefore(service.number, commands, service.shown, frame)) {
                frame++;
            }
            schedule.dtvccAfter(service.number, show, frame);
            service.shown = frame + 1;
            service.next = Math.max(service.next, service.shown);
        } else {
            service.next = schedule.dtvccAfter(service.number, commands, desired) + 1;
        }
        service.end = cue.endMicros();
    }

    /**
     * Erases the caption a service shows, at a time or as soon after it as the data before allows.
     */
    private void erase(Service service, long micros) {
        var frame = schedule.frameAt(micros);
        switch (service) {
            case Line21 line21 -> {
                var pairs = line21.writer.erase();
                var slot = schedule.placeAfter(line21.writer.field(), pairs,
                        Math.max(schedule.slot(frame), line21.popOn() ? line21.shown : line21.next));
                line21.next = Math.max(line21.next, slot + pairs.length);
            }
            case Digital digital -> {
                var commands = digital.writer.erase();
                if (!commands.isEmpty()) {
                    var last = schedule.dtvccAfter(digital.number, commands,
                            Math.max(frame, digital.popOn ? digital.shown : digital.next));
                    digital.next = Math.max(digital.next, last + 1);
                }
            }
            default -> throw new AssertionError(service);
        }
        service.end = -1;
    }

    /**
     * Returns the first frame the services may still place data on: the frames before it are complete.
     */
    private int horizon() {
        var horizon = services.isEmpty() ? schedule.end() : Integer.MAX_VALUE;
        for (var service : services) {
            var bound = service.popOn() ? service.shown : service.next;
            var frame = service instanceof Line21 ? schedule.frameOf(bound) : bound;
            if (service.end >= 0) {
                frame = Math.min(frame, schedule.frameAt(service.end));
            }
            horizon = Math.min(horizon, frame);
        }
        return horizon;
    }

    /**
     * Returns the packets of the frames up to a frame.
     */
    private List<Packet> packets(int before) {
        var first = schedule.finalFrames();
        var frames = schedule.take(before);
        var packets = new ArrayList<Packet>(frames.size());
        for (var index = 0; index < frames.size(); index++) {
            var frame = first + index;
            var pts = frameDuration.rescale(frame, track.timeBase());
            var duration = frameDuration.rescale(frame + 1L, track.timeBase()) - pts;
            packets.add(new Packet(track.id(), frames.get(index), pts, pts, duration, true));
        }
        return packets;
    }
}
