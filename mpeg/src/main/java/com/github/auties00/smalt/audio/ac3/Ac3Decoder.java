package com.github.auties00.smalt.audio.ac3;

import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.AudioDecoder;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.audio.ac3.internal.Ac3Kernel;
import com.github.auties00.smalt.audio.ac3.internal.Ac3Kernels;
import com.github.auties00.smalt.audio.ac3.internal.ChannelMap;
import com.github.auties00.smalt.audio.ac3.internal.ComplexQmf;
import com.github.auties00.smalt.audio.ac3.internal.Downmix;
import com.github.auties00.smalt.audio.ac3.internal.FrameDecoder;
import com.github.auties00.smalt.audio.ac3.internal.FrameHeader;
import com.github.auties00.smalt.audio.ac3.internal.ObjectAudioDecoder;
import com.github.auties00.smalt.audio.ac3.internal.OutputHoldback;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.bits.MsbBitReader;
import com.github.auties00.smalt.internal.check.Checks;
import com.github.auties00.smalt.internal.codec.Ac3Configs;
import com.github.auties00.smalt.internal.codec.PendingOutput;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.internal.task.ParallelBands;
import com.github.auties00.smalt.track.AudioTrack;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.Packet;
import com.github.auties00.smalt.track.PacketFlag;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Decodes Dolby Digital (AC-3) and Dolby Digital Plus (E-AC-3) audio, as ATSC A/52 and its Annex E
 * specify it, to planar float PCM.
 *
 * <p>Each {@link Packet} holds one or more sync frames back to back: one AC-3 sync frame, or an
 * E-AC-3 access unit (an independent frame followed by its dependent substream frames and possibly
 * by the frames of other programs), as MP4, Matroska, MPEG-TS and the raw {@code .ac3} and
 * {@code .ec3} demuxers deliver them. Every frame decodes to 256 samples per audio block: 1536 for
 * AC-3 and six-block E-AC-3 frames. Bit streams with {@code bsid} up to 8 (and the half- and
 * quarter-rate variants 9 and 10) decode as AC-3, 11 to 16 as E-AC-3.
 *
 * <p>The decoder implements the whole AC-3 syntax (exponent strategies, parametric and delta bit
 * allocation, grouped mantissas with dither, coupling, rematrixing, block switching) and the
 * E-AC-3 tools: up to six blocks per frame, frame-based exponent strategies, the adaptive hybrid
 * transform with vector and gain-adaptive quantization, spectral extension, enhanced coupling, and
 * channel extensions through dependent substreams (7.1 and beyond), and the object audio of ETSI
 * TS 103 420 (Dolby Atmos joint object coding): the objects are reconstructed from the channel bed
 * and either output as essences with their metadata ({@link #objectUpdates()}) or rendered onto a
 * loudspeaker layout, as {@link Ac3DecoderOptions#objectAudio()} selects; by default the decoder
 * outputs the channel bed, as a decoder without the extension does.
 *
 * <p>The output follows {@link Ac3DecoderOptions}: every coded channel in WAVE order or a
 * downmix, light or heavy dynamic range compression, optional dialogue normalization and E-AC-3
 * program scale factors, and the karaoke reproduction of A/52 Annex C ({@link Ac3Karaoke}). The
 * metadata each frame carries is reported by {@link #metadata()}. Frames
 * that fail their CRC, are flagged {@link PacketFlag#CORRUPT}, or break the syntax are concealed by
 * repeating the last good spectrum with a fade, so the output keeps its timing. {@link #layout()}
 * and {@link #sampleRate()} report the track's declared format until the first frame is decoded,
 * and that frame's output format afterwards; every buffer carries its own layout. Every access
 * unit is due once its packet is taken, unless
 * {@link Ac3DecoderOptions#preNoiseHoldback()} holds the output of an E-AC-3 track back by
 * {@link #delay()} samples.
 *
 * <p>Instances are not thread-safe.
 */
public final class Ac3Decoder implements AudioDecoder {
    /**
     * The 3/0 layout a karaoke program is reproduced on without a downmix, in WAVE order.
     */
    private static final ChannelLayout KARAOKE_LAYOUT = new ChannelLayout(List.of(Speaker.FRONT_LEFT,
            Speaker.FRONT_RIGHT, Speaker.FRONT_CENTER));

    /**
     * The options the decoder was created with.
     */
    private final Ac3DecoderOptions options;

    /**
     * The codec of the track.
     */
    private final Codec codec;

    /**
     * The DSP kernels.
     */
    private final Ac3Kernel kernel = Ac3Kernels.INSTANCE;

    /**
     * The decoder of the independent substream (or the AC-3 stream).
     */
    private final FrameDecoder independent;

    /**
     * The decoders of the dependent substreams, by substream identifier, created on demand.
     */
    private final FrameDecoder[] dependents = new FrameDecoder[8];

    /**
     * The dependent substream frames of the current access unit, in stream order.
     */
    private final List<int[]> pendingDependents = new ArrayList<>();

    /**
     * The header used to scan frames before decoding them.
     */
    private final FrameHeader scan = new FrameHeader();

    /**
     * The output buffers, by layout.
     */
    private final Map<ChannelLayout, AudioBuffer> buffers = new HashMap<>();

    /**
     * The per-channel PCM of one substream before downmixing, by coded channel.
     */
    private final float[][] scratch = new float[6][1536];

    /**
     * The gain of each block and program channel.
     */
    private final float[][] gains = new float[6][2];

    /**
     * The gain of the program scale factor of each program channel, scratch.
     */
    private final float[] programScales = new float[2];

    /**
     * The downmix coefficients, by output and coded channel.
     */
    private final float[][] mix = new float[3][6];

    /**
     * The sampling rate reported by {@link #sampleRate()}.
     */
    private int sampleRate;

    /**
     * The layout reported by {@link #layout()}.
     */
    private ChannelLayout layout;

    /**
     * Whether a frame was decoded, which fixes {@link #sampleRate} and {@link #layout}.
     */
    private boolean started;

    /**
     * The dialogue level of the last decoded frame in dBFS, or {@code 0} before any.
     */
    private int dialogueLevel;

    /**
     * Whether the last decoded frame signals object audio.
     */
    private boolean objectAudio;

    /**
     * The metadata of the last decoded independent frame, or {@code null} before any.
     */
    private Ac3Metadata metadata;

    private final PendingOutput output = new PendingOutput();

    /**
     * The bytes of the access unit being assembled: the packet data.
     */
    private byte[] unitData;

    /**
     * Whether access units of {@link #unitData} are still to decode.
     */
    private boolean scanning;

    /**
     * The index the next sync frame is searched from in {@link #unitData}.
     */
    private int position;

    /**
     * Whether the last independent frame found belongs to the program decoded.
     */
    private boolean selected;

    /**
     * The number of lost access units still to conceal.
     */
    private int concealing;

    /**
     * Whether the stream ended and the samples the object decoder delays are due.
     */
    private boolean finishing;

    /**
     * The offset of the independent frame of the access unit being assembled, or {@code -1}.
     */
    private int unitOffset = -1;

    /**
     * The length of the independent frame of the access unit being assembled.
     */
    private int unitLength;

    /**
     * The audio coding mode and LFE flag ({@code acmod * 2 + lfeon}) the cached native layout of
     * a program without channel extensions was built for, or {@code -1}.
     */
    private int cachedMode = -1;

    /**
     * The cached native layout of a program without channel extensions.
     */
    private ChannelLayout cachedLayout;

    /**
     * The output channel of each coded channel in the cached native layout.
     */
    private int[] cachedTargets;

    /**
     * The output planes of each coded channel of the independent substream, reused.
     */
    private final float[][] independentTargets = new float[6][];

    /**
     * Whether the access unit being assembled is flagged corrupt.
     */
    private boolean unitCorrupt;

    /**
     * Whether {@link #close()} ran.
     */
    private boolean closed;

    /**
     * The output held back for the transient pre-noise processing, or {@code null} when the output
     * is not held back.
     */
    private final OutputHoldback holdback;

    /**
     * The plane of the frame rendered last that each coded channel of each substream feeds, by
     * substream slot (the independent substream, then each dependent one by identifier plus one).
     */
    private final int[][] planeMap = OutputHoldback.newMap();

    /**
     * Whether the frame rendered last was downmixed: its coded channels are in {@link #scratch} and
     * its coefficients in {@link #mix}.
     */
    private boolean mixed;

    /**
     * The number of output channels of the frame rendered last, when it was downmixed.
     */
    private int mixedOutputs;

    /**
     * The number of coded channels of the frame rendered last, when it was downmixed.
     */
    private int mixedCoded;

    /**
     * Whether an access unit was decoded since the last one whose header could not be read, so a lost one can be
     * concealed from it.
     */
    private boolean concealable;

    /**
     * The substream identifiers of the dependent substreams of the last decoded access unit.
     */
    private final int[] lastDependentIds = new int[8];

    /**
     * The number of entries of {@link #lastDependentIds}.
     */
    private int lastDependentCount;

    /**
     * The entries {@link #pendingDependents} takes while a lost access unit is concealed.
     */
    private final int[][] dependentSlots = new int[8][3];

    /**
     * The object audio decoder, or {@code null} when the output is the channel bed.
     */
    private final ObjectAudioDecoder objects;

    /**
     * Constructs a decoder for a track under {@link Ac3DecoderOptions#defaults()}.
     *
     * @param track the AC-3 or E-AC-3 track
     * @throws IllegalArgumentException if the track is not an AC-3 or E-AC-3 track
     */
    public Ac3Decoder(AudioTrack track) {
        this(track, Ac3DecoderOptions.defaults());
    }

    /**
     * Constructs a decoder for a track under explicit options.
     *
     * <p>The track needs no codec configuration: every frame describes itself.
     *
     * @param track the AC-3 or E-AC-3 track
     * @param options the output format, dynamic range and robustness settings
     * @throws IllegalArgumentException if the track is not an AC-3 or E-AC-3 track
     */
    public Ac3Decoder(AudioTrack track, Ac3DecoderOptions options) {
        Objects.requireNonNull(track, "track");
        this.options = Objects.requireNonNull(options, "options");
        if (track.codec() != Codec.AC3 && track.codec() != Codec.EAC3) {
            throw new IllegalArgumentException(track.codec().displayName() + " is not AC-3 or E-AC-3");
        }
        this.codec = track.codec();
        this.independent = new FrameDecoder(kernel);
        this.holdback = options.preNoiseHoldback() && codec == Codec.EAC3 ? new OutputHoldback(kernel) : null;
        independent.holdBack(holdback != null);
        this.objects = switch (options.objectAudio()) {
            case BED -> null;
            case OBJECTS -> new ObjectAudioDecoder(null, options.limits());
            case RENDERED -> new ObjectAudioDecoder(options.objectLayout(), options.limits());
        };
        this.sampleRate = track.sampleRate() > 0 ? track.sampleRate() : 48000;
        this.layout = switch (options.downmix()) {
            case MONO -> ChannelLayout.MONO;
            case STEREO, MATRIX_STEREO, PREFERRED_STEREO -> ChannelLayout.STEREO;
            case NONE -> options.objectAudio() == Ac3ObjectAudio.RENDERED ? options.objectLayout()
                    : track.layout().orElse(ChannelLayout.STEREO);
        };
    }

    /**
     * {@return the options the decoder was created with}
     */
    public Ac3DecoderOptions options() {
        return options;
    }

    /**
     * {@return the codec of the track, {@link Codec#AC3} or {@link Codec#EAC3}}
     */
    public Codec codec() {
        return codec;
    }

    @Override
    public int sampleRate() {
        return sampleRate;
    }

    @Override
    public ChannelLayout layout() {
        return layout;
    }

    /**
     * {@return the number of samples per channel the output is held back by}
     *
     * <p>This is 512 for an E-AC-3 track decoded with {@link Ac3DecoderOptions#preNoiseHoldback()},
     * 577 (the delay of the object decoder's filter bank) for a track decoded with
     * {@link Ac3ObjectAudio#OBJECTS} or {@link Ac3ObjectAudio#RENDERED}, and 0 otherwise. A held back output is the
     * same sequence of samples, output later: the first
     * {@link #decode(Packet)} or {@link #conceal(int)} after construction,
     * {@link #reset()} or {@link #finish()} makes this many samples fewer due than its access unit
     * holds (none for an access unit shorter than that, whose samples later calls make due), every later
     * one makes as many samples due as its access unit holds, the first of them lying this many samples
     * before the access unit's first sample, and {@link #finish()} makes the samples still
     * held due. A caller that places the output by the timestamps of the packets subtracts this delay.
     * A transient pre-noise correction does not outlive a break in its substream's samples (an access
     * unit missing the substream or repeating it, an AC-3 frame in the track, a silent concealment):
     * it is dropped, since the samples it would copy and correct are no longer adjacent.
     */
    public int delay() {
        if (objects != null) {
            return ComplexQmf.DELAY;
        }
        return holdback != null ? OutputHoldback.SAMPLES : 0;
    }

    /**
     * {@return the dialogue level ({@code dialnorm}) of the last decoded frame in dBFS, from -31 to
     * -1, or empty before the first frame}
     */
    public OptionalInt dialogueLevel() {
        return started ? OptionalInt.of(dialogueLevel) : OptionalInt.empty();
    }

    /**
     * {@return the metadata the last decoded frame of the program's independent substream (or the last AC-3 frame)
     * carries, or empty before the first frame}
     *
     * <p>The metadata holds the fields the frame codes, in the form an {@link Ac3Encoder} or {@link Eac3Encoder}
     * takes them: the type of service ({@code bsmod}), the center and surround mix levels of AC-3 ({@code cmixlev},
     * {@code surmixlev}), the Dolby Surround, Surround EX and Headphone modes, the preferred downmix and its Lt/Rt and
     * Lo/Ro levels (the alternate syntax of Annex D, or the E-AC-3 mixing metadata), the converter type, the
     * production information, the copyright and original flags, and for E-AC-3 the LFE mix level, the program and
     * external program scale factors ({@code pgmscl}, {@code extpgmscl}) and the source sample rate flag. A field the
     * frame does not carry holds the value of {@link Ac3Metadata#defaults()}, and a reserved code reads as the value
     * A/52 tells decoders to use for it: -4.5 dB for the center level, -6 dB for the surround level, -1.5 dB for the
     * Lt/Rt and Lo/Ro surround levels and "not indicated" for the modes. The dynamic range profiles are not coded in
     * the frames and stay {@link Ac3DynamicRangeProfile#NONE}; the dialogue level is {@link #dialogueLevel()}.
     */
    public Optional<Ac3Metadata> metadata() {
        return Optional.ofNullable(metadata);
    }

    /**
     * {@return whether the last decoded frame signals E-AC-3 object audio}
     *
     * <p>Object audio is the extension of ETSI TS 103 420 that carries Dolby Atmos joint object
     * coding; what the decoder outputs for it follows {@link Ac3DecoderOptions#objectAudio()}. This
     * is {@code false} before the first frame.
     */
    public boolean objectAudio() {
        return objectAudio;
    }

    /**
     * {@return the object metadata updates the last decoded access unit carried, for every object
     * and update in update order; empty when it carried none, or when the decoder does not decode
     * objects ({@link Ac3ObjectAudio#BED})}
     *
     * <p>The sample offsets count from the first sample of that access unit, whose samples are
     * output {@link #delay()} samples later.
     */
    public List<Ac3ObjectUpdate> objectUpdates() {
        return objects != null ? objects.updates() : List.of();
    }

    /**
     * {@inheritDoc}
     *
     * <p>Each AC-3 frame or E-AC-3 access unit of the packet yields one buffer of 256 samples per
     * audio block; an output held back by {@link #delay()} samples yields as many samples, one buffer
     * per run of one format. Bytes that do not start a valid sync frame are skipped up to the next sync word,
     * and so is a frame of the reserved E-AC-3 stream type 3; a frame cut short by the end of the
     * packet is dropped.
     *
     * @throws IllegalStateException if the output of the previous call is not drained, or the decoder is closed
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void decode(Packet packet) throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        Objects.requireNonNull(packet, "packet");
        checkOpen();
        output.requireDrained();
        unitData = packet.data();
        unitCorrupt = packet.flags().contains(PacketFlag.CORRUPT);
        scanning = true;
        position = 0;
        selected = false;
        output.open();
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalStateException if the decoder is closed
     * @throws MediaException.Malformed if the packet is damaged beyond what concealment absorbs
     * @throws MediaException.LimitExceeded if the block needs more than the decoder's limits allow
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public AudioBuffer poll() throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        checkOpen();
        if (!output.take()) {
            return null;
        }
        try {
            var block = next();
            if (block != null) {
                output.open();
            }
            return block;
        } catch (MediaException exception) {
            discard();
            throw exception;
        }
    }

    /**
     * Returns the next block that is due.
     *
     * @return the block, or {@code null} when none is left
     */
    private AudioBuffer next() throws MediaException.Malformed, MediaException.Unsupported.Feature,
            MediaException.LimitExceeded {
        while (true) {
            var block = holdback != null ? holdback.next() : null;
            if (block == null) {
                if (concealing > 0) {
                    concealing--;
                    block = concealUnit();
                } else if (scanning) {
                    block = nextUnit();
                } else if (finishing) {
                    finishing = false;
                    return objects.drain();
                } else {
                    return null;
                }
            }
            if (block != null) {
                return block;
            }
        }
    }

    /**
     * Gives up the output still due of the last call; the samples held back stay held.
     */
    private void discard() {
        scanning = false;
        unitData = null;
        unitOffset = -1;
        pendingDependents.clear();
        concealing = 0;
        finishing = false;
    }

    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("the decoder is closed");
        }
    }

    /**
     * Splits the packet into sync frames and decodes its access units up to the first that yields a block;
     * {@link #scanning} is cleared once no access unit is left.
     *
     * @return the block, or {@code null} when none is left
     */
    private AudioBuffer nextUnit() throws MediaException.Malformed, MediaException.Unsupported.Feature,
            MediaException.LimitExceeded {
        var data = unitData;
        while (position + 6 <= data.length) {
            if (data[position] != 0x0B || data[position + 1] != 0x77) {
                position++;
                continue;
            }
            var length = Ac3Configs.frameLength(data, position, data.length - position);
            if (length < 0) {
                position++;
                continue;
            }
            if (length > data.length - position) {
                break;
            }
            var enhanced = (data[position + 5] & 0xFF) >> 3 > 10;
            var substream = enhanced ? (data[position + 2] >> 3) & 0x07 : 0;
            if (!enhanced || (data[position + 2] & 0xFF) >> 6 != 1) {
                if (unitOffset >= 0) {
                    // the frame starts the next access unit; it is read again once this one is returned
                    var block = finishUnit();
                    if (block != null) {
                        return block;
                    }
                }
                selected = substream == options.program();
                if (selected) {
                    unitOffset = position;
                    unitLength = length;
                }
            } else if (selected && unitOffset >= 0) {
                pendingDependents.add(new int[]{position, length, substream});
            }
            position += length;
        }
        scanning = false;
        var block = unitOffset >= 0 ? finishUnit() : null;
        unitData = null;
        return block;
    }

    /**
     * Decodes the access unit assembled so far and clears it.
     *
     * @return the first block that is due with it, or {@code null} when none is
     */
    private AudioBuffer finishUnit() throws MediaException.Malformed, MediaException.Unsupported.Feature,
            MediaException.LimitExceeded {
        var offset = unitOffset;
        unitOffset = -1;
        var checkCrc = options.crcCheck();
        if (!independent.parse(unitData, offset, unitLength, unitCorrupt, checkCrc)) {
            pendingDependents.clear();
            concealable = false;
            return null;
        }
        var header = independent.header();
        var extensions = options.downmix() == Ac3Downmix.NONE && options.channelExtensions();
        var dependentCount = 0;
        FrameDecoder lastDependent = null;
        if (extensions) {
            for (var frame : pendingDependents) {
                var decoder = dependents[frame[2]];
                if (decoder == null) {
                    decoder = new FrameDecoder(kernel);
                    decoder.holdBack(holdback != null);
                    dependents[frame[2]] = decoder;
                }
                if (!decoder.parse(unitData, frame[0], frame[1], unitCorrupt, checkCrc)
                        || decoder.header().blocks != header.blocks) {
                    frame[2] = -1;
                }
            }
            for (var frame : pendingDependents) {
                if (frame[2] >= 0) {
                    var decoder = dependents[frame[2]];
                    decoder.reconstruct();
                    lastDependent = decoder;
                    dependentCount++;
                }
            }
        }
        independent.reconstruct();
        if (objects != null) {
            objects.beginUnit();
            objects.frame(unitData, offset, unitLength, independent);
            for (var frame : pendingDependents) {
                if (frame[2] >= 0) {
                    objects.frame(unitData, frame[0], frame[1], dependents[frame[2]]);
                } else {
                    objects.damaged();
                }
            }
        }
        var buffer = render(header, lastDependent, dependentCount > 0);
        lastDependentCount = 0;
        if (extensions) {
            for (var frame : pendingDependents) {
                if (frame[2] >= 0 && !lastDependent(frame[2])) {
                    lastDependentIds[lastDependentCount++] = frame[2];
                }
            }
        }
        concealable = true;
        sampleRate = header.sampleRate;
        layout = buffer.layout();
        started = true;
        dialogueLevel = -normalizedDialnorm(header.dialogueNormalization[0]);
        metadata = metadata(header);
        var signalled = header.objectAudio;
        for (var frame : pendingDependents) {
            var reader = new MsbBitReader(unitData, frame[0], frame[1]);
            if (scan.parse(reader, frame[1])) {
                signalled |= scan.objectAudio;
            }
        }
        objectAudio = signalled;
        var block = output(buffer, dependentCount > 0);
        pendingDependents.clear();
        return block;
    }

    /**
     * Returns the output of the access unit rendered last, or holds it back and releases the oldest
     * samples held, after replacing the held samples the unit's transient pre-noise processing
     * corrected.
     *
     * @param buffer the rendered output
     * @param extensions whether the dependent substreams of {@link #pendingDependents} were synthesized
     * @return the first block that is due, or {@code null} when none is; {@link #holdback} has the others
     */
    private AudioBuffer output(AudioBuffer buffer, boolean extensions) throws MediaException.Malformed,
            MediaException.Unsupported.Feature, MediaException.LimitExceeded {
        if (objects != null) {
            return objects.process(buffer);
        }
        if (holdback == null) {
            return buffer;
        }
        interruptBrokenSubstreams(extensions);
        correctHeld(independent, 0);
        if (extensions) {
            for (var frame : pendingDependents) {
                if (frame[2] >= 0) {
                    correctHeld(dependents[frame[2]], frame[2] + 1);
                }
            }
        }
        if (mixed) {
            holdback.pushMixed(scratch, mixedCoded, mix, mixedOutputs, buffer.layout(), buffer.sampleRate(),
                    buffer.frames());
        } else {
            holdback.push(buffer, planeMap);
        }
        holdback.release();
        return holdback.next();
    }

    /**
     * Interrupts the transient pre-noise processing of every dependent substream the access unit did
     * not synthesize exactly once: its samples before the next frame are then not those the held
     * output holds for it.
     *
     * @param extensions whether the dependent substreams of {@link #pendingDependents} were synthesized
     */
    private void interruptBrokenSubstreams(boolean extensions) {
        for (var id = 0; id < dependents.length; id++) {
            var decoder = dependents[id];
            if (decoder == null) {
                continue;
            }
            var synthesized = 0;
            if (extensions) {
                for (var frame : pendingDependents) {
                    synthesized += frame[2] == id ? 1 : 0;
                }
            }
            if (synthesized != 1) {
                decoder.interruptPreNoise();
            }
        }
    }

    /**
     * Replaces the held samples that the transient pre-noise processing of a substream's frame
     * synthesized last corrected.
     *
     * @param decoder the substream's decoder
     * @param slot the substream slot of {@link #planeMap}
     */
    private void correctHeld(FrameDecoder decoder, int slot) {
        for (var ch = 0; ch < decoder.header().channels; ch++) {
            var from = decoder.lateStart(ch);
            if (from < FrameDecoder.HOLDBACK) {
                holdback.correct(slot, ch, decoder.lateValues(ch), from);
            }
        }
    }

    /**
     * Synthesizes the access unit whose substreams were parsed, or marked lost, into the output format.
     *
     * @param header the independent frame header
     * @param lastDependent the last dependent substream of the unit, or {@code null}
     * @param extensions whether dependent substreams take part
     * @return the buffer
     */
    private AudioBuffer render(FrameHeader header, FrameDecoder lastDependent, boolean extensions)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        var samples = 256 * header.blocks;
        for (var row : planeMap) {
            Arrays.fill(row, -1);
        }
        mixed = false;
        computeGains(header, lastDependent);
        var scale = options.dialogueNormalization()
                ? (float) StrictMath.pow(10, (normalizedDialnorm(header.dialogueNormalization[0]) - 31) / 20.0) : 1.0f;
        if (options.karaoke() != Ac3Karaoke.OFF && Downmix.karaoke(header)) {
            return karaokeOutput(header, samples, scale);
        }
        if (options.downmix() == Ac3Downmix.NONE) {
            return nativeOutput(header, samples, scale, extensions);
        }
        return downmixOutput(header, samples, scale);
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
     * <p>The concealment unit is the access unit length of the last decoded frame, 256 samples per audio block
     * (1536 for AC-3 and six-block E-AC-3), or 1536 before the first frame. Every lost access unit is concealed as a
     * damaged frame is, with the configuration of the last decoded one: each block repeats the last good
     * coefficients of its channel with a falling gain, dependent substreams included, so the output keeps its
     * layout. An output held back by {@link #delay()} samples makes the concealed samples due later, as it
     * does decoded ones, so fewer samples than the call conceals may be due, or none.
     *
     * @throws IllegalArgumentException if {@code samples} is not positive
     * @throws IllegalStateException if the output of the previous call is not drained, or the decoder is closed
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public int conceal(int samples) throws InterruptedException {
        ParallelBands.checkStop();
        Checks.positive("samples", samples);
        checkOpen();
        output.requireDrained();
        var unit = concealable ? 256 * independent.header().blocks : 1536;
        var units = Math.min(Math.max(1, (samples + unit / 2) / unit), Integer.MAX_VALUE / unit);
        concealing = units;
        output.open();
        var total = units * unit;
        if (objects != null) {
            return total - Math.min(objects.skipped(), total);
        }
        return holdback != null ? holdback.releasedBy(total) : total;
    }

    /**
     * Conceals one lost access unit with the substreams of the last decoded one, or with silence in the reported
     * format before the first.
     *
     * @return the first block that is due with it, or {@code null} when none is
     */
    private AudioBuffer concealUnit() throws MediaException.Malformed, MediaException.Unsupported.Feature,
            MediaException.LimitExceeded {
        if (objects != null) {
            objects.beginUnit();
            objects.damaged();
        }
        if (!concealable) {
            var silent = buffer(layout, sampleRate, 1536);
            for (var plane : silent.planes()) {
                Arrays.fill(plane, 0, 1536, 0);
            }
            silent.setFrames(1536);
            for (var row : planeMap) {
                Arrays.fill(row, -1);
            }
            mixed = false;
            if (holdback != null) {
                independent.interruptPreNoise();
            }
            return output(silent, false);
        }
        independent.markLost();
        pendingDependents.clear();
        FrameDecoder lastDependent = null;
        for (var i = 0; i < lastDependentCount; i++) {
            var id = lastDependentIds[i];
            lastDependent = dependents[id];
            lastDependent.markLost();
            var slot = dependentSlots[i];
            slot[2] = id;
            pendingDependents.add(slot);
        }
        var buffer = render(independent.header(), lastDependent, lastDependentCount > 0);
        var block = output(buffer, lastDependentCount > 0);
        pendingDependents.clear();
        return block;
    }

    /**
     * Returns whether a dependent substream is among those of the last decoded access unit, which lists each
     * substream once however many frames of it a malformed unit repeats.
     *
     * @param id the substream identifier
     * @return {@code true} when {@link #lastDependentIds} holds it
     */
    private boolean lastDependent(int id) {
        for (var i = 0; i < lastDependentCount; i++) {
            if (lastDependentIds[i] == id) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the metadata a frame carries; see {@link #metadata()}.
     *
     * @param header the header of the frame
     * @return the metadata
     */
    private static Ac3Metadata metadata(FrameHeader header) {
        var builder = Ac3Metadata.builder()
                .serviceType(header.bsmod != 7 ? Ac3ServiceType.values()[header.bsmod]
                        : header.acmod >= 2 ? Ac3ServiceType.KARAOKE : Ac3ServiceType.VOICE_OVER);
        if (header.centerMixLevel >= 0) {
            builder.centerMixLevel(header.centerMixLevel == 0 ? Ac3MixLevel.MINUS_3_DB
                    : header.centerMixLevel == 2 ? Ac3MixLevel.MINUS_6_DB : Ac3MixLevel.MINUS_4_5_DB);
        }
        if (header.surroundMixLevel >= 0) {
            builder.surroundMixLevel(header.surroundMixLevel == 0 ? Ac3MixLevel.MINUS_3_DB
                    : header.surroundMixLevel == 2 ? Ac3MixLevel.SILENT : Ac3MixLevel.MINUS_6_DB);
        }
        builder.surroundMode(indication(header.surroundMode));
        builder.preferredDownmix(header.downmixMode == 1 ? Ac3PreferredDownmix.LT_RT
                : header.downmixMode == 2 ? Ac3PreferredDownmix.LO_RO : Ac3PreferredDownmix.NOT_INDICATED);
        if (header.ltrtCenterMixLevel >= 0) {
            builder.ltrtCenterMixLevel(Ac3MixLevel.values()[header.ltrtCenterMixLevel]);
        }
        if (header.ltrtSurroundMixLevel >= 0) {
            builder.ltrtSurroundMixLevel(Ac3MixLevel.values()[Math.max(3, header.ltrtSurroundMixLevel)]);
        }
        if (header.loroCenterMixLevel >= 0) {
            builder.loroCenterMixLevel(Ac3MixLevel.values()[header.loroCenterMixLevel]);
        }
        if (header.loroSurroundMixLevel >= 0) {
            builder.loroSurroundMixLevel(Ac3MixLevel.values()[Math.max(3, header.loroSurroundMixLevel)]);
        }
        if (header.surroundExMode >= 0) {
            builder.surroundExMode(Ac3SurroundExMode.values()[header.surroundExMode]);
        }
        if (header.headphoneMode >= 0) {
            builder.headphoneMode(indication(header.headphoneMode));
        }
        if (header.converterType >= 0) {
            builder.converterType(Ac3ConverterType.values()[header.converterType]);
        }
        if (header.mixingLevel >= 0) {
            builder.mixingLevel(header.mixingLevel + 80)
                    .roomType(header.roomType == 3 ? Ac3RoomType.NOT_INDICATED : Ac3RoomType.values()[header.roomType]);
        }
        if (header.copyright >= 0) {
            builder.copyright(header.copyright == 1).original(header.original == 1);
        }
        if (header.lfeMixLevel >= 0) {
            builder.lfeMixLevel(10 - header.lfeMixLevel);
        }
        if (header.programScale >= 0) {
            builder.programScale(header.programScale - 51);
        }
        if (header.externalProgramScale >= 0) {
            builder.externalProgramScale(header.externalProgramScale - 51);
        }
        return builder.doubleRateSource(header.sourceRate == 1).build();
    }

    /**
     * Returns the indication of a 2-bit mode code, the reserved code 3 read as not indicated.
     *
     * @param code the 2-bit field read from the stream
     * @return the indication
     */
    private static Ac3Indication indication(int code) {
        return code == 3 ? Ac3Indication.NOT_INDICATED : Ac3Indication.values()[code];
    }

    /**
     * Returns the gain of a program scale factor code (ETSI TS 102 366 clause E.1.3.1.13): a mute for code 0,
     * {@code code - 51} dB otherwise, and 0 dB when the frame carries no factor.
     *
     * @param code the {@code pgmscl} or {@code pgmscl2} code, or {@code -1}
     * @return the linear gain
     */
    private static float programGain(int code) {
        if (code < 0) {
            return 1;
        }
        return code == 0 ? 0 : (float) StrictMath.pow(10, (code - 51) / 20.0);
    }

    /**
     * Maps the reserved dialogue normalization value 0 to 31 (A/52 section 5.4.2.8).
     *
     * @param dialnorm the coded value
     * @return the value from 1 to 31
     */
    private static int normalizedDialnorm(int dialnorm) {
        return dialnorm == 0 ? 31 : dialnorm;
    }

    /**
     * Computes the gain of every block from the dynamic range or compression words.
     *
     * @param header the independent frame header
     * @param lastDependent the last decoded dependent substream, whose words then apply to the
     * whole program (A/52 Annex E section 3.8.5), or {@code null}
     */
    private void computeGains(FrameHeader header, FrameDecoder lastDependent) {
        var source = lastDependent != null ? lastDependent : independent;
        var sourceHeader = source.header();
        var scales = programScales;
        scales[0] = options.programScale() ? programGain(header.programScale) : 1;
        scales[1] = options.programScale() ? programGain(header.programScale2) : 1;
        for (var b = 0; b < header.blocks; b++) {
            for (var program = 0; program < 2; program++) {
                var gain = 1.0f;
                switch (options.compression()) {
                    case LIGHT -> gain = dynamicRangeGain(source.valid() ? source.dynamicRange(b, program) : 0);
                    case HEAVY -> {
                        var word = sourceHeader.compression[Math.min(program, sourceHeader.acmod == 0 ? 1 : 0)];
                        gain = word >= 0 ? compressionGain(word)
                                : dynamicRangeGain(source.valid() ? source.dynamicRange(b, program) : 0);
                    }
                    default -> {
                    }
                }
                gains[b][program] = gain * scales[program];
            }
        }
    }

    /**
     * Returns the gain of a dynamic range word (A/52 section 7.7.1.2), scaled by the cut or boost
     * factor.
     *
     * @param word the signed 8-bit word
     * @return the linear gain
     */
    private float dynamicRangeGain(int word) {
        var exponent = word >> 5;
        var mantissa = word & 0x1F;
        var gain = Math.scalb((32 + mantissa) / 64.0, exponent + 1);
        var scale = gain > 1 ? options.boostScale() : options.cutScale();
        return (float) (scale == 1 ? gain : StrictMath.pow(gain, scale));
    }

    /**
     * Returns the gain of a heavy compression word (A/52 section 7.7.2.2).
     *
     * @param word the unsigned 8-bit word
     * @return the linear gain
     */
    private static float compressionGain(int word) {
        var exponent = ((byte) word) >> 4;
        var mantissa = word & 0x0F;
        return (float) Math.scalb((16 + mantissa) / 32.0, exponent + 1);
    }

    /**
     * Synthesizes every coded channel of the program in WAVE order.
     *
     * @param header the independent frame header
     * @param samples the samples per channel
     * @param scale the gain applied to every channel
     * @param extensions whether dependent substreams were decoded
     * @return the buffer
     */
    private AudioBuffer nativeOutput(FrameHeader header, int samples, float scale, boolean extensions)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        if (!extensions) {
            return plainOutput(header, samples, scale);
        }
        var speakers = ChannelMap.speakers(header);
        var ordered = new ArrayList<Speaker>(Arrays.asList(speakers));
        for (var frame : pendingDependents) {
            if (frame[2] < 0) {
                continue;
            }
            for (var speaker : ChannelMap.speakers(dependents[frame[2]].header())) {
                if (speaker == Speaker.UNKNOWN || !ordered.contains(speaker)) {
                    ordered.add(speaker);
                }
            }
        }
        ordered.sort(null);
        var outputLayout = new ChannelLayout(ordered);
        var buffer = buffer(outputLayout, header.sampleRate, samples);
        var planes = buffer.planes();
        var targets = new float[speakers.length][];
        var used = new boolean[ordered.size()];
        for (var ch = 0; ch < speakers.length; ch++) {
            var index = claim(ordered, used, speakers[ch]);
            targets[ch] = planes[index];
            planeMap[0][ch] = index;
        }
        independent.synthesize(gains, scale, targets, 0);
        for (var frame : pendingDependents) {
            if (frame[2] < 0) {
                continue;
            }
            var decoder = dependents[frame[2]];
            var dependentSpeakers = ChannelMap.speakers(decoder.header());
            var dependentTargets = new float[dependentSpeakers.length][];
            for (var ch = 0; ch < dependentSpeakers.length; ch++) {
                var index = ordered.indexOf(dependentSpeakers[ch]);
                if (dependentSpeakers[ch] == Speaker.UNKNOWN || index < 0) {
                    index = claim(ordered, used, dependentSpeakers[ch]);
                }
                dependentTargets[ch] = planes[index];
                unmap(index);
                planeMap[frame[2] + 1][ch] = index;
            }
            decoder.synthesize(gains, scale, dependentTargets, 0);
        }
        buffer.setFrames(samples);
        return buffer;
    }

    /**
     * Forgets the coded channels that fed an output plane, which a later substream's channel
     * overwrites.
     *
     * @param plane the output plane
     */
    private void unmap(int plane) {
        for (var row : planeMap) {
            for (var ch = 0; ch < row.length; ch++) {
                if (row[ch] == plane) {
                    row[ch] = -1;
                }
            }
        }
    }

    /**
     * Synthesizes the coded channels of a program without channel extensions in WAVE order,
     * reusing the layout built for the previous frame of the same configuration.
     *
     * @param header the independent frame header
     * @param samples the samples per channel
     * @param scale the gain applied to every channel
     * @return the buffer
     */
    private AudioBuffer plainOutput(FrameHeader header, int samples, float scale) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        var mode = header.acmod * 2 + (header.lfe ? 1 : 0);
        if (mode != cachedMode) {
            var speakers = ChannelMap.speakers(header);
            var ordered = new ArrayList<Speaker>(Arrays.asList(speakers));
            ordered.sort(null);
            var used = new boolean[ordered.size()];
            var targets = new int[speakers.length];
            for (var ch = 0; ch < speakers.length; ch++) {
                targets[ch] = claim(ordered, used, speakers[ch]);
            }
            cachedLayout = new ChannelLayout(ordered);
            cachedTargets = targets;
            cachedMode = mode;
        }
        var buffer = buffer(cachedLayout, header.sampleRate, samples);
        var planes = buffer.planes();
        var targets = cachedTargets;
        for (var ch = 0; ch < targets.length; ch++) {
            independentTargets[ch] = planes[targets[ch]];
            planeMap[0][ch] = targets[ch];
        }
        independent.synthesize(gains, scale, independentTargets, 0);
        buffer.setFrames(samples);
        return buffer;
    }

    /**
     * Claims the first unclaimed channel of the output layout that feeds a speaker, or the first
     * channel feeding it when every one is claimed.
     *
     * @param ordered the output speakers
     * @param used which output channels are claimed
     * @param speaker the speaker the coded channel feeds
     * @return the output channel
     */
    private static int claim(List<Speaker> ordered, boolean[] used, Speaker speaker) {
        var fallback = -1;
        for (var i = 0; i < ordered.size(); i++) {
            if (ordered.get(i) == speaker) {
                if (!used[i]) {
                    used[i] = true;
                    return i;
                }
                if (fallback < 0) {
                    fallback = i;
                }
            }
        }
        return Math.max(fallback, 0);
    }

    /**
     * Synthesizes the independent substream and downmixes it.
     *
     * @param header the independent frame header
     * @param samples the samples per channel
     * @param scale the gain applied to every channel
     * @return the buffer
     */
    private AudioBuffer downmixOutput(FrameHeader header, int samples, float scale) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        var coded = header.channels + (header.lfe ? 1 : 0);
        independent.synthesize(gains, scale, scratch, 0);
        var mode = switch (options.downmix()) {
            case MONO -> Downmix.Mode.MONO;
            case STEREO -> Downmix.Mode.STEREO;
            case MATRIX_STEREO -> Downmix.Mode.MATRIX;
            case PREFERRED_STEREO -> header.downmixMode == 1 ? Downmix.Mode.MATRIX : Downmix.Mode.STEREO;
            case NONE -> throw new AssertionError("no downmix requested");
        };
        var outputs = Downmix.coefficients(header, mode, mix);
        var outputLayout = outputs == 1 ? ChannelLayout.MONO : ChannelLayout.STEREO;
        var buffer = buffer(outputLayout, header.sampleRate, samples);
        buffer.setFrames(samples);
        mixed = true;
        mixedOutputs = outputs;
        mixedCoded = coded;
        if (holdback == null) {
            mix(outputs, coded, buffer);
        }
        return buffer;
    }

    /**
     * Synthesizes the independent substream of a karaoke program and reproduces it as
     * {@link Ac3DecoderOptions#karaoke()} selects: on the left, right and center channels without a downmix, on two
     * channels for a stereo downmix, and as their sum for a mono one.
     *
     * @param header the independent frame header
     * @param samples the samples per channel
     * @param scale the gain applied to every channel
     * @return the buffer
     */
    private AudioBuffer karaokeOutput(FrameHeader header, int samples, float scale) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        var coded = header.channels + (header.lfe ? 1 : 0);
        independent.synthesize(gains, scale, scratch, 0);
        var outputs = switch (options.downmix()) {
            case NONE -> 3;
            case MONO -> 1;
            case STEREO, MATRIX_STEREO, PREFERRED_STEREO -> 2;
        };
        Downmix.karaoke(header, options.karaoke().ordinal() - 1, outputs, mix);
        var outputLayout = outputs == 3 ? KARAOKE_LAYOUT : outputs == 1 ? ChannelLayout.MONO : ChannelLayout.STEREO;
        var buffer = buffer(outputLayout, header.sampleRate, samples);
        buffer.setFrames(samples);
        mixed = true;
        mixedOutputs = outputs;
        mixedCoded = coded;
        if (holdback == null) {
            mix(outputs, coded, buffer);
        }
        return buffer;
    }

    /**
     * Mixes the synthesized coded channels in {@link #scratch} into the output channels of a
     * buffer with the coefficients in {@link #mix}.
     *
     * @param outputs the number of output channels
     * @param coded the number of coded channels
     * @param buffer the buffer, whose frame count is set
     */
    private void mix(int outputs, int coded, AudioBuffer buffer) {
        var samples = buffer.frames();
        for (var out = 0; out < outputs; out++) {
            var plane = buffer.plane(out);
            kernel.scale(scratch[0], 0, mix[out][0], plane, 0, samples);
            for (var ch = 1; ch < coded; ch++) {
                if (mix[out][ch] != 0) {
                    kernel.accumulate(scratch[ch], 0, mix[out][ch], plane, 0, samples);
                }
            }
        }
    }

    /**
     * Returns the output buffer of a layout, creating it on first use.
     *
     * @param layout the channel layout of the buffer
     * @param sampleRate the sampling rate
     * @param samples the samples per channel needed
     * @return the buffer
     */
    private AudioBuffer buffer(ChannelLayout layout, int sampleRate, int samples) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        var buffer = buffers.get(layout);
        if (buffer == null || buffer.sampleRate() != sampleRate || buffer.capacity() < samples) {
            LimitChecks.checkChannels(options.limits(), layout.channels());
            buffer = new AudioBuffer(layout, sampleRate, 1536);
            buffers.put(layout, buffer);
        }
        return buffer;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The samples held back by {@link #delay()} become due, if any. Decoding may continue afterwards, the next
     * packet making {@link #delay()} samples fewer due than its access unit holds.
     *
     * @throws IllegalStateException if the output of the previous call is not drained, or the decoder is closed
     * @throws InterruptedException if the thread is interrupted
     */
    @Override
    public void finish() throws MediaException, InterruptedException {
        ParallelBands.checkStop();
        checkOpen();
        output.requireDrained();
        finishing = objects != null;
        if (holdback != null) {
            holdback.finish();
        }
        output.open();
    }

    /**
     * Resets the decoder to its initial state, for example after a seek: the overlap and
     * concealment state of every substream is cleared, and the output still due and the samples held back by
     * {@link #delay()} are dropped.
     *
     * @throws IllegalStateException if the decoder is closed
     */
    public void reset() {
        checkOpen();
        output.discard();
        discard();
        independent.reset();
        for (var decoder : dependents) {
            if (decoder != null) {
                decoder.reset();
            }
        }
        if (holdback != null) {
            holdback.clear();
        }
        if (objects != null) {
            objects.reset();
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Later calls to {@link #decode(Packet)}, {@link #poll()} and {@link #reset()} throw
     * {@link IllegalStateException}; closing again has no effect.
     */
    @Override
    public void close() {
        closed = true;
    }
}
