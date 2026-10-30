package com.github.auties00.smalt.container.packaging;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Describes a DASH preselection (ISO/IEC 23009-1 clause 5.3.11): a set of audio renditions a player decodes and
 * presents together as one experience, such as the main mix of a next-generation audio program with a dialogue or
 * commentary component delivered beside it. The manifest lists it as a {@code Preselection} element of every period,
 * naming the adaptation sets of its components; the first component is the main one, whose codec the preselection
 * declares.
 *
 * <p>Instances are immutable and thread-safe.
 */
public final class Preselection {
    private final String id;
    private final List<String> components;
    private final String language;
    private final String label;

    private Preselection(String id, List<String> components, String language, String label) {
        this.id = id;
        this.components = components;
        this.language = language;
        this.label = label;
    }

    /**
     * Returns a preselection.
     *
     * @param id the identifier of the preselection, unique in the presentation, not empty and without white space
     * @param components the names of its renditions, the main one first: audio renditions, or variants whose audio
     * the presentation writes as a stream of its own; at least one, each once
     * @return the preselection, without a language or a label
     * @throws IllegalArgumentException if the identifier is empty or holds white space, or the components are empty or
     * repeat a name
     */
    public static Preselection of(String id, List<String> components) {
        Objects.requireNonNull(id, "id");
        if (id.isEmpty() || id.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("a preselection identifier must be a word: \"" + id + "\"");
        }
        var copy = List.copyOf(components);
        if (copy.isEmpty()) {
            throw new IllegalArgumentException("preselection " + id + " has no component");
        }
        if (copy.stream().distinct().count() != copy.size()) {
            throw new IllegalArgumentException("preselection " + id + " names a rendition twice");
        }
        return new Preselection(id, copy, null, null);
    }

    /**
     * Returns this preselection with a language.
     *
     * @param language the RFC 5646 language tag of the experience, as the manifest declares it in {@code lang}
     * @return the preselection
     * @throws IllegalArgumentException if the tag is empty
     */
    public Preselection withLanguage(String language) {
        Objects.requireNonNull(language, "language");
        if (language.isBlank()) {
            throw new IllegalArgumentException("an empty preselection language");
        }
        return new Preselection(id, components, language, label);
    }

    /**
     * Returns this preselection with a label.
     *
     * @param label the name players show, as the manifest declares it in a {@code Label} element
     * @return the preselection
     * @throws IllegalArgumentException if the label is empty
     */
    public Preselection withLabel(String label) {
        Objects.requireNonNull(label, "label");
        if (label.isBlank()) {
            throw new IllegalArgumentException("an empty preselection label");
        }
        return new Preselection(id, components, language, label);
    }

    /**
     * {@return the identifier of the preselection}
     */
    public String id() {
        return id;
    }

    /**
     * {@return the names of the renditions of the preselection, the main one first}
     */
    public List<String> components() {
        return components;
    }

    /**
     * {@return the language tag of the experience, or empty for none}
     */
    public Optional<String> language() {
        return Optional.ofNullable(language);
    }

    /**
     * {@return the name players show, or empty for none}
     */
    public Optional<String> label() {
        return Optional.ofNullable(label);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Preselection that && id.equals(that.id) && components.equals(that.components)
                && Objects.equals(language, that.language) && Objects.equals(label, that.label);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, components, language, label);
    }

    @Override
    public String toString() {
        return "Preselection[id=" + id + ", components=" + components + (language == null ? "" : ", language="
                + language) + (label == null ? "" : ", label=" + label) + "]";
    }
}
