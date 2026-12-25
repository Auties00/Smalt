package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.ScreenCaptureOptions;
import com.github.auties00.smalt.capture.VideoCaptureSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.harness.sim.SimWindows;
import com.github.auties00.smalt.capture.harness.sim.VirtualTime;
import com.github.auties00.smalt.capture.internal.CaptureArea;
import com.github.auties00.smalt.capture.internal.FrameExchange;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.image.ColorInfo;

import java.lang.foreign.MemorySegment;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/** Runs the thread of a Windows screen session over a grabber that answers as a script says. */
public final class ScreenWorkerScenario implements Supplier<Map<String, Object>> {
    private final String name;

    private final Map<String, Object> result = new LinkedHashMap<>();

    /** The pictures the grabbers painted, by number, with their times. */
    private final List<Long> painted = new ArrayList<>();

    private final List<String> configured = new ArrayList<>();

    private int opened;

    private int closed;

    private int asked;

    /** The largest difference between a stamp and the time its picture was painted, in microseconds. */
    private long stampError;

    /** The largest time between a stamp and the read of its picture, a repeated one among them, in microseconds. */
    private long stampAge;

    public ScreenWorkerScenario(String name) {
        this.name = name;
        // without a sound service the thread of a session would not get its apartment
        SimWindows.add("speakers", true);
    }

    @Override
    public Map<String, Object> get() {
        try {
            switch (name) {
                case "moving" -> run(_ -> ScreenGrabber.Result.CHANGED, 0);
                case "resting" -> run(tick -> tick % 50 == 0 ? ScreenGrabber.Result.CHANGED : ScreenGrabber.Result.UNCHANGED, 0);
                case "fallback" -> run(tick -> tick == 100 ? ScreenGrabber.Result.FALLBACK : ScreenGrabber.Result.CHANGED, 0);
                case "ended" -> run(tick -> tick == 100 ? ScreenGrabber.Result.ENDED : ScreenGrabber.Result.CHANGED, 0);
                case "failed" -> run(tick -> tick == 100 ? null : ScreenGrabber.Result.CHANGED, 0);
                case "slow-reader" -> run(_ -> ScreenGrabber.Result.CHANGED, 200);
                default -> throw new IllegalArgumentException(name);
            }
        } catch (CaptureException | InterruptedException failure) {
            throw new IllegalStateException(failure);
        }
        return result;
    }

    /** Creates a grabber; the interface is sealed, but for the classes of a simulated world. */
    private ScreenGrabber grabber(IntFunction<ScreenGrabber.Result> script) {
        var ticks = new int[1];
        opened++;
        return (ScreenGrabber) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{ScreenGrabber.class},
                (_, method, arguments) -> switch (method.getName()) {
                    case "width" -> 320;
                    case "height" -> 240;
                    case "configure" -> {
                        var area = (CaptureArea) arguments[0];
                        configured.add(area.x() + "," + area.y() + "," + area.width() + "," + area.height());
                        yield null;
                    }
                    case "grab" -> {
                        asked++;
                        var answer = script.apply(ticks[0]++);
                        if (answer == null) {
                            throw new CaptureException.DeviceFailure("grab", "the scripted failure");
                        }
                        if (answer == ScreenGrabber.Result.CHANGED) {
                            var picture = (YuvPicture) arguments[0];
                            Arrays.fill(picture.y(), (byte) painted.size());
                            Arrays.fill(picture.u(), (byte) (painted.size() >> 8));
                            painted.add(VirtualTime.elapsed() / 1_000);
                        }
                        yield answer;
                    }
                    case "close" -> {
                        closed++;
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private void run(IntFunction<ScreenGrabber.Result> script, int pauseMillis) throws CaptureException, InterruptedException {
        var options = ScreenCaptureOptions.builder().frameRate(30).region(10, 20, 64, 48).build();
        var screen = new CaptureDevice.Screen("screen", "the scripted screen", 0, 0, 320, 240, true);
        var began = VirtualTime.elapsed() / 1_000;
        var capture = ScreenCapture.<YuvPicture, VideoCaptureSession.Frame>start(screen, MemorySegment.NULL, options,
                () -> grabber(script), () -> grabber(_ -> ScreenGrabber.Result.CHANGED), ScreenGrabber::grab,
                (width, height) -> new FrameExchange(width, height, ColorInfo.BT601_LIMITED));
        var numbers = new ArrayList<Integer>();
        var failures = new ArrayList<String>();
        var ends = new int[1];
        var latest = new long[1];
        Thread.ofPlatform().daemon().start(() -> {
            var stamp = -1L;
            while (ends[0] < 3 && failures.size() < 3) {
                try {
                    var frame = capture.take();
                    if (frame == null) {
                        ends[0]++;
                        continue;
                    }
                    var number = frame.picture().y()[0] & 0xFF | (frame.picture().u()[0] & 0xFF) << 8;
                    // a picture that comes again is old by right
                    var fresh = numbers.isEmpty() || numbers.getLast() != number;
                    numbers.add(number);
                    if (ends[0] == 0) {
                        stampAge = Math.max(stampAge, VirtualTime.elapsed() / 1_000 - began - frame.timestampMicros());
                    }
                    if (frame.timestampMicros() <= stamp) {
                        failures.add("time stood still");
                    }
                    stamp = frame.timestampMicros();
                    if (fresh && number < painted.size() && ends[0] == 0) {
                        latest[0] = Math.max(latest[0], VirtualTime.elapsed() / 1_000 - painted.get(number));
                        stampError = Math.max(stampError, Math.abs(painted.get(number) - began - stamp));
                    }
                    if (pauseMillis > 0) {
                        Thread.sleep(pauseMillis);
                    }
                } catch (CaptureException failure) {
                    failures.add(failure.getClass().getSimpleName());
                } catch (InterruptedException impossible) {
                    throw new AssertionError(impossible);
                }
            }
        });
        VirtualTime.advance(Duration.ofSeconds(10));
        result.put("asked", asked);
        result.put("opened", opened);
        result.put("stampError", stampError);
        result.put("stampAge", stampAge);
        result.put("painted", painted.size());
        result.put("delivered", numbers.size());
        result.put("distinct", (int) numbers.stream().distinct().count());
        result.put("rising", numbers.equals(numbers.stream().sorted().toList()));
        result.put("last", numbers.isEmpty() ? -1 : numbers.getLast());
        result.put("oldestMicros", latest[0]);
        result.put("failures", List.copyOf(failures));
        result.put("ends", ends[0]);
        result.put("configured", List.copyOf(configured));
        result.put("size", capture.width() + "x" + capture.height());
        capture.close();
        result.put("closed", closed);
    }
}
