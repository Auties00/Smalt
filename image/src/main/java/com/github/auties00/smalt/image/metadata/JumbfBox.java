package com.github.auties00.smalt.image.metadata;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.limits.LimitChecks;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

/**
 * Holds a JPEG Universal Metadata Box Format (JUMBF) superbox, ISO/IEC 19566-5: a {@code jumb}
 * box whose first child, the description box {@code jumd}, gives its type, label, identifier,
 * signature and private box, followed by content boxes and nested superboxes.
 *
 * <p>C2PA Content Credentials are a JUMBF superbox ({@link C2paManifestStore}); other JPEG
 * systems (JPEG 360, JPEG Privacy and Security) use JUMBF too. {@link ImageMetadata#jumbf()}
 * returns the superboxes a file embeds.
 *
 * <p>Instances keep the bytes they were parsed from, which {@link #toByteArray()} returns.
 * Instances are immutable and thread-safe; the byte-array accessors return copies.
 */
public final class JumbfBox {
    /**
     * The type of a superbox.
     */
    static final String SUPERBOX = "jumb";

    /**
     * The type of the description box.
     */
    private static final String DESCRIPTION = "jumd";

    /**
     * The toggle bit of a requestable superbox.
     */
    private static final int REQUESTABLE = 0x01;

    /**
     * The toggle bit of a label.
     */
    private static final int LABEL = 0x02;

    /**
     * The toggle bit of an identifier.
     */
    private static final int ID = 0x04;

    /**
     * The toggle bit of a signature.
     */
    private static final int SIGNATURE = 0x08;

    /**
     * The toggle bit of a private box.
     */
    private static final int PRIVATE = 0x10;

    /**
     * The length of a signature, a SHA-256 hash.
     */
    private static final int SIGNATURE_LENGTH = 32;

    /**
     * The bytes of the whole superbox, header included.
     */
    private final byte[] bytes;

    /**
     * The type of the superbox.
     */
    private final UUID type;

    /**
     * The toggles of the description box.
     */
    private final int toggles;

    /**
     * The label, or {@code null}.
     */
    private final String label;

    /**
     * The identifier, or {@code -1}.
     */
    private final long id;

    /**
     * The signature, or {@code null}.
     */
    private final byte[] signature;

    /**
     * The private box of the description box, or {@code null}.
     */
    private final Content privateBox;

    /**
     * The child boxes after the description box, in order.
     */
    private final List<Object> children;

    /**
     * Creates an instance from its parsed parts.
     *
     * @param bytes the bytes of the superbox
     * @param type the content type UUID of the description box
     * @param toggles the toggles of the description box
     * @param label the label, or {@code null}
     * @param id the identifier, or {@code -1}
     * @param signature the signature, or {@code null}
     * @param privateBox the private box, or {@code null}
     * @param children the children: {@link JumbfBox} and {@link Content} instances
     */
    private JumbfBox(byte[] bytes, UUID type, int toggles, String label, long id, byte[] signature, Content privateBox,
                     List<Object> children) {
        this.bytes = bytes;
        this.type = type;
        this.toggles = toggles;
        this.label = label;
        this.id = id;
        this.signature = signature;
        this.privateBox = privateBox;
        this.children = List.copyOf(children);
    }

    /**
     * Parses a superbox.
     *
     * @param box the bytes of the {@code jumb} box, header included; the box must fill them
     * @return the superbox
     * @throws MediaException.Malformed if the bytes are not one well-formed JUMBF superbox
     * @throws MediaException.LimitExceeded if the superbox exceeds the {@linkplain MediaLimits#defaults() default
     * limits}
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static JumbfBox parse(byte[] box) throws MediaException {
        return parse(box, MediaLimits.DEFAULT);
    }

    /**
     * Parses a superbox under limits.
     *
     * @param box the bytes of the {@code jumb} box, header included; the box must fill them
     * @param limits the bounds of the superbox
     * @return the superbox
     * @throws MediaException.Malformed if the bytes are not one well-formed JUMBF superbox
     * @throws MediaException.LimitExceeded if superboxes nest deeper than {@link MediaLimits#maxDepth()}, or the
     * superbox holds more than {@link MediaLimits#maxEntries()} boxes in all
     * @throws MediaException if the content cannot be handled for another reason
     */
    public static JumbfBox parse(byte[] box, MediaLimits limits) throws MediaException {
        Objects.requireNonNull(limits, "limits");
        Objects.requireNonNull(box, "box");
        var bytes = box.clone();
        var header = header(bytes, 0, bytes.length);
        if (header.size() != bytes.length) {
            throw new MediaException.Malformed("JUMBF superbox of " + header.size() + " bytes in " + bytes.length + " bytes");
        }
        return parse(bytes, header, 1, new int[1], limits);
    }

    /**
     * Returns the length of the box that starts the data, as its header declares it.
     *
     * @param data the bytes
     * @param offset the index of the box header
     * @param end the end of the bytes the box may fill
     * @return the length of the box, header included
     * @throws MediaException.Malformed if the header is truncated or declares a length past {@code end}
     */
    static long length(byte[] data, int offset, int end) throws MediaException.Malformed {
        return header(data, offset, end).size();
    }

    /**
     * Returns the type of the box that starts the data.
     *
     * @param data the bytes
     * @param offset the index of the box header
     * @return the four-character type, or {@code null} when fewer than 8 bytes follow
     */
    static String type(byte[] data, int offset) {
        return data.length - offset < 8 ? null : new String(data, offset + 4, 4, StandardCharsets.ISO_8859_1);
    }

    /**
     * Parses a superbox at an offset.
     *
     * @param data the bytes
     * @param header the header of the superbox
     * @param depth the nesting depth, 1 for the outermost superbox
     * @param count the number of boxes parsed so far, updated
     * @param limits the bounds of the superbox
     * @return the superbox
     */
    private static JumbfBox parse(byte[] data, Header header, int depth, int[] count, MediaLimits limits)
            throws MediaException.Malformed, MediaException.LimitExceeded {
        LimitChecks.checkDepth(limits, depth, "JUMBF superboxes");
        if (!header.type().equals(SUPERBOX)) {
            throw new MediaException.Malformed("JUMBF superbox of type " + header.type());
        }
        var end = (int) (header.offset() + header.size());
        var at = header.offset() + header.length();
        if (end - at < 8) {
            throw new MediaException.Malformed("JUMBF superbox without a description box");
        }
        var description = header(data, at, end);
        if (!description.type().equals(DESCRIPTION)) {
            throw new MediaException.Malformed("JUMBF superbox starting with a " + description.type() + " box");
        }
        var p = description.offset() + description.length();
        var descriptionEnd = (int) (description.offset() + description.size());
        if (descriptionEnd - p < 17) {
            throw new MediaException.Malformed("JUMBF description box of " + description.size() + " bytes");
        }
        var type = new UUID(ByteArrays.i64be(data, p), ByteArrays.i64be(data, p + 8));
        var toggles = data[p + 16] & 0xFF;
        p += 17;
        String label = null;
        if ((toggles & LABEL) != 0) {
            var nul = p;
            while (nul < descriptionEnd && data[nul] != 0) {
                nul++;
            }
            if (nul == descriptionEnd) {
                throw new MediaException.Malformed("JUMBF label without its terminator");
            }
            label = utf8(data, p, nul - p);
            p = nul + 1;
        }
        var id = -1L;
        if ((toggles & ID) != 0) {
            if (descriptionEnd - p < 4) {
                throw new MediaException.Malformed("JUMBF description box ends inside its identifier");
            }
            id = ByteArrays.u32be(data, p);
            p += 4;
        }
        byte[] signature = null;
        if ((toggles & SIGNATURE) != 0) {
            if (descriptionEnd - p < SIGNATURE_LENGTH) {
                throw new MediaException.Malformed("JUMBF description box ends inside its signature");
            }
            signature = Arrays.copyOfRange(data, p, p + SIGNATURE_LENGTH);
            p += SIGNATURE_LENGTH;
        }
        Content privateBox = null;
        if ((toggles & PRIVATE) != 0 && descriptionEnd - p >= 8) {
            var inner = header(data, p, descriptionEnd);
            privateBox = content(data, inner);
        }
        var children = new ArrayList<>();
        at = descriptionEnd;
        while (at < end) {
            LimitChecks.checkEntries(limits, ++count[0], "boxes of a JUMBF superbox");
            var child = header(data, at, end);
            children.add(child.type().equals(SUPERBOX) ? parse(data, child, depth + 1, count, limits)
                    : content(data, child));
            at = (int) (child.offset() + child.size());
        }
        var bytes = header.offset() == 0 && header.size() == data.length ? data
                : Arrays.copyOfRange(data, header.offset(), end);
        return new JumbfBox(bytes, type, toggles, label, id, signature, privateBox, children);
    }

    /**
     * Reads a box header.
     *
     * @param data the bytes
     * @param offset the index of the header
     * @param end the end of the bytes the box may fill
     * @return the header
     * @throws MediaException.Malformed if the header is truncated or the box runs past {@code end}
     */
    private static Header header(byte[] data, int offset, int end) throws MediaException.Malformed {
        if (end - offset < 8) {
            throw new MediaException.Malformed("truncated JUMBF box header at offset " + offset);
        }
        var size = ByteArrays.u32be(data, offset);
        var type = new String(data, offset + 4, 4, StandardCharsets.ISO_8859_1);
        var length = 8;
        if (size == 1) {
            if (end - offset < 16) {
                throw new MediaException.Malformed("truncated JUMBF box header at offset " + offset);
            }
            size = ByteArrays.i64be(data, offset + 8);
            length = 16;
        } else if (size == 0) {
            size = end - offset;
        }
        if (size < length || size > end - offset) {
            throw new MediaException.Malformed("JUMBF " + type + " box of " + size + " bytes at offset " + offset
                    + " runs past its container");
        }
        return new Header(type, offset, size, length);
    }

    /**
     * Returns a content box.
     *
     * @param data the bytes
     * @param header the header of the box
     * @return the box
     */
    private static Content content(byte[] data, Header header) {
        var start = header.offset() + header.length();
        return new Content(header.type(), Arrays.copyOfRange(data, start, (int) (header.offset() + header.size())));
    }

    /**
     * Decodes UTF-8 text, replacing what is not valid UTF-8 by ISO-8859-1.
     *
     * @param data the bytes
     * @param offset the index of the text
     * @param length the length of the text
     * @return the text
     */
    private static String utf8(byte[] data, int offset, int length) {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data, offset, length)).toString();
        } catch (CharacterCodingException exception) {
            return new String(data, offset, length, StandardCharsets.ISO_8859_1);
        }
    }

    /**
     * {@return the type of the superbox, which tells what its content boxes hold; C2PA types end in
     * {@code -0011-0010-8000-00AA00389B71}}
     */
    public UUID type() {
        return type;
    }

    /**
     * {@return the label of the superbox, or empty when it has none}
     */
    public Optional<String> label() {
        return Optional.ofNullable(label);
    }

    /**
     * {@return whether the superbox may be requested by its label}
     */
    public boolean requestable() {
        return (toggles & REQUESTABLE) != 0;
    }

    /**
     * {@return the identifier of the superbox, or empty when it has none}
     */
    public OptionalLong id() {
        return id < 0 ? OptionalLong.empty() : OptionalLong.of(id);
    }

    /**
     * {@return a copy of the SHA-256 hash of the content boxes the description box records, or
     * empty when it records none}
     */
    public Optional<byte[]> signature() {
        return signature == null ? Optional.empty() : Optional.of(signature.clone());
    }

    /**
     * {@return the private box of the description box, such as the salt box of a C2PA assertion,
     * or empty when it has none}
     */
    public Optional<Content> privateBox() {
        return Optional.ofNullable(privateBox);
    }

    /**
     * {@return the nested superboxes, in file order; unmodifiable}
     */
    public List<JumbfBox> superboxes() {
        var result = new ArrayList<JumbfBox>();
        for (var child : children) {
            if (child instanceof JumbfBox box) {
                result.add(box);
            }
        }
        return List.copyOf(result);
    }

    /**
     * {@return the content boxes, the children that are not superboxes, in file order; unmodifiable}
     */
    public List<Content> contents() {
        var result = new ArrayList<Content>();
        for (var child : children) {
            if (child instanceof Content content) {
                result.add(content);
            }
        }
        return List.copyOf(result);
    }

    /**
     * Returns the first nested superbox with a label.
     *
     * @param label the label searched for
     * @return the superbox, or empty when none has the label
     */
    public Optional<JumbfBox> superbox(String label) {
        Objects.requireNonNull(label, "label");
        for (var child : children) {
            if (child instanceof JumbfBox box && label.equals(box.label)) {
                return Optional.of(box);
            }
        }
        return Optional.empty();
    }

    /**
     * {@return a copy of the bytes of the superbox, header included}
     */
    public byte[] toByteArray() {
        return bytes.clone();
    }

    /**
     * {@return the bytes of the superbox without copying them}
     */
    byte[] bytes() {
        return bytes;
    }

    /**
     * Compares the bytes of two superboxes.
     *
     * @param other the object to compare
     * @return {@code true} when {@code other} is a superbox of the same bytes
     */
    @Override
    public boolean equals(Object other) {
        return other instanceof JumbfBox that && Arrays.equals(bytes, that.bytes);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
        return "JumbfBox[type=" + type + ", label=" + label + ", children=" + children.size() + ", " + bytes.length
                + " bytes]";
    }

    /**
     * Holds a content box of a superbox: a box other than {@code jumb}, such as {@code json},
     * {@code cbor}, {@code uuid}, {@code bfdb} (embedded file description) or {@code bidb}
     * (binary data).
     *
     * <p>Instances are immutable and thread-safe; {@link #payload()} returns a copy.
     */
    public static final class Content {
        /**
         * The four-character box type.
         */
        private final String type;

        /**
         * The payload, after the box header.
         */
        private final byte[] payload;

        /**
         * Creates an instance.
         *
         * @param type the four-character box type
         * @param payload the box content after its header
         */
        private Content(String type, byte[] payload) {
            this.type = type;
            this.payload = payload;
        }

        /**
         * {@return the four-character box type}
         */
        public String type() {
            return type;
        }

        /**
         * {@return a copy of the payload, the bytes after the box header}
         */
        public byte[] payload() {
            return payload.clone();
        }

        /**
         * {@return the payload without copying it}
         */
        byte[] rawPayload() {
            return payload;
        }

        /**
         * Compares two content boxes.
         *
         * @param other the object to compare
         * @return {@code true} when {@code other} is a box of the same type and payload
         */
        @Override
        public boolean equals(Object other) {
            return other instanceof Content that && type.equals(that.type) && Arrays.equals(payload, that.payload);
        }

        @Override
        public int hashCode() {
            return type.hashCode() * 31 + Arrays.hashCode(payload);
        }

        @Override
        public String toString() {
            return "Content[type=" + type + ", " + payload.length + " bytes]";
        }
    }

    /**
     * Holds a box header.
     *
     * @param type the four-character type
     * @param offset the index of the header
     * @param size the length of the box, header included
     * @param length the length of the header
     */
    private record Header(String type, int offset, long size, int length) {
    }
}
