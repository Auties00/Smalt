package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.capture.VideoDevices;
import com.github.auties00.smalt.capture.harness.FastWriter;
import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.track.Rational;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.util.List;
import java.util.stream.Stream;

/** Feeds the virtual camera of a Linux CI machine faster than it is read, and sets the controls of its cameras. */
@Tag("harness")
@Tag("harness-live")
@DisplayName("Virtual cameras and controls")
class CameraLiveTest {
    private static final int FRAMES = 300;

    @TestFactory
    @DisplayName("every picture written is read by ffmpeg, or reported as dropped (Linux)")
    Stream<DynamicTest> drops() throws Exception {
        return Check.of(CameraLiveTest.class).cases("virtual-camera", List.of(new Case<>("linux/v4l2loopback", "fast-writer", 0)),
                (_, run) -> {
                    LiveAudio.requireChangeable();
                    var path = Skip.setting("smalt.test.virtualCamera", "SMALT_TEST_VIRTUAL_CAMERA");
                    Skip.unlessDevice(!path.isEmpty(), "virtual-camera", "set SMALT_TEST_VIRTUAL_CAMERA to an unfed v4l2loopback node");
                    var camera = VideoDevices.virtualCameras().stream().filter(found -> found.id().equals(path)).findFirst();
                    Skip.unlessDevice(camera.isPresent(), "virtual-camera", path + " is not an unfed node");
                    try (var session = VideoDevices.openVirtualCamera(camera.get(), FastWriter.WIDTH, FastWriter.HEIGHT, new Rational(200, 1))) {
                        var writer = new FastWriter(session);
                        writer.write();
                        var stop = new boolean[1];
                        var feeder = Thread.ofPlatform().daemon().start(() -> {
                            while (!stop[0]) {
                                writer.write();
                                try {
                                    Thread.sleep(5);
                                } catch (InterruptedException stopped) {
                                    return;
                                }
                            }
                        });
                        var output = run.judge(Oracle.Tool.FFMPEG, "-nostdin", "-v", "error", "-f", "v4l2", "-i", path,
                                "-frames:v", Integer.toString(FRAMES), "-f", "rawvideo", "-pix_fmt", "gray", "-");
                        stop[0] = true;
                        feeder.join();
                        // the numbers count modulo 200; the first pictures may be buffers the driver never filled
                        var size = FastWriter.WIDTH * FastWriter.HEIGHT;
                        var missing = 0L;
                        var last = -1;
                        for (var frame = 0; frame < output.length / size; frame++) {
                            var luma = output[frame * size] & 0xFF;
                            if (luma < 16) {
                                continue;
                            }
                            if (last >= 0) {
                                missing += Math.max(0, Math.floorMod(luma - 16 - last, 200) - 1);
                            }
                            last = luma - 16;
                        }
                        run.measure("missing", missing);
                        run.measure("reported", writer.reported());
                        run.expect("read", last >= 0, "ffmpeg read no picture of the writer");
                        run.expect("accounted", missing <= writer.reported(), missing + " pictures never reached the reader, "
                                + writer.reported() + " reported as dropped");
                    }
                });
    }

    @TestFactory
    @DisplayName("a control either has the value set, for v4l2-ctl too, or the change throws (Linux)")
    Stream<DynamicTest> controls() throws Exception {
        return Check.of(CameraLiveTest.class).cases("control", List.of(new Case<>("linux/v4l2", "every-control",
                "SMALT_TEST_CAMERA_CONTROLS")), (variable, run) -> {
            LiveAudio.requireChangeable();
            var id = Skip.setting(variable, variable);
            Skip.unlessDevice(!id.isEmpty(), "camera-controls", variable + " names no camera");
            var before = SystemState.read();
            var camera = VideoDevices.camera(id);
            Skip.unlessDevice(camera.isPresent(), "camera-controls", id + " is not listed");
            try (var session = VideoDevices.openCapture(camera.get())) {
                ControlRules.takenOrRefused(run, id, session.controls());
            } finally {
                SystemState.unchanged(run, before);
            }
        });
    }
}
