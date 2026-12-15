package com.github.auties00.smalt.audio.ac3.internal;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.audio.AudioBuffer;
import com.github.auties00.smalt.audio.ChannelLayout;
import com.github.auties00.smalt.audio.Speaker;
import com.github.auties00.smalt.audio.ac3.Ac3ObjectAnchor;
import com.github.auties00.smalt.audio.ac3.Ac3ObjectUpdate;
import com.github.auties00.smalt.audio.ac3.Ac3ZoneConstraint;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.bits.MsbBitReader;
import com.github.auties00.smalt.internal.limits.LimitChecks;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;

/**
 * Decodes the object audio of an E-AC-3 program (ETSI TS 103 420 clause 4.3) from the decoded channel bed of each
 * access unit: transforms the bed to the quadrature mirror filter bank domain, reconstructs the objects with the
 * joint object coding side information, transforms them back, and outputs either the object essences or their
 * rendering onto a layout, steered by the object audio metadata.
 *
 * <p>The filter bank delays the output by {@link ComplexQmf#DELAY} samples. The decoder hides the delay as a held
 * back output does: the first access unit after construction, {@link #reset()} or {@link #drain()} yields
 * that many samples fewer, and {@link #drain()} returns them. An access unit without object audio passes its
 * channels through the same delay, as speaker-anchored objects. Instances are not thread-safe.
 */
public final class ObjectAudioDecoder {
    /**
     * The largest number of channels of a bed.
     */
    private static final int MAX_BED = 32;

    /**
     * The renderer of the objects, or {@code null} when the output is the object essences.
     */
    private final ObjectRenderer renderer;

    /**
     * The resource bounds.
     */
    private final MediaLimits limits;

    /**
     * The joint object coding decoder.
     */
    private final JointObjectCoding joc = new JointObjectCoding();

    /**
     * The object audio metadata decoder.
     */
    private final ObjectAudioMetadata metadata = new ObjectAudioMetadata();

    /**
     * The payloads of the EMDF container of the access unit being collected.
     */
    private final List<Emdf.Payload> payloads = new ArrayList<>();

    /**
     * The bytes of the frame that holds {@link #payloads}.
     */
    private byte[] payloadData;

    /**
     * The offset of the frame that holds {@link #payloads}.
     */
    private int payloadOffset;

    /**
     * The length of the frame that holds {@link #payloads}.
     */
    private int payloadLength;

    /**
     * Whether every frame of the access unit being collected decoded cleanly.
     */
    private boolean clean;

    /**
     * Whether the previous access unit carried objects.
     */
    private boolean objectPath;

    /**
     * Whether the object audio metadata in force matches the side information in force.
     */
    private boolean described;

    /**
     * Whether the access unit decoded last carried valid side information.
     */
    private boolean jocFresh;

    /**
     * Whether the access unit decoded last carried valid object audio metadata.
     */
    private boolean metadataFresh;

    /**
     * The analysis banks of the downmix channels of the objects, in JOC channel order.
     */
    private final ComplexQmf.Analysis[] objectAnalysis = new ComplexQmf.Analysis[JointObjectCoding.MAX_CHANNELS];

    /**
     * The synthesis banks of the objects.
     */
    private final ComplexQmf.Synthesis[] objectSynthesis = new ComplexQmf.Synthesis[JointObjectCoding.MAX_OBJECTS];

    /**
     * The analysis banks of the channels of a bed without objects, by channel.
     */
    private final ComplexQmf.Analysis[] bedAnalysis = new ComplexQmf.Analysis[MAX_BED];

    /**
     * The synthesis banks of the channels of a bed without objects, by channel.
     */
    private final ComplexQmf.Synthesis[] bedSynthesis = new ComplexQmf.Synthesis[MAX_BED];

    /**
     * The delay lines of the LFE channels, by bed channel, each holding the last {@link ComplexQmf#DELAY} samples.
     */
    private final float[][] lfeDelay = new float[MAX_BED][ComplexQmf.DELAY];

    /**
     * The subband samples of the downmix channels, real parts, by channel.
     */
    private final float[][] inputReal = new float[MAX_BED][];

    /**
     * The subband samples of the downmix channels, imaginary parts.
     */
    private final float[][] inputImaginary = new float[MAX_BED][];

    /**
     * The subband samples of the objects, real parts.
     */
    private final float[][] objectReal = new float[JointObjectCoding.MAX_OBJECTS][];

    /**
     * The subband samples of the objects, imaginary parts.
     */
    private final float[][] objectImaginary = new float[JointObjectCoding.MAX_OBJECTS][];

    /**
     * The storage of the reconstructed essence of each object, or of each channel of a bed without objects.
     */
    private final float[][] essences = new float[ObjectAudioMetadata.MAX_OBJECTS][];

    /**
     * The storage of the delayed LFE channels, by bed channel.
     */
    private final float[][] delayedLfe = new float[MAX_BED][];

    /**
     * The delayed essence of each source of the access unit, the objects in metadata order or the bed channels:
     * an array of {@link #essences} or {@link #delayedLfe}.
     */
    private final float[][] sources = new float[ObjectAudioMetadata.MAX_OBJECTS][];

    /**
     * The gain ramps of each source.
     */
    private final Map<Integer, Ramp> ramps = new HashMap<>();

    /**
     * The bed layout the ramps of a bed without objects were set for, or {@code null}.
     */
    private ChannelLayout rampLayout;

    /**
     * The output buffers, by layout.
     */
    private final Map<ChannelLayout, AudioBuffer> buffers = new HashMap<>();

    /**
     * The samples still to drop from the start of the output.
     */
    private int skip = ComplexQmf.DELAY;

    /**
     * The layout and sampling rate of the access unit decoded last.
     */
    private ChannelLayout lastBed;

    /**
     * The sampling rate of the access unit decoded last.
     */
    private int lastRate;

    /**
     * The metadata updates of the access unit decoded last.
     */
    private List<Ac3ObjectUpdate> updates = List.of();

    /**
     * Constructs a decoder.
     *
     * @param target the layout the objects are rendered onto, or {@code null} to output the object essences
     * @param limits the resource bounds
     */
    public ObjectAudioDecoder(ChannelLayout target, MediaLimits limits) {
        this.renderer = target != null ? new ObjectRenderer(target) : null;
        this.limits = limits;
    }

    /**
     * {@return the metadata updates of the access unit decoded last, empty when it carried none}
     */
    public List<Ac3ObjectUpdate> updates() {
        return updates;
    }

    /**
     * Starts collecting the frames of an access unit.
     */
    public void beginUnit() {
        payloads.clear();
        payloadData = null;
        clean = true;
    }

    /**
     * Notes that a frame of the access unit is lost or damaged, so that object audio carries on with the side
     * information and metadata in force instead of falling back to the bed.
     */
    public void damaged() {
        clean = false;
    }

    /**
     * Collects one frame of the access unit: looks for the EMDF container in its skip fields and auxiliary data.
     * The container of the last frame that has one is used, as clause 8.2 places it in the last dependent
     * substream.
     *
     * @param data the bytes
     * @param offset the index of the frame's sync word
     * @param length the length of the frame
     * @param decoder the decoder that parsed the frame
     */
    public void frame(byte[] data, int offset, int length, FrameDecoder decoder) {
        if (!decoder.valid()) {
            clean = false;
            return;
        }
        var reader = new MsbBitReader(data, offset, length);
        var found = new ArrayList<Emdf.Payload>();
        var located = false;
        for (var field = 0; field < decoder.skipFields() && !located; field++) {
            var start = decoder.skipFieldStart(field);
            located = Emdf.find(reader, start, start + 8L * decoder.skipFieldLength(field), found);
        }
        if (!located) {
            located = auxiliaryData(reader, length, found);
        }
        if (located) {
            payloads.clear();
            payloads.addAll(found);
            payloadData = data;
            payloadOffset = offset;
            payloadLength = length;
        }
    }

    /**
     * Looks for the EMDF container in the auxiliary data of a frame ({@code auxdata()}, ETSI TS 102 366 clause
     * 4.4.4): {@code auxdatal} bytes before the 14-bit length, which precedes the {@code auxdatae} flag, the
     * reserved bit and the 16-bit CRC that end the frame.
     *
     * @param reader the reader over the frame
     * @param length the length of the frame
     * @param found receives the payloads
     * @return whether a container was found
     */
    private static boolean auxiliaryData(MsbBitReader reader, int length, List<Emdf.Payload> found) {
        var end = 8L * length;
        var flag = end - 18;
        if (flag < 14) {
            return false;
        }
        reader.seek(flag);
        if (!reader.readFlag()) {
            return false;
        }
        reader.seek(flag - 14);
        var bits = reader.read(14);
        var start = flag - 14 - bits;
        return start >= 0 && Emdf.find(reader, start, flag - 14, found);
    }

    /**
     * Decodes the objects of the access unit whose frames were collected.
     *
     * @param bed the decoded channel bed of the access unit
     * @return the output, valid until the next access unit, or {@code null} when the filter bank delay swallows all of
     * it
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.Unsupported.Feature if the program carries intermediate spatial format objects
     * @throws MediaException.LimitExceeded if a declared size exceeds the limits
     */
    public AudioBuffer process(AudioBuffer bed) throws MediaException.Malformed, MediaException.Unsupported.Feature,
            MediaException.LimitExceeded {
        var samples = bed.frames();
        var slots = samples / ComplexQmf.BANDS;
        lastBed = bed.layout();
        lastRate = bed.sampleRate();
        updates = List.of();
        parsePayloads();
        var map = described ? jocChannels(bed.layout()) : null;
        var objects = map != null && (jocFresh && (metadataFresh || objectPath) || objectPath && !clean);
        if (objects && metadata.intermediateSpatialFormat()) {
            throw new MediaException.Unsupported.Feature("E-AC-3 intermediate spatial format objects",
                    "the object audio metadata of ETSI TS 103 420 gives no positions for intermediate spatial format"
                            + " objects");
        }
        if (objects != objectPath) {
            ramps.clear();
            rampLayout = null;
        }
        objectPath = objects;
        AudioBuffer result;
        if (objects) {
            result = decodeObjects(bed, map, slots, jocFresh && metadataFresh);
        } else {
            result = passBed(bed, slots);
        }
        return trimmed(result, samples);
    }

    /**
     * Parses the side information and the metadata of the access unit, if any, setting {@link #jocFresh},
     * {@link #metadataFresh} and {@link #described}.
     */
    private void parsePayloads() {
        jocFresh = false;
        metadataFresh = false;
        if (payloadData == null) {
            return;
        }
        var reader = new MsbBitReader(payloadData, payloadOffset, payloadLength);
        for (var payload : payloads) {
            var end = payload.bitPosition() + 8L * payload.bytes();
            reader.seek(payload.bitPosition());
            if (payload.id() == Emdf.JOINT_OBJECT_CODING && !jocFresh) {
                jocFresh = joc.parse(reader, end);
            } else if (payload.id() == Emdf.OBJECT_AUDIO_METADATA && !metadataFresh) {
                metadataFresh = metadata.parse(reader, end, payload.sampleOffset());
            }
        }
        var count = 0;
        for (var obj = 0; obj < metadata.objects(); obj++) {
            var label = metadata.label(obj);
            count += label != null && label.lfe() ? 0 : 1;
        }
        described = joc.objects() > 0 && metadata.objects() > 0 && count == joc.objects();
    }

    /**
     * Returns the bed channel of each JOC downmix channel (table 53, with the channels of table 47).
     *
     * @param layout the bed layout
     * @return the bed channels, or {@code null} when the bed lacks one
     */
    private int[] jocChannels(ChannelLayout layout) {
        var speakers = layout.speakers();
        var config = joc.downmix();
        var surroundLeft = Speaker.SIDE_LEFT;
        var surroundRight = Speaker.SIDE_RIGHT;
        if (config != 1 && !speakers.contains(Speaker.SIDE_LEFT)) {
            surroundLeft = Speaker.BACK_LEFT;
            surroundRight = Speaker.BACK_RIGHT;
        }
        var order = new ArrayList<>(List.of(Speaker.FRONT_LEFT, Speaker.FRONT_RIGHT, Speaker.FRONT_CENTER,
                surroundLeft, surroundRight));
        if (config == 1) {
            order.add(Speaker.BACK_LEFT);
            order.add(Speaker.BACK_RIGHT);
        } else if (config == 2 || config == 4) {
            order.add(Speaker.TOP_FRONT_LEFT);
            order.add(Speaker.TOP_FRONT_RIGHT);
        }
        if (order.size() != joc.channels()) {
            return null;
        }
        var map = new int[order.size()];
        for (var i = 0; i < map.length; i++) {
            map[i] = speakers.indexOf(order.get(i));
            if (map[i] < 0) {
                return null;
            }
        }
        return map;
    }

    /**
     * Reconstructs the objects of an access unit and renders them or lays out their essences.
     *
     * @param bed the decoded bed
     * @param map the bed channel of each JOC downmix channel
     * @param slots the number of time slots
     * @param freshMetadata whether the access unit carried metadata
     * @return the output, before the delay is dropped
     */
    private AudioBuffer decodeObjects(AudioBuffer bed, int[] map, int slots, boolean freshMetadata)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        var samples = bed.frames();
        var subbands = slots * ComplexQmf.BANDS;
        for (var ch = 0; ch < map.length; ch++) {
            if (objectAnalysis[ch] == null) {
                objectAnalysis[ch] = new ComplexQmf.Analysis();
            }
            inputReal[ch] = grow(inputReal[ch], subbands);
            inputImaginary[ch] = grow(inputImaginary[ch], subbands);
            var plane = bed.plane(map[ch]);
            for (var ts = 0; ts < slots; ts++) {
                objectAnalysis[ch].analyse(plane, ts * ComplexQmf.BANDS, inputReal[ch], inputImaginary[ch],
                        ts * ComplexQmf.BANDS);
            }
        }
        var count = joc.objects();
        for (var obj = 0; obj < count; obj++) {
            objectReal[obj] = grow(objectReal[obj], subbands);
            objectImaginary[obj] = grow(objectImaginary[obj], subbands);
        }
        joc.reconstruct(inputReal, inputImaginary, slots, objectReal, objectImaginary);
        var lfePlane = bed.layout().indexOf(Speaker.LOW_FREQUENCY);
        var lfe = delayed(bed, lfePlane, samples);
        var objects = metadata.objects();
        var reconstructed = 0;
        for (var obj = 0; obj < objects; obj++) {
            var label = metadata.label(obj);
            if (label != null && label.lfe()) {
                sources[obj] = lfe;
                continue;
            }
            var index = reconstructed++;
            if (objectSynthesis[index] == null) {
                objectSynthesis[index] = new ComplexQmf.Synthesis();
            }
            var essence = sources[obj] = essences[obj] = grow(essences[obj], samples);
            for (var ts = 0; ts < slots; ts++) {
                objectSynthesis[index].synthesize(objectReal[index], objectImaginary[index], ts * ComplexQmf.BANDS,
                        essence, ts * ComplexQmf.BANDS);
            }
        }
        if (freshMetadata) {
            scheduleUpdates();
        }
        if (renderer == null) {
            var speakers = new ArrayList<Speaker>(objects);
            for (var obj = 0; obj < objects; obj++) {
                var label = metadata.label(obj);
                speakers.add(label == ObjectAudioMetadata.Label.LFE ? Speaker.LOW_FREQUENCY
                        : label == ObjectAudioMetadata.Label.LFE2 ? Speaker.LOW_FREQUENCY_2 : Speaker.UNKNOWN);
            }
            var layout = new ChannelLayout(speakers);
            var buffer = buffer(layout, bed.sampleRate());
            for (var obj = 0; obj < objects; obj++) {
                System.arraycopy(sources[obj], 0, buffer.plane(obj), 0, samples);
            }
            buffer.setFrames(samples);
            return buffer;
        }
        var buffer = buffer(renderer.layout(), bed.sampleRate());
        clear(buffer, samples);
        for (var obj = 0; obj < objects; obj++) {
            var ramp = ramps.get(obj);
            if (ramp != null) {
                ramp.render(sources[obj], buffer, samples);
            }
        }
        buffer.setFrames(samples);
        return buffer;
    }

    /**
     * Turns the metadata updates of the access unit into gain ramps and into {@link #updates}.
     */
    private void scheduleUpdates() {
        var objects = metadata.objects();
        var list = new ArrayList<Ac3ObjectUpdate>(objects * metadata.updates());
        for (var u = 0; u < metadata.updates(); u++) {
            var start = metadata.startSample(u);
            var duration = metadata.rampDuration(u);
            for (var obj = 0; obj < objects; obj++) {
                var state = metadata.state(u, obj);
                var label = metadata.label(obj);
                list.add(update(obj, start, duration, state, label));
                if (renderer == null) {
                    continue;
                }
                var gains = new float[renderer.layout().channels()];
                if (label != null) {
                    renderer.speakerGains(ObjectRenderer.speaker(label), state.gain, gains);
                } else {
                    renderer.objectGains(state, gains);
                }
                ramps.computeIfAbsent(obj, _ -> new Ramp(gains.length))
                        .schedule(start + ComplexQmf.DELAY, duration, gains);
            }
        }
        updates = Collections.unmodifiableList(list);
    }

    /**
     * Describes the properties of an object after an update.
     *
     * @param object the object index
     * @param start the first sample of the update
     * @param duration the ramp duration
     * @param state the properties
     * @param label the bed label, or {@code null}
     * @return the update
     */
    private static Ac3ObjectUpdate update(int object, int start, int duration, ObjectAudioMetadata.State state,
                                          ObjectAudioMetadata.Label label) {
        if (label != null) {
            return new Ac3ObjectUpdate(object, start, duration, state.active, Ac3ObjectAnchor.SPEAKER,
                    Optional.of(ObjectRenderer.speaker(label)), 0.5, 0.5, 0, OptionalDouble.empty(), 0, 0, 0,
                    state.gain, state.priority, false, Ac3ZoneConstraint.NONE, true, 0, 1, 0);
        }
        var zone = switch (state.zone) {
            case 1 -> Ac3ZoneConstraint.NO_BACK;
            case 2 -> Ac3ZoneConstraint.NO_SIDES;
            case 3 -> Ac3ZoneConstraint.CENTER_AND_BACK_ONLY;
            case 4 -> Ac3ZoneConstraint.SCREEN_ONLY;
            case 5 -> Ac3ZoneConstraint.SURROUND_ONLY;
            default -> Ac3ZoneConstraint.NONE;
        };
        return new Ac3ObjectUpdate(object, start, duration, state.active,
                state.screenReference ? Ac3ObjectAnchor.SCREEN : Ac3ObjectAnchor.ROOM, Optional.empty(),
                state.x(), state.y(), state.z(),
                state.distanceSpecified ? OptionalDouble.of(state.distanceFactor) : OptionalDouble.empty(),
                state.width, state.depth, state.height, state.gain, state.priority, state.snap, zone,
                state.elevation, state.screenFactor, state.depthFactor, state.divergence);
    }

    /**
     * Passes the channels of an access unit without objects through the filter bank delay, rendering them as
     * speaker-anchored objects or laying them out as they are.
     *
     * @param bed the decoded bed
     * @param slots the number of time slots
     * @return the output, before the delay is dropped
     */
    private AudioBuffer passBed(AudioBuffer bed, int slots) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        var samples = bed.frames();
        var layout = bed.layout();
        var channels = Math.min(layout.channels(), MAX_BED);
        var subbands = slots * ComplexQmf.BANDS;
        for (var ch = 0; ch < channels; ch++) {
            var speaker = layout.speakers().get(ch);
            if (speaker == Speaker.LOW_FREQUENCY || speaker == Speaker.LOW_FREQUENCY_2) {
                sources[ch] = delayed(bed, ch, samples);
                continue;
            }
            if (bedAnalysis[ch] == null) {
                bedAnalysis[ch] = new ComplexQmf.Analysis();
                bedSynthesis[ch] = new ComplexQmf.Synthesis();
            }
            inputReal[ch] = grow(inputReal[ch], subbands);
            inputImaginary[ch] = grow(inputImaginary[ch], subbands);
            var essence = sources[ch] = essences[ch] = grow(essences[ch], samples);
            var plane = bed.plane(ch);
            for (var ts = 0; ts < slots; ts++) {
                var at = ts * ComplexQmf.BANDS;
                bedAnalysis[ch].analyse(plane, at, inputReal[ch], inputImaginary[ch], at);
                bedSynthesis[ch].synthesize(inputReal[ch], inputImaginary[ch], at, essence, at);
            }
        }
        if (renderer == null) {
            var buffer = buffer(layout, bed.sampleRate());
            for (var ch = 0; ch < channels; ch++) {
                System.arraycopy(sources[ch], 0, buffer.plane(ch), 0, samples);
            }
            buffer.setFrames(samples);
            return buffer;
        }
        if (!layout.equals(rampLayout)) {
            ramps.clear();
            for (var ch = 0; ch < channels; ch++) {
                var gains = new float[renderer.layout().channels()];
                renderer.speakerGains(layout.speakers().get(ch), 0, gains);
                var ramp = new Ramp(gains.length);
                ramp.schedule(0, 0, gains);
                ramps.put(ch, ramp);
            }
            rampLayout = layout;
        }
        var buffer = buffer(renderer.layout(), bed.sampleRate());
        clear(buffer, samples);
        for (var ch = 0; ch < channels; ch++) {
            ramps.get(ch).render(sources[ch], buffer, samples);
        }
        buffer.setFrames(samples);
        return buffer;
    }

    /**
     * Delays one channel of the bed by the filter bank delay.
     *
     * @param bed the decoded bed channels
     * @param channel the channel, or -1 for silence
     * @param samples the number of samples
     * @return the delayed samples, in a reused array
     */
    private float[] delayed(AudioBuffer bed, int channel, int samples) {
        var slot = Math.max(channel, 0);
        var line = lfeDelay[slot];
        var out = delayedLfe[slot] = grow(delayedLfe[slot], samples);
        var input = channel >= 0 ? bed.plane(channel) : null;
        var delay = ComplexQmf.DELAY;
        var fromLine = Math.min(delay, samples);
        System.arraycopy(line, 0, out, 0, fromLine);
        if (samples > delay) {
            if (input != null) {
                System.arraycopy(input, 0, out, delay, samples - delay);
            } else {
                Arrays.fill(out, delay, samples, 0);
            }
        }
        if (samples >= delay) {
            if (input != null) {
                System.arraycopy(input, samples - delay, line, 0, delay);
            } else {
                Arrays.fill(line, 0);
            }
        } else {
            System.arraycopy(line, samples, line, 0, delay - samples);
            if (input != null) {
                System.arraycopy(input, 0, line, delay - samples, samples);
            } else {
                Arrays.fill(line, delay - samples, delay, 0);
            }
        }
        return out;
    }

    /**
     * Drops the samples still covered by the filter bank delay from the output of an access unit.
     *
     * @param buffer the output
     * @param samples the number of samples of the output
     * @return {@code buffer}, or {@code null} when no sample is left
     */
    private AudioBuffer trimmed(AudioBuffer buffer, int samples) {
        for (var ramp : ramps.values()) {
            ramp.advance(samples);
        }
        if (skip == 0) {
            return buffer;
        }
        var dropped = Math.min(skip, samples);
        skip -= dropped;
        if (dropped == samples) {
            return null;
        }
        for (var plane : buffer.planes()) {
            System.arraycopy(plane, dropped, plane, 0, samples - dropped);
        }
        buffer.setFrames(samples - dropped);
        return buffer;
    }

    /**
     * {@return the number of samples the next access units yield fewer than they hold, for the filter bank delay}
     */
    public int skipped() {
        return skip;
    }

    /**
     * Returns the samples the filter bank delay still holds, by running silence through the decoder, and starts
     * over as after {@link #reset()}.
     *
     * @return the samples, valid until the next access unit, or {@code null} when there are none
     */
    public AudioBuffer drain() throws MediaException.Malformed, MediaException.Unsupported.Feature,
            MediaException.LimitExceeded {
        AudioBuffer held = null;
        if (lastBed != null && skip < ComplexQmf.DELAY) {
            var tail = ComplexQmf.DELAY - skip;
            var samples = (tail + ComplexQmf.BANDS - 1) / ComplexQmf.BANDS * ComplexQmf.BANDS;
            var silence = new AudioBuffer(lastBed, lastRate, samples);
            silence.setFrames(samples);
            payloadData = null;
            clean = false;
            held = process(silence);
            if (held != null) {
                held.setFrames(Math.min(held.frames(), tail));
            }
        }
        reset();
        return held;
    }

    /**
     * Forgets every state, as before the first access unit.
     */
    public void reset() {
        joc.reset();
        metadata.reset();
        for (var bank : objectAnalysis) {
            if (bank != null) {
                bank.reset();
            }
        }
        for (var bank : objectSynthesis) {
            if (bank != null) {
                bank.reset();
            }
        }
        for (var i = 0; i < MAX_BED; i++) {
            if (bedAnalysis[i] != null) {
                bedAnalysis[i].reset();
                bedSynthesis[i].reset();
            }
            Arrays.fill(lfeDelay[i], 0);
        }
        ramps.clear();
        rampLayout = null;
        objectPath = false;
        described = false;
        skip = ComplexQmf.DELAY;
        updates = List.of();
    }

    /**
     * Returns the output buffer of a layout, creating it on first use.
     *
     * @param layout the output channel layout
     * @param sampleRate the sampling rate
     * @return the buffer, with room for 1536 samples
     */
    private AudioBuffer buffer(ChannelLayout layout, int sampleRate) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        var buffer = buffers.get(layout);
        if (buffer == null || buffer.sampleRate() != sampleRate) {
            LimitChecks.checkChannels(limits, layout.channels());
            buffer = new AudioBuffer(layout, sampleRate, 1536);
            buffers.put(layout, buffer);
        }
        return buffer;
    }

    /**
     * Clears the first samples of every plane of a buffer.
     *
     * @param buffer the buffer to clear
     * @param samples the number of samples
     */
    private static void clear(AudioBuffer buffer, int samples) {
        for (var plane : buffer.planes()) {
            Arrays.fill(plane, 0, samples, 0);
        }
    }

    /**
     * Returns an array of at least a length, reusing the given one when it is long enough.
     *
     * @param array the array, or {@code null}
     * @param length the length needed
     * @return the array
     */
    private static float[] grow(float[] array, int length) {
        return array != null && array.length >= length ? array : new float[Math.max(length, 1536)];
    }

    /**
     * The gains of one source on the output channels, gliding linearly from one update's gains to the next over the
     * update's ramp duration (Recommendation ITU-R BS.2127 clause 7.2, interpolation of the block formats).
     */
    private static final class Ramp {
        /**
         * The gains at the start of the ramp in progress.
         */
        private final float[] from;

        /**
         * The gains the ramp in progress reaches.
         */
        private final float[] to;

        /**
         * The gains of the current sample.
         */
        private final float[] current;

        /**
         * The updates not yet started: start sample, ramp duration, then the gains.
         */
        private final List<float[]> pending = new ArrayList<>();

        /**
         * The first sample of the ramp in progress, relative to the current access unit.
         */
        private int start;

        /**
         * The duration of the ramp in progress.
         */
        private int duration;

        /**
         * Whether any update was scheduled.
         */
        private boolean started;

        /**
         * Constructs a ramp with every gain zero.
         *
         * @param channels the number of output channels
         */
        Ramp(int channels) {
            this.from = new float[channels];
            this.to = new float[channels];
            this.current = new float[channels];
        }

        /**
         * Schedules an update.
         *
         * @param at the first sample of the update, relative to the current access unit
         * @param length the ramp duration
         * @param gains the gains reached
         */
        void schedule(int at, int length, float[] gains) {
            var entry = new float[2 + gains.length];
            entry[0] = at;
            entry[1] = length;
            System.arraycopy(gains, 0, entry, 2, gains.length);
            if (!started) {
                System.arraycopy(gains, 0, current, 0, gains.length);
                System.arraycopy(gains, 0, to, 0, gains.length);
                started = true;
            }
            pending.add(entry);
        }

        /**
         * Adds a source's essence, scaled by the gains, to the output.
         *
         * @param essence the source's samples
         * @param buffer the output
         * @param samples the number of samples
         */
        void render(float[] essence, AudioBuffer buffer, int samples) {
            var planes = buffer.planes();
            var channels = current.length;
            var t = 0;
            while (t < samples) {
                while (!pending.isEmpty() && pending.getFirst()[0] <= t) {
                    var next = pending.removeFirst();
                    gainsAt(t);
                    System.arraycopy(current, 0, from, 0, channels);
                    System.arraycopy(next, 2, to, 0, channels);
                    start = t;
                    duration = Math.max(0, (int) next[0] + (int) next[1] - t);
                }
                var end = pending.isEmpty() ? samples : Math.min(samples, (int) pending.getFirst()[0]);
                for (var ch = 0; ch < channels; ch++) {
                    var plane = planes[ch];
                    var gainFrom = from[ch];
                    var gainTo = to[ch];
                    for (var s = t; s < end; s++) {
                        var gain = s - start >= duration ? gainTo
                                : gainFrom + (gainTo - gainFrom) * (s - start) / duration;
                        plane[s] += gain * essence[s];
                    }
                }
                t = end;
            }
            gainsAt(samples);
        }

        /**
         * Sets {@link #current} to the gains of a sample of the ramp in progress.
         *
         * @param sample the sample, relative to the current access unit
         */
        private void gainsAt(int sample) {
            for (var ch = 0; ch < current.length; ch++) {
                current[ch] = sample - start >= duration ? to[ch]
                        : from[ch] + (to[ch] - from[ch]) * (sample - start) / duration;
            }
        }

        /**
         * Moves the time origin to the next access unit.
         *
         * @param samples the length of the current access unit
         */
        void advance(int samples) {
            start -= samples;
            for (var entry : pending) {
                entry[0] -= samples;
            }
        }
    }
}
