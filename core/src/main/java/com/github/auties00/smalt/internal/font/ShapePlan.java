/* Ports HarfBuzz 15.0.0 (hb-ot-map.cc, hb-ot-shape.cc). Copyright the HarfBuzz authors (COPYING); "Old MIT"
 * License. Modified for Smalt. */
package com.github.auties00.smalt.internal.font;

import com.github.auties00.smalt.exception.MediaException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The features a run is shaped with, compiled against one font: the lookups of {@code GSUB} and
 * {@code GPOS} in stages, each with the mask of the glyphs it applies to and how it treats joiners and
 * syllables, and the pauses a complex-script shaper runs between the stages.
 *
 * <p>Built the way HarfBuzz's (MIT License) {@code hb_ot_map_builder_t} builds its map: features are
 * added with flags and a stage, duplicates merge (the earliest stage and the global flag win), each
 * feature the font has in the chosen language system gets mask bits (a global feature with one value
 * shares the global bit), and each stage's lookups are sorted by lookup index with the masks and joiner
 * behavior of features sharing a lookup merged.
 *
 * <p>The plan also takes HarfBuzz's {@code hb_ot_shape_planner_t} decisions: whether {@code GPOS} or the
 * {@code kern} table positions the glyphs, whether mark advances are zeroed and marks then shifted with
 * them, whether marks are positioned by their combining classes for want of {@code GPOS}
 * ({@link FallbackPositioning}), and the masks of automatic fractions.
 *
 * <p>Instances are immutable once built and thread-safe.
 */
final class ShapePlan {
    /**
     * The feature applies to every glyph.
     */
    static final int GLOBAL = 1;

    /**
     * The feature is planned even when the font lacks it.
     */
    static final int HAS_FALLBACK = 1 << 1;

    /**
     * The feature's lookups do not skip a zero width non-joiner while matching context.
     */
    static final int MANUAL_ZWNJ = 1 << 2;

    /**
     * The feature's lookups do not skip a zero width joiner while matching their input.
     */
    static final int MANUAL_ZWJ = 1 << 3;

    /**
     * The feature is looked for under every script when the chosen language system lacks it.
     */
    static final int GLOBAL_SEARCH = 1 << 4;

    /**
     * The feature's lookups match within a syllable only.
     */
    static final int PER_SYLLABLE = 1 << 5;

    static final int MANUAL_JOINERS = MANUAL_ZWNJ | MANUAL_ZWJ;
    static final int GLOBAL_MANUAL_JOINERS = GLOBAL | MANUAL_JOINERS;

    /**
     * The mask bit every glyph has.
     */
    static final int GLOBAL_MASK = 1 << 31;

    /**
     * Work a shaper does between two stages of lookups.
     */
    @FunctionalInterface
    interface Pause {
        /**
         * Runs the pause.
         *
         * @param plan the plan being applied
         * @param buffer the glyphs
         * @throws MediaException.Malformed if the data is corrupt
         * @throws MediaException.LimitExceeded if the data exceeds the limits
         */
        void run(ShapePlan plan, ShapeBuffer buffer) throws MediaException.Malformed, MediaException.LimitExceeded;
    }

    /**
     * A lookup as a stage applies it.
     *
     * @param index the lookup index
     * @param mask the glyphs it applies to
     * @param autoZwnj whether matching context skips a zero width non-joiner
     * @param autoZwj whether matching input skips a zero width joiner
     * @param perSyllable whether matching stays within the current glyph's syllable
     */
    record LookupMap(int index, int mask, boolean autoZwnj, boolean autoZwj, boolean perSyllable) {
    }

    /**
     * The lookups of one stage and the pause after them.
     *
     * @param lookups the lookups, by lookup index
     * @param pause the pause, or {@code null}
     */
    record Stage(LookupMap[] lookups, Pause pause) {
    }

    final OpenTypeLayout layout;
    final Character.UnicodeScript script;
    final boolean rightToLeft;
    final ComplexShaper shaper;
    final String[] chosenScripts;

    /**
     * Whether each table lists the run's script itself rather than a default script.
     */
    final boolean[] foundScripts;
    final Stage[][] stages;
    final int globalMask;
    private final Map<String, int[]> features;

    /**
     * Whether {@code GPOS} positions the glyphs (the font has the table and the shaper does not require
     * another script's).
     */
    final boolean applyGpos;

    /**
     * Whether the {@code kern} table positions the glyphs.
     */
    final boolean applyKern;

    /**
     * Whether the advances of marks are zeroed as the shaper asks.
     */
    final boolean zeroMarks;

    /**
     * Whether, for want of {@code GPOS}, a mark whose advance is zeroed keeps its place by an offset.
     */
    final boolean adjustMarkPositioningWhenZeroing;

    /**
     * Whether marks are placed around their bases by their combining classes.
     */
    final boolean fallbackMarkPositioning;

    /**
     * Whether the font has a {@code mark} feature in the chosen language system.
     */
    final boolean hasGposMark;

    /**
     * The masks of the automatic fraction features, and whether they apply.
     */
    final int fracMask;
    final int numrMask;
    final int dnomMask;
    final boolean hasFrac;

    /**
     * The shaper's data for this plan, made by {@link ComplexShaper#planData(ShapePlan)}.
     */
    final Object data;

    private ShapePlan(Builder builder, Stage[][] stages, int globalMask, Map<String, int[]> features)
            throws MediaException.Malformed {
        this.layout = builder.layout;
        this.script = builder.script;
        this.rightToLeft = builder.rightToLeft;
        this.shaper = builder.shaper;
        this.chosenScripts = builder.chosenScripts;
        this.foundScripts = builder.foundScripts;
        this.stages = stages;
        this.globalMask = globalMask;
        this.features = features;
        this.fracMask = oneMask("frac");
        this.numrMask = oneMask("numr");
        this.dnomMask = oneMask("dnom");
        this.hasFrac = fracMask != 0 || numrMask != 0 && dnomMask != 0;
        // hb_ot_shape_planner_t::compile
        var gposTag = shaper.gposTag();
        var disableGpos = gposTag != null && !gposTag.equals(chosenScripts[1]);
        var gposKern = featureIndex(1, "kern") >= 0;
        this.applyGpos = !disableGpos && layout.hasPositioning();
        this.applyKern = (!gposKern || !applyGpos) && layout.hasKerning() && shaper.fallbackPosition();
        this.zeroMarks = shaper.zeroMarks() != ComplexShaper.ZeroMarks.NONE;
        this.hasGposMark = oneMask("mark") != 0;
        this.adjustMarkPositioningWhenZeroing = !applyGpos && (!applyKern || !layout.hasCrossKerning());
        this.fallbackMarkPositioning = adjustMarkPositioningWhenZeroing && shaper.fallbackPosition();
        this.data = shaper.planData(this);
    }

    /**
     * {@return the mask of all the bits of a feature, 0 when the plan does not apply it}
     *
     * @param tag the feature tag
     */
    int mask(String tag) {
        var feature = features.get(tag);
        return feature == null ? 0 : feature[0];
    }

    /**
     * {@return the mask of the value 1 of a feature, 0 when the plan does not apply it}
     *
     * @param tag the feature tag
     */
    int oneMask(String tag) {
        var feature = features.get(tag);
        return feature == null ? 0 : feature[1];
    }

    /**
     * {@return the index of a planned feature in a table, -1 when the table lacks it}
     *
     * @param table 0 for {@code GSUB}, 1 for {@code GPOS}
     * @param tag the feature tag
     */
    int featureIndex(int table, String tag) {
        var feature = features.get(tag);
        return feature == null ? -1 : feature[4 + table];
    }

    /**
     * {@return whether a feature planned with {@link #HAS_FALLBACK} is missing from the font, so that a
     * shaper's fallback stands in for it}
     *
     * @param tag the feature tag
     */
    boolean needsFallback(String tag) {
        var feature = features.get(tag);
        return feature != null && feature[6] != 0;
    }

    /**
     * {@return the lookups of the {@code GSUB} stage a feature is in, empty when the plan lacks it}
     *
     * @param tag the feature tag
     */
    LookupMap[] stageLookups(String tag) {
        var feature = features.get(tag);
        if (feature == null) {
            return new LookupMap[0];
        }
        var stage = feature[2];
        return stage < stages[0].length ? stages[0][stage].lookups() : new LookupMap[0];
    }

    /**
     * Collects the features of a run and compiles them into a plan.
     */
    static final class Builder {
        private final OpenTypeLayout layout;
        private final Character.UnicodeScript script;
        private final boolean rightToLeft;
        private final ComplexShaper shaper;
        private final String[] chosenScripts = new String[2];
        private final boolean[] foundScripts = new boolean[2];
        private final int[] languageSystems = new int[2];
        private final List<Info> infos = new ArrayList<>();
        private final List<List<PauseInfo>> pauses = List.of(new ArrayList<>(), new ArrayList<>());
        private final int[] currentStage = new int[2];

        private record Info(String tag, int sequence, int flags, int maxValue, int defaultValue, int[] stage) {
        }

        private record PauseInfo(int index, Pause pause) {
        }

        /**
         * Starts a plan: selects the script's language system in both tables and the shaper.
         *
         * @param layout the font's layout tables
         * @param script the run's script
         * @param rightToLeft whether the run is right-to-left
         */
        Builder(OpenTypeLayout layout, Character.UnicodeScript script, boolean rightToLeft)
                throws MediaException.Malformed {
            this.layout = layout;
            this.script = script;
            this.rightToLeft = rightToLeft;
            var tags = ScriptTags.of(script);
            for (var table = 0; table < 2; table++) {
                var selected = layout.selectScript(table, tags);
                languageSystems[table] = selected.languageSystem();
                chosenScripts[table] = selected.tag();
                foundScripts[table] = selected.tag() != null && Arrays.asList(tags).contains(selected.tag());
            }
            this.shaper = ComplexShaper.of(script, chosenScripts[0]);
        }

        ComplexShaper shaper() {
            return shaper;
        }

        Character.UnicodeScript script() {
            return script;
        }

        /**
         * Adds a feature with a value.
         *
         * @param tag the feature tag
         * @param flags the feature flags, such as {@link #GLOBAL}
         * @param value the value, 0 to disable the feature
         */
        void add(String tag, int flags, int value) {
            infos.add(new Info(tag, infos.size() + 1, flags, value, (flags & GLOBAL) != 0 ? value : 0,
                    currentStage.clone()));
        }

        /**
         * Adds a feature that applies where a shaper sets its mask.
         *
         * @param tag the feature tag
         * @param flags the feature flags, such as {@link #GLOBAL}
         */
        void add(String tag, int flags) {
            add(tag, flags, 1);
        }

        /**
         * Adds a feature that applies to every glyph.
         *
         * @param tag the feature tag
         * @param flags the flags besides {@link #GLOBAL}
         */
        void enable(String tag, int flags) {
            add(tag, flags | GLOBAL, 1);
        }

        /**
         * Disables a feature added before or after.
         *
         * @param tag the feature tag
         */
        void disable(String tag) {
            add(tag, GLOBAL, 0);
        }

        /**
         * Ends the current {@code GSUB} stage with a pause.
         *
         * @param pause the pause, or {@code null}
         */
        void addGsubPause(Pause pause) {
            addPause(0, pause);
        }

        /**
         * Ends the current {@code GPOS} stage with a pause.
         *
         * @param pause the pause, or {@code null}
         */
        void addGposPause(Pause pause) {
            addPause(1, pause);
        }

        private void addPause(int table, Pause pause) {
            pauses.get(table).add(new PauseInfo(currentStage[table], pause));
            currentStage[table]++;
        }

        /**
         * {@return whether the chosen language system of either table has a feature}
         *
         * @param tag the feature tag
         */
        boolean has(String tag) throws MediaException.Malformed {
            for (var table = 0; table < 2; table++) {
                if (layout.featureMap(table, languageSystems[table]).containsKey(tag)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Compiles the plan.
         *
         * @return the plan
         */
        ShapePlan compile() throws MediaException.Malformed {
            var required = new int[2];
            var requiredTags = new String[2];
            var requiredStages = new int[2];
            for (var table = 0; table < 2; table++) {
                required[table] = layout.requiredFeature(table, languageSystems[table]);
                requiredTags[table] = required[table] >= 0 ? layout.featureTag(table, required[table]) : null;
            }
            var sorted = new ArrayList<>(infos);
            sorted.sort(Comparator.comparing(Info::tag).thenComparingInt(Info::sequence));
            var merged = new ArrayList<Info>();
            for (var info : sorted) {
                if (merged.isEmpty() || !merged.getLast().tag().equals(info.tag())) {
                    merged.add(info);
                    continue;
                }
                var last = merged.getLast();
                int flags;
                int maxValue;
                int defaultValue;
                if ((info.flags() & GLOBAL) != 0) {
                    flags = last.flags() | GLOBAL;
                    maxValue = info.maxValue();
                    defaultValue = info.defaultValue();
                } else {
                    flags = last.flags() & ~GLOBAL;
                    maxValue = Math.max(last.maxValue(), info.maxValue());
                    defaultValue = last.defaultValue();
                }
                flags |= info.flags() & HAS_FALLBACK;
                var stage = new int[]{Math.min(last.stage()[0], info.stage()[0]),
                        Math.min(last.stage()[1], info.stage()[1])};
                merged.set(merged.size() - 1, new Info(last.tag(), last.sequence(), flags, maxValue, defaultValue,
                        stage));
            }
            var featureMaps = List.of(layout.featureMap(0, languageSystems[0]),
                    layout.featureMap(1, languageSystems[1]));
            var globalMask = GLOBAL_MASK;
            var nextBit = 1;
            var features = new HashMap<String, int[]>();
            var planned = new ArrayList<Object[]>();
            for (var info : merged) {
                var global = (info.flags() & GLOBAL) != 0 && info.maxValue() == 1;
                var bitsNeeded = global ? 0 : Math.min(8, 32 - Integer.numberOfLeadingZeros(info.maxValue()));
                if (info.maxValue() == 0 || nextBit + bitsNeeded >= 31) {
                    continue;
                }
                var found = false;
                var indices = new int[2];
                for (var table = 0; table < 2; table++) {
                    if (info.tag().equals(requiredTags[table])) {
                        requiredStages[table] = info.stage()[table];
                    }
                    var index = featureMaps.get(table).get(info.tag());
                    indices[table] = index == null ? -1 : index;
                    found |= index != null;
                }
                if (!found && (info.flags() & GLOBAL_SEARCH) != 0) {
                    for (var table = 0; table < 2; table++) {
                        indices[table] = layout.findFeature(table, info.tag());
                        found |= indices[table] >= 0;
                    }
                }
                if (!found && (info.flags() & HAS_FALLBACK) == 0) {
                    continue;
                }
                int shift;
                int mask;
                if (global) {
                    shift = 31;
                    mask = GLOBAL_MASK;
                } else {
                    shift = nextBit;
                    mask = (int) ((1L << (nextBit + bitsNeeded)) - (1L << nextBit));
                    nextBit += bitsNeeded;
                    globalMask |= (info.defaultValue() << shift) & mask;
                }
                var oneMask = (1 << shift) & mask;
                features.put(info.tag(), new int[]{mask, oneMask, info.stage()[0], info.stage()[1], indices[0],
                        indices[1], found ? 0 : 1});
                planned.add(new Object[]{info, indices, mask});
            }
            addGsubPause(null);
            addGposPause(null);
            var stages = new Stage[2][];
            for (var table = 0; table < 2; table++) {
                var tableStages = new ArrayList<Stage>();
                var stagePauses = pauses.get(table);
                var pauseIndex = 0;
                for (var stage = 0; stage < currentStage[table]; stage++) {
                    var lookups = new ArrayList<LookupMap>();
                    if (required[table] >= 0 && requiredStages[table] == stage) {
                        for (var lookup : layout.featureLookups(table, required[table])) {
                            lookups.add(new LookupMap(lookup, GLOBAL_MASK, true, true, false));
                        }
                    }
                    for (var entry : planned) {
                        var info = (Info) entry[0];
                        var index = ((int[]) entry[1])[table];
                        if (info.stage()[table] != stage || index < 0) {
                            continue;
                        }
                        for (var lookup : layout.featureLookups(table, index)) {
                            lookups.add(new LookupMap(lookup, (int) entry[2], (info.flags() & MANUAL_ZWNJ) == 0,
                                    (info.flags() & MANUAL_ZWJ) == 0, (info.flags() & PER_SYLLABLE) != 0));
                        }
                    }
                    lookups.sort(Comparator.comparingInt(LookupMap::index));
                    var unique = new ArrayList<LookupMap>();
                    for (var lookup : lookups) {
                        if (!unique.isEmpty() && unique.getLast().index() == lookup.index()) {
                            var last = unique.getLast();
                            unique.set(unique.size() - 1, new LookupMap(last.index(), last.mask() | lookup.mask(),
                                    last.autoZwnj() && lookup.autoZwnj(), last.autoZwj() && lookup.autoZwj(),
                                    last.perSyllable()));
                        } else {
                            unique.add(lookup);
                        }
                    }
                    Pause pause = null;
                    if (pauseIndex < stagePauses.size() && stagePauses.get(pauseIndex).index() == stage) {
                        pause = stagePauses.get(pauseIndex).pause();
                        pauseIndex++;
                    }
                    tableStages.add(new Stage(unique.toArray(LookupMap[]::new), pause));
                }
                stages[table] = tableStages.toArray(Stage[]::new);
            }
            return new ShapePlan(this, stages, globalMask, features);
        }
    }

    @Override
    public String toString() {
        return "ShapePlan[" + script + ", " + Arrays.toString(chosenScripts) + "]";
    }
}
