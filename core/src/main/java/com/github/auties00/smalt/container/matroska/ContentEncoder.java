package com.github.auties00.smalt.container.matroska;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.cenc.CencCipher;
import com.github.auties00.smalt.internal.cenc.CencScheme;
import com.github.auties00.smalt.internal.tags.EbmlIds;
import com.github.auties00.smalt.track.Track;
import com.github.auties00.smalt.track.TrackKind;

import java.io.ByteArrayOutputStream;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.zip.Deflater;

/**
 * Applies the {@code ContentEncodings} of one track a {@link MatroskaMuxer} writes (RFC 9559 section 5.1.4.1.31):
 * the {@link MatroskaCompression} of the track, then the {@link WebmEncryption} of an audio or video track, and
 * writes the elements that let a reader undo them.
 *
 * <p>The compression is the {@code ContentEncoding} of order 0 and the encryption that of order 1, so that a reader,
 * which starts from the highest order, decrypts before it decompresses. Both apply to frames ({@code
 * ContentEncodingScope} 1); the codec private data stays as it is. zlib deflates each frame on its own, so that
 * every block decodes without the others. Instances are not thread-safe.
 */
final class ContentEncoder {
    /**
     * The signal byte of a block whose frame is clear.
     */
    private static final int SIGNAL_CLEAR = 0;

    /**
     * The signal byte of a block whose frame is encrypted whole.
     */
    private static final int SIGNAL_ENCRYPTED = 1;

    /**
     * The compression, or {@code null}.
     */
    private final MatroskaCompression compression;

    /**
     * The key identifier of the encryption, or {@code null} when the track stays clear.
     */
    private final byte[] keyId;

    /**
     * The cipher of the encryption, or {@code null}.
     */
    private final CencCipher cipher;

    /**
     * The clear lead of the encryption, in microseconds.
     */
    private final long clearLeadMicros;

    /**
     * The initialization vector of the next encrypted frame.
     */
    private final byte[] iv = new byte[WebmEncryption.IV_SIZE];

    private ContentEncoder(MatroskaCompression compression, WebmEncryption encryption, int trackId) {
        this.compression = compression;
        if (encryption != null) {
            this.keyId = encryption.trackKeyId(trackId);
            this.cipher = new CencCipher(encryption.trackKey(trackId));
            this.clearLeadMicros = encryption.clearLeadMicros();
            var first = encryption.initializationVector().orElse(null);
            if (first != null) {
                System.arraycopy(first, 0, iv, 0, iv.length);
            } else {
                new SecureRandom().nextBytes(iv);
            }
        } else {
            this.keyId = null;
            this.cipher = null;
            this.clearLeadMicros = 0;
        }
    }

    /**
     * Returns the encoder of a track.
     *
     * @param track the track whose content encodings to build
     * @param options the options of the muxer
     * @return the encoder, or {@code null} when the options neither compress nor encrypt the track
     */
    static ContentEncoder of(Track track, MatroskaMuxerOptions options) {
        var compression = options.compression().get(track.id());
        var encryption = track.kind() == TrackKind.DATA ? null : options.encryption().orElse(null);
        return compression == null && encryption == null ? null : new ContentEncoder(compression, encryption, track.id());
    }

    /**
     * {@return whether the track is encrypted}
     */
    boolean encrypts() {
        return cipher != null;
    }

    /**
     * Checks that a frame can be encoded: that it starts with the bytes a header stripping removes.
     *
     * @param frame the array holding the frame
     * @param length the size of the frame
     * @param trackId the identifier of the track, for the message
     * @throws IllegalArgumentException if the frame does not start with the stripped bytes
     */
    void check(byte[] frame, int length, int trackId) {
        if (compression != null && !compression.fits(frame, length)) {
            throw new IllegalArgumentException("a frame of track " + trackId + " does not start with the "
                    + compression.settings().length + " bytes its header stripping removes");
        }
    }

    /**
     * Encodes one frame.
     *
     * @param frame the array holding the frame
     * @param length the size of the frame
     * @param micros the presentation time of the frame from the start of the file, which decides whether it falls in
     * the clear lead
     * @return the bytes the block stores, a new array
     */
    byte[] encode(byte[] frame, int length, long micros) throws MediaException.Malformed {
        var data = compression == null ? Arrays.copyOf(frame, length) : compress(frame, length);
        if (cipher == null) {
            return data;
        }
        if (micros < clearLeadMicros) {
            var clear = new byte[1 + data.length];
            clear[0] = SIGNAL_CLEAR;
            System.arraycopy(data, 0, clear, 1, data.length);
            return clear;
        }
        var header = 1 + iv.length;
        var stored = new byte[header + data.length];
        stored[0] = SIGNAL_ENCRYPTED;
        System.arraycopy(iv, 0, stored, 1, iv.length);
        System.arraycopy(data, 0, stored, header, data.length);
        cipher.encrypt(CencScheme.CENC, stored, header, data.length, iv, 0, iv.length, null, 0, 0, 0, 0);
        increment();
        return stored;
    }

    /**
     * Compresses one frame.
     *
     * @param frame the array holding the frame
     * @param length the size of the frame
     * @return the compressed frame
     */
    private byte[] compress(byte[] frame, int length) {
        if (compression.algorithm() == MatroskaCompression.Algorithm.HEADER_STRIPPING) {
            return Arrays.copyOfRange(frame, compression.settings().length, length);
        }
        var deflater = new Deflater(Deflater.BEST_COMPRESSION);
        try {
            deflater.setInput(frame, 0, length);
            deflater.finish();
            var out = new ByteArrayOutputStream(Math.max(64, length / 2));
            var buffer = new byte[8192];
            while (!deflater.finished()) {
                var produced = deflater.deflate(buffer);
                out.write(buffer, 0, produced);
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    /**
     * Returns what takes the encryption of later frames back.
     *
     * @return puts the initialization vector of the next frame back
     */
    Runnable undo() {
        var next = iv.clone();
        return () -> System.arraycopy(next, 0, iv, 0, next.length);
    }

    /**
     * Counts the initialization vector up by one, as an unsigned 64-bit big-endian number.
     */
    private void increment() {
        for (var index = iv.length - 1; index >= 0; index--) {
            if (++iv[index] != 0) {
                return;
            }
        }
    }

    /**
     * Writes the {@code ContentEncodings} element of the track.
     *
     * @param out the destination, inside the {@code TrackEntry}
     */
    void write(EbmlOutput out) {
        out.begin(EbmlIds.CONTENT_ENCODINGS);
        if (compression != null) {
            out.begin(EbmlIds.CONTENT_ENCODING);
            out.unsigned(EbmlIds.CONTENT_ENCODING_ORDER, 0);
            out.unsigned(EbmlIds.CONTENT_ENCODING_SCOPE, ContentEncoding.SCOPE_FRAMES);
            out.unsigned(EbmlIds.CONTENT_ENCODING_TYPE, 0);
            out.begin(EbmlIds.CONTENT_COMPRESSION);
            out.unsigned(EbmlIds.CONTENT_COMP_ALGO, compression.algorithm().code());
            if (compression.algorithm() == MatroskaCompression.Algorithm.HEADER_STRIPPING) {
                out.binary(EbmlIds.CONTENT_COMP_SETTINGS, compression.settings());
            }
            out.end();
            out.end();
        }
        if (cipher != null) {
            out.begin(EbmlIds.CONTENT_ENCODING);
            out.unsigned(EbmlIds.CONTENT_ENCODING_ORDER, compression != null ? 1 : 0);
            out.unsigned(EbmlIds.CONTENT_ENCODING_SCOPE, ContentEncoding.SCOPE_FRAMES);
            out.unsigned(EbmlIds.CONTENT_ENCODING_TYPE, 1);
            out.begin(EbmlIds.CONTENT_ENCRYPTION);
            out.unsigned(EbmlIds.CONTENT_ENC_ALGO, ContentEncoding.AES);
            out.binary(EbmlIds.CONTENT_ENC_KEY_ID, keyId);
            out.begin(EbmlIds.CONTENT_ENC_AES_SETTINGS);
            out.unsigned(EbmlIds.AES_SETTINGS_CIPHER_MODE, ContentEncoding.AES_CTR);
            out.end();
            out.end();
            out.end();
        }
        out.end();
    }
}
