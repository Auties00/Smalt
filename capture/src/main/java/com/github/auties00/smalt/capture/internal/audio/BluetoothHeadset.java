package com.github.auties00.smalt.capture.internal.audio;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Keeps the time a playback may wait for its Bluetooth headset, which switches between its stereo profile and its
 * hands-free one when its microphone is opened and closed, and reads the hardware address that identifies it.
 *
 * <p>The switch replaces the output the operating system shows, or changes its format. The backend finds the
 * headset's new output by the headset's hardware address, or by the container Windows gives its endpoints, never by
 * a name shown to users, and meanwhile {@linkplain RingPlaybackSession#suspend() suspends} the session. Instances
 * are not thread-safe.
 */
public final class BluetoothHeadset {
    /**
     * How long a session waits for the output of a headset to come back before it ends, in nanoseconds.
     */
    static final long SWITCH_TIMEOUT_NANOS = 5_000_000_000L;

    /**
     * How long the new output must play for its next loss to be another switch, in nanoseconds.
     */
    static final long SETTLED_NANOS = 1_000_000_000L;

    /**
     * The pause between two looks for the output, in milliseconds.
     */
    public static final int RETRY_MILLIS = 50;

    /**
     * A Bluetooth address, with any of the separators the platforms write, and the suffix macOS adds for a
     * direction ({@code :input}, {@code :output}).
     */
    private static final Pattern ADDRESS = Pattern.compile("(\\p{XDigit}{2}([:_-])\\p{XDigit}{2}(?:\\2\\p{XDigit}{2}){4})(?::\\p{Alpha}+)?");

    private static final String UNKNOWN = "00:00:00:00:00:00";

    /**
     * Whether an output was lost before, which {@link #deadline} and {@link #playingSince} are of.
     */
    private boolean switched;

    private long deadline;
    private long playingSince;

    /**
     * Notes that the headset's output is gone. An output lost right after it came back does not extend the wait, so a
     * headset that never settles ends the session too.
     *
     * @param now the {@link System#nanoTime()}
     */
    public void lost(long now) {
        if (!switched || now - playingSince >= SETTLED_NANOS) {
            deadline = now + SWITCH_TIMEOUT_NANOS;
        }
        switched = true;
    }

    /**
     * Notes that the session plays on the headset again.
     *
     * @param now the {@link System#nanoTime()}
     */
    public void playing(long now) {
        playingSince = now;
    }

    /**
     * Returns whether the session waited long enough for the output last {@linkplain #lost(long) lost}.
     *
     * @param now the {@link System#nanoTime()}
     * @return whether the session ends
     */
    public boolean expired(long now) {
        return now - deadline >= 0;
    }

    /**
     * Reads a Bluetooth hardware address.
     *
     * @param text the address as a platform writes it, or {@code null}
     * @return the address as upper-case pairs separated by colons, or {@code null} when {@code text} holds none
     */
    public static String address(String text) {
        var matcher = text == null ? null : ADDRESS.matcher(text);
        if (matcher == null || !matcher.matches()) {
            return null;
        }
        var address = matcher.group(1).replace(matcher.group(2), ":").toUpperCase(Locale.ROOT);
        return address.equals(UNKNOWN) ? null : address;
    }
}
