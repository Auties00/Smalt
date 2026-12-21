package com.github.auties00.smalt.capture;

import com.github.auties00.smalt.capture.audio.AudioShareMode;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.internal.check.Checks;
import com.github.auties00.smalt.track.Rational;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Holds the settings of a screen or window capture: the frame rate, the part of the source to capture,
 * the size of the delivered pictures, whether the mouse pointer is drawn, which windows a screen capture
 * leaves out, whether the sound is captured with the picture, and, for the shares a desktop asks the
 * user to approve, whether the approval is remembered.
 *
 * <p>Instances are immutable and thread-safe; create them with {@link #builder()} or {@link #defaults()}.
 */
public final class ScreenCaptureOptions {
    /**
     * The default {@linkplain #frameRate() frame rate}, 30 frames per second.
     */
    public static final Rational DEFAULT_FRAME_RATE = new Rational(30, 1);

    /**
     * The options of {@link #defaults()}.
     */
    private static final ScreenCaptureOptions DEFAULTS = new Builder().build();

    private final Rational frameRate;

    /**
     * The region, or {@code null} for the whole source.
     */
    private final Region region;

    private final boolean cursor;

    private final Persistence persistence;

    /**
     * The restore token, or {@code null} for none.
     */
    private final String restoreToken;

    /**
     * The size of the delivered pictures, or {@code null} for the size of the captured area.
     */
    private final Size outputSize;

    private final List<CaptureDevice.Window> excludedWindows;

    private final boolean capturesAudio;

    private final boolean excludesCurrentProcessAudio;

    private final AudioStreamOptions audioOptions;

    private ScreenCaptureOptions(Builder builder) {
        this.frameRate = builder.frameRate;
        this.region = builder.region;
        this.cursor = builder.cursor;
        this.persistence = builder.persistence;
        this.restoreToken = builder.restoreToken;
        this.outputSize = builder.outputSize;
        this.excludedWindows = builder.excludedWindows;
        this.capturesAudio = builder.capturesAudio;
        this.excludesCurrentProcessAudio = builder.excludesCurrentProcessAudio;
        this.audioOptions = builder.audioOptions;
    }

    /**
     * Returns the default options: 30 frames per second, the whole source at its own size, the pointer
     * drawn, no window left out, no sound, the share not remembered.
     *
     * @return the default options
     */
    public static ScreenCaptureOptions defaults() {
        return DEFAULTS;
    }

    /**
     * Returns a builder initialized with {@link #defaults()}.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns a builder initialized with these options.
     *
     * @return a new builder
     */
    public Builder toBuilder() {
        return new Builder(this);
    }

    /**
     * {@return the frames per second a session delivers; {@link #DEFAULT_FRAME_RATE} by default}
     *
     * <p>A session repeats its last picture, with a new timestamp, when the source did not change within a
     * frame interval, so frames arrive at this rate even while nothing moves. Rates above 1000 frames per
     * second are served at 1000.
     */
    public Rational frameRate() {
        return frameRate;
    }

    /**
     * {@return the part of the source to capture, or empty for the whole source; empty by default}
     *
     * <p>The region is in the pixels of the source's image, relative to its top-left corner: the screen's
     * pixels for a {@link CaptureDevice.Screen}, the window's for a {@link CaptureDevice.Window}. The part
     * of the region that lies on the source is captured; its size, cropped to even dimensions, is the size
     * of the delivered pictures unless an {@linkplain #outputSize() output size} is set.
     */
    public Optional<Region> region() {
        return Optional.ofNullable(region);
    }

    /**
     * {@return whether the mouse pointer is drawn into the pictures; {@code true} by default}
     *
     * <p>The screen captures of macOS before 12.3 never show the pointer, whatever this setting, and
     * neither does a Wayland screen cast whose portal offers the pointer neither embedded nor as
     * metadata.
     */
    public boolean cursor() {
        return cursor;
    }

    /**
     * {@return how long the desktop remembers the user's approval of the share; {@link Persistence#NONE}
     * by default}
     *
     * <p>This applies to the captures a desktop asks the user to approve: the screens and the
     * {@linkplain VideoDevices#openPickedWindowCapture(ScreenCaptureOptions) picked windows} of a Wayland
     * session, shared through the {@code xdg-desktop-portal} screen cast portal. A remembered share gives
     * its session a {@linkplain VideoCaptureSession#restoreToken() restore token}, which a later capture
     * passes in {@link #restoreToken()} to share the same source again without asking. The other
     * captures ignore this setting, and so does a portal older than version 4 of the screen cast
     * interface, which remembers nothing.
     */
    public Persistence persistence() {
        return persistence;
    }

    /**
     * {@return the restore token of an earlier share, or empty for none; empty by default}
     *
     * <p>The token is the {@linkplain VideoCaptureSession#restoreToken() restore token} of an earlier
     * session with a {@linkplain #persistence() remembered} share. With it the desktop shares the same
     * source again without asking the user, as long as the source still exists and the user did not
     * revoke the permission; otherwise it asks as usual. A token serves once: the session it restores
     * has a new token, which replaces it. The captures a desktop does not ask about ignore it.
     */
    public Optional<String> restoreToken() {
        return Optional.ofNullable(restoreToken);
    }

    /**
     * {@return the size of the delivered pictures, or empty for the size of the captured area; empty by
     * default}
     *
     * <p>The captured area (the whole source or its {@linkplain #region() region}) is scaled to this size,
     * whatever its own size and aspect ratio: a caller that keeps the aspect ratio picks a size of the same
     * ratio. ScreenCaptureKit on macOS scales on the GPU; the other systems scale each picture bilinearly,
     * as core's {@code ImageOps.resize} does with {@code ResizeFilter.BILINEAR}.
     */
    public Optional<Size> outputSize() {
        return Optional.ofNullable(outputSize);
    }

    /**
     * {@return the windows a screen capture leaves out of its pictures; empty by default}
     *
     * <p>The screen shows what lies under a left-out window, as if the window were not there. Window
     * captures ignore this setting. ScreenCaptureKit on macOS (12.3 and later) leaves out any window.
     * Windows leaves out the windows of the calling process only: their display affinity is
     * {@code WDA_EXCLUDEFROMCAPTURE} while the session runs (Windows 10 2004 and later), which hides them
     * from every other capture of the desktop at that time too. Opening a screen capture that leaves out
     * another process's window on Windows, or any window on macOS before 12.3 or on Linux, where neither X11
     * nor the screen cast portal can leave a window out, throws
     * {@link com.github.auties00.smalt.capture.exception.CaptureException.Unsupported}.
     */
    public List<CaptureDevice.Window> excludedWindows() {
        return excludedWindows;
    }

    /**
     * {@return whether the sound is captured with the picture; {@code false} by default}
     *
     * <p>A session that captures the sound has an {@linkplain VideoCaptureSession#audio() audio session}
     * whose timestamps share the clock of the frames' timestamps. A screen's sound is the mix of every
     * application the system plays, unless the {@linkplain #excludesCurrentProcessAudio() current process is
     * left out}; a window's sound is that of the application that owns the window. The systems capture it
     * as follows:
     * <ul>
     *   <li>Windows: a screen records the loopback of the default output or, leaving the current process
     *       out, a process loopback that excludes the current process tree; a window records the process
     *       loopback of the process tree that owns it. Process loopbacks need build 20348 (Windows 11, Windows Server
     *       2022) or later.</li>
     *   <li>macOS: the ScreenCaptureKit stream of the picture records the sound of its content (macOS 13
     *       and later); a window records the sound of its application.</li>
     *   <li>Linux: a screen records the monitor source of the sound server's default sink or, leaving the
     *       current process out, the sound server's playback streams of every other process; an X11 window
     *       records the playback streams of the process tree its {@code _NET_WM_PID} names, as
     *       {@link com.github.auties00.smalt.capture.audio.AudioDevices#openProcessLoopback(ProcessHandle,
     *       com.github.auties00.smalt.capture.audio.ProcessLoopbackMode, AudioStreamOptions)} does.</li>
     * </ul>
     * A capture whose sound the system cannot record as asked (an older system, a Linux window that names
     * no process or that the user picked in the portal's dialog, Linux without a sound server) throws
     * {@link com.github.auties00.smalt.capture.exception.CaptureException.Unsupported} when it opens.
     */
    public boolean capturesAudio() {
        return capturesAudio;
    }

    /**
     * {@return whether the sound of the calling process is left out of a screen's sound; {@code false} by
     * default}
     *
     * <p>This applies to the screen captures that {@linkplain #capturesAudio() capture the sound}, so that
     * an application that plays what it captures does not record itself. Window captures ignore it.
     */
    public boolean excludesCurrentProcessAudio() {
        return excludesCurrentProcessAudio;
    }

    /**
     * {@return the rate, channels and buffering of the {@linkplain #capturesAudio() captured sound};
     * {@link AudioStreamOptions#defaults()} by default}
     *
     * <p>The sound is always shared ({@link AudioShareMode#SHARED}). A rate or channel count left to the
     * device is that of the default output; ScreenCaptureKit, which has no device, captures 48000 Hz
     * stereo, and so does a Windows process loopback when there is no default output.
     */
    public AudioStreamOptions audioOptions() {
        return audioOptions;
    }

    @Override
    public boolean equals(Object object) {
        return object instanceof ScreenCaptureOptions that
               && frameRate.equals(that.frameRate)
               && Objects.equals(region, that.region)
               && cursor == that.cursor
               && persistence == that.persistence
               && Objects.equals(restoreToken, that.restoreToken)
               && Objects.equals(outputSize, that.outputSize)
               && excludedWindows.equals(that.excludedWindows)
               && capturesAudio == that.capturesAudio
               && excludesCurrentProcessAudio == that.excludesCurrentProcessAudio
               && audioOptions.equals(that.audioOptions);
    }

    @Override
    public int hashCode() {
        return Objects.hash(frameRate, region, cursor, persistence, restoreToken, outputSize, excludedWindows,
                capturesAudio, excludesCurrentProcessAudio, audioOptions);
    }

    @Override
    public String toString() {
        return "ScreenCaptureOptions[frameRate=" + frameRate
               + ", region=" + (region == null ? "whole" : region)
               + ", outputSize=" + (outputSize == null ? "source" : outputSize.width() + "x" + outputSize.height())
               + ", cursor=" + cursor
               + ", excludedWindows=" + excludedWindows.stream().map(CaptureDevice.Window::id).toList()
               + ", capturesAudio=" + capturesAudio
               + ", excludesCurrentProcessAudio=" + excludesCurrentProcessAudio
               + ", audioOptions=" + audioOptions
               + ", persistence=" + persistence
               + ", restoreToken=" + (restoreToken == null ? "none" : "set") + "]";
    }

    /**
     * How long a desktop remembers the user's approval of a share; see {@link #persistence()}.
     */
    public enum Persistence {
        /**
         * The approval is not remembered: every capture asks again.
         */
        NONE,

        /**
         * The approval is remembered while the application runs.
         */
        WHILE_RUNNING,

        /**
         * The approval is remembered until the user revokes it in the desktop's settings.
         */
        UNTIL_REVOKED
    }

    /**
     * A rectangle of a source's image, in pixels relative to its top-left corner.
     *
     * @param x the left edge, at least 0
     * @param y the top edge, at least 0
     * @param width the width, positive
     * @param height the height, positive
     */
    public record Region(int x, int y, int width, int height) {
        /**
         * Validates the rectangle.
         *
         * @throws IllegalArgumentException if an edge is negative or a dimension is not positive
         */
        public Region {
            Checks.nonNegative("region x", x);
            Checks.nonNegative("region y", y);
            Checks.positive("region width", width);
            Checks.positive("region height", height);
        }

        /**
         * Returns the part of this region that lies on a source of a size.
         *
         * @param sourceWidth the width of the source, positive
         * @param sourceHeight the height of the source, positive
         * @return the intersection, or empty when the region lies outside the source
         */
        public Optional<Region> clip(int sourceWidth, int sourceHeight) {
            if (x >= sourceWidth || y >= sourceHeight) {
                return Optional.empty();
            }
            var right = (int) Math.min((long) x + width, sourceWidth);
            var bottom = (int) Math.min((long) y + height, sourceHeight);
            return Optional.of(new Region(x, y, right - x, bottom - y));
        }
    }

    /**
     * The size of the delivered pictures; see {@link #outputSize()}.
     *
     * @param width the width in pixels, even and at least 2
     * @param height the height in pixels, even and at least 2
     */
    public record Size(int width, int height) {
        /**
         * Validates the size.
         *
         * @throws IllegalArgumentException if a dimension is odd or less than 2
         */
        public Size {
            if (width < 2 || height < 2 || (width & 1) != 0 || (height & 1) != 0) {
                throw new IllegalArgumentException("the output size " + width + "x" + height
                        + " does not have even dimensions of at least 2");
            }
        }
    }

    /**
     * A builder of {@link ScreenCaptureOptions}. Instances are not thread-safe.
     */
    public static final class Builder {
        private Rational frameRate;

        private Region region;

        private boolean cursor;

        private Persistence persistence;

        private String restoreToken;

        private Size outputSize;

        private List<CaptureDevice.Window> excludedWindows;

        private boolean capturesAudio;

        private boolean excludesCurrentProcessAudio;

        private AudioStreamOptions audioOptions;

        private Builder() {
            this.frameRate = DEFAULT_FRAME_RATE;
            this.cursor = true;
            this.persistence = Persistence.NONE;
            this.excludedWindows = List.of();
            this.audioOptions = AudioStreamOptions.defaults();
        }

        private Builder(ScreenCaptureOptions options) {
            this.frameRate = options.frameRate;
            this.region = options.region;
            this.cursor = options.cursor;
            this.persistence = options.persistence;
            this.restoreToken = options.restoreToken;
            this.outputSize = options.outputSize;
            this.excludedWindows = options.excludedWindows;
            this.capturesAudio = options.capturesAudio;
            this.excludesCurrentProcessAudio = options.excludesCurrentProcessAudio;
            this.audioOptions = options.audioOptions;
        }

        /**
         * Sets the frames per second; see {@link ScreenCaptureOptions#frameRate()}.
         *
         * @param frameRate the value, such as {@code 30000/1001} for 29.97 frames per second
         * @return this builder
         */
        public Builder frameRate(Rational frameRate) {
            this.frameRate = Objects.requireNonNull(frameRate, "frameRate");
            return this;
        }

        /**
         * Sets an integer number of frames per second; see {@link ScreenCaptureOptions#frameRate()}.
         *
         * @param fps the value, positive
         * @return this builder
         * @throws IllegalArgumentException if {@code fps} is not positive
         */
        public Builder frameRate(int fps) {
            this.frameRate = new Rational(fps, 1);
            return this;
        }

        /**
         * Sets the part of the source to capture; see {@link ScreenCaptureOptions#region()}.
         *
         * @param region the rectangle
         * @return this builder
         */
        public Builder region(Region region) {
            this.region = Objects.requireNonNull(region, "region");
            return this;
        }

        /**
         * Sets the part of the source to capture; see {@link ScreenCaptureOptions#region()}.
         *
         * @param x the left edge, at least 0
         * @param y the top edge, at least 0
         * @param width the width, positive
         * @param height the height, positive
         * @return this builder
         * @throws IllegalArgumentException if an edge is negative or a dimension is not positive
         */
        public Builder region(int x, int y, int width, int height) {
            this.region = new Region(x, y, width, height);
            return this;
        }

        /**
         * Captures the whole source, the default; see {@link ScreenCaptureOptions#region()}.
         *
         * @return this builder
         */
        public Builder wholeSource() {
            this.region = null;
            return this;
        }

        /**
         * Sets the size of the delivered pictures; see {@link ScreenCaptureOptions#outputSize()}.
         *
         * @param outputSize the size
         * @return this builder
         */
        public Builder outputSize(Size outputSize) {
            this.outputSize = Objects.requireNonNull(outputSize, "outputSize");
            return this;
        }

        /**
         * Sets the size of the delivered pictures; see {@link ScreenCaptureOptions#outputSize()}.
         *
         * @param width the width in pixels, even and at least 2
         * @param height the height in pixels, even and at least 2
         * @return this builder
         * @throws IllegalArgumentException if a dimension is odd or less than 2
         */
        public Builder outputSize(int width, int height) {
            this.outputSize = new Size(width, height);
            return this;
        }

        /**
         * Delivers pictures of the captured area's own size, the default; see
         * {@link ScreenCaptureOptions#outputSize()}.
         *
         * @return this builder
         */
        public Builder sourceSize() {
            this.outputSize = null;
            return this;
        }

        /**
         * Sets the windows a screen capture leaves out, replacing those set before; see
         * {@link ScreenCaptureOptions#excludedWindows()}.
         *
         * @param windows the windows, possibly none
         * @return this builder
         */
        public Builder excludedWindows(Collection<CaptureDevice.Window> windows) {
            this.excludedWindows = List.copyOf(Objects.requireNonNull(windows, "windows"));
            return this;
        }

        /**
         * Sets whether the sound is captured with the picture; see
         * {@link ScreenCaptureOptions#capturesAudio()}.
         *
         * @param capturesAudio the value
         * @return this builder
         */
        public Builder capturesAudio(boolean capturesAudio) {
            this.capturesAudio = capturesAudio;
            return this;
        }

        /**
         * Sets whether the sound of the calling process is left out of a screen's sound; see
         * {@link ScreenCaptureOptions#excludesCurrentProcessAudio()}.
         *
         * @param excludesCurrentProcessAudio the value
         * @return this builder
         */
        public Builder excludesCurrentProcessAudio(boolean excludesCurrentProcessAudio) {
            this.excludesCurrentProcessAudio = excludesCurrentProcessAudio;
            return this;
        }

        /**
         * Sets the rate, channels and buffering of the captured sound; see
         * {@link ScreenCaptureOptions#audioOptions()}.
         *
         * @param audioOptions the options, in {@link AudioShareMode#SHARED} mode and without
         * {@linkplain AudioStreamOptions#voiceProcessing() voice processing}
         * @return this builder
         * @throws IllegalArgumentException if the options ask for {@link AudioShareMode#EXCLUSIVE} mode or
         * for voice processing
         */
        public Builder audioOptions(AudioStreamOptions audioOptions) {
            Objects.requireNonNull(audioOptions, "audioOptions");
            if (audioOptions.shareMode() != AudioShareMode.SHARED) {
                throw new IllegalArgumentException("the sound of a screen capture is shared; use AudioShareMode.SHARED");
            }
            if (audioOptions.voiceProcessing()) {
                throw new IllegalArgumentException("the sound of a screen capture is a loopback, which voice processing does not apply to");
            }
            this.audioOptions = audioOptions;
            return this;
        }

        /**
         * Sets whether the mouse pointer is drawn; see {@link ScreenCaptureOptions#cursor()}.
         *
         * @param cursor the value
         * @return this builder
         */
        public Builder cursor(boolean cursor) {
            this.cursor = cursor;
            return this;
        }

        /**
         * Sets how long the desktop remembers the user's approval of the share; see
         * {@link ScreenCaptureOptions#persistence()}.
         *
         * @param persistence the value
         * @return this builder
         */
        public Builder persistence(Persistence persistence) {
            this.persistence = Objects.requireNonNull(persistence, "persistence");
            return this;
        }

        /**
         * Sets the restore token of an earlier share; see {@link ScreenCaptureOptions#restoreToken()}.
         *
         * @param restoreToken the token, not empty
         * @return this builder
         * @throws IllegalArgumentException if {@code restoreToken} is empty
         */
        public Builder restoreToken(String restoreToken) {
            Objects.requireNonNull(restoreToken, "restoreToken");
            if (restoreToken.isEmpty()) {
                throw new IllegalArgumentException("empty restore token");
            }
            this.restoreToken = restoreToken;
            return this;
        }

        /**
         * Removes the restore token, the default; see {@link ScreenCaptureOptions#restoreToken()}.
         *
         * @return this builder
         */
        public Builder noRestoreToken() {
            this.restoreToken = null;
            return this;
        }

        /**
         * Returns the options holding the settings of this builder.
         *
         * @return the options
         */
        public ScreenCaptureOptions build() {
            return new ScreenCaptureOptions(this);
        }
    }
}
