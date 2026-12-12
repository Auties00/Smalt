package com.github.auties00.smalt.internal.subtitle;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.xml.XmlReader;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Replaces the document metadata of a TTML document: its {@code ttm:title}, {@code ttm:desc} and
 * {@code ttm:copyright} elements (TTML 1, section 12.1), editing the text of the document so that everything else
 * stays byte for byte as it was.
 */
public final class TtmlMetadata {
    /**
     * The local names of the metadata elements this class replaces, in the order they are written.
     */
    public static final List<String> ELEMENTS = List.of("title", "desc", "copyright");

    private TtmlMetadata() {
        throw new AssertionError();
    }

    /**
     * Rewrites a document with new metadata elements.
     *
     * <p>Every {@code ttm:title}, {@code ttm:desc} and {@code ttm:copyright} element that is a child of the
     * {@code head} element or of a {@code metadata} element of it is removed; when {@code values} holds any, a
     * {@code metadata} element holding them, in {@link #ELEMENTS} order, becomes the first child of {@code head}
     * (which is added as the first child of {@code tt} when the document has none). The document is written in
     * UTF-8: a byte order mark is dropped and the encoding the XML declaration names becomes {@code UTF-8}. Bytes
     * after the document (the images of an MP4 sample) are kept.
     *
     * @param data the document bytes
     * @param values the new text by local name ({@code title}, {@code desc}, {@code copyright}); a name without a
     * value gets no element
     * @param limits the bounds of the document's elements
     * @return the document bytes
     * @throws MediaException.Malformed if the bytes are not a well-formed TTML document
     * @throws MediaException.LimitExceeded if the document nests too deeply or holds too many elements
     */
    public static byte[] apply(byte[] data, Map<String, String> values, MediaLimits limits)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        var length = TtmlDocument.documentLength(data);
        var text = TtmlDocument.decode(length == data.length ? data : Arrays.copyOf(data, length));
        var edited = apply(text, values, limits).getBytes(StandardCharsets.UTF_8);
        if (length == data.length) {
            return edited;
        }
        var result = Arrays.copyOf(edited, edited.length + data.length - length);
        System.arraycopy(data, length, result, edited.length, data.length - length);
        return result;
    }

    /**
     * Rewrites the text of a document with new metadata elements, as {@link #apply(byte[], Map, MediaLimits)}
     * describes.
     *
     * @param text the document text
     * @param values the new text by local name
     * @param limits the bounds of the document's elements
     * @return the document text
     * @throws MediaException.Malformed if the text is not a well-formed TTML document
     * @throws MediaException.LimitExceeded if the document nests too deeply or holds too many elements
     */
    static String apply(String text, Map<String, String> values, MediaLimits limits) throws MediaException.Malformed,
            MediaException.LimitExceeded {
        if (text.startsWith("﻿")) {
            text = text.substring(1);
        }
        var root = XmlReader.parse(text, limits);
        if (!root.name().equals("tt") || !TtmlDocument.isTtml(root.namespace())) {
            throw new MediaException.Malformed("not a TTML document: the root element is not tt");
        }
        var order = new IdentityHashMap<XmlReader.Element, Integer>();
        number(root, order);
        var spans = spans(text);
        if (spans.size() != order.size()) {
            throw new MediaException.Malformed("TTML document whose elements cannot be located");
        }
        var edits = new ArrayList<Edit>();
        XmlReader.Element head = null;
        for (var child : root.elements()) {
            if (child.name().equals("head") && child.namespace().equals(root.namespace())) {
                head = child;
                break;
            }
        }
        if (head != null) {
            for (var child : head.elements()) {
                if (isReplaced(child)) {
                    var span = spans.get(order.get(child));
                    edits.add(new Edit(span.start(), span.end(), ""));
                } else if (child.name().equals("metadata") && child.namespace().equals(root.namespace())) {
                    for (var item : child.elements()) {
                        if (isReplaced(item)) {
                            var span = spans.get(order.get(item));
                            edits.add(new Edit(span.start(), span.end(), ""));
                        }
                    }
                }
            }
        }
        var metadata = metadata(prefix(head != null ? head : root), values);
        if (!metadata.isEmpty()) {
            if (head != null) {
                var span = spans.get(order.get(head));
                if (span.selfClosing()) {
                    var tag = text.substring(span.start(), span.startTagEnd() - 2).stripTrailing();
                    edits.add(new Edit(span.start(), span.end(), tag + ">" + metadata + "</" + qualified(head)
                            + ">"));
                } else {
                    edits.add(new Edit(span.startTagEnd(), span.startTagEnd(), metadata));
                }
            } else {
                var span = spans.getFirst();
                var name = prefix(root) + "head";
                var element = "<" + name + ">" + metadata + "</" + name + ">";
                if (span.selfClosing()) {
                    var tag = text.substring(span.start(), span.startTagEnd() - 2).stripTrailing();
                    edits.add(new Edit(span.start(), span.end(), tag + ">" + element + "</" + qualified(root) + ">"));
                } else {
                    edits.add(new Edit(span.startTagEnd(), span.startTagEnd(), element));
                }
            }
        }
        edits.sort(Comparator.comparingInt(Edit::start).reversed());
        var out = new StringBuilder(text);
        for (var edit : edits) {
            out.replace(edit.start(), edit.end(), edit.text());
        }
        return utf8Declaration(out.toString());
    }

    /**
     * Returns whether an element is one of the metadata elements this class replaces.
     *
     * @param element the element to test
     * @return {@code true} for {@code ttm:title}, {@code ttm:desc} and {@code ttm:copyright}
     */
    private static boolean isReplaced(XmlReader.Element element) {
        var namespace = element.namespace();
        return ELEMENTS.contains(element.name()) && namespace.endsWith("#metadata")
                && TtmlDocument.isTtml(namespace.substring(0, namespace.length() - "#metadata".length()));
    }

    /**
     * Builds the {@code metadata} element.
     *
     * @param prefix the prefix of the TTML namespace, with its colon, or empty for the default namespace
     * @param values the text by local name
     * @return the element, or an empty string when there is no value
     */
    private static String metadata(String prefix, Map<String, String> values) {
        var items = new StringBuilder();
        for (var name : ELEMENTS) {
            var value = values.get(name);
            if (value != null && !value.isBlank()) {
                items.append("<ttm:").append(name).append('>').append(XmlReader.escape(value)).append("</ttm:")
                        .append(name).append('>');
            }
        }
        if (items.isEmpty()) {
            return "";
        }
        return "<" + prefix + "metadata xmlns:ttm=\"" + TtmlDocument.TTM + "\">" + items + "</" + prefix
                + "metadata>";
    }

    /**
     * Returns the prefix an element is written with.
     *
     * @param element the element whose prefix is read
     * @return the prefix and a colon, or an empty string
     */
    private static String prefix(XmlReader.Element element) {
        return element.prefix().isEmpty() ? "" : element.prefix() + ":";
    }

    /**
     * Returns the qualified name an element is written with.
     *
     * @param element the element whose name is read
     * @return the name
     */
    private static String qualified(XmlReader.Element element) {
        return prefix(element) + element.name();
    }

    /**
     * Names {@code UTF-8} as the encoding of the XML declaration, when it names one.
     *
     * @param text the document text
     * @return the text
     */
    private static String utf8Declaration(String text) {
        if (!text.startsWith("<?xml")) {
            return text;
        }
        var end = text.indexOf("?>");
        if (end < 0) {
            return text;
        }
        var declaration = text.substring(0, end);
        var at = declaration.indexOf("encoding");
        if (at < 0) {
            return text;
        }
        var quote = declaration.indexOf('"', at);
        var apostrophe = declaration.indexOf('\'', at);
        var open = quote < 0 ? apostrophe : apostrophe < 0 ? quote : Math.min(quote, apostrophe);
        if (open < 0) {
            return text;
        }
        var close = declaration.indexOf(declaration.charAt(open), open + 1);
        if (close < 0) {
            return text;
        }
        return text.substring(0, open + 1) + "UTF-8" + text.substring(close);
    }

    /**
     * Numbers the elements of a tree in document order.
     *
     * @param element the root of the tree
     * @param order receives the index of every element
     */
    private static void number(XmlReader.Element element, Map<XmlReader.Element, Integer> order) {
        var stack = new ArrayList<XmlReader.Element>();
        stack.add(element);
        while (!stack.isEmpty()) {
            var next = stack.removeLast();
            order.put(next, order.size());
            var children = next.elements();
            for (var index = children.size() - 1; index >= 0; index--) {
                stack.add(children.get(index));
            }
        }
    }

    /**
     * Locates the elements of a well-formed document, in document order.
     *
     * @param text the document text
     * @return the span of every element
     */
    private static List<Span> spans(String text) throws MediaException.Malformed {
        var spans = new ArrayList<Span>();
        var open = new ArrayList<Integer>();
        var position = 0;
        while (true) {
            var lt = text.indexOf('<', position);
            if (lt < 0) {
                break;
            }
            if (text.startsWith("<!--", lt)) {
                position = after(text, "-->", lt + 4);
            } else if (text.startsWith("<![CDATA[", lt)) {
                position = after(text, "]]>", lt + 9);
            } else if (text.startsWith("<?", lt)) {
                position = after(text, "?>", lt + 2);
            } else if (text.startsWith("<!", lt)) {
                position = after(text, ">", lt + 2);
            } else if (text.startsWith("</", lt)) {
                position = after(text, ">", lt + 2);
                if (open.isEmpty()) {
                    throw new MediaException.Malformed("TTML end tag without a start tag");
                }
                var index = open.removeLast();
                var span = spans.get(index);
                spans.set(index, new Span(span.start(), span.startTagEnd(), position, false));
            } else {
                var end = tagEnd(text, lt + 1);
                var selfClosing = text.charAt(end - 2) == '/';
                spans.add(new Span(lt, end, end, selfClosing));
                if (!selfClosing) {
                    open.add(spans.size() - 1);
                }
                position = end;
            }
        }
        return spans;
    }

    /**
     * Returns the index after the end of a start tag, skipping quoted attribute values.
     *
     * @param text the document text
     * @param from the index after the {@code <}
     * @return the index after the {@code >}
     */
    private static int tagEnd(String text, int from) throws MediaException.Malformed {
        var quote = (char) 0;
        for (var index = from; index < text.length(); index++) {
            var c = text.charAt(index);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                return index + 1;
            }
        }
        throw new MediaException.Malformed("TTML start tag is not closed");
    }

    /**
     * Returns the index after a terminator.
     *
     * @param text the document text
     * @param terminator the characters that end the construct
     * @param from the index the search starts at
     * @return the index after the terminator
     */
    private static int after(String text, String terminator, int from) throws MediaException.Malformed {
        var index = text.indexOf(terminator, from);
        if (index < 0) {
            throw new MediaException.Malformed("TTML markup is not closed");
        }
        return index + terminator.length();
    }

    /**
     * Holds where an element is written.
     *
     * @param start the index of its {@code <}
     * @param startTagEnd the index after its start tag
     * @param end the index after its end tag, or after its start tag when it is empty
     * @param selfClosing whether the start tag ends in {@code />}
     */
    private record Span(int start, int startTagEnd, int end, boolean selfClosing) {
    }

    /**
     * Holds one replacement of a range of the text.
     *
     * @param start the index of the first character replaced
     * @param end the index after the last character replaced
     * @param text the replacement
     */
    private record Edit(int start, int end, String text) {
    }
}
