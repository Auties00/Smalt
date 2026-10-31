package com.github.auties00.smalt.metadata;

import com.github.auties00.smalt.internal.xml.XmlReader;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Holds the value of an XMP property, following the XMP data model (ISO 16684-1): a simple text
 * value, an array of values, or a structure of named fields.
 *
 * <p>Any value may carry {@linkplain #qualifiers() qualifiers} (ISO 16684-1 section 6.3): properties that describe
 * the value rather than the resource, such as the {@code xmpidq:Scheme} of an identifier. The language of a text,
 * its {@code xml:lang} qualifier, is its {@linkplain Text#language() language} rather than one of these.
 *
 * @apiNote Values are immutable and thread-safe; build them with {@link #text(String)},
 * {@link #ordered(String...)}, {@link #unordered(String...)}, {@link #alternative(String)} or the
 * record constructors.
 */
public sealed interface XmpValue permits XmpValue.Text, XmpValue.Array, XmpValue.Struct {
    /**
     * Returns a simple text value without language.
     *
     * @param value the text
     * @return the value
     * @throws NullPointerException if {@code value} is {@code null}
     */
    static Text text(String value) {
        return new Text(value, null);
    }

    /**
     * Returns a simple text value qualified by a language.
     *
     * @param value the text
     * @param language the {@code xml:lang} qualifier, such as {@code "x-default"} or {@code "en-US"},
     *     or {@code null} for none
     * @return the value
     */
    static Text text(String value, String language) {
        return new Text(value, language);
    }

    /**
     * Returns an ordered array ({@code rdf:Seq}) of text items.
     *
     * @param items the text items, in order
     * @return the value
     * @throws NullPointerException if an item is {@code null}
     */
    static Array ordered(String... items) {
        return array(Array.Kind.ORDERED, items);
    }

    /**
     * Returns an unordered array ({@code rdf:Bag}) of text items.
     *
     * @param items the text items
     * @return the value
     * @throws NullPointerException if an item is {@code null}
     */
    static Array unordered(String... items) {
        return array(Array.Kind.UNORDERED, items);
    }

    /**
     * Returns a language alternative ({@code rdf:Alt}) with one {@code x-default} item, the form
     * of {@code dc:title} and {@code dc:description}.
     *
     * @param value the default text
     * @return the value
     * @throws NullPointerException if {@code value} is {@code null}
     */
    static Array alternative(String value) {
        return new Array(Array.Kind.ALTERNATIVE, List.of(new Text(value, XmpPacket.DEFAULT_LANGUAGE)));
    }

    /**
     * Builds an array of text items.
     *
     * @param kind  the array kind
     * @param items the text items, in order
     * @return the value
     */
    private static Array array(Array.Kind kind, String... items) {
        var values = new ArrayList<XmpValue>(items.length);
        for (var item : items) {
            values.add(text(item));
        }
        return new Array(kind, values);
    }

    /**
     * Validates and copies qualifiers.
     *
     * @param qualifiers the qualifiers to validate
     * @return the unmodifiable copy
     * @throws NullPointerException if the list or a qualifier is {@code null}
     * @throws IllegalArgumentException if a qualifier is in the XML namespace
     */
    private static List<XmpProperty> qualifiersOf(List<XmpProperty> qualifiers) {
        var copy = List.copyOf(qualifiers);
        for (var qualifier : copy) {
            if (qualifier.namespace().equals(XmlReader.XML_NAMESPACE)) {
                throw new IllegalArgumentException("xml:" + qualifier.name() + " is not an XMP qualifier");
            }
        }
        return copy;
    }

    /**
     * Returns the text this value stands for: the text of a simple value, the
     * {@code x-default} or first item of a language alternative, or the first item of another
     * array.
     *
     * @return the text, or empty for a structure or an empty array
     */
    Optional<String> asText();

    /**
     * Returns the qualifiers of this value other than {@code xml:lang}, in order.
     *
     * @return the qualifiers; unmodifiable
     */
    List<XmpProperty> qualifiers();

    /**
     * Returns a copy of this value with other qualifiers.
     *
     * @param qualifiers the qualifiers other than {@code xml:lang}, in order
     * @return the value
     * @throws NullPointerException if the list or a qualifier is {@code null}
     * @throws IllegalArgumentException if a qualifier is in the XML namespace, where {@code xml:lang} is the
     * {@linkplain Text#language() language of a text} and not one of these qualifiers
     */
    XmpValue withQualifiers(List<XmpProperty> qualifiers);

    /**
     * A simple text value, possibly qualified by a language and by other qualifiers.
     *
     * <p>Two text values are equal when their texts, language qualifiers and other qualifiers are equal. Instances
     * are immutable and thread-safe.
     */
    final class Text implements XmpValue {
        private final String value;
        private final String language;
        private final List<XmpProperty> qualifiers;

        /**
         * Constructs a text value whose language qualifier may be absent, without other qualifiers.
         *
         * @param value the text
         * @param language the {@code xml:lang} qualifier, such as {@code "x-default"} or {@code "en-US"},
         * or {@code null} for none
         */
        public Text(String value, String language) {
            this(value, language, List.of());
        }

        /**
         * Constructs a text value whose language qualifier may be absent.
         *
         * @param value the text
         * @param language the {@code xml:lang} qualifier, such as {@code "x-default"} or {@code "en-US"},
         * or {@code null} for none
         * @param qualifiers the other qualifiers, in order
         * @throws NullPointerException if {@code value}, {@code qualifiers} or a qualifier is {@code null}
         * @throws IllegalArgumentException if a qualifier is in the XML namespace
         */
        public Text(String value, String language, List<XmpProperty> qualifiers) {
            this.value = Objects.requireNonNull(value, "value");
            this.language = language;
            this.qualifiers = qualifiersOf(qualifiers);
        }

        /**
         * {@return the text}
         */
        public String value() {
            return value;
        }

        /**
         * {@return the {@code xml:lang} qualifier, or empty when the text has none}
         */
        public Optional<String> language() {
            return Optional.ofNullable(language);
        }

        @Override
        public Optional<String> asText() {
            return Optional.of(value);
        }

        @Override
        public List<XmpProperty> qualifiers() {
            return qualifiers;
        }

        @Override
        public Text withQualifiers(List<XmpProperty> qualifiers) {
            return new Text(value, language, qualifiers);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Text that && value.equals(that.value) && Objects.equals(language, that.language)
                    && qualifiers.equals(that.qualifiers);
        }

        @Override
        public int hashCode() {
            return (31 * value.hashCode() + Objects.hashCode(language)) * 31 + qualifiers.hashCode();
        }

        @Override
        public String toString() {
            return "Text[value=" + value + ", language=" + language()
                    + (qualifiers.isEmpty() ? "" : ", qualifiers=" + qualifiers) + "]";
        }
    }

    /**
     * An array of values.
     *
     * @param kind  the array kind
     * @param items the items, in order
     * @param qualifiers the qualifiers of the array itself, in order
     */
    record Array(Kind kind, List<XmpValue> items, List<XmpProperty> qualifiers) implements XmpValue {
        /**
         * Validates the value and copies the items and qualifiers.
         *
         * @throws NullPointerException if an argument, an item or a qualifier is {@code null}
         * @throws IllegalArgumentException if a qualifier is in the XML namespace
         */
        public Array {
            Objects.requireNonNull(kind, "kind");
            items = List.copyOf(items);
            qualifiers = qualifiersOf(qualifiers);
        }

        /**
         * Constructs an array without qualifiers.
         *
         * @param kind  the array kind
         * @param items the items, in order
         * @throws NullPointerException if an argument or an item is {@code null}
         */
        public Array(Kind kind, List<XmpValue> items) {
            this(kind, items, List.of());
        }

        @Override
        public Optional<String> asText() {
            if (kind == Kind.ALTERNATIVE) {
                for (var item : items) {
                    if (item instanceof Text text && text.language().filter(XmpPacket.DEFAULT_LANGUAGE::equals).isPresent()) {
                        return Optional.of(text.value());
                    }
                }
            }
            return items.isEmpty() ? Optional.empty() : items.getFirst().asText();
        }

        @Override
        public Array withQualifiers(List<XmpProperty> qualifiers) {
            return new Array(kind, items, qualifiers);
        }

        /**
         * Names the three RDF containers.
         */
        public enum Kind {
            /**
             * An ordered array, {@code rdf:Seq}.
             */
            ORDERED,

            /**
             * An unordered array, {@code rdf:Bag}.
             */
            UNORDERED,

            /**
             * An alternative array, {@code rdf:Alt}; with language qualifiers, a language
             * alternative.
             */
            ALTERNATIVE
        }
    }

    /**
     * A structure of named fields.
     *
     * @param fields the fields, in order
     * @param qualifiers the qualifiers of the structure itself, in order
     */
    record Struct(List<XmpProperty> fields, List<XmpProperty> qualifiers) implements XmpValue {
        /**
         * Copies the fields and qualifiers.
         *
         * @throws NullPointerException if a list, a field or a qualifier is {@code null}
         * @throws IllegalArgumentException if a qualifier is in the XML namespace
         */
        public Struct {
            fields = List.copyOf(fields);
            qualifiers = qualifiersOf(qualifiers);
        }

        /**
         * Constructs a structure without qualifiers.
         *
         * @param fields the fields, in order
         * @throws NullPointerException if the list or a field is {@code null}
         */
        public Struct(List<XmpProperty> fields) {
            this(fields, List.of());
        }

        @Override
        public Optional<String> asText() {
            return Optional.empty();
        }

        @Override
        public Struct withQualifiers(List<XmpProperty> qualifiers) {
            return new Struct(fields, qualifiers);
        }

        /**
         * Returns the value of a field.
         *
         * @param namespace the namespace of the field
         * @param name      the local name of the field
         * @return the value, or empty when absent
         */
        public Optional<XmpValue> field(String namespace, String name) {
            for (var field : fields) {
                if (field.namespace().equals(namespace) && field.name().equals(name)) {
                    return Optional.of(field.value());
                }
            }
            return Optional.empty();
        }
    }
}
