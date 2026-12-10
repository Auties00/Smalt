package com.github.auties00.smalt.exception;

import com.github.auties00.smalt.MediaFormat;
import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.container.ContainerFormat;
import com.github.auties00.smalt.image.ImageFormat;
import com.github.auties00.smalt.track.Codec;

import java.io.IOException;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Signals that the content of a media input, or a media output being produced, cannot be handled.
 *
 * <p>Every failure is one of the permitted subclasses, so callers can switch exhaustively over it:
 * <ul>
 *   <li>{@link Malformed}: the input violates its format specification, ends early or is internally
 *       inconsistent;</li>
 *   <li>{@link Unsupported}: well-formed input or a requested output needs a format that has no provider
 *       ({@link Unsupported.MissingProvider}) or a coding feature that is not implemented
 *       ({@link Unsupported.Feature});</li>
 *   <li>{@link MissingKey}: the input is encrypted and its key was not supplied;</li>
 *   <li>{@link LimitExceeded}: the input declares a size above a bound of the active {@link MediaLimits};</li>
 *   <li>{@link CapacityExceeded}: the output would exceed what its format can represent;</li>
 *   <li>{@link TargetUnreachable}: no encoding of the output fits the size target the caller set;</li>
 *   <li>{@link Io}: reading the byte source or writing the byte sink failed.</li>
 * </ul>
 * Retrying the same operation on the same input never succeeds, except after an {@link Io} failure.
 *
 * <p>This sealed type is closed: new subtypes come only in a major release.
 */
public abstract sealed class MediaException extends RuntimeException
        permits MediaException.Malformed, MediaException.Unsupported, MediaException.MissingKey,
        MediaException.LimitExceeded, MediaException.CapacityExceeded, MediaException.TargetUnreachable,
        MediaException.Io {
    /**
     * Constructs an exception with the given detail message and cause.
     *
     * @param message the detail message
     * @param cause the underlying cause, or {@code null} for none
     */
    private MediaException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Signals input that violates its format specification, ends before the bytes its structure requires, or is
     * internally inconsistent.
     *
     * <p>A parser that reads a byte source reports the {@link #position() position} at which it found the
     * violation; a decoder of in-memory packets reports none.
     */
    public static final class Malformed extends MediaException {
        /**
         * The offset of the violation in the source, or -1 when unknown.
         *
         * @serial
         */
        private final long position;

        /**
         * Constructs the exception with the given detail message.
         *
         * @param message the description of the violation
         */
        public Malformed(String message) {
            this(message, -1, null, false);
        }

        /**
         * Constructs the exception with the given detail message and cause.
         *
         * @param message the description of the violation
         * @param cause the underlying cause, or {@code null} for none
         */
        public Malformed(String message, Throwable cause) {
            this(message, -1, cause, false);
        }

        /**
         * Constructs the exception for a violation found at an offset of the source.
         *
         * @param message the description of the violation
         * @param position the offset in the source, in bytes, at which the violation was found
         * @throws IllegalArgumentException if {@code position} is negative
         */
        public Malformed(String message, long position) {
            this(message, position, null, true);
        }

        /**
         * Constructs the exception for a violation found at an offset of the source, with a cause.
         *
         * @param message the description of the violation
         * @param position the offset in the source, in bytes, at which the violation was found
         * @param cause the underlying cause, or {@code null} for none
         * @throws IllegalArgumentException if {@code position} is negative
         */
        public Malformed(String message, long position, Throwable cause) {
            this(message, position, cause, true);
        }

        /**
         * Constructs the exception, checking the position when one is given.
         *
         * @param message the description of the violation
         * @param position the offset in the source, or -1 when {@code known} is {@code false}
         * @param cause the underlying cause, or {@code null}
         * @param known whether {@code position} is a caller-supplied offset
         */
        private Malformed(String message, long position, Throwable cause, boolean known) {
            super(message, cause);
            if (known && position < 0) {
                throw new IllegalArgumentException("position is negative: " + position);
            }
            this.position = position;
        }

        /**
         * {@return the offset in the source, in bytes, at which the violation was found, or empty when the thrower
         * does not read a source or does not know it}
         */
        public OptionalLong position() {
            return position < 0 ? OptionalLong.empty() : OptionalLong.of(position);
        }
    }

    /**
     * Signals well-formed input, or a requested output, that needs a format provider or a coding feature that is
     * not available.
     *
     * <p>This sealed type is closed: new subtypes come only in a major release.
     */
    public abstract static sealed class Unsupported extends MediaException
            permits Unsupported.MissingProvider, Unsupported.Feature {
        /**
         * Constructs an exception with the given detail message and cause.
         *
         * @param message the detail message
         * @param cause the underlying cause, or {@code null} for none
         */
        private Unsupported(String message, Throwable cause) {
            super(message, cause);
        }

        /**
         * Signals that no provider of a format is available: no decoder or encoder of a track codec or an image
         * format, or no demuxer, muxer or tag editor of a container format.
         *
         * <p>{@link #format()} names the missing format; a {@code switch} over it tells the three kinds apart. When
         * a Smalt artifact that is not on the module or class path provides the format, {@link #artifact()} names
         * it, so that the caller can suggest adding it.
         */
        public static final class MissingProvider extends Unsupported {
            /**
             * The format that has no provider.
             *
             * @serial
             */
            private final MediaFormat format;

            /**
             * The artifact id of the Smalt artifact that provides the format, or {@code null}.
             *
             * @serial
             */
            private final String artifact;

            /**
             * Constructs the exception for a format that has no provider.
             *
             * @param format the track codec, image format or container format that has no provider
             * @param message the detail message
             * @param artifact the artifact id of the Smalt artifact that provides the format, such as
             * {@code "smalt-mpeg"}, or {@code null} when none does or it is present
             */
            public MissingProvider(MediaFormat format, String message, String artifact) {
                super(message, null);
                this.format = Objects.requireNonNull(format, "format");
                this.artifact = artifact;
            }

            /**
             * {@return the track codec ({@link Codec}), image format ({@link ImageFormat}) or container format
             * ({@link ContainerFormat}) that has no provider}
             */
            public MediaFormat format() {
                return format;
            }

            /**
             * Returns the Smalt artifact that provides the format, when one does and it is missing.
             *
             * <p>An artifact is reported only when the format is unavailable because that artifact is missing at
             * run time; a format no Smalt artifact provides, or one whose artifact is present but cannot handle the
             * request, reports none.
             *
             * @return the artifact id (for example {@code "smalt-mpeg"}), or empty
             */
            public Optional<String> artifact() {
                return Optional.ofNullable(artifact);
            }
        }

        /**
         * Signals that a coding feature of an otherwise supported format is not implemented.
         *
         * <p>The {@link #feature()} names what was detected or requested, for example
         * {@code "jpeg arithmetic coding"}, so that callers can report exactly what was rejected.
         */
        public static final class Feature extends Unsupported {
            /**
             * The short name of the feature.
             *
             * @serial
             */
            private final String feature;

            /**
             * Constructs the exception for the named feature.
             *
             * @param feature the short name of the feature
             * @param message the detail message
             */
            public Feature(String feature, String message) {
                this(feature, message, null);
            }

            /**
             * Constructs the exception for the named feature, with a cause.
             *
             * @param feature the short name of the feature
             * @param message the detail message
             * @param cause the underlying cause, or {@code null} for none
             */
            public Feature(String feature, String message, Throwable cause) {
                super(message, cause);
                this.feature = Objects.requireNonNull(feature, "feature");
            }

            /**
             * {@return the short name of the unsupported feature, for example {@code "jpeg arithmetic coding"}}
             */
            public String feature() {
                return feature;
            }
        }
    }

    /**
     * Signals encrypted input whose decryption key was not supplied.
     *
     * <p>The input names the key by an identifier ({@link #keyId()}), as Common Encryption and WebM encryption do,
     * or by a key format and a URI ({@link #keyFormat()}, {@link #uri()}), as an HLS {@code EXT-X-KEY} tag does.
     * Supplying the key and repeating the operation can succeed.
     */
    public static final class MissingKey extends MediaException {
        /**
         * The identifier of the missing key, or {@code null} when the input names none.
         *
         * @serial
         */
        private final byte[] keyId;

        /**
         * The key format the input names, or {@code null}.
         *
         * @serial
         */
        private final String keyFormat;

        /**
         * The URI the input names for the key, or {@code null}.
         *
         * @serial
         */
        private final String uri;

        /**
         * Constructs the exception for the key of the given identifier.
         *
         * @param keyId the identifier of the missing key, copied
         * @param message the detail message
         */
        public MissingKey(byte[] keyId, String message) {
            this(Objects.requireNonNull(keyId, "keyId"), null, null, message);
        }

        /**
         * Constructs the exception for a key described by any of an identifier, a key format and a URI.
         *
         * @param keyId the identifier of the missing key, copied, or {@code null} when the input names none
         * @param keyFormat the key format the input names, such as an HLS {@code KEYFORMAT}, or {@code null}
         * @param uri the URI the input names for the key, or {@code null}
         * @param message the detail message
         */
        public MissingKey(byte[] keyId, String keyFormat, String uri, String message) {
            super(message, null);
            this.keyId = keyId == null ? null : keyId.clone();
            this.keyFormat = keyFormat;
            this.uri = uri;
        }

        /**
         * {@return a copy of the identifier of the missing key, as the input names it (16 bytes for Common
         * Encryption), or empty when the input names the key otherwise}
         */
        public Optional<byte[]> keyId() {
            return keyId == null ? Optional.empty() : Optional.of(keyId.clone());
        }

        /**
         * {@return the key format the input names, such as the {@code KEYFORMAT} of an HLS key, or empty}
         */
        public Optional<String> keyFormat() {
            return Optional.ofNullable(keyFormat);
        }

        /**
         * {@return the URI the input names for the key, as written in the input, or empty}
         */
        public Optional<String> uri() {
            return Optional.ofNullable(uri);
        }
    }

    /**
     * Signals input that declares a size above a bound of the active {@link MediaLimits}.
     *
     * <p>The check runs before the allocation it protects, so a hostile header cannot force an oversized buffer.
     * Raising the bound named by {@link #limit()} above {@link #requested()} and repeating the operation can
     * succeed.
     */
    public static final class LimitExceeded extends MediaException {
        /**
         * The exceeded bound.
         *
         * @serial
         */
        private final Limit limit;

        /**
         * The value the input asked for.
         *
         * @serial
         */
        private final long requested;

        /**
         * The value the bound allows.
         *
         * @serial
         */
        private final long allowed;

        /**
         * Constructs the exception for an exceeded bound.
         *
         * @param limit the exceeded bound
         * @param requested the value the input asked for, in the unit of {@code limit}
         * @param allowed the value the bound allows, in the unit of {@code limit}
         * @param message the detail message
         * @throws IllegalArgumentException if {@code requested} is not greater than {@code allowed}
         */
        public LimitExceeded(Limit limit, long requested, long allowed, String message) {
            super(message, null);
            this.limit = Objects.requireNonNull(limit, "limit");
            if (requested <= allowed) {
                throw new IllegalArgumentException("requested " + requested + " does not exceed allowed " + allowed);
            }
            this.requested = requested;
            this.allowed = allowed;
        }

        /**
         * {@return the exceeded bound}
         */
        public Limit limit() {
            return limit;
        }

        /**
         * {@return the value the input asked for, in the unit of {@link #limit()}, greater than {@link #allowed()}; a
         * lower bound of it when the thrower stops counting at the bound, as a decompressor does}
         */
        public long requested() {
            return requested;
        }

        /**
         * {@return the value the bound allows, in the unit of {@link #limit()}}
         */
        public long allowed() {
            return allowed;
        }

        /**
         * A bound of {@link MediaLimits}.
         */
        public enum Limit {
            /**
             * The longest side of a picture, in pixels: {@link MediaLimits#maxDimension()}.
             */
            DIMENSION,

            /**
             * The area of a picture, in pixels: {@link MediaLimits#maxPixels()}.
             */
            PIXELS,

            /**
             * The number of frames of an animation or a sequence: {@link MediaLimits#maxFrames()}.
             */
            FRAMES,

            /**
             * The number of audio channels: {@link MediaLimits#maxChannels()}.
             */
            CHANNELS,

            /**
             * The size of a single allocation, in bytes: {@link MediaLimits#maxBytes()}.
             */
            BYTES,

            /**
             * The number of entries of one structure: {@link MediaLimits#maxEntries()}.
             */
            ENTRIES,

            /**
             * The nesting depth of one structure: {@link MediaLimits#maxDepth()}.
             */
            DEPTH
        }
    }

    /**
     * Signals that an output would exceed what its format can represent, such as a file larger than the 4 GiB a
     * RIFF size field holds, a payload larger than a JPEG segment, a picture larger than the format's largest
     * dimensions, or a result larger than the largest Java array that holds it.
     *
     * <p>The input is valid; a different output format or smaller content can succeed.
     */
    public static final class CapacityExceeded extends MediaException {
        /**
         * Constructs the exception with the given detail message.
         *
         * @param message the description of the exceeded capacity
         */
        public CapacityExceeded(String message) {
            super(message, null);
        }
    }

    /**
     * Signals that no encoding of an output fits the size target the caller set, such as
     * {@link com.github.auties00.smalt.transcode.ImageTranscodeOptions#maxBytes()}, even at the lowest quality and the
     * smallest size the operation tries.
     *
     * <p>The input is valid; a larger target, or a format that compresses the content better, can succeed.
     */
    public static final class TargetUnreachable extends MediaException {
        /**
         * The target, in bytes.
         *
         * @serial
         */
        private final long target;

        /**
         * The size of the smallest encoding tried, in bytes.
         *
         * @serial
         */
        private final long smallest;

        /**
         * Constructs the exception for a size target that no encoding reaches.
         *
         * @param target the size target, in bytes
         * @param smallest the size of the smallest encoding tried, in bytes, or a lower bound of it
         * @param message the detail message
         * @throws IllegalArgumentException if {@code target} is negative or {@code smallest} is not greater than
         * {@code target}
         */
        public TargetUnreachable(long target, long smallest, String message) {
            super(message, null);
            if (target < 0) {
                throw new IllegalArgumentException("target is negative: " + target);
            }
            if (smallest <= target) {
                throw new IllegalArgumentException("smallest " + smallest + " does not exceed target " + target);
            }
            this.target = target;
            this.smallest = smallest;
        }

        /**
         * {@return the size target, in bytes}
         */
        public long target() {
            return target;
        }

        /**
         * {@return the size of the smallest encoding tried, in bytes, greater than {@link #target()}; a lower bound
         * of it when the encoder stopped as soon as the output passed the target, as an animation encoding does}
         */
        public long smallest() {
            return smallest;
        }
    }

    /**
     * Signals that reading from a byte source or writing to a byte sink failed.
     *
     * <p>This subtype is transitional: failures of a byte source or sink become {@link IOException} itself, and
     * this subtype is removed before the 1.0 release.
     */
    public static final class Io extends MediaException {
        /**
         * Constructs the exception wrapping the given I/O failure.
         *
         * @param message the detail message
         * @param cause the I/O failure
         */
        public Io(String message, IOException cause) {
            super(message, Objects.requireNonNull(cause, "cause"));
        }

        /**
         * {@return the wrapped I/O failure, never {@code null}}
         */
        @Override
        public synchronized IOException getCause() {
            return (IOException) super.getCause();
        }
    }
}
