package com.github.auties00.smalt.image.jxl.internal.modular;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the meta-adaptive tree of streams whose channels hold quantized samples, multiples of a per-channel
 * step (ISO/IEC 18181-1 H.4.2: the {@code multiplier} of a leaf scales its decoded residuals).
 *
 * <p>The tree first splits on the channel and stream index properties until each part holds channels of one
 * step, then learns a subtree for each part from its samples divided by the step, and scales the subtree back:
 * its leaves get the step as their multiplier and their offsets and the thresholds of the properties that scale
 * with the samples are multiplied by it. The predictors of a quantized part are restricted to those whose
 * prediction of multiples is a multiple (zero, west, north, select, gradient, north-east, north-west and
 * west-west), so that every residual divides exactly.
 */
final class QuantizedTrees {
    private static final int[] EXACT_PREDICTORS = {
            Predictors.ZERO, Predictors.WEST, Predictors.NORTH, Predictors.SELECT, Predictors.GRADIENT,
            Predictors.NORTH_EAST, Predictors.NORTH_WEST, Predictors.WEST_WEST};

    private QuantizedTrees() {
        throw new AssertionError();
    }

    /**
     * A coded channel of a stream and its step.
     *
     * @param stream the modular stream the channel belongs to
     * @param index the channel index in the stream
     * @param multiplier the step
     */
    private record Item(ModularEncoder.Stream stream, int index, int multiplier) {
        int property(int p) {
            return p == 0 ? index : stream.id;
        }
    }

    /**
     * Builds the tree of a range of streams.
     *
     * @param streams the non-empty streams of the range
     * @param settings the settings of the range
     * @return the tree
     * @throws InterruptedException if the thread is interrupted
     */
    static ModularEncoder.Tree build(List<ModularEncoder.Stream> streams, ModularEncoder.TreeSettings settings)
            throws InterruptedException {
        var items = new ArrayList<Item>();
        for (var stream : streams) {
            for (var i = 0; i < stream.codedCount(); i++) {
                var c = stream.channels.get(i);
                if (c.width > 0 && c.height > 0) {
                    items.add(new Item(stream, i, stream.multiplierOf(i)));
                }
            }
        }
        return split(items, settings);
    }

    private static ModularEncoder.Tree split(List<Item> items, ModularEncoder.TreeSettings settings)
            throws InterruptedException {
        var first = items.getFirst().multiplier();
        var uniform = true;
        for (var item : items) {
            uniform &= item.multiplier() == first;
        }
        if (uniform) {
            return learn(items, first, settings);
        }
        var bestProperty = -1;
        var bestValue = 0;
        var bestScore = -1;
        for (var p = 0; p < 2; p++) {
            var values = new java.util.TreeSet<Integer>();
            for (var item : items) {
                values.add(item.property(p));
            }
            values.remove(values.last());
            for (var v : values) {
                var score = purity(items, p, v, true) + purity(items, p, v, false);
                if (score > bestScore) {
                    bestScore = score;
                    bestProperty = p;
                    bestValue = v;
                }
            }
        }
        var greater = new ArrayList<Item>();
        var rest = new ArrayList<Item>();
        for (var item : items) {
            (item.property(bestProperty) > bestValue ? greater : rest).add(item);
        }
        var out = new ModularEncoder.Tree();
        out.add(bestProperty, bestValue, 0, 0, 0, 0, 1);
        out.lchild.set(0, out.size());
        append(out, split(greater, settings));
        out.rchild.set(0, out.size());
        append(out, split(rest, settings));
        return out;
    }

    /**
     * Counts the items of one side of a split that share the most common step of that side.
     */
    private static int purity(List<Item> items, int property, int value, boolean greater) {
        var counts = new HashMap<Integer, Integer>();
        var best = 0;
        for (var item : items) {
            if ((item.property(property) > value) == greater) {
                best = Math.max(best, counts.merge(item.multiplier(), 1, Integer::sum));
            }
        }
        return best;
    }

    private static void append(ModularEncoder.Tree out, ModularEncoder.Tree tree) {
        var base = out.size();
        for (var i = 0; i < tree.size(); i++) {
            var leaf = tree.property.get(i) < 0;
            out.add(tree.property.get(i), tree.splitval.get(i), leaf ? 0 : tree.lchild.get(i) + base,
                    leaf ? 0 : tree.rchild.get(i) + base, tree.predictor.get(i), tree.offset.get(i),
                    tree.multiplier.get(i));
        }
    }

    /**
     * Learns the subtree of channels sharing one step.
     */
    private static ModularEncoder.Tree learn(List<Item> items, int multiplier, ModularEncoder.TreeSettings settings)
            throws InterruptedException {
        var predictors = settings.predictors();
        var properties = new ArrayList<Integer>();
        for (var p : settings.properties()) {
            // The channel and stream indices are already split on, and the copies below renumber the channels.
            if (p > 1 && p < 16 && (multiplier == 1 || p != 15)) {
                properties.add(p);
            }
        }
        if (multiplier != 1) {
            var exact = new ArrayList<Integer>();
            for (var p : predictors) {
                for (var e : EXACT_PREDICTORS) {
                    if (p == e) {
                        exact.add(p);
                    }
                }
            }
            if (exact.isEmpty()) {
                exact.add(Predictors.GRADIENT);
            }
            predictors = exact.stream().mapToInt(Integer::intValue).toArray();
        }
        if (settings.kind() != ModularEncoder.TREE_LEARN || properties.isEmpty()) {
            if (multiplier == 1) {
                var streams = new ArrayList<ModularEncoder.Stream>();
                for (var item : items) {
                    if (!streams.contains(item.stream())) {
                        streams.add(item.stream());
                    }
                }
                return ModularEncoder.treeOf(streams, settings);
            }
            var leaf = ModularEncoder.Tree.leaf(Predictors.GRADIENT);
            leaf.multiplier.set(0, multiplier);
            return leaf;
        }
        Map<Integer, List<ModularChannel>> byStream = new LinkedHashMap<>();
        for (var item : items) {
            var source = item.stream().channels.get(item.index());
            var copy = source.copyInfo();
            if (multiplier == 1) {
                copy.data = source.data;
            } else {
                copy.data = new int[source.data.length];
                for (var i = 0; i < copy.data.length; i++) {
                    copy.data[i] = source.data[i] / multiplier;
                }
            }
            byStream.computeIfAbsent(item.stream().id, _ -> new ArrayList<>()).add(copy);
        }
        var copies = new ArrayList<ModularEncoder.Stream>();
        for (var entry : byStream.entrySet()) {
            copies.add(new ModularEncoder.Stream(entry.getKey(), entry.getValue()));
        }
        var subSettings = new ModularEncoder.TreeSettings(settings.firstStream(), settings.kind(), predictors,
                properties.stream().mapToInt(Integer::intValue).toArray(), settings.maxPropertyValues(),
                settings.nodeThreshold(), settings.sampleFraction(), settings.fastDecodeMultiplier());
        var tree = TreeLearner.learn(copies, subSettings);
        if (multiplier != 1) {
            for (var i = 0; i < tree.size(); i++) {
                var p = tree.property.get(i);
                if (p < 0) {
                    tree.offset.set(i, tree.offset.get(i) * multiplier);
                    tree.multiplier.set(i, multiplier);
                } else if (p >= 4) {
                    tree.splitval.set(i, scaled(tree.splitval.get(i), multiplier));
                }
            }
        }
        return tree;
    }

    /**
     * Scales a threshold learned on samples divided by a step: {@code v > t} on the divided samples is
     * {@code v > t * step + step - 1} on the multiples, for positive and negative thresholds alike.
     */
    private static int scaled(int threshold, int multiplier) {
        return (int) Math.clamp((long) threshold * multiplier + multiplier - 1, Integer.MIN_VALUE,
                Integer.MAX_VALUE);
    }
}
