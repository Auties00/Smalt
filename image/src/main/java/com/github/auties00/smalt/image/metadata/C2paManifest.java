package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Holds one manifest of a {@link C2paManifestStore}: its claim, the claim signature and its
 * assertion store (C2PA Technical Specification 2.2, 11.1).
 *
 * <p>The claim and the CBOR assertions are decoded as {@code Map<String, Object>}: integers become
 * {@link Long} (or {@link java.math.BigInteger} when they do not fit), byte strings
 * {@code byte[]}, text {@link String}, arrays {@link List}, maps {@link Map} in encoded order,
 * tagged items their content, booleans {@link Boolean}, {@code null} and {@code undefined}
 * {@code null}, and floating-point numbers {@link Double}.
 *
 * <p>Instances are immutable and thread-safe.
 */
public final class C2paManifest {
    /**
     * The label of a claim of version 1.
     */
    private static final String CLAIM_V1 = "c2pa.claim";

    /**
     * The label of a claim of version 2.
     */
    private static final String CLAIM_V2 = "c2pa.claim.v2";

    /**
     * The label of the claim signature.
     */
    private static final String SIGNATURE = "c2pa.signature";

    /**
     * The label of the assertion store.
     */
    private static final String ASSERTIONS = "c2pa.assertions";

    /**
     * The superbox of the manifest.
     */
    private final JumbfBox box;

    /**
     * Creates an instance.
     *
     * @param box the superbox of the manifest
     */
    C2paManifest(JumbfBox box) {
        this.box = box;
    }

    /**
     * {@return the label of the manifest, its URN such as
     * {@code urn:c2pa:7a2109a1-b267-4bc2-8795-439b4ee86c32}; empty text when it has none}
     */
    public String label() {
        return box.label().orElse("");
    }

    /**
     * {@return whether the manifest is an update manifest ({@code c2um}) rather than a standard one
     * ({@code c2ma})}
     */
    public boolean isUpdate() {
        return box.type().equals(C2paManifestStore.UPDATE_MANIFEST);
    }

    /**
     * {@return the JUMBF superbox of the manifest}
     */
    public JumbfBox box() {
        return box;
    }

    /**
     * {@return the version of the claim: 1 for a {@code c2pa.claim} box, 2 for a
     * {@code c2pa.claim.v2} box, 0 when the manifest holds no claim}
     */
    public int claimVersion() {
        var claim = claimBox();
        if (claim == null) {
            return 0;
        }
        return CLAIM_V2.equals(claim.label().orElse(null)) ? 2 : 1;
    }

    /**
     * {@return a copy of the CBOR bytes of the claim, or empty when the manifest holds no claim}
     */
    public Optional<byte[]> claimBytes() {
        var claim = claimBox();
        return claim == null ? Optional.empty() : cbor(claim).map(JumbfBox.Content::payload);
    }

    /**
     * {@return the decoded claim, or empty when the manifest holds no claim or its CBOR is
     * malformed}
     */
    public Optional<Map<String, Object>> claim() {
        var claim = claimBox();
        return claim == null ? Optional.empty() : decodedMap(claim);
    }

    /**
     * {@return the title of the asset the claim records ({@code dc:title}), or empty}
     */
    public Optional<String> title() {
        return text("dc:title");
    }

    /**
     * {@return the media type of the asset a claim of version 1 records ({@code dc:format}), or
     * empty}
     */
    public Optional<String> format() {
        return text("dc:format");
    }

    /**
     * {@return the instance identifier of the asset the claim records ({@code instanceID}), or
     * empty}
     */
    public Optional<String> instanceId() {
        return text("instanceID");
    }

    /**
     * {@return the software that made the claim: the {@code claim_generator} text of a claim of
     * version 1, or the {@code name} of the first {@code claim_generator_info} entry, followed by a
     * space and its {@code version} when present; empty when the claim records neither}
     */
    public Optional<String> claimGenerator() {
        var claim = claim().orElse(Map.of());
        if (claim.get("claim_generator") instanceof String generator) {
            return Optional.of(generator);
        }
        var info = claim.get("claim_generator_info");
        if (info instanceof List<?> list && !list.isEmpty()) {
            info = list.getFirst();
        }
        if (info instanceof Map<?, ?> map && map.get("name") instanceof String name) {
            return Optional.of(map.get("version") instanceof String version ? name + " " + version : name);
        }
        return Optional.empty();
    }

    /**
     * {@return a copy of the claim signature, a {@code COSE_Sign1} structure, or empty when the
     * manifest holds none}
     */
    public Optional<byte[]> signature() {
        var signature = box.superbox(SIGNATURE).orElse(null);
        return signature == null ? Optional.empty() : cbor(signature).map(JumbfBox.Content::payload);
    }

    /**
     * {@return the assertion superboxes of the assertion store, in store order; unmodifiable}
     */
    public List<JumbfBox> assertions() {
        var store = box.superbox(ASSERTIONS).orElse(null);
        return store == null ? List.of() : store.superboxes();
    }

    /**
     * {@return the labels of the assertions, such as {@code c2pa.actions.v2} and
     * {@code c2pa.hash.data}, in store order; unmodifiable}
     */
    public List<String> assertionLabels() {
        var labels = new ArrayList<String>();
        for (var assertion : assertions()) {
            labels.add(assertion.label().orElse(""));
        }
        return List.copyOf(labels);
    }

    /**
     * Returns the assertion with a label.
     *
     * @param label the label of the assertion, such as {@code c2pa.actions}
     * @return the assertion's superbox, or empty when the assertion store holds none with that label
     */
    public Optional<JumbfBox> assertion(String label) {
        Objects.requireNonNull(label, "label");
        for (var assertion : assertions()) {
            if (label.equals(assertion.label().orElse(null))) {
                return Optional.of(assertion);
            }
        }
        return Optional.empty();
    }

    /**
     * Returns the decoded data of a CBOR assertion.
     *
     * @param label the label of the assertion
     * @return the decoded data, or empty when there is no such assertion, it is not a CBOR
     * assertion or its CBOR is malformed
     */
    public Optional<Object> assertionData(String label) {
        var assertion = assertion(label).orElse(null);
        if (assertion == null || !assertion.type().equals(C2paManifestStore.CBOR)) {
            return Optional.empty();
        }
        return cbor(assertion).flatMap(content -> decoded(content.rawPayload()));
    }

    /**
     * {@return the claim superbox, or {@code null}}
     */
    private JumbfBox claimBox() {
        for (var child : box.superboxes()) {
            if (child.type().equals(C2paManifestStore.CLAIM)) {
                return child;
            }
            var label = child.label().orElse("");
            if (label.equals(CLAIM_V1) || label.equals(CLAIM_V2)) {
                return child;
            }
        }
        return null;
    }

    /**
     * Returns a text field of the claim.
     *
     * @param key the name of the field in the claim's CBOR map
     * @return the text, or empty
     */
    private Optional<String> text(String key) {
        return claim().map(claim -> claim.get(key)).filter(String.class::isInstance).map(String.class::cast);
    }

    /**
     * Returns the first {@code cbor} content box of a superbox.
     *
     * @param superbox the superbox whose content boxes are searched
     * @return the content box, or empty
     */
    private static Optional<JumbfBox.Content> cbor(JumbfBox superbox) {
        for (var content : superbox.contents()) {
            if (content.type().equals("cbor")) {
                return Optional.of(content);
            }
        }
        return Optional.empty();
    }

    /**
     * Decodes the CBOR map of a superbox.
     *
     * @param superbox the superbox whose first {@code cbor} content box is decoded
     * @return the map, or empty when it has no CBOR map
     */
    @SuppressWarnings("unchecked")
    private static Optional<Map<String, Object>> decodedMap(JumbfBox superbox) {
        return cbor(superbox).flatMap(content -> decoded(content.rawPayload()))
                .filter(Map.class::isInstance).map(value -> (Map<String, Object>) value);
    }

    /**
     * Decodes CBOR data.
     *
     * @param data the bytes
     * @return the value, or empty when the data is malformed, nests deeper than the default limits allow or decodes to
     * {@code null}
     */
    private static Optional<Object> decoded(byte[] data) {
        try {
            return Optional.ofNullable(Cbor.decode(data, MediaLimits.DEFAULT));
        } catch (MediaException.Malformed | MediaException.LimitExceeded exception) {
            return Optional.empty();
        }
    }

    /**
     * Compares the bytes of two manifests.
     *
     * @param other the object to compare
     * @return {@code true} when {@code other} is a manifest of the same bytes
     */
    @Override
    public boolean equals(Object other) {
        return other instanceof C2paManifest that && box.equals(that.box);
    }

    @Override
    public int hashCode() {
        return box.hashCode();
    }

    @Override
    public String toString() {
        return "C2paManifest[label=" + label() + ", assertions=" + assertionLabels() + "]";
    }
}
