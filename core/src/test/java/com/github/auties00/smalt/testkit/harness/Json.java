package com.github.auties00.smalt.testkit.harness;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the JSON the outside tools print and writes the lines of the report. Objects are maps in source order, arrays
 * lists, numbers their text (so that none is rounded), and strings, booleans and null the Java values.
 */
public final class Json {
    /** A number in the notation of its source. */
    public record Num(String text) {
        /** {@return the number as a double} */
        public double value() {
            return Double.parseDouble(text);
        }

        @Override
        public String toString() {
            return text;
        }
    }

    private final String text;
    private int position;

    private Json(String text) {
        this.text = text;
    }

    /**
     * Parses a JSON text.
     *
     * @param text the text
     * @return the root value
     * @throws IllegalArgumentException if the text is not one JSON value
     */
    public static Object parse(String text) {
        var json = new Json(text);
        var value = json.value();
        json.space();
        if (json.position != text.length()) {
            throw json.error("text after the value");
        }
        return value;
    }

    /**
     * Returns the value at a path of object keys and array indexes, or {@code null} where one is missing.
     *
     * @param root the root value
     * @param path the keys ({@code String}) and indexes ({@code Integer})
     * @return the value, or {@code null}
     */
    public static Object at(Object root, Object... path) {
        var value = root;
        for (var step : path) {
            if (step instanceof String key && value instanceof Map<?, ?> map) {
                value = map.get(key);
            } else if (step instanceof Integer index && value instanceof List<?> list && index < list.size()) {
                value = list.get(index);
            } else {
                return null;
            }
        }
        return value;
    }

    /**
     * Returns the array at a path, empty where there is none.
     *
     * @param root the root value
     * @param path the path, as for {@link #at}
     * @return the elements
     */
    public static List<?> list(Object root, Object... path) {
        return at(root, path) instanceof List<?> list ? list : List.of();
    }

    /**
     * Writes a value on one line.
     *
     * @param value a map, a list, a number, a boolean or {@code null}; anything else is written as its string
     * @return the JSON text, in ASCII
     */
    public static String write(Object value) {
        var out = new StringBuilder();
        write(value, out);
        return out.toString();
    }

    private static void write(Object value, StringBuilder out) {
        switch (value) {
            case null -> out.append("null");
            case Double number when number.isNaN() || number.isInfinite() -> quote(number.toString(), out);
            case Number number -> out.append(number);
            case Num number -> out.append(number);
            case Boolean bool -> out.append(bool);
            case Map<?, ?> map -> {
                out.append('{');
                var separator = "";
                for (var entry : map.entrySet()) {
                    out.append(separator);
                    quote(entry.getKey().toString(), out);
                    out.append(':');
                    write(entry.getValue(), out);
                    separator = ",";
                }
                out.append('}');
            }
            case List<?> list -> {
                out.append('[');
                var separator = "";
                for (var element : list) {
                    out.append(separator);
                    write(element, out);
                    separator = ",";
                }
                out.append(']');
            }
            default -> quote(value.toString(), out);
        }
    }

    private static void quote(String string, StringBuilder out) {
        out.append('"');
        for (var i = 0; i < string.length(); i++) {
            var c = string.charAt(i);
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c < 0x20 || c > 0x7E) {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        out.append('"');
    }

    private Object value() {
        space();
        if (position == text.length()) {
            throw error("no value");
        }
        return switch (text.charAt(position)) {
            case '{' -> object();
            case '[' -> array();
            case '"' -> string();
            case 't' -> word("true", true);
            case 'f' -> word("false", false);
            case 'n' -> word("null", null);
            default -> number();
        };
    }

    private Map<String, Object> object() {
        var map = new LinkedHashMap<String, Object>();
        position++;
        if (accept('}')) {
            return map;
        }
        do {
            space();
            var key = string();
            if (!accept(':')) {
                throw error("no colon");
            }
            map.put(key, value());
        } while (accept(','));
        if (!accept('}')) {
            throw error("no end of the object");
        }
        return map;
    }

    private List<Object> array() {
        var list = new ArrayList<>();
        position++;
        if (accept(']')) {
            return list;
        }
        do {
            list.add(value());
        } while (accept(','));
        if (!accept(']')) {
            throw error("no end of the array");
        }
        return list;
    }

    private String string() {
        if (position == text.length() || text.charAt(position) != '"') {
            throw error("no string");
        }
        var out = new StringBuilder();
        for (position++; position < text.length(); position++) {
            var c = text.charAt(position);
            if (c == '"') {
                position++;
                return out.toString();
            }
            if (c != '\\') {
                out.append(c);
                continue;
            }
            if (++position == text.length()) {
                break;
            }
            switch (text.charAt(position)) {
                case 'n' -> out.append('\n');
                case 't' -> out.append('\t');
                case 'r' -> out.append('\r');
                case 'b' -> out.append('\b');
                case 'f' -> out.append('\f');
                case 'u' -> {
                    if (position + 4 >= text.length()) {
                        throw error("a cut escape");
                    }
                    out.append((char) Integer.parseInt(text, position + 1, position + 5, 16));
                    position += 4;
                }
                default -> out.append(text.charAt(position));
            }
        }
        throw error("no end of the string");
    }

    private Object word(String word, Object value) {
        if (!text.startsWith(word, position)) {
            throw error("an unknown word");
        }
        position += word.length();
        return value;
    }

    private Num number() {
        var start = position;
        while (position < text.length() && "+-.0123456789eE".indexOf(text.charAt(position)) >= 0) {
            position++;
        }
        if (start == position) {
            throw error("an unknown value");
        }
        return new Num(text.substring(start, position));
    }

    private boolean accept(char expected) {
        space();
        if (position < text.length() && text.charAt(position) == expected) {
            position++;
            return true;
        }
        return false;
    }

    private void space() {
        while (position < text.length() && Character.isWhitespace(text.charAt(position))) {
            position++;
        }
    }

    private IllegalArgumentException error(String message) {
        return new IllegalArgumentException("JSON: " + message + " at " + position);
    }
}
