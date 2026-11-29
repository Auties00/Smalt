package com.github.auties00.smalt.audio.ac3.internal;

import com.github.auties00.smalt.internal.bits.MsbBitReader;

/**
 * Decodes the object audio metadata (OAMD) of an E-AC-3 frame (ETSI TS 103 420 clause 5): the program assignment,
 * the timing of the property updates and every object's properties after each update, keeping the values a later
 * update reuses or codes differentially.
 *
 * <p>Instances are mutable and not thread-safe.
 *
 * @implNote This implementation reads the flag arrays of the syntax ({@code content_description[]},
 * {@code object_basic_info[]}, {@code obj_render_info[]}, {@code bed_channel_assignment[]},
 * {@code ext_prec_pos_presence[]}) as the bits of the value read, element 0 being the least significant bit. For
 * {@code obj_render_info[]} this places the position flag last in the bit stream, which is what the payload sizes
 * of Dolby's streams confirm, although table 31 lists the elements the other way round. The trim element and the
 * additional table data are skipped by their sizes: the specification does not define {@code NUM_TRIM_CONFIGS}, and
 * neither contributes to the decoded object properties of clause 4.4.
 */
public final class ObjectAudioMetadata {
    /**
     * The largest number of objects ({@code object_count_bits} 31 plus a 7-bit extension, plus one).
     */
    public static final int MAX_OBJECTS = 159;

    /**
     * The largest number of property updates per frame.
     */
    public static final int MAX_UPDATES = 8;

    /**
     * The speaker labels of the room-centric bed channels (clause 4.4, {@code speaker_labels}).
     */
    public enum Label {
        /**
         * Left.
         */
        L,
        /**
         * Right.
         */
        R,
        /**
         * Centre.
         */
        C,
        /**
         * Low frequency effects.
         */
        LFE,
        /**
         * Left surround.
         */
        LS,
        /**
         * Right surround.
         */
        RS,
        /**
         * Left back.
         */
        LB,
        /**
         * Right back.
         */
        RB,
        /**
         * Top front left.
         */
        TFL,
        /**
         * Top front right.
         */
        TFR,
        /**
         * Top side left.
         */
        TSL,
        /**
         * Top side right.
         */
        TSR,
        /**
         * Top back left.
         */
        TBL,
        /**
         * Top back right.
         */
        TBR,
        /**
         * Left wide.
         */
        LW,
        /**
         * Right wide.
         */
        RW,
        /**
         * Second low frequency effects.
         */
        LFE2;

        /**
         * {@return whether the label names a low frequency effects channel}
         */
        public boolean lfe() {
            return this == LFE || this == LFE2;
        }
    }

    /**
     * The labels of the standard bed assignment flags (table 12), most significant flag first.
     */
    private static final Label[][] STANDARD_BED = {
            {Label.L, Label.R}, {Label.C}, {Label.LFE}, {Label.LS, Label.RS}, {Label.LB, Label.RB},
            {Label.TFL, Label.TFR}, {Label.TSL, Label.TSR}, {Label.TBL, Label.TBR}, {Label.LW, Label.RW},
            {Label.LFE2}};

    /**
     * The number of objects of each intermediate spatial format (table 11b).
     */
    private static final int[] ISF_OBJECTS = {4, 8, 10, 14, 15, 30};

    /**
     * The sample offsets of {@code sample_offset_idx} (table 23).
     */
    private static final int[] SAMPLE_OFFSETS = {8, 16, 18, 24};

    /**
     * The ramp durations of {@code ramp_duration_idx} (table 25).
     */
    private static final int[] RAMP_DURATIONS = {32, 64, 128, 256, 320, 480, 1000, 1001, 1024, 1600, 1601, 1602,
            1920, 2000, 2002, 2048};

    /**
     * The distance factors of {@code distance_factor_idx} (table 15).
     */
    private static final float[] DISTANCE_FACTORS = {1.1f, 1.3f, 1.6f, 2.0f, 2.5f, 3.2f, 4.0f, 5.0f, 6.3f, 7.9f,
            10.0f, 12.6f, 15.8f, 20.0f, 25.1f, 50.1f};

    /**
     * The depth factors of {@code depth_factor_idx} (table 16).
     */
    private static final float[] DEPTH_FACTORS = {0.25f, 0.5f, 1.0f, 2.0f};

    /**
     * The divergences of {@code object_div_table} (table 41).
     */
    private static final float[] DIVERGENCE_TABLE = {0.500755f, 0.608529f, 0.704833f, 1.0f};

    /**
     * The divergences of {@code object_div_code} (table 42); code 0 is reserved.
     */
    private static final float[] DIVERGENCE_CODES = {0, 0, 0.004026f, 0.00716f, 0.012731f, 0.020173f, 0.028485f,
            0.04021f, 0.050582f, 0.063601f, 0.079914f, 0.100299f, 0.125666f, 0.140532f, 0.157027f, 0.175282f,
            0.195417f, 0.217536f, 0.241718f, 0.268002f, 0.296377f, 0.326766f, 0.359017f, 0.392895f, 0.428081f,
            0.464184f, 0.500755f, 0.537316f, 0.573389f, 0.608529f, 0.642346f, 0.674524f, 0.704833f, 0.733123f,
            0.75932f, 0.783416f, 0.805451f, 0.825506f, 0.843686f, 0.860112f, 0.874914f, 0.888222f, 0.900168f,
            0.910875f, 0.920461f, 0.929035f, 0.936698f, 0.943544f, 0.949656f, 0.955112f, 0.95998f, 0.964322f,
            0.968195f, 0.974729f, 0.979923f, 0.98405f, 0.98733f, 0.989935f, 0.992874f, 0.994955f, 0.996817f,
            0.99821f, 0.998993f, 1.0f};

    /**
     * The properties of one object after one update. Instances are mutable.
     */
    public static final class State {
        /**
         * Whether the object's essence is not silent ({@code b_object_not_active} clear).
         */
        public boolean active;

        /**
         * The gain in dB, {@link Float#NEGATIVE_INFINITY} for a muted object.
         */
        public float gain;

        /**
         * The priority, from 0 to 1.
         */
        public float priority;

        /**
         * The standard precision position codes: x and y from 0 to 62, z from -15 to 15.
         */
        public int xBits;

        /**
         * The y position code.
         */
        public int yBits;

        /**
         * The signed z position code.
         */
        public int zBits;

        /**
         * The extended precision position values, from -2 to 2 (tables 44 to 46).
         */
        public int xExtended;

        /**
         * The extended precision y value.
         */
        public int yExtended;

        /**
         * The extended precision z value.
         */
        public int zExtended;

        /**
         * Whether the object lies outside the room ({@code b_object_distance_specified}).
         */
        public boolean distanceSpecified;

        /**
         * The distance factor of an object outside the room, {@link Float#POSITIVE_INFINITY} at infinity.
         */
        public float distanceFactor;

        /**
         * The zone constraints index (table 20).
         */
        public int zone;

        /**
         * Whether the top-bottom zone is included ({@code b_enable_elevation}).
         */
        public boolean elevation;

        /**
         * The width, from 0 to 1.
         */
        public float width;

        /**
         * The depth, from 0 to 1.
         */
        public float depth;

        /**
         * The height, from 0 to 1.
         */
        public float height;

        /**
         * Whether the position is screen-anchored ({@code b_object_use_screen_ref}).
         */
        public boolean screenReference;

        /**
         * The screen factor, from 0.125 to 1, or 0 without screen reference.
         */
        public float screenFactor;

        /**
         * The depth factor of a screen-anchored object.
         */
        public float depthFactor;

        /**
         * Whether the object is locked to one speaker ({@code b_object_snap}).
         */
        public boolean snap;

        /**
         * The divergence, from 0 to 1.
         */
        public float divergence;

        /**
         * Sets the properties of an object no update has described yet: inactive, with the defaults of tables 28 and
         * 29.
         */
        void clear() {
            active = false;
            defaultBasic();
            defaultRender();
            divergence = 0;
        }

        /**
         * Sets the defaults of the basic information (table 28).
         */
        void defaultBasic() {
            priority = 0;
            gain = Float.NEGATIVE_INFINITY;
        }

        /**
         * Sets the defaults of the render information (table 29).
         */
        void defaultRender() {
            xExtended = 0;
            yExtended = 0;
            zExtended = 0;
            xBits = 31;
            yBits = 31;
            zBits = 0;
            distanceSpecified = false;
            distanceFactor = 1;
            width = 0;
            depth = 0;
            height = 0;
            zone = 0;
            elevation = true;
            screenReference = false;
            screenFactor = 0;
            depthFactor = 1;
            snap = false;
        }

        /**
         * Copies every property of another state.
         *
         * @param other the state copied
         */
        void copy(State other) {
            active = other.active;
            gain = other.gain;
            priority = other.priority;
            xBits = other.xBits;
            yBits = other.yBits;
            zBits = other.zBits;
            xExtended = other.xExtended;
            yExtended = other.yExtended;
            zExtended = other.zExtended;
            distanceSpecified = other.distanceSpecified;
            distanceFactor = other.distanceFactor;
            zone = other.zone;
            elevation = other.elevation;
            width = other.width;
            depth = other.depth;
            height = other.height;
            screenReference = other.screenReference;
            screenFactor = other.screenFactor;
            depthFactor = other.depthFactor;
            snap = other.snap;
            divergence = other.divergence;
        }

        /**
         * {@return the x coordinate (clauses 5.6.1.1.8 and 5.6.1.1.12), from 0 at the left wall to 1 at the right}
         */
        public float x() {
            return Math.clamp(xBits / 62.0f + xExtended / 310.0f, 0, 1);
        }

        /**
         * {@return the y coordinate, from 0 at the front wall to 1 at the back}
         */
        public float y() {
            return Math.clamp(yBits / 62.0f + yExtended / 310.0f, 0, 1);
        }

        /**
         * {@return the z coordinate, from -1 at the floor to 1 at the ceiling}
         */
        public float z() {
            return Math.clamp(zBits / 15.0f + zExtended / 75.0f, -1, 1);
        }
    }

    /**
     * The number of objects of the last payload decoded.
     */
    private int objectCount;

    /**
     * The bed label of each object, or {@code null} for an intermediate spatial format or dynamic object.
     */
    private final Label[] labels = new Label[MAX_OBJECTS];

    /**
     * The number of objects that belong to a bed or the intermediate spatial format, which come first.
     */
    private int bedOrIsfObjects;

    /**
     * Whether the program carries intermediate spatial format objects.
     */
    private boolean isf;

    /**
     * The number of property updates of the last payload.
     */
    private int updates;

    /**
     * The first sample of each update, from the start of the frame.
     */
    private final int[] startSamples = new int[MAX_UPDATES];

    /**
     * The ramp duration of each update.
     */
    private final int[] rampDurations = new int[MAX_UPDATES];

    /**
     * The properties of each object after each update of the last payload.
     */
    private final State[][] states = new State[MAX_UPDATES][MAX_OBJECTS];

    /**
     * The properties of each object after the last update decoded, which a later update reuses.
     */
    private final State[] last = new State[MAX_OBJECTS];

    /**
     * Whether each object was inactive in each update of the payload being parsed.
     */
    private final boolean[][] inactive = new boolean[MAX_UPDATES][MAX_OBJECTS];

    /**
     * Constructs a decoder with no object described.
     */
    public ObjectAudioMetadata() {
        for (var blk = 0; blk < MAX_UPDATES; blk++) {
            for (var obj = 0; obj < MAX_OBJECTS; obj++) {
                states[blk][obj] = new State();
            }
        }
        for (var obj = 0; obj < MAX_OBJECTS; obj++) {
            last[obj] = new State();
            last[obj].clear();
        }
    }

    /**
     * {@return the number of objects of the last payload decoded}
     */
    public int objects() {
        return objectCount;
    }

    /**
     * Returns the bed label of an object.
     *
     * @param object the object index
     * @return the label, or {@code null} for a dynamic or intermediate spatial format object
     */
    public Label label(int object) {
        return labels[object];
    }

    /**
     * {@return whether the program carries intermediate spatial format objects, whose positions the specification
     * leaves to the format}
     */
    public boolean intermediateSpatialFormat() {
        return isf;
    }

    /**
     * {@return the number of property updates of the last payload decoded}
     */
    public int updates() {
        return updates;
    }

    /**
     * Returns the first sample an update applies to.
     *
     * @param update the update index
     * @return the sample offset from the start of the frame
     */
    public int startSample(int update) {
        return startSamples[update];
    }

    /**
     * Returns the ramp duration of an update.
     *
     * @param update the update index
     * @return the number of samples over which the properties glide to the update's values
     */
    public int rampDuration(int update) {
        return rampDurations[update];
    }

    /**
     * Returns the properties of an object after an update.
     *
     * @param update the update index
     * @param object the object index
     * @return the properties
     */
    public State state(int update, int object) {
        return states[update][object];
    }

    /**
     * Forgets every object, as before the first frame.
     */
    public void reset() {
        objectCount = 0;
        updates = 0;
        for (var state : last) {
            state.clear();
        }
    }

    /**
     * Parses an {@code object_audio_metadata_payload()} (clause 5.5.2).
     *
     * <p>A payload of another syntax version, with an inconsistent program assignment, or running past its end is
     * rejected: it describes no update, and the properties stay those of the last valid payload.
     *
     * @param reader the reader, at the first payload bit
     * @param end the bit position just past the payload
     * @param sampleOffset the sample offset of the EMDF payload, added to the start of every update
     * @return whether the payload was valid
     */
    public boolean parse(MsbBitReader reader, long end, int sampleOffset) {
        updates = 0;
        var version = reader.read(2);
        if (version != 0) {
            return false;
        }
        var count = reader.read(5);
        if (count == 0x1F) {
            count += reader.read(7);
        }
        count++;
        if (!programAssignment(reader, count, end)) {
            return false;
        }
        if (count != objectCount) {
            for (var state : last) {
                state.clear();
            }
        }
        objectCount = count;
        var alternate = reader.readFlag();
        var elements = reader.read(4);
        if (elements == 0xF) {
            elements += reader.read(5);
        }
        var parsedUpdates = 0;
        var objectElement = false;
        for (var i = 0; i < elements; i++) {
            var id = reader.read(4);
            var size = variableBitsMax(reader, 4, 4) + 1;
            var start = reader.bitPosition();
            var elementEnd = start + 8L * size;
            if (size <= 0 || elementEnd > end) {
                return false;
            }
            if (alternate) {
                reader.skip(4);
            }
            reader.skip(1);
            if (id == 1 && !objectElement) {
                parsedUpdates = objectElement(reader, sampleOffset);
                if (parsedUpdates < 0 || reader.overrun() || reader.bitPosition() > elementEnd) {
                    return false;
                }
                objectElement = true;
            } else if (id == 5 && objectElement) {
                extendedObjectElement(reader, parsedUpdates);
                if (reader.overrun() || reader.bitPosition() > elementEnd) {
                    return false;
                }
            }
            reader.seek(elementEnd);
        }
        if (!objectElement) {
            return false;
        }
        updates = parsedUpdates;
        for (var obj = 0; obj < objectCount; obj++) {
            last[obj].copy(states[updates - 1][obj]);
        }
        return true;
    }

    /**
     * Parses {@code program_assignment()} (clause 5.5.3) and assigns the bed labels.
     *
     * @param reader the reader at the start of the element
     * @param count the number of objects of the payload
     * @param end the bit position just past the payload
     * @return whether the assignment names exactly {@code count} objects
     */
    private boolean programAssignment(MsbBitReader reader, int count, long end) {
        var assigned = 0;
        isf = false;
        if (reader.readFlag()) {
            if (reader.readFlag()) {
                labels[assigned++] = Label.LFE;
            }
            bedOrIsfObjects = assigned;
            var dynamic = count - assigned;
            for (var i = 0; i < dynamic && assigned < MAX_OBJECTS; i++) {
                labels[assigned++] = null;
            }
            return dynamic > 0 && assigned == count;
        }
        var content = reader.read(4);
        if ((content & 8) != 0) {
            reader.skip(1);
            var beds = 1;
            if (reader.readFlag()) {
                beds = reader.read(3) + 2;
            }
            for (var bed = 0; bed < beds; bed++) {
                if (reader.readFlag()) {
                    if (assigned >= MAX_OBJECTS) {
                        return false;
                    }
                    labels[assigned++] = Label.LFE;
                    continue;
                }
                if (reader.readFlag()) {
                    var flags = reader.read(10);
                    for (var bit = 0; bit < 10; bit++) {
                        if ((flags & (0x200 >> bit)) != 0) {
                            for (var label : STANDARD_BED[bit]) {
                                if (assigned >= MAX_OBJECTS) {
                                    return false;
                                }
                                labels[assigned++] = label;
                            }
                        }
                    }
                } else {
                    var flags = reader.read(17);
                    for (var bit = 0; bit < 17; bit++) {
                        if ((flags & (0x10000 >> bit)) != 0) {
                            if (assigned >= MAX_OBJECTS) {
                                return false;
                            }
                            labels[assigned++] = Label.values()[bit];
                        }
                    }
                }
            }
        }
        if ((content & 4) != 0) {
            var index = reader.read(3);
            if (index >= ISF_OBJECTS.length || assigned + ISF_OBJECTS[index] > MAX_OBJECTS) {
                return false;
            }
            for (var i = 0; i < ISF_OBJECTS[index]; i++) {
                labels[assigned++] = null;
            }
            isf = true;
        }
        bedOrIsfObjects = assigned;
        if ((content & 2) != 0) {
            var dynamic = reader.read(5);
            if (dynamic == 0x1F) {
                dynamic += reader.read(7);
            }
            dynamic++;
            if (assigned + dynamic > MAX_OBJECTS) {
                return false;
            }
            for (var i = 0; i < dynamic; i++) {
                labels[assigned++] = null;
            }
        }
        if ((content & 1) != 0) {
            var size = reader.read(4) + 1;
            reader.skip(8L * size);
        }
        return assigned == count && !reader.overrun() && reader.bitPosition() <= end;
    }

    /**
     * Parses {@code object_element()} (clause 5.5.5) into {@link #states}.
     *
     * @param reader the reader at the start of the element
     * @param sampleOffset the sample offset of the EMDF payload
     * @return the number of updates
     */
    private int objectElement(MsbBitReader reader, int sampleOffset) {
        var offset = switch (reader.read(2)) {
            case 0 -> 0;
            case 1 -> SAMPLE_OFFSETS[reader.read(2)];
            case 2 -> reader.read(5);
            default -> -1;
        };
        if (offset < 0) {
            return -1;
        }
        var blocks = reader.read(3) + 1;
        for (var blk = 0; blk < blocks; blk++) {
            startSamples[blk] = sampleOffset + offset + 32 * reader.read(6);
            rampDurations[blk] = switch (reader.read(2)) {
                case 0 -> 0;
                case 1 -> 512;
                case 2 -> 1536;
                default -> reader.readFlag() ? RAMP_DURATIONS[reader.read(4)] : reader.read(11);
            };
        }
        if (!reader.readFlag()) {
            reader.skip(5);
        }
        for (var obj = 0; obj < objectCount; obj++) {
            var bedOrIsf = obj < bedOrIsfObjects;
            for (var blk = 0; blk < blocks; blk++) {
                var state = states[blk][obj];
                state.copy(blk == 0 ? last[obj] : states[blk - 1][obj]);
                var notActive = reader.readFlag();
                inactive[blk][obj] = notActive;
                state.active = !notActive;
                int basic;
                if (notActive) {
                    basic = 0;
                } else {
                    basic = blk == 0 ? 1 : reader.read(2);
                }
                if (basic == 0) {
                    state.defaultBasic();
                } else if (basic != 2) {
                    var flags = basic == 1 ? 3 : reader.read(2);
                    if ((flags & 2) != 0) {
                        state.gain = switch (reader.read(2)) {
                            case 0 -> 0;
                            case 1 -> Float.NEGATIVE_INFINITY;
                            case 2 -> {
                                var bits = reader.read(6);
                                yield bits < 15 ? 15 - bits : 14 - bits;
                            }
                            default -> obj == 0 ? 0 : states[blk][obj - 1].gain;
                        };
                    }
                    if ((flags & 1) != 0) {
                        state.priority = reader.readFlag() ? 1 : reader.read(5) / 32.0f;
                    }
                }
                int render;
                if (notActive || bedOrIsf) {
                    render = 0;
                } else {
                    render = blk == 0 ? 1 : reader.read(2);
                }
                if (render == 0) {
                    state.defaultRender();
                } else if (render != 2) {
                    renderInfo(reader, state, render == 1 ? 0xF : reader.read(4), blk);
                }
                if (reader.readFlag()) {
                    var size = reader.read(4) + 1;
                    reader.skip(8L * size);
                }
            }
        }
        return blocks;
    }

    /**
     * Parses {@code object_render_info()} (clause 5.5.11).
     *
     * @param reader the reader at the start of the element
     * @param state the properties updated
     * @param flags the {@code obj_render_info[]} flags, element 0 in the least significant bit
     * @param blk the update index
     */
    private static void renderInfo(MsbBitReader reader, State state, int flags, int blk) {
        if ((flags & 1) != 0) {
            state.xExtended = 0;
            state.yExtended = 0;
            state.zExtended = 0;
            if (blk != 0 && reader.readFlag()) {
                state.xBits = Math.clamp(state.xBits + reader.readSigned(3), 0, 62);
                state.yBits = Math.clamp(state.yBits + reader.readSigned(3), 0, 62);
                state.zBits = Math.clamp(state.zBits + reader.readSigned(3), -15, 15);
            } else {
                state.xBits = Math.min(reader.read(6), 62);
                state.yBits = Math.min(reader.read(6), 62);
                var positive = reader.readFlag();
                var z = reader.read(4);
                state.zBits = Math.min(z, 15) * (positive ? 1 : -1);
            }
            state.distanceSpecified = reader.readFlag();
            state.distanceFactor = 1;
            if (state.distanceSpecified) {
                state.distanceFactor = reader.readFlag() ? Float.POSITIVE_INFINITY
                        : DISTANCE_FACTORS[reader.read(4)];
            }
        }
        if ((flags & 2) != 0) {
            state.zone = reader.read(3);
            state.elevation = reader.readFlag();
        }
        if ((flags & 4) != 0) {
            switch (reader.read(2)) {
                case 0 -> {
                    state.width = 0;
                    state.depth = 0;
                    state.height = 0;
                }
                case 1 -> {
                    var size = reader.read(5) / 31.0f;
                    state.width = size;
                    state.depth = size;
                    state.height = size;
                }
                case 2 -> {
                    state.width = reader.read(5) / 31.0f;
                    state.depth = reader.read(5) / 31.0f;
                    state.height = reader.read(5) / 31.0f;
                }
                default -> {
                    // reserved: the size stays as it was
                }
            }
        }
        if ((flags & 8) != 0) {
            state.screenReference = reader.readFlag();
            if (state.screenReference) {
                state.screenFactor = (reader.read(3) + 1) / 8.0f;
                state.depthFactor = DEPTH_FACTORS[reader.read(2)];
            } else {
                state.screenFactor = 0;
            }
        }
        state.snap = reader.readFlag();
    }

    /**
     * Parses {@code extended_object_element()} (clause 5.5.13): the divergence and the extended precision of the
     * position of the dynamic objects.
     *
     * @param reader the reader at the start of the element
     * @param blocks the number of updates
     */
    private void extendedObjectElement(MsbBitReader reader, int blocks) {
        if (reader.readFlag()) {
            for (var obj = 0; obj < objectCount; obj++) {
                for (var blk = 0; blk < blocks; blk++) {
                    var state = states[blk][obj];
                    if (inactive[blk][obj]) {
                        state.divergence = 0;
                    } else if (obj >= bedOrIsfObjects && reader.readFlag()) {
                        switch (reader.read(2)) {
                            case 0 -> state.divergence = DIVERGENCE_TABLE[reader.read(2)];
                            case 1 -> state.divergence = blk == 0 ? last[obj].divergence
                                    : states[blk - 1][obj].divergence;
                            case 2 -> state.divergence = DIVERGENCE_CODES[reader.read(6)];
                            default -> {
                                reader.skip(6);
                                state.divergence = 0;
                            }
                        }
                    } else {
                        state.divergence = 0;
                    }
                }
            }
        }
        if (reader.readFlag()) {
            for (var obj = 0; obj < objectCount; obj++) {
                for (var blk = 0; blk < blocks; blk++) {
                    var state = states[blk][obj];
                    if (inactive[blk][obj] || obj < bedOrIsfObjects || !reader.readFlag()) {
                        continue;
                    }
                    var presence = reader.read(3);
                    state.xExtended = (presence & 4) != 0 ? extendedPrecision(reader.read(2)) : 0;
                    state.yExtended = (presence & 2) != 0 ? extendedPrecision(reader.read(2)) : 0;
                    state.zExtended = (presence & 1) != 0 ? extendedPrecision(reader.read(2)) : 0;
                }
            }
        }
    }

    /**
     * Maps an extended precision code to its value (tables 44 to 46).
     *
     * @param code the extended precision code
     * @return the value, in fifths of a standard precision step
     */
    private static int extendedPrecision(int code) {
        return switch (code) {
            case 0 -> 1;
            case 1 -> 2;
            case 2 -> -1;
            default -> -2;
        };
    }

    /**
     * Reads a {@code variable_bits_max(n, max_num_groups)} field (clause 5.5.1).
     *
     * @param reader the reader at the start of the field
     * @param bits the group size
     * @param groups the largest number of groups
     * @return the value
     */
    private static int variableBitsMax(MsbBitReader reader, int bits, int groups) {
        var value = reader.read(bits);
        var group = 1;
        var more = reader.readFlag();
        while (more && group < groups) {
            value = (value << bits) + (1 << bits);
            value += reader.read(bits);
            group++;
            more = reader.readFlag();
        }
        return value;
    }
}
