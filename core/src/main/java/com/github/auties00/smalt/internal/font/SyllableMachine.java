/* Ports HarfBuzz 15.0.0 (the scanner semantics of the Ragel machines of hb-ot-shaper-*-machine.rl). Copyright the
 * HarfBuzz authors (COPYING); "Old MIT" License. Modified for Smalt. */
package com.github.auties00.smalt.internal.font;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Splits a run of shaping categories into syllables with a scanner of regular expressions, as the Ragel
 * machines of HarfBuzz's (MIT License) complex-script shapers do: at each position every rule is
 * matched, the longest match wins and, among matches of the same length, the rule listed first; a
 * position no rule matches forms a syllable of one glyph of the last rule's type.
 *
 * <p>Expressions use the Ragel operators of those machines: juxtaposition or {@code .} for
 * concatenation, {@code |} for alternation, postfix {@code ?}, {@code *} and {@code +}, parentheses,
 * category names, names of earlier definitions, and {@code any}.
 *
 * <p>Instances are immutable and thread-safe.
 */
final class SyllableMachine {
    private final Automaton[] rules;
    private final int[] types;

    /**
     * Compiles a machine.
     *
     * @param categories the category of each name
     * @param definitions the named expressions, each able to use the names before it
     * @param rules the rules in priority order, each an expression and the syllable type it gives
     */
    SyllableMachine(Map<String, Integer> categories, String[][] definitions, Object[][] rules) {
        var expressions = new HashMap<String, Node>();
        for (var entry : categories.entrySet()) {
            expressions.put(entry.getKey(), new Node.Symbol(1L << entry.getValue()));
        }
        expressions.put("any", new Node.Symbol(-1L));
        for (var definition : definitions) {
            expressions.put(definition[0], new Parser(definition[1], expressions).parse());
        }
        this.rules = new Automaton[rules.length];
        this.types = new int[rules.length];
        for (var index = 0; index < rules.length; index++) {
            this.rules[index] = Automaton.of(new Parser((String) rules[index][0], expressions).parse());
            this.types[index] = (int) rules[index][1];
        }
    }

    /**
     * Splits categories into syllables.
     *
     * @param categories the category of each glyph
     * @param length the number of glyphs
     * @return the syllables, each its start, end and type
     */
    List<int[]> scan(int[] categories, int length) {
        var syllables = new ArrayList<int[]>();
        for (var start = 0; start < length; ) {
            var best = 0;
            var type = types[types.length - 1];
            for (var rule = 0; rule < rules.length; rule++) {
                var matched = rules[rule].longest(categories, start, length);
                if (matched > best) {
                    best = matched;
                    type = types[rule];
                }
            }
            var end = start + Math.max(1, best);
            syllables.add(new int[]{start, end, type});
            start = end;
        }
        return syllables;
    }

    /**
     * An expression tree.
     */
    private sealed interface Node {
        record Symbol(long mask) implements Node {
        }

        record Concat(Node left, Node right) implements Node {
        }

        record Alternate(Node left, Node right) implements Node {
        }

        record Repeat(Node inner, int min, boolean unbounded) implements Node {
        }

        record Empty() implements Node {
        }
    }

    /**
     * Parses an expression.
     */
    private static final class Parser {
        private final String text;
        private final Map<String, Node> names;
        private int position;

        Parser(String text, Map<String, Node> names) {
            this.text = text;
            this.names = names;
        }

        Node parse() {
            var node = alternation();
            skipSpaces();
            if (position != text.length()) {
                throw new IllegalArgumentException("unexpected text in syllable expression: " + text);
            }
            return node;
        }

        private Node alternation() {
            var node = concatenation();
            skipSpaces();
            while (position < text.length() && text.charAt(position) == '|') {
                position++;
                node = new Node.Alternate(node, concatenation());
                skipSpaces();
            }
            return node;
        }

        private Node concatenation() {
            Node node = null;
            while (true) {
                skipSpaces();
                if (position >= text.length()) {
                    break;
                }
                var c = text.charAt(position);
                if (c == '.') {
                    position++;
                    continue;
                }
                if (c == '|' || c == ')') {
                    break;
                }
                var next = postfix();
                node = node == null ? next : new Node.Concat(node, next);
            }
            return node == null ? new Node.Empty() : node;
        }

        private Node postfix() {
            var node = atom();
            while (position < text.length()) {
                var c = text.charAt(position);
                if (c == '?') {
                    node = new Node.Alternate(node, new Node.Empty());
                } else if (c == '*') {
                    node = new Node.Repeat(node, 0, true);
                } else if (c == '+') {
                    node = new Node.Repeat(node, 1, true);
                } else {
                    break;
                }
                position++;
            }
            return node;
        }

        private Node atom() {
            skipSpaces();
            var c = text.charAt(position);
            if (c == '(') {
                position++;
                var node = alternation();
                skipSpaces();
                if (text.charAt(position) != ')') {
                    throw new IllegalArgumentException("unbalanced syllable expression: " + text);
                }
                position++;
                return node;
            }
            var start = position;
            while (position < text.length() && (Character.isLetterOrDigit(text.charAt(position))
                    || text.charAt(position) == '_')) {
                position++;
            }
            var name = text.substring(start, position);
            var node = names.get(name);
            if (node == null) {
                throw new IllegalArgumentException("unknown name in syllable expression: " + name);
            }
            return node;
        }

        private void skipSpaces() {
            while (position < text.length() && Character.isWhitespace(text.charAt(position))) {
                position++;
            }
        }
    }

    /**
     * A nondeterministic automaton built from an expression by Thompson's construction.
     */
    private static final class Automaton {
        private final List<long[]> symbols = new ArrayList<>();
        private final List<int[]> targets = new ArrayList<>();
        private final List<List<Integer>> epsilons = new ArrayList<>();
        private int accept;

        static Automaton of(Node node) {
            var automaton = new Automaton();
            var start = automaton.state();
            automaton.accept = automaton.build(node, start);
            return automaton;
        }

        private int state() {
            symbols.add(new long[0]);
            targets.add(new int[0]);
            epsilons.add(new ArrayList<>());
            return symbols.size() - 1;
        }

        private void edge(int from, long mask, int to) {
            var masks = symbols.get(from);
            var ends = targets.get(from);
            var length = masks.length;
            masks = java.util.Arrays.copyOf(masks, length + 1);
            ends = java.util.Arrays.copyOf(ends, length + 1);
            masks[length] = mask;
            ends[length] = to;
            symbols.set(from, masks);
            targets.set(from, ends);
        }

        /**
         * Adds the states of an expression after a state.
         *
         * @return the state the expression ends in
         */
        private int build(Node node, int from) {
            switch (node) {
                case Node.Symbol symbol -> {
                    var to = state();
                    edge(from, symbol.mask(), to);
                    return to;
                }
                case Node.Empty ignored -> {
                    return from;
                }
                case Node.Concat concat -> {
                    return build(concat.right(), build(concat.left(), from));
                }
                case Node.Alternate alternate -> {
                    var end = state();
                    var left = state();
                    var right = state();
                    epsilons.get(from).add(left);
                    epsilons.get(from).add(right);
                    epsilons.get(build(alternate.left(), left)).add(end);
                    epsilons.get(build(alternate.right(), right)).add(end);
                    return end;
                }
                case Node.Repeat repeat -> {
                    var current = from;
                    for (var count = 0; count < repeat.min(); count++) {
                        current = build(repeat.inner(), current);
                    }
                    var loop = state();
                    epsilons.get(current).add(loop);
                    var body = state();
                    epsilons.get(loop).add(body);
                    epsilons.get(build(repeat.inner(), body)).add(loop);
                    return loop;
                }
            }
        }

        private void close(BitSet states) {
            var stack = new ArrayList<Integer>();
            states.stream().forEach(stack::add);
            while (!stack.isEmpty()) {
                var state = stack.removeLast();
                for (var next : epsilons.get(state)) {
                    if (!states.get(next)) {
                        states.set(next);
                        stack.add(next);
                    }
                }
            }
        }

        /**
         * {@return the length of the longest match from a position, 0 for none}
         */
        int longest(int[] categories, int start, int length) {
            var states = new BitSet();
            states.set(0);
            close(states);
            var best = 0;
            for (var position = start; position < length && !states.isEmpty(); position++) {
                var bit = 1L << categories[position];
                var next = new BitSet();
                for (var state = states.nextSetBit(0); state >= 0; state = states.nextSetBit(state + 1)) {
                    var masks = symbols.get(state);
                    var ends = targets.get(state);
                    for (var edge = 0; edge < masks.length; edge++) {
                        if ((masks[edge] & bit) != 0) {
                            next.set(ends[edge]);
                        }
                    }
                }
                close(next);
                states = next;
                if (states.get(accept)) {
                    best = position - start + 1;
                }
            }
            return best;
        }
    }
}
