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

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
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
                        // a second reader of the same pictures, which also says how the kernel numbers what it hands out
                        var beside = new java.util.concurrent.CompletableFuture<Second>();
                        Thread.ofPlatform().daemon().start(() -> {
                            try {
                                beside.complete(second(path, FRAMES));
                            } catch (Exception failure) {
                                beside.completeExceptionally(failure);
                            }
                        });
                        var output = run.judge(Oracle.Tool.FFMPEG, "-nostdin", "-v", "error", "-f", "v4l2", "-i", path,
                                "-frames:v", Integer.toString(FRAMES), "-f", "rawvideo", "-pix_fmt", "gray", "-");
                        var written = writer.written();
                        var besides = beside.get(60, java.util.concurrent.TimeUnit.SECONDS);
                        // and alone
                        var alone = second(path, 200);
                        stop[0] = true;
                        feeder.join();
                        var numbers = numbers(output, FastWriter.WIDTH * FastWriter.HEIGHT);
                        var gaps = FastWriter.gaps(numbers);
                        var missing = gaps.stream().filter(gap -> gap > 0).mapToInt(Integer::intValue).sum();
                        run.measure("steps", gaps.toString());
                        run.measure("read", numbers.size() + " of " + written + " written until then");
                        run.measure("missing", missing);
                        run.measure("reported", writer.reported());
                        run.measure("written", writer.written());
                        run.measure("second.beside", besides.toString());
                        run.measure("second.alone", alone.toString());
                        run.expect("read", !numbers.isEmpty(), "ffmpeg read no picture of the writer");
                        run.expect("accounted", missing <= writer.reported(), missing + " pictures never reached the reader, "
                                + writer.reported() + " reported as dropped");
                        // what the kernel hands out in order shows every picture, or the session lost one without a word
                        for (var second : List.of(besides, alone)) {
                            run.expect("second-reader", second.read > 0, "v4l2-ctl read no picture of the writer: " + second);
                            run.expect("second-accounted", second.painted <= second.kernel + writer.reported(), "painted numbers are"
                                    + " missing that the kernel counts as handed out: " + second);
                        }
                    }
                });
    }

    /** Returns the numbers painted in pictures: they count modulo 200, and the first may be buffers the driver never filled. */
    private static List<Integer> numbers(byte[] pictures, int size) {
        var numbers = new ArrayList<Integer>();
        for (var frame = 0; frame < pictures.length / size; frame++) {
            var luma = pictures[frame * size] & 0xFF;
            if (luma >= 16) {
                numbers.add(luma - 16);
            }
        }
        return numbers;
    }

    /**
     * What v4l2-ctl read.
     *
     * @param read how many pictures with a number
     * @param kernel how many numbers of the kernel are missing between them
     * @param painted how many painted numbers are missing
     * @param said the steps, for the report
     */
    private record Second(int read, long kernel, int painted, String said) {
    }

    /** Reads pictures with v4l2-ctl: the numbers painted in them, and those the kernel gives them. */
    private static Second second(String path, int count) throws Exception {
        var file = java.nio.file.Files.createTempFile("camera", ".yuv");
        try {
            var said = SystemState.run("v4l2-ctl", "-d", path, "--stream-mmap=4", "--stream-count=" + count, "--stream-to=" + file, "--verbose");
            var painted = numbers(java.nio.file.Files.readAllBytes(file), FastWriter.WIDTH * FastWriter.HEIGHT * 3 / 2);
            var gaps = FastWriter.gaps(painted);
            var kernel = Pattern.compile("dqbuf:.*?seq: *(\\d+)").matcher(said).results().map(found -> Long.parseLong(found.group(1)))
                    .toList();
            return new Second(painted.size(), missing(kernel), gaps.stream().filter(gap -> gap > 0).mapToInt(Integer::intValue).sum(),
                    "painted steps " + gaps + ", kernel's numbers " + (kernel.isEmpty() ? "none: " + said.substring(0, Math.min(400,
                            said.length())) : kernel.getFirst() + " to " + kernel.getLast()));
        } finally {
            java.nio.file.Files.delete(file);
        }
    }

    private static long missing(List<Long> numbers) {
        var missing = 0L;
        for (var at = 1; at < numbers.size(); at++) {
            missing += Math.max(0, numbers.get(at) - numbers.get(at - 1) - 1);
        }
        return missing;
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
                // the kernel's own values, past the session
                var controls = session.controls();
                ControlRules.takenOrRefused(run, id, controls, control -> SystemState.control(id, control, controls));
            } finally {
                SystemState.unchanged(run, before);
            }
        });
    }
}
