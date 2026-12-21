package com.github.auties00.smalt.container.packaging;

import com.github.auties00.smalt.container.Muxer;
import com.github.auties00.smalt.container.internal.ConfigChanges;
import com.github.auties00.smalt.container.internal.MuxerCheckpoints;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.cenc.CencCipher;
import com.github.auties00.smalt.internal.codec.Ac3Configs;
import com.github.auties00.smalt.internal.header.AacRates;
import com.github.auties00.smalt.internal.header.AdtsHeader;
import com.github.auties00.smalt.internal.io.CallOutput;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.Rational;
import com.github.auties00.smalt.track.Track;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Writes the HLS packed audio segments (RFC 8216 clause 3.4) of one audio track: AAC in ADTS framing, MP3, AC-3 or
 * E-AC-3 frames, each segment opening with an ID3v2.4 tag whose {@code PRIV} frame of
 * {@code com.apple.streaming.transportStreamTimestamp} holds the 33-bit MPEG-2 timestamp of its first frame, as an
 * eight-octet big-endian number. A segment ends before the first frame that starts at least the segment duration
 * after it.
 *
 * <p>With a {@code SAMPLE-AES} key the frames are encrypted as Apple's "MPEG-2 Stream Encryption Format for HTTP Live
 * Streaming" defines for packed audio: an ADTS frame keeps its header and the 16 bytes after it clear and has the
 * whole 16-byte blocks after them encrypted with AES-128 in CBC mode, the chain started from the initialization
 * vector at each frame; each AC-3 or E-AC-3 syncframe keeps its first 16 bytes clear and has the whole blocks after
 * them encrypted, one chain per frame; the bytes after the last whole block stay clear. The tag of an encrypted
 * segment also holds the audio setup information in a {@code PRIV} frame of
 * {@code com.apple.streaming.audioDescription}: the audio type ({@code zaac}, {@code zach} or {@code zacp} for AAC,
 * HE-AAC and HE-AAC v2, {@code zac3}, {@code zec3}), the priming in samples, the version 1 and the setup data (the
 * {@code AudioSpecificConfig}, or the {@code dac3} or {@code dec3} payload).
 *
 * <p>Each segment is held in memory until it ends. Instances are not thread-safe.
 */
final class PackedAudioMuxer implements Muxer {
    static {
        // a segment muxer of a package is never driven by a writer that holds its output
        MuxerCheckpoints.register(PackedAudioMuxer.class, (muxer, hold) -> hold ? null : ((PackedAudioMuxer) muxer).checkpoint()::run);
    }

    /**
     * Opens the sink of a media segment once it is complete.
     */
    @FunctionalInterface
    interface SegmentOpener {
        /**
         * Opens the sink of a media segment.
         *
         * @param sequence the segment number, from one
         * @param startMicros the presentation time of its first frame
         * @param durationMicros its duration
         * @return the sink, which the muxer closes
         */
        MediaSink open(int sequence, long startMicros, long durationMicros) throws IOException, InterruptedException;
    }

    /**
     * The owner of the ID3 {@code PRIV} frame that times a packed audio segment.
     */
    private static final String TIMESTAMP_OWNER = "com.apple.streaming.transportStreamTimestamp";

    /**
     * The owner of the ID3 {@code PRIV} frame holding the audio setup information of an encrypted segment.
     */
    private static final String SETUP_OWNER = "com.apple.streaming.audioDescription";

    /**
     * The clear bytes at the start of an encrypted frame, after an ADTS header.
     */
    private static final int LEADER = 16;

    /**
     * The 90 kHz time base of MPEG-2 timestamps.
     */
    private static final Rational MPEG2 = Rational.timeBaseOf(90_000);

    private final SegmentOpener opener;

    /**
     * Carries the writes of the segments, which are made again whole when they are interrupted.
     */
    private final CallOutput output = new CallOutput(MediaSink.memory());
    private final long segmentMicros;

    /**
     * The MPEG-2 timestamp of media time zero.
     */
    private final long zeroTicks;

    /**
     * The cipher of {@code SAMPLE-AES} encryption, or {@code null} for clear frames.
     */
    private final CencCipher cipher;

    /**
     * The initialization vector of every frame, or {@code null}.
     */
    private final byte[] iv;

    private AudioTrack track;

    /**
     * The ADTS header fields of an AAC track, or {@code null}.
     */
    private AdtsHeader adts;

    /**
     * The configuration {@link #adts} comes from.
     */
    private byte[] config;

    /**
     * The audio setup information of encrypted segments, or {@code null}.
     */
    private byte[] setup;

    /**
     * The frames of the open segment, or {@code null} while none is open.
     */
    private ByteArrayOutputStream segment;

    private int sequence;
    private long segmentStart;
    private long segmentTicks;
    private long segmentEnd;

    /**
     * The duration of the last frame, in microseconds, which a frame of unknown duration lasts too.
     */
    private long lastDuration;

    private boolean finished;

    /**
     * Whether {@link #startSegment()} asked for a segment to start at the next frame.
     */
    private boolean cutNext;

    /**
     * Constructs a muxer.
     *
     * @param opener opens the sink of each segment
     * @param segmentMicros the shortest segment, in microseconds
     * @param zeroTicks the MPEG-2 timestamp of media time zero
     * @param key the 16-byte {@code SAMPLE-AES} key, or {@code null} for clear frames
     * @param iv the 16-byte initialization vector of the key, or {@code null}
     */
    PackedAudioMuxer(SegmentOpener opener, long segmentMicros, long zeroTicks, byte[] key, byte[] iv) {
        this.opener = Objects.requireNonNull(opener, "opener");
        this.segmentMicros = segmentMicros;
        this.zeroTicks = zeroTicks;
        this.cipher = key == null ? null : new CencCipher(key);
        this.iv = iv == null ? null : iv.clone();
    }

    /**
     * Returns whether packed audio can carry a codec.
     *
     * @param codec the codec of the track
     * @return {@code true} for AAC, MP3, AC-3 and E-AC-3
     */
    static boolean supports(Codec codec) {
        return codec == Codec.AAC || codec == Codec.MP3 || codec == Codec.AC3 || codec == Codec.EAC3;
    }

    /**
     * Returns the extension of the packed audio segments of a codec.
     *
     * @param codec a codec {@link #supports(Codec)} accepts
     * @return the extension, with its dot
     */
    static String extension(Codec codec) {
        return switch (codec) {
            case AAC -> ".aac";
            case MP3 -> ".mp3";
            case AC3 -> ".ac3";
            case EAC3 -> ".ec3";
            default -> throw new IllegalArgumentException("packed audio cannot carry " + codec.displayName());
        };
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if the track is not AAC, MP3, AC-3 or E-AC-3 audio, is MP3 under a
     * {@code SAMPLE-AES} key, or is AAC without its configuration
     * @throws IllegalStateException if a track was already declared
     * @throws MediaException.Malformed if the configuration of an AAC track is truncated
     * @throws MediaException.Unsupported if the configuration of an AAC track cannot be expressed in an ADTS header
     */
    @Override
    public void addTrack(Track track) throws MediaException.Malformed, MediaException.Unsupported {
        Objects.requireNonNull(track, "track");
        if (this.track != null) {
            throw new IllegalStateException("a packed audio stream carries one track");
        }
        if (!(track instanceof AudioTrack audio) || !supports(track.codec())) {
            throw new IllegalArgumentException("packed audio cannot carry " + track.codec().displayName());
        }
        if (cipher != null && track.codec() == Codec.MP3) {
            throw new IllegalArgumentException("SAMPLE-AES defines no encryption of MP3 packed audio");
        }
        if (track.codec() == Codec.AAC) {
            config = track.codecConfig().orElse(null);
            adts = AdtsHeader.fromAudioSpecificConfig(config);
        }
        if (cipher != null) {
            setup = setup(audio);
        }
        this.track = audio;
    }

    /**
     * Returns the audio setup information of an encrypted track.
     *
     * @param audio the track
     * @return the audio type, priming, version and setup data
     * @throws IllegalArgumentException if the setup data is longer than 255 bytes
     */
    private static byte[] setup(AudioTrack audio) {
        var data = audio.codecConfig().orElse(null);
        if (data == null) {
            data = Ac3Configs.declared(audio.codec() == Codec.EAC3, audio.sampleRate(), audio.layout().orElse(null));
        }
        if (data.length > 255) {
            throw new IllegalArgumentException("a SAMPLE-AES " + audio.codec().displayName()
                    + " stream needs a codec configuration of at most 255 bytes");
        }
        var type = switch (audio.codec()) {
            case AAC -> switch (data.length > 0 ? (data[0] & 0xFF) >>> 3 : 2) {
                case 5 -> "zach";
                case 29 -> "zacp";
                default -> "zaac";
            };
            case AC3 -> "zac3";
            default -> "zec3";
        };
        var skip = Math.max(0, audio.skipSamples());
        if (audio.codec() == Codec.AAC && data.length >= 2 && (data[0] & 0xFF) >>> 3 != 31 && audio.sampleRate() > 0) {
            // the priming counts samples of the core rate, which an output rate of HE-AAC doubles
            var core = AacRates.rate((data[0] & 0x07) << 1 | (data[1] & 0xFF) >>> 7);
            if (core > 0 && core < audio.sampleRate()) {
                skip = Math.round((double) skip * core / audio.sampleRate());
            }
        }
        var priming = (int) Math.min(0xFFFF, skip);
        var out = new ByteArrayOutputStream(8 + data.length);
        out.writeBytes(type.getBytes(StandardCharsets.US_ASCII));
        out.write(priming >> 8);
        out.write(priming);
        out.write(1);
        out.write(data.length);
        out.writeBytes(data);
        return out.toByteArray();
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if the packet belongs to another track or has no timestamp
     * @throws IllegalStateException if no track was declared or the muxer is finished
     * @throws IOException if writing the sink fails
     * @throws MediaException.Malformed if an AAC packet changes to a truncated configuration
     * @throws MediaException.Unsupported if an AAC packet changes to a configuration ADTS cannot express
     * @throws MediaException.CapacityExceeded if an AAC frame is too large for an ADTS frame
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public void writePacket(Packet packet) throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.CapacityExceeded, InterruptedException {
        output.begin();
        try {
            put(packet);
        } finally {
            output.end();
        }
    }

    /**
     * Ends the segment being written at the next frame: the next frame written starts a new segment whatever the
     * segment duration.
     *
     * @throws IllegalStateException if the muxer is finished
     */
    void startSegment() {
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        cutNext = true;
    }

    private void put(Packet packet) throws IOException, MediaException.Malformed, MediaException.Unsupported,
            MediaException.CapacityExceeded {
        Objects.requireNonNull(packet, "packet");
        if (finished) {
            throw new IllegalStateException("the muxer is finished");
        }
        if (track == null) {
            throw new IllegalStateException("no track was declared");
        }
        if (packet.trackId() != track.id()) {
            throw new IllegalArgumentException("packet for undeclared track " + packet.trackId());
        }
        var time = packet.pts() != Packet.NO_TIMESTAMP ? packet.pts() : packet.dts();
        if (time == Packet.NO_TIMESTAMP) {
            throw new IllegalArgumentException("a packed audio frame needs a timestamp");
        }
        var micros = track.timeBase().toMicros(time);
        if (segment != null && (cutNext || micros - segmentStart >= segmentMicros)) {
            flush();
        }
        cutNext = false;
        if (segment == null) {
            segment = new ByteArrayOutputStream();
            segmentStart = micros;
            segmentTicks = (zeroTicks + track.timeBase().rescale(time, MPEG2)) & ((1L << 33) - 1);
        }
        var frame = frame(packet);
        if (cipher != null) {
            encrypt(frame);
        }
        segment.writeBytes(frame);
        var coded = codedMicros(frame);
        if (coded > 0) {
            lastDuration = coded;
        } else if (packet.duration() > 0) {
            lastDuration = track.timeBase().toMicros(packet.duration());
        }
        segmentEnd = Math.max(segmentEnd, micros + lastDuration);
    }

    /**
     * Returns the bytes of one frame: an AAC access unit behind its ADTS header, or the frame as it is.
     *
     * @param packet the packet of the track
     * @return the frame
     */
    private byte[] frame(Packet packet) throws MediaException.Malformed, MediaException.Unsupported,
            MediaException.CapacityExceeded {
        if (adts == null) {
            return packet.data().clone();
        }
        var changed = ConfigChanges.changed(packet, config);
        if (changed != null) {
            adts = AdtsHeader.fromAudioSpecificConfig(changed);
            config = changed;
        }
        var length = AdtsHeader.SIZE + packet.size();
        if (length > AdtsHeader.MAX_FRAME_LENGTH) {
            throw new MediaException.CapacityExceeded("an AAC frame of " + packet.size()
                    + " bytes does not fit an ADTS frame");
        }
        var frame = new byte[length];
        adts.write(frame, 0, length);
        System.arraycopy(packet.data(), 0, frame, AdtsHeader.SIZE, packet.size());
        return frame;
    }

    /**
     * Returns the duration of a frame's samples from its header: a packed audio frame plays whole, the samples a
     * packet's shorter duration trims (the padding of the last frame) included.
     *
     * @param frame the frame, its header clear
     * @return the duration in microseconds, or 0 when the header gives none
     */
    private long codedMicros(byte[] frame) {
        long samples;
        int rate;
        if (adts != null) {
            samples = 1024;
            rate = adts.sampleRate();
        } else if (track.codec() == Codec.MP3) {
            if (frame.length < 4) {
                return 0;
            }
            var version = (frame[1] >>> 3) & 3;
            var index = (frame[2] >>> 2) & 3;
            if (version == 1 || index == 3) {
                return 0;
            }
            int[][] rates = {{11025, 12000, 8000}, {0, 0, 0}, {22050, 24000, 16000}, {44100, 48000, 32000}};
            samples = version == 3 ? 1152 : 576;
            rate = rates[version][index];
        } else {
            return ac3Micros(frame);
        }
        return rate > 0 ? samples * 1_000_000 / rate : 0;
    }

    /**
     * Returns the duration of an AC-3 syncframe, or of an E-AC-3 frame: its syncframes of independent substream
     * zero, each of 256-sample blocks (ATSC A/52 Annex E).
     *
     * @param frame the bytes of the AC-3 or E-AC-3 frame
     * @return the duration in microseconds, or 0 when a header is damaged
     */
    private static long ac3Micros(byte[] frame) {
        int[] rates = {48000, 44100, 32000};
        int[] blocks = {1, 2, 3, 6};
        var micros = 0L;
        for (var position = 0; frame.length - position >= 6; ) {
            var size = Ac3Configs.frameLength(frame, position, frame.length - position);
            if (size <= 0) {
                return 0;
            }
            var fscod = (frame[position + 4] & 0xFF) >>> 6;
            if ((frame[position + 5] & 0xFF) >>> 3 <= 10) {
                micros += fscod < 3 ? 1536L * 1_000_000 / rates[fscod] : 0;
            } else if (Ac3Configs.startsAccessUnit(frame, position)) {
                var code = (frame[position + 4] >>> 4) & 3;
                var rate = fscod == 3 ? rates[code] / 2 : rates[fscod];
                micros += 256L * (fscod == 3 ? 6 : blocks[code]) * 1_000_000 / rate;
            }
            position += size;
        }
        return micros;
    }

    /**
     * Encrypts a frame in place: an ADTS frame after its header and leader, or each syncframe of an AC-3 or E-AC-3
     * frame after its leader, one chain over the frame.
     *
     * @param frame the bytes of the frame, replaced by their encryption
     */
    private void encrypt(byte[] frame) {
        cipher.restartChain(iv);
        if (adts != null) {
            if (frame.length - AdtsHeader.SIZE > LEADER) {
                cipher.cbcChained(true, frame, AdtsHeader.SIZE + LEADER, frame.length - AdtsHeader.SIZE - LEADER);
            }
            return;
        }
        for (var position = 0; frame.length - position >= 6; ) {
            var size = Ac3Configs.frameLength(frame, position, frame.length - position);
            if (size <= 0 || size > frame.length - position) {
                size = frame.length - position;
            }
            if (size > LEADER) {
                cipher.cbcChained(true, frame, position + LEADER, size - LEADER);
            }
            position += size;
        }
    }

    /**
     * Writes the open segment: its ID3 tag and its frames.
     */
    private void flush() throws IOException {
        var tag = tag();
        var data = segment.toByteArray();
        var number = ++sequence;
        var start = segmentStart;
        var duration = Math.max(0, segmentEnd - segmentStart);
        output.step(() -> {
            try (var sink = opener.open(number, start, duration)) {
                sink.write(ByteBuffer.wrap(tag));
                sink.write(ByteBuffer.wrap(data));
                sink.finish();
            }
        });
        segment = null;
    }

    /**
     * Returns the ID3v2.4 tag of the open segment.
     *
     * @return the tag
     */
    private byte[] tag() {
        var frames = new ByteArrayOutputStream();
        var stamp = new byte[8];
        for (var index = 0; index < 8; index++) {
            stamp[7 - index] = (byte) (segmentTicks >>> (8 * index));
        }
        privateFrame(frames, TIMESTAMP_OWNER, stamp);
        if (setup != null) {
            privateFrame(frames, SETUP_OWNER, setup);
        }
        var out = new ByteArrayOutputStream(10 + frames.size());
        out.writeBytes(new byte[]{'I', 'D', '3', 4, 0, 0});
        synchsafe(out, frames.size());
        out.writeBytes(frames.toByteArray());
        return out.toByteArray();
    }

    /**
     * Writes an ID3v2.4 {@code PRIV} frame.
     *
     * @param out the frames being written
     * @param owner the owner identifier
     * @param data the private data
     */
    private static void privateFrame(ByteArrayOutputStream out, String owner, byte[] data) {
        var name = owner.getBytes(StandardCharsets.ISO_8859_1);
        out.writeBytes(new byte[]{'P', 'R', 'I', 'V'});
        synchsafe(out, name.length + 1 + data.length);
        out.write(0);
        out.write(0);
        out.writeBytes(name);
        out.write(0);
        out.writeBytes(data);
    }

    /**
     * Writes a 28-bit synchsafe integer.
     *
     * @param out the bytes being written
     * @param value the integer, below {@code 2^28}
     */
    private static void synchsafe(ByteArrayOutputStream out, int value) {
        out.write(value >> 21 & 0x7F);
        out.write(value >> 14 & 0x7F);
        out.write(value >> 7 & 0x7F);
        out.write(value & 0x7F);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Writes the last segment.
     *
     * @throws IllegalStateException if the muxer is already finished
     * @throws IOException if writing the sink fails
     * @throws InterruptedException if the thread is interrupted while it waits for the sink
     */
    @Override
    public void finish() throws IOException, InterruptedException {
        var finished = this.finished;
        var segment = this.segment;
        var sequence = this.sequence;
        output.<RuntimeException, RuntimeException, RuntimeException>finish(this::complete, () -> {
            this.finished = finished;
            this.segment = segment;
            this.sequence = sequence;
        });
    }

    /**
     * Records the state of the muxer between two of its calls, for a package whose finish is taken back.
     *
     * @return puts the muxer back to this time; the segments it wrote since are the caller's to take back
     */
    private Runnable checkpoint() {
        var adts = this.adts;
        var config = this.config;
        var setup = this.setup;
        var segment = this.segment == null ? null : this.segment.toByteArray();
        var sequence = this.sequence;
        var segmentStart = this.segmentStart;
        var segmentTicks = this.segmentTicks;
        var segmentEnd = this.segmentEnd;
        var lastDuration = this.lastDuration;
        var finished = this.finished;
        var cutNext = this.cutNext;
        var position = output.checkpoint();
        return () -> {
            this.adts = adts;
            this.config = config;
            this.setup = setup;
            if (segment == null) {
                this.segment = null;
            } else {
                this.segment = new ByteArrayOutputStream(segment.length);
                this.segment.writeBytes(segment);
            }
            this.sequence = sequence;
            this.segmentStart = segmentStart;
            this.segmentTicks = segmentTicks;
            this.segmentEnd = segmentEnd;
            this.lastDuration = lastDuration;
            this.finished = finished;
            this.cutNext = cutNext;
            position.run();
        };
    }

    private void complete() throws IOException {
        if (finished) {
            throw new IllegalStateException("the muxer is already finished");
        }
        finished = true;
        if (segment != null) {
            flush();
        }
    }

    @Override
    public void close() {
        finished = true;
        segment = null;
        output.close();
    }
}
