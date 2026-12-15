package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Holds a C2PA Manifest Store, the Content Credentials of an asset: the JUMBF superbox of type
 * {@code c2pa} (C2PA Technical Specification 2.2, 11.1.4.2) that holds the C2PA manifests, each a
 * claim, its signature and the assertions it binds.
 *
 * <p>{@link ImageMetadata#c2pa()} reads the store a file embeds, and
 * {@link ImageMetadataEdit.Builder#c2pa(C2paManifestStore)} writes one. The store is read and
 * written as stored: the claims are decoded ({@link C2paManifest#claim()}) but their signatures and
 * hash bindings are not validated, which needs the asset bytes the signer hashed and the trust
 * lists of the validator.
 *
 * <p>Instances are immutable and thread-safe.
 */
public final class C2paManifestStore {
    /**
     * The JUMBF type of a manifest store, {@code c2pa}.
     */
    public static final UUID TYPE = c2pa(0x63327061);

    /**
     * The JUMBF type of a standard manifest, {@code c2ma}.
     */
    static final UUID STANDARD_MANIFEST = c2pa(0x63326D61);

    /**
     * The JUMBF type of an update manifest, {@code c2um}.
     */
    static final UUID UPDATE_MANIFEST = c2pa(0x6332756D);

    /**
     * The JUMBF type of an assertion store, {@code c2as}.
     */
    static final UUID ASSERTION_STORE = c2pa(0x63326173);

    /**
     * The JUMBF type of a claim, {@code c2cl}.
     */
    static final UUID CLAIM = c2pa(0x6332636C);

    /**
     * The JUMBF type of a claim signature, {@code c2cs}.
     */
    static final UUID SIGNATURE = c2pa(0x63326373);

    /**
     * The JUMBF type of a CBOR content box, {@code cbor}.
     */
    static final UUID CBOR = c2pa(0x63626F72);

    /**
     * The label of a manifest store.
     */
    static final String LABEL = "c2pa";

    /**
     * The superbox.
     */
    private final JumbfBox box;

    /**
     * The manifests, in store order.
     */
    private final List<C2paManifest> manifests;

    /**
     * Creates an instance.
     *
     * @param box the superbox, of type {@link #TYPE}
     */
    private C2paManifestStore(JumbfBox box) {
        this.box = box;
        var list = new ArrayList<C2paManifest>();
        for (var child : box.superboxes()) {
            if (child.type().equals(STANDARD_MANIFEST) || child.type().equals(UPDATE_MANIFEST)) {
                list.add(new C2paManifest(child));
            }
        }
        this.manifests = List.copyOf(list);
    }

    /**
     * Parses a manifest store.
     *
     * @param jumbf the bytes of the store's {@code jumb} superbox, header included, as a
     * {@code .c2pa} sidecar file holds them
     * @return the store
     * @throws MediaException.Malformed if the bytes are not a JUMBF superbox of type
     * {@link #TYPE}
     * @throws MediaException.LimitExceeded if the superbox exceeds the {@linkplain MediaLimits#defaults() default
     * limits}
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static C2paManifestStore parse(byte[] jumbf) throws MediaException {
        return parse(jumbf, MediaLimits.DEFAULT);
    }

    /**
     * Parses a manifest store under limits.
     *
     * @param jumbf the bytes of the store's {@code jumb} superbox, header included, as a
     * {@code .c2pa} sidecar file holds them
     * @param limits the bounds of the superbox
     * @return the store
     * @throws MediaException.Malformed if the bytes are not a JUMBF superbox of type
     * {@link #TYPE}
     * @throws MediaException.LimitExceeded if superboxes nest deeper than {@link MediaLimits#maxDepth()}, or the
     * superbox holds more than {@link MediaLimits#maxEntries()} boxes in all
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static C2paManifestStore parse(byte[] jumbf, MediaLimits limits) throws MediaException {
        return of(JumbfBox.parse(jumbf, limits));
    }

    /**
     * Returns the manifest store a JUMBF superbox holds.
     *
     * @param box the superbox
     * @return the store
     * @throws MediaException.Malformed if the superbox is not of type {@link #TYPE}
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static C2paManifestStore of(JumbfBox box) throws MediaException {
        Objects.requireNonNull(box, "box");
        if (!box.type().equals(TYPE)) {
            throw new MediaException.Malformed("JUMBF superbox of type " + box.type() + " is not a C2PA manifest store");
        }
        return new C2paManifestStore(box);
    }

    /**
     * Builds a C2PA type, a four-character code followed by {@code -0011-0010-8000-00AA00389B71}.
     *
     * @param code the four-character code
     * @return the type
     */
    static UUID c2pa(int code) {
        return new UUID((long) code << 32 | 0x0011_0010L, 0x8000_00AA_0038_9B71L);
    }

    /**
     * {@return the JUMBF superbox of the store}
     */
    public JumbfBox box() {
        return box;
    }

    /**
     * {@return the manifests of the store, standard and update manifests, in store order;
     * unmodifiable}
     */
    public List<C2paManifest> manifests() {
        return manifests;
    }

    /**
     * {@return the active manifest, the last one of the store, which describes the asset as it is;
     * empty when the store holds none}
     */
    public Optional<C2paManifest> activeManifest() {
        return manifests.isEmpty() ? Optional.empty() : Optional.of(manifests.getLast());
    }

    /**
     * Returns the manifest with a label.
     *
     * @param label the label, such as {@code urn:c2pa:7a2109a1-b267-4bc2-8795-439b4ee86c32}
     * @return the manifest, or empty when the store holds none with that label
     */
    public Optional<C2paManifest> manifest(String label) {
        Objects.requireNonNull(label, "label");
        for (var manifest : manifests) {
            if (manifest.label().equals(label)) {
                return Optional.of(manifest);
            }
        }
        return Optional.empty();
    }

    /**
     * {@return a copy of the bytes of the store's superbox, header included}
     */
    public byte[] toByteArray() {
        return box.toByteArray();
    }

    /**
     * {@return the bytes of the store's superbox without copying them}
     */
    byte[] bytes() {
        return box.bytes();
    }

    /**
     * Compares the bytes of two stores.
     *
     * @param other the object to compare
     * @return {@code true} when {@code other} is a store of the same bytes
     */
    @Override
    public boolean equals(Object other) {
        return other instanceof C2paManifestStore that && box.equals(that.box);
    }

    @Override
    public int hashCode() {
        return box.hashCode();
    }

    @Override
    public String toString() {
        return "C2paManifestStore[manifests=" + manifests.stream().map(C2paManifest::label).toList() + ", "
                + box.bytes().length + " bytes]";
    }
}
