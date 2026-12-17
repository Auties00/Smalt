package com.github.auties00.smalt.io;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Objects;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import java.util.zip.ZipException;

/**
 * Decodes a response body compressed with {@code gzip} (RFC 1952) or {@code deflate} (the zlib format of RFC 1950).
 *
 * <p>Unlike {@link java.util.zip.GZIPInputStream}, it goes on after a read of the body that threw, such as one an
 * interrupt ended, wherever in a member that was: nothing is taken from {@link #input} before all of a header or
 * trailer is there. Creating it reads nothing. Members may follow each other; bytes after the last one that start no
 * member are ignored.
 */
final class InflatedBody extends InputStream {
    private static final int INPUT_SIZE = 8192;

    private static final int MAX_HEADER = 1 << 20;

    private static final int FLAG_HEADER_CRC = 2;

    private static final int FLAG_EXTRA = 4;

    private static final int FLAG_NAME = 8;

    private static final int FLAG_COMMENT = 16;

    private enum Stage {
        HEADER, DATA, TRAILER, END
    }

    private final InputStream body;

    private final boolean gzip;

    private final Inflater inflater;

    private final CRC32 crc;

    private Stage stage;

    private boolean inLaterMember;

    private byte[] input;

    private int from;

    private int to;

    /**
     * Constructs the decoder.
     *
     * @param body the compressed body, closed by {@link #close()}
     * @param gzip whether the body is in the gzip format, not the zlib one
     */
    InflatedBody(InputStream body, boolean gzip) {
        this.body = Objects.requireNonNull(body, "body");
        this.gzip = gzip;
        this.inflater = new Inflater(gzip);
        this.crc = new CRC32();
        this.stage = gzip ? Stage.HEADER : Stage.DATA;
        this.input = new byte[INPUT_SIZE];
    }

    @Override
    public int read() throws IOException {
        var single = new byte[1];
        return read(single, 0, 1) < 0 ? -1 : single[0] & 0xFF;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, buffer.length);
        if (length == 0) {
            return 0;
        }
        while (true) {
            switch (stage) {
                case HEADER -> {
                    if (header()) {
                        inflater.reset();
                        crc.reset();
                        stage = Stage.DATA;
                    } else {
                        stage = Stage.END;
                    }
                }
                case DATA -> {
                    var count = inflate(buffer, offset, length);
                    if (count > 0) {
                        return count;
                    }
                }
                case TRAILER -> {
                    require(8);
                    if (int32(from) != (int) crc.getValue() || int32(from + 4) != (int) inflater.getBytesWritten()) {
                        throw new ZipException("the gzip body does not match its checksum");
                    }
                    from += 8;
                    inLaterMember = true;
                    stage = Stage.HEADER;
                }
                case END -> {
                    return -1;
                }
            }
        }
    }

    private int inflate(byte[] buffer, int offset, int length) throws IOException {
        if (inflater.needsInput()) {
            require(1);
            inflater.setInput(input, from, to - from);
            from = to;
        }
        int count;
        try {
            count = inflater.inflate(buffer, offset, length);
        } catch (DataFormatException exception) {
            var failure = new ZipException("the compressed body is corrupt");
            failure.initCause(exception);
            throw failure;
        }
        if (inflater.needsDictionary()) {
            throw new ZipException("the compressed body needs a preset dictionary");
        }
        if (gzip) {
            crc.update(buffer, offset, count);
        }
        if (inflater.finished()) {
            from = to - inflater.getRemaining();
            stage = gzip ? Stage.TRAILER : Stage.END;
        }
        return count;
    }

    /**
     * Takes the header of a member.
     *
     * @return {@code false} when the body ends before it, after another member
     */
    private boolean header() throws IOException {
        if (inLaterMember && (!has(10) || !magic())) {
            return false;
        }
        require(10);
        if (!magic()) {
            throw new ZipException("the body is not in the gzip format");
        }
        if (input[from + 2] != 8) {
            throw new ZipException("the gzip body uses the unknown compression method " + (input[from + 2] & 0xFF));
        }
        var flags = input[from + 3];
        var length = 10;
        if ((flags & FLAG_EXTRA) != 0) {
            require(length + 2);
            length += 2 + (input[from + length] & 0xFF) + ((input[from + length + 1] & 0xFF) << 8);
        }
        if ((flags & FLAG_NAME) != 0) {
            length = textEnd(length);
        }
        if ((flags & FLAG_COMMENT) != 0) {
            length = textEnd(length);
        }
        if ((flags & FLAG_HEADER_CRC) != 0) {
            length += 2;
        }
        require(length);
        from += length;
        return true;
    }

    private boolean magic() {
        return input[from] == 0x1F && input[from + 1] == (byte) 0x8B;
    }

    private int textEnd(int at) throws IOException {
        while (true) {
            require(at + 1);
            if (input[from + at++] == 0) {
                return at;
            }
        }
    }

    private int int32(int at) {
        return (input[at] & 0xFF) | (input[at + 1] & 0xFF) << 8 | (input[at + 2] & 0xFF) << 16 | input[at + 3] << 24;
    }

    private void require(int count) throws IOException {
        if (!has(count)) {
            throw new EOFException("the compressed body ends early");
        }
    }

    /**
     * Reads the body until a number of bytes not yet taken is in the input buffer.
     *
     * @return {@code false} when the body ends first
     */
    private boolean has(int count) throws IOException {
        if (count > MAX_HEADER) {
            throw new ZipException("the gzip body has a header of more than " + MAX_HEADER + " bytes");
        }
        while (to - from < count) {
            if (from > 0) {
                System.arraycopy(input, from, input, 0, to - from);
                to -= from;
                from = 0;
            }
            if (to == input.length) {
                input = Arrays.copyOf(input, 2 * to);
            }
            var read = body.read(input, to, input.length - to);
            if (read < 0) {
                return false;
            }
            to += read;
        }
        return true;
    }

    @Override
    public void close() throws IOException {
        inflater.end();
        body.close();
    }
}
