package com.github.auties00.smalt.image.gif;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.io.ByteArrays;
import com.github.auties00.smalt.internal.io.Input;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.io.SourceReader;
import com.github.auties00.smalt.internal.limits.LimitChecks;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * Parses the block structure of a GIF87a or GIF89a datastream.
 *
 * <p>{@link #readHeader()} reads the signature, the logical screen descriptor and the global
 * color table; each {@link #nextFrame(GifFrame, boolean)} then reads blocks up to and including
 * the next image. Damaged files are read as far as they go:
 * <ul>
 *   <li>the datastream ends at the trailer, at the end of the input (a missing trailer is
 *       fine), or at any byte that introduces no known block;</li>
 *   <li>an input that ends inside an image's data sub-blocks yields that image with the data
 *       read so far, flagged {@link GifFrame#truncated}, and then ends; one that ends earlier in
 *       an image, or inside an extension, just ends;</li>
 *   <li>comment and unknown application extensions are skipped, and so are plain text extensions
 *       unless {@link #collectPlainTexts(List)} asks for them; a graphic control extension applies
 *       to the next image (the last one wins when several precede it, and a plain text extension
 *       between them does not take it, as giflib and ffmpeg read it); the
 *       loop count comes from the first {@code NETSCAPE2.0} or {@code ANIMEXTS1.0}
 *       extension;</li>
 *   <li>the ICC profile is the data of the first {@code ICCRGBG1} {@code 012} application
 *       extension before the first image, and the XMP packet the content of the first
 *       {@code XMP DataXMP} application extension before the first image, cut after its
 *       closing {@code xpacket} instruction, or before the magic trailer when the packet has no
 *       {@code xpacket} wrapper; an extension the input ends inside of is left out.</li>
 * </ul>
 */
final class GifReader<X extends Exception, Y extends Exception> {
    /**
     * The GIF block introducer of an image descriptor.
     */
    private static final int IMAGE = 0x2C;

    /**
     * The GIF block introducer of an extension.
     */
    private static final int EXTENSION = 0x21;

    /**
     * The label of the graphic control extension.
     */
    private static final int GRAPHIC_CONTROL = 0xF9;

    /**
     * The label of the plain text extension.
     */
    private static final int PLAIN_TEXT = 0x01;

    /**
     * The size of the header block of a plain text extension.
     */
    private static final int PLAIN_TEXT_HEADER = 12;

    /**
     * The label of the application extension.
     */
    private static final int APPLICATION = 0xFF;

    /**
     * The application identifier and authentication code of the ICC profile extension.
     */
    private static final String ICC_IDENTIFIER = "ICCRGBG1012";

    /**
     * The application identifier and authentication code of the XMP extension.
     */
    private static final String XMP_IDENTIFIER = "XMP DataXMP";

    /**
     * The opening of the processing instruction that closes an XMP packet.
     */
    private static final byte[] XMP_END = "<?xpacket end".getBytes(StandardCharsets.US_ASCII);

    /**
     * The length of the XMP magic trailer as it appears in an extension's content: {@code 0x01}
     * and the bytes {@code 0xFF} down to {@code 0x00}.
     */
    private static final int XMP_MAGIC_TRAILER = 257;

    /**
     * Classifies the application extensions by what is kept of their content.
     */
    private enum Application {
        /**
         * An extension whose data is skipped.
         */
        OTHER,

        /**
         * The {@code NETSCAPE2.0} or {@code ANIMEXTS1.0} looping extension.
         */
        LOOP,

        /**
         * The ICC profile extension.
         */
        ICC,

        /**
         * The XMP extension, whose sub-block length bytes are part of the packet.
         */
        XMP
    }

    /**
     * The buffered cursor over the input.
     */
    private final SourceReader<X, Y> in;

    /**
     * The limits bounding the frame data buffer.
     */
    private final MediaLimits limits;

    /**
     * Scratch space for fixed-size fields and sub-blocks.
     */
    private final byte[] scratch;

    /**
     * Where the reader is in the blocks of the file.
     */
    private Place place = new Place();

    /**
     * The global color table as packed little-endian RGBA pixels.
     */
    private final int[] globalColors;

    /**
     * The number of global color table entries, {@code 0} when there is none.
     */
    private int globalCount;

    /**
     * The logical screen width.
     */
    private int screenWidth;

    /**
     * The logical screen height.
     */
    private int screenHeight;

    /**
     * The pixel aspect ratio byte of the logical screen descriptor.
     */
    private int aspectRatio;

    /**
     * The list the plain text extensions are added to, or {@code null} to skip them.
     */
    private List<GifPlainText> plainTexts;

    /**
     * The loop count of the first looping application extension, or {@code -1}.
     */
    private int loopCount;

    /**
     * The ICC profile, or {@code null}.
     */
    private byte[] iccProfile;

    /**
     * The XMP packet, or {@code null}.
     */
    private byte[] xmp;

    /**
     * Constructs a reader positioned at the start of the datastream.
     *
     * @param input the encoded input, read from its start
     * @param limits the limits bounding frame data buffers
     */
    GifReader(Input<X, Y, ?> input, MediaLimits limits) {
        this.in = new SourceReader<>(input);
        this.limits = limits;
        this.scratch = new byte[768];
        this.globalColors = new int[256];
        this.loopCount = -1;
        place.pendingTransparent = -1;
    }

    /**
     * Returns the input, whose position is part of the place of this reader.
     *
     * @return the reader of the input
     */
    SourceReader<X, Y> in() {
        return in;
    }

    /**
     * Makes a caller keep the place of this reader from now on, so that it can save it and put it back between two
     * images.
     *
     * @param target the object to keep the place in, which takes over the present one
     */
    void placeIn(Place target) {
        target.copyFrom(place);
        place = target;
    }

    /**
     * Returns the logical screen width.
     *
     * @return the width as stored, possibly zero
     */
    int screenWidth() {
        return screenWidth;
    }

    /**
     * Returns the logical screen height.
     *
     * @return the height as stored, possibly zero
     */
    int screenHeight() {
        return screenHeight;
    }

    /**
     * Returns the pixel aspect ratio byte of the logical screen descriptor.
     *
     * @return {@code N}, the ratio of a pixel's width to its height being {@code (N + 15) / 64}, or
     * 0 when the datastream gives none
     */
    int aspectRatio() {
        return aspectRatio;
    }

    /**
     * Makes the reader add the plain text extensions it meets to a list, in datastream order.
     *
     * @param target the list
     */
    void collectPlainTexts(List<GifPlainText> target) {
        plainTexts = target;
    }

    /**
     * Returns the loop count read so far.
     *
     * @return the count stored by the first looping application extension, or {@code -1} when
     * none has been read
     */
    int loopCount() {
        return loopCount;
    }

    /**
     * Returns the ICC profile read so far.
     *
     * @return the profile bytes, or {@code null} when no profile extension precedes the images
     * read
     */
    byte[] iccProfile() {
        return iccProfile;
    }

    /**
     * Returns the XMP packet read so far.
     *
     * @return the packet bytes, UTF-8 XML, or {@code null} when no XMP extension precedes the
     * images read
     */
    byte[] xmp() {
        return xmp;
    }

    /**
     * Reads the signature, the logical screen descriptor and the global color table.
     *
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the signature is wrong or the header is truncated
     * @throws Y if the thread is interrupted while it waits for the input
     */
    void readHeader() throws X, MediaException.Malformed, Y {
        if (!read(scratch, 13)) {
            throw new MediaException.Malformed("input is too short to be a GIF datastream");
        }
        if (scratch[0] != 'G' || scratch[1] != 'I' || scratch[2] != 'F' || scratch[3] != '8'
                || (scratch[4] != '7' && scratch[4] != '9') || scratch[5] != 'a') {
            throw new MediaException.Malformed("missing GIF signature");
        }
        screenWidth = ByteArrays.u16le(scratch, 6);
        screenHeight = ByteArrays.u16le(scratch, 8);
        aspectRatio = scratch[12] & 0xFF;
        var packed = scratch[10] & 0xFF;
        if ((packed & 0x80) != 0) {
            globalCount = 2 << (packed & 7);
            if (!readColors(globalColors, globalCount)) {
                throw new MediaException.Malformed("GIF global color table is truncated");
            }
        }
    }

    /**
     * Reads blocks up to and including the next image.
     *
     * @param frame the frame to fill
     * @param withData whether the data sub-blocks are stored; when {@code false} they are skipped
     * @return {@code true} when an image was read, {@code false} at the end of the datastream
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.LimitExceeded if the image data exceeds the allocation limit
     * @throws Y if the thread is interrupted while it waits for the input
     */
    boolean nextFrame(GifFrame frame, boolean withData)
            throws X, MediaException.Malformed, MediaException.LimitExceeded, Y {
        while (!place.ended) {
            var introducer = read();
            switch (introducer) {
                case IMAGE -> {
                    if (readImage(frame, withData)) {
                        return true;
                    }
                    place.ended = true;
                }
                case EXTENSION -> {
                    if (!readExtension()) {
                        place.ended = true;
                    }
                }
                default -> place.ended = true;
            }
        }
        return false;
    }

    /**
     * Reads an image descriptor, its local color table and its data.
     *
     * @param frame the frame to fill
     * @param withData whether the data sub-blocks are stored
     * @return {@code false} when the input ends before the image data starts
     */
    private boolean readImage(GifFrame frame, boolean withData)
            throws X, MediaException.Malformed, MediaException.LimitExceeded, Y {
        place.imageRead = true;
        place.imageCount++;
        if (!read(scratch, 9)) {
            return false;
        }
        frame.left = ByteArrays.u16le(scratch, 0);
        frame.top = ByteArrays.u16le(scratch, 2);
        frame.width = ByteArrays.u16le(scratch, 4);
        frame.height = ByteArrays.u16le(scratch, 6);
        var packed = scratch[8] & 0xFF;
        frame.interlaced = (packed & 0x40) != 0;
        if ((packed & 0x80) != 0) {
            frame.colorCount = 2 << (packed & 7);
            if (!readColors(frame.colors, frame.colorCount)) {
                return false;
            }
        } else {
            frame.colorCount = globalCount;
            System.arraycopy(globalColors, 0, frame.colors, 0, globalCount);
        }
        frame.transparentIndex = place.controlPending ? place.pendingTransparent : -1;
        frame.disposal = place.controlPending ? place.pendingDisposal : GifFrame.DISPOSE_NONE;
        frame.delay = place.controlPending ? place.pendingDelay : 0;
        place.controlPending = false;
        var codeSize = read();
        if (codeSize < 0) {
            return false;
        }
        frame.minimumCodeSize = codeSize;
        frame.dataLength = 0;
        frame.truncated = false;
        while (true) {
            var size = read();
            if (size < 0) {
                frame.truncated = true;
                place.ended = true;
                return true;
            }
            if (size == 0) {
                return true;
            }
            if (withData) {
                ensureData(frame, size);
            }
            var target = withData ? frame.data : scratch;
            var offset = withData ? frame.dataLength : 0;
            var got = readUpTo(target, offset, size);
            if (withData) {
                frame.dataLength += got;
            }
            if (got < size) {
                frame.truncated = true;
                place.ended = true;
                return true;
            }
        }
    }

    /**
     * Grows the data buffer of a frame to hold {@code extra} more bytes.
     *
     * @param frame the frame whose compressed data grows
     * @param extra the number of bytes about to be appended
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.LimitExceeded if the buffer would exceed the allocation limit
     */
    private void ensureData(GifFrame frame, int extra) throws MediaException.Malformed, MediaException.LimitExceeded {
        var needed = (long) frame.dataLength + extra;
        if (needed > frame.data.length) {
            var capacity = Math.max(needed, frame.data.length * 2L);
            LimitChecks.checkAllocation(limits, capacity);
            frame.data = Arrays.copyOf(frame.data, (int) capacity);
        }
    }

    /**
     * Reads an extension block.
     *
     * @return {@code false} when the input ends inside the extension
     */
    private boolean readExtension() throws X, MediaException.Malformed, MediaException.LimitExceeded, Y {
        var label = read();
        if (label < 0) {
            return false;
        }
        if (label == GRAPHIC_CONTROL) {
            var size = read();
            if (size < 0 || !read(scratch, size)) {
                return false;
            }
            if (size >= 4) {
                var packed = scratch[0] & 0xFF;
                place.controlPending = true;
                place.pendingTransparent = (packed & 1) != 0 ? scratch[3] & 0xFF : -1;
                place.pendingDelay = ByteArrays.u16le(scratch, 1);
                place.pendingDisposal = switch ((packed >>> 2) & 7) {
                    case 2 -> GifFrame.DISPOSE_BACKGROUND;
                    case 3, 4 -> GifFrame.DISPOSE_PREVIOUS;
                    default -> GifFrame.DISPOSE_NONE;
                };
            }
            return size == 0 || skipSubBlocks();
        }
        if (label == PLAIN_TEXT && plainTexts != null) {
            return readPlainText();
        }
        if (label == APPLICATION) {
            var size = read();
            if (size < 0 || !read(scratch, size)) {
                return false;
            }
            if (size == 0) {
                return true;
            }
            var kind = application(size);
            var content = kind == Application.ICC || kind == Application.XMP ? new ByteArrayOutputStream() : null;
            while (true) {
                var block = read();
                if (block < 0 || !read(scratch, block)) {
                    return false;
                }
                if (block == 0) {
                    if (kind == Application.ICC) {
                        iccProfile = content.toByteArray();
                    } else if (kind == Application.XMP) {
                        xmp = packet(content.toByteArray());
                    }
                    return true;
                }
                if (kind == Application.LOOP && block >= 3 && scratch[0] == 1 && loopCount < 0) {
                    loopCount = ByteArrays.u16le(scratch, 1);
                } else if (content != null) {
                    LimitChecks.checkAllocation(limits, content.size() + 1L + block);
                    if (kind == Application.XMP) {
                        content.write(block);
                    }
                    content.write(scratch, 0, block);
                }
            }
        }
        return skipSubBlocks();
    }

    /**
     * Reads a plain text extension after its label and adds it to {@link #plainTexts}; one whose
     * header block is not 12 bytes long is skipped.
     *
     * @return {@code false} when the input ends inside the extension, which is then not added
     * @throws X if reading the input fails
     * @throws MediaException.Malformed if the input is corrupt
     * @throws MediaException.LimitExceeded if the text exceeds the allocation limit
     * @throws Y if the thread is interrupted while it waits for the input
     */
    private boolean readPlainText() throws X, MediaException.Malformed, MediaException.LimitExceeded, Y {
        var size = read();
        if (size < 0 || !read(scratch, size)) {
            return false;
        }
        if (size != PLAIN_TEXT_HEADER) {
            return size == 0 || skipSubBlocks();
        }
        var left = ByteArrays.u16le(scratch, 0);
        var top = ByteArrays.u16le(scratch, 2);
        var gridWidth = ByteArrays.u16le(scratch, 4);
        var gridHeight = ByteArrays.u16le(scratch, 6);
        var cellWidth = scratch[8] & 0xFF;
        var cellHeight = scratch[9] & 0xFF;
        var foreground = scratch[10] & 0xFF;
        var background = scratch[11] & 0xFF;
        var text = new ByteArrayOutputStream();
        while (true) {
            var block = read();
            if (block < 0 || !read(scratch, block)) {
                return false;
            }
            if (block == 0) {
                break;
            }
            LimitChecks.checkAllocation(limits, text.size() + (long) block);
            text.write(scratch, 0, block);
        }
        plainTexts.add(new GifPlainText(place.imageCount, left, top, gridWidth, gridHeight, cellWidth, cellHeight,
                foreground, background, text.toString(StandardCharsets.ISO_8859_1)));
        return true;
    }

    /**
     * Classifies the application extension whose identifier block is in the scratch bytes.
     *
     * @param size the size of the identifier block
     * @return what is kept of the extension: only the first ICC and XMP extensions before the
     * first image are
     */
    private Application application(int size) {
        if (size != 11) {
            return Application.OTHER;
        }
        if (identifier("NETSCAPE2.0") || identifier("ANIMEXTS1.0")) {
            return Application.LOOP;
        }
        if (!place.imageRead && iccProfile == null && identifier(ICC_IDENTIFIER)) {
            return Application.ICC;
        }
        if (!place.imageRead && xmp == null && identifier(XMP_IDENTIFIER)) {
            return Application.XMP;
        }
        return Application.OTHER;
    }

    /**
     * Cuts the content of an XMP extension after the packet's closing processing instruction,
     * dropping the trailer that follows it.
     *
     * <p>A packet without the {@code xpacket} wrapper, which XMP allows, has no closing
     * instruction: its content is cut before the magic trailer of XMP Part 3 instead, the bytes
     * {@code 0x01, 0xFF, 0xFE, ..., 0x00} that end every XMP extension (the block terminator that
     * follows them is not part of the content).
     *
     * @param content the extension content, sub-block length bytes included
     * @return the packet, or {@code content} when it has neither a closing instruction nor a
     * magic trailer
     */
    private static byte[] packet(byte[] content) {
        for (var i = content.length - XMP_END.length; i >= 0; i--) {
            if (Arrays.equals(content, i, i + XMP_END.length, XMP_END, 0, XMP_END.length)) {
                for (var j = i + XMP_END.length; j + 1 < content.length; j++) {
                    if (content[j] == '?' && content[j + 1] == '>') {
                        return Arrays.copyOf(content, j + 2);
                    }
                }
                return withoutMagicTrailer(content);
            }
        }
        return withoutMagicTrailer(content);
    }

    /**
     * Drops the XMP Part 3 magic trailer, {@code 0x01} followed by the 256 bytes {@code 0xFF} down
     * to {@code 0x00}, from the end of an XMP extension's content.
     *
     * @param content the extension content, sub-block length bytes included
     * @return the content before the trailer, or {@code content} when it does not end with one
     */
    private static byte[] withoutMagicTrailer(byte[] content) {
        var start = content.length - XMP_MAGIC_TRAILER;
        if (start < 0 || content[start] != 1) {
            return content;
        }
        for (var k = 0; k < 256; k++) {
            if ((content[start + 1 + k] & 0xFF) != 0xFF - k) {
                return content;
            }
        }
        return Arrays.copyOf(content, start);
    }

    /**
     * Returns whether the first 11 scratch bytes spell an application identifier.
     *
     * @param identifier the identifier and authentication code
     * @return whether they match
     */
    private boolean identifier(String identifier) {
        for (var i = 0; i < 11; i++) {
            if (scratch[i] != identifier.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Skips data sub-blocks up to and including the terminator.
     *
     * @return {@code false} when the input ends first
     */
    private boolean skipSubBlocks() throws X, MediaException.Malformed, Y {
        while (true) {
            var size = read();
            if (size < 0) {
                return false;
            }
            if (size == 0) {
                return true;
            }
            if (readUpTo(scratch, 0, size) < size) {
                return false;
            }
        }
    }

    /**
     * Reads a color table.
     *
     * @param colors the destination, packed little-endian RGBA with alpha 255
     * @param count the number of entries
     * @return {@code false} when the input ends first
     */
    private boolean readColors(int[] colors, int count) throws X, MediaException.Malformed, Y {
        if (!read(scratch, count * 3)) {
            return false;
        }
        for (var i = 0; i < count; i++) {
            colors[i] = (scratch[i * 3] & 0xFF) | (scratch[i * 3 + 1] & 0xFF) << 8 | (scratch[i * 3 + 2] & 0xFF) << 16
                    | 0xFF00_0000;
        }
        return true;
    }

    /**
     * Reads one byte.
     *
     * @return the byte, or {@code -1} at the end of the input
     */
    private int read() throws X, MediaException.Malformed, Y {
        return in.atEnd() ? -1 : in.u8();
    }

    /**
     * Reads exactly {@code length} bytes into the start of a buffer.
     *
     * @param target the destination
     * @param length the number of bytes
     * @return {@code false} when the input ends first
     */
    private boolean read(byte[] target, int length) throws X, MediaException.Malformed, Y {
        return readUpTo(target, 0, length) == length;
    }

    /**
     * Reads up to {@code length} bytes, stopping early only at the end of the input.
     *
     * @param target the destination
     * @param offset the index of the first byte written
     * @param length the number of bytes wanted
     * @return the number of bytes read
     */
    private int readUpTo(byte[] target, int offset, int length) throws X, MediaException.Malformed, Y {
        var available = in.remaining();
        if (available >= length && available != Long.MAX_VALUE) {
            in.readFully(target, offset, length);
            return length;
        }
        var count = 0;
        while (count < length && !in.atEnd()) {
            target[offset + count++] = (byte) in.u8();
        }
        return count;
    }

    /**
     * What moves while the images are read.
     */
    static final class Place implements ReaderState<Place> {
        /**
         * The number of images read.
         */
        private int imageCount;

        /**
         * Whether a graphic control extension is waiting for its image.
         */
        private boolean controlPending;

        /**
         * The transparent index of the pending graphic control, or {@code -1}.
         */
        private int pendingTransparent;

        /**
         * The disposal method of the pending graphic control.
         */
        private int pendingDisposal;

        /**
         * The delay of the pending graphic control.
         */
        private int pendingDelay;

        /**
         * Whether the datastream has ended.
         */
        private boolean ended;

        /**
         * Whether an image has been read, after which ICC and XMP extensions are skipped.
         */
        private boolean imageRead;

        @Override
        public void copyFrom(Place from) {
            imageCount = from.imageCount;
            controlPending = from.controlPending;
            pendingTransparent = from.pendingTransparent;
            pendingDisposal = from.pendingDisposal;
            pendingDelay = from.pendingDelay;
            ended = from.ended;
            imageRead = from.imageRead;
        }
    }
}
