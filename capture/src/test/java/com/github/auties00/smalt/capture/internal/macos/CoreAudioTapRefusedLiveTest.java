package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.audio.AudioPlaybackSession;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.testkit.Skip;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Refuses the System Audio Recording permission while a process tap waits for the answer, from the state of a hosted
 * runner whose permission database holds no decision, through {@code smalt.test.tapPermissionScript}. Like
 * {@link CoreAudioTapUnansweredLiveTest} it needs that state from the JVM's first tap and may leave CoreAudio busy, so
 * CI runs it alone after the suite, with {@code SMALT_TEST_TAP_REFUSED=true}.
 */
@Timeout(300)
@DisplayName("CoreAudio process tap refused while open (live)")
class CoreAudioTapRefusedLiveTest {
    @BeforeAll
    static void requireOptIn() {
        Skip.unless("true".equals(System.getenv("SMALT_TEST_TAP_REFUSED")), "opt-in:capture-tap-refused-open",
                "set SMALT_TEST_TAP_REFUSED=true in a process whose permission was never answered");
    }

    private static Thread play(AudioPlaybackSession player) {
        return Thread.ofPlatform().daemon().start(() -> {
            var samples = new float[player.periodFrames() * player.channels()];
            try {
                while (player.write(samples, 0, player.periodFrames()) == player.periodFrames()) {
                    Thread.onSpinWait();
                }
            } catch (InterruptedException exception) {
                // stopped
            } catch (CaptureException exception) {
                throw new AssertionError(exception);
            }
        });
    }

    private static void setPermission(String script, String decision) throws IOException, InterruptedException {
        var process = new ProcessBuilder("bash", script, decision).inheritIO().start();
        assertEquals(0, process.waitFor(), "the permission script failed");
    }

    @Test
    @DisplayName("a refusal while the session waits for the answer ends its reads with denied access")
    void refusedWhileWaiting() throws IOException, CaptureException, InterruptedException {
        var script = Skip.setting("smalt.test.tapPermissionScript", "SMALT_TEST_TAP_PERMISSION_SCRIPT");
        Skip.unless(!script.isEmpty(), "opt-in:capture-tap-refused",
                "set smalt.test.tapPermissionScript to a script that writes the permission decision");
        var part = Skip.setting("smalt.test.audioLoopback", "SMALT_TEST_AUDIO_LOOPBACK").split("\\|", -1)[0].toLowerCase(Locale.ROOT);
        AudioDevice.Output device = AudioDevices.outputs().stream().filter(output -> output.name().toLowerCase(Locale.ROOT).contains(part)).findFirst().orElseThrow();
        var permission = CoreAudio.tapPermission();
        assertTrue(permission != 0 && permission != CoreAudio.TAP_PERMISSION_DENIED, "permission " + permission);
        var player = AudioDevices.openPlayback(device, AudioStreamOptions.builder().bufferDuration(Duration.ofSeconds(1)).build());
        var writer = play(player);
        var tap = AudioDevices.openLoopback(device, AudioStreamOptions.forVoice());
        var frames = new AtomicLong();
        var failure = new AtomicReference<Throwable>();
        var reader = Thread.ofPlatform().daemon().start(() -> {
            var samples = new float[160];
            try {
                for (var count = 0; count >= 0; count = tap.read(samples, 0, 160)) {
                    frames.addAndGet(count);
                }
            } catch (InterruptedException exception) {
                // stopped
            } catch (CaptureException exception) {
                failure.set(exception);
            }
        });
        try {
            reader.join(3_000);
            assertTrue(reader.isAlive() && frames.get() == 0, "the read waits for the answer: " + frames.get() + " frames, " + failure.get());
            var refused = System.nanoTime();
            setPermission(script, "0");
            reader.join(15_000);
            var millis = (System.nanoTime() - refused) / 1_000_000;
            System.out.println("a read waiting for the permission ended " + millis + " ms after the refusal was written, after "
                               + frames.get() + " frames, with " + failure.get());
            assertFalse(reader.isAlive(), "the refusal ends the waiting read: " + frames.get() + " frames since");
            var denied = assertInstanceOf(CaptureException.AccessDenied.class, failure.get());
            assertTrue(denied.getMessage().contains("System Audio Recording"), denied.getMessage());
        } finally {
            tap.close();
            reader.join(5_000);
            setPermission(script, "none");
            var closer = Thread.ofPlatform().daemon().start(() -> {
                writer.interrupt();
                player.close();
            });
            closer.join(120_000);
            System.out.println("the player's close " + (closer.isAlive() ? "still blocks after 120 s" : "returned"));
        }
    }
}
