package com.github.auties00.smalt.capture;

/**
 * Where a camera sits relative to the computer or device that runs the application.
 *
 * <p>The operating systems report it as follows: on Windows, an integrated camera's ACPI physical location
 * ({@code _PLD}) panel names the face, and a camera outside the computer's device container is external; on
 * macOS, {@code AVCaptureDevice.position} names the face and the device type tells external cameras; on
 * Linux, the {@code V4L2_CID_CAMERA_ORIENTATION} control reports all three, and USB cameras normally do not
 * expose it.
 *
 * <p>This enum may gain constants in later releases; a {@code switch} over it needs a {@code default}
 * branch.
 */
public enum CameraPosition {
    /**
     * Built into the face the user looks at, such as a laptop's screen bezel or a phone's front.
     */
    FRONT,

    /**
     * Built into the face opposite the user, such as a tablet's or phone's back.
     */
    BACK,

    /**
     * Connected to the computer rather than built in, such as a USB webcam.
     */
    EXTERNAL,

    /**
     * Not reported by the operating system or the driver.
     */
    UNKNOWN
}
