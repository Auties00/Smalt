package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.VideoDevices;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.time.Duration;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Feeds the sink stream of an installed Core Media I/O camera extension, named with the size of one of its
 * sink formats by {@code SMALT_TEST_MAC_VIRTUAL_CAMERA} ({@code name|WIDTHxHEIGHT}, for example
 * {@code OBS Virtual Camera|1280x720}), and opens the extension's device as a camera. Installing an extension
 * needs an interactive user's approval, which hosted runners cannot give.
 */
@DisplayName("macOS virtual camera (live)")
@EnabledOnOs(value = OS.MAC, disabledReason = "[platform:macos] the macOS backend runs only on macOS")
class MacVirtualCameraLiveTest {
    @Test
    @DisplayName("pictures written to the sink stream reach the extension's camera")
    void feedsSink() throws CaptureException {
        var setting = Skip.setting("smalt.test.macVirtualCamera", "SMALT_TEST_MAC_VIRTUAL_CAMERA");
        Skip.unlessDevice(!setting.isEmpty(), "virtual-camera", "set SMALT_TEST_MAC_VIRTUAL_CAMERA to name|WIDTHxHEIGHT");
        var parts = setting.split("\\|", 2);
        var size = parts[1].split("x", 2);
        var width = Integer.parseInt(size[0]);
        var height = Integer.parseInt(size[1]);
        var camera = VideoDevices.virtualCameras().stream().filter(candidate -> candidate.name().equals(parts[0]))
                .findFirst();
        Skip.unlessDevice(camera.isPresent(), "virtual-camera", parts[0] + " is not an installed camera extension with a sink");
        var picture = YuvPicture.allocate(width, height, ChromaFormat.YUV420, false, ColorInfo.BT709_LIMITED);
        Arrays.fill(picture.y(), (byte) 180);
        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            try (var session = VideoDevices.openVirtualCamera(camera.get(), width, height, new Rational(30, 1))) {
                assertEquals(width, session.width());
                assertEquals(height, session.height());
                var source = VideoDevices.cameras().stream().filter(candidate -> candidate.name().equals(parts[0]))
                        .findFirst();
                assertTrue(source.isPresent(), "the extension's device is a camera");
                var writer = Thread.ofPlatform().daemon().start(() -> {
                    try {
                        while (!Thread.currentThread().isInterrupted()) {
                            session.write(picture);
                            Thread.sleep(33);
                        }
                    } catch (InterruptedException | IllegalStateException stopped) {
                        // The test is done.
                    } catch (CaptureException exception) {
                        throw new AssertionError(exception);
                    }
                });
                try (var capture = VideoDevices.openCapture(source.get())) {
                    assertNotNull(capture.read());
                } finally {
                    writer.interrupt();
                    writer.join();
                }
                assertThrows(IllegalArgumentException.class, () -> session.write(
                        YuvPicture.allocate(width + 2, height, ChromaFormat.YUV420, false, ColorInfo.BT709_LIMITED)));
            }
        });
    }
}
