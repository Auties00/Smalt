package com.github.auties00.smalt.capture.exception;

import java.util.Objects;
import java.util.OptionalInt;

/**
 * Signals that a camera, screen, window, microphone, speaker or virtual camera cannot be listed, opened or used.
 *
 * <p>Every failure is one of the permitted subclasses, so callers can switch exhaustively over it:
 * <ul>
 *   <li>{@link DeviceUnavailable}: the device is not connected, was removed, or the window or screen is gone;</li>
 *   <li>{@link DeviceBusy}: another application or stream holds the device;</li>
 *   <li>{@link AccessDenied}: the operating system or the user refused access;</li>
 *   <li>{@link Unsupported}: the platform or the device does not offer what was asked for;</li>
 *   <li>{@link DeviceFailure}: a call to the operating system or the driver failed or timed out.</li>
 * </ul>
 * Repeating the same request can succeed after the cause is removed (the device is plugged in or released, the user
 * grants access), except after {@link Unsupported}, which needs a different request.
 *
 * <p>This sealed type is closed: new subtypes come only in a major release.
 */
public abstract sealed class CaptureException extends RuntimeException
        permits CaptureException.DeviceUnavailable, CaptureException.DeviceBusy, CaptureException.AccessDenied,
        CaptureException.Unsupported, CaptureException.DeviceFailure {
    /**
     * Constructs an exception with the given detail message and cause.
     *
     * @param message the detail message
     * @param cause the underlying cause, or {@code null} for none
     */
    private CaptureException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Signals a device that is not there: a camera or audio device that is not connected or was unplugged, or a
     * screen or window that no longer exists.
     */
    public static final class DeviceUnavailable extends CaptureException {
        /**
         * Constructs the exception with the given detail message.
         *
         * @param message the detail message, which names the device
         */
        public DeviceUnavailable(String message) {
            super(message, null);
        }

        /**
         * Constructs the exception with the given detail message and cause.
         *
         * @param message the detail message, which names the device
         * @param cause the underlying cause, or {@code null} for none
         */
        public DeviceUnavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Signals a device that another application, or another stream of this one, holds.
     */
    public static final class DeviceBusy extends CaptureException {
        /**
         * Constructs the exception with the given detail message.
         *
         * @param message the detail message, which names the device
         */
        public DeviceBusy(String message) {
            super(message, null);
        }

        /**
         * Constructs the exception with the given detail message and cause.
         *
         * @param message the detail message, which names the device
         * @param cause the underlying cause, or {@code null} for none
         */
        public DeviceBusy(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Signals that access was refused: by the privacy settings or the file permissions of the operating system, or by
     * the user in a permission or sharing dialog.
     */
    public static final class AccessDenied extends CaptureException {
        /**
         * Constructs the exception with the given detail message.
         *
         * @param message the detail message, which names what was refused
         */
        public AccessDenied(String message) {
            super(message, null);
        }

        /**
         * Constructs the exception with the given detail message and cause.
         *
         * @param message the detail message, which names what was refused
         * @param cause the underlying cause, or {@code null} for none
         */
        public AccessDenied(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Signals a request that the platform, its installed components or the device cannot serve.
     *
     * <p>The {@link #feature()} names what was asked for, for example {@code "virtual camera"}, so that callers can
     * report exactly what was rejected.
     */
    public static final class Unsupported extends CaptureException {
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
        public Unsupported(String feature, String message) {
            this(feature, message, null);
        }

        /**
         * Constructs the exception for the named feature, with a cause.
         *
         * @param feature the short name of the feature
         * @param message the detail message
         * @param cause the underlying cause, or {@code null} for none
         */
        public Unsupported(String feature, String message, Throwable cause) {
            super(message, cause);
            this.feature = Objects.requireNonNull(feature, "feature");
        }

        /**
         * {@return the short name of the unsupported feature, for example {@code "exclusive loopback"}}
         */
        public String feature() {
            return feature;
        }
    }

    /**
     * Signals that a call to the operating system, a system service or the device's driver failed, did not answer in
     * time, or returned data that makes no sense.
     *
     * <p>A failure the platform identifies as a missing device, a device in use or refused access is reported by the
     * subtype that says so, never by this one.
     */
    public static final class DeviceFailure extends CaptureException {
        /**
         * The name of the failed operation.
         *
         * @serial
         */
        private final String operation;

        /**
         * Whether {@code code} holds a code the platform reported.
         *
         * @serial
         */
        private final boolean coded;

        /**
         * The error code the platform reported, or 0 when there is none.
         *
         * @serial
         */
        private final int code;

        /**
         * Constructs the exception for an operation that failed without an error code.
         *
         * @param operation the name of the failed operation
         * @param message the detail message
         */
        public DeviceFailure(String operation, String message) {
            this(operation, message, null);
        }

        /**
         * Constructs the exception for an operation that failed without an error code, with a cause.
         *
         * @param operation the name of the failed operation
         * @param message the detail message
         * @param cause the underlying cause, or {@code null} for none
         */
        public DeviceFailure(String operation, String message, Throwable cause) {
            super(message, cause);
            this.operation = Objects.requireNonNull(operation, "operation");
            this.coded = false;
            this.code = 0;
        }

        /**
         * Constructs the exception for an operation that failed with an error code.
         *
         * @param operation the name of the failed operation
         * @param code the error code the platform reported
         * @param message the detail message
         */
        public DeviceFailure(String operation, int code, String message) {
            super(message, null);
            this.operation = Objects.requireNonNull(operation, "operation");
            this.coded = true;
            this.code = code;
        }

        /**
         * {@return the name of the failed operation: the platform's own name of the call, such as
         * {@code "snd_pcm_readi"} or {@code "IAudioClient::Start"}, or a short description when no single call
         * failed, such as {@code "open camera"}}
         */
        public String operation() {
            return operation;
        }

        /**
         * {@return the error code the platform reported, or empty when it reported none: an {@code HRESULT} on
         * Windows, an {@code OSStatus} or {@code NSError} code on macOS, and on Linux an {@code errno} value or the
         * error code of the library that {@link #operation()} belongs to}
         */
        public OptionalInt code() {
            return coded ? OptionalInt.of(code) : OptionalInt.empty();
        }
    }
}
