# smalt-capture

> Camera, screen, window and microphone capture, and speaker playback.

[← Back to Smalt](../README.md) · [Javadoc](https://javadoc.io/doc/com.github.auties00/smalt-capture)

## At a glance

- `VideoDevices` lists and opens cameras, screens and application windows. Every frame is an 8-bit YUV 4:2:0 `YuvPicture`, or a 10-bit HDR10 `Yuv16Picture` from `openHdrCapture`.
- Screen and window captures can scale to an output size, leave windows out, and record the sound with the picture.
- Pick a camera's pixel format (4:2:0, 4:2:2, Bayer, gray/IR, 10-bit, MJPEG, H.264, HEVC), or receive its MJPEG, H.264 or HEVC stream undecoded.
- `AudioDevices` records microphones, plays to speakers, records what a speaker plays (loopback) or what one app plays (process loopback), turns on the OS's voice processing, and sets device volume and mute.
- Feed a virtual camera that other apps open as a camera: a `v4l2loopback` node on Linux, the sink of a camera extension (OBS Studio's, for one) on macOS.
- Adjust 18 camera controls, such as exposure, focus, zoom, iris and the privacy shutter, take photos, see where a camera sits, and listen for devices coming and going.
- Runs on Windows 10+, macOS 12+ (audio from 11) and Linux on x86-64, AArch64 or RISC-V 64. No native library is bundled.
- Depends on [smalt-core](../core/README.md#at-a-glance), which supplies `YuvPicture` and `AudioBuffer`, and [smalt-image](../image/README.md#at-a-glance), which decodes MJPEG cameras.
- Device failures are the checked, sealed `CaptureException`: `DeviceUnavailable`, `DeviceBusy`, `AccessDenied`, `Unsupported` and `DeviceFailure` (with the OS call and its error code). A method that waits for a device or a permission prompt declares `InterruptedException`.
- The only Smalt module that calls native code: launch with `--enable-native-access=com.github.auties00.smalt.capture` (see [Install](#install)).

## Install

```xml
<dependency>
    <groupId>com.github.auties00</groupId>
    <artifactId>smalt-capture</artifactId>
</dependency>
```

The version comes from the BOM: see [Install](../README.md#install) for the BOM import and Gradle.
On the module path, add `requires com.github.auties00.smalt.capture;` to your `module-info.java`.

Launch with `--enable-native-access=com.github.auties00.smalt.capture` on the module path, or `--enable-native-access=ALL-UNNAMED` on the class path.
The module reaches the OS through Java's Foreign Function & Memory API (`java.lang.foreign`).

- Without the flag, the JVM prints a warning once and capture still works.
- With `--illegal-native-access=deny` and no grant, every device listing and opening throws `CaptureException.Unsupported` naming the flag, and video device listeners hear nothing.

### Before you run

| OS | What you need |
|---|---|
| Windows | N editions: the Media Feature Pack, or there are no cameras |
| macOS | Camera and Screen Recording permission for the app that launches Java |
| macOS loopback | macOS 14.2+ and the System Audio Recording permission |
| Windows process loopback | build 20348+ (Windows 11, Windows Server 2022) |
| Linux | The client libraries below; a missing one turns off only its feature |

<details>
<summary><b>Linux libraries</b></summary>

| Library | Needed for |
|---|---|
| `libX11.so.6` | X11 screens and windows |
| `libXext.so.6` | Faster X11 screen reads (MIT-SHM) |
| `libXrandr.so.2` | X11 monitors |
| `libXcomposite.so.1` | Windows covered by other windows |
| `libXfixes.so.3` | The pointer in X11 captures |
| `libpipewire-0.3.so.0` | Wayland screens and windows, `libcamera` cameras, cameras in a Flatpak or Snap sandbox |
| `libasound.so.2` | ALSA audio devices |
| `libpulse.so.0` | PulseAudio or PipeWire devices, loopback, process loopback, voice processing, volume |

</details>

## Examples

### List cameras, screens and microphones

Each device has an `id()` to open it later and a `name()` to show.

```java
for (var camera : VideoDevices.cameras()) {
    System.out.println("camera: " + camera.name());
}
for (var screen : VideoDevices.screens()) {
    System.out.println("screen: " + screen.name() + " " + screen.width() + "x" + screen.height());
}
for (var microphone : AudioDevices.inputs()) {
    System.out.println("microphone: " + microphone.name());
}
```

### Take a photo with the default camera

`read()` blocks until the next frame and returns null once the device stops.

```java
var camera = VideoDevices.defaultCamera().orElseThrow();
try (var session = VideoDevices.openCapture(camera)) {
    var frame = Objects.requireNonNull(session.read(), "the camera stopped");
    Files.write(Path.of("photo.png"), Images.encode(frame.picture(), ImageFormat.PNG));
}
```

### Take a screenshot

Open the primary screen at 1 frame per second and keep the first frame.

```java
var screen = VideoDevices.primaryScreen().orElseThrow();
try (var session = VideoDevices.openCapture(screen, 1)) {
    var frame = Objects.requireNonNull(session.read(), "the screen share ended");
    Files.write(Path.of("screen.png"), Images.encode(frame.picture(), ImageFormat.PNG));
}
```

### Capture part of a window

`ScreenCaptureOptions` picks the frame rate, a region in window pixels, and whether to draw the pointer.

```java
var window = VideoDevices.windows().stream().findFirst().orElseThrow(); // front to back
var options = ScreenCaptureOptions.builder()
        .frameRate(30)
        .region(0, 0, Math.max(2, window.width() / 2), window.height())
        .cursor(false)
        .build();
try (var session = VideoDevices.openCapture(window, options)) {
    for (int i = 0; i < 90; i++) { // 3 seconds
        var frame = session.read();
        if (frame == null) break; // the window closed
        if (i % 30 != 0) continue;
        Files.write(Path.of("window-" + i + ".png"), Images.encode(frame.picture(), ImageFormat.PNG));
    }
}
```

### Record a screen with its sound, scaled to 720p

`audio()` delivers the sound on the clock of the frames; read it from a second thread.

```java
var screen = VideoDevices.primaryScreen().orElseThrow();
var options = ScreenCaptureOptions.builder()
        .outputSize(1280, 720)
        .capturesAudio(true)
        .excludesCurrentProcessAudio(true) // leave out what this app plays
        .build();
try (var session = VideoDevices.openCapture(screen, options)) {
    var sound = session.audio().orElseThrow();
    Thread.ofPlatform().start(() -> record(sound)); // AudioCaptureSession reads, as below
    for (var frame = session.read(); frame != null; frame = session.read()) {
        encode(frame.picture(), frame.timestampMicros());
    }
}
```

### Capture an HDR desktop

The frames are 10-bit BT.2100 PQ (HDR10), ready for an HDR encoder.

```java
var screen = VideoDevices.primaryScreen().orElseThrow();
try (var session = VideoDevices.openHdrCapture(screen, ScreenCaptureOptions.defaults())) {
    var frame = Objects.requireNonNull(session.read(), "the screen is gone");
    Yuv16Picture picture = frame.picture(); // HdrCaptureSession.COLOR: BT.2020, PQ, limited range
}
```

### Let the user pick a window, and remember the choice

On Wayland the desktop's dialog picks the window. Keep the session's restore token to skip the dialog next time.

```java
var options = ScreenCaptureOptions.builder()
        .persistence(ScreenCaptureOptions.Persistence.UNTIL_REVOKED);
savedToken.ifPresent(options::restoreToken); // from an earlier run, if any
try (var session = VideoDevices.openPickedWindowCapture(options.build())) {
    session.restoreToken().ifPresent(token -> save(token)); // replaces the old token
    var frame = Objects.requireNonNull(session.read(), "the share ended");
    Files.write(Path.of("window.png"), Images.encode(frame.picture(), ImageFormat.PNG));
}
```

### Set a camera mode and white balance

Pick one of the camera's own modes: opening a mode it does not list throws `CaptureException.Unsupported`.

```java
var camera = VideoDevices.defaultCamera().orElseThrow();
var mode = camera.modes().stream()
        .filter(m -> m.height() == 720)
        .findFirst()
        .orElseThrow();
try (var session = VideoDevices.openCapture(camera, mode)) {
    var controls = session.controls();
    controls.capability(CameraControl.WHITE_BALANCE) // macOS: automatic or locked only, no range
            .flatMap(CameraControls.Capability::range)
            .filter(range -> range.accepts(5000))
            .ifPresent(range -> controls.set(CameraControl.WHITE_BALANCE, 5000)); // kelvin
}
```

### Choose the format a camera sends

Each mode names a `CameraPixelFormat`; leave it out (`CaptureMode.of(w, h, fps)`) and the session picks the cheapest to convert.

```java
var camera = VideoDevices.defaultCamera().orElseThrow();
System.out.println(camera.name() + " sits " + camera.position()); // FRONT, BACK, EXTERNAL or UNKNOWN
var mjpeg = camera.modes().stream()
        .filter(m -> m.format() == CameraPixelFormat.MJPEG && m.height() == 1080)
        .findFirst()
        .orElseThrow();
try (var session = VideoDevices.openCapture(camera, mjpeg)) { // decoded to 4:2:0
    var frame = Objects.requireNonNull(session.read(), "the camera stopped");
    Files.write(Path.of("frame.png"), Images.encode(frame.picture(), ImageFormat.PNG));
}
```

### Record a camera's H.264 stream without re-encoding

A compressed session hands each frame on as a core `Packet`, Annex B for H.264 and HEVC, timed in microseconds.

```java
var camera = VideoDevices.defaultCamera().orElseThrow();
var h264 = camera.modes().stream()
        .filter(m -> m.format() == CameraPixelFormat.H264)
        .findFirst()
        .orElseThrow();
try (var session = VideoDevices.openCompressedCapture(camera, h264);
     var out = Files.newOutputStream(Path.of("camera.h264"))) {
    for (var i = 0; i < 300; i++) { // 10 seconds at 30 fps
        var packet = session.read();
        if (packet == null) break; // the camera stopped
        out.write(packet.data());
    }
}
```

### Take a photo

`capturePhoto` opens the camera at its largest decodable mode and returns a picture you own.

```java
var camera = VideoDevices.defaultCamera().orElseThrow();
var photo = VideoDevices.capturePhoto(camera);
Files.write(Path.of("photo.png"), Images.encode(photo, ImageFormat.PNG));
```

### Record the microphone to WAV

Capture sessions hand out core `AudioBuffer`s, so core's `AudioWriter` can store them directly.

```java
var microphone = AudioDevices.defaultInput().orElseThrow();
try (var session = AudioDevices.openCapture(microphone);
     var output = MediaSink.of(Path.of("memo.wav"));
     var writer = AudioWriter.open(output, OutputContainer.WAV,
             AudioWriterOptions.of(session.sampleRate(), session.layout()))) {
    long limit = session.sampleRate() * 5L; // 5 seconds
    long frames = 0;
    for (var chunk = session.read(); chunk != null && frames < limit; chunk = session.read()) {
        writer.write(chunk);
        frames += chunk.frames();
    }
    writer.finish();
    output.finish();
}
```

### Record what the speakers play

A loopback session captures the mix of every app on an output; its reads wait while nothing plays.

```java
var speakers = AudioDevices.defaultOutput().orElseThrow();
try (var loopback = AudioDevices.openLoopback(speakers);
     var output = MediaSink.of(Path.of("system.wav"));
     var writer = AudioWriter.open(output, OutputContainer.WAV,
             AudioWriterOptions.of(loopback.sampleRate(), loopback.layout()))) {
    long limit = loopback.sampleRate() * 5L; // 5 seconds of sound
    long frames = 0;
    for (var chunk = loopback.read(); chunk != null && frames < limit; chunk = loopback.read()) {
        writer.write(chunk);
        frames += chunk.frames();
    }
    writer.finish();
    output.finish();
}
```

### Record one app, or everything but this app

A process loopback records the sound of a process and its children (`INCLUDE_TREE`), or of every other process (`EXCLUDE_TREE`).

```java
var browser = ProcessHandle.of(browserPid).orElseThrow();
try (var app = AudioDevices.openProcessLoopback(browser, ProcessLoopbackMode.INCLUDE_TREE);
     var others = AudioDevices.openProcessLoopback(ProcessHandle.current(), ProcessLoopbackMode.EXCLUDE_TREE)) {
    var chunk = app.read(); // what the browser plays, on every output
}
```

### Talk with the OS's echo cancellation

`voiceProcessing(true)` asks the OS for its call processing: echo cancellation, noise suppression and gain control. Whether the OS's echo canceller runs depends on the device and the system; the session's `voiceProcessing()` tells, and can change while the session runs.

```java
var options = AudioStreamOptions.forVoice().toBuilder().voiceProcessing(true).build();
try (var microphone = AudioDevices.openCapture(AudioDevices.defaultInput().orElseThrow(), options)) {
    var frame = new short[160];
    while (microphone.read(frame, 0, 160) == 160) {
        if (microphone.voiceProcessing() != VoiceProcessingState.APPLIED) {
            cancelEcho(frame); // the OS cancels no echo here: run the app's own canceller
        }
        encode(frame); // 10 ms of 16 kHz mono
    }
}
```

### Feed a virtual camera

Other apps see the device as a camera and receive each picture; the caller paces the writes.

```java
var camera = VideoDevices.virtualCameras().getFirst(); // v4l2loopback, or a camera extension's sink
try (var session = VideoDevices.openVirtualCamera(camera, 1280, 720, new Rational(30, 1))) {
    for (var picture : pictures) { // 8-bit 4:2:0, 1280x720
        session.write(picture);
        Thread.sleep(33);
    }
}
```

### Set the volume of a device

```java
var speakers = AudioDevices.defaultOutput().orElseThrow();
float level = AudioDevices.volume(speakers);   // 0..1, as the OS volume slider shows it
AudioDevices.setVolume(speakers, level / 2);
AudioDevices.setMuted(speakers, false);
```

### Play a tone to the speakers

`write` takes interleaved samples in [-1, 1] and blocks only while the queue is full; `drain()` waits for playback.

```java
var speaker = AudioDevices.defaultOutput().orElseThrow();
try (var session = AudioDevices.openPlayback(speaker)) {
    int rate = session.sampleRate(), channels = session.channels();
    var samples = new float[rate * channels]; // 1 second
    for (int i = 0; i < rate; i++) {
        var value = (float) (0.2 * StrictMath.sin(2 * StrictMath.PI * 440 * i / rate));
        Arrays.fill(samples, i * channels, (i + 1) * channels, value);
    }
    session.write(samples, 0, rate);
    session.drain();
}
```

## Formats

Video sessions deliver 8-bit YUV 4:2:0 pictures with even sizes (10-bit for HDR screens); audio sessions read and write float or 16-bit PCM.

| Device | Capture | Playback | Notes |
|---|:-:|:-:|---|
| Camera | ✅ | ➖ | Size, frame rate and pixel format from a `CaptureMode`; 18 controls; photos |
| Camera, compressed | ✅ | ➖ | MJPEG, H.264 or HEVC passed through undecoded |
| Screen | ✅ | ➖ | Integer or fractional rate, region, output size, pointer on or off, windows left out, sound |
| Screen, HDR | ✅ | ➖ | 10-bit BT.2100 PQ; Windows and macOS 15+ |
| Application window | ✅ | ➖ | Region, output size, the application's sound; keeps capturing when moved; on Wayland, picked by the user in the desktop's dialog |
| Microphone | ✅ | ➖ | 1000-768000 Hz, 1-32 channels; converted in shared mode |
| Speaker | ➖ | ✅ | Blocking writes; `drain()` waits for playback |
| Speaker loopback | ✅ | ➖ | Mix of every app; shared mode only |
| Process loopback | ✅ | ➖ | One process tree, or every process but one tree; shared mode only |
| Virtual camera | ➖ | ✅ | 8-bit 4:2:0 pictures out to a camera device of Linux (`v4l2loopback`) or macOS (camera extension sink) |

✅ supported · ❌ not supported · ➖ not applicable

Shared mode mixes with other apps; exclusive mode takes the device, at one of its `formats()` only.

<details>
<summary><b>Video sessions in detail</b></summary>

- **Frames:** `read()` returns a `Frame(picture, timestampMicros)`, or null once the session ends.
- **Colors:** cameras that send YUV keep their reported matrix and range (on macOS, which delivers `420v`, the matrix only: a full-range camera arrives in limited range); RGB sources become BT.709 limited range.
- **Camera modes:** `camera.modes()` lists width, height, a `Rational` frame rate and a `CameraPixelFormat`, largest first; the list may be empty.
- **Pixel formats:** a mode's format picks that family; without one the session prefers 4:2:0, never H.264 or HEVC.
- **Deep samples:** 10- to 16-bit gray, Bayer and 4:2:0 are rounded to 8 bits as core's `ImageOps.toEightBit` rounds.
- **Bayer:** demosaiced bilinearly, bit for bit as FFmpeg's `bayer_*` to `rgb24`, then converted like RGB.
- **Compressed sessions:** `openCompressedCapture` queues every frame in order; a reader that falls behind loses frames up to the next key frame (`dropped()`).
- **Photos:** `session.capturePhoto()` copies the next frame; `VideoDevices.capturePhoto(camera)` uses the largest decodable mode.
- **Remembered shares:** on Wayland, `ScreenCaptureOptions.persistence(...)` asks the portal to remember the user's choice, and the session's `restoreToken()` shares the same screen or window again without the dialog when passed to `restoreToken(...)` of a later capture (screen cast portal version 4+; a token serves once).
- **Position:** `camera.position()` is `FRONT`, `BACK`, `EXTERNAL` or `UNKNOWN`, as the OS reports it.
- **Screen rate:** `openCapture(screen, fps)` or `ScreenCaptureOptions`; the default is 30 fps, the cap 1000 fps.
- **Repeats:** when nothing changes on screen, the last picture comes again with a new timestamp.
- **Region:** `ScreenCaptureOptions.region(x, y, width, height)`, in screen or window pixels, cropped to even sizes.
- **Output size:** `outputSize(width, height)` (even) scales the captured area to that size: on the GPU with ScreenCaptureKit, bilinearly as core's `ImageOps.resize` elsewhere.
- **Windows left out:** `excludedWindows(...)` hides windows from a screen capture: any window on macOS 12.3+; on Windows only this process's windows, through `WDA_EXCLUDEFROMCAPTURE` (Windows 10 2004+), which hides them from other captures too while the session runs.
- **Sound:** `capturesAudio(true)` gives the session an `audio()` session on the frames' clock. A screen records what the system plays (`excludesCurrentProcessAudio(true)` leaves this app out); a window records its application. `audioOptions(...)` sets rate, channels and buffering.
- **HDR:** `VideoDevices.openHdrCapture(screen, options)` returns an `HdrCaptureSession` of 10-bit BT.2100 PQ 4:2:0 `Yuv16Picture`s (`HdrCaptureSession.COLOR`), with highlights kept and SDR content at the display's SDR white level.
- **Window resizes:** the size is fixed at open; later sizes are rescaled to it.
- **Slow readers:** a reader that falls behind gets the newest frame and skips older ones.
- **Exact conversion:** RGB sources convert to 4:2:0 bit for bit as core's `ImageOps.toYuv` does.

</details>

<details>
<summary><b>Camera controls</b></summary>

`session.controls()` reports each control's range, step or discrete values, default, and whether it has an automatic mode.

| Control | Unit |
|---|---|
| `BRIGHTNESS`, `CONTRAST`, `HUE`, `SATURATION`, `SHARPNESS`, `GAMMA`, `GAIN`, `BACKLIGHT_COMPENSATION`, `FOCUS`, `ZOOM` | Device units |
| `WHITE_BALANCE` | Kelvin |
| `POWER_LINE_FREQUENCY` | 0, 50 or 60 Hz |
| `EXPOSURE` | Microseconds |
| `PAN`, `TILT`, `ROLL` | Arc seconds |
| `IRIS` | Device units (a UVC camera: f-number × 100) |
| `PRIVACY` | 1 closes the privacy shutter, 0 opens it |

- `set(control, value)` sets a manual value; `setAutomatic(control, true)` hands it back to the camera.
- Which controls exist depends on the OS and the camera: see [Known limits](#known-limits).

</details>

<details>
<summary><b>Audio sessions in detail</b></summary>

| Preset | Rate and channels | Period | Device latency | Queue |
|---|---|---|---|---|
| `AudioStreamOptions.defaults()` | The device's | 10 ms | 40 ms | 200 ms |
| `AudioStreamOptions.forRealtime()` | The device's | 10 ms | 20 ms | 60 ms |
| `AudioStreamOptions.forVoice()` | 16 kHz mono | 10 ms | 20 ms | 60 ms |

- **Device formats:** `device.formats()` lists rate, channels and encoding (`PCM_S16`, `PCM_S24`, `PCM_S32`, `FLOAT32`), the current one first.
- **Reads:** `read()` returns one period as a planar float `AudioBuffer`; `read(float[]...)` and `read(short[]...)` fill interleaved arrays.
- **Writes:** `write(AudioBuffer)`, `write(float[]...)` or `write(short[]...)`; a write blocks only while the queue is full.
- **Builder:** set `sampleRate`, `channels`, `period`, `latency`, `bufferDuration`, `shareMode` and `voiceProcessing`; durations go from 1 ms to 10 s.
- **Voice processing:** shared captures only. Windows puts the stream in the `Communications` category (the driver's call effects run, and Windows may lower other apps as the user set); macOS uses the voice processing unit, which cancels the echo of the output that is the default when the session opens; Linux asks the sound server for its `echo-cancel` filter (`filter.want`, `media.role=phone`), and on PipeWire's server runs PipeWire's echo canceller, which cancels the echo of the default output.
- **Voice processing state:** `voiceProcessing()` on a capture session is `APPLIED` while an echo canceller of the OS processes its audio, `NOT_APPLIED` while none does, `UNKNOWN` where the OS does not tell, and `OFF` without voice processing. Windows follows the effects the endpoint runs on the stream, macOS the default output the voice processing unit takes the echo from, and Linux the source the stream records, each shortly after it changes. No event reports a change: read it again, for example after each read.
- **Volume and mute:** `volume`, `setVolume`, `muted`, `setMuted` act on the device for every app, as the OS volume control does, and the change outlives the process.
- **Timing:** `timestampMicros()` and `delayMicros()` on capture, `delayMicros()` on playback, for echo cancellation.
- **Loss:** a full capture queue drops the oldest audio (`overruns()`); an empty playback queue plays silence (`underruns()`).
- **Unplug:** the next read, write or drain throws `CaptureException.DeviceUnavailable` once; then reads report the end and writes discard audio.
- **Bluetooth headsets:** a headset changes its profile when its microphone opens or closes. Shared playback goes on on the same headset, never on another device. The audio of the gap is lost, so the delay does not grow. The session ends when the headset stays away for five seconds.

</details>

## Known limits

- **Other systems:** every list is empty and every `openCapture` throws `CaptureException.Unsupported`. FreeBSD and the other BSDs have no backend; Android and iOS have no JDK with the Foreign Function and Memory API this module calls the OS through.
- **Virtual cameras:** this library creates none; it feeds a `v4l2loopback` node (Linux) or a camera extension's sink stream (macOS). Windows has none: `MFCreateVirtualCamera` runs a media source that must be a registered COM library, and nothing native is bundled.
- **Pixel format:** picture sessions deliver 8-bit 4:2:0 (10-bit PQ from an HDR screen session); H.264 and HEVC only come undecoded, from a compressed session.
- **HDR:** screens only, on Windows and macOS 15+; Linux has none (X11 and the screen cast portal deliver no HDR).
- **Sound of a capture:** Windows window sound and leaving this process out need build 20348+ (Windows 11, Windows Server 2022; process loopback); macOS sound needs 13+; Linux records a screen from the default sink's monitor, and a screen without this process or an X11 window from the sound server's playback streams of the processes.
- **Photos:** a photo is a frame of the video stream; the OS still-image pipelines (UVC still pin, `AVCapturePhotoOutput`) are not used.
- **Frame lifetime:** a frame's planes are reused, so encode or process it before the next `read()` or `close()`.
- **Threads:** read a session from one thread; `close()` from any thread unblocks a pending `read()`.
- **End of stream:** `read()` returns null when the session closes, the device stops, the window closes or a Wayland share is revoked.
- **Region:** must overlap the source, else `IllegalArgumentException`; an area under 2x2 throws `Unsupported`.
- **Listing is slow:** `cameras()` asks every camera for its modes; `defaultCamera()` and `camera(id)` ask only one.
- **Controls persist:** a control change applies to the device, so it can outlive the session and affect other apps.
- **Loopback:** shared mode only, on every OS; process loopbacks too, and neither takes voice processing.
- **Voice processing:** the OS decides what it does; a device without call effects (Windows), or on Linux a sound server that has neither `module-filter-apply` (PulseAudio) nor PipeWire's echo canceller, records unprocessed audio. Which happened is reported through `AudioCaptureSession.voiceProcessing()`; it is `UNKNOWN` only where the OS does not tell: on Windows without a readable effects list, on macOS when the voice processing unit does not answer, and on Linux on a filter or virtual source the server does not describe.
- **Silent loopback:** reads wait while the output plays nothing; macOS and Linux may deliver silence while the device stays running.

<details>
<summary><b>Windows limits</b></summary>

- N editions without the Media Feature Pack have no cameras; opening one throws `Unsupported`.
- Camera exposure takes only power-of-two fractions of a second (1/2 s, 1/4 s, ...), listed in microseconds.
- Media Foundation has no Bayer subtype, so Bayer formats exist on Linux only.
- Camera position: integrated cameras report their panel through ACPI; cameras outside the PC's container are `EXTERNAL`, virtual cameras `UNKNOWN`.
- A user can forbid exclusive mode per audio device in the sound settings.
- Process loopback needs build 20348+ (Windows 11, Windows Server 2022); older systems throw `Unsupported`.
- Voice processing joins the `Communications` category, so Windows may duck other apps while the capture runs.
- Window lists skip untitled, cloaked, minimized, tool and owned windows.
- Window capture with the pointer off falls back to `PrintWindow` before Windows 10 2004.
- Only this process's windows can be left out of a screen capture; another process's window throws `Unsupported`.
- HDR capture without desktop duplication (or before Windows 10 1703) encodes the 8-bit sRGB copy, white at the display's SDR white level (80 cd/m² before Windows 10 1709, which does not report the level).
- The first capture call keeps COM's multithreaded apartment and its libraries loaded until the process exits.

</details>

<details>
<summary><b>macOS limits</b></summary>

- Camera controls: focus, exposure and white balance only as automatic or locked; zoom where the camera offers it.
- No power-line frequency, picture (brightness, contrast and the like), roll, iris or privacy controls.
- Picture sessions ask AVFoundation for NV12 (`420v`), else BGRA, whatever the chosen format, and AVFoundation converts what the camera sends; the format picks what the camera sends. A full-range camera so arrives in limited range.
- Before 12.3 window capture (empty list), the pointer in screen snapshots and leaving windows out are not implemented: the library does them with ScreenCaptureKit, which 12.3 brings.
- Screen and window sound need macOS 13; HDR capture needs macOS 15.
- A refused System Audio Recording permission makes loopback throw `AccessDenied`.
- Loopback open and reads wait until the user answers the permission prompt, and a refusal ends the reads with `AccessDenied`; only the first output stream is tapped.
- A process loopback taps the default output only.
- After an app's audio cycle runs late, macOS may give a loopback that app's sound with every block cut short by zeros, or no sound at all, until the app restarts its output. The speaker still plays it whole. Another app's sound stays broken until that app restarts its output. To keep taps of its own sound aligned, the library restarts its playback sessions: every playback session restarts itself after one of its cycles runs late (at most once a second), whether or not a loopback is open, and a loopback that finds the sound of a playback session of this library broken restarts that playback. Each restart is a short gap in the recording, which then goes on with the exact sound, and a pause of the playback for the same time; the playback keeps its queued sound, so its delay grows by the gap. The gap lasted up to about a second on CI's virtual Macs (with BlackHole) when the playback was the device's only client, because the device stops and starts again; it has not been measured on other hardware.
- A loopback that hears three blocks ending in exact zeros within 150 ms while no playback of this library sounds takes them for a broken tap and rebuilds it, losing a fraction of a second, up to three times in a row. Sound gated by exact digital silence (synthetic beeps, some game audio) can do that: a tone gated 30 ms on and 20 ms off rebuilt the tap in one of two runs on CI's virtual Macs.
- A loopback that gets nothing for 2 seconds while its device runs rebuilds its tap; when two rebuilds bring nothing, its reads throw `CaptureException`. A change of the device's rate rebuilds the tap too, losing a fraction of a second of sound.
- Voice processing delivers mono from the voice processing unit; volume and mute exist only where the driver has the controls.
- Exclusive mode (hog mode) uses the device's channel count; input and output of one device share a rate.
- A virtual camera needs an installed camera extension with a sink stream (macOS 12.3+) offering the picture size in `y420`, `420v`, `420f`, `2vuy`, `yuvs` or `BGRA`; a `BGRA` sink gets the pictures converted to RGB. A picture written while the sink's queue is full is dropped, and nothing reports it.

</details>

<details>
<summary><b>Linux limits</b></summary>

- Wayland screens: the portal picks the monitor and may ask the user; declining throws `CaptureException.AccessDenied`.
- Wayland screens and windows need `libpipewire-0.3.so.0`; producers that offer only tiled DMA-BUF fail.
- Wayland: native Wayland windows are not listed; `windows()` needs an X11 display (XWayland windows work). Capture one with `VideoDevices.openPickedWindowCapture(options)`, where the user picks it; its title is unknown.
- PipeWire cameras: one of PipeWire's `v4l2` plugin offers the controls of its V4L2 device, but a read-only one is offered as writable and a value the driver refuses is dropped silently (PipeWire reports neither); one of another plugin, such as `libcamera`, offers only the brightness, contrast, hue, saturation, sharpness and gamma it publishes (`libcamera` publishes brightness, contrast, saturation and sharpness), a fractional one in thousandths of the camera's unit, without automatic modes (no exposure, gain or white balance), and `libcamera` reports no values, which read as unknown. Through the camera portal the controls may be read-only: a change then throws `Unsupported`. Modes list only the default and the largest size of a size range.
- X11 without the Composite extension: covered parts of a window hold whatever the server returns.
- The pointer is missing when the Wayland portal offers neither an embedded nor a metadata cursor.
- V4L2: packed Bayer (`pBAA` and the like) and compressed formats other than MJPEG, JPEG, H.264 and HEVC are not supported.
- V4L2 has no roll control; a position comes only from drivers with `V4L2_CID_CAMERA_ORIENTATION`.
- Exclusive audio works on ALSA devices only, not on `pulse:` devices.
- A session of a `pulse:` device stays on it: a mixer such as `pavucontrol` cannot move it, and it fails when the device goes away. Only playback on a Bluetooth headset goes on, on the same headset, when the headset changes its profile. Open the ALSA `default` device to follow the server's default.
- Loopback needs a PulseAudio or PipeWire server; bare ALSA has none. So do process loopback, voice processing and volume, which throw `Unsupported` on a bare ALSA device (`hw:...`).
- Process loopback finds a process by the `application.process.id` the client set; streams that set none are recorded only by `EXCLUDE_TREE`. The streams are mixed by the session, so they may be offset by up to one period.
- Voice processing works where the server applies `filter.want=echo-cancel` (PulseAudio's default `module-filter-apply`). On PipeWire's `pipewire-pulse`, which has no such filter, the session loads PipeWire's `libpipewire-module-echo-cancel` into the process and records its source, which cancels the echo of what the default output plays; without a reachable PipeWire daemon or the module and its WebRTC plugin, the input is recorded unprocessed. Such a session stays on the input it opened with, a default one too, and ends when that input goes away.
- Virtual cameras are `v4l2loopback` output nodes no other process feeds (with `exclusive_caps`, a fed node is a camera instead); pictures go out as `YU12` in the default color space.
- Captures cannot leave windows out (`Unsupported`); a screen's sound is the default sink's monitor, a window's that of the process its `_NET_WM_PID` names; a window picked in the portal's dialog has no sound (`Unsupported`).

</details>

## Devices and events

| Call | Returns |
|---|---|
| `VideoDevices.cameras()`, `defaultCamera()`, `camera(id)` | Cameras, default first |
| `VideoDevices.screens()`, `primaryScreen()`, `screen(id)` | Screens, primary first |
| `VideoDevices.windows()`, `window(id)` | Windows, front to back where the OS knows the order |
| `VideoDevices.virtualCameras()` | Virtual cameras this process can feed |
| `AudioDevices.inputs()`, `defaultInput()`, `input(id)` | Microphones and other inputs, default first |
| `AudioDevices.outputs()`, `defaultOutput()`, `output(id)` | Speakers and other outputs, default first |

| Listener | Events |
|---|---|
| `VideoDevices.addListener` | `CameraAdded`, `CameraRemoved`, `DefaultCameraChanged`, `ScreenAdded`, `ScreenRemoved`, `ScreenChanged` |
| `AudioDevices.addListener` | `DefaultChanged`, `DeviceAdded`, `DeviceRemoved` |

Listeners run on a dedicated dispatch thread, one event at a time, so a slow listener delays the next events.

### React when a camera is plugged in

```java
VideoDevices.addListener(event -> System.out.println(switch (event) {
    case VideoDeviceEvent.CameraAdded added -> "plugged in: " + added.cameraId();
    case VideoDeviceEvent.CameraRemoved removed -> "unplugged: " + removed.cameraId();
    default -> "other change: " + event;
}));
```

## Backends

Which OS API serves each device:

| Device | Windows | macOS | Linux |
|---|---|---|---|
| Cameras | Media Foundation | AVFoundation | V4L2; PipeWire for `libcamera` and sandboxes (camera portal) |
| Screens | DXGI duplication, GDI fallback | ScreenCaptureKit (12.3+), else CoreGraphics snapshots | Wayland portal + PipeWire, or X11 |
| HDR screens | DXGI duplication in FP16 scRGB, GDI fallback | ScreenCaptureKit HDR range, `x420` (15+) | ➖ |
| Screen and window sound | WASAPI loopback; process loopback for windows and to leave this process out | ScreenCaptureKit audio output (13+) | Pulse or PipeWire monitor source; the processes' sink inputs to leave this process out and for X11 windows |
| App windows | Windows Graphics Capture, `PrintWindow` fallback | ScreenCaptureKit (12.3+) | X11 (Composite when present); Wayland portal + PipeWire for picked windows |
| Camera controls | `IAMCameraControl`, `IAMVideoProcAmp` | AVFoundation | V4L2 controls; a PipeWire camera's `PropInfo` and `Props` parameters |
| Camera position | `_PLD` panel and device container (cfgmgr32) | `position`, `deviceType` | `V4L2_CID_CAMERA_ORIENTATION`; `libcamera` location |
| Compressed cameras | Source reader native type | Video data output, native format | MMAP buffers or PipeWire buffers as filled |
| Audio | WASAPI | CoreAudio | ALSA + PulseAudio protocol |
| Loopback | WASAPI loopback | CoreAudio process tap (14.2+) | Pulse or PipeWire monitor source |
| Process loopback | WASAPI process loopback (`ActivateAudioInterfaceAsync`) | CoreAudio process tap of the processes (14.2+) | Monitor streams of the processes' sink inputs, mixed |
| Voice processing | `AudioCategory_Communications` | `kAudioUnitSubType_VoiceProcessingIO` | `filter.want=echo-cancel`, `media.role=phone`; `libpipewire-module-echo-cancel` in monitor mode on PipeWire |
| Volume and mute | `IAudioEndpointVolume` | Virtual main volume, `kAudioDevicePropertyMute` | Sink and source volume and mute |
| Virtual cameras | ➖ | Core Media I/O sink stream of a camera extension | `v4l2loopback` output node, `write` |
| Video device events | OS notifications + polling | Polling | `/dev` watch + polling |
| Video polling | Screens 1 s, cameras 5 s | Screens 1 s, cameras 5 s | Screens 1 s, cameras 10 s |
| Audio device events | `IMMNotificationClient` | CoreAudio listeners + 5 s polling | Sound-server events + `/dev/snd` watch |

### Camera pixel formats

| OS | Formats | Preference |
|---|---|---|
| Windows | NV12, I420, IYUV, YV12, YUY2, YUYV, UYVY, P010, P016, MJPG, RGB32, ARGB32, RGB24, L8, Y800, L16; H264, HEVC, H265 passed through | 4:2:0, then 4:2:2, P010, MJPG, RGB, gray |
| macOS | Device formats `420v`, `420f`, `2vuy`, `yuvs`, `x420`, `L008`, `L016`, BGRA, `dmb1`, `jpeg`; `avc1`, `hvc1` passed through; delivered as NV12 or BGRA | NV12 |
| Linux | See the V4L2 table below; PipeWire cameras send the same layouts (I420, YV12, YUY2, UYVY, YVYU, VYUY, NV12, NV21, NV16, NV61, NV24, Y42B, RGB in 10 orders, RGB16, GRAY8, GRAY16, P010, MJPG; H.264, H.265 passed through) | ➖ |

<details>
<summary><b>V4L2 pixel formats</b></summary>

| Family | Formats |
|---|---|
| 4:2:0 planar and semi-planar | YU12, YV12, NV12, NV21 and their M variants |
| 4:2:2 packed | YUYV, YVYU, UYVY, VYUY |
| 4:2:2 semi-planar and planar | NV16, NV61 (and M), 422P, YM16, YM61 |
| 4:4:4 semi-planar | NV24, NV42 |
| RGB | 32-bit in 8 orders, RGB24, BGR24, RGB565 |
| 4:2:0 16-bit | P010, P012 |
| Raw Bayer | BGGR, GBRG, GRBG, RGGB at 8, 10, 12, 14 and 16 bits (`BA81` ... `RG16`) |
| Compressed | MJPG, JPEG; H264, HEVC passed through |
| Grayscale | GREY, Y10, Y12, Y16, Y16 big-endian |

</details>

<details>
<summary><b>Windows (OS) backends</b></summary>

- **App windows:** Windows Graphics Capture from Windows 10 1903, with the yellow border off where allowed; `PrintWindow` otherwise.
- **Audio:** shared mode converts rate and channels in the audio engine; exclusive mode tries float, 32-, 24- and 16-bit.
- **Bluetooth headsets:** the endpoints of a headset share a device container. Before Windows 11 a headset has a stereo and a hands-free endpoint, and playback moves to the hands-free one while the headset's microphone records.
- **Audio thread:** each session's device thread joins the MMCSS "Pro Audio" class.

</details>

<details>
<summary><b>macOS backends</b></summary>

- **Cameras:** one mode per format and frame-rate range, at its fastest rate.
- **Screens:** sizes are in pixels and positions in points.
- **Audio:** HAL output units; callbacks run on CoreAudio's I/O thread, not a session thread.
- **Format changes:** when a device changes its rate or channels, as a Bluetooth headset does, a shared session keeps its own format on a new audio unit.
- **Exclusive audio:** hog mode, at the stream's rate.
- **Loopback:** a process tap of the device's first output stream.
- **Process loopback:** a tap of the default output's first stream, with or without the tree's process objects, updated on the live tap as the tree's processes open audio.

</details>

<details>
<summary><b>Linux backends</b></summary>

- **Cameras:** `/dev/videoN`, single- and multi-planar, memory-mapped streaming.
- **PipeWire cameras:** camera nodes (`media.role` Camera) that V4L2 does not list, such as `libcamera`'s; ids `pipewire:<node.name>`. In a Flatpak or Snap sandbox they come through the camera portal, which may ask the user once; elsewhere from the user's PipeWire daemon.
- **Wayland windows:** `openPickedWindowCapture` asks the screen cast portal for one window; the dialog lists Wayland and XWayland windows.
- **Interlaced cameras:** sequential and alternate fields are woven; single-field streams are line-doubled.
- **Wayland screens:** chosen when `WAYLAND_DISPLAY` is set; shared memory preferred, linear DMA-BUF accepted.
- **X11 screens:** RandR monitors of `DISPLAY`, read with MIT-SHM or `XGetImage`; pointer drawn through XFixes.
- **Audio:** ALSA devices plus sound-server devices prefixed `pulse:`; the server's defaults become the defaults.
- **Bluetooth headsets:** on `pulse:` devices, the sinks of a headset are recognized by its hardware address.
- **Exclusive audio:** an ALSA device with no software resampling.
- **Process loopback and voice processing:** asynchronous record streams of the sound server; the process loopback follows sink inputs as they start, stop or move.

</details>
