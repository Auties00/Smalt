/**
 * Camera, screen and window capture through the operating system's own APIs: {@link VideoDevices} lists and
 * opens the {@link CaptureDevice}s and reports cameras and screens coming and going to a
 * {@link VideoDeviceListener}, each {@link VideoCaptureSession} delivers planar 4:2:0 frames, a camera's
 * {@link CaptureMode}s describe the sizes, frame rates and {@link CameraPixelFormat}s it captures at, a
 * {@link CompressedCaptureSession} passes a camera's Motion-JPEG, H.264 or HEVC stream through undecoded, a
 * {@link CameraCaptureSession}'s {@link CameraControls} adjust its exposure, focus, zoom, iris, white balance,
 * privacy shutter and power-line frequency and take photos, {@link ScreenCaptureOptions} choose the frame
 * rate, region, output size, pointer, left-out windows and sound of a screen or window capture, and an
 * {@link HdrCaptureSession} delivers a screen in high dynamic range. In the other direction, a
 * {@link VirtualCameraSession} feeds a {@link VirtualCamera}, a camera device other applications open, with
 * pictures this process supplies.
 *
 * <p>Pictures converted from R'G'B' (every screen, and the cameras that deliver R'G'B') are BT.709 at
 * limited range; pictures a camera delivers as Y'CbCr keep the matrix and range the camera reports; the
 * pictures of an HDR screen are 10-bit BT.2100 PQ.
 *
 * <p>Unless otherwise noted, passing a {@code null} argument to a constructor or method in any class or
 * interface in this package will cause a {@link NullPointerException} to be thrown. The {@code @param}
 * definition summarizes the null behavior; {@code @throws NullPointerException} is not documented on each
 * method. Methods that take an object and return a boolean return {@code false} for {@code null}.
 */
package com.github.auties00.smalt.capture;
