/* Ports minimp3 (minimp3.h). By lieff; CC0 1.0. Modified for Smalt. */
package com.github.auties00.smalt.audio.mp3;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioDecoder;
import com.github.auties00.smalt.audio.AudioDecoderOptions;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.check.Checks;
import com.github.auties00.smalt.internal.codec.DecoderRestarts;
import com.github.auties00.smalt.internal.codec.PendingOutput;
import com.github.auties00.smalt.internal.header.MpegAudioHeader;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;

import java.util.Arrays;
import java.util.Objects;

/**
 * Decodes MPEG-1, MPEG-2 and MPEG-2.5 Layer III audio (MP3) into planar float samples.
 *
 * <p>The decoder accepts tracks of codec {@link Codec#MP3}. A packet holds one or more complete frames, each
 * starting with its four-byte header; bytes after the last whole frame are ignored. Every frame yields one
 * {@link AudioBuffer} of 1152 (MPEG-1) or 576 (MPEG-2 and MPEG-2.5) samples per channel, in the frame's own sample
 * rate and channel count: a stream that switches between mono and stereo, or between sample rates, produces buffers
 * of different formats. Dual-channel frames decode to a {@link ChannelLayout#STEREO} buffer. Samples are scaled so
 * that full-scale 16-bit output corresponds to {@code [-1, 1)}. A frame that carries the ISO/IEC 13818-3
 * multichannel extension decodes to its MPEG-1 compatible two channels, the {@code Lo/Ro} downmix.
 *
 * <p>Main data that begins in earlier frames (the bit reservoir) is carried across packets, so packets must be fed
 * in stream order. A frame whose reservoir bytes are missing (the first frames after starting mid-stream) and a
 * frame whose side information is inconsistent decode to silence of the full frame length, which keeps the output
 * aligned with the packet timestamps; an inconsistent frame also resets the decoder state. A frame whose reservoir
 * bytes were in frames lost through {@link #conceal(int)} is concealed instead. A change of version or
 * sample rate between frames resets the filterbank and reservoir, as does starting a new stream.
 *
 * <p>With {@link Mp3DecoderOptions#crcCheck()} on (the default), a frame whose CRC-16 word does not match its
 * protected bits is concealed, as is every frame of a packet flagged {@link PacketFlag#CORRUPT}: the subband samples
 * of the last decoded granule are repeated through the synthesis filterbank at half the amplitude, halving again for
 * each further concealed frame in a row, and from the fifth concealed frame in a row on the output fades to silence.
 * The concealed frame keeps its full length, so the output stays aligned with the packet timestamps; the main data of
 * a concealed frame still joins the bit reservoir for the frames after it.
 *
 * <p>{@link #sampleRate()} and {@link #layout()} report the track's declared format until the first frame is
 * decoded, and the format of the first decoded frame afterwards. Every whole frame of a packet is
 * one block; none is held back for {@link #finish()}, and packets may follow it. Encoder delay and padding are not
 * removed here: readers apply {@link AudioTrack#skipSamples()} and {@link AudioTrack#duration()} as the demuxer
 * documents.
 *
 * <p>Instances are not thread-safe.
 *
 * @implNote This implementation follows minimp3's table layouts, Huffman decoding scheme, IMDCT
 * factorization and float polyphase synthesis. The synthesis stages run on the Vector API when it
 * is enabled, with output identical to the scalar path.
 */
public final class Mp3Decoder implements AudioDecoder {
    static {
        // a restart reproduces the state after the packets a seek decodes before its point, but for the IIR filter
        // of the de-emphasis
        DecoderRestarts.register(Mp3Decoder.class, decoder -> ((Mp3Decoder) decoder).deemphasis == null);
    }

    /**
     * The largest number of samples per channel of one frame.
     */
    private static final int MAX_FRAME_SAMPLES = 1152;

    /**
     * The status of a frame whose samples were decoded.
     */
    private static final int DECODED = 0;

    /**
     * The status of a frame that decodes to silence.
     */
    private static final int SILENT = 1;

    /**
     * The status of a frame to conceal.
     */
    private static final int CONCEAL = 2;

    /**
     * The number of concealed frames in a row whose repetition is still heard; later ones are silent.
     */
    private static final int AUDIBLE_CONCEALMENT = 4;

    /**
     * The resource bounds the decoder enforces.
     */
    private final MediaLimits limits;

    /**
     * The de-emphasis of the output, or {@code null} when {@link Mp3DecoderOptions#deemphasis()} is off.
     */
    private final Mp3Deemphasis deemphasis;

    /**
     * The {@code emphasis} field of the last frame header read.
     */
    private int emphasis;

    /**
     * Whether frames failing their CRC-16 are concealed.
     */
    private final boolean crcCheck;

    /**
     * The Layer III decoder and its reservoir and overlap state.
     */
    private final Layer3 layer3;

    /**
     * The synthesis kernel.
     */
    private final SynthesisKernel kernel;

    /**
     * The reader over the current frame.
     */
    private final BitReader frameBits;

    /**
     * The subband samples of the current granule, channel 1 at index 576.
     */
    private final float[] grbuf;

    /**
     * The polyphase filterbank history carried between granules.
     */
    private final float[] qmfState;

    /**
     * The working area of the filterbank: the history followed by the new slots.
     */
    private final float[] lins;

    /**
     * The subband samples of the last decoded granule, in the layout of {@link #grbuf}.
     */
    private final float[] lastGood;

    /**
     * The number of channels of {@link #lastGood}, or {@code 0} when it holds nothing.
     */
    private int lastGoodChannels;

    /**
     * The number of frames concealed in a row.
     */
    private int concealedRun;

    /**
     * The number of frames concealed since the decoder was created.
     */
    private long concealedFrames;

    /**
     * Whether frames were lost since the last decoded frame, so a frame whose main data begins in them is concealed
     * rather than silent.
     */
    private boolean afterLoss;

    /**
     * The header of the previous frame, or {@code 0} before the first.
     */
    private int previousHeader;

    /**
     * The output buffer of the current format, or {@code null} before the first frame.
     */
    private AudioBuffer buffer;

    /**
     * The sampling rate reported by {@link #sampleRate()}.
     */
    private int sampleRate;

    /**
     * The layout reported by {@link #layout()}.
     */
    private ChannelLayout layout;

    private final PendingOutput output = new PendingOutput();

    /**
     * The payload of the packet whose frames are due, or {@code null}.
     */
    private byte[] coded;

    /**
     * The index of the next frame in {@link #coded}.
     */
    private int codedOffset;

    /**
     * Whether the packet is flagged corrupt, so every frame of it is concealed.
     */
    private boolean codedCorrupt;

    /**
     * The number of lost frames still due.
     */
    private int concealing;

    /**
     * Whether a frame was decoded, which fixes {@link #sampleRate} and {@link #layout}.
     */
    private boolean started;

    /**
     * Creates a decoder for an MP3 track under {@link MediaLimits#DEFAULT}.
     *
     * @param track the track; its codec is {@link Codec#MP3}
     * @throws IllegalArgumentException if the codec is not
     */
    public Mp3Decoder(AudioTrack track) {
        this(track, AudioDecoderOptions.defaults());
    }

    /**
     * Constructs a decoder for an MP3 track under the limits of codec-independent options.
     *
     * <p>Only {@link AudioDecoderOptions#limits()} applies: the decoder always outputs the
     * stream's own sampling rate, whatever {@link AudioDecoderOptions#preferredSampleRate()}
     * asks for. The channel count of every frame is checked against
     * {@link MediaLimits#maxChannels()} before it is decoded.
     *
     * @param track the track; its codec is {@link Codec#MP3}
     * @param options the codec-independent options, of which only the limits apply
     * @throws IllegalArgumentException if the codec is not
     */
    public Mp3Decoder(AudioTrack track, AudioDecoderOptions options) {
        this(track, Mp3DecoderOptions.builder().limits(options.limits()).build(), SynthesisKernel.create());
    }

    /**
     * Constructs a decoder for an MP3 track with MP3 specific options.
     *
     * @param track the track; its codec is {@link Codec#MP3}
     * @param options the limits, CRC check and de-emphasis settings
     * @throws IllegalArgumentException if the codec is not
     */
    public Mp3Decoder(AudioTrack track, Mp3DecoderOptions options) {
        this(track, options, SynthesisKernel.create());
    }

    /**
     * Creates a decoder under {@link MediaLimits#DEFAULT} that uses a specific synthesis kernel;
     * tests compare the kernels with it.
     *
     * @param track the track; its codec is {@link Codec#MP3}
     * @param kernel the synthesis kernel
     */
    Mp3Decoder(AudioTrack track, SynthesisKernel kernel) {
        this(track, Mp3DecoderOptions.defaults(), kernel);
    }

    /**
     * Creates a decoder that uses specific options and a specific synthesis kernel.
     *
     * @param track the track; its codec is {@link Codec#MP3}
     * @param options the limits, CRC check and de-emphasis settings
     * @param kernel the synthesis kernel
     */
    private Mp3Decoder(AudioTrack track, Mp3DecoderOptions options, SynthesisKernel kernel) {
        Objects.requireNonNull(track, "track");
        if (track.codec() != Codec.MP3) {
            throw new IllegalArgumentException("not an MP3 track: " + track.codec());
        }
        this.limits = options.limits();
        this.crcCheck = options.crcCheck();
        this.deemphasis = options.deemphasis() ? new Mp3Deemphasis() : null;
        this.kernel = Objects.requireNonNull(kernel, "kernel");
        this.layer3 = new Layer3(kernel);
        this.frameBits = new BitReader();
        this.grbuf = new float[2 * 576];
        this.qmfState = new float[15 * 64];
        this.lins = new float[(18 + 15) * 64];
        this.lastGood = new float[2 * 576];
        this.sampleRate = track.sampleRate();
        this.layout = track.layout().orElse(ChannelLayout.STEREO);
    }

    @Override
    public int sampleRate() {
        return sampleRate;
    }

    @Override
    public ChannelLayout layout() {
        return layout;
    }

    @Override
    public void decode(Packet packet) throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        Objects.requireNonNull(packet, "packet");
        output.requireDrained();
        coded = packet.data();
        codedOffset = 0;
        codedCorrupt = packet.flags().contains(PacketFlag.CORRUPT);
        output.open();
    }

    /**
     * {@inheritDoc}
     *
     * @throws MediaException.Malformed if the packet does not start with a valid frame header, or is
     * otherwise corrupt
     * @throws MediaException.Unsupported if the packet starts with a Layer I or Layer II frame
     * @throws MediaException.LimitExceeded if a frame has more channels than the limits allow
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public AudioBuffer poll() throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        if (!output.take()) {
            return null;
        }
        AudioBuffer block;
        if (concealing > 0) {
            concealing--;
            block = concealFrame(previousHeader);
        } else {
            block = nextFrame();
        }
        if (block != null) {
            if (deemphasis != null) {
                deemphasis.apply(block, emphasis);
            }
            output.open();
        }
        return block;
    }

    /**
     * {@inheritDoc}
     *
     * @return {@code true}
     */
    @Override
    public boolean supportsConcealment() {
        return true;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The concealment unit is the frame length of the last decoded frame (1152 samples per channel for MPEG-1,
     * 576 for MPEG-2 and MPEG-2.5), or 1152 before the first frame. Every lost frame is concealed as a frame failing
     * its CRC is (see the class description), so the run of concealed frames, which fades to silence, continues
     * across the lost frames and the damaged ones around them. A frame after the loss whose main data begins in a
     * lost frame is concealed too, instead of decoding to silence.
     *
     * @throws IllegalArgumentException if {@code samples} is not positive
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public int conceal(int samples) throws InterruptedException {
        ParallelBands.checkStop();
        Checks.positive("samples", samples);
        output.requireDrained();
        var header = previousHeader;
        var unit = header == 0 ? MAX_FRAME_SAMPLES : MpegAudioHeader.samplesPerFrame(header);
        var frames = Math.min(Math.max(1, (samples + unit / 2) / unit), Integer.MAX_VALUE / unit);
        layer3.dropReservoir();
        afterLoss = true;
        concealing = frames;
        output.open();
        return frames * unit;
    }

    /**
     * Conceals one lost frame.
     *
     * @param header the header of the last decoded frame, or {@code 0} before the first, which conceals with
     * silence in the track's format (44.1 kHz when the track declares no rate)
     * @return the frame's samples, before de-emphasis
     */
    private AudioBuffer concealFrame(int header) {
        if (header == 0) {
            var out = outputBuffer(layout, sampleRate > 0 ? sampleRate : 44100);
            for (var plane = 0; plane < out.channels(); plane++) {
                Arrays.fill(out.plane(plane), 0, MAX_FRAME_SAMPLES, 0);
            }
            out.setFrames(MAX_FRAME_SAMPLES);
            return out;
        }
        var channels = MpegAudioHeader.channels(header);
        var out = outputBuffer(channels, MpegAudioHeader.sampleRate(header));
        conceal(header, channels, out.plane(0), out.plane(channels - 1));
        out.setFrames(MpegAudioHeader.samplesPerFrame(header));
        return out;
    }

    /**
     * {@return the number of frames concealed since the decoder was created}
     */
    long concealedFrames() {
        return concealedFrames;
    }

    /**
     * Decodes the next whole frame of the packet, whose payload is dropped once no frame follows or one fails.
     *
     * @return the frame's samples, before de-emphasis, or {@code null} when no frame is left
     * @throws MediaException.Malformed if the payload does not start with a valid frame header
     * @throws MediaException.Unsupported.MissingProvider if the payload starts with a Layer II frame
     * @throws MediaException.Unsupported.Feature if the payload starts with a Layer I frame
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     */
    private AudioBuffer nextFrame()
            throws MediaException.Malformed, MediaException.Unsupported.MissingProvider,
                   MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        var data = coded;
        if (data == null) {
            return null;
        }
        coded = null;
        var offset = codedOffset;
        var length = data.length;
        if (length - offset < MpegAudioHeader.SIZE) {
            if (offset == 0) {
                throw new MediaException.Malformed("MP3 packet of " + length + " bytes has no frame header");
            }
            return null;
        }
        var header = MpegAudioHeader.read(data, offset);
        if (!MpegAudioHeader.isValid(header)) {
            if (offset == 0) {
                throw new MediaException.Malformed("packet does not start with an MPEG audio frame header");
            }
            return null;
        }
        if (MpegAudioHeader.layer(header) != 3) {
            if (offset == 0) {
                var message = "MPEG audio Layer " + MpegAudioHeader.layer(header) + " frame in an MP3 track";
                if (MpegAudioHeader.layer(header) == 2) {
                    throw new MediaException.Unsupported.MissingProvider(Codec.MP2, message, null);
                }
                throw new MediaException.Unsupported.Feature("mpeg audio layer "
                        + MpegAudioHeader.layer(header), message);
            }
            return null;
        }
        var size = MpegAudioHeader.frameBytes(header, 0);
        if (size == 0) {
            size = freeFormatSize(data, offset, header);
        } else {
            size += MpegAudioHeader.padding(header);
        }
        // the emphasis field, the last two bits of the header
        emphasis = header & 3;
        var block = decodeFrame(header, data, offset, Math.min(size, length - offset), codedCorrupt);
        coded = data;
        codedOffset = offset + size;
        return block;
    }

    /**
     * Returns the size of a free-format frame inside a packet: up to the next compatible header
     * that starts a run of frames of the same size (each plus its padding slot) ending exactly at
     * the end of the packet, or to the end of the packet.
     *
     * <p>Main data can hold the bytes of a compatible header; requiring the whole run keeps such a
     * pattern from splitting a packet that holds a single frame.
     *
     * @param data the packet payload
     * @param offset the index of the frame
     * @param header the frame header
     * @return the frame size in bytes
     */
    private static int freeFormatSize(byte[] data, int offset, int header) {
        var end = Math.min(data.length, offset + Layer3.MAX_FRAME_PAYLOAD);
        for (var k = offset + MpegAudioHeader.SIZE; k + MpegAudioHeader.SIZE <= end; k++) {
            if (data[k] == (byte) 0xFF && MpegAudioHeader.isCompatible(header, MpegAudioHeader.read(data, k))
                    && endsRun(data, k, k - offset - MpegAudioHeader.padding(header), header)) {
                return k - offset;
            }
        }
        return data.length - offset;
    }

    /**
     * Returns whether a run of free-format frames of one unpadded size, each followed by the next,
     * leads from an offset exactly to the end of a packet.
     *
     * @param data the packet payload
     * @param offset the index of the first frame of the run
     * @param size the unpadded frame size
     * @param header the header the frames must be compatible with
     * @return {@code true} when the run ends at the end of the packet
     */
    private static boolean endsRun(byte[] data, int offset, int size, int header) {
        if (size <= MpegAudioHeader.SIZE) {
            return false;
        }
        while (offset + MpegAudioHeader.SIZE <= data.length) {
            var next = MpegAudioHeader.read(data, offset);
            if (!MpegAudioHeader.isValid(next) || !MpegAudioHeader.isCompatible(header, next)) {
                return false;
            }
            offset += size + MpegAudioHeader.padding(next);
        }
        return offset == data.length;
    }

    /**
     * Decodes one frame.
     *
     * @param header the frame header
     * @param data the packet payload
     * @param offset the index of the frame header
     * @param length the number of frame bytes available
     * @param corrupt whether the frame is concealed whatever its CRC
     * @return the frame's samples
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.LimitExceeded if the frame has more channels than the limits allow
     */
    private AudioBuffer decodeFrame(int header, byte[] data, int offset, int length, boolean corrupt)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        if (previousHeader != 0 && !MpegAudioHeader.isCompatible(previousHeader, header)) {
            reset();
        }
        previousHeader = header;
        var channels = MpegAudioHeader.channels(header);
        LimitChecks.checkChannels(limits, channels);
        var samples = MpegAudioHeader.samplesPerFrame(header);
        var out = outputBuffer(channels, MpegAudioHeader.sampleRate(header));
        var left = out.plane(0);
        var right = out.plane(channels - 1);
        frameBits.init(data, offset + MpegAudioHeader.SIZE, length - MpegAudioHeader.SIZE);
        var crcWord = -1;
        if (MpegAudioHeader.hasCrc(header)) {
            crcWord = frameBits.read(16);
            if (frameBits.overrun() || !crcCheck) {
                crcWord = -1;
            }
        }
        var status = decodeLayer3(header, channels, left, right, data, offset, corrupt, crcWord);
        if (status == CONCEAL) {
            conceal(header, channels, left, right);
        } else {
            concealedRun = 0;
            afterLoss = false;
            if (status == SILENT) {
                for (var plane = 0; plane < out.channels(); plane++) {
                    Arrays.fill(out.plane(plane), 0, samples, 0);
                }
            }
        }
        if (!started) {
            started = true;
            sampleRate = out.sampleRate();
            layout = out.layout();
        }
        out.setFrames(samples);
        return out;
    }

    /**
     * Decodes the granules of a frame.
     *
     * @param header the frame header
     * @param channels the number of channels
     * @param left the left output plane
     * @param right the right output plane, or {@code left} for mono
     * @param data the packet payload
     * @param offset the index of the frame header
     * @param corrupt whether the frame is concealed whatever its CRC
     * @param crcWord the CRC-16 word to check, or {@code -1} for none
     * @return {@link #DECODED}, {@link #SILENT} or {@link #CONCEAL}
     */
    private int decodeLayer3(int header, int channels, float[] left, float[] right, byte[] data, int offset,
                             boolean corrupt, int crcWord) {
        var sideInfoBits = MpegAudioHeader.sideInfoBytes(header) * 8;
        if (corrupt || crcWord >= 0 && !crcMatches(data, offset, crcWord, sideInfoBits)) {
            frameBits.position += sideInfoBits;
            if (!frameBits.overrun()) {
                layer3.keepMainData(frameBits);
            }
            return CONCEAL;
        }
        var mainDataBegin = layer3.readSideInfo(frameBits, header);
        if (mainDataBegin < 0 || frameBits.overrun()) {
            reset();
            return SILENT;
        }
        var complete = layer3.restoreReservoir(frameBits, mainDataBegin);
        if (complete) {
            var granules = MpegAudioHeader.isMpeg1(header) ? 2 : 1;
            for (var granule = 0; granule < granules; granule++) {
                Arrays.fill(grbuf, 0);
                layer3.decodeGranule(header, granule * channels, channels, grbuf);
                keepGood(channels);
                synthesize(channels, left, right, granule * 576);
            }
        }
        layer3.saveReservoir();
        return complete ? DECODED : afterLoss ? CONCEAL : SILENT;
    }

    /**
     * Keeps the subband samples about to be synthesized for concealing later frames.
     *
     * @param channels the number of channels
     */
    private void keepGood(int channels) {
        System.arraycopy(grbuf, 0, lastGood, 0, 576 * channels);
        lastGoodChannels = channels;
    }

    /**
     * Conceals a frame by repeating the last decoded subband samples at a falling gain.
     *
     * <p>The repetition needs the samples of a frame of the same channel count; without them, or once the run of
     * concealed frames is long, the filterbank is fed silence, which lets the output of the last good frame decay.
     *
     * @param header the frame header
     * @param channels the number of channels
     * @param left the left output plane
     * @param right the right output plane, or {@code left} for mono
     */
    private void conceal(int header, int channels, float[] left, float[] right) {
        concealedFrames++;
        concealedRun++;
        var parts = MpegAudioHeader.samplesPerFrame(header) / 576;
        var gain = concealedRun <= AUDIBLE_CONCEALMENT ? 1.0f / (1 << concealedRun) : 0;
        var repeat = gain != 0 && lastGoodChannels == channels;
        for (var part = 0; part < parts; part++) {
            if (repeat) {
                for (var i = 0; i < 576 * channels; i++) {
                    grbuf[i] = lastGood[i] * gain;
                }
            } else {
                Arrays.fill(grbuf, 0);
            }
            synthesize(channels, left, right, part * 576);
        }
    }

    /**
     * Runs the synthesis filterbank over the 18 time slots of the subband samples of a granule in {@link #grbuf}.
     *
     * @param channels the number of channels
     * @param left the left output plane
     * @param right the right output plane, or {@code left} for mono
     * @param offset the index of the first output sample
     */
    private void synthesize(int channels, float[] left, float[] right, int offset) {
        for (var ch = 0; ch < channels; ch++) {
            kernel.dct(grbuf, 576 * ch, 18);
        }
        System.arraycopy(qmfState, 0, lins, 0, 15 * 64);
        var rightBase = 576 * (channels - 1);
        for (var i = 0; i < 18; i += 2) {
            kernel.window(grbuf, i, rightBase + i, left, right, offset + 32 * i, lins, i * 64);
        }
        if (channels == 1) {
            for (var i = 0; i < 15 * 64; i += 2) {
                qmfState[i] = lins[18 * 64 + i];
            }
        } else {
            System.arraycopy(lins, 18 * 64, qmfState, 0, 15 * 64);
        }
    }

    /**
     * Returns the buffer for a frame format, allocating a new one when the format changes.
     *
     * @param channels the number of channels
     * @param rate the sampling rate
     * @return the buffer
     */
    private AudioBuffer outputBuffer(int channels, int rate) {
        return outputBuffer(channels == 1 ? ChannelLayout.MONO : ChannelLayout.STEREO, rate);
    }

    /**
     * Returns the buffer for a frame layout, allocating a new one when the format changes.
     *
     * @param frameLayout the layout
     * @param rate the sampling rate
     * @return the buffer
     */
    private AudioBuffer outputBuffer(ChannelLayout frameLayout, int rate) {
        if (buffer == null || !buffer.layout().equals(frameLayout) || buffer.sampleRate() != rate) {
            buffer = new AudioBuffer(frameLayout, rate, MAX_FRAME_SAMPLES);
        }
        return buffer;
    }

    /**
     * Returns whether the CRC-16 word of a frame matches the bits it protects.
     *
     * @param data the packet payload
     * @param offset the index of the frame header
     * @param crcWord the CRC-16 word the frame carries
     * @param bits the number of protected bits after the CRC word
     * @return {@code false} on a mismatch, or when the protected bits run past the end of the frame
     */
    private boolean crcMatches(byte[] data, int offset, int crcWord, int bits) {
        if (16 + bits > frameBits.limit) {
            return false;
        }
        return MpegAudioCrc.frame(data, offset, bits) == crcWord;
    }

    /**
     * Clears the reservoir, the IMDCT overlap, the filterbank history and the de-emphasis state.
     */
    private void reset() {
        layer3.reset();
        Arrays.fill(qmfState, 0);
        lastGoodChannels = 0;
        if (deemphasis != null) {
            deemphasis.reset();
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>No frame is ever held back, so this makes none due.
     *
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void finish() throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        output.requireDrained();
        output.open();
    }
}
