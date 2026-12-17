package com.github.auties00.smalt.desktop.sound;

import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.audio.AudioPlaybackSession;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.testkit.Skip;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.Line;
import javax.sound.sampled.LineEvent;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.Mixer;
import javax.sound.sampled.SourceDataLine;
import javax.sound.sampled.TargetDataLine;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers {@link SmaltMixerProvider}: the mixers of the capture devices of {@code smalt-capture} through
 * {@link AudioSystem}, the Java Sound contract of their mixers and target lines, recording from the default input,
 * and a tone played through a loopback pair of devices (named by {@code smalt.test.audioLoopback}, as
 * {@code AudioLoopbackLiveTest} of {@code smalt-capture} names it) captured back through a Smalt line, both from the
 * pair's input device and from the loopback of its output device. Tests that need a device skip with
 * {@code device:audio-input} or {@code device:audio-loopback} without one.
 */
@Timeout(60)
@DisplayName("Java Sound capture mixers")
class JavaSoundCaptureTest {
    static List<Mixer.Info> smaltInfos() {
        return Arrays.stream(AudioSystem.getMixerInfo()).filter(info -> info instanceof CaptureMixerInfo).toList();
    }

    static CaptureMixerInfo inputInfo(AudioDevice.Input device) {
        return smaltInfos().stream().map(CaptureMixerInfo.class::cast)
                .filter(info -> !info.loopback() && info.id().equals(device.id())).findFirst().orElseThrow();
    }

    static CaptureMixerInfo loopbackInfo(AudioDevice.Output device) {
        return smaltInfos().stream().map(CaptureMixerInfo.class::cast)
                .filter(info -> info.loopback() && info.id().equals(device.id())).findFirst().orElseThrow();
    }

    static Mixer anyMixer() {
        var infos = smaltInfos();
        Skip.unlessDevice(!infos.isEmpty(), "audio-input", "no audio device listed by smalt-capture");
        return AudioSystem.getMixer(infos.getFirst());
    }

    @Nested
    @DisplayName("provider")
    class Provider {
        @Test
        @DisplayName("lists a mixer per input device and per output loopback, as the same objects every time")
        void listing() throws CaptureException {
            var provider = new SmaltMixerProvider();
            var first = provider.getMixerInfo();
            var second = provider.getMixerInfo();
            var inputs = AudioDevices.inputs();
            var outputs = AudioDevices.outputs();
            assertEquals(inputs.size() + outputs.size(), first.length);
            for (var i = 0; i < first.length; i++) {
                var info = (CaptureMixerInfo) first[i];
                assertSame(info, second[i]);
                assertEquals(CaptureMixerInfo.VENDOR, info.getVendor());
                assertTrue(provider.isMixerSupported(info));
                assertSame(provider.getMixer(info), provider.getMixer(info));
                if (i < inputs.size()) {
                    assertFalse(info.loopback());
                    assertEquals(inputs.get(i).id(), info.id());
                    assertEquals(inputs.get(i).name(), info.getName());
                } else {
                    var output = outputs.get(i - inputs.size());
                    assertTrue(info.loopback());
                    assertEquals(output.id(), info.id());
                    assertEquals(output.name() + " (loopback)", info.getName());
                }
            }
            assertEquals(List.of(first), smaltInfos());
        }

        @Test
        @DisplayName("declines the infos of other providers")
        void foreign() {
            var provider = new SmaltMixerProvider();
            for (var info : AudioSystem.getMixerInfo()) {
                if (!(info instanceof CaptureMixerInfo)) {
                    assertFalse(provider.isMixerSupported(info), info.toString());
                    assertThrows(IllegalArgumentException.class, () -> provider.getMixer(info));
                }
            }
            var stale = new CaptureMixerInfo("not a device", "nothing", false, "0");
            assertThrows(IllegalArgumentException.class, () -> provider.getMixer(stale));
        }

        @Test
        @DisplayName("the null info names the mixer of the default input device")
        void defaultMixer() throws CaptureException {
            var input = AudioDevices.defaultInput();
            Skip.unlessDevice(input.isPresent(), "audio-input", "no input device");
            var mixer = new SmaltMixerProvider().getMixer(null);
            assertEquals(inputInfo(input.orElseThrow()), mixer.getMixerInfo());
        }
    }

    @Nested
    @DisplayName("formats")
    class Formats {
        @Test
        @DisplayName("a line records in the encodings of SampledAudio at whole rates from 1 kHz to 768 kHz")
        void records() {
            assertTrue(CaptureMixer.records(new AudioFormat(48_000, 16, 2, true, false)));
            assertTrue(CaptureMixer.records(new AudioFormat(AudioFormat.Encoding.PCM_FLOAT, 1_000, 64, 32, 256,
                    1_000, true)));
            assertTrue(CaptureMixer.records(new AudioFormat(AudioFormat.Encoding.ULAW, 8_000, 8, 1, 1, 8_000, false)));
            assertTrue(CaptureMixer.records(new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, AudioSystem.NOT_SPECIFIED,
                    24, AudioSystem.NOT_SPECIFIED, AudioSystem.NOT_SPECIFIED, AudioSystem.NOT_SPECIFIED, true)));
            assertFalse(CaptureMixer.records(new AudioFormat(999, 16, 1, true, false)));
            assertFalse(CaptureMixer.records(new AudioFormat(768_001, 16, 1, true, false)));
            assertFalse(CaptureMixer.records(new AudioFormat(44_100.5f, 16, 1, true, false)));
            assertFalse(CaptureMixer.records(new AudioFormat(48_000, 16, 33, true, false)));
            assertFalse(CaptureMixer.records(new AudioFormat(new AudioFormat.Encoding("OPUS"), 48_000, 16, 2, 4,
                    48_000, false)));
            assertFalse(CaptureMixer.records(new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, 48_000, 16, 2, 6,
                    48_000, false)));
        }
    }

    @Nested
    @DisplayName("mixer")
    class MixerContract {
        @Test
        @DisplayName("has target data lines only, which are not synchronized")
        void lines() throws LineUnavailableException {
            var mixer = anyMixer();
            assertEquals(0, mixer.getSourceLineInfo().length);
            var targets = mixer.getTargetLineInfo();
            assertEquals(1, targets.length);
            assertEquals(TargetDataLine.class, targets[0].getLineClass());
            var pcm = new AudioFormat(16_000, 16, 1, true, false);
            var target = new DataLine.Info(TargetDataLine.class, pcm);
            assertTrue(mixer.isLineSupported(target));
            assertTrue(mixer.isLineSupported(new Line.Info(TargetDataLine.class)));
            assertTrue(mixer.isLineSupported(new DataLine.Info(TargetDataLine.class,
                    new AudioFormat(AudioFormat.Encoding.PCM_FLOAT, 96_000, 32, 6, 24, 96_000, true))));
            var source = new DataLine.Info(SourceDataLine.class, pcm);
            assertFalse(mixer.isLineSupported(source));
            assertEquals(0, mixer.getSourceLineInfo(source).length);
            assertEquals(0, mixer.getTargetLineInfo(source).length);
            assertEquals(1, mixer.getTargetLineInfo(target).length);
            assertThrows(IllegalArgumentException.class, () -> mixer.getLine(source));
            assertEquals(AudioSystem.NOT_SPECIFIED, mixer.getMaxLines(target));
            assertEquals(0, mixer.getMaxLines(source));
            var line = (TargetDataLine) mixer.getLine(target);
            assertEquals(pcm, line.getFormat());
            assertFalse(line.isOpen());
            assertEquals(AudioSystem.NOT_SPECIFIED, line.getBufferSize());
            assertEquals(0, line.read(new byte[4], 0, 4));
            assertFalse(mixer.isSynchronizationSupported(new Line[]{line}, true));
            assertThrows(IllegalArgumentException.class, () -> mixer.synchronize(new Line[]{line}, true));
            assertEquals(0, mixer.getControls().length);
            assertEquals(0, line.getControls().length);
        }

        @Test
        @DisplayName("sends its open and close events")
        void events() throws LineUnavailableException {
            var mixer = anyMixer();
            var events = new CopyOnWriteArrayList<LineEvent.Type>();
            mixer.addLineListener(event -> events.add(event.getType()));
            mixer.open();
            assertTrue(mixer.isOpen());
            mixer.close();
            assertFalse(mixer.isOpen());
            assertEquals(List.of(LineEvent.Type.OPEN, LineEvent.Type.CLOSE), events);
        }
    }

    @Nested
    @DisplayName("recording")
    class Recording {
        @Test
        @DisplayName("a line of the default input records at the asked format, with events and positions")
        void defaultInput() throws Exception {
            var input = AudioDevices.defaultInput();
            Skip.unlessDevice(input.isPresent(), "audio-input", "no input device");
            var mixer = AudioSystem.getMixer(inputInfo(input.orElseThrow()));
            var format = new AudioFormat(16_000, 16, 1, true, false);
            var line = (TargetDataLine) mixer.getLine(new DataLine.Info(TargetDataLine.class, format));
            var events = new CopyOnWriteArrayList<LineEvent.Type>();
            line.addLineListener(event -> events.add(event.getType()));
            try {
                line.open(format, 16_000);
            } catch (LineUnavailableException exception) {
                // ALSA lists its default device on a machine without a sound card, where opening it finds no device
                Skip.unlessDevice(!(exception.getCause() instanceof CaptureException.DeviceUnavailable), "audio-input",
                        "the default input is not connected: " + exception.getCause().getMessage());
                throw exception;
            }
            try {
                assertTrue(line.isOpen());
                assertEquals(format.toString(), line.getFormat().toString());
                assertEquals(16_000, line.getBufferSize());
                assertArrayEquals(new Line[]{line}, mixer.getTargetLines());
                assertThrows(IllegalStateException.class, () -> line.open(new AudioFormat(8_000, 16, 1, true, false)));
                assertThrows(IllegalArgumentException.class, () -> line.read(new byte[3], 0, 3));
                line.start();
                assertTrue(line.isRunning());
                var bytes = new byte[8_000];
                assertEquals(bytes.length, line.read(bytes, 0, bytes.length));
                assertTrue(line.getLongFramePosition() >= 4_000, "frame position " + line.getLongFramePosition());
                assertTrue(line.getMicrosecondPosition() >= 250_000);
                line.stop();
                assertFalse(line.isRunning());
                var held = line.available();
                assertEquals(held, line.read(new byte[held + 2_000], 0, held + 2_000));
                line.flush();
                assertEquals(0, line.available());
            } finally {
                line.close();
            }
            assertFalse(line.isOpen());
            assertEquals(0, mixer.getTargetLines().length);
            assertEquals(List.of(LineEvent.Type.OPEN, LineEvent.Type.START, LineEvent.Type.STOP,
                    LineEvent.Type.CLOSE), events);
        }
    }

    @Nested
    @DisplayName("loopback pair")
    class LoopbackPair {
        private record Pair(AudioDevice.Output output, AudioDevice.Input input) {
        }

        private static Pair pair() throws CaptureException {
            var spec = Skip.setting("smalt.test.audioLoopback", "SMALT_TEST_AUDIO_LOOPBACK");
            var parts = spec.split("\\|", -1);
            Optional<AudioDevice.Output> output = Optional.empty();
            Optional<AudioDevice.Input> input = Optional.empty();
            if (parts.length == 2) {
                output = find(AudioDevices.outputs(), parts[0]);
                input = find(AudioDevices.inputs(), parts[1]);
            }
            Skip.unlessDevice(output.isPresent() && input.isPresent(), "audio-loopback",
                    "no loopback pair " + (spec.isEmpty() ? "(set -Dsmalt.test.audioLoopback=<output>|<input>)"
                            : spec));
            return new Pair(output.orElseThrow(), input.orElseThrow());
        }

        /** Finds the device whose id is the part, or else the first whose name contains it, ignoring case. */
        private static <D extends AudioDevice> Optional<D> find(List<D> devices, String part) {
            if (part.isEmpty()) {
                return Optional.empty();
            }
            var byId = devices.stream().filter(device -> device.id().equals(part)).findFirst();
            return byId.isPresent() ? byId : devices.stream()
                    .filter(device -> device.name().toLowerCase(Locale.ROOT).contains(part.toLowerCase(Locale.ROOT)))
                    .findFirst();
        }

        /** Plays a 1 kHz tone on a session until interrupted. */
        private static Thread play(AudioPlaybackSession session, AtomicReference<Throwable> failure) {
            return Thread.ofPlatform().daemon().start(() -> {
                var position = 0L;
                var frames = session.periodFrames();
                var channels = session.channels();
                var samples = new float[frames * channels];
                try {
                    while (!Thread.currentThread().isInterrupted()) {
                        for (var i = 0; i < frames; i++) {
                            var value = (float) (0.5 * Math.sin(2 * Math.PI * 1_000 * (position + i)
                                    / session.sampleRate()));
                            Arrays.fill(samples, i * channels, (i + 1) * channels, value);
                        }
                        if (session.write(samples, 0, frames) < frames) {
                            return;
                        }
                        position += frames;
                    }
                } catch (InterruptedException exception) {
                    // stopped
                } catch (Throwable throwable) {
                    failure.set(throwable);
                }
            });
        }

        /** Returns the power of 1 kHz relative to the total power of a mono signal (Goertzel). */
        private static double toneRatio(float[] mono, int rate) {
            var coefficient = 2 * Math.cos(2 * Math.PI * 1_000 / rate);
            double s1 = 0;
            double s2 = 0;
            double energy = 0;
            for (var sample : mono) {
                var s0 = sample + coefficient * s1 - s2;
                s2 = s1;
                s1 = s0;
                energy += sample * sample;
            }
            var power = s1 * s1 + s2 * s2 - coefficient * s1 * s2;
            return energy == 0 ? 0 : 2 * power / (mono.length * energy);
        }

        /**
         * Records until the tone arrives, at most five seconds, and half a second more: a process tap of macOS may
         * deliver silence when it starts, and a loopback driver such as VB-Audio Virtual Cable stale blocks of an
         * earlier tone, as AudioLoopbackLiveTest of smalt-capture describes.
         */
        private static void awaitTone(TargetDataLine line, AudioFormat format) throws Exception {
            var bytes = new byte[4_800 * format.getFrameSize()];
            var planes = new float[format.getChannels()][4_800];
            var blocks = 0;
            var ratio = 0.0;
            do {
                assertTrue(blocks < 50, "no 1 kHz tone in five seconds; it holds " + ratio + " of the last 100 ms");
                assertEquals(bytes.length, line.read(bytes, 0, bytes.length));
                SampledAudio.read(bytes, 0, 4_800, format, planes, 0);
                ratio = toneRatio(planes[0], 48_000);
                blocks++;
            } while (ratio <= 0.9);
            System.out.println("the tone arrived in block " + blocks + " of 100 ms");
            for (var block = 0; block < 5; block++) {
                assertEquals(bytes.length, line.read(bytes, 0, bytes.length));
            }
        }

        /** Records the tone through a Smalt mixer's line in big-endian 32-bit floats at 48 kHz stereo. */
        private static void assertRecordsTone(Pair pair, Mixer.Info info) throws Exception {
            var failure = new AtomicReference<Throwable>();
            var format = new AudioFormat(AudioFormat.Encoding.PCM_FLOAT, 48_000, 32, 2, 8, 48_000, true);
            try (var player = AudioDevices.openPlayback(pair.output(), AudioStreamOptions.defaults());
                 var line = (TargetDataLine) AudioSystem.getMixer(info)
                         .getLine(new DataLine.Info(TargetDataLine.class, format))) {
                var thread = play(player, failure);
                try {
                    line.open(format, 48_000 * 8);
                    line.start();
                    awaitTone(line, format);
                    var bytes = new byte[48_000 * 8 / 2];
                    assertEquals(bytes.length, line.read(bytes, 0, bytes.length));
                    var planes = new float[2][bytes.length / 8];
                    SampledAudio.read(bytes, 0, planes[0].length, format, planes, 0);
                    var ratio = toneRatio(planes[0], 48_000);
                    assertTrue(ratio > 0.9, "1 kHz holds " + ratio + " of the power captured through " + info);
                } finally {
                    thread.interrupt();
                    thread.join();
                }
            }
            if (failure.get() != null) {
                throw new AssertionError("playback failed", failure.get());
            }
        }

        @Test
        @DisplayName("a line of the pair's input records the tone played on its output")
        void input() throws Exception {
            var pair = pair();
            assertRecordsTone(pair, inputInfo(pair.input()));
        }

        @Test
        @DisplayName("a line of the output's loopback mixer records the tone played on it")
        void loopback() throws Exception {
            var pair = pair();
            var info = loopbackInfo(pair.output());
            assertNotNull(info);
            assertRecordsTone(pair, info);
        }
    }

    @Test
    @DisplayName("a line of a device that is no longer listed is unavailable")
    void unavailable() {
        var device = new AudioDevice.Input("smalt-test-missing-device", "missing", false, List.of());
        var mixer = new CaptureMixer(new CaptureMixerInfo(device.id(), device.name(), false, "0"), device);
        var line = new CaptureLine(mixer, new AudioFormat(16_000, 16, 1, true, false));
        assertThrows(LineUnavailableException.class, line::open);
        assertFalse(line.isOpen());
    }
}
