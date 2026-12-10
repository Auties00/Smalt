package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.exception.CaptureException;

import java.lang.foreign.MemorySegment;
import java.util.Objects;

/**
 * Captures the parts of an {@code NSError} a failure report needs.
 *
 * @param domain      the error domain, for example {@code "AVFoundationErrorDomain"}
 * @param code        the error code within the domain
 * @param description the localized description
 */
record NsError(String domain, long code, String description) {
    /**
     * The domain of the AVFoundation errors.
     */
    private static final String AV_FOUNDATION = "AVFoundationErrorDomain";

    /**
     * The codes {@code AVErrorDeviceAlreadyUsedByAnotherSession},
     * {@code AVErrorDeviceInUseByAnotherApplication} and
     * {@code AVErrorDeviceLockedForConfigurationByAnotherProcess}.
     */
    private static final int AV_DEVICE_ALREADY_USED = -11804, AV_DEVICE_IN_USE = -11815, AV_DEVICE_LOCKED = -11817;

    /**
     * The codes {@code AVErrorDeviceWasDisconnected} and {@code AVErrorDeviceNotConnected}.
     */
    private static final int AV_DEVICE_DISCONNECTED = -11808, AV_DEVICE_NOT_CONNECTED = -11814;

    /**
     * The code {@code AVErrorApplicationIsNotAuthorizedToUseDevice}.
     */
    private static final int AV_NOT_AUTHORIZED = -11852;

    /**
     * Validates the error.
     *
     * @throws NullPointerException if {@code domain} or {@code description} is {@code null}
     */
    NsError {
        Objects.requireNonNull(domain, "domain");
        Objects.requireNonNull(description, "description");
    }

    /**
     * Reads an {@code NSError}.
     *
     * <p>Must run inside an autorelease pool: the domain and description strings are autoreleased.
     *
     * @param error the error, or {@code NULL}
     * @return the error, or {@code null} for {@code NULL}
     */
    static NsError read(MemorySegment error) {
        if (ObjC.isNull(error)) {
            return null;
        }
        var domain = CoreFoundation.string(ObjC.id(error, ObjC.selector("domain")));
        var code = ObjC.integer(error, ObjC.selector("code"));
        var description = CoreFoundation.string(ObjC.id(error, ObjC.selector("localizedDescription")));
        return new NsError(domain == null ? "" : domain, code, description == null ? "" : description);
    }

    /**
     * Returns whether this error is in a domain and has a code.
     *
     * @param expectedDomain the domain
     * @param expectedCode   the code
     * @return whether both match
     */
    boolean is(String expectedDomain, long expectedCode) {
        return domain.equals(expectedDomain) && code == expectedCode;
    }

    /**
     * Builds the capture failure this error describes: the subtype its domain and code identify, or a
     * {@link CaptureException.DeviceFailure} carrying the code.
     *
     * @param operation the name of the failed call
     * @param message what failed, in words
     * @return the failure, whose message ends with the description, the domain and the code
     */
    CaptureException toException(String operation, String message) {
        var text = message + (description.isBlank() ? "" : ": " + description) + " (" + domain + " error " + code + ")";
        if (domain.equals(AV_FOUNDATION)) {
            switch ((int) code) {
                case AV_DEVICE_ALREADY_USED, AV_DEVICE_IN_USE, AV_DEVICE_LOCKED -> {
                    return new CaptureException.DeviceBusy(text);
                }
                case AV_DEVICE_DISCONNECTED, AV_DEVICE_NOT_CONNECTED -> {
                    return new CaptureException.DeviceUnavailable(text);
                }
                case AV_NOT_AUTHORIZED -> {
                    return new CaptureException.AccessDenied(text);
                }
                default -> {
                }
            }
        }
        return code == (int) code ? new CaptureException.DeviceFailure(operation, (int) code, text)
                : new CaptureException.DeviceFailure(operation, text);
    }
}
